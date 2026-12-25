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
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Tests of the shared scaled dot-product attention over computed queries, keys and values, with an
 * additive mask of the query-key logits and with more than one batch entry. The reference is either
 * a direct double-precision evaluation of {@code softmax(softcap(Q Kᵀ / sqrt(d)) + mask) V} or an
 * overload that existed before the logit mask did.
 */
public class MaskedAttentionTest extends TestSuiteBase implements AttentionFeatures, ModelTestFeatures {
	/** Batch entries. */
	private static final int BATCH = 2;
	/** Attention heads. */
	private static final int HEADS = 3;
	/** Query positions, deliberately different from the key positions. */
	private static final int QUERIES = 4;
	/** Key positions. */
	private static final int KEYS = 6;
	/** Dimension of each head. */
	private static final int DIM_HEAD = 5;
	/** Largest difference from the double-precision reference. */
	private static final double TOLERANCE = 1e-4;

	/**
	 * Attention whose queries, keys and values are each the output of a computation, with a different
	 * additive mask for every batch entry, head, query and key, matches the reference.
	 */
	@Test(timeout = 120000)
	public void computedOperandsWithQueryDependentMask() {
		assertMatchesReference(0.0, false, shape(BATCH, HEADS, QUERIES, KEYS));
	}

	/** One {@code [queries, keys]} mask is shared by every batch entry and head. */
	@Test(timeout = 120000)
	public void sharedMaskAppliesToEveryHead() {
		assertMatchesReference(0.0, false, shape(QUERIES, KEYS));
	}

	/** The soft-cap bounds the logits but not the mask, and the key mask applies as well. */
	@Test(timeout = 120000)
	public void maskCombinesWithSoftcapAndKeyMask() {
		assertMatchesReference(1.5, true, shape(BATCH, HEADS, QUERIES, KEYS));
	}

	/**
	 * Keys and values computed by blocks on branches of a second model input give the result of the
	 * same tensors bound as producers.
	 */
	@Test(timeout = 120000)
	public void blockOperandsMatchProducerOperands() {
		Random random = new Random(17);
		TraversalPolicy keyShape = shape(BATCH, HEADS, KEYS, DIM_HEAD);
		PackedCollection q = randn(shape(BATCH, HEADS, QUERIES, DIM_HEAD), 0.0, 1.0, random).evaluate();
		PackedCollection context = randn(keyShape, 0.0, 1.0, random).evaluate();
		PackedCollection mask = randn(shape(QUERIES, KEYS), 0.0, 2.0, random).evaluate();

		SequentialBlock input = new SequentialBlock(keyShape);
		SequentialBlock keys = input.branch();
		keys.add(scale(keyShape, 0.5));
		SequentialBlock values = input.branch();
		values.add(scale(keyShape, 3.0));

		Model model = new Model(q.getShape());
		model.addInput(input);
		model.add(scaledDotProductAttention(BATCH, QUERIES, KEYS, HEADS, DIM_HEAD,
				keys, values, null, 0.0, null, cp(mask)));

		CollectionProducer k = cp(context).multiply(0.5);
		CollectionProducer v = cp(context).multiply(3.0);
		double[] expected = forward(scaledDotProductAttention(BATCH, QUERIES, KEYS, HEADS, DIM_HEAD,
				k, v, null, 0.0, null, cp(mask)), q);
		assertClose("block operands", expected,
				model.compile(false).forward(q, context).doubleStream().toArray(), 1e-5);
	}

	/** The mask {@link #causalLogitMask} builds gives the result of the causal flag. */
	@Test(timeout = 120000)
	public void causalMaskMatchesCausalFlag() {
		Random random = new Random(29);
		TraversalPolicy headShape = shape(BATCH, HEADS, KEYS, DIM_HEAD);
		PackedCollection q = randn(headShape, 0.0, 1.0, random).evaluate();
		PackedCollection k = randn(headShape, 0.0, 1.0, random).evaluate();
		PackedCollection v = randn(headShape, 0.0, 1.0, random).evaluate();

		double[] flag = forward(scaledDotProductAttention(BATCH, KEYS, KEYS, HEADS, DIM_HEAD,
				k, v, null, 0.0, null, true), q);
		double[] mask = forward(scaledDotProductAttention(BATCH, KEYS, KEYS, HEADS, DIM_HEAD,
				cp(k), cp(v), null, 0.0, null,
				causalLogitMask(shape(BATCH, HEADS, KEYS, KEYS))), q);
		assertClose("causal mask", flag, mask, 1e-5);
	}

	/**
	 * Self-attention over a batch gives each entry the output it has alone, with a different key mask
	 * and padding mask for each entry.
	 */
	@Test(timeout = 240000)
	public void batchedSelfAttentionMatchesEachEntryAlone() {
		Random random = new Random(5);
		int dim = HEADS * 4;
		PackedCollection qkv = randn(shape(3 * dim, dim), 0.0, 0.5, random).evaluate();
		PackedCollection out = randn(shape(dim, dim), 0.0, 0.5, random).evaluate();
		PackedCollection invFreq = new PackedCollection(shape(2)).fill(0.5);
		PackedCollection input = randn(shape(BATCH, KEYS, dim), 0.0, 1.0, random).evaluate();
		PackedCollection valid = new PackedCollection(shape(BATCH, KEYS)).fill(1.0);
		valid.setMem(KEYS - 1, 0.0);
		valid.setMem(KEYS + 1, 0.0);

		double[] batched = selfAttention(BATCH, dim, qkv, out, invFreq, valid, input);
		int size = KEYS * dim;
		for (int b = 0; b < BATCH; b++) {
			double[] alone = selfAttention(1, dim, qkv, out, invFreq,
					valid.range(shape(1, KEYS), b * KEYS), input.range(shape(1, KEYS, dim), b * size));
			for (int i = 0; i < size; i++) {
				Assert.assertEquals("entry " + b + " element " + i, alone[i], batched[b * size + i], 1e-5);
			}
		}
	}

	/**
	 * The backward pass of causal, soft-capped, normalized self-attention over a batch gives each entry
	 * the input gradient it has alone, and every weight the sum of the gradients the entries give it.
	 */
	@Test(timeout = 300000)
	public void batchedSelfAttentionGradientsMatchEachEntryAlone() {
		Random random = new Random(19);
		int dim = HEADS * 4;
		PackedCollection[] weights = {
				randn(shape(3 * dim, dim), 0.0, 0.5, random).evaluate(),
				randn(shape(dim, dim), 0.0, 0.5, random).evaluate(),
				randn(shape(dim / HEADS), 1.0, 0.1, random).evaluate(),
				randn(shape(dim / HEADS), 0.0, 0.1, random).evaluate()
		};
		PackedCollection input = randn(shape(BATCH, KEYS, dim), 0.0, 1.0, random).evaluate();
		PackedCollection gradient = randn(shape(BATCH, KEYS, dim), 0.0, 1.0, random).evaluate();

		List<double[]> batched = selfAttentionGradients(BATCH, dim, weights, input, gradient);
		int size = KEYS * dim;
		List<List<double[]>> alone = new ArrayList<>();
		for (int b = 0; b < BATCH; b++) {
			alone.add(selfAttentionGradients(1, dim, weights,
					input.range(shape(1, KEYS, dim), b * size),
					gradient.range(shape(1, KEYS, dim), b * size)));
		}

		assertGradientsMatchEachEntry(batched, alone, size, batched.size() - 1);
	}

	/**
	 * The backward pass of normalized cross-attention over a batch gives each entry the query gradient
	 * it has with its own context alone, and every weight, including the key-value projection that the
	 * context passes through, the sum of the gradients the entries give it. The bias of the key
	 * normalization moves every logit of a query by the same amount, which the softmax ignores, so its
	 * gradient is zero; every other weight gradient must not be.
	 */
	@Test(timeout = 300000)
	public void batchedCrossAttentionGradientsMatchEachEntryAlone() {
		Random random = new Random(43);
		int dim = HEADS * 4;
		PackedCollection[] weights = {
				randn(shape(dim, dim), 0.0, 0.5, random).evaluate(),
				randn(shape(2 * dim, dim), 0.0, 0.5, random).evaluate(),
				randn(shape(dim, dim), 0.0, 0.5, random).evaluate(),
				randn(shape(dim / HEADS), 1.0, 0.1, random).evaluate(),
				randn(shape(dim / HEADS), 0.0, 0.1, random).evaluate()
		};
		PackedCollection input = randn(shape(BATCH, QUERIES, dim), 0.0, 1.0, random).evaluate();
		PackedCollection context = randn(shape(BATCH, KEYS, dim), 0.0, 1.0, random).evaluate();
		PackedCollection gradient = randn(shape(BATCH, QUERIES, dim), 0.0, 1.0, random).evaluate();

		List<double[]> batched = crossAttentionGradients(BATCH, dim, weights, input, context, gradient);
		int size = QUERIES * dim;
		List<List<double[]>> alone = new ArrayList<>();
		for (int b = 0; b < BATCH; b++) {
			alone.add(crossAttentionGradients(1, dim, weights,
					input.range(shape(1, QUERIES, dim), b * size),
					context.range(shape(1, KEYS, dim), b * KEYS * dim),
					gradient.range(shape(1, QUERIES, dim), b * size)));
		}

		assertGradientsMatchEachEntry(batched, alone, size, batched.size() - 2);
	}

	/**
	 * Asserts that the gradients of a batched backward pass are those of each entry alone: the input
	 * gradient of every entry is its own, and every weight gradient is the sum over the entries.
	 *
	 * @param batched    the gradient of the batched input, followed by that of each weight
	 * @param alone      the same gradients for each entry run alone
	 * @param size       the input values of one entry
	 * @param nontrivial the number of weight gradients that must not be zero
	 */
	private void assertGradientsMatchEachEntry(List<double[]> batched, List<List<double[]>> alone, int size,
											   int nontrivial) {
		for (int b = 0; b < BATCH; b++) {
			assertClose("input gradient of entry " + b, alone.get(b).get(0),
					Arrays.copyOfRange(batched.get(0), b * size, (b + 1) * size), TOLERANCE);
		}

		Assert.assertTrue("no weight gradient was recorded", batched.size() > 2);
		int nonzero = 0;
		for (int w = 1; w < batched.size(); w++) {
			double[] expected = new double[batched.get(w).length];
			double largest = 0.0;
			for (int i = 0; i < expected.length; i++) {
				for (int b = 0; b < BATCH; b++) expected[i] += alone.get(b).get(w)[i];
				largest = Math.max(largest, Math.abs(expected[i]));
			}
			if (largest > 1e-3) nonzero++;
			assertClose("weight gradient " + w, expected, batched.get(w), TOLERANCE * Math.max(1.0, largest));
		}

		Assert.assertTrue(nonzero + " weight gradients are not trivially zero, fewer than " + nontrivial,
				nonzero >= nontrivial);
	}

	/** Cross-attention over a batch gives each entry the output it has with its own context alone. */
	@Test(timeout = 240000)
	public void batchedCrossAttentionMatchesEachEntryAlone() {
		Random random = new Random(41);
		int dim = HEADS * 4;
		PackedCollection[] weights = {
				randn(shape(dim, dim), 0.0, 0.5, random).evaluate(),
				randn(shape(2 * dim, dim), 0.0, 0.5, random).evaluate(),
				randn(shape(dim, dim), 0.0, 0.5, random).evaluate()
		};
		PackedCollection input = randn(shape(BATCH, QUERIES, dim), 0.0, 1.0, random).evaluate();
		PackedCollection context = randn(shape(BATCH, KEYS, dim), 0.0, 1.0, random).evaluate();

		double[] batched = crossAttention(BATCH, dim, weights, input, context);
		int size = QUERIES * dim;
		for (int b = 0; b < BATCH; b++) {
			double[] alone = crossAttention(1, dim, weights,
					input.range(shape(1, QUERIES, dim), b * size),
					context.range(shape(1, KEYS, dim), b * KEYS * dim));
			for (int i = 0; i < size; i++) {
				Assert.assertEquals("entry " + b + " element " + i, alone[i], batched[b * size + i], 1e-5);
			}
		}
	}

	/**
	 * Runs normalized, key-masked and value-masked self-attention.
	 *
	 * @param batch   the batch entries
	 * @param dim     the model dimension
	 * @param qkv     the fused projection
	 * @param out     the output projection
	 * @param invFreq the rotary frequencies
	 * @param valid   the key and value validity, {@code [batch, KEYS]}
	 * @param input   the sequence
	 * @return the output values
	 */
	private double[] selfAttention(int batch, int dim, PackedCollection qkv, PackedCollection out,
								   PackedCollection invFreq, PackedCollection valid, PackedCollection input) {
		PackedCollection norm = new PackedCollection(shape(dim / HEADS)).fill(1.0);
		PackedCollection bias = new PackedCollection(shape(dim / HEADS)).fill(0.1);
		return forward(sequenceAttention(batch, KEYS, dim, HEADS, qkv, out, norm, bias, norm, bias,
				invFreq, ProjectionFactory.dense(), NormalizationType.LAYER,
				cp(valid), cp(valid), 0.0, false), input);
	}

	/**
	 * Runs causal, soft-capped, normalized self-attention forward and backward.
	 *
	 * @param batch    the batch entries
	 * @param dim      the model dimension
	 * @param weights  the fused projection, the output projection, and the scale and bias of the
	 *                 query and key normalization
	 * @param input    the sequence
	 * @param gradient the gradient of the output
	 * @return the gradient of the input, followed by that of each weight
	 */
	private List<double[]> selfAttentionGradients(int batch, int dim, PackedCollection[] weights,
												  PackedCollection input, PackedCollection gradient) {
		PackedCollection invFreq = new PackedCollection(shape(2)).fill(0.5);
		List<PackedCollection> recorded = new ArrayList<>();
		Model model = new Model(shape(batch, KEYS, dim), gradientRecorder(recorded));
		model.add(sequenceAttention(batch, KEYS, dim, HEADS, weights[0], weights[1],
				weights[2], weights[3], weights[2], weights[3], invFreq, ProjectionFactory.dense(),
				NormalizationType.LAYER, null, null, 2.0, true));
		CompiledModel compiled = model.compile(true, true);
		compiled.forward(input);

		List<double[]> gradients = new ArrayList<>();
		gradients.add(compiled.backward(gradient).doubleStream().toArray());
		recorded.forEach(g -> gradients.add(g.doubleStream().toArray()));
		return gradients;
	}

	/**
	 * Runs normalized cross-attention over a context forward and backward.
	 *
	 * @param batch    the batch entries
	 * @param dim      the model dimension
	 * @param weights  the query, key-value and output projections, and the scale and bias of the
	 *                 query and key normalization
	 * @param input    the queries' sequence
	 * @param context  the context
	 * @param gradient the gradient of the output
	 * @return the gradient of the queries' sequence, followed by that of each weight
	 */
	private List<double[]> crossAttentionGradients(int batch, int dim, PackedCollection[] weights,
												   PackedCollection input, PackedCollection context,
												   PackedCollection gradient) {
		List<PackedCollection> recorded = new ArrayList<>();
		SequentialBlock contextInput = new SequentialBlock(shape(batch, KEYS, dim));
		Model model = new Model(shape(batch, QUERIES, dim), gradientRecorder(recorded));
		model.addInput(contextInput);
		model.add(sequenceCrossAttention(batch, QUERIES, KEYS, dim, HEADS, weights[0], weights[1],
				weights[2], weights[3], weights[4], weights[3], weights[4], contextInput, null));
		CompiledModel compiled = model.compile(true, true);
		compiled.forward(input, context);

		List<double[]> gradients = new ArrayList<>();
		gradients.add(compiled.backward(gradient).doubleStream().toArray());
		recorded.forEach(g -> gradients.add(g.doubleStream().toArray()));
		return gradients;
	}

	/**
	 * Runs cross-attention over a context.
	 *
	 * @param batch   the batch entries
	 * @param dim     the model dimension
	 * @param weights the query, key-value and output projections
	 * @param input   the queries' sequence
	 * @param context the context
	 * @return the output values
	 */
	private double[] crossAttention(int batch, int dim, PackedCollection[] weights,
									PackedCollection input, PackedCollection context) {
		PackedCollection norm = new PackedCollection(shape(dim / HEADS)).fill(1.0);
		PackedCollection bias = new PackedCollection(shape(dim / HEADS)).fill(0.1);
		SequentialBlock contextInput = new SequentialBlock(shape(batch, KEYS, dim));
		Model model = new Model(shape(batch, QUERIES, dim));
		model.addInput(contextInput);
		model.add(sequenceCrossAttention(batch, QUERIES, KEYS, dim, HEADS,
				weights[0], weights[1], weights[2], norm, bias, norm, bias, contextInput, null));
		CompiledModel compiled = model.compile(false);
		return compiled.forward(input, context).doubleStream().toArray();
	}

	/**
	 * Compares attention over computed operands with the double-precision reference.
	 *
	 * @param softcap   the logit soft-cap, or zero for none
	 * @param keyMasked whether the last key of the second batch entry is masked
	 * @param maskShape the shape of the additive mask
	 */
	private void assertMatchesReference(double softcap, boolean keyMasked, TraversalPolicy maskShape) {
		Random random = new Random(23);
		TraversalPolicy queryShape = shape(BATCH, HEADS, QUERIES, DIM_HEAD);
		TraversalPolicy keyShape = shape(BATCH, HEADS, KEYS, DIM_HEAD);
		PackedCollection q = randn(queryShape, 0.0, 1.0, random).evaluate();
		PackedCollection k = randn(keyShape, 0.0, 1.0, random).evaluate();
		PackedCollection v = randn(keyShape, 0.0, 1.0, random).evaluate();
		PackedCollection mask = randn(maskShape, 0.0, 3.0, random).evaluate();
		mask.setMem(1, -1.0e9);
		PackedCollection valid = new PackedCollection(shape(BATCH, KEYS)).fill(1.0);
		if (keyMasked) valid.setMem(BATCH * KEYS - 1, 0.0);

		SequentialBlock attention = new SequentialBlock(queryShape);
		attention.add(scale(queryShape, 2.0));
		attention.add(scaledDotProductAttention(BATCH, QUERIES, KEYS, HEADS, DIM_HEAD,
				cp(k).multiply(0.5), cp(v).add(1.0), null, softcap,
				keyMasked ? cp(valid) : null, cp(mask)));

		double[] expected = new double[queryShape.getTotalSize()];
		double[] qh = q.doubleStream().map(x -> 2.0 * x).toArray();
		double[] kh = k.doubleStream().map(x -> 0.5 * x).toArray();
		double[] vh = v.doubleStream().map(x -> x + 1.0).toArray();
		double[] mh = mask.doubleStream().toArray();
		double[] valids = valid.doubleStream().toArray();
		for (int row = 0; row < BATCH * HEADS * QUERIES; row++) {
			int group = row / QUERIES;
			double[] logits = new double[KEYS];
			double max = Double.NEGATIVE_INFINITY;
			for (int j = 0; j < KEYS; j++) {
				double dot = 0.0;
				for (int d = 0; d < DIM_HEAD; d++) {
					dot += qh[row * DIM_HEAD + d] * kh[(group * KEYS + j) * DIM_HEAD + d];
				}
				double logit = dot / Math.sqrt(DIM_HEAD);
				if (softcap > 0.0) logit = softcap * Math.tanh(logit / softcap);
				logits[j] = logit + mh[(row * KEYS + j) % mh.length]
						+ (valids[group / HEADS * KEYS + j] - 1.0) * MASKED_LOGIT_PENALTY;
				max = Math.max(max, logits[j]);
			}

			double total = 0.0;
			for (int j = 0; j < KEYS; j++) total += Math.exp(logits[j] - max);
			for (int j = 0; j < KEYS; j++) {
				double weight = Math.exp(logits[j] - max) / total;
				for (int d = 0; d < DIM_HEAD; d++) {
					expected[row * DIM_HEAD + d] += weight * vh[(group * KEYS + j) * DIM_HEAD + d];
				}
			}
		}

		assertClose("masked attention", expected, forward(attention, q), TOLERANCE);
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

	/**
	 * Asserts that two sets of values agree element by element.
	 *
	 * @param label     what is compared
	 * @param expected  the expected values
	 * @param actual    the actual values
	 * @param tolerance the largest difference allowed
	 */
	private void assertClose(String label, double[] expected, double[] actual, double tolerance) {
		Assert.assertEquals(label + " size", expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals(label + " element " + i, expected[i], actual[i], tolerance);
		}
	}
}
