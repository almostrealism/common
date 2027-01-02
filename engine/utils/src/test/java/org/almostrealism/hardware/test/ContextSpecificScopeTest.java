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

import org.almostrealism.hardware.ctx.ContextSpecific;
import org.almostrealism.hardware.ctx.DefaultContextSpecific;
import org.almostrealism.hardware.ctx.ThreadLocalContextSpecific;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * A {@link ContextSpecific} value belongs to the compute context it was created under.
 * One created inside a scoped context cannot be used after that context is destroyed,
 * and asking for it is an error rather than an occasion to build another; a holder
 * registered as a context listener is given a fresh value per context instead.
 */
public class ContextSpecificScopeTest extends TestSuiteBase {
	/** An unregistered holder's value from a destroyed scope is refused, not replaced. */
	@Test(timeout = 60_000)
	public void valueFromDestroyedScopeIsRefused() {
		ContextSpecific<Object> specific = new DefaultContextSpecific<>(Object::new);
		Object inside = dc(specific::getValue);
		assertTrue("Value was created inside the scope", inside != null);

		try {
			specific.getValue();
		} catch (IllegalStateException e) {
			log("Refused as expected: " + e.getMessage());
			return;
		}

		throw new AssertionError("A value from a destroyed context must not be handed out");
	}

	/**
	 * A holder registered for lifecycle callbacks has the value it created under a
	 * scope disposed of when that scope ends, and keeps the outer value untouched.
	 */
	@Test(timeout = 60_000)
	public void registeredValueIsDisposedWithItsScope() {
		List<Object> disposed = new ArrayList<>();
		ContextSpecific<Object> specific = new DefaultContextSpecific<>(Object::new, disposed::add);
		specific.init();

		try {
			Object before = specific.getValue();
			Object inside = dc(specific::getValue);
			Object after = specific.getValue();

			assertNotSame("Scoped value distinct from the outer value", before, inside);
			assertSame("Outer value after the scope", before, after);
			assertEquals("Disposals", 1, disposed.size());
			assertTrue("Scoped value was disposed", disposed.contains(inside));
		} finally {
			specific.destroy();
		}
	}

	/**
	 * A thread-local holder disposes of the values every thread created, even when
	 * the thread doing the disposing never created a value of its own.
	 */
	@Test(timeout = 60_000)
	public void threadLocalValuesAreDisposedFromAnyThread() throws InterruptedException {
		List<Object> disposed = Collections.synchronizedList(new ArrayList<>());
		ContextSpecific<Object> specific = new ThreadLocalContextSpecific<>(Object::new, disposed::add);
		Object[] fromWorker = new Object[1];

		Thread worker = new Thread(() -> fromWorker[0] = specific.getValue());
		worker.start();
		worker.join();

		specific.destroy();

		assertTrue("Worker created a value", fromWorker[0] != null);
		assertTrue("Worker's value was disposed", disposed.contains(fromWorker[0]));
	}

	/**
	 * An unregistered holder keeps the value it made under the outer context through a
	 * nested scope and after it: that context stays alive throughout, so the value is
	 * still usable. Only a registered holder is given a value per context.
	 */
	@Test(timeout = 60_000)
	public void outerValueSurvivesScope() {
		ContextSpecific<Object> specific = new DefaultContextSpecific<>(Object::new);

		Object before = specific.getValue();
		Object inside = dc(specific::getValue);
		Object after = specific.getValue();

		assertSame("Outer value inside the scope", before, inside);
		assertSame("Outer value after the scope", before, after);
	}

	/**
	 * Visiting the available values reaches the value of every context, creates none where none
	 * was asked for yet, and does not dispose of any.
	 */
	@Test(timeout = 60_000)
	public void forEachAvailableVisitsOnlyCreatedValues() {
		AtomicInteger created = new AtomicInteger();
		List<Object> disposed = new ArrayList<>();
		ContextSpecific<Object> specific = new DefaultContextSpecific<>(() -> {
			created.incrementAndGet();
			return new Object();
		}, disposed::add);
		specific.init();

		try {
			List<Object> visited = new ArrayList<>();
			specific.forEachAvailable(visited::add);
			assertEquals("Values visited before any was created", 0, visited.size());
			assertEquals("Values created by the visit", 0, created.get());

			Object outer = specific.getValue();
			dc(() -> {
				specific.forEachAvailable(visited::add);
				assertEquals("Values visited while the scope has none", 1, visited.size());
				assertSame(outer, visited.get(0));

				Object inside = specific.getValue();
				visited.clear();
				specific.forEachAvailable(visited::add);
				assertEquals("Values visited in the scope", 2, visited.size());
				assertTrue("Both values were visited", visited.contains(outer) && visited.contains(inside));
				assertEquals("Values disposed of by the visits", 0, disposed.size());
				return inside;
			});

			assertEquals("Values created", 2, created.get());
			assertSame("Outer value is still held", outer, specific.getValue());
		} finally {
			specific.destroy();
		}
	}

	/** Applies a visit that always fails, and checks that it reached both values and how it failed. */
	private void assertFailingVisitReachesBoth(ContextSpecific<Object> specific) {
		List<RuntimeException> failures = new ArrayList<>();
		RuntimeException thrown = assertThrows(IllegalStateException.class,
				() -> specific.forEachAvailable(value -> {
					failures.add(new IllegalStateException("visit " + failures.size()));
					throw failures.get(failures.size() - 1);
				}));

		assertEquals("Values visited", 2, failures.size());
		assertSame("The first failure is thrown", failures.get(0), thrown);
		assertSame("The second failure is suppressed", failures.get(1), thrown.getSuppressed()[0]);
	}

	/** A visit that fails for the value of one context still reaches the value of the other. */
	@Test(timeout = 60_000)
	public void forEachAvailableReachesEveryContextWhenOneFails() {
		ContextSpecific<Object> specific = new DefaultContextSpecific<>(Object::new);
		specific.init();

		try {
			specific.getValue();
			dc(() -> {
				Object inside = specific.getValue();
				assertFailingVisitReachesBoth(specific);
				return inside;
			});
		} finally {
			specific.destroy();
		}
	}

	/** A visit that fails for the value of one thread still reaches the value of the other. */
	@Test(timeout = 60_000)
	public void forEachAvailableReachesEveryThreadWhenOneFails() throws InterruptedException {
		ContextSpecific<Object> specific = new ThreadLocalContextSpecific<>(Object::new);
		specific.getValue();

		Thread worker = new Thread(specific::getValue);
		worker.start();
		worker.join();

		assertFailingVisitReachesBoth(specific);
		specific.destroy();
	}

	/** Visiting the available values of a thread-local holder reaches the values of other threads. */
	@Test(timeout = 60_000)
	public void forEachAvailableVisitsValuesOfEveryThread() throws InterruptedException {
		ContextSpecific<Object> specific = new ThreadLocalContextSpecific<>(Object::new);
		Object[] fromWorker = new Object[1];

		Thread worker = new Thread(() -> fromWorker[0] = specific.getValue());
		worker.start();
		worker.join();

		List<Object> visited = new ArrayList<>();
		specific.forEachAvailable(visited::add);
		assertEquals("Values visited", 1, visited.size());
		assertSame("Worker's value was visited", fromWorker[0], visited.get(0));
		specific.destroy();
	}
}
