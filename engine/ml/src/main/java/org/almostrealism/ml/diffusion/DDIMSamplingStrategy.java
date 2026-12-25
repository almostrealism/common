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

import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * DDIM (Denoising Diffusion Implicit Models) sampling strategy.
 *
 * <p>DDIM provides deterministic or semi-stochastic sampling that can be
 * faster than DDPM while maintaining quality.
 *
 * <p>The strategy is configured with what the model predicts ({@link PredictionType}) and how the
 * inference timesteps are spread over the training timesteps ({@link TimestepSpacing}, plus a
 * steps offset). The defaults, epsilon prediction over the {@link TimestepSpacing#LINSPACE}
 * timesteps, are those of {@link #DDIMSamplingStrategy(DiffusionNoiseScheduler)}.</p>
 *
 * <p><b>GPU-First Design:</b> Methods return {@link CollectionProducer} to allow
 * composition into GPU computation graphs. See {@link SamplingStrategy} for details.</p>
 *
 * @see SamplingStrategy
 * @see DiffusionNoiseScheduler
 * @author Michael Murray
 */
public class DDIMSamplingStrategy implements SamplingStrategy, CodeFeatures {

	/** Noise scheduler that provides alpha values and DDIM timestep conversion. */
	private final DiffusionNoiseScheduler scheduler;

	/** Stochasticity parameter: 0 produces fully deterministic DDIM; 1 reproduces DDPM. */
	private final double eta;

	/** What the model output represents. */
	private final PredictionType prediction;

	/** How the inference timesteps are spread over the training timesteps. */
	private final TimestepSpacing spacing;

	/** Added to every inference timestep. */
	private final int stepsOffset;

	/**
	 * Creates a DDIM strategy with deterministic sampling (eta = 0).
	 *
	 * @param scheduler Noise scheduler for alpha values
	 */
	public DDIMSamplingStrategy(DiffusionNoiseScheduler scheduler) {
		this(scheduler, 0.0);
	}

	/**
	 * Creates a DDIM strategy with configurable stochasticity.
	 *
	 * @param scheduler Noise scheduler for alpha values
	 * @param eta Stochasticity parameter (0 = deterministic, 1 = DDPM)
	 */
	public DDIMSamplingStrategy(DiffusionNoiseScheduler scheduler, double eta) {
		this(scheduler, eta, PredictionType.EPSILON, TimestepSpacing.LINSPACE, 0);
	}

	/**
	 * Creates a DDIM strategy for a model of the given prediction type, sampling the given
	 * timestep spacing.
	 *
	 * @param scheduler Noise scheduler for alpha values
	 * @param eta Stochasticity parameter (0 = deterministic, 1 = DDPM)
	 * @param prediction What the model output represents
	 * @param spacing How the inference timesteps are spread over the training timesteps
	 * @param stepsOffset Added to every inference timestep (one for the latent diffusion family)
	 */
	public DDIMSamplingStrategy(DiffusionNoiseScheduler scheduler, double eta,
								PredictionType prediction, TimestepSpacing spacing, int stepsOffset) {
		this.scheduler = scheduler;
		this.eta = eta;
		this.prediction = prediction;
		this.spacing = spacing;
		this.stepsOffset = stepsOffset;
	}

	@Override
	public double[] getTimesteps(int numSteps, int numInferenceSteps) {
		// Return timesteps as normalized values [0, 1]
		int[] intTimesteps = scheduler.getDDIMTimesteps(numInferenceSteps, spacing, stepsOffset);
		double[] timesteps = new double[intTimesteps.length + 1];
		for (int i = 0; i < intTimesteps.length; i++) {
			timesteps[i] = (double) intTimesteps[i] / numSteps;
		}
		timesteps[intTimesteps.length] = -1.0 / numSteps; // Final step indicator
		return timesteps;
	}

	/**
	 * The DDIM step between the training timesteps the normalized times stand for, each rounded
	 * to the nearest index on the device; the final-step indicator of {@link #getTimesteps(int, int)}
	 * rounds to a negative index.
	 */
	@Override
	public CollectionProducer step(CollectionProducer x, CollectionProducer modelOutput,
								   CollectionProducer t, CollectionProducer tPrev, CollectionProducer noise) {
		return scheduler.stepDDIM(x, modelOutput, timestepIndex(t), timestepIndex(tPrev), eta, noise, prediction);
	}

	/**
	 * The training timestep index a normalized time stands for: the time times the number of
	 * training timesteps, rounded to the nearest integer.
	 *
	 * @param t the normalized times
	 * @return a producer of the indices, in the shape of {@code t}
	 */
	private CollectionProducer timestepIndex(CollectionProducer t) {
		return floor(t.multiply(c((double) scheduler.getNumSteps())).add(c(0.5)));
	}

	/** DDIM injects noise only when it is stochastic (eta greater than zero). */
	@Override
	public boolean usesNoise() {
		return eta > 0;
	}

	@Override
	public CollectionProducer addNoise(PackedCollection cleanSample, double t, PackedCollection noise) {
		return scheduler.addNoise(cleanSample, noise, timestepIndex(c(t)));
	}

	/**
	 * Returns the eta (stochasticity) parameter.
	 *
	 * @return Eta value (0 = deterministic, 1 = DDPM)
	 */
	public double getEta() {
		return eta;
	}

	/**
	 * Returns what the model output is interpreted as.
	 *
	 * @return The prediction type
	 */
	public PredictionType getPrediction() {
		return prediction;
	}
}
