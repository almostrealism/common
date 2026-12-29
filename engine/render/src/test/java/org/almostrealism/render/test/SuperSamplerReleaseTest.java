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

package org.almostrealism.render.test;

import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.render.SuperSampler;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests that {@link SuperSampler} averages its samples and forwards a release to the
 * evaluables it created from them, which nothing else refers to.
 */
public class SuperSamplerReleaseTest extends TestSuiteBase {

	/**
	 * Creates a sample of a single brightness.
	 *
	 * @param releases   counts the releases that reach the sample
	 * @param brightness the value of every channel
	 * @return the sample
	 */
	private Producer<PackedCollection> sample(AtomicInteger releases, double brightness) {
		return () -> new ReleaseCountingEvaluable<>(args -> new RGB(brightness, brightness, brightness), releases);
	}

	/** Evaluating at a pixel averages the samples and releases each of them once. */
	@Test(timeout = 60000)
	public void samplesAreReleased() {
		AtomicInteger releases = new AtomicInteger();
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ sample(releases, 0.2), sample(releases, 0.4) },
				{ sample(releases, 0.6), sample(releases, 0.8) }
		};

		PackedCollection result = new SuperSampler(samples).evaluate(new Pair(0.0, 0.0));

		for (int i = 0; i < 3; i++) {
			assertEquals(0.5, result.toDouble(i), 1e-5);
		}

		Assert.assertEquals(4, releases.get());
	}

	/**
	 * A sample that produces no color contributes black to the average, and one evaluable of
	 * the sampler averages correctly at several pixels in turn.
	 */
	@Test(timeout = 60000)
	public void missingSampleContributesBlack() {
		AtomicInteger releases = new AtomicInteger();
		Producer<PackedCollection> missing = () -> new ReleaseCountingEvaluable<PackedCollection>(args -> null, releases);
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ sample(releases, 0.4), missing },
				{ sample(releases, 0.8), missing }
		};

		Evaluable<PackedCollection> sampler = new SuperSampler(samples).get();

		for (int pixel = 0; pixel < 3; pixel++) {
			PackedCollection result = sampler.evaluate(new Pair(pixel, pixel));

			for (int i = 0; i < 3; i++) {
				assertEquals(0.3, result.toDouble(i), 1e-5);
			}
		}
	}

	/**
	 * Creates a sample of a single brightness that can also be evaluated into a bank of colors,
	 * filling every color of the bank with that brightness.
	 *
	 * @param brightness the value of every channel
	 * @return the sample
	 */
	private Producer<PackedCollection> batchSample(double brightness) {
		return () -> new Evaluable<PackedCollection>() {
			@Override
			public PackedCollection evaluate(Object... args) {
				return new RGB(brightness, brightness, brightness);
			}

			@Override
			public Evaluable<PackedCollection> into(Object destination) {
				return args -> ((PackedCollection) destination).fill(brightness);
			}
		};
	}

	/**
	 * Evaluating into a bank of colors adds the average of the samples to every color of the
	 * bank, for every pixel of the batch.
	 */
	@Test(timeout = 60000)
	public void batchAddsAverageToEveryPixel() {
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ batchSample(0.2), batchSample(0.4) },
				{ batchSample(0.6), batchSample(0.8) }
		};

		int pixels = 4;
		PackedCollection positions = Pair.bank(pixels);
		PackedCollection colors = RGB.bank(pixels).fill(1.0);

		new SuperSampler(samples).get().into(colors).evaluate(positions);

		for (int i = 0; i < pixels * 3; i++) {
			assertEquals(1.5, colors.toDouble(i), 1e-5);
		}
	}
}
