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

package org.almostrealism.ml.rave;

import io.almostrealism.collect.TraversalPolicy;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The hyperparameters of a RAVE autoencoder in its first published form (Caillon and Esling,
 * "RAVE: A variational autoencoder for fast and high-quality neural audio synthesis", 2021; the
 * {@code v1} configuration of the reference implementation), and the checkpoint layout they imply.
 *
 * <p>The audio is split into {@link #getBands()} bands by a multiband filter bank. The encoder
 * maps the bands to {@link #getCapacity()} channels, then each of its stages normalizes, applies
 * a leaky ReLU and downsamples by one of {@link #getRatios()} while doubling the channels; a
 * grouped convolution produces the {@code 2 * latentSize} channels of the posterior's mean and
 * scale. The decoder maps the latent to {@code capacity * 2^stages} channels and runs the stages
 * in reverse, each upsampling by its ratio, halving the channels and refining with a stack of
 * dilated residual layers, before three branches form the bands: a waveform, a loudness envelope
 * and filtered noise. See {@code engine/ml/docs/rave.md}.</p>
 *
 * <p>{@link #checkpointShapes} names every parameter the published checkpoints store, with its
 * shape: the key mapping from the reference implementation's module names to this
 * implementation's layers.</p>
 *
 * @see RaveEncoder
 * @see RaveDecoder
 * @see Rave
 */
public class RaveConfig {

	/** The negative slope of every leaky ReLU of the network. */
	public static final double LEAKY_SLOPE = 0.2;

	/** The epsilon of the encoder's batch normalizations (the reference default). */
	public static final double BATCH_NORM_EPSILON = 1e-5;

	/** The kernel size of the input projections and the waveform output. */
	public static final int PROJECTION_KERNEL = 7;

	/** The kernel size of the encoder's output convolution. */
	public static final int LATENT_KERNEL = 5;

	/** The kernel size of the loudness output and of the noise generator's convolutions. */
	public static final int SMALL_KERNEL = 3;

	/** The offset subtracted from the noise generator's output before its amplitude non-linearity. */
	public static final double NOISE_OFFSET = -5.0;

	/** The sample rate of the audio, in Hz. */
	private final int sampleRate;

	/** The number of bands of the multiband decomposition. */
	private final int bands;

	/** The channel count of the encoder's first stage and of the decoder's last. */
	private final int capacity;

	/** The number of latent channels. */
	private final int latentSize;

	/** The resampling ratio of each encoder stage, in encoder order. */
	private final int[] ratios;

	/** The kernel size of the decoder's residual layers. */
	private final int residualKernel;

	/** The dilation of the first convolution of each residual layer of a decoder stage. */
	private final int[] dilations;

	/** The downsampling ratio of each convolution of the noise generator. */
	private final int[] noiseRatios;

	/** The number of frequency bins of the noise filter of each band. */
	private final int noiseBands;

	/** Whether the decoder adds filtered noise to its waveform. */
	private final boolean useNoise;

	/**
	 * Creates a configuration.
	 *
	 * @param sampleRate     the audio sample rate in Hz
	 * @param bands          the number of bands of the multiband decomposition
	 * @param capacity       the channel count of the encoder's first stage
	 * @param latentSize     the number of latent channels
	 * @param ratios         the resampling ratio of each stage, in encoder order
	 * @param residualKernel the kernel size of the decoder's residual layers
	 * @param dilations      the dilation of each residual layer of a decoder stage
	 * @param noiseRatios    the downsampling ratio of each noise generator convolution
	 * @param noiseBands     the number of noise filter bins per band
	 * @param useNoise       whether the decoder adds filtered noise
	 */
	public RaveConfig(int sampleRate, int bands, int capacity, int latentSize, int[] ratios,
					  int residualKernel, int[] dilations, int[] noiseRatios, int noiseBands,
					  boolean useNoise) {
		this.sampleRate = sampleRate;
		this.bands = bands;
		this.capacity = capacity;
		this.latentSize = latentSize;
		this.ratios = ratios.clone();
		this.residualKernel = residualKernel;
		this.dilations = dilations.clone();
		this.noiseRatios = noiseRatios.clone();
		this.noiseBands = noiseBands;
		this.useNoise = useNoise;
	}

	/**
	 * The {@code v1} configuration of the reference implementation, the architecture of the
	 * paper: 44.1 kHz audio in 16 bands, capacity 64, 128 latent channels, ratios 4, 4, 4, 2,
	 * residual dilations 1, 3, 5 with kernel 3, and a noise generator of ratios 4, 4, 4 with 5
	 * bins per band.
	 *
	 * @return the configuration
	 */
	public static RaveConfig v1() {
		// TODO(review): verify the residual dilations (1, 3, 5) against the v1 ResidualStack, which may use 3**i (1, 3, 9)
		return new RaveConfig(44100, 16, 64, 128, new int[] { 4, 4, 4, 2 }, 3,
				new int[] { 1, 3, 5 }, new int[] { 4, 4, 4 }, 5, true);
	}

	/**
	 * Returns the audio sample rate in Hz.
	 *
	 * @return the audio sample rate in Hz
	 */
	public int getSampleRate() { return sampleRate; }

	/**
	 * Returns the number of bands of the multiband decomposition.
	 *
	 * @return the number of bands of the multiband decomposition
	 */
	public int getBands() { return bands; }

	/**
	 * Returns the channel count of the encoder's first stage.
	 *
	 * @return the channel count of the encoder's first stage
	 */
	public int getCapacity() { return capacity; }

	/**
	 * Returns the number of latent channels.
	 *
	 * @return the number of latent channels
	 */
	public int getLatentSize() { return latentSize; }

	/**
	 * Returns the resampling ratio of each stage, in encoder order.
	 *
	 * @return the resampling ratio of each stage, in encoder order
	 */
	public int[] getRatios() { return ratios.clone(); }

	/**
	 * Returns the kernel size of the decoder's residual layers.
	 *
	 * @return the kernel size of the decoder's residual layers
	 */
	public int getResidualKernel() { return residualKernel; }

	/**
	 * Returns the dilation of each residual layer of a decoder stage.
	 *
	 * @return the dilation of each residual layer of a decoder stage
	 */
	public int[] getDilations() { return dilations.clone(); }

	/**
	 * Returns the downsampling ratio of each noise generator convolution.
	 *
	 * @return the downsampling ratio of each noise generator convolution
	 */
	public int[] getNoiseRatios() { return noiseRatios.clone(); }

	/**
	 * Returns the number of noise filter bins per band.
	 *
	 * @return the number of noise filter bins per band
	 */
	public int getNoiseBands() { return noiseBands; }

	/**
	 * Returns whether the decoder adds filtered noise.
	 *
	 * @return whether the decoder adds filtered noise
	 */
	public boolean isUseNoise() { return useNoise; }

	/**
	 * Returns the number of audio samples per latent frame: the band count times the product of
	 * the ratios.
	 *
	 * @return the samples per latent frame
	 */
	public int getHopLength() {
		return bands * Arrays.stream(ratios).reduce(1, (a, b) -> a * b);
	}

	/**
	 * Returns the number of band-rate samples per frame of the noise generator: the product of
	 * its ratios.
	 *
	 * @return the noise frame length
	 */
	public int getNoiseFrameLength() {
		return Arrays.stream(noiseRatios).reduce(1, (a, b) -> a * b);
	}

	/**
	 * Returns the shape of the uniform noise the decoder's noise branch shapes for
	 * {@code frames} latent frames: {@code [batch, noiseFrames, bands, noiseFrameLength]}, where a
	 * noise frame is {@link #getNoiseFrameLength()} band-rate samples.
	 *
	 * @param batch  the batch size
	 * @param frames the number of latent frames
	 * @return the noise shape
	 */
	public TraversalPolicy noiseShape(int batch, int frames) {
		int bandRate = frames * getHopLength() / bands;
		int frameLength = getNoiseFrameLength();
		return new TraversalPolicy(batch, bandRate / frameLength, bands, frameLength);
	}

	/**
	 * Returns the channel count at the input of encoder stage {@code stage}, which is also the
	 * output of decoder stage {@code stages - 1 - stage}: {@code capacity * 2^stage}. With
	 * {@code stage == ratios.length} it is the encoder's widest width and the decoder's input
	 * width.
	 *
	 * @param stage the encoder stage
	 * @return the channel count
	 */
	public int width(int stage) {
		return capacity << stage;
	}

	/**
	 * Returns the published name of encoder layer {@code index}: the reference encoder is a
	 * sequence {@code encoder.encoder.net} of an input convolution, a batch normalization, leaky
	 * ReLU and strided convolution per stage, a leaky ReLU and the output convolution.
	 *
	 * @param index the position in the sequence
	 * @return the key prefix
	 */
	public String encoderLayer(int index) {
		return "encoder.encoder.net." + index;
	}

	/**
	 * Returns the published name of decoder layer {@code index}: the reference decoder is a
	 * sequence {@code decoder.net} of an input convolution followed by an upsampling layer and a
	 * residual stack per stage.
	 *
	 * @param index the position in the sequence
	 * @return the key prefix
	 */
	public String decoderLayer(int index) {
		return "decoder.net." + index;
	}

	/**
	 * Returns the published name of convolution {@code conv} (0 or 1) of residual layer
	 * {@code layer} of decoder stage {@code stage}. In the reference each residual layer is a
	 * residual wrapper aligning a sequence of leaky ReLU, convolution, leaky ReLU and convolution
	 * against the identity, inside a residual block inside a residual stack, hence the depth of
	 * the name.
	 *
	 * @param stage the decoder stage
	 * @param layer the residual layer within the stage
	 * @param conv  0 for the dilated convolution, 1 for the second
	 * @return the key prefix
	 */
	public String residualConvolution(int stage, int layer, int conv) {
		return decoderLayer(2 + 2 * stage) + ".net.branches.0.net." + layer
				+ ".net.aligned.branches.0." + (1 + 2 * conv);
	}

	/**
	 * Returns the published name of the decoder's output branch {@code branch}: 0 is the
	 * waveform convolution, 1 the loudness convolution and 2 the noise generator.
	 *
	 * @param branch the branch
	 * @return the key prefix
	 */
	public String synthesisBranch(int branch) {
		return "decoder.synth.branches." + branch;
	}

	/**
	 * Returns every parameter a published checkpoint of this configuration stores, keyed by its
	 * published name, with its shape: the key mapping this implementation reads. The decoder's
	 * convolutions are weight-normalized in a training checkpoint, which stores each as a
	 * {@code weight_g} magnitude and a {@code weight_v} direction; an exported model stores the
	 * folded {@code weight}. This map names the training form; {@link RaveEncoder} and
	 * {@link RaveDecoder} accept either. Buffers that carry no parameter (the bank's prototype
	 * and its derived convolutions, batch counts, warm-up flags, streaming caches) are left out.
	 *
	 * @param bankTaps the tap count of the multiband filter bank
	 * @return the published names and shapes, in network order
	 */
	public Map<String, int[]> checkpointShapes(int bankTaps) {
		Map<String, int[]> shapes = new LinkedHashMap<>();
		shapes.put("pqmf.hk", new int[] { bands, bankTaps });

		shapes.put(encoderLayer(0) + ".weight", new int[] { capacity, bands, PROJECTION_KERNEL });
		for (int i = 0; i < ratios.length; i++) {
			String norm = encoderLayer(1 + 3 * i);
			for (String p : new String[] { "weight", "bias", "running_mean", "running_var" }) {
				shapes.put(norm + "." + p, new int[] { width(i) });
			}
			shapes.put(encoderLayer(3 + 3 * i) + ".weight", new int[] { width(i + 1), width(i), 2 * ratios[i] + 1 });
		}
		shapes.put(encoderLayer(3 * ratios.length + 2) + ".weight",
				new int[] { 2 * latentSize, width(ratios.length) / 2, LATENT_KERNEL });

		int stages = ratios.length;
		appendWeightNormalized(shapes, decoderLayer(0), new int[] { width(stages), latentSize, PROJECTION_KERNEL });
		for (int s = 0; s < stages; s++) {
			int in = width(stages - s);
			int out = width(stages - s - 1);
			int ratio = ratios[stages - 1 - s];
			appendWeightNormalized(shapes, decoderLayer(1 + 2 * s) + ".net.1", new int[] { in, out, 2 * ratio });
			for (int layer = 0; layer < dilations.length; layer++) {
				for (int conv = 0; conv < 2; conv++) {
					appendWeightNormalized(shapes, residualConvolution(s, layer, conv),
							new int[] { out, out, residualKernel });
				}
			}
		}

		int last = width(0);
		appendWeightNormalized(shapes, synthesisBranch(0), new int[] { bands, last, PROJECTION_KERNEL });
		appendWeightNormalized(shapes, synthesisBranch(1), new int[] { 1, last, SMALL_KERNEL });
		if (useNoise) {
			for (int i = 0; i < noiseRatios.length; i++) {
				int out = i == noiseRatios.length - 1 ? bands * noiseBands : last;
				shapes.put(noiseConvolution(i) + ".weight", new int[] { out, last, SMALL_KERNEL });
			}
		}
		return shapes;
	}

	/**
	 * Returns the published name of convolution {@code index} of the noise generator, whose
	 * sequence interleaves its convolutions with leaky ReLUs.
	 *
	 * @param index the convolution
	 * @return the key prefix
	 */
	public String noiseConvolution(int index) {
		return synthesisBranch(2) + ".net." + (2 * index);
	}

	/**
	 * Adds the {@code weight_g} and {@code weight_v} parameters of a weight-normalized
	 * convolution: the magnitude holds one value per leading channel.
	 *
	 * @param shapes the map to add to
	 * @param prefix the convolution's key prefix
	 * @param shape  the convolution's weight shape
	 */
	private static void appendWeightNormalized(Map<String, int[]> shapes, String prefix, int[] shape) {
		shapes.put(prefix + ".weight_g", new int[] { shape[0], 1, 1 });
		shapes.put(prefix + ".weight_v", shape);
	}
}
