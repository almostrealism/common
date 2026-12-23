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

package org.almostrealism.audio.filter.test;

import io.almostrealism.compute.Process;
import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.filter.AudioPassFilter;
import org.almostrealism.audio.filter.BiquadResponseTable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;

/**
 * Measures compile-heavy audio filter workloads under the compilation settings of
 * {@link CompilationMeasurementFeatures#compilationSettings()}: their compile cost, kernels,
 * and the expression memory a build retains. Each test logs one {@code comparison=} line per
 * setting; the numbers and the decisions they supported are recorded in
 * {@code docs/internals/compilation-setting-measurements.md}.
 *
 * <p>The workloads are the optimized order-40 filters of {@link MultiOrderFilterTest} and the
 * production-tap-count response-table gather of {@link BiquadResponseTableTest}.</p>
 */
public class FilterCompilationSettingMeasurementTest extends TestSuiteBase
		implements AudioTestFeatures, CompilationMeasurementFeatures {

	/** Number of measured rounds per setting. */
	private static final int ROUNDS = 3;

	/**
	 * An order-40 low-pass {@link org.almostrealism.time.computations.MultiOrderFilter} over the
	 * test recording, optimized as in {@code MultiOrderFilterTest.lowPassOptimized}.
	 *
	 * @throws IOException if the test recording cannot be read
	 */
	@Test(timeout = 20 * 60000)
	@TestDepth(3)
	public void multiOrderLowPass() throws IOException {
		WaveData data = WaveData.load(getTestWavFile());
		verifyCompilationSettings("multiOrderLowPass", () -> Process.optimized(
				lowPass(cp(data.getChannelData(0)), c(2000), data.getSampleRate(), 40))
				.get().evaluate(), compilationSettings(), ROUNDS);
	}

	/**
	 * An order-40 high-pass {@link org.almostrealism.time.computations.MultiOrderFilter} over the
	 * test recording, optimized as in {@code MultiOrderFilterTest.highPassOptimized}.
	 *
	 * @throws IOException if the test recording cannot be read
	 */
	@Test(timeout = 20 * 60000)
	@TestDepth(3)
	public void multiOrderHighPass() throws IOException {
		WaveData data = WaveData.load(getTestWavFile());
		verifyCompilationSettings("multiOrderHighPass", () -> Process.optimized(
				highPass(cp(data.getChannelData(0)), c(3000), data.getSampleRate(), 40))
				.get().evaluate(), compilationSettings(), ROUNDS);
	}

	/**
	 * The gather of three cutoffs' rows from a 41-tap high-pass {@link BiquadResponseTable}, as in
	 * {@code BiquadResponseTableTest.productionTapCountGatherIsIsolated}.
	 */
	@Test(timeout = 20 * 60000)
	@TestDepth(3)
	public void biquadResponseRows() {
		PackedCollection cutoffs = pack(AudioPassFilter.MIN_FREQUENCY, 1000.0, 20000.0);
		verifyCompilationSettings("biquadResponseRows", () ->
				new BiquadResponseTable(44100, 41, 0.1, true).rows(cp(cutoffs)).evaluate(),
				compilationSettings(), ROUNDS);
	}
}
