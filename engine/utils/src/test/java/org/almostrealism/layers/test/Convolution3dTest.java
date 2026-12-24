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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests the 3-D convolution layers of {@code ConvolutionLayerFeatures}: the convolution with
 * per-side padding, its causal form, and the measurement of one at a realistic size.
 *
 * <p>Expected outputs come from {@link #reference}, a direct host-side statement of the
 * convolution with the semantics of {@code torch.nn.functional.conv3d} applied to an input
 * that has already been zero-padded per side. The smallest case is also worked by hand.</p>
 */
public class Convolution3dTest extends TestSuiteBase implements CompilationMeasurementFeatures {

	/** Tolerance for floating-point comparisons. */
	private static final double TOLERANCE = 1e-4;

	/**
	 * Computes a 3-D convolution on the host, as a reference.
	 *
	 * @param input         the input values, {@code (batch, channels, d, h, w)} row-major
	 * @param inputShape    the input shape
	 * @param filters       the filter values, {@code (filters, channels, kd, kh, kw)} row-major
	 * @param filterShape   the filter shape
	 * @param bias          the bias of each filter, or {@code null}
	 * @param strides       the strides along the three volume axes
	 * @param before        the zero padding before each volume axis
	 * @param after         the zero padding after each volume axis
	 * @return the output values, {@code (batch, filters, od, oh, ow)} row-major
	 */
	static double[] reference(double[] input, TraversalPolicy inputShape,
							  double[] filters, TraversalPolicy filterShape, double[] bias,
							  int[] strides, int[] before, int[] after) {
		int batch = inputShape.length(0);
		int channels = inputShape.length(1);
		int[] len = { inputShape.length(2), inputShape.length(3), inputShape.length(4) };
		int[] k = { filterShape.length(2), filterShape.length(3), filterShape.length(4) };
		int count = filterShape.length(0);
		int[] out = new int[3];
		for (int a = 0; a < 3; a++) {
			out[a] = (len[a] + before[a] + after[a] - k[a]) / strides[a] + 1;
		}

		double[] result = new double[batch * count * out[0] * out[1] * out[2]];
		int index = 0;
		for (int b = 0; b < batch; b++) {
			for (int f = 0; f < count; f++) {
				for (int z = 0; z < out[0]; z++) {
					for (int y = 0; y < out[1]; y++) {
						for (int x = 0; x < out[2]; x++) {
							double sum = bias == null ? 0.0 : bias[f];
							for (int c = 0; c < channels; c++) {
								for (int i = 0; i < k[0]; i++) {
									for (int j = 0; j < k[1]; j++) {
										for (int l = 0; l < k[2]; l++) {
											int zz = z * strides[0] + i - before[0];
											int yy = y * strides[1] + j - before[1];
											int xx = x * strides[2] + l - before[2];
											if (zz < 0 || yy < 0 || xx < 0
													|| zz >= len[0] || yy >= len[1] || xx >= len[2]) {
												continue;
											}

											sum += input[(((b * channels + c) * len[0] + zz) * len[1] + yy) * len[2] + xx]
													* filters[(((f * channels + c) * k[0] + i) * k[1] + j) * k[2] + l];
										}
									}
								}
							}
							result[index++] = sum;
						}
					}
				}
			}
		}

		return result;
	}

	/**
	 * Runs a block on the given input through a compiled model.
	 *
	 * @param block the block
	 * @param input the input
	 * @return the output
	 */
	PackedCollection run(Block block, PackedCollection input) {
		Model model = new Model(block.getInputShape());
		model.add(block);
		CompiledModel compiled = model.compile(false);
		return compiled.forward(input);
	}

	/**
	 * Asserts that an output matches expected values element by element.
	 *
	 * @param label    the case name
	 * @param expected the expected values
	 * @param actual   the output
	 */
	void assertMatches(String label, double[] expected, PackedCollection actual) {
		double[] values = actual.toArray();
		assertEquals(label + " size", expected.length, values.length);
		for (int i = 0; i < expected.length; i++) {
			assertEquals(label + " [" + i + "]", expected[i], values[i], TOLERANCE);
		}
	}

	/**
	 * A 2×2×2 volume of the values 1..8 convolved with a 2×2×2 filter of ones and a bias of 0.5
	 * gives the single value 1 + 2 + ... + 8 + 0.5 = 36.5; a second filter of the values
	 * 1..8 gives the sum of squares 1 + 4 + ... + 64 = 204.
	 */
	@Test(timeout = 120000)
	public void handWorkedCase() {
		PackedCollection input = integers(1, 9).evaluate().reshape(shape(1, 1, 2, 2, 2));
		PackedCollection filters = pack(1, 1, 1, 1, 1, 1, 1, 1, 1, 2, 3, 4, 5, 6, 7, 8)
				.reshape(shape(2, 1, 2, 2, 2));
		PackedCollection bias = pack(0.5, 0.0);

		Block conv = convolution3d(input.getShape(), filters, bias,
				new int[] { 1, 1, 1 }, new int[3], new int[3]);
		assertTrue("shape", shape(1, 2, 1, 1, 1).equalsIgnoreAxis(conv.getOutputShape()));

		PackedCollection out = run(conv, input);
		assertEquals(36.5, out.toDouble(0), TOLERANCE);
		assertEquals(204.0, out.toDouble(1), TOLERANCE);
	}

	/**
	 * A multi-channel convolution with a 3×3×3 kernel, symmetric padding, a stride of 2 along
	 * the spatial axes and a bias matches the host reference and has the expected shape.
	 */
	@Test(timeout = 300000)
	public void stridedPaddedMatchesReference() {
		TraversalPolicy inputShape = shape(1, 2, 4, 5, 5);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(3, 2, 3, 3, 3)).randnFill();
		PackedCollection bias = new PackedCollection(shape(3)).randnFill();
		int[] strides = { 1, 2, 2 };
		int[] padding = { 1, 1, 1 };

		Block conv = convolution3d(inputShape, filters, bias, strides, padding, padding);
		assertTrue("shape", shape(1, 3, 4, 3, 3).equalsIgnoreAxis(conv.getOutputShape()));

		double[] expected = reference(input.toArray(), inputShape, filters.toArray(), filters.getShape(),
				bias.toArray(), strides, padding, padding);
		assertMatches("strided", expected, run(conv, input));
	}

	/**
	 * The causal convolution keeps the number of frames, matches the reference with all of its
	 * temporal padding before the first frame, and an output frame does not change when a later
	 * input frame changes, while the frame itself and every later output frame do.
	 */
	@Test(timeout = 300000)
	public void causalInTime() {
		TraversalPolicy inputShape = shape(1, 2, 5, 4, 4);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(2, 2, 3, 3, 3)).randnFill();
		int[] strides = { 1, 1, 1 };

		Block conv = causalConvolution3d(inputShape, filters, null, strides, 1);
		assertTrue("shape", shape(1, 2, 5, 4, 4).equalsIgnoreAxis(conv.getOutputShape()));

		Model model = new Model(inputShape);
		model.add(conv);
		CompiledModel compiled = model.compile(false);

		PackedCollection output = compiled.forward(input);
		assertMatches("causal", reference(input.toArray(), inputShape, filters.toArray(), filters.getShape(),
				null, strides, new int[] { 2, 1, 1 }, new int[] { 0, 1, 1 }), output);
		double[] before = output.toArray();

		int frame = 2;
		int frameSize = 4 * 4;
		PackedCollection changed = cp(input).add(pad(inputShape,
				zeros(shape(1, 2, 1, 4, 4)).add(10.0), 0, 0, frame, 0, 0)).evaluate().reshape(inputShape);

		double[] after = compiled.forward(changed).toArray();
		for (int f = 0; f < 2; f++) {
			for (int t = 0; t < 5; t++) {
				double difference = 0.0;
				for (int i = 0; i < frameSize; i++) {
					int index = (f * 5 + t) * frameSize + i;
					difference = Math.max(difference, Math.abs(after[index] - before[index]));
				}

				if (t < frame) {
					assertEquals("frame " + t + " must not see frame " + frame, 0.0, difference, 0.0);
				} else if (t == frame) {
					assertTrue("frame " + frame + " must see its own input", difference > 1e-3);
				}
			}
		}
	}

	/**
	 * Running the same compiled convolution twice on the same input gives identical output.
	 */
	@Test(timeout = 120000)
	public void deterministic() {
		TraversalPolicy inputShape = shape(1, 2, 3, 4, 4);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(2, 2, 2, 3, 3)).randnFill();

		Model model = new Model(inputShape);
		model.add(causalConvolution3d(inputShape, filters, null, new int[] { 1, 1, 1 }, 1));
		CompiledModel compiled = model.compile(false);

		double[] first = compiled.forward(input).toArray();
		double[] second = compiled.forward(input).toArray();
		for (int i = 0; i < first.length; i++) {
			assertEquals(first[i], second[i], 0.0);
		}
	}

	/**
	 * Records compile time, kernel count and peak device memory of a causal 3×3×3 convolution
	 * from 64 to 64 channels over 8 frames of 32×32, the size of a video autoencoder stage.
	 */
	@Test(timeout = 1200000)
	@TestDepth(2)
	public void measureRealisticSize() {
		TraversalPolicy inputShape = shape(1, 64, 8, 32, 32);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(64, 64, 3, 3, 3)).randnFill();
		PackedCollection bias = new PackedCollection(shape(64)).randnFill();

		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			CompilationMeasurement measurement = measureCompilation("causalConvolution3d 64x8x32x32 k3", () ->
					run(causalConvolution3d(inputShape, filters, bias, new int[] { 1, 1, 1 }, 1), input));
			log(measurement.summary());
			log("peakTrackedMB=" + sampler.getPeakTracked() / MemoryPeakSampler.MB);
			assertEquals(shape(1, 64, 8, 32, 32).getTotalSize(), measurement.getOutput().getShape().getTotalSize());
		}
	}
}
