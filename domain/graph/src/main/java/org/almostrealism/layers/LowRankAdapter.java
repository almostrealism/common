/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.algebra.VectorFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.Arrays;
import java.util.Locale;

/**
 * A trained low-rank adapter of one weight {@code W}, of any form of the LoRA family, held as the
 * factors a checkpoint stores and applied by {@link #adapt(CollectionProducer)}, which returns the
 * adapted weight. A weight of more than two dimensions (a convolution kernel) is adapted as the
 * matrix {@code [shape[0], rest]} and returned in its own shape.
 *
 * <p>Every form first adds a scaled low-rank delta with
 * {@link org.almostrealism.algebra.MatrixFeatures#lowRankUpdate}, which is also how
 * {@link LoRALinear#mergeWeights()} merges a trained adapter:</p>
 * <ul>
 *   <li>LoRA: {@code V = W + (alpha / rank) * B A}, with the trained {@code A}
 *       ({@link #getDown() down}, {@code [rank, in]}) and {@code B} ({@link #getUp() up},
 *       {@code [out, rank]}).</li>
 *   <li>LoRA-XS: {@code V = W + (alpha / rank) * U M V^T}, with a trained square core {@code M}
 *       ({@link #getCore() core}, {@code [rank, rank]}) between the fixed bases {@code U}
 *       (held as the up projection) and {@code V^T} (held as the down projection).</li>
 * </ul>
 * <p>Then, when the adapter has magnitudes, {@code V} is decomposed into a direction and a
 * magnitude: with a {@link #getRowMagnitude() row magnitude} {@code r} ({@code out} values) every
 * row is rescaled, {@code V[i] = r[i] * V[i] / (||V[i]|| + eps)}; then with a
 * {@link #getColumnMagnitude() column magnitude} {@code c} ({@code in} values) every column is,
 * {@code V[:, j] = c[j] * V[:, j] / (||V[:, j]|| + eps)}. A row magnitude alone is DoRA over rows,
 * a column magnitude alone DoRA over columns, and both BoRA; each combines with LoRA-XS.
 * {@code eps} is {@value #EPSILON}.</p>
 *
 * <p>The factors belong to the caller (typically the adapter checkpoint's dictionary); this
 * adapter neither copies nor releases them. All arithmetic is one Producer graph evaluated on the
 * device.</p>
 */
public class LowRankAdapter implements LayerFeatures, VectorFeatures {

	/** Added to every norm a magnitude divides by, so that a zero row or column stays zero. */
	public static final double EPSILON = 1e-12;

	/**
	 * The forms of the LoRA family, each known by which of the optional factors it holds: a
	 * LoRA-XS core, a row magnitude and a column magnitude. Its {@link #getName() name} is the one
	 * adapter configurations use, such as {@code dora-rows-xs}.
	 */
	public enum Type {
		/** A low-rank delta {@code B A}. */
		LORA(false, false, false),
		/** A low-rank delta, then a magnitude per row. */
		DORA_ROWS(false, true, false),
		/** A low-rank delta, then a magnitude per column. */
		DORA_COLS(false, false, true),
		/** A low-rank delta, then a magnitude per row and per column. */
		BORA(false, true, true),
		/** A delta {@code U M V^T} with a trained core between fixed bases. */
		LORA_XS(true, false, false),
		/** A LoRA-XS delta, then a magnitude per row. */
		DORA_ROWS_XS(true, true, false),
		/** A LoRA-XS delta, then a magnitude per column. */
		DORA_COLS_XS(true, false, true),
		/** A LoRA-XS delta, then a magnitude per row and per column. */
		BORA_XS(true, true, true);

		/** Whether the form has a LoRA-XS core. */
		private final boolean core;

		/** Whether the form has a magnitude per row. */
		private final boolean rowMagnitude;

		/** Whether the form has a magnitude per column. */
		private final boolean columnMagnitude;

		/**
		 * Creates a form from the optional factors it holds.
		 *
		 * @param core            whether it has a LoRA-XS core
		 * @param rowMagnitude    whether it has a magnitude per row
		 * @param columnMagnitude whether it has a magnitude per column
		 */
		Type(boolean core, boolean rowMagnitude, boolean columnMagnitude) {
			this.core = core;
			this.rowMagnitude = rowMagnitude;
			this.columnMagnitude = columnMagnitude;
		}

		/**
		 * Returns whether the form has a LoRA-XS core between fixed bases.
		 *
		 * @return whether it has a core
		 */
		public boolean hasCore() { return core; }

		/**
		 * Returns whether the form rescales every row to a trained magnitude.
		 *
		 * @return whether it has a row magnitude
		 */
		public boolean hasRowMagnitude() { return rowMagnitude; }

		/**
		 * Returns whether the form rescales every column to a trained magnitude.
		 *
		 * @return whether it has a column magnitude
		 */
		public boolean hasColumnMagnitude() { return columnMagnitude; }

		/**
		 * Requires that this is not plain LoRA, which {@link LoRALinear} trains on the activations
		 * without forming the weight, as every other form is trained by {@link LoRAVariantLinear}.
		 *
		 * @return this form
		 * @throws IllegalArgumentException if this is plain LoRA
		 */
		public Type requireVariant() {
			if (this == LORA) {
				throw new IllegalArgumentException("Plain LoRA is trained by LoRALinear");
			}

			return this;
		}

		/**
		 * Returns the name adapter configurations use for the form, such as {@code dora-rows-xs}.
		 *
		 * @return the name
		 */
		public String getName() { return name().toLowerCase(Locale.ROOT).replace('_', '-'); }

		/**
		 * Returns the form of the given name, as {@link #getName()} reports it.
		 *
		 * @param name the name
		 * @return the form
		 * @throws IllegalArgumentException if no form has the name
		 */
		public static Type forName(String name) {
			for (Type type : values()) {
				if (type.getName().equals(name)) return type;
			}

			throw new IllegalArgumentException("Unknown adapter type " + name + "; expected one of "
					+ Arrays.stream(values()).map(Type::getName).toList());
		}

		/**
		 * Returns the form holding exactly the given optional factors.
		 *
		 * @param core            whether it has a LoRA-XS core
		 * @param rowMagnitude    whether it has a magnitude per row
		 * @param columnMagnitude whether it has a magnitude per column
		 * @return the form
		 */
		public static Type of(boolean core, boolean rowMagnitude, boolean columnMagnitude) {
			for (Type type : values()) {
				if (type.core == core && type.rowMagnitude == rowMagnitude
						&& type.columnMagnitude == columnMagnitude) {
					return type;
				}
			}

			throw new IllegalStateException("Every combination of factors is a form");
		}
	}

	/** The down projection {@code A}, or the transposed basis {@code V^T}, of shape {@code [rank, in]}. */
	private final PackedCollection down;

	/** The up projection {@code B}, or the basis {@code U}, of shape {@code [out, rank]}. */
	private final PackedCollection up;

	/** The LoRA-XS core {@code M}, of shape {@code [rank, rank]}, or {@code null}. */
	private final PackedCollection core;

	/** The magnitude of every row, of {@code out} values, or {@code null}. */
	private final PackedCollection rowMagnitude;

	/** The magnitude of every column, of {@code in} values, or {@code null}. */
	private final PackedCollection columnMagnitude;

	/** The scaling numerator; the delta is scaled by {@code alpha / rank}. */
	private final double alpha;

	/**
	 * Creates an adapter, whose {@link Type} follows from the factors given.
	 *
	 * @param down            the down projection {@code A} or transposed basis {@code V^T}, {@code [rank, in]}
	 * @param up              the up projection {@code B} or basis {@code U}, {@code [out, rank]}
	 * @param core            the LoRA-XS core {@code M}, {@code [rank, rank]}, or {@code null}
	 * @param rowMagnitude    the magnitude of every row, {@code out} values, or {@code null}
	 * @param columnMagnitude the magnitude of every column, {@code in} values, or {@code null}
	 * @param alpha           the scaling numerator
	 * @throws IllegalArgumentException if a projection is missing or the factors' shapes disagree
	 */
	public LowRankAdapter(PackedCollection down, PackedCollection up, PackedCollection core,
						  PackedCollection rowMagnitude, PackedCollection columnMagnitude, double alpha) {
		if (down == null || up == null) {
			throw new IllegalArgumentException("A low-rank adapter needs both its down and up projections");
		}

		if (down.getShape().getDimensions() != 2 || up.getShape().getDimensions() != 2) {
			throw new IllegalArgumentException("The down " + down.getShape() + " and up " + up.getShape()
					+ " projections must be matrices");
		}

		int rank = down.getShape().length(0);
		if (up.getShape().length(1) != rank) {
			throw new IllegalArgumentException("The up projection " + up.getShape()
					+ " does not have the down projection's rank " + rank);
		}

		if (core != null && core.getShape().getTotalSize() != rank * rank) {
			throw new IllegalArgumentException("The core " + core.getShape() + " is not " + rank + " x " + rank);
		}

		requireSize("row magnitude", rowMagnitude, up.getShape().length(0));
		requireSize("column magnitude", columnMagnitude, down.getShape().length(1));

		this.down = down;
		this.up = up;
		this.core = core;
		this.rowMagnitude = rowMagnitude;
		this.columnMagnitude = columnMagnitude;
		this.alpha = alpha;
	}

	/**
	 * Returns the form of this adapter.
	 *
	 * @return the type
	 */
	public Type getType() {
		return Type.of(core != null, rowMagnitude != null, columnMagnitude != null);
	}

	/**
	 * Returns the rank of the low-rank delta.
	 *
	 * @return the rank
	 */
	public int getRank() { return down.getShape().length(0); }

	/**
	 * Returns the scaling numerator; the delta is scaled by {@code alpha / rank}.
	 *
	 * @return alpha
	 */
	public double getAlpha() { return alpha; }

	/**
	 * Returns the down projection {@code A}, or the transposed basis {@code V^T} of LoRA-XS.
	 *
	 * @return the down projection, {@code [rank, in]}
	 */
	public PackedCollection getDown() { return down; }

	/**
	 * Returns the up projection {@code B}, or the basis {@code U} of LoRA-XS.
	 *
	 * @return the up projection, {@code [out, rank]}
	 */
	public PackedCollection getUp() { return up; }

	/**
	 * Returns the LoRA-XS core {@code M}.
	 *
	 * @return the core, or {@code null} for the forms without one
	 */
	public PackedCollection getCore() { return core; }

	/**
	 * Returns the magnitude of every row.
	 *
	 * @return the row magnitude, or {@code null}
	 */
	public PackedCollection getRowMagnitude() { return rowMagnitude; }

	/**
	 * Returns the magnitude of every column.
	 *
	 * @return the column magnitude, or {@code null}
	 */
	public PackedCollection getColumnMagnitude() { return columnMagnitude; }

	/**
	 * Returns the weight adapted by this adapter as a new collection the caller owns: the value of
	 * {@link #adapt(CollectionProducer)}, for deploying a trained adapter when weights are loaded.
	 * The given weight is not modified.
	 *
	 * @param weight the weight to adapt, as for {@link #adapt(CollectionProducer)}
	 * @return the adapted weight, in the weight's shape
	 * @throws IllegalArgumentException if the weight's shape does not match the factors
	 */
	public PackedCollection adapt(PackedCollection weight) {
		return adapt(cp(weight)).evaluate();
	}

	/**
	 * Returns the adapted weight, in the weight's shape: {@link #directed(CollectionProducer) the
	 * direction}, with its rows and then its columns rescaled to the magnitudes this adapter has.
	 * The factors are read when the producer is evaluated, so a graph built from it follows them as
	 * they train.
	 *
	 * @param weight the weight to adapt, {@code [out, in]} or of more dimensions whose first is
	 *               {@code out} and whose others span {@code in} values
	 * @return a producer of the adapted weight
	 * @throws IllegalArgumentException if the weight's shape does not match the factors
	 */
	public CollectionProducer adapt(CollectionProducer weight) {
		TraversalPolicy shape = shape(weight);
		int out = getOutputSize();
		int in = getInputSize();
		if (shape.getDimensions() < 2 || shape.length(0) != out || shape.getTotalSize() != (long) out * in) {
			throw new IllegalArgumentException("Cannot adapt a weight of shape " + shape + " with factors for ["
					+ out + ", " + in + "]");
		}

		CollectionProducer adapted = rowScaled(directed(weight));
		if (columnMagnitude != null) {
			adapted = scaledRows(columns(adapted), columnMagnitude).transpose();
		}

		return adapted.reshape(shape);
	}

	/**
	 * Returns the number of rows of the weight this adapter adapts.
	 *
	 * @return {@code out}
	 */
	public int getOutputSize() { return up.getShape().length(0); }

	/**
	 * Returns the number of columns of the weight this adapter adapts.
	 *
	 * @return {@code in}
	 */
	public int getInputSize() { return down.getShape().length(1); }

	/**
	 * Returns the weight with the scaled low-rank delta added and no magnitude applied:
	 * {@code W + (alpha / rank) * up' @ down}, where {@code up'} is the up projection, or for
	 * LoRA-XS the basis {@code U} times the core.
	 *
	 * @param weight the weight to adapt, of {@code out * in} values
	 * @return a producer of the {@code [out, in]} direction
	 */
	protected CollectionProducer directed(CollectionProducer weight) {
		int out = getOutputSize();
		int in = getInputSize();
		int rank = getRank();
		CollectionProducer effectiveUp = core == null ? cp(up)
				: matmul(cp(up), cp(core).reshape(shape(rank, rank)));
		return lowRankUpdate(weight.reshape(shape(out, in)), effectiveUp, cp(down), alpha / rank)
				.reshape(shape(out, in));
	}

	/**
	 * Returns the norm of every row of the {@link #directed(CollectionProducer) direction}, plus
	 * {@link #EPSILON}, which is what the row magnitude divides by: a row magnitude holding these
	 * values leaves the rows as they are.
	 *
	 * @param weight the weight to adapt, of {@code out * in} values
	 * @return a producer of the {@code out} row divisors
	 */
	public CollectionProducer rowDivisors(CollectionProducer weight) {
		return divisors(directed(weight)).reshape(shape(getOutputSize()));
	}

	/**
	 * Returns the norm of every column of the direction after its rows are rescaled, plus
	 * {@link #EPSILON}, which is what the column magnitude divides by: a column magnitude holding
	 * these values leaves the columns as they are.
	 *
	 * @param weight the weight to adapt, of {@code out * in} values
	 * @return a producer of the {@code in} column divisors
	 */
	public CollectionProducer columnDivisors(CollectionProducer weight) {
		return divisors(columns(rowScaled(directed(weight)))).reshape(shape(getInputSize()));
	}

	/**
	 * Returns the columns of a matrix of the adapted weight's size as the rows of a matrix.
	 *
	 * @param matrix the {@code [out, in]} matrix
	 * @return the {@code [in, out]} transpose
	 */
	private CollectionProducer columns(CollectionProducer matrix) {
		return matrix.transpose().reshape(shape(getInputSize(), getOutputSize()));
	}

	/**
	 * Rescales the rows of a matrix to the row magnitude, when this adapter has one.
	 *
	 * @param matrix the {@code [out, in]} matrix
	 * @return the rescaled matrix, or {@code matrix} when there is no row magnitude
	 */
	protected CollectionProducer rowScaled(CollectionProducer matrix) {
		return rowMagnitude == null ? matrix : scaledRows(matrix, rowMagnitude);
	}

	/**
	 * Rescales every row of a matrix to the given magnitude:
	 * {@code M[i] * m[i] / (||M[i]|| + eps)}.
	 *
	 * @param matrix     the matrix, {@code [rows, columns]}
	 * @param magnitudes the magnitude of every row, {@code rows} values
	 * @return the producer of the rescaled matrix
	 */
	protected CollectionProducer scaledRows(CollectionProducer matrix, PackedCollection magnitudes) {
		int rows = shape(matrix).length(0);
		return scale(matrix, cp(magnitudes).reshape(shape(rows, 1)).traverse(1)
				.divide(divisors(matrix)));
	}

	/**
	 * Returns what a magnitude divides every row of a matrix by: the row's norm plus
	 * {@link #EPSILON}.
	 *
	 * @param matrix the matrix, {@code [rows, columns]}
	 * @return the producer of one divisor per row
	 */
	private CollectionProducer divisors(CollectionProducer matrix) {
		return length(matrix).add(c(EPSILON));
	}

	/**
	 * Checks that an optional vector has the given number of values.
	 *
	 * @param name   the vector's name, for the message
	 * @param vector the vector, or {@code null}
	 * @param size   the required number of values
	 * @throws IllegalArgumentException if the vector is present and of another size
	 */
	private void requireSize(String name, PackedCollection vector, int size) {
		if (vector != null && vector.getShape().getTotalSize() != size) {
			throw new IllegalArgumentException("The " + name + " " + vector.getShape() + " does not have "
					+ size + " values");
		}
	}
}
