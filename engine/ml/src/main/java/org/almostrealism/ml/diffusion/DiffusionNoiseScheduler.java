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
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.Random;

/**
 * Noise scheduler for diffusion model training and sampling.
 *
 * <p>Implements the cosine noise schedule of improved diffusion models, and the linear and
 * scaled-linear beta schedules (see {@link BetaSchedule}). The scheduler handles adding noise
 * during training and denoising during inference (sampling).</p>
 *
 * <p>All operations use the Producer pattern for GPU-accelerated computation. The schedule
 * values are producers of the {@link BetaSchedule}, composed into every computation that reads
 * them; nothing is realized when the scheduler is built.</p>
 *
 * <p>Timesteps are producers. A timestep that changes from call to call is held in a collection, as
 * below: it is then an argument of the kernel, and one kernel serves every timestep. A constant
 * is part of the kernel, so each distinct one compiles a kernel of its own.</p>
 *
 * <h2>Training Usage</h2>
 * <pre>{@code
 * DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(1000);
 *
 * // For each training step
 * int step = scheduler.sampleTimestep();
 * PackedCollection t = PackedCollection.of(step);
 * PackedCollection noise = scheduler.sampleNoiseLike(latent).evaluate();
 * PackedCollection noisyLatent = scheduler.addNoise(
 *         scheduler.cp(latent), scheduler.cp(noise), scheduler.cp(t)).evaluate();
 *
 * // Model predicts the noise
 * PackedCollection predictedNoise = model.forward(noisyLatent, timestep);
 *
 * // Loss = MSE(predictedNoise, noise)
 * }</pre>
 *
 * <h2>Sampling (Inference)</h2>
 * <pre>{@code
 * // Start from pure noise
 * PackedCollection x = scheduler.sampleNoise(shape).evaluate();
 *
 * // Iteratively denoise (but prefer DiffusionSampler over manual loops)
 * for (int t = scheduler.getNumSteps() - 1; t >= 0; t--) {
 *     PackedCollection predictedNoise = model.forward(x, t);
 *     PackedCollection noise = scheduler.sampleNoiseLike(x).evaluate();
 *     x = scheduler.step(scheduler.cp(x), scheduler.cp(predictedNoise),
 *             scheduler.cp(PackedCollection.of(t)), scheduler.cp(noise)).evaluate();
 * }
 * }</pre>
 *
 * @see DiffusionSampler
 * @author Michael Murray
 */
public class DiffusionNoiseScheduler implements CodeFeatures {

	/** Total number of diffusion timesteps. */
	private final int numSteps;

	/** Random number generator used for noise sampling and timestep selection. */
	private final Random random;

	/** The schedule the alphas were computed from. */
	private final BetaSchedule schedule;

	/** Per-step alpha values derived from the beta schedule. */
	private final CollectionProducer alphas;

	/** Cumulative product of alphas, representing signal retention at each timestep. */
	private final CollectionProducer alphasCumprod;

	/**
	 * Creates a noise scheduler with cosine schedule.
	 *
	 * @param numSteps Number of diffusion timesteps (typically 1000)
	 */
	public DiffusionNoiseScheduler(int numSteps) {
		this(numSteps, new Random());
	}

	/**
	 * Creates a noise scheduler with the {@link BetaSchedule#COSINE cosine schedule} and the
	 * specified random generator.
	 *
	 * @param numSteps Number of diffusion timesteps
	 * @param random Random number generator
	 */
	public DiffusionNoiseScheduler(int numSteps, Random random) {
		this(numSteps, BetaSchedule.COSINE, 0.0, 0.0, random);
	}

	/**
	 * Creates a noise scheduler from a named beta schedule.
	 *
	 * <p>For {@link BetaSchedule#LINEAR} the betas are
	 * {@code beta[t] = betaStart + t * (betaEnd - betaStart) / (N - 1)}; for
	 * {@link BetaSchedule#SCALED_LINEAR} they are the squares of the same interpolation between
	 * {@code sqrt(betaStart)} and {@code sqrt(betaEnd)}. Either way {@code alpha[t] = 1 - beta[t]}
	 * and {@code alphas_cumprod} is their cumulative product, all computed on the device.
	 * {@link BetaSchedule#COSINE} ignores the start and end values.</p>
	 *
	 * @param numSteps Number of diffusion timesteps
	 * @param schedule The beta schedule
	 * @param betaStart The beta of the first timestep (unused for the cosine schedule)
	 * @param betaEnd The beta of the last timestep (unused for the cosine schedule)
	 * @param random Random number generator
	 * @throws IllegalArgumentException if a beta schedule's start or end is outside {@code (0, 1)}
	 */
	public DiffusionNoiseScheduler(int numSteps, BetaSchedule schedule,
								   double betaStart, double betaEnd, Random random) {
		this.numSteps = numSteps;
		this.random = random;
		this.schedule = schedule;

		this.alphasCumprod = schedule.alphasCumprod(numSteps, betaStart, betaEnd);
		this.alphas = schedule.alphas(numSteps, betaStart, betaEnd);
	}

	/**
	 * Samples a random timestep for training.
	 *
	 * @return Random timestep in [0, numSteps)
	 */
	public int sampleTimestep() {
		return random.nextInt(numSteps);
	}

	/**
	 * Returns a Producer for Gaussian noise matching the given shape.
	 *
	 * <p>Returns a {@link CollectionProducer} for GPU-accelerated computation.
	 * Call {@code .evaluate()} to materialize the noise values.</p>
	 *
	 * @param shape Shape of the noise tensor
	 * @return Producer for noise tensor with standard normal values
	 */
	public CollectionProducer sampleNoise(TraversalPolicy shape) {
		return randn(shape, random);
	}

	/**
	 * Returns a Producer for Gaussian noise matching another collection's shape.
	 *
	 * <p>Returns a {@link CollectionProducer} for GPU-accelerated computation.
	 * Call {@code .evaluate()} to materialize the noise values.</p>
	 *
	 * @param like Collection to match shape
	 * @return Producer for noise tensor with standard normal values
	 */
	public CollectionProducer sampleNoiseLike(PackedCollection like) {
		return randn(like.getShape(), random);
	}

	/**
	 * Adds noise to a clean sample at the given timestep.
	 *
	 * <p>Implements the forward diffusion process:
	 * x_t = sqrt(alpha_bar_t) * x_0 + sqrt(1 - alpha_bar_t) * noise</p>
	 *
	 * <p>Returns a {@link CollectionProducer} for GPU-accelerated computation.
	 * Caller decides when to materialize with {@code .evaluate()}.</p>
	 *
	 * @param x0 Clean sample
	 * @param noise Gaussian noise (same shape as x0)
	 * @param t Timestep index, one value for the whole sample or one per element of it; the
	 *          schedule values are looked up from it on the device, where an index beyond either end
	 *          of the schedule reads the value at that end
	 * @return Producer for the noisy sample at timestep t
	 */
	public CollectionProducer addNoise(CollectionProducer x0, CollectionProducer noise, CollectionProducer t) {
		CollectionProducer alphaBar = scheduleAt(alphasCumprod, t);
		return x0.multiply(sqrt(alphaBar)).add(noise.multiply(sqrt(c(1.0).subtract(alphaBar))));
	}

	/**
	 * The estimate of the clean sample that a model output of the given {@link PredictionType}
	 * implies at the given timestep. It is not bounded, unlike the estimate {@link #step} and
	 * {@link #stepDDIM} denoise with.
	 *
	 * @param xt Current noisy sample
	 * @param modelOutput The model's prediction, interpreted according to {@code prediction}
	 * @param t Current timestep index, one value for the whole sample or one per element of it
	 * @param prediction What the model output represents
	 * @return Producer for the clean-sample estimate
	 */
	public CollectionProducer cleanSample(CollectionProducer xt, CollectionProducer modelOutput,
										  CollectionProducer t, PredictionType prediction) {
		CollectionProducer alphaBar = scheduleAt(alphasCumprod, t);
		return prediction.cleanSample(xt, modelOutput, sqrt(alphaBar), sqrt(c(1.0).subtract(alphaBar)));
	}

	/**
	 * Performs one reverse diffusion step (DDPM sampling).
	 *
	 * <p>Given x_t and predicted noise, computes x_{t-1} as the posterior mean, with the
	 * clean-sample estimate bounded to [-10, 10], plus the noise scaled by the square root of the
	 * posterior variance. That variance is zero at timestep zero, so no noise is added there.</p>
	 *
	 * <p>Returns a {@link CollectionProducer} for GPU-accelerated computation.
	 * Caller decides when to materialize with {@code .evaluate()}.</p>
	 *
	 * @param xt Current noisy sample
	 * @param predictedNoise Model's noise prediction
	 * @param t Current timestep index, one value for the whole sample or one per element of it
	 * @param noise Pre-sampled noise for the step, or null to compute the posterior mean alone
	 * @return Producer for the denoised sample at timestep t-1
	 */
	public CollectionProducer step(CollectionProducer xt, CollectionProducer predictedNoise,
								   CollectionProducer t, CollectionProducer noise) {
		CollectionProducer alpha = scheduleAt(alphas, t);
		CollectionProducer alphaBar = scheduleAt(alphasCumprod, t);
		CollectionProducer alphaBarPrev = scheduleAt(schedule.previousAlphasCumprod(alphasCumprod), t);

		CollectionProducer beta = c(1.0).subtract(alpha);
		CollectionProducer variance = c(1.0).subtract(alphaBar);
		CollectionProducer variancePrev = c(1.0).subtract(alphaBarPrev);

		// Posterior mean coefficients for x0 and xt
		CollectionProducer coef1 = sqrt(alphaBarPrev).multiply(beta).divide(variance);
		CollectionProducer coef2 = sqrt(alpha).multiply(variancePrev).divide(variance);

		CollectionProducer x0Clamped = bound(cleanSample(xt, predictedNoise, t, PredictionType.EPSILON), -10.0, 10.0);
		CollectionProducer mean = x0Clamped.multiply(coef1).add(xt.multiply(coef2));

		if (noise == null) return mean;

		CollectionProducer posteriorVariance = beta.multiply(variancePrev).divide(variance);
		return mean.add(noise.multiply(sqrt(posteriorVariance)));
	}

	/**
	 * Performs a DDIM sampling step for a model of the given {@link PredictionType}
	 * ({@link PredictionType#EPSILON} for a model that predicts the noise). DDIM allows faster
	 * sampling with fewer steps while maintaining quality.
	 *
	 * <p>The model output is first converted to a clean-sample estimate {@code x0} and a noise
	 * estimate {@code eps}, with {@code a = sqrt(alphaBar[t])} and {@code b = sqrt(1 - alphaBar[t])}:</p>
	 * <ul>
	 *   <li>epsilon: {@code eps = output}, {@code x0 = (xt - b * eps) / a}</li>
	 *   <li>sample: {@code x0 = output}, {@code eps = (xt - a * x0) / b}</li>
	 *   <li>velocity: {@code x0 = a * xt - b * output}, {@code eps = a * output + b * xt}</li>
	 * </ul>
	 * <p>The update is then the DDIM step of Song et al. (equation 12):
	 * {@code sqrt(alphaBar[tPrev]) * clip(x0) + sqrt(1 - alphaBar[tPrev] - sigma^2) * eps + sigma * noise},
	 * where {@code clip} bounds the clean-sample estimate to [-10, 10], {@code alphaBar[tPrev]} is one
	 * for a negative {@code tPrev} (the final step), and
	 * {@code sigma = eta * sqrt((1 - alphaBar[tPrev]) / (1 - alphaBar[t])) * sqrt(1 - alphaBar[t] / alphaBar[tPrev])},
	 * which is zero at the final step, so no noise is added there.</p>
	 *
	 * <p>The variance {@code 1 - alphaBar[tPrev]} is the sum of the part a DDPM step renews,
	 * {@code n = (1 - alphaBar[tPrev]) * (1 - r) / (1 - alphaBar[t])} with {@code r = alphaBar[t] / alphaBar[tPrev]},
	 * and the part it retains, {@code k = (1 - alphaBar[tPrev])^2 * r / (1 - alphaBar[t])}. So
	 * {@code sigma^2 = eta^2 * n} and the coefficient of {@code eps} is {@code sqrt(k + (1 - eta^2) * n)}.
	 * It is computed in that form because every term is nonnegative for {@code eta} of at most one:
	 * the difference {@code 1 - alphaBar[tPrev] - sigma^2} nearly cancels on a long jump, where single
	 * precision can round it below zero.</p>
	 *
	 * <p>Where {@code t} equals {@code tPrev} there is no step to make, and the sample is returned
	 * unchanged: the update would otherwise clip the clean-sample estimate of an element that is
	 * waiting at its timestep, and denoise once more an element that is already past the final step
	 * (both timesteps negative).</p>
	 *
	 * <p>The timesteps are producers, of one value for the whole sample or of one value per
	 * element of it, and the schedule values are looked up from them on the device, so a step
	 * in which every element has its own timestep is the same computation as one in which all
	 * share a timestep. {@code alphaBar[tPrev]} is read as entry {@code tPrev + 1} of
	 * {@link BetaSchedule#previousAlphasCumprod}, whose entry zero is the one of the final step.</p>
	 *
	 * @param xt Current noisy sample
	 * @param modelOutput The model's prediction, interpreted according to {@code prediction}
	 * @param t Current timestep index
	 * @param tPrev Previous timestep index (can skip steps), or a negative value for the final
	 *              step; in the shape of {@code t}
	 * @param eta DDIM stochasticity parameter (0 = deterministic, 1 = DDPM), at most one
	 * @param noise Pre-sampled noise for the stochastic term; required when {@code eta} is positive,
	 *              and unused (may be null) when it is not
	 * @param prediction What the model output represents
	 * @return Producer for the denoised sample
	 * @throws IllegalArgumentException if {@code eta} is positive and no noise is given, or is more
	 *         than one, where {@code sigma^2} exceeds the variance there is to divide
	 */
	public CollectionProducer stepDDIM(CollectionProducer xt, CollectionProducer modelOutput,
									   CollectionProducer t, CollectionProducer tPrev, double eta,
									   CollectionProducer noise, PredictionType prediction) {
		if (!(eta <= 1.0)) {
			throw new IllegalArgumentException("The DDIM eta must be at most 1, was " + eta);
		}

		if (eta > 0 && noise == null) {
			throw new IllegalArgumentException("A stochastic DDIM step (eta = " + eta + ") requires noise");
		}

		CollectionProducer alphaBar = scheduleAt(alphasCumprod, t);
		CollectionProducer alphaBarPrev = scheduleAt(
				schedule.previousAlphasCumprod(alphasCumprod), tPrev.add(c(1.0)));

		CollectionProducer x0Clamped = bound(cleanSample(xt, modelOutput, t, prediction), -10.0, 10.0);
		CollectionProducer epsPred = prediction.noise(xt, modelOutput,
				sqrt(alphaBar), sqrt(c(1.0).subtract(alphaBar)));
		CollectionProducer variancePrev = c(1.0).subtract(alphaBarPrev);
		CollectionProducer sigma = null;
		CollectionProducer directionCoef = sqrt(variancePrev);

		if (eta > 0) {
			CollectionProducer variance = c(1.0).subtract(alphaBar);
			CollectionProducer ratio = alphaBar.divide(alphaBarPrev);
			CollectionProducer renewed = variancePrev.multiply(c(1.0).subtract(ratio)).divide(variance);
			CollectionProducer retained = variancePrev.multiply(variancePrev).multiply(ratio).divide(variance);
			sigma = sqrt(renewed).multiply(c(eta));
			directionCoef = sqrt(retained.add(renewed.multiply(c(1.0 - eta * eta))));
		}

		CollectionProducer result = x0Clamped.multiply(sqrt(alphaBarPrev)).add(epsPred.multiply(directionCoef));
		if (sigma != null) {
			result = result.add(noise.multiply(sigma));
		}

		return equals(t, tPrev, xt, result);
	}

	/**
	 * The values of a schedule at the given timestep indices, looked up on the device. The
	 * gather itself does not check its indices, so they are bounded to the schedule here: an index
	 * beyond either end reads the value at that end. A DDIM step looks up such an index only for an
	 * element it leaves unchanged, one already finished or one waiting at the last timestep.
	 *
	 * @param schedule one value per training timestep
	 * @param t the timestep indices
	 * @return a producer of the schedule values, in the shape of {@code t}
	 */
	private CollectionProducer scheduleAt(CollectionProducer schedule, CollectionProducer t) {
		return c(shape(t), schedule, bound(t, 0.0, numSteps - 1));
	}

	/**
	 * Gets the number of diffusion steps.
	 *
	 * @return Number of timesteps
	 */
	public int getNumSteps() {
		return numSteps;
	}

	/**
	 * The cumulative alpha ({@code alpha_bar}) of every training timestep, computed by the
	 * {@link BetaSchedule} when the producer is evaluated.
	 *
	 * @return a producer of the {@link #getNumSteps()} cumulative alphas
	 */
	public CollectionProducer alphasCumprod() {
		return alphasCumprod;
	}

	/**
	 * The per-step alpha of every training timestep: the ratio of consecutive cumulative alphas,
	 * with alpha at step zero equal to the first cumulative alpha.
	 *
	 * @return a producer of the {@link #getNumSteps()} alphas
	 */
	public CollectionProducer alphas() {
		return alphas;
	}

	/**
	 * The fraction of the training timesteps a timestep index stands for, {@code t / numSteps}: the
	 * time a model trained on this schedule is given.
	 *
	 * @param t the timestep indices
	 * @return a producer of the normalized times, in the shape of {@code t}
	 */
	public CollectionProducer normalizedTime(CollectionProducer t) {
		return t.divide(c((double) numSteps));
	}

	/**
	 * The training timestep index a {@link #normalizedTime normalized time} stands for: the time
	 * times the number of training timesteps, rounded to the nearest integer.
	 *
	 * @param time the normalized times
	 * @return a producer of the indices, in the shape of {@code time}
	 */
	public CollectionProducer timestepIndex(CollectionProducer time) {
		return round(time.multiply(c((double) numSteps)));
	}

	/**
	 * Creates timestep indices for DDIM sampling with the given spacing, each shifted by
	 * {@code stepsOffset}, in descending order. {@link TimestepSpacing#LINSPACE} with no offset
	 * spaces the steps evenly from the last (highest-noise) training timestep down to zero, and a
	 * single inference step samples at the highest-noise timestep alone, since sampling must begin
	 * from pure noise; {@link TimestepSpacing#LEADING} with an offset of one is the schedule of the
	 * latent diffusion family.
	 *
	 * @param numInferenceSteps Number of steps for inference; at least one, and for
	 *                          {@link TimestepSpacing#LEADING} and {@link TimestepSpacing#TRAILING}
	 *                          at most the number of training timesteps
	 * @param spacing How the inference steps are spread over the training timesteps
	 * @param stepsOffset Added to every timestep; must not move any timestep outside
	 *                    {@code [0, numSteps - 1]}
	 * @return Array of timestep indices, in descending order
	 * @throws IllegalArgumentException if the step count or offset is out of range
	 */
	public int[] getDDIMTimesteps(int numInferenceSteps, TimestepSpacing spacing, int stepsOffset) {
		int[] timesteps = spacing.timesteps(numSteps, numInferenceSteps);
		for (int i = 0; i < timesteps.length; i++) {
			timesteps[i] += stepsOffset;
			if (timesteps[i] < 0 || timesteps[i] >= numSteps) {
				throw new IllegalArgumentException("Steps offset " + stepsOffset + " moves timestep "
						+ (timesteps[i] - stepsOffset) + " outside the " + numSteps + " training timesteps");
			}
		}

		return timesteps;
	}
}
