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

import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.IndexOfMaxComputation;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Tests {@code CollectionFeatures.indicesOfMax}: the positions of the largest values of a
 * vector, largest first, with ties going to the earlier position, and its agreement with
 * {@code indexOfMax} at {@code k = 1}; and {@code CollectionFeatures.largestMask}, which marks
 * the largest values of every row.
 */
public class IndicesOfMaxTest extends TestSuiteBase implements AllocationTestFeatures {

	/** The chosen positions are those of the largest values, in descending order of value. */
	@Test(timeout = 60000)
	public void choosesTheLargestInDescendingOrder() {
		PackedCollection values = pack(0.1, 0.7, -2.0, 0.3, 0.9, 0.05);
		PackedCollection chosen = indicesOfMax(cp(values), 3).evaluate();
		assertPositions(chosen, 4, 1, 3);
	}

	/**
	 * Ranking a large row stores no {@code [size, size]} grid: once the mask has been evaluated,
	 * everything allocated for it, including any constant kept for later evaluations, is smaller
	 * than one byte per pair of positions.
	 */
	@Test(timeout = 60000)
	public void ranksALargeRowWithoutStoringTheGrid() {
		int size = 1024;
		PackedCollection values = new PackedCollection(shape(size)).randnFill();
		CollectionProducer mask = largestMask(cp(values), 20);

		Set<NativeRef<?>> baseline = allocatedBlocks();
		Evaluable<? extends PackedCollection> evaluable = Process.optimized(mask).get();
		PackedCollection marked = evaluable.evaluate();
		long left = allocatedSince(baseline);

		Assert.assertEquals(20.0, Arrays.stream(marked.toArray()).sum(), 0.0);
		Assert.assertTrue("Ranking " + size + " values left " + left + " bytes allocated",
				left < (long) size * size);
		Reference.reachabilityFence(evaluable);
	}

	/**
	 * The grid is not stored when the values are themselves computed, as masked logits are: the
	 * optimizer gives no kernel of its own to any part of the ranking that holds a value for every
	 * pair of positions, so no buffer of that size exists even while the mask is evaluated.
	 */
	@Test(timeout = 60000)
	public void ranksComputedValuesWithoutStoringTheGrid() {
		int size = 1024;
		PackedCollection values = new PackedCollection(shape(size)).randnFill();
		CollectionProducer even = equals(mod(integers(0, size), c(2.0)), c(0.0), cp(values), c(-1e9));
		Process<?, ?> optimized = (Process<?, ?>) Process.optimized(largestMask(even, 20));

		List<Process<?, ?>> isolated = new ArrayList<>();
		appendIsolated(optimized, isolated);
		log("isolated=" + isolated.size());
		Assert.assertFalse("the optimizer isolated nothing, so the check is empty", isolated.isEmpty());
		isolated.forEach(process -> Assert.assertTrue("a grid of " + shape((Producer<?>) process) + " is stored",
				shape((Producer<?>) process).getTotalSizeLong() < (long) size * size));

		double[] marked = largestMask(even, 20).evaluate().toArray();
		Assert.assertEquals(20.0, Arrays.stream(marked).sum(), 0.0);
		for (int i = 1; i < size; i += 2) {
			Assert.assertEquals("position " + i + " is masked", 0.0, marked[i], 0.0);
		}
	}

	/**
	 * Appends every process of a tree that is evaluated by a kernel of its own.
	 *
	 * @param process  the root of the tree
	 * @param isolated receives the isolated processes
	 */
	private void appendIsolated(Process<?, ?> process, List<Process<?, ?>> isolated) {
		if (process instanceof Isolated) isolated.add(process);
		for (Process<?, ?> child : process.getChildren()) appendIsolated(child, isolated);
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
	 * {@code largestMask} chooses in each row independently, marking the {@code k} largest with
	 * ties going to the earlier position, for a {@code k} supplied as an input of one computation:
	 * a {@code k} of zero marks nothing and one of at least the row's size marks everything.
	 */
	@Test(timeout = 60000)
	public void masksTheLargestOfEveryRow() {
		PackedCollection values = pack(9.0, 0.5, -2.0, 3.0, 0.5, 1.0,
				0.0, 1.0, 2.0, 3.0, 4.0, 5.0).reshape(shape(2, 6));
		int[] ranks = { 0, 3, 5, 1, 4, 2, 5, 4, 3, 2, 1, 0 };
		PackedCollection count = new PackedCollection(1);
		Evaluable<PackedCollection> mask = largestMask(cp(values), cp(count)).get();

		for (int k = 0; k <= 7; k++) {
			count.fill(k);
			PackedCollection marked = mask.evaluate();
			Assert.assertEquals(shape(2, 6), marked.getShape());

			double[] actual = marked.toArray();
			for (int i = 0; i < ranks.length; i++) {
				Assert.assertEquals("k=" + k + " position " + i, ranks[i] < k ? 1.0 : 0.0, actual[i], 0.0);
			}
		}
	}

	/**
	 * A {@code k} given as a number requests the computation a producer of that number requests:
	 * the two forms build the same computation with the same signature, not merely equal results.
	 */
	@Test(timeout = 60000)
	public void largestMaskIsOneComputationForBothForms() {
		PackedCollection values = new PackedCollection(shape(3, 16)).randnFill();
		CollectionProducer fixed = largestMask(cp(values), 5);
		CollectionProducer supplied = largestMask(cp(values), c(5));

		Assert.assertEquals(supplied.getClass(), fixed.getClass());
		Assert.assertNotNull(Signature.of(fixed));
		Assert.assertEquals(Signature.of(supplied), Signature.of(fixed));

		double[] mask = fixed.evaluate().toArray();
		for (int row = 0; row < 3; row++) {
			Assert.assertEquals("row " + row, 5.0, Arrays.stream(mask, row * 16, (row + 1) * 16).sum(), 0.0);
		}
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
