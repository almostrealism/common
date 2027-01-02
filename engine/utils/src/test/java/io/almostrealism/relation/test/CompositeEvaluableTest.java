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

package io.almostrealism.relation.test;

import io.almostrealism.code.AdaptEvaluable;
import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.CompositeEvaluable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests {@link CompositeEvaluable}, the shared evaluable that forwards a release to the
 * evaluation and the components it combines, and {@link Memoizing#releaseMemoized(Iterable)},
 * which it releases them with.
 */
public class CompositeEvaluableTest extends TestSuiteBase {

	/** Evaluation is delegated, with the arguments given, to the evaluation. */
	@Test(timeout = 10000)
	public void evaluationIsDelegated() {
		CompositeEvaluable<Object[]> composite = new CompositeEvaluable<>(args -> args);
		Object[] args = { "a", 1 };

		Assert.assertSame(args, composite.evaluate(args));
	}

	/**
	 * Releasing the composite releases the evaluation and every memoizing component exactly once,
	 * ignores components that are {@code null} or do not memoize, and leaves the composite usable.
	 */
	@Test(timeout = 10000)
	public void releaseReachesEvaluationAndComponents() {
		ReleaseCountingEvaluable<String> evaluation = ReleaseCountingEvaluable.returning("value");
		ReleaseCountingEvaluable<String> first = ReleaseCountingEvaluable.returning("first");
		ReleaseCountingEvaluable<String> second = ReleaseCountingEvaluable.returning("second");
		List<ReleaseCountingEvaluable<String>> all = List.of(evaluation, first, second);

		CompositeEvaluable<String> composite =
				new CompositeEvaluable<>(evaluation, first, null, new Object(), second);

		composite.releaseMemoized();
		all.forEach(e -> Assert.assertEquals(1, e.releases().get()));
		Assert.assertEquals("value", composite.evaluate());

		Memoizing.releaseMemoized(composite);
		all.forEach(e -> Assert.assertEquals(2, e.releases().get()));
	}

	/**
	 * The components are copied when the composite is created, may include {@code null}, and are
	 * unaffected by later changes to the collection they were given in.
	 */
	@Test(timeout = 10000)
	public void componentsAreCopiedAtConstruction() {
		ReleaseCountingEvaluable<String> component = ReleaseCountingEvaluable.returning("first");
		ReleaseCountingEvaluable<String> added = ReleaseCountingEvaluable.returning("added");
		List<Object> components = new ArrayList<>(Arrays.asList(component, null));

		CompositeEvaluable<String> composite = new CompositeEvaluable<>(args -> "value", components);
		components.add(added);
		composite.releaseMemoized();

		Assert.assertEquals(1, component.releases().get());
		Assert.assertEquals(0, added.releases().get());
	}

	/**
	 * Every component is released even when releasing an earlier one fails, and the first failure
	 * is reported with the later ones attached to it as suppressed.
	 */
	@Test(timeout = 10000)
	public void releaseContinuesPastFailures() {
		AtomicInteger releases = new AtomicInteger();
		IllegalStateException firstFailure = new IllegalStateException("first");
		IllegalArgumentException secondFailure = new IllegalArgumentException("second");

		CompositeEvaluable<String> composite = new CompositeEvaluable<>(
				new ReleaseCountingEvaluable<>(args -> "value", releases, firstFailure),
				ReleaseCountingEvaluable.returning("plain", releases),
				new ReleaseCountingEvaluable<>(args -> "other", releases, secondFailure));

		IllegalStateException thrown =
				Assert.assertThrows(IllegalStateException.class, composite::releaseMemoized);
		Assert.assertSame(firstFailure, thrown);
		Assert.assertArrayEquals(new Throwable[] { secondFailure }, thrown.getSuppressed());
		Assert.assertEquals(3, releases.get());
	}

	/** Destinations come from the factory when one is given, and from the evaluation otherwise. */
	@Test(timeout = 10000)
	public void destinationsComeFromFactoryOrEvaluation() {
		AtomicInteger requested = new AtomicInteger();
		Evaluable<PackedCollection> evaluation = new Evaluable<>() {
			@Override
			public Multiple<PackedCollection> createDestination(int size) {
				requested.set(size);
				return new PackedCollection(size);
			}

			@Override
			public PackedCollection evaluate(Object... args) { return null; }
		};

		Multiple<PackedCollection> delegated = new CompositeEvaluable<>(evaluation).createDestination(3);
		Assert.assertEquals(3, requested.get());
		Assert.assertEquals(3, ((PackedCollection) delegated).getMemLength());

		Multiple<PackedCollection> created =
				new CompositeEvaluable<>(evaluation, size -> new PackedCollection(size), List.of()).createDestination(5);
		Assert.assertEquals("the evaluation must not be asked when there is a factory", 3, requested.get());
		Assert.assertEquals(5, ((PackedCollection) created).getMemLength());
	}

	/**
	 * An {@link AdaptEvaluable} evaluates its primary evaluable with the value of each argument
	 * evaluable, in order, creates the destinations of the primary evaluable, and releases the
	 * primary and every argument evaluable once.
	 */
	@Test(timeout = 10000)
	public void adaptEvaluableSuppliesArgumentValues() {
		AtomicInteger releases = new AtomicInteger();
		Evaluable<String> primary = new ReleaseCountingEvaluable<>(args -> args[0] + "-" + args[1], releases);
		Evaluable<String> first = new ReleaseCountingEvaluable<>(args -> "a" + args[0], releases);
		Evaluable<String> second = new ReleaseCountingEvaluable<>(args -> "b" + args[0], releases);

		AdaptEvaluable<String> adapted = new AdaptEvaluable<>(primary, first, second);
		Assert.assertEquals("a1-b1", adapted.evaluate(1));

		adapted.releaseMemoized();
		Assert.assertEquals(3, releases.get());
		Assert.assertEquals("a2-b2", adapted.evaluate(2));

		Evaluable<PackedCollection> allocating =
				new CompositeEvaluable<>(args -> null, size -> new PackedCollection(size), List.of());
		Assert.assertEquals(4, ((PackedCollection)
				new AdaptEvaluable<>(allocating).createDestination(4)).getMemLength());
	}

	/**
	 * {@link Memoizing#releaseMemoized(Iterable)} releases each memoizing element once, ignores
	 * every other element, counts the memoizing ones, and treats {@code null} as empty.
	 */
	@Test(timeout = 10000)
	public void releaseOfIterableCountsMemoizingElements() {
		AtomicInteger releases = new AtomicInteger();
		Memoizing memoizing = releases::incrementAndGet;

		Assert.assertEquals(0, Memoizing.releaseMemoized((Iterable<Object>) null));
		Assert.assertEquals(2, Memoizing.releaseMemoized(Arrays.asList(memoizing, null, "other", memoizing)));
		Assert.assertEquals(2, releases.get());
	}

	/**
	 * {@link Memoizing#releaseMemoized(Iterable)} releases every element even when releasing an
	 * earlier one fails, then rethrows the first failure with the later one attached as suppressed.
	 */
	@Test(timeout = 10000)
	public void releaseOfIterableContinuesPastFailures() {
		AtomicInteger releases = new AtomicInteger();
		IllegalStateException first = new IllegalStateException("first");
		IllegalArgumentException second = new IllegalArgumentException("second");
		Memoizing failsFirst = new ReleaseCountingEvaluable<>(args -> null, releases, first);
		Memoizing succeeds = releases::incrementAndGet;
		Memoizing failsSecond = new ReleaseCountingEvaluable<>(args -> null, releases, second);

		try {
			Memoizing.releaseMemoized(Arrays.asList(failsFirst, succeeds, failsSecond));
			Assert.fail("Expected the first release failure to propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(first, e);
			Assert.assertArrayEquals(new Throwable[] { second }, e.getSuppressed());
		}

		Assert.assertEquals(3, releases.get());
	}
}
