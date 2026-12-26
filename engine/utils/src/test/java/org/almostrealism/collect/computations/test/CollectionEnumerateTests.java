/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Tensor;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.PassThroughProducer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.function.Function;

/**
 * Tests for collection enumeration operations.
 */
public class CollectionEnumerateTests extends TestSuiteBase {
	/**
	 * Tests transpose operation.
	 */
	@Test(timeout = 30000)
	public void transpose() {
		transpose(64, 256, input -> cp(input).transpose().get().evaluate());
	}

	/**
	 * Tests transpose pass-through operation.
	 */
	@Test(timeout = 30000)
	public void transposePassThrough() {
		int n = 64;
		int m = 256;

		transpose(n, m, input -> {
			PassThroughProducer p = new PassThroughProducer(shape(n, m), 0);
			Evaluable<PackedCollection> transpose = c(p).transpose().get();
			return transpose
					.into(new PackedCollection(shape(m, n)).each())
					.evaluate(input.reshape(n, m));
		});
	}

	/**
	 * The transpose of a matrix is a matrix, also when it has a single row or column, so that
	 * the caller never has to restore an axis of length one.
	 */
	@Test(timeout = 60000)
	public void transposeKeepsUnitAxes() {
		int[][] sizes = {{1, 5}, {5, 1}, {1, 1}};

		for (int[] size : sizes) {
			transpose(size[0], size[1], input -> cp(input).transpose().evaluate());
			transpose(size[0], size[1], input -> cp(input).transpose(1).evaluate());
		}

		PackedCollection batch = new PackedCollection(shape(3, 1, 4)).randFill();
		PackedCollection transposed = cp(batch).traverse(1).transpose().evaluate();
		Assert.assertTrue(transposed.getShape().equalsIgnoreAxis(shape(3, 4, 1)));
		assertEquals(batch.valueAt(2, 0, 3), transposed.valueAt(2, 3, 0));
	}

	/**
	 * Helper for transpose testing.
	 */
	public void transpose(int n, int m, Function<PackedCollection, PackedCollection> operate) {
		PackedCollection input = new PackedCollection(shape(n, m)).randFill();
		PackedCollection output = operate.apply(input);

		assertEquals(m, output.getShape().length(0));
		assertEquals(n, output.getShape().length(1));

		for (int i = 0; i < m; i++) {
			for (int j = 0; j < n; j++) {
				assertEquals(input.valueAt(j, i), output.valueAt(i, j));
			}
		}
	}

	/**
	 * Tests small enumerate operation.
	 */
	@Test(timeout = 30000)
	public void enumerateSmall() {
		PackedCollection input = integers(1, 17).evaluate().reshape(4, 4);
		input.traverse().print();
		log("--");

		CollectionProducer producer = cp(input)
				.enumerate(1, 1)
				.enumerate(1, 2);
		PackedCollection out = producer.get().evaluate();
		out = out.reshape(8, 2).traverse();
		out.print();

		assertEquals(1.0, out.valueAt(0, 0));
		assertEquals(5.0, out.valueAt(0, 1));
		assertEquals(2.0, out.valueAt(1, 0));
		assertEquals(6.0, out.valueAt(1, 1));
		assertEquals(3.0, out.valueAt(2, 0));
		assertEquals(7.0, out.valueAt(2, 1));
		assertEquals(4.0, out.valueAt(3, 0));
		assertEquals(8.0, out.valueAt(3, 1));
		assertEquals(9.0, out.valueAt(4, 0));
		assertEquals(13.0, out.valueAt(4, 1));
		assertEquals(10.0, out.valueAt(5, 0));
		assertEquals(14.0, out.valueAt(5, 1));
		assertEquals(11.0, out.valueAt(6, 0));
		assertEquals(15.0, out.valueAt(6, 1));
		assertEquals(12.0, out.valueAt(7, 0));
		assertEquals(16.0, out.valueAt(7, 1));
	}

	/**
	 * Tests 2D enumeration.
	 */
	@Test(timeout = 30000)
	public void enumerate2d() {
		Tensor<Double> t = tensor(shape(10, 10), (int[] c) -> c[1] < 2);
		PackedCollection input = t.pack();

		CollectionProducer producer = enumerate(shape(10, 2), p(input));
		Evaluable<PackedCollection> ev = producer.get();
		PackedCollection enumerated = ev.evaluate().reshape(shape(5, 10, 2));

		Assert.assertEquals(5, enumerated.getShape().length(0));
		Assert.assertEquals(10, enumerated.getShape().length(1));
		Assert.assertEquals(2, enumerated.getShape().length(2));

		for (int i = 0; i < 5; i++) {
			for (int j = 0; j < 10; j++) {
				for (int k = 0; k < 2; k++) {
					assertEquals(input.valueAt(j, i * 2 + k), enumerated.valueAt(i, j, k));

					if (i == 0) {
						Assert.assertTrue(enumerated.valueAt(i, j, k) >= 0);
					} else {
						Assert.assertTrue(enumerated.valueAt(i, j, k) <= 0);
					}
				}
			}
		}
	}

	/**
	 * Tests 4D enumeration with explicit shape.
	 */
	@Test(timeout = 30000)
	public void enumerate4dExplicitShape() {
		int n = 2;
		int c = 5;

		PackedCollection input = new PackedCollection(n, c, 10, 10).randFill();

		CollectionProducer producer = enumerate(shape(10, 2), p(input.traverse(2)));
		Evaluable<PackedCollection> ev = producer.get();
		PackedCollection enumerated = ev.evaluate();

		log(enumerated.getShape());
		Assert.assertEquals(n, enumerated.getShape().length(0));
		Assert.assertEquals(c, enumerated.getShape().length(1));
		Assert.assertEquals(5, enumerated.getShape().length(2));
		Assert.assertEquals(10, enumerated.getShape().length(3));
		Assert.assertEquals(2, enumerated.getShape().length(4));

		for (int np = 0; np < n; np++) {
			for (int cp = 0; cp < c; cp++) {
				for (int i = 0; i < 5; i++) {
					for (int j = 0; j < 10; j++) {
						for (int k = 0; k < 2; k++) {
							assertEquals(input.valueAt(np, cp, j, i * 2 + k), enumerated.valueAt(np, cp, i, j, k));
						}
					}
				}
			}
		}
	}

	/**
	 * Tests 4D enumeration with parameters n=2, c=5, d=4, len=2, stride=2.
	 */
	@Test(timeout = 30000)
	public void enumerate4d1() {
		enumerate4d(2, 5, 4, 2, 2);
	}

	/**
	 * Tests 4D enumeration with parameters n=1, c=2, d=3, len=2, stride=1.
	 */
	@Test(timeout = 30000)
	public void enumerate4d2() {
		enumerate4d(1, 2, 3, 2, 1);
	}

	/**
	 * Tests 4D enumeration with parameters n=2, c=5, d=10, len=2, stride=2.
	 */
	@Test(timeout = 30000)
	public void enumerate4d3() {
		enumerate4d(2, 5, 10, 2, 2);
	}

	/**
	 * Tests 4D enumeration with parameters n=2, c=5, d=10, len=2, stride=1.
	 */
	@Test(timeout = 30000)
	public void enumerate4d4() {
		enumerate4d(2, 5, 10, 2, 1);
	}

	/**
	 * Helper for 4D enumeration testing.
	 * @param n batch size
	 * @param c channel size
	 * @param d depth dimension
	 * @param len enumeration length
	 * @param stride enumeration stride
	 */
	public void enumerate4d(int n, int c, int d, int len, int stride) {
		PackedCollection input = new PackedCollection(n, c, d, d).randFill();

		CollectionProducer producer = cp(input.traverse(2)).enumerate(3, len, stride);
		Evaluable<PackedCollection> ev = producer.get();
		PackedCollection enumerated = ev.evaluate();

		log(enumerated.getShape().toStringDetail());
		Assert.assertEquals(n, enumerated.getShape().length(0));
		Assert.assertEquals(c, enumerated.getShape().length(1));
		Assert.assertEquals(d, enumerated.getShape().length(3));
		Assert.assertEquals(len, enumerated.getShape().length(4));

		int slices = enumerated.getShape().length(2);

		if (enumerated.getShape().getTotalSize() < 100)
			enumerated.traverse(3).print();

		for (int np = 0; np < n; np++) {
			for (int cp = 0; cp < c; cp++) {
				for (int i = 0; i < slices; i++) {
					for (int j = 0; j < d; j++) {
						for (int k = 0; k < len; k++) {
							int[] inPos = new int[]{np, cp, j, i * stride + k};
							int[] outPos = new int[]{np, cp, i, j, k};
							if (verboseLogs)
								log(Arrays.toString(inPos) + " -> " + Arrays.toString(outPos));
							assertEquals(input.valueAt(inPos), enumerated.valueAt(outPos));
						}
					}
				}
			}
		}
	}

	/**
	 * Tests slice enumeration.
	 */
	@Test(timeout = 30000)
	public void slices() {
		int size = 4;
		int count = 3;

		PackedCollection input = tensor(shape(size, size, count)).pack();

		CollectionProducer enumerated = enumerate(shape(size, size, 1), p(input));
		PackedCollection output = enumerated.get().evaluate();
		log(String.valueOf(output.getShape()));

		Assert.assertEquals(count, output.getShape().length(0));
		Assert.assertEquals(size, output.getShape().length(1));
		Assert.assertEquals(size, output.getShape().length(2));
		Assert.assertEquals(1, output.getShape().length(3));

		for (int i = 0; i < count; i++) {
			for (int x = 0; x < size; x++) {
				for (int y = 0; y < size; y++) {
					double expected = input.valueAt(x, y, i);
					if (verboseLogs)
						log(expected + " vs " + output.valueAt(i, x, y, 0));
					assertEquals(expected, output.valueAt(i, x, y, 0));
				}
			}
		}
	}

	/**
	 * Tests a reduction declared over one item, evaluated into a caller-supplied
	 * destination over a batch of several items.
	 */
	@Test(timeout = 30000)
	public void dynamicSum() {
		verifyDynamicSum(3);
	}

	/**
	 * Tests the same reduction over a batch of a single item, where the batched
	 * kernel size coincides with the declared single-item count.
	 */
	@Test(timeout = 30000)
	public void dynamicSumBatchOfOne() {
		verifyDynamicSum(1);
	}

	/**
	 * Evaluates {@code sum} of each {@code (c, 1)} group of a {@code (count, r, c, 1)} batch
	 * into a caller-supplied {@code (count, r, 1)} destination and checks every output.
	 *
	 * @param count the number of items in the batch
	 */
	private void verifyDynamicSum(int count) {
		int r = 4;
		int c = 2;

		PackedCollection input = new PackedCollection(shape(count, r, c, 1)).randFill();
		PackedCollection output = new PackedCollection(shape(count, r, 1));

		Evaluable<PackedCollection> sum = cv(shape(r, c, 1), 0).traverse(1).sum().get();
		sum.into(output.traverse(2)).evaluate(input.traverse(1));

		Assert.assertEquals(count, output.getShape().length(0));
		Assert.assertEquals(r, output.getShape().length(1));
		Assert.assertEquals(1, output.getShape().length(2));

		for (int i = 0; i < count; i++) {
			for (int j = 0; j < r; j++) {
				double total = 0.0;
				for (int k = 0; k < c; k++) {
					total += input.valueAt(i, j, k, 0);
				}

				assertEquals(total, output.valueAt(i, j, 0));
			}
		}
	}

	/**
	 * Tests the reduction without supplying a destination. A fixed-count process allocates its
	 * own result at its declared shape (see {@code ProducerHookTest#forKernelLength}), which does
	 * not grow with the batch, so the no-destination form reduces the first item only. Batching a
	 * fixed-count reduction requires a caller-supplied destination of the batched size (see
	 * {@link #dynamicSum()}); this test pins the no-destination contract so the two forms are not
	 * confused.
	 */
	@Test(timeout = 30000)
	public void dynamicSumNoDestination() {
		int r = 4;
		int c = 2;
		int count = 3;

		PackedCollection input = new PackedCollection(shape(count, r, c, 1)).randFill();

		Evaluable<PackedCollection> sum = cv(shape(r, c, 1), 0).traverse(1).sum().get();
		PackedCollection output = sum.evaluate(input.traverse(1));

		Assert.assertEquals(r, output.getShape().getCountLong());

		for (int j = 0; j < r; j++) {
			double total = 0.0;
			for (int k = 0; k < c; k++) {
				total += input.valueAt(0, j, k, 0);
			}

			assertEquals(total, output.valueAt(j, 0));
		}
	}

	/**
	 * Tests a maximum reduction declared over one item, evaluated into a caller-supplied
	 * destination over a batch of several items, exercising the same batched-count path
	 * as {@link #dynamicSum()} through a different reduction.
	 */
	@Test(timeout = 30000)
	public void dynamicMax() {
		int r = 4;
		int c = 3;
		int count = 3;

		PackedCollection input = new PackedCollection(shape(count, r, c, 1)).randFill();
		PackedCollection output = new PackedCollection(shape(count, r, 1));

		Evaluable<PackedCollection> max = cv(shape(r, c, 1), 0).traverse(1).max().get();
		max.into(output.traverse(2)).evaluate(input.traverse(1));

		for (int i = 0; i < count; i++) {
			for (int j = 0; j < r; j++) {
				double expected = input.valueAt(i, j, 0, 0);
				for (int k = 1; k < c; k++) {
					expected = Math.max(expected, input.valueAt(i, j, k, 0));
				}

				assertEquals(expected, output.valueAt(i, j, 0));
			}
		}
	}

	/**
	 * Tests a mean reduction declared over one item, evaluated into a caller-supplied
	 * destination over a batch of several items.
	 */
	@Test(timeout = 30000)
	public void dynamicMean() {
		int r = 4;
		int c = 2;
		int count = 3;

		PackedCollection input = new PackedCollection(shape(count, r, c, 1)).randFill();
		PackedCollection output = new PackedCollection(shape(count, r, 1));

		Evaluable<PackedCollection> mean = cv(shape(r, c, 1), 0).traverse(1).mean().get();
		mean.into(output.traverse(2)).evaluate(input.traverse(1));

		for (int i = 0; i < count; i++) {
			for (int j = 0; j < r; j++) {
				double total = 0.0;
				for (int k = 0; k < c; k++) {
					total += input.valueAt(i, j, k, 0);
				}

				assertEquals(total / c, output.valueAt(i, j, 0));
			}
		}
	}

	/**
	 * Tests a reduction referencing two arguments that both carry the same batch of items.
	 * Each referenced argument establishes the same batch factor, so the kernel runs once per
	 * item and every output is the sum over the corresponding item of both inputs.
	 */
	@Test(timeout = 30000)
	public void dynamicSumConsistentBatch() {
		int r = 4;
		int c = 2;
		int count = 3;

		PackedCollection a = new PackedCollection(shape(count, r, c, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(count, r, c, 1)).randFill();
		PackedCollection output = new PackedCollection(shape(count, r, 1));

		Evaluable<PackedCollection> sum = cv(shape(r, c, 1), 0)
				.add(cv(shape(r, c, 1), 1)).traverse(1).sum().get();
		sum.into(output.traverse(2)).evaluate(a.traverse(1), b.traverse(1));

		for (int i = 0; i < count; i++) {
			for (int j = 0; j < r; j++) {
				double total = 0.0;
				for (int k = 0; k < c; k++) {
					total += a.valueAt(i, j, k, 0) + b.valueAt(i, j, k, 0);
				}

				assertEquals(total, output.valueAt(i, j, 0));
			}
		}
	}

	/**
	 * Tests that a reduction referencing a batched argument alongside an argument supplied at
	 * exactly its declared per-item size (a single item) is rejected. The single-item argument is
	 * not broadcast across the batch: the kernel reads it index-parametrically like every other
	 * referenced argument, so every item after the first would read past its data. The
	 * invocation must be refused rather than produce wrong results for those items.
	 */
	@Test(timeout = 30000)
	public void dynamicSumRejectsSingleItemArgumentInBatch() {
		int r = 4;
		int c = 2;
		int count = 3;

		PackedCollection a = new PackedCollection(shape(count, r, c, 1)).randFill();
		PackedCollection single = new PackedCollection(shape(r, c, 1)).randFill();
		PackedCollection output = new PackedCollection(shape(count, r, 1));

		Evaluable<PackedCollection> sum = cv(shape(r, c, 1), 0)
				.add(cv(shape(r, c, 1), 1)).traverse(1).sum().get();

		try {
			sum.into(output.traverse(2)).evaluate(a.traverse(1), single.traverse(1));
			Assert.fail("Expected a single-item argument alongside a batch to be rejected");
		} catch (IllegalArgumentException expected) {
			// Every referenced argument must supply the batch the kernel runs over
		}
	}

	/**
	 * Tests that a reduction referencing two single-item arguments, with no batch, is still
	 * accepted and computed at its declared count.
	 */
	@Test(timeout = 30000)
	public void dynamicSumSingleItemArguments() {
		int r = 4;
		int c = 2;

		PackedCollection a = new PackedCollection(shape(r, c, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(r, c, 1)).randFill();
		PackedCollection output = new PackedCollection(shape(r, 1));

		Evaluable<PackedCollection> sum = cv(shape(r, c, 1), 0)
				.add(cv(shape(r, c, 1), 1)).traverse(1).sum().get();
		sum.into(output.traverse(1)).evaluate(a.traverse(1), b.traverse(1));

		for (int j = 0; j < r; j++) {
			double total = 0.0;
			for (int k = 0; k < c; k++) {
				total += a.valueAt(j, k, 0) + b.valueAt(j, k, 0);
			}

			assertEquals(total, output.valueAt(j, 0));
		}
	}

	/**
	 * Tests that a destination whose count is neither the batched kernel size nor the
	 * total output size is still rejected, so the batched path does not admit a
	 * genuinely mismatched destination.
	 */
	@Test(timeout = 30000)
	public void dynamicSumRejectsWrongDestination() {
		int r = 4;
		int c = 2;
		int count = 3;

		PackedCollection input = new PackedCollection(shape(count, r, c, 1)).randFill();
		PackedCollection wrong = new PackedCollection(shape(count * r + 1, 1));

		Evaluable<PackedCollection> sum = cv(shape(r, c, 1), 0).traverse(1).sum().get();

		try {
			sum.into(wrong.traverse(1)).evaluate(input.traverse(1));
			Assert.fail("Expected a mismatched destination to be rejected");
		} catch (IllegalArgumentException expected) {
			// The destination count must match the batched kernel size
		}
	}

	/**
	 * Tests that a reduction referencing two arguments supplied with different non-unit
	 * batch factors is rejected rather than launched with an out-of-bounds mapping for the
	 * smaller argument. The first input carries three items and the second only two, so the
	 * batch the two arguments describe is inconsistent and the invocation must be refused.
	 */
	@Test(timeout = 30000)
	public void dynamicSumRejectsConflictingBatch() {
		int r = 4;
		int c = 2;

		PackedCollection a = new PackedCollection(shape(3, r, c, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(2, r, c, 1)).randFill();
		PackedCollection output = new PackedCollection(shape(3, r, 1));

		Evaluable<PackedCollection> sum = cv(shape(r, c, 1), 0)
				.add(cv(shape(r, c, 1), 1)).traverse(1).sum().get();

		try {
			sum.into(output.traverse(2)).evaluate(a.traverse(1), b.traverse(1));
			Assert.fail("Expected conflicting batch factors to be rejected");
		} catch (IllegalArgumentException expected) {
			// Every batched argument must supply the same number of items
		}
	}

	/**
	 * Tests that a reduction referencing an argument supplied larger than its declared
	 * per-item size but not a whole number of items is rejected. The first input carries a
	 * clean batch of three items (24 values over a declared per-item size of eight) while the
	 * second carries twenty values, which is not a whole multiple of eight; mapping the second
	 * argument index-parametrically against the three-item kernel would read it past its data,
	 * so the invocation must be refused rather than produce an out-of-bounds read.
	 */
	@Test(timeout = 30000)
	public void dynamicSumRejectsMalformedBatch() {
		int r = 4;
		int c = 2;

		PackedCollection a = new PackedCollection(shape(3, r, c, 1)).randFill();
		PackedCollection malformed = new PackedCollection(shape(20, 1)).randFill();
		PackedCollection output = new PackedCollection(shape(3, r, 1));

		Evaluable<PackedCollection> sum = cv(shape(r, c, 1), 0)
				.add(cv(shape(r, c, 1), 1)).traverse(1).sum().get();

		try {
			sum.into(output.traverse(2)).evaluate(a.traverse(1), malformed.traverse(1));
			Assert.fail("Expected a malformed batched argument size to be rejected");
		} catch (IllegalArgumentException expected) {
			// A batched argument must supply a whole number of items
		}
	}

	/**
	 * Tests that a reduction referencing an argument supplied smaller than its declared
	 * per-item size is rejected. The first input carries a clean batch of three items (24
	 * values over a declared per-item size of eight) while the second carries only four
	 * values, fewer than one declared item. The kernel reads the declared size per item at
	 * index-parametric positions, so the undersized argument would be read past its data;
	 * the invocation must be refused rather than produce an out-of-bounds read.
	 */
	@Test(timeout = 30000)
	public void dynamicSumRejectsUndersizedArgument() {
		int r = 4;
		int c = 2;

		PackedCollection a = new PackedCollection(shape(3, r, c, 1)).randFill();
		PackedCollection undersized = new PackedCollection(shape(4, 1)).randFill();
		PackedCollection output = new PackedCollection(shape(3, r, 1));

		Evaluable<PackedCollection> sum = cv(shape(r, c, 1), 0)
				.add(cv(shape(r, c, 1), 1)).traverse(1).sum().get();

		try {
			sum.into(output.traverse(2)).evaluate(a.traverse(1), undersized.traverse(1));
			Assert.fail("Expected an undersized referenced argument to be rejected");
		} catch (IllegalArgumentException expected) {
			// An index-parametric reference must supply at least its declared per-item size
		}
	}

	/**
	 * Tests enumeration with product operation.
	 */
	@Test(timeout = 30000)
	public void enumerateProduct() {
		PackedCollection input = tensor(shape(6, 4)).pack();
		PackedCollection operand = tensor(shape(4, 6, 1)).pack();

		CollectionProducer product = enumerate(shape(6, 1), p(input)).traverse(0).multiply(p(operand));
		log(String.valueOf(product.getShape()));

		Evaluable<PackedCollection> ev = product.get();
		PackedCollection enumerated = ev.evaluate().reshape(shape(4, 6));

		Assert.assertEquals(4, enumerated.getShape().length(0));
		Assert.assertEquals(6, enumerated.getShape().length(1));

		for (int i = 0; i < 4; i++) {
			for (int j = 0; j < 6; j++) {
				Assert.assertEquals(input.toDouble(input.getShape().index(j, i)) * operand.toDouble(operand.getShape().index(i, j)),
						enumerated.toDouble(enumerated.getShape().index(i, j)), 0.0001);
			}
		}
	}

	/**
	 * Tests enumeration with divide operation.
	 */
	@Test(timeout = 30000)
	public void enumerateDivide() {
		int w = 4; // 1024;
		int h = 9;
		int d = 145;

		TraversalPolicy inShape = shape(w, h, d);
		TraversalPolicy outputShape = shape(h, w);

		PackedCollection in = new PackedCollection(inShape);

		in.randFill();

		CollectionProducer o =
				c(p(in))
						.traverse(2).sum()
						.divide(c(Math.sqrt(d)))
						.reshape(shape(w, h))
						.enumerate(1, 1)
						.reshape(outputShape);

		verboseLog(() -> {
//			PackedCollection out = o.get().evaluate();
			// TODO This should not require optimization to pass, but currently it does
			PackedCollection out = ((Evaluable<PackedCollection>) ((ParallelProcess) o).optimize().get()).evaluate();

			for (int n = 0; n < h; n++) {
				for (int t = 0; t < w; t++) {
					double total = 0.0;

					for (int i = 0; i < d; i++) {
						total += in.valueAt(t, n, i);
					}

					total /= Math.sqrt(d);

					if (verboseLogs)
						log("[" + n + ", " + t + "] " + total + " vs " + out.valueAt(n, t));

					assertEquals(total, out.valueAt(n, t));
				}
			}
		});
	}

	/**
	 * Tests 2D enumeration with first product variant.
	 */
	@Test(timeout = 30000)
	public void enumerate2dProduct1() {
		Tensor<Double> t = tensor(shape(4, 6));
		PackedCollection input = t.pack();
		PackedCollection operand = new PackedCollection(shape(6, 4)).randFill();

		Producer<PackedCollection> product = enumerate(shape(4, 1), p(input)).traverse(0)
				.multiply(enumerate(shape(1, 4), p(operand)).traverse(0));

		Evaluable<PackedCollection> ev = product.get();
		PackedCollection enumerated = ev.evaluate().reshape(shape(6, 4));

		Assert.assertEquals(6, enumerated.getShape().length(0));
		Assert.assertEquals(4, enumerated.getShape().length(1));

		for (int i = 0; i < 6; i++) {
			for (int j = 0; j < 4; j++) {
				assertEquals(input.valueAt(j, i) * operand.valueAt(i, j), enumerated.valueAt(i, j));
			}
		}
	}

	/**
	 * Tests 2D enumeration with second product variant.
	 */
	@Test(timeout = 30000)
	public void enumerate2dProduct2() {
		int c = 2;
		int h = 6;
		int d = 4;
		int s = 3;

		PackedCollection a = new PackedCollection(c, h, d, s).randFill();
		PackedCollection b = new PackedCollection(c, h, d, s).randFill();

		CollectionProducer pa = cp(a)
				.traverse(2)
				.enumerate(3, 1)
				.traverse(3)
				.repeat(s);
		CollectionProducer pb = cp(b)
				.traverse(2)
				.enumerate(3, 1)
				.repeat(s);

		Producer<PackedCollection> product = multiply(pa, pb).sum(4);

		Evaluable<PackedCollection> ev = product.get();
		PackedCollection enumerated = ev.evaluate().reshape(shape(c, h, s, s));

		for (int p = 0; p < c; p++) {
			for (int n = 0; n < h; n++) {
				for (int i = 0; i < s; i++) {
					for (int j = 0; j < s; j++) {
						double total = 0.0;

						for (int k = 0; k < d; k++) {
							total += a.valueAt(p, n, k, i) * b.valueAt(p, n, k, j);
						}

						assertEquals(total, enumerated.valueAt(p, n, i, j));
					}
				}
			}
		}
	}

	/**
	 * Tests 2D enumeration with third product variant.
	 */
	@Test(timeout = 30000)
	public void enumerate2dProduct3() {
		int c = 2;
		int h = 6;
		int d = 4;
		int s1 = 5;
		int s2 = 3;

		PackedCollection a = new PackedCollection(c, h, d, s1).randFill();
		PackedCollection b = new PackedCollection(c, h, d, s2).randFill();

		CollectionProducer pa = cp(a)
				.traverse(2)
				.enumerate(3, 1)
				.traverse(3)
				.repeat(s2);
		CollectionProducer pb = cp(b)
				.traverse(2)
				.enumerate(3, 1)
				.repeat(s1);

		Producer<PackedCollection> product = multiply(pa, pb).sum(4);

		Evaluable<PackedCollection> ev = product.get();
		PackedCollection enumerated = ev.evaluate().reshape(shape(c, h, s1, s2));

		for (int p = 0; p < c; p++) {
			for (int n = 0; n < h; n++) {
				for (int i = 0; i < s1; i++) {
					for (int j = 0; j < s2; j++) {
						double total = 0.0;

						for (int k = 0; k < d; k++) {
							total += a.valueAt(p, n, k, i) * b.valueAt(p, n, k, j);
						}

						assertEquals(total, enumerated.valueAt(p, n, i, j));
					}
				}
			}
		}
	}

	/**
	 * Tests 2D enumeration with fourth product variant.
	 */
	@Test(timeout = 30000)
	public void enumerate2dProduct4() {
		int c = 2;
		int h = 6;
		int d = 4;
		int s1 = 3;
		int s2 = 3;

		PackedCollection a = new PackedCollection(c, h, s1, s2).randFill();
		PackedCollection b = new PackedCollection(c, h, d, s2).randFill();

		CollectionProducer pa = cp(a)
				.traverse(4)
				.repeat(d);
		CollectionProducer pb = cp(b)
				.traverse(2)
				.enumerate(3, 1)
				.traverse(2)
				.repeat(s1);

		Producer<PackedCollection> product = multiply(pa, pb)
				.reshape(shape(c, h, s1, s2, d))
				.traverse(3)
				.enumerate(4, 1)
				.sum(4);

		Evaluable<PackedCollection> ev = product.get();
		PackedCollection enumerated = ev.evaluate().reshape(shape(c, h, s1, d));

		for (int p = 0; p < c; p++) {
			for (int n = 0; n < h; n++) {
				for (int i = 0; i < s1; i++) {
					for (int j = 0; j < d; j++) {
						double total = 0.0;

						for (int k = 0; k < s2; k++) {
							total += a.valueAt(p, n, i, k) * b.valueAt(p, n, j, k);
						}

						assertEquals(total, enumerated.valueAt(p, n, i, j));
					}
				}
			}
		}
	}

	/**
	 * Tests diagonal enumeration.
	 */
	@Test(timeout = 30000)
	public void enumerateDiagonal() {
		PackedCollection input = new PackedCollection(shape(12)).fill(1);
		CollectionProducer diagonal = diagonal(cp(input)).traverse(0);
		CollectionProducer sum = diagonal.enumerate(1, 3).traverse(2).sum();

		PackedCollection out = sum.get().evaluate().traverse(1);
		log(out.getShape());
		out.print();

		for (int i = 0; i < 4; i++) {
			for (int j = 0; j < 12; j++) {
				if (i == j / 3) {
					assertEquals(1.0, out.valueAt(i, j));
				} else {
					assertEquals(0.0, out.valueAt(i, j));
				}
			}
		}
	}

	/**
	 * Tests strided 2D product enumeration.
	 */
	@Test(timeout = 30000)
	public void stride2dProduct() {
		Tensor<Double> t = tensor(shape(8, 10));
		PackedCollection input = t.pack();

		PackedCollection filter = tensor(shape(9, 8, 2), (int[] c) -> {
			int i = c[0], j = c[1], k = c[2];
			return i == 0 || i == 8 || j == 0 || j == 7 || k == 0 || k == 1;
		}).pack();

		Producer<PackedCollection> stride =
				enumerate(1, 2, 1, p(input))
						.traverse(0)
						.multiply(p(filter));
		Evaluable<PackedCollection> ev = stride.get();
		PackedCollection enumerated = ev.evaluate().reshape(shape(9, 8, 2));

		log(String.valueOf(enumerated.getShape()));

		for (int i = 0; i < 9; i++) {
			for (int j = 0; j < 8; j++) {
				for (int k = 0; k < 2; k++) {
					Assert.assertEquals(input.toDouble(input.getShape().index(j, i + k)) *
									filter.toDouble(filter.getShape().index(i, j, k)),
							enumerated.toDouble(enumerated.getShape().index(i, j, k)), 0.0001);
				}
			}
		}
	}

	/**
	 * Tests double enumeration with small dimensions.
	 */
	@Test(timeout = 30000)
	public void enumerateTwiceSmall() {
		PackedCollection input = tensor(shape(4, 4)).pack();

		CollectionProducer convY = c(p(input))
				.enumerate(1, 2, 2);
		PackedCollection output = convY.get().evaluate();
		log(String.valueOf(output.getShape()));

		CollectionProducer convX = c(traverse(0, p(output)))
				.enumerate(1, 2, 2);
		output = convX.get().evaluate();
		log(String.valueOf(output.getShape()));

		for (int i = 0; i < 2; i++) {
			for (int j = 0; j < 2; j++) {
				for (int k = 0; k < 2; k++) {
					for (int l = 0; l < 2; l++) {
						double expected = input.toDouble(input.getShape().index(i * 2 + k, j * 2 + l));
						double actual = output.toDouble(output.getShape().index(i, j, k, l));
						if (verboseLogs)
							log(expected + " vs " + actual);
						Assert.assertEquals(expected, actual, 0.0001);
					}
				}
			}
		}
	}

	/**
	 * Tests double enumeration with small dimensions.
	 */
	@Test(timeout = 30000)
	public void doubleEnumerateSmall() {
		int r = 4;
		int c = 4;
		int w = 2;
		int s = 2;

		PackedCollection input = tensor(shape(r, c)).pack();

		CollectionProducer conv = c(p(input))
				.enumerate(1, w, s)
				.enumerate(1, w, s);
		PackedCollection output = conv.get().evaluate();
		log(String.valueOf(output.getShape()));

		for (int i = 0; i < r; i += s) {
			for (int j = 0; j < c; j += s) {
				log("i: " + i + " j: " + j);
				for (int k = 0; k < w; k++) {
					for (int l = 0; l < w; l++) {
						double expected = input.valueAt(i + k, j + l);
						double actual = output.valueAt(i / s, j / s, k, l);
						if (verboseLogs)
							log(expected + " vs " + actual);
						assertEquals(expected, actual);
					}
				}
			}
		}
	}

	/**
	 * Tests single 4D enumeration.
	 */
	@Test(timeout = 30000)
	public void singleEnumerate4d() {
		int n = 2;
		int c = 5;
		int h = 10;
		int w = 6;
		int x = 3;
		int s = 1;

		int pad = x - 1;

		PackedCollection input =
				new PackedCollection(shape(n, c, h, w))
//							.fill(pos -> pos[2] + 0.1 * pos[3])
						.randFill();
		log(input.getShape());

		CollectionProducer conv =
				c(p(input))
						.traverse(2)
						.enumerate(3, x, s);
		PackedCollection output = conv.get().evaluate();
		log(output.getShape());

		for (int np = 0; np < n; np++) {
			for (int cp = 0; cp < c; cp++) {
				for (int i = 0; i < h; i += s) {
					for (int j = 0; j + pad < w; j += s) {
						if (verboseLogs)
							log("i: " + i + " j: " + j);

						for (int k = 0; k < x; k++) {
							if (verboseLogs)
								log("(" + np + "," + cp + "," + i + "," + (j + k) + ") -> " +
										"(" + np + "," + cp + "," + (j / s) + "," + i + "," + k + ")");

							if ((j / s) >= output.getShape().length(2)) {
								throw new IllegalArgumentException();
							}

							double expected = input.valueAt(np, cp, i, j + k);
							double actual = output.valueAt(np, cp, j / s, i, k);
							if (verboseLogs)
								log("\t" + expected + " vs " + actual);

							assertEquals(expected, actual);
						}
					}
				}
			}
		}
	}


	/**
	 * Tests double 4D enumeration.
	 */
	@Test(timeout = 30000)
	public void doubleEnumerate4d() {
		int n = 2;
		int c = 5;
		int h = 6;
		int w = 6;
		int x = 3;
		int s = 1;

		int pad = x - 1;

		PackedCollection input =
				new PackedCollection(shape(n, c, h, w))
						.randFill();

		CollectionProducer conv =
				c(p(input))
						.traverse(2)
						.enumerate(3, x, s)
						.enumerate(3, x, s);
		PackedCollection output = conv.get().evaluate();
		log(String.valueOf(output.getShape()));

		for (int np = 0; np < n; np++) {
			for (int cp = 0; cp < c; cp++) {
				for (int i = 0; i + pad < h; i += s) {
					for (int j = 0; j + pad < w; j += s) {
						log("i: " + i + " j: " + j);

						for (int k = 0; k < x; k++) {
							for (int l = 0; l < x; l++) {
								double expected = input.valueAt(np, cp, i + k, j + l);
								double actual = output.valueAt(np, cp, i / s, j / s, k, l);
								if (verboseLogs)
									log(expected + " vs " + actual);
								assertEquals(expected, actual);
							}
						}
					}
				}
			}
		}
	}

	/**
	 * Tests double enumeration.
	 */
	@Test(timeout = 30000)
	public void enumerateTwice() {
		PackedCollection input = tensor(shape(10, 10)).pack();

		verboseLog(() -> {
			CollectionProducer convY = c(p(input))
					.enumerate(1, 3, 1);
			PackedCollection output = convY.get().evaluate();
			log(String.valueOf(output.getShape()));

			CollectionProducer convX = c(traverse(0, p(output)))
					.enumerate(1, 3, 1);
			output = convX.get().evaluate();
			log(String.valueOf(output.getShape()));

			for (int i = 0; i < 8; i++) {
				for (int j = 0; j < 8; j++) {
					for (int k = 0; k < 3; k++) {
						for (int l = 0; l < 3; l++) {
							double expected = input.valueAt(i + k, j + l);
							double actual = output.valueAt(i, j, k, l);
							if (verboseLogs)
								log(expected + " vs " + actual);
							assertEquals(expected, actual);
						}
					}
				}
			}
		});
	}

	/**
	 * Tests double strided 2D product.
	 */
	// @Test(timeout = 30000)
	public void doubleStride2dProduct() {
		Tensor<Double> t = tensor(shape(8, 10));
		PackedCollection input = t.pack();

		PackedCollection filter = tensor(shape(9, 8, 2), (int[] c) -> {
			int i = c[0], j = c[1], k = c[2];
			return i == 0 || i == 8 || j == 0 || j == 7 || k == 0 || k == 1;
		}).pack();

		c(p(input))
				.enumerate(0, 3, 1)
				.enumerate(1, 3, 1)
				.multiply(c(p(filter)));
	}
}
