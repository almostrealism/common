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

package org.almostrealism.ml.magi;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests {@link Magi1Denoiser} and the checkpoint key mapping of {@link Magi1Config} on small
 * synthetic weights: the published names and shapes, the shapes of one block and of a small
 * stack, the block-causal masking between chunks, the lookback, and conditioning by noise level
 * and caption reaching the output.
 */
public class Magi1DenoiserTest extends TestSuiteBase {

	/** Latent frames per chunk, as published. */
	private static final int FRAMES = 6;

	/** Latent height and width of the synthetic video. */
	private static final int SIZE = 8;

	/** Caption tokens of the synthetic caption. */
	private static final int CAPTION = 5;

	/**
	 * A small configuration with every structural feature of the published one: grouped
	 * key/value heads, a partial rotary embedding, 1×2×2 patches and two projection groups.
	 *
	 * @param layers the number of layers
	 * @return the configuration
	 */
	static Magi1Config small(int layers) {
		return new Magi1Config(layers, 128, 256, 2, 1, 64, 4, new int[] { 1, 2, 2 }, 32, 8, 32, 2);
	}

	/**
	 * Builds synthetic weights carrying the published names and the shapes of the configuration,
	 * drawn from a normal distribution scaled by 0.2.
	 *
	 * @param config the configuration
	 * @return the weights
	 */
	StateDictionary syntheticWeights(Magi1Config config) {
		Map<String, PackedCollection> weights = new HashMap<>();
		for (Map.Entry<String, TraversalPolicy> entry : config.checkpointShapes().entrySet()) {
			PackedCollection value = new PackedCollection(entry.getValue()).randnFill();
			weights.put(entry.getKey(), cp(value).multiply(0.2).evaluate().reshape(entry.getValue()));
		}

		return new StateDictionary(weights);
	}

	/**
	 * Evaluates the velocity of a window.
	 *
	 * @param denoiser    the denoiser
	 * @param latent      the latent, {@code (1, 4, chunks * 6, 4, 4)}
	 * @param times       the time of each chunk
	 * @param caption     the caption embeddings, {@code (5, 32)}
	 * @param captionMask the caption validity
	 * @param lookback    the lookback of each chunk, or {@code null}
	 * @return the velocity values
	 */
	double[] velocity(Magi1Denoiser denoiser, PackedCollection latent, PackedCollection times,
					  PackedCollection caption, PackedCollection captionMask, PackedCollection lookback) {
		Block block = denoiser.velocity(latent.getShape(), cp(times), cp(caption), cp(captionMask),
				lookback == null ? null : cp(lookback), 0, denoiser.getConfig().getLayers(), false);
		return run(block, latent).toArray();
	}

	/**
	 * Compiles a block into a model of its input shape and runs it once.
	 *
	 * @param block the block
	 * @param input the input
	 * @return the output
	 */
	PackedCollection run(Block block, PackedCollection input) {
		Model model = new Model(block.getInputShape());
		model.add(block);
		CompiledModel compiled = model.compile(false);
		return compiled.forward(input);
	}

	/**
	 * Adds a constant to one block of a collection, computed on the device: the block of shape
	 * {@code block} at {@code position} is raised by {@code amount} and the rest is unchanged.
	 *
	 * @param values   the collection
	 * @param block    the shape of the block changed
	 * @param amount   the amount added
	 * @param position the position of the block
	 * @return the changed copy
	 */
	PackedCollection shifted(PackedCollection values, TraversalPolicy block, double amount, int... position) {
		return cp(values).add(pad(values.getShape(), zeros(block).add(amount), position))
				.evaluate().reshape(values.getShape());
	}

	/**
	 * Returns the largest absolute difference between two outputs over the latent frames
	 * {@code [from, to)} of a {@code (1, 4, frames, 4, 4)} latent.
	 *
	 * @param a      the first output
	 * @param b      the second output
	 * @param frames the frames of the latent
	 * @param from   the first frame compared
	 * @param to     one past the last frame compared
	 * @return the largest difference
	 */
	double difference(double[] a, double[] b, int frames, int from, int to) {
		double largest = 0;
		int frame = SIZE * SIZE;
		for (int c = 0; c < 4; c++) {
			for (int t = from; t < to; t++) {
				for (int i = 0; i < frame; i++) {
					int index = (c * frames + t) * frame + i;
					largest = Math.max(largest, Math.abs(a[index] - b[index]));
				}
			}
		}
		return largest;
	}

	/**
	 * The key mapping of the published 4.5B configuration names the 898 tensors of the published
	 * checkpoint with their published shapes (read from the safetensors headers of
	 * {@code ckpt/magi/4.5B_base}), totalling 4,459,898,128 parameters.
	 */
	@Test(timeout = 60000)
	public void publishedKeyMapping() {
		Map<String, TraversalPolicy> shapes = Magi1Config.base4_5B().checkpointShapes();
		assertEquals(898, shapes.size());

		long parameters = 0;
		for (TraversalPolicy shape : shapes.values()) {
			parameters += shape.getTotalSizeLong();
		}
		assertEquals(4459898128L, parameters);

		Object[][] published = {
				{ "x_embedder.weight", new int[] { 3072, 16, 1, 2, 2 } },
				{ "t_embedder.mlp.0.weight", new int[] { 768, 256 } },
				{ "t_embedder.mlp.2.weight", new int[] { 768, 768 } },
				{ "y_embedder.y_proj_xattn.0.weight", new int[] { 3072, 4096 } },
				{ "y_embedder.y_proj_adaln.0.weight", new int[] { 768, 4096 } },
				{ "y_embedder.null_caption_embedding", new int[] { 800, 4096 } },
				{ "rope.bands", new int[] { 16 } },
				{ "final_linear.linear.weight", new int[] { 64, 3072 } },
				{ "videodit_blocks.final_layernorm.weight", new int[] { 3072 } },
				{ "videodit_blocks.layers.0.ada_modulate_layer.proj.0.weight", new int[] { 6144, 768 } },
				{ "videodit_blocks.layers.0.ada_modulate_layer.proj.0.bias", new int[] { 6144 } },
				{ "videodit_blocks.layers.0.self_attention.linear_qkv.q.weight", new int[] { 3072, 3072 } },
				{ "videodit_blocks.layers.0.self_attention.linear_qkv.qx.weight", new int[] { 3072, 3072 } },
				{ "videodit_blocks.layers.0.self_attention.linear_qkv.k.weight", new int[] { 1024, 3072 } },
				{ "videodit_blocks.layers.0.self_attention.linear_qkv.v.weight", new int[] { 1024, 3072 } },
				{ "videodit_blocks.layers.0.self_attention.linear_kv_xattn.weight", new int[] { 2048, 3072 } },
				{ "videodit_blocks.layers.0.self_attention.linear_proj.weight", new int[] { 3072, 6144 } },
				{ "videodit_blocks.layers.0.self_attention.q_layernorm.weight", new int[] { 128 } },
				{ "videodit_blocks.layers.0.self_attention.k_layernorm_xattn.bias", new int[] { 128 } },
				{ "videodit_blocks.layers.0.mlp.linear_fc1.weight", new int[] { 12288, 3072 } },
				{ "videodit_blocks.layers.0.mlp.linear_fc2.weight", new int[] { 3072, 12288 } },
				{ "videodit_blocks.layers.33.mlp_post_norm.bias", new int[] { 3072 } }
		};

		for (Object[] entry : published) {
			TraversalPolicy shape = shapes.get((String) entry[0]);
			assertTrue("missing " + entry[0], shape != null);
			assertTrue(entry[0] + " has shape " + shape,
					new TraversalPolicy((int[]) entry[1]).equalsIgnoreAxis(shape));
		}

		assertTrue(!shapes.containsKey("videodit_blocks.layers.34.mlp_post_norm.bias"));
	}

	/**
	 * The denoiser accepts a synthetic state dictionary with the published names, and refuses
	 * one in which a published weight is missing or has the wrong number of elements.
	 */
	@Test(timeout = 60000)
	public void syntheticCheckpointLoads() {
		Magi1Config config = small(1);
		new Magi1Denoiser(config, syntheticWeights(config));

		Map<String, PackedCollection> missing = new HashMap<>();
		Map<String, PackedCollection> wrong = new HashMap<>();
		for (Map.Entry<String, TraversalPolicy> entry : config.checkpointShapes().entrySet()) {
			PackedCollection value = new PackedCollection(entry.getValue());
			if (!entry.getKey().endsWith("linear_proj.weight")) {
				missing.put(entry.getKey(), value);
			}
			wrong.put(entry.getKey(), entry.getKey().equals("rope.bands") ? new PackedCollection(3) : value);
		}

		for (Map<String, PackedCollection> weights : List.of(missing, wrong)) {
			boolean refused = false;
			try {
				new Magi1Denoiser(config, new StateDictionary(weights));
			} catch (IllegalArgumentException e) {
				refused = true;
			}
			assertTrue("an incomplete or misshapen checkpoint must be refused", refused);
		}
	}

	/**
	 * One block maps the 192 tokens of two chunks of 6 frames of 4×4 patches to 192 tokens of
	 * the model width, and a stack of two blocks maps a latent of two chunks to a velocity of
	 * the latent's shape; both are finite and two evaluations agree exactly.
	 */
	@Test(timeout = 900000)
	public void blockAndStackShapes() {
		Magi1Config config = small(2);
		Magi1Denoiser denoiser = new Magi1Denoiser(config, syntheticWeights(config));
		int width = config.getHiddenSize();
		int count = 2 * FRAMES * (SIZE / 2) * (SIZE / 2);

		PackedCollection tokens = new PackedCollection(shape(count, width)).randnFill();
		PackedCollection condition = new PackedCollection(shape(2, config.getConditionSize())).randnFill();
		PackedCollection caption = new PackedCollection(shape(CAPTION, width)).randnFill();
		CollectionProducer angles = denoiser.ropeAngles(2 * FRAMES, SIZE / 2, SIZE / 2, 0);
		CollectionProducer mask = denoiser.chunkCausalLogitMask(shape(1, config.getHeads(), count, count),
				count / 2, 0, null);

		PackedCollection block = run(denoiser.layer(0, count, cp(condition), cp(caption),
				cp(pack(1, 1, 1, 1, 0)), angles, mask), tokens);
		assertEquals(count * width, block.getShape().getTotalSize());
		assertEquals(count, block.getShape().length(0));

		PackedCollection latent = new PackedCollection(shape(1, 4, 2 * FRAMES, SIZE, SIZE)).randnFill();
		PackedCollection times = pack(0.6, 0.2);
		PackedCollection text = new PackedCollection(shape(CAPTION, 32)).randnFill();
		PackedCollection textMask = pack(1, 1, 1, 0, 0);

		double[] first = velocity(denoiser, latent, times, text, textMask, null);
		double[] second = velocity(denoiser, latent, times, text, textMask, null);
		assertEquals(latent.getShape().getTotalSize(), first.length);
		for (int i = 0; i < first.length; i++) {
			assertTrue("finite " + i, Double.isFinite(first[i]));
			assertEquals("repeat " + i, first[i], second[i], 0.0);
		}
	}

	/**
	 * Through a stack of two blocks, changing the latent of the second chunk leaves the velocity
	 * of the first chunk exactly as it was and changes the second chunk's, as the block-causal
	 * attention requires; and with a lookback of one chunk, changing the first chunk leaves the
	 * second unchanged, while without one it does not.
	 */
	@Test(timeout = 900000)
	public void laterChunkCannotInfluenceEarlier() {
		Magi1Config config = small(2);
		Magi1Denoiser denoiser = new Magi1Denoiser(config, syntheticWeights(config));

		int frames = 2 * FRAMES;
		PackedCollection latent = new PackedCollection(shape(1, 4, frames, SIZE, SIZE)).randnFill();
		PackedCollection times = pack(0.6, 0.2);
		PackedCollection text = new PackedCollection(shape(CAPTION, 32)).randnFill();
		PackedCollection textMask = pack(1, 1, 1, 1, 1);

		double[] base = velocity(denoiser, latent, times, text, textMask, null);

		TraversalPolicy chunk = shape(1, 4, FRAMES, SIZE, SIZE);
		PackedCollection later = shifted(latent, chunk, 1.5, 0, 0, FRAMES, 0, 0);
		PackedCollection earlier = shifted(latent, chunk, 1.5, 0, 0, 0, 0, 0);

		double[] changedLater = velocity(denoiser, later, times, text, textMask, null);
		assertEquals("first chunk must not see the second", 0.0,
				difference(base, changedLater, frames, 0, FRAMES), 1e-6);
		assertTrue("second chunk sees itself", difference(base, changedLater, frames, FRAMES, frames) > 1e-3);

		double[] changedEarlier = velocity(denoiser, earlier, times, text, textMask, null);
		assertTrue("without a lookback the second chunk sees the first",
				difference(base, changedEarlier, frames, FRAMES, frames) > 1e-3);

		PackedCollection lookback = pack(1, 1);
		double[] limited = velocity(denoiser, latent, times, text, textMask, lookback);
		double[] limitedEarlier = velocity(denoiser, earlier, times, text, textMask, lookback);
		assertEquals("with a lookback of one chunk the second chunk does not see the first", 0.0,
				difference(limited, limitedEarlier, frames, FRAMES, frames), 1e-6);
	}

	/**
	 * Conditioning reaches the output: changing one chunk's noise level changes the velocity
	 * of that chunk, changing a caption token that is attended changes the velocity, and
	 * changing one that the caption mask excludes does not.
	 */
	@Test(timeout = 900000)
	public void conditioningReachesOutput() {
		Magi1Config config = small(1);
		Magi1Denoiser denoiser = new Magi1Denoiser(config, syntheticWeights(config));

		int frames = 2 * FRAMES;
		PackedCollection latent = new PackedCollection(shape(1, 4, frames, SIZE, SIZE)).randnFill();
		PackedCollection text = new PackedCollection(shape(CAPTION, 32)).randnFill();
		PackedCollection textMask = pack(1, 1, 1, 0, 0);

		double[] base = velocity(denoiser, latent, pack(0.6, 0.2), text, textMask, null);

		double[] noise = velocity(denoiser, latent, pack(0.6, 0.9), text, textMask, null);
		assertTrue("the second chunk's noise level reaches its velocity",
				difference(base, noise, frames, FRAMES, frames) > 1e-3);

		PackedCollection attended = shifted(text, shape(1, 32), 2.0, 1, 0);
		PackedCollection padded = shifted(text, shape(1, 32), 2.0, 4, 0);

		double[] captionChanged = velocity(denoiser, latent, pack(0.6, 0.2),
				attended, textMask, null);
		assertTrue("an attended caption token reaches the velocity",
				difference(base, captionChanged, frames, 0, frames) > 1e-3);

		double[] paddingChanged = velocity(denoiser, latent, pack(0.6, 0.2),
				padded, textMask, null);
		assertEquals("a masked caption token does not", 0.0, difference(base, paddingChanged, frames, 0, frames), 1e-6);
	}
}
