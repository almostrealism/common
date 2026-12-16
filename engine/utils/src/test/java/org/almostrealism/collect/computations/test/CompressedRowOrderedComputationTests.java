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

import io.almostrealism.collect.DefaultTraversalOrdering;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.profile.OperationSource;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.algebra.computations.SegmentedWeightedSumComputation;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CompressedRowTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.stats.DistributionFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.OptionalInt;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Tests that a {@link PackedCollection} read through a {@link CompressedRowTraversalOrdering} is
 * an ordinary collection to the existing computations of the framework: each test applies one
 * existing computation to the sparse matrix and to the same matrix stored densely, on every
 * available backend, and requires the two results to agree in shape and in every element.
 *
 * <p>The matrix is the {@code (4, 5)} matrix</p>
 * <pre>
 * [[-1,  0, 0,  2,  0],
 *  [ 0,  0, 0,  0,  0],
 *  [ 3, -4, 5,  6, -7],
 *  [ 0,  0, 8,  0,  0]]
 * </pre>
 * <p>stored as eight entries, with an empty row, a full row and a row whose entries are stored
 * out of column order, so that the search of every row length up to the longest is exercised.</p>
 */
public class CompressedRowOrderedComputationTests extends TestSuiteBase implements MatrixFeatures, DistributionFeatures,
		BackendTestFeatures {
	/** The row offsets of the matrix. */
	private static final int[] OFFSETS = { 0, 2, 2, 7, 8 };

	/** The column of each entry of the matrix. */
	private static final int[] COLUMNS = { 3, 0, 0, 1, 2, 3, 4, 2 };

	/**
	 * Returns the matrix as a collection of its eight entries read through a
	 * {@link CompressedRowTraversalOrdering}, asserting that the collection carries the ordering.
	 *
	 * @return the sparse matrix
	 */
	private PackedCollection sparse() {
		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(5, OFFSETS, COLUMNS);
		PackedCollection matrix = new PackedCollection(shape(4, 5), 0,
				pack(2.0, -1.0, 3.0, -4.0, 5.0, 6.0, -7.0, 8.0), 0, order);
		assertTrue("the matrix should carry its ordering", matrix.getShape().getOrder() == order);
		return matrix;
	}

	/**
	 * Returns the matrix stored densely.
	 *
	 * @return the dense matrix
	 */
	private PackedCollection dense() {
		return pack(-1.0, 0.0, 0.0, 2.0, 0.0,
				0.0, 0.0, 0.0, 0.0, 0.0,
				3.0, -4.0, 5.0, 6.0, -7.0,
				0.0, 0.0, 8.0, 0.0, 0.0).reshape(shape(4, 5));
	}

	/**
	 * Evaluates the given computation of the sparse matrix and of the dense matrix on every
	 * available backend, and asserts that the results agree in shape and element by element.
	 *
	 * @param operation builds the computation from a producer of the matrix
	 */
	private void assertMatchesDense(Function<CollectionProducer, CollectionProducer> operation) {
		for (ComputeRequirement backend : backends()) {
			PackedCollection expected = evaluate(operation.apply(cp(dense())), backend);
			PackedCollection actual = evaluate(operation.apply(cp(sparse())), backend);
			assertTrue("shape on " + backend + ": expected " + expected.getShape()
							+ " but was " + actual.getShape(),
					Arrays.equals(expected.getShape().extentLong(), actual.getShape().extentLong()));

			double[] e = expected.toArray(0, expected.getShape().getTotalSize());
			double[] a = actual.toArray(0, actual.getShape().getTotalSize());
			for (int i = 0; i < e.length; i++) {
				assertEquals("element " + i + " on " + backend, e[i], a[i]);
			}
		}
	}

	/** Adding a constant. */
	@Test(timeout = 60000)
	public void addConstant() { assertMatchesDense(m -> m.add(c(1.5))); }

	/** Adding the matrix to itself, so that both operands are read through the ordering. */
	@Test(timeout = 60000)
	public void addSelf() { assertMatchesDense(m -> m.add(m)); }

	/** Subtracting a constant. */
	@Test(timeout = 60000)
	public void subtractConstant() { assertMatchesDense(m -> m.subtract(c(2.0))); }

	/** Multiplying the matrix by a dense matrix element-wise. */
	@Test(timeout = 60000)
	public void multiplyDense() { assertMatchesDense(m -> m.multiply(cp(dense()))); }

	/** Dividing by a constant. */
	@Test(timeout = 60000)
	public void divideConstant() { assertMatchesDense(m -> m.divide(c(4.0))); }

	/** Negation. */
	@Test(timeout = 60000)
	public void minus() { assertMatchesDense(CollectionProducer::minus); }

	/** Raising to a power. */
	@Test(timeout = 60000)
	public void pow() { assertMatchesDense(m -> m.pow(2.0)); }

	/** The exponential. */
	@Test(timeout = 60000)
	public void exp() { assertMatchesDense(CollectionProducer::exp); }

	/** The absolute value followed by the square root. */
	@Test(timeout = 60000)
	public void absSqrt() { assertMatchesDense(m -> m.abs().sqrt()); }

	/** Rectification. */
	@Test(timeout = 60000)
	public void rectify() { assertMatchesDense(m -> rectify(m)); }

	/** The element-wise maximum with a constant. */
	@Test(timeout = 60000)
	public void maxElementwise() { assertMatchesDense(m -> max(m, c(0.5))); }

	/** The remainder modulo a constant. */
	@Test(timeout = 60000)
	public void mod() { assertMatchesDense(m -> m.mod(c(3.0))); }

	/** A comparison selecting one of two values. */
	@Test(timeout = 60000)
	public void greaterThan() { assertMatchesDense(m -> greaterThan(m, c(0.0), c(1.0), c(-1.0))); }

	/** The logistic sigmoid. */
	@Test(timeout = 60000)
	public void sigmoid() { assertMatchesDense(CollectionProducer::sigmoid); }

	/** The hyperbolic tangent. */
	@Test(timeout = 60000)
	public void tanh() { assertMatchesDense(m -> tanh(m)); }

	/** The sum of every element. */
	@Test(timeout = 60000)
	public void sumAll() { assertMatchesDense(CollectionProducer::sum); }

	/** The sum of each row. */
	@Test(timeout = 60000)
	public void sumRows() { assertMatchesDense(m -> m.traverse(1).sum()); }

	/** The maximum of each row. */
	@Test(timeout = 60000)
	public void maxRows() { assertMatchesDense(m -> m.traverse(1).max()); }

	/** The position of the maximum of each row. */
	@Test(timeout = 60000)
	public void indexOfMaxRows() { assertMatchesDense(m -> m.traverse(1).indexOfMax()); }

	/** The mean of each row. */
	@Test(timeout = 60000)
	public void meanRows() { assertMatchesDense(m -> m.mean(1)); }

	/** The variance of each row. */
	@Test(timeout = 60000)
	public void varianceRows() { assertMatchesDense(m -> m.variance(1)); }

	/** The softmax of each row. */
	@Test(timeout = 60000)
	public void softmaxRows() { assertMatchesDense(m -> softmax(m.traverse(1))); }

	/** A reshape consumed by an element-wise product. */
	@Test(timeout = 60000)
	public void reshape() { assertMatchesDense(m -> m.reshape(shape(5, 4)).multiply(c(2.0))); }

	/** A subset that straddles the empty and the full row. */
	@Test(timeout = 60000)
	public void subset() { assertMatchesDense(m -> subset(shape(2, 3), m, 1, 1)); }

	/** Padding on both axes. */
	@Test(timeout = 60000)
	public void pad() { assertMatchesDense(m -> pad(m, 1, 1)); }

	/** Repetition of the whole matrix. */
	@Test(timeout = 60000)
	public void repeat() { assertMatchesDense(m -> m.repeat(3)); }

	/** The transpose. */
	@Test(timeout = 60000)
	public void transpose() { assertMatchesDense(CollectionProducer::transpose); }

	/** A permutation of the axes. */
	@Test(timeout = 60000)
	public void permute() { assertMatchesDense(m -> m.permute(1, 0)); }

	/** An enumeration of overlapping column windows. */
	@Test(timeout = 60000)
	public void enumerate() { assertMatchesDense(m -> m.enumerate(1, 2, 1)); }

	/** Concatenation of the matrix with a multiple of itself along the rows. */
	@Test(timeout = 60000)
	public void concat() { assertMatchesDense(m -> concat(0, m, m.multiply(c(2.0)))); }

	/** The magnitude of each row. */
	@Test(timeout = 60000)
	public void magnitudeRows() { assertMatchesDense(m -> m.magnitude(1)); }

	/** The product with a vector. */
	@Test(timeout = 60000)
	public void matmulVector() {
		assertMatchesDense(m -> matmul(m, cp(pack(1.0, 2.0, 3.0, 4.0, 5.0))));
	}

	/**
	 * The product with a vector, checked against explicitly computed values rather than against
	 * the dense result. This pins the exact output of the accumulation loop — the running total
	 * read back through the shared accumulator reference on each iteration — for both the sparse
	 * ({@link SegmentedWeightedSumComputation}) and the dense product, so a regression in that
	 * read is caught independently of the sparse-matches-dense comparison.
	 */
	@Test(timeout = 60000)
	public void matmulVectorExplicitValues() {
		double[] expected = { 7.0, 0.0, -1.0, 24.0 };
		for (ComputeRequirement backend : backends()) {
			double[] sparseResult = evaluate(matmul(cp(sparse()), cp(pack(1.0, 2.0, 3.0, 4.0, 5.0))), backend)
					.toArray(0, expected.length);
			double[] denseResult = evaluate(matmul(cp(dense()), cp(pack(1.0, 2.0, 3.0, 4.0, 5.0))), backend)
					.toArray(0, expected.length);
			for (int i = 0; i < expected.length; i++) {
				assertEquals("sparse element " + i + " on " + backend, expected[i], sparseResult[i]);
				assertEquals("dense element " + i + " on " + backend, expected[i], denseResult[i]);
			}
		}
	}

	/** The product with a matrix. */
	@Test(timeout = 60000)
	public void matmulMatrix() {
		assertMatchesDense(m -> matmul(m, cp(pack(1.0, -1.0, 2.0, 0.5, 3.0,
				-2.0, 4.0, 1.0, 0.0, 5.0,
				2.0, -3.0, 1.0, 1.0, 1.0).reshape(shape(5, 3)))));
	}

	/**
	 * The product with a column vector of shape {@code (5, 1)}, whose result must have the same
	 * dimensions as the dense product.
	 */
	@Test(timeout = 60000)
	public void matmulColumnVector() {
		assertMatchesDense(m -> matmul(m, cp(pack(1.0, 2.0, 3.0, 4.0, 5.0).reshape(shape(5, 1)))));
	}

	/**
	 * The product of a computed matrix: the sparse matrix scaled element-wise before it is
	 * multiplied, so that the left operand of the product is a computation of the ordered
	 * collection rather than the collection itself.
	 */
	@Test(timeout = 60000)
	public void matmulComputedMatrix() {
		assertMatchesDense(m -> matmul(m.multiply(c(2.0)), cp(pack(1.0, 2.0, 3.0, 4.0, 5.0))));
	}

	/**
	 * The product of a reshaped view of the matrix with a matrix, so that the left operand
	 * reaches the product through a reshape of the ordered collection.
	 */
	@Test(timeout = 60000)
	public void matmulReshapedMatrix() {
		assertMatchesDense(m -> matmul(m.reshape(shape(4, 5)), cp(pack(1.0, -1.0, 2.0, 0.5, 3.0,
				-2.0, 4.0, 1.0, 0.0, 5.0,
				2.0, -3.0, 1.0, 1.0, 1.0).reshape(shape(5, 3)))));
	}

	/** The product with the transpose of a matrix. */
	@Test(timeout = 60000)
	public void matmulTransposed() {
		assertMatchesDense(m -> multiplyTransposed(m, cp(pack(1.0, -1.0, 2.0, 0.5, 3.0,
				-2.0, 4.0, 1.0, 0.0, 5.0).reshape(shape(2, 5))).traverse(0)));
	}

	/**
	 * The product of the sparse matrix is computed by enumerating the entries of its rows rather
	 * than by reading every logical element through the ordering.
	 */
	@Test(timeout = 60000)
	public void matmulEnumeratesRows() {
		assertTrue(matmul(cp(sparse()), cp(pack(1.0, 2.0, 3.0, 4.0, 5.0)))
				instanceof SegmentedWeightedSumComputation);
	}

	/**
	 * The signature of a sparse product identifies the ordering its kernel binds and reads, which
	 * for a matrix whose entries are stored through an inherited ordering is the composition of
	 * the matrix's ordering with the inherited one, not the matrix's ordering alone. The same rows
	 * over directly stored entries and over entries read back through a shift must therefore end
	 * in the signatures of their own resolved orderings, differ from each other, and each compute
	 * the exact product.
	 */
	@Test(timeout = 60000)
	public void matmulSignatureIdentifiesInheritedEntryOrdering() {
		SignedRows rows = new SignedRows();
		PackedCollection x = pack(1.0, 2.0, 3.0, 4.0, 5.0);
		PackedCollection direct = new PackedCollection(shape(4, 5), 0,
				pack(2.0, -1.0, 3.0, -4.0, 5.0, 6.0, -7.0, 8.0), 0, rows);
		PackedCollection entries = new PackedCollection(shape(8), 0,
				pack(0.0, 2.0, -1.0, 3.0, -4.0, 5.0, 6.0, -7.0, 8.0), 0,
				new DefaultTraversalOrdering(1, OptionalInt.empty()));
		PackedCollection shifted = new PackedCollection(shape(4, 5), 0, entries, 0, rows);

		String directSignature = ((SegmentedWeightedSumComputation) matmul(cp(direct), cp(x))).signature();
		String shiftedSignature = ((SegmentedWeightedSumComputation) matmul(cp(shifted), cp(x))).signature();
		assertTrue("direct signature", directSignature != null);
		assertTrue("shifted signature", shiftedSignature != null);
		assertTrue("direct signature " + directSignature,
				directSignature.endsWith("|order=" + direct.getOrdering().signature()));
		assertTrue("shifted signature " + shiftedSignature,
				shiftedSignature.endsWith("|order=" + shifted.getOrdering().signature()));
		assertFalse("the inherited ordering should distinguish the signatures",
				directSignature.equals(shiftedSignature));

		double[] expected = { 7.0, 0.0, -1.0, 24.0 };
		for (ComputeRequirement backend : backends()) {
			for (PackedCollection matrix : List.of(direct, shifted)) {
				double[] actual = evaluate(matmul(cp(matrix), cp(x)), backend).toArray(0, expected.length);
				for (int i = 0; i < expected.length; i++) {
					assertEquals("element " + i + " on " + backend, expected[i], actual[i]);
				}
			}
		}
	}

	/**
	 * The ordering of the test matrix, identified by a fixed signature so that kernels reading it
	 * may be reused, standing in for any row-enumerating ordering that has a signature.
	 */
	private static class SignedRows extends CompressedRowTraversalOrdering {
		/** Creates the ordering of the {@code (4, 5)} test matrix. */
		SignedRows() {
			super(4, 5, PackedCollection.ofSplitIndices(OFFSETS), PackedCollection.ofSplitIndices(COLUMNS));
		}

		/** {@inheritDoc} Every instance has the same structure, so all share one signature. */
		@Override
		public String signature() { return "signedRows"; }
	}

	/**
	 * The product with one row vector of shape {@code (1, 5)} traversed along its rows, the form
	 * in which a dense layer passes its input.
	 */
	@Test(timeout = 60000)
	public void matmulRowVector() {
		assertMatchesDense(m -> matmul(m, cp(pack(1.0, 2.0, 3.0, 4.0, 5.0).reshape(shape(1, 5)).traverse(1))));
	}

	/** The product with a batch of three row vectors of shape {@code (3, 5)}, traversed along its rows. */
	@Test(timeout = 60000)
	public void matmulRowVectorBatch() {
		assertMatchesDense(m -> matmul(m, cp(pack(1.0, -1.0, 2.0, 0.5, 3.0,
				-2.0, 4.0, 1.0, 0.0, 5.0,
				2.0, -3.0, 1.0, 1.0, 1.0).reshape(shape(3, 5)).traverse(1))));
	}

	/**
	 * The product with a batch of five row vectors of shape {@code (5, 5)}, traversed along its
	 * rows, whose batch size equals the matrix's column count: the square batch must take the
	 * row-vector path and keep the {@code (5, rows)} layout, not the column-oriented
	 * {@code (rows, 5)} product.
	 */
	@Test(timeout = 60000)
	public void matmulRowVectorBatchSquare() {
		assertMatchesDense(m -> matmul(m, cp(pack(1.0, -1.0, 2.0, 0.5, 3.0,
				-2.0, 4.0, 1.0, 0.0, 5.0,
				2.0, -3.0, 1.0, 1.0, 1.0,
				0.5, 0.5, -1.0, 2.0, -2.0,
				3.0, 1.0, 0.0, -1.0, 4.0).reshape(shape(5, 5)).traverse(1))));
	}

	/**
	 * The product of a {@code 60000 × 60000} matrix, one entry per row, with a row vector is
	 * computed by visiting the stored entries: the logical size of the matrix exceeds the range of
	 * an {@code int}, so a product that formed a logical index of it could not be built.
	 */
	@Test(timeout = 120000)
	public void matmulRowVectorBeyondIntRange() {
		int n = 60000;
		int[] offsets = new int[n + 1];
		int[] columns = new int[n];
		for (int i = 0; i <= n; i++) offsets[i] = i;
		for (int i = 0; i < n; i++) columns[i] = (int) ((7L * i) % n);

		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(n, offsets, columns);
		try (PackedCollection values = integers(0, n).mod(3).add(c(1.0)).evaluate();
			 PackedCollection x = integers(0, n).mod(11).evaluate()) {
			PackedCollection matrix = new PackedCollection(shape(n, n), 0, values, 0, order);
			PackedCollection y = matmul(cp(matrix), cp(x.reshape(shape(1, n)).traverse(1))).evaluate();
			assertEquals(n, y.getShape().getTotalSize());

			double[] result = y.toArray();
			for (int i = 0; i < n; i += 997) {
				assertEquals("element " + i, (i % 3 + 1) * (columns[i] % 11), result[i]);
			}
		}
	}

	/**
	 * The product of the same {@code 60000 × 60000} matrix with a batch of 30 row vectors, each
	 * row of the result the product with one vector.
	 */
	@Test(timeout = 300000)
	public void matmulRowVectorBatchBeyondIntRange() {
		int n = 60000;
		int batch = 30;
		int[] offsets = new int[n + 1];
		int[] columns = new int[n];
		for (int i = 0; i <= n; i++) offsets[i] = i;
		for (int i = 0; i < n; i++) columns[i] = (int) ((7L * i) % n);

		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(n, offsets, columns);
		try (PackedCollection values = integers(0, n).mod(3).add(c(1.0)).evaluate();
			 PackedCollection x = integers(0, batch * n).mod(11).evaluate()) {
			PackedCollection matrix = new PackedCollection(shape(n, n), 0, values, 0, order);
			PackedCollection y = matmul(cp(matrix), cp(x.reshape(shape(batch, n)).traverse(1))).evaluate();
			assertEquals(batch * n, y.getShape().getTotalSize());

			double[] result = y.toArray();
			for (int b = 0; b < batch; b++) {
				for (int i = 0; i < n; i += 997) {
					double expected = (i % 3 + 1) * ((b * n + columns[i]) % 11);
					assertEquals("vector " + b + " element " + i, expected, result[b * n + i]);
				}
			}
		}
	}

	/**
	 * A matrix with many more rows than columns, most rows empty, read element by element
	 * (multiplied by one) equals its dense form on every backend: this is how a sparse schedule,
	 * one row per time step, becomes a dense input.
	 */
	@Test(timeout = 120000)
	public void tallMatrixReadsDense() {
		int rows = 2000;
		int cols = 40;
		int[] offsets = new int[rows + 1];
		int[] columns = new int[rows / 7 * 2];
		int entry = 0;
		for (int i = 0; i < rows; i++) {
			offsets[i] = entry;
			if (i % 7 == 3 && entry + 2 <= columns.length) {
				columns[entry++] = i % cols;
				columns[entry++] = (i * 3 + 1) % cols == i % cols ? (i + 1) % cols : (i * 3 + 1) % cols;
			}
		}
		offsets[rows] = entry;
		int[] stored = Arrays.copyOf(columns, entry);

		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(cols, offsets, stored);
		for (ComputeRequirement backend : backends()) {
			try (PackedCollection values = integers(1, entry + 1).evaluate()) {
				PackedCollection matrix = new PackedCollection(shape(rows, cols), 0, values, 0, order);
				PackedCollection dense = evaluate(cp(matrix).multiply(1.0), backend);
				assertEquals(rows * cols, dense.getShape().getTotalSize());

				double[] actual = dense.toArray(0, rows * cols);
				double[] expected = new double[rows * cols];
				for (int i = 0; i < rows; i++) {
					for (int k = offsets[i]; k < offsets[i + 1]; k++) expected[i * cols + stored[k]] = k + 1;
				}

				for (int i = 0; i < expected.length; i++) {
					assertEquals("element " + i + " on " + backend, expected[i], actual[i]);
				}
			}
		}
	}

	/**
	 * The product of a {@code 300 × 200} matrix holding one full row with a {@code (200, 3)}
	 * matrix is correct. Read through the ordering, every logical element of this matrix is a
	 * search as long as its longest row, and the dense product of it failed to compile; the
	 * product enumerates the 200 entries instead.
	 */
	@Test(timeout = 120000)
	public void matmulLongRow() {
		int rows = 300;
		int cols = 200;
		int[] offsets = new int[rows + 1];
		int[] columns = new int[cols];
		for (int i = 0; i <= rows; i++) offsets[i] = i <= 7 ? 0 : cols;
		for (int j = 0; j < cols; j++) columns[j] = cols - 1 - j;

		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(cols, offsets, columns);
		try (PackedCollection values = integers(0, cols).mod(5).evaluate();
			 PackedCollection x = integers(0, cols * 3).mod(7).evaluate()) {
			PackedCollection matrix = new PackedCollection(shape(rows, cols), 0, values, 0, order);
			PackedCollection y = matmul(cp(matrix), cp(x.reshape(shape(cols, 3)))).evaluate();
			assertEquals(rows * 3, y.getShape().getTotalSize());

			double[] result = y.toArray();
			for (int i = 0; i < rows; i++) {
				for (int w = 0; w < 3; w++) {
					double expected = 0.0;
					if (i == 7) {
						for (int k = 0; k < cols; k++) expected += (k % 5) * ((columns[k] * 3 + w) % 7);
					}

					assertEquals("element (" + i + ", " + w + ")", expected, result[i * 3 + w]);
				}
			}
		}
	}

	/**
	 * Products of a matrix whose rows hold from none to 69 entries, so that rows are empty,
	 * shorter than a SIMD group, a whole number of groups long, and longer than one group with
	 * a remainder, with a vector and with a {@code (cols, 3)} matrix, and the vector product
	 * consumed by an addition evaluated with and without optimization, are exact on every
	 * backend. On a backend that distributes the entries of each row across the lanes of a SIMD
	 * group, every lane reads a different subset of the row and the lanes' partial sums are
	 * combined, so each case checks that no entry is lost or counted twice.
	 */
	@Test(timeout = 120000)
	public void matmulRowsOfVariedLength() {
		int rows = 210;
		int cols = 100;
		int[] offsets = rowsOfVariedLength(rows);
		int[] columns = new int[offsets[rows]];
		for (int i = 0; i < rows; i++) {
			for (int k = offsets[i]; k < offsets[i + 1]; k++) columns[k] = (i * 13 + (k - offsets[i]) * 7) % cols;
		}

		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(cols, offsets, columns);
		for (ComputeRequirement backend : backends()) {
			try (PackedCollection values = integers(0, offsets[rows]).mod(5).evaluate();
				 PackedCollection x = integers(0, cols * 3).mod(7).evaluate()) {
				PackedCollection matrix = new PackedCollection(shape(rows, cols), 0, values, 0, order);
				PackedCollection vector = x.range(shape(cols));
				PackedCollection columnsOfThree = x.reshape(shape(cols, 3));

				double[] product = evaluate(matmul(cp(matrix), cp(vector)), backend).toArray(0, rows);
				double[] wide = evaluate(matmul(cp(matrix), cp(columnsOfThree)), backend).toArray(0, rows * 3);
				double[] shifted = evaluate(matmul(cp(matrix), cp(vector)).add(c(1.0)), backend).toArray(0, rows);
				double[] embedded = evaluateUnoptimized(matmul(cp(matrix), cp(vector)).add(c(1.0)), backend)
						.toArray(0, rows);

				for (int i = 0; i < rows; i++) {
					double expected = 0.0;
					double[] expectedWide = new double[3];
					for (int k = offsets[i]; k < offsets[i + 1]; k++) {
						expected += (k % 5) * (columns[k] % 7);
						for (int w = 0; w < 3; w++) expectedWide[w] += (k % 5) * ((columns[k] * 3 + w) % 7);
					}

					assertEquals("row " + i + " on " + backend, expected, product[i]);
					assertEquals("shifted row " + i + " on " + backend, expected + 1.0, shifted[i]);
					assertEquals("embedded row " + i + " on " + backend, expected + 1.0, embedded[i]);
					for (int w = 0; w < 3; w++) {
						assertEquals("row " + i + " column " + w + " on " + backend, expectedWide[w], wide[i * 3 + w]);
					}
				}
			}
		}
	}

	/**
	 * On Metal, the kernel of a sparse product distributes the entries of each row across the
	 * lanes of a SIMD group: its generated source sums the lanes' partial sums with
	 * {@code simd_sum} once, and the product is exact.
	 */
	@Test(timeout = 120000)
	public void metalMatmulSumsRowsAcrossLanes() {
		if (!Hardware.getLocalHardware().isAvailable(ComputeRequirement.MTL)) {
			log("skipping, Metal is not available");
			return;
		}

		int rows = 140;
		int cols = 80;
		int[] offsets = rowsOfVariedLength(rows);
		int[] columns = new int[offsets[rows]];
		for (int i = 0; i < rows; i++) {
			for (int k = offsets[i]; k < offsets[i + 1]; k++) columns[k] = (k - offsets[i]) % cols;
		}

		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(cols, offsets, columns);
		OperationProfileNode profile = new OperationProfileNode("segmented_sum_lanes");

		try (PackedCollection values = integers(0, offsets[rows]).mod(3).evaluate();
			 PackedCollection x = integers(0, cols).mod(4).evaluate()) {
			PackedCollection matrix = new PackedCollection(shape(rows, cols), 0, values, 0, order);
			Hardware.getLocalHardware().assignProfile(profile);
			double[] product;

			try {
				product = evaluate(matmul(cp(matrix), cp(x)), ComputeRequirement.MTL).toArray(0, rows);
			} finally {
				Hardware.getLocalHardware().clearProfile();
			}

			for (int i = 0; i < rows; i++) {
				double expected = 0.0;
				for (int k = offsets[i]; k < offsets[i + 1]; k++) expected += (k % 3) * (columns[k] % 4);
				assertEquals("row " + i, expected, product[i]);
			}
		}

		List<String> sources = profile.getOperationSources().values().stream()
				.flatMap(List::stream).map(OperationSource::getSource)
				.filter(s -> s.contains("simd_sum(")).collect(Collectors.toList());
		assertEquals("one kernel sums across lanes", 1, sources.size());
		assertEquals("the lanes sum once", 1, sources.get(0).split("simd_sum\\(", -1).length - 1);
	}

	/**
	 * Returns the row offsets of a matrix in which row {@code i} holds {@code i % 70} entries.
	 *
	 * @param rows the number of rows
	 * @return the {@code rows + 1} offsets
	 */
	private static int[] rowsOfVariedLength(int rows) {
		int[] offsets = new int[rows + 1];
		for (int i = 0; i < rows; i++) offsets[i + 1] = offsets[i] + i % 70;
		return offsets;
	}
}
