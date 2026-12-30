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

package org.almostrealism.collect.computations;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Test cases demonstrating usage patterns and behavior of {@link DynamicCollectionProducer}.
 * These tests validate the various constructor patterns, execution modes (kernel vs function),
 * and integration with input producers as documented in the class javadoc.
 *
 * @author Michael Murray
 */
public class DynamicCollectionProducerTest extends TestSuiteBase {
	/**
	 * Tests the simplest constructor that creates a collection with a static function.
	 * This validates the basic usage pattern shown in the class documentation.
	 */
	@Test(timeout = 10000)
	public void simpleStaticFunction() {
		TraversalPolicy shape = new TraversalPolicy(2, 3);

		// Create a producer that generates a collection filled with sequential values
		DynamicCollectionProducer producer =
				new DynamicCollectionProducer(shape, args -> {
					PackedCollection result = new PackedCollection(shape);
					int n = result.getMemLength();
					integers(1, n + 1).into(result.traverseEach()).evaluate();
					return result;
				});

		// Test basic properties
		assertEquals(shape, producer.getShape());
		assertEquals(6, producer.getOutputSize()); // 2 * 3 = 6
		assertTrue(producer.isFixedCount());

		// Test evaluation
		PackedCollection result = producer.get().evaluate();
		assertNotNull(result);
		assertEquals(shape, result.getShape());
		assertEquals(6, result.getMemLength());

		// Verify the sequential values
		for (int i = 0; i < 6; i++) {
			assertEquals(i + 1, result.toDouble(i));
		}
	}

	/**
	 * Tests the kernel vs non-kernel behavior by creating producers with different modes.
	 * This validates that the kernel parameter affects the execution path as documented.
	 */
	@Test(timeout = 10000)
	public void kernelVsNonKernelMode() {
		TraversalPolicy shape = new TraversalPolicy(2, 2);

		// Create function-mode producer (kernel=false)
		DynamicCollectionProducer functionProducer =
				new DynamicCollectionProducer(shape, args -> pack(shape, 1.0, 2.0, 3.0, 4.0), false);

		// Create kernel-mode producer (kernel=true) 
		DynamicCollectionProducer kernelProducer =
				new DynamicCollectionProducer(shape, args -> pack(shape, 1.0, 2.0, 3.0, 4.0), true);

		// Both should have the same basic properties
		assertEquals(shape, functionProducer.getShape());
		assertEquals(shape, kernelProducer.getShape());
		assertEquals(4, functionProducer.getOutputSize());
		assertEquals(4, kernelProducer.getOutputSize());

		// Both should be able to evaluate (though through different execution paths)
		PackedCollection functionResult = functionProducer.get().evaluate();
		PackedCollection kernelResult = kernelProducer.get().evaluate();

		assertNotNull(functionResult);
		assertNotNull(kernelResult);
		assertEquals(4, functionResult.getMemLength());
		assertEquals(4, kernelResult.getMemLength());
	}

	/**
	 * Tests the fixedCount parameter behavior.
	 * This validates that the fixedCount setting correctly affects the isFixedCount() method.
	 */
	@Test(timeout = 10000)
	public void fixedCountBehavior() {
		TraversalPolicy shape = new TraversalPolicy(3);

		// Create producer with fixed count
		DynamicCollectionProducer fixedProducer =
				new DynamicCollectionProducer(shape, args -> new PackedCollection(shape), false, true);

		// Create producer with non-fixed count
		DynamicCollectionProducer nonFixedProducer =
				new DynamicCollectionProducer(shape, args -> new PackedCollection(shape), false, false);

		assertTrue(fixedProducer.isFixedCount());
		assertFalse(nonFixedProducer.isFixedCount());
	}

	/**
	 * Tests reshape and traverse operations.
	 * This validates that the documented reshape and traverse methods work correctly.
	 */
	@Test(timeout = 10000)
	public void reshapeAndTraverse() {
		TraversalPolicy originalShape = new TraversalPolicy(2, 3);

		DynamicCollectionProducer producer =
				new DynamicCollectionProducer(originalShape, args -> new PackedCollection(originalShape));

		// Test reshape
		TraversalPolicy newShape = new TraversalPolicy(3, 2);
		CollectionProducer reshapedProducer = producer.reshape(newShape);
		assertNotNull(reshapedProducer);

		// Test traverse
		CollectionProducer traversedProducer = producer.traverse(0);
		assertNotNull(traversedProducer);

		// Original producer should be unchanged
		assertEquals(originalShape, producer.getShape());
	}

	/**
	 * Tests the producer-based input constructor.
	 * This validates the complex usage pattern with input dependencies as documented.
	 */
	@Test(timeout = 10000)
	public void inputBasedFunction() {
		TraversalPolicy shape = new TraversalPolicy(2);

		// Create a simple input producer that produces a constant collection
		Producer<PackedCollection> inputProducer = new DynamicCollectionProducer(
				shape, args -> pack(shape, 5.0, 10.0));

		// Create a producer that depends on the input producer
		// The function receives the input collections and creates a function that processes them
		DynamicCollectionProducer dependentProducer =
				new DynamicCollectionProducer(shape,
						inputs -> args -> {
							// inputs[0] is the result of evaluating inputProducer
							PackedCollection input = inputs[0];
							PackedCollection result = new PackedCollection(shape);
							// Double each value from the input
							a(cp(result), cp(input).multiply(2.0)).get().run();
							return result;
						},
						false, true, inputProducer);

		// Test evaluation
		PackedCollection result = dependentProducer.get().evaluate();
		assertNotNull(result);
		assertEquals(2, result.getMemLength());

		// Should contain doubled values: 5*2=10, 10*2=20
		double[] values = result.toArray();
		assertEquals(10.0, values[0]);
		assertEquals(20.0, values[1]);
	}

	/**
	 * The memory an argument is computed into belongs to the evaluation and is released with it,
	 * while a collection an argument only refers to is left alone.
	 */
	@Test(timeout = 30000)
	public void computedInputsAreReleased() {
		PackedCollection source = pack(1.0, 2.0);
		PackedCollection[] received = new PackedCollection[2];
		CollectionProducer producer = func(shape(2), in -> args -> {
			received[0] = in[0];
			received[1] = in[1];
			return cp(in[0]).add(cp(in[1])).evaluate();
		}, cp(source).multiply(3.0).reshape(shape(2)), cp(source));

		Assert.assertArrayEquals(new double[] { 4.0, 8.0 }, producer.evaluate().toArray(), 1e-6);
		assertTrue(received[0].isDestroyed());
		assertFalse(source.isDestroyed());
		Assert.assertArrayEquals(new double[] { 1.0, 2.0 }, source.toArray(), 1e-6);
	}

	/** An input that is the result, or that the result is a view of, is not released. */
	@Test(timeout = 30000)
	public void inputReturnedAsTheResultIsKept() {
		PackedCollection source = pack(1.0, 2.0);
		CollectionProducer same = func(shape(2), in -> args -> in[0], cp(source).multiply(3.0));
		Assert.assertArrayEquals(new double[] { 3.0, 6.0 }, same.evaluate().toArray(), 1e-6);

		CollectionProducer view = func(shape(1), in -> args -> in[0].range(shape(1), 1), cp(source).multiply(3.0));
		Assert.assertArrayEquals(new double[] { 6.0 }, view.evaluate().toArray(), 1e-6);
	}

	/** Optimizing a dynamic producer, or a computation that reads one, optimizes its arguments. */
	@Test(timeout = 30000)
	public void argumentsAreOptimized() {
		int[] optimized = new int[1];
		CollectionProducer argument = new DynamicCollectionProducer(shape(2), args -> pack(1.0, 2.0)) {
			@Override
			public ParallelProcess<Process<?, ?>, Evaluable<? extends PackedCollection>> optimize(ProcessContext ctx) {
				optimized[0]++;
				return super.optimize(ctx);
			}
		};

		CollectionProducer producer = func(shape(2),
				in -> args -> cp(in[0]).multiply(2.0).evaluate(), argument);
		Assert.assertArrayEquals(new double[] { 2.0, 4.0 }, producer.evaluate().toArray(), 1e-6);
		assertEquals(1, optimized[0]);

		Assert.assertArrayEquals(new double[] { 3.0, 5.0 }, producer.add(1.0).evaluate().toArray(), 1e-6);
		assertEquals(2, optimized[0]);
	}

	/**
	 * Computations that differ only in which dynamic producer they read share a signature, and so
	 * a kernel, when the producers have the same fixed shape, and each still reads its own.
	 */
	@Test(timeout = 30000)
	public void kernelsOfEqualShapesAreShared() {
		CollectionProducer first = func(shape(2, 3), args -> pack(1, 2, 3, 4, 5, 6).reshape(2, 3)).transpose();
		CollectionProducer second = func(shape(2, 3), args -> pack(7, 8, 9, 10, 11, 12).reshape(2, 3)).transpose();
		CollectionProducer other = func(shape(3, 2), args -> pack(1, 2, 3, 4, 5, 6).reshape(3, 2)).transpose();

		assertNotNull(Signature.of(first));
		Assert.assertEquals(Signature.of(first), Signature.of(second));
		Assert.assertNotEquals(Signature.of(first), Signature.of(other));
		Assert.assertNull(new DynamicCollectionProducer(shape(1), args -> pack(1.0), false, false).signature());

		Assert.assertArrayEquals(new double[] { 1, 4, 2, 5, 3, 6 }, first.evaluate().toArray(), 1e-6);
		Assert.assertArrayEquals(new double[] { 7, 10, 8, 11, 9, 12 }, second.evaluate().toArray(), 1e-6);
		Assert.assertArrayEquals(new double[] { 1, 3, 5, 2, 4, 6 }, other.evaluate().toArray(), 1e-6);
	}

	/**
	 * A computation that reads one dynamic producer twice does not lend its kernel to one that
	 * reads two producers of the same shape, nor the reverse: each reads its own values.
	 */
	@Test(timeout = 30000)
	public void oneProducerReadTwiceIsNotTwoProducers() {
		CollectionProducer a = func(shape(2), args -> pack(1.0, 2.0));
		CollectionProducer b = func(shape(2), args -> pack(10.0, 20.0));

		Assert.assertArrayEquals(new double[] { 2.0, 6.0 }, a.multiply(a.add(1.0)).evaluate().toArray(), 1e-6);
		Assert.assertArrayEquals(new double[] { 11.0, 42.0 }, a.multiply(b.add(1.0)).evaluate().toArray(), 1e-6);
		Assert.assertArrayEquals(new double[] { 110.0, 420.0 }, b.multiply(b.add(1.0)).evaluate().toArray(), 1e-6);

		// The reverse: the kernel of two producers is compiled first
		Assert.assertArrayEquals(new double[] { -9.0, -38.0 }, a.multiply(c(1.0).subtract(b)).evaluate().toArray(), 1e-6);
		Assert.assertArrayEquals(new double[] { 0.0, -2.0 }, a.multiply(c(1.0).subtract(a)).evaluate().toArray(), 1e-6);

		// Collections that already exist are read the same way
		CollectionProducer x = cp(pack(1.0, 2.0));
		CollectionProducer y = cp(pack(10.0, 20.0));
		Assert.assertArrayEquals(new double[] { 3.0, 8.0 }, x.multiply(x.add(2.0)).evaluate().toArray(), 1e-6);
		Assert.assertArrayEquals(new double[] { 12.0, 44.0 }, x.multiply(y.add(2.0)).evaluate().toArray(), 1e-6);
	}
}
