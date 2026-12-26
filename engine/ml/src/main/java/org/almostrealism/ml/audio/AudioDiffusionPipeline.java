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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.diffusion.DiffusionModel;
import org.almostrealism.ml.diffusion.DiffusionSampler;

/**
 * A complete prompt-conditioned latent audio diffusion pipeline: a conditioner turns prompt token
 * ids and a duration into conditioning, a {@link DiffusionSampler} drives a {@link DiffusionModel}
 * from noise or from a supplied start latent, and the sampled latent is decoded to audio.
 *
 * <p>This is the contract a high-level generator programs against, so that the same orchestration
 * (composing a start latent from encoded clips, choosing a strength, writing the result) drives any
 * model whose latent shape, conditioning and decoder differ. The latent shape is reported by the
 * pipeline rather than assumed by the caller.</p>
 *
 * <p>The producers returned by {@link #generate} and {@link #generateFrom} may read a buffer the
 * pipeline reuses, so each must be evaluated before the next generation. The collection an
 * evaluation returns belongs to the caller, which releases it when it no longer needs the audio.</p>
 *
 * @see StableAudio3
 * @see DiffusionSampler
 */
public interface AudioDiffusionPipeline extends Destroyable {

	/**
	 * Returns the sample rate of the generated audio.
	 *
	 * @return the sample rate in Hz
	 */
	double getSampleRate();

	/**
	 * Returns the batched shape of the latent the pipeline diffuses, {@code [1, channels, frames]}:
	 * the shape a start latent passed to {@link #generateFrom} must have.
	 *
	 * @return the latent shape
	 */
	TraversalPolicy getLatentShape();

	/**
	 * Returns the conditioner that turns prompt token ids and a duration into conditioning.
	 *
	 * @return the conditioner, or {@code null} when the pipeline is unconditional
	 */
	AudioAttentionConditioner getConditioner();

	/**
	 * Returns the denoiser the sampler drives.
	 *
	 * @return the diffusion model
	 */
	DiffusionModel getDiffusionModel();

	/**
	 * Returns the sampler that owns the sampling loop, for configuration such as a progress
	 * callback. It is the same sampler for every generation.
	 *
	 * @return the sampler
	 */
	DiffusionSampler getSampler();

	/**
	 * Generates a clip from noise.
	 *
	 * @param seed    seed of the initial noise and of any noise the schedule injects
	 * @param prompt  token ids of the prompt; {@code null} or empty selects the unconditional prompt
	 * @param seconds the duration in seconds
	 * @return the audio, shape {@code [channels, samples]}
	 */
	CollectionProducer generate(long seed, long[] prompt, double seconds);

	/**
	 * Generates a clip by running the diffusion from a supplied latent at the given strength: zero
	 * decodes the latent unchanged and one starts from the top of the schedule.
	 *
	 * @param seed        seed of the noise added to the start latent and of any noise the schedule injects
	 * @param prompt      token ids of the prompt; {@code null} or empty selects the unconditional prompt
	 * @param seconds     the duration in seconds
	 * @param strength    how far into the schedule the diffusion starts, in {@code [0, 1]}
	 * @param startLatent the latent to start from, of {@link #getLatentShape()}; not modified or released
	 * @return the audio, shape {@code [channels, samples]}
	 */
	CollectionProducer generateFrom(long seed, long[] prompt, double seconds,
									double strength, PackedCollection startLatent);
}
