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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Checks that {@link BufferedOutputScheduler#suspendAndDiscard()} is atomic
 * with respect to {@link BufferedOutputScheduler#unsuspend()}: an unsuspend
 * that arrives while the discard is flushing the line waits for it, instead
 * of restarting the line between the stop and the flush.
 */
public class BufferedOutputSchedulerDiscardTest extends TestSuiteBase {

	/**
	 * Blocks the first flush of a discard, calls {@code unsuspend()} from
	 * another thread meanwhile, and asserts the line is not restarted until
	 * the discard has finished.
	 */
	@Test(timeout = 30000)
	public void unsuspendWaitsForDiscard() throws InterruptedException {
		CountDownLatch flushEntered = new CountDownLatch(1);
		CountDownLatch releaseFlush = new CountDownLatch(1);
		List<String> calls = Collections.synchronizedList(new ArrayList<>());

		OutputLine line = new OutputLine() {
			@Override
			public void write(PackedCollection sample) { }

			@Override
			public void start() { calls.add("start"); }

			@Override
			public void stop() { calls.add("stop"); }

			@Override
			public void flush() {
				calls.add("flush");
				if (flushEntered.getCount() > 0) {
					flushEntered.countDown();
					try {
						releaseFlush.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
			}
		};

		// The loop is never started; only the suspension transitions are exercised
		BufferedOutputScheduler scheduler = new BufferedOutputScheduler(task -> { }, null, null,
				line, AudioBuffer.create(line.getSampleRate(), line.getBufferSize())) { };

		Thread discard = new Thread(scheduler::suspendAndDiscard, "discard");
		discard.start();
		Assert.assertTrue("discard never reached flush",
				flushEntered.await(10, TimeUnit.SECONDS));

		Thread resume = new Thread(scheduler::unsuspend, "resume");
		resume.start();
		resume.join(300);
		Assert.assertFalse("line restarted while the discard was still flushing",
				calls.contains("start"));

		releaseFlush.countDown();
		discard.join(10_000);
		resume.join(10_000);

		Assert.assertEquals(List.of("stop", "flush", "flush", "start"), calls);
		Assert.assertFalse(scheduler.isSuspended());
	}
}
