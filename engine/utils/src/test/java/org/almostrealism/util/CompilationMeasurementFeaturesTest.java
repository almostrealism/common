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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that {@link CompilationMeasurementFeatures#measureProgram} leaves the inputs of the
 * measured producer, and the output it reports, intact after its timed runs, and that it
 * fails when those runs are not runs of the program it measured.
 */
public class CompilationMeasurementFeaturesTest extends TestSuiteBase implements CompilationMeasurementFeatures {

	/** The output of the first run and the input remain readable after the timed runs. */
	@Test(timeout = 60000)
	public void measuredOutputSurvivesTheTimedRuns() {
		PackedCollection values = pack(1.0, 2.0, 4.0);
		CompilationMeasurement measurement = measureProgram("double", cp(values).multiply(2.0), 3);

		Assert.assertArrayEquals(new double[] { 2.0, 4.0, 8.0 }, measurement.getOutput().toArray(), 0.0);
		Assert.assertArrayEquals(new double[] { 1.0, 2.0, 4.0 }, values.toArray(), 0.0);
	}

	/**
	 * A provider of a collection, and a reshape of one, evaluate to memory the caller owns rather
	 * than to a new collection, so a timed run must not release what an evaluation returns.
	 */
	@Test(timeout = 60000)
	public void inputBackedProducersKeepTheirInput() {
		PackedCollection values = pack(1.0, 2.0, 4.0, 8.0);
		for (CollectionProducer producer : new CollectionProducer[] {
				cp(values), cp(values).reshape(shape(2, 2)), cp(values).traverse(1) }) {
			CompilationMeasurement measurement = measureProgram("provider", producer, 3);

			Assert.assertFalse(values.isDestroyed());
			Assert.assertArrayEquals(new double[] { 1.0, 2.0, 4.0, 8.0 }, values.toArray(), 0.0);
			Assert.assertArrayEquals(values.toArray(), measurement.getOutput().toArray(), 0.0);
		}
	}

	/**
	 * A producer with a short-circuit evaluates without its kernel but evaluates into a
	 * destination with it, so its timed runs are not runs of the measured program. That is
	 * reported whether the kernel's values agree with those of the short-circuit or differ.
	 */
	@Test(timeout = 60000)
	public void timingAnotherProgramIsReported() {
		PackedCollection values = pack(1.0, 2.0, 4.0);
		for (double scale : new double[] { 2.0, 3.0 }) {
			PackedCollection presented = pack(scale, 2.0 * scale, 4.0 * scale);
			CollectionProducer producer = cp(values).add(cp(values)).withShortCircuit(args -> presented);
			Assert.assertThrows(AssertionError.class, () -> measureProgram("shortCircuit", producer, 3));
		}
	}
}
