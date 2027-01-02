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

package org.almostrealism.optimize.test;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.optimize.AdamOptimizer;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.ref.Reference;
import java.util.Map;
import java.util.Set;

/**
 * Tests for {@link AdamOptimizer}: two update steps with a changing gradient match the
 * closed-form Adam update with bias correction.
 */
public class AdamOptimizerTest extends TestSuiteBase implements AllocationTestFeatures {
	/**
	 * The state kept for weights, copied into an optimizer applied to a copy of them, makes its next
	 * step the step the first optimizer takes, while an optimizer without it steps elsewhere. Two
	 * sets of weights of one shape keep separate states, and weights never updated have none.
	 */
	@Test(timeout = 60000)
	public void copiedStateContinuesTheUpdates() {
		PackedCollection gradient = PackedCollection.of(0.2, -0.4, 1.0);
		PackedCollection weights = PackedCollection.of(0.5, -1.0, 2.0);
		PackedCollection other = PackedCollection.of(0.5, -1.0, 2.0);
		AdamOptimizer adam = new AdamOptimizer(0.01, 0.9, 0.999);
		Runnable step = adam.apply("weights", cp(weights).reshape(shape(3)), cp(gradient)).get();
		Runnable otherStep = adam.apply("other", cp(other), cp(gradient)).get();
		step.run();
		step.run();
		otherStep.run();
		Assert.assertEquals(2.0, adam.getState(weights).get(AdamOptimizer.STEPS).toDouble(0), 0.0);
		Assert.assertEquals(1.0, adam.getState(other).get(AdamOptimizer.STEPS).toDouble(0), 0.0);

		PackedCollection resumed = new PackedCollection(shape(3));
		PackedCollection restarted = new PackedCollection(shape(3));
		resumed.setFrom(0, weights);
		restarted.setFrom(0, weights);
		AdamOptimizer next = new AdamOptimizer(0.01, 0.9, 0.999);
		Runnable resumedStep = next.apply("resumed", cp(resumed), cp(gradient)).get();
		Runnable restartedStep = next.apply("restarted", cp(restarted), cp(gradient)).get();
		Map<String, PackedCollection> state = next.getState(resumed);
		adam.getState(weights).forEach((name, values) -> state.get(name).setFrom(0, values));

		gradient.setFrom(0, PackedCollection.of(-0.1, 0.3, 0.5));
		step.run();
		resumedStep.run();
		restartedStep.run();
		Assert.assertArrayEquals(weights.toArray(), resumed.toArray(), 0.0);
		Assert.assertNotEquals(weights.toDouble(0), restarted.toDouble(0), 1e-6);
		Assert.assertThrows(IllegalArgumentException.class, () -> adam.getState(resumed));

		adam.destroy();
		next.destroy();
	}

	/** Two steps of Adam match a reference computed at the test boundary. */
	@Test(timeout = 60000)
	public void twoStepsMatchReference() {
		double lr = 0.01;
		double beta1 = 0.9;
		double beta2 = 0.999;
		double eps = 1e-7;
		PackedCollection weights = PackedCollection.of(0.5, -1.0, 2.0);
		PackedCollection[] gradients = {
				PackedCollection.of(0.2, -0.4, 1.0),
				PackedCollection.of(-0.1, 0.3, 0.5)
		};

		PackedCollection gradient = new PackedCollection(shape(3));
		Runnable step = new AdamOptimizer(lr, beta1, beta2)
				.apply("test", cp(weights), cp(gradient)).get();

		double[] w = weights.toArray();
		double[] m = new double[3];
		double[] v = new double[3];
		for (int t = 1; t <= gradients.length; t++) {
			gradient.setFrom(0, gradients[t - 1]);
			step.run();

			double[] g = gradients[t - 1].toArray();
			for (int i = 0; i < 3; i++) {
				m[i] = beta1 * m[i] + (1 - beta1) * g[i];
				v[i] = beta2 * v[i] + (1 - beta2) * g[i] * g[i];
				double mt = m[i] / (1 - Math.pow(beta1, t));
				double vt = v[i] / (1 - Math.pow(beta2, t));
				w[i] -= lr * mt / (Math.sqrt(vt) + eps);
				Assert.assertEquals("step " + t + " weight " + i, w[i], weights.toDouble(i), 1e-5);
			}
		}
	}

	/**
	 * The step count, gradient copy and moments an {@link AdamOptimizer} allocates for each
	 * set of weights it updates are owned by the optimizer: they hold memory while the update
	 * is in use, and destroying the optimizer releases them while leaving the caller's weights
	 * and gradient alive.
	 */
	@Test(timeout = 60000)
	public void destroyReleasesUpdateState() {
		int size = 1 << 18;
		long stateBytes = 3L * size * Hardware.getLocalHardware().getPrecision().bytes();
		PackedCollection weights = new PackedCollection(shape(size));
		PackedCollection gradient = new PackedCollection(shape(size));
		weights.fill(0.5);
		gradient.fill(0.1);

		AdamOptimizer adam = new AdamOptimizer(0.01, 0.9, 0.999);
		Runnable step = null;

		try {
			long before = allocatedMemory();

			step = adam.apply("weights", cp(weights), cp(gradient)).get();
			step.run();
			long inUse = allocatedMemory();
			log("before=" + before + " inUse=" + inUse);
			Assert.assertTrue("the update state was not allocated", inUse >= before + stateBytes);

			Destroyable.destroy(step);
			step = null;
			Destroyable.destroy(adam);

			long destroyed = settledAllocatedMemory(before + stateBytes / 6, 5000);
			log("destroyed=" + destroyed);
			Assert.assertTrue("destroying the optimizer left " + (destroyed - before) + " bytes: " +
					describeAllocatedMemory(5), destroyed <= before + stateBytes / 6);
			Assert.assertNotNull(weights.getMem());
			Assert.assertNotNull(gradient.getMem());
			Assert.assertTrue(weights.toDouble(size - 1) < 0.5);
			Reference.reachabilityFence(adam);
		} finally {
			Destroyable.destroy(step);
			weights.destroy();
			gradient.destroy();
		}
	}

	/**
	 * An optimizer that has been destroyed can no longer own the state of an update, so applying
	 * it is refused, and the state allocated for the refused update is released immediately.
	 */
	@Test(timeout = 60000)
	public void applyAfterDestroyIsRefused() {
		AdamOptimizer adam = new AdamOptimizer(0.01, 0.9, 0.999);
		adam.destroy();

		try (PackedCollection weights = new PackedCollection(shape(8));
			 PackedCollection gradient = new PackedCollection(shape(8))) {
			Set<NativeRef<?>> baseline = allocatedBlocks();

			try {
				adam.apply("weights", cp(weights), cp(gradient));
				Assert.fail("A destroyed optimizer must refuse to update weights");
			} catch (IllegalStateException expected) {
				Assert.assertEquals("the refused update left its state allocated", 0, allocatedSince(baseline));
			}
		}
	}
}
