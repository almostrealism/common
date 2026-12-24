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

package org.almostrealism.layers.test;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Random;

/**
 * Tests of the leaky ReLU and exponentiated sigmoid activations, the softplus, and
 * inference-mode batch normalization, each against an independent formulation of the same
 * function computed on the device.
 */
public class LeakyReluExpSigmoidBatchNormTest extends TestSuiteBase implements LayerFeatures, ModelTestFeatures {

	/** The leaky ReLU equals {@code max(x, slope * x)} for a slope below one. */
	@Test(timeout = 120000)
	public void leakyReluIsTheLargerOfTheInputAndItsScaledValue() {
		PackedCollection input = values(3, 40);
		PackedCollection actual = forward(leakyRelu(0.2).apply(shape(3, 40)), input);
		PackedCollection expected = max(cp(input), cp(input).multiply(c(0.2))).evaluate();
		assertEquals(0.0, largestDeviation(expected, actual), 1e-6);
	}

	/** The exponentiated sigmoid equals {@code max * (1 / (1 + exp(-x)))^power + threshold}. */
	@Test(timeout = 120000)
	public void expSigmoidMatchesItsDefinition() {
		PackedCollection input = values(2, 50);
		PackedCollection actual = forward(expSigmoid(2.3, 2.0, 1e-7).apply(shape(2, 50)), input);
		CollectionProducer logistic = c(1.0).divide(exp(cp(input).minus()).add(c(1.0)));
		PackedCollection expected = pow(logistic, c(2.3)).multiply(c(2.0)).add(c(1e-7)).evaluate();
		assertEquals(0.0, largestDeviation(expected, actual), 1e-5);
	}

	/** The overflow-free softplus equals {@code log(1 + exp(x))} where the latter does not overflow. */
	@Test(timeout = 120000)
	public void softplusMatchesItsDefinition() {
		PackedCollection input = values(1, 64);
		PackedCollection actual = softplus(cp(input)).evaluate();
		PackedCollection expected = log(exp(cp(input)).add(c(1.0))).evaluate();
		assertEquals(0.0, largestDeviation(expected, actual), 1e-5);

		PackedCollection large = softplus(c(200.0)).evaluate();
		assertEquals(200.0, large.toDouble(0), 1e-3);
	}

	/**
	 * Batch normalization equals {@code (x - mean[c]) / sqrt(var[c] + eps) * w[c] + b[c]} with the
	 * per-channel values spread over the channel axis of a {@code [batch, channels, length]} input.
	 */
	@Test(timeout = 120000)
	public void batchNormNormalizesEachChannelWithItsStatistics() {
		int batch = 2;
		int channels = 3;
		int length = 5;
		PackedCollection input = values(batch, channels, length);
		PackedCollection weight = PackedCollection.of(1.5, -0.5, 2.0);
		PackedCollection bias = PackedCollection.of(0.1, 0.2, -0.3);
		PackedCollection mean = PackedCollection.of(0.25, -0.75, 0.5);
		PackedCollection var = PackedCollection.of(0.5, 2.0, 1.5);

		PackedCollection actual = forward(batchNorm(weight, bias, mean, var, 1e-5)
				.apply(shape(batch, channels, length)), input);

		PackedCollection expected = cp(input)
				.subtract(spread(mean, batch, channels, length))
				.divide(sqrt(spread(var, batch, channels, length).add(c(1e-5))))
				.multiply(spread(weight, batch, channels, length))
				.add(spread(bias, batch, channels, length)).evaluate();
		assertEquals(0.0, largestDeviation(expected, actual), 1e-5);
	}

	/**
	 * Spreads a per-channel parameter over a {@code [batch, channels, length]} shape.
	 *
	 * @param values   the {@code [channels]} values
	 * @param batch    the batch size
	 * @param channels the channel count
	 * @param length   the length
	 * @return the spread values
	 */
	private CollectionProducer spread(PackedCollection values, int batch, int channels, int length) {
		PackedCollection perBatch = cp(values).repeat(batch).reshape(shape(batch, channels)).evaluate();
		return broadcast(shape(batch, channels, length), 1, cp(perBatch));
	}

	/**
	 * Returns values spread over {@code [-4, 4)} of the given shape.
	 *
	 * @param dims the shape
	 * @return the values
	 */
	private PackedCollection values(int... dims) {
		PackedCollection uniform = new PackedCollection(shape(dims)).randFill(new Random(5));
		return cp(uniform).multiply(c(8.0)).add(c(-4.0)).reshape(shape(dims)).evaluate();
	}
}
