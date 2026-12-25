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
import io.almostrealism.uml.Signature;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the one program of the affine map {@code y = x Wᵀ + b}: the producer-level
 * {@code linear(x, W, b)} and the operator of a {@code dense} layer with the same weights build
 * the same computation. The transposed product {@code matmul(x, Wᵀ)} that {@code linear} used to
 * build is constructed directly here as the reference the chosen program is compared with.
 */
public class AffineMapProgramTests extends TestSuiteBase implements LayerFeatures, CompilationMeasurementFeatures {

	/**
	 * Builds the transposed product that {@code linear} used to be.
	 *
	 * @param x      the input, {@code [rows, in]}
	 * @param weight the weight, {@code [out, in]}
	 * @param bias   the bias, {@code [out]}
	 * @return the product {@code x Wᵀ + b}
	 */
	private CollectionProducer transposedProduct(CollectionProducer x, PackedCollection weight, PackedCollection bias) {
		int rows = x.getShape().length(0);
		int out = weight.getShape().length(0);
		return matmul(x, cp(weight).transpose(1)).add(cp(bias).reshape(out).repeat(0, rows));
	}

	/**
	 * Returns a collection of the given shape holding a fixed sequence of values.
	 *
	 * @param shape  the shape
	 * @param offset a phase that makes each collection different
	 * @return the values
	 */
	private PackedCollection values(TraversalPolicy shape, double offset) {
		return sin(integers(0, shape.getTotalSize()).multiply(0.7).add(offset)).reshape(shape).evaluate();
	}

	/**
	 * {@code linear} and the dense operator build the same computation with one signature, for a
	 * wide feature and for the size-one feature the operator projects as an outer product.
	 */
	@Test(timeout = 60000)
	public void bothEntryPointsBuildOneProgram() {
		for (int in : new int[] { 6, 1 }) {
			TraversalPolicy inputShape = shape(4, in);
			PackedCollection x = values(inputShape, 0.1);
			PackedCollection weight = values(shape(3, in), 0.2);
			PackedCollection bias = values(shape(3), 0.3);

			CollectionProducer linear = linear(cp(x), weight, bias);
			CollectionProducer dense = c(denseOperator(inputShape, weight, bias).getResultant(cp(x)));

			Assert.assertEquals(dense.getClass(), linear.getClass());
			Assert.assertNotNull(Signature.of(dense));
			Assert.assertEquals(Signature.of(dense), Signature.of(linear));
			Assert.assertEquals(shape(4, 3), shape(linear).trim());
		}
	}

	/**
	 * The dense program and the transposed product compute the same values, including for
	 * rows with zero, very large and very small inputs.
	 */
	@Test(timeout = 60000)
	public void valuesAgree() {
		PackedCollection x = pack(0.0, 0.0, 0.0, 1e6, -1e6, 2.0, 1e-6, 3.0, -0.5).reshape(shape(3, 3));
		PackedCollection weight = values(shape(2, 3), 0.4);
		PackedCollection bias = pack(0.25, -0.75);

		double[] dense = linear(cp(x), weight, bias).evaluate().toArray();
		double[] transposed = transposedProduct(cp(x), weight, bias).evaluate().toArray();
		for (int i = 0; i < dense.length; i++) {
			Assert.assertEquals("element " + i, transposed[i], dense[i], 1e-6 * Math.max(1.0, Math.abs(transposed[i])));
		}

		Assert.assertEquals(0.25, dense[0], 1e-6);
		Assert.assertEquals(-0.75, dense[1], 1e-6);
	}

	/**
	 * A weight stored in a shape other than {@code [out, in]} is read as that matrix, a rank-3
	 * input maps its last axis, and a missing bias adds nothing: {@code linear} of a
	 * {@code (2, 3, 4)} input with a {@code (3, 2, 2)} weight and no bias is the
	 * {@code (2, 3, 3)} product {@code x Wᵀ} of every row.
	 */
	@Test(timeout = 60000)
	public void reshapedWeightAndHigherRankInput() {
		PackedCollection x = values(shape(2, 3, 4), 1.2);
		PackedCollection weight = values(shape(3, 2, 2), 1.3);

		CollectionProducer result = linear(cp(x), weight, null);
		Assert.assertEquals(shape(2, 3, 3), shape(result).trim());

		double[] actual = result.evaluate().toArray();
		double[] in = x.toArray();
		double[] w = weight.toArray();
		for (int r = 0; r < 6; r++) {
			for (int o = 0; o < 3; o++) {
				double expected = 0.0;
				for (int i = 0; i < 4; i++) expected += in[r * 4 + i] * w[o * 4 + i];
				Assert.assertEquals("row " + r + ", output " + o, expected, actual[r * 3 + o], 1e-5);
			}
		}
	}

	/** A weight whose size does not map the input's features is rejected when the graph is built. */
	@Test(timeout = 60000)
	public void mismatchedWeightIsRejected() {
		PackedCollection x = values(shape(4, 5), 1.4);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> linear(cp(x), values(shape(3, 4), 1.5), null));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> linear(cp(x), values(shape(3, 2, 2), 1.6), null));
	}

	/**
	 * The input gradient of the dense program, reduced against an upstream gradient {@code g},
	 * is {@code g W}, the same as that of the transposed product.
	 */
	@Test(timeout = 60000)
	public void inputGradientsAgree() {
		PackedCollection x = values(shape(4, 5), 0.5);
		PackedCollection weight = values(shape(3, 5), 0.6);
		PackedCollection bias = values(shape(3), 0.7);
		PackedCollection gradient = values(shape(4, 3), 0.8);
		CollectionProducer input = cp(x);

		double[] dense = linear(input, weight, bias).delta(input, ReduceAxis.OUT, cp(gradient))
				.evaluate().toArray();
		double[] transposed = transposedProduct(input, weight, bias).delta(input, ReduceAxis.OUT, cp(gradient))
				.evaluate().toArray();

		double[] g = gradient.toArray();
		double[] w = weight.toArray();
		for (int r = 0; r < 4; r++) {
			for (int i = 0; i < 5; i++) {
				double expected = 0.0;
				for (int o = 0; o < 3; o++) expected += g[r * 3 + o] * w[o * 5 + i];
				Assert.assertEquals("dense " + r + "," + i, expected, dense[r * 5 + i], 1e-5);
				Assert.assertEquals("transposed " + r + "," + i, expected, transposed[r * 5 + i], 1e-5);
			}
		}
	}

	/**
	 * Compares the kernels of the two programs on a fixed case, 64 rows of 256 features mapped
	 * to 128, by generated source size and by the time of a run. Both give the same output, and
	 * the dense program, which is the chosen one, generates less source than the transposed
	 * product (on the CPU backend, two kernels of about 2,600 characters against three of about
	 * 9,800, and a slightly faster run).
	 */
	@Test(timeout = 120000)
	public void programsCompared() {
		PackedCollection x = values(shape(64, 256), 0.9);
		PackedCollection weight = values(shape(128, 256), 1.0);
		PackedCollection bias = values(shape(128), 1.1);

		CompilationMeasurement dense = measureProgram("affine/dense", linear(cp(x), weight, bias), 20);
		CompilationMeasurement transposed = measureProgram("affine/transposed",
				transposedProduct(cp(x), weight, bias), 20);

		Assert.assertArrayEquals(transposed.getOutput().toArray(), dense.getOutput().toArray(), 1e-4);
		Assert.assertTrue(dense.getSourceChars() < transposed.getSourceChars());
	}
}
