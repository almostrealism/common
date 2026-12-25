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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Pins the linear attention of {@code /pdsl/linear_attention.pdsl}, which
 * {@link AttentionFeatures#linearAttention(int, int, int, int, int, int, int)} builds, against two
 * references that do not depend on the asset:
 * <ul>
 *   <li>{@link HostReference}, the arithmetic of linear attention written out in plain double
 *       precision on the host: the 1x1 projections, the two softmax normalizations, the context
 *       product, its read-out by the queries and the normalization of each run of the map; and</li>
 *   <li>the Java {@link SequentialBlock} assembly that preceded the asset, reconstructed in
 *       {@link #javaAssembly} from the same primitives (the reshape and enumeration that split the
 *       projection, {@link SequentialBlock#split split}, the context composition,
 *       {@link #similarity similarity}, the convolutions and the normalization) with the weights given
 *       explicitly where the original created random ones.</li>
 * </ul>
 *
 * <p>The replaced assembly had two defects, which the asset and its loader correct, and the
 * reconstruction can build either form so that both the old behaviour and the corrected one stay
 * pinned:</p>
 * <ol>
 *   <li>It normalized each head's queries with one softmax over all of their features and positions
 *       together (it flattened the {@code [dim_head, positions]} block of a head into one axis before
 *       the softmax). Linear attention normalizes each position's query over its {@code dim_head}
 *       features, so that every position reads a convex mix of the context; with the joint softmax the
 *       positions compete for one unit of mass and a position whose query logits are small reads almost
 *       nothing. {@link #linearAttentionNormalizesEachQueryOverItsFeatures} demonstrates it.</li>
 *   <li>Its final normalization was sized from the whole input shape, batch axis included, so the
 *       samples of a batch were normalized together and each sample's output depended on the others.
 *       {@link #linearAttentionNormalizesEachSampleOnItsOwn} demonstrates it.</li>
 * </ol>
 *
 * <p>Every configuration has more than one head, a head size, a number of positions, a channel count
 * and a hidden width that all differ, and a map whose height and width differ, so an exchanged axis
 * or a mix-up between heads shows. The parity configurations have a batch of two.</p>
 */
public class LinearAttentionAssetTest extends TestSuiteBase implements AttentionFeatures, ModelTestFeatures {

	/** Classpath location of the asset under test. */
	private static final String ASSET = "/pdsl/linear_attention.pdsl";

	/** The asset's layer. */
	private static final String LAYER = "linear_attention";

	/** The normalization epsilon bound by the tests that give the weights explicitly. */
	private static final double EPSILON = 1e-5;

	/**
	 * Tolerance between the asset and the Java assembly (see {@link #assertClose}). Both run
	 * single-precision kernels on the same values, summed in different orders, and the output is
	 * normalized to unit scale.
	 */
	private static final double ASSEMBLY_TOLERANCE = 1e-5;

	/** Tolerance between a single-precision block and the double-precision host reference. */
	private static final double HOST_TOLERANCE = 1e-4;

	/**
	 * Tolerance between an analytic input gradient and its finite-difference estimate: a
	 * fourth-order difference with a step of 1e-2 over single-precision forward passes.
	 */
	private static final double DIFFERENCE_TOLERANCE = 2e-3;

	/**
	 * The layer of the asset reproduces the host reference of linear attention with each query
	 * normalized over its features and each sample normalized on its own, for a batch of two.
	 */
	@Test(timeout = 300000)
	public void assetMatchesHostReference() {
		Configuration config = new Configuration(2, false, 11L);
		double[] expected = new HostReference(config, false).forward(config.input().toArray());
		assertClose("asset vs host reference", expected, forward(asset(config), config), HOST_TOLERANCE);
	}

	/**
	 * The layer of the asset and the Java assembly it replaced, with the assembly's query
	 * normalization corrected, produce the same output for the same weights and input: every other
	 * stage of the asset computes what the assembly computed.
	 */
	@Test(timeout = 300000)
	public void assetMatchesJavaAssembly() {
		Configuration config = new Configuration(2, false, 13L);
		assertClose("asset vs java assembly", forward(javaAssembly(config, false), config),
				forward(asset(config), config), ASSEMBLY_TOLERANCE);
	}

	/**
	 * The Java assembly exactly as it was replaced — queries normalized jointly over features and
	 * positions, and a normalization whose run spans the whole batch — matches the host reference
	 * configured the same way, so the old behaviour stays pinned and the host reference is shown to
	 * model the assembly it stands in for.
	 */
	@Test(timeout = 300000)
	public void javaAssemblyMatchesHostReference() {
		Configuration config = new Configuration(2, true, 17L);
		double[] expected = new HostReference(config, true).forward(config.input().toArray());
		assertClose("java assembly vs host reference", expected,
				forward(javaAssembly(config, true), config), HOST_TOLERANCE);
	}

	/**
	 * One backward pass through the layer of the asset delivers the same input gradient and the same
	 * gradients of both convolutions and of the normalization's scale and shift as the corrected Java
	 * assembly, and the input gradient agrees with a finite-difference estimate of the asset's own
	 * forward pass.
	 */
	@Test(timeout = 600000)
	public void gradientsMatchJavaAssemblyAndFiniteDifferences() {
		Configuration config = new Configuration(2, false, 19L);
		Map<Integer, List<double[]>> java = new HashMap<>();
		Map<Integer, List<double[]>> asset = new HashMap<>();
		double[] javaInput = gradients(javaAssembly(config, false), config, java);
		double[] assetInput = gradients(asset(config), config, asset);

		assertClose("input gradient, asset vs java assembly", javaInput, assetInput, ASSEMBLY_TOLERANCE);
		Assert.assertEquals("weights with gradients", java.keySet(), asset.keySet());
		Assert.assertEquals("weights with gradients", 4, asset.size());
		for (Map.Entry<Integer, List<double[]>> weights : asset.entrySet()) {
			List<double[]> expected = java.get(weights.getKey());
			Assert.assertEquals("weights of " + weights.getKey() + " values", expected.size(), weights.getValue().size());
			for (int i = 0; i < expected.size(); i++) {
				assertClose("gradient " + i + " of the weights of " + weights.getKey() + " values",
						expected.get(i), weights.getValue().get(i), ASSEMBLY_TOLERANCE);
			}
		}

		PackedCollection input = config.input();
		double[] outputGradient = config.outputGradient().toArray();
		Model model = new Model(config.inputShape());
		model.add(asset(config));
		try (CompiledModel compiled = model.compile(false)) {
			double[] estimate = extrapolatedDifferences(input, 1e-2,
					() -> dot(outputGradient, compiled.forward(input).toArray()));
			assertClose("input gradient, asset vs finite differences", estimate, assetInput, DIFFERENCE_TOLERANCE);
		}
	}

	/**
	 * {@link AttentionFeatures#linearAttention(int, int, int, int, int, int, int)} builds a block
	 * whose output is the host reference computed from the weights the block holds, with every
	 * position's query normalized over its {@code dim_head} features; its convolutions are randomly
	 * initialized and its normalization starts as the identity scale and a zero shift.
	 *
	 * <p>This fails against the Java assembly the asset replaced, which normalized each head's
	 * queries over all of their features and positions at once. The batch is one, so the other
	 * defect, a normalization spanning the batch, does not contribute.</p>
	 */
	@Test(timeout = 300000)
	public void linearAttentionNormalizesEachQueryOverItsFeatures() {
		Configuration config = new Configuration(1, false, 0L);
		List<Producer<PackedCollection>> recorded = new ArrayList<>();
		Model model = new Model(config.inputShape(), (name, weights, gradient) -> {
			recorded.add(weights);
			return new OperationList(name + " (unchanged)");
		});
		model.add(linearAttention(config.batch, config.channels, config.heads, config.dimHead,
				config.channels, config.height, config.width));

		try (CompiledModel compiled = model.compile(true)) {
			PackedCollection input = config.input();
			double[] actual = compiled.forward(input).toArray();

			List<PackedCollection> weights = new ArrayList<>();
			recorded.forEach(weight -> weights.add(weight.evaluate()));
			PackedCollection toQkv = weightOfSize(weights, 3 * config.hidden() * config.channels);
			PackedCollection toOut = weightOfSize(weights, config.channels * config.hidden());
			PackedCollection toOutBias = weightOfSize(weights, config.channels);
			Assert.assertTrue("to_qkv is initialized", toQkv.doubleStream().anyMatch(value -> value != 0.0));
			Assert.assertTrue("to_out is initialized", toOut.doubleStream().anyMatch(value -> value != 0.0));

			int run = config.channels * config.height * config.width;
			List<PackedCollection> norm = weightsOfSize(weights, run);
			Assert.assertEquals("normalization scale and shift", 2, norm.size());
			Assert.assertEquals("normalization scale of ones", 1,
					norm.stream().filter(w -> w.doubleStream().allMatch(value -> value == 1.0)).count());
			Assert.assertEquals("normalization shift of zeros", 1,
					norm.stream().filter(w -> w.doubleStream().allMatch(value -> value == 0.0)).count());

			HostReference host = new HostReference(config, toQkv, toOut, toOutBias,
					new double[run], Hardware.getLocalHardware().epsilon(), false);
			assertClose("linearAttention vs host reference", host.forward(input.toArray()), actual, HOST_TOLERANCE);
		}
	}

	/**
	 * {@link AttentionFeatures#linearAttention(int, int, int, int, int, int, int)} initializes its
	 * weights in the block's {@link Block#setup() setup}, as the layers that create their own weights
	 * do, rather than while the block is built. Resetting the compiled model runs the setup again, so
	 * it draws new projections and restores the normalization scale of ones; when the block drew its
	 * weights while it was built, the setup did not touch them and a reset left them as they were.
	 */
	@Test(timeout = 300000)
	public void linearAttentionInitializesWeightsInSetup() {
		Configuration config = new Configuration(1, false, 0L);
		List<Producer<PackedCollection>> recorded = new ArrayList<>();
		Model model = new Model(config.inputShape(), (name, weights, gradient) -> {
			recorded.add(weights);
			return new OperationList(name + " (unchanged)");
		});
		model.add(linearAttention(config.batch, config.channels, config.heads, config.dimHead,
				config.channels, config.height, config.width));

		try (CompiledModel compiled = model.compile(true)) {
			List<PackedCollection> weights = new ArrayList<>();
			recorded.forEach(weight -> weights.add(weight.evaluate()));
			PackedCollection toQkv = weightOfSize(weights, 3 * config.hidden() * config.channels);
			List<PackedCollection> norm = weightsOfSize(weights, config.channels * config.height * config.width);
			double[] first = toQkv.toArray();
			Assert.assertTrue("setup draws to_qkv", Arrays.stream(first).anyMatch(value -> value != 0.0));

			norm.forEach(w -> w.setMem(0, 5.0));
			compiled.reset();

			Assert.assertFalse("a reset redraws to_qkv", Arrays.equals(first, toQkv.toArray()));
			Assert.assertEquals("a reset restores the normalization scale of ones", 1,
					norm.stream().filter(w -> w.doubleStream().allMatch(value -> value == 1.0)).count());
			Assert.assertEquals("a reset restores the normalization shift of zeros", 1,
					norm.stream().filter(w -> w.doubleStream().allMatch(value -> value == 0.0)).count());
		}
	}

	/**
	 * A block built by {@link AttentionFeatures#linearAttention(int)} for a batch of two normalizes
	 * each sample on its own: changing the second sample changes the second output and leaves the
	 * first exactly as it was. Both inputs run through the same compiled model, one after the other.
	 *
	 * <p>This fails against the Java assembly the asset replaced, whose normalization was sized from
	 * the whole input shape and so averaged over both samples together.</p>
	 */
	@Test(timeout = 300000)
	public void linearAttentionNormalizesEachSampleOnItsOwn() {
		int channels = 4;
		TraversalPolicy shape = shape(2, channels, 2, 5);
		int sample = shape.getTotalSize() / 2;

		Model model = new Model(shape);
		model.add(linearAttention(channels));
		try (CompiledModel compiled = model.compile(false)) {
			CollectionProducer index = integers(0, shape.getTotalSize());
			PackedCollection first = sin(index.multiply(0.37).add(0.5)).reshape(shape).evaluate();
			PackedCollection second = sin(index.multiply(0.37).add(0.5))
					.add(floor(index.divide(sample)).multiply(0.75))
					.reshape(shape).evaluate();

			double[] a = compiled.forward(first).toArray();
			double[] b = compiled.forward(second).toArray();

			double secondChange = 0.0;
			for (int i = 0; i < sample; i++) {
				Assert.assertEquals("first sample, element " + i, a[i], b[i], 1e-6);
				secondChange = Math.max(secondChange, Math.abs(a[sample + i] - b[sample + i]));
			}
			Assert.assertTrue("the second sample's output follows its input, changed by " + secondChange,
					secondChange > 1e-3);
		}
	}

	/**
	 * {@link AttentionFeatures#linearAttention(int, int, int, int, int, int, int)} rejects a map
	 * whose channel count is not {@code dim}, as the assembly it replaced did: the attention maps the
	 * input back onto its own channels for the residual connection that surrounds it.
	 */
	@Test(timeout = 120000)
	public void linearAttentionRejectsChannelsOtherThanDim() {
		assertRejected("dim 4 over 3 channels", () -> linearAttention(1, 4, 2, 3, 3, 2, 5));
		assertRejected("dim 1 over 3 channels", () -> linearAttention(1, 1, 2, 3, 3, 2, 5));
	}

	/**
	 * Builds the layer of the asset for the configuration, binding its dimensions and weights.
	 *
	 * @param config the configuration
	 * @return the layer
	 */
	private Block asset(Configuration config) {
		Map<String, Object> args = new HashMap<>();
		args.put("batch", config.batch);
		args.put("heads", config.heads);
		args.put("dim_head", config.dimHead);
		args.put("height", config.height);
		args.put("width", config.width);
		args.put("to_qkv", config.toQkv);
		args.put("to_out", config.toOut);
		args.put("to_out_bias", config.toOutBias);
		args.put("norm_weight", config.normWeight);
		args.put("norm_bias", config.normBias);
		args.put("epsilon", EPSILON);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(ASSET), LAYER, config.inputShape(), args);
	}

	/**
	 * Reconstructs the Java assembly that {@code AttentionFeatures.linearAttention} built before the
	 * asset: a 1x1 convolution, a reshape and enumeration that put the query, key and value thirds of
	 * every sample on a leading axis, a split of that axis (the keys staying on the main path), the
	 * softmax of the keys, the context of the keys and values, its {@link #similarity similarity} with
	 * the queries, a reshape back to the map, a second 1x1 convolution and the normalization. The
	 * convolutions and the normalization are given the configuration's weights where the original
	 * created random ones, and the normalization averages over runs of as many elements as it has
	 * weights.
	 *
	 * @param config       the configuration
	 * @param jointQueries {@code true} to normalize each head's queries over all of their features
	 *                     and positions at once, as the replaced assembly did; {@code false} to
	 *                     normalize each position's query over its features
	 * @return the reference block
	 */
	private Block javaAssembly(Configuration config, boolean jointQueries) {
		int batch = config.batch;
		int heads = config.heads;
		int dimHead = config.dimHead;
		int hidden = config.hidden();
		int size = config.positions();
		double scale = 1.0 / Math.sqrt(dimHead);

		SequentialBlock attention = new SequentialBlock(config.inputShape());
		attention.add(convolution2d(config.inputShape(), config.toQkv, null, 1, 0));
		attention
				.reshape(batch, 3, hidden * size)
				.enumerate(shape(batch, 1, hidden * size))
				.reshape(3, batch, heads, dimHead, size);

		List<Block> qkv = attention.split(shape(batch, heads, dimHead, size), 1);
		Block q = jointQueries
				? qkv.get(0)
						.reshape(batch, heads, dimHead * size)
						.andThen(softmax(true))
						.andThen(scale(scale))
						.reshape(batch, heads, dimHead, size)
				: qkv.get(0)
						.permute(0, 1, 3, 2)
						.andThen(softmax(true))
						.andThen(scale(scale))
						.permute(0, 1, 3, 2);
		Block v = qkv.get(2);

		attention.add(softmax(true));
		attention.add(keyValueContext(v, batch, heads, dimHead));
		attention.add(similarity(q, heads, dimHead, size));
		attention.reshape(batch, hidden, config.height, config.width);
		attention.add(convolution2d(attention.getOutputShape(), config.toOut, config.toOutBias, 1, 0));
		attention.add(norm(config.normWeight, config.normBias, EPSILON));
		return attention;
	}

	/**
	 * The context stage of the replaced assembly: the product of the keys on the main path with the
	 * values of {@code v}, summed over the positions, {@code context[b, h, d, e] = sum over n of
	 * k[b, h, d, n] v[b, h, e, n]}.
	 *
	 * @param v       the values, {@code [batch, heads, dimHead, positions]}
	 * @param batch   the batch size
	 * @param heads   the number of heads
	 * @param dimHead the features per head
	 * @return the context layer factory
	 */
	private Function<TraversalPolicy, CellularLayer> keyValueContext(Block v, int batch, int heads,
																	 int dimHead) {
		TraversalPolicy outputShape = shape(batch, heads, dimHead, dimHead);
		return compose("context", v, outputShape, (a, b) -> {
			CollectionProducer pa = c(a).traverse(3).repeat(dimHead);
			CollectionProducer pb = c(b).traverse(2).repeat(dimHead);
			return multiply(pa, pb).sum(4).reshape(outputShape);
		});
	}

	/**
	 * Compiles {@code block} for inference inside a {@link Model} of the configuration's input shape
	 * and runs one forward pass over the configuration's input.
	 *
	 * @param block  the block
	 * @param config the configuration
	 * @return the output, flattened
	 */
	private double[] forward(Block block, Configuration config) {
		Model model = new Model(config.inputShape());
		model.add(block);
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(config.input()).toArray();
		}
	}

	/**
	 * Runs {@code block} forward and backward once, recording the gradient that reaches its input and
	 * the gradient of every weight, grouped by the weight's number of values in the order the model
	 * wired them.
	 *
	 * @param block   the block
	 * @param config  the configuration, whose output gradient is propagated back
	 * @param weights receives the weight gradients, keyed by number of values
	 * @return the input gradient, flattened
	 */
	private double[] gradients(Block block, Configuration config, Map<Integer, List<double[]>> weights) {
		List<PackedCollection> recorded = new ArrayList<>();
		Model model = new Model(config.inputShape(), gradientRecorder(recorded));
		model.add(block);
		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(config.input());
			double[] input = compiled.backward(config.outputGradient()).doubleStream().toArray();
			for (PackedCollection gradient : recorded) {
				weights.computeIfAbsent(gradient.getShape().getTotalSize(), size -> new ArrayList<>())
						.add(gradient.doubleStream().toArray());
			}
			return input;
		}
	}

	/**
	 * Returns the one weight with the given number of values.
	 *
	 * @param weights the weights a model wired an update for
	 * @param size    the number of values
	 * @return the weight
	 */
	private static PackedCollection weightOfSize(List<PackedCollection> weights, int size) {
		List<PackedCollection> matches = weightsOfSize(weights, size);
		Assert.assertEquals("weights of " + size + " values", 1, matches.size());
		return matches.get(0);
	}

	/**
	 * Returns the weights with the given number of values.
	 *
	 * @param weights the weights a model wired an update for
	 * @param size    the number of values
	 * @return the matching weights
	 */
	private static List<PackedCollection> weightsOfSize(List<PackedCollection> weights, int size) {
		return weights.stream().filter(weight -> weight.getShape().getTotalSize() == size).toList();
	}

	/**
	 * Asserts that building a block fails with an {@link IllegalArgumentException}.
	 *
	 * @param label identifies the build in messages
	 * @param build builds the block
	 */
	private void assertRejected(String label, Supplier<Block> build) {
		Block block;
		try {
			block = build.get();
		} catch (IllegalArgumentException rejection) {
			log(label + " rejected: " + rejection.getMessage());
			return;
		}

		Assert.fail(label + " was accepted, building a block with output shape " + block.getOutputShape());
	}

	/**
	 * Returns the dot product of two vectors.
	 *
	 * @param a the first vector
	 * @param b the second vector
	 * @return the dot product
	 */
	private static double dot(double[] a, double[] b) {
		double sum = 0.0;
		for (int i = 0; i < a.length; i++) {
			sum += a[i] * b[i];
		}
		return sum;
	}

	/**
	 * Logs and compares two vectors element-wise. The tolerance is absolute for an expected value of
	 * magnitude up to one and relative to the expected value above that, so a weight gradient summed
	 * over every position of the batch is held to the same number of significant digits as an output.
	 *
	 * @param label     identifies the comparison in messages
	 * @param expected  the expected values
	 * @param actual    the values
	 * @param tolerance the tolerance
	 */
	private void assertClose(String label, double[] expected, double[] actual, double tolerance) {
		double largest = 0.0;
		for (int i = 0; i < Math.min(expected.length, actual.length); i++) {
			largest = Math.max(largest, Math.abs(expected[i] - actual[i]));
		}
		log(label + ": " + actual.length + " values, largest difference " + largest);

		Assert.assertEquals(label + " length", expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals(label + " element " + i, expected[i], actual[i],
					tolerance * Math.max(1.0, Math.abs(expected[i])));
		}
	}

	/**
	 * One linear attention configuration: two heads of three features (six hidden channels) over a
	 * four-channel map of two rows and five columns (ten positions), with a deterministic input,
	 * output gradient and weights.
	 */
	private final class Configuration {
		/** Batch size of the map. */
		private final int batch;
		/** Channels of the map, which the attention maps back onto. */
		private final int channels = 4;
		/** Number of attention heads. */
		private final int heads = 2;
		/** Features per head. */
		private final int dimHead = 3;
		/** Height of the map. */
		private final int height = 2;
		/** Width of the map. */
		private final int width = 5;
		/** The query, key and value projection, {@code [3 * hidden, channels, 1, 1]}. */
		private final PackedCollection toQkv;
		/** The output projection, {@code [channels, hidden, 1, 1]}. */
		private final PackedCollection toOut;
		/** The output projection's bias, {@code [channels]}. */
		private final PackedCollection toOutBias;
		/** The normalization's scale, one per element of the run it averages over. */
		private final PackedCollection normWeight;
		/** The normalization's shift, one per element of the run it averages over. */
		private final PackedCollection normBias;

		/**
		 * Creates a configuration and draws its weights.
		 *
		 * @param batch      batch size
		 * @param batchWide  {@code true} to size the normalization's scale and shift to the whole
		 *                   batch, as the replaced assembly did, so that it averages over every sample
		 *                   together; {@code false} to size them to one sample
		 * @param seed       seed of the weights
		 */
		Configuration(int batch, boolean batchWide, long seed) {
			this.batch = batch;
			int run = (batchWide ? batch : 1) * channels * height * width;

			Random random = new Random(seed);
			this.toQkv = uniform(random, -0.5, 0.5, shape(3 * hidden(), channels, 1, 1));
			this.toOut = uniform(random, -0.5, 0.5, shape(channels, hidden(), 1, 1));
			this.toOutBias = uniform(random, -0.2, 0.2, shape(channels));
			this.normWeight = uniform(random, 0.5, 1.5, shape(run));
			this.normBias = uniform(random, -0.2, 0.2, shape(run));
		}

		/** Returns the hidden width, {@code heads * dimHead}. */
		int hidden() {
			return heads * dimHead;
		}

		/** Returns the number of positions, {@code height * width}. */
		int positions() {
			return height * width;
		}

		/** Returns the input shape {@code [batch, channels, height, width]}. */
		TraversalPolicy inputShape() {
			return shape(batch, channels, height, width);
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
			int size = inputShape().getTotalSize();
			return cos(integers(0, size).multiply(0.29).add(0.1)).reshape(inputShape()).evaluate();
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
	 * The arithmetic of linear attention in plain double precision, an oracle for one forward pass
	 * independent of the framework layers and of the asset. For each sample and head, with the
	 * projected queries {@code q}, keys {@code k} and values {@code v} each {@code [dimHead, positions]}:
	 * the keys are a softmax over the positions of each feature, the queries a softmax over the
	 * features of each position (or, for the replaced assembly, one softmax over the whole block)
	 * divided by {@code sqrt(dimHead)}, the context is {@code k vᵀ} and the attended values are
	 * {@code contextᵀ q}. The heads are joined, projected back to the channels with a bias, and every
	 * run of as many values as the normalization has weights is shifted to zero mean, divided by its
	 * standard deviation (the biased estimate, with {@code epsilon} added to the variance) and given
	 * its scale and shift.
	 */
	private static final class HostReference {
		/** Batch size of the map. */
		private final int batch;
		/** Channels of the map. */
		private final int channels;
		/** Number of heads. */
		private final int heads;
		/** Features per head. */
		private final int dimHead;
		/** Number of positions. */
		private final int positions;
		/** The query, key and value projection, flattened {@code [3 * hidden, channels]}. */
		private final double[] toQkv;
		/** The output projection, flattened {@code [channels, hidden]}. */
		private final double[] toOut;
		/** The output projection's bias. */
		private final double[] toOutBias;
		/** The normalization's scale. */
		private final double[] normWeight;
		/** The normalization's shift. */
		private final double[] normBias;
		/** The normalization's epsilon. */
		private final double epsilon;
		/** Whether each head's queries are normalized jointly over features and positions. */
		private final boolean jointQueries;

		/**
		 * Creates an oracle for a configuration with its own weights and the tests' epsilon.
		 *
		 * @param config       the configuration
		 * @param jointQueries whether to normalize each head's queries jointly
		 */
		HostReference(Configuration config, boolean jointQueries) {
			this(config, config.toQkv, config.toOut, config.toOutBias, config.normWeight.toArray(),
					config.normBias.toArray(), EPSILON, jointQueries);
		}

		/**
		 * Creates an oracle for the dimensions of a configuration with the given projections, a
		 * normalization scale of ones and the given shift and epsilon.
		 *
		 * @param config       the configuration whose dimensions to use
		 * @param toQkv        the query, key and value projection
		 * @param toOut        the output projection
		 * @param toOutBias    the output projection's bias
		 * @param normBias     the normalization's shift; the scale is one throughout
		 * @param epsilon      the normalization's epsilon
		 * @param jointQueries whether to normalize each head's queries jointly
		 */
		HostReference(Configuration config, PackedCollection toQkv, PackedCollection toOut,
					  PackedCollection toOutBias, double[] normBias, double epsilon, boolean jointQueries) {
			this(config, toQkv, toOut, toOutBias, ones(normBias.length), normBias, epsilon, jointQueries);
		}

		/**
		 * Creates an oracle for the dimensions of a configuration with the given weights.
		 *
		 * @param config       the configuration whose dimensions to use
		 * @param toQkv        the query, key and value projection
		 * @param toOut        the output projection
		 * @param toOutBias    the output projection's bias
		 * @param normWeight   the normalization's scale
		 * @param normBias     the normalization's shift
		 * @param epsilon      the normalization's epsilon
		 * @param jointQueries whether to normalize each head's queries jointly
		 */
		private HostReference(Configuration config, PackedCollection toQkv, PackedCollection toOut,
							  PackedCollection toOutBias, double[] normWeight, double[] normBias,
							  double epsilon, boolean jointQueries) {
			this.batch = config.batch;
			this.channels = config.channels;
			this.heads = config.heads;
			this.dimHead = config.dimHead;
			this.positions = config.positions();
			this.toQkv = toQkv.toArray();
			this.toOut = toOut.toArray();
			this.toOutBias = toOutBias.toArray();
			this.normWeight = normWeight;
			this.normBias = normBias;
			this.epsilon = epsilon;
			this.jointQueries = jointQueries;
		}

		/**
		 * Computes the output of linear attention for a map.
		 *
		 * @param input the {@code [batch, channels, height, width]} map, flattened
		 * @return the output, flattened like the input
		 */
		double[] forward(double[] input) {
			int hidden = heads * dimHead;
			double[] projected = new double[batch * channels * positions];

			for (int b = 0; b < batch; b++) {
				double[][] qkv = new double[3 * hidden][positions];
				for (int o = 0; o < 3 * hidden; o++) {
					for (int n = 0; n < positions; n++) {
						for (int c = 0; c < channels; c++) {
							qkv[o][n] += toQkv[o * channels + c] * input[(b * channels + c) * positions + n];
						}
					}
				}

				double[][] attended = new double[hidden][positions];
				for (int h = 0; h < heads; h++) {
					double[][] queries = queries(rows(qkv, h * dimHead));
					double[][] keys = softmaxOverPositions(rows(qkv, hidden + h * dimHead));
					double[][] values = rows(qkv, 2 * hidden + h * dimHead);

					for (int e = 0; e < dimHead; e++) {
						for (int n = 0; n < positions; n++) {
							for (int d = 0; d < dimHead; d++) {
								double context = 0.0;
								for (int m = 0; m < positions; m++) {
									context += keys[d][m] * values[e][m];
								}
								attended[h * dimHead + e][n] += context * queries[d][n];
							}
						}
					}
				}

				for (int c = 0; c < channels; c++) {
					for (int n = 0; n < positions; n++) {
						double value = toOutBias[c];
						for (int j = 0; j < hidden; j++) {
							value += toOut[c * hidden + j] * attended[j][n];
						}
						projected[(b * channels + c) * positions + n] = value;
					}
				}
			}

			return normalize(projected);
		}

		/**
		 * Normalizes the queries of one head and divides them by {@code sqrt(dimHead)}.
		 *
		 * @param q the head's queries, {@code [dimHead, positions]}
		 * @return the normalized queries
		 */
		private double[][] queries(double[][] q) {
			double scale = 1.0 / Math.sqrt(dimHead);
			double[][] result = new double[dimHead][positions];
			if (jointQueries) {
				double max = Double.NEGATIVE_INFINITY;
				for (double[] row : q) {
					for (double value : row) max = Math.max(max, value);
				}
				double sum = 0.0;
				for (double[] row : q) {
					for (double value : row) sum += Math.exp(value - max);
				}
				for (int d = 0; d < dimHead; d++) {
					for (int n = 0; n < positions; n++) {
						result[d][n] = Math.exp(q[d][n] - max) / sum * scale;
					}
				}
			} else {
				for (int n = 0; n < positions; n++) {
					double max = Double.NEGATIVE_INFINITY;
					for (int d = 0; d < dimHead; d++) max = Math.max(max, q[d][n]);
					double sum = 0.0;
					for (int d = 0; d < dimHead; d++) sum += Math.exp(q[d][n] - max);
					for (int d = 0; d < dimHead; d++) {
						result[d][n] = Math.exp(q[d][n] - max) / sum * scale;
					}
				}
			}
			return result;
		}

		/**
		 * Normalizes each feature of one head's keys over the positions.
		 *
		 * @param k the head's keys, {@code [dimHead, positions]}
		 * @return the normalized keys
		 */
		private double[][] softmaxOverPositions(double[][] k) {
			double[][] result = new double[dimHead][positions];
			for (int d = 0; d < dimHead; d++) {
				double max = Double.NEGATIVE_INFINITY;
				for (int n = 0; n < positions; n++) max = Math.max(max, k[d][n]);
				double sum = 0.0;
				for (int n = 0; n < positions; n++) sum += Math.exp(k[d][n] - max);
				for (int n = 0; n < positions; n++) result[d][n] = Math.exp(k[d][n] - max) / sum;
			}
			return result;
		}

		/**
		 * Normalizes every run of as many values as the normalization has weights.
		 *
		 * @param values the values, flattened
		 * @return the normalized values
		 */
		private double[] normalize(double[] values) {
			int run = normWeight.length;
			double[] result = new double[values.length];
			for (int start = 0; start < values.length; start += run) {
				double mean = 0.0;
				for (int i = 0; i < run; i++) mean += values[start + i];
				mean /= run;
				double variance = 0.0;
				for (int i = 0; i < run; i++) variance += Math.pow(values[start + i] - mean, 2);
				variance /= run;
				double deviation = Math.sqrt(variance + epsilon);
				for (int i = 0; i < run; i++) {
					result[start + i] = (values[start + i] - mean) / deviation * normWeight[i] + normBias[i];
				}
			}
			return result;
		}

		/**
		 * Returns {@link #dimHead} consecutive rows of the projection.
		 *
		 * @param qkv   the projection of one sample, {@code [3 * hidden, positions]}
		 * @param first the first row
		 * @return the rows
		 */
		private double[][] rows(double[][] qkv, int first) {
			double[][] result = new double[dimHead][];
			for (int d = 0; d < dimHead; d++) {
				result[d] = qkv[first + d];
			}
			return result;
		}

		/**
		 * Returns a vector of ones.
		 *
		 * @param length the length
		 * @return the vector
		 */
		private static double[] ones(int length) {
			double[] result = new double[length];
			Arrays.fill(result, 1.0);
			return result;
		}
	}
}
