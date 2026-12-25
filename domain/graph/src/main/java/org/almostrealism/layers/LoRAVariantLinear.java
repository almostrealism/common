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

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.relation.Factor;
import io.almostrealism.uml.Named;
import org.almostrealism.algebra.VectorFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

/**
 * A linear layer whose frozen base weight {@code W} ({@code [out, in]}) is adapted by one of the
 * {@link LoRAVariant} forms of the LoRA family, for training: DoRA over rows or columns, BoRA, or
 * LoRA-XS (alone or with magnitudes).
 *
 * <p>The adapted weight is built in the computation graph on every forward pass, in the factor
 * layout an adapter checkpoint holds:</p>
 * <ol>
 *   <li>{@code V = W + (alpha / rank) * up' @ down}, where {@code down} is {@code [rank, in]}, and
 *       {@code up'} is the trained up projection {@code [out, rank]} or, for LoRA-XS, the fixed basis
 *       {@code U} times the trained core {@code M} ({@code [rank, rank]}), with {@code down} the fixed
 *       basis {@code V^T}.</li>
 *   <li>With a row magnitude {@code r} ({@code out} values), every row is rescaled:
 *       {@code V[i] = r[i] * V[i] / (||V[i]|| + eps)}.</li>
 *   <li>Then with a column magnitude {@code c} ({@code in} values), every column is:
 *       {@code V[:, j] = c[j] * V[:, j] / (||V[:, j]|| + eps)}.</li>
 * </ol>
 * <p>and the output is {@code V @ x + bias}, with the base bias, which is not adapted.
 * {@code eps} is {@value #EPSILON}.</p>
 *
 * <p>At initialization the layer computes what the base layer computes: the delta is exactly zero
 * (the up projection, or the LoRA-XS core, starts at zero), and each magnitude starts at the norm
 * the forward pass divides it by, computed by the same graph, so every rescaling factor is one.
 * The forms without a column magnitude reproduce the base output bit for bit; a column norm
 * recomputed inside the forward kernel may round differently, by a unit in its last place, which
 * moves the output by a few units of single-precision rounding.</p>
 *
 * <p>Only the adapter's own factors are among this layer's {@link #getWeights() weights}: the down
 * and up projections (or the core alone, for LoRA-XS) and the magnitudes. Its backward pass forms
 * no gradient for the base weight, bias or the fixed LoRA-XS bases. The base weight and bias are
 * shared with the caller by reference: the layer never copies them, never releases them, and does
 * not freeze them; a model that owns the base {@link org.almostrealism.model.Model#freeze(
 * java.util.Collection) freezes} it, as with {@link LoRALinear}.</p>
 *
 * @see LoRAVariant
 * @see LoRAVariantProjectionFactory
 * @see LoRALinear
 */
public class LoRAVariantLinear implements CellularLayer, Learning, Named, LayerFeatures, VectorFeatures {

	/** Added to every norm a magnitude divides by, so that a zero row or column stays zero. */
	public static final double EPSILON = 1e-12;

	/** Random source for the initial down projection and the default LoRA-XS bases. */
	private static final Random random = new Random(42);

	/** The human-readable name of this layer. */
	private final String name;

	/** The form of the adapter. */
	private final LoRAVariant variant;

	/** The shape of data arriving at this layer's forward cell. */
	private final TraversalPolicy inputShape;

	/** The shape produced by this layer's forward cell. */
	private final TraversalPolicy outputShape;

	/** The rank of the low-rank delta. */
	private final int rank;

	/** The scaling numerator; the delta is scaled by {@code alpha / rank}. */
	private final double alpha;

	/** The frozen base weight, {@code [out, in]}, shared with the caller. */
	private final PackedCollection baseWeights;

	/** The frozen base bias, {@code [out]}, shared with the caller, or {@code null}. */
	private final PackedCollection baseBias;

	/** The down projection {@code A}, or the fixed LoRA-XS basis {@code V^T}, {@code [rank, in]}. */
	private final PackedCollection down;

	/** The up projection {@code B}, or the fixed LoRA-XS basis {@code U}, {@code [out, rank]}. */
	private final PackedCollection up;

	/** The trained LoRA-XS core {@code M}, {@code [rank, rank]}, or {@code null}. */
	private final PackedCollection core;

	/** The trained magnitude of every row, {@code out} values, or {@code null}. */
	private final PackedCollection rowMagnitude;

	/** The trained magnitude of every column, {@code in} values, or {@code null}. */
	private final PackedCollection columnMagnitude;

	/** The layer that backs the forward and backward cells. */
	private final CellularLayer delegate;

	/**
	 * Creates an adapted linear layer with freshly initialized factors and, for the LoRA-XS forms,
	 * random fixed bases.
	 *
	 * @param inputShape shape of the input (the last dimension is the input size)
	 * @param baseWeights the frozen base weight, {@code [out, in]}
	 * @param baseBias the frozen base bias, {@code [out]}, or {@code null}
	 * @param variant the form of the adapter
	 * @param rank the rank of the delta
	 * @param alpha the scaling numerator; the delta is scaled by {@code alpha / rank}
	 */
	public LoRAVariantLinear(TraversalPolicy inputShape, PackedCollection baseWeights,
							 PackedCollection baseBias, LoRAVariant variant, int rank, double alpha) {
		this(inputShape, baseWeights, baseBias, variant, rank, alpha, null, null);
	}

	/**
	 * Creates an adapted linear layer with freshly initialized trained factors.
	 *
	 * <p>For the LoRA-XS forms the fixed bases may be supplied; LoRA-XS takes them from the truncated
	 * singular value decomposition of the base weight ({@code U} the leading left singular vectors,
	 * {@code V^T} the leading right ones). Supplied bases remain the caller's: the layer copies them
	 * into bases of its own, and never trains or releases the caller's. When they are not supplied,
	 * random Gaussian bases are created. Either way the layer owns its bases.</p>
	 *
	 * @param inputShape shape of the input (the last dimension is the input size)
	 * @param baseWeights the frozen base weight, {@code [out, in]}
	 * @param baseBias the frozen base bias, {@code [out]}, or {@code null}
	 * @param variant the form of the adapter
	 * @param rank the rank of the delta
	 * @param alpha the scaling numerator; the delta is scaled by {@code alpha / rank}
	 * @param downBasis the fixed basis {@code V^T}, {@code [rank, in]}, or {@code null}
	 * @param upBasis the fixed basis {@code U}, {@code [out, rank]}, or {@code null}
	 * @throws IllegalArgumentException if the base weight is not a matrix, the rank is not positive,
	 *         bases are given to a form without a core, or their shapes do not match
	 */
	public LoRAVariantLinear(TraversalPolicy inputShape, PackedCollection baseWeights,
							 PackedCollection baseBias, LoRAVariant variant, int rank, double alpha,
							 PackedCollection downBasis, PackedCollection upBasis) {
		if (baseWeights.getShape().getDimensions() != 2) {
			throw new IllegalArgumentException("Base weights must be 2D [outputSize, inputSize]");
		}

		if (rank < 1) {
			throw new IllegalArgumentException("The rank must be positive, was " + rank);
		}

		int out = baseWeights.getShape().length(0);
		int in = baseWeights.getShape().length(1);

		if ((downBasis != null || upBasis != null) && !variant.hasCore()) {
			throw new IllegalArgumentException(variant + " trains both projections and takes no fixed bases");
		}

		if (downBasis != null) Shape.requireShape("LoRA-XS down basis", downBasis, shape(rank, in));
		if (upBasis != null) Shape.requireShape("LoRA-XS up basis", upBasis, shape(out, rank));

		this.name = "LoRAVariantLinear[" + variant + ", " + in + "->" + out + ", r=" + rank + "]";
		this.variant = variant;
		this.inputShape = inputShape;
		this.outputShape = inputShape.replaceDimension(inputShape.getDimensions() - 1, out);
		this.rank = rank;
		this.alpha = alpha;
		this.baseWeights = baseWeights;
		this.baseBias = baseBias;

		this.down = initialized(shape(rank, in), downBasis != null ? cp(downBasis)
				: gaussian(shape(rank, in), 1.0 / Math.sqrt(in)));

		if (!variant.hasCore()) {
			this.up = new PackedCollection(shape(out, rank));
			this.core = null;
		} else {
			this.up = initialized(shape(out, rank), upBasis != null ? cp(upBasis)
					: gaussian(shape(out, rank), 1.0 / Math.sqrt(rank)));
			this.core = new PackedCollection(shape(rank, rank));
		}

		this.rowMagnitude = variant.hasRowMagnitude() ? new PackedCollection(shape(out)) : null;
		this.columnMagnitude = variant.hasColumnMagnitude() ? new PackedCollection(shape(in)) : null;
		initializeMagnitudes();

		Factor<PackedCollection> operator = denseOperator(inputShape, baseWeights.getShape(),
				adaptedWeight(), baseBias);
		this.delegate = layer(name, inputShape.traverseEach(), outputShape.traverseEach(),
				operator, getWeights());
	}

	/**
	 * Fills each magnitude with the norm the forward pass divides it by, computed from the
	 * initial factors by the same graph, so that the initial layer reproduces the base layer.
	 * The row magnitude is set first, because the column norms are taken after the rows are
	 * rescaled.
	 */
	private void initializeMagnitudes() {
		int out = baseWeights.getShape().length(0);
		int in = baseWeights.getShape().length(1);

		if (rowMagnitude != null) {
			length(directedWeight()).reshape(shape(out)).into(rowMagnitude).evaluate();
		}

		if (columnMagnitude != null) {
			length(transposed(rowScaled(directedWeight()))).reshape(shape(in)).into(columnMagnitude).evaluate();
		}
	}

	/**
	 * Gaussian values with the given standard deviation, drawn from this class's random source.
	 *
	 * @param shape the shape of the values
	 * @param std the standard deviation
	 * @return a producer of the values
	 */
	private CollectionProducer gaussian(TraversalPolicy shape, double std) {
		return randn(shape, random).multiply(c(std));
	}

	/**
	 * Creates a collection, owned by this layer, holding the given values.
	 *
	 * @param shape the shape of the collection
	 * @param values a producer of the initial values
	 * @return the new collection
	 */
	private PackedCollection initialized(TraversalPolicy shape, CollectionProducer values) {
		PackedCollection collection = new PackedCollection(shape);
		values.into(collection).evaluate();
		return collection;
	}

	/**
	 * The weight before any magnitude is applied: {@code W + (alpha / rank) * up' @ down}.
	 *
	 * @return a producer of the {@code [out, in]} weight
	 */
	protected CollectionProducer directedWeight() {
		CollectionProducer effectiveUp = core == null ? cp(up) : matmul(cp(up), cp(core));
		return cp(baseWeights).add(matmul(effectiveUp, cp(down)).multiply(c(alpha / rank)));
	}

	/**
	 * The adapted weight: {@link #directedWeight()} with its rows and then its columns rescaled to
	 * the trained magnitudes, as the form requires.
	 *
	 * @return a producer of the {@code [out, in]} adapted weight
	 */
	public CollectionProducer adaptedWeight() {
		CollectionProducer weight = rowScaled(directedWeight());
		if (columnMagnitude == null) return weight;

		return transposed(scaledRows(transposed(weight), columnMagnitude));
	}

	/**
	 * Rescales the rows of a weight to the row magnitude, when the form has one.
	 *
	 * @param weight the {@code [out, in]} weight
	 * @return the rescaled weight, or {@code weight} for a form without a row magnitude
	 */
	private CollectionProducer rowScaled(CollectionProducer weight) {
		return rowMagnitude == null ? weight : scaledRows(weight, rowMagnitude);
	}

	/**
	 * Rescales every row of a matrix to the given magnitude: {@code M[i] * m[i] / (||M[i]|| + eps)}.
	 *
	 * @param matrix the matrix, {@code [rows, columns]}
	 * @param magnitudes the magnitude of every row, {@code rows} values
	 * @return the producer of the rescaled matrix
	 */
	private CollectionProducer scaledRows(CollectionProducer matrix, PackedCollection magnitudes) {
		int rows = shape(matrix).length(0);
		return scale(matrix, cp(magnitudes).reshape(shape(rows, 1)).traverse(1)
				.divide(length(matrix).add(c(EPSILON))));
	}

	/**
	 * The transpose of a matrix, as a matrix of the swapped shape.
	 *
	 * @param matrix the matrix, {@code [rows, columns]}
	 * @return the {@code [columns, rows]} transpose
	 */
	private CollectionProducer transposed(CollectionProducer matrix) {
		TraversalPolicy shape = shape(matrix);
		int rows = shape.length(0);
		int columns = shape.length(1);
		return matrix.reshape(shape(rows, columns)).transpose().reshape(shape(columns, rows));
	}

	/**
	 * Evaluates the adapted weight into a new collection the caller owns, for deployment as a
	 * plain dense layer once training is done.
	 *
	 * @return the {@code [out, in]} adapted weight
	 */
	public PackedCollection mergeWeights() {
		return adaptedWeight().evaluate();
	}

	@Override
	public String getName() { return name; }

	@Override
	public TraversalPolicy getInputShape() { return inputShape.traverseEach(); }

	@Override
	public TraversalPolicy getOutputShape() { return outputShape.traverseEach(); }

	/**
	 * Returns the adapter's trained factors only: the down and up projections (or, for LoRA-XS, the
	 * core alone), then the row and column magnitudes the form has. The base weight, bias and fixed
	 * bases are never among them.
	 *
	 * @return the trainable factors
	 */
	@Override
	public List<PackedCollection> getWeights() {
		List<PackedCollection> weights = new ArrayList<>();
		if (core == null) {
			weights.add(down);
			weights.add(up);
		} else {
			weights.add(core);
		}

		if (rowMagnitude != null) weights.add(rowMagnitude);
		if (columnMagnitude != null) weights.add(columnMagnitude);
		return weights;
	}

	/**
	 * Returns the form of the adapter.
	 *
	 * @return the variant
	 */
	public LoRAVariant getVariant() { return variant; }

	/**
	 * Returns the rank of the delta.
	 *
	 * @return the rank
	 */
	public int getRank() { return rank; }

	/**
	 * Returns the scaling numerator; the delta is scaled by {@code alpha / rank}.
	 *
	 * @return alpha
	 */
	public double getAlpha() { return alpha; }

	/**
	 * Returns the frozen base weight, which is the caller's.
	 *
	 * @return the base weight
	 */
	public PackedCollection getBaseWeights() { return baseWeights; }

	/**
	 * Returns the frozen base bias, which is the caller's.
	 *
	 * @return the base bias, or {@code null}
	 */
	public PackedCollection getBaseBias() { return baseBias; }

	/**
	 * Returns the down projection {@code A}, or the fixed LoRA-XS basis {@code V^T}.
	 *
	 * @return the {@code [rank, in]} down projection
	 */
	public PackedCollection getDown() { return down; }

	/**
	 * Returns the up projection {@code B}, or the fixed LoRA-XS basis {@code U}.
	 *
	 * @return the {@code [out, rank]} up projection
	 */
	public PackedCollection getUp() { return up; }

	/**
	 * Returns the trained LoRA-XS core.
	 *
	 * @return the {@code [rank, rank]} core, or {@code null} for a form without one
	 */
	public PackedCollection getCore() { return core; }

	/**
	 * Returns the trained magnitude of every row.
	 *
	 * @return the row magnitude, or {@code null}
	 */
	public PackedCollection getRowMagnitude() { return rowMagnitude; }

	/**
	 * Returns the trained magnitude of every column.
	 *
	 * @return the column magnitude, or {@code null}
	 */
	public PackedCollection getColumnMagnitude() { return columnMagnitude; }

	@Override
	public Supplier<Runnable> setup() { return delegate.setup(); }

	@Override
	public Cell<PackedCollection> getForward() { return delegate.getForward(); }

	@Override
	public Cell<PackedCollection> getBackward() { return delegate.getBackward(); }

	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		if (delegate instanceof Learning) {
			((Learning) delegate).setParameterUpdate(update);
		}
	}

	@Override
	public void setComputeRequirements(List<ComputeRequirement> requirements) {
		delegate.setComputeRequirements(requirements);
	}

	@Override
	public String describe() {
		return name + " " + inputShape + "->" + outputShape;
	}

	/**
	 * Releases what this layer owns: its trained factors (held by the delegate as its weights) and,
	 * for the LoRA-XS forms, its fixed bases, which are not among the weights. The base weight and
	 * bias, and any bases the caller supplied, are the caller's and are left untouched.
	 */
	@Override
	public void destroy() {
		delegate.destroy();
		if (core != null) {
			down.destroy();
			up.destroy();
		}
	}
}
