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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.hardware.HardwareOperatorMap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests the backend-independent behaviour of {@link HardwareOperatorMap}: the per-thread,
 * per-key operator cache, and a destroy that releases the program and operators exactly once
 * and reports the release outside the map's monitor, so a compute context that destroys a
 * cached map while holding its own monitor cannot deadlock against a direct destroy.
 */
public class HardwareOperatorMapTest extends TestSuiteBase {

	/** A program that counts how many times it is released. */
	private static class TestProgram implements Destroyable {
		/** The number of times {@link #destroy()} was called. */
		private int destroyCount;

		@Override
		public void destroy() { destroyCount++; }
	}

	/** The smallest operator that records the program and key it was created for. */
	private static class TestOperator extends HardwareOperator {
		/** The program this operator dispatches. */
		private final TestProgram program;

		/** The key this operator was created for. */
		private final String key;

		/** The number of arguments this operator was created for. */
		private final int argCount;

		/**
		 * Creates an operator for the given program and key.
		 *
		 * @param program  the program to dispatch
		 * @param key      the operator key
		 * @param argCount the number of arguments the kernel expects
		 */
		TestOperator(TestProgram program, String key, int argCount) {
			this.program = program;
			this.key = key;
			this.argCount = argCount;
		}

		@Override
		public boolean isGPU() { return false; }

		@Override
		public List<MemoryProvider<? extends Memory>> getSupportedMemory() { return List.of(); }

		@Override
		protected String getHardwareName() { return "test"; }

		@Override
		protected int getArgCount() { return argCount; }

		@Override
		public String getName() { return key; }

		@Override
		public OperationMetadata getMetadata() { return null; }

		@Override
		public Semaphore accept(Object[] args, Semaphore dependsOn) { return null; }
	}

	/** A map that records the operators it releases and each report of its release. */
	private static class TestMap extends HardwareOperatorMap<TestProgram, TestOperator> {
		/** The operators released by {@link #destroyOperator(TestOperator)}, in order. */
		private final List<TestOperator> destroyedOperators = new ArrayList<>();

		/** For each call to {@link #destroyed()}, whether the map's monitor was held. */
		private final List<Boolean> reportsHoldingMonitor = new ArrayList<>();

		/**
		 * Creates a map for the given program.
		 *
		 * @param name    the kernel name
		 * @param program the program the map releases when destroyed
		 */
		TestMap(String name, TestProgram program) { super(name, program); }

		@Override
		protected TestOperator createOperator(String key, int argCount) {
			return new TestOperator(getProgram(), key, argCount);
		}

		@Override
		protected void destroyOperator(TestOperator operator) { destroyedOperators.add(operator); }

		@Override
		protected void destroyed() { reportsHoldingMonitor.add(Thread.holdsLock(this)); }
	}

	/**
	 * A thread asking twice for the same key receives the same operator, created for the
	 * map's program with the requested argument count, while a different key or a different
	 * thread receives a new one.
	 */
	@Test(timeout = 30000)
	public void operatorsAreCachedPerThreadAndKey() throws InterruptedException {
		TestProgram program = new TestProgram();
		TestMap map = new TestMap("kernel", program);

		Assert.assertEquals("kernel", map.getName());
		Assert.assertFalse(map.isDestroyed());

		TestOperator first = map.get("a", 3);
		Assert.assertSame(first, map.get("a", 3));
		Assert.assertSame(program, first.program);
		Assert.assertEquals("a", first.key);
		Assert.assertEquals(3, first.getArgCount());

		TestOperator other = map.get("b", 2);
		Assert.assertNotSame(first, other);
		Assert.assertEquals("b", other.key);

		AtomicReference<TestOperator> fromOtherThread = new AtomicReference<>();
		Thread thread = new Thread(() -> fromOtherThread.set(map.get("a", 3)));
		thread.start();
		thread.join();

		Assert.assertNotNull(fromOtherThread.get());
		Assert.assertNotSame(first, fromOtherThread.get());
		Assert.assertSame(program, fromOtherThread.get().program);
	}

	/**
	 * Destroying the map releases the program once, releases every operator created on any
	 * thread, and reports the release once; destroying it again does nothing.
	 */
	@Test(timeout = 30000)
	public void destroyReleasesOnceAndReportsOnce() throws InterruptedException {
		TestProgram program = new TestProgram();
		TestMap map = new TestMap("kernel", program);

		TestOperator a = map.get("a", 1);
		TestOperator b = map.get("b", 1);

		AtomicReference<TestOperator> fromOtherThread = new AtomicReference<>();
		Thread thread = new Thread(() -> fromOtherThread.set(map.get("a", 1)));
		thread.start();
		thread.join();

		map.destroy();

		Assert.assertTrue(map.isDestroyed());
		Assert.assertEquals(1, program.destroyCount);
		Assert.assertEquals(List.of(a, b, fromOtherThread.get()), map.destroyedOperators);
		Assert.assertEquals(1, map.reportsHoldingMonitor.size());

		map.destroy();

		Assert.assertTrue(map.isDestroyed());
		Assert.assertEquals(1, program.destroyCount);
		Assert.assertEquals(3, map.destroyedOperators.size());
		Assert.assertEquals(1, map.reportsHoldingMonitor.size());
	}

	/**
	 * A destroyed map refuses to hand out an operator, including one this thread had cached,
	 * since the program it would dispatch has been released.
	 */
	@Test(timeout = 30000)
	public void destroyedMapRefusesOperators() {
		TestMap map = new TestMap("kernel", new TestProgram());
		map.get("a", 1);
		map.destroy();

		IllegalStateException refused =
				Assert.assertThrows(IllegalStateException.class, () -> map.get("a", 1));
		Assert.assertEquals("Cannot get a because the instruction set kernel has been destroyed",
				refused.getMessage());
	}

	/**
	 * A map destroyed before any operator was requested still releases its program and
	 * reports the release, with no operators to release.
	 */
	@Test(timeout = 30000)
	public void destroyWithoutOperators() {
		TestProgram program = new TestProgram();
		TestMap map = new TestMap("kernel", program);

		map.destroy();

		Assert.assertTrue(map.isDestroyed());
		Assert.assertEquals(1, program.destroyCount);
		Assert.assertTrue(map.destroyedOperators.isEmpty());
		Assert.assertEquals(1, map.reportsHoldingMonitor.size());
	}

	/**
	 * When releasing the program fails, and then releasing an operator does too, the map still
	 * releases every operator and reports the release, and the first failure is rethrown with the
	 * later one suppressed. A destroyed map is not released again, so anything skipped would leak.
	 */
	@Test(timeout = 30000)
	public void failedReleaseDoesNotSkipOthers() {
		TestProgram program = new TestProgram() {
			@Override
			public void destroy() {
				super.destroy();
				throw new IllegalStateException("program");
			}
		};

		TestMap map = new TestMap("kernel", program) {
			@Override
			protected void destroyOperator(TestOperator operator) {
				super.destroyOperator(operator);
				if ("a".equals(operator.key)) throw new IllegalStateException("operator");
			}
		};

		TestOperator a = map.get("a", 1);
		TestOperator b = map.get("b", 1);

		IllegalStateException failure = Assert.assertThrows(IllegalStateException.class, map::destroy);
		Assert.assertEquals("program", failure.getMessage());
		Assert.assertEquals(1, failure.getSuppressed().length);
		Assert.assertEquals("operator", failure.getSuppressed()[0].getMessage());

		Assert.assertTrue(map.isDestroyed());
		Assert.assertEquals(List.of(a, b), map.destroyedOperators);
		Assert.assertEquals(List.of(Boolean.FALSE), map.reportsHoldingMonitor);

		map.destroy();
		Assert.assertEquals(1, program.destroyCount);
		Assert.assertEquals(1, map.reportsHoldingMonitor.size());
	}

	/**
	 * The release is reported after the map's monitor has been left. A compute context holds
	 * its own monitor while it destroys a cached map and takes that monitor again when told a
	 * map was destroyed, so reporting while holding the map's monitor would take the two locks
	 * in opposite orders and could deadlock.
	 */
	@Test(timeout = 30000)
	public void releaseIsReportedOutsideTheMapMonitor() {
		TestMap map = new TestMap("kernel", new TestProgram());
		map.get("a", 1);

		map.destroy();

		Assert.assertEquals(List.of(Boolean.FALSE), map.reportsHoldingMonitor);
	}

	/**
	 * A context that holds its own monitor while destroying a map, and whose notification
	 * takes that monitor, does not deadlock against another thread destroying the same map
	 * directly: exactly one of the two destroys reports the release.
	 */
	@Test(timeout = 30000)
	public void concurrentDestroyFromContextAndCaller() throws InterruptedException {
		Object contextMonitor = new Object();
		List<String> reports = new ArrayList<>();

		HardwareOperatorMap<TestProgram, TestOperator> map =
				new HardwareOperatorMap<>("kernel", new TestProgram()) {
					@Override
					protected TestOperator createOperator(String key, int argCount) {
						return new TestOperator(getProgram(), key, argCount);
					}

					@Override
					protected void destroyed() {
						synchronized (contextMonitor) {
							reports.add(Thread.currentThread().getName());
						}
					}
				};

		Thread context = new Thread(() -> {
			synchronized (contextMonitor) {
				map.destroy();
			}
		}, "context");

		Thread caller = new Thread(map::destroy, "caller");

		context.start();
		caller.start();
		context.join(10000);
		caller.join(10000);

		Assert.assertFalse("The context thread deadlocked", context.isAlive());
		Assert.assertFalse("The caller thread deadlocked", caller.isAlive());
		Assert.assertTrue(map.isDestroyed());

		synchronized (contextMonitor) {
			Assert.assertEquals(1, reports.size());
		}
	}
}
