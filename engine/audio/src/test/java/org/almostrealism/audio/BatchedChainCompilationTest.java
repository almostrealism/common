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

package org.almostrealism.audio;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

/**
 * Measures what compiling the fused batched chains of {@link BatchedPatternRenderer} costs at a
 * realistic window. Every output frame of these chains sums overlapping notes, so no note is the
 * only contributor to a frame, and a compiler that looks for one must give up cheaply.
 */
public class BatchedChainCompilationTest extends TestSuiteBase
		implements TemporalFeatures, CompilationMeasurementFeatures {

	/** Number of notes in the batch. */
	private static final int NOTES = 512;

	/** Number of summed source layers. */
	private static final int LAYERS = 3;

	/** Source samples per note before resampling. */
	private static final int SOURCE_LENGTH = 16384;

	/** Target samples per note after resampling, and the width of the output window. */
	private static final int TARGET_LENGTH = 8192;

	/** FIR filter order matching production. */
	private static final int FILTER_ORDER = 40;

	/** The most time the build and first run of either chain may take, in nanoseconds. */
	private static final long LIMIT_NANOS = 10_000_000_000L;

	/** The aligned and the placed chain each compile within the limit and render a finite window. */
	@Test(timeout = 240000)
	@TestDepth(2)
	public void fusedChainsCompileWithoutPerEntryAnalysis() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				NOTES, SOURCE_LENGTH, TARGET_LENGTH, OutputLine.sampleRate, FILTER_ORDER);
		Random random = new Random(11);

		PackedCollection[] sources = new PackedCollection[LAYERS];
		PackedCollection[] ratios = new PackedCollection[LAYERS];
		PackedCollection[] envelopes = new PackedCollection[LAYERS];
		for (int l = 0; l < LAYERS; l++) {
			sources[l] = rand(shape(NOTES, SOURCE_LENGTH), random).multiply(2.0).add(-1.0).evaluate();
			ratios[l] = integers(0, NOTES).multiply(0.05).add(1.0 + 0.1 * l).evaluate();
			envelopes[l] = rand(shape(NOTES, TARGET_LENGTH), random).evaluate();
		}

		PackedCollection cutoffs = rand(shape(NOTES, TARGET_LENGTH), random).multiply(4000.0).add(200.0).evaluate();
		PackedCollection volume = rand(shape(NOTES, TARGET_LENGTH), random).evaluate();
		PackedCollection offsets = integers(0, NOTES).multiply(100.0).evaluate();

		try {
			assertCompiles("aligned", () -> renderer.buildBatchedSssChain(
					sources, ratios, envelopes, cutoffs, volume).get().evaluate());
			assertCompiles("placed", () -> renderer.buildBatchedSssChainPlaced(
					sources, ratios, envelopes, cutoffs, volume, offsets, TARGET_LENGTH).get().evaluate());
		} finally {
			Destroyable.destroy(Arrays.asList(sources));
			Destroyable.destroy(Arrays.asList(ratios));
			Destroyable.destroy(Arrays.asList(envelopes));
			Destroyable.destroy(List.of(cutoffs, volume, offsets, renderer));
		}
	}

	/**
	 * Measures a cold build and run of a chain and checks it against the limit.
	 *
	 * @param label    the chain's name
	 * @param workload builds, compiles and runs the chain
	 */
	private void assertCompiles(String label, Supplier<PackedCollection> workload) {
		CompilationMeasurement measurement = measureCompilation(label, workload);
		log(measurement.summary());

		double energy = 0.0;
		for (double v : measurement.getOutput().toArray(0, TARGET_LENGTH)) energy += v * v;
		Assert.assertTrue(energy > 0.0 && Double.isFinite(energy));
		Assert.assertTrue(label + " took " + measurement.getWallNanos() / 1e9 + " s",
				measurement.getWallNanos() < LIMIT_NANOS);
	}
}
