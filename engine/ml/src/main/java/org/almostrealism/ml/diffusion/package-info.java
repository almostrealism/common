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

/**
 * Domain-neutral diffusion sampling: the model contract, the sampling loop, the sampling
 * strategies and the noise schedule.
 *
 * <p>Nothing in this package depends on what the latent represents. An audio latent, an image
 * latent and a sequence of token ids are all sampled the same way: a
 * {@link org.almostrealism.ml.diffusion.DiffusionModel} predicts from a noisy latent and a time,
 * a {@link org.almostrealism.ml.diffusion.SamplingStrategy} turns that prediction into the next
 * latent, and the {@link org.almostrealism.ml.diffusion.DiffusionSampler} owns the loop that
 * alternates the two.</p>
 *
 * <h2>Sampling Loop Ownership</h2>
 * <p>{@link org.almostrealism.ml.diffusion.DiffusionSampler} is the sole owner of the diffusion
 * sampling loop. Do not write explicit timestep iteration loops; delegate to the sampler.</p>
 *
 * <p>Strategies and schedule shifts that are specific to one domain (for example the ping-pong
 * strategy and length-dependent schedule shifts of the audio models) stay with that domain's
 * package and implement {@link org.almostrealism.ml.diffusion.SamplingStrategy} or
 * {@link org.almostrealism.ml.diffusion.DistributionShift}.</p>
 *
 * @see org.almostrealism.ml.diffusion.DiffusionSampler
 * @see org.almostrealism.ml.diffusion.DDIMSamplingStrategy
 * @see org.almostrealism.ml.diffusion.DiffusionNoiseScheduler
 */
package org.almostrealism.ml.diffusion;
