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

package org.almostrealism.studio.test;

import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.line.BufferDefaults;
import org.almostrealism.audio.line.DelegatedAudioLine;
import org.almostrealism.audio.line.LineUtilities;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.BufferedAudioPlayer;
import org.almostrealism.studio.ScheduledOutputAudioPlayer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.BooleanSupplier;

/**
 * Checks that {@link ScheduledOutputAudioPlayer#stop()} silences the output
 * promptly and that the next {@link ScheduledOutputAudioPlayer#play()} does not
 * replay audio queued before the stop.
 * <p>
 * The output is a {@link QueueingOutputLine}: like a hardware line it keeps a
 * queue of written frames and plays them in real time while started, and its
 * {@link OutputLine#stop()} retains the queue while {@link OutputLine#flush()}
 * empties it. It is reached through a {@link DelegatedAudioLine}, which is how
 * a streaming player's scheduler reaches the hardware line, so the test also
 * covers the delegate forwarding the lifecycle calls.
 */
public class ScheduledOutputStopLatencyTest extends TestSuiteBase implements AudioTestFeatures {
	/** The stop and start latency target, in milliseconds. */
	public static final long LATENCY_TARGET_MS = 100;

	/**
	 * After a stop, no non-silent frame is played later than the latency
	 * target, nothing written before the stop is left queued, and the next
	 * play is heard from newly written audio within the latency target.
	 */
	@Test(timeout = 120_000)
	public void stopDiscardsQueuedAudio() throws InterruptedException {
		int sampleRate = OutputLine.sampleRate;
		int bufferSize = BufferDefaults.defaultBufferSize;

		QueueingOutputLine device = new QueueingOutputLine(bufferSize, sampleRate);
		DelegatedAudioLine line = new DelegatedAudioLine(null, device, bufferSize);

		BufferedAudioPlayer player = new BufferedAudioPlayer(1, sampleRate, 60 * sampleRate);
		player.load(0, getTestWavPath());

		ScheduledOutputAudioPlayer scheduled = new ScheduledOutputAudioPlayer(player, line, null);
		device.start();
		scheduled.start();

		try {
			scheduled.play();
			waitFor(() -> device.getQueuedNonSilentFrames() > sampleRate / 4, 60_000,
					"audio never reached the device queue");

			scheduled.stop();
			long stopped = System.nanoTime();
			log("Stopped with " + device.getQueuedFrames() + " frames queued after stop");

			Assert.assertEquals("audio written before stop is still queued",
					0, device.getQueuedFrames());

			Thread.sleep(500);
			long lastSound = device.getLastNonSilentPlayNanos();
			double tailMs = (lastSound - stopped) / 1e6;
			log("Last non-silent frame played " + tailMs + " ms after stop");
			Assert.assertTrue("sound continued " + tailMs + " ms after stop",
					tailMs <= LATENCY_TARGET_MS);

			device.clearHistory();
			long played = System.nanoTime();
			scheduled.play();
			waitFor(() -> device.getFirstNonSilentPlayNanos() > 0, 10_000,
					"no audio was played after play()");

			double startMs = (device.getFirstNonSilentPlayNanos() - played) / 1e6;
			log("First non-silent frame played " + startMs + " ms after play");
			Assert.assertFalse("audio queued before the stop was played after play()",
					device.isStaleAudioPlayed());
			Assert.assertTrue("start took " + startMs + " ms",
					startMs <= LATENCY_TARGET_MS);
		} finally {
			scheduled.destroy();
		}
	}

	/**
	 * Polls {@code condition} until it holds or {@code timeoutMs} passes.
	 *
	 * @param condition the condition to wait for
	 * @param timeoutMs the maximum wait in milliseconds
	 * @param message   the failure message if the condition never holds
	 * @throws InterruptedException if interrupted while waiting
	 */
	private static void waitFor(BooleanSupplier condition,
								long timeoutMs, String message) throws InterruptedException {
		long end = System.currentTimeMillis() + timeoutMs;
		while (!condition.getAsBoolean()) {
			if (System.currentTimeMillis() > end) Assert.fail(message);
			Thread.sleep(5);
		}
	}

	/**
	 * An {@link OutputLine} that behaves like a hardware line's queue: written
	 * frames are queued and consumed in real time while the line is started.
	 * It records when the first and last non-silent frames were played, and
	 * whether a frame written before {@link #clearHistory()} was played after it.
	 */
	private static final class QueueingOutputLine implements OutputLine {
		/** The written frames waiting to be played, one chunk per write. */
		private final Deque<Chunk> queue = new ArrayDeque<>();

		/** The buffer size reported to the scheduler, in frames. */
		private final int bufferSize;

		/** The rate at which queued frames are played, in frames per second. */
		private final int sampleRate;

		/** True while the line is started and consuming its queue. */
		private boolean running;

		/** The time the queue was last advanced. */
		private long lastAdvanceNanos;

		/** Fractional frames of elapsed time not yet consumed. */
		private double carry;

		/** Total frames played since construction. */
		private long consumedFrames;

		/** The current write generation; see {@link #clearHistory()}. */
		private long generation;

		/** When the first non-silent frame of this generation was played, or 0. */
		private long firstNonSilentPlayNanos;

		/** When the last non-silent frame of this generation was played, or 0. */
		private long lastNonSilentPlayNanos;

		/** True if a frame from an earlier generation was played in this one. */
		private boolean staleAudioPlayed;

		/**
		 * Creates a stopped line with an empty queue.
		 *
		 * @param bufferSize the buffer size reported to the scheduler, in frames
		 * @param sampleRate the playback rate, in frames per second
		 */
		QueueingOutputLine(int bufferSize, int sampleRate) {
			this.bufferSize = bufferSize;
			this.sampleRate = sampleRate;
		}

		@Override
		public synchronized void write(PackedCollection sample) {
			advance();
			int frames = LineUtilities.frameCount(sample);
			boolean sound = sample.doubleStream().anyMatch(v -> Math.abs(v) > 1e-6);
			queue.addLast(new Chunk(frames, sound, generation));
		}

		/** Plays the frames the elapsed time allows, oldest first. */
		private void advance() {
			long now = System.nanoTime();
			if (running) {
				carry += (now - lastAdvanceNanos) * sampleRate / 1e9;
			}
			lastAdvanceNanos = now;

			while (carry >= 1 && !queue.isEmpty()) {
				Chunk head = queue.peekFirst();
				int take = (int) Math.min(head.remaining, (long) carry);
				head.remaining -= take;
				carry -= take;
				consumedFrames += take;

				if (head.sound) {
					if (firstNonSilentPlayNanos == 0) firstNonSilentPlayNanos = now;
					lastNonSilentPlayNanos = now;
					if (head.generation != generation) staleAudioPlayed = true;
				}

				if (head.remaining == 0) queue.removeFirst();
			}

			// An empty queue does not bank time for later writes
			if (queue.isEmpty()) carry = 0;
		}

		@Override
		public synchronized int getReadPosition() {
			advance();
			return (int) (consumedFrames % bufferSize);
		}

		@Override
		public int getBufferSize() { return bufferSize; }

		@Override
		public int getSampleRate() { return sampleRate; }

		@Override
		public synchronized void start() {
			advance();
			running = true;
		}

		@Override
		public synchronized void stop() {
			advance();
			running = false;
		}

		@Override
		public synchronized void flush() {
			advance();
			queue.clear();
			carry = 0;
		}

		@Override
		public synchronized boolean isActive() { return running; }

		/** Returns the number of frames waiting to be played. */
		synchronized long getQueuedFrames() {
			advance();
			return queue.stream().mapToLong(c -> c.remaining).sum();
		}

		/** Returns the number of queued frames that belong to non-silent writes. */
		synchronized long getQueuedNonSilentFrames() {
			advance();
			return queue.stream().filter(c -> c.sound).mapToLong(c -> c.remaining).sum();
		}

		/** Returns when the first non-silent frame of this generation was played, or 0. */
		synchronized long getFirstNonSilentPlayNanos() {
			advance();
			return firstNonSilentPlayNanos;
		}

		/** Returns when the last non-silent frame of this generation was played, or 0. */
		synchronized long getLastNonSilentPlayNanos() {
			advance();
			return lastNonSilentPlayNanos;
		}

		/** Returns true if a frame written before {@link #clearHistory()} was played after it. */
		synchronized boolean isStaleAudioPlayed() {
			advance();
			return staleAudioPlayed;
		}

		/**
		 * Starts a new generation: frames written from now on are current,
		 * and frames written before are stale if they are played later.
		 */
		synchronized void clearHistory() {
			advance();
			generation++;
			firstNonSilentPlayNanos = 0;
			lastNonSilentPlayNanos = 0;
			staleAudioPlayed = false;
		}

		/** A run of frames from one write. */
		private static final class Chunk {
			/** Frames of this chunk not yet played. */
			private long remaining;

			/** True if the write held any non-silent frame. */
			private final boolean sound;

			/** The generation the chunk was written in. */
			private final long generation;

			/** Creates a chunk of {@code frames} unplayed frames. */
			Chunk(long frames, boolean sound, long generation) {
				this.remaining = frames;
				this.sound = sound;
				this.generation = generation;
			}
		}
	}
}
