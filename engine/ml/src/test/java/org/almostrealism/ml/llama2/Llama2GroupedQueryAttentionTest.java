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

package org.almostrealism.ml.llama2;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.CheckpointDecoder;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * Grouped-query attention in the Llama 2 loader ({@link Llama2Weights}) and model file
 * ({@code /pdsl/llama2.pdsl}).
 *
 * <p>A grouped-query checkpoint has {@code kv_heads < heads}: its key and value projections are
 * {@code kv_heads * head_size} rows tall, and key/value head {@code j} serves query heads
 * {@code j * g} to {@code j * g + g - 1}, where {@code g = heads / kv_heads}. Such a model computes
 * exactly what the multi-head model computes whose key and value projections repeat each
 * key/value head's rows for every query head of its group. The test writes both checkpoints in the
 * llama2.c layout, loads them through {@link Llama2Weights} and the model file, and requires the
 * same logits at every position. Because every tensor after the key and value projections is read
 * from the buffer at an offset that depends on their size, agreement also proves that the loader
 * reads the rest of a grouped-query checkpoint from the right place.</p>
 */
public class Llama2GroupedQueryAttentionTest extends TestSuiteBase {

	/** Model dimension. */
	private static final int DIM = 16;

	/** Hidden dimension of the feed-forward network. */
	private static final int HIDDEN_DIM = 24;

	/** Number of transformer layers. */
	private static final int LAYERS = 2;

	/** Number of query heads. */
	private static final int HEADS = 4;

	/** Number of key/value heads of the grouped-query checkpoint. */
	private static final int KV_HEADS = 2;

	/** Elements per head. */
	private static final int HEAD_SIZE = DIM / HEADS;

	/** Vocabulary size. */
	private static final int VOCAB = 12;

	/** Positions of the caches and rows of the rotary table. */
	private static final int SEQ_LEN = 8;

	/** Tokens run through each model. */
	private static final int[] TOKENS = { 3, 7, 1, 10, 5 };

	/** Largest element-wise difference accepted between the two models' logits. */
	private static final double TOLERANCE = 1e-4;

	/**
	 * A grouped-query checkpoint produces, at every position, the logits of the multi-head
	 * checkpoint whose key and value projections repeat each key/value head for its query heads.
	 */
	@Test(timeout = 600000)
	public void groupedQueryCheckpointMatchesExpandedMultiHead() {
		double[][] grouped = run(checkpoint(KV_HEADS));
		double[][] expanded = run(checkpoint(HEADS));

		for (int step = 0; step < TOKENS.length; step++) {
			Assert.assertEquals(VOCAB, grouped[step].length);
			for (int i = 0; i < VOCAB; i++) {
				Assert.assertEquals("logit " + i + " at position " + step,
						expanded[step][i], grouped[step][i], TOLERANCE);
			}
		}
	}

	/**
	 * The loader sizes the key and value projections by the key/value heads, and consumes the
	 * whole checkpoint, so nothing after them is read at a shifted offset.
	 */
	@Test(timeout = 60000)
	public void loaderSizesKeyValueProjectionsByKeyValueHeads() {
		ByteBuffer buffer = checkpoint(KV_HEADS);
		Llama2Config config = new Llama2Config(buffer);
		Llama2Weights weights = new Llama2Weights(config, buffer);

		Assert.assertEquals(KV_HEADS, config.kvHeadCount);
		Assert.assertEquals(LAYERS * KV_HEADS * HEAD_SIZE * DIM, weights.require(Llama2Weights.WK).getShape().getTotalSize());
		Assert.assertEquals(KV_HEADS * HEAD_SIZE, weights.require(Llama2Weights.WV).getShape().length(1));
		Assert.assertEquals(DIM, weights.require(Llama2Weights.WO).getShape().length(1));
		Assert.assertEquals("the whole checkpoint is read", 0, buffer.remaining());
		Assert.assertEquals(value(Tensor.W1, 0), weights.require(Llama2Weights.W1).toDouble(0), 1e-6);
		Assert.assertEquals(value(Tensor.RMS_FINAL, DIM - 1), weights.require(Llama2Weights.RMS_FINAL).toDouble(DIM - 1), 1e-6);
	}

	/** Query heads that cannot be divided evenly among the key/value heads are rejected. */
	@Test(timeout = 60000)
	public void unevenGroupingIsRejected() {
		ByteBuffer buffer = ByteBuffer.allocate(7 * 4).order(ByteOrder.LITTLE_ENDIAN);
		buffer.putInt(DIM).putInt(HIDDEN_DIM).putInt(LAYERS).putInt(HEADS).putInt(3)
				.putInt(VOCAB).putInt(SEQ_LEN);
		buffer.flip();

		try {
			new Llama2Config(buffer);
			Assert.fail("4 query heads over 3 key/value heads were accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("grouped evenly"));
		}
	}

	/**
	 * Loads a checkpoint and runs every token of {@link #TOKENS} through the {@code llama2} model
	 * file, one position per forward pass.
	 *
	 * @param buffer the checkpoint
	 * @return the logits of each position
	 */
	private double[][] run(ByteBuffer buffer) {
		Llama2Config config = new Llama2Config(buffer);
		Llama2Weights weights = new Llama2Weights(config, buffer);
		try (PackedCollection position = new PackedCollection(shape(1));
			 PackedCollection keyCaches = new PackedCollection(config.keyValueCacheShape());
			 PackedCollection valueCaches = new PackedCollection(config.keyValueCacheShape())) {
			keyCaches.clear();
			valueCaches.clear();

			Map<String, Object> args = new HashMap<>();
			args.put("settings", config.toPdslSettings());
			args.put("position", p(position));
			args.put("key_caches", keyCaches);
			args.put("value_caches", valueCaches);

			PdslLoader loader = new PdslLoader();
			Model model = loader.buildModel(loader.parseResource("/pdsl/llama2.pdsl"), "llama2",
					shape(1, DIM), weights, args);
			CompiledModel compiled = model.compile(false);
			try {
				double[][] logits = new double[TOKENS.length][];
				for (int step = 0; step < TOKENS.length; step++) {
					position.fill(step);
					PackedCollection input = weights.require(CheckpointDecoder.EMBEDDINGS)
							.range(shape(1, DIM), TOKENS[step] * DIM);
					logits[step] = compiled.forward(input).toArray();
				}
				return logits;
			} finally {
				compiled.destroy();
				model.destroy();
			}
		}
	}

	/** The tensors of a llama2.c checkpoint, in the order they are written. */
	private enum Tensor { EMBEDDINGS, RMS_ATT, WQ, WK, WV, WO, RMS_FFN, W1, W2, W3, RMS_FINAL }

	/**
	 * The value of element {@code index} of a tensor of the synthetic checkpoint. Every value is a
	 * fixed function of the tensor and the index, so two checkpoints that hold a tensor in
	 * different layouts can each be written from it.
	 *
	 * @param tensor the tensor
	 * @param index  the element's index within the tensor's multi-head layout
	 * @return the value
	 */
	private static double value(Tensor tensor, int index) {
		boolean norm = tensor == Tensor.RMS_ATT || tensor == Tensor.RMS_FFN || tensor == Tensor.RMS_FINAL;
		double wave = Math.sin(0.37 * index + 1.3 * tensor.ordinal() + 0.2);
		return norm ? 1.0 + 0.3 * wave : 0.35 * wave;
	}

	/**
	 * Writes a llama2.c checkpoint with the given number of key/value heads. The key and value
	 * projections of key/value head {@code j} hold the rows of query head {@code j * g} of the
	 * multi-head layout, where {@code g = HEADS / kvHeads}; with {@code kvHeads == HEADS} that is
	 * every query head's own rows, so the grouped checkpoint's key/value head is repeated for its
	 * group in the multi-head checkpoint. Every other tensor is the same in both.
	 *
	 * @param kvHeads the number of key/value heads
	 * @return the checkpoint, positioned at its start
	 */
	private static ByteBuffer checkpoint(int kvHeads) {
		int kvDim = kvHeads * HEAD_SIZE;
		int group = HEADS / KV_HEADS;
		int floats = VOCAB * DIM + LAYERS * (2 * DIM + 2 * DIM * DIM + 2 * kvDim * DIM + 3 * HIDDEN_DIM * DIM)
				+ DIM + SEQ_LEN * HEAD_SIZE;
		ByteBuffer buffer = ByteBuffer.allocate(7 * 4 + floats * 4).order(ByteOrder.LITTLE_ENDIAN);
		buffer.putInt(DIM).putInt(HIDDEN_DIM).putInt(LAYERS).putInt(HEADS).putInt(kvHeads)
				.putInt(VOCAB).putInt(SEQ_LEN);

		put(buffer, Tensor.EMBEDDINGS, VOCAB * DIM);
		put(buffer, Tensor.RMS_ATT, LAYERS * DIM);
		put(buffer, Tensor.WQ, LAYERS * DIM * DIM);
		for (Tensor projection : new Tensor[] { Tensor.WK, Tensor.WV }) {
			for (int layer = 0; layer < LAYERS; layer++) {
				for (int row = 0; row < kvDim; row++) {
					int head = row / HEAD_SIZE;
					int groupedHead = kvHeads == HEADS ? head / group : head;
					int sourceRow = groupedHead * group * HEAD_SIZE + row % HEAD_SIZE;
					for (int col = 0; col < DIM; col++) {
						buffer.putFloat((float) value(projection, (layer * DIM + sourceRow) * DIM + col));
					}
				}
			}
		}
		put(buffer, Tensor.WO, LAYERS * DIM * DIM);
		put(buffer, Tensor.RMS_FFN, LAYERS * DIM);
		put(buffer, Tensor.W1, LAYERS * HIDDEN_DIM * DIM);
		put(buffer, Tensor.W2, LAYERS * DIM * HIDDEN_DIM);
		put(buffer, Tensor.W3, LAYERS * HIDDEN_DIM * DIM);
		put(buffer, Tensor.RMS_FINAL, DIM);

		for (int part = 0; part < 2; part++) {
			for (int pos = 0; pos < SEQ_LEN; pos++) {
				for (int i = 0; i < HEAD_SIZE / 2; i++) {
					double angle = pos * Math.pow(10000.0, -2.0 * i / HEAD_SIZE);
					buffer.putFloat((float) (part == 0 ? Math.cos(angle) : Math.sin(angle)));
				}
			}
		}

		buffer.flip();
		return buffer;
	}

	/**
	 * Writes the first {@code count} values of a tensor.
	 *
	 * @param buffer the checkpoint
	 * @param tensor the tensor
	 * @param count  the number of values
	 */
	private static void put(ByteBuffer buffer, Tensor tensor, int count) {
		for (int i = 0; i < count; i++) {
			buffer.putFloat((float) value(tensor, i));
		}
	}
}
