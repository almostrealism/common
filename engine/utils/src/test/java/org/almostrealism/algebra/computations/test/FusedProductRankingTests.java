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

package org.almostrealism.algebra.computations.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Checks that a per-row ranking built from {@code repeat} grids reads a matrix product
 * correctly when the product is fused into the ranking expression, for batches with fewer,
 * as many and more rows than the matrix has output members.
 *
 * <p>Each row of the product is compared with every other value of the same row, through a
 * {@code [rows, members, members]} grid of the row repeated along a new axis, and the
 * comparisons are summed into a rank. The reference is the same expression over the product
 * evaluated first, so the two differ only in whether the product is fused.</p>
 *
 * <p>Fused, every element of the product is a sum of {@code WIDTH} terms that appears twice in
 * the comparison, once read through each grid. Both copies must add their terms in the same
 * order, or rounding makes a value compare greater than itself and the rank of every row is
 * off by one.</p>
 */
public class FusedProductRankingTests extends TestSuiteBase {
	/** The number of output members of the product (rows of the matrix). */
	private static final int MEMBERS = 4;

	/** The width of every input row (columns of the matrix). */
	private static final int WIDTH = 16;

	/**
	 * Builds the product of a {@code [MEMBERS, WIDTH]} matrix with each of {@code rows} input
	 * rows, in the {@code [rows, MEMBERS]} shape a routing layer gives its scores.
	 */
	private CollectionProducer product(PackedCollection matrix, PackedCollection input, int rows) {
		return matmul(p(matrix), reshape(shape(rows, WIDTH).traverse(1), p(input)))
				.reshape(shape(rows, MEMBERS));
	}

	/**
	 * The grid holding, at {@code [r, i, j]}, value {@code j} of row {@code r}.
	 */
	private CollectionProducer otherGrid(Producer<PackedCollection> values, int rows) {
		return repeat(MEMBERS, c(values).reshape(shape(rows, MEMBERS)).traverse(1))
				.reshape(shape(rows, MEMBERS, MEMBERS));
	}

	/**
	 * The grid holding, at {@code [r, i, j]}, value {@code i} of row {@code r}.
	 */
	private CollectionProducer ownGrid(Producer<PackedCollection> values, int rows) {
		return repeat(MEMBERS, c(values).reshape(shape(rows, MEMBERS, 1)).traverse(2))
				.reshape(shape(rows, MEMBERS, MEMBERS));
	}

	/**
	 * The grid holding, at {@code [r, i, j]}, one where value {@code j} of row {@code r} is
	 * larger than value {@code i} of the same row, and zero elsewhere.
	 */
	private CollectionProducer comparisonGrid(Producer<PackedCollection> values, int rows) {
		return greaterThan(otherGrid(values, rows), ownGrid(values, rows), c(1.0), c(0.0));
	}

	/**
	 * The rank of every value within its row: how many values of the same row are larger.
	 */
	private CollectionProducer rank(Producer<PackedCollection> values, int rows) {
		return comparisonGrid(values, rows).traverse(2).sum().reshape(shape(rows, MEMBERS));
	}

	/**
	 * One where a value is among the two largest of its row, and zero elsewhere: the routing
	 * mask a top-2 choice gives.
	 */
	private CollectionProducer topTwoMask(Producer<PackedCollection> values, int rows) {
		return greaterThan(rank(values, rows),
				repeat(rows * MEMBERS, c(1.5)).reshape(shape(rows, MEMBERS)), c(0.0), c(1.0));
	}

	/**
	 * Asserts that one grid-building expression over the fused product equals the same
	 * expression over the product evaluated first.
	 */
	private void assertMatchesEvaluatedProduct(String label, int rows, GridBuilder builder) {
		PackedCollection matrix = new PackedCollection(shape(MEMBERS, WIDTH)).randFill();
		PackedCollection input = new PackedCollection(shape(1, rows, WIDTH)).randFill();

		PackedCollection fused = builder.build(product(matrix, input, rows), rows).evaluate();
		PackedCollection scores = product(matrix, input, rows).evaluate();
		PackedCollection expected = builder.build(cp(scores), rows).evaluate();

		assertEquals(label + " size", expected.getShape().getTotalSize(), fused.getShape().getTotalSize());
		assertEquals(label + " rows=" + rows, 0.0, largestDeviation(expected, fused), 1e-5);
	}

	/** Builds a grid expression from the scores. */
	private interface GridBuilder {
		/**
		 * Builds the expression.
		 *
		 * @param values the {@code [rows, MEMBERS]} scores
		 * @param rows   the number of rows
		 * @return the expression
		 */
		CollectionProducer build(Producer<PackedCollection> values, int rows);
	}

	/** The repeated-row grid over a fused product with fewer rows than members. */
	@Test(timeout = 120000)
	public void otherGridFewerRows() {
		assertMatchesEvaluatedProduct("other", MEMBERS - 1, this::otherGrid);
	}

	/** The repeated-row grid over a fused product with as many rows as members. */
	@Test(timeout = 120000)
	public void otherGridEqualRows() {
		assertMatchesEvaluatedProduct("other", MEMBERS, this::otherGrid);
	}

	/** The repeated-row grid over a fused product with more rows than members. */
	@Test(timeout = 120000)
	public void otherGridMoreRows() {
		assertMatchesEvaluatedProduct("other", MEMBERS + 2, this::otherGrid);
	}

	/** The repeated-value grid over a fused product with fewer rows than members. */
	@Test(timeout = 120000)
	public void ownGridFewerRows() {
		assertMatchesEvaluatedProduct("own", MEMBERS - 1, this::ownGrid);
	}

	/** The repeated-value grid over a fused product with as many rows as members. */
	@Test(timeout = 120000)
	public void ownGridEqualRows() {
		assertMatchesEvaluatedProduct("own", MEMBERS, this::ownGrid);
	}

	/** The repeated-value grid over a fused product with more rows than members. */
	@Test(timeout = 120000)
	public void ownGridMoreRows() {
		assertMatchesEvaluatedProduct("own", MEMBERS + 2, this::ownGrid);
	}

	/** The comparison grid over a fused product with fewer rows than members. */
	@Test(timeout = 120000)
	public void comparisonGridFewerRows() {
		assertMatchesEvaluatedProduct("comparison", MEMBERS - 1, this::comparisonGrid);
	}

	/** The comparison grid over a fused product with as many rows as members. */
	@Test(timeout = 120000)
	public void comparisonGridEqualRows() {
		assertMatchesEvaluatedProduct("comparison", MEMBERS, this::comparisonGrid);
	}

	/** The comparison grid over a fused product with more rows than members. */
	@Test(timeout = 120000)
	public void comparisonGridMoreRows() {
		assertMatchesEvaluatedProduct("comparison", MEMBERS + 2, this::comparisonGrid);
	}

	/** The per-row rank over a fused product with fewer rows than members. */
	@Test(timeout = 120000)
	public void rankFewerRows() {
		assertMatchesEvaluatedProduct("rank", MEMBERS - 1, this::rank);
	}

	/** The per-row rank over a fused product with as many rows as members. */
	@Test(timeout = 120000)
	public void rankEqualRows() {
		assertMatchesEvaluatedProduct("rank", MEMBERS, this::rank);
	}

	/** The per-row rank over a fused product with more rows than members. */
	@Test(timeout = 120000)
	public void rankMoreRows() {
		assertMatchesEvaluatedProduct("rank", MEMBERS + 2, this::rank);
	}

	/** The top-2 mask over a fused product with fewer rows than members. */
	@Test(timeout = 120000)
	public void topTwoMaskFewerRows() {
		assertMatchesEvaluatedProduct("mask", MEMBERS - 1, this::topTwoMask);
	}

	/** The top-2 mask over a fused product with as many rows as members. */
	@Test(timeout = 120000)
	public void topTwoMaskEqualRows() {
		assertMatchesEvaluatedProduct("mask", MEMBERS, this::topTwoMask);
	}

	/** The top-2 mask over a fused product with more rows than members. */
	@Test(timeout = 120000)
	public void topTwoMaskMoreRows() {
		assertMatchesEvaluatedProduct("mask", MEMBERS + 2, this::topTwoMask);
	}
}
