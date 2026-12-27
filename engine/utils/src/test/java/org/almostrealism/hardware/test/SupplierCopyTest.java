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

import io.almostrealism.profile.OperationInfo;
import io.almostrealism.relation.Countable;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.DynamicProducerForMemoryData;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.MemoryDataFeatures;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.benchmark.KernelBindingRecorder;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.mem.MemoryDataCopy;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Verifies {@link MemoryDataFeatures#copy(String, Supplier, Supplier, int)}, and the
 * {@link Assignment} between counted {@link DynamicProducerForMemoryData}s that it creates when
 * {@link MemoryDataFeatures#enableAssignmentCopy} is on. That setting is fixed when the interface is
 * initialized, so the tests of the assignment build it with {@link #supplierAssignment}, and those
 * of {@code copy} hold for either value. The assignment has one kernel thread per element, so a copy
 * longer than {@link ScopeSettings#maxStatements} is a kernel of the same size as a short one; the
 * memory each supplier returns is resolved every time the copy runs; offsets of the supplied memory
 * are honored; it writes what a {@link MemoryDataCopy} writes; and it orders
 * correctly against a computation that reads its destination in the same {@link OperationList}.
 */
public class SupplierCopyTest extends TestSuiteBase {

	/**
	 * Creates the {@link Assignment} between the memory of two suppliers, one thread per element.
	 *
	 * @param length the number of elements to copy
	 * @param target supplier of the destination memory
	 * @param source supplier of the source memory
	 * @return the assignment
	 */
	private Assignment<MemoryData> supplierAssignment(int length, Supplier<MemoryData> target,
													  Supplier<MemoryData> source) {
		return a(1, new DynamicProducerForMemoryData<>(target, length),
				new DynamicProducerForMemoryData<>(source, length));
	}

	/**
	 * A copy of more elements than an assignment may write with one thread is created and runs
	 * correctly.
	 */
	@Test(timeout = 120000)
	public void copyLongerThanMaxStatements() {
		int n = 2 * ScopeSettings.maxStatements + 3;

		try (PackedCollection src = new PackedCollection(n);
			 PackedCollection dst = new PackedCollection(n)) {
			integers(0, n).into(src.traverseEach()).evaluate();

			supplierAssignment(n,() -> dst, () -> src).get().run();
			Assert.assertArrayEquals(src.toArray(), dst.toArray(), 0.0);
		}
	}

	/**
	 * The suppliers are called each time the copy runs, so one compiled copy moves whichever
	 * memory they return at that time.
	 */
	@Test(timeout = 120000)
	public void suppliersResolvedOnEachRun() {
		int n = 64;

		try (PackedCollection first = new PackedCollection(n);
			 PackedCollection second = new PackedCollection(n);
			 PackedCollection dst = new PackedCollection(n)) {
			integers(0, n).into(first.traverseEach()).evaluate();
			integers(0, n).multiply(-2.0).into(second.traverseEach()).evaluate();

			AtomicReference<MemoryData> source = new AtomicReference<>(first);
			Runnable copy = supplierAssignment(n,() -> dst, source::get).get();

			copy.run();
			Assert.assertArrayEquals(first.toArray(), dst.toArray(), 0.0);

			source.set(second);
			copy.run();
			Assert.assertArrayEquals(second.toArray(), dst.toArray(), 0.0);
		}
	}

	/**
	 * A copy between ranges of larger collections reads and writes at the ranges' offsets and
	 * leaves the elements outside the destination range untouched.
	 */
	@Test(timeout = 120000)
	public void copyBetweenRanges() {
		int n = 100;

		try (PackedCollection src = new PackedCollection(3 * n);
			 PackedCollection dst = new PackedCollection(3 * n)) {
			integers(0, 3 * n).add(1.0).into(src.traverseEach()).evaluate();

			PackedCollection from = src.range(shape(n), 2 * n);
			PackedCollection to = dst.range(shape(n), n / 2);

			supplierAssignment(n,() -> to, () -> from).get().run();

			double[] result = dst.toArray();
			for (int i = 0; i < result.length; i++) {
				boolean inRange = i >= n / 2 && i < n / 2 + n;
				double expected = inRange ? 2 * n + (i - n / 2) + 1.0 : 0.0;
				Assert.assertEquals("element " + i, expected, result[i], 0.0);
			}
		}
	}

	/**
	 * A copy into a range of a larger collection writes exactly what a {@link MemoryDataCopy} of the
	 * same suppliers writes, for a length longer than {@link ScopeSettings#maxStatements}.
	 */
	@Test(timeout = 120000)
	public void matchesMemoryDataCopy() {
		int n = ScopeSettings.maxStatements + 17;

		try (PackedCollection source = integers(0, n).multiply(0.5).add(3.0).evaluate();
			 PackedCollection viaCopy = new PackedCollection(n + 5);
			 PackedCollection viaMemoryCopy = new PackedCollection(n + 5)) {
			PackedCollection copyTarget = viaCopy.range(shape(n), 5);
			PackedCollection memoryCopyTarget = viaMemoryCopy.range(shape(n), 5);

			supplierAssignment(n, () -> copyTarget, () -> source).get().run();
			new MemoryDataCopy("parity memory copy", () -> source, () -> memoryCopyTarget, n)
					.get().run();

			Assert.assertArrayEquals(viaMemoryCopy.toArray(), viaCopy.toArray(), 0.0);
			Assert.assertEquals(3.0 + 0.5 * (n - 1), viaCopy.toDouble(n + 4), 0.0);
		}
	}

	/**
	 * A copy followed, in one {@link OperationList}, by a computation that reads the copy's
	 * destination sees the copied values.
	 */
	@Test(timeout = 120000)
	public void copyOrderedBeforeReader() {
		int n = 4096;

		try (PackedCollection src = new PackedCollection(n);
			 PackedCollection mid = new PackedCollection(n);
			 PackedCollection out = new PackedCollection(n)) {
			OperationList list = new OperationList("copy then double");
			list.add(supplierAssignment(n,() -> mid, () -> src));
			list.add(a(cp(out).each(), cp(mid).each().multiply(2.0)));

			Runnable run = list.get();

			for (int pass = 0; pass < 2; pass++) {
				integers(pass, n + pass).into(src.traverseEach()).evaluate();
				run.run();

				double[] result = out.toArray();
				for (int i = 0; i < n; i++) {
					Assert.assertEquals("pass " + pass + " element " + i,
							2.0 * (i + pass), result[i], 0.0);
				}
			}
		}
	}

	/**
	 * A {@link DynamicProducerForMemoryData} given an element count reports that count, so that
	 * a computation reading it runs one thread per element, while one created without a count
	 * keeps a count of one.
	 */
	@Test(timeout = 120000)
	public void countedDynamicProducerReportsCount() {
		try (PackedCollection memory = new PackedCollection(7)) {
			Assert.assertEquals(7, new DynamicProducerForMemoryData<MemoryData>(() -> memory, 7).getCountLong());
			Assert.assertEquals(1, new DynamicProducerForMemoryData<MemoryData>(() -> memory, 1).getCountLong());
			Assert.assertEquals(1, new DynamicProducerForMemoryData<MemoryData>(() -> memory).getCountLong());
		}
	}

	/**
	 * A {@link DynamicProducerForMemoryData} given an element count still reports a parallelism of
	 * one, because its function runs once per evaluation; the {@link Assignment} reading it is what
	 * runs one thread per element.
	 */
	@Test(timeout = 120000)
	public void countedDynamicProducerParallelismIsOne() {
		try (PackedCollection src = new PackedCollection(7);
			 PackedCollection dst = new PackedCollection(7)) {
			Assert.assertEquals(1, new DynamicProducerForMemoryData<MemoryData>(() -> src, 7).getParallelism());

			Assignment<MemoryData> copy = supplierAssignment(7,() -> dst, () -> src);
			Assert.assertEquals(7, copy.getParallelism());
		}
	}

	/**
	 * A {@link DynamicProducerForMemoryData} with a declared count has a signature that depends only
	 * on that count, whatever memory its supplier returns, including a declared count of one, and one
	 * created without a count has none.
	 */
	@Test(timeout = 120000)
	public void countedDynamicProducerSignature() {
		try (PackedCollection first = new PackedCollection(7);
			 PackedCollection second = new PackedCollection(9)) {
			String seven = new DynamicProducerForMemoryData<MemoryData>(() -> first, 7).signature();
			Assert.assertNotNull(seven);
			Assert.assertEquals(seven, new DynamicProducerForMemoryData<MemoryData>(() -> second, 7).signature());
			Assert.assertNotEquals(seven, new DynamicProducerForMemoryData<MemoryData>(() -> second, 9).signature());

			String one = new DynamicProducerForMemoryData<MemoryData>(() -> first, 1).signature();
			Assert.assertNotNull(one);
			Assert.assertNotEquals(seven, one);
			Assert.assertEquals(one, new DynamicProducerForMemoryData<MemoryData>(() -> second, 1).signature());
			Assert.assertNull(new DynamicProducerForMemoryData<MemoryData>(() -> first).signature());
		}
	}

	/** A count below one is rejected rather than producing an empty or negative traversal. */
	@Test(timeout = 120000)
	public void countedDynamicProducerRejectsCountBelowOne() {
		assertCountRejected(0);
		assertCountRejected(-4);
		assertCountRejected(Long.MIN_VALUE);
	}

	/**
	 * Asserts that a {@link DynamicProducerForMemoryData} cannot be created with the given count.
	 *
	 * @param count the count that must be rejected
	 */
	private static void assertCountRejected(long count) {
		try {
			new DynamicProducerForMemoryData<MemoryData>(() -> null, count);
			Assert.fail("count " + count + " was accepted");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(String.valueOf(count)));
		}
	}

	/**
	 * The name given to a copy is its short description, whether it is given suppliers or producers,
	 * and a copy without a name does not have that description.
	 */
	@Test(timeout = 120000)
	public void copyNameIsShortDescription() {
		try (PackedCollection src = new PackedCollection(4);
			 PackedCollection dst = new PackedCollection(4)) {
			Supplier<Runnable> named = copy("named copy", () -> src, () -> dst, 4);
			Assert.assertEquals("named copy", ((OperationInfo) named).getMetadata().getShortDescription());
			Assert.assertEquals(4, ((Countable) named).getCountLong());

			Supplier<Runnable> producers = copy("named copy", p(src), p(dst), 4);
			Assert.assertEquals("named copy", ((OperationInfo) producers).getMetadata().getShortDescription());

			Supplier<Runnable> unnamed = copy(() -> src, () -> dst, 4);
			Assert.assertNotEquals("named copy", ((OperationInfo) unnamed).getMetadata().getShortDescription());
		}
	}

	/**
	 * A copy is an {@link Assignment} unless the {@code AR_HARDWARE_ASSIGNMENT_COPY} property
	 * disables it, in which case it is a {@link MemoryDataCopy}, whether it is given suppliers or
	 * producers.
	 */
	@Test(timeout = 60000)
	public void copyIsAssignmentUnlessDisabled() {
		boolean expected = SystemUtils.isEnabled("AR_HARDWARE_ASSIGNMENT_COPY").orElse(true);
		Assert.assertEquals(expected, enableAssignmentCopy);

		Class<?> type = expected ? Assignment.class : MemoryDataCopy.class;

		try (PackedCollection src = new PackedCollection(4);
			 PackedCollection dst = new PackedCollection(4)) {
			Assert.assertEquals(type, copy(() -> src, () -> dst, 4).getClass());
			Assert.assertEquals(type, copy(p(src), p(dst), 4).getClass());
		}
	}

	/**
	 * A copy of more elements than one kernel thread may write is the same operation, with one unit
	 * of work per element, and has the same result whether it is given suppliers or producers.
	 */
	@Test(timeout = 120000)
	public void suppliersAndProducersCopyAlike() {
		int n = ScopeSettings.maxStatements + 9;

		try (PackedCollection src = new PackedCollection(n);
			 PackedCollection viaSuppliers = new PackedCollection(n);
			 PackedCollection viaProducers = new PackedCollection(n)) {
			integers(0, n).into(src.traverseEach()).evaluate();

			Supplier<Runnable> suppliers = copy("suppliers", () -> src, () -> viaSuppliers, n);
			Supplier<Runnable> producers = copy("producers", p(src), p(viaProducers), n);
			Assert.assertSame(suppliers.getClass(), producers.getClass());
			Assert.assertEquals(n, ((Countable) suppliers).getCountLong());
			Assert.assertEquals(n, ((Countable) producers).getCountLong());

			suppliers.get().run();
			producers.get().run();
			Assert.assertArrayEquals(src.toArray(), viaSuppliers.toArray(), 0.0);
			Assert.assertArrayEquals(src.toArray(), viaProducers.toArray(), 0.0);
		}
	}

	/** A copy of a computed producer writes the computed values. */
	@Test(timeout = 120000)
	public void computedProducerIsCopied() {
		int n = 300;

		try (PackedCollection dst = new PackedCollection(n)) {
			copy("computed", integers(0, n).multiply(0.5), p(dst), n).get().run();

			double[] result = dst.toArray();
			for (int i = 0; i < n; i++) {
				Assert.assertEquals("element " + i, 0.5 * i, result[i], 0.0);
			}
		}
	}

	/** A copy of more elements than its source or target has is rejected when it is created. */
	@Test(timeout = 120000)
	public void producersWithTooFewElementsAreRejected() {
		try (PackedCollection small = new PackedCollection(4);
			 PackedCollection large = new PackedCollection(8)) {
			Assert.assertThrows(IllegalArgumentException.class, () -> copy(p(small), p(large), 8));
			Assert.assertThrows(IllegalArgumentException.class, () -> copy(p(large), p(small), 8));
		}
	}

	/**
	 * A copy of fewer elements than its target has is rejected when it would be an {@link Assignment},
	 * which writes its whole destination, and otherwise writes only the requested leading elements.
	 */
	@Test(timeout = 120000)
	public void producerCopyIntoLongerTarget() {
		try (PackedCollection src = integers(1, 5).evaluate();
			 PackedCollection dst = new PackedCollection(8)) {
			if (enableAssignmentCopy) {
				IllegalArgumentException e = Assert.assertThrows(IllegalArgumentException.class,
						() -> copy("partial", p(src), p(dst), 4));
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("Cannot copy 4"));
			} else {
				copy("partial", p(src), p(dst), 4).get().run();
				Assert.assertArrayEquals(new double[] { 1, 2, 3, 4, 0, 0, 0, 0 }, dst.toArray(), 0.0);
			}
		}
	}

	/**
	 * A copy into a range of a longer target writes that range and leaves the rest of the target as
	 * it was, which is how a caller writes part of a target whichever form of copy is used.
	 */
	@Test(timeout = 120000)
	public void producerCopyIntoRange() {
		try (PackedCollection src = integers(1, 5).evaluate();
			 PackedCollection dst = new PackedCollection(8).fill(9.0)) {
			copy("range", p(src), p(dst.range(shape(4), 2)), 4).get().run();
			Assert.assertArrayEquals(new double[] { 9, 9, 1, 2, 3, 4, 9, 9 }, dst.toArray(), 0.0);
		}
	}

	/**
	 * An assignment whose supplier returns fewer elements than it traverses fails with the reason,
	 * rather than accessing memory out of bounds or waiting forever for the argument.
	 */
	@Test(timeout = 60000)
	public void suppliedMemoryTooSmallFails() {
		try (PackedCollection small = new PackedCollection(4);
			 PackedCollection large = new PackedCollection(8)) {
			assertRunFails(supplierAssignment(8, () -> large, () -> small), IllegalArgumentException.class);
			assertRunFails(supplierAssignment(8, () -> small, () -> large), IllegalArgumentException.class);
		}
	}

	/** A failure raised by a supplier reaches the thread that runs the assignment. */
	@Test(timeout = 60000)
	public void supplierFailureReachesCaller() {
		try (PackedCollection dst = new PackedCollection(8)) {
			assertRunFails(supplierAssignment(8, () -> dst, () -> {
				throw new IllegalStateException("no source");
			}), IllegalStateException.class);
		}
	}

	/**
	 * Asserts that running the given assignment fails with a failure of the given type, directly or
	 * as the cause of a {@link HardwareException}, depending on whether its arguments are evaluated
	 * on the calling thread.
	 *
	 * @param assignment the assignment to run
	 * @param failure    the expected type of failure
	 */
	private static void assertRunFails(Assignment<MemoryData> assignment, Class<? extends Exception> failure) {
		Runnable run = assignment.get();
		RuntimeException thrown = Assert.assertThrows(RuntimeException.class, run::run);
		Throwable reason = thrown instanceof HardwareException ? thrown.getCause() : thrown;
		Assert.assertTrue(String.valueOf(reason), failure.isInstance(reason));
	}

	/**
	 * Two assignments between suppliers of equal length share one compiled kernel, each with its own
	 * memory, and one of another length does not use that kernel.
	 */
	@Test(timeout = 120000)
	public void equalSupplierCopiesShareKernel() {
		KernelBindingRecorder recorder = new KernelBindingRecorder();
		Hardware.getLocalHardware().getComputer().evictAllInstructions();
		recorder.install();

		try (PackedCollection a = new PackedCollection(6).fill(3.0);
			 PackedCollection b = new PackedCollection(6).fill(7.0);
			 PackedCollection first = new PackedCollection(6);
			 PackedCollection second = new PackedCollection(6);
			 PackedCollection shorter = new PackedCollection(6)) {
			supplierAssignment(6, () -> first, () -> a).get().run();
			supplierAssignment(6, () -> second, () -> b).get().run();
			supplierAssignment(5, () -> shorter, () -> b).get().run();

			List<KernelBindingRecorder.Kernel> kernels = recorder.drain().getKernels();
			Assert.assertEquals(3, kernels.size());
			Assert.assertTrue(kernels.get(0).isCompiled());
			Assert.assertFalse(kernels.get(1).isCompiled());
			Assert.assertTrue(kernels.get(2).isCompiled());

			Assert.assertArrayEquals(a.toArray(), first.toArray(), 0.0);
			Assert.assertArrayEquals(b.toArray(), second.toArray(), 0.0);
			Assert.assertArrayEquals(new double[] { 7, 7, 7, 7, 7, 0 }, shorter.toArray(), 0.0);
		} finally {
			recorder.uninstall();
		}
	}

	/**
	 * Two single-element assignments between suppliers share one compiled kernel, each with its own
	 * memory, because a declared count of one is a count like any other.
	 */
	@Test(timeout = 120000)
	public void singleElementSupplierCopiesShareKernel() {
		KernelBindingRecorder recorder = new KernelBindingRecorder();
		Hardware.getLocalHardware().getComputer().evictAllInstructions();
		recorder.install();

		try (PackedCollection a = new PackedCollection(1).fill(3.0);
			 PackedCollection b = new PackedCollection(1).fill(7.0);
			 PackedCollection first = new PackedCollection(1);
			 PackedCollection second = new PackedCollection(1)) {
			supplierAssignment(1, () -> first, () -> a).get().run();
			supplierAssignment(1, () -> second, () -> b).get().run();

			List<KernelBindingRecorder.Kernel> kernels = recorder.drain().getKernels();
			Assert.assertEquals(2, kernels.size());
			Assert.assertTrue(kernels.get(0).isCompiled());
			Assert.assertFalse(kernels.get(1).isCompiled());

			Assert.assertEquals(3.0, first.toDouble(0), 0.0);
			Assert.assertEquals(7.0, second.toDouble(0), 0.0);
		} finally {
			recorder.uninstall();
		}
	}

	/**
	 * A kernel compiled for a copy between whole collections is reused by a copy of equal length
	 * between ranges at nonzero offsets into larger collections, and the reused kernel reads and
	 * writes at those offsets, because the offset of supplied memory is a run-time argument rather
	 * than part of the compiled kernel.
	 */
	@Test(timeout = 120000)
	public void sharedKernelHonorsOffsetsOfSuppliedMemory() {
		int n = 6;
		KernelBindingRecorder recorder = new KernelBindingRecorder();

		try (PackedCollection a = new PackedCollection(n).fill(3.0);
			 PackedCollection whole = new PackedCollection(n);
			 PackedCollection src = new PackedCollection(4 * n);
			 PackedCollection dst = new PackedCollection(4 * n)) {
			integers(0, 4 * n).add(1.0).into(src.traverseEach()).evaluate();
			PackedCollection from = src.range(shape(n), 3 * n);
			PackedCollection to = dst.range(shape(n), n + 1);

			Hardware.getLocalHardware().getComputer().evictAllInstructions();
			recorder.install();

			supplierAssignment(n, () -> whole, () -> a).get().run();
			supplierAssignment(n, () -> to, () -> from).get().run();

			List<KernelBindingRecorder.Kernel> kernels = recorder.drain().getKernels();
			Assert.assertEquals(2, kernels.size());
			Assert.assertTrue(kernels.get(0).isCompiled());
			Assert.assertFalse(kernels.get(1).isCompiled());

			Assert.assertArrayEquals(a.toArray(), whole.toArray(), 0.0);

			double[] result = dst.toArray();
			for (int i = 0; i < result.length; i++) {
				boolean inRange = i >= n + 1 && i < 2 * n + 1;
				double expected = inRange ? 3 * n + (i - n - 1) + 1.0 : 0.0;
				Assert.assertEquals("element " + i, expected, result[i], 0.0);
			}
		} finally {
			recorder.uninstall();
		}
	}

	/**
	 * An assignment whose source and destination are the same producer does not provide its kernel to
	 * an assignment of the same length between two different producers, which would then lose one.
	 */
	@Test(timeout = 120000)
	public void selfAssignmentDoesNotShareItsKernel() {
		Hardware.getLocalHardware().getComputer().evictAllInstructions();

		try (PackedCollection self = new PackedCollection(6).fill(1.0);
			 PackedCollection src = new PackedCollection(6).fill(4.0);
			 PackedCollection dst = new PackedCollection(6)) {
			DynamicProducerForMemoryData<MemoryData> both = new DynamicProducerForMemoryData<>(() -> self, 6);
			a(1, both, both).get().run();
			supplierAssignment(6, () -> dst, () -> src).get().run();

			Assert.assertArrayEquals(src.toArray(), dst.toArray(), 0.0);
			Assert.assertEquals(1.0, self.toDouble(0), 0.0);
		}
	}
}
