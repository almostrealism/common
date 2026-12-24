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

package io.almostrealism.scope.test;

import io.almostrealism.code.ComputationBase;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.computations.FourierTransform;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.function.Function;

/**
 * Evaluates computations whose input is a computation with compute requirements the consumer
 * does not share, so the consumer's kernel cannot absorb the input's scope, and checks that the
 * input is still evaluated.
 *
 * <p>{@link io.almostrealism.scope.Scope#convertArgumentsToRequiredScopes} keeps such an input as
 * an argument of the consumer's kernel instead of absorbing or calling its scope. The argument is
 * then the input's output variable, and the input must run as a kernel of its own before the
 * consumer reads it. Each graph is evaluated both through the optimizer and without it, since an
 * input the optimizer isolates never reaches that conversion.</p>
 *
 * <p>The input {@code x} is {@code (ROWS, COLS)} with {@code x[r, c] = c + 1}, so the sum of
 * every row is {@code 1 + 2 + ... + 8 = 36}.</p>
 */
public class RequiredScopeConversionTests extends TestSuiteBase {
	/** The number of rows. */
	private static final int ROWS = 4;

	/** The number of columns. */
	private static final int COLS = 8;

	/** The sum of every row of the input, {@code COLS (COLS + 1) / 2}. */
	private static final double ROW_SUM = COLS * (COLS + 1) / 2.0;

	/** Creates the input, {@code x[r, c] = c + 1}. */
	private PackedCollection input() {
		return integers(0, ROWS * COLS).mod(COLS).add(1.0).evaluate().reshape(shape(ROWS, COLS));
	}

	/**
	 * Marks the given computation as requiring the given device.
	 */
	private CollectionProducer require(CollectionProducer producer, ComputeRequirement requirement) {
		((ComputationBase) producer).setComputeRequirements(List.of(requirement));
		return producer;
	}

	/**
	 * Asserts every element of a result, both without the optimizer and through it. The
	 * unoptimized evaluation comes first: once a computation has been optimized,
	 * {@code get()} delegates to the optimized version.
	 */
	private void assertValues(String label, CollectionProducer graph, Function<Integer, Double> expected) {
		PackedCollection explicit = graph.get().evaluate();
		PackedCollection optimized = graph.evaluate();

		int n = optimized.getShape().getTotalSize();
		Assert.assertEquals(label + " size", n, explicit.getShape().getTotalSize());

		for (int i = 0; i < n; i++) {
			Assert.assertEquals(label + " optimized [" + i + "]", expected.apply(i), optimized.toDouble(i), 1e-5);
			Assert.assertEquals(label + " explicit [" + i + "]", expected.apply(i), explicit.toDouble(i), 1e-5);
		}
	}

	/**
	 * A row sum that requires the CPU, doubled by a consumer with no requirements: every
	 * element is {@code 2 * 36 = 72}.
	 */
	@Test(timeout = 120000)
	public void cpuReductionReadByUnconstrainedConsumer() {
		CollectionProducer sum = require(cp(input()).traverse(1).sum(), ComputeRequirement.CPU);
		assertValues("2 * sum", sum.multiply(2.0), i -> 2 * ROW_SUM);
	}

	/**
	 * An element-wise product that requires the CPU, read by a consumer with no requirements:
	 * element {@code [r, c]} is {@code 3 (c + 1) + 1}.
	 */
	@Test(timeout = 120000)
	public void cpuProductReadByUnconstrainedConsumer() {
		CollectionProducer product = require(cp(input()).multiply(3.0), ComputeRequirement.CPU);
		assertValues("3x + 1", product.add(1.0), i -> 3.0 * (i % COLS + 1) + 1.0);
	}

	/**
	 * A long row sum that requires the CPU, read by a consumer with no requirements. Every
	 * element of the input is one, so each of the {@code 4096} terms of a row adds one and every
	 * element of the result is {@code 2 * 4096 = 8192}.
	 */
	@Test(timeout = 120000)
	public void cpuLongReductionReadByUnconstrainedConsumer() {
		PackedCollection ones = c(1.0).repeat(4 * 4096).evaluate().reshape(shape(4, 4096));
		CollectionProducer sum = require(cp(ones).traverse(1).sum(), ComputeRequirement.CPU);
		assertValues("2 * long sum", sum.multiply(2.0), i -> 8192.0);
	}

	/**
	 * The index of the maximum of each row, which requires the CPU, read by a consumer with no
	 * requirements. The largest element of every row of {@code x} is the last, {@code 8}, at
	 * index {@code 7}, so every element of the result is {@code 7 + 1 = 8}.
	 */
	@Test(timeout = 120000)
	public void cpuIndexOfMaxReadByUnconstrainedConsumer() {
		CollectionProducer index = require(indexOfMax(cp(input()).traverse(1)), ComputeRequirement.CPU);
		assertValues("indexOfMax + 1", index.add(1.0), i -> 8.0);
	}

	/**
	 * A Fourier transform, whose kernel is a loop that a consumer cannot embed as an
	 * expression, read by a consumer that does not share its compute requirement. The input is
	 * {@code 8} complex samples of value {@code 1 + 0i}, interleaved as (real, imaginary), so the
	 * unnormalised transform is {@code X[0] = 8} and {@code X[k] = 0} for every other bin.
	 * Doubled, the first element is {@code 16} and every other element is {@code 0}.
	 */
	@Test(timeout = 120000)
	public void cpuFourierTransformReadByUnconstrainedConsumer() {
		int bins = 8;
		PackedCollection signal = integers(0, 2 * bins).mod(2).multiply(-1.0).add(1.0)
				.evaluate().reshape(shape(bins, 2));
		FourierTransform transform = new FourierTransform(bins, cp(signal));
		transform.setComputeRequirements(List.of(ComputeRequirement.CPU));
		assertValues("2 * fft", transform.multiply(2.0), i -> i == 0 ? 16.0 : 0.0);
	}

	/**
	 * A row sum that requires the GPU, doubled by a consumer that requires the CPU: every
	 * element is {@code 72}.
	 */
	@Test(timeout = 120000)
	public void gpuReductionReadByCpuConsumer() {
		CollectionProducer sum = require(cp(input()).traverse(1).sum(), ComputeRequirement.GPU);
		CollectionProducer consumer = require(sum.multiply(2.0), ComputeRequirement.CPU);
		assertValues("2 * sum", consumer, i -> 2 * ROW_SUM);
	}
}
