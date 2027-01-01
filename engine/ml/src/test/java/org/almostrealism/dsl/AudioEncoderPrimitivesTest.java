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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionErfComputation;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Tests the built-ins a Whisper-style audio encoder's front end is made of against host
 * computations: {@code conv2d} against a direct loop over every output position,
 * {@code gelu_erf} against a power series of the error function, and {@code sinusoids} and
 * {@code add} against the position table and a broadcast addition computed directly. The
 * features beneath them are tested directly too: {@code erf} against its power series, and the
 * rejection of a non-positive stride by the convolution operator and block.
 */
public class AudioEncoderPrimitivesTest extends TestSuiteBase {

	/** Classpath location of the fixture. */
	private static final String FIXTURE = "/pdsl/test_audio_encoder_primitives.pdsl";

	/** Shape of the convolutions' input: batch, channels, height, width. */
	private static final TraversalPolicy INPUT = new TraversalPolicy(2, 3, 9, 8);

	/** Number of filters. */
	private static final int FILTERS = 4;

	/** Size of each square filter. */
	private static final int KERNEL = 3;

	/** The stride and padding of a Whisper-style downsampler: [2, 3, 9, 8] -> [2, 4, 5, 4]. */
	@Test(timeout = 120000)
	public void stridedPaddedConvolutionMatchesHost() {
		assertConvolutionMatchesHost(2, 1, true, new Random(21));
	}

	/** A plain convolution, stride one and no padding: [2, 3, 9, 8] -> [2, 4, 7, 6]. */
	@Test(timeout = 120000)
	public void unitStrideConvolutionMatchesHost() {
		assertConvolutionMatchesHost(1, 0, true, new Random(22));
	}

	/** A strided convolution whose call leaves out the bias. */
	@Test(timeout = 120000)
	public void unbiasedConvolutionMatchesHost() {
		assertConvolutionMatchesHost(2, 1, false, new Random(23));
	}

	/** An input with a different channel count than the filters take is rejected. */
	@Test(timeout = 60000)
	public void channelMismatchIsRejected() {
		Map<String, Object> args = new HashMap<>();
		args.put("weights", new PackedCollection(shape(FILTERS, 2, KERNEL, KERNEL)));
		args.put("biases", new PackedCollection(shape(FILTERS)));
		args.put("stride", 2);
		args.put("padding", 1);
		try {
			build("strided_conv", INPUT, args);
			Assert.fail("filters taking 2 channels were accepted for a 3-channel input");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("input channels"));
		}
	}

	/** The exact GELU agrees with 0.5 x (1 + erf(x / sqrt(2))) across [-5, 5]. */
	@Test(timeout = 120000)
	public void exactGeluMatchesHost() {
		int count = 101;
		double step = 10.0 / (count - 1);
		PackedCollection input = integers(0, count).multiply(c(step)).add(c(-5.0))
				.reshape(shape(1, count)).evaluate();

		double[] actual = run(build("exact_gelu", shape(1, count), new HashMap<>()), input);
		for (int i = 0; i < count; i++) {
			double x = -5.0 + step * i;
			double expected = 0.5 * x * (1 + erf(x / Math.sqrt(2.0)));
			Assert.assertEquals("gelu(" + x + ")", expected, actual[i], 1e-6);
		}
	}

	/**
	 * The table added to every block equals sin(p w_i) and cos(p w_i) with
	 * {@code w_i = 10000^(-i / (half - 1))}, sines first.
	 */
	@Test(timeout = 120000)
	public void sinusoidsAreAddedToEveryBlock() {
		int blocks = 3;
		int length = 13;
		int channels = 16;
		PackedCollection input = new PackedCollection(shape(blocks, length, channels)).randnFill(new Random(31));

		Map<String, Object> args = new HashMap<>();
		args.put("length", length);
		args.put("channels", channels);
		double[] actual = run(build("positioned", shape(blocks, length, channels), args), input);

		double[] x = input.toArray();
		int half = channels / 2;
		for (int b = 0; b < blocks; b++) {
			for (int p = 0; p < length; p++) {
				for (int i = 0; i < channels; i++) {
					double frequency = Math.exp(-Math.log(10000.0) / (half - 1) * (i % half));
					double table = i < half ? Math.sin(p * frequency) : Math.cos(p * frequency);
					int index = (b * length + p) * channels + i;
					Assert.assertEquals("block " + b + " position " + p + " channel " + i,
							x[index] + table, actual[index], 1e-5);
				}
			}
		}
	}

	/** A bound tensor is added to every trailing block of a four-axis input. */
	@Test(timeout = 120000)
	public void boundTensorIsAddedToEveryTrailingBlock() {
		Random random = new Random(32);
		PackedCollection table = new PackedCollection(shape(4, 5)).randnFill(random);
		PackedCollection input = new PackedCollection(shape(2, 3, 4, 5)).randnFill(random);

		Map<String, Object> args = new HashMap<>();
		args.put("table", table);
		double[] actual = run(build("shifted", input.getShape(), args), input);

		double[] x = input.toArray();
		double[] t = table.toArray();
		for (int i = 0; i < x.length; i++) {
			Assert.assertEquals("element " + i, x[i] + t[i % t.length], actual[i], 1e-6);
		}
	}

	/** A tensor whose shape is not the input's trailing axes is rejected. */
	@Test(timeout = 60000)
	public void mismatchedTensorIsRejected() {
		Map<String, Object> args = new HashMap<>();
		args.put("table", new PackedCollection(shape(4, 6)));
		try {
			build("shifted", shape(2, 4, 5), args);
			Assert.fail("a [4, 6] tensor was accepted for a [2, 4, 5] input");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("trailing"));
		}
	}

	/** An odd table width is rejected. */
	@Test(timeout = 60000)
	public void oddWidthIsRejected() {
		Map<String, Object> args = new HashMap<>();
		args.put("length", 4);
		args.put("channels", 7);
		try {
			build("positioned", shape(4, 7), args);
			Assert.fail("a table 7 channels wide was accepted");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("even width"));
		}
	}

	/** A table only two channels wide is even but too narrow for a frequency ladder, and is rejected. */
	@Test(timeout = 60000)
	public void narrowWidthIsRejected() {
		Map<String, Object> args = new HashMap<>();
		args.put("length", 4);
		args.put("channels", 2);
		try {
			build("positioned", shape(4, 2), args);
			Assert.fail("a table 2 channels wide was accepted");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("at least four"));
		}
	}

	/** A tensor with more axes than the input cannot be a trailing block of it, and is rejected. */
	@Test(timeout = 60000)
	public void largerTensorIsRejected() {
		Map<String, Object> args = new HashMap<>();
		args.put("table", new PackedCollection(shape(2, 4, 5)));
		try {
			build("shifted", shape(4, 5), args);
			Assert.fail("a [2, 4, 5] tensor was accepted for a [4, 5] input");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("trailing"));
		}
	}

	/** sinusoids() and add() reject calls with the wrong number of arguments. */
	@Test(timeout = 60000)
	public void wrongArgumentCountsAreRejected() {
		Map<String, Object> sinusoidArgs = new HashMap<>();
		sinusoidArgs.put("length", 4);
		try {
			build("incomplete_sinusoids", shape(4, 8), sinusoidArgs);
			Assert.fail("sinusoids() with one argument was accepted");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("(length, channels)"));
		}

		Map<String, Object> addArgs = new HashMap<>();
		addArgs.put("table", new PackedCollection(shape(4, 5)));
		try {
			build("double_add", shape(2, 4, 5), addArgs);
			Assert.fail("add() with two tensors was accepted");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("one tensor"));
		}
	}

	/** A width the table cannot have is an error of the program that names the built-in. */
	@Test(timeout = 60000)
	public void invalidSinusoidWidthNamesTheBuiltin() {
		PdslParseException rejected = Assert.assertThrows(PdslParseException.class, () -> new PdslBuiltins()
				.call("sinusoids", List.of(4, 5), new PdslProgramScope()));
		Assert.assertTrue(rejected.getMessage(), rejected.getMessage().startsWith("sinusoids() A sinusoidal"));
		Assert.assertTrue(rejected.getCause() instanceof IllegalArgumentException);
	}

	/** A convolution whose filters would not move is rejected when its operator is built. */
	@Test(timeout = 60000)
	public void nonPositiveStrideIsRejected() {
		PackedCollection filters = new PackedCollection(shape(FILTERS, INPUT.length(1), KERNEL, KERNEL));
		try {
			convolution2dOperator(INPUT, filters, null, 0);
			Assert.fail("a stride of zero was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("positive stride"));
		}
	}

	/**
	 * A padded convolution block with a zero stride is rejected with the operator's message,
	 * before its output shape is computed by dividing by the stride.
	 */
	@Test(timeout = 60000)
	public void zeroStrideBlockIsRejected() {
		PackedCollection filters = new PackedCollection(shape(FILTERS, INPUT.length(1), KERNEL, KERNEL));
		try {
			convolution2d(INPUT, filters, null, 0, 1);
			Assert.fail("a convolution block with a stride of zero was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("positive stride"));
		}
	}

	/**
	 * A convolution block with a negative padding is rejected rather than silently convolving a
	 * cropped input shape that no longer matches the block's declared input.
	 */
	@Test(timeout = 60000)
	public void negativePaddingBlockIsRejected() {
		PackedCollection filters = new PackedCollection(shape(FILTERS, INPUT.length(1), KERNEL, KERNEL));
		try {
			convolution2d(INPUT, filters, null, 1, -1);
			Assert.fail("a convolution block with a negative padding was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("non-negative padding"));
		}
	}

	/**
	 * The error function is odd, zero at zero, saturates at one, and agrees with its power series
	 * across [-3, 3] to within the approximation's stated error.
	 */
	@Test(timeout = 120000)
	public void errorFunctionMatchesHost() {
		int count = 61;
		double step = 6.0 / (count - 1);
		double[] actual = erf(integers(0, count).multiply(c(step)).add(c(-3.0))).evaluate().toArray();
		for (int i = 0; i < count; i++) {
			double x = -3.0 + step * i;
			Assert.assertEquals("erf(" + x + ")", erf(x), actual[i], 1e-6);
			Assert.assertEquals("erf(-x) = -erf(x) at " + x, -actual[count - 1 - i], actual[i], 1e-6);
		}
		Assert.assertEquals("erf(0)", 0.0, actual[count / 2], 1e-6);

		double[] tails = erf(c(-8.0, -6.0, 6.0, 8.0)).evaluate().toArray();
		Assert.assertArrayEquals(new double[] { -1.0, -1.0, 1.0, 1.0 }, tails, 1e-6);
	}

	/**
	 * The error function is a computation of its own whose derivative is that of the error
	 * function, {@code 2 / sqrt(pi) exp(-x^2)}: the Jacobian is that diagonal, and the reduced
	 * delta scales the weight by it.
	 */
	@Test(timeout = 120000)
	public void errorFunctionDerivative() {
		double[] values = { -2.0, -0.7, 0.0, 0.4, 1.5 };
		double[] weights = { 0.5, -1.0, 2.0, 1.5, -0.25 };
		int n = values.length;
		CollectionProducer in = cp(pack(-2.0, -0.7, 0.0, 0.4, 1.5));

		Assert.assertTrue(erf(in) instanceof CollectionErfComputation);

		double[] jacobian = erf(in).delta(in).evaluate().toArray();
		double[] reduced = erf(in).delta(in, ReduceAxis.OUT, cp(pack(0.5, -1.0, 2.0, 1.5, -0.25))).evaluate().toArray();
		for (int i = 0; i < n; i++) {
			double derivative = 2.0 / Math.sqrt(Math.PI) * Math.exp(-values[i] * values[i]);
			for (int j = 0; j < n; j++) {
				Assert.assertEquals("d erf(x" + i + ") / d x" + j,
						i == j ? derivative : 0.0, jacobian[i * n + j], 1e-6);
			}

			Assert.assertEquals("weighted derivative at " + values[i],
					weights[i] * derivative, reduced[i], 1e-6);
		}
	}

	/**
	 * Runs a convolution with random filters, biases and input, and compares every output with
	 * the host convolution.
	 *
	 * @param stride  the convolution's stride
	 * @param padding the zero padding of each spatial axis
	 * @param biased  whether the convolution adds a bias
	 * @param random  the generator of the weights and input
	 */
	private void assertConvolutionMatchesHost(int stride, int padding, boolean biased, Random random) {
		PackedCollection filters = new PackedCollection(shape(FILTERS, INPUT.length(1), KERNEL, KERNEL))
				.randnFill(random);
		PackedCollection biases = new PackedCollection(shape(FILTERS)).randnFill(random);
		PackedCollection input = new PackedCollection(INPUT).randnFill(random);

		Map<String, Object> args = new HashMap<>();
		args.put("weights", filters);
		if (biased) args.put("biases", biases);
		args.put("stride", stride);
		args.put("padding", padding);
		Block conv = build(biased ? "strided_conv" : "strided_conv_unbiased", INPUT, args);

		int outHeight = (INPUT.length(2) + 2 * padding - KERNEL) / stride + 1;
		int outWidth = (INPUT.length(3) + 2 * padding - KERNEL) / stride + 1;
		Assert.assertEquals(shape(INPUT.length(0), FILTERS, outHeight, outWidth).getTotalSize(),
				conv.getOutputShape().getTotalSize());

		double[] actual = run(conv, input);
		double[] x = input.toArray();
		double[] w = filters.toArray();
		double[] b = biases.toArray();
		int channels = INPUT.length(1);
		int height = INPUT.length(2);
		int width = INPUT.length(3);
		for (int n = 0; n < INPUT.length(0); n++) {
			for (int f = 0; f < FILTERS; f++) {
				for (int oy = 0; oy < outHeight; oy++) {
					for (int ox = 0; ox < outWidth; ox++) {
						double sum = biased ? b[f] : 0.0;
						for (int c = 0; c < channels; c++) {
							for (int ky = 0; ky < KERNEL; ky++) {
								for (int kx = 0; kx < KERNEL; kx++) {
									int y = oy * stride + ky - padding;
									int xx = ox * stride + kx - padding;
									if (y < 0 || y >= height || xx < 0 || xx >= width) continue;
									sum += w[((f * channels + c) * KERNEL + ky) * KERNEL + kx]
											* x[((n * channels + c) * height + y) * width + xx];
								}
							}
						}
						int index = ((n * FILTERS + f) * outHeight + oy) * outWidth + ox;
						Assert.assertEquals("output " + n + "," + f + "," + oy + "," + ox,
								sum, actual[index], 1e-4);
					}
				}
			}
		}
	}

	/**
	 * Builds one of the fixture's layers.
	 *
	 * @param name       the layer
	 * @param inputShape the shape it is built for
	 * @param args       its arguments
	 * @return the layer
	 */
	private Block build(String name, TraversalPolicy inputShape, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(FIXTURE), name, inputShape, args);
	}

	/**
	 * Compiles a block into a model and runs one input through it.
	 *
	 * @param block the block
	 * @param input the input
	 * @return the output values
	 */
	private double[] run(Block block, PackedCollection input) {
		Model model = new Model(block.getInputShape());
		model.add(block);
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(input).toArray();
		}
	}

	/**
	 * Computes the error function on the host by its Maclaurin series,
	 * {@code 2 / sqrt(pi) * sum over n of (-1)^n x^(2n+1) / (n! (2n+1))}, summed until the terms
	 * vanish; accurate to well below single precision for the arguments these tests use.
	 *
	 * @param x the argument
	 * @return erf(x)
	 */
	private static double erf(double x) {
		double term = x;
		double sum = x;
		for (int n = 1; n < 200 && Math.abs(term) > 1e-17; n++) {
			term *= -x * x / n;
			sum += term / (2 * n + 1);
		}
		return 2.0 / Math.sqrt(Math.PI) * sum;
	}
}
