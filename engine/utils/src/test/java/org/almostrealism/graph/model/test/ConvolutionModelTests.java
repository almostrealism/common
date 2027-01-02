/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.graph.model.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.algebra.Tensor;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.test.KernelAssertions;
import org.almostrealism.graph.Cell;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.DefaultCellularLayer;
import org.almostrealism.layers.Learning;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.ModelFeatures;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.function.Supplier;

/**
 * Tests for convolution model operations.
 */
public class ConvolutionModelTests extends TestSuiteBase implements ModelFeatures, KernelAssertions {

	/**
	 * Tests single channel convolution with small dimensions.
	 */
	@Test(timeout = 30000)
	public void convSingleChannelSmall() {
		convSingleChannel(10, 10, 3, 8);
	}

	/**
	 * Tests single channel convolution with medium dimensions.
	 */
	@Test(timeout = 30000)
	public void convSingleChannelMedium() {
//		convSingleChannel(54, 54, 3, 6);
		convSingleChannel(52, 52, 3, 6);
	}

	/**
	 * Executes single channel convolution test.
	 */
	public void convSingleChannel(int h, int w, int convSize, int filterCount) {
		TraversalPolicy inputShape = shape(h, w);
		Model model = new Model(inputShape);
		CellularLayer conv = (CellularLayer) convolution2d(inputShape, filterCount, convSize, false);

		model.add(conv);

		Tensor<Double> t = tensor(inputShape);
		PackedCollection input = t.pack();

		// The convolution model's declared input is (batch, channels, h, w); supply the
		// input in that shape rather than the bare (h, w) image.
		model.compile().forward(input.reshape(1, 1, h, w));

		PackedCollection filter = conv.getWeights().get(0);
		TraversalPolicy filterShape = filter.getShape();
		Assert.assertEquals(filterCount, filterShape.length(0));
		Assert.assertEquals(1, filterShape.length(1));
		Assert.assertEquals(convSize, filterShape.length(2));
		Assert.assertEquals(convSize, filterShape.length(3));

		PackedCollection output = ((DefaultCellularLayer) conv).getOutput();
		validateConv(input.reshape(1, 1, h, w), filter, output, convSize);
	}

	/**
	 * Tests multi-channel convolution with small dimensions.
	 */
	@Test(timeout = 30000)
	public void convMultiChannelSmall() {
		convMultiChannel(2, 4, 10, 10, 3, 6);
	}

	/**
	 * Tests multi-channel convolution with medium dimensions.
	 */
	@Test(timeout = 15 * 60000)
	@TestDepth(1)
	public void convMultiChannelMedium() {
		convMultiChannel(2, 4, 54, 54, 3, 6);
	}

	/**
	 * Tests multi-channel convolution with large dimensions.
	 */
	@Test(timeout = 2 * 60000)
	public void convMultiChannelLarge() {
		convMultiChannel(1, 56, 28, 28, 3, 28);
	}

	/**
	 * Executes multi-channel convolution test.
	 */
	public void convMultiChannel(int n, int c, int h, int w, int convSize, int filterCount) {
		TraversalPolicy inputShape = shape(n, c, h, w);
		Model model = new Model(inputShape);

		CellularLayer conv = (CellularLayer) convolution2d(inputShape, filterCount, convSize, false);
		model.add(conv);

		PackedCollection input = new PackedCollection(inputShape).randFill();

		model.compile().forward(input);

		PackedCollection filter = conv.getWeights().get(0);
		TraversalPolicy filterShape = filter.getShape();
		Assert.assertEquals(filterCount, filterShape.length(0));
		Assert.assertEquals(c, filterShape.length(1));
		Assert.assertEquals(convSize, filterShape.length(2));
		Assert.assertEquals(convSize, filterShape.length(3));

		PackedCollection output = ((DefaultCellularLayer) conv).getOutput();
		validateConv(input, filter, output, convSize);
	}

	/**
	 * Tests small atom convolution backward pass.
	 */
	@Test(timeout = 30000)
	public void convBackwardsSmallAtom() throws IOException {
		convBackwards("convBackwardsSmallAtom", 1, 3, 4, 4, 1, 3, 0, true);
	}

	/**
	 * Tests medium atom convolution backward pass.
	 */
	@Test(timeout = 30000)
	public void convBackwardsMediumAtom() throws IOException {
		convBackwards("convBackwardsMediumAtom", 1, 28, 28, 28, 1, 28, 0, true);
	}

	/**
	 * Tests medium atom padded convolution backward pass.
	 */
	@Test(timeout = 30000)
	@TestProperties(knownIssue = true)
	public void convBackwardsMediumAtomPadded() throws IOException {

		convBackwards("convBackwardsMediumAtomPadded", 1, 28, 28, 28, 1, 28,1, true);
	}

	/**
	 * Tests small convolution backward pass.
	 */
	@Test(timeout = 30000)
	public void convBackwardsSmall() throws IOException {
		convBackwards("convBackwardsSmall", 1, 3, 4, 4, 2, 3,0, true);
	}

	/**
	 * Tests small padded convolution backward pass.
	 */
	@Test(timeout = 30000)
	public void convBackwardsSmallPadded() throws IOException {
		convBackwards("convBackwardsSmallPadded", 1, 3, 4, 4, 2, 3, 1, true);
	}

	/**
	 * Tests medium convolution backward pass.
	 */
	@Test(timeout = 30000)
	public void convBackwardsMedium() throws IOException {
		convBackwards("convBackwardsMedium", 1, 28, 28, 28, 3, 28, 0, true);
	}

	/**
	 * Tests medium batch convolution backward pass.
	 */
	@Test(timeout = 90 * 60000)
	@TestDepth(2)
	public void convBackwardsMediumBatch() throws IOException {
		convBackwards("convBackwardsMediumBatch", 4, 28, 28, 28, 3, 28, 0, true);
	}

	/**
	 * Tests large convolution backward pass.
	 */
	@Test(timeout = 2 * 60000)
	public void convBackwardsLarge() throws IOException {
		convBackwards("convBackwardsLarge", 1, 168, 7, 7, 3, 112, 1, true);
	}

	/**
	 * Tests medium padded convolution backward pass.
	 */
	@Test(timeout = 30000)
	public void convBackwardsMediumPadded() throws IOException {
		convBackwards("convBackwardsMediumPadded", 1, 28, 28, 28, 3, 28, 1, true);
	}

	/**
	 * Tests smallest convolution gradient.
	 */
	@Test(timeout = 30000)
	public void convGradientSmallest() throws IOException {
		convGradient("convGradientSmallest", 1, 1, 4, 4, 2, 1, 0, false);
	}

	/**
	 * Tests small convolution gradient.
	 */
	@Test(timeout = 30000)
	public void convGradientSmall() throws IOException {
		convGradient("convGradientSmallest", 3, 2, 4, 4, 2, 2, 0, false);
	}

	/**
	 * Tests the input gradient of a padded convolution, whose padding is part of the layer: the
	 * gradient is that of the unpadded input, so input positions near the border receive the
	 * contributions of the output positions whose windows overlap the padding.
	 */
	@Test(timeout = 60000)
	public void convGradientPadded() throws IOException {
		convGradient("convGradientPadded", 2, 2, 4, 4, 3, 2, 1, false);
	}

	/**
	 * Tests convolution gradient computation.
	 */
	public void convGradient(String name, int bs, int c, int h, int w, int convSize,
							 int filterCount, int padding, boolean bias) throws IOException {
		TraversalPolicy inputShape = shape(bs, c, h, w);

		Block conv = convolution2d(c, filterCount, convSize, padding, bias).apply(inputShape);
		CellularLayer layer = conv instanceof SequentialBlock ?
				(CellularLayer) ((SequentialBlock) conv).getBlocks().get(1) : (CellularLayer) conv;

		Cell.CaptureReceptor<PackedCollection> receptor = new Cell.CaptureReceptor<>();
		layer.getBackward().setReceptor(receptor);
		((Learning) layer).setParameterUpdate(ParameterUpdate.disabled());
		layer.setup().get().run();

		PackedCollection filter = layer.getWeights().get(0);
		log(filter.getShape()); // (filterCount, c, convSize, convSize)

		PackedCollection inputGradient =
				new PackedCollection(layer.getOutputShape()).randFill();

		Supplier<Runnable> op = layer.getBackward().push(cp(inputGradient));
		op.get().run();

		PackedCollection outputGradient = receptor.getReceipt().evaluate();
		log(outputGradient.getShape());

		int outH = layer.getOutputShape().length(2);
		int outW = layer.getOutputShape().length(3);

		for (int n = 0; n < bs; n++) {
			for (int inCh = 0; inCh < c; inCh++) {
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						double expected = 0.0;

						// Each (y, x) in the input influences some set of (outY, outX) in the output
						for (int outCh = 0; outCh < filterCount; outCh++) {
							for (int ky = 0; ky < convSize; ky++) {
								for (int kx = 0; kx < convSize; kx++) {
									// Derive which output pixel would have used input pixel (y, x)
									int outY = (y - ky) + padding;
									int outX = (x - kx) + padding;

									// Only accumulate if (outY, outX) is valid in the output gradient
									if (outY >= 0 && outY < outH && outX >= 0 && outX < outW) {
										double gradVal = inputGradient.valueAt(n, outCh, outY, outX);
										double filterVal = filter.valueAt(outCh, inCh, ky, kx);
										expected += gradVal * filterVal;
									}
								}
							}
						}

						double actual = outputGradient.valueAt(n, inCh, y, x);
						if (verboseLogs)
							log("[" + n + ", " + inCh + ", " + y + ", " + x + "] " + expected + " vs " + actual);
						assertEquals(expected, actual);
					}
				}
			}
		}
	}

	/**
	 * Tests convolution backward pass with profiling.
	 */
	public void convBackwards(String name, int n, int c, int h, int w, int convSize,
							  int filterCount, int padding, boolean bias) throws IOException {
		TraversalPolicy inputShape = shape(n, c, h, w);
		Model model = new Model(inputShape);

		Block conv = convolution2d(c, filterCount, convSize, padding, bias).apply(inputShape);
		CellularLayer layer = conv instanceof SequentialBlock ?
				(CellularLayer) ((SequentialBlock) conv).getBlocks().get(1) : (CellularLayer) conv;
		model.add(conv);

		OperationProfileNode profile = new OperationProfileNode(name);

		try {
			PackedCollection gradient =
					new PackedCollection(model.getOutputShape()).randFill();

			CompiledModel compiled = model.compile(profile);
			profile(profile, () -> compiled.backward(gradient));

			PackedCollection filter = layer.getWeights().get(0);
			TraversalPolicy filterShape = filter.getShape();
			Assert.assertEquals(filterCount, filterShape.length(0));
			Assert.assertEquals(c, filterShape.length(1));
			Assert.assertEquals(convSize, filterShape.length(2));
			Assert.assertEquals(convSize, filterShape.length(3));
		} finally {
			profile.save("results/" + name + ".xml");
		}
	}

	/**
	 * Validates convolution output against expected values.
	 */
	protected void validateConv(PackedCollection input, PackedCollection filter, PackedCollection output, int convSize) {
		int batches = input.getShape().length(0);
		int channels = input.getShape().length(1);
		TraversalPolicy outputShape = output.getShape();

		for (int np = 0; np < batches; np++) {
			for (int f = 0; f < outputShape.length(1); f++) {
				for (int row = 0; row < outputShape.length(2); row++) {
					for (int col = 0; col < outputShape.length(3); col++) {
						double expected = 0;

						for (int cp = 0; cp < channels; cp++) {
							for (int x = 0; x < convSize; x++) {
								for (int y = 0; y < convSize; y++) {
									expected += filter.valueAt(f, cp, x, y) * input.valueAt(np, cp, row + x, col + y);
								}
							}
						}

						double actual = output.valueAt(np, f, row, col);
						if (verboseLogs)
							log("[" + f + ", " + row + ", " + col + "] " + expected + " vs " + actual);
						assertEquals(expected, actual);
					}
				}
			}
		}
	}
}