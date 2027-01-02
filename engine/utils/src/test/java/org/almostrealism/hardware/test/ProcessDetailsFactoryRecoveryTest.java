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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.CompositeEvaluable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationEvaluable;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.ProcessDetailsFactory;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.hardware.arguments.ProcessArgumentEvaluator;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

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
			factory.setEvaluator(constantEvaluator(original, lookups, evaluations));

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
	 * A constant argument evaluated while a {@link Heap} stage is active belongs to the factory, not
	 * to the stage, so an operation first run inside a stage reads it again after the stage exits.
	 * Once the factory releases its constants, the operation evaluates them again when it next runs,
	 * whether into the same output or into another, rather than dispatching with released memory.
	 */
	@Test(timeout = 120000)
	public void constantReleasedAfterHeapStageIsEvaluatedAgain() {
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
			constants.forEach(c -> assertFalse("the stage released a constant it does not own", c.isDestroyed()));

			reused.clear();
			ev.into(reused).evaluate();
			assertEquals(evaluated, constants.size());
			assertEquals(5.0, reused.toDouble(0));

			factory.releaseMemoized();
			constants.forEach(c -> assertTrue("the factory did not release its constant", c.isDestroyed()));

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
	 * snapshot discarded by a reset while an invocation in flight reads them are released by
	 * neither the reset nor the destroy, but when that invocation ends.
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
		List<AcceleratedProcessDetails> inFlight = new ArrayList<>();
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

			inFlight.add(factory.construct());
			superseded.addAll(constants);
			constants.clear();
			factory.reset();
			factory.init(output(outputs, size), new Object[0]);
			assertEquals(superseded.size(), constants.size());

			factory.destroy();

			constants.forEach(c -> assertTrue("an evaluated constant was not released", c.isDestroyed()));
			superseded.forEach(c -> assertFalse("a constant an earlier invocation may read was released",
					c.isDestroyed()));
			inFlight.forEach(AcceleratedProcessDetails::destroy);
			superseded.forEach(c -> assertTrue("a superseded constant was not released when its invocation ended",
					c.isDestroyed()));
			assertFalse("the caller's input was released", a.isDestroyed());
			assertFalse("the caller's input was released", b.isDestroyed());
		} finally {
			factory.setEvaluator(original);
			inFlight.forEach(AcceleratedProcessDetails::destroy);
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
	 * Constructing from the prepared snapshot after its constant values were released, as a
	 * single evaluation of a shared operation releases them, evaluates the constants again
	 * and binds the output the snapshot was prepared for, rather than binding the released
	 * snapshot, which holds no values.
	 */
	@Test(timeout = 120000)
	public void constructAfterReleaseEvaluatesConstantsAgain() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		AtomicInteger evaluations = new AtomicInteger();
		List<PackedCollection> outputs = new ArrayList<>();
		List<AcceleratedProcessDetails> details = new ArrayList<>();

		try {
			factory.setEvaluator(constantEvaluator(original, new AtomicInteger(), evaluations));

			PackedCollection output = output(outputs, size);
			factory.init(output, new Object[0]);
			int cached = evaluations.get();
			assertTrue("the operation reads no argument through its evaluator", cached > 0);

			details.add(factory.construct());
			int perConstruction = evaluations.get() - cached;

			factory.releaseMemoized();
			int beforeRelease = evaluations.get();
			details.add(factory.construct());

			assertEquals("every released constant must be evaluated again",
					cached + perConstruction, evaluations.get() - beforeRelease);
			Assert.assertSame(output, details.get(1).getOutputArgument());
		} finally {
			details.forEach(AcceleratedProcessDetails::destroy);
			factory.setEvaluator(original);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * Releasing the factory asks every argument evaluable to release what it memoized even when
	 * destroying the factory's own constant values fails and each evaluable's release fails: the
	 * first failure is reported, and carries the evaluables' failures as suppressed. The inputs
	 * are too large to be folded into one argument, so there are several evaluables.
	 */
	@Test(timeout = 120000)
	public void releaseReachesEveryEvaluableWhenEarlierReleasesFail() {
		int size = MemoryDataArgumentMap.maxAggregateLength + 1;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		List<PackedCollection> outputs = new ArrayList<>();
		AtomicInteger evaluables = new AtomicInteger();
		AtomicInteger releases = new AtomicInteger();
		Memoizing failingRelease = new ReleaseCountingEvaluable<>(args -> null, releases,
				new IllegalArgumentException("Simulated release failure"));

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					evaluables.incrementAndGet();
					return new CompositeEvaluable<Multiple<V>>(args -> (Multiple<V>)
							new ConstantCopy((MemoryData) evaluable.evaluate(args), true), failingRelease) {
						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			factory.init(output(outputs, size), new Object[0]);
			RuntimeException thrown = Assert.assertThrows(RuntimeException.class, factory::releaseMemoized);
			assertEquals(ConstantCopy.FAILED_DESTROY, thrown.getMessage());
			assertTrue("the operation must read several arguments", evaluables.get() > 1);
			assertEquals("every evaluable must be released", evaluables.get(), releases.get());
			assertTrue("the evaluables' failures must be suppressed", Stream.of(thrown.getSuppressed())
					.anyMatch(failure -> failure instanceof IllegalArgumentException));
		} finally {
			factory.setEvaluator(original);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * A construction that fails while preparing its constants again reports its own failure even
	 * when ending its invocation then fails to destroy a retired constant: that failure is
	 * attached to it as suppressed, and the other retired constants are still destroyed.
	 *
	 * <p>The first invocation binds constants whose destruction fails and stays in flight while
	 * the factory retires them. The constants of the second snapshot are then released, so the
	 * second invocation prepares them again and fails; the first invocation ends during that preparation, so the retired
	 * constants are destroyed when the failed one ends.</p>
	 */
	@Test(timeout = 120000)
	public void failedConstructionKeepsItsCauseWhenCleanupFails() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		List<PackedCollection> outputs = new ArrayList<>();
		List<MemoryData> failing = new ArrayList<>();
		AtomicBoolean failDestroy = new AtomicBoolean(true);
		AtomicReference<AcceleratedProcessDetails> first = new AtomicReference<>();
		HardwareException evaluationFailure = new HardwareException("Simulated constant evaluation failure");

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					return new Evaluable<Multiple<V>>() {
						@Override
						public Multiple<V> evaluate(Object... args) {
							AcceleratedProcessDetails inFlight = first.getAndSet(null);
							if (inFlight != null) {
								inFlight.destroy();
								throw evaluationFailure;
							}

							ConstantCopy copy = new ConstantCopy((MemoryData) evaluable.evaluate(args),
									failDestroy.get());
							failing.add(copy);
							return (Multiple<V>) copy;
						}

						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			factory.init(output(outputs, size), new Object[0]);
			assertTrue("the operation reads no argument through its evaluator", failing.size() > 0);
			AcceleratedProcessDetails details = factory.construct();
			failDestroy.set(false);

			factory.reset();
			factory.init(output(outputs, size), new Object[0]);
			List<MemoryData> replacements = new ArrayList<>(failing.subList(failing.size() / 2, failing.size()));
			factory.releaseMemoized();
			replacements.forEach(value -> assertTrue("a released constant no invocation reads must be destroyed",
					value.isDestroyed()));
			failing.removeAll(replacements);
			failing.forEach(value -> Assert.assertFalse("a constant read by an invocation in flight was destroyed",
					value.isDestroyed()));

			first.set(details);
			HardwareException thrown = Assert.assertThrows(HardwareException.class, factory::construct);

			Assert.assertSame(evaluationFailure, thrown);
			assertEquals(1, thrown.getSuppressed().length);
			assertEquals(ConstantCopy.FAILED_DESTROY, thrown.getSuppressed()[0].getMessage());
			assertEquals("every other failed destroy is carried by the first",
					failing.size() - 1, thrown.getSuppressed()[0].getSuppressed().length);
			failing.forEach(value -> assertTrue("every retired constant must be destroyed", value.isDestroyed()));
		} finally {
			factory.setEvaluator(original);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * A constant evaluated while a {@link Heap} stage is active, by an evaluable that provides
	 * no destination and so registers the result it allocates with the active stage, is still
	 * owned by the factory alone: the exit of the stage does not destroy it, and a later
	 * invocation binds it rather than reporting it as destroyed by code that does not own it.
	 */
	@Test(timeout = 120000)
	public void constantEvaluatedInHeapStageOutlivesTheStage() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		List<MemoryData> evaluated = new ArrayList<>();
		List<PackedCollection> outputs = new ArrayList<>();
		List<AcceleratedProcessDetails> details = new ArrayList<>();
		Heap heap = new Heap(4 * size);

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					return new Evaluable<Multiple<V>>() {
						@Override
						public Multiple<V> evaluate(Object... args) {
							ConstantCopy copy = Heap.addCreatedMemory(
									new ConstantCopy((MemoryData) evaluable.evaluate(args), false));
							evaluated.add(copy);
							return (Multiple<V>) copy;
						}

						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			PackedCollection output = output(outputs, size);
			heap.use(() -> Heap.stage(() -> factory.init(output, new Object[0])));
			assertTrue("the operation reads no argument through its evaluator", !evaluated.isEmpty());
			evaluated.forEach(value -> Assert.assertFalse("the exit of the stage destroyed a cached constant",
					value.isDestroyed()));

			List<MemoryData> cached = new ArrayList<>(evaluated);
			details.add(factory.construct());
			Assert.assertSame(output, details.get(0).getOutputArgument());
			cached.forEach(value -> Assert.assertFalse("a constant bound by an invocation in flight was destroyed",
					value.isDestroyed()));
		} finally {
			details.forEach(AcceleratedProcessDetails::destroy);
			factory.setEvaluator(original);
			factory.releaseMemoized();
			heap.destroy();
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * A constant whose evaluable provides a destination and evaluates into a view of it is
	 * recorded together with that destination, so that releasing the constants destroys the
	 * destination as well as the view. Destroying the view alone would leave the destination
	 * allocated, and a release while an invocation reads the view must keep both.
	 */
	@Test(timeout = 120000)
	public void releaseDestroysDestinationBehindConstantView() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		List<Bytes> destinations = new ArrayList<>();
		List<MemoryData> views = new ArrayList<>();
		List<PackedCollection> outputs = new ArrayList<>();
		List<AcceleratedProcessDetails> details = new ArrayList<>();

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					return new Evaluable<Multiple<V>>() {
						@Override
						public Multiple<V> evaluate(Object... args) {
							return evaluable.evaluate(args);
						}

						@Override
						public Multiple<Multiple<V>> createDestinationFor(Object... args) {
							MemoryData source = (MemoryData) evaluable.evaluate(args);
							Bytes destination = new Bytes(source.getMemLength(), source.getAtomicMemLength());
							destination.setFrom(0, source);
							destinations.add(destination);
							return (Multiple<Multiple<V>>) (Multiple<?>) destination;
						}

						@Override
						public Evaluable<Multiple<V>> into(Object destination) {
							return args -> {
								Bytes view = ((Bytes) destination).range(0, ((Bytes) destination).getMemLength());
								views.add(view);
								return (Multiple<V>) view;
							};
						}

						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			factory.init(output(outputs, size), new Object[0]);
			assertTrue("the operation reads no argument through its evaluator", !views.isEmpty());
			assertEquals(destinations.size(), views.size());

			details.add(factory.construct());
			factory.releaseMemoized();
			destinations.forEach(destination -> Assert.assertFalse(
					"a destination read through a view by an invocation in flight was destroyed",
					destination.isDestroyed()));

			details.forEach(AcceleratedProcessDetails::destroy);
			details.clear();
			destinations.forEach(destination -> assertTrue(
					"the destination behind a released constant must be destroyed", destination.isDestroyed()));
			views.forEach(view -> assertTrue("a released constant must be destroyed", view.isDestroyed()));
		} finally {
			details.forEach(AcceleratedProcessDetails::destroy);
			factory.setEvaluator(original);
			factory.releaseMemoized();
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * A constant whose memory was freed by code other than the factory, while the value still
	 * refers to it, is reported when the operation is prepared again, for the same output and for
	 * another one. It is neither bound nor silently evaluated again, which would hide the defect.
	 * Releasing the constants recovers: the next preparation evaluates them anew.
	 */
	@Test(timeout = 120000)
	public void constantFreedByOtherCodeIsReported() {
		int size = 8;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		List<MemoryData> evaluated = new ArrayList<>();
		List<PackedCollection> outputs = new ArrayList<>();

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					return new CompositeEvaluable<Multiple<V>>(args -> {
						ConstantCopy copy = new ConstantCopy((MemoryData) evaluable.evaluate(args), false);
						evaluated.add(copy);
						return (Multiple<V>) copy;
					}) {
						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			PackedCollection output = output(outputs, size);
			factory.init(output, new Object[0]);
			int count = evaluated.size();
			assertTrue("the operation reads no argument through its evaluator", count > 0);

			for (MemoryData value : evaluated) {
				Memory memory = value.getMem();
				((MemoryProvider<Memory>) memory.getProvider()).deallocate(value.getMemLength(), memory);
				Assert.assertFalse("the value must still refer to its memory", value.isDestroyed());
				Assert.assertFalse("the memory must have been freed", value.isAvailable());
			}

			PackedCollection other = output(outputs, size);
			Assert.assertThrows(IllegalStateException.class, () -> factory.init(output, new Object[0]));
			Assert.assertThrows(IllegalStateException.class, () -> factory.init(other, new Object[0]));
			assertEquals("a freed constant must not be evaluated again", count, evaluated.size());

			factory.releaseMemoized();
			factory.init(output, new Object[0]);
			assertEquals(2 * count, evaluated.size());
			assertTrue(evaluated.subList(count, 2 * count).stream().allMatch(MemoryData::isAvailable));
		} finally {
			factory.setEvaluator(original);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * A release reaches the argument evaluables resolved ahead of time even when the preparation
	 * that evaluated some of them failed, and so left no snapshot referring to them. Once a
	 * snapshot does refer to them, a release still asks each of them only once. The inputs are
	 * too large to be folded into one argument, so there are several evaluables.
	 */
	@Test(timeout = 120000)
	public void releaseReachesEvaluablesOfFailedPreparation() {
		int size = MemoryDataArgumentMap.maxAggregateLength + 1;
		PackedCollection a = new PackedCollection(shape(size));
		PackedCollection b = new PackedCollection(shape(size));
		a.fill(2.0);
		b.fill(3.0);

		Evaluable<PackedCollection> ev = add(traverseEach(p(a)), traverseEach(p(b))).get();
		ev.evaluate().destroy();

		ProcessDetailsFactory<?> factory = kernel(ev).getDetailsFactory();
		ProcessArgumentEvaluator original = factory.getEvaluator();
		List<PackedCollection> outputs = new ArrayList<>();
		AtomicInteger evaluables = new AtomicInteger();
		AtomicInteger evaluations = new AtomicInteger();
		AtomicInteger releases = new AtomicInteger();
		AtomicBoolean failSecond = new AtomicBoolean(true);

		try {
			factory.setEvaluator(new ProcessArgumentEvaluator() {
				@Override
				public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
					Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
					evaluables.incrementAndGet();
					return new CompositeEvaluable<Multiple<V>>(args -> {
						if (evaluations.incrementAndGet() > 1 && failSecond.get()) {
							throw new HardwareException("Simulated constant evaluation failure");
						}

						return (Multiple<V>) new ConstantCopy((MemoryData) evaluable.evaluate(args), false);
					}, ReleaseCountingEvaluable.returning(null, releases)) {
						@Override
						public boolean isConstant() { return true; }
					};
				}
			});

			factory.prepareEvaluables();
			assertTrue("the operation must read several arguments", evaluables.get() > 1);

			PackedCollection output = output(outputs, size);
			Assert.assertThrows(HardwareException.class, () -> factory.init(output, new Object[0]));
			assertEquals(2, evaluations.get());

			factory.releaseMemoized();
			assertEquals("every resolved evaluable must be released", evaluables.get(), releases.get());

			failSecond.set(false);
			factory.init(output, new Object[0]);
			releases.set(0);
			factory.releaseMemoized();
			assertEquals("every evaluable must be released once", evaluables.get(), releases.get());
		} finally {
			factory.setEvaluator(original);
			outputs.forEach(PackedCollection::destroy);
			a.destroy();
			b.destroy();
		}
	}

	/** A copy of an evaluated constant whose destruction frees its memory and may then fail. */
	private static final class ConstantCopy extends Bytes {
		/** The message of the failure a failing destroy reports. */
		private static final String FAILED_DESTROY = "Simulated deallocation failure";

		/** Whether destroying this copy reports a failure. */
		private final boolean failsToDestroy;

		/**
		 * Copies {@code source}.
		 *
		 * @param source         the evaluated constant
		 * @param failsToDestroy whether destroying the copy reports a failure
		 */
		private ConstantCopy(MemoryData source, boolean failsToDestroy) {
			super(source.getMemLength(), source.getAtomicMemLength());
			this.failsToDestroy = failsToDestroy;
			setFrom(0, source);
		}

		@Override
		public void destroy() {
			super.destroy();
			if (failsToDestroy) throw new IllegalStateException(FAILED_DESTROY);
		}
	}

	/**
	 * Returns an evaluator that resolves each argument as {@code original} does and reports it
	 * as a constant, counting the lookups and the evaluations so that they are observable.
	 *
	 * @param original    the evaluator to resolve arguments with
	 * @param lookups     incremented for each argument resolved
	 * @param evaluations incremented for each evaluation of a resolved argument
	 * @return the counting evaluator
	 */
	private ProcessArgumentEvaluator constantEvaluator(ProcessArgumentEvaluator original,
													   AtomicInteger lookups, AtomicInteger evaluations) {
		return new ProcessArgumentEvaluator() {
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
