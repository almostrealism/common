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

import io.almostrealism.compute.Process;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.collect.CollectionVariable;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedOperation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.InstructionCacheCollisionException;
import org.almostrealism.hardware.KernelBindingListener;
import org.almostrealism.hardware.arguments.ProcessArgumentMap;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Coverage for the observation hooks the instruction-cache benchmark relies on: the
 * {@link KernelBindingListener} reports a compilation for the first of two structurally identical
 * computations and a reuse for the second, a dispatch for each evaluation and the aggregate copies
 * around it, and a collision is thrown as an {@link InstructionCacheCollisionException}.
 *
 * <p>Tests that assert a compilation evict the whole instruction cache first, because a
 * structurally identical computation evaluated earlier in the same JVM would otherwise be
 * reused.</p>
 */
public class KernelBindingListenerTest extends TestSuiteBase {

	/** Records every notification as a line of text. */
	private static class Recorder implements KernelBindingListener {
		/** The notifications, in order. */
		private final List<String> events = new ArrayList<>();

		@Override
		public synchronized void compiled(OperationMetadata metadata, String signature,
										  int kernelArguments, int foldedArguments, int aggregateLength) {
			events.add("compiled " + (signature != null) + " " + kernelArguments + " " +
					foldedArguments + " " + aggregateLength);
		}

		@Override
		public synchronized void reused(OperationMetadata metadata, String signature, int kernelArguments) {
			events.add("reused " + kernelArguments);
		}

		@Override
		public synchronized void dispatched(OperationMetadata metadata, boolean aggregating) {
			events.add("dispatched " + aggregating);
		}

		@Override
		public synchronized void aggregateCopied(boolean copyBack, int length) {
			events.add((copyBack ? "copyBack " : "copyIn ") + length);
		}

		/** Returns the notifications so far and forgets them. */
		synchronized List<String> drain() {
			List<String> result = new ArrayList<>(events);
			events.clear();
			return result;
		}
	}

	/** Builds {@code x * (y + 1)} over fresh small inputs, which fold into an aggregate. */
	private CollectionProducer computation(int length) {
		PackedCollection x = new PackedCollection(length).fill(2.0);
		PackedCollection y = new PackedCollection(length).fill(3.0);
		return cp(x).multiply(cp(y).add(1.0));
	}

	/**
	 * The first computation compiles a kernel with two folded inputs, the second structurally
	 * identical one reuses it, and each evaluation is one aggregating dispatch preceded by a
	 * copy into the aggregate for every folded input.
	 */
	@Test(timeout = 120000)
	public void reportsCompilationReuseDispatchAndCopies() {
		Recorder recorder = new Recorder();
		KernelBindingListener previous = AcceleratedOperation.bindingListener;
		AcceleratedOperation.bindingListener = recorder;

		try {
			Hardware.getLocalHardware().getComputer().evictAllInstructions();

			PackedCollection first = Process.optimized(computation(8)).get().evaluate();
			List<String> compiled = recorder.drain();
			log("firstEvents=" + compiled);

			PackedCollection second = Process.optimized(computation(8)).get().evaluate();
			List<String> reused = recorder.drain();
			log("secondEvents=" + reused);

			assertEquals(8.0, first.toDouble(0));
			assertEquals(8.0, second.toDouble(7));

			Assert.assertTrue(compiled.toString(), compiled.contains("compiled true 2 2 16"));
			Assert.assertTrue(compiled.toString(), compiled.contains("dispatched true"));
			Assert.assertEquals(compiled.toString(), 2, compiled.stream().filter("copyIn 8"::equals).count());

			Assert.assertTrue(reused.toString(), reused.contains("reused 2"));
			Assert.assertTrue(reused.toString(), reused.stream().noneMatch(e -> e.startsWith("compiled")));
			Assert.assertTrue(reused.toString(), reused.contains("dispatched true"));
			Assert.assertEquals(reused.toString(), 2, reused.stream().filter("copyIn 8"::equals).count());
		} finally {
			AcceleratedOperation.bindingListener = previous;
		}
	}

	/**
	 * After {@link org.almostrealism.hardware.DefaultComputer#evictAllInstructions()} a structurally
	 * identical computation finds nothing cached: it compiles its own kernel rather than reusing the
	 * one the first computation compiled, and still evaluates correctly.
	 */
	@Test(timeout = 120000)
	public void evictAllInstructionsForcesRecompilation() {
		Recorder recorder = new Recorder();
		KernelBindingListener previous = AcceleratedOperation.bindingListener;
		AcceleratedOperation.bindingListener = recorder;

		try {
			Hardware.getLocalHardware().getComputer().evictAllInstructions();

			Process.optimized(computation(6)).get().evaluate();
			List<String> first = recorder.drain();
			Assert.assertTrue(first.toString(), first.contains("compiled true 2 2 12"));

			Hardware.getLocalHardware().getComputer().evictAllInstructions();

			PackedCollection result = Process.optimized(computation(6)).get().evaluate();
			List<String> afterEviction = recorder.drain();
			log("afterEvictionEvents=" + afterEviction);

			assertEquals(8.0, result.toDouble(5));
			Assert.assertTrue(afterEviction.toString(), afterEviction.contains("compiled true 2 2 12"));
			Assert.assertTrue(afterEviction.toString(),
					afterEviction.stream().noneMatch(e -> e.startsWith("reused")));
		} finally {
			AcceleratedOperation.bindingListener = previous;
		}
	}

	/**
	 * Builds the product of the first half of {@code first} with the second half of
	 * {@code second}, each a {@code (4, 8)} view of a {@code (8, 8)} collection.
	 */
	private CollectionProducer halvesProduct(PackedCollection first, PackedCollection second) {
		TraversalPolicy half = shape(4, 8);
		return cp(first.range(half, 0)).multiply(cp(second.range(half, 32)));
	}

	/**
	 * A kernel compiled for two views of one memory reads a single argument for both, so a
	 * structurally identical computation over views of two separate memories, at the same
	 * offsets and of the same lengths, must not reuse it: it compiles its own kernel and reads
	 * both of its inputs, rather than colliding with the cached aggregate layout or reading one
	 * input twice.
	 */
	@Test(timeout = 120000)
	public void sharedMemoryIsPartOfTheSignature() {
		Recorder recorder = new Recorder();
		KernelBindingListener previous = AcceleratedOperation.bindingListener;
		AcceleratedOperation.bindingListener = recorder;

		try {
			Hardware.getLocalHardware().getComputer().evictAllInstructions();

			double[] values = new double[64];
			for (int i = 0; i < values.length; i++) values[i] = i < 32 ? 2.0 : 3.0;
			PackedCollection halves = new PackedCollection(8, 8);
			halves.set(0, values);
			PackedCollection first = new PackedCollection(8, 8).fill(5.0);
			PackedCollection second = new PackedCollection(8, 8).fill(7.0);

			PackedCollection shared = halvesProduct(halves, halves).evaluate();
			log("sharedEvents=" + recorder.drain());

			PackedCollection separate = halvesProduct(first, second).evaluate();
			List<String> events = recorder.drain();
			log("separateEvents=" + events);

			assertEquals(6.0, shared.toDouble(0));
			assertEquals(6.0, shared.toDouble(31));
			assertEquals(35.0, separate.toDouble(0));
			assertEquals(35.0, separate.toDouble(31));
			Assert.assertTrue(events.toString(), events.stream().noneMatch(e -> e.startsWith("reused")));
		} finally {
			AcceleratedOperation.bindingListener = previous;
		}
	}

	/**
	 * Evaluates two computations of the same structure over leaves of the same layout, after
	 * emptying the instruction cache, and asserts the value of each.
	 *
	 * @param first          the computation evaluated first
	 * @param firstExpected  the value of every element of the first
	 * @param second         the computation evaluated second
	 * @param secondExpected the value of every element of the second
	 */
	private void assertBothEvaluate(CollectionProducer first, double firstExpected,
									CollectionProducer second, double secondExpected) {
		Hardware.getLocalHardware().getComputer().evictAllInstructions();

		PackedCollection firstResult = first.evaluate();
		PackedCollection secondResult = second.evaluate();
		for (int i = 0; i < firstResult.getMemLength(); i++) {
			assertEquals(firstExpected, firstResult.toDouble(i));
			assertEquals(secondExpected, secondResult.toDouble(i));
		}
	}

	/**
	 * {@code (a + a) * b} and {@code (a + b) * b} read the leaves {@code (a, a, b)} and
	 * {@code (a, b, b)}: the same two arguments, in the same order, at different positions of
	 * one structure. Which leaves repeat is described differently for each, and each compiles
	 * its own kernel and computes its own value.
	 */
	@Test(timeout = 120000)
	public void repeatedLeavesArePartOfTheSignature() {
		CollectionProducer a = cp(new PackedCollection(4).fill(2.0));
		CollectionProducer b = cp(new PackedCollection(4).fill(3.0));
		CollectionProducer aab = a.add(a).multiply(b);
		CollectionProducer abb = a.add(b).multiply(b);
		Assert.assertNotEquals(MemoryDataArgumentMap.describeSharedMemory(Process.asProcess(aab)),
				MemoryDataArgumentMap.describeSharedMemory(Process.asProcess(abb)));
		assertBothEvaluate(aab, 12.0, abb, 15.0);
	}

	/**
	 * {@code (s + s) * t} and {@code (s + t) * t}, where {@code s} and {@code t} are products
	 * of two leaves each, repeat a whole subtree rather than a leaf, at different positions of
	 * one structure. Each compiles its own kernel and computes its own value.
	 */
	@Test(timeout = 120000)
	public void repeatedSubtreesArePartOfTheSignature() {
		CollectionProducer s = cp(new PackedCollection(4).fill(2.0)).multiply(cp(new PackedCollection(4).fill(3.0)));
		CollectionProducer t = cp(new PackedCollection(4).fill(5.0)).multiply(cp(new PackedCollection(4).fill(7.0)));
		assertBothEvaluate(s.add(s).multiply(t), 420.0, s.add(t).multiply(t), 1435.0);
	}

	/** With no listener installed, compiling and evaluating behaves exactly as before. */
	@Test(timeout = 120000)
	public void noListenerInstalled() {
		KernelBindingListener previous = AcceleratedOperation.bindingListener;
		AcceleratedOperation.bindingListener = null;

		try {
			PackedCollection result = Process.optimized(computation(4)).get().evaluate();
			assertEquals(8.0, result.toDouble(3));
		} finally {
			AcceleratedOperation.bindingListener = previous;
		}
	}

	/**
	 * A positioned argument with no substitution is a structural collision, and it is thrown
	 * as an {@link InstructionCacheCollisionException} of kind
	 * {@link InstructionCacheCollisionException.Kind#STRUCTURE}.
	 */
	@Test(timeout = 60000)
	public void missingSubstitutionIsStructuralCollision() {
		CollectionProducer sum = c(1.0).add(c(2.0));
		Process<?, ?> process = (Process<?, ?>) sum;

		Process<?, ?> child = process.getChildren().stream()
				.filter(candidate -> candidate instanceof Producer).findFirst().orElse(null);
		Assert.assertNotNull("The computation must have a Producer child to position", child);

		ArrayVariable<?> argument = CollectionVariable.create("arg0", (Supplier) child);
		ProcessArgumentMap map = new ProcessArgumentMap(process, List.of(argument));

		try {
			map.verifySubstitutions("structuralCollisionProbe");
			Assert.fail("A positioned argument with no substitution must fail verification");
		} catch (InstructionCacheCollisionException e) {
			Assert.assertEquals(InstructionCacheCollisionException.Kind.STRUCTURE, e.getKind());
			Assert.assertTrue(e.getMessage(), e.getMessage().startsWith("Instruction cache collision"));
		}
	}

	/**
	 * {@link InstructionCacheCollisionException#findIn(Throwable)} returns the collision itself, the
	 * innermost collision however deeply it is wrapped, and null for a chain without one.
	 */
	@Test(timeout = 60000)
	public void findInLocatesCollisionInCauseChain() {
		InstructionCacheCollisionException collision = new InstructionCacheCollisionException(
				InstructionCacheCollisionException.Kind.AGGREGATE_LAYOUT, "Instruction cache collision probe");

		Assert.assertSame(collision, InstructionCacheCollisionException.findIn(collision));
		Assert.assertSame(collision, InstructionCacheCollisionException.findIn(
				new RuntimeException("outer", new IllegalStateException("middle", collision))));
		Assert.assertEquals(InstructionCacheCollisionException.Kind.AGGREGATE_LAYOUT,
				InstructionCacheCollisionException.findIn(new RuntimeException(collision)).getKind());

		Assert.assertNull(InstructionCacheCollisionException.findIn(
				new RuntimeException("outer", new IllegalStateException("no collision"))));
		Assert.assertNull(InstructionCacheCollisionException.findIn(new RuntimeException()));
		Assert.assertNull(InstructionCacheCollisionException.findIn(null));
	}
}
