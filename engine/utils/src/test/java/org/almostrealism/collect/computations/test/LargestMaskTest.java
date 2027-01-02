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

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.IndexOfMaxComputation;
import org.almostrealism.util.GradientTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Tests {@code CollectionFeatures.largestMask}: the mask of the {@code k} largest values of every
 * row, which marks the positions the {@link IndexOfMaxComputation} search for {@code k} positions
 * chooses from that row, the same search {@code indicesOfMax} is, rather than ranking the row with a
 * second program of its own.
 */
public class LargestMaskTest extends TestSuiteBase implements GradientTestFeatures, BackendTestFeatures {

	/**
	 * The mask is built on the search for {@code k} positions of every row: its graph holds an
	 * {@link IndexOfMaxComputation} for {@code k} positions whose signature is that of the search
	 * over the rows, and no computation as large as the {@code [rows, size, size]} rank grid the mask
	 * used to be built from.
	 */
	@Test(timeout = 60000)
	public void isBuiltOnTheIndexOfMaxSearch() {
		int rows = 3;
		int size = 16;
		int k = 4;
		PackedCollection values = new PackedCollection(shape(rows, size)).randnFill();
		CollectionProducer mask = largestMask(cp(values), k);

		Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		long largest = largestComputation(mask, visited);
		List<IndexOfMaxComputation> searches = visited.stream()
				.filter(IndexOfMaxComputation.class::isInstance)
				.map(IndexOfMaxComputation.class::cast)
				.collect(Collectors.toList());

		Assert.assertEquals(1, searches.size());
		Assert.assertEquals(k, searches.get(0).getPositionCount());
		Assert.assertEquals(
				Signature.of(new IndexOfMaxComputation(cp(values).reshape(shape(rows, size)).traverse(1), k)),
				Signature.of(searches.get(0)));
		Assert.assertTrue("largest computation has " + largest + " elements",
				largest <= (long) rows * size * k);
	}

	/**
	 * Every row is marked exactly at the positions {@code indicesOfMax} chooses from it, on rows of
	 * values drawn from few levels so that most of them tie: ties go to the earlier position, and
	 * exactly {@code k} positions of every row are marked.
	 */
	@Test(timeout = 60000)
	public void marksThePositionsIndicesOfMaxChooses() {
		int rows = 4;
		int size = 40;
		int k = 5;
		PackedCollection values = integers(0, rows * size).multiply(13.0).mod(c(7.0))
				.reshape(shape(rows, size)).evaluate();
		double[] mask = largestMask(cp(values), k).evaluate().toArray();

		for (int r = 0; r < rows; r++) {
			double[] expected = new double[size];
			double[] chosen = indicesOfMax(cp(values.range(shape(size), r * size)), k).evaluate().toArray();
			for (double position : chosen) {
				expected[(int) position] = 1.0;
			}

			double[] actual = new double[size];
			System.arraycopy(mask, r * size, actual, 0, size);
			Assert.assertArrayEquals("row " + r, expected, actual, 0.0);
		}
	}

	/** Equal values are marked in position order: of four equal largest values, the first two are marked. */
	@Test(timeout = 60000)
	public void tiesGoToTheEarlierPosition() {
		PackedCollection values = pack(0.5, 0.2, 0.5, 0.5, 0.1, 0.5);
		Assert.assertArrayEquals(new double[] { 1.0, 0.0, 1.0, 0.0, 0.0, 0.0 },
				largestMask(cp(values), 2).evaluate().toArray(), 0.0);
	}

	/**
	 * The bounds of the count: one marks only the largest value of each row, and the row's size
	 * marks every position. The shape of the input is kept.
	 */
	@Test(timeout = 60000)
	public void smallestAndLargestCounts() {
		PackedCollection values = pack(0.5, 0.2, 0.9, -3.0, -1.0, -2.0).reshape(shape(2, 3));

		PackedCollection one = largestMask(cp(values), 1).evaluate();
		Assert.assertEquals(shape(2, 3), one.getShape().traverse(0));
		Assert.assertArrayEquals(new double[] { 0.0, 0.0, 1.0, 0.0, 1.0, 0.0 }, one.toArray(), 0.0);

		Assert.assertArrayEquals(new double[] { 1.0, 1.0, 1.0, 1.0, 1.0, 1.0 },
				largestMask(cp(values), 3).evaluate().toArray(), 0.0);
	}

	/**
	 * A row the size of a token vocabulary is marked for a count of one as for several, when the
	 * values are themselves computed: one search for a single position is as practical to compile
	 * there as a search for many.
	 */
	@Test(timeout = 60000)
	public void marksARowTheSizeOfAVocabulary() {
		int size = 3406;
		PackedCollection values = integers(0, size).multiply(7.0).mod(c((double) size)).evaluate();
		double[] host = values.toArray();
		CollectionProducer candidates = greaterThan(integers(0, size), c(9.0), cp(values), c(-1e9));

		for (int k : new int[] { 1, 20 }) {
			double[] mask = largestMask(candidates, k).evaluate().toArray();
			for (int i = 0; i < size; i++) {
				double expected = i > 9 && host[i] >= size - k ? 1.0 : 0.0;
				Assert.assertEquals("k=" + k + " position " + i, expected, mask[i], 0.0);
			}
		}
	}

	/**
	 * A row holding {@code NaN} still has exactly {@code k} positions marked, where the rank grid
	 * the mask used to be built from marked every {@code NaN} in addition to the {@code k} largest
	 * values, since no value compares as larger than {@code NaN}. The CPU is required, because a
	 * backend that compiles with fast math, such as Metal, does not guarantee those comparisons.
	 */
	@Test(timeout = 60000)
	public void rowWithNaNMarksExactlyK() {
		PackedCollection values = pack(0.3, Double.NaN, 0.9, 0.1, Double.NaN, 0.7);
		double[] mask = evaluate(largestMask(cp(values), 2), ComputeRequirement.CPU).toArray();

		double marked = 0;
		for (double m : mask) marked += m;
		Assert.assertEquals(2.0, marked, 0.0);
	}

	/**
	 * A request for no positions, or for more positions than a row holds, is rejected.
	 */
	@Test(timeout = 60000)
	public void rejectsAnOutOfRangeCount() {
		PackedCollection values = new PackedCollection(shape(2, 3)).randnFill();
		for (int k : new int[] { 0, 4 }) {
			try {
				largestMask(cp(values), k);
				Assert.fail("marking " + k + " of 3 values was accepted");
			} catch (IllegalArgumentException expected) {
				log("rejected k=" + k + ": " + expected.getMessage());
			}
		}
	}
}
