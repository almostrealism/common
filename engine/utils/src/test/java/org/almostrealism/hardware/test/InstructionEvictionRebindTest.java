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

import io.almostrealism.code.Computation;
import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationEvaluable;
import org.almostrealism.hardware.AcceleratedOperation;
import org.almostrealism.hardware.DefaultComputer;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.KernelBindingListener;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.instructions.ComputableInstructionSetManager;
import org.almostrealism.hardware.instructions.ExecutionKey;
import org.almostrealism.hardware.instructions.InstructionSetManager;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies that an {@link Evaluable} held across the eviction of its shared
 * instruction manager continues to produce correct results.
 *
 * <p>Holding a compiled {@link Evaluable} long-term is a recommended usage
 * pattern, but the compiled instructions it depends on live in a bounded
 * cache and can be evicted and destroyed at any time by unrelated activity.
 * The holder's argument bindings are derived from the destroyed manager's
 * compiled scope, so after eviction the holder must rebind against whatever
 * manager serves it next — executing with the old bindings silently reads
 * and writes the wrong memory. These tests exercise that lifecycle
 * deterministically using {@code DefaultComputer.evictInstructions}, which
 * removes and destroys a manager exactly as capacity pressure would.</p>
 */
public class InstructionEvictionRebindTest extends TestSuiteBase {

	/**
	 * Unwraps the compiled evaluable underlying the given wrapper.
	 *
	 * @param ev the evaluable produced for a compiled computation
	 * @return the underlying compiled evaluable
	 */
	private AcceleratedComputationEvaluable<?> kernel(Evaluable<?> ev) {
		Evaluable<?> inner = ev;

		while (inner instanceof HardwareEvaluable) {
			inner = ((HardwareEvaluable<?>) inner).getKernel().getValue();
		}

		return (AcceleratedComputationEvaluable<?>) inner;
	}

	/**
	 * A held {@link Evaluable} must keep producing correct results after its
	 * instruction manager is evicted and destroyed, including reflecting input
	 * data that changed after the eviction.
	 */
	@Test(timeout = 120000)
	public void heldEvaluableSurvivesEviction() {
		PackedCollection a = new PackedCollection(4);
		integers(1, 5).into(a.traverseEach()).evaluate();
		PackedCollection b = new PackedCollection(4);
		integers(1, 5).multiply(10.0).into(b.traverseEach()).evaluate();

		Evaluable<PackedCollection> held = cp(a).add(cp(b)).get();

		PackedCollection first = held.evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), first.toDouble(i));
		}

		String signature = kernel(held).signature();
		assertNotNull("A provider-based computation should have a signature", signature);

		Hardware.getLocalHardware().getComputer().evictInstructions(signature);

		integers(1, 5).multiply(100.0).into(b.traverseEach()).evaluate();
		PackedCollection second = held.evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), second.toDouble(i));
		}
	}

	/**
	 * Two holders of structurally identical computations across an eviction:
	 * after the shared manager is destroyed, the second holder's evaluation
	 * produces a replacement manager, and the first holder must rebind against
	 * it (or fail loudly) rather than execute the replacement kernel through
	 * bindings created against the destroyed manager.
	 */
	@Test(timeout = 120000)
	public void rebindsAfterReplacementManager() {
		PackedCollection a = new PackedCollection(4);
		integers(1, 5).into(a.traverseEach()).evaluate();
		PackedCollection b = new PackedCollection(4);
		integers(1, 5).multiply(10.0).into(b.traverseEach()).evaluate();
		PackedCollection c = new PackedCollection(4);
		integers(5, 9).into(c.traverseEach()).evaluate();
		PackedCollection d = new PackedCollection(4);
		integers(5, 9).multiply(10.0).into(d.traverseEach()).evaluate();

		Evaluable<PackedCollection> held = cp(a).add(cp(b)).get();
		Evaluable<PackedCollection> peer = cp(c).add(cp(d)).get();

		PackedCollection first = held.evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), first.toDouble(i));
		}

		String signature = kernel(held).signature();
		assertNotNull("A provider-based computation should have a signature", signature);

		Hardware.getLocalHardware().getComputer().evictInstructions(signature);

		// The peer's evaluation compiles the replacement manager for this signature
		PackedCollection peerResult = peer.evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(c.toDouble(i) + d.toDouble(i), peerResult.toDouble(i));
		}

		integers(1, 5).multiply(-1.0).add(10.0).into(a.traverseEach()).evaluate();
		PackedCollection second = held.evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), second.toDouble(i));
		}
	}

	/**
	 * A manager evicted while a dispatch retains it (so its destroy is deferred) must not be
	 * restored to the instruction cache by a concurrent access before the deferred destroy runs.
	 *
	 * <p>This reproduces the regression behind {@link #rebindsAfterReplacementManager()}
	 * deterministically. The eviction removes the manager from the cache but defers destroying it
	 * because a dispatch is retained. Accessing the manager during that window invokes its access
	 * listener, which previously re-registered the manager in the cache. When the deferred destroy
	 * then released the compiled instructions and reset every operation bound to the manager, the
	 * re-registered manager was left resident with no compiled instructions and a scope supplier
	 * bound to a reset operation. The next operation of the same signature picked up that spent
	 * manager, recompiled through the reset operation, and failed with a {@link HardwareException}.
	 * After the fix the access listener does not restore a manager whose destruction has begun, so
	 * a fresh operation compiles cleanly against a new manager.</p>
	 */
	@Test(timeout = 120000)
	public void deferredDestroyDoesNotRestoreEvictedManager() {
		PackedCollection a = new PackedCollection(4);
		integers(1, 5).into(a.traverseEach()).evaluate();
		PackedCollection b = new PackedCollection(4);
		integers(1, 5).multiply(10.0).into(b.traverseEach()).evaluate();

		Evaluable<PackedCollection> held = cp(a).add(cp(b)).get();
		held.evaluate();

		AcceleratedComputationEvaluable<?> op = kernel(held);
		String signature = op.signature();
		assertNotNull("A provider-based computation should have a signature", signature);

		ComputableInstructionSetManager<ExecutionKey> manager = op.getInstructionSetManager();

		// Retain the manager so the eviction's destroy is deferred, exactly as an in-flight
		// dispatch would.
		manager.retainForDispatch();
		try {
			Hardware.getLocalHardware().getComputer().evictInstructions(signature);

			// Access the dying manager while its destroy is deferred. Its access listener must
			// not restore it to the cache now that its destruction has begun.
			manager.getOperator(op.getExecutionKey());
		} finally {
			manager.releaseAfterDispatch();
		}

		// A fresh operation of the same signature must compile against a new manager rather than
		// pick up the destroyed one, and must produce correct results.
		integers(1, 5).multiply(-1.0).add(10.0).into(a.traverseEach()).evaluate();
		PackedCollection result = cp(a).add(cp(b)).get().evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), result.toDouble(i));
		}
	}

	/**
	 * Evicting an operation's instructions while another thread is dispatching the same operation
	 * must not clear that operation's argument bindings out from under the running dispatch.
	 *
	 * <p>The eviction destroy listener and {@code AcceleratedOperation.apply} run on different
	 * threads, and before the fix the listener cleared the bindings immediately, even while a
	 * dispatch was reading them — the dispatch then executed against partially cleared state and
	 * wrote nothing, or the wrong memory. This test pauses a dispatch inside {@code apply} using the
	 * {@link AcceleratedOperation#bindingListener} dispatch hook, evicts the instructions from the
	 * main thread while the dispatch is paused, and asserts the bindings are still intact; the reset
	 * must be deferred until the dispatch completes. It is made deterministic with latches rather
	 * than timing, and fails reliably before the fix (the bindings are cleared during the pause).</p>
	 *
	 * @throws InterruptedException if the test thread is interrupted while coordinating
	 */
	@Test(timeout = 120000)
	public void evictionDeferredDuringConcurrentApply() throws InterruptedException {
		PackedCollection a = new PackedCollection(4);
		integers(1, 5).into(a.traverseEach()).evaluate();
		PackedCollection b = new PackedCollection(4);
		integers(1, 5).multiply(10.0).into(b.traverseEach()).evaluate();

		Evaluable<PackedCollection> held = cp(a).add(cp(b)).get();

		PackedCollection first = held.evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), first.toDouble(i));
		}

		AcceleratedComputationEvaluable<?> op = kernel(held);
		String signature = op.signature();
		assertNotNull("A provider-based computation should have a signature", signature);
		assertNotNull("The operation should be bound after its first evaluation", op.getArguments());

		CountDownLatch dispatchPaused = new CountDownLatch(1);
		CountDownLatch evictionComplete = new CountDownLatch(1);
		AtomicBoolean armed = new AtomicBoolean(false);
		AtomicReference<Throwable> dispatchFailure = new AtomicReference<>();

		KernelBindingListener previousListener = AcceleratedOperation.bindingListener;
		AcceleratedOperation.bindingListener = new KernelBindingListener() {
			@Override
			public void dispatched(OperationMetadata metadata, boolean aggregating) {
				if (armed.compareAndSet(true, false)) {
					dispatchPaused.countDown();
					try {
						evictionComplete.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
			}
		};

		boolean clearedDuringApply;

		try {
			armed.set(true);

			Thread dispatcher = new Thread(() -> {
				try {
					held.evaluate();
				} catch (Throwable t) {
					dispatchFailure.set(t);
				}
			}, "eviction-concurrent-dispatch");
			dispatcher.start();

			assertTrue("The dispatch did not reach apply within the timeout",
					dispatchPaused.await(60, TimeUnit.SECONDS));

			// Evict while the paused dispatch is in flight; the reset must be deferred.
			Hardware.getLocalHardware().getComputer().evictInstructions(signature);

			clearedDuringApply = op.getArguments() == null;

			evictionComplete.countDown();
			dispatcher.join(60000);
			assertFalse("The dispatch thread is still running", dispatcher.isAlive());
		} finally {
			AcceleratedOperation.bindingListener = previousListener;
			evictionComplete.countDown();
		}

		if (dispatchFailure.get() != null) {
			throw new AssertionError("The concurrent dispatch failed", dispatchFailure.get());
		}
		assertFalse("Eviction cleared the operation's bindings while a dispatch was in flight",
				clearedDuringApply);

		// The deferred reset ran once the dispatch completed; the held evaluable rebinds and
		// still reflects input changed after the eviction.
		integers(1, 5).multiply(100.0).into(b.traverseEach()).evaluate();
		PackedCollection second = held.evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), second.toDouble(i));
		}
	}

	/**
	 * An evaluation must read its result from the location of the instructions its dispatch is
	 * bound to, even when a deferred eviction completes between the evaluation's load check and
	 * its dispatch.
	 *
	 * <p>A destroy deferred by an in-flight dispatch runs when that dispatch's completion settles,
	 * on a callback thread, so it can land at any point of a concurrent evaluation. This test
	 * stands in for the in-flight dispatch by retaining the manager itself, evicts the
	 * instructions (deferring the destroy), and releases the retain right after the next
	 * evaluation's load check &mdash; the ordering that left the evaluation reading its output
	 * location from a replacement manager that had not been compiled yet.</p>
	 */
	@Test(timeout = 120000)
	public void evictionCompletingAfterLoadCheckKeepsOutputLocation() {
		PackedCollection a = new PackedCollection(4);
		integers(1, 5).into(a.traverseEach()).evaluate();
		PackedCollection b = new PackedCollection(4);
		integers(1, 5).multiply(10.0).into(b.traverseEach()).evaluate();

		DefaultComputer computer = Hardware.getLocalHardware().getComputer();
		Computation<PackedCollection> sum = (Computation<PackedCollection>) cp(a).add(cp(b));
		AtomicReference<Runnable> afterLoadCheck = new AtomicReference<>();

		AcceleratedComputationEvaluable<PackedCollection> held =
				new AcceleratedComputationEvaluable<>(computer.getContext(sum), sum) {
					@Override
					protected void confirmLoad() {
						super.confirmLoad();

						Runnable action = afterLoadCheck.getAndSet(null);
						if (action != null) action.run();
					}
				};

		PackedCollection first = held.evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), first.toDouble(i));
		}

		String signature = held.signature();
		assertNotNull("A provider-based computation should have a signature", signature);

		InstructionSetManager<?> manager = held.getInstructionSetManager();
		manager.retainForDispatch();
		computer.evictInstructions(signature);
		assertNotNull("The destroy should be deferred while the manager is retained", held.getArguments());

		afterLoadCheck.set(manager::releaseAfterDispatch);

		integers(1, 5).multiply(100.0).into(b.traverseEach()).evaluate();
		PackedCollection second = held.evaluate();
		assertTrue("The deferred destroy should have run during the evaluation", afterLoadCheck.get() == null);
		for (int i = 0; i < 4; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), second.toDouble(i));
		}
	}

	/**
	 * A dispatch that fails after work was submitted for it must keep its instructions retained
	 * until that work has settled, so an eviction in the meantime does not destroy them.
	 *
	 * <p>A dependency that has not completed stands in for the submitted work, and the dispatch
	 * hook fails before the kernel is issued. Releasing the instructions along with the failure let
	 * the eviction clear the bindings at once.</p>
	 *
	 * @throws InterruptedException if the test thread is interrupted while coordinating
	 */
	@Test(timeout = 120000)
	public void failedDispatchRetainsInstructionsUntilSubmittedWorkSettles() throws InterruptedException {
		PackedCollection a = new PackedCollection(4).fill(1.0);
		PackedCollection b = new PackedCollection(4).fill(10.0);

		Evaluable<PackedCollection> held = cp(a).add(cp(b)).get();
		assertEquals(11.0, held.evaluate().toDouble(0));

		AcceleratedComputationEvaluable<PackedCollection> op =
				(AcceleratedComputationEvaluable<PackedCollection>) kernel(held);
		DefaultLatchSemaphore pending = new DefaultLatchSemaphore(op.getMetadata(), 1);
		AtomicReference<Throwable> failure = new AtomicReference<>();

		KernelBindingListener previousListener = AcceleratedOperation.bindingListener;

		try {
			Thread dispatcher = new Thread(() -> op.request(new Object[0], pending, result -> { }),
					"failing-dispatch");
			dispatcher.setUncaughtExceptionHandler((thread, t) -> failure.set(t));

			AcceleratedOperation.bindingListener = new KernelBindingListener() {
				@Override
				public void dispatched(OperationMetadata metadata, boolean aggregating) {
					if (Thread.currentThread() == dispatcher) {
						throw new HardwareException("Dispatch refused by the test");
					}
				}
			};

			dispatcher.start();
			dispatcher.join(30000);
			assertFalse("The failing dispatch is still running", dispatcher.isAlive());
			assertNotNull("The dispatch should have failed", failure.get());

			Hardware.getLocalHardware().getComputer().evictInstructions(op.signature());
			assertNotNull("The bindings were cleared while submitted work was pending", op.getArguments());
		} finally {
			AcceleratedOperation.bindingListener = previousListener;
			pending.countDown();
		}

		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
		while (op.getArguments() != null && System.nanoTime() < deadline) {
			Thread.sleep(10);
		}

		assertTrue("The instructions were never released", op.getArguments() == null);
		assertEquals(11.0, held.evaluate().toDouble(0));
	}
}
