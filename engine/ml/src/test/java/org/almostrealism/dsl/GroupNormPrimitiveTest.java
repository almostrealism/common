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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.GradientRecorder;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.function.DoubleSupplier;

/**
 * Standalone tests of the {@code group_norm} built-in and the channel-first group normalization it
 * lowers to ({@code NormalizationLayerFeatures.norm} with per-channel parameters), PyTorch's {@code GroupNorm}: the channels
 * of a {@code [batch, channels, ...]} input are split into consecutive groups, every group of every
 * batch entry is normalized over its channels and positions, and each channel is then scaled and
 * shifted by its own parameter. Each case builds the {@code normalize_groups} layer of
 * {@code /pdsl/test_group_norm_primitives.pdsl}, compiles it and compares its output against the
 * formula evaluated on the host; the rejection cases check the argument contract, and the last case
 * checks that the parameters and the input receive their gradients.
 */
public class GroupNormPrimitiveTest extends TestSuiteBase implements ModelTestFeatures {

	/** Classpath location of the primitive fixtures. */
	private static final String FIXTURE = "/pdsl/test_group_norm_primitives.pdsl";

	/** Agreement required with the double-precision host formula. */
	private static final double TOLERANCE = 1e-5;

	/** Epsilon of the normalizations under test. */
	private static final double EPSILON = 1e-5;

	/** Step of the central finite differences. */
	private static final double FINITE_DIFFERENCE_STEP = 1e-2;

	/** Agreement required with the finite differences, relative to the largest gradient compared. */
	private static final double GRADIENT_TOLERANCE = 0.02;

	/**
	 * A four-dimensional map with several groups of several channels and per-channel affine
	 * parameters: the parameters apply per channel across every position, not per position.
	 */
	@Test(timeout = 120000)
	public void groupNormMatchesTheFormula() {
		Random random = new Random(1);
		TraversalPolicy shape = shape(2, 6, 3, 4);
		assertMatchesFormula(shape, 3, gaussian(shape(6), random), gaussian(shape(6), random),
				gaussian(shape, random));
	}

	/** A three-dimensional sequence of channels without affine parameters is only normalized. */
	@Test(timeout = 120000)
	public void groupNormWithoutAffineOnlyNormalizes() {
		Random random = new Random(2);
		TraversalPolicy shape = shape(1, 4, 5);
		assertMatchesFormula(shape, 2, null, null, gaussian(shape, random));
	}

	/** One channel per group normalizes every channel on its own (instance normalization). */
	@Test(timeout = 120000)
	public void groupNormWithAGroupPerChannel() {
		Random random = new Random(3);
		TraversalPolicy shape = shape(1, 3, 2, 2);
		assertMatchesFormula(shape, 3, gaussian(shape(3), random), null, gaussian(shape, random));
	}

	/**
	 * The built-in takes exactly four arguments, and the normalization rejects groups that do not
	 * divide the channels (including zero groups), parameters that do not hold one value per channel,
	 * and an input with no positions after its channels.
	 */
	@Test(timeout = 60000)
	public void groupNormRejectsAnInvalidCall() {
		PackedCollection weights = new PackedCollection(shape(6)).fill(1.0);
		Assert.assertThrows("group_norm() should reject a call without its epsilon", PdslParseException.class,
				() -> build("normalize_groups_without_epsilon", shape(1, 6, 2, 2), 3, weights, null));
		Assert.assertThrows("group_norm() should reject groups that do not divide the channels",
				IllegalArgumentException.class,
				() -> build("normalize_groups", shape(1, 6, 2, 2), 4, weights, null));
		Assert.assertThrows("group_norm() should reject a parameter per position", IllegalArgumentException.class,
				() -> build("normalize_groups", shape(1, 6, 2, 2), 3,
						new PackedCollection(shape(4)).fill(1.0), null));
		Assert.assertThrows("group_norm() should reject zero groups", IllegalArgumentException.class,
				() -> build("normalize_groups", shape(1, 6, 2, 2), 0, weights, null));
		Assert.assertThrows("group_norm() should reject an input without positions after the channels",
				IllegalArgumentException.class, () -> build("normalize_groups", shape(1, 6), 3, weights, null));
	}

	/**
	 * {@code norm} accepts a parameter per feature or per channel, where a channel count must divide
	 * the features and be a multiple of the groups, and rejects any other count and fewer than one group.
	 */
	@Test(timeout = 60000)
	public void normAcceptsOnlyPerFeatureOrPerChannelParameters() {
		TraversalPolicy shape = shape(1, 12);
		PackedCollection perFeature = new PackedCollection(shape(12)).fill(1.0);
		PackedCollection perChannel = new PackedCollection(shape(6)).fill(1.0);
		Assert.assertEquals(12, norm(shape, 12, 3, perFeature, perChannel, EPSILON, false).getOutputShape().getTotalSize());
		Assert.assertEquals(12, norm(shape, 12, 3, null, null, EPSILON, false).getOutputShape().getTotalSize());

		Assert.assertThrows("a count that does not divide the features", IllegalArgumentException.class,
				() -> norm(shape, 12, 3, new PackedCollection(shape(5)), null, EPSILON, false));
		Assert.assertThrows("a channel count that is not a multiple of the groups", IllegalArgumentException.class,
				() -> norm(shape, 12, 3, null, new PackedCollection(shape(4)), EPSILON, false));
		Assert.assertThrows("zero groups", IllegalArgumentException.class,
				() -> norm(shape, 12, 0, perFeature, null, EPSILON, false));
	}

	/**
	 * The weights, the biases and the input receive the gradients that central finite differences
	 * of {@code L = sum(output * G)} imply, for a fixed output gradient {@code G}.
	 */
	@Test(timeout = 300000)
	public void groupNormTrainsItsParameters() {
		Random random = new Random(4);
		TraversalPolicy shape = shape(1, 4, 2, 3);
		assertTrains(shape, 2, gaussian(shape(4), random), null, gaussian(shape, random), gaussian(shape, random));
		assertTrains(shape, 2, null, gaussian(shape(4), random), gaussian(shape, random), gaussian(shape, random));
	}

	/**
	 * Builds the {@code normalize_groups} layer, forwards {@code input} and compares every output
	 * element with the group normalization evaluated on the host.
	 *
	 * @param shape   the input shape {@code [batch, channels, ...]}
	 * @param groups  the number of groups
	 * @param weights the per-channel scale, or {@code null}
	 * @param biases  the per-channel shift, or {@code null}
	 * @param input   the input
	 */
	private void assertMatchesFormula(TraversalPolicy shape, int groups, PackedCollection weights,
									  PackedCollection biases, PackedCollection input) {
		Model model = new Model(shape);
		model.add(normalizeGroups(shape, groups, weights, biases));
		try (CompiledModel compiled = model.compile(false)) {
			double[] actual = compiled.forward(input).doubleStream().toArray();
			double[] expected = hostGroupNorm(shape, groups, EPSILON, input.doubleStream().toArray(),
					weights == null ? null : weights.doubleStream().toArray(),
					biases == null ? null : biases.doubleStream().toArray());

			assertEquals("output size", expected.length, actual.length);
			for (int i = 0; i < expected.length; i++) {
				assertEquals("element " + i, expected[i], actual[i], TOLERANCE);
			}
		}
	}

	/**
	 * The reference group normalization: PyTorch's {@code GroupNorm} on the host.
	 *
	 * @param shape   the input shape {@code [batch, channels, ...]}
	 * @param groups  the number of groups
	 * @param epsilon the value added to each group's variance
	 * @param x       the input values
	 * @param weights the per-channel scale, or {@code null}
	 * @param biases  the per-channel shift, or {@code null}
	 * @return the normalized values
	 */
	public static double[] hostGroupNorm(TraversalPolicy shape, int groups, double epsilon, double[] x,
								  double[] weights, double[] biases) {
		int batch = shape.length(0);
		int channels = shape.length(1);
		int positions = x.length / (batch * channels);
		int groupSize = (channels / groups) * positions;
		double[] out = new double[x.length];
		for (int b = 0; b < batch; b++) {
			for (int g = 0; g < groups; g++) {
				int start = (b * channels + g * (channels / groups)) * positions;
				double mean = 0;
				for (int i = 0; i < groupSize; i++) mean += x[start + i];
				mean /= groupSize;
				double variance = 0;
				for (int i = 0; i < groupSize; i++) variance += (x[start + i] - mean) * (x[start + i] - mean);
				variance /= groupSize;
				for (int i = 0; i < groupSize; i++) {
					int channel = (start + i) / positions % channels;
					double value = (x[start + i] - mean) / Math.sqrt(variance + epsilon);
					if (weights != null) value *= weights[channel];
					if (biases != null) value += biases[channel];
					out[start + i] = value;
				}
			}
		}
		return out;
	}

	/**
	 * Runs one backward pass of the {@code normalize_groups} layer and checks the gradient of the
	 * bound parameter and of the input against central finite differences.
	 *
	 * @param shape          the input shape
	 * @param groups         the number of groups
	 * @param weights        the per-channel scale, or {@code null}
	 * @param biases         the per-channel shift, or {@code null}
	 * @param input          the input
	 * @param outputGradient the gradient of the loss with respect to the output
	 */
	private void assertTrains(TraversalPolicy shape, int groups, PackedCollection weights,
							  PackedCollection biases, PackedCollection input, PackedCollection outputGradient) {
		GradientRecorder recorder = new GradientRecorder();
		Model model = new Model(shape, recorder);
		model.add(normalizeGroups(shape, groups, weights, biases));
		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input);
			double[] inputGradient = compiled.backward(outputGradient).doubleStream().toArray();

			Evaluable<PackedCollection> loss = multiply(cv(shape, 0), cv(shape, 1)).sum().get();
			DoubleSupplier objective = () -> loss.evaluate(compiled.forward(input), outputGradient).toDouble();

			PackedCollection parameter = weights != null ? weights : biases;
			assertGradientMatches(weights != null ? "weights" : "biases",
					centralDifferences(parameter, FINITE_DIFFERENCE_STEP, objective),
					recorder.gradientOfSize(parameter.getShape().getTotalSize()), GRADIENT_TOLERANCE, 0.0);
			assertGradientMatches("input", centralDifferences(input, FINITE_DIFFERENCE_STEP, objective),
					inputGradient, GRADIENT_TOLERANCE, 0.0);
		}
	}

	/**
	 * Builds the {@code normalize_groups} fixture layer.
	 *
	 * @param shape   the input shape
	 * @param groups  the number of groups
	 * @param weights the per-channel scale, or {@code null}
	 * @param biases  the per-channel shift, or {@code null}
	 * @return the layer
	 */
	private Block normalizeGroups(TraversalPolicy shape, int groups,
								  PackedCollection weights, PackedCollection biases) {
		return build("normalize_groups", shape, groups, weights, biases);
	}

	/**
	 * Builds a fixture layer of {@link #FIXTURE}, binding the group count, the parameters and
	 * {@link #EPSILON}.
	 *
	 * @param layer   the fixture layer name
	 * @param shape   the input shape
	 * @param groups  the number of groups
	 * @param weights the per-channel scale, or {@code null}
	 * @param biases  the per-channel shift, or {@code null}
	 * @return the layer
	 */
	private Block build(String layer, TraversalPolicy shape, int groups,
						PackedCollection weights, PackedCollection biases) {
		Map<String, Object> bindings = new HashMap<>();
		bindings.put("groups", groups);
		bindings.put("weights", weights);
		bindings.put("biases", biases);
		bindings.put("epsilon", EPSILON);

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(FIXTURE), layer, shape, bindings);
	}

	/**
	 * Standard Gaussian values drawn from {@code random}.
	 *
	 * @param shape  the shape of the values
	 * @param random the generator
	 * @return the values
	 */
	private PackedCollection gaussian(TraversalPolicy shape, Random random) {
		return new PackedCollection(shape).randnFill(random);
	}
}
