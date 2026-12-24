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
 * Tests the 3-D transposed convolution layers of {@code ConvolutionLayerFeatures}: the
 * transposed convolution with per-side cropping, its causal form and a measurement at a
 * realistic size.
 *
 * <p>Expected outputs come from {@link #reference}, a host-side statement of the transposed
 * convolution as a scatter, with the semantics of {@code torch.nn.functional.conv_transpose3d}
 * followed by the per-side crop; the smallest case is also worked by hand.</p>
 */
public class ConvTranspose3dTest extends TestSuiteBase implements CompilationMeasurementFeatures {

	/** Tolerance for floating-point comparisons. */
	private static final double TOLERANCE = 1e-4;

	/**
	 * Computes a 3-D transposed convolution on the host by scattering every input position.
	 *
	 * @param input       the input values, {@code (batch, inChannels, d, h, w)} row-major
	 * @param inputShape  the input shape
	 * @param filters     the filter values, {@code (inChannels, outChannels, kd, kh, kw)} row-major
	 * @param filterShape the filter shape
	 * @param bias        the bias of each output channel, or {@code null}
	 * @param strides     the strides along the three volume axes
	 * @param cropBefore  the positions removed from the start of each axis
	 * @param cropAfter   the positions removed from the end of each axis
	 * @return the output values, {@code (batch, outChannels, od, oh, ow)} row-major
	 */
	double[] reference(double[] input, TraversalPolicy inputShape,
					   double[] filters, TraversalPolicy filterShape, double[] bias,
					   int[] strides, int[] cropBefore, int[] cropAfter) {
		int batch = inputShape.length(0);
		int inChannels = inputShape.length(1);
		int outChannels = filterShape.length(1);
		int[] len = { inputShape.length(2), inputShape.length(3), inputShape.length(4) };
		int[] k = { filterShape.length(2), filterShape.length(3), filterShape.length(4) };
		int[] out = new int[3];
		for (int a = 0; a < 3; a++) {
			out[a] = (len[a] - 1) * strides[a] + k[a] - cropBefore[a] - cropAfter[a];
		}

		int volume = out[0] * out[1] * out[2];
		double[] result = new double[batch * outChannels * volume];
		for (int b = 0; b < batch; b++) {
			for (int o = 0; o < outChannels; o++) {
				for (int v = 0; v < volume; v++) {
					result[(b * outChannels + o) * volume + v] = bias == null ? 0.0 : bias[o];
				}
			}
		}

		for (int b = 0; b < batch; b++) {
			for (int c = 0; c < inChannels; c++) {
				for (int z = 0; z < len[0]; z++) {
					for (int y = 0; y < len[1]; y++) {
						for (int x = 0; x < len[2]; x++) {
							double value = input[(((b * inChannels + c) * len[0] + z) * len[1] + y) * len[2] + x];
							for (int o = 0; o < outChannels; o++) {
								for (int i = 0; i < k[0]; i++) {
									for (int j = 0; j < k[1]; j++) {
										for (int l = 0; l < k[2]; l++) {
											int zz = z * strides[0] + i - cropBefore[0];
											int yy = y * strides[1] + j - cropBefore[1];
											int xx = x * strides[2] + l - cropBefore[2];
											if (zz < 0 || yy < 0 || xx < 0
													|| zz >= out[0] || yy >= out[1] || xx >= out[2]) {
												continue;
											}

											result[(((b * outChannels + o) * out[0] + zz) * out[1] + yy) * out[2] + xx] +=
													value * filters[(((c * outChannels + o) * k[0] + i) * k[1] + j) * k[2] + l];
										}
									}
								}
							}
						}
					}
				}
			}
		}

		return result;
	}

	/**
	 * Compiles a block into a model of its input shape.
	 *
	 * @param block the block
	 * @return the compiled model
	 */
	CompiledModel compile(Block block) {
		Model model = new Model(block.getInputShape());
		model.add(block);
		return model.compile(false);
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
	 * A single input value of 2 under a 2×2×2 filter of the values 1..8 with a stride of 2
	 * scatters to the 2×2×2 output 2, 4, ..., 16; a second input position along the width,
	 * of value 1, adds a copy of the filter to the next two columns, giving a 2×2×4 output.
	 */
	@Test(timeout = 120000)
	public void handWorkedCase() {
		PackedCollection input = pack(2, 1).reshape(shape(1, 1, 1, 1, 2));
		PackedCollection filters = pack(1, 2, 3, 4, 5, 6, 7, 8).reshape(shape(1, 1, 2, 2, 2));

		Block block = convTranspose3d(input.getShape(), filters, null,
				new int[] { 2, 2, 2 }, new int[3], new int[3]);
		assertTrue("shape", shape(1, 1, 2, 2, 4).equalsIgnoreAxis(block.getOutputShape()));

		double[] expected = {
				2, 4, 1, 2,
				6, 8, 3, 4,
				10, 12, 5, 6,
				14, 16, 7, 8 };
		assertMatches("hand", expected, compile(block).forward(input));
	}

	/**
	 * A multi-channel transposed convolution with a 3×3×3 kernel, a stride of 2, symmetric
	 * cropping of 1 and a bias matches the scatter reference.
	 */
	@Test(timeout = 300000)
	public void stridedCroppedMatchesReference() {
		TraversalPolicy inputShape = shape(1, 3, 2, 3, 3);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(3, 2, 3, 3, 3)).randnFill();
		PackedCollection bias = new PackedCollection(shape(2)).randnFill();
		int[] strides = { 2, 2, 2 };
		int[] crop = { 1, 1, 1 };

		Block block = convTranspose3d(inputShape, filters, bias, strides, crop, crop);
		assertTrue("shape", shape(1, 2, 3, 5, 5).equalsIgnoreAxis(block.getOutputShape()));

		double[] expected = reference(input.toArray(), inputShape, filters.toArray(), filters.getShape(),
				bias.toArray(), strides, crop, crop);
		assertMatches("strided", expected, compile(block).forward(input));
	}

	/**
	 * The causal transposed convolution multiplies the number of frames by the stride, matches
	 * the reference cropped only at the end of the time axis, and changing input frame
	 * {@code d} leaves every output frame before {@code d * stride} unchanged.
	 */
	@Test(timeout = 300000)
	public void causalInTime() {
		TraversalPolicy inputShape = shape(1, 2, 3, 2, 2);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(2, 2, 3, 3, 3)).randnFill();
		int[] strides = { 2, 1, 1 };

		Block block = causalConvTranspose3d(inputShape, filters, null, strides, 1);
		assertTrue("shape", shape(1, 2, 6, 2, 2).equalsIgnoreAxis(block.getOutputShape()));

		CompiledModel compiled = compile(block);
		PackedCollection output = compiled.forward(input);
		assertMatches("causal", reference(input.toArray(), inputShape, filters.toArray(), filters.getShape(),
				null, strides, new int[] { 0, 1, 1 }, new int[] { 1, 1, 1 }), output);
		double[] before = output.toArray();

		int frame = 1;
		int frameSize = 4;
		PackedCollection changed = cp(input).add(pad(inputShape,
				zeros(shape(1, 2, 1, 2, 2)).add(10.0), 0, 0, frame, 0, 0)).evaluate().reshape(inputShape);

		double[] after = compiled.forward(changed).toArray();
		for (int o = 0; o < 2; o++) {
			for (int t = 0; t < 6; t++) {
				double difference = 0.0;
				for (int i = 0; i < frameSize; i++) {
					int index = (o * 6 + t) * frameSize + i;
					difference = Math.max(difference, Math.abs(after[index] - before[index]));
				}

				if (t < frame * strides[0]) {
					assertEquals("output frame " + t + " must not see input frame " + frame,
							0.0, difference, 0.0);
				} else if (t == frame * strides[0]) {
					assertTrue("output frame " + t + " must see input frame " + frame, difference > 1e-3);
				}
			}
		}
	}

	/**
	 * Running the same compiled transposed convolution twice gives identical output.
	 */
	@Test(timeout = 120000)
	public void deterministic() {
		TraversalPolicy inputShape = shape(1, 2, 2, 3, 3);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(2, 2, 2, 2, 2)).randnFill();
		CompiledModel compiled = compile(convTranspose3d(inputShape, filters, null,
				new int[] { 2, 2, 2 }, new int[3], new int[3]));

		double[] first = compiled.forward(input).toArray();
		double[] second = compiled.forward(input).toArray();
		for (int i = 0; i < first.length; i++) {
			assertEquals(first[i], second[i], 0.0);
		}
	}

	/**
	 * Records compile time, kernel count and peak device memory of a causal transposed
	 * convolution upsampling 64 channels of 4 frames of 16×16 by 2 in every axis with a
	 * 3×3×3 (time) by 4×4 (space) kernel, the size of a video autoencoder decoder stage.
	 */
	@Test(timeout = 1200000)
	@TestDepth(2)
	public void measureRealisticSize() {
		TraversalPolicy inputShape = shape(1, 64, 4, 16, 16);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(64, 64, 3, 4, 4)).randnFill();
		PackedCollection bias = new PackedCollection(shape(64)).randnFill();

		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			CompilationMeasurement measurement = measureCompilation("causalConvTranspose3d 64x4x16x16 s2", () ->
					compile(causalConvTranspose3d(inputShape, filters, bias, new int[] { 2, 2, 2 }, 1))
							.forward(input));
			log(measurement.summary());
			log("peakTrackedMB=" + sampler.getPeakTracked() / MemoryPeakSampler.MB);
			assertEquals(shape(1, 64, 8, 32, 32).getTotalSize(), measurement.getOutput().getShape().getTotalSize());
		}
	}
}
