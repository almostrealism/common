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

package org.almostrealism.hardware.test;

import io.almostrealism.concurrent.Delivery;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.streams.LatchSemaphore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.DestinationEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies {@link Delivery#request(Evaluable, Object, io.almostrealism.streams.Semaphore, Object...)}
 * for an evaluation that is performed on the host, which delivers its result only once the
 * dependency it is ordered after has completed.
 *
 * <p>Such a request is started from {@link io.almostrealism.streams.Semaphore#onComplete(Runnable)}
 * on its dependency, which does not run after the dependency fails, so the request must report the
 * dependency's failure rather than wait forever for a delivery that never comes.</p>
 */
public class DeliveryRequestTest extends TestSuiteBase {
	/** Number of elements in the destination. */
	private static final int SIZE = 8;

	/**
	 * A dependency that has failed must have its failure rethrown by the request. Before the
	 * request observed its dependency's failure, this waited forever and the test timed out.
	 */
	@Test(timeout = 30000)
	public void failedDependencyIsRethrown() {
		PackedCollection value = new PackedCollection(1);
		PackedCollection dst = new PackedCollection(shape(SIZE, 1).traverse(1));

		LatchSemaphore dependsOn = new LatchSemaphore(1);
		RuntimeException failure = new IllegalStateException("dependency failed");
		dependsOn.fail(failure);
		dependsOn.countDown();

		try {
			Delivery.request(hostEvaluable(value), dst, dependsOn);
			Assert.fail("The failure of the dependency must be rethrown");
		} catch (IllegalStateException e) {
			Assert.assertSame(failure, e);
		}
	}

	/**
	 * A dependency that completes later must have the evaluation run once it has, and the result
	 * delivered: the value the evaluation reads is only written just before the dependency
	 * completes, so a destination holding zero means the evaluation ran early.
	 */
	@Test(timeout = 30000)
	public void completedDependencyDelivers() {
		PackedCollection value = new PackedCollection(1);
		PackedCollection dst = new PackedCollection(shape(SIZE, 1).traverse(1));

		LatchSemaphore dependsOn = new LatchSemaphore(1);
		Thread completer = new Thread(() -> {
			try {
				Thread.sleep(100);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}

			value.setMem(0, 4.0);
			dependsOn.countDown();
		}, "dependency");
		completer.setDaemon(true);
		completer.start();

		Delivery<PackedCollection> delivery = Delivery.request(hostEvaluable(value), dst, dependsOn);
		Assert.assertNull("A host evaluation delivers no outstanding completion", delivery.getCompletion());
		Assert.assertNotNull(delivery.awaitCompletedValue());
		for (int i = 0; i < SIZE; i++) {
			assertEquals(4.0, dst.toDouble(i));
		}
	}

	/**
	 * Without a dependency the evaluation runs on the requesting thread and the result is
	 * delivered by the time the request returns.
	 */
	@Test(timeout = 30000)
	public void noDependencyDeliversImmediately() {
		PackedCollection value = new PackedCollection(1);
		value.setMem(0, 2.5);
		PackedCollection dst = new PackedCollection(shape(SIZE, 1).traverse(1));

		Delivery<PackedCollection> delivery = Delivery.request(hostEvaluable(value), dst, null);
		Assert.assertNull(delivery.getCompletion());
		Assert.assertNotNull(delivery.awaitValue());
		for (int i = 0; i < SIZE; i++) {
			assertEquals(2.5, dst.toDouble(i));
		}
	}

	/**
	 * Returns an evaluable of {@code value} evaluated on the host, whose destination-bound form
	 * is a {@link DestinationEvaluable} with no device dispatch to chain a dependency into.
	 *
	 * @param value the collection the evaluation returns
	 * @return the host evaluable
	 */
	private static Evaluable<PackedCollection> hostEvaluable(PackedCollection value) {
		return new Evaluable<>() {
			@Override
			public PackedCollection evaluate(Object... args) {
				return value;
			}

			@Override
			public Evaluable<PackedCollection> into(Object destination) {
				return new DestinationEvaluable<>(args -> value, (PackedCollection) destination);
			}
		};
	}
}
