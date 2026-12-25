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
 * scaled-linear beta schedules (see {@link BetaSchedule}). The scheduler handles adding noise during training and denoising during
 * inference (sampling).</p>
 *
 * <p>All operations use the Producer pattern for GPU-accelerated computation.
 * Schedule values are stored as {@link PackedCollection} objects and computed
 * using hardware acceleration.</p>
 *
 * <h2>Training Usage</h2>
 * <pre>{@code
 * DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(1000);
 *
 * // For each training step
 * int t = scheduler.sampleTimestep();
 * PackedCollection noise = scheduler.sampleNoiseLike(latent).evaluate();
 * PackedCollection noisyLatent = scheduler.addNoise(latent, noise, t).evaluate();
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
 *     PackedCollection noise = (t > 0) ? scheduler.sampleNoiseLike(x).evaluate() : null;
 *     x = scheduler.step(x, predictedNoise, t, noise).evaluate();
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

	/** Per-step alpha values derived from the cosine schedule. */
	private final PackedCollection alphas;

	/** Cumulative product of alphas, representing signal retention at each timestep. */
	private final PackedCollection alphasCumprod;

	/** Precomputed square root of {@link #alphasCumprod} for efficient forward diffusion. */
	private final PackedCollection sqrtAlphasCumprod;

	/** Precomputed square root of {@code (1 - alphasCumprod)} for efficient forward diffusion. */
	private final PackedCollection sqrtOneMinusAlphasCumprod;

	/**
	 * Creates a noise scheduler with cosine schedule.
	 *
	 * @param numSteps Number of diffusion timesteps (typically 1000)
	 */
	public DiffusionNoiseScheduler(int numSteps) {
		this(numSteps, new Random());
	}

	/**
	 * Creates a noise scheduler with specified random generator.
	 *
	 * <p>The cosine schedule is computed on the device from the timestep indices:
	 * with progress p(t) = (t + 1) / numSteps and offset s = 0.008 (avoiding the
	 * singularity at t = 0), alphas_cumprod[t] = cos((p(t) + s) / (1 + s) * pi/2)^2
	 * clipped to [0.0001, 0.9999]. The square roots follow directly, and
	 * alpha[t] = alphas_cumprod[t] / alphas_cumprod[t - 1] with alpha[0] equal to
	 * alphas_cumprod[0] (expressed by dividing against the schedule shifted one
	 * position with a leading one).</p>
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
	 * {@link BetaSchedule#COSINE} ignores the start and end values and builds the schedule
	 * described at {@link #DiffusionNoiseScheduler(int, Random)}.</p>
	 *
	 * @param numSteps Number of diffusion timesteps
	 * @param schedule The beta schedule
	 * @param betaStart The beta of the first timestep (unused for the cosine schedule)
	 * @param betaEnd The beta of the last timestep (unused for the cosine schedule)
	 * @param random Random number generator
	 * @throws IllegalArgumentException if a beta schedule's start or end is outside {@code [0, 1)}
	 */
	public DiffusionNoiseScheduler(int numSteps, BetaSchedule schedule,
								   double betaStart, double betaEnd, Random random) {
		this.numSteps = numSteps;
		this.random = random;

		this.alphasCumprod = new PackedCollection(numSteps);
		this.alphas = new PackedCollection(numSteps);
		this.sqrtAlphasCumprod = new PackedCollection(numSteps);
		this.sqrtOneMinusAlphasCumprod = new PackedCollection(numSteps);

		schedule.alphasCumprod(numSteps, betaStart, betaEnd).into(alphasCumprod).evaluate();
		schedule.alphas(numSteps, betaStart, betaEnd).into(alphas).evaluate();

		sqrt(cp(alphasCumprod)).into(sqrtAlphasCumprod).evaluate();
		sqrt(c(1.0).subtract(cp(alphasCumprod))).into(sqrtOneMinusAlphasCumprod).evaluate();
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
	 * @param t Timestep
	 * @return Producer for the noisy sample at timestep t
	 */
	public CollectionProducer addNoise(PackedCollection x0, PackedCollection noise, int t) {
		double sqrtAlpha = sqrtAlphasCumprod.toDouble(t);
		double sqrtOneMinusAlpha = sqrtOneMinusAlphasCumprod.toDouble(t);

		// GPU-accelerated: x_t = sqrt(alpha) * x_0 + sqrt(1-alpha) * noise
		return cp(x0).multiply(sqrtAlpha).add(cp(noise).multiply(sqrtOneMinusAlpha));
	}

	/**
	 * Performs one reverse diffusion step (DDPM sampling).
	 *
	 * <p>Given x_t and predicted noise, computes x_{t-1}.</p>
	 *
	 * <p>Returns a {@link CollectionProducer} for GPU-accelerated computation.
	 * Caller decides when to materialize with {@code .evaluate()}.</p>
	 *
	 * @param xt Current noisy sample
	 * @param predictedNoise Model's noise prediction
	 * @param t Current timestep
	 * @param noise Pre-sampled noise for stochastic step (may be null for t=0)
	 * @return Producer for the denoised sample at timestep t-1
	 */
	public CollectionProducer step(PackedCollection xt, PackedCollection predictedNoise,
								   int t, PackedCollection noise) {
		double alpha = alphas.toDouble(t);
		double alphaBar = alphasCumprod.toDouble(t);
		double alphaBarPrev = t > 0 ? alphasCumprod.toDouble(t - 1) : 1.0;

		double sqrtAlphaBar = sqrtAlphasCumprod.toDouble(t);
		double sqrtOneMinusAlphaBar = sqrtOneMinusAlphasCumprod.toDouble(t);

		// Posterior variance
		double betaT = 1.0 - alpha;
		double posteriorVariance = betaT * (1.0 - alphaBarPrev) / (1.0 - alphaBar);

		// Posterior mean coefficient for x0
		double coef1 = Math.sqrt(alphaBarPrev) * betaT / (1.0 - alphaBar);
		// Posterior mean coefficient for xt
		double coef2 = Math.sqrt(alpha) * (1.0 - alphaBarPrev) / (1.0 - alphaBar);

		// GPU-accelerated computation:
		// x0_pred = (xt - sqrt(1-alpha_bar) * noise) / sqrt(alpha_bar)
		CollectionProducer x0Pred = cp(xt).subtract(cp(predictedNoise).multiply(sqrtOneMinusAlphaBar))
				.divide(sqrtAlphaBar);

		// Clip x0 prediction to [-10, 10]
		CollectionProducer x0Clamped = min(max(x0Pred, c(-10.0)), c(10.0));

		// mean = coef1 * x0_pred + coef2 * xt
		CollectionProducer mean = x0Clamped.multiply(coef1).add(cp(xt).multiply(coef2));

		// Add noise (except at t=0)
		if (t > 0 && noise != null) {
			double noiseScale = Math.sqrt(posteriorVariance);
			return mean.add(cp(noise).multiply(noiseScale));
		} else {
			return mean;
		}
	}

	/**
	 * Performs DDIM deterministic sampling step.
	 *
	 * <p>DDIM allows faster sampling with fewer steps while maintaining quality.</p>
	 *
	 * <p>Returns a {@link CollectionProducer} for GPU-accelerated computation.
	 * Caller decides when to materialize with {@code .evaluate()}.</p>
	 *
	 * @param xt Current noisy sample
	 * @param predictedNoise Model's noise prediction
	 * @param t Current timestep
	 * @param tPrev Previous timestep (can skip steps)
	 * @param eta DDIM stochasticity parameter (0 = deterministic, 1 = DDPM)
	 * @param noise Pre-sampled noise for stochastic step (may be null for deterministic)
	 * @return Producer for the denoised sample
	 */
	public CollectionProducer stepDDIM(PackedCollection xt, PackedCollection predictedNoise,
									   int t, int tPrev, double eta, PackedCollection noise) {
		return stepDDIM(xt, predictedNoise, t, tPrev, eta, noise, PredictionType.EPSILON);
	}

	/**
	 * Performs a DDIM sampling step for a model of the given {@link PredictionType}.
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
	 * {@code sigma = eta * sqrt((1 - alphaBar[tPrev]) / (1 - alphaBar[t])) * sqrt(1 - alphaBar[t] / alphaBar[tPrev])}.</p>
	 *
	 * @param xt Current noisy sample
	 * @param modelOutput The model's prediction, interpreted according to {@code prediction}
	 * @param t Current timestep
	 * @param tPrev Previous timestep (can skip steps), or a negative value for the final step
	 * @param eta DDIM stochasticity parameter (0 = deterministic, 1 = DDPM)
	 * @param noise Pre-sampled noise for stochastic step (may be null for deterministic)
	 * @param prediction What the model output represents
	 * @return Producer for the denoised sample
	 */
	public CollectionProducer stepDDIM(PackedCollection xt, PackedCollection modelOutput,
									   int t, int tPrev, double eta, PackedCollection noise,
									   PredictionType prediction) {
		double alphaBar = alphasCumprod.toDouble(t);
		double alphaBarPrev = tPrev >= 0 ? alphasCumprod.toDouble(tPrev) : 1.0;

		double sqrtAlphaBar = sqrtAlphasCumprod.toDouble(t);
		double sqrtOneMinusAlphaBar = sqrtOneMinusAlphasCumprod.toDouble(t);

		// Compute sigma for optional stochasticity
		double sigma = eta * Math.sqrt((1.0 - alphaBarPrev) / (1.0 - alphaBar))
				* Math.sqrt(1.0 - alphaBar / alphaBarPrev);

		double sqrtAlphaBarPrev = Math.sqrt(alphaBarPrev);
		double directionCoef = Math.sqrt(1.0 - alphaBarPrev - sigma * sigma);

		CollectionProducer x0Pred = prediction.cleanSample(xt, modelOutput, sqrtAlphaBar, sqrtOneMinusAlphaBar);
		CollectionProducer epsPred = prediction.noise(xt, modelOutput, sqrtAlphaBar, sqrtOneMinusAlphaBar);

		CollectionProducer x0Clamped = min(max(x0Pred, c(-10.0)), c(10.0));
		CollectionProducer result = x0Clamped.multiply(sqrtAlphaBarPrev).add(epsPred.multiply(directionCoef));

		// Add noise if eta > 0
		if (eta > 0 && tPrev >= 0 && noise != null) {
			result = result.add(cp(noise).multiply(sigma));
		}

		return result;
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
	 * Gets the cumulative alpha (alpha_bar) at timestep t.
	 *
	 * @param t Timestep
	 * @return Alpha cumulative product at t
	 */
	public double getAlphaCumprod(int t) {
		return alphasCumprod.toDouble(t);
	}

	/**
	 * Gets the per-step alpha at timestep t: the ratio of consecutive cumulative
	 * alphas, with alpha at step zero equal to the first cumulative alpha.
	 *
	 * @param t Timestep
	 * @return Alpha at t
	 */
	public double getAlpha(int t) {
		return alphas.toDouble(t);
	}

	/**
	 * Creates timestep indices for DDIM sampling with fewer steps, evenly spaced from
	 * the last (highest-noise) training timestep down to zero. A single inference step
	 * samples at the highest-noise timestep alone, since sampling must begin from pure
	 * noise.
	 *
	 * @param numInferenceSteps Number of steps for inference (e.g., 50); at least one
	 * @return Array of timestep indices, in descending order
	 * @throws IllegalArgumentException if {@code numInferenceSteps} is less than one
	 */
	public int[] getDDIMTimesteps(int numInferenceSteps) {
		return getDDIMTimesteps(numInferenceSteps, TimestepSpacing.LINSPACE, 0);
	}

	/**
	 * Creates timestep indices for DDIM sampling with the given spacing, each shifted by
	 * {@code stepsOffset}, in descending order. {@link TimestepSpacing#LINSPACE} is the schedule
	 * {@link #getDDIMTimesteps(int)} returns; {@link TimestepSpacing#LEADING} with an offset of one
	 * is the schedule of the latent diffusion family.
	 *
	 * @param numInferenceSteps Number of steps for inference; at least one and at most the number
	 *                          of training timesteps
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
