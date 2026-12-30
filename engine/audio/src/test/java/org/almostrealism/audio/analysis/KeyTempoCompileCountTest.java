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

package org.almostrealism.audio.analysis;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Asserts that key and tempo estimation compile a constant set of kernels per process, whatever
 * the length of the audio: once an estimator has analysed one sample, analysing samples of other
 * lengths, mono or with the same channel count, compiles nothing further. A library holds samples of
 * nearly every length, so an estimator whose kernels follow the sample length pays a compile for
 * almost every sample it analyses.
 *
 * <p>The audio is generated and evaluated before the compile counter is read, so only the
 * estimators' own compilation is counted.</p>
 */
public class KeyTempoCompileCountTest extends TestSuiteBase implements MusicalSignalFeatures, TestFeatures {

	/** The sample rate of the synthetic signals, in Hz. */
	private static final int SAMPLE_RATE = 22050;

	/** The length of the warm-up sample, in seconds. */
	private static final double WARM_UP_SECONDS = 3.0;

	/** The lengths analysed after the warm-up, in seconds: all distinct from it and from each other. */
	private static final double[] SECONDS = { 2.5, 4.1, 7.3, 12.6 };

	/**
	 * After one warm-up sample, estimating the key of mono samples of four other lengths compiles no
	 * kernel.
	 */
	@Test(timeout = 900000)
	public void keyEstimationCompilesOncePerProcess() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		assertNoCompilationAcrossLengths("key", 1, estimator::estimate);
	}

	/**
	 * After one warm-up sample, estimating the tempo of mono samples of four other lengths compiles
	 * no kernel.
	 */
	@Test(timeout = 900000)
	public void tempoEstimationCompilesOncePerProcess() {
		TempoEstimator estimator = new TempoEstimator(SAMPLE_RATE);
		assertNoCompilationAcrossLengths("tempo", 1, estimator::estimate);
	}

	/**
	 * After one stereo warm-up sample, estimating the key and tempo of stereo samples of four other
	 * lengths compiles no kernel: the mixdown to mono is compiled once per channel count, not per
	 * length.
	 */
	@Test(timeout = 900000)
	public void stereoEstimationCompilesOncePerProcess() {
		KeyEstimator key = new KeyEstimator(SAMPLE_RATE);
		TempoEstimator tempo = new TempoEstimator(SAMPLE_RATE);
		assertNoCompilationAcrossLengths("stereo", 2, data -> {
			key.estimate(data);
			tempo.estimate(data);
		});
	}

	/**
	 * Runs an analysis on a warm-up sample, then on samples of each of {@link #SECONDS}, and asserts
	 * that the samples after the warm-up compiled nothing. The compile count of the warm-up and of
	 * each later sample are logged.
	 *
	 * @param label    the label of the analysis in the log
	 * @param channels the channel count of the generated audio
	 * @param analysis the analysis to run on each sample
	 */
	private void assertNoCompilationAcrossLengths(String label, int channels, Consumer<WaveData> analysis) {
		List<WaveData> samples = new ArrayList<>();
		samples.add(sample(channels, (int) (WARM_UP_SECONDS * SAMPLE_RATE)));
		for (double seconds : SECONDS) {
			samples.add(sample(channels, (int) (seconds * SAMPLE_RATE)));
		}

		try {
			long warmUp = compilesDuring(analysis, samples.get(0));
			log(label + " warmUpFrames=" + samples.get(0).getFrameCount() + " compiles=" + warmUp);

			long later = 0;
			for (WaveData data : samples.subList(1, samples.size())) {
				long compiles = compilesDuring(analysis, data);
				log(label + " frames=" + data.getFrameCount() + " compiles=" + compiles);
				later += compiles;
			}

			assertEquals(0.0, later);
		} finally {
			samples.forEach(WaveData::destroy);
		}
	}

	/**
	 * Returns the number of kernels compiled while an analysis runs on one sample.
	 *
	 * @param analysis the analysis
	 * @param data     the sample
	 * @return the number of CPU and GPU compilations the analysis caused
	 */
	private long compilesDuring(Consumer<WaveData> analysis, WaveData data) {
		long before = HardwareOperator.cpuCompileCount + HardwareOperator.gpuCompileCount;
		analysis.accept(data);
		return HardwareOperator.cpuCompileCount + HardwareOperator.gpuCompileCount - before;
	}

	/**
	 * Generates a click track over a C major cadence, evaluated into memory, with every channel
	 * carrying the same signal.
	 *
	 * @param channels the channel count
	 * @param length   the length in samples
	 * @return the audio
	 */
	private WaveData sample(int channels, int length) {
		PackedCollection audio = keySignal(0, true, SAMPLE_RATE, length)
				.add(clickTrack(120.0, SAMPLE_RATE, length))
				.repeat(channels).reshape(shape(channels, length)).evaluate();
		return new WaveData(channels == 1 ? audio.reshape(shape(length)) : audio, SAMPLE_RATE);
	}
}
