/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.algebra.computations.SegmentedOuterProductComputation;
import org.almostrealism.algebra.computations.SegmentedWeightedSumComputation;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CompressedRowTraversalOrdering;
import org.almostrealism.collect.DelegatedCollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.SplitIndexTraversalOrdering;
import org.almostrealism.util.GradientTestFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Tests the reduced deltas of the product of a sparse matrix, read through a
 * {@link CompressedRowTraversalOrdering}, with a vector or a matrix: the gradient with respect to
 * the input is the transposed product {@code Aᵀ·g}, and the gradient with respect to the stored
 * entries is {@code g[row(k)] · x[column(k)]} for each entry {@code k}. Each is checked against
 * the dense reference and against central differences of the scalar loss {@code Σ g ⊙ (A·x)}, on
 * every available backend, and neither may form a Jacobian.
 *
 * <p>The fixed matrix is the {@code (4, 6)} matrix</p>
 * <pre>
 * [[-1,  0, 0,  2,  0, 0],
 *  [ 0,  0, 0,  0,  0, 0],
 *  [ 3, -4, 5,  6, -7, 0],
 *  [ 0,  0, 8,  0,  0, 0]]
 * </pre>
 * <p>stored as eight entries, with an empty row, an empty last column, a full row and a row whose
 * entries are stored out of column order. A second matrix has a long row and a long column.</p>
 */
public class CompressedRowDeltaTests extends TestSuiteBase
		implements MatrixFeatures, BackendTestFeatures, GradientTestFeatures {
	/** The row offsets of the fixed matrix. */
	private static final int[] OFFSETS = { 0, 2, 2, 7, 8 };

	/** The column of each entry of the fixed matrix. */
	private static final int[] COLUMNS = { 3, 0, 0, 1, 2, 3, 4, 2 };

	/** The step of the central differences; the loss is linear in each operand, so it is exact. */
	private static final double STEP = 0.5;

	/**
	 * A sparse matrix given by its host index structure and entries, with the dense reference
	 * computations its deltas are checked against.
	 */
	private class Sparse {
		/** The number of rows. */
		private final int rows;

		/** The number of columns. */
		private final int cols;

		/** The row offsets. */
		private final int[] offsets;

		/** The column of each entry. */
		private final int[] columns;

		/** The ordering of the matrix. */
		private final CompressedRowTraversalOrdering order;

		/**
		 * Creates the matrix.
		 *
		 * @param cols    the number of columns
		 * @param offsets the row offsets
		 * @param columns the column of each entry
		 */
		Sparse(int cols, int[] offsets, int[] columns) {
			this.rows = offsets.length - 1;
			this.cols = cols;
			this.offsets = offsets;
			this.columns = columns;
			this.order = CompressedRowTraversalOrdering.of(cols, offsets, columns);
		}

		/**
		 * Returns the matrix whose entries are the given values, read through the ordering.
		 *
		 * @param values the entries in physical order
		 * @return the sparse matrix
		 */
		PackedCollection matrix(PackedCollection values) {
			return new PackedCollection(shape(rows, cols), 0, values, 0, order);
		}

		/**
		 * Returns the row of each entry.
		 *
		 * @return the row of the entry at each physical position
		 */
		int[] entryRows() {
			int[] result = new int[columns.length];
			for (int i = 0; i < rows; i++) {
				for (int k = offsets[i]; k < offsets[i + 1]; k++) result[k] = i;
			}

			return result;
		}

		/**
		 * Returns {@code A·x} for {@code width} columns of {@code x}, as the dense reference.
		 *
		 * @param values the entries
		 * @param x      the input, {@code (cols, width)} row-major
		 * @param width  the number of columns of the input
		 * @return the product, {@code (rows, width)} row-major
		 */
		double[] product(double[] values, double[] x, int width) {
			double[] result = new double[rows * width];
			int[] entryRows = entryRows();
			for (int k = 0; k < columns.length; k++) {
				for (int w = 0; w < width; w++) {
					result[entryRows[k] * width + w] += values[k] * x[columns[k] * width + w];
				}
			}

			return result;
		}

		/**
		 * Returns {@code Aᵀ·g}, the dense reference of the input gradient.
		 *
		 * @param values the entries
		 * @param g      the upstream gradient, {@code (rows, width)} row-major
		 * @param width  the number of columns
		 * @return the gradient, {@code (cols, width)} row-major
		 */
		double[] transposedProduct(double[] values, double[] g, int width) {
			double[] result = new double[cols * width];
			int[] entryRows = entryRows();
			for (int k = 0; k < columns.length; k++) {
				for (int w = 0; w < width; w++) {
					result[columns[k] * width + w] += values[k] * g[entryRows[k] * width + w];
				}
			}

			return result;
		}

		/**
		 * Returns the dense weight gradient {@code g ⊗ x} restricted to the stored entries.
		 *
		 * @param g     the upstream gradient, {@code (rows, width)} row-major
		 * @param x     the input, {@code (cols, width)} row-major
		 * @param width the number of columns
		 * @return the gradient of each entry
		 */
		double[] entryGradient(double[] g, double[] x, int width) {
			double[] result = new double[columns.length];
			int[] entryRows = entryRows();
			for (int k = 0; k < columns.length; k++) {
				for (int w = 0; w < width; w++) {
					result[k] += g[entryRows[k] * width + w] * x[columns[k] * width + w];
				}
			}

			return result;
		}
	}

	/**
	 * Returns the fixed matrix.
	 *
	 * @return the {@code (4, 6)} matrix
	 */
	private Sparse fixed() {
		return new Sparse(6, OFFSETS, COLUMNS);
	}

	/**
	 * Returns a {@code (7, 9)} matrix whose first row is full, stored in descending column order,
	 * whose first column is full, and which has an empty row and an empty column.
	 *
	 * @return the matrix
	 */
	private Sparse longRowAndColumn() {
		int[] offsets = { 0, 9, 10, 12, 12, 14, 15, 17 };
		int[] columns = { 8, 7, 6, 5, 4, 3, 2, 1, 0,
				0,
				3, 0,
				0, 7,
				0,
				1, 0 };
		return new Sparse(9, offsets, columns);
	}

	/**
	 * Returns the values {@code (i % modulus) - modulus / 2} for {@code i} in
	 * {@code [start, start + n)}, computed on the device.
	 *
	 * @param n       the number of values
	 * @param start   the first index
	 * @param modulus the modulus
	 * @return the values
	 */
	private PackedCollection pattern(int n, int start, int modulus) {
		return integers(start, start + n).mod(c(modulus)).subtract(c(modulus / 2)).evaluate();
	}

	/**
	 * Returns the given values with the one at the given index moved by the given step, computed
	 * on the device.
	 *
	 * @param values the values
	 * @param index  the index of the value to move
	 * @param step   the amount to move it by
	 * @return the moved values
	 */
	private PackedCollection perturbed(PackedCollection values, int index, double step) {
		int n = values.getShape().getTotalSize();
		return cp(values).add(equals(integers(0, n), c(index)).multiply(c(step))).evaluate();
	}

	/**
	 * Returns the host copy of the given values, for the dense reference computations.
	 *
	 * @param values the values
	 * @return their elements
	 */
	private static double[] host(PackedCollection values) {
		return values.toArray(0, values.getShape().getTotalSize());
	}

	/**
	 * Returns the shape of an operand with the given number of rows and columns: a vector for one
	 * column, a matrix otherwise.
	 *
	 * @param rows  the number of rows
	 * @param width the number of columns
	 * @return the shape
	 */
	private TraversalPolicy operandShape(int rows, int width) {
		return width == 1 ? shape(rows) : shape(rows, width);
	}

	/**
	 * Returns {@code Σ g ⊙ (A·x)} evaluated on the given backend.
	 *
	 * @param sparse  the matrix
	 * @param values  the entries
	 * @param x       the input
	 * @param g       the upstream gradient
	 * @param width   the number of columns
	 * @param backend the backend
	 * @return the loss
	 */
	private double loss(Sparse sparse, PackedCollection values, PackedCollection x, double[] g, int width,
						ComputeRequirement backend) {
		PackedCollection matrix = sparse.matrix(values);
		PackedCollection y = evaluate(matmul(cp(matrix), cp(x.reshape(operandShape(sparse.cols, width)))), backend);
		double[] result = y.toArray(0, sparse.rows * width);
		double total = 0.0;
		for (int i = 0; i < result.length; i++) total += g[i] * result[i];
		return total;
	}

	/**
	 * Returns the central differences of the loss with respect to each element of the input, or,
	 * when {@code entries} is true, of each stored entry.
	 *
	 * @param sparse  the matrix
	 * @param values  the entries
	 * @param x       the input
	 * @param g       the upstream gradient
	 * @param width   the number of columns
	 * @param entries true to differentiate by the entries, false by the input
	 * @param backend the backend
	 * @return the central differences
	 */
	private double[] differences(Sparse sparse, PackedCollection values, PackedCollection x, double[] g, int width,
								 boolean entries, ComputeRequirement backend) {
		PackedCollection varied = entries ? values : x;
		double[] result = new double[varied.getShape().getTotalSize()];
		for (int i = 0; i < result.length; i++) {
			PackedCollection up = perturbed(varied, i, STEP);
			PackedCollection down = perturbed(varied, i, -STEP);
			double upper = entries ? loss(sparse, up, x, g, width, backend) : loss(sparse, values, up, g, width, backend);
			double lower = entries ? loss(sparse, down, x, g, width, backend) : loss(sparse, values, down, g, width, backend);
			result[i] = (upper - lower) / (2 * STEP);
		}

		return result;
	}

	/**
	 * Asserts that the given values agree element by element.
	 *
	 * @param label    the label of the comparison
	 * @param expected the expected values
	 * @param actual   the actual values
	 */
	private void assertValues(String label, double[] expected, double[] actual) {
		assertEquals(label + " length", expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			assertEquals(label + " element " + i, expected[i], actual[i], 1e-3 * Math.max(1.0, Math.abs(expected[i])));
		}
	}

	/**
	 * Asserts that no computation in the graph of the given delta has an output larger than the
	 * given bound, so that no Jacobian is formed, and that the graph contains a computation of the
	 * given type.
	 *
	 * @param delta the delta
	 * @param bound the largest output allowed
	 * @param type  the computation the delta must be built from
	 */
	private void assertReduced(CollectionProducer delta, long bound, Class<?> type) {
		Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		long largest = largestComputation(delta, visited);
		assertTrue("largest=" + largest + " bound=" + bound, largest <= bound);
		assertTrue("the delta should contain a " + type.getSimpleName(),
				visited.stream().anyMatch(type::isInstance));
	}

	/**
	 * Asserts, on every available backend, that both output-reduced deltas of the product of the
	 * given matrix with an input of the given width equal the dense reference and central
	 * differences of the loss, and that neither forms a Jacobian.
	 *
	 * @param sparse the matrix
	 * @param width  the number of columns of the input
	 */
	private void assertGradients(Sparse sparse, int width) {
		int count = sparse.columns.length;
		PackedCollection values = pattern(count, 3, 7);
		PackedCollection x = pattern(sparse.cols * width, 1, 5);
		PackedCollection g = pattern(sparse.rows * width, 2, 9);
		long bound = Math.max(count, (long) Math.max(sparse.rows, sparse.cols) * width);

		PackedCollection matrix = sparse.matrix(values);
		CollectionProducer input = cp(x.reshape(operandShape(sparse.cols, width)));
		CollectionProducer entries = cp(matrix);
		CollectionProducer upstream = cp(g.reshape(shape(sparse.rows, width)));

		CollectionProducer inputGradient = matmul(cp(matrix), input).delta(input, ReduceAxis.OUT, upstream);
		CollectionProducer entryGradient = matmul(entries, cp(x.reshape(operandShape(sparse.cols, width))))
				.delta(entries, ReduceAxis.OUT, upstream);
		assertReduced(inputGradient, bound, SegmentedWeightedSumComputation.class);
		assertReduced(entryGradient, bound, SegmentedOuterProductComputation.class);

		double[] expectedInput = sparse.transposedProduct(host(values), host(g), width);
		double[] expectedEntries = sparse.entryGradient(host(g), host(x), width);

		for (ComputeRequirement backend : backends()) {
			PackedCollection actualInput = evaluate(inputGradient, backend);
			assertEquals((long) sparse.cols * width, actualInput.getShape().getTotalSizeLong());
			double[] inputValues = actualInput.toArray(0, sparse.cols * width);
			assertValues("input gradient on " + backend, expectedInput, inputValues);
			assertValues("input central differences on " + backend,
					differences(sparse, values, x, host(g), width, false, backend), inputValues);

			PackedCollection actualEntries = evaluate(entryGradient, backend);
			assertEquals(count, actualEntries.getShape().getTotalSize());
			double[] entry = actualEntries.toArray(0, count);
			assertValues("entry gradient on " + backend, expectedEntries, entry);
			assertValues("entry central differences on " + backend,
					differences(sparse, values, x, host(g), width, true, backend), entry);
		}
	}

	/**
	 * Asserts, on every available backend, that both input-reduced deltas of the product of the
	 * given matrix with an input of the given width are the Jacobian-vector products: the product
	 * of the matrix with a tangent of the input, and the product with the input of the matrix
	 * whose entries are a tangent of the entries.
	 *
	 * @param sparse the matrix
	 * @param width  the number of columns of the input
	 */
	private void assertTangents(Sparse sparse, int width) {
		int count = sparse.columns.length;
		PackedCollection values = pattern(count, 3, 7);
		PackedCollection x = pattern(sparse.cols * width, 1, 5);
		PackedCollection inputTangent = pattern(sparse.cols * width, 4, 6);
		PackedCollection entryTangent = pattern(count, 5, 8);
		long bound = Math.max(count, (long) Math.max(sparse.rows, sparse.cols) * width);

		PackedCollection matrix = sparse.matrix(values);
		CollectionProducer input = cp(x.reshape(operandShape(sparse.cols, width)));
		CollectionProducer entries = cp(matrix);

		CollectionProducer inputJvp = matmul(cp(matrix), input).delta(input, ReduceAxis.IN,
				cp(inputTangent.reshape(operandShape(sparse.cols, width))));
		CollectionProducer entryJvp = matmul(entries, input).delta(entries, ReduceAxis.IN, cp(entryTangent));
		assertReduced(inputJvp, bound, SegmentedWeightedSumComputation.class);
		assertReduced(entryJvp, bound, SegmentedWeightedSumComputation.class);

		for (ComputeRequirement backend : backends()) {
			assertValues("input tangent on " + backend, sparse.product(host(values), host(inputTangent), width),
					evaluate(inputJvp, backend).toArray(0, sparse.rows * width));
			assertValues("entry tangent on " + backend, sparse.product(host(entryTangent), host(x), width),
					evaluate(entryJvp, backend).toArray(0, sparse.rows * width));
		}
	}

	/** The gradients of the product of the fixed matrix with a vector. */
	@Test(timeout = 120000)
	public void gradientsVector() { assertGradients(fixed(), 1); }

	/** The gradients of the product of the fixed matrix with a matrix of three columns. */
	@Test(timeout = 120000)
	public void gradientsMatrix() { assertGradients(fixed(), 3); }

	/** The gradients of the product of a matrix with a long row and a long column with a vector. */
	@Test(timeout = 120000)
	public void gradientsLongRowAndColumnVector() { assertGradients(longRowAndColumn(), 1); }

	/** The gradients of the product of a matrix with a long row and a long column with a matrix. */
	@Test(timeout = 120000)
	public void gradientsLongRowAndColumnMatrix() { assertGradients(longRowAndColumn(), 4); }

	/** The Jacobian-vector products of the fixed matrix, for a vector and a matrix input. */
	@Test(timeout = 120000)
	public void tangents() {
		assertTangents(fixed(), 1);
		assertTangents(fixed(), 3);
		assertTangents(longRowAndColumn(), 2);
	}

	/**
	 * An input-reduced delta without a tangent weights every element of the target by one, as
	 * {@link CollectionProducer#delta(io.almostrealism.relation.Producer, ReduceAxis) delta}
	 * specifies. Both Jacobian-vector products keep the reduced
	 * segmented product for it: with respect to the input it is {@code A·1}, the sum of each row,
	 * and with respect to the entries it is {@code T(1)·x}, the sum of the input at the columns of
	 * each row's entries. A matrix storing no entries gives zero in every row.
	 */
	@Test(timeout = 120000)
	public void tangentsOfOnes() {
		Sparse sparse = fixed();
		int count = COLUMNS.length;
		PackedCollection values = pattern(count, 3, 7);
		PackedCollection x = pattern(sparse.cols, 1, 5);
		CollectionProducer entries = cp(sparse.matrix(values));
		CollectionProducer input = cp(x);

		CollectionProducer inputJvp = matmul(cp(sparse.matrix(values)), input).delta(input, ReduceAxis.IN);
		CollectionProducer entryJvp = matmul(entries, cp(x)).delta(entries, ReduceAxis.IN);
		long bound = Math.max(count, Math.max(sparse.rows, sparse.cols));
		assertReduced(inputJvp, bound, SegmentedWeightedSumComputation.class);
		assertReduced(entryJvp, bound, SegmentedWeightedSumComputation.class);

		double[] ones = new double[Math.max(count, sparse.cols)];
		Arrays.fill(ones, 1.0);
		double[] expectedInput = sparse.product(host(values), Arrays.copyOf(ones, sparse.cols), 1);
		double[] expectedEntries = sparse.product(Arrays.copyOf(ones, count), host(x), 1);

		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(2, new int[] { 0, 0, 0, 0 }, new int[0]);
		CollectionProducer empty = cp(new PackedCollection(shape(3, 2), 0, pack(0.0), 0, order));
		CollectionProducer emptyJvp = matmul(empty, cp(pack(3.0, 5.0))).delta(empty, ReduceAxis.IN);
		assertReduced(emptyJvp, 3, SegmentedWeightedSumComputation.class);

		for (ComputeRequirement backend : backends()) {
			assertValues("input tangent of ones on " + backend, expectedInput,
					evaluate(inputJvp, backend).toArray(0, sparse.rows));
			assertValues("entry tangent of ones on " + backend, expectedEntries,
					evaluate(entryJvp, backend).toArray(0, sparse.rows));
			assertValues("empty entry tangent of ones on " + backend, new double[] { 0.0, 0.0, 0.0 },
					evaluate(emptyJvp, backend).toArray(0, 3));
		}
	}

	/**
	 * The gradient, with respect to the input, of the Jacobian-vector product with respect to the
	 * entries is the transposed product of the matrix whose entries are the tangent:
	 * {@code T(t)ᵀ·g}. That product reads the tangent, which has one element per stored entry,
	 * through the shape of the matrix, so its transpose must be formed from that shape rather
	 * than from the one-dimensional shape of the tangent. It is reduced, and it is exact on every
	 * backend.
	 */
	@Test(timeout = 120000)
	public void entryTangentInputGradient() {
		Sparse sparse = fixed();
		int count = COLUMNS.length;
		PackedCollection values = pattern(count, 3, 7);
		PackedCollection tangent = pattern(count, 5, 8);
		PackedCollection g = pattern(sparse.rows, 2, 9);
		CollectionProducer entries = cp(sparse.matrix(values));
		CollectionProducer input = cp(pattern(sparse.cols, 1, 5));

		CollectionProducer gradient = matmul(entries, input).delta(entries, ReduceAxis.IN, cp(tangent))
				.delta(input, ReduceAxis.OUT, cp(g));
		assertReduced(gradient, Math.max(count, sparse.cols), SegmentedWeightedSumComputation.class);

		double[] expected = sparse.transposedProduct(host(tangent), host(g), 1);
		for (ComputeRequirement backend : backends()) {
			assertValues("entry tangent input gradient on " + backend, expected,
					evaluate(gradient, backend).toArray(0, sparse.cols));
		}
	}

	/**
	 * The gradient with respect to a batch of row vectors, as a dense layer passes its input, is
	 * the transposed product for each vector: {@code grad[b, j] = Σ_i A[i, j] g[b, i]}.
	 *
	 * <p>The product with a batch reads its input through a dense transpose, whose own reduced
	 * delta still contracts the Jacobian of that transpose (of the size of the input squared, not
	 * of the matrix). So this case asserts only that the transposed sparse product is formed, not
	 * the bound on the size of every computation in the graph.</p>
	 */
	@Test(timeout = 120000)
	public void gradientRowVectorBatch() {
		Sparse sparse = fixed();
		int batch = 2;
		PackedCollection values = pattern(OFFSETS[4], 3, 7);
		PackedCollection x = pattern(batch * sparse.cols, 1, 5);
		PackedCollection g = pattern(batch * sparse.rows, 2, 9);

		PackedCollection matrix = sparse.matrix(values);
		CollectionProducer input = cp(x.reshape(shape(batch, sparse.cols)).traverse(1));
		CollectionProducer gradient = matmul(cp(matrix), input)
				.delta(input, ReduceAxis.OUT, cp(g.reshape(shape(batch, sparse.rows, 1))));
		assertReduced(gradient, Long.MAX_VALUE, SegmentedWeightedSumComputation.class);

		double[] upstream = host(g);
		double[] expected = new double[batch * sparse.cols];
		for (int b = 0; b < batch; b++) {
			double[] row = sparse.transposedProduct(host(values),
					Arrays.copyOfRange(upstream, b * sparse.rows, (b + 1) * sparse.rows), 1);
			System.arraycopy(row, 0, expected, b * sparse.cols, sparse.cols);
		}

		for (ComputeRequirement backend : backends()) {
			assertValues("batch gradient on " + backend, expected,
					evaluate(gradient, backend).toArray(0, batch * sparse.cols));
		}
	}

	/**
	 * The input gradient reads the entries of the matrix when it is evaluated, not when it is
	 * built: after the entries are changed, the same delta gives the gradient of the new matrix, as
	 * the gradient of a trained sparse weight must.
	 */
	@Test(timeout = 120000)
	public void inputGradientReadsCurrentEntries() {
		Sparse sparse = fixed();
		PackedCollection g = pattern(sparse.rows, 2, 9);
		PackedCollection original = pack(2.0, -1.0, 3.0, -4.0, 5.0, 6.0, -7.0, 8.0);
		PackedCollection changed = pattern(OFFSETS[4], 6, 11);
		PackedCollection values = new PackedCollection(OFFSETS[4]);
		CollectionProducer input = cp(pattern(sparse.cols, 1, 5));
		CollectionProducer gradient = matmul(cp(sparse.matrix(values)), input)
				.delta(input, ReduceAxis.OUT, cp(g));

		for (ComputeRequirement backend : backends()) {
			values.setFrom(0, original);
			assertValues("before on " + backend, sparse.transposedProduct(host(original), host(g), 1),
					evaluate(gradient, backend).toArray(0, sparse.cols));

			values.setFrom(0, changed);
			assertValues("after on " + backend, sparse.transposedProduct(host(changed), host(g), 1),
					evaluate(gradient, backend).toArray(0, sparse.cols));
		}
	}

	/**
	 * The input gradient of a product over a sparse matrix whose entries are stored in reverse and
	 * read back through a permutation reads each entry through the ordering of the transpose and
	 * then the permutation, so it equals the transposed product of the logical entries.
	 */
	@Test(timeout = 120000)
	public void inputGradientOfPermutedEntries() {
		assertPermutedInputGradient("permuted input gradient", m -> cp(m));
	}

	/**
	 * A direct delegate of a provided sparse matrix whose entries are stored in reverse delivers
	 * the provided matrix, so the input gradient of a product over the delegate reads the operand
	 * through the ordering of the transpose and then the permutation of the entries, exactly as
	 * the input gradient over the matrix itself does.
	 */
	@Test(timeout = 120000)
	public void inputGradientOfDelegatedPermutedEntries() {
		assertPermutedInputGradient("delegated permuted input gradient",
				m -> new DelegatedCollectionProducer(cp(m), true));
	}

	/**
	 * The entry gradient of a product over a sparse matrix whose entries are stored in reverse and
	 * read back through a permutation has one element per member of the matrix, the target, in
	 * the order of its own entries rather than the order of the memory behind them. It is
	 * therefore the gradient of the logical entries, and pairs with the entry tangent taken in the
	 * same order: {@code gᵀ(J t)} equals {@code (gᵀJ)·t}.
	 */
	@Test(timeout = 120000)
	public void entryGradientOfPermutedEntries() {
		Sparse sparse = fixed();
		int count = COLUMNS.length;
		PackedCollection reversed = pack(8.0, -7.0, 6.0, 5.0, -4.0, 3.0, -1.0, 2.0);
		PackedCollection entries = new PackedCollection(shape(count), 0, reversed, 0,
				SplitIndexTraversalOrdering.of(7, 6, 5, 4, 3, 2, 1, 0));
		PackedCollection x = pattern(sparse.cols, 1, 5);
		PackedCollection g = pattern(sparse.rows, 2, 9);
		PackedCollection tangent = pattern(count, 5, 8);
		CollectionProducer matrix = cp(sparse.matrix(entries));
		CollectionProducer gradient = matmul(matrix, cp(x)).delta(matrix, ReduceAxis.OUT, cp(g));
		CollectionProducer jvp = matmul(matrix, cp(x)).delta(matrix, ReduceAxis.IN, cp(tangent));
		assertReduced(gradient, count, SegmentedOuterProductComputation.class);

		double[] expected = sparse.entryGradient(host(g), host(x), 1);
		double[] product = sparse.product(host(tangent), host(x), 1);
		double pairing = 0.0;
		for (int i = 0; i < sparse.rows; i++) pairing += host(g)[i] * product[i];

		for (ComputeRequirement backend : backends()) {
			double[] actual = evaluate(gradient, backend).toArray(0, count);
			assertValues("permuted entry gradient on " + backend, expected, actual);
			assertValues("permuted entry tangent on " + backend, product,
					evaluate(jvp, backend).toArray(0, sparse.rows));

			double dual = 0.0;
			for (int k = 0; k < count; k++) dual += actual[k] * host(tangent)[k];
			assertEquals("gradient and tangent pairing on " + backend, pairing, dual,
					1e-3 * Math.max(1.0, Math.abs(pairing)));
		}
	}

	/**
	 * The entry tangent of a product is read through the ordering of the matrix it perturbs. When
	 * the tangent is a view with no ordering of its own over a collection whose elements are
	 * stored rotated by one position and read back through a permutation, each member of the
	 * matrix is paired with the logical element of the tangent for its entry: the permutation is
	 * applied exactly once. The rotation is not its own inverse, so applying it twice (once in
	 * the ordering of the matrix and again where the tangent is read) or not at all gives
	 * different values. The same view as the entries of the matrix gives the same product.
	 */
	@Test(timeout = 120000)
	public void entryTangentOfPermutedTangent() {
		Sparse sparse = fixed();
		int count = COLUMNS.length;
		double[] logical = { -7.0, 6.0, 5.0, -4.0, 3.0, -1.0, 2.0, 8.0 };
		PackedCollection stored = pack(8.0, -7.0, 6.0, 5.0, -4.0, 3.0, -1.0, 2.0);
		PackedCollection permuted = new PackedCollection(shape(count), 0, stored, 0,
				SplitIndexTraversalOrdering.of(1, 2, 3, 4, 5, 6, 7, 0));
		PackedCollection tangent = new PackedCollection(shape(count), 0, permuted, 0);
		Assert.assertNull(tangent.getShape().getOrder());
		Assert.assertNotNull(tangent.getMemOrdering());

		PackedCollection x = pattern(sparse.cols, 1, 5);
		CollectionProducer matrix = cp(sparse.matrix(pattern(count, 3, 7)));
		CollectionProducer jvp = matmul(matrix, cp(x)).delta(matrix, ReduceAxis.IN, cp(tangent));
		CollectionProducer product = matmul(cp(sparse.matrix(tangent)), cp(x));
		assertReduced(jvp, count, SegmentedWeightedSumComputation.class);

		double[] expected = sparse.product(logical, host(x), 1);
		for (ComputeRequirement backend : backends()) {
			assertValues("product over the permuted tangent on " + backend, expected,
					evaluate(product, backend).toArray(0, sparse.rows));
			assertValues("permuted tangent on " + backend, expected,
					evaluate(jvp, backend).toArray(0, sparse.rows));
		}
	}

	/**
	 * Compares the input gradient of a product over a sparse matrix whose entries are stored in
	 * reverse and read back through a permutation with the transposed product of the logical
	 * entries, on every available backend.
	 *
	 * @param label    the label of the assertion
	 * @param operand  produces the operand of the product from the sparse matrix
	 */
	private void assertPermutedInputGradient(String label,
											 Function<PackedCollection, Producer<PackedCollection>> operand) {
		Sparse sparse = fixed();
		double[] logical = { 2.0, -1.0, 3.0, -4.0, 5.0, 6.0, -7.0, 8.0 };
		PackedCollection reversed = pack(8.0, -7.0, 6.0, 5.0, -4.0, 3.0, -1.0, 2.0);
		PackedCollection entries = new PackedCollection(shape(OFFSETS[4]), 0, reversed, 0,
				SplitIndexTraversalOrdering.of(7, 6, 5, 4, 3, 2, 1, 0));
		PackedCollection g = pattern(sparse.rows, 2, 9);
		CollectionProducer input = cp(pattern(sparse.cols, 1, 5));
		CollectionProducer gradient = matmul(operand.apply(sparse.matrix(entries)), input)
				.delta(input, ReduceAxis.OUT, cp(g));

		double[] expected = sparse.transposedProduct(logical, host(g), 1);
		for (ComputeRequirement backend : backends()) {
			assertValues(label + " on " + backend, expected,
					evaluate(gradient, backend).toArray(0, sparse.cols));
		}
	}

	/**
	 * The entry gradient of a matrix that stores no entries is its single unused element, which is
	 * zero: the kernel reads no entry, rather than reading the upstream gradient of row 0 and the
	 * input at the padding column and returning their product. The input gradient is zero too.
	 */
	@Test(timeout = 60000)
	public void gradientsEmpty() {
		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(2, new int[] { 0, 0, 0, 0 }, new int[0]);
		PackedCollection matrix = new PackedCollection(shape(3, 2), 0, pack(0.0), 0, order);
		CollectionProducer entries = cp(matrix);
		CollectionProducer input = cp(pack(3.0, 5.0));
		CollectionProducer upstream = cp(pack(2.0, 4.0, 6.0));

		CollectionProducer entryGradient = matmul(entries, cp(pack(3.0, 5.0))).delta(entries, ReduceAxis.OUT, upstream);
		CollectionProducer inputGradient = matmul(cp(matrix), input).delta(input, ReduceAxis.OUT, upstream);
		assertReduced(entryGradient, 3, SegmentedOuterProductComputation.class);
		assertReduced(inputGradient, 3, SegmentedWeightedSumComputation.class);

		for (ComputeRequirement backend : backends()) {
			PackedCollection actualEntries = evaluate(entryGradient, backend);
			assertEquals(1, actualEntries.getShape().getTotalSize());
			assertValues("empty entry gradient on " + backend, new double[] { 0.0 }, actualEntries.toArray(0, 1));
			assertValues("empty input gradient on " + backend, new double[] { 0.0, 0.0 },
					evaluate(inputGradient, backend).toArray(0, 2));
		}
	}

	/**
	 * The entry tangent of a matrix that stores no entries is its single unused element, the same
	 * padding as its entry gradient. The Jacobian-vector product with that tangent is still the
	 * reduced segmented product, not the general Jacobian, and it is zero in every row because the
	 * kernel reads no entry.
	 */
	@Test(timeout = 60000)
	public void tangentEmpty() {
		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(2, new int[] { 0, 0, 0, 0 }, new int[0]);
		PackedCollection matrix = new PackedCollection(shape(3, 2), 0, pack(0.0), 0, order);
		CollectionProducer entries = cp(matrix);
		CollectionProducer input = cp(pack(3.0, 5.0));

		CollectionProducer entryJvp = matmul(entries, input).delta(entries, ReduceAxis.IN, cp(pack(7.0)));
		assertReduced(entryJvp, 3, SegmentedWeightedSumComputation.class);

		for (ComputeRequirement backend : backends()) {
			assertValues("empty entry tangent on " + backend, new double[] { 0.0, 0.0, 0.0 },
					evaluate(entryJvp, backend).toArray(0, 3));
		}
	}

	/**
	 * The full Jacobian ({@link ReduceAxis#NONE}) has no reduced form. It is passed to the general
	 * implementation, which cannot form the Jacobian of a computation that is not a
	 * {@link io.almostrealism.collect.TraversableExpression}, so it is refused when the delta is
	 * requested, with respect to the input and to the matrix alike, rather than built from the
	 * reduced products and returned in a shape that is not the Jacobian's.
	 */
	@Test(timeout = 60000)
	public void fullJacobianIsRefused() {
		Sparse sparse = fixed();
		PackedCollection values = pattern(COLUMNS.length, 3, 7);
		CollectionProducer input = cp(pattern(sparse.cols, 1, 5));
		CollectionProducer entries = cp(sparse.matrix(values));

		assertRefused("input", () -> matmul(cp(sparse.matrix(values)), input).delta(input));
		assertRefused("entries", () -> matmul(entries, cp(pattern(sparse.cols, 1, 5))).delta(entries));
	}

	/**
	 * Asserts that requesting the given delta throws an {@link UnsupportedOperationException}.
	 *
	 * @param label the label of the delta
	 * @param delta the request for the delta
	 */
	private static void assertRefused(String label, Runnable delta) {
		try {
			delta.run();
		} catch (UnsupportedOperationException expected) {
			return;
		}

		Assert.fail("the full Jacobian with respect to the " + label + " should be refused");
	}

	/**
	 * Returns every node of the given type in the graph of the given producer.
	 *
	 * @param delta the producer to inspect
	 * @param type  the type of computation to find
	 * @param <T>   the type of computation
	 * @return the computations of that type, at least one
	 */
	private <T> List<T> computations(CollectionProducer delta, Class<T> type) {
		Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		largestComputation(delta, visited);
		List<T> found = visited.stream().filter(type::isInstance).map(type::cast).collect(Collectors.toList());
		assertFalse("the delta should contain a " + type.getSimpleName(), found.isEmpty());
		return found;
	}

	/**
	 * The entry tangent product and the entry gradient read the ordering of the matrix, whose row
	 * offsets and columns are bound to their kernels, although no operand carries it: the tangent,
	 * the upstream gradient and the input are dense. Their signatures must therefore account for
	 * the ordering, which for a compressed-sparse-row matrix has none, so neither kernel is reused
	 * for a matrix of another structure. Two matrices of the same shape and number of entries but
	 * different structure, differentiated with the very same dense operands, must each give their
	 * own exact result.
	 */
	@Test(timeout = 120000)
	public void entryDeltasAreNotReusedAcrossStructures() {
		Sparse first = fixed();
		Sparse second = new Sparse(6, new int[] { 0, 3, 4, 6, 8 }, new int[] { 0, 1, 5, 2, 1, 4, 0, 5 });
		int count = COLUMNS.length;
		PackedCollection values = pattern(count, 3, 7);
		PackedCollection tangent = pattern(count, 5, 8);
		PackedCollection x = pattern(first.cols, 1, 5);
		PackedCollection g = pattern(first.rows, 2, 9);

		for (Sparse sparse : List.of(first, second)) {
			CollectionProducer entries = cp(sparse.matrix(values));
			CollectionProducer entryJvp = matmul(entries, cp(x)).delta(entries, ReduceAxis.IN, cp(tangent));
			CollectionProducer entryGradient = matmul(entries, cp(x)).delta(entries, ReduceAxis.OUT, cp(g));

			for (SegmentedWeightedSumComputation product : computations(entryJvp, SegmentedWeightedSumComputation.class)) {
				assertTrue("entry tangent signature", product.signature() == null);
			}

			for (SegmentedOuterProductComputation product : computations(entryGradient, SegmentedOuterProductComputation.class)) {
				assertTrue("entry gradient signature", product.signature() == null);
			}

			for (ComputeRequirement backend : backends()) {
				assertValues("entry tangent on " + backend, sparse.product(host(tangent), host(x), 1),
						evaluate(entryJvp, backend).toArray(0, sparse.rows));
				assertValues("entry gradient on " + backend, sparse.entryGradient(host(g), host(x), 1),
						evaluate(entryGradient, backend).toArray(0, count));
			}
		}
	}

	/**
	 * {@link SegmentedOuterProductComputation#isIsolationTarget} and
	 * {@link SegmentedWeightedSumComputation#isIsolationTarget} are only advisory to the optimizer,
	 * so the reduced deltas must be exact when nothing isolates them: evaluated without
	 * optimization, both on their own and read by a consumer, they give the same values as the
	 * dense reference.
	 */
	@Test(timeout = 120000)
	public void gradientsWithoutOptimization() {
		Sparse sparse = fixed();
		int count = COLUMNS.length;
		PackedCollection values = pattern(count, 3, 7);
		PackedCollection x = pattern(sparse.cols, 1, 5);
		PackedCollection g = pattern(sparse.rows, 2, 9);
		double[] expectedEntries = sparse.entryGradient(host(g), host(x), 1);
		double[] expectedInput = sparse.transposedProduct(host(values), host(g), 1);
		double[] doubledEntries = Arrays.stream(expectedEntries).map(v -> 2.0 * v).toArray();
		double[] shiftedInput = new double[sparse.cols];
		for (int j = 0; j < sparse.cols; j++) shiftedInput[j] = expectedInput[j] + host(x)[j];

		for (ComputeRequirement backend : backends()) {
			CollectionProducer entries = cp(sparse.matrix(values));
			CollectionProducer input = cp(x);
			CollectionProducer entryGradient = matmul(entries, cp(x)).delta(entries, ReduceAxis.OUT, cp(g));
			CollectionProducer inputGradient = matmul(cp(sparse.matrix(values)), input)
					.delta(input, ReduceAxis.OUT, cp(g));

			assertValues("unoptimized entry gradient on " + backend, expectedEntries,
					evaluateUnoptimized(entryGradient, backend).toArray(0, count));
			assertValues("unoptimized input gradient on " + backend, expectedInput,
					evaluateUnoptimized(inputGradient, backend).toArray(0, sparse.cols));
			assertValues("unoptimized consumer of the entry gradient on " + backend, doubledEntries,
					evaluateUnoptimized(entryGradient.multiply(2.0), backend).toArray(0, count));
			assertValues("unoptimized consumer of the input gradient on " + backend, shiftedInput,
					evaluateUnoptimized(inputGradient.add(cp(x)), backend).toArray(0, sparse.cols));
		}
	}

	/**
	 * Both gradients of the product of a matrix with more than {@code 2^24} rows and entries, whose
	 * logical size exceeds the range of an {@code int}, with a vector are exact: the gradient of
	 * the entries near the end reads the upstream gradient at rows above {@code 2^24}, where a
	 * single-precision index would land on a neighbouring row, whose upstream gradient differs, and
	 * the input gradient
	 * sums each column of the matrix.
	 */
	@Test(timeout = 600000)
	@TestDepth(2)
	public void gradientsBeyondFloatRange() {
		int period = 13;
		int rows = (1 << 24) + 37;
		int cols = 200;
		int[] offsets = new int[rows + 1];
		int[] columns = new int[rows];
		for (int i = 0; i <= rows; i++) offsets[i] = i;
		for (int i = 0; i < rows; i++) columns[i] = (int) ((31L * i) % cols);

		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(cols, offsets, columns);
		try (PackedCollection values = new PackedCollection(rows).fill(1.0);
			 PackedCollection upstream = integers(0, rows).mod(period).reshape(shape(rows, 1)).evaluate();
			 PackedCollection vector = integers(0, cols).mod(c(7)).add(c(1.0)).evaluate()) {
			PackedCollection matrix = new PackedCollection(shape(rows, cols), 0, values, 0, order);
			assertTrue("the logical size should exceed an int", matrix.getShape().getTotalSizeLong() > Integer.MAX_VALUE);
			assertTrue("the rows should exceed 2^24", rows > (1 << 24));

			CollectionProducer input = cp(vector);
			CollectionProducer entries = cp(matrix);
			PackedCollection inputGradient = matmul(cp(matrix), input)
					.delta(input, ReduceAxis.OUT, cp(upstream)).evaluate();
			PackedCollection entryGradient = matmul(entries, cp(vector))
					.delta(entries, ReduceAxis.OUT, cp(upstream)).evaluate();

			double[] x = host(vector);
			double[] g = host(upstream);
			for (int i = rows - 4096; i < rows; i++) {
				assertEquals("upstream " + i, i % period, g[i]);
			}

			double[] expectedInput = new double[cols];
			for (int i = 0; i < rows; i++) expectedInput[columns[i]] += g[i];
			double[] actualInput = inputGradient.toArray(0, cols);
			for (int j = 0; j < cols; j++) {
				assertEquals("input gradient " + j, expectedInput[j], actualInput[j]);
			}

			assertEquals(rows, entryGradient.getShape().getTotalSize());
			double[] actualEntries = entryGradient.toArray(rows - 4096, 4096);
			for (int k = 0; k < 4096; k++) {
				int entry = rows - 4096 + k;
				assertEquals("entry gradient " + entry, g[entry] * x[columns[entry]], actualEntries[k]);
			}
		}
	}
}
