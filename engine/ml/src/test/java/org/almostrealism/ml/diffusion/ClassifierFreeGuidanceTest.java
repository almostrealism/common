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

package org.almostrealism.ml.diffusion;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Random;

/**
 * Verifies {@link ClassifierFreeGuidance} against a host-side transcription of the reference
 * guidance algebra, which works in denoised space: {@code d = x - sigma * v} for each prediction,
 * {@code diff = d_c - d_u}, an optional projection of {@code diff} orthogonal to {@code d_c}, then
 * {@code d_g = d_c + (scale - 1) * g} and {@code v_g = (x - d_g) / sigma}.
 */
public class ClassifierFreeGuidanceTest extends TestSuiteBase {

	/** Channels of the synthetic latent. */
	private static final int CHANNELS = 3;

	/** Frames of the synthetic latent. */
	private static final int FRAMES = 5;

	/** Noise level used for every case. */
	private static final double SIGMA = 0.6;

	/** A scale of one must return the conditional prediction unchanged, whatever the projection. */
	@Test(timeout = 120000)
	public void unitScaleIsIdentity() {
		Random random = new Random(7);
		PackedCollection x = latent(random);
		PackedCollection cond = latent(random);
		PackedCollection uncond = latent(random);

		ClassifierFreeGuidance guidance = new ClassifierFreeGuidance(1.0, 1.0);
		assertFalse(guidance.isActive());

		PackedCollection out = guidance.guide(denoised(x, cond), cp(cond), cp(uncond)).evaluate();
		assertClose(cond, out);
	}

	/** Plain guidance ({@code apg = 0}) is {@code v_c + (scale - 1) * (v_c - v_u)}. */
	@Test(timeout = 120000)
	public void plainGuidanceMatchesReference() {
		Random random = new Random(11);
		PackedCollection x = latent(random);
		PackedCollection cond = latent(random);
		PackedCollection uncond = latent(random);
		double scale = 3.0;

		PackedCollection out = new ClassifierFreeGuidance(scale, 0.0).guide(denoised(x, cond), cp(cond), cp(uncond)).evaluate();
		assertClose(reference(x, cond, uncond, scale, 0.0), out);
	}

	/** Full adaptive projection ({@code apg = 1}) removes the component parallel to the conditional estimate. */
	@Test(timeout = 120000)
	public void projectedGuidanceMatchesReference() {
		Random random = new Random(13);
		PackedCollection x = latent(random);
		PackedCollection cond = latent(random);
		PackedCollection uncond = latent(random);
		double scale = 2.5;

		PackedCollection out = new ClassifierFreeGuidance(scale).guide(denoised(x, cond), cp(cond), cp(uncond)).evaluate();
		assertClose(reference(x, cond, uncond, scale, 1.0), out);
	}

	/** A partial blend interpolates between the plain and projected differences. */
	@Test(timeout = 120000)
	public void blendedGuidanceMatchesReference() {
		Random random = new Random(17);
		PackedCollection x = latent(random);
		PackedCollection cond = latent(random);
		PackedCollection uncond = latent(random);
		double scale = 4.0;
		double apg = 0.3;

		PackedCollection out = new ClassifierFreeGuidance(scale, apg).guide(denoised(x, cond), cp(cond), cp(uncond)).evaluate();
		assertClose(reference(x, cond, uncond, scale, apg), out);
	}

	/**
	 * Host-side reference guidance, in denoised space exactly as the reference model computes it.
	 *
	 * @param x      noisy latent
	 * @param cond   conditional prediction
	 * @param uncond unconditional prediction
	 * @param scale  guidance scale
	 * @param apg    projection blend
	 * @return the guided prediction in model-output space
	 */
	private double[] reference(PackedCollection x, PackedCollection cond, PackedCollection uncond,
							   double scale, double apg) {
		int n = CHANNELS * FRAMES;
		double[] dc = new double[n];
		double[] du = new double[n];
		double[] diff = new double[n];
		double normSq = 0.0;
		for (int i = 0; i < n; i++) {
			dc[i] = x.toDouble(i) - SIGMA * cond.toDouble(i);
			du[i] = x.toDouble(i) - SIGMA * uncond.toDouble(i);
			diff[i] = dc[i] - du[i];
			normSq += dc[i] * dc[i];
		}

		double norm = Math.sqrt(normSq);
		double dot = 0.0;
		for (int i = 0; i < n; i++) {
			dot += diff[i] * dc[i] / norm;
		}

		double[] out = new double[n];
		for (int i = 0; i < n; i++) {
			double orthogonal = diff[i] - dot * dc[i] / norm;
			double g = apg * orthogonal + (1.0 - apg) * diff[i];
			double dg = dc[i] + (scale - 1.0) * g;
			out[i] = (x.toDouble(i) - dg) / SIGMA;
		}
		return out;
	}

	/**
	 * Projected guidance is made in the denoised space of the strategy's own process, whatever its
	 * model predicts: for every prediction type of DDIM, and for a rectified flow whose larger times
	 * are cleaner, the clean estimate of the guided output is the conditional estimate plus
	 * {@code scale - 1} times the part of the difference of the two estimates orthogonal to it.
	 */
	@Test(timeout = 120000)
	public void projectedGuidanceFollowsTheStrategy() {
		Random random = new Random(19);
		PackedCollection x = latent(random);
		PackedCollection cond = latent(random);
		PackedCollection uncond = latent(random);
		double scale = 2.5;
		int t = 400;

		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(1000, new Random(1));
		double alphaBar = scheduler.alphasCumprod().evaluate().toDouble(t);
		double signal = Math.sqrt(alphaBar);
		double noise = Math.sqrt(1.0 - alphaBar);

		for (PredictionType prediction : PredictionType.values()) {
			double[] coefficients = switch (prediction) {
				case EPSILON -> new double[] { 1.0 / signal, -noise / signal };
				case SAMPLE -> new double[] { 0.0, 1.0 };
				case VELOCITY -> new double[] { signal, -noise };
			};

			assertProjected(new DDIMSamplingStrategy(scheduler, 0.0, prediction, TimestepSpacing.LINSPACE, 0),
					t / 1000.0, coefficients[0], coefficients[1], x, cond, uncond, scale);
		}

		assertProjected(new FlowMatchingEulerSamplingStrategy(0.0, 1.0), 0.3, 1.0, 0.7, x, cond, uncond, scale);
	}

	/**
	 * Asserts that projected guidance with a strategy's clean-sample estimate matches the guidance
	 * computed here in denoised space, for a process whose estimate is {@code a * x + b * output}.
	 *
	 * @param strategy the strategy supplying the estimate
	 * @param t        the time of {@code x}
	 * @param a        the reference coefficient of the noisy latent
	 * @param b        the reference coefficient of the model output
	 * @param x        noisy latent
	 * @param cond     conditional prediction
	 * @param uncond   unconditional prediction
	 * @param scale    guidance scale
	 */
	private void assertProjected(SamplingStrategy strategy, double t, double a, double b, PackedCollection x,
								 PackedCollection cond, PackedCollection uncond, double scale) {
		int n = CHANNELS * FRAMES;
		double normSq = 0.0;
		double dot = 0.0;
		for (int i = 0; i < n; i++) {
			double dc = a * x.toDouble(i) + b * cond.toDouble(i);
			normSq += dc * dc;
			dot += b * (cond.toDouble(i) - uncond.toDouble(i)) * dc;
		}

		double[] expected = new double[n];
		for (int i = 0; i < n; i++) {
			double dc = a * x.toDouble(i) + b * cond.toDouble(i);
			double orthogonal = b * (cond.toDouble(i) - uncond.toDouble(i)) - dot / normSq * dc;
			double dg = dc + (scale - 1.0) * orthogonal;
			expected[i] = (dg - a * x.toDouble(i)) / b;
		}

		assertClose(expected, new ClassifierFreeGuidance(scale)
				.guide(strategy.cleanSample(cp(x), cp(cond), c(t)), cp(cond), cp(uncond)).evaluate());
	}

	/**
	 * The clean estimate a rectified-flow output implies at the test's noise level.
	 *
	 * @param x    noisy latent
	 * @param cond conditional prediction
	 * @return a producer of the estimate
	 */
	private CollectionProducer denoised(PackedCollection x, PackedCollection cond) {
		return new FlowMatchingEulerSamplingStrategy().cleanSample(cp(x), cp(cond), c(SIGMA));
	}

	/**
	 * A random latent of the test shape.
	 *
	 * @param random the source of values
	 * @return the latent
	 */
	private PackedCollection latent(Random random) {
		return new PackedCollection(new TraversalPolicy(1, CHANNELS, FRAMES)).randnFill(random);
	}

	/**
	 * Asserts element-wise closeness of an evaluated collection to a reference collection.
	 *
	 * @param expected the reference values
	 * @param actual   the evaluated values
	 */
	private void assertClose(PackedCollection expected, PackedCollection actual) {
		assertEquals(expected.getShape().getTotalSize(), actual.getShape().getTotalSize());
		for (int i = 0; i < expected.getShape().getTotalSize(); i++) {
			assertEquals(expected.toDouble(i), actual.toDouble(i), 1e-4);
		}
	}

	/**
	 * Asserts element-wise closeness of an evaluated collection to host-side reference values.
	 *
	 * @param expected the reference values
	 * @param actual   the evaluated values
	 */
	private void assertClose(double[] expected, PackedCollection actual) {
		assertEquals(expected.length, actual.getShape().getTotalSize());
		for (int i = 0; i < expected.length; i++) {
			assertEquals("element " + i, expected[i], actual.toDouble(i), 1e-4);
		}
	}
}
