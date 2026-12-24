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

package org.almostrealism.time.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.HarmonicSourceFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;

/**
 * Tests of {@link HarmonicSourceFeatures}: the oscillator bank against the sample-by-sample
 * running-phase definition, a hand-checked constant tone, voicing and noise of the excitation,
 * and determinism.
 */
public class HarmonicSourceTests extends TestSuiteBase implements HarmonicSourceFeatures {

	/** Sample rate of the synthetic cases. */
	private static final double RATE = 1000.0;

	/**
	 * A constant 125 Hz tone at 1000 Hz advances an eighth of a cycle per sample, so sample
	 * {@code n} of the fundamental is {@code sin(2 pi (n + 1) / 8)}: checked by hand.
	 */
	@Test(timeout = 60000)
	public void constantToneHandChecked() {
		PackedCollection f0 = pack(125.0, 125.0).reshape(1, 2);
		PackedCollection phase0 = pack(0.0).reshape(1, 1);
		PackedCollection out = harmonicOscillators(cp(f0), cp(phase0), 4, RATE, 1).evaluate();
		Assert.assertEquals(8, out.getShape().getTotalSize());
		for (int n = 0; n < 8; n++) {
			Assert.assertEquals("sample " + n, Math.sin(2 * Math.PI * (n + 1) / 8.0), out.toDouble(n), 1e-5);
		}
	}

	/**
	 * The oscillator bank rejects a fundamental that is not {@code [batch, frames]}, and initial
	 * phases that do not supply one value per harmonic of every batch entry.
	 */
	@Test(timeout = 60000)
	public void oscillatorsRejectInvalidShapes() {
		PackedCollection flat = pack(125.0, 125.0);
		PackedCollection phase0 = pack(0.0, 0.0).reshape(1, 2);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> harmonicOscillators(cp(flat), cp(phase0), 4, RATE, 2));

		PackedCollection f0 = pack(125.0, 125.0).reshape(1, 2);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> harmonicOscillators(cp(f0), cp(phase0), 4, RATE, 3));
	}

	/** Varying frame frequencies and several harmonics match the running-phase definition. */
	@Test(timeout = 120000)
	public void oscillatorsMatchRunningPhase() {
		int batch = 2;
		int frames = 7;
		int hop = 16;
		int harmonics = 3;
		PackedCollection uniform = new PackedCollection(shape(batch, frames)).randFill(new Random(19));
		PackedCollection frequencies = cp(uniform).multiply(200).add(40).evaluate();
		PackedCollection phases = pack(0.0, 0.3, 0.7, 0.0, 0.1, 0.9).reshape(batch, harmonics);
		double[] f = frequencies.doubleStream().toArray();
		double[] p0 = phases.doubleStream().toArray();

		PackedCollection out = harmonicOscillators(cp(frequencies), cp(phases), hop, RATE, harmonics).evaluate();
		int samples = frames * hop;
		Assert.assertEquals(batch * harmonics * samples, out.getShape().getTotalSize());

		for (int b = 0; b < batch; b++) {
			for (int k = 0; k < harmonics; k++) {
				double phase = p0[b * harmonics + k];
				for (int n = 0; n < samples; n++) {
					phase += ((k + 1) * f[b * frames + n / hop] / RATE) % 1.0;
					double expected = Math.sin(2 * Math.PI * phase);
					Assert.assertEquals("b=" + b + " k=" + k + " n=" + n, expected,
							out.toDouble((b * harmonics + k) * samples + n), 2e-4);
				}
			}
		}
	}

	/**
	 * Unvoiced frames carry only noise at a third of the sine amplitude, and voiced frames carry
	 * the scaled sine plus noise at the voiced deviation. A zero-pitch frame advances no phase,
	 * so the voiced frame's oscillator starts from the initial phase.
	 */
	@Test(timeout = 60000)
	public void excitationVoicing() {
		int hop = 4;
		PackedCollection f0 = pack(0.0, 125.0).reshape(1, 2);
		PackedCollection phase0 = pack(0.0).reshape(1, 1);
		PackedCollection noise = pack(1, 1, 1, 1, 1, 1, 1, 1).reshape(1, 1, 8);

		PackedCollection out = harmonicExcitation(cp(f0), cp(phase0), cp(noise), hop, RATE, 1,
				0.1, 0.003, 0.0).evaluate();
		for (int n = 0; n < hop; n++) {
			Assert.assertEquals(0.1 / 3, out.toDouble(n), 1e-6);
		}

		for (int n = hop; n < 2 * hop; n++) {
			double phase = (n - hop + 1) / 8.0;
			Assert.assertEquals(0.1 * Math.sin(2 * Math.PI * phase) + 0.003, out.toDouble(n), 1e-5);
		}
	}

	/** Evaluating the same excitation twice gives identical results. */
	@Test(timeout = 60000)
	public void deterministic() {
		PackedCollection f0 = pack(110.0, 0.0, 220.0).reshape(1, 3);
		PackedCollection phase0 = pack(0.0, 0.25).reshape(1, 2);
		PackedCollection noise = new PackedCollection(shape(1, 2, 24)).randnFill(new Random(3));
		double[] a = harmonicExcitation(cp(f0), cp(phase0), cp(noise), 8, RATE, 2, 0.1, 0.003, 0.0)
				.evaluate().doubleStream().toArray();
		double[] b = harmonicExcitation(cp(f0), cp(phase0), cp(noise), 8, RATE, 2, 0.1, 0.003, 0.0)
				.evaluate().doubleStream().toArray();
		Assert.assertArrayEquals(a, b, 0.0);
	}
}
