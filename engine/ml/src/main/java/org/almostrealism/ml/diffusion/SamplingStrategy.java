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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.Random;

/**
 * Strategy interface for diffusion sampling algorithms.
 *
 * <p>Different sampling strategies implement the reverse diffusion process
 * in different ways, trading off quality, speed, and stochasticity.
 *
 * <p><b>GPU-First Design:</b> Methods return {@link CollectionProducer} instead of
 * {@link PackedCollection} to allow composition into GPU computation graphs. The caller
 * decides when to materialize results with {@code .evaluate()}. This enables:
 * <ul>
 *   <li>Multiple operations to be fused into a single GPU kernel</li>
 *   <li>Better optimization opportunities</li>
 *   <li>Reduced CPU-GPU synchronization overhead</li>
 * </ul>
 *
 * <h2>Available Strategies</h2>
 * <ul>
 *   <li>{@link DDIMSamplingStrategy} - Deterministic/accelerated DDIM sampling</li>
 *   <li>{@link org.almostrealism.ml.audio.PingPongSamplingStrategy} - Ping-pong (rectified flow) sampling</li>
 * </ul>
 *
 * @see DiffusionSampler
 * @author Michael Murray
 */
public interface SamplingStrategy {

	/**
	 * Returns the timestep schedule for this strategy.
	 *
	 * @param numSteps Total number of diffusion steps
	 * @param numInferenceSteps Number of inference steps (may be fewer than numSteps)
	 * @return Array of timestep values for each inference step
	 */
	double[] getTimesteps(int numSteps, int numInferenceSteps);

	/**
	 * Returns the timestep schedule for a latent of a particular sequence length.
	 *
	 * <p>Strategies whose schedule is warped by a length-dependent
	 * {@link org.almostrealism.ml.audio.DistributionShift} override this method; the default ignores the length and delegates to
	 * {@link #getTimesteps(int, int)}.</p>
	 *
	 * @param numSteps Total number of diffusion steps
	 * @param numInferenceSteps Number of inference steps (may be fewer than numSteps)
	 * @param sequenceLength Length of the latent sequence being sampled
	 * @return Array of timestep values for each inference step
	 */
	default double[] getTimesteps(int numSteps, int numInferenceSteps, int sequenceLength) {
		return getTimesteps(numSteps, numInferenceSteps);
	}

	/**
	 * Performs one sampling step.
	 *
	 * <p>Returns a {@link CollectionProducer} for GPU-accelerated computation.
	 * The caller should call {@code .evaluate()} when materialization is needed.</p>
	 *
	 * @param x Current noisy sample
	 * @param modelOutput Model's prediction (noise or velocity depending on parameterization)
	 * @param t Current timestep value
	 * @param tPrev Next timestep value (lower noise level)
	 * @param noise Pre-sampled noise for stochastic sampling (may be null for deterministic)
	 * @return Producer for the updated sample at timestep tPrev
	 */
	CollectionProducer step(PackedCollection x, PackedCollection modelOutput,
							   double t, double tPrev, PackedCollection noise);

	/**
	 * Performs one sampling step in which every element of the latent has its own time, as in
	 * chunk-wise autoregressive diffusion where each chunk of a sequence is at its own noise level
	 * (see {@link DiffusionSampler#sampleChunked}).
	 *
	 * <p>The times are producers of the latent's shape and stay on the device. With every element
	 * at the same time this is the step of {@link #step(PackedCollection, PackedCollection, double,
	 * double, PackedCollection)}. A strategy whose update is not an element-wise function of the
	 * time (one that looks the time up in a discrete schedule, for example) cannot make this step
	 * and keeps the default, which rejects it.</p>
	 *
	 * @param x Current noisy sample
	 * @param modelOutput Model's prediction
	 * @param t The current time of each element of {@code x}
	 * @param tPrev The next time of each element of {@code x}
	 * @param noise Pre-sampled noise for stochastic sampling (may be null for deterministic)
	 * @return Producer for the updated sample
	 * @throws UnsupportedOperationException if the strategy has no per-element step
	 */
	default CollectionProducer step(PackedCollection x, PackedCollection modelOutput,
									CollectionProducer t, CollectionProducer tPrev,
									PackedCollection noise) {
		throw new UnsupportedOperationException(getClass().getSimpleName()
				+ " cannot step with a time per element");
	}

	/**
	 * Whether {@link #step} consumes the noise it is given. The sampler samples noise for a step
	 * only when the strategy uses it; a deterministic strategy returns false and is passed none.
	 *
	 * @return true if the strategy injects noise
	 */
	default boolean usesNoise() {
		return true;
	}

	/**
	 * Samples initial noise for starting the diffusion process.
	 *
	 * <p>Note: Random number generation is inherently CPU-bound, so this
	 * returns {@link PackedCollection} directly.</p>
	 *
	 * @param shape Shape of the latent tensor
	 * @param random Random number generator
	 * @return Initial noisy sample
	 */
	default PackedCollection sampleInitialNoise(int[] shape, Random random) {
		return new PackedCollection(shape).randnFill(random);
	}

	/**
	 * Adds noise to a clean sample for img2img-style generation.
	 *
	 * <p>Returns a {@link CollectionProducer} for GPU-accelerated computation.</p>
	 *
	 * @param cleanSample The clean sample to add noise to
	 * @param t Target timestep (noise level)
	 * @param noise Pre-sampled noise tensor
	 * @return Producer for the noisy sample at timestep t
	 */
	CollectionProducer addNoise(PackedCollection cleanSample, double t, PackedCollection noise);
}
