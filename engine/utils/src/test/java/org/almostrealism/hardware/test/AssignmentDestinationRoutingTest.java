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

package org.almostrealism.hardware.test;

import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerComputation;
import org.almostrealism.collect.ExplicitIndexTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.PackedCollectionRepeat;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.hardware.AcceleratedComputationOperation;
import org.almostrealism.hardware.AcceleratedOperation;
import org.almostrealism.hardware.DestinationEvaluable;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Validates how {@link Assignment#get()} routes a value that is a
 * {@link HardwareEvaluable} wrapping a kernel into a
 * provider destination. A wrapper whose result processor only re-views the kernel's result
 * without changing its layout (a reshape) may let the kernel write straight into the
 * destination; a wrapper whose result processor changes the layout (a repeat) may not, because
 * the kernel's own result is smaller than the destination and only the processed view holds
 * every element the assignment must write.
 */
public class AssignmentDestinationRoutingTest extends TestSuiteBase {

	/**
	 * Assigns a repeat of a kernel result into a destination the size of the repetition and
	 * verifies that every repeated element is written, not only the elements the kernel itself
	 * produces.
	 */
	@Test(timeout = 60000)
	public void repeatedKernelFillsDestination() {
		assertRepeatFillsDestination();
	}

	/**
	 * Repeats {@link #repeatedKernelFillsDestination()} with
	 * {@link PackedCollectionRepeat#enableShortCircuit} set, so that the repeat evaluates as a
	 * {@link HardwareEvaluable} whose result processor
	 * re-views the kernel's smaller result as the repetition. The assignment must not route the
	 * kernel straight into the destination and drop that processor.
	 */
	@Test(timeout = 60000)
	public void repeatResultProcessorFillsDestination() {
		boolean shortCircuit = PackedCollectionRepeat.enableShortCircuit;

		try {
			PackedCollectionRepeat.enableShortCircuit = true;
			assertRepeatFillsDestination();
		} finally {
			PackedCollectionRepeat.enableShortCircuit = shortCircuit;
		}
	}

	/**
	 * Assigns three repetitions of a doubled four-element collection into a twelve-element
	 * destination and asserts every element of every repetition.
	 */
	private void assertRepeatFillsDestination() {
		int n = 4;
		int r = 3;

		try (PackedCollection src = pack(1.0, 2.0, 3.0, 4.0);
			 PackedCollection dst = new PackedCollection(r * n)) {
			dst.fill(-1.0);

			CollectionProducer value = cp(src).multiply(2.0).repeat(r);
			a(p(dst.reshape(shape(r, n))), value).get().run();

			for (int i = 0; i < r; i++) {
				for (int j = 0; j < n; j++) {
					assertEquals(2.0 * src.toDouble(j), dst.toDouble(i * n + j));
				}
			}
		}
	}

	/**
	 * Assigns a reshape of an isolated kernel result into a destination of the reshaped size and
	 * verifies that every element is written in order. The isolated computation is its own
	 * dispatch whatever the assignment does, and a reshape does not change the layout, so the
	 * kernel evaluates straight into the destination rather than into memory a second kernel
	 * would copy.
	 */
	@Test(timeout = 60000)
	public void reshapedKernelFillsDestination() {
		int n = 6;

		try (PackedCollection src = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
			 PackedCollection dst = new PackedCollection(n)) {
			dst.fill(-1.0);

			CollectionProducer value = new ReshapeProducer(shape(2, 3), isolated(cp(src).multiply(2.0)));
			Runnable op = a(p(dst.reshape(shape(2, 3))), value).get();
			Assert.assertTrue("expected the reshape to evaluate into the destination, got " +
					op.getClass().getName(), op instanceof HardwareEvaluable);
			op.run();

			for (int i = 0; i < n; i++) {
				assertEquals(2.0 * src.toDouble(i), dst.toDouble(i));
			}
		}
	}

	/**
	 * Assigns a reshape of a computation that is not isolated and verifies that the assignment
	 * compiles to a single operation that inlines the computation, as on the base branch, and
	 * writes every element in order. Such an operation is {@link io.almostrealism.concurrent.Submittable}
	 * with a completion of its own, which a value evaluated straight into the destination is not.
	 */
	@Test(timeout = 60000)
	public void reshapedComputationCompilesWithAssignment() {
		int n = 6;

		try (PackedCollection src = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
			 PackedCollection dst = new PackedCollection(n)) {
			dst.fill(-1.0);

			CollectionProducer value = cp(src).multiply(2.0).reshape(shape(2, 3));
			Runnable op = a(p(dst.reshape(shape(2, 3))), value).get();
			Assert.assertTrue("expected the assignment to compile to one operation, got " +
					op.getClass().getName(), op instanceof AcceleratedComputationOperation);
			op.run();

			for (int i = 0; i < n; i++) {
				assertEquals(2.0 * src.toDouble(i), dst.toDouble(i));
			}
		}
	}

	/**
	 * Assigns a same-size traversal of an isolated kernel result into a regular destination and verifies
	 * that every element is written in order. A traversal changes only the axis along which the
	 * result is traversed, never which backing element holds which logical element, so the
	 * kernel still evaluates straight into the destination.
	 */
	@Test(timeout = 60000)
	public void traversedKernelFillsDestination() {
		int rows = 2;
		int cols = 3;

		try (PackedCollection src = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
			 PackedCollection dst = new PackedCollection(shape(rows, cols))) {
			dst.fill(-1.0);

			CollectionProducer value = new ReshapeProducer(1, isolated(cp(src.reshape(shape(rows, cols))).multiply(2.0)));
			Runnable op = a(p(dst.traverse(1)), value).get();
			Assert.assertTrue("expected the traversal to evaluate into the destination, got " +
					op.getClass().getName(), op instanceof HardwareEvaluable);
			op.run();

			for (int i = 0; i < rows * cols; i++) {
				assertEquals(2.0 * src.toDouble(i), dst.toDouble(i));
			}
		}
	}

	/**
	 * Assigns a reshape whose shape carries an {@link ExplicitIndexTraversalOrdering} reversing
	 * the kernel's result into a regular destination, and verifies that logical element
	 * {@code i} of the destination holds logical element {@code i} of the reshape. The reshape's
	 * result processor re-views the kernel's result through that ordering, so evaluating the
	 * kernel straight into the destination would store the values unreversed.
	 */
	@Test(timeout = 60000)
	public void orderedReshapeFillsDestination() {
		int n = 6;

		try (PackedCollection src = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
			 PackedCollection dst = new PackedCollection(n);
			 PackedCollection reversed = pack(5.0, 4.0, 3.0, 2.0, 1.0, 0.0)) {
			dst.fill(-1.0);

			CollectionProducer value = cp(src).multiply(2.0)
					.reshape(shape(n).withOrder(new ExplicitIndexTraversalOrdering(reversed)));
			a(p(dst), value).get().run();

			for (int i = 0; i < n; i++) {
				assertEquals(2.0 * src.toDouble(n - 1 - i), dst.toDouble(i));
			}
		}
	}

	/**
	 * Assigns a reshape of a kernel result into a destination whose shape carries a
	 * {@link ExplicitIndexTraversalOrdering} that reverses its backing memory, and verifies that
	 * every logical element of the destination holds the corresponding element of the value. The
	 * kernel writes its output in backing-memory order, so evaluating it straight into the view
	 * would store the values reversed; the assignment must write through the ordering instead.
	 */
	@Test(timeout = 60000)
	public void reshapedKernelFillsOrderedDestination() {
		assertOrderedDestinationFilled(true);
	}

	/**
	 * Repeats {@link #reshapedKernelFillsOrderedDestination()} for a value that is the kernel
	 * itself rather than a wrapper of it.
	 */
	@Test(timeout = 60000)
	public void kernelFillsOrderedDestination() {
		assertOrderedDestinationFilled(false);
	}

	/**
	 * Assigns a doubled six-element collection into a six-element view whose ordering maps
	 * logical index {@code i} to backing position {@code 5 - i}, and asserts each logical element
	 * of the view and each backing element.
	 *
	 * @param reshape whether the value is reshaped, so that it evaluates through a wrapper of
	 *                the kernel
	 */
	private void assertOrderedDestinationFilled(boolean reshape) {
		int n = 6;

		try (PackedCollection src = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
			 PackedCollection backing = new PackedCollection(n);
			 PackedCollection reversed = pack(5.0, 4.0, 3.0, 2.0, 1.0, 0.0)) {
			backing.fill(-1.0);

			PackedCollection view = new PackedCollection(shape(n), 0, backing, 0,
					new ExplicitIndexTraversalOrdering(reversed));
			Assert.assertNotNull("the destination should carry its ordering", view.getShape().getOrder());

			CollectionProducer value = cp(src).multiply(2.0);
			if (reshape) value = value.reshape(shape(n));

			a(p(view), value).get().run();

			for (int i = 0; i < n; i++) {
				assertEquals(2.0 * src.toDouble(i), view.toDouble(i));
				assertEquals(2.0 * src.toDouble(i), backing.toDouble(n - 1 - i));
			}
		}
	}

	/**
	 * Verifies that {@link HardwareEvaluable#getDestinationOperation()} follows every level of
	 * nested {@link HardwareEvaluable} to the innermost kernel, and returns null when a
	 * short-circuit at the outer or at an inner level replaces that kernel with a host evaluation.
	 */
	@Test(timeout = 60000)
	public void destinationOperationFollowsNestedWrappers() {
		try (PackedCollection result = new PackedCollection(4)) {
			Evaluable<PackedCollection> kernel = args -> result;
			Evaluable<PackedCollection> shortCircuit = args -> result;

			HardwareEvaluable<PackedCollection> inner = new HardwareEvaluable<>(() -> kernel, null, null, true);
			HardwareEvaluable<PackedCollection> outer = new HardwareEvaluable<>(() -> inner, null, null, true);

			Assert.assertSame(kernel, inner.getDestinationOperation());
			Assert.assertSame(kernel, outer.getDestinationOperation());

			inner.setShortCircuit(shortCircuit);
			Assert.assertNull(inner.getDestinationOperation());
			Assert.assertNull(outer.getDestinationOperation());

			inner.setShortCircuit(null);
			outer.setShortCircuit(shortCircuit);
			Assert.assertSame(kernel, inner.getDestinationOperation());
			Assert.assertNull(outer.getDestinationOperation());
		}
	}

	/**
	 * Verifies the identity defaults of {@link Evaluable#getDestinationOperation()},
	 * {@link Evaluable#viewDestination(Object)} and {@link Evaluable#viewResult(Object)}: an
	 * evaluable that is not a wrapper writes into the destination itself, and neither the
	 * destination nor the result is re-viewed.
	 */
	@Test(timeout = 60000)
	public void evaluableViewsDefaultToIdentity() {
		try (PackedCollection result = new PackedCollection(4)) {
			Evaluable<PackedCollection> kernel = args -> result;
			Object other = new Object();

			Assert.assertSame(kernel, kernel.getDestinationOperation());
			Assert.assertSame(result, kernel.viewDestination(result));
			Assert.assertSame(other, kernel.viewDestination(other));
			Assert.assertNull(kernel.viewDestination(null));
			Assert.assertSame(result, kernel.viewResult(result));
		}
	}

	/**
	 * Verifies that {@link HardwareEvaluable#viewDestination(Object)} applies the destination
	 * processor of the outer wrapper before that of the inner one, as
	 * {@link HardwareEvaluable#withDestination(org.almostrealism.hardware.MemoryBank)} hands the
	 * destination down, and that {@link HardwareEvaluable#viewResult(Object)} applies the result
	 * processor of the inner wrapper before that of the outer one, as a result is delivered back up.
	 * A destination that is not a memory bank passes the processors by, and a short-circuit does
	 * not change either view.
	 */
	@Test(timeout = 60000)
	public void viewsComposeThroughNestedWrappers() {
		try (PackedCollection result = new PackedCollection(shape(2, 3))) {
			Evaluable<PackedCollection> kernel = args -> result;
			List<String> applied = new ArrayList<>();

			HardwareEvaluable<PackedCollection> inner = new HardwareEvaluable<>(() -> kernel, null, null, true);
			HardwareEvaluable<PackedCollection> outer = new HardwareEvaluable<>(() -> inner, null, null, true);

			inner.setDestinationProcessor(d -> {
				applied.add("innerDestination");
				return ((PackedCollection) d).reshape(shape(6));
			});
			outer.setDestinationProcessor(d -> {
				applied.add("outerDestination");
				return ((PackedCollection) d).reshape(shape(3, 2));
			});
			inner.setResultProcessor(r -> {
				applied.add("innerResult");
				return r.reshape(shape(1, 6));
			});
			outer.setResultProcessor(r -> {
				applied.add("outerResult");
				return r.reshape(shape(6, 1));
			});

			PackedCollection destination = (PackedCollection) outer.viewDestination(result);
			Assert.assertEquals(List.of("outerDestination", "innerDestination"), applied);
			Assert.assertEquals(shape(6), destination.getShape());

			applied.clear();
			PackedCollection viewed = outer.viewResult(result);
			Assert.assertEquals(List.of("innerResult", "outerResult"), applied);
			Assert.assertEquals(shape(6, 1), viewed.getShape());

			applied.clear();
			Object other = new Object();
			Assert.assertSame(other, outer.viewDestination(other));
			Assert.assertTrue(applied.isEmpty());

			outer.setShortCircuit(args -> result);
			Assert.assertEquals(shape(6), ((PackedCollection) outer.viewDestination(result)).getShape());
			Assert.assertEquals(shape(6, 1), outer.viewResult(result).getShape());
		}
	}

	/**
	 * Verifies {@link PackedCollection#isRegularLayout()}: a plain collection, a reshape of it and
	 * a traversal of it are regular, while a view whose shape repeats its elements or whose
	 * ordering permutes them is not.
	 */
	@Test(timeout = 60000)
	public void regularLayoutRequiresIdentityMapping() {
		try (PackedCollection plain = new PackedCollection(shape(2, 3));
			 PackedCollection reversed = pack(5.0, 4.0, 3.0, 2.0, 1.0, 0.0)) {
			Assert.assertTrue(plain.isRegularLayout());
			Assert.assertTrue(plain.reshape(shape(6)).isRegularLayout());
			Assert.assertTrue(plain.traverse(1).isRegularLayout());

			Assert.assertFalse(plain.repeat(3).isRegularLayout());

			PackedCollection ordered = new PackedCollection(shape(6), 0, plain, 0,
					new ExplicitIndexTraversalOrdering(reversed));
			Assert.assertFalse(ordered.isRegularLayout());
		}
	}

	/**
	 * Returns the given computation marked as isolated, as the optimizer marks a computation that
	 * is evaluated as its own dispatch.
	 *
	 * @param computation the computation to isolate
	 * @return the isolated computation
	 */
	private static CollectionProducerComputation.IsolatedProcess isolated(CollectionProducer computation) {
		return new CollectionProducerComputation.IsolatedProcess(computation);
	}

	/**
	 * Assigns a constant into a destination held in JVM heap memory and verifies that every
	 * element receives the constant, and that the assignment writes the heap array directly
	 * rather than dispatching a kernel: the destination is host memory, so a kernel would only
	 * add compilation and staging of the destination through native memory.
	 */
	@Test(timeout = 60000)
	public void constantFillsHeapDestination() {
		int n = 5;

		try (PackedCollection dst = new PackedCollection(n)) {
			dst.reallocate(new JVMMemoryProvider());
			dst.fill(-1.0);

			Runnable op = a(p(dst), constant(shape(n), 3.0)).get();
			Assert.assertFalse("expected a direct write of the heap destination, got " +
					op.getClass().getName(), op instanceof DestinationEvaluable || op instanceof AcceleratedOperation);
			op.run();

			for (int i = 0; i < n; i++) {
				Assert.assertEquals(3.0, dst.toDouble(i), 0.0);
			}
		}
	}
}
