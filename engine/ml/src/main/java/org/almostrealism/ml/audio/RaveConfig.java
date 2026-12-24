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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The sizes of a {@link RaveAutoEncoder}, and the weights that follow from them: what each is
 * called and shaped in a published checkpoint, and what the stages of {@code /pdsl/audio/rave.pdsl}
 * call it.
 *
 * <p>The checkpoint names a layer by its position in nested lists ({@code encoder.net.3}), the
 * asset by its role ({@code encoder.stage0.down}). {@link #getLayers()} is the one place the two are
 * paired. A layer the checkpoint stores weight-normalized is listed by
 * {@link #weightShapes()} as {@code weight_g} and {@code weight_v}, and {@link RaveAutoEncoder}
 * accepts a plain {@code weight} in their place, since an exported model may have folded the two
 * together.</p>
 *
 * @see RaveAutoEncoder
 */
public class RaveConfig {

	/** Checkpoint key of the filter bank's filters. */
	public static final String FILTER_BANK = "pqmf.hk";

	/** The number of convolutions in the noise branch. */
	private static final int NOISE_LAYERS = 3;

	/** The number of residual units in a decoder stage. */
	private static final int RESIDUAL_UNITS = 3;

	/** The number of sub-bands. */
	private final int bands;

	/** The number of filter bank taps per sub-band sample. */
	private final int tapsPerBand;

	/** The channels of the first encoder stage, and of the last decoder stage. */
	private final int capacity;

	/** The stride of each encoder stage; the decoder's are the reverse. */
	private final int[] ratios;

	/** The number of latent channels. */
	private final int latentDim;

	/** The stride of each convolution of the noise branch. */
	private final int noiseStride;

	/** The number of frequencies the noise branch controls in each sub-band. */
	private final int noiseBins;

	/** The layers with weights, by the name the asset's stages give them. */
	private final Map<String, Layer> layers;

	/**
	 * Creates a configuration.
	 *
	 * @param bands       the number of sub-bands
	 * @param tapsPerBand the number of filter bank taps per sub-band sample
	 * @param capacity    the channels of the first encoder stage, doubled by every stage
	 * @param ratios      the stride of each encoder stage, all even
	 * @param latentDim   the number of latent channels
	 * @param noiseStride the stride of each of the three convolutions of the noise branch
	 * @param noiseBins   the number of frequencies the noise branch controls in each sub-band
	 * @throws IllegalArgumentException if a stride is odd, a latent frame does not hold a whole number
	 *                                  of noise frames, or a noise frame is too short for its filter
	 */
	public RaveConfig(int bands, int tapsPerBand, int capacity, int[] ratios, int latentDim,
					  int noiseStride, int noiseBins) {
		this.bands = bands;
		this.tapsPerBand = tapsPerBand;
		this.capacity = capacity;
		this.ratios = ratios.clone();
		this.latentDim = latentDim;
		this.noiseStride = noiseStride;
		this.noiseBins = noiseBins;

		for (int ratio : ratios) {
			if (ratio < 2 || ratio % 2 != 0) {
				throw new IllegalArgumentException("Stage strides must be even, not " + ratio);
			}
		}

		if (getSubbandRatio() % getNoiseFrame() != 0) {
			throw new IllegalArgumentException("A latent frame of " + getSubbandRatio()
					+ " sub-band samples is not a whole number of noise frames of " + getNoiseFrame());
		} else if (getNoiseFrame() < 2 * (noiseBins - 1)) {
			throw new IllegalArgumentException("A noise frame of " + getNoiseFrame()
					+ " samples cannot hold a filter with " + noiseBins + " frequencies");
		}

		this.layers = Collections.unmodifiableMap(createLayers());
	}

	/**
	 * The configuration of the original paper, at 48 kHz: 16 sub-bands, 64 channels doubled by each
	 * of four stages with strides 4, 4, 4 and 2, and 128 latent channels, one latent frame for every
	 * 2048 samples.
	 *
	 * @return the configuration
	 */
	public static RaveConfig published() {
		return new RaveConfig(16, 32, 64, new int[] {4, 4, 4, 2}, 128, 4, 5);
	}

	/**
	 * Pairs every layer's role with its checkpoint name.
	 *
	 * @return the layers, by role
	 */
	private Map<String, Layer> createLayers() {
		int stages = ratios.length;
		int widest = capacity << stages;
		Map<String, Layer> result = new LinkedHashMap<>();

		result.put("encoder.input", Layer.convolution("encoder.net.0", false, capacity, bands, 7));
		for (int i = 0; i < stages; i++) {
			int channels = capacity << i;
			result.put("encoder.stage" + i + ".norm", new Layer("encoder.net." + (3 * i + 1),
					new TraversalPolicy(channels), channels, false, true));
			result.put("encoder.stage" + i + ".down", Layer.convolution("encoder.net." + (3 * i + 3), false,
					2 * channels, channels, 2 * ratios[i] + 1));
		}
		result.put("encoder.output", Layer.convolution("encoder.net." + (3 * stages + 2), false,
				2 * latentDim, widest / 2, 5));

		result.put("decoder.input", Layer.convolution("decoder.net.0", true, widest, latentDim, 7));
		for (int i = 0; i < stages; i++) {
			int channels = widest >> (i + 1);
			String stage = "decoder.stage" + i;
			// A transposed convolution's weight has the input channels first
			result.put(stage + ".up", new Layer("decoder.net." + (2 * i + 1) + ".net.1",
					new TraversalPolicy(2 * channels, channels, 2 * getDecoderRatio(i)), channels, true, false));
			for (int u = 0; u < RESIDUAL_UNITS; u++) {
				String unit = "decoder.net." + (2 * i + 2) + ".net." + u + ".aligned.branches.0.";
				result.put(stage + ".unit" + u + ".dilated", Layer.convolution(unit + 1, true, channels, channels, 3));
				result.put(stage + ".unit" + u + ".plain", Layer.convolution(unit + 3, true, channels, channels, 3));
			}
		}

		String branches = "decoder.synth.branches.";
		result.put("synthesis.waveform", Layer.convolution(branches + 0, true, bands, capacity, 7));
		result.put("synthesis.loudness", Layer.convolution(branches + 1, true, 1, capacity, 3));
		for (int i = 0; i < NOISE_LAYERS; i++) {
			result.put("synthesis.noise.conv" + i, Layer.convolution(branches + "2.net." + 2 * i, false,
					i == NOISE_LAYERS - 1 ? bands * noiseBins : capacity, capacity, 3));
		}

		return result;
	}

	/**
	 * Returns every layer that has weights, by the name the stages of the asset give it.
	 *
	 * @return the layers, in the order a signal passes them
	 */
	public Map<String, Layer> getLayers() { return layers; }

	/**
	 * Returns the shape of every weight the model reads from a published checkpoint, by its key there.
	 *
	 * @return the shapes, by checkpoint key
	 */
	public Map<String, TraversalPolicy> weightShapes() {
		Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
		shapes.put(FILTER_BANK, new TraversalPolicy(bands, bands * tapsPerBand));
		layers.values().forEach(layer -> shapes.putAll(layer.weightShapes()));
		return shapes;
	}

	/** Returns the number of sub-bands. */
	public int getBands() { return bands; }

	/** Returns the number of filter bank taps per sub-band sample. */
	public int getTapsPerBand() { return tapsPerBand; }

	/** Returns the channels of the first encoder stage. */
	public int getCapacity() { return capacity; }

	/** Returns the number of encoder stages, and of decoder stages. */
	public int getStages() { return ratios.length; }

	/**
	 * Returns the stride of an encoder stage.
	 *
	 * @param stage the stage, from zero
	 * @return its stride
	 */
	public int getEncoderRatio(int stage) { return ratios[stage]; }

	/**
	 * Returns the stride of a decoder stage.
	 *
	 * @param stage the stage, from zero
	 * @return its stride
	 */
	public int getDecoderRatio(int stage) { return ratios[ratios.length - 1 - stage]; }

	/** Returns the number of latent channels. */
	public int getLatentDim() { return latentDim; }

	/** Returns the stride of each convolution of the noise branch. */
	public int getNoiseStride() { return noiseStride; }

	/** Returns the number of frequencies the noise branch controls in each sub-band. */
	public int getNoiseBins() { return noiseBins; }

	/** Returns the number of sub-band samples each filter of the noise branch covers. */
	public int getNoiseFrame() { return noiseStride * noiseStride * noiseStride; }

	/** Returns the number of sub-band samples per latent frame. */
	public int getSubbandRatio() {
		int ratio = 1;
		for (int r : ratios) ratio *= r;
		return ratio;
	}

	/** Returns the number of audio samples per latent frame. */
	public int getDownsamplingRatio() { return bands * getSubbandRatio(); }

	/**
	 * Returns the smallest number of samples, at least as many as given, that is a whole number of
	 * latent frames. Callers pad audio with zeros to this length.
	 *
	 * @param samples a number of samples
	 * @return the aligned number
	 */
	public int alignedAudioLength(int samples) {
		int ratio = getDownsamplingRatio();
		return Math.multiplyExact(Math.floorDiv(Math.addExact(samples, ratio - 1), ratio), ratio);
	}

	/**
	 * Returns the shape of the excitation of the noise branch.
	 *
	 * @param batch  the batch size
	 * @param frames the number of latent frames
	 * @return {@code [batch, bands, sub-band samples]}
	 */
	public TraversalPolicy excitationShape(int batch, int frames) {
		return new TraversalPolicy(batch, bands, frames * getSubbandRatio());
	}

	/**
	 * A layer with weights: its checkpoint name, the shape of its {@code weight} and how the
	 * checkpoint stores it.
	 */
	public static class Layer {
		/** The layer's checkpoint name, the prefix of its keys. */
		private final String key;

		/** The shape of the layer's effective weight. */
		private final TraversalPolicy weightShape;

		/** The number of bias values. */
		private final int biases;

		/** Whether the checkpoint stores the weight as a magnitude and a direction. */
		private final boolean weightNormalized;

		/** Whether the layer is a batch normalization, which also has recorded statistics. */
		private final boolean batchNorm;

		/**
		 * Creates a layer.
		 *
		 * @param key              the checkpoint name
		 * @param weightShape      the shape of the effective weight
		 * @param biases           the number of bias values
		 * @param weightNormalized whether the weight is stored as a magnitude and a direction
		 * @param batchNorm        whether the layer has recorded statistics
		 */
		private Layer(String key, TraversalPolicy weightShape, int biases,
					  boolean weightNormalized, boolean batchNorm) {
			this.key = key;
			this.weightShape = weightShape;
			this.biases = biases;
			this.weightNormalized = weightNormalized;
			this.batchNorm = batchNorm;
		}

		/**
		 * Creates a convolution.
		 *
		 * @param key              the checkpoint name
		 * @param weightNormalized whether the weight is stored as a magnitude and a direction
		 * @param out              the output channels
		 * @param in               the input channels
		 * @param kernel           the kernel size
		 * @return the layer
		 */
		private static Layer convolution(String key, boolean weightNormalized, int out, int in, int kernel) {
			return new Layer(key, new TraversalPolicy(out, in, kernel), out, weightNormalized, false);
		}

		/** Returns the layer's checkpoint name, the prefix of its keys. */
		public String getKey() { return key; }

		/** Returns whether the checkpoint stores the weight as a magnitude and a direction. */
		public boolean isWeightNormalized() { return weightNormalized; }

		/**
		 * Returns the tensors the layer uses, by the last part of their name, which the checkpoint and
		 * the asset share.
		 *
		 * @return the shapes, by name
		 */
		public Map<String, TraversalPolicy> parameterShapes() {
			Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
			shapes.put("weight", weightShape);
			shapes.put("bias", new TraversalPolicy(biases));
			if (batchNorm) {
				shapes.put("running_mean", weightShape);
				shapes.put("running_var", weightShape);
			}
			return shapes;
		}

		/**
		 * Returns the tensors the checkpoint stores for the layer, by their full key.
		 *
		 * @return the shapes, by checkpoint key
		 */
		public Map<String, TraversalPolicy> weightShapes() {
			Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
			parameterShapes().forEach((name, shape) -> {
				if (weightNormalized && "weight".equals(name)) {
					shapes.put(key + ".weight_g", new TraversalPolicy(weightShape.length(0), 1, 1));
					shapes.put(key + ".weight_v", weightShape);
				} else {
					shapes.put(key + "." + name, shape);
				}
			});
			return shapes;
		}
	}
}
