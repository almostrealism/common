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
import org.almostrealism.hardware.mem.NativeRef;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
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
 * <p><em>Added</em> memory is the part of tracked memory held by blocks allocated since the last
 * reset. Memory that was already allocated at the reset, and is released while the stage runs,
 * lowers tracked memory but not added memory: when other work left blocks behind that are only
 * released later, such as compiled kernels evicted from the instruction cache or memory the
 * collector finds unreachable during the stage, the peak of added memory still measures what the
 * stage itself holds at once, whereas the peak of tracked memory less its starting reading would
 * understate it by what was released.</p>
 *
 * <p>Tracked memory is sampled every {@link #TICK_MILLIS} ms and the footprint only every
 * {@link #PHYSICAL_EVERY_TICKS} ticks, because each footprint sample starts a process. A peak is
 * therefore a lower bound: a spike shorter than the interval can be missed, and the physical peak
 * is a looser bound than the tracked one.</p>
 */
public class MemoryPeakSampler implements AllocationTestFeatures, AutoCloseable {
	/** The interval between tracked-memory samples, in milliseconds. */
	public static final long TICK_MILLIS = 200;

	/** How many ticks pass between physical-footprint samples. */
	public static final int PHYSICAL_EVERY_TICKS = 5;

	/** The interval between readings while waiting for pending releases, in milliseconds. */
	public static final long RELEASE_POLL_MILLIS = 50;

	/** How many consecutive readings must not fall for pending releases to count as settled. */
	public static final int STABLE_READINGS = 5;

	/** The longest wait for pending releases, in milliseconds. */
	public static final long RELEASE_WAIT_MILLIS = 5000;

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

	/** The peak {@link #addedBytes() added} memory since the last reset, in bytes. */
	private final AtomicLong peakAdded = new AtomicLong();

	/**
	 * The blocks the accounting memory providers held at the last reset, identified by reference,
	 * which {@link #addedBytes()} leaves out. Written and read only under {@link #sampleLock}, so
	 * added memory is never computed against the baseline of a reset that happens concurrently.
	 */
	private Set<NativeRef<?>> baseline = Collections.emptySet();

	/**
	 * Guards every read-and-accumulate of a peak and every reset, so a sample read before a reset
	 * cannot be accumulated after it and carry the previous stage's memory into the new peak.
	 */
	private final Object sampleLock = new Object();

	/** The sampling thread, or null before {@link #start()}. */
	private Thread thread;

	/** Whether the sampling thread should keep running. */
	private volatile boolean running;

	/**
	 * Starts the sampling thread, after {@linkplain #awaitPendingReleases() waiting for memory
	 * that is already garbage to be released} and then resetting the peaks. Without that wait,
	 * memory left unreachable by earlier work could be released while the measured stage runs,
	 * offsetting what the stage allocates, so that the peak would understate it or never rise
	 * above the reading it started from.
	 *
	 * @return this sampler
	 */
	public MemoryPeakSampler start() {
		awaitPendingReleases();
		resetPeaks();
		running = true;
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

	/**
	 * Collects the heap and waits until tracked memory stops falling: a block whose owner became
	 * unreachable is released only after the collector finds it and the provider's release thread
	 * processes it, so tracked memory keeps falling for a moment after the collection. The wait
	 * ends once {@link #STABLE_READINGS} consecutive readings, {@link #RELEASE_POLL_MILLIS} ms
	 * apart, have not fallen, or after {@link #RELEASE_WAIT_MILLIS} ms.
	 *
	 * @return the tracked bytes once releases have settled
	 */
	public long awaitPendingReleases() {
		System.gc();
		long deadline = System.currentTimeMillis() + RELEASE_WAIT_MILLIS;
		long tracked = trackedBytes();
		int stable = 0;

		while (stable < STABLE_READINGS && System.currentTimeMillis() < deadline) {
			try {
				Thread.sleep(RELEASE_POLL_MILLIS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}

			long reading = trackedBytes();
			stable = reading < tracked ? 0 : stable + 1;
			tracked = reading;
		}

		return tracked;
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

	/**
	 * Resets the peaks to the current readings, at the start of a stage, and takes the blocks
	 * allocated now as the baseline that {@linkplain #addedBytes() added} memory leaves out.
	 */
	public void resetPeaks() {
		synchronized (sampleLock) {
			Set<NativeRef<?>> blocks = Collections.newSetFromMap(new IdentityHashMap<>());
			accountingMemoryProviders().forEach(provider -> blocks.addAll(provider.getAllocated()));
			baseline = blocks;
			peakAdded.set(0);
			peakTracked.set(trackedBytes());
			peakPhysical.set(footprint()[0]);
		}
	}

	/**
	 * Takes a tracked-memory sample now, in addition to the sampling thread's, so a caller that
	 * knows it is at a high point (just before releasing a large buffer) cannot have it missed.
	 * The {@linkplain #addedBytes() added} memory is sampled with it.
	 *
	 * @return the tracked bytes read
	 */
	public long sampleTracked() {
		synchronized (sampleLock) {
			long tracked = trackedBytes();
			peakTracked.accumulateAndGet(tracked, Math::max);
			peakAdded.accumulateAndGet(addedBytes(), Math::max);
			return tracked;
		}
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
	 * The peak {@linkplain #addedBytes() added} memory since the last reset: the most memory held
	 * at once, at a sample, by blocks allocated after the reset.
	 *
	 * @return the peak, in bytes
	 */
	public long getPeakAdded() {
		synchronized (sampleLock) {
			return Math.max(peakAdded.get(), addedBytes());
		}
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
	 * Returns the bytes the accounting memory providers of the configured backends hold in blocks
	 * allocated since the last {@linkplain #resetPeaks() reset}: the {@linkplain #trackedBytes()
	 * tracked} memory less the blocks of the baseline that are not yet freed. A block released and
	 * allocated again at the same address is a new block, and counts.
	 *
	 * @return the added bytes
	 */
	public long addedBytes() {
		synchronized (sampleLock) {
			// TODO(review): a baseline block is freed before its bytes leave trackedBytes(); a sample in that window overstates added memory
			long retained = baseline.stream()
					.filter(block -> !block.isFreed())
					.mapToLong(NativeRef::getSize)
					.sum();
			return Math.max(0, trackedBytes() - retained);
		}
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
