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

import org.almostrealism.hardware.mem.HardwareMemoryProvider;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Test support that reports the peaks of <em>tracked</em> and <em>physical</em> memory since the
 * last reset, for measurements of how much memory a workload needs at its worst moment.
 *
 * <p><em>Tracked</em> memory is the sum of {@link HardwareMemoryProvider#getAllocatedMemory()}
 * over the accounting memory providers of the configured backends (see
 * {@link AllocationTestFeatures#accountingMemoryProviders()}); it is what
 * {@code AR_HARDWARE_MEMORY_SCALE} caps. <em>Physical</em> memory is the {@code Footprint:} total
 * reported by {@code /usr/bin/footprint} for this process, and its {@code IOAccelerator (graphics)}
 * category is the GPU-buffer part of it; both read 0 where {@code footprint} is unavailable.</p>
 *
 * <p>The tracked peak is the one the providers record themselves at every allocation
 * ({@link HardwareMemoryProvider#getPeakAllocatedMemory()}), so no spike is too short to be
 * included. With one accounting provider it is exact; with several it is an upper bound, since
 * their peaks need not have occurred at the same moment. A {@link #resetPeaks() reset} starts a
 * new measurement on the providers, so two samplers cannot measure different stages at once.</p>
 *
 * <p>The physical footprint has no such record and is sampled on a daemon thread every
 * {@link #PHYSICAL_SAMPLE_MILLIS} ms, because each sample starts a process. Its peak is therefore
 * a lower bound: a spike shorter than the interval can be missed.</p>
 */
public class MemoryPeakSampler implements AllocationTestFeatures, AutoCloseable {
	/** The interval between physical-footprint samples, in milliseconds. */
	public static final long PHYSICAL_SAMPLE_MILLIS = 1000;

	/** Bytes in a megabyte, for formatted rows. */
	public static final double MB = 1024.0 * 1024.0;

	/** The footprint total line of {@code /usr/bin/footprint}. */
	private static final Pattern FOOTPRINT_TOTAL = Pattern.compile("Footprint: (\\d+) B");

	/** The GPU-buffer category line of {@code /usr/bin/footprint}. */
	private static final Pattern FOOTPRINT_GRAPHICS = Pattern.compile("^\\s*(\\d+) B.*IOAccelerator \\(graphics\\)");

	/** The peak physical footprint since the last reset, in bytes. */
	private final AtomicLong peakPhysical = new AtomicLong();

	/**
	 * Guards every read-and-accumulate of the physical peak and every reset, so a sample read before
	 * a reset cannot be accumulated after it and carry the previous stage's memory into the new peak.
	 */
	private final Object sampleLock = new Object();

	/** The sampling thread, or null before {@link #start()}. */
	private Thread thread;

	/** Whether the sampling thread should keep running. */
	private volatile boolean running;

	/**
	 * Starts the thread that samples the physical footprint, resetting the peaks first.
	 *
	 * @return this sampler
	 */
	public MemoryPeakSampler start() {
		resetPeaks();
		running = true;
		thread = new Thread(() -> {
			while (running) {
				try {
					Thread.sleep(PHYSICAL_SAMPLE_MILLIS);
				} catch (InterruptedException e) {
					return;
				}

				samplePhysical();
			}
		}, "memory peak sampler");
		thread.setDaemon(true);
		thread.start();
		return this;
	}

	/** Stops the sampling thread. */
	public void stop() {
		running = false;
		if (thread != null) thread.interrupt();
	}

	/** Stops the sampling thread. */
	@Override
	public void close() {
		stop();
	}

	/** Resets the peaks to the current readings, at the start of a stage. */
	public void resetPeaks() {
		synchronized (sampleLock) {
			resetPeakAllocatedMemory();
			peakPhysical.set(footprint()[0]);
		}
	}

	/**
	 * Reads the tracked memory now. The peak does not depend on it, because the providers record
	 * their own.
	 *
	 * @return the tracked bytes read
	 */
	public long sampleTracked() {
		return trackedBytes();
	}

	/**
	 * Takes a physical-footprint sample and accumulates it into the physical peak, under the same
	 * lock as {@link #resetPeaks()}.
	 */
	private void samplePhysical() {
		synchronized (sampleLock) {
			peakPhysical.accumulateAndGet(footprint()[0], Math::max);
		}
	}

	/**
	 * The peak tracked memory since the last reset. Unlike {@link #peakAllocatedMemory()}, this
	 * reads 0 rather than failing on a backend that does not account for its allocations.
	 *
	 * @return the peak, in bytes
	 */
	public long getPeakTracked() {
		long peak = accountingMemoryProviders().stream()
				.mapToLong(HardwareMemoryProvider::getPeakAllocatedMemory).sum();
		return Math.max(peak, trackedBytes());
	}

	/**
	 * The peak physical footprint since the last reset.
	 *
	 * @return the peak, in bytes, or 0 where {@code footprint} is unavailable
	 */
	public long getPeakPhysical() {
		return peakPhysical.get();
	}

	/**
	 * Collects the heap and waits a second, three times, then returns the settled readings
	 * together with the peaks since the last reset.
	 *
	 * @return the readings
	 */
	public Reading settle() {
		for (int i = 0; i < 3; i++) {
			System.gc();
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		long tracked = trackedBytes();
		long[] physical = footprint();
		return new Reading(tracked, Math.max(getPeakTracked(), tracked),
				physical[0], Math.max(peakPhysical.get(), physical[0]), physical[1]);
	}

	/**
	 * Returns the memory the accounting memory providers of the configured backends hold.
	 * Unlike {@link #allocatedMemory()}, this reads 0 rather than failing on a backend that
	 * does not account for its allocations.
	 *
	 * @return the tracked bytes
	 */
	public long trackedBytes() {
		return accountingMemoryProviders().stream().mapToLong(HardwareMemoryProvider::getAllocatedMemory).sum();
	}

	/**
	 * Returns the physical footprint of this process and its {@code IOAccelerator (graphics)}
	 * category, as reported by {@code /usr/bin/footprint}.
	 *
	 * @return the footprint and the graphics category in bytes, 0 where unavailable
	 */
	public static long[] footprint() {
		long[] result = new long[2];

		try {
			Process process = new ProcessBuilder("/usr/bin/footprint", "-p",
					String.valueOf(ProcessHandle.current().pid()), "-f", "bytes")
					.redirectErrorStream(true).start();
			try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
				String line;
				while ((line = in.readLine()) != null) {
					Matcher t = FOOTPRINT_TOTAL.matcher(line);
					if (result[0] == 0 && t.find()) result[0] = Long.parseLong(t.group(1));
					Matcher g = FOOTPRINT_GRAPHICS.matcher(line);
					if (g.find()) result[1] = Long.parseLong(g.group(1));
				}
			}
			process.waitFor();
		} catch (IOException e) {
			return result;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}

		return result;
	}

	/**
	 * The settled readings at the end of a stage, with the peaks during it.
	 *
	 * @param tracked      the settled tracked memory, in bytes
	 * @param peakTracked  the peak tracked memory during the stage, in bytes
	 * @param physical     the settled physical footprint, in bytes
	 * @param peakPhysical the peak physical footprint during the stage, in bytes
	 * @param graphics     the settled {@code IOAccelerator (graphics)} footprint, in bytes
	 */
	public record Reading(long tracked, long peakTracked, long physical, long peakPhysical, long graphics) {
		/** The header of the table {@link #row} produces rows for. */
		public static final String HEADER =
				"| Stage | Seconds | Tracked | Peak tracked | Physical | Peak physical | IOAccelerator (graphics) |";

		/**
		 * Formats these readings as a markdown table row, in megabytes.
		 *
		 * @param stage the name of the stage
		 * @param nanos the duration of the stage, or 0 if it is not timed
		 * @return the row, matching {@link #HEADER}
		 */
		public String row(String stage, long nanos) {
			return String.format(Locale.ROOT, "| %s | %.1f | %.0f | %.0f | %.0f | %.0f | %.0f |", stage, nanos / 1e9,
					tracked / MB, peakTracked / MB, physical / MB, peakPhysical / MB, graphics / MB);
		}
	}
}
