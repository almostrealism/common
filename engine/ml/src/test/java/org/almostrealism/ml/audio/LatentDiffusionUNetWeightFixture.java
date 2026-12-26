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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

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
 * output channels differ. A configuration with class conditioning adds the {@code class_embedding}
 * projection and widens every residual block's {@code time_emb_proj} to the blocks' embedding, and
 * a checkpoint storing its projections as convolutions (as the VoiceLDM checkpoints do) gives
 * {@code proj_in} and {@code proj_out} the {@code [channels, channels, 1, 1]} kernel shape. The tests
 * compare {@link LatentDiffusionUNet} against this layout, so a naming or shape mistake in either
 * shows up. A mistake made in both does not: that a published checkpoint has this layout is
 * established only by {@link TangoUNetParityTest} and {@link VoiceLDMUNetParityTest}.</p>
 */
public class LatentDiffusionUNetWeightFixture implements CodeFeatures {

	/** The architecture whose layout this fixture describes. */
	private final LatentDiffusionUNetConfig config;

	/** Whether the checkpoint stores the spatial transformers' projections as 1x1 kernels. */
	private final boolean convolutionProjections;

	/** Every tensor's name and shape, in the order the module declares them. */
	private final Map<String, TraversalPolicy> shapes;

	/**
	 * Enumerates the layout of a checkpoint of {@code config}.
	 *
	 * @param config                 the architecture
	 * @param convolutionProjections whether the checkpoint stores the spatial transformers' input
	 *                               and output projections as 1x1 convolution kernels rather than
	 *                               as matrices
	 */
	public LatentDiffusionUNetWeightFixture(LatentDiffusionUNetConfig config, boolean convolutionProjections) {
		this.config = config;
		this.convolutionProjections = convolutionProjections;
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
			cp(value).multiply(scale).add(offset).into(value.traverseEach()).evaluate();
			weights.put(key, value);
		});
		return weights;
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
		if (config.hasClassEmbedding()) {
			put("class_embedding.weight", timeDim, config.getClassEmbedInputDim());
			put("class_embedding.bias", timeDim);
		}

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
		put(prefix + ".time_emb_proj.weight", out, config.getBlocksTimeEmbedDim());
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
		projection(prefix + ".proj_in.weight", channels);
		put(prefix + ".proj_in.bias", channels);

		String block = prefix + ".transformer_blocks.0";
		for (String norm : new String[] { "norm1", "norm2", "norm3" }) {
			put(block + "." + norm + ".weight", channels);
			put(block + "." + norm + ".bias", channels);
		}

		attention(block + ".attn1", channels, channels);
		attention(block + ".attn2", channels, config.getCrossAttentionDim());
		put(block + ".ff.net.0.proj.weight", 8 * channels, channels);
		put(block + ".ff.net.0.proj.bias", 8 * channels);
		put(block + ".ff.net.2.weight", channels, 4 * channels);
		put(block + ".ff.net.2.bias", channels);

		projection(prefix + ".proj_out.weight", channels);
		put(prefix + ".proj_out.bias", channels);
	}

	/**
	 * Enumerates a spatial transformer's input or output projection, a matrix or a 1x1 convolution
	 * kernel as the checkpoint stores it.
	 *
	 * @param key      the projection's name
	 * @param channels its channels
	 */
	private void projection(String key, int channels) {
		if (convolutionProjections) {
			put(key, channels, channels, 1, 1);
		} else {
			put(key, channels, channels);
		}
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
