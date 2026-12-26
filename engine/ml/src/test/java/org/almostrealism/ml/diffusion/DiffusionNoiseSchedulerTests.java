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

package org.almostrealism.ml.diffusion;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;

/**
 * Tests that {@link DiffusionNoiseScheduler}'s device-computed cosine schedule matches
 * a host-computed reference for every timestep.
 */
public class DiffusionNoiseSchedulerTests extends TestSuiteBase {

	/**
	 * Tests the schedule against the reference cosine-schedule formulas: alphas_cumprod
	 * from the clipped squared cosine, the per-step alphas ratios (alpha at step zero
	 * equal to the first cumulative alpha), and the two square-root schedules observed
	 * through {@code addNoise} with unit and zero inputs.
	 */
	@Test(timeout = 120000)
	public void cosineScheduleReference() {
		int steps = 32;
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(steps, new Random(1));

		double s = 0.008;
		double[] expected = new double[steps];

		for (int t = 0; t < steps; t++) {
			double progress = (t + 1.0) / steps;
			double f = Math.cos((progress + s) / (1 + s) * Math.PI / 2);
			expected[t] = Math.max(0.0001, Math.min(0.9999, f * f));
		}

		PackedCollection one = new PackedCollection(shape(1)).fill(1.0);
		PackedCollection zero = new PackedCollection(shape(1));
		double[] alphaBar = scheduler.alphasCumprod().evaluate().toArray();
		double[] alphas = scheduler.alphas().evaluate().toArray();

		for (int t = 0; t < steps; t++) {
			assertEquals(expected[t], alphaBar[t]);

			double expectedAlpha = t == 0 ? expected[0] : expected[t] / expected[t - 1];
			assertEquals(expectedAlpha, alphas[t]);

			assertEquals(Math.sqrt(expected[t]),
					scheduler.addNoise(cp(one), cp(zero),c(t)).get().evaluate().toDouble(0));
			assertEquals(Math.sqrt(1.0 - expected[t]),
					scheduler.addNoise(cp(zero), cp(one),c(t)).get().evaluate().toDouble(0));
		}
	}

	/**
	 * Tests the DDIM timestep subsequence: evenly spaced from the last (highest-noise)
	 * training timestep down to zero. A single inference step samples at the
	 * highest-noise timestep, and a step count below one is rejected.
	 */
	@Test(timeout = 120000)
	public void ddimTimesteps() {
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(1000, new Random(1));

		Assert.assertArrayEquals(new int[] { 999 }, scheduler.getDDIMTimesteps(1, TimestepSpacing.LINSPACE, 0));
		Assert.assertArrayEquals(new int[] { 999, 0 }, scheduler.getDDIMTimesteps(2, TimestepSpacing.LINSPACE, 0));
		Assert.assertArrayEquals(new int[] { 999, 749, 500, 250, 0 },
				scheduler.getDDIMTimesteps(5, TimestepSpacing.LINSPACE, 0));

		for (int invalid : new int[] { 0, -3 }) {
			try {
				scheduler.getDDIMTimesteps(invalid, TimestepSpacing.LINSPACE, 0);
				Assert.fail("getDDIMTimesteps(" + invalid + ") must be rejected");
			} catch (IllegalArgumentException expected) {
				Assert.assertNotNull(expected.getMessage());
			}
		}
	}

	/**
	 * The betas of a linear or scaled-linear schedule, from the published formulas:
	 * {@code linspace(betaStart, betaEnd, N)} or {@code linspace(sqrt(betaStart), sqrt(betaEnd), N)^2}.
	 */
	private static double[] referenceBetas(BetaSchedule schedule, int steps, double betaStart, double betaEnd) {
		double[] betas = new double[steps];
		for (int t = 0; t < steps; t++) {
			double fraction = (double) t / (steps - 1);
			if (schedule == BetaSchedule.SCALED_LINEAR) {
				double root = Math.sqrt(betaStart) + fraction * (Math.sqrt(betaEnd) - Math.sqrt(betaStart));
				betas[t] = root * root;
			} else {
				betas[t] = betaStart + fraction * (betaEnd - betaStart);
			}
		}
		return betas;
	}

	/** The cumulative product of {@code 1 - beta} up to and including each timestep. */
	private static double[] referenceAlphaCumprod(double[] betas) {
		double[] alphaBar = new double[betas.length];
		double product = 1.0;
		for (int t = 0; t < betas.length; t++) {
			product *= 1.0 - betas[t];
			alphaBar[t] = product;
		}
		return alphaBar;
	}

	/**
	 * Tests the linear and scaled-linear schedules (with the latent diffusion endpoints 0.00085 and
	 * 0.012 over 1000 steps) against the per-step alphas {@code 1 - beta} and their cumulative
	 * product, computed here from the published formulas.
	 */
	@Test(timeout = 120000)
	public void betaScheduleReference() {
		int steps = 1000;
		double betaStart = 0.00085;
		double betaEnd = 0.012;

		for (BetaSchedule schedule : new BetaSchedule[] { BetaSchedule.LINEAR, BetaSchedule.SCALED_LINEAR }) {
			DiffusionNoiseScheduler scheduler =
					new DiffusionNoiseScheduler(steps, schedule, betaStart, betaEnd, new Random(1));
			double[] betas = referenceBetas(schedule, steps, betaStart, betaEnd);
			double[] alphaBar = referenceAlphaCumprod(betas);
			double[] actualAlphas = scheduler.alphas().evaluate().toArray();
			double[] actualAlphaBar = scheduler.alphasCumprod().evaluate().toArray();

			double maxError = 0.0;
			for (int t = 0; t < steps; t++) {
				assertEquals(1.0 - betas[t], actualAlphas[t]);
				maxError = Math.max(maxError, Math.abs(alphaBar[t] - actualAlphaBar[t]));
			}

			log(schedule + " alphaBar[0]=" + actualAlphaBar[0] + " alphaBar[N-1]="
					+ actualAlphaBar[steps - 1] + " maxError=" + maxError);
			Assert.assertTrue(schedule + " cumulative alphas differ by " + maxError, maxError < 1e-5);
		}

		double[] scaled = referenceAlphaCumprod(referenceBetas(BetaSchedule.SCALED_LINEAR, steps, betaStart, betaEnd));
		double[] linear = referenceAlphaCumprod(referenceBetas(BetaSchedule.LINEAR, steps, betaStart, betaEnd));
		Assert.assertTrue("the two schedules must differ", Math.abs(scaled[499] - linear[499]) > 0.01);
	}

	/**
	 * Tests {@link BetaSchedule#previousAlphasCumprod} for every schedule: the first entry is one
	 * (no noise before the first timestep), every later entry is the cumulative alpha of the
	 * timestep before it, and dividing the cumulative alphas by it recovers the per-step alphas.
	 */
	@Test(timeout = 120000)
	public void previousAlphasCumprodShiftsByOneTimestep() {
		int steps = 16;
		double betaStart = 0.00085;
		double betaEnd = 0.012;

		for (BetaSchedule schedule : BetaSchedule.values()) {
			PackedCollection alphaBar = schedule.alphasCumprod(steps, betaStart, betaEnd).evaluate();
			PackedCollection alphas = schedule.alphas(steps, betaStart, betaEnd).evaluate();
			PackedCollection previous = schedule.previousAlphasCumprod(cp(alphaBar)).evaluate();

			Assert.assertEquals(schedule + " shape", steps, previous.getShape().getTotalSize());
			Assert.assertEquals(schedule + " previous[0]", 1.0, previous.toDouble(0), 1e-6);
			Assert.assertNotEquals(schedule + " alphaBar[0] must not be one", 1.0, alphaBar.toDouble(0), 1e-6);

			for (int t = 1; t < steps; t++) {
				Assert.assertEquals(schedule + " previous[" + t + "]",
						alphaBar.toDouble(t - 1), previous.toDouble(t), 1e-6);
			}

			for (int t = 0; t < steps; t++) {
				Assert.assertEquals(schedule + " alpha[" + t + "]",
						alphas.toDouble(t), alphaBar.toDouble(t) / previous.toDouble(t), 1e-5);
			}
		}
	}

	/**
	 * Tests the leading and trailing DDIM spacings and the steps offset, and that an offset which
	 * would move a timestep past the last training timestep is rejected.
	 */
	@Test(timeout = 120000)
	public void ddimSpacingAndOffset() {
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(1000, new Random(1));

		Assert.assertArrayEquals(new int[] { 901, 801, 701, 601, 501, 401, 301, 201, 101, 1 },
				scheduler.getDDIMTimesteps(10, TimestepSpacing.LEADING, 1));
		Assert.assertArrayEquals(new int[] { 999, 899, 799, 699, 599, 499, 399, 299, 199, 99 },
				scheduler.getDDIMTimesteps(10, TimestepSpacing.TRAILING, 0));
		Assert.assertArrayEquals(new int[] { 999, 749, 500, 250, 0 },
				scheduler.getDDIMTimesteps(5, TimestepSpacing.LINSPACE, 0));

		try {
			scheduler.getDDIMTimesteps(5, TimestepSpacing.LINSPACE, 1);
			Assert.fail("an offset past the last training timestep must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}

		DDIMSamplingStrategy strategy = new DDIMSamplingStrategy(scheduler, 0.0,
				PredictionType.VELOCITY, TimestepSpacing.LEADING, 1);
		double[] normalized = strategy.getTimesteps(1000, 10);
		Assert.assertEquals(11, normalized.length);
		assertEquals(0.901, normalized[0]);
		assertEquals(0.001, normalized[9]);
		Assert.assertTrue(normalized[10] < 0);
	}

	/**
	 * When the training step count is not a multiple of the inference step count, the trailing
	 * spacing rounds a timestep halfway between two integers to the even one, as the reference
	 * {@code round(arange(N, 0, -N / n)) - 1} does: 937.5 becomes 938 and 812.5 becomes 812.
	 */
	@Test(timeout = 120000)
	public void trailingSpacingRoundsHalfToEven() {
		Assert.assertArrayEquals(
				new int[] { 999, 937, 874, 811, 749, 687, 624, 561, 499, 437, 374, 311, 249, 187, 124, 61 },
				TimestepSpacing.TRAILING.timesteps(1000, 16));
	}

	/**
	 * DDIM asks the sampler for noise only when it is stochastic.
	 */
	@Test(timeout = 120000)
	public void ddimUsesNoiseOnlyWhenStochastic() {
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(10, new Random(1));
		Assert.assertFalse(new DDIMSamplingStrategy(scheduler).usesNoise());
		Assert.assertTrue(new DDIMSamplingStrategy(scheduler, 0.5).usesNoise());
	}

	/**
	 * A schedule of a single training timestep: the linear and scaled-linear schedules hold the
	 * start beta alone, and the cosine schedule's only alpha is its (clipped) cumulative alpha.
	 */
	@Test(timeout = 120000)
	public void singleStepSchedules() {
		double betaStart = 0.00085;
		double betaEnd = 0.012;

		for (BetaSchedule schedule : new BetaSchedule[] { BetaSchedule.LINEAR, BetaSchedule.SCALED_LINEAR }) {
			DiffusionNoiseScheduler scheduler =
					new DiffusionNoiseScheduler(1, schedule, betaStart, betaEnd, new Random(1));
			assertEquals(1.0 - betaStart, scheduler.alphas().evaluate().toDouble(0));
			assertEquals(1.0 - betaStart, scheduler.alphasCumprod().evaluate().toDouble(0));
		}

		DiffusionNoiseScheduler cosine = new DiffusionNoiseScheduler(1, new Random(1));
		assertEquals(0.0001, cosine.alphasCumprod().evaluate().toDouble(0));
		assertEquals(0.0001, cosine.alphas().evaluate().toDouble(0));
		Assert.assertArrayEquals(new int[] { 0 }, cosine.getDDIMTimesteps(1, TimestepSpacing.LINSPACE, 0));
	}

	/**
	 * Beta endpoints outside {@code (0, 1)} are rejected (a zero beta would leave the first timestep
	 * without noise, where the posterior is undefined), as are a schedule of no timesteps and an
	 * inference step count larger than the training step count for the leading and trailing
	 * spacings; the linspace spacing accepts such a count and repeats timesteps.
	 */
	@Test(timeout = 120000)
	public void scheduleBoundsAreRejected() {
		double[][] endpoints = { { -0.1, 0.01 }, { 0.0, 0.01 }, { 0.001, 1.0 }, { Double.NaN, 0.01 } };
		for (double[] ends : endpoints) {
			try {
				BetaSchedule.LINEAR.alphas(10, ends[0], ends[1]);
				Assert.fail("endpoints " + ends[0] + " to " + ends[1] + " must be rejected");
			} catch (IllegalArgumentException expected) {
				Assert.assertNotNull(expected.getMessage());
			}
		}

		Assert.assertThrows(IllegalArgumentException.class, () -> BetaSchedule.LINEAR.alphas(0, 0.001, 0.01));

		for (TimestepSpacing spacing : new TimestepSpacing[] { TimestepSpacing.LEADING, TimestepSpacing.TRAILING }) {
			for (int invalid : new int[] { 0, 11 }) {
				try {
					spacing.timesteps(10, invalid);
					Assert.fail(spacing + " with " + invalid + " inference steps must be rejected");
				} catch (IllegalArgumentException expected) {
					Assert.assertNotNull(expected.getMessage());
				}
			}
		}

		Assert.assertArrayEquals(new int[] { 1, 1, 0, 0 }, TimestepSpacing.LINSPACE.timesteps(2, 4));
	}

	/**
	 * A timestep index beyond either end of the schedule reads the value at that end, never memory
	 * outside the schedule: one step past the last timestep is what a DDIM step looks up for an
	 * element waiting at the last timestep. That element is returned unchanged.
	 */
	@Test(timeout = 120000)
	public void indicesBeyondTheScheduleReadItsEnds() {
		int steps = 4;
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(steps, new Random(1));
		PackedCollection one = new PackedCollection(shape(6)).fill(1.0);
		PackedCollection zero = new PackedCollection(shape(6));

		double[] signal = scheduler.addNoise(cp(one), cp(zero),c(shape(6), -1, 0, 1, 3, 4, 9)).evaluate().toArray();
		int[] nearest = { 0, 0, 1, 3, 3, 3 };
		double[] alphaBar = scheduler.alphasCumprod().evaluate().toArray();
		for (int i = 0; i < nearest.length; i++) {
			Assert.assertEquals("element " + i,
					Math.sqrt(alphaBar[nearest[i]]), signal[i], 1e-5);
		}

		CollectionProducer last = c(shape(6), 3, 3, 3, 3, 3, 3);
		for (double eta : new double[] { 0.0, 1.0 }) {
			double[] waiting = scheduler.stepDDIM(cp(one), cp(one), last, last, eta, cp(one),
					PredictionType.EPSILON).evaluate().toArray();
			Assert.assertArrayEquals("eta=" + eta, one.toArray(), waiting, 0.0);
		}
	}

	/**
	 * A stochastic DDIM step (positive eta) without noise is refused rather than silently made
	 * deterministic.
	 */
	@Test(timeout = 120000)
	public void stochasticDdimRequiresNoise() {
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(10, new Random(1));
		try {
			scheduler.stepDDIM(c(1.0), c(0.5), c(5.0), c(4.0), 0.5, null, PredictionType.EPSILON);
			Assert.fail("a stochastic DDIM step without noise must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}

	/**
	 * An eta above one asks for more noise variance than the previous timestep holds, which leaves
	 * the coefficient of the noise estimate undefined, so it is refused, as is a NaN.
	 */
	@Test(timeout = 120000)
	public void ddimEtaAboveOneIsRejected() {
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(10, new Random(1));
		for (double invalid : new double[] { 1.0001, 2.0, Double.NaN }) {
			Assert.assertThrows(IllegalArgumentException.class, () -> scheduler.stepDDIM(
					c(1.0), c(0.5), c(5.0), c(4.0), invalid, c(0.0), PredictionType.EPSILON));
		}
	}

	/**
	 * Tests the coefficient of the noise estimate in fully stochastic DDIM steps (eta of one) that
	 * jump from every late timestep to every one of the first few. The coefficient is
	 * {@code (1 - alphaBar[tPrev]) * sqrt(alphaBar[t] / alphaBar[tPrev] / (1 - alphaBar[t]))}, a value near
	 * zero left after nearly all of the variance is renewed, so it must neither become NaN nor
	 * drown in rounding. A model that predicts a clean sample of zero, from a sample
	 * of {@code sqrt(1 - alphaBar[t])} (a noise estimate of one), and noise of zero make the result of
	 * the step that coefficient.
	 */
	@Test(timeout = 240000)
	public void fullyStochasticLongJumps() {
		int steps = 1000;
		int first = 500;
		int targets = 5;
		int size = (steps - first) * targets;

		for (BetaSchedule schedule : BetaSchedule.values()) {
			DiffusionNoiseScheduler scheduler =
					new DiffusionNoiseScheduler(steps, schedule, 0.0001, 0.02, new Random(1));
			double[] expected = new double[size];
			double[] sample = new double[size];
			double[] alphasCumprod = scheduler.alphasCumprod().evaluate().toArray();
			for (int i = 0; i < size; i++) {
				double alphaBar = alphasCumprod[first + i / targets];
				double alphaBarPrev = alphasCumprod[i % targets];
				sample[i] = Math.sqrt(1.0 - alphaBar);
				expected[i] = (1.0 - alphaBarPrev) * Math.sqrt(alphaBar / alphaBarPrev / (1.0 - alphaBar));
			}

			CollectionProducer index = integers(0, size);
			CollectionProducer t = floor(index.divide(c((double) targets))).add(c((double) first));
			CollectionProducer tPrev = index.mod((double) targets);
			PackedCollection zero = new PackedCollection(shape(size));
			double[] actual = scheduler.stepDDIM(c(shape(size), sample), cp(zero), t, tPrev, 1.0, cp(zero),
					PredictionType.SAMPLE).evaluate().toArray();
			Assert.assertArrayEquals(schedule + " coefficients", expected, actual, 1e-5);
		}
	}

	/**
	 * Tests one deterministic DDIM update for each prediction type against the update computed
	 * here from the published formulas, with {@code a = sqrt(alphaBar[t])}, {@code b = sqrt(1 - alphaBar[t])}:
	 * the clean-sample and noise estimates are {@code ((x - b * e) / a, e)} for epsilon,
	 * {@code (s, (x - a * s) / b)} for sample and {@code (a * x - b * v, a * v + b * x)} for velocity, and
	 * the update is {@code sqrt(alphaBar[tPrev]) * x0 + sqrt(1 - alphaBar[tPrev]) * eps}. The final step
	 * ({@code tPrev} negative) uses {@code alphaBar = 1} and so returns the clean-sample estimate.
	 */
	@Test(timeout = 120000)
	public void ddimStepReference() {
		int steps = 1000;
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(
				steps, BetaSchedule.SCALED_LINEAR, 0.00085, 0.012, new Random(1));
		double[] alphaBar = referenceAlphaCumprod(
				referenceBetas(BetaSchedule.SCALED_LINEAR, steps, 0.00085, 0.012));

		int size = 8;
		Random random = new Random(7);
		PackedCollection x = new PackedCollection(shape(size)).randnFill(random);
		PackedCollection output = new PackedCollection(shape(size)).randnFill(random);

		int[][] transitions = { { 501, 481 }, { 21, 1 }, { 1, -1 } };

		for (PredictionType prediction : PredictionType.values()) {
			for (int[] transition : transitions) {
				int t = transition[0];
				int tPrev = transition[1];
				double a = Math.sqrt(alphaBar[t]);
				double b = Math.sqrt(1.0 - alphaBar[t]);
				double prevBar = tPrev >= 0 ? alphaBar[tPrev] : 1.0;

				PackedCollection result = scheduler.stepDDIM(cp(x), cp(output), c(t), c(tPrev), 0.0, null, prediction).evaluate();

				for (int i = 0; i < size; i++) {
					double xi = x.toDouble(i);
					double oi = output.toDouble(i);
					double x0;
					double eps;
					if (prediction == PredictionType.EPSILON) {
						x0 = (xi - b * oi) / a;
						eps = oi;
					} else if (prediction == PredictionType.SAMPLE) {
						x0 = oi;
						eps = (xi - a * oi) / b;
					} else {
						x0 = a * xi - b * oi;
						eps = a * oi + b * xi;
					}

					x0 = Math.max(-10.0, Math.min(10.0, x0));
					double expected = Math.sqrt(prevBar) * x0 + Math.sqrt(1.0 - prevBar) * eps;
					assertEquals(prediction + " t=" + t + " tPrev=" + tPrev + " i=" + i,
							expected, result.toDouble(i));
				}

				result.destroy();
			}
		}
	}

	/**
	 * Tests a stochastic DDIM update in which every element has its own timesteps against the
	 * update computed here from the published formulas: half of the sample steps from 501 to 481
	 * and half takes the final step from 21, with
	 * {@code sigma = eta * sqrt((1 - alphaBar[tPrev]) / (1 - alphaBar[t])) * sqrt(1 - alphaBar[t] / alphaBar[tPrev])}
	 * scaling the added noise and reducing the noise direction to {@code sqrt(1 - alphaBar[tPrev] - sigma^2)}.
	 * At the final step {@code sigma} is zero, so no noise is added there.
	 */
	@Test(timeout = 120000)
	public void ddimStepPerElementTimesteps() {
		int steps = 1000;
		double eta = 0.5;
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(
				steps, BetaSchedule.SCALED_LINEAR, 0.00085, 0.012, new Random(1));
		double[] alphaBar = referenceAlphaCumprod(
				referenceBetas(BetaSchedule.SCALED_LINEAR, steps, 0.00085, 0.012));

		int size = 8;
		Random random = new Random(11);
		PackedCollection x = new PackedCollection(shape(size)).randnFill(random);
		PackedCollection output = new PackedCollection(shape(size)).randnFill(random);
		PackedCollection noise = new PackedCollection(shape(size)).randnFill(random);
		int[] t = { 501, 501, 501, 501, 21, 21, 21, 21 };
		int[] tPrev = { 481, 481, 481, 481, -1, -1, -1, -1 };

		PackedCollection result = scheduler.stepDDIM(cp(x), cp(output),
				c(shape(size), 501, 501, 501, 501, 21, 21, 21, 21),
				c(shape(size), 481, 481, 481, 481, -1, -1, -1, -1),
				eta, cp(noise), PredictionType.EPSILON).evaluate();

		for (int i = 0; i < size; i++) {
			double a = Math.sqrt(alphaBar[t[i]]);
			double b = Math.sqrt(1.0 - alphaBar[t[i]]);
			double prevBar = tPrev[i] >= 0 ? alphaBar[tPrev[i]] : 1.0;
			double sigma = eta * Math.sqrt((1.0 - prevBar) / (1.0 - alphaBar[t[i]]))
					* Math.sqrt(1.0 - alphaBar[t[i]] / prevBar);

			double eps = output.toDouble(i);
			double x0 = Math.max(-10.0, Math.min(10.0, (x.toDouble(i) - b * eps) / a));
			double expected = Math.sqrt(prevBar) * x0 + Math.sqrt(1.0 - prevBar - sigma * sigma) * eps
					+ sigma * noise.toDouble(i);
			assertEquals("element " + i + " t=" + t[i] + " tPrev=" + tPrev[i], expected, result.toDouble(i));
		}

		result.destroy();
	}

	/**
	 * Tests the DDPM step against the posterior of Ho et al. (equations 6 and 7) computed here:
	 * with {@code beta = 1 - alpha[t]} and {@code alphaBar[-1] = 1}, the mean is
	 * {@code sqrt(alphaBar[t-1]) * beta / (1 - alphaBar[t]) * clip(x0) + sqrt(alpha[t]) * (1 - alphaBar[t-1]) / (1 - alphaBar[t]) * x}
	 * and the variance {@code beta * (1 - alphaBar[t-1]) / (1 - alphaBar[t])}. The first timestep has no
	 * variance, so the noise given to it must have no effect, and without noise every step is the mean.
	 */
	@Test(timeout = 120000)
	public void ddpmStepReference() {
		int steps = 1000;
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(
				steps, BetaSchedule.SCALED_LINEAR, 0.00085, 0.012, new Random(1));
		double[] betas = referenceBetas(BetaSchedule.SCALED_LINEAR, steps, 0.00085, 0.012);
		double[] alphaBar = referenceAlphaCumprod(betas);

		int size = 8;
		Random random = new Random(13);
		PackedCollection x = new PackedCollection(shape(size)).randnFill(random);
		PackedCollection output = new PackedCollection(shape(size)).randnFill(random);
		PackedCollection noise = new PackedCollection(shape(size)).randnFill(random);

		for (int t : new int[] { 501, 1, 0 }) {
			double prevBar = t > 0 ? alphaBar[t - 1] : 1.0;
			double variance = 1.0 - alphaBar[t];
			double cleanCoef = Math.sqrt(prevBar) * betas[t] / variance;
			double sampleCoef = Math.sqrt(1.0 - betas[t]) * (1.0 - prevBar) / variance;
			double deviation = Math.sqrt(betas[t] * (1.0 - prevBar) / variance);

			PackedCollection stochastic = scheduler.step(cp(x), cp(output), c(t), cp(noise)).evaluate();
			PackedCollection mean = scheduler.step(cp(x), cp(output), c(t), null).evaluate();

			for (int i = 0; i < size; i++) {
				double x0 = (x.toDouble(i) - Math.sqrt(variance) * output.toDouble(i)) / Math.sqrt(alphaBar[t]);
				double expected = cleanCoef * Math.max(-10.0, Math.min(10.0, x0)) + sampleCoef * x.toDouble(i);
				Assert.assertEquals("mean t=" + t + " i=" + i, expected, mean.toDouble(i), 1e-3);
				Assert.assertEquals("stochastic t=" + t + " i=" + i,
						expected + deviation * noise.toDouble(i), stochastic.toDouble(i), 1e-3);
			}
		}
	}

	/** Sampled timesteps are in {@code [0, numSteps)}, and over enough draws every one occurs. */
	@Test(timeout = 120000)
	public void sampledTimestepsCoverTheSchedule() {
		int steps = 4;
		boolean[] drawn = new boolean[steps];
		DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(steps, new Random(5));

		for (int i = 0; i < 100; i++) {
			int t = scheduler.sampleTimestep();
			Assert.assertTrue("Timestep " + t + " is out of range", t >= 0 && t < steps);
			drawn[t] = true;
		}

		for (int i = 0; i < steps; i++) {
			Assert.assertTrue("Timestep " + i + " was never drawn", drawn[i]);
		}
	}
}
