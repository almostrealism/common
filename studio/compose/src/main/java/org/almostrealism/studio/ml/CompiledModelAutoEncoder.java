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

package org.almostrealism.studio.ml;
import org.almostrealism.ml.audio.AutoEncoder;
import org.almostrealism.ml.audio.SAMEAutoEncoder;
import org.almostrealism.model.Model;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.CompiledModel;

/**
 * AutoEncoder implementation that wraps CompiledModel instances for encoder and decoder.
 *
 * <p>This class provides a bridge between the {@link CompiledModel} infrastructure
 * (used for native/HPC implementations like OobleckEncoder/OobleckDecoder) and the
 * {@link AutoEncoder} interface used by audio generation systems.
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Build encoder and decoder models
 * OobleckEncoder encoderBlock = new OobleckEncoder(weights, batchSize, audioLength);
 * OobleckDecoder decoderBlock = new OobleckDecoder(weights, batchSize, latentLength);
 *
 * Model encoderModel = new Model(audioShape);
 * encoderModel.add(encoderBlock);
 *
 * Model decoderModel = new Model(latentShape);
 * decoderModel.add(decoderBlock);
 *
 * // Create AutoEncoder wrapper
 * AutoEncoder autoEncoder = new CompiledModelAutoEncoder(
 *     encoderModel.compile(false),
 *     decoderModel.compile(false),
 *     44100,   // audio sample rate
 *     21.5,    // latent sample rate
 *     11.0     // max duration
 * );
 * }</pre>
 *
 * <h2>Encoder-only construction</h2>
 *
 * <p>The encode-only audio paths — encoding a library of clips or a seed clip — never decode, so
 * the decoder they would otherwise compile beside the encoder only wastes its layer buffers. The
 * {@link #encoderOnly(SAMEAutoEncoder, int, int, double, double) encoderOnly} factories compile a
 * {@link SAMEAutoEncoder} with no decoder {@link Model} at all: the resulting instance reports the
 * same rates and audio shape as the equivalent {@link #of(SAMEAutoEncoder, int, int, double, double)
 * of} build, but {@link #getDecoder()} is {@code null} and {@link #decode(Producer)} throws
 * {@link UnsupportedOperationException}. The {@link #CompiledModelAutoEncoder(CompiledModel, double,
 * double, double) decoder-only} constructor is the symmetric case for generation-only use, where
 * {@link #encode(Producer)} is the unsupported direction.
 *
 * @see AutoEncoder
 * @see CompiledModel
 * @author Michael Murray
 */
public class CompiledModelAutoEncoder implements AutoEncoder, CodeFeatures {

	/** The compiled encoder model that maps audio to latent space. */
	private final CompiledModel encoder;

	/** The compiled decoder model that maps latent space back to audio. */
	private final CompiledModel decoder;

	/** Audio sample rate in Hz. */
	private final double sampleRate;

	/** Sample rate of the latent space (latent time steps per second). */
	private final double latentSampleRate;

	/** Maximum audio duration in seconds that this autoencoder can process. */
	private final double maxDuration;

	/**
	 * Creates an AutoEncoder from compiled encoder and decoder models.
	 *
	 * @param encoder Compiled encoder model
	 * @param decoder Compiled decoder model
	 * @param sampleRate Audio sample rate (e.g., 44100)
	 * @param latentSampleRate Latent sample rate (samples per second in latent space)
	 * @param maxDuration Maximum audio duration in seconds
	 */
	public CompiledModelAutoEncoder(CompiledModel encoder, CompiledModel decoder,
									double sampleRate, double latentSampleRate,
									double maxDuration) {
		this.encoder = encoder;
		this.decoder = decoder;
		this.sampleRate = sampleRate;
		this.latentSampleRate = latentSampleRate;
		this.maxDuration = maxDuration;
	}

	/**
	 * Compiles a {@link SAMEAutoEncoder} for a fixed clip length into an {@link AutoEncoder}: the
	 * encoder maps {@code [batch, channels, samples]} audio to {@code [batch, latentDim, latentLen]}
	 * latents and the decoder maps them back, with the latent rate derived from the autoencoder's
	 * downsampling ratio.
	 *
	 * @param autoencoder the autoencoder definition
	 * @param batchSize   the number of clips processed together
	 * @param samples     the clip length in samples, aligned per {@link SAMEAutoEncoder#alignedAudioLength(int)}
	 * @param sampleRate  the audio sample rate in Hz
	 * @param maxDuration the maximum duration in seconds this autoencoder is used for
	 * @return the compiled autoencoder
	 */
	public static CompiledModelAutoEncoder of(SAMEAutoEncoder autoencoder, int batchSize, int samples,
											  double sampleRate, double maxDuration) {
		return build(autoencoder, batchSize, samples, sampleRate, maxDuration, true);
	}

	/**
	 * Compiles a {@link SAMEAutoEncoder} for a fixed clip length into an <em>encoder-only</em>
	 * {@link AutoEncoder}: the encoder maps {@code [batch, channels, samples]} audio to
	 * {@code [batch, latentDim, latentLen]} latents exactly as {@link #of(SAMEAutoEncoder, int, int,
	 * double, double)}, but no decoder {@link Model} is constructed or compiled, so its layer buffers
	 * are never allocated. The resulting instance reports the same rates and audio shape as the
	 * equivalent {@code of(...)} build; its {@link #getDecoder()} is {@code null} and {@link
	 * #decode(Producer)} throws {@link UnsupportedOperationException}. This is for the encode-only
	 * audio paths (encoding a library of clips, encoding a seed clip) that never decode.
	 *
	 * @param autoencoder the autoencoder definition
	 * @param batchSize   the number of clips processed together
	 * @param samples     the clip length in samples, aligned per {@link SAMEAutoEncoder#alignedAudioLength(int)}
	 * @param sampleRate  the audio sample rate in Hz
	 * @param maxDuration the maximum duration in seconds this autoencoder is used for
	 * @return the compiled encoder-only autoencoder
	 */
	public static CompiledModelAutoEncoder encoderOnly(SAMEAutoEncoder autoencoder, int batchSize, int samples,
													   double sampleRate, double maxDuration) {
		return build(autoencoder, batchSize, samples, sampleRate, maxDuration, false);
	}

	/**
	 * Shared build for the {@link #of(SAMEAutoEncoder, int, int, double, double) of} and
	 * {@link #encoderOnly(SAMEAutoEncoder, int, int, double, double) encoderOnly} factories. The
	 * encoder {@link Model} is always built and compiled; the decoder is built and compiled only when
	 * {@code includeDecoder} is {@code true}, otherwise it is left {@code null} so its layer buffers
	 * are never allocated. The latent sample rate is derived from the autoencoder's downsampling ratio
	 * in both cases.
	 *
	 * @param autoencoder    the autoencoder definition
	 * @param batchSize      the number of clips processed together
	 * @param samples        the clip length in samples
	 * @param sampleRate     the audio sample rate in Hz
	 * @param maxDuration    the maximum duration in seconds this autoencoder is used for
	 * @param includeDecoder whether to construct and compile the decoder
	 * @return the compiled autoencoder
	 */
	private static CompiledModelAutoEncoder build(SAMEAutoEncoder autoencoder, int batchSize, int samples,
												  double sampleRate, double maxDuration, boolean includeDecoder) {
		Model encoder = new Model(new TraversalPolicy(batchSize, autoencoder.getChannels(), samples));
		encoder.add(autoencoder.encoder(batchSize, samples));

		CompiledModel compiledDecoder = null;
		if (includeDecoder) {
			int latentLen = autoencoder.latentLength(samples);
			Model decoder = new Model(new TraversalPolicy(batchSize, autoencoder.getLatentDim(), latentLen));
			decoder.add(autoencoder.decoder(batchSize, latentLen));
			compiledDecoder = decoder.compile(false);
		}

		return new CompiledModelAutoEncoder(encoder.compile(false), compiledDecoder,
				sampleRate, sampleRate / autoencoder.getDownsamplingRatio(), maxDuration);
	}

	/**
	 * Compiles a {@link SAMEAutoEncoder} into an {@link AutoEncoder} for clips of {@code maxDuration}
	 * seconds: the clip length is the autoencoder's
	 * {@link SAMEAutoEncoder#alignedAudioLength(double, double) aligned length} for that duration at
	 * {@code sampleRate}.
	 *
	 * @param autoencoder the autoencoder definition
	 * @param batchSize   the number of clips processed together
	 * @param sampleRate  the audio sample rate in Hz
	 * @param maxDuration the clip duration in seconds the encoder and decoder are compiled for
	 * @return the compiled autoencoder
	 * @throws IllegalArgumentException if {@code maxDuration} or {@code sampleRate} is not positive and
	 *                                  finite, or their product underflows to zero or exceeds
	 *                                  {@link Integer#MAX_VALUE} samples, or rounding that product up to
	 *                                  an aligned clip length overflows {@link Integer#MAX_VALUE}
	 * @see #of(SAMEAutoEncoder, int, int, double, double)
	 */
	public static CompiledModelAutoEncoder of(SAMEAutoEncoder autoencoder, int batchSize,
											  double sampleRate, double maxDuration) {
		return of(autoencoder, batchSize, autoencoder.alignedAudioLength(sampleRate, maxDuration),
				sampleRate, maxDuration);
	}

	/**
	 * Compiles a {@link SAMEAutoEncoder} into an <em>encoder-only</em> {@link AutoEncoder} for clips
	 * of {@code maxDuration} seconds, with no decoder compiled. The clip length is the autoencoder's
	 * {@link SAMEAutoEncoder#alignedAudioLength(double, double) aligned length} for that duration at
	 * {@code sampleRate}, exactly as {@link #of(SAMEAutoEncoder, int, double, double)}.
	 *
	 * @param autoencoder the autoencoder definition
	 * @param batchSize   the number of clips processed together
	 * @param sampleRate  the audio sample rate in Hz
	 * @param maxDuration the clip duration in seconds the encoder is compiled for
	 * @return the compiled encoder-only autoencoder
	 * @throws IllegalArgumentException if {@code maxDuration} or {@code sampleRate} is not positive and
	 *                                  finite, or their product underflows to zero or exceeds
	 *                                  {@link Integer#MAX_VALUE} samples, or rounding that product up to
	 *                                  an aligned clip length overflows {@link Integer#MAX_VALUE}
	 * @see #encoderOnly(SAMEAutoEncoder, int, int, double, double)
	 */
	public static CompiledModelAutoEncoder encoderOnly(SAMEAutoEncoder autoencoder, int batchSize,
													   double sampleRate, double maxDuration) {
		return encoderOnly(autoencoder, batchSize, autoencoder.alignedAudioLength(sampleRate, maxDuration),
				sampleRate, maxDuration);
	}

	/**
	 * Creates an AutoEncoder with only a decoder (for generation-only use cases).
	 *
	 * @param decoder Compiled decoder model
	 * @param sampleRate Audio sample rate (e.g., 44100)
	 * @param latentSampleRate Latent sample rate
	 * @param maxDuration Maximum audio duration in seconds
	 */
	public CompiledModelAutoEncoder(CompiledModel decoder,
									double sampleRate, double latentSampleRate,
									double maxDuration) {
		this(null, decoder, sampleRate, latentSampleRate, maxDuration);
	}

	@Override
	public double getSampleRate() {
		return sampleRate;
	}

	@Override
	public double getLatentSampleRate() {
		return latentSampleRate;
	}

	@Override
	public double getMaximumDuration() {
		return maxDuration;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The latent has the shape the encoder was compiled to produce. It is the encoder's one
	 * output collection, which the next encode overwrites.</p>
	 */
	@Override
	public Producer<PackedCollection> encode(Producer<PackedCollection> input) {
		if (encoder == null) {
			throw new UnsupportedOperationException("This AutoEncoder does not have an encoder");
		}

		return func(encoder.getOutputShape(), in -> args -> encoder.forward(in[0]), input);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The audio has the shape the decoder was compiled to produce. It is the decoder's one
	 * output collection, which the next decode overwrites.</p>
	 */
	@Override
	public Producer<PackedCollection> decode(Producer<PackedCollection> latent) {
		if (decoder == null) {
			throw new UnsupportedOperationException("This AutoEncoder does not have a decoder");
		}

		return func(decoder.getOutputShape(), in -> args -> decoder.forward(in[0]), latent);
	}

	/**
	 * Returns the underlying encoder model, or null if not available.
	 *
	 * @return The encoder CompiledModel
	 */
	public CompiledModel getEncoder() {
		return encoder;
	}

	/**
	 * Returns the {@code [batch, channels, samples]} audio shape the encoder was compiled for,
	 * which every input to {@link #encode(Producer)} must match.
	 *
	 * @return the encoder's input shape
	 * @throws UnsupportedOperationException if this AutoEncoder has no encoder
	 */
	public TraversalPolicy getAudioShape() {
		if (encoder == null) {
			throw new UnsupportedOperationException("This AutoEncoder does not have an encoder");
		}

		return encoder.getInputShape();
	}

	/**
	 * Returns the underlying decoder model, or {@code null} for an encoder-only instance (one built
	 * through {@link #encoderOnly(SAMEAutoEncoder, int, int, double, double)} or the decoder-less
	 * constructor), for which no decoder was compiled and {@link #decode(Producer)} is unsupported.
	 *
	 * @return the decoder CompiledModel, or {@code null} if none was compiled
	 */
	public CompiledModel getDecoder() {
		return decoder;
	}

	@Override
	public void destroy() {
		if (encoder != null) {
			encoder.destroy();
		}
		if (decoder != null) {
			decoder.destroy();
		}
	}
}
