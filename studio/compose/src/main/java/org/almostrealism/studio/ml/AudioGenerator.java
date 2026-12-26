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

package org.almostrealism.studio.ml;
import org.almostrealism.ml.audio.AudioDiffusionPipeline;
import org.almostrealism.ml.audio.PingPongSamplingStrategy;
import org.almostrealism.ml.audio.AudioAttentionConditioner;
import org.almostrealism.ml.diffusion.DiffusionModel;
import org.almostrealism.ml.diffusion.DiffusionSampler;
import org.almostrealism.ml.audio.AutoEncoder;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.Tokenizer;

import java.io.File;
import java.util.function.DoubleConsumer;

/**
 * Audio generation system that combines text conditioning with diffusion-based synthesis.
 *
 * <p>This class extends {@link ConditionalAudioSystem} to provide complete audio generation
 * from text prompts, optionally incorporating sample-based initialization for style transfer.
 *
 * <p><b>This class does NOT own the sampling loop.</b> It delegates to an
 * {@link AudioDiffusionPipeline} which in turn delegates to {@link DiffusionSampler}. The older
 * model is driven through an {@link AudioDiffusionGenerator} built here; any other pipeline, such
 * as native {@link org.almostrealism.ml.audio.StableAudio3}, is supplied directly with
 * {@link #AudioGenerator(Tokenizer, AudioDiffusionPipeline, AutoEncoder, int, long)}. The latent
 * shape the composed start latent takes is the pipeline's, and the audio is exactly what the
 * pipeline produces for the same seed, prompt, duration and strength.
 *
 * <p>To create an instance for the older model, you must provide:
 * <ul>
 *   <li>{@link Tokenizer} - for text tokenization (e.g., SentencePieceTokenizer)</li>
 *   <li>{@link AudioAttentionConditioner} - for conditioning (e.g., OnnxAudioConditioner)</li>
 *   <li>{@link AutoEncoder} - for audio latent space operations (e.g., OnnxAutoEncoder)</li>
 *   <li>{@link StateDictionary} - weights for the diffusion transformer</li>
 * </ul>
 *
 * @see Tokenizer
 * @see AudioAttentionConditioner
 * @see AutoEncoder
 * @see AudioDiffusionGenerator
 * @see DiffusionSampler
 */
public class AudioGenerator extends ConditionalAudioSystem {

	/** Target duration in seconds for generated audio. */
	private double audioDurationSeconds;

	/** Optional consumer notified of generation progress as a value in [0, 1]. */
	private DoubleConsumer progressMonitor;

	/** Composer used to interpolate between latent audio representations. */
	private AudioComposer composer;

	/** The underlying diffusion pipeline that conditions, drives latent denoising and decodes. */
	private AudioDiffusionPipeline generator;

	/** Strength parameter controlling how much the seed audio is preserved (0 = preserve, 1 = full noise). */
	private double strength;

	/**
	 * Creates an AudioGenerator with the provided components.
	 *
	 * @param tokenizer the tokenizer for text processing
	 * @param conditioner the conditioner for generating attention inputs
	 * @param autoencoder the audio encoder/decoder for latent space operations
	 * @param ditStates state dictionary for the diffusion transformer weights
	 */
	public AudioGenerator(Tokenizer tokenizer,
						  AudioAttentionConditioner conditioner,
						  AutoEncoder autoencoder,
						  StateDictionary ditStates) {
		this(tokenizer, conditioner, autoencoder, ditStates, 8, System.currentTimeMillis());
	}

	/**
	 * Creates an AudioGenerator with the provided components and composer configuration.
	 *
	 * @param tokenizer the tokenizer for text processing
	 * @param conditioner the conditioner for generating attention inputs
	 * @param autoencoder the audio encoder/decoder for latent space operations
	 * @param ditStates state dictionary for the diffusion transformer weights
	 * @param composerDim dimension of the latent interpolation space
	 * @param composerSeed random seed for the audio composer
	 */
	public AudioGenerator(Tokenizer tokenizer,
						  AudioAttentionConditioner conditioner,
						  AutoEncoder autoencoder,
						  StateDictionary ditStates,
						  int composerDim,
						  long composerSeed) {
		super(tokenizer, conditioner, autoencoder, ditStates);
		initialize(new AudioDiffusionGenerator(getConditioner(), getDiffusionModel(), getAutoencoder(),
				new PingPongSamplingStrategy(), NUM_STEPS, DIT_X_SHAPE), composerDim, composerSeed);
	}

	/**
	 * Creates an AudioGenerator backed by an explicitly provided diffusion model.
	 *
	 * <p>Primarily intended for testing the full generation pipeline with a
	 * smaller-capacity model that preserves the production input shapes.</p>
	 *
	 * @param tokenizer the tokenizer for text processing
	 * @param conditioner the conditioner for generating attention inputs
	 * @param autoencoder the audio encoder/decoder for latent space operations
	 * @param ditModel the diffusion model to drive denoising
	 * @param composerDim dimension of the latent interpolation space
	 * @param composerSeed random seed for the audio composer
	 */
	public AudioGenerator(Tokenizer tokenizer,
						  AudioAttentionConditioner conditioner,
						  AutoEncoder autoencoder,
						  DiffusionModel ditModel,
						  int composerDim,
						  long composerSeed) {
		super(tokenizer, conditioner, autoencoder, ditModel);
		initialize(new AudioDiffusionGenerator(getConditioner(), getDiffusionModel(), getAutoencoder(),
				new PingPongSamplingStrategy(), NUM_STEPS, DIT_X_SHAPE), composerDim, composerSeed);
	}

	/**
	 * Creates an AudioGenerator that drives a complete diffusion pipeline, such as native
	 * {@link org.almostrealism.ml.audio.StableAudio3}. Sources are latents of the pipeline's latent
	 * space without the batch axis, encoded at the audio length the pipeline is compiled for: added
	 * with {@link #addFeatures}, or with {@link #addAudio} when {@code autoencoder} encodes to that
	 * unbatched shape. The composed latent takes the pipeline's
	 * {@link AudioDiffusionPipeline#getLatentShape() latent shape}, and decoding is the pipeline's.
	 * {@link #destroy()} releases the pipeline and the autoencoder.
	 *
	 * @param tokenizer the tokenizer for prompt text
	 * @param pipeline the diffusion pipeline to drive
	 * @param autoencoder the encoder of source audio into the pipeline's latent space
	 * @param composerDim dimension of the latent interpolation space
	 * @param composerSeed random seed for the audio composer
	 */
	public AudioGenerator(Tokenizer tokenizer,
						  AudioDiffusionPipeline pipeline,
						  AutoEncoder autoencoder,
						  int composerDim,
						  long composerSeed) {
		super(tokenizer, autoencoder, pipeline);
		initialize(pipeline, composerDim, composerSeed);
	}

	/**
	 * Initializes the composer and diffusion pipeline shared by all constructors.
	 *
	 * @param pipeline the diffusion pipeline generation delegates to
	 * @param composerDim dimension of the latent interpolation space
	 * @param composerSeed random seed for the audio composer
	 */
	private void initialize(AudioDiffusionPipeline pipeline, int composerDim, long composerSeed) {
		composer = new AudioComposer(getAutoencoder(), composerDim, composerSeed);
		audioDurationSeconds = 10.0;
		strength = 0.5;
		generator = pipeline;
	}

	/** Returns the target audio generation duration in seconds. */
	public double getAudioDuration() { return audioDurationSeconds; }

	/**
	 * Sets the target audio generation duration in seconds.
	 *
	 * @param seconds the desired duration
	 */
	public void setAudioDurationSeconds(double seconds) {
		this.audioDurationSeconds = seconds;
	}

	/** Returns the progress monitor consumer, or {@code null} if not configured. */
	public DoubleConsumer getProgressMonitor() { return progressMonitor; }

	/**
	 * Sets the progress monitor consumer that receives generation progress in [0, 1].
	 *
	 * @param monitor the progress consumer
	 */
	public void setProgressMonitor(DoubleConsumer monitor) {
		this.progressMonitor = monitor;
		generator.getSampler().setProgressCallback(monitor);
	}

	/**
	 * Set the strength parameter for sample-based generation.
	 * 0.0 = preserve samples exactly (no diffusion)
	 * 0.5 = balanced between preservation and generation (default)
	 * 1.0 = full diffusion from noise (ignore samples)
	 *
	 * @param strength value between 0.0 and 1.0
	 */
	public void setStrength(double strength) {
		if (strength < 0.0 || strength > 1.0) {
			throw new IllegalArgumentException("Strength must be between 0.0 and 1.0");
		}
		this.strength = strength;
	}

	public double getStrength() { return strength; }

	public AudioComposer getComposer() { return composer; }

	public int getComposerDimension() { return composer.getEmbeddingDimension(); }

	/**
	 * Add raw audio to be used as a starting point for generation.
	 * The audio will be encoded into the latent space and aggregated with other samples.
	 *
	 * @param audio PackedCollection of audio data (stereo: [2, frames] or mono: [frames])
	 */
	public void addAudio(PackedCollection audio) {
		composer.addAudio(cp(audio));
	}

	/**
	 * Add pre-encoded latent features as a starting point for generation.
	 *
	 * @param features PackedCollection of unbatched latent features, the pipeline's latent shape
	 *                 without its leading batch axis (for example [64, 256] for the older model)
	 */
	public void addFeatures(PackedCollection features) {
		composer.addSource(cp(features));
	}

	/**
	 * Generate audio and save to file.
	 *
	 * @param prompt Text prompt for conditioning
	 * @param seed Random seed for noise generation
	 * @param outputPath Path to save the WAV file
	 */
	public void generateAudio(String prompt, long seed, String outputPath) {
		generateAudio(null, prompt, seed, outputPath);
	}

	/**
	 * Generate audio from samples and save to file.
	 *
	 * @param position PackedCollection representing the position in latent space [composerDim], or null for pure generation
	 * @param prompt Text prompt for conditioning
	 * @param seed Random seed for noise generation
	 * @param outputPath Path to save the WAV file
	 */
	public void generateAudio(PackedCollection position, String prompt,
							  long seed, String outputPath) {
		WaveData waveData = generateAudio(position, prompt, seed);
		waveData.save(new File(outputPath));
	}

	/**
	 * Generate audio from samples using a position vector to control interpolation.
	 * Samples must be added via addAudio() or addFeatures() before calling this method,
	 * unless position is null (for pure generation).
	 *
	 * @param position PackedCollection representing the position in latent space [composerDim]
	 * @param prompt Text prompt for conditioning
	 * @param seed Random seed for noise generation
	 * @return Generated audio as WaveData
	 */
	public WaveData generateAudio(PackedCollection position, String prompt, long seed) {
		try {
			return generateAudio(position, getTokenizer().encodeAsLong(prompt), seed);
		} finally {
			if (progressMonitor != null) {
				progressMonitor.accept(1.0);
			}
		}
	}

	/**
	 * Generate audio with optional sample-based initialization.
	 * <p>
	 * If position is null, performs pure generation from noise.
	 * If position is provided, performs sample-based generation by interpolating
	 * samples (which must be added via addAudio() or addFeatures() first). The composed start
	 * latent is made here and released once the audio is evaluated; the pipeline never owns it.
	 *
	 * @param position PackedCollection representing the position in latent space [composerDim], or null for pure generation
	 * @param tokenIds Tokenized prompt for conditioning
	 * @param seed Random seed for noise generation
	 * @return Generated audio as WaveData
	 */
	public WaveData generateAudio(PackedCollection position, long[] tokenIds, long seed) {
		PackedCollection composed = null;
		try {
			if (position == null) {
				log("Generating audio with seed " + seed +
						" (duration = " + getAudioDuration() + ")");
			} else {
				log("Generating audio from samples with seed " + seed +
						" (duration = " + getAudioDuration() + ", strength = " + getStrength() + ")");
			}

			// The composer works in unbatched autoencoder-latent space; the pipeline
			// reports the batched latent shape its sampler and model expect.
			PackedCollection interpolatedLatent = null;
			if (position != null) {
				composed = composer.getInterpolatedLatent(cp(position)).evaluate();
				interpolatedLatent = composed.reshape(generator.getLatentShape());
			}

			// Conditioning, diffusion and decoding are the pipeline's - NO LOOP HERE
			CollectionProducer audio = interpolatedLatent == null
					? generator.generate(seed, tokenIds, getAudioDuration())
					: generator.generateFrom(seed, tokenIds, getAudioDuration(), strength, interpolatedLatent);
			return new WaveData(audio.evaluate(), (int) Math.round(generator.getSampleRate()));
		} finally {
			if (composed != null) composed.destroy();
			if (progressMonitor != null) {
				progressMonitor.accept(1.0);
			}
		}
	}

	/**
	 * Returns the underlying sampler for advanced configuration.
	 *
	 * @return The DiffusionSampler
	 */
	public DiffusionSampler getSampler() {
		return generator.getSampler();
	}

	/**
	 * Returns the diffusion pipeline generation delegates to.
	 *
	 * @return the pipeline
	 */
	public AudioDiffusionPipeline getGenerator() {
		return generator;
	}
}
