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

import org.almostrealism.collect.PackedCollection;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.SharedResources;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A release of {@link SharedResources}, such as the constant values an operation evaluated, never
 * destroys a value while an invocation reading it is in flight: the value is destroyed when the
 * last such invocation ends, and a value the release destroyed cannot be bound again; one
 * destroyed by other code is reported.
 */
public class SharedResourcesTest extends TestSuiteBase {
	/** A release with no invocation in flight destroys every value at once. */
	@Test(timeout = 30000)
	public void releaseWithoutInvocationsDestroys() {
		SharedResources<PackedCollection> constants = new SharedResources<>(PackedCollection::isDestroyed);
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		constants.release();
		assertTrue("an unbound value must be destroyed by the release", value.isDestroyed());
		Assert.assertFalse("a destroyed value must not be bound", constants.holdsAll(List.of(value)));
	}

	/**
	 * A value that is a view of the memory allocated for it, and longer than that memory because
	 * it repeats it, is released together with that memory, which destroying the view alone does
	 * not reach, and neither is destroyed while an invocation reads the value.
	 */
	@Test(timeout = 30000)
	public void releaseDestroysMemoryBehindRepeatedValue() {
		SharedResources<PackedCollection> constants = new SharedResources<>(PackedCollection::isDestroyed);
		PackedCollection allocated = new PackedCollection(4);
		PackedCollection value = allocated.repeat(3);
		constants.add(value, allocated);

		SharedResources<PackedCollection>.Reader invocation = constants.begin();
		invocation.bind(List.of(value));
		constants.release();
		assertFalse("memory an invocation reads through a view must survive the release",
				allocated.isDestroyed());

		invocation.end();
		assertTrue("the memory behind the value must be destroyed with it", allocated.isDestroyed());
		assertTrue(value.isDestroyed());
	}

	/**
	 * A release while invocations are in flight keeps the values until the last of them ends,
	 * and ending one more than once does not end another.
	 */
	@Test(timeout = 30000)
	public void releaseWaitsForInvocationsInFlight() {
		SharedResources<PackedCollection> constants = new SharedResources<>(PackedCollection::isDestroyed);
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		assertTrue(constants.holdsAll(List.of(value)));
		SharedResources<PackedCollection>.Reader first = constants.begin();
		first.bind(List.of(value));
		SharedResources<PackedCollection>.Reader second = constants.begin();
		second.bind(List.of(value));

		constants.release();
		assertFalse("a value bound by an invocation in flight must survive the release",
				value.isDestroyed());

		first.end();
		first.end();
		assertFalse("the value must survive until every invocation that bound it has ended",
				value.isDestroyed());

		assertTrue("a retired value that is not destroyed yet may still be bound",
				constants.holdsAll(List.of(value)));
		SharedResources<PackedCollection>.Reader third = constants.begin();
		second.end();
		assertFalse("an invocation that has not bound its values keeps every value",
				value.isDestroyed());

		third.bind(List.of(value));
		assertFalse(value.isDestroyed());

		third.end();
		assertTrue("the last invocation to end must destroy the released value", value.isDestroyed());
	}

	/** A value that was not released stays alive when the invocations that bound it end. */
	@Test(timeout = 30000)
	public void endingInvocationsKeepsLiveValues() {
		SharedResources<PackedCollection> constants = new SharedResources<>(PackedCollection::isDestroyed);
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		SharedResources<PackedCollection>.Reader invocation = constants.begin();
		invocation.bind(List.of(value));
		invocation.end();
		assertFalse("a value the snapshot can still carry over must not be destroyed",
				value.isDestroyed());

		constants.release();
		assertTrue(value.isDestroyed());
	}

	/**
	 * A value added while an invocation is in flight, as a preparation the invocation makes
	 * after it began, survives a release until that invocation ends.
	 */
	@Test(timeout = 30000)
	public void valueAddedDuringInvocationSurvivesRelease() {
		SharedResources<PackedCollection> constants = new SharedResources<>(PackedCollection::isDestroyed);
		SharedResources<PackedCollection>.Reader invocation = constants.begin();

		PackedCollection value = new PackedCollection(4);
		constants.add(value);
		constants.release();
		assertFalse("a value prepared by an invocation in flight must survive the release",
				value.isDestroyed());
		assertTrue(constants.holdsAll(List.of(value)));

		invocation.bind(List.of(value));
		assertFalse("a value the invocation bound must survive until it ends", value.isDestroyed());

		invocation.end();
		assertTrue(value.isDestroyed());
	}

	/**
	 * A retired value is destroyed once the invocations that bound it end, even while another
	 * invocation of the operation that bound a different value is still in flight, so an
	 * operation whose invocations always overlap does not keep every value it retired.
	 */
	@Test(timeout = 30000)
	public void overlappingInvocationsDoNotKeepValuesTheyDidNotBind() {
		SharedResources<PackedCollection> constants = new SharedResources<>(PackedCollection::isDestroyed);
		PackedCollection first = new PackedCollection(4);
		constants.add(first);

		SharedResources<PackedCollection>.Reader running = constants.begin();
		running.bind(List.of(first));
		constants.release();

		List<PackedCollection> later = new ArrayList<>();

		for (int i = 0; i < 4; i++) {
			PackedCollection value = new PackedCollection(4);
			later.add(value);
			constants.add(value);

			SharedResources<PackedCollection>.Reader invocation = constants.begin();
			invocation.bind(List.of(value));
			constants.release();
			assertFalse("a value bound by an invocation in flight must survive the release",
					value.isDestroyed());

			invocation.end();
			assertTrue("a retired value no invocation in flight bound must be destroyed",
					value.isDestroyed());
		}

		assertFalse("the value of the invocation still in flight must survive", first.isDestroyed());
		running.end();
		assertTrue(first.isDestroyed());
		assertTrue(later.stream().allMatch(PackedCollection::isDestroyed));
	}

	/**
	 * A value destroyed by something other than the release, while it is still held, is
	 * memory destroyed by code that does not own it: that is reported, never recovered from
	 * by evaluating the value again.
	 */
	@Test(timeout = 30000)
	public void valueDestroyedElsewhereIsReported() {
		SharedResources<PackedCollection> constants = new SharedResources<>(PackedCollection::isDestroyed);
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		value.destroy();
		assertTrue("a held value is still held after a foreign destroy", constants.holds(value));
		Assert.assertThrows(IllegalStateException.class, () -> constants.holdsAll(List.of(value)));
		constants.release();
	}

	/**
	 * A value whose destruction fails does not prevent the other values released with it from
	 * being destroyed, whether the release or the end of an invocation destroys them, and the
	 * failure is reported.
	 */
	@Test(timeout = 30000)
	public void failedDestroyDoesNotKeepOtherValues() {
		for (boolean inFlight : new boolean[] { false, true }) {
			SharedResources<PackedCollection> constants = new SharedResources<>(PackedCollection::isDestroyed);
			PackedCollection failing = new PackedCollection(4) {
				@Override
				public void destroy() {
					super.destroy();
					throw new IllegalStateException("deallocation failed");
				}
			};
			PackedCollection other = new PackedCollection(4);
			constants.add(failing);
			constants.add(other);

			Runnable destroying = constants::release;

			if (inFlight) {
				SharedResources<PackedCollection>.Reader invocation = constants.begin();
				invocation.bind(List.of(failing, other));
				constants.release();
				assertFalse(other.isDestroyed());
				destroying = invocation::end;
			}

			IllegalStateException failure = Assert.assertThrows(IllegalStateException.class, destroying::run);
			Assert.assertEquals("deallocation failed", failure.getMessage());
			assertTrue("the value after the failing one must be destroyed", other.isDestroyed());
		}
	}

	/**
	 * Resources need not be memory: any {@link Destroyable} is shared the same way, and without a
	 * way to tell whether a resource was destroyed elsewhere, a held resource is simply available.
	 */
	@Test(timeout = 30000)
	public void anyDestroyableIsShared() {
		AtomicInteger destroyed = new AtomicInteger();
		Destroyable resource = new CountedResource(destroyed);
		Destroyable allocation = new CountedResource(destroyed);

		SharedResources<Destroyable> resources = new SharedResources<>();
		resources.add(resource, allocation);
		assertTrue(resources.holdsAll(List.of(resource)));

		SharedResources<Destroyable>.Reader reader = resources.begin();
		reader.bind(List.of(resource));
		resources.release();
		Assert.assertEquals("a resource in use must not be destroyed", 0, destroyed.get());

		reader.end();
		Assert.assertEquals("the resource and its allocation are destroyed once", 2, destroyed.get());
		Assert.assertFalse(resources.holds(resource));
	}

	/** A reader that is bound twice is refused, and ending it after the refusal still works. */
	@Test(timeout = 30000)
	public void readerBindsOnce() {
		SharedResources<PackedCollection> constants = new SharedResources<>(PackedCollection::isDestroyed);
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		SharedResources<PackedCollection>.Reader reader = constants.begin();
		reader.bind(List.of(value));
		Assert.assertThrows(IllegalStateException.class, () -> reader.bind(List.of(value)));

		constants.release();
		assertFalse(value.isDestroyed());
		reader.end();
		assertTrue(value.isDestroyed());
		Assert.assertThrows(IllegalStateException.class, () -> reader.bind(List.of(value)));
	}

	/** A resource that is not memory, which counts how often it is destroyed. */
	private static final class CountedResource implements Destroyable {
		/** Counts the destructions. */
		private final AtomicInteger destroyed;

		/**
		 * Creates the resource.
		 *
		 * @param destroyed counts the destructions
		 */
		private CountedResource(AtomicInteger destroyed) {
			this.destroyed = destroyed;
		}

		@Override
		public void destroy() { destroyed.incrementAndGet(); }
	}
}
