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

package org.almostrealism.hardware.test;

import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.hardware.metal.MetalCommandRunner;
import org.almostrealism.hardware.metal.MetalComputeContext;
import org.almostrealism.hardware.metal.MetalDataContext;
import org.almostrealism.hardware.metal.MetalOperatorMap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies that destroying a {@link MetalComputeContext} destroys and drains its
 * {@link MetalCommandRunner} before the context's command queue is released, as destroying a
 * CUDA context does for its stream runner: work still open in a command buffer is committed and
 * completed, its completion callbacks run, and the runner refuses further work instead of leaving
 * its thread alive on a released queue.
 */
public class MetalComputeContextTeardownTest extends TestSuiteBase {

	/** A Metal compute context of its own, so destroying it leaves the shared one untouched. */
	private static final class OwnContext extends MetalComputeContext {
		/**
		 * Creates and initializes a context on the device of {@code shared}.
		 *
		 * @param shared the shared Metal context, whose data context and device are reused
		 */
		private OwnContext(MetalComputeContext shared) {
			super((MetalDataContext) shared.getDataContext());
			init(shared.getMtlDevice());
		}
	}

	/** Destroying the context completes an un-waited dispatch and closes its runner. */
	@Test(timeout = 60000)
	public void destroyDrainsCommandRunner() {
		MetalComputeContext shared = SemaphoreChainBatchingTest.metalContext();
		if (shared == null) {
			log("skipping, no MetalComputeContext available");
			return;
		}

		OwnContext context = new OwnContext(shared);
		MetalCommandRunner runner = context.getCommandRunner();
		AtomicBoolean completed = new AtomicBoolean();

		runner.submit(null, buffer -> { }, null, () -> completed.set(true));
		assertFalse("The dispatch is still open in its command buffer", completed.get());

		context.destroy();

		assertTrue("Destroying the context must complete the open dispatch", completed.get());
		assertTrue("Destroying the context must destroy its runner",
				runner.isClosed());

		try {
			runner.submit(null, buffer -> { }, null, null);
			Assert.fail("The runner of a destroyed context must refuse work");
		} catch (IllegalStateException expected) {
			assertTrue(expected.getMessage().contains("destroyed"));
		}
	}

	/**
	 * Destroying the context twice is a no-op the second time: it neither throws nor releases its
	 * instruction sets, copy kernels or command queues again, and the context stays destroyed with
	 * its runner closed.
	 */
	@Test(timeout = 60000)
	public void destroyTwiceIsNoOp() {
		MetalComputeContext shared = SemaphoreChainBatchingTest.metalContext();
		if (shared == null) {
			log("skipping, no MetalComputeContext available");
			return;
		}

		OwnContext context = new OwnContext(shared);
		MetalCommandRunner runner = context.getCommandRunner();

		context.destroy();
		assertTrue(context.isDestroyed());
		assertTrue("The first destroy must destroy the runner", runner.isClosed());

		context.destroy();
		assertTrue(context.isDestroyed());
		Assert.assertSame(runner, context.getCommandRunner());
	}

	/**
	 * Destroying an instruction set that its context no longer caches neither throws nor touches
	 * the cache. A map reports its release to the context only after leaving its own monitor, so a
	 * concurrent recompilation can replace the map's entry before that report arrives; the
	 * context must then treat the absent map as already removed. A map built directly, never
	 * delivered through the context, is absent in the same way.
	 */
	@Test(timeout = 60000)
	public void destroyUncachedInstructionSetIsNoOp() {
		MetalComputeContext shared = SemaphoreChainBatchingTest.metalContext();
		if (shared == null) {
			log("skipping, no MetalComputeContext available");
			return;
		}

		OwnContext context = new OwnContext(shared);

		try {
			MetalOperatorMap map = new MetalOperatorMap(context,
					new OperationMetadata("uncached", "uncached instruction set"), "uncached",
					"#include <metal_stdlib>\nusing namespace metal;\n" +
							"kernel void uncached(device float *a [[buffer(0)]]) { }\n", 1);
			assertFalse(map.isDestroyed());

			map.destroy();
			assertTrue("The map must be released", map.isDestroyed());

			map.destroy();
			assertTrue(map.isDestroyed());
		} finally {
			context.destroy();
		}
	}

	/**
	 * Every destroyed context takes its runner's thread with it. The thread that encodes a
	 * dispatch is the runner's confined thread; after each of several create/destroy cycles that
	 * thread must have terminated, so creating and destroying contexts does not leak a thread
	 * per context.
	 */
	@Test(timeout = 120000)
	public void destroyTerminatesRunnerThread() throws InterruptedException {
		MetalComputeContext shared = SemaphoreChainBatchingTest.metalContext();
		if (shared == null) {
			log("skipping, no MetalComputeContext available");
			return;
		}

		for (int cycle = 0; cycle < 4; cycle++) {
			OwnContext context = new OwnContext(shared);
			AtomicReference<Thread> runnerThread = new AtomicReference<>();
			Thread thread;

			try {
				context.getCommandRunner().submit(null,
						buffer -> runnerThread.set(Thread.currentThread()), null, null).waitFor();
				thread = runnerThread.get();
				assertNotNull("The dispatch must be encoded on the runner's thread", thread);
				assertTrue(thread.isAlive());
			} finally {
				context.destroy();
			}

			thread.join(10000);
			assertFalse("Destroying context " + cycle + " must terminate its runner's thread",
					thread.isAlive());
		}
	}

	/**
	 * A dispatch bridged to foreign work that is still unsettled when the context is destroyed
	 * is drained rather than abandoned, also when that foreign work runs on the context's own
	 * executor: shutting the executor down at the start of destroy lets the already-submitted
	 * task finish, it signals the bridge, and the runner's drain then completes the bridged
	 * dispatch before the queue is released.
	 */
	@Test(timeout = 120000)
	public void destroyDrainsDispatchBridgedOnContextExecutor() {
		MetalComputeContext shared = SemaphoreChainBatchingTest.metalContext();
		if (shared == null) {
			log("skipping, no MetalComputeContext available");
			return;
		}

		OwnContext context = new OwnContext(shared);
		DefaultLatchSemaphore foreign = new DefaultLatchSemaphore((Semaphore) null, 1);
		AtomicBoolean signaledAfterDestroyBegan = new AtomicBoolean();

		boolean bridges = MetalCommandRunner.enableHostSignaledBridges;
		MetalCommandRunner.enableHostSignaledBridges = true;

		try {
			MetalCommandRunner runner = context.getCommandRunner();
			AtomicBoolean completed = new AtomicBoolean();

			runner.submit(null, buffer -> { }, null, null).waitFor();
			runner.submit(null, buffer -> { }, foreign, () -> completed.set(true));

			context.runLater(() -> {
				try {
					while (!context.isDestroyed()) {
						Thread.sleep(1);
					}

					Thread.sleep(100);
					signaledAfterDestroyBegan.set(true);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				} finally {
					foreign.countDown();
				}
			});

			assertFalse("The bridged dispatch waits for its foreign work", completed.get());

			context.destroy();

			assertTrue("The foreign work must settle only after destroy began",
					signaledAfterDestroyBegan.get());
			assertTrue("Destroying the context must complete the bridged dispatch", completed.get());
			assertTrue("Destroying the context must destroy its runner", runner.isClosed());
		} finally {
			foreign.countDown();
			if (!context.isDestroyed()) {
				context.destroy();
			}

			MetalCommandRunner.enableHostSignaledBridges = bridges;
		}
	}
}
