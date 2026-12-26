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
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.GroupNormPrimitiveTest;
import org.almostrealism.ml.UNetBlocksTest;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;

/**
 * The checkpoint layout of a {@code UNet2DConditionModel} for a {@link LatentDiffusionUNetConfig}: every
 * tensor's published name and shape, enumerated from the module's description independently of
 * {@link LatentDiffusionUNet}, and seeded synthetic weights under those names.
 *
 * <p>The enumeration follows the module's own channel bookkeeping: an encoder level's first residual
 * block reads the previous level's channels; a decoder level's residual block {@code j} reads the
 * previous decoder level's output (for {@code j == 0}) or its own channels, plus the skip connection,
 * which is the next-shallower encoder level's channels for the level's last block and the level's own
 * channels otherwise; a residual block has a 1x1 skip-path convolution exactly when its input and
 * output channels differ. The tests compare {@link LatentDiffusionUNet} against this layout, so a
 * naming or shape mistake in either shows up.</p>
 *
 * <p>{@link #reference} evaluates the network the layout describes on the host in double precision,
 * from the module's description and the host formulas of its blocks in {@link UNetBlocksTest}, so
 * the order in which {@link LatentDiffusionUNet} wires its blocks, skip connections and resamplers is
 * checked against an independent computation.</p>
 */
public class LatentDiffusionUNetWeightFixture implements CodeFeatures {

	/** The architecture whose layout this fixture describes. */
	private final LatentDiffusionUNetConfig config;

	/** Every tensor's name and shape, in the order the module declares them. */
	private final Map<String, TraversalPolicy> shapes;

	/**
	 * Enumerates the layout of {@code config}.
	 *
	 * @param config the architecture
	 */
	public LatentDiffusionUNetWeightFixture(LatentDiffusionUNetConfig config) {
		this.config = config;
		this.shapes = new LinkedHashMap<>();
		enumerate();
	}

	/**
	 * Returns every tensor's published name and shape.
	 *
	 * @return the layout, in declaration order
	 */
	public Map<String, TraversalPolicy> shapes() { return shapes; }

	/**
	 * Returns the number of parameters of the layout.
	 *
	 * @return the parameter count
	 */
	public long parameterCount() {
		return shapes.values().stream().mapToLong(TraversalPolicy::getTotalSizeLong).sum();
	}

	/**
	 * Draws seeded synthetic weights under the published names: normalization scales near one,
	 * biases and normalization shifts near zero, and every other tensor Gaussian with a standard
	 * deviation of one over the square root of its fan-in, so activations stay of order one through
	 * the network.
	 *
	 * @param seed the seed
	 * @return the weights
	 */
	public Map<String, PackedCollection> weights(long seed) {
		Random random = new Random(seed);
		Map<String, PackedCollection> weights = new LinkedHashMap<>();
		shapes.forEach((key, shape) -> {
			PackedCollection value = new PackedCollection(shape).randnFill(random);
			boolean vector = shape.getDimensions() == 1;
			double scale = vector ? 0.1 : 1.0 / Math.sqrt(shape.getTotalSize() / (double) shape.length(0));
			double offset = vector && key.endsWith(".weight") ? 1.0 : 0.0;
			weights.put(key, cp(value).multiply(scale).add(offset).into(value.traverseEach()).evaluate());
		});
		return weights;
	}

	/**
	 * Evaluates the network this layout describes on the host in double precision, following the
	 * description of the module rather than {@link LatentDiffusionUNet}: the sinusoidal features of the
	 * timestep embedded as the step index {@code t * trainTimesteps} and projected by the two-layer
	 * time embedding; the input convolution; per encoder level the residual blocks (each followed by
	 * a spatial transformer on a level with cross-attention) and, on every level but the last, the
	 * stride-2 downsampler, each saving its output; the middle block; per decoder level, deepest
	 * first, one more residual block than the encoder level, each reading the main path followed
	 * along the channels by the most recently saved output, and the nearest-neighbour upsampler on
	 * every level but the full-resolution one; and the closing normalization, SiLU and convolution.
	 *
	 * @param weights the weights under their published names
	 * @param x       the latent, {@code [1, inChannels, height, width]}
	 * @param t       the timestep as a fraction of the training schedule
	 * @param context the context, {@code [1, contextLength, crossAttentionDim]}
	 * @param mask    one validity value per context token
	 * @return the prediction, {@code [1, outChannels, height, width]}
	 */
	public double[] reference(Map<String, PackedCollection> weights, double[] x, double t,
							  double[] context, double[] mask) {
		Function<String, double[]> w = UNetBlocksTest.named(weights, "");
		int first = config.getChannels(0);
		double[] features = UNetBlocksTest.timestepFeatures(new double[] { t }, first, config.isFlipSinToCos(),
				config.getFreqShift(), config.getTrainTimesteps());
		double[] embedding = UNetBlocksTest.linear(UNetBlocksTest.silu(UNetBlocksTest.linear(features, 1,
						w.apply("time_embedding.linear_1.weight"), w.apply("time_embedding.linear_1.bias"))), 1,
				w.apply("time_embedding.linear_2.weight"), w.apply("time_embedding.linear_2.bias"));
		ReferencePass pass = new ReferencePass(w, UNetBlocksTest.silu(embedding), context, mask);

		pass.height = config.getLatentHeight();
		pass.width = config.getLatentWidth();
		pass.channels = first;
		pass.h = UNetBlocksTest.conv2d(x, 1, config.getInChannels(), pass.height, pass.width,
				w.apply("conv_in.weight"), w.apply("conv_in.bias"), first, 3, 1, 1);
		pass.skips.push(pass.h);

		int levels = config.getLevels();
		for (int level = 0; level < levels; level++) {
			String prefix = "down_blocks." + level;
			for (int j = 0; j < config.getLayersPerBlock(); j++) {
				pass.block(prefix, j, level, config.getChannels(level));
				pass.skips.push(pass.h);
			}

			if (level < levels - 1) {
				int height = (pass.height - 1) / 2 + 1;
				int width = (pass.width - 1) / 2 + 1;
				pass.h = UNetBlocksTest.conv2d(pass.h, 1, pass.channels, pass.height, pass.width,
						w.apply(prefix + ".downsamplers.0.conv.weight"), w.apply(prefix + ".downsamplers.0.conv.bias"),
						pass.channels, 3, 2, 1);
				pass.height = height;
				pass.width = width;
				pass.skips.push(pass.h);
			}
		}

		pass.resnet("mid_block.resnets.0", config.getChannels(levels - 1));
		pass.transformer("mid_block.attentions.0", config.getAttentionHeads(levels - 1));
		pass.resnet("mid_block.resnets.1", config.getChannels(levels - 1));

		for (int i = 0; i < levels; i++) {
			int level = levels - 1 - i;
			String prefix = "up_blocks." + i;
			for (int j = 0; j <= config.getLayersPerBlock(); j++) {
				double[] skip = pass.skips.pop();
				double[] joined = new double[pass.h.length + skip.length];
				System.arraycopy(pass.h, 0, joined, 0, pass.h.length);
				System.arraycopy(skip, 0, joined, pass.h.length, skip.length);
				pass.h = joined;
				pass.channels = joined.length / (pass.height * pass.width);
				pass.block(prefix, j, level, config.getChannels(level));
			}

			if (level > 0) {
				double[] upsampled = UNetBlocksTest.upsampleNearest(pass.h, pass.channels, pass.height, pass.width);
				pass.height *= 2;
				pass.width *= 2;
				pass.h = UNetBlocksTest.conv2d(upsampled, 1, pass.channels, pass.height, pass.width,
						w.apply(prefix + ".upsamplers.0.conv.weight"), w.apply(prefix + ".upsamplers.0.conv.bias"),
						pass.channels, 3, 1, 1);
			}
		}

		if (!pass.skips.isEmpty()) {
			throw new IllegalStateException(pass.skips.size() + " saved outputs were not joined");
		}

		double[] normalized = UNetBlocksTest.silu(GroupNormPrimitiveTest.hostGroupNorm(
				new TraversalPolicy(1, pass.channels, pass.height, pass.width), config.getNormGroups(),
				config.getNormEpsilon(), pass.h, w.apply("conv_norm_out.weight"), w.apply("conv_norm_out.bias")));
		return UNetBlocksTest.conv2d(normalized, 1, pass.channels, pass.height, pass.width,
				w.apply("conv_out.weight"), w.apply("conv_out.bias"), config.getOutChannels(), 3, 1, 1);
	}

	/** The state of one host evaluation of {@link #reference}: the main path and the saved outputs. */
	private final class ReferencePass {
		/** The weights by their published names. */
		private final Function<String, double[]> weights;
		/** The activated time embedding, {@code silu(embedding)}, every residual block projects. */
		private final double[] activatedEmbedding;
		/** The context. */
		private final double[] context;
		/** The validity of every context token. */
		private final double[] mask;
		/** The saved outputs of the encoder half, most recent first. */
		private final Deque<double[]> skips = new ArrayDeque<>();
		/** The main path, {@code [1, channels, height, width]}. */
		private double[] h;
		/** The channels of the main path. */
		private int channels;
		/** The height of the main path. */
		private int height;
		/** The width of the main path. */
		private int width;

		/**
		 * Starts an evaluation.
		 *
		 * @param weights            the weights by their published names
		 * @param activatedEmbedding the activated time embedding
		 * @param context            the context
		 * @param mask               the validity of every context token
		 */
		private ReferencePass(Function<String, double[]> weights, double[] activatedEmbedding,
							  double[] context, double[] mask) {
			this.weights = weights;
			this.activatedEmbedding = activatedEmbedding;
			this.context = context;
			this.mask = mask;
		}

		/**
		 * Runs residual block {@code j} of a level and, on a level with cross-attention, its spatial
		 * transformer.
		 *
		 * @param prefix      the prefix of the level's blocks
		 * @param j           the block within the level
		 * @param level       the resolution level
		 * @param outChannels the level's channels
		 */
		private void block(String prefix, int j, int level, int outChannels) {
			resnet(prefix + ".resnets." + j, outChannels);
			if (config.hasCrossAttention(level)) {
				transformer(prefix + ".attentions." + j, config.getAttentionHeads(level));
			}
		}

		/**
		 * Runs a residual block on the main path, with the shift it projects from the time embedding.
		 *
		 * @param prefix      the block's prefix
		 * @param outChannels its output channels
		 */
		private void resnet(String prefix, int outChannels) {
			double[] shift = UNetBlocksTest.linear(activatedEmbedding, 1,
					weights.apply(prefix + ".time_emb_proj.weight"), weights.apply(prefix + ".time_emb_proj.bias"));
			h = UNetBlocksTest.resnetBlock(h, new TraversalPolicy(1, channels, height, width), config.getNormGroups(),
					config.getNormEpsilon(), shift, key -> weights.apply(prefix + "." + key));
			channels = outChannels;
		}

		/**
		 * Runs a spatial transformer on the main path.
		 *
		 * @param prefix the transformer's prefix
		 * @param heads  its attention heads
		 */
		private void transformer(String prefix, int heads) {
			h = UNetBlocksTest.spatialTransformer(h, new TraversalPolicy(1, channels, height, width),
					config.getNormGroups(), config.getTransformerNormEpsilon(), config.getLayerNormEpsilon(),
					context, config.getContextLength(), mask, heads, key -> weights.apply(prefix + "." + key));
		}
	}

	/** Enumerates the whole layout. */
	private void enumerate() {
		int first = config.getChannels(0);
		int timeDim = config.getTimeEmbedDim();
		put("conv_in.weight", first, config.getInChannels(), 3, 3);
		put("conv_in.bias", first);
		put("time_embedding.linear_1.weight", timeDim, first);
		put("time_embedding.linear_1.bias", timeDim);
		put("time_embedding.linear_2.weight", timeDim, timeDim);
		put("time_embedding.linear_2.bias", timeDim);

		int levels = config.getLevels();
		int out = first;
		for (int i = 0; i < levels; i++) {
			int in = out;
			out = config.getChannels(i);
			for (int j = 0; j < config.getLayersPerBlock(); j++) {
				resnet("down_blocks." + i + ".resnets." + j, j == 0 ? in : out, out);
				if (config.hasCrossAttention(i)) transformer("down_blocks." + i + ".attentions." + j, out);
			}

			if (i < levels - 1) convolution("down_blocks." + i + ".downsamplers.0.conv", out);
		}

		int deepest = config.getChannels(levels - 1);
		resnet("mid_block.resnets.0", deepest, deepest);
		transformer("mid_block.attentions.0", deepest);
		resnet("mid_block.resnets.1", deepest, deepest);

		out = deepest;
		for (int i = 0; i < levels; i++) {
			int level = levels - 1 - i;
			int previous = out;
			out = config.getChannels(level);
			int shallower = config.getChannels(Math.max(level - 1, 0));
			for (int j = 0; j <= config.getLayersPerBlock(); j++) {
				int skip = j == config.getLayersPerBlock() ? shallower : out;
				resnet("up_blocks." + i + ".resnets." + j, (j == 0 ? previous : out) + skip, out);
				if (config.hasCrossAttention(level)) transformer("up_blocks." + i + ".attentions." + j, out);
			}

			if (i < levels - 1) convolution("up_blocks." + i + ".upsamplers.0.conv", out);
		}

		put("conv_norm_out.weight", first);
		put("conv_norm_out.bias", first);
		put("conv_out.weight", config.getOutChannels(), first, 3, 3);
		put("conv_out.bias", config.getOutChannels());
	}

	/**
	 * Enumerates a residual block.
	 *
	 * @param prefix the block's prefix
	 * @param in     its input channels
	 * @param out    its output channels
	 */
	private void resnet(String prefix, int in, int out) {
		put(prefix + ".norm1.weight", in);
		put(prefix + ".norm1.bias", in);
		put(prefix + ".conv1.weight", out, in, 3, 3);
		put(prefix + ".conv1.bias", out);
		put(prefix + ".time_emb_proj.weight", out, config.getTimeEmbedDim());
		put(prefix + ".time_emb_proj.bias", out);
		put(prefix + ".norm2.weight", out);
		put(prefix + ".norm2.bias", out);
		put(prefix + ".conv2.weight", out, out, 3, 3);
		put(prefix + ".conv2.bias", out);
		if (in != out) {
			put(prefix + ".conv_shortcut.weight", out, in, 1, 1);
			put(prefix + ".conv_shortcut.bias", out);
		}
	}

	/**
	 * Enumerates a spatial transformer with one transformer block over {@code channels} features.
	 *
	 * @param prefix   the transformer's prefix
	 * @param channels its channels
	 */
	private void transformer(String prefix, int channels) {
		put(prefix + ".norm.weight", channels);
		put(prefix + ".norm.bias", channels);
		put(prefix + ".proj_in.weight", channels, channels);
		put(prefix + ".proj_in.bias", channels);

		String block = prefix + ".transformer_blocks.0";
		for (String norm : new String[] { "norm1", "norm2", "norm3" }) {
			put(block + "." + norm + ".weight", channels);
			put(block + "." + norm + ".bias", channels);
		}

		attention(block + ".attn1", channels, channels);
		attention(block + ".attn2", channels, config.getCrossAttentionDim());
		int inner = config.getFeedForwardInnerDim(channels);
		put(block + ".ff.net.0.proj.weight", 2 * inner, channels);
		put(block + ".ff.net.0.proj.bias", 2 * inner);
		put(block + ".ff.net.2.weight", channels, inner);
		put(block + ".ff.net.2.bias", channels);

		put(prefix + ".proj_out.weight", channels, channels);
		put(prefix + ".proj_out.bias", channels);
	}

	/**
	 * Enumerates an attention without query, key and value biases.
	 *
	 * @param prefix     the attention's prefix
	 * @param channels   the query and output features
	 * @param keyFeatures the features the keys and values are projected from
	 */
	private void attention(String prefix, int channels, int keyFeatures) {
		put(prefix + ".to_q.weight", channels, channels);
		put(prefix + ".to_k.weight", channels, keyFeatures);
		put(prefix + ".to_v.weight", channels, keyFeatures);
		put(prefix + ".to_out.0.weight", channels, channels);
		put(prefix + ".to_out.0.bias", channels);
	}

	/**
	 * Enumerates a 3x3 convolution that keeps its channels, a resampler's.
	 *
	 * @param prefix   the convolution's prefix
	 * @param channels its channels
	 */
	private void convolution(String prefix, int channels) {
		put(prefix + ".weight", channels, channels, 3, 3);
		put(prefix + ".bias", channels);
	}

	/**
	 * Records one tensor.
	 *
	 * @param key  its name
	 * @param dims its shape
	 */
	private void put(String key, int... dims) {
		if (shapes.put(key, new TraversalPolicy(dims)) != null) {
			throw new IllegalStateException(key + " enumerated twice");
		}
	}
}
