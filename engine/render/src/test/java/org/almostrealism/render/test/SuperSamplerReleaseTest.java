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

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.render.SuperSampler;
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
		/** Returns the color and counts how often it is released. */
		class CountingEvaluable implements Evaluable<PackedCollection>, Memoizing {
			@Override
			public PackedCollection evaluate(Object... args) {
				return new RGB(brightness, brightness, brightness);
			}

			@Override
			public void releaseCachedValues() { releases.incrementAndGet(); }
		}

		return CountingEvaluable::new;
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
}
