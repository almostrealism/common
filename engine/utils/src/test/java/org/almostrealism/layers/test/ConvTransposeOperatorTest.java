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
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.Learning;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Tests {@link org.almostrealism.layers.ConvolutionLayerFeatures#convTransposeOperator} over three
 * volume axes: its output and both of its gradients against a host-side scatter, and the size of the
 * kernel it generates.
 *
 * <p>Every case covers the edges of the volume, where part of the filter reaches past the input.</p>
 */
public class ConvTransposeOperatorTest extends TestSuiteBase implements CompilationMeasurementFeatures {

	/** Tolerance for floating-point comparisons. */
	private static final double TOLERANCE = 1e-4;

	/** The most characters the largest generated kernel of the realistic case may have. */
	private static final int SOURCE_LIMIT = 40_000;

	/** Receives one product of the transposed convolution. */
	@FunctionalInterface
	private interface Term {
		/**
		 * Accepts the product {@code input[in] * filters[filter]}, which contributes to {@code output[out]}.
		 *
		 * @param out    the linear output position
		 * @param in     the linear input position
		 * @param filter the linear filter position
		 */
		void accept(int out, int in, int filter);
	}

	/** One transposed convolution over three volume axes, with random input, filters and biases. */
	private class Case {
		/** The input shape, {@code (batch, inChannels, depth, height, width)}. */
		private final TraversalPolicy inputShape;
		/** The output shape. */
		private final TraversalPolicy outputShape;
		/** The strides along the volume axes. */
		private final int[] strides;
		/** The positions removed from the start of each volume axis. */
		private final int[] cropBefore;
		/** The positions removed from the end of each volume axis. */
		private final int[] cropAfter;
		/** The input values. */
		private final PackedCollection input;
		/** The filters, {@code (inChannels, outChannels, kD, kH, kW)}. */
		private final PackedCollection filters;
		/** The bias of each output channel. */
		private final PackedCollection biases;

		/**
		 * Creates a case with values drawn from a fixed seed.
		 *
		 * @param inputShape  the input shape
		 * @param filterShape the filter shape
		 * @param strides     the strides
		 * @param cropBefore  the positions removed from the start of each axis
		 * @param cropAfter   the positions removed from the end of each axis
		 */
		private Case(TraversalPolicy inputShape, TraversalPolicy filterShape,
					 int[] strides, int[] cropBefore, int[] cropAfter) {
			Random random = new Random(17);
			this.inputShape = inputShape;
			this.outputShape = convTransposeOutputShape(inputShape, filterShape, strides, cropBefore, cropAfter);
			this.strides = strides;
			this.cropBefore = cropBefore;
			this.cropAfter = cropAfter;
			this.input = values(inputShape, random);
			this.filters = values(filterShape, random);
			this.biases = values(shape(filterShape.length(1)), random);
		}

		/**
		 * Returns values between -0.5 and 0.5 in a collection of the given shape.
		 *
		 * @param shape  the shape
		 * @param random the source of the values
		 * @return the collection
		 */
		private PackedCollection values(TraversalPolicy shape, Random random) {
			return rand(shape, random).add(-0.5).evaluate().reshape(shape);
		}

		/**
		 * Returns a layer that computes this case.
		 *
		 * @return the layer
		 */
		private CellularLayer layer() {
			return ConvTransposeOperatorTest.this.layer("convTranspose",
					inputShape.traverseEach(), outputShape.traverseEach(),
					convTransposeOperator(inputShape, filters, biases, strides, cropBefore, cropAfter),
					List.of(filters, biases), new OperationList());
		}

		/**
		 * Visits every product of the transposed convolution by scattering each input position.
		 *
		 * @param term receives the products
		 */
		private void forEachTerm(Term term) {
			TraversalPolicy filterShape = filters.getShape();
			int[] k = { filterShape.length(2), filterShape.length(3), filterShape.length(4) };
			int volume = inputShape.length(2) * inputShape.length(3) * inputShape.length(4);

			for (int in = 0; in < inputShape.getTotalSize(); in++) {
				int[] position = inputShape.position(in);
				for (int o = 0; o < outputShape.length(1); o++) {
					for (int f = 0; f < k[0] * k[1] * k[2]; f++) {
						int z = position[2] * strides[0] + f / (k[1] * k[2]) - cropBefore[0];
						int y = position[3] * strides[1] + f / k[2] % k[1] - cropBefore[1];
						int x = position[4] * strides[2] + f % k[2] - cropBefore[2];
						if (z < 0 || y < 0 || x < 0 || z >= outputShape.length(2)
								|| y >= outputShape.length(3) || x >= outputShape.length(4)) continue;

						int channel = in / volume % inputShape.length(1);
						term.accept((((position[0] * outputShape.length(1) + o) * outputShape.length(2) + z)
										* outputShape.length(3) + y) * outputShape.length(4) + x, in,
								(channel * outputShape.length(1) + o) * k[0] * k[1] * k[2] + f);
					}
				}
			}
		}

		/**
		 * Computes the expected output on the host.
		 *
		 * @return the expected output
		 */
		private double[] expected() {
			double[] in = input.toArray();
			double[] w = filters.toArray();
			double[] b = biases.toArray();
			double[] result = new double[outputShape.getTotalSize()];
			forEachTerm((o, i, f) -> result[o] += in[i] * w[f]);

			int volume = result.length / (outputShape.length(0) * outputShape.length(1));
			for (int i = 0; i < result.length; i++) result[i] += b[i / volume % b.length];
			return result;
		}

		/**
		 * Compiles the case for inference and checks its output.
		 *
		 * @param label the case name
		 */
		private void assertOutput(String label) {
			Model model = new Model(inputShape);
			model.add(layer());
			CompiledModel compiled = model.compile(false);
			try {
				assertClose(label, expected(), compiled.forward(input).toArray());
			} finally {
				compiled.destroy();
			}
		}

		/**
		 * Compiles the case for training and checks the gradients of {@code sum(output * upstream)}
		 * with respect to the input and the filters.
		 *
		 * @param label the case name
		 */
		private void assertGradients(String label) {
			PackedCollection upstream = values(outputShape, new Random(23));
			double[] g = upstream.toArray();
			double[] in = input.toArray();
			double[] w = filters.toArray();
			double[] inputGradient = new double[in.length];
			double[] updated = w.clone();
			forEachTerm((o, i, f) -> {
				inputGradient[i] += g[o] * w[f];
				updated[f] -= g[o] * in[i];
			});

			Model model = new Model(inputShape, 1.0);
			model.add(layer());
			CompiledModel compiled = model.compile(true, true);
			try {
				compiled.forward(input);
				assertClose(label + " input", inputGradient, compiled.backward(upstream).toArray());
				assertClose(label + " filters", updated, filters.toArray());
			} finally {
				compiled.destroy();
			}
		}
	}

	/**
	 * Asserts that values match the expected ones, and logs the largest difference and a hash of the
	 * exact bits, by which two versions of the operator can be compared.
	 *
	 * @param label    the case name
	 * @param expected the expected values
	 * @param actual   the values
	 */
	private void assertClose(String label, double[] expected, double[] actual) {
		assertEquals(label + " size", expected.length, actual.length);

		double difference = 0.0;
		for (int i = 0; i < expected.length; i++) {
			difference = Math.max(difference, Math.abs(expected[i] - actual[i]));
		}

		log("case=" + label + " maxDifference=" + difference + " hash=" + Arrays.hashCode(actual));
		assertTrue(label + " differs by " + difference, difference < TOLERANCE);
	}

	/** A kernel that is a multiple of the stride on two axes only, cropped on both sides, with a batch. */
	@Test(timeout = 120000)
	public void croppedOutput() {
		new Case(shape(2, 3, 2, 3, 3), shape(3, 2, 3, 4, 4),
				new int[] { 2, 2, 2 }, new int[] { 1, 1, 1 }, new int[] { 1, 1, 1 }).assertOutput("cropped");
	}

	/** A kernel shorter than the stride leaves positions that hold only the bias. */
	@Test(timeout = 120000)
	public void kernelShorterThanStride() {
		new Case(shape(1, 2, 2, 3, 2), shape(2, 2, 1, 2, 2),
				new int[] { 3, 2, 3 }, new int[3], new int[3]).assertOutput("gaps");
	}

	/** A negative crop extends an axis past the full result, whose added positions hold only the bias. */
	@Test(timeout = 120000)
	public void extendedOutput() {
		new Case(shape(1, 2, 2, 2, 3), shape(2, 3, 3, 3, 3),
				new int[] { 2, 2, 1 }, new int[] { 0, 2, 1 }, new int[] { -5, 1, 0 }).assertOutput("extended");
	}

	/** The gradients of a strided, cropped case, whose depth kernel is not a multiple of the stride. */
	@Test(timeout = 240000)
	public void croppedGradients() {
		new Case(shape(1, 2, 2, 2, 3), shape(2, 2, 3, 4, 2),
				new int[] { 2, 2, 2 }, new int[] { 0, 1, 0 }, new int[] { 1, 1, 0 }).assertGradients("cropped");
	}

	/**
	 * Upsampling 64 channels of 4 frames of 16x16 by 2 on every axis with a 3x4x4 kernel, the size of
	 * a video decoder stage, generates a kernel within {@link #SOURCE_LIMIT}.
	 */
	// TODO(review): the compiled models and collections of the realistic tests are never destroyed
	@Test(timeout = 240000)
	@TestDepth(2)
	public void realisticKernelSize() {
		Case stage = new Case(shape(1, 64, 4, 16, 16), shape(64, 64, 3, 4, 4),
				new int[] { 2, 2, 2 }, new int[] { 0, 1, 1 }, new int[] { 1, 1, 1 });

		CompilationMeasurement measurement = measureCompilation("convTranspose 64x4x16x16", () -> {
			Model model = new Model(stage.inputShape);
			model.add(stage.layer());
			return model.compile(false).forward(stage.input);
		});

		log(measurement.summary());
		assertClose("realistic", stage.expected(), measurement.getOutput().toArray());
		assertTrue("maxSourceChars=" + measurement.getMaxSourceChars(),
				measurement.getMaxSourceChars() < SOURCE_LIMIT);
	}

	/** Records what the one-axis layer costs at the size of an audio decoder stage. */
	@Test(timeout = 240000)
	@TestDepth(2)
	public void realisticSequenceKernelSize() {
		PackedCollection input = rand(shape(1, 64, 256), new Random(5)).evaluate();
		PackedCollection filters = rand(shape(64, 32, 16), new Random(6)).evaluate();

		CompilationMeasurement measurement = measureCompilation("convTranspose1d 64x256", () -> {
			Model model = new Model(shape(1, 64, 256));
			model.add(convTranspose1d(1, 64, 32, 256, 16, 8, 4, filters, null));
			return model.compile(false).forward(input);
		});

		log(measurement.summary());
		log("sequence hash=" + Arrays.hashCode(measurement.getOutput().toArray()));
		assertTrue("maxSourceChars=" + measurement.getMaxSourceChars(),
				measurement.getMaxSourceChars() < SOURCE_LIMIT);
	}
}
