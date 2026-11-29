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

package org.almostrealism.studio;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Verifies the default methods {@link RealtimeRunner} provides on top of its abstract
 * operations: the no-argument {@link RealtimeRunner#retarget(long)} delegates to the
 * two-argument form with a {@code null} task, and {@link RealtimeRunner#isRingFull()} compares
 * the rendered/consumed gap against the ring depth.
 */
public class RealtimeRunnerTest extends TestSuiteBase {

	/**
	 * Minimal {@link RealtimeRunner} that records {@link #retarget(long, Runnable)} arguments and
	 * reports caller-supplied ring counters, so the interface's default methods can be exercised
	 * without a scene or audio hardware.
	 */
	private static class StubRunner implements RealtimeRunner {
		/** Buffers reported as rendered since the last restart. */
		private long rendered;
		/** Buffers reported as consumed since the last restart. */
		private long consumed;
		/** Ring depth this stub reports. */
		private int slots = 1;
		/** Frame passed to the most recent {@link #retarget(long, Runnable)}. */
		private long lastRetargetFrame = Long.MIN_VALUE;
		/** Task passed to the most recent {@link #retarget(long, Runnable)}. */
		private Runnable lastWhileStopped = () -> { };
		/** Whether {@link #retarget(long, Runnable)} has been called. */
		private boolean retargeted;

		@Override
		public void retarget(long startFrame, Runnable whileStopped) {
			this.lastRetargetFrame = startFrame;
			this.lastWhileStopped = whileStopped;
			this.retargeted = true;
		}

		@Override
		public boolean slotReady() { return rendered > consumed; }

		@Override
		public long buffersRendered() { return rendered; }

		@Override
		public long buffersConsumed() { return consumed; }

		@Override
		public int renderAheadSlots() { return slots; }

		@Override
		public RealtimePositionWindow getWindow() { return new RealtimePositionWindow(); }

		@Override
		public Supplier<Runnable> tick() { return () -> () -> { }; }

		@Override
		public Supplier<Runnable> setup() { return () -> () -> { }; }
	}

	/** {@link RealtimeRunner#retarget(long)} forwards the frame and a {@code null} task. */
	@Test(timeout = 10000)
	public void retargetWithoutTaskDelegatesWithNullRunnable() {
		StubRunner runner = new StubRunner();
		AtomicReference<Runnable> seenTask = new AtomicReference<>(() -> { });
		AtomicLong seenFrame = new AtomicLong(-1);

		RealtimeRunner recording = new StubRunner() {
			@Override
			public void retarget(long startFrame, Runnable whileStopped) {
				seenFrame.set(startFrame);
				seenTask.set(whileStopped);
			}
		};

		recording.retarget(4096);
		Assert.assertEquals("the frame is forwarded unchanged", 4096, seenFrame.get());
		Assert.assertNull("the no-arg retarget supplies a null task", seenTask.get());

		runner.retarget(99);
		Assert.assertTrue(runner.retargeted);
		Assert.assertEquals(99, runner.lastRetargetFrame);
		Assert.assertNull(runner.lastWhileStopped);
	}

	/** The ring is full exactly when the rendered-minus-consumed gap reaches the ring depth. */
	@Test(timeout = 10000)
	public void isRingFullComparesGapToDepth() {
		StubRunner runner = new StubRunner();
		runner.slots = 3;

		runner.rendered = 2;
		runner.consumed = 0;
		Assert.assertFalse("a gap below the depth is not full", runner.isRingFull());

		runner.rendered = 3;
		Assert.assertTrue("a gap equal to the depth is full", runner.isRingFull());

		runner.consumed = 1;
		Assert.assertFalse("consuming a buffer reopens the ring", runner.isRingFull());

		runner.rendered = 10;
		Assert.assertTrue("a gap beyond the depth is still full", runner.isRingFull());
	}
}
