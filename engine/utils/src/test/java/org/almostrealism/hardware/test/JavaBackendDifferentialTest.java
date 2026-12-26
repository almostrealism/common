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

package org.almostrealism.hardware.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;


/**
 * Runs the {@link BackendComparison differential harness} over computations taken from the
 * existing algebra and collection tests, comparing the Java backend with the backend the
 * framework selects by default. Each comparison is named after the existing test class its
 * computation comes from, or otherwise after the kind of operation it exercises.
 *
 * <p>The test fails on any difference or error, and on any comparison that delivered no kernel
 * to the Java backend. Computations that use a construct the Java backend does not execute yet
 * are reported by construct; their number is the evidence the next stage of the backend is
 * planned from.</p>
 */
public class JavaBackendDifferentialTest extends TestSuiteBase {

	/** Compares the catalogue of computations and reports the outcome of each. */
	@Test(timeout = 600000)
	public void algebraAndCollectionComputations() {
		BackendComparison harness = new BackendComparison();

		harness.compare("CollectionAddTests: vector sum", () -> cp(values(1, 64)).add(cp(values(2, 64))));
		harness.compare("CollectionAddTests: scalar broadcast", () -> cp(values(3, 64)).add(3.5));
		harness.compare("arithmetic: difference", () -> cp(values(4, 32)).subtract(cp(values(5, 32))));
		harness.compare("arithmetic: product", () -> cp(values(6, 32)).multiply(cp(values(7, 32))));
		harness.compare("arithmetic: quotient", () -> cp(values(8, 32)).divide(cp(positive(9, 32))));
		harness.compare("arithmetic: power", () -> cp(positive(10, 16)).pow(2.5));
		harness.compare("arithmetic: negation", () -> cp(values(11, 16)).minus());
		harness.compare("arithmetic: reciprocal", () -> cp(positive(12, 16)).reciprocal());
		harness.compare("arithmetic: square", () -> cp(values(13, 16)).sq());
		harness.compare("arithmetic: floating point modulus", () -> cp(values(14, 16)).mod(0.75));
		harness.compare("math function: exp", () -> cp(values(15, 16)).exp());
		harness.compare("math function: log", () -> cp(positive(16, 16)).log());
		harness.compare("math function: sqrt", () -> cp(positive(17, 16)).sqrt());
		harness.compare("math function: abs", () -> cp(values(18, 16)).abs());
		harness.compare("math function: floor", () -> floor(cp(values(19, 16))));
		harness.compare("trigonometric: sin", () -> sin(cp(values(20, 16))));
		harness.compare("trigonometric: cos", () -> cos(cp(values(21, 16))));
		harness.compare("trigonometric: tan", () -> tan(cp(values(22, 16))));
		harness.compare("trigonometric: tanh", () -> tanh(cp(values(23, 16))));
		harness.compare("activation: sigmoid", () -> sigmoid(cp(values(24, 16))));
		harness.compare("activation: rectify", () -> rectify(cp(values(25, 16))));
		harness.compare("comparison: min", () -> min(cp(values(26, 16)), cp(values(27, 16))));
		harness.compare("comparison: max", () -> max(cp(values(28, 16)), cp(values(29, 16))));
		harness.compare("comparison: greater than", () ->
				cp(values(30, 16)).greaterThan(cp(values(31, 16)), c(1.0), c(-1.0)));
		harness.compare("comparison: greater than or equal", () ->
				cp(values(32, 16)).greaterThan(cp(values(33, 16)), c(2.0), cp(values(34, 16)), true));
		harness.compare("comparison: less than", () -> cp(values(35, 16)).lessThan(cp(values(36, 16))));
		harness.compare("AggregatedComputationTests: sum", () -> cp(values(35, shape(1, 128))).sum(1));
		harness.compare("AggregatedComputationTests: row sums", () -> cp(values(36, shape(8, 16))).sum(1));
		harness.compare("AggregatedComputationTests: mean", () -> mean(cp(values(37, shape(4, 16))).traverse(1)));
		harness.compare("AggregatedComputationTests: variance", () -> variance(cp(values(38, shape(4, 16))).traverse(1)));
		harness.compare("AggregatedComputationTests: max", () -> cp(values(39, shape(4, 16))).traverse(1).max());
		harness.compare("IndicesOfMaxTest: index of max", () -> indexOfMax(cp(values(40, shape(4, 16))).traverse(1)));
		harness.compare("CumulativeProductTests: cumulative product", () ->
				cumulativeProduct(cp(positive(41, 8)), false));
		harness.compare("PackedCollectionSubsetTests: 2D subset", () ->
				subset(shape(3, 3), cp(values(42, shape(8, 8))), 2, 4));
		harness.compare("PackedCollectionSubsetTests: 3D subset", () ->
				subset(shape(2, 3, 2), cp(values(43, shape(4, 6, 5))), 1, 2, 3));
		harness.compare("PackedCollectionRepeatTests: repeat", () -> cp(values(44, shape(3, 4))).repeat(3));
		harness.compare("PackedCollectionRepeatTests: repeat on axis", () -> cp(values(45, shape(3, 4))).repeat(1, 2));
		harness.compare("CollectionPermuteTests: transpose", () -> cp(values(46, shape(5, 7))).transpose());
		harness.compare("CollectionPermuteTests: permute", () -> cp(values(47, shape(2, 3, 4))).permute(2, 0, 1));
		harness.compare("ShapeFeaturesPaddingTests: pad", () -> cp(values(48, shape(3, 4))).pad(1, 2));
		harness.compare("slicing: sliding windows", () -> cp(values(49, shape(10))).enumerate(0, 3, 1));
		harness.compare("CollectionConcatenateTests: concat", () ->
				concat(shape(10), cp(values(50, shape(4))), cp(values(51, shape(6)))));
		harness.compare("CollectionTraversalTests: expand", () -> cp(values(52, shape(4))).expand(3));
		harness.compare("MatrixCollectionTests: matrix vector product", () ->
				matmul(cp(values(53, shape(16, 12))), cp(values(54, shape(12)))));
		harness.compare("MatrixCollectionTests: matrix product", () ->
				matmul(cp(values(55, shape(6, 5))), cp(values(56, shape(5, 4)))));
		harness.compare("VectorMathTest: magnitude", () -> cp(values(57, shape(4, 3))).traverse(1).magnitude());
		harness.compare("arithmetic: integers", () -> integers(0, 50).multiply(0.5).add(-3.0));
		harness.compare("composite: softmax-like", () ->
				cp(values(58, shape(1, 10))).exp().divide(cp(values(58, shape(1, 10))).exp().sum(1)));

		log(harness.summary());

		long differences = harness.count(BackendComparison.Outcome.DIFFER);
		long errors = harness.count(BackendComparison.Outcome.ERROR);
		long noKernel = harness.count(BackendComparison.Outcome.NO_KERNEL);
		Assert.assertEquals(harness.summary(), 0, differences + errors + noKernel);
	}

	/**
	 * Returns a collection of reproducible values in [-2, 2), computed by the backend that is
	 * current: element i is ((i * (37 + seed)) mod 101) * 0.04 - 2. Every step is an integer
	 * product, an exact modulus, or one correctly rounded operation, so every backend computes
	 * the same inputs.
	 *
	 * @param seed the seed of the values
	 * @param size the number of values
	 * @return the collection
	 */
	protected PackedCollection values(long seed, int size) {
		return values(seed, shape(size));
	}

	/**
	 * Returns a collection of the given shape holding reproducible values in [-2, 2), as
	 * {@link #values(long, int)} describes.
	 *
	 * @param seed  the seed of the values
	 * @param shape the shape
	 * @return the collection
	 */
	protected PackedCollection values(long seed, TraversalPolicy shape) {
		return residues(seed, shape.getTotalSize()).multiply(0.04).subtract(2.0)
				.reshape(shape).evaluate();
	}

	/**
	 * Returns a collection of reproducible values in [0.25, 4.25), computed as
	 * ((i * (37 + seed)) mod 101) * 0.04 + 0.25.
	 *
	 * @param seed the seed of the values
	 * @param size the number of values
	 * @return the collection
	 */
	protected PackedCollection positive(long seed, int size) {
		return residues(seed, size).multiply(0.04).add(0.25).evaluate();
	}

	/**
	 * Returns the residues (i * (37 + seed)) mod 101 for i from 0 to size - 1, integers that
	 * scatter over [0, 101) without repeating a pattern of the index.
	 *
	 * @param seed the seed of the values
	 * @param size the number of values
	 * @return the residues
	 */
	protected CollectionProducer residues(long seed, int size) {
		return integers(0, size).multiply(37.0 + seed).mod(101.0);
	}
}
