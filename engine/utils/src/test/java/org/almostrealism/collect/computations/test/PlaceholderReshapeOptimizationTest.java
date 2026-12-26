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

package org.almostrealism.collect.computations.test;

import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests that a graph over an input placeholder wrapped by {@code c(...)} optimizes and
 * evaluates the same way the graph over a collection provider does, when the placeholder
 * is transposed or multiplied as a matrix: isolation regenerates the reshape that
 * {@code c(...)} wraps the placeholder in over the isolated placeholder.
 */
public class PlaceholderReshapeOptimizationTest extends TestSuiteBase {

	/** Rows of the input. */
	private static final int ROWS = 5;

	/** Columns of the input. */
	private static final int COLS = 12;

	/** Returns an input whose element {@code (r, c)} is {@code r * COLS + c + 1}. */
	private PackedCollection input() {
		return integers(1, ROWS * COLS + 1).reshape(shape(ROWS, COLS)).evaluate();
	}

	/** Optimizes the graph, compiles it and evaluates it with the input as argument 0. */
	private PackedCollection evaluateOptimized(Producer<PackedCollection> graph, PackedCollection in) {
		Evaluable<? extends PackedCollection> ev = Process.optimized(graph).get();
		return ev.evaluate(in);
	}

	/**
	 * The row sums of the transposed placeholder, {@code c(v).transpose().sum(1)}, are
	 * the column sums of the input.
	 */
	@Test(timeout = 120000)
	public void transposedPlaceholderOptimizes() {
		PackedCollection in = input();
		CollectionProducer graph = c(v(shape(ROWS, COLS), 0)).transpose().sum(1);

		PackedCollection out = evaluateOptimized(graph, in);
		assertEquals(COLS, out.getShape().getTotalSize());
		for (int c = 0; c < COLS; c++) {
			double expected = 0;
			for (int r = 0; r < ROWS; r++) expected += in.toDouble(r * COLS + c);
			assertEquals(expected, out.toDouble(c));
		}
	}

	/**
	 * A row placeholder times the matrix placeholder, both wrapped by {@code c(...)}:
	 * {@code matmul(c(row), c(v))}.
	 */
	@Test(timeout = 120000)
	public void matmulOfTwoWrappedPlaceholdersOptimizes() {
		PackedCollection in = input();
		PackedCollection row = integers(1, ROWS + 1).reshape(shape(1, ROWS)).evaluate();
		CollectionProducer graph = matmul(c(v(shape(1, ROWS), 1)), c(v(shape(ROWS, COLS), 0)));

		PackedCollection out = Process.optimized(graph).get().evaluate(in, row);
		assertEquals(COLS, out.getShape().getTotalSize());
		for (int c = 0; c < COLS; c++) {
			double expected = 0;
			for (int r = 0; r < ROWS; r++) expected += (r + 1) * in.toDouble(r * COLS + c);
			assertEquals(expected, out.toDouble(c));
		}
	}

	/** The placeholder transposed, then multiplied by a constant, keeps the transposed layout. */
	@Test(timeout = 120000)
	public void scaledTransposedPlaceholderOptimizes() {
		PackedCollection in = input();
		CollectionProducer graph = c(v(shape(ROWS, COLS), 0)).transpose().multiply(2.0);

		PackedCollection out = evaluateOptimized(graph, in);
		assertEquals(ROWS * COLS, out.getShape().getTotalSize());
		for (int c = 0; c < COLS; c++) {
			for (int r = 0; r < ROWS; r++) {
				assertEquals(2.0 * in.toDouble(r * COLS + c), out.toDouble(c * ROWS + r));
			}
		}
	}

	/** A row vector times the placeholder matrix, {@code matmul(row, v)}. */
	@Test(timeout = 120000)
	public void matmulOfPlaceholderOptimizes() {
		PackedCollection in = input();
		PackedCollection row = integers(1, ROWS + 1).reshape(shape(1, ROWS)).evaluate();
		CollectionProducer graph = matmul(cp(row), v(shape(ROWS, COLS), 0));

		PackedCollection out = evaluateOptimized(graph, in);
		assertEquals(COLS, out.getShape().getTotalSize());
		for (int c = 0; c < COLS; c++) {
			double expected = 0;
			for (int r = 0; r < ROWS; r++) expected += (r + 1) * in.toDouble(r * COLS + c);
			assertEquals(expected, out.toDouble(c));
		}
	}
}
