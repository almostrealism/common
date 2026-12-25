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
 * Compares every value of a fused floating-point expression with itself, read through two
 * differently indexed {@code repeat} grids.
 *
 * <p>For every row {@code r} and member {@code i}, the grid at {@code [r, i, i]} compares value
 * {@code i} of row {@code r} with itself. {@code x > x} is false for every finite {@code x}, so
 * the diagonal of the comparison grid must be all zeros, whatever the input values. When the
 * expression is fused into the comparison, each side inlines its own copy of it; the two copies
 * must evaluate their operands in the same order, or rounding makes a value larger than itself.</p>
 */
public class FusedProductSelfComparisonTests extends TestSuiteBase {
	/** The number of members of every row. */
	private static final int MEMBERS = 4;

	/** The number of rows. */
	private static final int ROWS = 6;

	/**
	 * The grid holding, at {@code [r, i, j]}, value {@code j} of row {@code r}.
	 */
	private CollectionProducer otherGrid(Producer<PackedCollection> values) {
		return repeat(MEMBERS, c(values).reshape(shape(ROWS, MEMBERS)).traverse(1))
				.reshape(shape(ROWS, MEMBERS, MEMBERS));
	}

	/**
	 * The grid holding, at {@code [r, i, j]}, value {@code i} of row {@code r}.
	 */
	private CollectionProducer ownGrid(Producer<PackedCollection> values) {
		return repeat(MEMBERS, c(values).reshape(shape(ROWS, MEMBERS, 1)).traverse(2))
				.reshape(shape(ROWS, MEMBERS, MEMBERS));
	}

	/**
	 * Asserts that no value of the fused expression compares greater than itself.
	 */
	private void assertDiagonalFalse(String label, CollectionProducer values) {
		PackedCollection grid = greaterThan(otherGrid(values), ownGrid(values), c(1.0), c(0.0)).evaluate();

		for (int r = 0; r < ROWS; r++) {
			for (int i = 0; i < MEMBERS; i++) {
				int pos = (r * MEMBERS + i) * MEMBERS + i;
				assertEquals(label + " [" + r + ", " + i + "] > itself", 0.0, grid.toDouble(pos));
			}
		}
	}

	/** A three-factor product of per-element, per-member and per-row values. */
	@Test(timeout = 120000)
	public void threeFactorProduct() {
		PackedCollection a = new PackedCollection(shape(ROWS, MEMBERS)).randFill();
		PackedCollection b = new PackedCollection(shape(MEMBERS)).randFill();
		PackedCollection d = new PackedCollection(shape(ROWS, 1)).randFill();

		CollectionProducer values = cp(a)
				.multiply(repeat(ROWS, cp(b)).reshape(shape(ROWS, MEMBERS)))
				.multiply(repeat(MEMBERS, cp(d).traverse(1)).reshape(shape(ROWS, MEMBERS)));
		assertDiagonalFalse("a*b*d", values);
	}

	/** A three-factor product written with the per-row value first. */
	@Test(timeout = 120000)
	public void threeFactorProductRowFirst() {
		PackedCollection a = new PackedCollection(shape(ROWS, MEMBERS)).randFill();
		PackedCollection b = new PackedCollection(shape(MEMBERS)).randFill();
		PackedCollection d = new PackedCollection(shape(ROWS, 1)).randFill();

		CollectionProducer values = repeat(MEMBERS, cp(d).traverse(1)).reshape(shape(ROWS, MEMBERS))
				.multiply(cp(a))
				.multiply(repeat(ROWS, cp(b)).reshape(shape(ROWS, MEMBERS)));
		assertDiagonalFalse("d*a*b", values);
	}

	/** A four-factor product of the same element read through different shapes. */
	@Test(timeout = 120000)
	public void fourFactorProduct() {
		PackedCollection a = new PackedCollection(shape(ROWS, MEMBERS)).randFill();
		PackedCollection b = new PackedCollection(shape(MEMBERS)).randFill();
		PackedCollection d = new PackedCollection(shape(ROWS, 1)).randFill();
		PackedCollection e = new PackedCollection(shape(ROWS, MEMBERS)).randFill();

		CollectionProducer values = cp(a).multiply(cp(e).exp())
				.multiply(repeat(ROWS, cp(b)).reshape(shape(ROWS, MEMBERS)))
				.multiply(repeat(MEMBERS, cp(d).traverse(1)).reshape(shape(ROWS, MEMBERS)));
		assertDiagonalFalse("a*exp(e)*b*d", values);
	}

	/**
	 * A product with a nested two-factor product as one factor, which is merged into the
	 * outer product, and the same nested product inside an exponential as another.
	 */
	@Test(timeout = 120000)
	public void nestedProductFactors() {
		PackedCollection a = new PackedCollection(shape(ROWS, MEMBERS)).randFill();
		PackedCollection b = new PackedCollection(shape(MEMBERS)).randFill();
		PackedCollection d = new PackedCollection(shape(ROWS, 1)).randFill();

		CollectionProducer bd = repeat(ROWS, cp(b)).reshape(shape(ROWS, MEMBERS))
				.multiply(repeat(MEMBERS, cp(d).traverse(1)).reshape(shape(ROWS, MEMBERS)));
		CollectionProducer values = cp(a).multiply(bd.exp()).multiply(bd);
		assertDiagonalFalse("a*exp(b*d)*(b*d)", values);
	}
}
