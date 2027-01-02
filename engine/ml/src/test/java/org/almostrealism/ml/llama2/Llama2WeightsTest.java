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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.CheckpointDecoder;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;

/**
 * Unit tests for {@link Llama2Weights}.
 *
 * <p>Validates the {@code take} and {@code stage} helpers that move
 * checkpoint regions into {@link PackedCollection} tensors buffer to
 * buffer, without host arrays, and that the checkpoint holds each weight
 * tensor under the name the PDSL model reads it by, both as a dictionary
 * entry and in its {@code toPdslArguments()} binding.</p>
 *
 * @author Michael Murray
 */
public class Llama2WeightsTest extends TestSuiteBase {

	/**
	 * Builds a little-endian checkpoint-style buffer holding the given values,
	 * as {@link Llama2Weights} receives from a mapped checkpoint file.
	 */
	private ByteBuffer checkpoint(float... values) {
		ByteBuffer buffer = ByteBuffer.allocate(values.length * 4)
				.order(ByteOrder.LITTLE_ENDIAN);
		buffer.asFloatBuffer().put(values);
		return buffer;
	}

	/**
	 * Verifies that {@code take} slices regions of the correct extent
	 * off the buffer and advances its position past them.
	 */
	@Test(timeout = 60000)
	public void testTakeReadsCorrectElements() {
		ByteBuffer buffer = checkpoint(1.0f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f);

		ByteBuffer first = Llama2Weights.take(buffer, 4);
		ByteBuffer second = Llama2Weights.take(buffer, 2);

		Assert.assertEquals("First take should have 4 elements", 16, first.remaining());
		Assert.assertEquals(1.0f, first.getFloat(0), 0.0f);
		Assert.assertEquals(4.0f, first.getFloat(12), 0.0f);

		Assert.assertEquals("Second take should have 2 elements", 8, second.remaining());
		Assert.assertEquals(5.0f, second.getFloat(0), 0.0f);
		Assert.assertEquals(6.0f, second.getFloat(4), 0.0f);

		Assert.assertEquals("Buffer should be fully consumed", 0, buffer.remaining());
	}

	/**
	 * Verifies that {@code stage} with a single source copies the tensor's
	 * values in order and advances the checkpoint past them.
	 */
	@Test(timeout = 60000)
	public void testStageSingleSource() {
		ByteBuffer buffer = checkpoint(10.0f, 20.0f, 30.0f);

		PackedCollection result = Llama2Weights.stage(new TraversalPolicy(3), buffer);

		Assert.assertEquals(3, result.getMemLength());
		Assert.assertEquals(10.0, result.toDouble(0), 1e-6);
		Assert.assertEquals(30.0, result.toDouble(2), 1e-6);
		Assert.assertEquals("Buffer should be fully consumed", 0, buffer.remaining());
	}

	/**
	 * Verifies that {@code stage} with two sources correctly interleaves real
	 * and imaginary parts into the expected [real, imag, real, imag, ...]
	 * layout, as for the RoPE frequency tensor.
	 */
	@Test(timeout = 60000)
	public void testStageInterleaving() {
		ByteBuffer buffer = checkpoint(
				1.0f, 2.0f, 3.0f, 4.0f, 0.1f, 0.2f, 0.3f, 0.4f);
		TraversalPolicy shape = new TraversalPolicy(2, 2, 2);

		PackedCollection result = Llama2Weights.stage(shape,
				Llama2Weights.take(buffer, 4), Llama2Weights.take(buffer, 4));

		Assert.assertEquals("Total size should be 8", 8, result.getMemLength());
		Assert.assertEquals(1.0, result.toDouble(0), 1e-6);
		Assert.assertEquals(0.1, result.toDouble(1), 1e-6);
		Assert.assertEquals(2.0, result.toDouble(2), 1e-6);
		Assert.assertEquals(0.2, result.toDouble(3), 1e-6);
		Assert.assertEquals(3.0, result.toDouble(4), 1e-6);
		Assert.assertEquals(0.3, result.toDouble(5), 1e-6);
		Assert.assertEquals(4.0, result.toDouble(6), 1e-6);
		Assert.assertEquals(0.4, result.toDouble(7), 1e-6);
	}

	/**
	 * Verifies that {@code stage} rejects a shape whose element count does
	 * not divide evenly across the given sources.
	 */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void testStageRejectsInvalidShape() {
		ByteBuffer buffer = checkpoint(1.0f, 2.0f, 3.0f, 0.1f, 0.2f, 0.3f);
		TraversalPolicy badShape = new TraversalPolicy(3, 1);

		Llama2Weights.stage(badShape,
				Llama2Weights.take(buffer, 3), Llama2Weights.take(buffer, 3));
	}

	/**
	 * Verifies that {@link Llama2Weights#toPdslArguments()} binds every weight tensor to the PDSL
	 * parameter name the {@code llama2} model reads it as, and binds nothing else: the token
	 * embedding table is looked up per token outside the model graph, so it is deliberately absent.
	 * Reading the tensors back by key must return the very tensors the fields hold, so a future
	 * mix-up of two parameter names is caught here rather than silently mis-binding the model.
	 */
	@Test(timeout = 60000)
	public void testToPdslArgumentsBindsEachTensorByName() {
		int dim = 4;
		int hiddenDim = 8;
		int heads = 2;
		int vocab = 3;
		int seqLen = 2;

		int layerWeights = dim + 4 * dim * dim + dim + 3 * hiddenDim * dim;
		int freqs = 2 * seqLen * (dim / heads / 2);
		int floats = vocab * dim + layerWeights + dim + freqs;

		ByteBuffer buffer = ByteBuffer.allocate(7 * 4 + floats * 4).order(ByteOrder.LITTLE_ENDIAN);
		buffer.putInt(dim).putInt(hiddenDim).putInt(1).putInt(heads).putInt(heads)
				.putInt(vocab).putInt(seqLen);
		for (int i = 0; i < floats; i++) {
			buffer.putFloat((float) (0.1 * Math.sin(0.7 * i + 0.3)));
		}
		buffer.flip();

		Llama2Weights weights = new Llama2Weights(new Llama2Config(buffer), buffer);
		Map<String, Object> args = weights.toPdslArguments();

		Assert.assertEquals(12, args.size());
		Assert.assertSame(weights.rmsAttWeights, args.get("rms_att"));
		Assert.assertSame(weights.wq, args.get("wq"));
		Assert.assertSame(weights.wk, args.get("wk"));
		Assert.assertSame(weights.wv, args.get("wv"));
		Assert.assertSame(weights.wo, args.get("wo"));
		Assert.assertSame(weights.rmsFfn, args.get("rms_ffn"));
		Assert.assertSame(weights.w1, args.get("w1"));
		Assert.assertSame(weights.w2, args.get("w2"));
		Assert.assertSame(weights.w3, args.get("w3"));
		Assert.assertSame(weights.rmsFinalWeight, args.get("rms_final"));
		Assert.assertSame(weights.freqCis, args.get("freq_cis"));
		Assert.assertSame(weights.wcls, args.get("wcls"));
	}

	/**
	 * Verifies that {@link Llama2Weights} holds every weight tensor under the name the
	 * {@code llama2} PDSL model reads it by, with the shape the configuration gives it and the
	 * values at its place in the checkpoint, and holds nothing else; the token embedding table is held under
	 * {@link CheckpointDecoder#EMBEDDINGS}, where the decoder looks up each token's row, and is
	 * the classifier too when the checkpoint shares them. A future mix-up of two names, or a
	 * tensor read at the wrong size, is caught here rather than silently mis-binding the model.
	 */
	@Test(timeout = 60000)
	public void testTensorsAreHeldByTheirModelNames() {
		int dim = 4;
		int hiddenDim = 8;
		int heads = 2;
		int vocab = 3;
		int seqLen = 2;

		int layerWeights = dim + 4 * dim * dim + dim + 3 * hiddenDim * dim;
		int freqs = 2 * seqLen * (dim / heads / 2);
		int floats = vocab * dim + layerWeights + dim + freqs;

		ByteBuffer buffer = ByteBuffer.allocate(7 * 4 + floats * 4).order(ByteOrder.LITTLE_ENDIAN);
		buffer.putInt(dim).putInt(hiddenDim).putInt(1).putInt(heads).putInt(heads)
				.putInt(vocab).putInt(seqLen);
		for (int i = 0; i < floats; i++) {
			buffer.putFloat((float) syntheticValue(i));
		}
		buffer.flip();

		Llama2Weights weights = new Llama2Weights(new Llama2Config(buffer), buffer);
		Assert.assertEquals(13, weights.size());
		Assert.assertEquals(new TraversalPolicy(vocab, dim), weights.require(CheckpointDecoder.EMBEDDINGS).getShape());
		Assert.assertEquals(new TraversalPolicy(1, dim), weights.require(Llama2Weights.RMS_ATT).getShape());
		Assert.assertEquals(new TraversalPolicy(1, dim, dim), weights.require(Llama2Weights.WQ).getShape());
		Assert.assertEquals(new TraversalPolicy(1, dim, dim), weights.require(Llama2Weights.WK).getShape());
		Assert.assertEquals(new TraversalPolicy(1, dim, dim), weights.require(Llama2Weights.WV).getShape());
		Assert.assertEquals(new TraversalPolicy(1, dim, dim), weights.require(Llama2Weights.WO).getShape());
		Assert.assertEquals(new TraversalPolicy(1, dim), weights.require(Llama2Weights.RMS_FFN).getShape());
		Assert.assertEquals(new TraversalPolicy(1, hiddenDim, dim), weights.require(Llama2Weights.W1).getShape());
		Assert.assertEquals(new TraversalPolicy(1, dim, hiddenDim), weights.require(Llama2Weights.W2).getShape());
		Assert.assertEquals(new TraversalPolicy(1, hiddenDim, dim), weights.require(Llama2Weights.W3).getShape());
		Assert.assertEquals(new TraversalPolicy(dim), weights.require(Llama2Weights.RMS_FINAL).getShape());
		Assert.assertEquals(new TraversalPolicy(seqLen, dim / heads / 2, 2),
				weights.require(Llama2Weights.FREQ_CIS).getShape());
		Assert.assertSame(weights.require(CheckpointDecoder.EMBEDDINGS), weights.require(Llama2Weights.WCLS));

		String[] order = {CheckpointDecoder.EMBEDDINGS, Llama2Weights.RMS_ATT, Llama2Weights.WQ,
				Llama2Weights.WK, Llama2Weights.WV, Llama2Weights.WO, Llama2Weights.RMS_FFN,
				Llama2Weights.W1, Llama2Weights.W2, Llama2Weights.W3, Llama2Weights.RMS_FINAL};
		int offset = 0;
		for (String name : order) {
			PackedCollection tensor = weights.require(name);
			int last = tensor.getMemLength() - 1;
			Assert.assertEquals(name, syntheticValue(offset), tensor.toDouble(0), 1e-6);
			Assert.assertEquals(name, syntheticValue(offset + last), tensor.toDouble(last), 1e-6);
			offset += tensor.getMemLength();
		}

		PackedCollection freqCis = weights.require(Llama2Weights.FREQ_CIS);
		Assert.assertEquals(syntheticValue(offset), freqCis.toDouble(0), 1e-6);
		Assert.assertEquals(syntheticValue(offset + freqs / 2), freqCis.toDouble(1), 1e-6);
		Assert.assertEquals("the whole checkpoint is read", 0, buffer.remaining());
	}

	/**
	 * Returns the value a synthetic checkpoint holds at a position after its header.
	 *
	 * @param index the position, in values
	 * @return the value, which differs between the positions of any two tensors' first values
	 */
	private static double syntheticValue(int index) {
		return 0.1 * Math.sin(0.7 * index + 0.3);
	}
}
