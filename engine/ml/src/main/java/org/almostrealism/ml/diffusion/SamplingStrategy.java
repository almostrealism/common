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
import org.almostrealism.collect.CollectionFeatures;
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
 *   <li>{@link FlowMatchingEulerSamplingStrategy} - Deterministic Euler integration of a flow-matching velocity</li>
 *   <li>{@link org.almostrealism.ml.audio.PingPongSamplingStrategy} - Ping-pong (rectified flow) sampling</li>
 * </ul>
 *
 * @see DiffusionSampler
 * @author Michael Murray
 */
public interface SamplingStrategy extends CollectionFeatures {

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
	 * {@link DistributionShift} override this method; the default ignores the length and delegates to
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
	 * Performs one sampling step, from the times {@code t} to the times {@code tPrev}.
	 *
	 * <p>The times are producers and stay on the device. They hold either one value, the time of
	 * the whole latent, or one value per element of the latent, as in chunk-wise autoregressive
	 * diffusion where each chunk of a sequence is at its own noise level (see
	 * {@link DiffusionSampler#sampleChunked}). Both are the same computation: the update is an
	 * element-wise function of the time.</p>
	 *
	 * <p>Every argument is a producer, so a model output that is itself a computation (a guided
	 * combination of two predictions, for example) is composed into the step rather than
	 * realized ahead of it. The caller decides when to evaluate the result.</p>
	 *
	 * @param x Current noisy sample
	 * @param modelOutput Model's prediction (noise or velocity depending on parameterization)
	 * @param t The current time, one value or one per element of {@code x}
	 * @param tPrev The next time (lower noise level), in the shape of {@code t}
	 * @param noise Pre-sampled noise for stochastic sampling, or null for a step that consumes none
	 *              (see {@link #usesNoise(double)})
	 * @return Producer for the updated sample
	 */
	CollectionProducer step(CollectionProducer x, CollectionProducer modelOutput,
							CollectionProducer t, CollectionProducer tPrev, CollectionProducer noise);

	/**
	 * The estimate of the clean sample that a model output implies at the time {@code t}. Only the
	 * strategy knows its process and what its model predicts, so anything that needs the estimate,
	 * such as {@link ClassifierFreeGuidance}, obtains it here instead of assuming a parametrization.
	 *
	 * @param x Current noisy sample
	 * @param modelOutput Model's prediction for {@code x}
	 * @param t The current time, one value or one per element of {@code x}
	 * @return Producer for the clean-sample estimate, in the shape of {@code x}
	 */
	CollectionProducer cleanSample(CollectionProducer x, CollectionProducer modelOutput, CollectionProducer t);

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
	 * Whether a step of the whole latent to the time {@code tPrev} consumes noise. By default a
	 * strategy that uses noise does so only on the way to a time above zero, the noise-free end of
	 * the schedule, and the step that arrives there is given none. A strategy for which zero is not
	 * the noise-free end overrides this.
	 *
	 * @param tPrev the time the step arrives at
	 * @return true if {@link #step} must be given noise for that step
	 */
	default boolean usesNoise(double tPrev) {
		return usesNoise() && tPrev > 0;
	}

	/**
	 * The initial sample the diffusion process starts from: by default standard Gaussian noise of
	 * the latent's shape.
	 *
	 * <p>Like every other method of a strategy, this returns a producer, which the caller evaluates
	 * once, where the sampling run begins. The values are drawn from {@code random} when the producer
	 * is created, as {@link #randn} and {@link #rand} draw them.</p>
	 *
	 * @param shape Shape of the latent tensor
	 * @param random Random number generator
	 * @return Producer of the initial sample
	 */
	default CollectionProducer sampleInitialNoise(int[] shape, Random random) {
		return randn(new TraversalPolicy(shape), random);
	}

	/**
	 * The noise one sampling step consumes, which {@link #step} and {@link #addNoise} receive as
	 * their {@code noise} argument. The default is standard Gaussian noise of the latent's shape,
	 * which is what a continuous diffusion process adds; a strategy whose step draws its randomness in
	 * another form (such as the uniform values a categorical draw consumes) samples that instead.
	 *
	 * <p>The caller evaluates the producer at the boundary of the step that consumes it. The values
	 * are drawn from {@code random} when the producer is created, as {@link #randn} and
	 * {@link #rand} draw them, so creating the producer is what advances {@code random}.</p>
	 *
	 * @param shape Shape of the latent tensor
	 * @param random Random number generator
	 * @return Producer of the noise of one step
	 */
	default CollectionProducer sampleNoise(int[] shape, Random random) {
		return randn(new TraversalPolicy(shape), random);
	}

	/**
	 * Adds noise to a clean sample for img2img-style generation.
	 *
	 * <p>As in {@link #step}, every argument is a producer and the caller decides when to evaluate
	 * the result. A time held in a collection is an argument of the kernel, so one kernel serves
	 * every noise level; a constant time compiles a kernel of its own.</p>
	 *
	 * @param cleanSample The clean sample to add noise to
	 * @param t Target time (noise level), one value or one per element of {@code cleanSample}
	 * @param noise Pre-sampled noise, in the form of {@link #sampleNoise}
	 * @return Producer for the noisy sample at the time {@code t}
	 */
	CollectionProducer addNoise(CollectionProducer cleanSample, CollectionProducer t, CollectionProducer noise);
}
