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
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.profile.OperationSource;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.IndexOfMaxComputation;
import org.almostrealism.collect.computations.IndexOfMinComputation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Tests {@code CollectionFeatures.indicesOfMax}: the positions of the largest values of a
 * vector, largest first, with ties going to the earlier position, and its agreement with
 * {@code indexOfMax} at {@code k = 1}; and {@code CollectionFeatures.largestMask}, which marks
 * the largest values of every row.
 */
public class IndicesOfMaxTest extends TestSuiteBase
		implements CompilationMeasurementFeatures, AllocationTestFeatures {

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

		assertSameProgram(max, top);
	}

	/**
	 * Every {@code k} is the same computation, parameterised by {@code k}: an
	 * {@link IndexOfMaxComputation} searching for {@code k} positions, never a second program
	 * family for {@code k > 1}.
	 */
	@Test(timeout = 60000)
	public void everyCountIsTheIndexOfMaxComputation() {
		PackedCollection values = new PackedCollection(shape(32)).randnFill();
		for (int k : new int[] { 1, 2, 8, 32 }) {
			CollectionProducer chosen = indicesOfMax(cp(values), k);
			Assert.assertTrue("indicesOfMax(x, " + k + ") is " + chosen.getClass().getSimpleName(),
					chosen instanceof IndexOfMaxComputation);
			Assert.assertEquals(k, ((IndexOfMaxComputation) chosen).getPositionCount());
			Assert.assertEquals(shape(k).getTotalSize(), shape(chosen).getTotalSize());
		}
	}

	/**
	 * The search chooses exactly the positions the rank grid it replaced chose, in the same
	 * order, including the order among equal values, on a 200-element vector of rounded random
	 * values (so that many of them tie) for several {@code k}.
	 */
	@Test(timeout = 120000)
	public void choosesWhatTheRankGridChose() {
		PackedCollection values = new PackedCollection(shape(200)).randnFill();
		PackedCollection rounded = floor(cp(values).multiply(2.0)).evaluate();
		for (int k : new int[] { 2, 7, 31 }) {
			PackedCollection expected = rankGrid(cp(rounded), k).evaluate();
			PackedCollection actual = indicesOfMax(cp(rounded), k).evaluate();
			assertPositions(actual, Arrays.stream(expected.toArray()).mapToInt(p -> (int) p).toArray());
		}
	}

	/**
	 * The selection does not depend on what its destination held before, and it can be evaluated
	 * into a destination of its own shape: every slot is set before the search, so a destination
	 * filled with the position of the smallest value still receives the three largest positions.
	 */
	@Test(timeout = 60000)
	public void ignoresThePriorContentOfTheDestination() {
		PackedCollection values = pack(0.1, 0.7, -2.0, 0.3, 0.9, 0.05);
		PackedCollection destination = new PackedCollection(shape(3)).fill(2.0);
		indicesOfMax(cp(values), 3).get().into(destination).evaluate();
		assertPositions(destination, 4, 1, 3);
	}

	/**
	 * {@code assertSameProgram} distinguishes programs, not values: the rank grid that
	 * {@code indicesOfMax(x, 1)} built before it dispatched to {@code indexOfMax} selects the same
	 * position as {@code indexOfMax(x)}, yet it is a different program and the assertion rejects it.
	 */
	@Test(timeout = 60000)
	public void sameProgramRejectsTheRankGrid() {
		PackedCollection values = pack(0.1, 0.7, -2.0, 0.3, 0.9, 0.05);
		CollectionProducer grid = rankGrid(cp(values), 1);
		Assert.assertEquals(indexOfMax(cp(values)).evaluate().toDouble(0), grid.evaluate().toDouble(0), 0.0);

		log("rank grid rejected: " + assertDifferentProgram(indexOfMax(cp(values)), grid));
	}

	/**
	 * The search for several positions is made per group: for each row of a {@code [4, 40]}
	 * collection traversed at its rows, with values drawn from few levels so that most of them tie,
	 * the five largest positions of the row match a host selection of that row, and the five
	 * smallest positions match a host selection of the negated row.
	 */
	@Test(timeout = 60000)
	public void searchesEachGroup() {
		int groups = 4;
		int size = 40;
		int k = 5;
		PackedCollection values = integers(0, groups * size).multiply(13.0).mod(c(7.0))
				.reshape(shape(groups, size)).evaluate();
		PackedCollection largest = new IndexOfMaxComputation(cp(values).traverse(1), k).evaluate();
		PackedCollection smallest = new IndexOfMinComputation(cp(values).traverse(1), k).evaluate();
		PackedCollection negated = cp(values).minus().evaluate();

		Assert.assertEquals(groups * k, largest.getShape().getTotalSize());
		for (int g = 0; g < groups; g++) {
			assertPositions(largest.range(shape(k), g * k),
					hostSelection(values.range(shape(size), g * size), k));
			assertPositions(smallest.range(shape(k), g * k),
					hostSelection(negated.range(shape(size), g * size), k));
		}
	}

	/**
	 * A search for several positions read by a consumer gives the same positions whether it is
	 * embedded in the consumer's kernel or isolated in its own. Without optimization, each output
	 * element is computed by the search's per-element expression, which repeats the insertion for
	 * its group and selects its own slot. With optimization, the search compiles to its own kernel.
	 * The check covers both the maximum and the minimum over several groups with ties. The
	 * groups are small because the embedded expression is the search unrolled per element, and
	 * its size grows exponentially with the group size: that is why the optimizer isolates it.
	 */
	@Test(timeout = 120000)
	public void embeddedSearchMatchesIsolatedSearch() {
		assertEmbeddedMatchesIsolated(3, 6, 3);
	}

	/**
	 * The embedded and the isolated search also agree when they choose every position of a group,
	 * or all but one, so that no slot stays vacant: each group is then sorted, ties in position
	 * order.
	 */
	@Test(timeout = 120000)
	public void embeddedSearchMatchesIsolatedSearchOfWholeGroup() {
		assertEmbeddedMatchesIsolated(3, 4, 3);
		assertEmbeddedMatchesIsolated(3, 4, 4);
	}

	/**
	 * Asserts that searches for the {@code k} largest and the {@code k} smallest values of each group
	 * give the positions a host selection gives, both embedded in a reading kernel and isolated.
	 *
	 * @param groups the number of groups
	 * @param size   the number of values in each group, which hold only three distinct values
	 * @param k      the number of positions to choose
	 */
	private void assertEmbeddedMatchesIsolated(int groups, int size, int k) {
		PackedCollection values = integers(0, groups * size).multiply(5.0).mod(c(3.0))
				.reshape(shape(groups, size)).evaluate();
		PackedCollection negated = cp(values).minus().evaluate();

		CollectionProducer largest = new IndexOfMaxComputation(cp(values).traverse(1), k);
		CollectionProducer smallest = new IndexOfMinComputation(cp(values).traverse(1), k);
		PackedCollection embeddedLargest = largest.add(c(100.0)).get().evaluate();
		PackedCollection embeddedSmallest = smallest.add(c(100.0)).get().evaluate();
		PackedCollection isolatedLargest = largest.add(c(100.0)).evaluate();
		PackedCollection isolatedSmallest = smallest.add(c(100.0)).evaluate();

		Assert.assertEquals(groups * k, embeddedLargest.getShape().getTotalSize());
		for (int g = 0; g < groups; g++) {
			int[] expectedLargest = hostSelection(values.range(shape(size), g * size), k);
			int[] expectedSmallest = hostSelection(negated.range(shape(size), g * size), k);
			for (int s = 0; s < k; s++) {
				int i = g * k + s;
				Assert.assertEquals(expectedLargest[s] + 100.0, embeddedLargest.toDouble(i), 0.0);
				Assert.assertEquals(expectedLargest[s] + 100.0, isolatedLargest.toDouble(i), 0.0);
				Assert.assertEquals(expectedSmallest[s] + 100.0, embeddedSmallest.toDouble(i), 0.0);
				Assert.assertEquals(expectedSmallest[s] + 100.0, isolatedSmallest.toDouble(i), 0.0);
			}
		}
	}

	/**
	 * {@code largestMask} marks the same positions whether its search for several positions is
	 * embedded in the kernel of the mask, as without optimization, or isolated in its own. The
	 * rows are short because the embedded expression grows exponentially with their size.
	 */
	@Test(timeout = 120000)
	public void embeddedMaskMatchesIsolatedMask() {
		PackedCollection values = pack(2.0, 7.0, 2.0, -1.0,
				0.0, 5.0, 5.0, 5.0).reshape(shape(2, 4));
		double[] expected = { 1.0, 1.0, 0.0, 0.0, 0.0, 1.0, 1.0, 0.0 };

		CollectionProducer mask = largestMask(cp(values), 2);
		Assert.assertArrayEquals(expected, mask.get().evaluate().toArray(), 0.0);
		Assert.assertArrayEquals(expected, mask.evaluate().toArray(), 0.0);
	}

	/**
	 * Regenerating a search for several positions over a new input, as the optimizer does when it
	 * replaces a child, keeps the number of positions: the regenerated maximum and minimum report
	 * the same count and output size, keep the signature of the original, and choose the positions
	 * of the new input rather than the single index of its extremum.
	 */
	@Test(timeout = 60000)
	public void regeneratedSearchKeepsTheCount() {
		int groups = 2;
		int size = 5;
		int k = 3;
		PackedCollection original = new PackedCollection(shape(groups, size)).randnFill();
		PackedCollection values = pack(0.2, 0.9, -1.0, 0.9, 0.4, 3.0, -2.0, 1.0, 0.5, 2.0)
				.reshape(shape(groups, size));
		PackedCollection negated = cp(values).minus().evaluate();

		IndexOfMaxComputation largest = new IndexOfMaxComputation(cp(original).traverse(1), k);
		List<Process<?, ?>> children = new ArrayList<>(largest.getChildren());
		children.set(1, (Process<?, ?>) cp(values).traverse(1));
		IndexOfMaxComputation regeneratedLargest = largest.generate(children);

		IndexOfMinComputation smallest = new IndexOfMinComputation(cp(original).traverse(1), k);
		children = new ArrayList<>(smallest.getChildren());
		children.set(1, (Process<?, ?>) cp(values).traverse(1));
		IndexOfMinComputation regeneratedSmallest = smallest.generate(children);

		Assert.assertEquals(k, regeneratedLargest.getPositionCount());
		Assert.assertEquals(k, regeneratedSmallest.getPositionCount());
		Assert.assertEquals(largest.signature(), regeneratedLargest.signature());
		Assert.assertEquals(smallest.signature(), regeneratedSmallest.signature());

		PackedCollection chosenLargest = regeneratedLargest.evaluate();
		PackedCollection chosenSmallest = regeneratedSmallest.evaluate();
		Assert.assertEquals(groups * k, chosenLargest.getShape().getTotalSize());
		Assert.assertEquals(groups * k, chosenSmallest.getShape().getTotalSize());
		assertPositions(chosenLargest.range(shape(k), 0), 1, 3, 4);
		assertPositions(chosenLargest.range(shape(k), k), 0, 4, 2);
		assertPositions(chosenSmallest.range(shape(k), 0),
				hostSelection(negated.range(shape(size), 0), k));
		assertPositions(chosenSmallest.range(shape(k), k), 1, 3, 2);
	}

	/**
	 * Builds the rank grid that {@code indicesOfMax} used before it became one computation for
	 * every {@code k}: the rank of each position is the number of positions holding a larger value
	 * or an equal value at an earlier position, and slot {@code s} holds the position of rank
	 * {@code s}. It is kept here only as the example of a different program for the same request.
	 *
	 * @param input the vector to choose from
	 * @param k     how many positions to choose
	 * @return the producer of the chosen positions
	 */
	private CollectionProducer rankGrid(CollectionProducer input, int k) {
		int size = shape(input).getTotalSize();
		CollectionProducer positions = integers(0, size).traverse(0);
		CollectionProducer other = repeat(size, reshape(shape(size), input)).traverse(0);
		CollectionProducer own = other.transpose();
		CollectionProducer otherPosition = repeat(size, positions).traverse(0);
		CollectionProducer earlier = greaterThan(otherPosition.transpose(), otherPosition, c(1.0), c(0.0));
		CollectionProducer beats = greaterThan(other, own, c(1.0), c(0.0))
				.add(equals(other, own, earlier, c(0.0)));
		CollectionProducer rank = beats.traverse(1).sum().reshape(shape(size));

		CollectionProducer slot = repeat(size, integers(0, k).traverse(0)).traverse(0).transpose();
		CollectionProducer chosen = equals(repeat(k, rank), slot, repeat(k, positions), c(0.0));
		return chosen.traverse(1).sum().reshape(shape(k));
	}

	/** The eight largest positions of a random 128-element vector agree with a selection made on the host. */
	@Test(timeout = 60000)
	public void ordersARandomVector() {
		int size = 128;
		int k = 8;
		PackedCollection values = new PackedCollection(shape(size)).randnFill();
		PackedCollection chosen = indicesOfMax(cp(values), k).evaluate();
		assertPositions(chosen, hostSelection(values, k));
	}

	/**
	 * Among many equal values the order is fixed by the tie rule: a value ranks above every
	 * smaller value and above every equal value at a later position. A vector of 64 values drawn
	 * from only three distinct levels is ordered exactly as a host selection that scans positions in
	 * order and replaces its best only on a strictly larger value, for several {@code k}.
	 */
	@Test(timeout = 60000)
	public void tieRuleHoldsAcrossManyEqualValues() {
		int size = 64;
		PackedCollection values = integers(0, size).multiply(7.0).mod(c(3.0)).evaluate();
		for (int k : new int[] { 2, 5, 23, 64 }) {
			assertPositions(indicesOfMax(cp(values), k).evaluate(), hostSelection(values, k));
		}
	}

	/**
	 * The positions of the {@code k} largest values on the host, largest first, with ties going
	 * to the earlier position: each slot takes the first position, in position order, holding the
	 * largest value not yet taken.
	 *
	 * @param values the vector to choose from
	 * @param k      how many positions to choose
	 * @return the chosen positions in slot order
	 */
	private int[] hostSelection(PackedCollection values, int k) {
		double[] host = values.toArray();
		boolean[] taken = new boolean[host.length];
		int[] expected = new int[k];
		for (int s = 0; s < k; s++) {
			int best = -1;
			for (int i = 0; i < host.length; i++) {
				if (!taken[i] && (best < 0 || host[i] > host[best])) best = i;
			}
			taken[best] = true;
			expected[s] = best;
		}
		return expected;
	}

	/**
	 * Values gathered at the chosen positions differentiate for every {@code k}, although the
	 * positions depend on the same values: the Jacobian of the gather holds a one in each slot's
	 * row, at the position that slot chose, and zeros elsewhere.
	 */
	@Test(timeout = 120000)
	public void gatheredValuesDifferentiateForEveryCount() {
		PackedCollection values = pack(0.1, 0.7, -2.0, 0.3, 0.9, 0.05);
		int size = values.getShape().getTotalSize();
		for (int k : new int[] { 1, 3, size }) {
			CollectionProducer target = cp(values);
			PackedCollection jacobian = rows(shape(k, 1), target.reshape(shape(size, 1)),
					indicesOfMax(target, k)).delta(target).evaluate();

			double[] expected = new double[k * size];
			int[] chosen = hostSelection(values, k);
			for (int s = 0; s < k; s++) {
				expected[s * size + chosen[s]] = 1.0;
			}

			Assert.assertArrayEquals("k=" + k, expected, jacobian.toArray(), 0.0);
		}
	}

	/**
	 * The chosen positions themselves differentiate to zero for every {@code k}, since a position
	 * does not vary with the values it was chosen by: the full Jacobian and both reduced deltas are
	 * zeros of the shapes those deltas have.
	 */
	@Test(timeout = 120000)
	public void positionsHaveZeroDerivative() {
		PackedCollection values = pack(0.1, 0.7, -2.0, 0.3, 0.9, 0.05);
		int size = values.getShape().getTotalSize();
		for (int k : new int[] { 1, 3 }) {
			CollectionProducer target = cp(values);
			CollectionProducer chosen = indicesOfMax(target, k);
			Assert.assertArrayEquals(new double[k * size], chosen.delta(target).evaluate().toArray(), 0.0);
			Assert.assertArrayEquals(new double[size],
					chosen.delta(target, ReduceAxis.OUT).evaluate().toArray(), 0.0);
			Assert.assertArrayEquals(new double[k],
					chosen.delta(target, ReduceAxis.IN).evaluate().toArray(), 0.0);
		}
	}

	/**
	 * The number of positions, which changes the generated loop, is part of the signature, so a
	 * kernel compiled for one count is never reused for another. Searches whose outputs have the
	 * same shape but whose groups differ in size are distinguished as well.
	 */
	@Test(timeout = 60000)
	public void signatureIdentifiesTheCount() {
		PackedCollection values = new PackedCollection(shape(4, 6)).randnFill();
		PackedCollection narrow = new PackedCollection(shape(4, 3)).randnFill();
		String two = new IndexOfMaxComputation(cp(values).traverse(1), 2).signature();

		Assert.assertNotNull(two);
		Assert.assertEquals(two, new IndexOfMaxComputation(cp(values).traverse(1), 2).signature());
		Assert.assertNotEquals(two, new IndexOfMaxComputation(cp(values).traverse(1), 3).signature());
		Assert.assertNotEquals(two, new IndexOfMaxComputation(cp(narrow).traverse(1), 2).signature());
	}

	/**
	 * An input is read as one vector whatever its shape and traversal: a collection traversed as
	 * one group is searched as it is, one traversed at its rows is reshaped, and both give the
	 * positions, and the {@code [k]} output shape, of the flat vector.
	 */
	@Test(timeout = 60000)
	public void readsAnyShapeAsOneVector() {
		PackedCollection values = new PackedCollection(shape(3, 4)).randnFill();
		int[] expected = hostSelection(values, 5);
		for (int axis = 0; axis <= 2; axis++) {
			CollectionProducer chosen = indicesOfMax(cp(values).traverse(axis), 5);
			Assert.assertEquals(shape(5), shape(chosen));
			assertPositions(chosen.evaluate(), expected);
		}
	}

	/**
	 * {@code largestMask} chooses in each row independently, marking the {@code k} largest with
	 * ties going to the earlier position, for every {@code k} from one to the row's size. A
	 * {@code k} beyond either end is rejected.
	 */
	@Test(timeout = 60000)
	public void masksTheLargestOfEveryRow() {
		PackedCollection values = pack(9.0, 0.5, -2.0, 3.0, 0.5, 1.0,
				0.0, 1.0, 2.0, 3.0, 4.0, 5.0).reshape(shape(2, 6));
		int[] ranks = { 0, 3, 5, 1, 4, 2, 5, 4, 3, 2, 1, 0 };

		Assert.assertThrows(IllegalArgumentException.class, () -> largestMask(cp(values), 0));
		Assert.assertThrows(IllegalArgumentException.class, () -> largestMask(cp(values), 7));

		for (int k = 1; k <= 6; k++) {
			PackedCollection marked = largestMask(cp(values), k).evaluate();
			Assert.assertEquals(shape(2, 6), marked.getShape());

			double[] actual = marked.toArray();
			for (int i = 0; i < ranks.length; i++) {
				Assert.assertEquals("k=" + k + " position " + i, ranks[i] < k ? 1.0 : 0.0, actual[i], 0.0);
			}
		}
	}

	/**
	 * The mask is made from the {@link IndexOfMaxComputation} that {@code indicesOfMax} is, one group
	 * per row, rather than from a second way of ranking: the graph holds exactly one such search for
	 * {@code k} positions, and each row marks the positions {@code indicesOfMax} chooses from it.
	 */
	@Test(timeout = 60000)
	public void largestMaskIsTheIndexOfMaxSearch() {
		PackedCollection values = new PackedCollection(shape(3, 16)).randnFill();
		CollectionProducer mask = largestMask(cp(values), 5);

		Set<Process<?, ?>> searches = Collections.newSetFromMap(new IdentityHashMap<>());
		appendSearches((Process<?, ?>) mask, searches);
		Assert.assertEquals(1, searches.size());
		searches.forEach(search ->
				Assert.assertEquals(5, ((IndexOfMaxComputation) search).getPositionCount()));

		double[] marked = mask.evaluate().toArray();
		for (int row = 0; row < 3; row++) {
			double[] expected = new double[16];
			PackedCollection chosen = indicesOfMax(cp(values.range(shape(16), row * 16)), 5).evaluate();
			for (double position : chosen.toArray()) expected[(int) position] = 1.0;
			Assert.assertArrayEquals("row " + row, expected,
					Arrays.copyOfRange(marked, row * 16, (row + 1) * 16), 0.0);
		}
	}

	/**
	 * Appends every {@link IndexOfMaxComputation} of a tree.
	 *
	 * @param process  the root of the tree
	 * @param searches receives the searches
	 */
	private void appendSearches(Process<?, ?> process, Set<Process<?, ?>> searches) {
		if (process instanceof IndexOfMaxComputation) searches.add(process);
		for (Process<?, ?> child : process.getChildren()) appendSearches(child, searches);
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
	 * (the search over a reshaped view of it): they choose the same position, and the program built
	 * now generates no more source. Their run times are logged only, because they vary from run to
	 * run.
	 */
	@Test(timeout = 120000)
	public void shapedProgramsCompared() {
		PackedCollection grid = sin(integers(0, 64 * 64).multiply(1.37)).reshape(shape(64, 64)).evaluate();
		CompilationMeasurement direct = measureProgram("indexOfMax/shaped",
				indicesOfMax(cp(grid).traverse(0), 1), 20);
		CompilationMeasurement reshaped = measureProgram("indexOfMax/reshaped",
				indexOfMax(reshape(shape(64 * 64), cp(grid))), 20);
		Assert.assertEquals(reshaped.getOutput().toDouble(0), direct.getOutput().toDouble(0), 0.0);
		Assert.assertTrue(direct.getSourceChars() <= reshaped.getSourceChars());
	}

	/**
	 * The source compiled for a consumer of the largest position of each row is bounded for every
	 * row size. The embedded search doubles with every element, so the optimizer isolates a search
	 * of more than a few elements: rows of 9 to 16 elements, which the general iteration threshold
	 * would embed, compile to no more source than rows of 17, up to the length of generated names.
	 * Every size gives the positions a host search gives.
	 */
	@Test(timeout = 120000)
	public void sourceIsBoundedForEveryRowSize() {
		int rows = 5;
		long isolated = 0;

		for (int size = 17; size >= 2; size--) {
			try (PackedCollection values = new PackedCollection(shape(rows, size)).randFill()) {
				CompilationMeasurement measurement = measureCompilation("rows of " + size,
						() -> indexOfMax(cp(values).traverse(1)).multiply(2.0).add(1.0).evaluate());

				double[] positions;
				try (PackedCollection output = measurement.getOutput()) {
					positions = output.toArray();
				}

				for (int r = 0; r < rows; r++) {
					int expected = argmax(values.range(shape(size), r * size).toArray());
					Assert.assertEquals("row " + r + " of size " + size, 2.0 * expected + 1.0, positions[r], 0.0);
				}

				if (size == 17) isolated = measurement.getSourceChars();
				long limit = size > 8 ? isolated + 200 : 50000;
				Assert.assertTrue("size " + size + " compiled " + measurement.getSourceChars() + " characters",
						measurement.getSourceChars() <= limit);
			}
		}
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
	 * An input that declares no shape is rejected when the search is constructed, naming the
	 * operation, rather than being read as a single value.
	 */
	@Test(timeout = 60000)
	public void rejectsAnUnshapedInput() {
		PackedCollection values = pack(1.0, 2.0);
		Producer<PackedCollection> unshaped = () -> args -> values;

		try {
			new IndexOfMaxComputation(unshaped, 1);
			Assert.fail("indexOfMax accepted an input without a shape");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().startsWith("indexOfMax "));
		}

		try {
			new IndexOfMinComputation(unshaped, 1);
			Assert.fail("indexOfMin accepted an input without a shape");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().startsWith("indexOfMin "));
		}
	}

	/**
	 * Measures the kernel program of {@code indicesOfMax} for a routing-sized input (a few hundred
	 * candidates) and a vocabulary-sized input (tens of thousands): the number of compiled
	 * operations, the total length of their generated source, the time of the first evaluation
	 * (which compiles) and the mean time of later evaluations. Each selection is also checked
	 * against a host selection. The profiles are saved under {@code results/} for inspection with
	 * the profile analyzer.
	 */
	@Test(timeout = 600000)
	public void measuresKernelSizeAndTime() throws IOException {
		for (int size : new int[] { 256, 32768 }) {
			assertMeasured(size, 8);
		}
	}

	/**
	 * Compiles and evaluates {@code indicesOfMax} for a random vector of the given size, asserts
	 * that it chooses the positions a host selection does, and logs the measurements that
	 * {@link #measuresKernelSizeAndTime()} describes.
	 *
	 * @param size the number of candidates
	 * @param k    the number of positions to choose
	 * @throws IOException if the profile cannot be saved
	 */
	private void assertMeasured(int size, int k) throws IOException {
		PackedCollection values = new PackedCollection(shape(size)).randnFill();
		String name = "indicesOfMax_" + size + "_" + k;
		OperationProfileNode profile = new OperationProfileNode(name);
		Hardware.getLocalHardware().assignProfile(profile);

		long first;
		long later;
		int runs = 10;
		PackedCollection chosen;

		try {
			long start = System.nanoTime();
			Evaluable<? extends PackedCollection> evaluable =
					Process.optimized(indicesOfMax(cp(values), k)).get();
			chosen = evaluable.evaluate();
			first = System.nanoTime() - start;

			start = System.nanoTime();
			for (int r = 0; r < runs; r++) {
				evaluable.evaluate();
			}
			later = (System.nanoTime() - start) / runs;
		} finally {
			Hardware.getLocalHardware().clearProfile();
		}

		List<String> sources = profile.getOperationSources() == null ? List.of() :
				profile.getOperationSources().values().stream()
						.flatMap(List::stream).map(OperationSource::getSource).collect(Collectors.toList());
		log("size=" + size + " k=" + k + " operations=" + sources.size()
				+ " sourceChars=" + sources.stream().mapToInt(String::length).sum()
				+ " firstMs=" + first / 1000000 + " laterUs=" + later / 1000);

		new File("results").mkdirs();
		profile.save("results/" + name + ".xml");
		assertPositions(chosen, hostSelection(values, k));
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
