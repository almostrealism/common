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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Tests of banded attention. On short sequences it is compared with full attention under a dense
 * mask that removes every key outside the window, forward and backward; on long ones its memory is
 * measured against the sequence length.
 */
public class WindowedAttentionTest extends TestSuiteBase implements AttentionFeatures, ModelTestFeatures {
	/** Batch entries. */
	private static final int BATCH = 2;
	/** Attention heads. */
	private static final int HEADS = 2;
	/** Dimension of each head. */
	private static final int DIM_HEAD = 4;

	/** A symmetric window over a sequence that does not divide into whole blocks. */
	@Test(timeout = 120000)
	public void symmetricWindow() {
		assertMatchesDenseMask(11, 3, 3, false, true);
	}

	/** A window that reaches further back than ahead. */
	@Test(timeout = 120000)
	public void asymmetricWindow() {
		assertMatchesDenseMask(13, 4, 1, false, true);
	}

	/** A causal window, which reaches back only. */
	@Test(timeout = 120000)
	public void causalWindow() {
		assertMatchesDenseMask(9, 2, 0, false, true);
	}

	/** A window that reaches ahead only, and further than the sequence is long. */
	@Test(timeout = 120000)
	public void windowPastTheEnd() {
		assertMatchesDenseMask(6, 0, 50, false, false);
	}

	/** A window of each position alone. */
	@Test(timeout = 120000)
	public void ownPositionOnly() {
		assertMatchesDenseMask(5, 0, 0, false, true);
	}

	/** A window that reaches every key from every query. */
	@Test(timeout = 120000)
	public void unboundedWindow() {
		assertMatchesDenseMask(5, 9, 9, false, false);
	}

	/**
	 * A window that stops short of the sequence on both sides, but whose blocks would hold more scores
	 * than full attention does, is full attention under its band.
	 */
	@Test(timeout = 120000)
	public void windowWiderThanItsBlocksSaveIsFullAttention() {
		assertMatchesDenseMask(8, 6, 6, false, false);
	}

	/**
	 * A window of every earlier position and none later is causal attention, and gives the output of
	 * {@link #scaledDotProductAttention(int, int, int, int, int, PackedCollection, PackedCollection,
	 * org.almostrealism.graph.Receptor, double, io.almostrealism.relation.Producer, boolean)} with causal
	 * masking.
	 */
	@Test(timeout = 120000)
	public void windowOfEveryEarlierPositionIsCausalAttention() {
		int length = 6;
		Random random = new Random(17);
		TraversalPolicy shape = shape(BATCH, HEADS, length, DIM_HEAD);
		PackedCollection q = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection k = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection v = randn(shape, 0.0, 1.0, random).evaluate();

		double[] causal = forward(scaledDotProductAttention(BATCH, length, length, HEADS, DIM_HEAD,
				k, v, null, 0.0, null, true), q);
		double[] windowed = forward(windowedScaledDotProductAttention(BATCH, length, HEADS, DIM_HEAD,
				length + 3, 0, cp(k), cp(v), null), q);
		Assert.assertArrayEquals(causal, windowed, 1e-6);
	}

	/** Keys masked in one batch entry only are removed from the windows of that entry only. */
	@Test(timeout = 120000)
	public void windowWithKeyMask() {
		assertMatchesDenseMask(9, 2, 2, true, true);
	}

	/** A window that reaches a negative number of positions is rejected. */
	@Test(timeout = 60000)
	public void negativeWindowIsRejected() {
		PackedCollection k = new PackedCollection(shape(1, 1, 4, DIM_HEAD));
		Assert.assertThrows(IllegalArgumentException.class, () ->
				windowedScaledDotProductAttention(1, 4, 1, DIM_HEAD, -1, 1, cp(k), cp(k), null));
	}

	/** Arguments that describe no windows, or windows that leave out part of the sequence, are rejected. */
	@Test(timeout = 60000)
	public void windowsThatDoNotCoverTheSequenceAreRejected() {
		PackedCollection sequence = new PackedCollection(shape(BATCH, HEADS, 7, DIM_HEAD));
		int[][] invalid = {{0, 7, 1, 0}, {1, 0, 1, 0}, {1, 7, 0, 0}, {1, 9, 1, -1}, {2, 3, 3, 0}, {1, 8, 1, 2}};
		for (int[] args : invalid) {
			Assert.assertThrows(IllegalArgumentException.class, () ->
					sequenceWindows(args[0], args[1], args[2], args[3], cp(sequence)));
		}
	}

	/**
	 * The gradients of the query, key and value projections are those of full attention under the
	 * dense band mask, when the keys and values are computed by blocks.
	 */
	@Test(timeout = 240000)
	public void projectionGradientsMatchDenseMask() {
		int length = 7;
		int before = 2;
		int after = 1;
		Random random = new Random(31);
		TraversalPolicy shape = shape(BATCH, HEADS, length, DIM_HEAD);
		PackedCollection[] weights = new PackedCollection[3];
		for (int i = 0; i < weights.length; i++) {
			weights[i] = randn(shape(DIM_HEAD, DIM_HEAD), 0.0, 0.7, random).evaluate();
		}
		PackedCollection input = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection outputGradient = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection mask = denseMask(length, before, after);

		List<List<PackedCollection>> gradients = new ArrayList<>();
		List<double[]> outputs = new ArrayList<>();
		for (boolean windowed : new boolean[]{false, true}) {
			SequentialBlock main = new SequentialBlock(shape);
			SequentialBlock keys = main.branch();
			keys.add(dense(weights[1]));
			SequentialBlock values = main.branch();
			values.add(dense(weights[2]));
			main.add(dense(weights[0]));
			main.reshape(shape);
			keys.reshape(shape);
			values.reshape(shape);
			main.add(windowed ?
					windowedScaledDotProductAttention(BATCH, length, HEADS, DIM_HEAD,
							before, after, keys, values, null) :
					scaledDotProductAttention(BATCH, length, length, HEADS, DIM_HEAD,
							keys, values, null, 0.0, null, cp(mask)));

			List<PackedCollection> recorded = new ArrayList<>();
			Model model = new Model(shape, gradientRecorder(recorded));
			model.add(main);
			CompiledModel compiled = model.compile(true, true);
			outputs.add(compiled.forward(input).doubleStream().toArray());
			compiled.backward(outputGradient);
			gradients.add(recorded);
		}

		Assert.assertArrayEquals(outputs.get(0), outputs.get(1), 1e-5);
		Assert.assertEquals(weights.length, gradients.get(0).size());
		Assert.assertEquals(weights.length, gradients.get(1).size());
		for (int i = 0; i < weights.length; i++) {
			double[] expected = gradients.get(0).get(i).doubleStream().toArray();
			double[] actual = gradients.get(1).get(i).doubleStream().toArray();
			double largest = 0.0;
			for (double value : expected) largest = Math.max(largest, Math.abs(value));
			Assert.assertTrue("gradient " + i + " is trivially zero", largest > 1e-3);
			Assert.assertArrayEquals("gradient " + i, expected, actual, 1e-4 * Math.max(1.0, largest));
		}
	}

	/**
	 * As {@link #projectionGradientsMatchDenseMask()}, and the gradient of the input the three
	 * projections read, for the same batched sequence and window.
	 */
	@Test(timeout = 240000)
	public void projectionAndInputGradientsMatchDenseMask() {
		assertProjectionGradientsMatchDenseMask(BATCH, 7, 2, 1);
	}

	/**
	 * As {@link #projectionAndInputGradientsMatchDenseMask()}, for a single batch entry and a window as
	 * long on both sides, whose runs overlap so far that a key is read by three blocks.
	 */
	@Test(timeout = 240000)
	public void singleEntryProjectionGradientsMatchDenseMask() {
		assertProjectionGradientsMatchDenseMask(1, 11, 3, 3);
	}

	/**
	 * Asserts that banded attention over keys and values computed by blocks delivers to the query, key
	 * and value projections, and to the input all three read, the gradients of full attention under the
	 * dense band mask. Every value is read before the compiled model is closed, since closing it
	 * releases the input gradient and the memory it shared.
	 *
	 * @param batch  the batch size
	 * @param length the sequence length
	 * @param before the positions before its own that a query attends to
	 * @param after  the positions after its own that a query attends to
	 */
	private void assertProjectionGradientsMatchDenseMask(int batch, int length, int before, int after) {
		Random random = new Random(31);
		TraversalPolicy shape = shape(batch, HEADS, length, DIM_HEAD);
		PackedCollection[] weights = new PackedCollection[3];
		for (int i = 0; i < weights.length; i++) {
			weights[i] = randn(shape(DIM_HEAD, DIM_HEAD), 0.0, 0.7, random).evaluate();
		}
		PackedCollection input = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection outputGradient = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection mask = denseMask(length, before, after);

		List<List<double[]>> gradients = new ArrayList<>();
		List<double[]> outputs = new ArrayList<>();
		for (boolean windowed : new boolean[]{false, true}) {
			SequentialBlock main = new SequentialBlock(shape);
			SequentialBlock keys = main.branch();
			keys.add(dense(weights[1]));
			SequentialBlock values = main.branch();
			values.add(dense(weights[2]));
			main.add(dense(weights[0]));
			main.reshape(shape);
			keys.reshape(shape);
			values.reshape(shape);
			main.add(windowed ?
					windowedScaledDotProductAttention(batch, length, HEADS, DIM_HEAD,
							before, after, keys, values, null) :
					scaledDotProductAttention(batch, length, length, HEADS, DIM_HEAD,
							keys, values, null, 0.0, null, cp(mask)));

			List<PackedCollection> recorded = new ArrayList<>();
			Model model = new Model(shape, gradientRecorder(recorded));
			model.add(main);
			List<double[]> results = new ArrayList<>();
			try (CompiledModel compiled = model.compile(true, true)) {
				outputs.add(compiled.forward(input).doubleStream().toArray());
				double[] inputGradient = compiled.backward(outputGradient).doubleStream().toArray();
				recorded.forEach(gradient -> results.add(gradient.doubleStream().toArray()));
				results.add(inputGradient);
			}
			gradients.add(results);
		}

		Assert.assertArrayEquals(outputs.get(0), outputs.get(1), 1e-5);
		Assert.assertEquals(weights.length + 1, gradients.get(0).size());
		Assert.assertEquals(weights.length + 1, gradients.get(1).size());
		for (int i = 0; i <= weights.length; i++) {
			double[] expected = gradients.get(0).get(i);
			double[] actual = gradients.get(1).get(i);
			double largest = 0.0;
			for (double value : expected) largest = Math.max(largest, Math.abs(value));
			Assert.assertTrue("gradient " + i + " is trivially zero", largest > 1e-3);
			Assert.assertArrayEquals("gradient " + i, expected, actual, 1e-4 * Math.max(1.0, largest));
		}
	}

	/**
	 * Memory grows with the length of the sequence and not with its square: doubling a long sequence
	 * at most little more than doubles the memory that compiling and running the attention adds, and
	 * that memory is a small part of what the scores of full attention alone would occupy. Most of
	 * what is measured is the compiler's cache of index series rather than the attention's own
	 * buffers, so the comparison understates the difference.
	 */
	@Test(timeout = 300000)
	public void memoryGrowsWithLengthTimesWindow() {
		int length = 16384;
		int reach = 16;
		long shorter = peakMemory(length, reach);
		long longer = peakMemory(2 * length, reach);
		long positions = 2L * length;
		long denseScores = positions * positions * Hardware.getLocalHardware().getPrecision().bytes();
		log("Peak bytes for " + length + " positions: " + shorter + ", for " + 2 * length
				+ " positions: " + longer + ", dense scores of the latter: " + denseScores);

		Assert.assertTrue("memory was not measured", shorter > 0);
		Assert.assertTrue("longer=" + longer + " shorter=" + shorter, longer < 2.5 * shorter);
		Assert.assertTrue("longer=" + longer + " denseScores=" + denseScores, longer < denseScores / 10);
	}

	/**
	 * Measures the most memory in use while banded attention over a random sequence is built,
	 * compiled and run, beyond what was in use before. The memory of what earlier tests left behind is
	 * collected first, so that its release is not counted against the attention.
	 *
	 * @param length the sequence length
	 * @param reach  the positions each query attends to on either side of its own
	 * @return the additional bytes
	 */
	private long peakMemory(int length, int reach) {
		TraversalPolicy shape = shape(1, 1, length, DIM_HEAD);
		PackedCollection q = new PackedCollection(shape).randnFill();
		PackedCollection k = new PackedCollection(shape).randnFill();
		PackedCollection v = new PackedCollection(shape).randnFill();

		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			long initial = sampler.settle().tracked();
			sampler.resetPeaks();
			Model model = new Model(shape);
			model.add(windowedScaledDotProductAttention(1, length, 1, DIM_HEAD,
					reach, reach, cp(k), cp(v), null));
			CompiledModel compiled = model.compile(false);
			Assert.assertEquals(shape.getTotalSize(), compiled.forward(q).getMemLength());
			sampler.sampleTracked();
			long peak = sampler.getPeakTracked() - initial;
			compiled.destroy();
			return peak;
		}
	}

	/**
	 * Compares banded attention with full attention under the equivalent dense mask.
	 *
	 * @param length    the sequence length
	 * @param before    the positions before its own that a query attends to
	 * @param after     the positions after its own that a query attends to
	 * @param keyMasked whether to mask two keys of the second batch entry
	 * @param blocked   whether the sequence should be cut into blocks, rather than attended in full
	 */
	private void assertMatchesDenseMask(int length, int before, int after, boolean keyMasked, boolean blocked) {
		Random random = new Random(13);
		TraversalPolicy shape = shape(BATCH, HEADS, length, DIM_HEAD);
		PackedCollection q = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection k = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection v = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection valid = new PackedCollection(shape(BATCH, length)).fill(1.0);
		if (keyMasked) {
			valid.setMem(length, 0.0);
			valid.setMem(length + 4, 0.0);
		}

		double[] full = forward(scaledDotProductAttention(BATCH, length, length, HEADS, DIM_HEAD,
				cp(k), cp(v), null, 0.0, cp(valid), cp(denseMask(length, before, after))), q);
		Block attention = windowedScaledDotProductAttention(BATCH, length, HEADS, DIM_HEAD,
				before, after, cp(k), cp(v), keyMasked ? cp(valid) : null);
		Assert.assertEquals("cut into blocks", blocked, containsWindows(attention));
		Assert.assertArrayEquals(full, forward(attention, q), 1e-5);
	}

	/**
	 * Whether a block, or any block inside it, is the layer that cuts a sequence into windows.
	 *
	 * @param block the block
	 * @return true if the sequence is attended in blocks
	 */
	private boolean containsWindows(Block block) {
		if (block instanceof SequentialBlock) {
			return ((SequentialBlock) block).getBlocks().stream().anyMatch(this::containsWindows);
		}

		return block.describe().startsWith("sequenceWindows ");
	}

	/**
	 * The {@code [length, length]} additive mask that removes every key outside the window.
	 *
	 * @param length the sequence length
	 * @param before the positions before its own that a query attends to
	 * @param after  the positions after its own that a query attends to
	 * @return the mask
	 */
	private PackedCollection denseMask(int length, int before, int after) {
		TraversalPolicy grid = shape(1, length, length);
		CollectionProducer query = broadcast(grid, 1, integers(0, length));
		CollectionProducer key = broadcast(grid, 2, integers(0, length));
		CollectionProducer following = greaterThan(key, query.add(c((double) after)),
				c(-MASKED_LOGIT_PENALTY), c(0.0));
		PackedCollection mask = greaterThan(query, key.add(c((double) before)),
				c(-MASKED_LOGIT_PENALTY), following).reshape(length, length).evaluate();

		double[] values = mask.doubleStream().toArray();
		Assert.assertEquals(length * length, values.length);
		for (int i = 0; i < values.length; i++) {
			int offset = i % length - i / length;
			Assert.assertEquals("mask entry " + i, offset >= -before && offset <= after, values[i] == 0.0);
		}

		return mask;
	}

	/**
	 * Compiles a block for inference and runs it.
	 *
	 * @param block the block
	 * @param input its input
	 * @return the output values
	 */
	private double[] forward(Block block, PackedCollection input) {
		Model model = new Model(block.getInputShape());
		model.add(block);
		return model.compile(false).forward(input).doubleStream().toArray();
	}
}
