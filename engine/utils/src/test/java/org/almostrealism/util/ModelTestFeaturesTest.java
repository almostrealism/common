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

import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.PackedCollection;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests {@link ModelTestFeatures#sameMaximumPosition}, the comparison classification tests evaluate
 * for each sample they score with {@link org.almostrealism.optimize.ModelOptimizer#accuracy}.
 */
public class ModelTestFeaturesTest extends TestSuiteBase
		implements ModelTestFeatures, CompilationMeasurementFeatures {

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
	 * The comparison compiled over arguments, as the training tests use it, scores every sample with
	 * the kernels of the first. The samples here are rows of one collection, at different memory
	 * offsets, and the targets have another shape than the argument they are passed for.
	 */
	@Test(timeout = 60000)
	public void scoringSamplesCompilesOnce() {
		try (PackedCollection targets = pack(1.0, 0.0, 0.0, 1.0, 1.0, 0.0);
			 PackedCollection outputs = pack(0.9, 0.1, 0.8, 0.2, 0.6, 0.4)) {
			Evaluable<? extends PackedCollection> agreement = Process.optimized(sameMaximumPosition(
					v(shape(1, 2).traverse(1), 0), v(shape(1, 2).traverse(1), 1))).get();
			double[] expected = { 1.0, 0.0, 1.0 };

			for (int i = 0; i < expected.length; i++) {
				PackedCollection target = targets.range(shape(2), 2 * i);
				PackedCollection output = outputs.range(shape(1, 2), 2 * i).traverse(1);
				CompilationMeasurement sample = measureWarmCompilation("sample" + i,
						() -> agreement.evaluate(target, output));
				Assert.assertEquals("sample " + i, expected[i], sample.getOutput().toDouble(0), 0.0);
				if (i > 0) Assert.assertEquals("kernels of sample " + i, 0, sample.getKernels());
			}
		}
	}
}
