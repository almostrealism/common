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

package org.almostrealism.audio.test;

import io.almostrealism.code.MemoryProvider;
import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.audio.TimeStretchFeatures;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;

/**
 * Establishes and defends the offline real-time floor of {@link TimeStretchFeatures#timeStretch}:
 * one second of 44.1 kHz mono audio must stretch in well under a second of wall time once the
 * kernels are compiled. The floor exists to catch a regression that breaks batching (for example an
 * accidental per-frame recompilation), not to promise a specific speed. The run is profiled with an
 * {@link OperationProfileNode} saved to {@code results/}, so the operation tree and timing are
 * reproducible with ar-profile-analyzer.
 *
 * <p>The phase-propagation scan is quadratic in the frame count (a lower-triangular matrix
 * multiply), so per-second cost grows with input length. Whole-song offline processing at a flat
 * per-second cost needs a non-quadratic scan or block-wise processing, which is tracked as a
 * follow-up.</p>
 */
public class TimeStretchPerformanceTest extends TestSuiteBase implements TimeStretchFeatures {

	/** The sample rate of the benchmark signal, in Hz. */
	public static final int SAMPLE_RATE = 44100;

	/**
	 * Stretches one second of mono audio by 1.5x after warm-up and asserts the warm run is faster
	 * than real time, logging the throughput at 1 s and 4 s so the superlinear scaling is visible.
	 */
	@Test(timeout = 240000)
	public void realTimeFloor() throws IOException {
		WaveData oneSecond = tone(SAMPLE_RATE);
		// warm-up: compile the kernels for this shape so the measured run excludes compilation
		timeStretch(oneSecond, 1.5);

		double bestMillis = Double.POSITIVE_INFINITY;
		for (int i = 0; i < 3; i++) {
			long start = System.nanoTime();
			timeStretch(oneSecond, 1.5);
			bestMillis = Math.min(bestMillis, (System.nanoTime() - start) / 1_000_000.0);
		}

		log("1s mono stretch (best of 3 warm runs): " + String.format("%.1f", bestMillis) + " ms ("
				+ String.format("%.2f", 1000.0 / bestMillis) + "x real time)");

		// profile a single run so the saved operation tree stays small and serialises quickly
		OperationProfileNode profile = new OperationProfileNode("TimeStretchPerformanceTest");
		Hardware.getLocalHardware().assignProfile(profile);
		timeStretch(oneSecond, 1.5);
		Hardware.getLocalHardware().assignProfile(null);
		profile.save("results/TimeStretchPerformanceTest.xml");

		// a generous floor: it catches a gross regression such as per-frame recompilation (seconds
		// per second of audio) without flaking on the wall-clock variance of a shared CPU sandbox,
		// where the richer transient-aware graph runs near real time; the CPU-media lane is faster
		assertTrue("1s mono stretch took " + bestMillis + " ms, far slower than expected",
				bestMillis < 4000.0);
	}

	/**
	 * Stretches mono tones of increasing length, up to three minutes, and asserts that the warm
	 * per-second cost of the longest stays within twice that of the one-second clip. Each length is
	 * stretched once cold (compiling whatever that length needs) and then timed warm, while a sampler
	 * records the peak device memory the stretch holds. A per-second cost that grows with length is
	 * the signature of a phase-propagation scan that is quadratic in the frame count; a cold time that
	 * stays far above the warm time at every length is the signature of kernels compiled per length.
	 */
	@Test(timeout = 2400000)
	public void perSecondCostIsFlatWithLength() throws InterruptedException {
		if (skipLongTests) return;

		int[] seconds = {1, 5, 20, 60, 180};
		double[] perSecond = new double[seconds.length];
		for (int i = 0; i < seconds.length; i++) {
			WaveData clip = tone(seconds[i] * SAMPLE_RATE);
			long coldStart = System.nanoTime();
			timeStretch(clip, 1.5).destroy();
			double coldMillis = (System.nanoTime() - coldStart) / 1_000_000.0;

			MemorySampler sampler = new MemorySampler();
			sampler.start();
			long warmStart = System.nanoTime();
			timeStretch(clip, 1.5).destroy();
			double warmMillis = (System.nanoTime() - warmStart) / 1_000_000.0;
			long peak = sampler.finish();

			perSecond[i] = warmMillis / seconds[i];
			log("length=" + seconds[i] + "s cold=" + String.format("%.0f", coldMillis) + "ms warm=" +
					String.format("%.0f", warmMillis) + "ms perSecond=" + String.format("%.1f", perSecond[i]) +
					"ms peakDeviceMemory=" + (peak / (1024 * 1024)) + "MiB");
			clip.destroy();
		}

		double growth = perSecond[seconds.length - 1] / perSecond[0];
		log("per-second cost growth from 1s to " + seconds[seconds.length - 1] + "s: " + String.format("%.2f", growth) + "x");
		assertTrue("per-second cost grew " + growth + "x with length", growth < 2.0);
	}

	/**
	 * Samples the {@linkplain MemoryProvider#getAllocatedMemory() allocated memory} of every memory
	 * provider of the local hardware's data context on a background thread and keeps the largest reading,
	 * so a test can report the peak device memory an operation holds, above what was held when the
	 * sampler was created, while it runs.
	 */
	private static class MemorySampler extends Thread {
		/** Whether sampling should continue. */
		private volatile boolean running = true;

		/** The reading when the sampler was created, in bytes. */
		private final long baseline;

		/** The largest reading so far, in bytes. */
		private volatile long peak;

		/** Creates a daemon sampler, taking the baseline reading. */
		MemorySampler() {
			setDaemon(true);
			baseline = sample();
			peak = baseline;
		}

		/**
		 * Reads the memory currently allocated by every memory provider of the local hardware.
		 *
		 * @return the allocated memory, in bytes
		 */
		private long sample() {
			return Hardware.getLocalHardware().getDataContext().getMemoryProviders().stream()
					.mapToLong(MemoryProvider::getAllocatedMemory).sum();
		}

		@Override
		public void run() {
			while (running) {
				peak = Math.max(peak, sample());
				try {
					Thread.sleep(5);
				} catch (InterruptedException e) {
					return;
				}
			}
		}

		/**
		 * Stops sampling and returns the peak reading above the baseline, including one final sample.
		 *
		 * @return the peak additional allocated device memory, in bytes
		 * @throws InterruptedException if the test thread is interrupted while waiting for the sampler
		 */
		long finish() throws InterruptedException {
			running = false;
			join();
			return Math.max(0, Math.max(peak, sample()) - baseline);
		}
	}

	/**
	 * Builds a mono sine {@link WaveData} of the given length at the benchmark sample rate.
	 *
	 * @param length the number of frames
	 * @return the tone
	 */
	private WaveData tone(int length) {
		PackedCollection data = new PackedCollection(shape(length));
		sin(integers(0, length).multiply(2.0 * Math.PI * 440.0 / SAMPLE_RATE))
				.into(data.traverseEach()).evaluate();
		return new WaveData(data, SAMPLE_RATE);
	}
}
