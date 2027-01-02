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
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationEvaluable;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.ProcessDetailsFactory;
import org.almostrealism.hardware.arguments.ProcessArgumentEvaluator;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Verifies that a failure during argument preparation does not permanently
 * poison the {@link ProcessDetailsFactory} of a compiled operation.
 *
 * <p>Argument preparation can fail for reasons that are specific to a single
 * invocation — most notably a backend kernel compilation error raised while
 * obtaining an argument's {@link Evaluable} (for example, Metal rejecting a
 * kernel with more than 31 buffer arguments). Compiled operations are shared,
 * so the factory must remain usable after such a failure: the next invocation
 * has to rebuild the argument state from scratch rather than reuse a snapshot
 * that was only partially populated when the failure occurred. A factory that
 * retains partially populated state produces a {@link NullPointerException}
 * from an argument slot with neither a resolved {@link
 * org.almostrealism.hardware.MemoryData} nor an {@link Evaluable} on every
 * subsequent invocation.</p>
 *
 * <p>It also verifies what a rebuilt argument snapshot carries over from the
 * previous one: the argument evaluables and the values of constant arguments,
 * which do not depend on the output an invocation writes.</p>
 */
public class ProcessDetailsFactoryRecoveryTest extends TestSuiteBase implements TestFeatures {
	/**
	 * Evaluates a compiled operation, then makes its argument evaluator fail
	 * exactly once and confirms the operation recovers on the following
	 * invocation instead of failing with a {@link NullPointerException} from
	 * partially prepared argument state.
	 */
	@Test(timeout = 120000)
	public void recoversAfterFailedArgumentPreparation() {
		PackedCollection a = new PackedCollection(shape(8));
		PackedCollection b = new PackedCollection(shape(8));
		a.fill(2.0);
		b.fill(3.0);

		CollectionProducer sum = add(traverseEach(p(a)), traverseEach(p(b)));
		Evaluable<PackedCollection> ev = sum.get();

		// Prime the operation so it is compiled and its details factory exists
		PackedCollection primed = ev.evaluate();
		for (int i = 0; i < 8; i++) {
			assertEquals(5.0, primed.toDouble(i));
		}

		AcceleratedComputationEvaluable<?> kernel = kernel(ev);
		ProcessDetailsFactory<?> factory = kernel.getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();

		AtomicBoolean failPreparation = new AtomicBoolean(true);

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					if (failPreparation.get()) {
						throw new HardwareException("Simulated argument preparation failure");
					}

					return original.getEvaluable(argument);
				}
			});

			// Force the next invocation to prepare arguments again,
			// encountering the simulated failure partway through
			factory.reset();

			try {
				ev.evaluate();
				Assert.fail("Argument preparation was expected to fail");
			} catch (HardwareException e) {
				log("Argument preparation failed as intended: " + e.getMessage());
			}

			// The failure is gone; the operation must recover rather than
			// reuse argument state left behind by the failed preparation
			failPreparation.set(false);

			PackedCollection recovered = ev.evaluate();
			for (int i = 0; i < 8; i++) {
				assertEquals(5.0, recovered.toDouble(i));
			}
		} finally {
			factory.setEvaluator(original);
		}
	}

	/**
	 * Preparing an operation for a different output, as an operation evaluated into a new
	 * destination every time is, neither obtains its argument evaluables again nor evaluates its
	 * constant arguments again: both are independent of the output, and evaluating a constant
	 * again allocates a new copy of it on every such invocation. The arguments are reported as
	 * constants by a counting evaluator, so that the evaluations are observable.
	 */
	@Test(timeout = 120000)
	public void newOutputReusesArgumentEvaluablesAndConstants() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		AtomicInteger lookups = new AtomicInteger();
		AtomicInteger evaluations = new AtomicInteger();
		List<PackedCollection> outputs = new ArrayList<>();

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					lookups.incrementAndGet();
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					return new Evaluable<Multiple<V>>() {
						@Override
						public Multiple<V> evaluate(Object... args) {
							evaluations.incrementAndGet();
							return evaluable.evaluate(args);
						}

						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			factory.init(output(outputs, size), new Object[0]);
			int firstLookups = lookups.get();
			int firstEvaluations = evaluations.get();
			assertTrue("the operation reads no argument through its evaluator", firstEvaluations > 0);

			for (int i = 0; i < 4; i++) {
				factory.init(output(outputs, size), new Object[0]);
			}

			assertEquals(firstLookups, lookups.get());
			assertEquals(firstEvaluations, evaluations.get());
		} finally {
			factory.setEvaluator(original);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * A constant argument whose memory was released after it was evaluated, as the exit of a
	 * {@link org.almostrealism.hardware.mem.Heap} stage releases what was allocated within it, is
	 * evaluated again by the next preparation, whether or not that is for the same output, rather
	 * than bound to a kernel without memory. While it has its memory it is not evaluated again.
	 */
	@Test(timeout = 120000)
	public void destroyedConstantIsEvaluatedAgain() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size)).fill(2.0);
		PackedCollection b = new PackedCollection(shape(size)).fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		List<PackedCollection> constants = new ArrayList<>();
		List<PackedCollection> outputs = new ArrayList<>();

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					return new Evaluable<Multiple<V>>() {
						@Override
						public Multiple<V> evaluate(Object... args) {
							MemoryData source = (MemoryData) evaluable.evaluate(args);
							PackedCollection copy = new PackedCollection(source.getMemLength());
							copy.setFrom(0, source, 0, source.getMemLength());
							constants.add(copy);
							return (Multiple<V>) copy;
						}

						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			PackedCollection output = output(outputs, size);
			factory.init(output, new Object[0]);
			int count = constants.size();
			assertTrue("the operation reads no argument through its evaluator", count > 0);

			factory.init(output, new Object[0]);
			Assert.assertEquals(count, constants.size());

			constants.forEach(PackedCollection::destroy);
			factory.init(output, new Object[0]);
			Assert.assertEquals(2 * count, constants.size());

			constants.forEach(PackedCollection::destroy);
			factory.init(output(outputs, size), new Object[0]);
			Assert.assertEquals(3 * count, constants.size());
		} finally {
			factory.setEvaluator(original);
			constants.forEach(PackedCollection::destroy);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * A constant argument evaluated while a {@link Heap} stage is active is released when the stage
	 * exits. An operation first run inside a stage therefore evaluates its constants again when it
	 * runs after the stage, whether into the same output or into another, rather than dispatching
	 * with released memory.
	 */
	@Test(timeout = 120000)
	public void constantReleasedByHeapStageIsEvaluatedAgain() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		List<PackedCollection> constants = new ArrayList<>();
		List<PackedCollection> outputs = new ArrayList<>();
		Heap heap = new Heap(1024, 512);

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					return new Evaluable<Multiple<V>>() {
						@Override
						public Multiple<V> evaluate(Object... args) {
							MemoryData value = (MemoryData) evaluable.evaluate(args);
							PackedCollection copy = new PackedCollection(value.getMemLength());
							copy.setFrom(0, value);
							constants.add(copy);
							return (Multiple<V>) Heap.addCreatedMemory(copy);
						}

						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			PackedCollection reused = output(outputs, size);
			heap.use(() -> Heap.stage(() -> ev.into(reused).evaluate()));
			int evaluated = constants.size();
			assertTrue("no argument was evaluated as a constant", evaluated > 0);
			constants.forEach(c -> assertTrue("the stage did not release its constant", c.isDestroyed()));

			reused.clear();
			ev.into(reused).evaluate();
			assertEquals(2 * evaluated, constants.size());

			PackedCollection other = output(outputs, size);
			ev.into(other).evaluate();
			assertEquals(2 * evaluated, constants.size());

			for (int i = 0; i < size; i++) {
				assertEquals(5.0, reused.toDouble(i));
				assertEquals(5.0, other.toDouble(i));
			}
		} finally {
			factory.setEvaluator(original);
			constants.forEach(PackedCollection::destroy);
			outputs.forEach(PackedCollection::destroy);
			heap.destroy();
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * The values of constant arguments a factory evaluated without a destination belong to the
	 * factory, so destroying it releases them, while the caller's collections those values were
	 * computed from stay alive. The constant evaluator returns a fresh allocation of its
	 * argument's length, so every value the factory receives can be observed. The values of a
	 * snapshot discarded by a reset are not among those released, since an invocation in flight
	 * at the time may still read them; the factory simply no longer holds them.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesEvaluatedConstants() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		List<PackedCollection> constants = new ArrayList<>();
		List<PackedCollection> superseded = new ArrayList<>();
		List<PackedCollection> outputs = new ArrayList<>();

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					return new Evaluable<Multiple<V>>() {
						@Override
						public Multiple<V> evaluate(Object... args) {
							MemoryData value = (MemoryData) evaluable.evaluate(args);
							PackedCollection copy = new PackedCollection(value.getMemLength());
							constants.add(copy);
							return (Multiple<V>) copy;
						}

						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			factory.init(output(outputs, size), new Object[0]);
			assertFalse("no argument was evaluated as a constant", constants.isEmpty());
			constants.forEach(c -> assertFalse(c.isDestroyed()));

			superseded.addAll(constants);
			constants.clear();
			factory.reset();
			factory.init(output(outputs, size), new Object[0]);
			assertEquals(superseded.size(), constants.size());

			factory.destroy();

			constants.forEach(c -> assertTrue("an evaluated constant was not released", c.isDestroyed()));
			superseded.forEach(c -> assertFalse("a constant an earlier invocation may read was released",
					c.isDestroyed()));
			assertFalse("the caller's input was released", a.isDestroyed());
			assertFalse("the caller's input was released", b.isDestroyed());
		} finally {
			factory.setEvaluator(original);
			superseded.forEach(PackedCollection::destroy);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * Evaluables resolved ahead of the first invocation are used by it rather than obtained
	 * again, and {@link ProcessDetailsFactory#reset()} discards them along with the prepared
	 * snapshot, so the invocation after a reset obtains every one of them again.
	 */
	@Test(timeout = 120000)
	public void resetDiscardsResolvedEvaluables() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		AtomicInteger lookups = new AtomicInteger();
		List<PackedCollection> outputs = new ArrayList<>();

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					lookups.incrementAndGet();
					return original.getEvaluable(argument);
				}
			});

			factory.prepareEvaluables();
			int resolved = lookups.get();
			assertTrue("the operation resolves no argument through its evaluator", resolved > 0);

			factory.init(output(outputs, size), new Object[0]);
			assertEquals(resolved, lookups.get());

			factory.reset();
			factory.init(output(outputs, size), new Object[0]);
			assertTrue("the evaluables were not obtained again after the reset", lookups.get() > resolved);
		} finally {
			factory.setEvaluator(original);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * Two invocations that need the same argument for the first time, at the same time, share one
	 * evaluable for it. The first lookup is held until the second invocation has been prepared, or
	 * for a second when it cannot be because it waits for that lookup; if it did not wait, it
	 * would obtain an evaluable of its own, and one of the two would replace the other.
	 */
	@Test(timeout = 120000)
	public void concurrentPreparationsObtainEachEvaluableOnce() throws Exception {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		Map<String, Integer> lookups = new ConcurrentHashMap<>();
		AtomicBoolean first = new AtomicBoolean(true);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch prepared = new CountDownLatch(1);
		List<PackedCollection> outputs = new ArrayList<>();

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					lookups.merge(argument.getName(), 1, Integer::sum);

					if (first.getAndSet(false)) {
						entered.countDown();
						try {
							prepared.await(1, TimeUnit.SECONDS);
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							throw new IllegalStateException("Interrupted while holding the first lookup", e);
						}
					}

					return original.getEvaluable(argument);
				}
			});

			PackedCollection firstOutput = output(outputs, size);
			PackedCollection secondOutput = output(outputs, size);

			CompletableFuture<Void> holding = CompletableFuture.runAsync(() ->
					factory.init(firstOutput, new Object[0]));
			assertTrue("no argument was looked up", entered.await(30, TimeUnit.SECONDS));

			CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> {
				factory.init(secondOutput, new Object[0]);
				prepared.countDown();
			});

			holding.get(30, TimeUnit.SECONDS);
			waiting.get(30, TimeUnit.SECONDS);

			Assert.assertFalse("the operation reads no argument through its evaluator", lookups.isEmpty());
			lookups.forEach((name, count) -> Assert.assertEquals(name, 1, count.intValue()));
		} finally {
			factory.setEvaluator(original);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * An invocation that is being prepared while the evaluator is replaced does not leave behind
	 * what it obtained from the previous evaluator: the next invocation, even one for the same
	 * output, obtains every argument from the replacement. The first lookup is held until the
	 * evaluator has been replaced, or for a second when it cannot be because it waits for that
	 * lookup.
	 */
	@Test(timeout = 120000)
	public void evaluatorReplacedDuringPreparationIsUsedByTheNext() throws Exception {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size)).fill(2.0);
		PackedCollection b = new PackedCollection(shape(size)).fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		Set<String> expected = ConcurrentHashMap.newKeySet();
		Set<String> replaced = ConcurrentHashMap.newKeySet();
		AtomicBoolean first = new AtomicBoolean(true);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch replacement = new CountDownLatch(1);
		List<PackedCollection> outputs = new ArrayList<>();

		try {
			PackedCollection output = output(outputs, size);
			factory.setEvaluator(observed(original, expected::add));
			factory.init(output, new Object[0]);
			Assert.assertFalse("the operation reads no argument through its evaluator", expected.isEmpty());

			factory.setEvaluator(observed(original, name -> {
				if (!first.getAndSet(false)) return;
				entered.countDown();

				try {
					replacement.await(1, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException("Interrupted while holding the first lookup", e);
				}
			}));

			CompletableFuture<Void> preparing = CompletableFuture.runAsync(() ->
					factory.init(output, new Object[0]));
			assertTrue("no argument was looked up", entered.await(30, TimeUnit.SECONDS));

			factory.setEvaluator(observed(original, replaced::add));
			replacement.countDown();
			preparing.get(30, TimeUnit.SECONDS);

			factory.init(output, new Object[0]);
			Assert.assertEquals(expected, replaced);
		} finally {
			factory.setEvaluator(original);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * An argument looked up as soon as the previous evaluables have been discarded, before
	 * {@link ProcessDetailsFactory#setEvaluator} returns, is obtained from the new evaluator.
	 * Otherwise an evaluable of the previous one would be kept after it was replaced.
	 */
	@Test(timeout = 120000)
	public void lookupFollowingResetUsesTheNewEvaluator() {
		PackedCollection a = new PackedCollection(shape(8)).fill(2.0);
		PackedCollection b = new PackedCollection(shape(8)).fill(3.0);

		AcceleratedComputationEvaluable<?> kernel =
				kernel(add(traverseEach(p(a)), traverseEach(p(b))).get());
		ProcessArgumentEvaluator original = kernel.getDetailsFactory().getEvaluator();
		Set<String> previous = ConcurrentHashMap.newKeySet();
		Set<String> replaced = ConcurrentHashMap.newKeySet();

		ProcessDetailsFactory<?> factory = new ProcessDetailsFactory(false, 8,
				kernel.getArgumentVariables(), -1, () -> null, null) {
			@Override
			public void reset() {
				super.reset();
				prepareEvaluables();
			}
		};

		try {
			factory.setEvaluator(observed(original, previous::add));
			Assert.assertFalse("the operation reads no argument through its evaluator", previous.isEmpty());

			Set<String> expected = Set.copyOf(previous);
			previous.clear();
			factory.setEvaluator(observed(original, replaced::add));
			Assert.assertEquals(expected, replaced);
			Assert.assertEquals(Set.of(), previous);
		} finally {
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * When the evaluator is replaced while the first argument of an invocation is being resolved,
	 * that invocation still resolves every argument with the evaluator it began with, and the next
	 * one resolves every argument with the replacement. Neither combines arguments of both. The
	 * evaluator is replaced by the evaluation of a constant, which is performed between two lookups.
	 */
	@Test(timeout = 120000)
	public void evaluatorReplacedBetweenLookupsIsNotCombined() {
		PackedCollection a = new PackedCollection(shape(8)).fill(2.0);
		PackedCollection b = new PackedCollection(shape(8)).fill(3.0);
		PackedCollection constant = new PackedCollection(shape(8)).fill(1.0);

		AcceleratedComputationEvaluable<?> kernel =
				kernel(add(traverseEach(p(a)), traverseEach(p(b))).get());
		ProcessArgumentEvaluator original = kernel.getDetailsFactory().getEvaluator();
		ProcessDetailsFactory<?> factory = new ProcessDetailsFactory(true, 8,
				kernel.getArgumentVariables(), -1, () -> null, null);

		List<String> previous = new ArrayList<>();
		List<String> replaced = new ArrayList<>();
		ProcessArgumentEvaluator replacement = observed(original, replaced::add);

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					previous.add(argument.getName());
					return new Evaluable<Multiple<V>>() {
						@Override
						public Multiple<V> evaluate(Object... args) {
							factory.setEvaluator(replacement);
							return (Multiple<V>) constant;
						}

						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			factory.init(null, new Object[0]);
			Assert.assertSame(replacement, factory.getEvaluator());
			Assert.assertEquals("Arguments of both evaluators were combined", List.of(), replaced);
			Assert.assertTrue("The operation has too few arguments to combine", previous.size() > 1);

			List<String> expected = List.copyOf(previous);
			factory.init(null, new Object[0]);
			Assert.assertEquals(expected, previous);
			Assert.assertEquals(expected, replaced);
		} finally {
			a.destroy();
			b.destroy();
			constant.destroy();
		}
	}

	/**
	 * Returns an evaluator that reports the name of each argument before it is looked up.
	 *
	 * @param evaluator the evaluator that provides the evaluables
	 * @param lookup    receives the name of each argument
	 * @return the reporting evaluator
	 */
	public static ProcessArgumentEvaluator observed(ProcessArgumentEvaluator evaluator, Consumer<String> lookup) {
		return new ProcessArgumentEvaluator() {
			@Override
			public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
				lookup.accept(argument.getName());
				return evaluator.getEvaluable(argument);
			}
		};
	}

	/**
	 * Creates an output for one preparation and records it for release.
	 *
	 * @param outputs the outputs created so far, which the caller destroys
	 * @param size    the number of elements
	 * @return the new output
	 */
	private PackedCollection output(List<PackedCollection> outputs, int size) {
		PackedCollection output = new PackedCollection(shape(size));
		outputs.add(output);
		return output;
	}

	/**
	 * Unwraps any {@link HardwareEvaluable} layers to reach the compiled
	 * {@link AcceleratedComputationEvaluable} whose details factory manages
	 * argument preparation.
	 *
	 * @param ev The evaluable produced for a compiled operation
	 * @return The underlying compiled evaluable
	 */
	private AcceleratedComputationEvaluable<?> kernel(Evaluable<?> ev) {
		Evaluable<?> inner = ev;

		while (inner instanceof HardwareEvaluable) {
			inner = ((HardwareEvaluable<?>) inner).getKernel().getValue();
		}

		return (AcceleratedComputationEvaluable<?>) inner;
	}
}
