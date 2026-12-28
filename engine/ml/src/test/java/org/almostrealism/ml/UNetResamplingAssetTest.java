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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslParseException;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.GradientRecorder;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Supplier;

/**
 * Pins the U-Net resampling stages of the {@code unet_resampling.pdsl} asset, which
 * {@link DiffusionFeatures#upsample(int, int)} and {@link DiffusionFeatures#downsample(int, int)}
 * build, against two references that do not depend on the asset:
 * <ul>
 *   <li>{@link HostReference}, the nearest-neighbour upsampling, the pixel unshuffle and the
 *       convolution that follows each, written out in plain double precision on the host, forward
 *       and backward; and</li>
 *   <li>the Java {@link SequentialBlock} assemblies that preceded the asset — a rearranging layer
 *       followed by a convolution, as {@code DiffusionFeatures} built them — reconstructed in
 *       {@link #upsampleAssembly} and {@link #downsampleAssembly} from the same primitives with the
 *       convolution weights given explicitly, so the asset is pinned against the exact structure it
 *       replaced.</li>
 * </ul>
 *
 * <p>Every configuration has a batch of two, a map whose height and width differ, and a number of
 * output channels that differs from the input channels, so an exchanged spatial axis, a mix-up
 * between batch entries or a transposed weight would show. The entry-point tests build through
 * {@link DiffusionFeatures#upsample(int, int)} and {@link DiffusionFeatures#downsample(int, int)},
 * which create randomly initialized weights, and check the output against the host reference
 * computed from the weights the built block holds.</p>
 */
public class UNetResamplingAssetTest extends TestSuiteBase implements DiffusionFeatures {

	/** Classpath location of the asset under test. */
	private static final String ASSET = "/pdsl/unet_resampling.pdsl";

	/** The asset's upsampling layer. */
	private static final String UPSAMPLE_LAYER = "unet_upsample";

	/** The asset's downsampling layer. */
	private static final String DOWNSAMPLE_LAYER = "unet_downsample";

	/**
	 * Absolute tolerance between the asset and the Java assembly it replaced. Both rearrangements are
	 * exact copies and both convolutions are the same kernel, so the two agree to rounding.
	 */
	private static final double ASSEMBLY_TOLERANCE = 1e-6;

	/** Absolute tolerance between a single-precision block and the double-precision host reference. */
	private static final double HOST_TOLERANCE = 1e-4;

	/**
	 * The upsampling layer of the asset reproduces the host reference: every pixel repeated into a
	 * 2x2 block, then a 3x3 convolution with zero padding 1, for a {@code [2, 3, 3, 4]} map and five
	 * output channels.
	 */
	@Test(timeout = 300000)
	public void upsampleAssetMatchesHostReference() {
		Stage stage = upsampleStage(11L);
		HostReference host = new HostReference(stage);
		double[] expected = host.convolve(host.nearestUpsample(stage.input().toArray()));
		assertForward("upsample asset vs host reference", expected,
				forward(asset(UPSAMPLE_LAYER, stage), stage), HOST_TOLERANCE);
	}

	/**
	 * The upsampling layer of the asset and the Java {@link SequentialBlock} assembly it replaced
	 * produce the same output for the same weights and input.
	 */
	@Test(timeout = 300000)
	public void upsampleAssetMatchesJavaAssembly() {
		Stage stage = upsampleStage(11L);
		assertForward("upsample asset vs java assembly", forward(upsampleAssembly(stage), stage),
				forward(asset(UPSAMPLE_LAYER, stage), stage), ASSEMBLY_TOLERANCE);
	}

	/**
	 * One backward pass through the upsampling layer of the asset delivers the same input, weight and
	 * bias gradients as the Java assembly it replaced, and both match the host reference, in which the
	 * gradient of each 2x2 block of copies sums back into the pixel it was copied from.
	 */
	@Test(timeout = 300000)
	public void upsampleGradientsMatchReferences() {
		Stage stage = upsampleStage(17L);
		HostReference host = new HostReference(stage);
		double[] gradient = stage.outputGradient().toArray();
		double[][] expected = {
				host.nearestUpsampleAdjoint(host.convolutionInputGradient(gradient)),
				host.weightGradient(host.nearestUpsample(stage.input().toArray()), gradient),
				host.biasGradient(gradient) };
		assertGradients("upsample", expected, gradients(upsampleAssembly(stage), stage),
				gradients(asset(UPSAMPLE_LAYER, stage), stage));
	}

	/**
	 * The downsampling layer of the asset reproduces the host reference: each 2x2 block of pixels
	 * folded into the channels (input channel {@code c} at {@code (2i + p, 2j + q)} becomes channel
	 * {@code 4c + 2p + q} at {@code (i, j)}), then a 1x1 convolution, for a {@code [2, 3, 4, 6]} map
	 * and five output channels.
	 */
	@Test(timeout = 300000)
	public void downsampleAssetMatchesHostReference() {
		Stage stage = downsampleStage(23L);
		HostReference host = new HostReference(stage);
		double[] expected = host.convolve(host.pixelUnshuffle(stage.input().toArray()));
		assertForward("downsample asset vs host reference", expected,
				forward(asset(DOWNSAMPLE_LAYER, stage), stage), HOST_TOLERANCE);
	}

	/**
	 * The downsampling layer of the asset and the Java {@link SequentialBlock} assembly it replaced
	 * produce the same output for the same weights and input.
	 */
	@Test(timeout = 300000)
	public void downsampleAssetMatchesJavaAssembly() {
		Stage stage = downsampleStage(23L);
		assertForward("downsample asset vs java assembly", forward(downsampleAssembly(stage), stage),
				forward(asset(DOWNSAMPLE_LAYER, stage), stage), ASSEMBLY_TOLERANCE);
	}

	/**
	 * One backward pass through the downsampling layer of the asset delivers the same input, weight
	 * and bias gradients as the Java assembly it replaced, and both match the host reference, in which
	 * the gradient of each folded channel returns to the pixel it was folded from.
	 */
	@Test(timeout = 300000)
	public void downsampleGradientsMatchReferences() {
		Stage stage = downsampleStage(29L);
		HostReference host = new HostReference(stage);
		double[] gradient = stage.outputGradient().toArray();
		double[][] expected = {
				host.pixelUnshuffleAdjoint(host.convolutionInputGradient(gradient)),
				host.weightGradient(host.pixelUnshuffle(stage.input().toArray()), gradient),
				host.biasGradient(gradient) };
		assertGradients("downsample", expected, gradients(downsampleAssembly(stage), stage),
				gradients(asset(DOWNSAMPLE_LAYER, stage), stage));
	}

	/**
	 * {@link DiffusionFeatures#upsample(int, int)} builds a block whose output is the host reference
	 * of the upsampling stage computed from the convolution weight and bias the block holds, and those
	 * weights are randomly initialized rather than left at zero.
	 */
	@Test(timeout = 300000)
	public void upsampleEntryPointMatchesHostReference() {
		Stage stage = upsampleStage(0L);
		assertEntryPoint("upsample", stage, upsample(stage.channels, stage.outChannels).apply(stage.inputShape()),
				(host, input) -> host.convolve(host.nearestUpsample(input)));
	}

	/**
	 * {@link DiffusionFeatures#downsample(int, int)} builds a block whose output is the host reference
	 * of the downsampling stage computed from the convolution weight and bias the block holds, and
	 * those weights are randomly initialized rather than left at zero.
	 */
	@Test(timeout = 300000)
	public void downsampleEntryPointMatchesHostReference() {
		Stage stage = downsampleStage(0L);
		assertEntryPoint("downsample", stage, downsample(stage.channels, stage.outChannels).apply(stage.inputShape()),
				(host, input) -> host.convolve(host.pixelUnshuffle(input)));
	}

	/**
	 * {@link DiffusionFeatures#upsample(int, int)} and {@link DiffusionFeatures#downsample(int, int)}
	 * reject a map whose channel count is not the declared {@code dim}, whatever {@code dim} is.
	 *
	 * <p>This fails against the Java assembly the asset replaced, for {@code upsample} with
	 * {@code dim} 1: its convolution came from a factory that reads one input channel as "any
	 * number of channels", so {@code upsample(1, 4)} accepted a three-channel map and sized the
	 * convolution from the map instead, and {@code upsample(1)}, documented to keep the channel
	 * count, turned three channels into one.</p>
	 */
	@Test(timeout = 300000)
	public void resamplingRejectsMapWhoseChannelsAreNotDim() {
		TraversalPolicy threeChannels = shape(2, 3, 4, 6);
		assertRejected("upsample(1, 4) of a 3-channel map", 1, 3, () -> upsample(1, 4).apply(threeChannels));
		assertRejected("upsample(2, 4) of a 3-channel map", 2, 3, () -> upsample(2, 4).apply(threeChannels));
		assertRejected("downsample(1, 4) of a 3-channel map", 4, 12, () -> downsample(1, 4).apply(threeChannels));
		assertRejected("downsample(2, 4) of a 3-channel map", 8, 12, () -> downsample(2, 4).apply(threeChannels));
	}

	/**
	 * The upsampling configuration: a {@code [2, 3, 3, 4]} map upsampled to {@code [2, 5, 6, 8]}
	 * through a 3x3 convolution from three to five channels.
	 *
	 * @param seed seed of the convolution weight and bias
	 * @return the configuration
	 */
	private Stage upsampleStage(long seed) {
		return new Stage(2, 3, 3, 4, 5, 3, 3, 6, 8, seed);
	}

	/**
	 * The downsampling configuration: a {@code [2, 3, 4, 6]} map folded to {@code [2, 12, 2, 3]} and
	 * projected to {@code [2, 5, 2, 3]} through a 1x1 convolution from twelve to five channels.
	 *
	 * @param seed seed of the convolution weight and bias
	 * @return the configuration
	 */
	private Stage downsampleStage(long seed) {
		return new Stage(2, 3, 4, 6, 5, 12, 1, 2, 3, seed);
	}

	/**
	 * Builds a layer of the asset for the configuration, binding its dimensions and its convolution
	 * weight and bias.
	 *
	 * @param layer the layer name
	 * @param stage the configuration
	 * @return the layer
	 */
	private Block asset(String layer, Stage stage) {
		Map<String, Object> args = new HashMap<>();
		args.put("batch", stage.batch);
		args.put("channels", stage.channels);
		args.put("height", stage.height);
		args.put("width", stage.width);
		args.put("conv_weight", stage.weight);
		args.put("conv_bias", stage.bias);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(ASSET), layer, stage.inputShape(), args);
	}

	/**
	 * Reconstructs the Java assembly that {@code DiffusionFeatures.upsample} built before the asset:
	 * a layer repeating the last two axes of the map, which turns every pixel into a 2x2 block, followed
	 * by a 3x3 convolution with zero padding 1. The convolution is given the configuration's weight and
	 * bias where the original created random ones.
	 *
	 * @param stage the configuration
	 * @return the reference block
	 */
	private Block upsampleAssembly(Stage stage) {
		int batch = stage.batch;
		int channels = stage.channels;
		int height = stage.height;
		int width = stage.width;

		SequentialBlock upsample = new SequentialBlock(shape(batch, channels, height, width));
		upsample.add(layer("repeat2d",
				shape(batch, channels, height, width).traverse(2),
				shape(batch, channels, height * 2, width * 2).traverse(2),
				in -> c(in)
						.repeat(4, 2)
						.repeat(3, 2)
						.reshape(batch, channels, height * 2, width * 2).traverse(2)));
		upsample.add(convolution2d(upsample.getOutputShape(), stage.weight, stage.bias, 1, 1));
		return upsample;
	}

	/**
	 * Reconstructs the Java assembly that {@code DiffusionFeatures.downsample} built before the asset:
	 * a layer enumerating the 2x2 windows of the map into the channel axis, followed by a 1x1
	 * convolution. The convolution is given the configuration's weight and bias where the original
	 * created random ones.
	 *
	 * @param stage the configuration
	 * @return the reference block
	 */
	private Block downsampleAssembly(Stage stage) {
		int batch = stage.batch;
		int channels = stage.channels;
		int height = stage.height;
		int width = stage.width;

		SequentialBlock downsample = new SequentialBlock(shape(batch, channels, height, width));
		downsample.add(layer("enumerate",
				shape(batch, channels, height, width),
				shape(batch, channels * 4, height / 2, width / 2),
				in -> c(in).traverse(2)
						.enumerate(3, 2)
						.enumerate(3, 2)
						.reshape(batch, channels, (height * width) / 4, 4)
						.traverse(2)
						.enumerate(3, 1)
						.reshape(batch, channels * 4, height / 2, width / 2)));
		downsample.add(convolution2d(downsample.getOutputShape(), stage.weight, stage.bias, 1, 0));
		return downsample;
	}

	/**
	 * Compiles {@code block} for inference inside a {@link Model} of the configuration's input shape
	 * and runs one forward pass over the configuration's input.
	 *
	 * @param block the block
	 * @param stage the configuration
	 * @return the output, flattened
	 */
	private double[] forward(Block block, Stage stage) {
		Model model = new Model(stage.inputShape());
		model.add(block);
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(stage.input()).toArray();
		}
	}

	/**
	 * Runs {@code block} forward and backward once, recording the gradient that reaches its input and
	 * the gradients of its convolution weight and bias, which differ in size and so are identified by it.
	 *
	 * @param block the block
	 * @param stage the configuration, whose output gradient is propagated back
	 * @return the input gradient, the weight gradient and the bias gradient, each flattened
	 */
	private double[][] gradients(Block block, Stage stage) {
		GradientRecorder recorder = new GradientRecorder();
		Model model = new Model(stage.inputShape(), recorder);
		model.add(block);
		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(stage.input());
			double[] input = compiled.backward(stage.outputGradient()).doubleStream().toArray();
			return new double[][] { input,
					recorder.gradientOfSize(stage.weight.getShape().getTotalSize()),
					recorder.gradientOfSize(stage.bias.getShape().getTotalSize()) };
		}
	}

	/**
	 * Compiles a block built by a {@link DiffusionFeatures} entry point, runs it over the
	 * configuration's input and compares the output with the host reference computed from the
	 * convolution weight and bias the block holds, after checking that those weights were initialized.
	 * The weights are read through the {@link org.almostrealism.layers.ParameterUpdate} the model
	 * wires for each of them when it compiles for training; the update itself does nothing.
	 *
	 * @param label     identifies the entry point in messages
	 * @param stage     the configuration whose dimensions the block was built for
	 * @param block     the block the entry point built
	 * @param reference computes the expected output from a host reference and the flattened input
	 */
	private void assertEntryPoint(String label, Stage stage, Block block, Expected reference) {
		List<Producer<PackedCollection>> weights = new ArrayList<>();
		Model model = new Model(stage.inputShape(), (name, recorded, gradient) -> {
			weights.add(recorded);
			return new OperationList(name + " (unchanged)");
		});
		model.add(block);

		try (CompiledModel compiled = model.compile(true)) {
			PackedCollection input = stage.input();
			double[] actual = compiled.forward(input).toArray();

			PackedCollection weight = weightOfSize(weights, stage.weight.getShape().getTotalSize());
			PackedCollection bias = weightOfSize(weights, stage.bias.getShape().getTotalSize());
			Assert.assertTrue(label + " convolution weight is initialized",
					weight.doubleStream().anyMatch(value -> value != 0.0));

			double[] expected = reference.apply(new HostReference(stage, weight, bias), input.toArray());
			assertForward(label + " entry point vs host reference", expected, actual, HOST_TOLERANCE);
		}
	}

	/**
	 * Returns the values of the one weight with the given number of values.
	 *
	 * @param weights the weights a model wired an update for
	 * @param size    the number of values
	 * @return the weight
	 */
	private static PackedCollection weightOfSize(List<Producer<PackedCollection>> weights, int size) {
		List<PackedCollection> matches = weights.stream()
				.map(Producer::evaluate)
				.filter(weight -> weight.getShape().getTotalSize() == size)
				.toList();
		Assert.assertEquals("weights of " + size + " values", 1, matches.size());
		return matches.get(0);
	}

	/**
	 * Asserts that building a block fails because the asset's {@code conv2d} finds a channel count
	 * other than the one its weight takes, and not for any other reason: the failure must be a
	 * {@link PdslParseException} whose message names both channel counts.
	 *
	 * @param label    identifies the build in messages
	 * @param expected the input channels the convolution weight takes
	 * @param actual   the channels of the map the convolution receives
	 * @param build    builds the block
	 */
	private void assertRejected(String label, int expected, int actual, Supplier<Block> build) {
		Block block;
		try {
			block = build.get();
		} catch (PdslParseException rejection) {
			String message = rejection.getMessage();
			log(label + " rejected: " + message);
			Assert.assertNotNull(label + " rejection message", message);
			Assert.assertTrue(label + " rejection names the expected channels: " + message,
					message.contains("conv2d() weight expects " + expected + " input channels"));
			Assert.assertTrue(label + " rejection names the actual channels: " + message,
					message.endsWith(" has " + actual));
			return;
		}

		Assert.fail(label + " was accepted, building a block with output shape " + block.getOutputShape());
	}

	/**
	 * Logs and compares a forward output with its expected values.
	 *
	 * @param label     identifies the comparison in messages
	 * @param expected  the expected output
	 * @param actual    the output
	 * @param tolerance the absolute tolerance
	 */
	private void assertForward(String label, double[] expected, double[] actual, double tolerance) {
		log(label + ": " + actual.length + " values, first " + actual[0] + ", last " + actual[actual.length - 1]);
		assertClose(label, expected, actual, tolerance);
	}

	/**
	 * Compares the input, weight and bias gradients of the asset with those of the Java assembly, and
	 * both with the host reference.
	 *
	 * @param label    identifies the direction in messages
	 * @param expected the host reference gradients
	 * @param java     the gradients of the Java assembly
	 * @param asset    the gradients of the asset
	 */
	private static void assertGradients(String label, double[][] expected, double[][] java, double[][] asset) {
		String[] names = { "input", "weight", "bias" };
		for (int i = 0; i < names.length; i++) {
			assertClose(label + " " + names[i] + " gradient, asset vs java assembly",
					java[i], asset[i], ASSEMBLY_TOLERANCE);
			assertClose(label + " " + names[i] + " gradient, asset vs host reference",
					expected[i], asset[i], HOST_TOLERANCE);
		}
	}

	/**
	 * Compares two vectors element-wise.
	 *
	 * @param label     identifies the comparison in messages
	 * @param expected  the expected values
	 * @param actual    the values
	 * @param tolerance the absolute tolerance
	 */
	private static void assertClose(String label, double[] expected, double[] actual, double tolerance) {
		Assert.assertEquals(label + " length", expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals(label + " element " + i, expected[i], actual[i], tolerance);
		}
	}

	/** Computes the expected output of a stage from a host reference and the flattened input. */
	@FunctionalInterface
	private interface Expected {
		/**
		 * Computes the expected output.
		 *
		 * @param host  the host reference holding the stage's convolution weight and bias
		 * @param input the flattened input map
		 * @return the expected output, flattened
		 */
		double[] apply(HostReference host, double[] input);
	}

	/**
	 * One resampling configuration: the input map's dimensions, the convolution that follows the
	 * rearrangement and the map it produces, with a deterministic input, output gradient, weight and
	 * bias.
	 */
	private final class Stage {
		/** Batch size of the map. */
		private final int batch;
		/** Channels of the input map. */
		private final int channels;
		/** Height of the input map. */
		private final int height;
		/** Width of the input map. */
		private final int width;
		/** Output channels of the convolution. */
		private final int outChannels;
		/** Input channels of the convolution: the channels of the rearranged map. */
		private final int convChannels;
		/** Height and width of the square convolution kernel. */
		private final int kernel;
		/** Height of the rearranged map and of the output. */
		private final int outHeight;
		/** Width of the rearranged map and of the output. */
		private final int outWidth;
		/** The convolution weight, {@code [outChannels, convChannels, kernel, kernel]}. */
		private final PackedCollection weight;
		/** The convolution bias, {@code [outChannels]}. */
		private final PackedCollection bias;

		/**
		 * Creates a configuration and draws its convolution weight and bias.
		 *
		 * @param batch        batch size
		 * @param channels     channels of the input map
		 * @param height       height of the input map
		 * @param width        width of the input map
		 * @param outChannels  output channels of the convolution
		 * @param convChannels input channels of the convolution
		 * @param kernel       kernel size of the convolution
		 * @param outHeight    height of the output
		 * @param outWidth     width of the output
		 * @param seed         seed of the weight and bias
		 */
		Stage(int batch, int channels, int height, int width, int outChannels,
			  int convChannels, int kernel, int outHeight, int outWidth, long seed) {
			this.batch = batch;
			this.channels = channels;
			this.height = height;
			this.width = width;
			this.outChannels = outChannels;
			this.convChannels = convChannels;
			this.kernel = kernel;
			this.outHeight = outHeight;
			this.outWidth = outWidth;

			Random random = new Random(seed);
			this.weight = uniform(random, -0.5, 0.5, shape(outChannels, convChannels, kernel, kernel));
			this.bias = uniform(random, -0.2, 0.2, shape(outChannels));
		}

		/** Returns the input shape {@code [batch, channels, height, width]}. */
		TraversalPolicy inputShape() {
			return shape(batch, channels, height, width);
		}

		/** Returns the output shape {@code [batch, outChannels, outHeight, outWidth]}. */
		TraversalPolicy outputShape() {
			return shape(batch, outChannels, outHeight, outWidth);
		}

		/**
		 * The input map, produced on the device: element {@code i} is {@code sin(0.5 + 0.37 i)}, so
		 * the values change sign and magnitude across every axis.
		 *
		 * @return the input map
		 */
		PackedCollection input() {
			int size = inputShape().getTotalSize();
			return sin(integers(0, size).multiply(0.37).add(0.5)).reshape(inputShape()).evaluate();
		}

		/**
		 * The gradient of the loss with respect to the output, produced on the device: element
		 * {@code i} is {@code cos(0.1 + 0.29 i)}.
		 *
		 * @return the output gradient
		 */
		PackedCollection outputGradient() {
			int size = outputShape().getTotalSize();
			return cos(integers(0, size).multiply(0.29).add(0.1)).reshape(outputShape()).evaluate();
		}

		/**
		 * Draws a tensor of the given shape uniformly in {@code [min, max)} from the seeded source,
		 * produced on the device.
		 *
		 * @param random the seeded source
		 * @param min    the lower bound
		 * @param max    the upper bound
		 * @param shape  the shape
		 * @return the tensor
		 */
		private PackedCollection uniform(Random random, double min, double max, TraversalPolicy shape) {
			return rand(shape, random).multiply(max - min).add(min).reshape(shape).evaluate();
		}
	}

	/**
	 * The arithmetic of the resampling stages in plain double precision: the two rearrangements, the
	 * convolution (a cross-correlation with zero padding that keeps the size, as PyTorch's Conv2d with
	 * stride 1 and padding {@code (kernel - 1) / 2} computes it), and the gradients of each. An oracle
	 * for one forward and one backward pass, independent of the framework layers and of the asset.
	 */
	private static final class HostReference {
		/** Batch size of the map. */
		private final int batch;
		/** Channels of the input map. */
		private final int channels;
		/** Height of the input map. */
		private final int height;
		/** Width of the input map. */
		private final int width;
		/** Output channels of the convolution. */
		private final int outChannels;
		/** Input channels of the convolution. */
		private final int convChannels;
		/** Kernel size of the convolution. */
		private final int kernel;
		/** Height of the rearranged map and of the output. */
		private final int outHeight;
		/** Width of the rearranged map and of the output. */
		private final int outWidth;
		/** The convolution weight, flattened {@code [outChannels, convChannels, kernel, kernel]}. */
		private final double[] weight;
		/** The convolution bias. */
		private final double[] bias;

		/**
		 * Creates an oracle for a configuration with its own weight and bias.
		 *
		 * @param stage the configuration
		 */
		HostReference(Stage stage) {
			this(stage, stage.weight, stage.bias);
		}

		/**
		 * Creates an oracle for the dimensions of a configuration with the given weight and bias.
		 *
		 * @param stage  the configuration whose dimensions to use
		 * @param weight the convolution weight
		 * @param bias   the convolution bias
		 */
		HostReference(Stage stage, PackedCollection weight, PackedCollection bias) {
			this.batch = stage.batch;
			this.channels = stage.channels;
			this.height = stage.height;
			this.width = stage.width;
			this.outChannels = stage.outChannels;
			this.convChannels = stage.convChannels;
			this.kernel = stage.kernel;
			this.outHeight = stage.outHeight;
			this.outWidth = stage.outWidth;
			this.weight = weight.toArray();
			this.bias = bias.toArray();
		}

		/**
		 * Nearest-neighbour 2x upsampling: pixel {@code (y, x)} of the input fills the 2x2 block at
		 * {@code (2y, 2x)} of the output.
		 *
		 * @param input the {@code [batch, channels, height, width]} map, flattened
		 * @return the {@code [batch, channels, 2 height, 2 width]} map, flattened
		 */
		double[] nearestUpsample(double[] input) {
			double[] out = new double[batch * channels * 4 * height * width];
			for (int b = 0; b < batch; b++) {
				for (int ch = 0; ch < channels; ch++) {
					for (int y = 0; y < 2 * height; y++) {
						for (int x = 0; x < 2 * width; x++) {
							out[mapIndex(b, ch, y, x, channels, 2 * height, 2 * width)] =
									input[mapIndex(b, ch, y / 2, x / 2, channels, height, width)];
						}
					}
				}
			}
			return out;
		}

		/**
		 * The adjoint of {@link #nearestUpsample}: the gradient of each 2x2 block of copies summed back
		 * into the pixel it was copied from.
		 *
		 * @param gradient the gradient of the upsampled map, flattened
		 * @return the gradient of the input map, flattened
		 */
		double[] nearestUpsampleAdjoint(double[] gradient) {
			double[] out = new double[batch * channels * height * width];
			for (int b = 0; b < batch; b++) {
				for (int ch = 0; ch < channels; ch++) {
					for (int y = 0; y < 2 * height; y++) {
						for (int x = 0; x < 2 * width; x++) {
							out[mapIndex(b, ch, y / 2, x / 2, channels, height, width)] +=
									gradient[mapIndex(b, ch, y, x, channels, 2 * height, 2 * width)];
						}
					}
				}
			}
			return out;
		}

		/**
		 * Pixel unshuffle by 2: input channel {@code c} at {@code (2i + p, 2j + q)} becomes output
		 * channel {@code 4c + 2p + q} at {@code (i, j)}.
		 *
		 * @param input the {@code [batch, channels, height, width]} map, flattened
		 * @return the {@code [batch, 4 channels, height / 2, width / 2]} map, flattened
		 */
		double[] pixelUnshuffle(double[] input) {
			double[] out = new double[input.length];
			for (int b = 0; b < batch; b++) {
				for (int ch = 0; ch < channels; ch++) {
					for (int y = 0; y < height; y++) {
						for (int x = 0; x < width; x++) {
							out[unshuffledIndex(b, ch, y, x)] = input[mapIndex(b, ch, y, x, channels, height, width)];
						}
					}
				}
			}
			return out;
		}

		/**
		 * The adjoint of {@link #pixelUnshuffle}, which is its inverse: the gradient of each folded
		 * channel returned to the pixel it was folded from.
		 *
		 * @param gradient the gradient of the unshuffled map, flattened
		 * @return the gradient of the input map, flattened
		 */
		double[] pixelUnshuffleAdjoint(double[] gradient) {
			double[] out = new double[gradient.length];
			for (int b = 0; b < batch; b++) {
				for (int ch = 0; ch < channels; ch++) {
					for (int y = 0; y < height; y++) {
						for (int x = 0; x < width; x++) {
							out[mapIndex(b, ch, y, x, channels, height, width)] = gradient[unshuffledIndex(b, ch, y, x)];
						}
					}
				}
			}
			return out;
		}

		/**
		 * The convolution of a rearranged map: for every output channel, the bias plus the weighted sum
		 * of the {@code convChannels x kernel x kernel} window around each position, reading zero
		 * outside the map.
		 *
		 * @param input the {@code [batch, convChannels, outHeight, outWidth]} map, flattened
		 * @return the {@code [batch, outChannels, outHeight, outWidth]} output, flattened
		 */
		double[] convolve(double[] input) {
			int pad = (kernel - 1) / 2;
			double[] out = new double[batch * outChannels * outHeight * outWidth];
			for (int b = 0; b < batch; b++) {
				for (int o = 0; o < outChannels; o++) {
					for (int y = 0; y < outHeight; y++) {
						for (int x = 0; x < outWidth; x++) {
							double sum = bias[o];
							for (int k = 0; k < convChannels; k++) {
								for (int i = 0; i < kernel; i++) {
									for (int j = 0; j < kernel; j++) {
										int yy = y + i - pad;
										int xx = x + j - pad;
										if (yy >= 0 && yy < outHeight && xx >= 0 && xx < outWidth) {
											sum += weight[weightIndex(o, k, i, j)]
													* input[mapIndex(b, k, yy, xx, convChannels, outHeight, outWidth)];
										}
									}
								}
							}
							out[mapIndex(b, o, y, x, outChannels, outHeight, outWidth)] = sum;
						}
					}
				}
			}
			return out;
		}

		/**
		 * The gradient of the convolution's input: each output gradient spread back over the window it
		 * was computed from, weighted by the kernel.
		 *
		 * @param gradient the {@code [batch, outChannels, outHeight, outWidth]} output gradient, flattened
		 * @return the gradient of the rearranged map, flattened
		 */
		double[] convolutionInputGradient(double[] gradient) {
			int pad = (kernel - 1) / 2;
			double[] out = new double[batch * convChannels * outHeight * outWidth];
			for (int b = 0; b < batch; b++) {
				for (int o = 0; o < outChannels; o++) {
					for (int y = 0; y < outHeight; y++) {
						for (int x = 0; x < outWidth; x++) {
							double g = gradient[mapIndex(b, o, y, x, outChannels, outHeight, outWidth)];
							for (int k = 0; k < convChannels; k++) {
								for (int i = 0; i < kernel; i++) {
									for (int j = 0; j < kernel; j++) {
										int yy = y + i - pad;
										int xx = x + j - pad;
										if (yy >= 0 && yy < outHeight && xx >= 0 && xx < outWidth) {
											out[mapIndex(b, k, yy, xx, convChannels, outHeight, outWidth)] +=
													g * weight[weightIndex(o, k, i, j)];
										}
									}
								}
							}
						}
					}
				}
			}
			return out;
		}

		/**
		 * The gradient of the convolution weight: each output gradient times the input value each
		 * kernel element read for it, summed over the batch and every position.
		 *
		 * @param input    the rearranged map the convolution read, flattened
		 * @param gradient the output gradient, flattened
		 * @return the weight gradient, flattened {@code [outChannels, convChannels, kernel, kernel]}
		 */
		double[] weightGradient(double[] input, double[] gradient) {
			int pad = (kernel - 1) / 2;
			double[] out = new double[weight.length];
			for (int b = 0; b < batch; b++) {
				for (int o = 0; o < outChannels; o++) {
					for (int y = 0; y < outHeight; y++) {
						for (int x = 0; x < outWidth; x++) {
							double g = gradient[mapIndex(b, o, y, x, outChannels, outHeight, outWidth)];
							for (int k = 0; k < convChannels; k++) {
								for (int i = 0; i < kernel; i++) {
									for (int j = 0; j < kernel; j++) {
										int yy = y + i - pad;
										int xx = x + j - pad;
										if (yy >= 0 && yy < outHeight && xx >= 0 && xx < outWidth) {
											out[weightIndex(o, k, i, j)] +=
													g * input[mapIndex(b, k, yy, xx, convChannels, outHeight, outWidth)];
										}
									}
								}
							}
						}
					}
				}
			}
			return out;
		}

		/**
		 * The gradient of the convolution bias: the output gradient of each channel summed over the
		 * batch and every position.
		 *
		 * @param gradient the output gradient, flattened
		 * @return the bias gradient
		 */
		double[] biasGradient(double[] gradient) {
			double[] out = new double[outChannels];
			for (int b = 0; b < batch; b++) {
				for (int o = 0; o < outChannels; o++) {
					for (int y = 0; y < outHeight; y++) {
						for (int x = 0; x < outWidth; x++) {
							out[o] += gradient[mapIndex(b, o, y, x, outChannels, outHeight, outWidth)];
						}
					}
				}
			}
			return out;
		}

		/**
		 * The position in the unshuffled map of input channel {@code ch} at {@code (y, x)}.
		 *
		 * @param b  the batch entry
		 * @param ch the input channel
		 * @param y  the input row
		 * @param x  the input column
		 * @return the flat index of the folded value
		 */
		private int unshuffledIndex(int b, int ch, int y, int x) {
			int folded = 4 * ch + 2 * (y % 2) + (x % 2);
			return mapIndex(b, folded, y / 2, x / 2, 4 * channels, height / 2, width / 2);
		}

		/**
		 * The flat index of kernel element {@code (i, j)} of input channel {@code k} for output
		 * channel {@code o}.
		 *
		 * @param o the output channel
		 * @param k the input channel
		 * @param i the kernel row
		 * @param j the kernel column
		 * @return the flat index into the weight
		 */
		private int weightIndex(int o, int k, int i, int j) {
			return ((o * convChannels + k) * kernel + i) * kernel + j;
		}

		/**
		 * The flat index of a value in a row-major {@code [batch, channels, rows, cols]} map.
		 *
		 * @param b        the batch entry
		 * @param ch       the channel
		 * @param y        the row
		 * @param x        the column
		 * @param channels the channels of the map
		 * @param rows     the rows of the map
		 * @param cols     the columns of the map
		 * @return the flat index
		 */
		private static int mapIndex(int b, int ch, int y, int x, int channels, int rows, int cols) {
			return ((b * channels + ch) * rows + y) * cols + x;
		}
	}
}
