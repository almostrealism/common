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
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.DynamicProducerForMemoryData;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.MemoryDataFeatures;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.mem.MemoryDataCopy;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Verifies {@link MemoryDataFeatures#assignmentCopy(String, Supplier, Supplier, int)}, the
 * {@link Assignment} that {@link MemoryDataFeatures#copy(String, Supplier, Supplier, int)} creates
 * when {@link MemoryDataFeatures#enableAssignmentCopy} is on. It has one kernel thread per element,
 * so a copy longer than {@link ScopeSettings#maxStatements} is a kernel of the same size as a
 * short one; the memory each supplier returns is resolved every time the copy runs; offsets of the
 * supplied memory are honored; it writes what a {@link MemoryDataCopy} writes; and it orders
 * correctly against a computation that reads its destination in the same {@link OperationList}.
 */
public class SupplierCopyTest extends TestSuiteBase {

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

			assignmentCopy("long copy", () -> src, () -> dst, n).get().run();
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
			Runnable copy = assignmentCopy("dynamic copy", source::get, () -> dst, n).get();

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

			assignmentCopy("range copy", () -> from, () -> to, n).get().run();

			double[] result = dst.toArray();
			for (int i = 0; i < result.length; i++) {
				boolean inRange = i >= n / 2 && i < n / 2 + n;
				double expected = inRange ? 2 * n + (i - n / 2) + 1.0 : 0.0;
				Assert.assertEquals("element " + i, expected, result[i], 0.0);
			}
		}
	}

	/**
	 * A copy of a computed source, evaluated by its supplier each time the copy runs, into a range
	 * of a larger collection writes exactly what a {@link MemoryDataCopy} of the same suppliers
	 * writes, for a length longer than {@link ScopeSettings#maxStatements}.
	 */
	@Test(timeout = 120000)
	public void matchesMemoryDataCopy() {
		int n = ScopeSettings.maxStatements + 17;

		try (PackedCollection viaCopy = new PackedCollection(n + 5);
			 PackedCollection viaMemoryCopy = new PackedCollection(n + 5)) {
			Evaluable<PackedCollection> source = integers(0, n).multiply(0.5).add(3.0).get();
			PackedCollection copyTarget = viaCopy.range(shape(n), 5);
			PackedCollection memoryCopyTarget = viaMemoryCopy.range(shape(n), 5);

			assignmentCopy("parity copy", source::evaluate, () -> copyTarget, n).get().run();
			new MemoryDataCopy("parity memory copy", source::evaluate, () -> memoryCopyTarget, n)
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
			list.add(assignmentCopy("copy to mid", () -> src, () -> mid, n));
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

			Assignment<MemoryData> copy = assignmentCopy("parallelism copy", () -> src, () -> dst, 7);
			Assert.assertEquals(7, copy.getParallelism());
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
	 * The name given to a copy becomes the short description of the {@link Assignment}, and a
	 * copy without a name keeps the assignment's own description.
	 */
	@Test(timeout = 120000)
	public void copyNameIsShortDescription() {
		try (PackedCollection src = new PackedCollection(4);
			 PackedCollection dst = new PackedCollection(4)) {
			Assignment<MemoryData> named = assignmentCopy("named copy", () -> src, () -> dst, 4);
			Assert.assertEquals("named copy", named.getMetadata().getShortDescription());
			Assert.assertEquals(4, named.getCountLong());

			Assignment<MemoryData> unnamed = assignmentCopy(null, () -> src, () -> dst, 4);
			Assert.assertNotEquals("named copy", unnamed.getMetadata().getShortDescription());
		}
	}
}
