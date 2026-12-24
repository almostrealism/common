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

package org.almostrealism.layers.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.ConvolutionWeights;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;

/**
 * Tests of the gated residual stack and the dilated residual block of
 * {@link org.almostrealism.layers.ResidualConvolutionFeatures}: shapes, a hand-checked
 * single-layer case, agreement with a host-side evaluation of the defining formulas built on
 * {@link ConvolutionReference}, and determinism.
 */
public class ResidualConvolutionTests extends TestSuiteBase implements LayerFeatures {

	/** Batch size of the random cases. */
	private static final int BATCH = 1;

	/** Hidden channels of the random cases. */
	private static final int HIDDEN = 4;

	/** Signal length of the random cases. */
	private static final int LENGTH = 13;

	/**
	 * A one-layer, one-channel stack with unit pointwise weights reduces to
	 * {@code tanh(a0) * sigmoid(a1)}, where {@code a} is the dilated convolution: checked by hand.
	 */
	@Test(timeout = 60000)
	public void singleLayerHandChecked() {
		PackedCollection x = pack(1.0, -1.0, 0.5).reshape(1, 1, 3);
		// conv: channel 0 doubles the centre tap, channel 1 is the identity
		ConvolutionWeights layer = new ConvolutionWeights(
				pack(0, 2, 0, 0, 1, 0).reshape(2, 1, 3), pack(0.0, 0.0));
		ConvolutionWeights resSkip = new ConvolutionWeights(pack(1.0).reshape(1, 1, 1), pack(0.0));

		PackedCollection out = gatedResidualStack(cp(x), null,
				new ConvolutionWeights[] {layer}, new ConvolutionWeights[] {resSkip}, null, 1).evaluate();
		Assert.assertEquals(3, out.getShape().getTotalSize());
		for (int t = 0; t < 3; t++) {
			double v = x.toDouble(t);
			assertEquals(Math.tanh(2 * v) / (1 + Math.exp(-v)), out.toDouble(t));
		}
	}

	/** A three-layer stack with global conditioning matches the host evaluation of its formula. */
	@Test(timeout = 180000)
	public void gatedStackMatchesReference() {
		int layers = 3;
		int condChannels = 5;
		int kernel = 3;
		int rate = 2;
		Random random = new Random(41);

		PackedCollection x = randn(random, BATCH, HIDDEN, LENGTH);
		PackedCollection g = randn(random, BATCH, condChannels, 1);
		ConvolutionWeights[] in = new ConvolutionWeights[layers];
		ConvolutionWeights[] rs = new ConvolutionWeights[layers];
		for (int i = 0; i < layers; i++) {
			in[i] = weights(random, 2 * HIDDEN, HIDDEN, kernel);
			rs[i] = weights(random, i < layers - 1 ? 2 * HIDDEN : HIDDEN, HIDDEN, 1);
		}

		ConvolutionWeights cond = weights(random, 2 * HIDDEN * layers, condChannels, 1);

		PackedCollection out = gatedResidualStack(cp(x), cp(g), in, rs, cond, rate).evaluate();
		Assert.assertEquals(BATCH * HIDDEN * LENGTH, out.getShape().getTotalSize());

		double[] expected = referenceGatedStack(x.doubleStream().toArray(), g.doubleStream().toArray(),
				condChannels, in, rs, cond, rate);
		ConvolutionReference.assertClose(expected, out.doubleStream().toArray(), 1e-3);
	}

	/** A dilated residual block with two convolutions per step matches its host evaluation. */
	@Test(timeout = 180000)
	public void dilatedBlockMatchesReference() {
		int[] dilations = {1, 3, 5};
		int kernel = 3;
		Random random = new Random(43);
		PackedCollection x = randn(random, BATCH, HIDDEN, LENGTH);
		ConvolutionWeights[] first = new ConvolutionWeights[dilations.length];
		ConvolutionWeights[] second = new ConvolutionWeights[dilations.length];
		for (int j = 0; j < dilations.length; j++) {
			first[j] = weights(random, HIDDEN, HIDDEN, kernel);
			second[j] = weights(random, HIDDEN, HIDDEN, kernel);
		}

		PackedCollection out = dilatedResidualBlock(cp(x), first, second, dilations, 0.1).evaluate();
		Assert.assertEquals(BATCH * HIDDEN * LENGTH, out.getShape().getTotalSize());

		double[] v = x.doubleStream().toArray();
		for (int j = 0; j < dilations.length; j++) {
			double[] t = conv(leaky(v, 0.1), first[j], dilations[j]);
			t = conv(leaky(t, 0.1), second[j], 1);
			v = add(v, t);
		}

		ConvolutionReference.assertClose(v, out.doubleStream().toArray(), 1e-3);
	}

	/** The single-convolution form of the block (no second convolutions) matches its host evaluation. */
	@Test(timeout = 120000)
	public void singleConvolutionBlockMatchesReference() {
		int[] dilations = {1, 3};
		Random random = new Random(47);
		PackedCollection x = randn(random, BATCH, HIDDEN, LENGTH);
		ConvolutionWeights[] first = {weights(random, HIDDEN, HIDDEN, 3), weights(random, HIDDEN, HIDDEN, 3)};

		PackedCollection out = dilatedResidualBlock(cp(x), first, null, dilations, 0.1).evaluate();

		double[] v = x.doubleStream().toArray();
		for (int j = 0; j < dilations.length; j++) {
			v = add(v, conv(leaky(v, 0.1), first[j], dilations[j]));
		}

		ConvolutionReference.assertClose(v, out.doubleStream().toArray(), 1e-3);
	}

	/** Evaluating the same stack twice gives identical results. */
	@Test(timeout = 120000)
	public void gatedStackDeterministic() {
		Random random = new Random(53);
		PackedCollection x = randn(random, BATCH, HIDDEN, LENGTH);
		ConvolutionWeights[] in = {weights(random, 2 * HIDDEN, HIDDEN, 5), weights(random, 2 * HIDDEN, HIDDEN, 5)};
		ConvolutionWeights[] rs = {weights(random, 2 * HIDDEN, HIDDEN, 1), weights(random, HIDDEN, HIDDEN, 1)};

		double[] first = gatedResidualStack(cp(x), null, in, rs, null, 1).evaluate().doubleStream().toArray();
		double[] second = gatedResidualStack(cp(x), null, in, rs, null, 1).evaluate().doubleStream().toArray();
		Assert.assertArrayEquals(first, second, 0.0);
	}

	/**
	 * A stack with no layers, with a residual/skip convolution count that differs from the
	 * layer count, or whose conditioning projection supplies the wrong number of channels is
	 * rejected, as is a dilated block whose convolution arrays do not match its dilations.
	 */
	@Test(timeout = 60000)
	public void rejectsMismatchedParameters() {
		Random random = new Random(59);
		PackedCollection x = randn(random, BATCH, HIDDEN, LENGTH);
		ConvolutionWeights[] in = {weights(random, 2 * HIDDEN, HIDDEN, 3), weights(random, 2 * HIDDEN, HIDDEN, 3)};
		ConvolutionWeights[] rs = {weights(random, 2 * HIDDEN, HIDDEN, 1), weights(random, HIDDEN, HIDDEN, 1)};

		Assert.assertThrows(IllegalArgumentException.class, () -> gatedResidualStack(cp(x), null,
				new ConvolutionWeights[0], new ConvolutionWeights[0], null, 1));
		Assert.assertThrows(IllegalArgumentException.class, () -> gatedResidualStack(cp(x), null,
				in, new ConvolutionWeights[] {rs[0]}, null, 1));

		PackedCollection g = randn(random, BATCH, 3, 1);
		ConvolutionWeights tooNarrow = weights(random, 2 * HIDDEN, 3, 1);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> gatedResidualStack(cp(x), cp(g), in, rs, tooNarrow, 1));

		PackedCollection wrongLength = randn(random, BATCH, 3, 2);
		ConvolutionWeights cond = weights(random, 2 * HIDDEN * in.length, 3, 1);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> gatedResidualStack(cp(x), cp(wrongLength), in, rs, cond, 1));

		ConvolutionWeights[] block = {weights(random, HIDDEN, HIDDEN, 3)};
		Assert.assertThrows(IllegalArgumentException.class,
				() -> dilatedResidualBlock(cp(x), block, null, new int[] {1, 3}, 0.1));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> dilatedResidualBlock(cp(x), block, new ConvolutionWeights[0], new int[] {1}, 0.1));
	}

	/**
	 * Host evaluation of the gated residual stack formula of
	 * {@link org.almostrealism.layers.ResidualConvolutionFeatures#gatedResidualStack}.
	 *
	 * @param x             input, flat {@code [1, H, L]}
	 * @param g             global conditioning, flat {@code [1, C, 1]}
	 * @param condChannels  conditioning channels
	 * @param in            dilated convolutions
	 * @param rs            residual/skip convolutions
	 * @param cond          conditioning projection
	 * @param rate          dilation rate
	 * @return the stack output, flat {@code [1, H, L]}
	 */
	private double[] referenceGatedStack(double[] x, double[] g, int condChannels,
										 ConvolutionWeights[] in, ConvolutionWeights[] rs,
										 ConvolutionWeights cond, int rate) {
		double[] c = ConvolutionReference.conv1d(g, 1, condChannels, 1,
				array(cond.getWeight()), array(cond.getBias()), cond.getOutputChannels(), 1, 1, 0, 1);
		double[] out = new double[HIDDEN * LENGTH];
		int dilation = 1;
		for (int i = 0; i < in.length; i++) {
			double[] a = conv(x, in[i], dilation);
			double[] acts = new double[HIDDEN * LENGTH];
			for (int h = 0; h < HIDDEN; h++) {
				for (int t = 0; t < LENGTH; t++) {
					double f = a[h * LENGTH + t] + c[2 * HIDDEN * i + h];
					double s = a[(HIDDEN + h) * LENGTH + t] + c[2 * HIDDEN * i + HIDDEN + h];
					acts[h * LENGTH + t] = Math.tanh(f) / (1 + Math.exp(-s));
				}
			}

			double[] r = conv(acts, rs[i], 1);
			for (int j = 0; j < HIDDEN * LENGTH; j++) {
				if (i < in.length - 1) {
					x[j] += r[j];
					out[j] += r[HIDDEN * LENGTH + j];
				} else {
					out[j] += r[j];
				}
			}

			dilation *= rate;
		}

		return out;
	}

	/**
	 * A length-preserving reference convolution of a flat {@code [1, in, LENGTH]} signal.
	 *
	 * @param x        the signal
	 * @param w        the convolution
	 * @param dilation the dilation
	 * @return the output, flat {@code [1, out, LENGTH]}
	 */
	private double[] conv(double[] x, ConvolutionWeights w, int dilation) {
		int k = w.getKernelSize();
		return ConvolutionReference.conv1d(x, 1, w.getInputChannels(), LENGTH, array(w.getWeight()),
				array(w.getBias()), w.getOutputChannels(), k, 1, dilation * (k - 1) / 2, dilation);
	}

	/**
	 * Element-wise leaky rectifier of an array.
	 *
	 * @param x     values
	 * @param slope negative slope
	 * @return rectified values
	 */
	private static double[] leaky(double[] x, double slope) {
		double[] y = new double[x.length];
		for (int i = 0; i < x.length; i++) y[i] = x[i] >= 0 ? x[i] : slope * x[i];
		return y;
	}

	/**
	 * Element-wise sum of two arrays.
	 *
	 * @param a first
	 * @param b second
	 * @return the sum
	 */
	private static double[] add(double[] a, double[] b) {
		double[] y = new double[a.length];
		for (int i = 0; i < a.length; i++) y[i] = a[i] + b[i];
		return y;
	}

	/**
	 * The values of a collection, or null for a null collection.
	 *
	 * @param c the collection
	 * @return its values
	 */
	private static double[] array(PackedCollection c) {
		return c == null ? null : c.doubleStream().toArray();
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
	 * Random convolution parameters scaled to keep activations moderate.
	 *
	 * @param random the source
	 * @param out    output channels
	 * @param in     input channels
	 * @param kernel kernel size
	 * @return the parameters
	 */
	private ConvolutionWeights weights(Random random, int out, int in, int kernel) {
		PackedCollection w = cp(randn(random, out, in, kernel)).multiply(1.0 / Math.sqrt(in * kernel)).evaluate();
		return new ConvolutionWeights(w, randn(random, out));
	}
}
