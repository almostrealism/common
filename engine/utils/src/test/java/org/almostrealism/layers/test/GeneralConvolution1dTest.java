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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.Learning;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Tests the 1-D convolution with independent padding, dilation and groups, the framewise
 * convolution and the sub-band inversion of
 * {@link org.almostrealism.layers.ConvolutionLayerFeatures}.
 *
 * <p>Every expected value is computed on the device from an operation that lacks the feature under
 * test: a dilated convolution against a plain one whose kernel has zeros between its elements, a
 * grouped one against a plain one whose weights are zero between groups, and a framewise one
 * against a grouped one with the impulse responses as reversed kernels. Gradients are compared with
 * central differences of the forward pass.</p>
 */
public class GeneralConvolution1dTest extends TestSuiteBase {

	/** Permitted difference between two single-precision computations of the same values. */
	private static final double TOLERANCE = 1e-4;

	/** Perturbation for finite differences; the losses are linear, so it causes no truncation error. */
	private static final double EPS = 1e-2;

	/** Permitted relative difference between an analytic gradient and the finite differences. */
	private static final double GRADIENT_TOLERANCE = 1e-3;

	/** Magnitude an analytic gradient must reach, so that a zero gradient cannot pass. */
	private static final double GRADIENT_MINIMUM = 1e-3;

	/** With equal padding, no dilation and one group, the layer is the plain convolution. */
	@Test(timeout = 120000)
	public void symmetricPaddingIsThePlainConvolution() {
		TraversalPolicy inputShape = shape(2, 4, 12);
		PackedCollection input = values(inputShape, 0.7);
		PackedCollection weights = values(shape(3, 4, 3), 0.31);
		PackedCollection bias = values(shape(3), 0.9);

		assertClose(forward(convolution1d(2, 4, 3, 12, 3, 2, 1, weights, bias), input),
				forward(convolution1d(inputShape, weights, bias, 2, 1, 1, 1, 1), input));
	}

	/** Dilation and unequal padding, with the channel sum as the longer one and with the kernel. */
	@Test(timeout = 240000)
	public void dilationReadsSpacedSamples() {
		assertDilated(4, 3, 3, 1, 4, 2, 2);
		assertDilated(1, 2, 8, 2, 21, 0, 3);
	}

	/** Each group of output channels reads only the matching group of input channels. */
	@Test(timeout = 120000)
	public void groupsAreIndependent() {
		TraversalPolicy inputShape = shape(2, 4, 9);
		PackedCollection input = values(inputShape, 0.7);
		PackedCollection weights = values(shape(6, 2, 5), 0.31);
		PackedCollection bias = values(shape(6), 0.9);

		TraversalPolicy half = shape(3, 2, 5);
		TraversalPolicy full = shape(6, 4, 5);
		PackedCollection separated = pad(full, subset(half, cp(weights), 0, 0, 0), 0, 0, 0)
				.add(pad(full, subset(half, cp(weights), 3, 0, 0), 3, 2, 0)).evaluate();

		assertClose(forward(convolution1d(2, 4, 6, 9, 5, 1, 2, separated, bias), input),
				forward(convolution1d(inputShape, weights, bias, 1, 2, 2, 1, 2), input));
	}

	/** Weights that do not fit the input's channels, and a kernel longer than the input, are rejected. */
	@Test(timeout = 60000)
	public void rejectsMismatchedShapes() {
		PackedCollection weights = new PackedCollection(shape(6, 2, 5));
		assertRejected(() -> convolution1d(shape(1, 2, 9), weights, null, 1, 0, 0, 1, 2));
		assertRejected(() -> convolution1d(shape(1, 8, 9), weights, null, 1, 0, 0, 1, 4));
		assertRejected(() -> convolution1d(shape(1, 2, 9), weights, null, 1, 0, 0, 3, 1));
		assertRejected(() -> convolution1d(shape(1, 2, 9), weights, null, 1, -1, 0, 1, 1));
		assertRejected(() -> convolution1d(shape(1, 2, 9), weights,
				new PackedCollection(shape(5)), 1, 0, 0, 1, 1));
	}

	/** The input and weight gradients of a dilated, grouped, strided convolution. */
	@Test(timeout = 240000)
	public void convolutionGradients() {
		TraversalPolicy inputShape = shape(1, 4, 10);
		PackedCollection weights = values(shape(4, 2, 3), 0.31);
		Supplier<CellularLayer> layer = () ->
				(CellularLayer) convolution1d(inputShape, weights, null, 2, 4, 1, 2, 2);

		assertInputGradient(layer.get(), values(inputShape, 0.7));
		assertParameterGradient(layer.get(), weights, values(inputShape, 0.7));
	}

	/** The input and weight gradients of a causal convolution with groups and a stride. */
	@Test(timeout = 240000)
	public void groupedCausalGradients() {
		TraversalPolicy inputShape = shape(2, 4, 10);
		PackedCollection weights = values(shape(6, 2, 3), 0.31);
		Supplier<CellularLayer> layer = () ->
				(CellularLayer) convolution1d(inputShape, weights, null, 2, 2, 0, 1, 2);

		assertInputGradient(layer.get(), values(inputShape, 0.7));
		assertParameterGradient(layer.get(), weights, values(inputShape, 0.7));
	}

	/** An excitation of one unit impulse per frame reproduces the impulse responses. */
	@Test(timeout = 120000)
	public void framewiseImpulseGivesTheResponse() {
		int taps = 4;
		int frames = 3;
		TraversalPolicy inputShape = shape(2, 2 * taps, frames);
		TraversalPolicy outputShape = shape(2, 2, frames * taps);
		PackedCollection responses = values(inputShape, 0.7);
		PackedCollection impulses = integers(0, outputShape.getTotalSize()).mod(c((double) taps))
				.lessThan(c(1.0)).reshape(outputShape).evaluate();

		PackedCollection expected = permute(cp(responses).reshape(shape(2, 2, taps, frames)), 0, 1, 3, 2)
				.reshape(outputShape).evaluate();
		assertClose(expected, forward(framewiseConvolution(inputShape, cp(impulses)), responses));
	}

	/** Any excitation is filtered as by a causal convolution that starts afresh in every frame. */
	@Test(timeout = 120000)
	public void framewiseMatchesGroupedConvolution() {
		int taps = 4;
		int frames = 3;
		int rows = 2 * 2 * frames;
		TraversalPolicy inputShape = shape(2, 2 * taps, frames);
		TraversalPolicy outputShape = shape(2, 2, frames * taps);
		PackedCollection responses = values(inputShape, 0.7);
		PackedCollection excitation = values(outputShape, 1.3);

		CollectionProducer index = integers(0, rows * taps);
		CollectionProducer reversed = index.subtract(index.mod(c((double) taps)).multiply(2.0)).add(taps - 1.0);
		PackedCollection framed = permute(cp(responses).reshape(shape(2, 2, taps, frames)), 0, 1, 3, 2)
				.reshape(shape(rows * taps)).evaluate();
		PackedCollection kernels = c(shape(rows, 1, taps), cp(framed), reversed).evaluate();

		PackedCollection expected = forward(
				convolution1d(shape(1, rows, taps), kernels, null, 1, taps - 1, 0, 1, rows),
				excitation.reshape(shape(1, rows, taps)));
		assertClose(expected, forward(framewiseConvolution(inputShape, cp(excitation)), responses));
		assertRejected(() -> framewiseConvolution(shape(2, 2 * taps, frames + 1), cp(excitation)));
	}

	/** The gradient that reaches the impulse responses of a framewise convolution. */
	@Test(timeout = 240000)
	public void framewiseGradient() {
		TraversalPolicy inputShape = shape(1, 8, 3);
		PackedCollection excitation = values(shape(1, 2, 12), 1.3);
		assertInputGradient(framewiseConvolution(inputShape, cp(excitation)), values(inputShape, 0.7));
	}

	/** The even samples of odd bands change sign, and a second inversion restores the input. */
	@Test(timeout = 120000)
	public void subbandInversionNegatesEvenSamplesOfOddBands() {
		TraversalPolicy bands = shape(2, 3, 5);
		PackedCollection ones = c(1.0).repeat(bands.getTotalSize()).reshape(bands).evaluate();
		PackedCollection expected = pack(1, 1, 1, 1, 1, -1, 1, -1, 1, -1, 1, 1, 1, 1, 1,
				1, 1, 1, 1, 1, -1, 1, -1, 1, -1, 1, 1, 1, 1, 1);
		assertClose(expected, forward(subbandInversion(bands), ones));

		PackedCollection input = values(bands, 0.7);
		assertClose(input, forward(subbandInversion(bands), forward(subbandInversion(bands), input)));
	}

	/**
	 * Compares a dilated convolution with a plain one over an input padded beforehand, whose kernel
	 * has zeros in place of the samples the dilated one skips.
	 *
	 * @param inputChannels  the number of input channels
	 * @param outputChannels the number of output channels
	 * @param kernel         the kernel size
	 * @param stride         the stride
	 * @param before         the padding before the input
	 * @param after          the padding after the input
	 * @param dilation       the dilation
	 */
	private void assertDilated(int inputChannels, int outputChannels, int kernel,
							   int stride, int before, int after, int dilation) {
		int length = 11;
		TraversalPolicy inputShape = shape(2, inputChannels, length);
		PackedCollection input = values(inputShape, 0.7);
		PackedCollection weights = values(shape(outputChannels, inputChannels, kernel), 0.31);
		int count = weights.getShape().getTotalSize();

		int paddedLength = length + before + after + dilation - 1;
		PackedCollection padded = pad(shape(2, inputChannels, paddedLength), cp(input), 0, 0, before).evaluate();
		PackedCollection spaced = pad(shape(count, dilation), cp(weights).reshape(shape(count, 1)), 0, 0)
				.reshape(shape(outputChannels, inputChannels, kernel * dilation)).evaluate();

		assertClose(forward(convolution1d(2, inputChannels, outputChannels, paddedLength,
						kernel * dilation, stride, 0, spaced, null), padded),
				forward(convolution1d(inputShape, weights, null, stride, before, after, dilation, 1), input));
	}

	/**
	 * Compares the gradient a layer returns for its input with central differences.
	 *
	 * @param layer the layer, whose parameters are left unchanged
	 * @param input the input
	 */
	private void assertInputGradient(CellularLayer layer, PackedCollection input) {
		PackedCollection upstream = values(layer.getOutputShape().extentShape(), 0.43);
		((Learning) layer).setParameterUpdate(ParameterUpdate.disabled());
		Model model = new Model(input.getShape());
		model.add(layer);

		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input);
			double[] gradient = compiled.backward(upstream).toArray();
			double[] numeric = extrapolatedDifferences(input, EPS, () -> loss(compiled.forward(input), upstream));
			assertGradientMatches("input", numeric, gradient, GRADIENT_TOLERANCE, GRADIENT_MINIMUM);
		}
	}

	/**
	 * Compares the update of a layer's weights, made with a unit learning rate, with central
	 * differences.
	 *
	 * @param layer   the layer
	 * @param weights the layer's weights, which are changed
	 * @param input   the input
	 */
	private void assertParameterGradient(CellularLayer layer, PackedCollection weights, PackedCollection input) {
		PackedCollection upstream = values(layer.getOutputShape().extentShape(), 0.43);
		Model model = new Model(input.getShape(), 1.0);
		model.add(layer);

		try (CompiledModel compiled = model.compile(true, true)) {
			double[] numeric = extrapolatedDifferences(weights, EPS, () -> loss(compiled.forward(input), upstream));
			PackedCollection before = copy(weights);
			compiled.forward(input);
			compiled.backward(upstream);
			double[] gradient = cp(before).subtract(cp(weights)).evaluate().toArray();
			assertGradientMatches("weights", numeric, gradient, GRADIENT_TOLERANCE, GRADIENT_MINIMUM);
		}
	}

	/**
	 * Returns the inner product of an output and the gradient sent back for it.
	 *
	 * @param output   the output
	 * @param upstream the gradient of the loss with respect to the output
	 * @return the loss
	 */
	private double loss(PackedCollection output, PackedCollection upstream) {
		int size = upstream.getShape().getTotalSize();
		return cp(output).reshape(shape(size)).multiply(cp(upstream).reshape(shape(size)))
				.sum().evaluate().toDouble(0);
	}

	/**
	 * Runs a block as a compiled model.
	 *
	 * @param block the block
	 * @param input the input
	 * @return the output, owned by the caller
	 */
	private PackedCollection forward(Block block, PackedCollection input) {
		Model model = new Model(block.getInputShape().extentShape());
		model.add(block);
		try (CompiledModel compiled = model.compile(false)) {
			return copy(compiled.forward(input));
		}
	}

	/**
	 * Copies a collection into memory of its own.
	 *
	 * @param source the collection to copy
	 * @return the copy
	 */
	private PackedCollection copy(PackedCollection source) {
		PackedCollection result = new PackedCollection(source.getShape());
		result.setFrom(0, source);
		return result;
	}

	/**
	 * Returns distinct values without a linear pattern.
	 *
	 * @param shape     the shape
	 * @param frequency the angle between consecutive values, in radians
	 * @return the values
	 */
	private PackedCollection values(TraversalPolicy shape, double frequency) {
		return sin(integers(0, shape.getTotalSize()).multiply(frequency).add(0.2)).reshape(shape).evaluate();
	}

	/**
	 * Asserts that two collections of the same size differ by no more than {@link #TOLERANCE}, and
	 * that the expected one is not all zero.
	 *
	 * @param expected the expected values
	 * @param actual   the actual values
	 */
	private void assertClose(PackedCollection expected, PackedCollection actual) {
		int size = expected.getShape().getTotalSize();
		Assert.assertEquals(size, actual.getShape().getTotalSize());
		CollectionProducer reference = cp(expected).reshape(shape(size));
		double magnitude = reference.abs().max().evaluate().toDouble(0);
		double difference = reference.subtract(cp(actual).reshape(shape(size))).abs().max().evaluate().toDouble(0);
		Assert.assertTrue("The expected values are all zero", magnitude > TOLERANCE);
		Assert.assertEquals(0.0, difference, TOLERANCE);
	}

	/**
	 * Asserts that constructing a block is rejected.
	 *
	 * @param block constructs the block
	 */
	private void assertRejected(Supplier<Block> block) {
		Assert.assertThrows(IllegalArgumentException.class, block::get);
	}
}
