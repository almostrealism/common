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

package org.almostrealism.time.test;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.SpectralFeatures;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.fail;

/**
 * Tests for {@link SpectralFeatures#autocorrelation}: that it peaks at the period of a periodic
 * pulse train and that it matches a direct-sum circular autocorrelation on a short signal.
 */
public class AutocorrelationTest extends TestSuiteBase implements SpectralFeatures, TestFeatures {

	/** The autocorrelation of an impulse train peaks at every multiple of its period and is zero between. */
	@Test(timeout = 60000)
	public void peaksAtThePeriodOfAnImpulseTrain() {
		int n = 64;
		int period = 8;

		// an impulse of 1 at every multiple of the period, 0 elsewhere, built in the graph
		CollectionProducer impulses = greaterThan(mod(integers(0, n), c((double) period)),
				c(0.5), c(0.0), c(1.0));
		PackedCollection corr = autocorrelation(impulses).evaluate();

		assertEquals((double) (n / period), corr.toDouble(0), 1e-4);
		assertEquals((double) (n / period), corr.toDouble(period), 1e-4);
		assertEquals((double) (n / period), corr.toDouble(2 * period), 1e-4);
		for (int lag = 1; lag < period; lag++) {
			assertEquals("lag " + lag, 0.0, corr.toDouble(lag), 1e-4);
		}
	}

	/** The autocorrelation matches the direct circular sum definition on a short arbitrary signal. */
	@Test(timeout = 60000)
	public void matchesTheDirectCircularSum() {
		int n = 16;
		CollectionProducer signal = sin(integers(0, n).multiply(c(0.7)))
				.add(cos(integers(0, n).multiply(c(1.9)).add(c(0.5))).multiply(c(0.3)));

		PackedCollection samples = signal.evaluate();
		PackedCollection corr = autocorrelation(cp(samples)).evaluate();
		for (int lag = 0; lag < n; lag++) {
			double expected = 0;
			for (int i = 0; i < n; i++) {
				expected += samples.toDouble(i) * samples.toDouble((i + lag) % n);
			}
			assertEquals("lag " + lag, expected, corr.toDouble(lag), 1e-4);
		}
	}

	/** A length that is not a power of two is rejected rather than silently mis-transformed. */
	@Test(timeout = 60000)
	public void rejectsANonPowerOfTwoLength() {
		try {
			autocorrelation(integers(0, 3));
			fail("autocorrelation should reject a length of 3");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}
}
