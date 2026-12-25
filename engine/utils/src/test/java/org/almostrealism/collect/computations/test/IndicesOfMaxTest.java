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
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;

/**
 * Tests {@code CollectionFeatures.indicesOfMax}: the positions of the largest values of a
 * vector, largest first, with ties going to the earlier position, and its agreement with
 * {@code indexOfMax} at {@code k = 1}.
 */
public class IndicesOfMaxTest extends TestSuiteBase implements CompilationMeasurementFeatures {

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
	 * A shaped collection that its traversal makes one group, a {@code (2, 3)} matrix traversed at
	 * axis 0, asks {@code indicesOfMax(x, 1)} and {@code indexOfMax(x)} for the same thing, and
	 * both build the same computation over the same input with one signature: the input is not
	 * reshaped to a vector first. The position is the one in the flattened order, and ties go to
	 * the earlier position.
	 */
	@Test(timeout = 60000)
	public void shapedSingleGroupIsTheIndexOfMaxComputation() {
		PackedCollection grid = pack(0.5, 0.9, -1.0, 0.9, 0.2, 0.1).reshape(shape(2, 3));
		CollectionProducer x = cp(grid).traverse(0);
		CollectionProducer top = indicesOfMax(x, 1);
		CollectionProducer max = indexOfMax(x);

		Assert.assertEquals(IndexOfMaxComputation.class, top.getClass());
		Assert.assertNotNull(Signature.of(max));
		Assert.assertEquals(Signature.of(max), Signature.of(top));
		Assert.assertEquals(shape(max), shape(top));
		Assert.assertEquals(1.0, top.evaluate().toDouble(0), 0.0);
		Assert.assertEquals(1.0, max.evaluate().toDouble(0), 0.0);
	}

	/**
	 * A collection traversed into several groups is a different request for the two methods:
	 * {@code indexOfMax} searches each group, while {@code indicesOfMax(x, 1)} reads the whole
	 * collection as one vector, so only the latter is reshaped first.
	 */
	@Test(timeout = 60000)
	public void severalGroupsAreReadAsOneVector() {
		PackedCollection grid = pack(0.5, 0.9, -1.0, 0.3, 0.2, 1.1).reshape(shape(2, 3));
		CollectionProducer rows = cp(grid).traverse(1);

		Assert.assertEquals(2, shape(indexOfMax(rows)).getTotalSize());
		Assert.assertEquals(1, shape(indicesOfMax(rows, 1)).getTotalSize());
		Assert.assertEquals(5.0, indicesOfMax(rows, 1).evaluate().toDouble(0), 0.0);
	}

	/**
	 * Compares, on a fixed {@code (64, 64)} case read as one group, the program the shaped
	 * request builds now (the search over the collection as it is) with the one it built before
	 * (the search over a reshaped view of it): their kernel sizes and run times are logged, and
	 * they choose the same position.
	 */
	@Test(timeout = 120000)
	public void shapedProgramsCompared() {
		PackedCollection grid = sin(integers(0, 64 * 64).multiply(1.37)).reshape(shape(64, 64)).evaluate();
		CompilationMeasurement direct = measureProgram("indexOfMax/shaped",
				indicesOfMax(cp(grid).traverse(0), 1), 20);
		CompilationMeasurement reshaped = measureProgram("indexOfMax/reshaped",
				indexOfMax(reshape(shape(64 * 64), cp(grid))), 20);
		Assert.assertEquals(reshaped.getOutput().toDouble(0), direct.getOutput().toDouble(0), 0.0);
	}

	/**
	 * Edge values of the top-k search, which the host-side {@code topK(double[], int)} for
	 * host-computed values handles differently: negative infinities are chosen like any other
	 * value, after every finite value, so exactly {@code k} distinct positions are always
	 * returned, where the host search returns fewer. The order among equal infinities is not position order on every
	 * backend (a kernel compiled with fast math does not compare infinities reliably), so only the
	 * set of their positions is asserted.
	 */
	@Test(timeout = 60000)
	public void negativeInfinitiesAreChosen() {
		double ninf = Double.NEGATIVE_INFINITY;
		PackedCollection values = pack(ninf, 0.5, ninf, -2.0);
		double[] chosen = indicesOfMax(cp(values), 4).evaluate().toArray();
		log("negative infinity positions=" + Arrays.toString(chosen));

		Assert.assertEquals(1.0, chosen[0], 0.0);
		Assert.assertEquals(3.0, chosen[1], 0.0);
		Assert.assertEquals(2.0, chosen[2] + chosen[3], 0.0);
		Assert.assertEquals(0.0, chosen[2] * chosen[3], 0.0);
		assertPositions(indicesOfMax(cp(values), 1).evaluate(), 1);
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
