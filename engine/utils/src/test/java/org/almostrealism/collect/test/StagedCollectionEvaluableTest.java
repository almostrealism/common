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

package org.almostrealism.collect.test;

import io.almostrealism.concurrent.CompletionConsumer;
import io.almostrealism.concurrent.Delivery;
import io.almostrealism.streams.LatchSemaphore;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.StagedCollectionEvaluable;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies {@link StagedCollectionEvaluable}: an evaluable whose result is a buffer written by a
 * compiled sequence of stages, the last of which reads what an earlier one wrote. Requested into a
 * destination, it must run every stage, ordered after the request's dependency, and leave the
 * output of the last stage in the destination.
 */
public class StagedCollectionEvaluableTest extends TestSuiteBase {
	/** Number of elements in each buffer. */
	private static final int SIZE = 8;

	/** Source values the first stage reads. */
	private PackedCollection source;

	/** Intermediate buffer the first stage writes and the second reads. */
	private PackedCollection intermediate;

	/** Output buffer the second stage writes. */
	private PackedCollection output;

	/**
	 * Builds the two-stage evaluable {@code output = 2 * source + 1} from an {@link OperationList}
	 * whose second stage reads what the first writes.
	 *
	 * @return the staged evaluable
	 */
	private StagedCollectionEvaluable staged() {
		source = new PackedCollection(SIZE);
		intermediate = new PackedCollection(SIZE);
		output = new PackedCollection(SIZE);

		OperationList stages = new OperationList("staged");
		stages.add(a(traverseEach(cp(intermediate)), cp(source).multiply(2.0)));
		stages.add(a(traverseEach(cp(output)), cp(intermediate).add(1.0)));
		return new StagedCollectionEvaluable(stages.get(), output);
	}

	/** Writes {@code i + 1} into each element {@code i} of {@link #source}. */
	private void fillSource() {
		integers(0, SIZE).add(1.0).into(source.traverseEach()).evaluate();
	}

	/**
	 * A request into a destination, ordered after a dependency that completes only once the
	 * source has been written, must leave {@code 2 * source + 1} in the destination: a destination
	 * holding {@code 1} means the stages ran before the dependency, and one holding zero means the
	 * output was never copied into it.
	 */
	@Test(timeout = 60000)
	public void requestIntoDestinationRunsStagesAfterDependency() {
		StagedCollectionEvaluable evaluable = staged();
		PackedCollection destination = new PackedCollection(SIZE);

		try {
			LatchSemaphore dependsOn = new LatchSemaphore(1);
			Thread completer = new Thread(() -> {
				try {
					Thread.sleep(100);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}

				fillSource();
				dependsOn.countDown();
			}, "dependency");
			completer.setDaemon(true);
			completer.start();

			Delivery<PackedCollection> delivery = Delivery.request(evaluable, destination, dependsOn);
			Assert.assertSame(destination, delivery.awaitCompletedValue());
			for (int i = 0; i < SIZE; i++) {
				assertEquals(2.0 * (i + 1) + 1.0, destination.toDouble(i));
			}
		} finally {
			evaluable.destroy();
		}
	}

	/**
	 * A streaming request run with an inline executor must return, and deliver the destination with
	 * a pending completion, while its dependency is still incomplete: the stages are submitted
	 * through their own {@link io.almostrealism.concurrent.Submittable} form rather than run on the
	 * requesting thread, which would block the request until the dependency and every stage finished.
	 * Once the dependency completes, the delivered completion must cover the stages and the copy.
	 */
	@Test(timeout = 60000)
	public void requestReturnsBeforeDependencyCompletes() throws InterruptedException {
		StagedCollectionEvaluable evaluable = staged();
		PackedCollection destination = new PackedCollection(SIZE);
		LatchSemaphore dependsOn = new LatchSemaphore(1);
		List<Semaphore> completions = new ArrayList<>();

		try {
			Thread requester = new Thread(() ->
					evaluable.into(destination).async(Runnable::run).request(new Object[0], dependsOn,
							(CompletionConsumer<PackedCollection>) (value, completion) -> completions.add(completion)),
					"requester");
			requester.setDaemon(true);
			requester.start();
			requester.join(10000);

			Assert.assertFalse("The request waited for its dependency", requester.isAlive());
			Assert.assertEquals(1, completions.size());
			Assert.assertNotNull("The request finished its work before the dependency completed",
					completions.get(0));

			fillSource();
			dependsOn.countDown();
			completions.get(0).waitFor();
			assertCopied(destination);
		} finally {
			dependsOn.countDown();
			evaluable.destroy();
		}
	}

	/**
	 * A streaming request delivered to a plain consumer, which reads what it receives, must hand
	 * over a destination whose contents are already complete; direct evaluation must yield the
	 * same values in the output buffer.
	 */
	@Test(timeout = 60000)
	public void plainConsumerReceivesCompletedDestination() {
		StagedCollectionEvaluable evaluable = staged();
		PackedCollection destination = new PackedCollection(SIZE);

		try {
			fillSource();
			List<Double> received = new ArrayList<>();
			evaluable.into(destination).async(Runnable::run)
					.request(new Object[0], null, value -> received.add(value.toDouble(SIZE - 1)));
			Assert.assertEquals(1, received.size());
			assertEquals(2.0 * SIZE + 1.0, received.get(0).doubleValue());

			PackedCollection evaluated = evaluable.evaluate();
			Assert.assertSame(output, evaluated);
			for (int i = 0; i < SIZE; i++) {
				assertEquals(destination.toDouble(i), evaluated.toDouble(i));
			}
		} finally {
			evaluable.destroy();
		}
	}

	/**
	 * Reusing one destination, then switching to a second, then switching back must leave
	 * {@code 2 * source + 1} in whichever destination the latest submission targeted. Each change of
	 * destination destroys and recompiles the copy; the recompile awaits the prior submission so it
	 * never releases the old copy while that submission is still in flight, and the reuse of the same
	 * destination compiles the copy once and keeps it.
	 */
	@Test(timeout = 60000)
	public void retargetRecompilesCopyForEachDestination() {
		StagedCollectionEvaluable evaluable = staged();
		PackedCollection first = new PackedCollection(SIZE);
		PackedCollection second = new PackedCollection(SIZE);

		try {
			fillSource();

			awaitSubmit(evaluable, first);
			assertCopied(first);

			awaitSubmit(evaluable, first);
			assertCopied(first);

			awaitSubmit(evaluable, second);
			assertCopied(second);

			awaitSubmit(evaluable, first);
			assertCopied(first);
		} finally {
			evaluable.destroy();
		}
	}

	/**
	 * Submitting twice into the same destination, with the source mutated between the two
	 * submissions, must leave the second source's result in the destination. The stages write the
	 * shared output buffer and the copy reads it, so the second run of the stages must not overwrite
	 * the output before the first copy has read it; the destination holding the first source's
	 * result would mean the reused buffer was read stale, and a mix of the two would mean the second
	 * run raced the first copy.
	 */
	@Test(timeout = 60000)
	public void consecutiveSubmissionsReuseOutputInOrder() {
		StagedCollectionEvaluable evaluable = staged();
		PackedCollection destination = new PackedCollection(SIZE);

		try {
			fillSource();
			awaitSubmit(evaluable, destination);
			assertCopied(destination);

			integers(0, SIZE).add(2.0).into(source.traverseEach()).evaluate();
			awaitSubmit(evaluable, destination);
			for (int i = 0; i < SIZE; i++) {
				assertEquals(2.0 * (i + 2) + 1.0, destination.toDouble(i));
			}
		} finally {
			evaluable.destroy();
		}
	}

	/**
	 * A direct {@link StagedCollectionEvaluable#evaluate} must not run the stages, which overwrite
	 * the shared output buffer, until a prior copy of that buffer into a destination has finished
	 * reading it. Submitting the first source's result into a destination, then mutating the source
	 * and evaluating directly, must leave the first source's result in the destination (a value from
	 * the second source there would mean the direct evaluation overwrote the output before the copy
	 * read it) while the direct evaluation returns the second source's result in the output buffer.
	 */
	@Test(timeout = 60000)
	public void directEvaluationAwaitsPendingCopy() {
		StagedCollectionEvaluable evaluable = staged();
		PackedCollection destination = new PackedCollection(SIZE);

		try {
			fillSource();
			awaitSubmit(evaluable, destination);
			assertCopied(destination);

			integers(0, SIZE).add(2.0).into(source.traverseEach()).evaluate();
			PackedCollection evaluated = evaluable.evaluate();
			Assert.assertSame(output, evaluated);

			for (int i = 0; i < SIZE; i++) {
				assertEquals(2.0 * (i + 1) + 1.0, destination.toDouble(i));
				assertEquals(2.0 * (i + 2) + 1.0, evaluated.toDouble(i));
			}
		} finally {
			evaluable.destroy();
		}
	}

	/**
	 * A streaming request whose executor defers every task must still have submitted its work by the
	 * time {@code request} returns, so that a {@link StagedCollectionEvaluable#destroy()} issued right
	 * after it awaits that work rather than racing a submission the executor has not yet run. Once
	 * {@code destroy} returns, the destination must already hold {@code 2 * source + 1}, before any
	 * deferred task has run; running the deferred delivery afterwards must hand over that destination.
	 */
	@Test(timeout = 60000)
	public void destroyAfterDeferredRequestAwaitsSubmission() {
		StagedCollectionEvaluable evaluable = staged();
		PackedCollection destination = new PackedCollection(SIZE);
		List<Runnable> deferred = new ArrayList<>();
		List<PackedCollection> received = new ArrayList<>();

		try {
			fillSource();
			evaluable.into(destination).async(deferred::add)
					.request(new Object[0], null, received::add);
		} finally {
			evaluable.destroy();
		}

		assertCopied(destination);
		Assert.assertTrue(received.isEmpty());

		deferred.forEach(Runnable::run);
		Assert.assertEquals(1, received.size());
		Assert.assertSame(destination, received.get(0));
	}

	/** Submits a copy of the output into {@code target} and waits for it to finish. */
	private void awaitSubmit(StagedCollectionEvaluable evaluable, PackedCollection target) {
		Semaphore written = evaluable.submit(target, null);
		if (written != null) written.waitFor();
	}

	/** Asserts that {@code target} holds {@code 2 * source + 1} for every element. */
	private void assertCopied(PackedCollection target) {
		for (int i = 0; i < SIZE; i++) {
			assertEquals(2.0 * (i + 1) + 1.0, target.toDouble(i));
		}
	}
}
