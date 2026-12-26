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

package org.almostrealism.ml.audio;

import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the deterministic timestep features of
 * {@link DiffusionTransformerFeatures#expoFourierFeatures}: a geometric frequency ladder from the
 * minimum to the maximum frequency and the {@code [cos, sin]} embedding of {@code 2 pi t f}.
 */
public class ExpoFourierFeaturesTest extends TestSuiteBase implements DiffusionTransformerFeatures {

	/**
	 * The frequency ladder runs from {@code minFreq} to {@code maxFreq} with uniform log spacing.
	 * The ladder is stored in single precision, so each rung is checked to a relative error.
	 */
	@Test(timeout = 60000)
	public void frequenciesAreGeometric() {
		int half = 4;
		double minFreq = 0.5;
		double maxFreq = 10000.0;
		PackedCollection freqs = evaluate(expoFourierFrequencies(2 * half, minFreq, maxFreq));
		assertEquals(half, freqs.getShape().getTotalSize());

		for (int i = 0; i < half; i++) {
			double expected = Math.exp(Math.log(minFreq) + (double) i / (half - 1) * (Math.log(maxFreq) - Math.log(minFreq)));
			double relativeError = Math.abs(freqs.toDouble(i) - expected) / expected;
			assertTrue("rung " + i + " relative error " + relativeError, relativeError < 1e-5);
		}
	}

	/**
	 * The feature block maps each timestep to {@code [cos(2 pi t f_k), sin(2 pi t f_k)]} for the ladder
	 * frequencies, matching a host-side reference. The kernel evaluates the phase in single precision,
	 * so the permitted error grows with the phase: a phase of several hundred radians carries a
	 * rounding error of a few times {@code ulp(1) * phase}, which the tolerance allows for.
	 */
	@Test(timeout = 120000)
	public void featuresMatchReference() {
		int batch = 3;
		int dim = 16;
		double minFreq = 0.5;
		double maxFreq = 100.0;

		PackedCollection t = PackedCollection.of(0.0, 0.37, 0.9).reshape(shape(batch, 1));

		Block block = expoFourierFeatures(batch, dim, minFreq, maxFreq);
		Model model = new Model(shape(batch, 1));
		model.sequential().add(block);
		CompiledModel compiled = model.compile(false);
		PackedCollection out = compiled.forward(t).reshape(shape(batch, dim));

		int half = dim / 2;
		double logMin = Math.log(minFreq);
		double logMax = Math.log(maxFreq);

		for (int b = 0; b < batch; b++) {
			for (int k = 0; k < half; k++) {
				double f = Math.exp(logMin + (double) k / (half - 1) * (logMax - logMin));
				double arg = 2.0 * Math.PI * t.valueAt(b, 0) * f;
				double phaseTolerance = 1e-4 + 8.0 * Math.ulp(1.0f) * Math.abs(arg);
				assertEquals(Math.cos(arg), out.valueAt(b, k), phaseTolerance);
				assertEquals(Math.sin(arg), out.valueAt(b, half + k), phaseTolerance);
			}
		}
	}

	/**
	 * The deterministic features are the sinusoidal table of a diffusion model's timesteps with the
	 * ladder's frequencies. Both requests are one computation, so the values agree to the last bit.
	 */
	@Test(timeout = 60000)
	public void featuresAreTheSinusoidalTimestepTable() {
		double minFreq = 0.5;
		double maxFreq = 100.0;
		PackedCollection t = PackedCollection.of(0.0, 0.37, 0.9).reshape(shape(3, 1));

		PackedCollection features = evaluate(expoFourierFeatures(16, cp(t), minFreq, maxFreq));
		PackedCollection table = evaluate(sinusoidalPositions(cp(t), 16, true, 1.0,
				2.0 * Math.PI * minFreq, minFreq / maxFreq));
		Assert.assertArrayEquals(table.toArray(), features.toArray(), 0.0);
	}

	/** A ladder of a single frequency holds the lowest one. */
	@Test(timeout = 60000)
	public void singleFrequencyIsTheLowest() {
		PackedCollection t = PackedCollection.of(0.3, 0.8).reshape(shape(2, 1));
		PackedCollection features = evaluate(expoFourierFeatures(2, cp(t), 0.5, 100.0));
		for (int n = 0; n < 2; n++) {
			double phase = Math.PI * t.toDouble(n);
			assertEquals(Math.cos(phase), features.valueAt(n, 0), 1e-5);
			assertEquals(Math.sin(phase), features.valueAt(n, 1), 1e-5);
		}
	}

	/**
	 * Every Fourier feature entry point rejects an odd width, because each frequency contributes a
	 * cosine and a sine, while the even width one below it is accepted.
	 */
	@Test(timeout = 60000)
	public void oddWidthIsRejectedByEveryEntryPoint() {
		PackedCollection t = PackedCollection.of(0.3, 0.8).reshape(shape(2, 1));
		PackedCollection weights = new PackedCollection(shape(1, 1));

		assertRejectsOddWidth(() -> expoFourierFrequencies(3, 0.5, 100.0));
		assertRejectsOddWidth(() -> expoFourierFeatures(3, cp(t), 0.5, 100.0));
		assertRejectsOddWidth(() -> expoFourierFeatures(2, 3, 0.5, 100.0));
		assertRejectsOddWidth(() -> fourierFeatures(2, 3, cp(t), weights));
		assertRejectsOddWidth(() -> fourierFeatures(2, 1, 3, weights));

		assertEquals(1, evaluate(expoFourierFrequencies(2, 0.5, 100.0)).getShape().getTotalSize());
		assertEquals(4, evaluate(fourierFeatures(2, 2, cp(t), weights)).getShape().getTotalSize());
	}

	/**
	 * The shared ladder holds {@code exp(-ln(maxPeriod) * i / (h - shift))} for each index, for
	 * both shifts in use, and decays from one at index zero.
	 */
	@Test(timeout = 60000)
	public void sinusoidalFrequenciesFollowTheLadder() {
		int half = 5;
		double maxPeriod = 10000.0;
		for (double shift : new double[] { 0.0, 1.0 }) {
			PackedCollection freqs = evaluate(sinusoidalFrequencies(integers(0, half), 2 * half,
					shift, maxPeriod));
			assertEquals(half, freqs.getShape().getTotalSize());
			for (int i = 0; i < half; i++) {
				double expected = Math.exp(-Math.log(maxPeriod) * i / (half - shift));
				double relativeError = Math.abs(freqs.toDouble(i) - expected) / expected;
				assertTrue("shift " + shift + " index " + i + " relative error " + relativeError,
						relativeError < 1e-5);
			}
		}

		PackedCollection last = evaluate(sinusoidalFrequencies(integers(0, half), 2 * half, 1.0,
				maxPeriod));
		assertEquals(1.0 / maxPeriod, last.toDouble(half - 1), 1e-5 / maxPeriod);
	}

	/**
	 * A ladder of a single frequency is one for any shift, including the shift that would leave a
	 * longer ladder with no spacing, and an odd width uses the frequencies of the width below it.
	 */
	@Test(timeout = 60000)
	public void sinusoidalFrequenciesOfASingleFrequency() {
		for (double shift : new double[] { 0.0, 1.0 }) {
			PackedCollection freqs = evaluate(sinusoidalFrequencies(integers(0, 1), 2, shift, 10000.0));
			assertEquals(1.0, freqs.toDouble(0), 0.0);
			PackedCollection odd = evaluate(sinusoidalFrequencies(integers(0, 1), 3, shift, 10000.0));
			assertEquals(1.0, odd.toDouble(0), 0.0);
		}
	}

	/**
	 * A width below two has no frequencies, and a shift equal to the number of frequencies of a
	 * longer ladder leaves it with no spacing; both are rejected when the ladder is built.
	 */
	@Test(timeout = 60000)
	public void sinusoidalFrequenciesRejectLaddersWithoutSpacing() {
		assertRejectsLadder(1, 0.0);
		assertRejectsLadder(0, 0.0);
		assertRejectsLadder(4, 2.0);
		assertRejectsLadder(5, 2.0);
		assertEquals(2, evaluate(sinusoidalFrequencies(integers(0, 2), 4, 1.0, 100.0))
				.getShape().getTotalSize());
	}

	/**
	 * Asserts that building a frequency ladder of the given width and shift is rejected.
	 *
	 * @param channels       the width of the table the ladder belongs to
	 * @param frequencyShift the shift of the denominator of the frequency spacing
	 */
	private void assertRejectsLadder(int channels, double frequencyShift) {
		IllegalArgumentException rejection = Assert.assertThrows(IllegalArgumentException.class,
				() -> sinusoidalFrequencies(integers(0, 1), channels, frequencyShift, 100.0));
		Assert.assertEquals("A sinusoidal table of width " + channels
				+ " has no frequency spacing with a shift of " + frequencyShift, rejection.getMessage());
	}

	/**
	 * Asserts that building a Fourier feature computation fails with an odd-width rejection.
	 *
	 * @param construction builds the computation
	 */
	private static void assertRejectsOddWidth(Runnable construction) {
		IllegalArgumentException rejection = Assert.assertThrows(IllegalArgumentException.class,
				construction::run);
		Assert.assertEquals("Output features must be even for Fourier features", rejection.getMessage());
	}

	/**
	 * Evaluates a producer at the test boundary.
	 *
	 * @param producer the producer to evaluate
	 * @return the evaluated collection
	 */
	private PackedCollection evaluate(Producer<PackedCollection> producer) {
		return ((Evaluable<PackedCollection>) ((ParallelProcess) producer).optimize().get()).evaluate();
	}
}
