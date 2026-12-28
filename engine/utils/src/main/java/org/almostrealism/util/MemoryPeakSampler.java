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
import org.almostrealism.hardware.mem.RAM;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Test support that samples <em>tracked</em> and <em>physical</em> memory on a daemon thread and
 * keeps the peaks since the last reset, for measurements of how much memory a workload needs at
 * its worst moment.
 *
 * <p><em>Tracked</em> memory is the sum of {@link HardwareMemoryProvider#getAllocatedMemory()}
 * over the accounting memory providers of the configured backends (see
 * {@link AllocationTestFeatures#accountingMemoryProviders()}); it is what
 * {@code AR_HARDWARE_MEMORY_SCALE} caps. <em>Physical</em> memory is the {@code Footprint:} total
 * reported by {@code /usr/bin/footprint} for this process, and its {@code IOAccelerator (graphics)}
 * category is the GPU-buffer part of it; both read 0 where {@code footprint} is unavailable.</p>
 *
 * <p>While the sampler runs, tracked memory is sampled on the allocating thread each time one of
 * the accounting providers completes an allocation (see
 * {@link HardwareMemoryProvider#addAllocationListener}), as well as every {@link #TICK_MILLIS} ms.
 * Tracked memory only rises at an allocation, so its peak is the most that was in use, however
 * briefly: a stage that allocates and then releases more than it allocated (an inference compile
 * that moves the layer buffers onto shared memory, for example) still shows what it allocated
 * first. The footprint is sampled only every {@link #PHYSICAL_EVERY_TICKS} ticks, because each
 * footprint sample starts a process, so the physical peak is a lower bound: a spike shorter than
 * the interval can be missed.</p>
 */
public class MemoryPeakSampler implements AllocationTestFeatures, AutoCloseable {
	/** The interval between tracked-memory samples, in milliseconds. */
	public static final long TICK_MILLIS = 200;

	/** How many ticks pass between physical-footprint samples. */
	public static final int PHYSICAL_EVERY_TICKS = 5;

	/** Bytes in a megabyte, for formatted rows. */
	public static final double MB = 1024.0 * 1024.0;

	/** The footprint total line of {@code /usr/bin/footprint}. */
	private static final Pattern FOOTPRINT_TOTAL = Pattern.compile("Footprint: (\\d+) B");

	/** The GPU-buffer category line of {@code /usr/bin/footprint}. */
	private static final Pattern FOOTPRINT_GRAPHICS = Pattern.compile("^\\s*(\\d+) B.*IOAccelerator \\(graphics\\)");

	/** The peak tracked memory since the last reset, in bytes. */
	private final AtomicLong peakTracked = new AtomicLong();

	/** The peak physical footprint since the last reset, in bytes. */
	private final AtomicLong peakPhysical = new AtomicLong();

	/**
	 * Guards every accumulation into a peak and every reset, so a sample read before a reset
	 * cannot be accumulated after it and carry the previous stage's memory into the new peak.
	 */
	private final Object sampleLock = new Object();

	/**
	 * How many times the peaks have been reset. A tracked sample is read outside
	 * {@link #sampleLock}, so the lock is never held while a provider's own lock is awaited
	 * ({@code getAllocatedMemory} is synchronized on some providers), and is accumulated only if
	 * no reset happened since the read began.
	 */
	private final AtomicLong resets = new AtomicLong();

	/** Samples the tracked memory when an accounting provider completes an allocation. */
	private final Consumer<RAM> allocationSampler = ram -> sampleTracked();

	/** The providers {@link #allocationSampler} listens to, empty unless the sampler is running. */
	private final List<HardwareMemoryProvider<?>> listened = new ArrayList<>();

	/** The sampling thread, or null before {@link #start()}. */
	private Thread thread;

	/** Whether the sampling thread should keep running. */
	private volatile boolean running;

	/**
	 * Starts the sampling thread and the sampling of every allocation of the accounting
	 * providers, resetting the peaks first.
	 *
	 * @return this sampler
	 */
	public MemoryPeakSampler start() {
		resetPeaks();
		running = true;

		synchronized (listened) {
			for (HardwareMemoryProvider<?> provider : accountingMemoryProviders()) {
				provider.addAllocationListener(allocationSampler);
				listened.add(provider);
			}
		}

		thread = new Thread(() -> {
			int tick = 0;
			while (running) {
				sampleTracked();
				if (++tick % PHYSICAL_EVERY_TICKS == 0) samplePhysical();

				try {
					Thread.sleep(TICK_MILLIS);
				} catch (InterruptedException e) {
					return;
				}
			}
		}, "memory peak sampler");
		thread.setDaemon(true);
		thread.start();
		return this;
	}

	/** Stops the sampling thread and the sampling of allocations. */
	public void stop() {
		running = false;
		if (thread != null) thread.interrupt();

		synchronized (listened) {
			listened.forEach(provider -> provider.removeAllocationListener(allocationSampler));
			listened.clear();
		}
	}

	/** Stops the sampling thread and the sampling of allocations. */
	@Override
	public void close() {
		stop();
	}

	/**
	 * Resets the peaks to the current readings, at the start of a stage.
	 *
	 * <p>The peaks are cleared and the reset counted before the current readings are taken, and
	 * those readings are then accumulated rather than set. A sample whose read began before the
	 * reset is therefore dropped, while one whose read began after it is kept even when it is
	 * accumulated before the reset's own readings, so an allocation made during a reset is never
	 * lost from the new peak.</p>
	 */
	public void resetPeaks() {
		synchronized (sampleLock) {
			resets.incrementAndGet();
			peakTracked.set(0);
			peakPhysical.set(0);
		}

		long tracked = trackedBytes();
		long physical = footprint()[0];

		synchronized (sampleLock) {
			peakTracked.accumulateAndGet(tracked, Math::max);
			peakPhysical.accumulateAndGet(physical, Math::max);
		}
	}

	/**
	 * Takes a tracked-memory sample now, in addition to those taken at each allocation and by the
	 * sampling thread. A sample whose read overlaps a {@link #resetPeaks() reset} is not
	 * accumulated, as it may predate the reset.
	 *
	 * @return the tracked bytes read
	 */
	public long sampleTracked() {
		long generation = resets.get();
		long tracked = trackedBytes();

		synchronized (sampleLock) {
			if (resets.get() == generation) peakTracked.accumulateAndGet(tracked, Math::max);
		}

		return tracked;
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
	 * The peak tracked memory since the last reset.
	 *
	 * @return the peak, in bytes
	 */
	public long getPeakTracked() {
		return Math.max(peakTracked.get(), trackedBytes());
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
		return new Reading(tracked, Math.max(peakTracked.get(), tracked),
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
