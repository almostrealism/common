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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LowRankAdapter;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks each form of {@link LowRankAdapter} against a reference forward pass of a small linear
 * layer. Each case is a two-by-two weight with factors chosen so the adapted weight, and the
 * layer's output for one input, can be worked out by hand; the expected values are those hand
 * results. Applying an adapter leaves the base weight unchanged.
 */
public class LowRankAdapterTest extends TestSuiteBase {

	/**
	 * LoRA adds {@code (alpha / rank) B A}: with {@code W = [[1, 2], [3, 4]]},
	 * {@code A = [[1, 1]]}, {@code B = [[1], [2]]} and {@code alpha = 2} at rank one, the adapted
	 * weight is {@code [[3, 4], [7, 8]]}, which maps {@code [1, -1]} to {@code [-1, -1]}.
	 */
	@Test(timeout = 120000)
	public void loraMatchesReference() {
		PackedCollection weight = matrix(1, 2, 3, 4);
		LowRankAdapter adapter = new LowRankAdapter(pack(1, 1).reshape(shape(1, 2)),
				pack(1, 2).reshape(shape(2, 1)), null, null, null, 2.0);
		assertEquals(LowRankAdapter.Type.LORA, adapter.getType());
		assertForward(adapter, weight, new double[] {3, 4, 7, 8}, pack(1, -1), new double[] {-1, -1});
	}

	/**
	 * LoRA-XS adds {@code (alpha / rank) B R A}: with identity {@code A} and {@code B}, the swap
	 * {@code R = [[0, 1], [1, 0]]} and {@code alpha = 2} at rank two, the weight
	 * {@code [[1, 2], [3, 4]]} becomes {@code [[1, 3], [4, 4]]}, which maps {@code [1, -1]} to
	 * {@code [-2, 0]}.
	 */
	@Test(timeout = 120000)
	public void loraXsMatchesReference() {
		PackedCollection weight = matrix(1, 2, 3, 4);
		LowRankAdapter adapter = new LowRankAdapter(matrix(1, 0, 0, 1), matrix(1, 0, 0, 1),
				matrix(0, 1, 1, 0), null, null, 2.0);
		assertEquals(LowRankAdapter.Type.LORA_XS, adapter.getType());
		assertForward(adapter, weight, new double[] {1, 3, 4, 4}, pack(1, -1), new double[] {-2, 0});
	}

	/**
	 * DoRA gives every row of {@code V = W + B A} its trained magnitude: {@code W = [[3, 0], [0, 4]]}
	 * with {@code B A = [[0, 4], [0, 0]]} gives {@code V = [[3, 4], [0, 4]]}, whose rows have
	 * lengths five and four, so magnitudes ten and two give {@code [[6, 8], [0, 2]]}, which maps
	 * {@code [1, 1]} to {@code [14, 2]}.
	 */
	@Test(timeout = 120000)
	public void doraMatchesReference() {
		PackedCollection weight = matrix(3, 0, 0, 4);
		LowRankAdapter adapter = new LowRankAdapter(pack(0, 1).reshape(shape(1, 2)),
				pack(4, 0).reshape(shape(2, 1)), null, pack(10, 2), null, 1.0);
		assertEquals(LowRankAdapter.Type.DORA_ROWS, adapter.getType());
		assertForward(adapter, weight, new double[] {6, 8, 0, 2}, pack(1, 1), new double[] {14, 2});
	}

	/**
	 * DoRA over columns gives every column of {@code V} its trained magnitude: the columns of
	 * {@code V = [[3, 4], [0, 4]]} have lengths three and {@code sqrt 32}, so magnitudes six and
	 * {@code sqrt 32} give {@code [[6, 4], [0, 4]]}, which maps {@code [1, 1]} to {@code [10, 4]}.
	 */
	@Test(timeout = 120000)
	public void doraColumnsMatchesReference() {
		PackedCollection weight = matrix(3, 0, 0, 4);
		LowRankAdapter adapter = new LowRankAdapter(pack(0, 1).reshape(shape(1, 2)),
				pack(4, 0).reshape(shape(2, 1)), null, null, pack(6, 5.656854249492381), 1.0);
		assertEquals(LowRankAdapter.Type.DORA_COLS, adapter.getType());
		assertForward(adapter, weight, new double[] {6, 4, 0, 4}, pack(1, 1), new double[] {10, 4});
	}

	/**
	 * BoRA rescales the rows of {@code V} and then the columns of the result. The rows of
	 * {@code V = [[3, 4], [0, 4]]} have lengths five and four, so row magnitudes ten and four give
	 * {@code [[6, 8], [0, 4]]}, whose columns have lengths six and {@code sqrt 80}; column
	 * magnitudes three and {@code sqrt 80 / 2} then give {@code [[3, 4], [0, 2]]}, which maps
	 * {@code [1, 1]} to {@code [7, 2]}. Rescaling the columns first would give another weight.
	 */
	@Test(timeout = 120000)
	public void boraMatchesReference() {
		PackedCollection weight = matrix(3, 0, 0, 4);
		LowRankAdapter adapter = new LowRankAdapter(pack(0, 1).reshape(shape(1, 2)),
				pack(4, 0).reshape(shape(2, 1)), null,
				pack(10, 4), pack(3, 4.47213595499958), 1.0);
		assertEquals(LowRankAdapter.Type.BORA, adapter.getType());
		assertForward(adapter, weight, new double[] {3, 4, 0, 2}, pack(1, 1), new double[] {7, 2});
	}

	/**
	 * The magnitudes combine with a LoRA-XS core: identity bases, the swap core and row
	 * magnitudes give the DoRA-over-rows form of the LoRA-XS weight {@code [[1, 3], [4, 4]]},
	 * whose rows have lengths {@code sqrt 10} and {@code sqrt 32}; magnitudes {@code sqrt 10} and
	 * {@code sqrt 32 / 2} give {@code [[1, 3], [2, 2]]}, which maps {@code [1, -1]} to {@code [-2, 0]}.
	 */
	@Test(timeout = 120000)
	public void doraRowsXsMatchesReference() {
		PackedCollection weight = matrix(1, 2, 3, 4);
		LowRankAdapter adapter = new LowRankAdapter(matrix(1, 0, 0, 1), matrix(1, 0, 0, 1),
				matrix(0, 1, 1, 0), pack(3.1622776601683795, 2.8284271247461903), null, 2.0);
		assertEquals(LowRankAdapter.Type.DORA_ROWS_XS, adapter.getType());
		assertForward(adapter, weight, new double[] {1, 3, 2, 2}, pack(1, -1), new double[] {-2, 0});
	}

	/**
	 * A convolution kernel {@code [out, in, 1]} is adapted as the matrix {@code [out, in]} and
	 * returned in its own shape.
	 */
	@Test(timeout = 120000)
	public void kernelIsAdaptedAsAMatrix() {
		PackedCollection kernel = pack(1, 2, 3, 4).reshape(shape(2, 2, 1));
		LowRankAdapter adapter = new LowRankAdapter(pack(1, 1).reshape(shape(1, 2)),
				pack(1, 2).reshape(shape(2, 1)), null, null, null, 2.0);
		try (PackedCollection adapted = adapter.adapt(cp(kernel)).evaluate()) {
			assertEquals(shape(2, 2, 1), adapted.getShape());
			Assert.assertArrayEquals(new double[] {3, 4, 7, 8}, adapted.toArray(), 1e-6);
		}
	}

	/**
	 * Factors that disagree with each other or with the weight are refused, naming the mismatch.
	 */
	@Test(timeout = 60000)
	public void mismatchedFactorsAreRefused() {
		try {
			new LowRankAdapter(pack(1, 1).reshape(shape(1, 2)), matrix(1, 0, 0, 1), null, null, null, 1.0);
			Assert.fail("an up projection of another rank was accepted");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage().contains("rank"));
		}

		LowRankAdapter adapter = new LowRankAdapter(pack(1, 1).reshape(shape(1, 2)),
				pack(1, 2).reshape(shape(2, 1)), null, null, null, 1.0);
		try {
			adapter.adapt(cp(new PackedCollection(shape(3, 2))));
			Assert.fail("a weight of another shape was adapted");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage().contains("[3, 2]") || expected.getMessage().contains("shape"));
		}
	}

	/**
	 * Every form is found again by its configuration name and by the optional factors it holds,
	 * and a name no form has is refused.
	 */
	@Test(timeout = 60000)
	public void typesAreFoundByNameAndFactors() {
		assertEquals("dora-rows-xs", LowRankAdapter.Type.DORA_ROWS_XS.getName());
		for (LowRankAdapter.Type type : LowRankAdapter.Type.values()) {
			assertEquals(type, LowRankAdapter.Type.forName(type.getName()));
			assertEquals(type, LowRankAdapter.Type.of(type.hasCore(), type.hasRowMagnitude(),
					type.hasColumnMagnitude()));
		}

		try {
			LowRankAdapter.Type.forName("lora-xl");
			Assert.fail("an unknown adapter type was accepted");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage().contains("lora-xl"));
		}
	}

	/**
	 * Adapts the weight and checks the adapted weight, the output of the adapted linear layer for
	 * the input, and that the base weight is unchanged.
	 *
	 * @param adapter        the adapter
	 * @param weight         the base weight, {@code [2, 2]}
	 * @param expectedWeight the adapted weight, row by row
	 * @param input          the layer input, two values
	 * @param expectedOutput the layer output for the input
	 */
	protected void assertForward(LowRankAdapter adapter, PackedCollection weight, double[] expectedWeight,
								 PackedCollection input, double[] expectedOutput) {
		double[] before = weight.toArray();
		try (PackedCollection adapted = adapter.adapt(cp(weight)).evaluate();
			 PackedCollection output = matmul(cp(adapted), cp(input).reshape(shape(2, 1))).evaluate()) {
			Assert.assertArrayEquals(expectedWeight, adapted.toArray(), 1e-6);
			Assert.assertArrayEquals(expectedOutput, output.toArray(), 1e-6);
		}

		Assert.assertArrayEquals(before, weight.toArray(), 0.0);
	}

	/**
	 * A two-by-two matrix, row by row.
	 *
	 * @param a the first row's first value
	 * @param b the first row's second value
	 * @param c the second row's first value
	 * @param d the second row's second value
	 * @return the matrix
	 */
	protected PackedCollection matrix(double a, double b, double c, double d) {
		return pack(a, b, c, d).reshape(shape(2, 2));
	}
}
