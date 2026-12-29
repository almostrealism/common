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

package org.almostrealism.stats;

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.Random;

/**
 * The leading principal components of a set of row vectors: the directions along
 * which the rows vary most, found from the rows' covariance, together with the
 * mean the rows are centred on. Projecting rows onto these directions gives the
 * linear low-dimensional view of the data that keeps as much of its variance as
 * any linear view can, which is the usual way to place high-dimensional vectors
 * in two or three dimensions for display.
 *
 * <h2>Method</h2>
 * <p>For {@code n} rows of {@code d} values the covariance is the {@code (d, d)}
 * product of the centred rows with themselves, divided by {@code n}. Each
 * component is the dominant eigenvector of that matrix, found by
 * <em>repeated squaring</em>: the matrix is squared {@link #DEFAULT_SQUARINGS}
 * times (raising it to the power {@code 2^squarings}), rescaled to unit
 * Frobenius norm after every product so that its values stay finite in single
 * precision, and then applied to a fixed starting vector. The result is
 * normalised to unit length. Its variance is the mean squared length of the
 * centred rows' projections onto it, {@code |Xv|^2 / n}.</p>
 *
 * <p>Before the next component is found, the component is removed from the
 * centred rows themselves ({@code X - (Xv) v'}) and the covariance is recomputed
 * from what remains, rather than subtracting {@code lambda v v'} from the
 * covariance. The covariance of the remaining rows is a Gram matrix, so it stays
 * positive semi-definite, and its rounding error scales with the variance that
 * is left rather than with the variance already removed. Subtracting from the
 * covariance instead leaves a residual of the size of the first variance times
 * the first component's error, which in single precision can have negative
 * eigenvalues larger than the remaining variance when the variances differ by
 * several orders of magnitude; squaring then picks the largest of those by
 * magnitude, and the component reported would be a direction of negative
 * "variance".</p>
 *
 * <p>Every step is a {@link CollectionProducer} computation; Java only orders
 * the steps (one evaluation per squaring and per component), so the work runs
 * wherever the framework compiles it. The starting vector comes from a fixed
 * seed, so fitting the same rows always gives the same components, signs
 * included.</p>
 *
 * <p>The mean, components and variances belong to this object and are released
 * by {@link #destroy()}; every intermediate of the fit is released as soon as
 * the next step no longer needs it.</p>
 *
 * <h2>Accuracy</h2>
 * <ul>
 *   <li>Squaring converges with the ratio {@code (lambda2/lambda1)^(2^squarings)};
 *       when two variances are nearly equal, the component found is some unit
 *       direction within their shared plane, and the next one is the rest of that
 *       plane. The projection is then still a faithful view of the plane, rotated
 *       arbitrarily within it.</li>
 *   <li>Components are found one after another, so small errors in the first are
 *       inherited by the ones after it; they are orthogonal only to within that
 *       error.</li>
 *   <li>A component of the data with no remaining variance (fewer distinct rows
 *       than components requested) comes out as the zero vector, so every
 *       projection onto it is zero rather than undefined.</li>
 *   <li>The sign of a component is arbitrary in the mathematics; here it is fixed
 *       by the seed, so it is stable for a fixed input but may flip when the
 *       input changes.</li>
 * </ul>
 */
public class PrincipalComponents implements MatrixFeatures, Destroyable {
	/** Number of squarings applied to the covariance for each component. */
	public static final int DEFAULT_SQUARINGS = 8;

	/** Seed of the fixed starting vector, so a fit is reproducible. */
	private static final long SEED = 0x5eedL;

	/** Added to every norm a value is divided by, so a zero matrix or vector stays zero. */
	private static final double EPSILON = 1e-20;

	/** The mean of the fitted rows, shape {@code (d)}. */
	@Owned
	private PackedCollection mean;

	/** The unit components, one per row, shape {@code (k, d)}. */
	@Owned
	private PackedCollection components;

	/** The variance of the fitted rows along each component, shape {@code (k)}. */
	@Owned
	private PackedCollection variances;

	/**
	 * Finds the leading {@code count} principal components of the given rows with
	 * {@link #DEFAULT_SQUARINGS} squarings per component.
	 *
	 * @param rows  the rows, shape {@code (n, d)} with {@code n >= 1}
	 * @param count the number of components to find, at most {@code d}
	 */
	public PrincipalComponents(PackedCollection rows, int count) {
		this(rows, count, DEFAULT_SQUARINGS);
	}

	/**
	 * Finds the leading {@code count} principal components of the given rows. Every
	 * intermediate the fit creates is released before this returns; if the fit
	 * throws, the mean, components and variances already created are released
	 * too. The rows are neither changed nor released.
	 *
	 * @param rows      the rows, shape {@code (n, d)} with {@code n >= 1}
	 * @param count     the number of components to find, at most {@code d}
	 * @param squarings the number of times the covariance is squared per component,
	 *                  at least one
	 * @throws IllegalArgumentException if the rows are not two-dimensional,
	 *                                  {@code count} is not between 1 and {@code d},
	 *                                  or {@code squarings} is less than one
	 */
	public PrincipalComponents(PackedCollection rows, int count, int squarings) {
		if (rows.getShape().getDimensions() != 2) {
			throw new IllegalArgumentException("Rows must be (n, d), not " + rows.getShape());
		}

		int n = rows.getShape().length(0);
		int d = rows.getShape().length(1);
		if (n < 1 || count < 1 || count > d) {
			throw new IllegalArgumentException("Cannot find " + count + " components of " + rows.getShape());
		}

		if (squarings < 1) {
			throw new IllegalArgumentException("At least one squaring is needed, not " + squarings);
		}

		PackedCollection start = null;
		PackedCollection centered = null;

		try {
			this.mean = cp(rows).transpose().sum(1).divide(n).reshape(shape(d)).evaluate();
			this.components = new PackedCollection(shape(count, d));
			this.variances = new PackedCollection(shape(count));

			start = startingVector(d);
			centered = cp(rows).subtract(cp(mean).reshape(shape(1, d)).repeat(0, n)
					.reshape(shape(n, d))).evaluate();

			for (int c = 0; c < count; c++) {
				PackedCollection covariance = null;
				PackedCollection component = null;
				PackedCollection coordinates = null;
				PackedCollection variance = null;

				try {
					covariance = covariance(centered);
					component = dominantDirection(covariance, start, squarings);
					coordinates = matmul(matrix(centered), cp(component).reshape(shape(d, 1))).evaluate();
					variance = cp(coordinates).reshape(shape(n)).sq().sum().divide(n).evaluate();
					components.setFrom(c * d, component, 0, d);
					variances.setFrom(c, variance, 0, 1);

					PackedCollection deflated = matrix(centered)
							.subtract(matmul(cp(coordinates), cp(component).reshape(shape(1, d)))).evaluate();
					centered.destroy();
					centered = deflated;
				} finally {
					if (covariance != null) covariance.destroy();
					if (component != null) component.destroy();
					if (coordinates != null) coordinates.destroy();
					if (variance != null) variance.destroy();
				}
			}
		} catch (RuntimeException | Error e) {
			// The caller never receives this object, so it releases what it owns here
			Try.runAfterFailure(e, this::destroy);
			throw e;
		} finally {
			if (start != null) start.destroy();
			if (centered != null) centered.destroy();
		}
	}

	/**
	 * Returns the mean of the fitted rows.
	 *
	 * @return the mean, shape {@code (d)}
	 */
	public PackedCollection getMean() { return mean; }

	/**
	 * Returns the components, strongest first.
	 *
	 * @return the unit components, one per row, shape {@code (k, d)}
	 */
	public PackedCollection getComponents() { return components; }

	/**
	 * Returns the variance of the fitted rows along each component, strongest first.
	 *
	 * @return the variances, shape {@code (k)}
	 */
	public PackedCollection getVariances() { return variances; }

	/**
	 * Returns the number of components.
	 *
	 * @return {@code k}
	 */
	public int getCount() { return components.getShape().length(0); }

	/**
	 * Projects rows onto the components: each row is centred on the fitted mean
	 * and its coordinate along each component is its dot product with it.
	 *
	 * @param rows the rows to project, shape {@code (m, d)}
	 * @return the coordinates, shape {@code (m, k)}
	 */
	public CollectionProducer project(Producer<PackedCollection> rows) {
		int m = shape(rows).length(0);
		int d = mean.getShape().length(0);
		CollectionProducer centered = c(rows).subtract(cp(mean).reshape(shape(1, d)).repeat(0, m)
				.reshape(shape(m, d)));
		return matmul(centered, cp(components).transpose());
	}

	/**
	 * Computes the covariance of rows that are already centred on their mean.
	 *
	 * @param centered the centred rows, shape {@code (n, d)}
	 * @return the covariance, shape {@code (d, d)}
	 */
	private PackedCollection covariance(PackedCollection centered) {
		int n = centered.getShape().length(0);
		int d = centered.getShape().length(1);
		return matmul(matrix(centered).transpose(), matrix(centered)).divide(n).reshape(shape(d, d)).evaluate();
	}

	/**
	 * Returns a two-dimensional collection as an {@code (n, d)} matrix traversed
	 * from its first axis. A collection evaluated from a computation can carry a
	 * deeper traversal axis, which {@code transpose} would otherwise apply to.
	 *
	 * @param matrix the collection, shape {@code (n, d)}
	 * @return the matrix
	 */
	private CollectionProducer matrix(PackedCollection matrix) {
		return cp(matrix).reshape(shape(matrix.getShape().length(0), matrix.getShape().length(1)));
	}

	/**
	 * Finds the dominant eigenvector of a symmetric positive semi-definite matrix
	 * by repeated squaring, as described on this class.
	 *
	 * @param matrix    the matrix, shape {@code (d, d)}
	 * @param start     the fixed starting vector, shape {@code (d)}
	 * @param squarings the number of squarings
	 * @return the unit eigenvector, or zero when the matrix is zero, shape {@code (d)}
	 */
	private PackedCollection dominantDirection(PackedCollection matrix, PackedCollection start, int squarings) {
		int d = start.getShape().length(0);
		PackedCollection power = unitFrobenius(cp(matrix), d).evaluate();

		try {
			for (int s = 0; s < squarings; s++) {
				PackedCollection squared = unitFrobenius(matmul(cp(power), cp(power)), d).evaluate();
				power.destroy();
				power = squared;
			}

			CollectionProducer direction = matmul(cp(power), cp(start).reshape(shape(d, 1))).reshape(shape(d));
			return direction.divide(direction.magnitude().add(EPSILON)).evaluate();
		} finally {
			power.destroy();
		}
	}

	/**
	 * Scales a square matrix to unit Frobenius norm (or leaves a zero matrix zero).
	 *
	 * @param matrix the matrix
	 * @param d      the number of rows and columns of the matrix
	 * @return the scaled matrix, shape {@code (d, d)}
	 */
	private CollectionProducer unitFrobenius(CollectionProducer matrix, int d) {
		CollectionProducer square = matrix.reshape(shape(d, d));
		return square.divide(square.reshape(shape(d * d)).magnitude().add(EPSILON));
	}

	/**
	 * Returns the fixed starting vector of the squaring: Gaussian values from a
	 * fixed seed, so that it is almost surely not orthogonal to the dominant
	 * eigenvector and a fit is reproducible.
	 *
	 * @param d the length of the vector
	 * @return the starting vector, shape {@code (d)}
	 */
	private PackedCollection startingVector(int d) {
		return randn(shape(d), new Random(SEED)).evaluate();
	}
}
