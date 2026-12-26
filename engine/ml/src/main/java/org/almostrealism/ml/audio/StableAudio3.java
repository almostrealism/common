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
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.ml.AttentionVariant;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.Tokenizer;
import org.almostrealism.ml.t5gemma.T5GemmaConfig;
import org.almostrealism.ml.t5gemma.T5GemmaEncoder;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.util.function.BiFunction;

/**
 * Text-to-audio generation with Stable Audio 3: a prompt and a duration are conditioned by an
 * {@link AudioAttentionConditioner}, a latent is sampled by a {@link DiffusionSampler} driving a
 * {@link DiffusionTransformer} with the ping-pong schedule of the released models, and the latent
 * is decoded by a {@link SAMEAutoEncoder}.
 *
 * <p>Besides sampling from noise, a clip can be generated from a supplied latent at a chosen
 * strength with {@link #generateFrom(long, long[], double, double, PackedCollection)}: a caller
 * encodes audio with the same autoencoder, adjusts or composes the latent, and diffuses from it.</p>
 *
 * <p>The transformer and the decoder are compiled once, for the longest clip the instance
 * generates: the requested duration plus the headroom the released pipeline adds, aligned to
 * whole latent frames and capped at the model's maximum clip. A shorter request is generated at
 * that length with the transformer's padding mask covering the requested duration plus headroom,
 * which is the convention the models were trained under, and the decoded audio is clamped to
 * {@code [-1, 1]} and truncated to the requested duration.</p>
 *
 * <p>Classifier-free guidance is off by default, as in the released pipeline; enabling it runs the
 * conditioner a second time on the negative prompt and the transformer twice per step.</p>
 */
public class StableAudio3 implements AudioDiffusionPipeline, CodeFeatures, ConsoleFeatures {

	/** Sample rate of the released models. */
	public static final int SAMPLE_RATE = 44100;

	/** Longest clip of the released small model (120 seconds in whole latent frames), in samples. */
	public static final int MAX_SAMPLES = 5292032;

	/**
	 * Longest clip of the released medium model, in samples: the 380 seconds the model table of the
	 * published repository states, rounded up to whole frames of 4096 samples. This is not settled:
	 * the same repository's model overview gives the medium model about 4.75 minutes, and the
	 * sample size of the gated model configuration has not been checked against either.
	 *
	 * <p>This describes the released model, not what this implementation can decode: see
	 * {@link #medium} for how the memory of a decode limits the clip length.</p>
	 */
	public static final int MEDIUM_MAX_SAMPLES = 16760832;

	/** Seconds of latent generated beyond the requested duration by the released pipeline. */
	public static final double HEADROOM_SECONDS = 6.0;

	/** Sampling steps of the released pipeline. */
	public static final int DEFAULT_STEPS = 8;

	/** High-noise log-SNR bound of the released inference schedule. */
	public static final double LOG_SNR_START = -6.2;

	/** Low-noise log-SNR bound of the released inference schedule. */
	public static final double LOG_SNR_END = 2.0;

	/**
	 * The prefix of the released transformer weight names in front of the module names of an
	 * adapter checkpoint, for {@link org.almostrealism.ml.AdapterCheckpoint#applyTo}: the reference
	 * code names the transformer's modules relative to the diffusion model, as in
	 * {@code transformer.layers.0.self_attn.to_qkv}.
	 */
	public static final String TRANSFORMER_ADAPTER_PREFIX = "model.model.";

	/**
	 * The prefix of the released conditioner weight names in front of the module names of an
	 * adapter checkpoint, which the reference code names relative to the conditioner, as in
	 * {@code conditioners.seconds_total.embedder.embedding.1}.
	 */
	public static final String CONDITIONER_ADAPTER_PREFIX = "conditioner.";

	/** Every instance generates one clip at a time. */
	private static final int BATCH = 1;

	/** Largest duration the released number conditioner encodes, in seconds. */
	private static final double MAX_CONDITIONED_SECONDS = 384.0;

	/** Fourier feature count of the released duration embedder. */
	private static final int DURATION_FOURIER_DIM = 256;

	/** Lowest frequency of the released duration embedder's ladder. */
	private static final double DURATION_MIN_FREQ = 0.5;

	/** Highest frequency of the released duration embedder's ladder. */
	private static final double DURATION_MAX_FREQ = 10000.0;

	/** The prompt and duration conditioner. */
	private final AudioAttentionConditioner conditioner;

	/** The denoiser, compiled for {@link #latentLen} latent frames. */
	private final DiffusionTransformer transformer;

	/**
	 * The sampler that owns the sampling loop, shared by every generation. The ping-pong schedule
	 * depends only on the number of inference steps, so {@link #setSteps(int)} sets that count here.
	 */
	private final DiffusionSampler sampler;

	/** The latent decoder, compiled for {@link #latentLen} latent frames. */
	private final CompiledModel decoder;

	/** Audio channels produced by the decoder. */
	private final int channels;

	/** Latent channels. */
	private final int latentDim;

	/** Samples per latent frame. */
	private final int downsamplingRatio;

	/** Audio sample rate in Hz. */
	private final double sampleRate;

	/** Longest duration this instance generates, in seconds. */
	private final double maxSeconds;

	/** Seconds of latent generated beyond the requested duration. */
	private final double headroomSeconds;

	/** Audio length the models are compiled for, in samples. */
	private final int samples;

	/** Latent length the models are compiled for, in frames. */
	private final int latentLen;

	/** Guidance scale; one disables guidance. */
	private double guidanceScale = 1.0;

	/** Token ids of the negative prompt used by guidance; empty by default. */
	private long[] negativePrompt = new long[0];

	/** Turns prompt text into token ids; {@code null} until one is supplied. */
	private Tokenizer tokenizer;

	/** Whether generation progress is logged. */
	private boolean verbose = true;

	/** Whether an inpainting replaces the kept frames of the sampled latent with the source's. */
	private boolean preserveSource = true;

	/**
	 * Creates a generator over the given components, compiled for clips of up to
	 * {@code maxSeconds}, for models whose longest clip is {@code maxSamples} samples.
	 *
	 * @param config             the transformer architecture; its latent length is replaced by the
	 *                           length derived from {@code maxSeconds}
	 * @param transformerWeights the transformer weights, released by {@link #destroy()}
	 * @param conditioner        the prompt and duration conditioner, released by {@link #destroy()}.
	 *                           {@link AudioAttentionConditioner.ConditionerOutput#getCrossAttentionMask()}
	 *                           is not threaded into the transformer: this generator assumes a
	 *                           conditioner that never needs it, such as the released
	 *                           {@link StableAudio3Conditioner}, which substitutes a learned padding
	 *                           embedding at every padded prompt position instead of masking padded
	 *                           positions out. A conditioner that instead zero-fills padding (and
	 *                           relies on the mask to exclude it from attention) is not supported here
	 * @param autoencoder        the latent autoencoder whose decoder is compiled here
	 * @param sampleRate         the audio sample rate in Hz; must be finite and positive
	 * @param maxSeconds         the longest duration to generate, in seconds; rejected when it spans
	 *                           less than one sample, and when it needs, with the headroom, more
	 *                           than {@code maxSamples} samples
	 * @param headroomSeconds    seconds of latent generated beyond the requested duration
	 * @param maxSamples         the longest clip the models produce, in samples; must be an aligned
	 *                           length of {@code autoencoder} ({@link SAMEAutoEncoder#alignedAudioLength(int)}),
	 *                           as the released {@link #MAX_SAMPLES} and {@link #MEDIUM_MAX_SAMPLES} are
	 * @throws IllegalArgumentException if {@code maxSamples} is not an aligned length of the autoencoder
	 */
	public StableAudio3(DiffusionTransformerConfig config, StateDictionary transformerWeights,
						AudioAttentionConditioner conditioner, SAMEAutoEncoder autoencoder,
						double sampleRate, double maxSeconds, double headroomSeconds, int maxSamples) {
		if (!Double.isFinite(maxSeconds) || !Double.isFinite(headroomSeconds) ||
				maxSeconds <= 0.0 || headroomSeconds < 0.0) {
			throw new IllegalArgumentException("maxSeconds must be positive and headroomSeconds non-negative");
		}

		if (!Double.isFinite(sampleRate) || sampleRate <= 0.0) {
			throw new IllegalArgumentException("sampleRate must be finite and positive");
		}

		// Checked in long arithmetic before any int cast: the aligned length is computed by adding
		// the patch and chunk padding to the sample count, which overflows int for a duration that
		// saturates the cast, and a duration shorter than one sample would compile empty shapes.
		long requestedSamples = (long) (maxSeconds * sampleRate);
		long coveredSamples = (long) ((maxSeconds + headroomSeconds) * sampleRate);

		if (requestedSamples < 1) {
			throw new IllegalArgumentException("maxSeconds " + maxSeconds + " at " + sampleRate +
					" Hz spans less than one sample");
		}

		if (coveredSamples > maxSamples) {
			throw new IllegalArgumentException("maxSeconds " + maxSeconds + " with " + headroomSeconds +
					" seconds of headroom needs " + coveredSamples + " samples, beyond the " +
					maxSamples + " the decoder can produce");
		}

		int alignedMax = autoencoder.alignedAudioLength(maxSamples);
		if (alignedMax != maxSamples) {
			throw new IllegalArgumentException("maxSamples " + maxSamples +
					" is not an aligned length for the autoencoder; use " + alignedMax);
		}

		this.conditioner = conditioner;
		this.channels = autoencoder.getChannels();
		this.latentDim = autoencoder.getLatentDim();
		this.downsamplingRatio = autoencoder.getDownsamplingRatio();
		this.sampleRate = sampleRate;
		this.maxSeconds = maxSeconds;
		this.headroomSeconds = headroomSeconds;
		this.samples = autoencoder.alignedAudioLength(seconds(maxSeconds + headroomSeconds));
		this.latentLen = autoencoder.latentLength(samples);

		if (seconds(maxSeconds) > samples) {
			throw new IllegalArgumentException("maxSeconds " + maxSeconds + " needs " + seconds(maxSeconds) +
					" samples, beyond the " + samples + " the decoder can produce");
		}

		if (config.getIoChannels() != autoencoder.getLatentDim()) {
			throw new IllegalArgumentException("The transformer's " + config.getIoChannels() +
					" channels do not match the autoencoder's " + autoencoder.getLatentDim() + " latent channels");
		}

		this.transformer = new DiffusionTransformer(
				config.withSequenceLengths(latentLen, config.getCondSeqLen()), transformerWeights);

		this.sampler = new DiffusionSampler(transformer,
				new PingPongSamplingStrategy(LogSNRShift.fixed(LOG_SNR_START, LOG_SNR_END)),
				DEFAULT_STEPS, shape(BATCH, latentDim, latentLen))
				.setVerbose(verbose);

		Model decoderModel = new Model(shape(BATCH, latentDim, latentLen));
		decoderModel.add(autoencoder.decoder(BATCH, latentLen));
		this.decoder = decoderModel.compile(false);
	}

	/**
	 * Creates the released small model: the T5Gemma prompt encoder with the learned padding
	 * embedding and duration projection of the checkpoint, the small transformer and SAME-S.
	 *
	 * @param transformerWeights   the transformer weights, as extracted with the {@code dit} target
	 * @param conditionerWeights   the conditioner weights, as extracted with the {@code conditioner} target
	 * @param promptEncoderWeights the T5Gemma encoder weights
	 * @param autoencoderWeights   the SAME-S weights, as extracted with the {@code ae} target
	 * @param maxSeconds           the longest duration to generate, in seconds
	 * @return the generator
	 */
	public static StableAudio3 small(StateDictionary transformerWeights, StateDictionary conditionerWeights,
									 StateDictionary promptEncoderWeights, StateDictionary autoencoderWeights,
									 double maxSeconds) {
		return released(StableAudio3::smallTransformer, transformerWeights, conditionerWeights,
				promptEncoderWeights, SAMEAutoEncoder.small(autoencoderWeights), maxSeconds, MAX_SAMPLES);
	}

	/**
	 * Creates the released medium model: the same conditioner as the small model, the medium
	 * transformer ({@link #mediumTransformer}) and SAME-L ({@link SAMEAutoEncoder#large}), for clips of
	 * up to {@link #MEDIUM_MAX_SAMPLES} samples.
	 *
	 * <p>Long clips, including the longest the released model produces, cannot be decoded yet. Each
	 * SAME-L decoder layer scores every position against every other and masks those outside its
	 * sliding window, so memory grows with the square of the clip length: one score tensor holds
	 * {@code 24 * (17 * frames)^2} values, for frames of 4096 samples and including the
	 * {@link #HEADROOM_SECONDS headroom}. In single precision that is about 14 GB for a minute of
	 * audio and about 460 GB at {@link #MEDIUM_MAX_SAMPLES}.</p>
	 *
	 * @param transformerWeights   the transformer weights, as extracted with the {@code dit} target
	 * @param conditionerWeights   the conditioner weights, as extracted with the {@code conditioner} target
	 * @param promptEncoderWeights the T5Gemma encoder weights
	 * @param autoencoderWeights   the SAME-L weights, as extracted with the {@code ae} target
	 * @param maxSeconds           the longest duration to generate, in seconds
	 * @return the generator
	 */
	public static StableAudio3 medium(StateDictionary transformerWeights, StateDictionary conditionerWeights,
									  StateDictionary promptEncoderWeights, StateDictionary autoencoderWeights,
									  double maxSeconds) {
		return released(StableAudio3::mediumTransformer, transformerWeights, conditionerWeights,
				promptEncoderWeights, SAMEAutoEncoder.large(autoencoderWeights), maxSeconds, MEDIUM_MAX_SAMPLES);
	}

	/**
	 * Creates a released model: the conditioner every release shares ({@link #releasedConditioner}), whose
	 * T5Gemma prompt encoder fixes the width and number of the context tokens the transformer is built
	 * for, around the transformer and autoencoder in which the releases differ.
	 *
	 * @param transformer          the release's transformer configuration, given the context token width
	 *                             and the number of context tokens
	 * @param transformerWeights   the transformer weights, as extracted with the {@code dit} target
	 * @param conditionerWeights   the conditioner weights, as extracted with the {@code conditioner} target
	 * @param promptEncoderWeights the T5Gemma encoder weights
	 * @param autoencoder          the release's autoencoder
	 * @param maxSeconds           the longest duration to generate, in seconds
	 * @param maxSamples           the longest clip the release produces, in samples
	 * @return the generator
	 */
	private static StableAudio3 released(BiFunction<Integer, Integer, DiffusionTransformerConfig> transformer,
										 StateDictionary transformerWeights, StateDictionary conditionerWeights,
										 StateDictionary promptEncoderWeights, SAMEAutoEncoder autoencoder,
										 double maxSeconds, int maxSamples) {
		T5GemmaConfig config = T5GemmaConfig.baseUl2();

		return new StableAudio3(transformer.apply(config.getHiddenSize(), config.getMaxLength() + 1),
				transformerWeights, releasedConditioner(conditionerWeights, promptEncoderWeights),
				autoencoder, SAMPLE_RATE, maxSeconds, HEADROOM_SECONDS, maxSamples);
	}

	/**
	 * The released conditioner, which the small and the medium model share: the T5Gemma prompt
	 * encoder, the learned embedding substituted at padded prompt positions, and the exponential
	 * Fourier duration embedder, which together produce the cross-attention context and the global
	 * conditioning the transformer reads.
	 *
	 * <p>Separate from {@link #small} and {@link #medium} so the conditioner can be built, and compared against a
	 * reference, without also loading the transformer and the autoencoder.</p>
	 *
	 * @param conditionerWeights   the conditioner weights, as extracted with the
	 *                             {@code conditioner} target
	 * @param promptEncoderWeights the T5Gemma encoder weights
	 * @return the conditioner
	 */
	public static StableAudio3Conditioner releasedConditioner(StateDictionary conditionerWeights,
															  StateDictionary promptEncoderWeights) {
		T5GemmaEncoder encoder = new T5GemmaEncoder(T5GemmaConfig.baseUl2(), promptEncoderWeights);
		int hidden = encoder.getConfig().getHiddenSize();
		NumberConditioner duration = NumberConditioner.expo(0.0, MAX_CONDITIONED_SECONDS, hidden,
				DURATION_FOURIER_DIM, DURATION_MIN_FREQ, DURATION_MAX_FREQ,
				conditionerWeights.get("conditioner.conditioners.seconds_total.embedder.embedding.1.weight"),
				conditionerWeights.get("conditioner.conditioners.seconds_total.embedder.embedding.1.bias"));

		return new StableAudio3Conditioner(encoder,
				conditionerWeights.get("conditioner.conditioners.prompt.padding_embedding"), duration);
	}

	/**
	 * The released small transformer: 256 latent channels, width 1024, 20 blocks of 16 heads with
	 * RMS normalization, adaptive layer-norm conditioning on the duration, 64 memory tokens, a
	 * 257-channel local additive conditioning input, deterministic timestep features and a padding
	 * mask over the latent. The latent length is a placeholder replaced at construction.
	 *
	 * @param condDim    width of the conditioner's context tokens and global conditioning
	 * @param condSeqLen number of context tokens
	 * @return the configuration
	 */
	public static DiffusionTransformerConfig smallTransformer(int condDim, int condSeqLen) {
		return releasedTransformer(1024, 20, 16, condDim, condSeqLen);
	}

	/**
	 * The released medium transformer: the small transformer's structure (see
	 * {@link #smallTransformer}) at width 1536 with 24 blocks of 24 heads, and with
	 * {@link AttentionVariant#PAIRED_DIFFERENTIAL differential} self- and
	 * cross-attention. The latent length is a placeholder replaced at construction.
	 *
	 * <p>Source: the medium transformer definition published with the Stable Audio 3 release
	 * (embedding 1536, depth 24, 24 heads of 64, feed-forward inner width 6144, 256 latent channels,
	 * 64 memory tokens, 768-wide context and global conditioning, a 257-channel local additive
	 * conditioning input, RMS norms, adaptive layer-norm conditioning, and differential attention
	 * whose self-attention projects {@code q, k, v, q_diff, k_diff} and whose cross-attention
	 * projects {@code q, q_diff} and {@code k, k_diff, v}).</p>
	 *
	 * @param condDim    width of the conditioner's context tokens and global conditioning
	 * @param condSeqLen number of context tokens
	 * @return the configuration
	 */
	public static DiffusionTransformerConfig mediumTransformer(int condDim, int condSeqLen) {
		return releasedTransformer(1536, 24, 24, condDim, condSeqLen)
				.withAttentionVariant(AttentionVariant.PAIRED_DIFFERENTIAL);
	}

	/**
	 * The structure every released transformer shares, at the given size: 256 latent channels, no
	 * patching, adaptive layer-norm conditioning, 64 memory tokens, a 257-channel local additive
	 * conditioning input, deterministic timestep features, RMS normalization and a padding mask.
	 *
	 * @param embedDim   the transformer width
	 * @param depth      the number of blocks
	 * @param heads      the number of attention heads
	 * @param condDim    width of the conditioner's context tokens and global conditioning
	 * @param condSeqLen number of context tokens
	 * @return the configuration, with standard attention
	 */
	private static DiffusionTransformerConfig releasedTransformer(int embedDim, int depth, int heads,
																  int condDim, int condSeqLen) {
		return new DiffusionTransformerConfig(256, embedDim, depth, heads, 1, condDim, condDim,
				"rf_denoiser", 1, condSeqLen)
				.withConditioningMode(ConditioningMode.ADALN)
				.withMemoryTokens(64)
				.withLocalAddCondDim(257)
				.withTimestepEncoding(TimestepEncoding.EXPO)
				.withNormalization(NormalizationType.RMS)
				.withPaddingMask(true);
	}

	/**
	 * Sets the number of sampling steps.
	 *
	 * @param steps sampling steps
	 * @return this generator
	 */
	public StableAudio3 setSteps(int steps) {
		if (steps <= 0) {
			throw new IllegalArgumentException("steps must be positive");
		}

		sampler.setNumInferenceSteps(steps);
		return this;
	}

	/**
	 * Enables classifier-free guidance against a negative prompt. A scale of one disables it.
	 *
	 * @param scale          the guidance scale; must be finite
	 * @param negativePrompt token ids of the negative prompt; empty for the unconditional prompt
	 * @return this generator
	 */
	public StableAudio3 setGuidance(double scale, long[] negativePrompt) {
		if (!Double.isFinite(scale)) {
			throw new IllegalArgumentException("guidance scale must be finite");
		}

		this.guidanceScale = scale;
		this.negativePrompt = negativePrompt == null ? new long[0] : negativePrompt;
		return this;
	}

	/**
	 * Supplies the tokenizer that {@link #generateFromText(long, String, double)} and
	 * {@link #setTextGuidance(double, String)} use to turn prompt text into token ids. For the
	 * released model this is the exported T5Gemma tokenizer, read by
	 * {@link org.almostrealism.ml.tokenization.SentencePieceBPETokenizer}; the prompt encoder
	 * was trained on that tokenizer's ids, so any other one produces conditioning the model has
	 * never seen.
	 *
	 * @param tokenizer the tokenizer, or {@code null} to accept only token ids
	 * @return this generator
	 */
	public StableAudio3 setTokenizer(Tokenizer tokenizer) {
		this.tokenizer = tokenizer;
		return this;
	}

	/**
	 * Enables classifier-free guidance against a negative prompt given as text. This is named
	 * apart from {@link #setGuidance(double, long[])} so that {@code setGuidance(scale, null)}
	 * keeps selecting the unconditional prompt unambiguously.
	 *
	 * @param scale          the guidance scale; must be finite
	 * @param negativePrompt the negative prompt; empty or {@code null} for the unconditional prompt
	 * @return this generator
	 * @throws IllegalStateException if {@code negativePrompt} is non-null and non-empty and no
	 *                               tokenizer has been supplied; a {@code null} or empty prompt
	 *                               selects the unconditional prompt without needing one
	 */
	public StableAudio3 setTextGuidance(double scale, String negativePrompt) {
		return setGuidance(scale, encodePrompt(negativePrompt));
	}

	/**
	 * Sets whether generation progress is logged.
	 *
	 * @param verbose whether to log
	 * @return this generator
	 */
	public StableAudio3 setVerbose(boolean verbose) {
		this.verbose = verbose;
		sampler.setVerbose(verbose);
		return this;
	}

	/**
	 * Returns the audio sample rate.
	 *
	 * @return the sample rate in Hz
	 */
	@Override
	public double getSampleRate() { return sampleRate; }

	/**
	 * Returns the batched latent shape, {@code [1, getLatentDim(), getLatentLength()]}: the shape of
	 * the start latent accepted by {@link #generateFrom(long, long[], double, double, PackedCollection)}.
	 *
	 * @return the latent shape
	 */
	@Override
	public TraversalPolicy getLatentShape() { return shape(BATCH, latentDim, latentLen); }

	/**
	 * Returns the prompt and duration conditioner, released by {@link #destroy()}.
	 *
	 * @return the conditioner
	 */
	@Override
	public AudioAttentionConditioner getConditioner() { return conditioner; }

	/**
	 * Returns the transformer, compiled for {@link #getLatentLength()} frames and released by
	 * {@link #destroy()}.
	 *
	 * @return the transformer
	 */
	@Override
	public DiffusionTransformer getDiffusionModel() { return transformer; }

	/**
	 * Returns the sampler shared by every generation, for configuration such as a progress
	 * callback. Its step count and verbosity follow {@link #setSteps(int)} and
	 * {@link #setVerbose(boolean)}; guidance is set on it for the duration of each generation.
	 *
	 * @return the sampler
	 */
	@Override
	public DiffusionSampler getSampler() { return sampler; }

	/**
	 * Returns the number of latent frames the models are compiled for.
	 *
	 * @return the latent length
	 */
	public int getLatentLength() { return latentLen; }

	/**
	 * Returns the number of latent channels: the middle axis of the start latent accepted by
	 * {@link #generateFrom(long, long[], double, double, PackedCollection)}.
	 *
	 * @return the latent channel count
	 */
	public int getLatentDim() { return latentDim; }

	/**
	 * Returns the audio length the models are compiled for: the length a clip must be encoded at
	 * for its latent to be accepted by {@link #generateFrom(long, long[], double, double, PackedCollection)}.
	 *
	 * @return the audio length in samples
	 */
	public int getAudioLength() { return samples; }

	/**
	 * Returns the transformer's padding mask, shape {@code [1, latentLength]}; after a generation it
	 * holds the mask that generation used.
	 *
	 * @return the padding mask
	 */
	public PackedCollection getPaddingMask() { return transformer.getPaddingMask(); }

	/**
	 * The number of latent frames treated as valid for a duration: the frames covering the
	 * duration plus the headroom, at most the compiled latent length.
	 *
	 * @param seconds the requested duration
	 * @return the valid frame count
	 */
	public int validFrames(double seconds) {
		int covered = seconds(seconds + headroomSeconds);
		return Math.min(latentLen, (int) Math.ceil(covered / (double) downsamplingRatio));
	}

	/**
	 * Generates a clip from prompt text, tokenizing it with the tokenizer supplied to
	 * {@link #setTokenizer(Tokenizer)}. This is named apart from {@link #generate(long, long[], double)}
	 * so that {@code generate(seed, null, seconds)} keeps selecting the unconditional prompt
	 * unambiguously rather than becoming an ambiguous call between {@code String} and {@code long[]}.
	 *
	 * @param seed    seed of the initial noise and the ping-pong noise injections
	 * @param prompt  the prompt; empty or {@code null} for the unconditional prompt
	 * @param seconds the duration in seconds, at most the duration this instance was built for
	 * @return the audio, shape {@code [channels, samples]}, with values in {@code [-1, 1]}
	 * @throws IllegalStateException if {@code prompt} is non-null and non-empty and no tokenizer has
	 *                               been supplied; a {@code null} or empty prompt selects the
	 *                               unconditional prompt without needing one
	 */
	public CollectionProducer generateFromText(long seed, String prompt, double seconds) {
		return generate(seed, encodePrompt(prompt), seconds);
	}

	/**
	 * Tokenizes prompt text.
	 *
	 * @param prompt the prompt; {@code null} or empty yields no tokens
	 * @return the token ids
	 * @throws IllegalStateException if the prompt is non-null and non-empty and no tokenizer has
	 *                               been supplied
	 */
	protected long[] encodePrompt(String prompt) {
		if (prompt == null || prompt.isEmpty()) return new long[0];

		if (tokenizer == null) {
			throw new IllegalStateException("A prompt given as text requires a tokenizer; " +
					"supply one with setTokenizer, or pass token ids instead");
		}

		return tokenizer.encodeAsLong(prompt);
	}

	/**
	 * Generates a clip: the sampling loop and the decoder run here, and the clamp and truncation
	 * of the decoded audio are returned as a producer for the caller to evaluate.
	 *
	 * <p>The producer reads the decoder's output buffer, which the next call overwrites, so it
	 * must be evaluated before the next generation.</p>
	 *
	 * @param seed    seed of the initial noise and the ping-pong noise injections
	 * @param prompt  token ids of the prompt; {@code null} or empty selects the unconditional prompt
	 * @param seconds the duration in seconds, at most the duration this instance was built for and
	 *                spanning at least one sample at {@link #getSampleRate()}
	 * @return the audio, shape {@code [channels, samples]}, with values in {@code [-1, 1]}
	 */
	@Override
	public CollectionProducer generate(long seed, long[] prompt, double seconds) {
		return diffuse(seed, prompt, seconds, 1.0, null);
	}

	/**
	 * Generates a clip from prompt text, starting the diffusion from a supplied latent rather than
	 * from noise, tokenizing the prompt with the tokenizer supplied to {@link #setTokenizer(Tokenizer)}.
	 * See {@link #generateFrom(long, long[], double, double, PackedCollection)} for the meaning of
	 * {@code strength} and the shape {@code startLatent} must have.
	 *
	 * @param seed        seed of the noise added to the start latent and the ping-pong noise injections
	 * @param prompt      the prompt; empty or {@code null} for the unconditional prompt
	 * @param seconds     the duration in seconds, at most the duration this instance was built for
	 * @param strength    how far into the schedule the diffusion starts, in {@code [0, 1]}
	 * @param startLatent the latent to start from, shape {@code [1, latentDim, getLatentLength()]}
	 * @return the audio, shape {@code [channels, samples]}, with values in {@code [-1, 1]}
	 * @throws IllegalStateException if {@code prompt} is non-null and non-empty and no tokenizer has
	 *                               been supplied
	 */
	public CollectionProducer generateFromText(long seed, String prompt, double seconds,
											   double strength, PackedCollection startLatent) {
		return generateFrom(seed, encodePrompt(prompt), seconds, strength, startLatent);
	}

	/**
	 * Generates a clip by running the diffusion from a supplied latent — for example the encoding
	 * of a clip, or a composition of several encodings — instead of from pure noise. Noise is added
	 * to the start latent at the point of the ping-pong schedule selected by {@code strength}, and
	 * the remaining steps run with the prompt's conditioning, exactly as in
	 * {@link #generate(long, long[], double)}.
	 *
	 * <p>A strength of zero runs no diffusion and decodes {@code startLatent} as it is, so the
	 * result is the decoder's reconstruction of the start latent. A strength of one starts from
	 * the top of the schedule, where the start latent is replaced entirely by noise, so the result
	 * equals {@link #generate(long, long[], double)} for the same seed, prompt and duration.</p>
	 *
	 * <p>The start latent must have been encoded for the audio length this instance is compiled
	 * for, {@link #getAudioLength()} samples, so that its length is {@link #getLatentLength()}
	 * frames; a latent of any other shape is rejected. It is not modified or released here, and
	 * the producer reads the decoder's output buffer, which the next call overwrites, so it must be
	 * evaluated before the next generation.</p>
	 *
	 * @param seed        seed of the noise added to the start latent and the ping-pong noise injections
	 * @param prompt      token ids of the prompt; {@code null} or empty selects the unconditional prompt
	 * @param seconds     the duration in seconds, at most the duration this instance was built for and
	 *                    spanning at least one sample at {@link #getSampleRate()}
	 * @param strength    how far into the schedule the diffusion starts, in {@code [0, 1]}
	 * @param startLatent the latent to start from, shape {@code [1, latentDim, getLatentLength()]}
	 * @return the audio, shape {@code [channels, samples]}, with values in {@code [-1, 1]}
	 * @throws IllegalArgumentException if {@code strength} is outside {@code [0, 1]} or
	 *                                  {@code startLatent} does not have the model's latent shape
	 */
	@Override
	public CollectionProducer generateFrom(long seed, long[] prompt, double seconds,
										   double strength, PackedCollection startLatent) {
		if (startLatent == null) {
			throw new IllegalArgumentException("A start latent is required; use generate to sample from noise");
		}

		return diffuse(seed, prompt, seconds, strength, startLatent);
	}

	/**
	 * Generates a clip that keeps part of a source clip and generates the rest, conditioning the
	 * transformer on the source through its local additive input, as the released inpainting model
	 * was trained: that input holds the keep mask, one where a latent frame is kept and zero where
	 * it is generated, followed by the source latent multiplied by the mask. The generated region
	 * is {@code [startSeconds, endSeconds)} of the clip; everything else up to {@code seconds} is
	 * kept, and the frames past {@code seconds} are generated, as in the released pipeline. See
	 * {@link #keepMask(double, double, double)} for how the mask is formed.
	 *
	 * <p>When {@link #setPreserveSource(boolean) source preservation} is on, which it is by
	 * default, the kept frames of the sampled latent are replaced by the source's before decoding,
	 * so the kept region decodes to the autoencoder's reconstruction of the source. With it off the
	 * kept region is whatever the model generates there, as in the released pipeline, which relies
	 * on the model alone to reproduce it.</p>
	 *
	 * <p>The source latent is the encoding, with the autoencoder this instance decodes with, of the
	 * source clip at {@link #getAudioLength()} samples, of shape {@link #getLatentShape()}. It is
	 * neither modified nor released. The producer reads the decoder's output buffer, which the next
	 * call overwrites, so it must be evaluated before the next generation.</p>
	 *
	 * @param seed         seed of the initial noise and the ping-pong noise injections
	 * @param prompt       token ids of the prompt; {@code null} or empty selects the unconditional prompt
	 * @param seconds      the duration in seconds, at most the duration this instance was built for
	 * @param source       the source latent
	 * @param startSeconds the start of the generated region, in seconds
	 * @param endSeconds   the end of the generated region, in seconds
	 * @return the audio, shape {@code [channels, samples]}, with values in {@code [-1, 1]}
	 * @throws IllegalArgumentException if the source does not have the latent shape, the region is
	 *                                  empty or reversed, or the transformer has no local additive
	 *                                  input of one more channel than the latent
	 */
	public CollectionProducer inpaint(long seed, long[] prompt, double seconds, PackedCollection source,
									  double startSeconds, double endSeconds) {
		return inpaint(seed, prompt, seconds, source, keepMask(seconds, startSeconds, endSeconds));
	}

	/**
	 * Continues a source clip: keeps its first {@code keepSeconds} and generates the rest of the
	 * clip, exactly as {@link #inpaint(long, long[], double, PackedCollection, double, double)}
	 * generating from {@code keepSeconds} to the end of the latent.
	 *
	 * @param seed        seed of the initial noise and the ping-pong noise injections
	 * @param prompt      token ids of the prompt; {@code null} or empty selects the unconditional prompt
	 * @param seconds     the duration in seconds, at most the duration this instance was built for
	 * @param source      the source latent, of shape {@link #getLatentShape()}
	 * @param keepSeconds the length of the kept beginning, in seconds
	 * @return the audio, shape {@code [channels, samples]}, with values in {@code [-1, 1]}
	 * @throws IllegalArgumentException as for {@link #inpaint(long, long[], double, PackedCollection, double, double)}
	 */
	public CollectionProducer continuation(long seed, long[] prompt, double seconds, PackedCollection source,
										   double keepSeconds) {
		return inpaint(seed, prompt, seconds, source, keepSeconds, samples / sampleRate);
	}

	/**
	 * Generates a clip that keeps the latent frames of a source where a keep mask is one and
	 * generates those where it is zero; see
	 * {@link #inpaint(long, long[], double, PackedCollection, double, double)}.
	 *
	 * @param seed     seed of the initial noise and the ping-pong noise injections
	 * @param prompt   token ids of the prompt; {@code null} or empty selects the unconditional prompt
	 * @param seconds  the duration in seconds, at most the duration this instance was built for
	 * @param source   the source latent, of shape {@link #getLatentShape()}
	 * @param keepMask one value per latent frame: one to keep, zero to generate
	 * @return the audio, shape {@code [channels, samples]}, with values in {@code [-1, 1]}
	 * @throws IllegalArgumentException if the source or the mask has another shape, or the
	 *                                  transformer has no local additive input of one more channel
	 *                                  than the latent
	 */
	public CollectionProducer inpaint(long seed, long[] prompt, double seconds, PackedCollection source,
									  Producer<PackedCollection> keepMask) {
		if (source == null || !source.getShape().equalsIgnoreAxis(getLatentShape())) {
			throw new IllegalArgumentException("The source latent must have shape " + getLatentShape() +
					(source == null ? "" : ", not " + source.getShape()));
		}

		if (shape(keepMask).getTotalSize() != latentLen) {
			throw new IllegalArgumentException("The keep mask has " + shape(keepMask).getTotalSize() +
					" values for " + latentLen + " latent frames");
		}

		if (transformer.getLocalAddCond() == null ||
				transformer.getLocalAddCond().getShape().length(1) != latentDim + 1) {
			throw new IllegalArgumentException("Inpainting needs a local additive input of " + (latentDim + 1) +
					" channels: the keep mask and the masked latent");
		}

		return decode(sampleLatent(seed, prompt, seconds, 1.0, null, source, keepMask), null, seconds);
	}

	/**
	 * The keep mask of a generated region, one value per latent frame: one where the frame is kept
	 * and zero where it is generated. As in the released pipeline, the mask is formed over the
	 * audio samples, zero over {@code [startSeconds, endSeconds)} and past {@code seconds}, and
	 * each latent frame takes the value of its first sample (nearest-neighbour downsampling).
	 *
	 * @param seconds      the duration of the clip in seconds; frames past it are generated
	 * @param startSeconds the start of the generated region, in seconds
	 * @param endSeconds   the end of the generated region, in seconds
	 * @return the producer of the mask, {@link #getLatentLength()} values
	 * @throws IllegalArgumentException if the region is not finite, starts before zero, or its end
	 *                                  is not after its start
	 */
	public CollectionProducer keepMask(double seconds, double startSeconds, double endSeconds) {
		if (!Double.isFinite(startSeconds) || !Double.isFinite(endSeconds) || startSeconds < 0.0 ||
				endSeconds <= startSeconds) {
			throw new IllegalArgumentException("The generated region [" + startSeconds + ", " + endSeconds +
					") is empty or reversed");
		}

		int start = Math.min(seconds(startSeconds), samples);
		int end = Math.min(seconds(endSeconds), samples);
		CollectionProducer position = integers(0, latentLen).multiply(c(downsamplingRatio));
		CollectionProducer generated = greaterThanOrEqual(position, c(start)).multiply(lessThan(position, c(end)));
		return c(1.0).subtract(generated).multiply(lessThan(position, c(seconds(seconds))));
	}

	/**
	 * Sets whether {@link #inpaint} replaces the kept frames of the sampled latent with the
	 * source's before decoding. It is on by default; off, the kept region is left to the model,
	 * as in the released pipeline.
	 *
	 * @param preserve whether to replace the kept frames with the source's
	 * @return this generator
	 */
	public StableAudio3 setPreserveSource(boolean preserve) {
		this.preserveSource = preserve;
		return this;
	}

	/**
	 * Runs the conditioning, the sampling loop and the decoder for one clip. The latent is sampled
	 * from noise when {@code startLatent} is {@code null} and from {@code startLatent} at the given
	 * strength otherwise.
	 *
	 * @param seed        seed of the initial noise and the ping-pong noise injections
	 * @param prompt      token ids of the prompt; {@code null} or empty selects the unconditional prompt
	 * @param seconds     the duration in seconds
	 * @param strength    the strength of the diffusion from {@code startLatent}; unused without one
	 * @param startLatent the latent to start from, or {@code null} to start from noise
	 * @return the audio, shape {@code [channels, samples]}, with values in {@code [-1, 1]}
	 */
	private CollectionProducer diffuse(long seed, long[] prompt, double seconds,
									   double strength, PackedCollection startLatent) {
		return decode(sampleLatent(seed, prompt, seconds, strength, startLatent, null, null), startLatent, seconds);
	}

	/**
	 * Decodes a sampled latent, releases it unless it is the caller's start latent, and returns the
	 * decoded audio clamped to {@code [-1, 1]} and truncated to the duration.
	 *
	 * @param latent      the sampled latent
	 * @param startLatent the caller's start latent, which is not released, or {@code null}
	 * @param seconds     the duration in seconds
	 * @return the audio, shape {@code [channels, samples]}
	 */
	private CollectionProducer decode(PackedCollection latent, PackedCollection startLatent, double seconds) {
		PackedCollection audio;
		try {
			audio = decoder.forward(latent);
		} finally {
			if (latent != startLatent) latent.destroy();
		}

		int outputSamples = seconds(seconds);
		return bound(cp(audio).reshape(channels, samples).subset(shape(channels, outputSamples), 0, 0), -1.0, 1.0);
	}

	/**
	 * Runs the conditioning and the sampling loop for one clip and returns the sampled latent. The
	 * latent is sampled from noise when {@code startLatent} is {@code null} and from
	 * {@code startLatent} at the given strength otherwise. With a keep mask, the transformer's local
	 * additive input holds the mask and the masked source for the duration of the sampling, and is
	 * cleared afterwards, so a later generation without one sees the zeros plain generation
	 * supplies; with {@link #setPreserveSource(boolean) source preservation} the kept frames of the
	 * result are the source's. Every collection allocated here other than the returned latent is
	 * released on every path, including a failure.
	 *
	 * @param seed        seed of the initial noise and the ping-pong noise injections
	 * @param prompt      token ids of the prompt; {@code null} or empty selects the unconditional prompt
	 * @param seconds     the duration in seconds
	 * @param strength    the strength of the diffusion from {@code startLatent}; unused without one
	 * @param startLatent the latent to start from, or {@code null} to start from noise
	 * @param source      the source latent of an inpainting, or {@code null}
	 * @param keepMask    the keep mask of an inpainting, or {@code null}
	 * @return the sampled latent, which the caller releases unless it is {@code startLatent}
	 */
	protected PackedCollection sampleLatent(long seed, long[] prompt, double seconds, double strength,
											PackedCollection startLatent, PackedCollection source,
											Producer<PackedCollection> keepMask) {
		if (!Double.isFinite(seconds) || seconds <= 0.0 || seconds > maxSeconds) {
			throw new IllegalArgumentException("Duration " + seconds + " is outside (0, " + maxSeconds + "]");
		}

		long[] promptIds = prompt == null ? new long[0] : prompt;

		if (seconds(seconds) < 1) {
			throw new IllegalArgumentException("Duration " + seconds + " at " + sampleRate +
					" Hz spans less than one sample");
		}

		if (verbose) {
			log("Generating " + seconds + "s with seed " + seed + " (" + latentLen + " latent frames, " +
					validFrames(seconds) + " valid)");
		}

		transformer.setValidLength(validFrames(seconds));

		PackedCollection context = null;
		PackedCollection global = null;
		PackedCollection negativeContext = null;
		PackedCollection negativeGlobal = null;
		PackedCollection latent = null;
		boolean completed = false;
		try {
			// getCrossAttentionMask() is intentionally not read here; see the constructor's
			// @param conditioner javadoc for why this generator does not need it.
			AudioAttentionConditioner.ConditionerOutput positive = conditioner.runConditioners(promptIds, seconds);
			context = positive.getCrossAttentionInput().clone();
			global = positive.getGlobalCond().clone();

			if (guidanceScale != 1.0) {
				AudioAttentionConditioner.ConditionerOutput negative = conditioner.runConditioners(negativePrompt, seconds);
				negativeContext = negative.getCrossAttentionInput().clone();
				negativeGlobal = negative.getGlobalCond().clone();
				sampler.setGuidance(new ClassifierFreeGuidance(guidanceScale), negativeContext, negativeGlobal);
			}

			if (keepMask != null) {
				a(cp(transformer.getLocalAddCond()), localCondition(source, keepMask)).get().run();
			}

			latent = startLatent == null ? sampler.sample(seed, context, global)
					: sampler.sampleFrom(startLatent, strength, seed, context, global);

			if (keepMask != null && preserveSource) {
				PackedCollection sampled = latent;
				latent = new PackedCollection(getLatentShape());
				try {
					a(cp(latent), cp(sampled).multiply(c(1.0).subtract(frameMask(keepMask)))
							.add(cp(source).multiply(frameMask(keepMask)))).get().run();
				} finally {
					if (sampled != startLatent) sampled.destroy();
				}
			}

			completed = true;
			return latent;
		} finally {
			if (keepMask != null) transformer.getLocalAddCond().clear();
			sampler.setGuidance(null, null, null);
			if (!completed && latent != null && latent != startLatent) latent.destroy();
			if (context != null) context.destroy();
			if (global != null) global.destroy();
			if (negativeContext != null) negativeContext.destroy();
			if (negativeGlobal != null) negativeGlobal.destroy();
		}
	}

	/**
	 * The local additive input of an inpainting, {@code [1, latentDim + 1, latentLength]}: the keep
	 * mask followed by the source latent multiplied by it, the order in which the released model
	 * names them ({@code inpaint_mask}, {@code inpaint_masked_input}).
	 *
	 * @param source   the source latent
	 * @param keepMask the keep mask, one value per latent frame
	 * @return the producer of the local additive input
	 */
	protected CollectionProducer localCondition(PackedCollection source, Producer<PackedCollection> keepMask) {
		CollectionProducer masked = cp(source).reshape(latentDim, latentLen)
				.multiply(frameMask(keepMask).reshape(latentDim, latentLen));
		return concat(0, c(keepMask).reshape(1, latentLen), masked).reshape(BATCH, latentDim + 1, latentLen);
	}

	/**
	 * A keep mask repeated over every latent channel, in the latent's shape.
	 *
	 * @param keepMask the keep mask, one value per latent frame
	 * @return the producer of the repeated mask, shape {@link #getLatentShape()}
	 */
	private CollectionProducer frameMask(Producer<PackedCollection> keepMask) {
		return c(keepMask).reshape(latentLen).repeat(latentDim).reshape(getLatentShape());
	}

	/**
	 * The number of samples spanning a duration.
	 *
	 * @param seconds the duration
	 * @return the sample count
	 */
	private int seconds(double seconds) {
		return (int) (seconds * sampleRate);
	}

	@Override
	public void destroy() {
		decoder.destroy();
		transformer.destroy();
		conditioner.destroy();
	}
}
