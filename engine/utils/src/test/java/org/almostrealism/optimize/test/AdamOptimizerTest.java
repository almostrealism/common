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
import java.util.List;
import java.util.Set;
import java.util.function.LongPredicate;

/**
 * Tests for {@link AdamOptimizer}: two update steps with a changing gradient match the
 * closed-form Adam update with bias correction.
 */
public class AdamOptimizerTest extends TestSuiteBase implements AllocationTestFeatures {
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
	 *
	 * <p>The update's memory is measured by block identity against a baseline of the blocks held
	 * before it, not as a difference of provider totals: a block that earlier work releases while
	 * the update runs (a release the memory guard held back until a kernel finished, or a block
	 * the collector reclaims) would otherwise be subtracted from what the update allocated.</p>
	 */
	@Test(timeout = 60000)
	public void destroyReleasesUpdateState() {
		int size = 1 << 18;
		long stateBytes = 3L * size * Hardware.getLocalHardware().getPrecision().bytes();
		PackedCollection weights = new PackedCollection(shape(size));
		PackedCollection gradient = new PackedCollection(shape(size));
		weights.fill(0.5);
		gradient.fill(0.1);
		long blockBytes = allocatedMemoryOf(List.of(weights));
		LongPredicate stateBlock = bytes -> bytes == blockBytes;

		AdamOptimizer adam = new AdamOptimizer(0.01, 0.9, 0.999);
		Runnable step = null;

		try {
			Set<NativeRef<?>> baseline = allocatedBlocks();

			step = adam.apply("weights", cp(weights), cp(gradient)).get();
			step.run();
			long inUse = allocatedSince(baseline);
			int stateBlocks = blocksSince(baseline, stateBlock).size();
			log("inUse=" + inUse + " stateBlocks=" + stateBlocks);
			Assert.assertTrue("the update state was not allocated", inUse >= stateBytes);
			Assert.assertEquals("the gradient copy and moments were not each allocated", 3, stateBlocks);

			Destroyable.destroy(step);
			step = null;
			Destroyable.destroy(adam);

			long destroyed = settledAllocatedSince(baseline, stateBytes / 6, 5000);
			log("destroyed=" + destroyed);
			Assert.assertTrue("destroying the optimizer left " + destroyed + " bytes: " +
					describeAllocatedMemory(5), destroyed <= stateBytes / 6);
			Assert.assertEquals("destroying the optimizer left its gradient copy or moments allocated",
					0, settledBlocksSince(baseline, stateBlock, 0, 5000));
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
	// TODO(review): still intermittent on Linux until AdamOptimizer.apply stops running kernels on state before refusing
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
