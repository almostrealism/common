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

package org.almostrealism.layers.test;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Random;

/**
 * Tests of the dilated and grouped 1D convolution of
 * {@link org.almostrealism.layers.ConvolutionLayerFeatures#convolution1d(int, int, int, int, int,
 * int, int, int, int, PackedCollection, PackedCollection, io.almostrealism.compute.ComputeRequirement...)}
 * against the plain convolution with an equivalent weight: a dilated kernel equals an undilated
 * kernel with zeros between its taps, and a grouped convolution equals a full convolution whose
 * weight is zero between groups. The equivalent weights are built on the device.
 */
public class DilatedGroupedConvolutionTest extends TestSuiteBase implements LayerFeatures, ModelTestFeatures {

	/** A dilated convolution equals the plain convolution with the zero-expanded kernel. */
	@Test(timeout = 300000)
	public void dilatedConvolutionMatchesTheExpandedKernel() {
		assertDilationMatches(3, 4, 5, 32, 3, 1, 3, 3);
		assertDilationMatches(2, 3, 2, 24, 3, 2, 5, 4);
	}

	/** A grouped convolution equals the full convolution with a block-diagonal weight. */
	@Test(timeout = 300000)
	public void groupedConvolutionMatchesTheBlockDiagonalWeight() {
		assertGroupsMatch(8, 6, 2, 20, 5, 1, 2);
		assertGroupsMatch(6, 9, 3, 16, 3, 2, 1);
	}

	/** Dilation and groups compose, and a bias is added per output channel. */
	@Test(timeout = 300000)
	public void dilatedGroupedConvolutionWithBias() {
		int in = 4;
		int out = 4;
		int groups = 2;
		int kernel = 3;
		int dilation = 2;
		int length = 16;
		PackedCollection weights = random(out, in / groups, kernel);
		PackedCollection bias = random(out);
		PackedCollection input = random(1, in, length);

		PackedCollection actual = forward(convolution1d(1, in, out, length, kernel, 1, dilation, dilation,
				groups, weights, bias), input);

		PackedCollection full = blockDiagonal(weights, out, in, groups, kernel);
		PackedCollection expanded = expand(full, out * in, kernel, dilation);
		int span = (kernel - 1) * dilation + 1;
		PackedCollection expected = forward(convolution1d(1, in, out, length, span, 1, dilation,
				expanded.reshape(shape(out, in, span)), bias), input);

		assertEquals(shape(1, out, length).toString(), actual.getShape().toString());
		assertEquals(0.0, largestDeviation(expected, actual), 1e-5);
	}

	/**
	 * Asserts that a dilated convolution matches the undilated one with the expanded kernel.
	 *
	 * @param in       input channels
	 * @param out      output channels
	 * @param kernel   kernel taps
	 * @param length   input length
	 * @param dilation dilation
	 * @param stride   stride
	 * @param padding  padding
	 * @param batch    batch size
	 */
	private void assertDilationMatches(int in, int out, int kernel, int length, int dilation,
									   int stride, int padding, int batch) {
		PackedCollection weights = random(out, in, kernel);
		PackedCollection input = random(batch, in, length);

		PackedCollection actual = forward(convolution1d(batch, in, out, length, kernel, stride, padding,
				dilation, 1, weights, null), input);

		int span = (kernel - 1) * dilation + 1;
		PackedCollection expanded = expand(weights, out * in, kernel, dilation).reshape(shape(out, in, span));
		PackedCollection expected = forward(convolution1d(batch, in, out, length, span, stride, padding,
				expanded, null), input);

		int outLength = (length + 2 * padding - span) / stride + 1;
		assertEquals(shape(batch, out, outLength).toString(), actual.getShape().toString());
		assertEquals(0.0, largestDeviation(expected, actual), 1e-5);
	}

	/**
	 * Asserts that a grouped convolution matches the full convolution with a block-diagonal weight.
	 *
	 * @param in      input channels
	 * @param out     output channels
	 * @param groups  groups
	 * @param length  input length
	 * @param kernel  kernel taps
	 * @param stride  stride
	 * @param padding padding
	 */
	private void assertGroupsMatch(int in, int out, int groups, int length, int kernel, int stride, int padding) {
		PackedCollection weights = random(out, in / groups, kernel);
		PackedCollection input = random(2, in, length);

		PackedCollection actual = forward(convolution1d(2, in, out, length, kernel, stride, padding,
				1, groups, weights, null), input);
		PackedCollection expected = forward(convolution1d(2, in, out, length, kernel, stride, padding,
				blockDiagonal(weights, out, in, groups, kernel), null), input);

		assertEquals(0.0, largestDeviation(expected, actual), 1e-5);
	}

	/**
	 * Builds, on the device, a {@code [rows, (kernel - 1) * dilation + 1]} kernel with the taps of
	 * a {@code [rows, kernel]} kernel spaced {@code dilation} apart and zeros between them.
	 *
	 * @param weights  the kernel
	 * @param rows     the number of rows
	 * @param kernel   the number of taps
	 * @param dilation the spacing
	 * @return the expanded kernel
	 */
	private PackedCollection expand(PackedCollection weights, int rows, int kernel, int dilation) {
		int span = (kernel - 1) * dilation + 1;
		CollectionProducer index = integers(0, rows * span);
		CollectionProducer tap = mod(index, c((double) span));
		CollectionProducer source = floor(index.divide(c((double) span))).multiply(c((double) kernel))
				.add(floor(tap.divide(c((double) dilation))));
		CollectionProducer onTap = c(1.0).add(max(mod(tap, c((double) dilation)).minus(), c(-1.0)));
		return c(shape(rows * span), cp(weights.reshape(shape(rows * kernel))), source)
				.multiply(onTap).reshape(shape(rows, span)).evaluate();
	}

	/**
	 * Builds, on the device, the {@code [out, in, kernel]} weight of the full convolution
	 * equivalent to a grouped one: zero wherever an input channel is outside the output channel's
	 * group.
	 *
	 * @param weights the {@code [out, in / groups, kernel]} grouped weight
	 * @param out     output channels
	 * @param in      input channels
	 * @param groups  groups
	 * @param kernel  kernel taps
	 * @return the full weight
	 */
	private PackedCollection blockDiagonal(PackedCollection weights, int out, int in, int groups, int kernel) {
		int groupIn = in / groups;
		int groupOut = out / groups;
		int total = out * in * kernel;
		CollectionProducer index = integers(0, total);
		CollectionProducer o = floor(index.divide(c((double) in * kernel)));
		CollectionProducer i = mod(floor(index.divide(c((double) kernel))), c((double) in));
		CollectionProducer k = mod(index, c((double) kernel));
		CollectionProducer source = o.multiply(c((double) groupIn * kernel))
				.add(mod(i, c((double) groupIn)).multiply(c((double) kernel))).add(k);
		CollectionProducer gap = floor(i.divide(c((double) groupIn))).subtract(floor(o.divide(c((double) groupOut))));
		CollectionProducer same = c(1.0).add(max(gap.abs().minus(), c(-1.0)));
		return c(shape(total), cp(weights.reshape(shape(out * groupIn * kernel))), source)
				.multiply(same).reshape(shape(out, in, kernel)).evaluate();
	}

	/**
	 * Returns a collection of the given shape filled with values uniform in {@code [-1, 1)}.
	 *
	 * @param dims the shape
	 * @return the collection
	 */
	private PackedCollection random(int... dims) {
		PackedCollection values = new PackedCollection(shape(dims)).randFill(new Random(dims.length * 31L + dims[0]));
		return cp(values).multiply(c(2.0)).add(c(-1.0)).reshape(shape(dims)).evaluate();
	}
}
