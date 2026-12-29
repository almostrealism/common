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

package io.almostrealism.lifecycle.test;

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.CompositeEvaluable;
import org.almostrealism.lifecycle.RepeatedRunnable;
import org.almostrealism.lifecycle.SuppliedRunnable;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests the operations {@link Memoizing} defines for its holders, and the general purpose types
 * that forward a release to what they are made of.
 */
public class MemoizingTest extends TestSuiteBase {
	/**
	 * {@link Memoizing#releaseMemoized(Object)} releases a {@link Memoizing} object exactly once
	 * per call, returns its argument unchanged, and ignores {@code null} and objects that do not
	 * memoize.
	 */
	@Test(timeout = 10000)
	public void releaseAppliesOnlyToMemoizingObjects() {
		ReleaseCountingEvaluable<String> memoizing = new ReleaseCountingEvaluable<>("value");
		Object other = new Object();

		Assert.assertNull(Memoizing.releaseMemoized((Object) null));
		Assert.assertSame(other, Memoizing.releaseMemoized(other));

		Assert.assertSame(memoizing, Memoizing.releaseMemoized(memoizing));
		Assert.assertEquals(1, memoizing.getReleaseCount());
		Memoizing.releaseMemoized(memoizing);
		Assert.assertEquals(2, memoizing.getReleaseCount());
	}

	/**
	 * Releasing a group reaches every element that memoizes, even after one that fails, whose
	 * failure is reported, and counts them.
	 */
	@Test(timeout = 10000)
	public void groupIsReleasedDespiteFailure() {
		IllegalStateException failure = new IllegalStateException("release failed");
		ReleaseCountingEvaluable<String> failing = new ReleaseCountingEvaluable<>("a", failure);
		ReleaseCountingEvaluable<String> last = new ReleaseCountingEvaluable<>("b");

		Assert.assertEquals(0, Memoizing.releaseMemoized((List<Object>) null));
		Assert.assertEquals(1, Memoizing.releaseMemoized(Arrays.asList(null, "other", last)));
		Assert.assertEquals(1, last.getReleaseCount());

		Assert.assertSame(failure, Assert.assertThrows(IllegalStateException.class,
				() -> Memoizing.releaseMemoized(List.of(failing, last))));
		Assert.assertEquals(1, failing.getReleaseCount());
		Assert.assertEquals(2, last.getReleaseCount());
	}

	/**
	 * {@link Memoizing#applyOnce} returns the result of the request and releases the target
	 * afterwards, also when the request fails, and accepts a target that does not memoize.
	 */
	@Test(timeout = 10000)
	public void applyOnceReleasesAfterTheRequest() {
		ReleaseCountingEvaluable<String> target = new ReleaseCountingEvaluable<>("value");

		Assert.assertEquals("value", Memoizing.applyOnce(target, t -> {
			Assert.assertEquals("the release must follow the request", 0, t.getReleaseCount());
			return t.evaluate();
		}));
		Assert.assertEquals(1, target.getReleaseCount());

		IllegalStateException failure = new IllegalStateException("request failed");
		Assert.assertSame(failure, Assert.assertThrows(IllegalStateException.class,
				() -> Memoizing.applyOnce(target, t -> { throw failure; })));
		Assert.assertEquals(2, target.getReleaseCount());

		Assert.assertEquals(Integer.valueOf(5), Memoizing.applyOnce("other", String::length));
	}

	/**
	 * A {@link CompositeEvaluable} evaluates its function with the arguments it is given, and
	 * releases every component once, whatever the type of the others.
	 */
	@Test(timeout = 10000)
	public void compositeEvaluableReleasesComponents() {
		ReleaseCountingEvaluable<String> first = new ReleaseCountingEvaluable<>("a");
		ReleaseCountingEvaluable<String> last = new ReleaseCountingEvaluable<>("b");
		CompositeEvaluable<String> joined = new CompositeEvaluable<>(
				args -> first.evaluate(args) + args[0] + last.evaluate(args), first, null, "other", last);

		Assert.assertEquals("a-b", joined.evaluate("-"));
		Assert.assertEquals(0, first.getReleaseCount());

		joined.releaseMemoized();
		Assert.assertEquals(1, first.getReleaseCount());
		Assert.assertEquals(1, last.getReleaseCount());
		Assert.assertEquals("a+b", joined.evaluate("+"));
	}

	/**
	 * A {@link SuppliedRunnable} creates its operation when it is first run and keeps it, and a
	 * release reaches the operation without creating it.
	 */
	@Test(timeout = 10000)
	public void suppliedRunnableIsCreatedOnce() {
		AtomicInteger created = new AtomicInteger();
		ReleaseCountingEvaluable<String> operation = new ReleaseCountingEvaluable<>("value");
		SuppliedRunnable supplied = new SuppliedRunnable(() -> {
			created.incrementAndGet();
			return operation;
		});

		supplied.releaseMemoized();
		Assert.assertEquals("a release must not create the operation", 0, created.get());

		supplied.run();
		supplied.releaseMemoized();
		supplied.run();
		Assert.assertEquals(1, created.get());
		Assert.assertEquals(2, operation.getEvaluationCount());
		Assert.assertEquals(1, operation.getReleaseCount());
	}

	/** A {@link RepeatedRunnable} runs its operation the given number of times, and forwards a release once. */
	@Test(timeout = 10000)
	public void repeatedRunnableRunsAndReleases() {
		ReleaseCountingEvaluable<String> operation = new ReleaseCountingEvaluable<>("value");
		RepeatedRunnable repeated = new RepeatedRunnable(operation, 3);

		repeated.run();
		Assert.assertEquals(3, operation.getEvaluationCount());

		repeated.releaseMemoized();
		Assert.assertEquals(1, operation.getReleaseCount());
	}
}
