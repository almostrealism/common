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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.ml.ResamplingConfig;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.TransformerResamplingFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.WeightGroup;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A transformer-resampling audio autoencoder: a {@link PatchedPretransform} folds samples into
 * channels, a single learned-resampling transformer block ({@link TransformerResamplingFeatures})
 * changes the frame rate, a per-frame linear projection maps to and from the latent width, and a
 * {@link Bottleneck} produces the latent. The decoder is the mirror image.
 *
 * <p>Encoding maps {@code [batch, channels, samples]} to {@code [batch, latentDim, samples / ratio]}
 * where the downsampling {@code ratio} is the pretransform patch size times the resampling stride;
 * decoding maps back. Sample counts must be a whole number of aligned frames (see
 * {@link #alignedAudioLength(int)}); callers zero-pad audio to that length.</p>
 *
 * <p>Weights are read from a {@link StateDictionary} under the reference key layout:
 * {@code encoder.layers.0.*} and {@code decoder.layers.3.*} for the resampling blocks,
 * {@code encoder.layers.2.*} / {@code decoder.layers.1.*} for the latent projections (the
 * released encoder has a parameterless transpose at index 1, the decoder at index 2) and
 * {@code bottleneck.*} for the bottleneck. The blocks returned by {@link #encoder} and
 * {@link #decoder} are compiled by the caller, typically into a compiled-model autoencoder adapter.</p>
 *
 * <p>The order of the stages is not assembled here: the {@code same_encoder} and
 * {@code same_decoder} layers of {@value #AUTOENCODER_ASSET} place the patch fold, the
 * learned-resampling block, the latent projection and the bottleneck. {@link #encoder} and
 * {@link #decoder} check that a length is aligned, build the stages that are particular to this
 * autoencoder (its learned-resampling blocks and its bottleneck), bind them with the latent
 * projection's weights and build the layer.</p>
 */
public class SAMEAutoEncoder implements TransformerResamplingFeatures, LayerFeatures {

	/** Loaded weights. */
	private final StateDictionary weights;

	/** Sample folding in front of the encoder and behind the decoder. */
	private final PatchedPretransform pretransform;

	/** The downsampling resampling block configuration. */
	private final ResamplingConfig encoderConfig;

	/** The upsampling resampling block configuration. */
	private final ResamplingConfig decoderConfig;

	/** Latent channel count. */
	private final int latentDim;

	/** The latent-boundary transform. */
	private final Bottleneck bottleneck;

	/**
	 * The asset whose {@code same_encoder} and {@code same_decoder} layers define the order of the
	 * encoder's and the decoder's stages.
	 */
	private static final String AUTOENCODER_ASSET = "/pdsl/audio/same_autoencoder.pdsl";

	/** Weight key prefix of the encoder's learned-resampling block. */
	private static final String ENCODER_RESAMPLING = "encoder.layers.0";

	/** Weight key prefix of the encoder's latent projection. */
	private static final String ENCODER_PROJECTION = "encoder.layers.2";

	/** Weight key prefix of the decoder's latent projection. */
	private static final String DECODER_PROJECTION = "decoder.layers.1";

	/** Latent channel count of the released configurations, {@link #small SAME-S} and {@link #large SAME-L}. */
	public static final int LATENT_DIM = 256;

	/** Weight key prefix of the decoder's learned-resampling block. */
	private static final String DECODER_RESAMPLING = "decoder.layers.3";

	/**
	 * Creates an autoencoder from its parts.
	 *
	 * @param weights       loaded weights under the reference key layout
	 * @param pretransform  sample folding in front of the encoder
	 * @param encoderConfig the downsampling resampling block; its input width must equal the
	 *                      pretransform's encoded channel count
	 * @param decoderConfig the upsampling resampling block; its output width must equal the
	 *                      pretransform's encoded channel count
	 * @param latentDim     latent channel count
	 * @param bottleneck    the latent-boundary transform over {@code latentDim} channels
	 */
	public SAMEAutoEncoder(StateDictionary weights, PatchedPretransform pretransform,
						   ResamplingConfig encoderConfig, ResamplingConfig decoderConfig,
						   int latentDim, Bottleneck bottleneck) {
		if (encoderConfig.getInChannels() != pretransform.getEncodedChannels()) {
			throw new IllegalArgumentException("Encoder input width " + encoderConfig.getInChannels() +
					" does not match the pretransform's " + pretransform.getEncodedChannels() + " channels");
		}

		if (decoderConfig.getOutChannels() != pretransform.getEncodedChannels()) {
			throw new IllegalArgumentException("Decoder output width " + decoderConfig.getOutChannels() +
					" does not match the pretransform's " + pretransform.getEncodedChannels() + " channels");
		}

		if (!encoderConfig.isEncoder() || decoderConfig.isEncoder()) {
			throw new IllegalArgumentException("encoderConfig must downsample and decoderConfig must upsample");
		}

		if (bottleneck.getInputDim() != latentDim || bottleneck.getOutputDim() != latentDim) {
			throw new IllegalArgumentException("Bottleneck must operate on " + latentDim + " channels");
		}

		this.weights = weights;
		this.pretransform = pretransform;
		this.encoderConfig = encoderConfig;
		this.decoderConfig = decoderConfig;
		this.latentDim = latentDim;
		this.bottleneck = bottleneck;
	}

	/**
	 * Creates the small released configuration: stereo audio folded by 256, one 512 to 768 channel
	 * resampling block of stride 16 and depth 6 with 12 heads of 64, chunked attention of chunk size
	 * 32 with midpoint shift, a 3-times GLU feed-forward, a 256-channel latent and a
	 * {@link SoftNormBottleneck} read from the weights.
	 *
	 * @param weights loaded weights under the reference key layout
	 * @return the autoencoder
	 */
	public static SAMEAutoEncoder small(StateDictionary weights) {
		return released(weights, smallEncoderConfig(), smallDecoderConfig());
	}

	/**
	 * Creates a released configuration: the stereo pretransform of patch 256, the 256-channel latent and
	 * the {@link SoftNormBottleneck} read from the weights, which every release shares, around the
	 * resampling blocks in which they differ.
	 *
	 * @param weights loaded weights under the reference key layout
	 * @param encoder the encoder resampling block
	 * @param decoder the decoder resampling block
	 * @return the autoencoder
	 */
	private static SAMEAutoEncoder released(StateDictionary weights,
											ResamplingConfig encoder, ResamplingConfig decoder) {
		return new SAMEAutoEncoder(weights, new PatchedPretransform(2, 256),
				encoder, decoder, LATENT_DIM, new SoftNormBottleneck(weights, LATENT_DIM));
	}

	/**
	 * The encoder resampling block of {@link #small SAME-S}: 512 to 768 channels, stride 16, depth 6,
	 * 12 heads of 64, chunked attention of chunk size 32 with midpoint shift and a {@code 1x1} mapping.
	 *
	 * @return the configuration
	 */
	public static ResamplingConfig smallEncoderConfig() {
		return new ResamplingConfig(512, 768, 12, 64, 16, 32, 6,
				true, true, true, 3.0, 1, ResamplingConfig.AttentionWindow.CHUNKED);
	}

	/**
	 * The decoder resampling block of {@link #small SAME-S}: 768 to 512 channels, stride 16, depth 6,
	 * 12 heads of 64, chunked attention of chunk size 32 with midpoint shift and a 3-tap mapping.
	 *
	 * @return the configuration
	 */
	public static ResamplingConfig smallDecoderConfig() {
		return new ResamplingConfig(768, 512, 12, 64, 16, 32, 6,
				false, true, true, 3.0, 3, ResamplingConfig.AttentionWindow.CHUNKED);
	}

	/**
	 * Creates the large released configuration (SAME-L, the autoencoder of Stable Audio 3 Medium):
	 * stereo audio folded by 256, one 512 to 1536 channel resampling block of stride 16 and depth 12
	 * with 24 heads of 64 on each side, {@link ResamplingConfig.AttentionWindow#SLIDING sliding-window}
	 * attention of one latent frame on either side (17 positions), a 3-times GLU feed-forward whose
	 * decoder layers 5 to 11 are gated by {@code sin(pi x)}, {@code 1x1} channel mappings in both
	 * directions, a 256-channel latent and a {@link SoftNormBottleneck} read from the weights.
	 *
	 * <p>Sources: the published SAME-L encoder and decoder definitions of the Stable Audio 3 release
	 * (width 1536, 24 heads of 64, 12 blocks, feed-forward inner width 4608, DynamicTanh norms,
	 * differential attention over {@code q, k, v, q_diff, k_diff}, a sliding window of one latent,
	 * {@code sinusoidal_blocks = 8} on the decoder and none on the encoder, a single broadcast
	 * {@code new_tokens}, {@code 1x1} weight-normalized mappings), whose checkpoint keys follow the
	 * same layout as the small configuration.</p>
	 *
	 * @param weights loaded weights under the reference key layout
	 * @return the autoencoder
	 */
	public static SAMEAutoEncoder large(StateDictionary weights) {
		return released(weights, largeEncoderConfig(), largeDecoderConfig());
	}

	/**
	 * The encoder resampling block of {@link #large SAME-L}: 512 to 1536 channels, stride 16, depth 12,
	 * 24 heads of 64, a sliding window of one latent frame and no sinusoidal gating.
	 *
	 * @return the configuration
	 */
	public static ResamplingConfig largeEncoderConfig() {
		return ResamplingConfig.sliding(512, 1536, 24, 64, 16, 12, true, true, 3.0, 1, 1, 0);
	}

	/**
	 * The decoder resampling block of {@link #large SAME-L}: 1536 to 512 channels, stride 16, depth 12,
	 * 24 heads of 64, a sliding window of one latent frame and eight sinusoidal blocks.
	 *
	 * @return the configuration
	 */
	public static ResamplingConfig largeDecoderConfig() {
		return ResamplingConfig.sliding(1536, 512, 24, 64, 16, 12, false, true, 3.0, 1, 1, 8);
	}

	/**
	 * The parameters this autoencoder's own stages read from a checkpoint, mapped from the key to the
	 * tensor shape: both resampling blocks and the latent projections with their biases. The
	 * {@link Bottleneck} is given to the autoencoder already built, so its parameters are its own and
	 * are not listed. The structure alone determines the map.
	 *
	 * @return weight key to shape, insertion-ordered
	 */
	public Map<String, TraversalPolicy> weightShapes() {
		Map<String, TraversalPolicy> shapes = new LinkedHashMap<>(encoderConfig.weightShapes(ENCODER_RESAMPLING));
		TraversalPolicy encoderProjection = encoderProjectionShape();
		shapes.put(ENCODER_PROJECTION + ".weight", encoderProjection);
		shapes.put(ENCODER_PROJECTION + ".bias", new TraversalPolicy(encoderProjection.length(0)));
		TraversalPolicy decoderProjection = decoderProjectionShape();
		shapes.put(DECODER_PROJECTION + ".weight", decoderProjection);
		shapes.put(DECODER_PROJECTION + ".bias", new TraversalPolicy(decoderProjection.length(0)));
		shapes.putAll(decoderConfig.weightShapes(DECODER_RESAMPLING));
		return shapes;
	}

	/**
	 * The weight shape of the encoder's latent projection, from the encoder's output channels to the
	 * latent: {@code [latentDim, encoderOutChannels]}.
	 *
	 * @return the weight shape
	 */
	private TraversalPolicy encoderProjectionShape() {
		return new TraversalPolicy(latentDim, encoderConfig.getOutChannels());
	}

	/**
	 * The weight shape of the decoder's latent projection, from the latent to the decoder's input
	 * channels: {@code [decoderInChannels, latentDim]}.
	 *
	 * @return the weight shape
	 */
	private TraversalPolicy decoderProjectionShape() {
		return new TraversalPolicy(decoderConfig.getInChannels(), latentDim);
	}

	/**
	 * Returns the latent channel count.
	 *
	 * @return the latent dimension
	 */
	public int getLatentDim() { return latentDim; }

	/**
	 * Returns the number of audio samples per latent frame.
	 *
	 * @return the pretransform patch size times the resampling stride
	 */
	public int getDownsamplingRatio() {
		return pretransform.getDownsamplingRatio() * encoderConfig.getStride();
	}

	/**
	 * Returns the number of audio channels.
	 *
	 * @return the channel count
	 */
	public int getChannels() { return pretransform.getChannels(); }

	/**
	 * The smallest audio length at or above {@code samples} that encodes as whole, chunk-aligned
	 * frames: a multiple of the patch size whose frame count satisfies the encoder's alignment.
	 *
	 * @param samples an audio length in samples
	 * @return the aligned length
	 */
	public int alignedAudioLength(int samples) {
		int frames = pretransform.paddedLength(samples) / pretransform.getPatchSize();
		return encoderConfig.getPaddedInputLength(frames) * pretransform.getPatchSize();
	}

	/**
	 * The aligned audio length (see {@link #alignedAudioLength(int)}) of a clip lasting
	 * {@code duration} seconds at {@code sampleRate}: the sample count the clip covers, rounded up
	 * to a whole sample and then to an aligned length.
	 *
	 * @param sampleRate the audio sample rate in Hz
	 * @param duration   the clip duration in seconds
	 * @return the aligned length in samples
	 * @throws IllegalArgumentException if {@code duration} or {@code sampleRate} is not positive and
	 *                                  finite, or their product underflows to zero or exceeds
	 *                                  {@link Integer#MAX_VALUE} samples, or rounding that product up to
	 *                                  an aligned length overflows {@link Integer#MAX_VALUE}
	 */
	public int alignedAudioLength(double sampleRate, double duration) {
		double exact = duration * sampleRate;
		if (!Double.isFinite(duration) || !Double.isFinite(sampleRate)
				|| duration <= 0.0 || sampleRate <= 0.0
				|| exact <= 0.0 || exact > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("duration " + duration + " at sampleRate "
					+ sampleRate + " is not a valid clip length");
		}

		int requested = (int) Math.ceil(exact);
		int samples = alignedAudioLength(requested);
		if (samples < requested) {
			throw new IllegalArgumentException("duration " + duration + " at sampleRate "
					+ sampleRate + " aligns to a clip length that overflows the sample count");
		}

		return samples;
	}

	/**
	 * The latent length produced for an aligned audio length.
	 *
	 * @param samples an aligned audio length (see {@link #alignedAudioLength(int)})
	 * @return the number of latent frames
	 */
	public int latentLength(int samples) {
		return samples / getDownsamplingRatio();
	}

	/**
	 * Builds the encoder, mapping {@code [batch, channels, samples]} to
	 * {@code [batch, latentDim, samples / ratio]}: the {@code same_encoder} layer of
	 * {@value #AUTOENCODER_ASSET}, which places the patch fold, the learned-resampling block, the
	 * latent projection and the bottleneck in order. This method checks that the length is aligned,
	 * builds the resampling block and the bottleneck this autoencoder was configured with, and binds
	 * them with the projection's weights.
	 *
	 * @param batchSize batch size
	 * @param samples   aligned audio length (see {@link #alignedAudioLength(int)})
	 * @return the encoder block
	 * @throws IllegalArgumentException if {@code samples} is not aligned, or the latent projection's
	 *                                  weight does not have the shape {@code [latentDim, width]}
	 */
	public Block encoder(int batchSize, int samples) {
		if (alignedAudioLength(samples) != samples) {
			throw new IllegalArgumentException("Audio length " + samples +
					" is not aligned; use " + alignedAudioLength(samples));
		}

		int frames = samples / pretransform.getPatchSize();
		int latentLen = latentLength(samples);

		Map<String, Object> args = new HashMap<>();
		args.put("batch", batchSize);
		args.put("channels", getChannels());
		args.put("samples", samples);
		args.put("patch_size", pretransform.getPatchSize());
		args.put("resampling", transformerResamplingBlock(batchSize, frames, encoderConfig, weights, ENCODER_RESAMPLING));
		args.put("projection", latentProjection(ENCODER_PROJECTION, encoderProjectionShape()));
		args.put("bottleneck", bottleneck.bottleneck(batchSize, latentLen));
		return buildStages("same_encoder", ENCODER_PROJECTION, shape(batchSize, getChannels(), samples), args);
	}

	/**
	 * Builds the decoder, mapping {@code [batch, latentDim, latentLen]} to
	 * {@code [batch, channels, latentLen * ratio]}: the {@code same_decoder} layer of
	 * {@value #AUTOENCODER_ASSET}, which places the decode side of the bottleneck, the latent
	 * projection, the learned-resampling block and the patch unfold in order. This method checks that
	 * the latent length is aligned, builds the bottleneck's decode side and the resampling block this
	 * autoencoder was configured with, and binds them with the projection's weights.
	 *
	 * @param batchSize batch size
	 * @param latentLen latent length, a multiple of the decoder's alignment
	 * @return the decoder block
	 * @throws IllegalArgumentException if {@code latentLen} is not aligned, or the latent projection's
	 *                                  weight does not have the shape {@code [width, latentDim]}
	 */
	public Block decoder(int batchSize, int latentLen) {
		if (decoderConfig.getPaddedInputLength(latentLen) != latentLen) {
			throw new IllegalArgumentException("Latent length " + latentLen +
					" is not aligned; use " + decoderConfig.getPaddedInputLength(latentLen));
		}

		int frames = latentLen * decoderConfig.getStride();

		Map<String, Object> args = new HashMap<>();
		args.put("batch", batchSize);
		args.put("channels", getChannels());
		args.put("frames", frames);
		args.put("patch_size", pretransform.getPatchSize());
		args.put("bottleneck_decode", bottleneck.decode(batchSize, latentLen));
		args.put("projection", latentProjection(DECODER_PROJECTION, decoderProjectionShape()));
		args.put("resampling", transformerResamplingBlock(batchSize, latentLen, decoderConfig, weights, DECODER_RESAMPLING));
		return buildStages("same_decoder", DECODER_PROJECTION, shape(batchSize, latentDim, latentLen), args);
	}

	/**
	 * The weights of a per-frame latent projection: the group under {@code key}, holding
	 * {@code weight} of the given shape and, when the checkpoint stores one, {@code bias}, as
	 * {@link #weightShapes()} lists them. The projection itself is the {@code channel_projection} layer
	 * that {@value #AUTOENCODER_ASSET} calls, and its dense layer rejects a weight whose row width is
	 * not the input's channel count. This method checks the checkpoint as it is loaded, naming the key
	 * and the shape {@link #weightShapes()} gives it when the tensor stored there has another shape.
	 *
	 * @param key      weight key prefix
	 * @param expected the weight shape, {@code [out, in]}
	 * @return the projection's group of weights
	 * @throws IllegalArgumentException if {@code key.weight} is missing or its shape is not
	 *                                  {@code expected}
	 */
	private WeightGroup latentProjection(String key, TraversalPolicy expected) {
		PackedCollection weight = weights.get(key + ".weight");
		if (weight == null || !Arrays.equals(weight.getShape().extent(), expected.extent())) {
			throw new IllegalArgumentException(key + ".weight must have shape " + expected);
		}

		return weights.group(key);
	}

	/**
	 * Builds a stage sequence of {@value #AUTOENCODER_ASSET}: the layer named {@code layer} when the
	 * latent projection under {@code projectionKey} has a bias, and its {@code _no_bias} form when the
	 * checkpoint stores none.
	 *
	 * @param layer         the layer name, {@code same_encoder} or {@code same_decoder}
	 * @param projectionKey the weight key prefix of the layer's latent projection
	 * @param inputShape    the shape the sequence receives
	 * @param args          the layer's arguments
	 * @return the stage sequence
	 */
	private Block buildStages(String layer, String projectionKey, TraversalPolicy inputShape,
							  Map<String, Object> args) {
		String name = weights.containsKey(projectionKey + ".bias") ? layer : layer + "_no_bias";
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(AUTOENCODER_ASSET), name, inputShape, args);
	}
}
