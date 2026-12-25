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

package org.almostrealism.audio.analysis;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.function.Supplier;

/**
 * Measures the per-sample cost of key and tempo estimation and records it against the frequency
 * analysis the background pass already runs. For audio of several lengths it reports the first call
 * (which, for the first length, includes kernel compilation) separately from the steady-state cost
 * of subsequent calls, so the one-time compile cost and the recurring per-sample cost can be read
 * independently.
 *
 * <p>The estimators analyse audio in fixed-size blocks, so their kernels are compiled once per
 * process: the benchmark asserts that the first call at every length after the first compiles no
 * kernel. The audio is evaluated before it is timed, so only the estimators' own work is measured
 * and counted.</p>
 *
 * <p>The measured numbers and the host they were taken on are transcribed into the module's
 * key/tempo estimation documentation; this test is the source of those numbers and the regression
 * guard that the per-call cost does not explode. It does not assert a tight steady-state budget,
 * because a wall-clock bound depends on the host and backend it runs on.</p>
 */
public class KeyTempoCostBenchmark extends TestSuiteBase implements MusicalSignalFeatures {

	/** Analysis sample rate, in Hz. */
	private static final int SAMPLE_RATE = 44100;

	/** Sample lengths measured, in seconds; 30&nbsp;s is the plan's budget reference. */
	private static final double[] SECONDS = { 0.5, 2.0, 8.0, 30.0 };

	/** Number of steady-state calls timed after the first (compile) call. */
	private static final int STEADY_CALLS = 2;

	/** Blackhole for each timed task's result, so it is used and not optimized away. */
	private static volatile Object sink;

	/**
	 * Times key estimation, tempo estimation and the frequency-only analysis pass at each sample
	 * length, logging the first-call and steady-state cost of each, and guards against a pathological
	 * per-call regression.
	 */
	@Test(timeout = 1800000)
	@TestDepth(2)
	public void measureKeyAndTempoCost() {
		KeyEstimator key = new KeyEstimator(SAMPLE_RATE);
		TempoEstimator tempo = new TempoEstimator(SAMPLE_RATE);
		WaveDetailsFactory baseline = new WaveDetailsFactory(SAMPLE_RATE);

		log("host=" + System.getProperty("os.name") + " " + System.getProperty("os.arch")
				+ " jvm=" + System.getProperty("java.version")
				+ " driver=" + System.getenv().getOrDefault("AR_HARDWARE_DRIVER", "auto"));
		log("length(s) kind firstCallMs steadyMedianMs steadyP95Ms");

		for (int i = 0; i < SECONDS.length; i++) {
			double seconds = SECONDS[i];
			int length = (int) (seconds * SAMPLE_RATE);

			try (WaveData tonal = new WaveData(keySignal(0, true, SAMPLE_RATE, length).evaluate(), SAMPLE_RATE);
				 WaveData clicks = new WaveData(clickTrack(120.0, SAMPLE_RATE, length).evaluate(), SAMPLE_RATE)) {
				long compiles = compileCount();
				Timing keyTiming = time(() -> key.estimate(tonal));
				Timing tempoTiming = time(() -> tempo.estimate(clicks));
				long estimatorCompiles = compileCount() - compiles;
				Timing freqTiming = time(() -> freqAnalysis(baseline, length));

				logRow(seconds, "key", keyTiming);
				logRow(seconds, "tempo", tempoTiming);
				logRow(seconds, "freq-pass", freqTiming);
				log(String.format("%9.1f key+tempo steady-state sum = %.1f ms vs freq-pass %.1f ms (x%.2f), compiles=%d",
						seconds, keyTiming.steadyMedian() + tempoTiming.steadyMedian(),
						freqTiming.steadyMedian(),
						(keyTiming.steadyMedian() + tempoTiming.steadyMedian())
								/ Math.max(freqTiming.steadyMedian(), 0.001), estimatorCompiles));

				if (i > 0) {
					Assert.assertEquals("Estimation at " + seconds + " s compiled kernels after the first length",
							0, estimatorCompiles);
				}

				// Regression guard only: a healthy per-call cost at these lengths is far below this
				// ceiling; it fails if a change makes a single estimate pathologically slow.
				Assert.assertTrue("Key estimation steady-state cost regressed at " + seconds + " s",
						keyTiming.steadyMedian() < 120000.0);
				Assert.assertTrue("Tempo estimation steady-state cost regressed at " + seconds + " s",
						tempoTiming.steadyMedian() < 120000.0);
			}
		}

		// Read the blackhole so the JIT cannot treat the timed results as dead.
		log("last-result=" + (sink == null ? "none" : sink.getClass().getSimpleName()));
	}

	/** Runs the frequency-only analysis pass on synthetic audio of the given length. */
	private WaveDetails freqAnalysis(WaveDetailsFactory factory, int length) {
		PackedCollection audio = keySignal(0, true, SAMPLE_RATE, length).evaluate();
		try (WaveData data = new WaveData(audio, SAMPLE_RATE)) {
			WaveDetails details = new WaveDetails("bench", SAMPLE_RATE);
			details.setSampleRate(SAMPLE_RATE);
			details.setChannelCount(1);
			details.setFrameCount(length);
			details.setData(data.getData());
			factory.forExisting(details);
			details.releaseAllData();
			return details;
		}
	}

	/**
	 * Times a task once to capture the compile cost, then {@link #STEADY_CALLS} more times to capture
	 * the steady-state cost.
	 *
	 * @param task the task to time
	 * @return the timing of the task
	 */
	private static Timing time(Supplier<?> task) {
		long first = runMillis(task);
		double[] steady = new double[STEADY_CALLS];
		for (int i = 0; i < STEADY_CALLS; i++) {
			reclaim();
			steady[i] = runMillis(task);
		}
		reclaim();
		Arrays.sort(steady);
		double median = steady[steady.length / 2];
		double p95 = steady[(int) Math.min(steady.length - 1, Math.ceil(0.95 * steady.length) - 1)];
		return new Timing(first, median, p95);
	}

	/**
	 * Reclaims the direct buffers the previous call allocated: the frequency pass allocates native
	 * buffers that are reclaimed only when the backing objects are collected, so forcing a collection
	 * between timed calls keeps the benchmark within the direct-memory ceiling and so measures the
	 * steady-state compute cost rather than an allocation cliff.
	 */
	private static void reclaim() {
		System.gc();
		try {
			Thread.sleep(50);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** Returns the number of kernels compiled in this process so far, on any backend. */
	private static long compileCount() {
		return HardwareOperator.cpuCompileCount + HardwareOperator.gpuCompileCount;
	}

	/** Runs a task once and returns its wall-clock duration in milliseconds. */
	private static long runMillis(Supplier<?> task) {
		long start = System.nanoTime();
		sink = task.get();
		return (System.nanoTime() - start) / 1_000_000L;
	}

	/** Logs one timing row. */
	private void logRow(double seconds, String kind, Timing timing) {
		log(String.format("%9.1f %-9s %11d %14.1f %11.1f",
				seconds, kind, timing.firstCallMillis(), timing.steadyMedian(), timing.steadyP95()));
	}

	/**
	 * The first-call and steady-state timings of a task.
	 *
	 * @param firstCallMillis the first call's duration (including compilation), in milliseconds
	 * @param steadyMedian    the median steady-state duration, in milliseconds
	 * @param steadyP95       the 95th-percentile steady-state duration, in milliseconds
	 */
	private record Timing(long firstCallMillis, double steadyMedian, double steadyP95) {}
}
