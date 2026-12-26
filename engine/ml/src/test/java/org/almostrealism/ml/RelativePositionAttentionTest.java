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

package org.almostrealism.ml;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.ConvolutionWeights;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;

/**
 * Tests of {@link RelativePositionAttentionFeatures}: the index moves between relative and
 * absolute positions checked by hand, and the attention output against a host evaluation of
 * the defining formula, for sequences both longer and shorter than the window.
 */
public class RelativePositionAttentionTest extends TestSuiteBase implements RelativePositionAttentionFeatures {

	/** Channels of the random cases. */
	private static final int CHANNELS = 4;

	/** Heads of the random cases. */
	private static final int HEADS = 2;

	/** Relative window of the random cases. */
	private static final int WINDOW = 2;

	/**
	 * With length 3 and window 1, relative column {@code r} of row {@code i} lands in absolute
	 * column {@code i + r - 1}; out-of-window entries are zero, and the inverse move recovers the
	 * in-range entries.
	 */
	@Test(timeout = 60000)
	public void relativeIndexMovesHandChecked() {
		// rows i = 0..2, columns r = 0..2 (offsets -1, 0, +1)
		PackedCollection rel = pack(1, 2, 3, 4, 5, 6, 7, 8, 9).reshape(1, 1, 3, 3);
		PackedCollection abs = relativeToAbsolute(cp(rel), 1).evaluate();
		Assert.assertArrayEquals(new double[] {
				2, 3, 0,
				4, 5, 6,
				0, 7, 8}, abs.doubleStream().toArray(), 0.0);

		PackedCollection back = absoluteToRelative(cp(abs), 1).evaluate();
		Assert.assertArrayEquals(new double[] {
				0, 2, 3,
				4, 5, 6,
				7, 8, 0}, back.doubleStream().toArray(), 0.0);
	}

	/**
	 * Two absolute-to-relative moves whose padded inputs have the same shape, length 6 with window
	 * 1 and length 4 with window 2 (both {@code [24, 8]}), each produce their own result: they
	 * must not share a compiled kernel.
	 */
	@Test(timeout = 60000)
	public void absoluteToRelativeDistinguishesWindows() {
		assertAbsoluteToRelative(4, 6, 1);
		assertAbsoluteToRelative(6, 4, 2);
	}

	/**
	 * Checks {@link #absoluteToRelative} on {@code [1, heads, length, length]} holding the integers from one
	 * against {@code out[i, r] = abs[i, i + r - w]}, zero outside the sequence.
	 *
	 * @param heads  the head count
	 * @param length the sequence length
	 * @param window the window {@code w}
	 */
	private void assertAbsoluteToRelative(int heads, int length, int window) {
		int width = 2 * window + 1;
		int size = heads * length * length;
		PackedCollection abs = integers(1, size + 1).evaluate().reshape(1, heads, length, length);

		double[] expected = new double[heads * length * width];
		for (int h = 0; h < heads; h++) {
			for (int i = 0; i < length; i++) {
				for (int r = 0; r < width; r++) {
					int j = i + r - window;
					expected[(h * length + i) * width + r] =
							j < 0 || j >= length ? 0.0 : 1.0 + (h * length + i) * length + j;
				}
			}
		}

		PackedCollection rel = absoluteToRelative(cp(abs), window).evaluate();
		Assert.assertArrayEquals(expected, rel.doubleStream().toArray(), 0.0);
	}

	/** Attention over a sequence longer than the window matches the formula. */
	@Test(timeout = 180000)
	public void attentionMatchesReferenceLong() {
		assertMatchesReference(9, true, 23);
	}

	/** Attention over a sequence shorter than the window, with per-head embeddings, matches the formula. */
	@Test(timeout = 180000)
	public void attentionMatchesReferenceShort() {
		assertMatchesReference(2, false, 29);
	}

	/**
	 * Checks attention for one configuration against {@link #reference}.
	 *
	 * @param length the sequence length
	 * @param shared whether the relative embeddings are shared by the heads
	 * @param seed   the random seed
	 */
	private void assertMatchesReference(int length, boolean shared, long seed) {
		Random random = new Random(seed);
		int dim = CHANNELS / HEADS;
		int rows = 2 * WINDOW + 1;
		PackedCollection x = randn(random, 1, CHANNELS, length);
		ConvolutionWeights q = weights(random);
		ConvolutionWeights k = weights(random);
		ConvolutionWeights v = weights(random);
		ConvolutionWeights o = weights(random);
		PackedCollection ek = randn(random, shared ? 1 : HEADS, rows, dim);
		PackedCollection ev = randn(random, shared ? 1 : HEADS, rows, dim);

		PackedCollection out = relativePositionSelfAttention(cp(x), HEADS, q, k, v, o, ek, ev).evaluate();
		Assert.assertEquals(CHANNELS * length, out.getShape().getTotalSize());

		double[] expected = reference(arr(x), length, q, k, v, o, arr(ek), arr(ev), shared);
		double[] actual = out.doubleStream().toArray();
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals("element " + i, expected[i], actual[i], 1e-3);
		}
	}

	/**
	 * Host evaluation of windowed relative-position attention for batch one.
	 *
	 * @param x      input, flat {@code [C, T]}
	 * @param length T
	 * @param q      query projection
	 * @param k      key projection
	 * @param v      value projection
	 * @param o      output projection
	 * @param ek     relative keys
	 * @param ev     relative values
	 * @param shared whether embeddings are shared
	 * @return output, flat {@code [C, T]}
	 */
	private double[] reference(double[] x, int length, ConvolutionWeights q, ConvolutionWeights k,
							   ConvolutionWeights v, ConvolutionWeights o, double[] ek, double[] ev,
							   boolean shared) {
		int dim = CHANNELS / HEADS;
		int rows = 2 * WINDOW + 1;
		double[] qs = pointwise(x, q, length);
		double[] ks = pointwise(x, k, length);
		double[] vs = pointwise(x, v, length);
		double[] merged = new double[CHANNELS * length];

		for (int h = 0; h < HEADS; h++) {
			int e = shared ? 0 : h;
			for (int i = 0; i < length; i++) {
				double[] s = new double[length];
				double max = Double.NEGATIVE_INFINITY;
				for (int j = 0; j < length; j++) {
					int r = j - i + WINDOW;
					for (int c = 0; c < dim; c++) {
						double qv = qs[(h * dim + c) * length + i] / Math.sqrt(dim);
						s[j] += qv * ks[(h * dim + c) * length + j];
						if (r >= 0 && r < rows) s[j] += qv * ek[(e * rows + r) * dim + c];
					}

					max = Math.max(max, s[j]);
				}

				double total = 0;
				for (int j = 0; j < length; j++) {
					s[j] = Math.exp(s[j] - max);
					total += s[j];
				}

				for (int c = 0; c < dim; c++) {
					double sum = 0;
					for (int j = 0; j < length; j++) {
						double p = s[j] / total;
						int r = j - i + WINDOW;
						sum += p * vs[(h * dim + c) * length + j];
						if (r >= 0 && r < rows) sum += p * ev[(e * rows + r) * dim + c];
					}

					merged[(h * dim + c) * length + i] = sum;
				}
			}
		}

		return pointwise(merged, o, length);
	}

	/**
	 * Host pointwise convolution of a flat {@code [C, T]} signal.
	 *
	 * @param x      the signal
	 * @param w      the projection
	 * @param length T
	 * @return the projected signal
	 */
	private double[] pointwise(double[] x, ConvolutionWeights w, int length) {
		double[] weight = arr(w.getWeight());
		double[] bias = arr(w.getBias());
		double[] y = new double[CHANNELS * length];
		for (int out = 0; out < CHANNELS; out++) {
			for (int t = 0; t < length; t++) {
				double sum = bias[out];
				for (int in = 0; in < CHANNELS; in++) sum += weight[out * CHANNELS + in] * x[in * length + t];
				y[out * length + t] = sum;
			}
		}

		return y;
	}

	/**
	 * Random pointwise projection parameters.
	 *
	 * @param random the source
	 * @return the parameters
	 */
	private ConvolutionWeights weights(Random random) {
		return new ConvolutionWeights(randn(random, CHANNELS, CHANNELS, 1), randn(random, CHANNELS));
	}

	/**
	 * Random normal collection.
	 *
	 * @param random the source
	 * @param dims   the shape
	 * @return the collection
	 */
	private PackedCollection randn(Random random, int... dims) {
		return new PackedCollection(shape(dims)).randnFill(random);
	}

	/**
	 * The values of a collection.
	 *
	 * @param c the collection
	 * @return its values
	 */
	private static double[] arr(PackedCollection c) {
		return c.doubleStream().toArray();
	}
}
