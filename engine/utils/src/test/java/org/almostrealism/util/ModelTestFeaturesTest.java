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

package org.almostrealism.util;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.NativeRef;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Tests {@link ModelTestFeatures#sameMaximumPosition}, the comparison classification tests evaluate
 * for each sample they score with {@link org.almostrealism.optimize.ModelOptimizer#accuracy}.
 */
public class ModelTestFeaturesTest extends TestSuiteBase
		implements ModelTestFeatures, CompilationMeasurementFeatures, AllocationTestFeatures {

	/** Collections agree by the position of their largest value, whatever that value is. */
	@Test(timeout = 60000)
	public void comparesPositionsRatherThanValues() {
		try (PackedCollection target = pack(0.0, 1.0, 0.0);
			 PackedCollection agreeing = pack(-5.0, -0.1, -3.0);
			 PackedCollection differing = pack(0.2, 0.3, 1.0)) {
			Assert.assertEquals(1.0, sameMaximumPosition(cp(target), cp(agreeing)).evaluate().toDouble(0), 0.0);
			Assert.assertEquals(0.0, sameMaximumPosition(cp(target), cp(differing)).evaluate().toDouble(0), 0.0);
		}
	}

	/** A tied largest value is at its earliest position. */
	@Test(timeout = 60000)
	public void tiesAreAtTheEarliestPosition() {
		try (PackedCollection tied = pack(0.5, 2.0, 2.0);
			 PackedCollection second = pack(0.0, 1.0, 0.0);
			 PackedCollection third = pack(0.0, 0.0, 1.0)) {
			Assert.assertEquals(1.0, sameMaximumPosition(cp(tied), cp(second)).evaluate().toDouble(0), 0.0);
			Assert.assertEquals(0.0, sameMaximumPosition(cp(tied), cp(third)).evaluate().toDouble(0), 0.0);
		}
	}

	/** A batched output traversed by row is read as one vector, and both inputs stay usable. */
	@Test(timeout = 60000)
	public void readsAnyShapeAndKeepsItsInputs() {
		try (PackedCollection target = pack(0.0, 0.0, 0.0, 1.0);
			 PackedCollection output = pack(0.1, 0.4, 0.2, 0.9)) {
			PackedCollection rows = output.reshape(shape(2, 2)).traverse(1);
			Assert.assertEquals(1.0, sameMaximumPosition(cp(target), cp(rows)).evaluate().toDouble(0), 0.0);
			Assert.assertArrayEquals(new double[] { 0.0, 0.0, 0.0, 1.0 }, target.toArray(), 0.0);
			Assert.assertArrayEquals(new double[] { 0.1, 0.4, 0.2, 0.9 }, output.toArray(), 1e-6);
		}
	}

	/**
	 * The predicate compiled for an output shape, as the training tests use it, scores every sample with
	 * the kernels of the first. The samples here are rows of one collection, at different memory
	 * offsets, and the targets have another shape than the argument they are passed for.
	 */
	@Test(timeout = 60000)
	public void scoringSamplesCompilesOnce() {
		try (PackedCollection targets = pack(1.0, 0.0, 0.0, 1.0, 1.0, 0.0);
			 PackedCollection outputs = pack(0.9, 0.1, 0.8, 0.2, 0.6, 0.4)) {
			BiPredicate<PackedCollection, PackedCollection> agreement =
					sameMaximumPosition(shape(1, 2).traverse(1));
			boolean[] expected = { true, false, true };

			for (int i = 0; i < expected.length; i++) {
				PackedCollection target = targets.range(shape(2), 2 * i);
				PackedCollection output = outputs.range(shape(1, 2), 2 * i).traverse(1);
				String label = "sample " + i;
				boolean agrees = expected[i];
				CompilationMeasurement sample = measureWarmCompilation(label, () -> {
					Assert.assertEquals(label, agrees, agreement.test(target, output));
					return output;
				});
				if (i > 0) Assert.assertEquals("kernels of " + label, 0, sample.getKernels());
			}
		}
	}

	/**
	 * Scoring releases the collection each comparison produces: after a first run has compiled the
	 * program, further runs leave no memory allocated, and the collections compared stay usable.
	 */
	@Test(timeout = 60000)
	public void scoringSamplesLeavesNothingAllocated() {
		try (PackedCollection target = pack(0.0, 1.0, 0.0);
			 PackedCollection output = pack(0.25, 0.75, 0.5)) {
			BiPredicate<PackedCollection, PackedCollection> agreement = sameMaximumPosition(shape(3));
			Assert.assertTrue(agreement.test(target, output));

			Set<NativeRef<?>> baseline = allocatedBlocks();
			for (int i = 0; i < 20; i++) {
				Assert.assertTrue(agreement.test(target, output));
			}

			Assert.assertEquals(0, settledAllocatedSince(baseline, 0, 5000));
			Assert.assertArrayEquals(new double[] { 0.0, 1.0, 0.0 }, target.toArray(), 0.0);
			Assert.assertArrayEquals(new double[] { 0.25, 0.75, 0.5 }, output.toArray(), 0.0);
		}
	}

	/**
	 * A collection of another size than the output shape is rejected, whichever side it is on and
	 * whether it is smaller or larger, rather than compared on part of its values or on memory
	 * past its end.
	 */
	@Test(timeout = 60000)
	public void otherSizesAreRejected() {
		try (PackedCollection output = pack(0.25, 0.75, 0.5);
			 PackedCollection smaller = pack(0.0, 1.0);
			 PackedCollection larger = pack(0.0, 1.0, 0.0, 0.0, 0.0, 9.0)) {
			BiPredicate<PackedCollection, PackedCollection> agreement = sameMaximumPosition(shape(3));
			for (PackedCollection other : List.of(smaller, larger)) {
				Assert.assertThrows(IllegalArgumentException.class, () -> agreement.test(other, output));
				Assert.assertThrows(IllegalArgumentException.class, () -> agreement.test(output, other));
			}
		}
	}

	/**
	 * Building the predicate again for the same shape, as a test that validates after every epoch
	 * does, compiles nothing and leaves no memory allocated, for an output whose searches are
	 * embedded in the comparison (3 classes) and for one whose searches are isolated (10 classes).
	 */
	@Test(timeout = 60000)
	public void repeatedPredicatesShareTheProgram() {
		for (int classes : new int[] { 3, 10 }) {
			try (PackedCollection target = integers(0, classes).evaluate();
				 PackedCollection output = integers(0, classes).multiply(0.1).evaluate()) {
				Assert.assertTrue(sameMaximumPosition(shape(classes)).test(target, output));

				Set<NativeRef<?>> baseline = allocatedBlocks();
				CompilationMeasurement repeated = measureWarmCompilation("repeated/" + classes, () -> {
					for (int i = 0; i < 20; i++) {
						Assert.assertTrue(sameMaximumPosition(shape(classes)).test(target, output));
					}
					return output;
				});

				Assert.assertEquals("kernels for " + classes, 0, repeated.getKernels());
				Assert.assertEquals("allocated for " + classes, 0, settledAllocatedSince(baseline, 0, 5000));
			}
		}
	}
}
