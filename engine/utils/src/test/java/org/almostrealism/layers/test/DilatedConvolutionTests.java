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
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;

/**
 * Tests of the dilated 1D convolution computation
 * ({@link LayerFeatures#convolution1d(io.almostrealism.relation.Producer, PackedCollection,
 * PackedCollection, int, int, int)}), its layer form, and the element-wise primitives the
 * residual stacks use with it: the leaky rectifier, the gated tanh activation and axis reversal.
 */
public class DilatedConvolutionTests extends TestSuiteBase implements LayerFeatures {

	/** A dilation-two kernel of three taps reads positions {@code t, t+2, t+4}: checked by hand. */
	@Test(timeout = 60000)
	public void dilatedHandChecked() {
		PackedCollection x = pack(1, 2, 3, 4, 5, 6, 7).reshape(1, 1, 7);
		PackedCollection w = pack(1.0, 10.0, 100.0).reshape(1, 1, 3);
		PackedCollection b = pack(0.5);

		PackedCollection out = convolution1d(cp(x), w, b, 1, 0, 2).evaluate();
		Assert.assertEquals(3, out.getShape().length(2));
		// t=0: 1 + 30 + 500 = 531; t=1: 2 + 40 + 600; t=2: 3 + 50 + 700, each plus the bias
		assertEquals(531.5, out.toDouble(0));
		assertEquals(642.5, out.toDouble(1));
		assertEquals(753.5, out.toDouble(2));
	}

	/** With padding, the dilated convolution keeps the length and zero-fills outside the input. */
	@Test(timeout = 60000)
	public void paddedDilatedHandChecked() {
		PackedCollection x = pack(1, 2, 3, 4).reshape(1, 1, 4);
		PackedCollection w = pack(1.0, 1.0, 1.0).reshape(1, 1, 3);

		PackedCollection out = convolution1d(cp(x), w, null, 1, 2, 2).evaluate();
		Assert.assertEquals(4, out.getShape().length(2));
		// t reads t-2, t, t+2: [0+1+3, 0+2+4, 1+3+0, 2+4+0]
		assertEquals(4.0, out.toDouble(0));
		assertEquals(6.0, out.toDouble(1));
		assertEquals(4.0, out.toDouble(2));
		assertEquals(6.0, out.toDouble(3));
	}

	/** Multi-channel, batched, strided, padded and dilated output matches the direct formula. */
	@Test(timeout = 120000)
	public void matchesReference() {
		assertMatchesReference(2, 3, 4, 19, 5, 1, 4, 2);
		assertMatchesReference(1, 4, 2, 23, 3, 2, 1, 3);
		assertMatchesReference(1, 3, 5, 16, 7, 1, 3, 1);
	}

	/** Evaluating the same convolution twice gives identical results. */
	@Test(timeout = 60000)
	public void deterministic() {
		PackedCollection x = new PackedCollection(shape(1, 3, 12)).randnFill(new Random(3));
		PackedCollection w = new PackedCollection(shape(2, 3, 3)).randnFill(new Random(4));
		double[] first = convolution1d(cp(x), w, null, 1, 3, 3).evaluate().doubleStream().toArray();
		double[] second = convolution1d(cp(x), w, null, 1, 3, 3).evaluate().doubleStream().toArray();
		Assert.assertArrayEquals(first, second, 0.0);
	}

	/** The dilated layer form produces the computation's shape and values inside a compiled model. */
	@Test(timeout = 120000)
	public void layerMatchesComputation() {
		PackedCollection x = new PackedCollection(shape(1, 2, 10)).randnFill(new Random(5));
		PackedCollection w = new PackedCollection(shape(3, 2, 3)).randnFill(new Random(6));
		PackedCollection b = new PackedCollection(shape(3)).randnFill(new Random(7));

		Model model = new Model(shape(1, 2, 10));
		model.add(convolution1d(1, 2, 3, 10, 3, 1, 3, 3, w, b));
		CompiledModel compiled = model.compile(false);
		PackedCollection out = compiled.forward(x);
		Assert.assertEquals(shape(1, 3, 10).getTotalSize(), out.getShape().getTotalSize());

		double[] expected = ConvolutionReference.conv1d(x.doubleStream().toArray(), 1, 2, 10,
				w.doubleStream().toArray(), b.doubleStream().toArray(), 3, 3, 1, 3, 3);
		ConvolutionReference.assertClose(expected, out.doubleStream().toArray(), 1e-4);
		compiled.destroy();
	}

	/**
	 * A dilation of one delegates to the ordinary convolution block, which still matches the
	 * direct formula with stride and padding inside a compiled model.
	 */
	@Test(timeout = 120000)
	public void layerWithUnitDilationMatchesReference() {
		PackedCollection x = new PackedCollection(shape(1, 2, 9)).randnFill(new Random(8));
		PackedCollection w = new PackedCollection(shape(3, 2, 3)).randnFill(new Random(9));
		PackedCollection b = new PackedCollection(shape(3)).randnFill(new Random(10));

		Model model = new Model(shape(1, 2, 9));
		model.add(convolution1d(1, 2, 3, 9, 3, 1, 1, 1, w, b));
		CompiledModel compiled = model.compile(false);
		PackedCollection out = compiled.forward(x);
		Assert.assertEquals(shape(1, 3, 9).getTotalSize(), out.getShape().getTotalSize());

		double[] expected = ConvolutionReference.conv1d(x.doubleStream().toArray(), 1, 2, 9,
				w.doubleStream().toArray(), b.doubleStream().toArray(), 3, 3, 1, 1, 1);
		ConvolutionReference.assertClose(expected, out.doubleStream().toArray(), 1e-4);
		compiled.destroy();
	}

	/** The leaky rectifier layer keeps the shape and applies the slope inside a compiled model. */
	@Test(timeout = 120000)
	public void leakyReluLayerHandChecked() {
		Model model = new Model(shape(1, 4));
		model.add(leakyRelu(0.2));
		CompiledModel compiled = model.compile(false);
		PackedCollection out = compiled.forward(pack(-5.0, -1.0, 0.0, 2.5).reshape(1, 4));
		Assert.assertEquals(4, out.getShape().getTotalSize());
		Assert.assertArrayEquals(new double[] {-1.0, -0.2, 0.0, 2.5},
				out.doubleStream().toArray(), 1e-6);
		compiled.destroy();
	}

	/** The leaky rectifier keeps non-negative values and scales negative ones. */
	@Test(timeout = 60000)
	public void leakyReluHandChecked() {
		PackedCollection out = leakyRelu(cp(pack(-2.0, -0.5, 0.0, 3.0)), 0.1).evaluate();
		assertEquals(-0.2, out.toDouble(0));
		assertEquals(-0.05, out.toDouble(1));
		assertEquals(0.0, out.toDouble(2));
		assertEquals(3.0, out.toDouble(3));
	}

	/** The gated activation multiplies tanh of the first channel half by sigmoid of the second. */
	@Test(timeout = 60000)
	public void gatedTanhHandChecked() {
		PackedCollection x = pack(0.5, -1.0, 2.0, 0.0).reshape(1, 2, 2);
		PackedCollection out = gatedTanh(cp(x), 1).evaluate();
		Assert.assertEquals(2, out.getShape().getTotalSize());
		assertEquals(Math.tanh(0.5) / (1 + Math.exp(-2.0)), out.toDouble(0));
		assertEquals(Math.tanh(-1.0) * 0.5, out.toDouble(1));
	}

	/** Reversing an axis reverses only that axis. */
	@Test(timeout = 60000)
	public void reverseHandChecked() {
		PackedCollection x = pack(1, 2, 3, 4, 5, 6).reshape(1, 3, 2);
		PackedCollection out = reverse(1, cp(x)).evaluate();
		Assert.assertArrayEquals(new double[] {5, 6, 3, 4, 1, 2}, out.doubleStream().toArray(), 0.0);
	}

	/** Reversing the first and the last axis of a rank-three collection, and a length-one axis. */
	@Test(timeout = 60000)
	public void reverseOuterAndInnerAxes() {
		PackedCollection x = pack(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12).reshape(2, 3, 2);
		Assert.assertArrayEquals(new double[] {7, 8, 9, 10, 11, 12, 1, 2, 3, 4, 5, 6},
				reverse(0, cp(x)).evaluate().doubleStream().toArray(), 0.0);
		Assert.assertArrayEquals(new double[] {2, 1, 4, 3, 6, 5, 8, 7, 10, 9, 12, 11},
				reverse(2, cp(x)).evaluate().doubleStream().toArray(), 0.0);

		PackedCollection single = pack(1, 2, 3).reshape(3, 1);
		Assert.assertArrayEquals(new double[] {1, 2, 3},
				reverse(1, cp(single)).evaluate().doubleStream().toArray(), 0.0);
	}

	/** An axis outside the collection's rank is rejected on either side. */
	@Test(timeout = 60000)
	public void reverseRejectsInvalidAxis() {
		PackedCollection x = pack(1, 2, 3, 4).reshape(2, 2);
		Assert.assertThrows(IllegalArgumentException.class, () -> reverse(2, cp(x)));
		Assert.assertThrows(IllegalArgumentException.class, () -> reverse(-1, cp(x)));
	}

	/** Slopes of zero and one give the plain rectifier and the identity; others are rejected. */
	@Test(timeout = 60000)
	public void leakyReluSlopeBounds() {
		PackedCollection x = pack(-2.0, 3.0);
		Assert.assertArrayEquals(new double[] {0.0, 3.0},
				leakyRelu(cp(x), 0.0).evaluate().doubleStream().toArray(), 0.0);
		Assert.assertArrayEquals(new double[] {-2.0, 3.0},
				leakyRelu(cp(x), 1.0).evaluate().doubleStream().toArray(), 0.0);
		Assert.assertThrows(IllegalArgumentException.class, () -> leakyRelu(cp(x), -0.1));
		Assert.assertThrows(IllegalArgumentException.class, () -> leakyRelu(cp(x), 1.5));
	}

	/** The gated activation needs an even length on the gated axis. */
	@Test(timeout = 60000)
	public void gatedTanhRejectsOddLength() {
		PackedCollection x = pack(1, 2, 3).reshape(1, 3, 1);
		Assert.assertThrows(IllegalArgumentException.class, () -> gatedTanh(cp(x), 1));
	}

	/**
	 * The output length follows {@code (L + 2p - d(k - 1) - 1) / s + 1}, and the convolution
	 * rejects an input that is not rank three, filters whose input channels differ from the
	 * input's, and a configuration whose dilated kernel is longer than the padded input.
	 */
	@Test(timeout = 60000)
	public void convolutionRejectsInvalidShapes() {
		Assert.assertEquals(10, convolution1dOutputLength(10, 3, 1, 1, 1));
		Assert.assertEquals(6, convolution1dOutputLength(10, 3, 1, 0, 2));
		Assert.assertEquals(5, convolution1dOutputLength(10, 3, 2, 1, 1));
		Assert.assertEquals(1, convolution1dOutputLength(5, 3, 1, 0, 2));

		PackedCollection w = pack(1, 1, 1, 1, 1, 1).reshape(1, 2, 3);
		PackedCollection flat = pack(1, 2, 3, 4, 5, 6).reshape(2, 3);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> convolution1d(cp(flat), w, null, 1, 0, 1));

		PackedCollection oneChannel = pack(1, 2, 3, 4, 5, 6).reshape(1, 1, 6);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> convolution1d(cp(oneChannel), w, null, 1, 0, 1));

		PackedCollection shortSignal = pack(1, 2, 3, 4).reshape(1, 2, 2);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> convolution1d(cp(shortSignal), w, null, 1, 0, 2));
	}

	/**
	 * A length-preserving convolution pads by {@code d(k - 1) / 2}, and needs an odd kernel.
	 */
	@Test(timeout = 60000)
	public void lengthPreservingPaddingBounds() {
		Assert.assertEquals(0, lengthPreservingPadding(1, 4));
		Assert.assertEquals(1, lengthPreservingPadding(3, 1));
		Assert.assertEquals(5, lengthPreservingPadding(3, 5));
		Assert.assertEquals(6, lengthPreservingPadding(5, 3));
		Assert.assertThrows(IllegalArgumentException.class, () -> lengthPreservingPadding(4, 1));
	}

	/**
	 * Checks one convolution configuration against {@link ConvolutionReference}.
	 *
	 * @param batch    batch size
	 * @param in       input channels
	 * @param out      output channels
	 * @param length   input length
	 * @param kernel   kernel size
	 * @param stride   stride
	 * @param padding  padding
	 * @param dilation dilation
	 */
	private void assertMatchesReference(int batch, int in, int out, int length,
										int kernel, int stride, int padding, int dilation) {
		Random random = new Random(31L * length + kernel);
		PackedCollection x = new PackedCollection(shape(batch, in, length)).randnFill(random);
		PackedCollection w = new PackedCollection(shape(out, in, kernel)).randnFill(random);
		PackedCollection b = new PackedCollection(shape(out)).randnFill(random);

		PackedCollection result = convolution1d(cp(x), w, b, stride, padding, dilation).evaluate();
		int outLength = ConvolutionReference.outputLength(length, kernel, stride, padding, dilation);
		Assert.assertEquals(batch * out * outLength, result.getShape().getTotalSize());

		double[] expected = ConvolutionReference.conv1d(x.doubleStream().toArray(), batch, in, length,
				w.doubleStream().toArray(), b.doubleStream().toArray(), out, kernel, stride, padding, dilation);
		ConvolutionReference.assertClose(expected, result.doubleStream().toArray(), 1e-4);
	}
}
