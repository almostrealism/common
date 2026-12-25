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

import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.IndexOfMaxComputation;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests {@code CollectionFeatures.indicesOfMax}: the positions of the largest values of a
 * vector, largest first, with ties going to the earlier position, and its agreement with
 * {@code indexOfMax} at {@code k = 1}; and {@code CollectionFeatures.ranks}, the row-wise ranking
 * that {@code largestMask} selects from.
 */
public class IndicesOfMaxTest extends TestSuiteBase {

	/** The chosen positions are those of the largest values, in descending order of value. */
	@Test(timeout = 60000)
	public void choosesTheLargestInDescendingOrder() {
		PackedCollection values = pack(0.1, 0.7, -2.0, 0.3, 0.9, 0.05);
		PackedCollection chosen = indicesOfMax(cp(values), 3).evaluate();
		assertPositions(chosen, 4, 1, 3);
	}

	/** Equal values are chosen in position order, and no position is chosen twice. */
	@Test(timeout = 60000)
	public void tiesGoToTheEarlierPosition() {
		PackedCollection values = pack(0.5, 0.2, 0.5, 0.5, 0.1);
		PackedCollection chosen = indicesOfMax(cp(values), 4).evaluate();
		assertPositions(chosen, 0, 2, 3, 1);
	}

	/**
	 * {@code indicesOfMax(x, 1)} selects the same position as {@code indexOfMax(x)} — the first
	 * occurrence of the maximum — for both a plain maximum and a tie, so the two never disagree on
	 * the top position they name.
	 */
	@Test(timeout = 60000)
	public void singlePositionMatchesIndexOfMax() {
		assertSinglePositionMatchesIndexOfMax(pack(0.1, 0.7, -2.0, 0.3, 0.9, 0.05));
		assertSinglePositionMatchesIndexOfMax(pack(0.5, 0.2, 0.5, 0.5, 0.1));
	}

	/**
	 * Asserts that {@code indicesOfMax(values, 1)} names the same position as {@code indexOfMax}.
	 *
	 * @param values the vector to compare the two selections on
	 */
	private void assertSinglePositionMatchesIndexOfMax(PackedCollection values) {
		double top = indicesOfMax(cp(values), 1).evaluate().toArray()[0];
		double max = indexOfMax(cp(values)).evaluate().toArray()[0];
		Assert.assertEquals("indicesOfMax(x, 1) and indexOfMax(x) disagree", max, top, 0.0);
	}

	/**
	 * {@code indicesOfMax(x, 1)} is the {@code indexOfMax(x)} computation itself, not a different
	 * program that selects the same position: it is an {@link IndexOfMaxComputation} whose
	 * signature (the key its compiled kernel is identified by) equals that of {@code indexOfMax(x)},
	 * with the same output shape. A shaped input read as one vector is also searched by
	 * {@code indexOfMax}, never by the rank grid.
	 */
	@Test(timeout = 60000)
	public void singlePositionIsTheIndexOfMaxComputation() {
		PackedCollection values = pack(0.1, 0.7, -2.0, 0.3, 0.9, 0.05);
		CollectionProducer top = indicesOfMax(cp(values), 1);
		CollectionProducer max = indexOfMax(cp(values));

		Assert.assertTrue("indicesOfMax(x, 1) is " + top.getClass().getSimpleName(),
				top instanceof IndexOfMaxComputation);
		Assert.assertNotNull(Signature.of(max));
		Assert.assertEquals(Signature.of(max), Signature.of(top));
		Assert.assertEquals(shape(max), shape(top));

		PackedCollection grid = new PackedCollection(shape(2, 3)).randnFill();
		CollectionProducer shaped = indicesOfMax(cp(grid), 1);
		Assert.assertTrue("indicesOfMax(grid, 1) is " + shaped.getClass().getSimpleName(),
				shaped instanceof IndexOfMaxComputation);
		Assert.assertEquals(indexOfMax(cp(grid.reshape(shape(6)))).evaluate().toDouble(0),
				shaped.evaluate().toDouble(0), 0.0);
	}

	/** The eight largest positions of a random 128-element vector agree with a selection made on the host. */
	@Test(timeout = 60000)
	public void ordersARandomVector() {
		int size = 128;
		int k = 8;
		PackedCollection values = new PackedCollection(shape(size)).randnFill();
		PackedCollection chosen = indicesOfMax(cp(values), k).evaluate();

		double[] host = values.toArray();
		boolean[] taken = new boolean[size];
		int[] expected = new int[k];
		for (int s = 0; s < k; s++) {
			int best = -1;
			for (int i = 0; i < size; i++) {
				if (!taken[i] && (best < 0 || host[i] > host[best])) best = i;
			}
			taken[best] = true;
			expected[s] = best;
		}
		assertPositions(chosen, expected);
	}

	/**
	 * {@code ranks} gives every value of each row its place in descending order, ties going to
	 * the earlier position, independently for every row.
	 */
	@Test(timeout = 60000)
	public void ranksEveryRowLargestFirst() {
		PackedCollection values = pack(9.0, 0.5, -2.0, 3.0, 0.5, 1.0,
				0.0, 1.0, 2.0, 3.0, 4.0, 5.0).reshape(shape(2, 6));
		PackedCollection ranks = ranks(cp(values)).evaluate();

		Assert.assertEquals(shape(2, 6), ranks.getShape());
		assertPositions(ranks.reshape(shape(12)), 0, 3, 5, 1, 4, 2, 5, 4, 3, 2, 1, 0);
	}

	/**
	 * A value is marked by {@code largestMask(x, k)} exactly when its rank is less than
	 * {@code k}, so a {@code k} supplied as an input of the computation selects the same values.
	 */
	@Test(timeout = 60000)
	public void rankBelowCountIsTheLargestMask() {
		PackedCollection values = new PackedCollection(shape(3, 16)).randnFill();
		PackedCollection count = pack(5.0);
		double[] mask = largestMask(cp(values), 5).evaluate().toArray();
		double[] selected = lessThan(ranks(cp(values)), cp(count), c(1.0), c(0.0)).evaluate().toArray();
		Assert.assertArrayEquals(mask, selected, 0.0);
	}

	/** A request for no positions, or for more positions than there are values, is rejected. */
	@Test(timeout = 60000)
	public void rejectsAnOutOfRangeCount() {
		PackedCollection values = pack(1.0, 2.0);
		for (int k : new int[] { 0, 3 }) {
			try {
				indicesOfMax(cp(values), k);
				Assert.fail("choosing " + k + " of 2 values was accepted");
			} catch (IllegalArgumentException expected) {
				log("rejected k=" + k + ": " + expected.getMessage());
			}
		}
	}

	/**
	 * Asserts the chosen positions, in order.
	 *
	 * @param chosen   the evaluated selection
	 * @param expected the positions it should hold
	 */
	private void assertPositions(PackedCollection chosen, int... expected) {
		Assert.assertEquals(expected.length, chosen.getShape().getTotalSize());
		double[] actual = chosen.toArray();
		for (int s = 0; s < expected.length; s++) {
			Assert.assertEquals("slot " + s, expected[s], actual[s], 0.0);
		}
	}
}
