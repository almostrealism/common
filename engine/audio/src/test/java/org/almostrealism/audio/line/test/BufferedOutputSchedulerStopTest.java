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

package org.almostrealism.audio.line.test;

import org.almostrealism.audio.line.BufferedOutputScheduler;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.sources.AudioBuffer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks that {@link BufferedOutputScheduler#stop()} ends the processing loop
 * even while the scheduler is suspended. A player is stopped (which suspends
 * its scheduler) before it is destroyed, so a stop that left the suspended
 * loop waiting would leak one thread for every destroyed player.
 */
public class BufferedOutputSchedulerStopTest extends TestSuiteBase {

	/** A scheduler whose processing loop the test can run on a thread of its own. */
	private static class LoopScheduler extends BufferedOutputScheduler {
		/**
		 * Creates a scheduler over the given line whose executor never runs anything.
		 *
		 * @param line the output line
		 */
		LoopScheduler(OutputLine line) {
			super(task -> { }, null, null, line,
					AudioBuffer.create(line.getSampleRate(), line.getBufferSize()));
		}

		/** Runs the processing loop on the calling thread until it ends. */
		void loop() { run(); }
	}

	/**
	 * Suspends the scheduler, starts its loop (which then waits for an
	 * unsuspend), stops the scheduler, and asserts the loop ends.
	 */
	@Test(timeout = 30000)
	public void stopEndsASuspendedLoop() throws InterruptedException {
		OutputLine line = new OutputLine() {
			@Override
			public void write(PackedCollection sample) { }
		};

		LoopScheduler scheduler = new LoopScheduler(line);
		scheduler.suspend();

		Thread loop = new Thread(scheduler::loop, "suspended-loop");
		loop.setDaemon(true);
		loop.start();

		// Let the loop reach its wait for an unsuspend
		loop.join(300);
		Assert.assertTrue("the suspended loop should still be waiting", loop.isAlive());

		scheduler.stop();
		loop.join(10_000);
		Assert.assertFalse("stop() must end the loop of a suspended scheduler", loop.isAlive());
	}
}
