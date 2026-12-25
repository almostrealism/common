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
import io.almostrealism.compute.Process;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the per-span parameter form of
 * {@link org.almostrealism.layers.NormalizationLayerFeatures#norm(TraversalPolicy, int, int,
 * PackedCollection, PackedCollection, double, boolean, io.almostrealism.compute.ComputeRequirement...)}:
 * a weight or bias holding fewer values than the normalized run, a divisor of it, applies each
 * value to an equal span of consecutive features, the per-channel affine of a channel-first group
 * norm. Sizes that neither equal nor divide the run, spans that cross a group boundary, and weights
 * and biases of different sizes are rejected.
 */
public class NormSpanParameterTest extends TestSuiteBase implements LayerFeatures {

	/** Channels of the {@code (channels, positions)} run. */
	private static final int CHANNELS = 12;

	/** Positions each channel spans. */
	private static final int POSITIONS = 10;

	/** Normalization groups, dividing the channels. */
	private static final int GROUPS = 4;

	/** The hardware epsilon the norm layers are built with. */
	private static final double EPS = Hardware.getLocalHardware().epsilon();

	/** Absolute tolerance of the comparison. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * With one weight and one bias per channel, every feature of channel {@code c} is the
	 * parameter-free normalization of that feature times {@code weights[c]} plus {@code biases[c]}.
	 * The parameter-free output is computed by the same layer without parameters, so only the
	 * per-span affine is under test here.
	 */
	@Test(timeout = 60000)
	public void perChannelParametersSpanTheirPositions() {
		TraversalPolicy shape = shape(CHANNELS, POSITIONS);
		int size = CHANNELS * POSITIONS;

		PackedCollection in = new PackedCollection(shape).randnFill();
		PackedCollection weights = new PackedCollection(shape(CHANNELS)).randnFill();
		PackedCollection biases = new PackedCollection(shape(CHANNELS)).randnFill();

		double[] plain = run(norm(shape, size, GROUPS, null, null, EPS, false), in, shape);
		double[] affine = run(norm(shape, size, GROUPS, weights, biases, EPS, false), in, shape);

		double[] w = weights.toArray();
		double[] b = biases.toArray();
		Assert.assertEquals(size, affine.length);
		for (int i = 0; i < size; i++) {
			int channel = i / POSITIONS;
			Assert.assertEquals("feature " + i, plain[i] * w[channel] + b[channel], affine[i], TOLERANCE);
		}
	}

	/**
	 * A parameter whose size neither equals nor divides the normalized run is rejected rather than
	 * broadcast over features it does not line up with, for the weights and for the biases.
	 */
	@Test(timeout = 60000)
	public void parametersThatDoNotDivideTheRunAreRejected() {
		TraversalPolicy shape = shape(CHANNELS, POSITIONS);
		int size = CHANNELS * POSITIONS;

		Assert.assertThrows(IllegalArgumentException.class, () ->
				norm(shape, size, GROUPS, new PackedCollection(shape(7)), null, EPS, false));
		Assert.assertThrows(IllegalArgumentException.class, () ->
				norm(shape, size, GROUPS, null, new PackedCollection(shape(size + 1)), EPS, false));
	}

	/**
	 * A parameter that divides the run but not the groups (two values for four groups, so each span
	 * would cover two groups) is rejected, as is a bias holding another number of values than the
	 * weight, both through the explicit-size form and through the form that derives the run from the
	 * weights: a checkpoint's truncated bias must not be stretched over the features.
	 */
	@Test(timeout = 60000)
	public void mismatchedParametersAreRejected() {
		TraversalPolicy shape = shape(CHANNELS, POSITIONS);
		int size = CHANNELS * POSITIONS;

		Assert.assertThrows(IllegalArgumentException.class, () ->
				norm(shape, size, GROUPS, new PackedCollection(shape(2)), null, EPS, false));
		Assert.assertThrows(IllegalArgumentException.class, () ->
				norm(shape, size, GROUPS, new PackedCollection(shape(CHANNELS)),
						new PackedCollection(shape(GROUPS)), EPS, false));
		Assert.assertThrows(IllegalArgumentException.class, () ->
				norm(shape, GROUPS, new PackedCollection(shape(size)),
						new PackedCollection(shape(CHANNELS)), false));
	}

	/**
	 * Runs one forward pass of {@code layer} over {@code in}.
	 *
	 * @param layer the layer
	 * @param in    the input
	 * @param shape the output shape
	 * @return the output values
	 */
	private double[] run(CellularLayer layer, PackedCollection in, TraversalPolicy shape) {
		PackedCollection out = new PackedCollection(shape);
		layer.andThen(out);
		Process.optimized(layer.forward(cp(in))).get().run();
		return out.toArray();
	}
}
