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

import io.almostrealism.lifecycle.SharedResources;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * A release of {@link SharedResources} never destroys memory while a reader is using it: the
 * memory is destroyed when the last such reader ends, and memory the release destroyed cannot be
 * bound again; memory destroyed by other code is reported.
 */
public class SharedResourcesTest extends TestSuiteBase {
	/**
	 * Creates an empty set of shared memory.
	 *
	 * @return the shared resources
	 */
	private static SharedResources<PackedCollection> sharedMemory() {
		return new SharedResources<>(PackedCollection::isDestroyed);
	}

	/** A release with no reader destroys every value at once. */
	@Test(timeout = 30000)
	public void releaseWithoutReadersDestroys() {
		SharedResources<PackedCollection> shared = sharedMemory();
		PackedCollection value = new PackedCollection(4);
		shared.add(value);

		shared.release();
		assertTrue("an unbound value must be destroyed by the release", value.isDestroyed());
		Assert.assertFalse("a destroyed value must not be bound", shared.holdsAll(List.of(value)));
	}

	/**
	 * A value that is a view of the memory allocated for it, and longer than that memory because
	 * it repeats it, is released together with that memory, which destroying the view alone does
	 * not reach, and neither is destroyed while a reader uses the value.
	 */
	@Test(timeout = 30000)
	public void releaseDestroysMemoryBehindRepeatedValue() {
		SharedResources<PackedCollection> shared = sharedMemory();
		PackedCollection allocated = new PackedCollection(4);
		PackedCollection value = allocated.repeat(3);
		shared.add(value, allocated);

		SharedResources<PackedCollection>.Reader reader = shared.begin();
		reader.bind(List.of(value));
		shared.release();
		assertFalse("memory read through a view must survive the release", allocated.isDestroyed());

		reader.end();
		assertTrue("the memory behind the value must be destroyed with it", allocated.isDestroyed());
		assertTrue(value.isDestroyed());
	}

	/**
	 * A release while there are readers keeps the values until the last of them ends, and ending
	 * one more than once does not end another.
	 */
	@Test(timeout = 30000)
	public void releaseWaitsForReaders() {
		SharedResources<PackedCollection> shared = sharedMemory();
		PackedCollection value = new PackedCollection(4);
		shared.add(value);

		assertTrue(shared.holdsAll(List.of(value)));
		SharedResources<PackedCollection>.Reader first = shared.begin();
		first.bind(List.of(value));
		SharedResources<PackedCollection>.Reader second = shared.begin();
		second.bind(List.of(value));

		shared.release();
		assertFalse("a value bound by a reader must survive the release", value.isDestroyed());

		first.end();
		first.end();
		assertFalse("the value must survive until every reader that bound it has ended",
				value.isDestroyed());

		assertTrue("a retired value that is not destroyed yet may still be bound",
				shared.holdsAll(List.of(value)));
		SharedResources<PackedCollection>.Reader third = shared.begin();
		second.end();
		assertFalse("a reader that has not bound its values keeps every value", value.isDestroyed());

		third.bind(List.of(value));
		assertFalse(value.isDestroyed());

		third.end();
		assertTrue("the last reader to end must destroy the released value", value.isDestroyed());
	}

	/** A value that was not released stays alive when the readers that bound it end. */
	@Test(timeout = 30000)
	public void endingReadersKeepsLiveValues() {
		SharedResources<PackedCollection> shared = sharedMemory();
		PackedCollection value = new PackedCollection(4);
		shared.add(value);

		SharedResources<PackedCollection>.Reader reader = shared.begin();
		reader.bind(List.of(value));
		reader.end();
		assertFalse("a value that has not been released must not be destroyed", value.isDestroyed());

		shared.release();
		assertTrue(value.isDestroyed());
	}

	/**
	 * A value added after a reader began, as one created on behalf of that reader is, survives a
	 * release until that reader ends.
	 */
	@Test(timeout = 30000)
	public void valueAddedAfterReaderBeganSurvivesRelease() {
		SharedResources<PackedCollection> shared = sharedMemory();
		SharedResources<PackedCollection>.Reader reader = shared.begin();

		PackedCollection value = new PackedCollection(4);
		shared.add(value);
		shared.release();
		assertFalse("a value created for a reader must survive the release", value.isDestroyed());
		assertTrue(shared.holdsAll(List.of(value)));

		reader.bind(List.of(value));
		assertFalse("a value the reader bound must survive until it ends", value.isDestroyed());

		reader.end();
		assertTrue(value.isDestroyed());
	}

	/** A reader binds its resources once, and not after it has ended. */
	@Test(timeout = 30000)
	public void readerBindsOnce() {
		SharedResources<PackedCollection> shared = sharedMemory();
		SharedResources<PackedCollection>.Reader reader = shared.begin();
		reader.bind(List.of());
		Assert.assertThrows(IllegalStateException.class, () -> reader.bind(List.of()));

		SharedResources<PackedCollection>.Reader ended = shared.begin();
		ended.end();
		Assert.assertThrows(IllegalStateException.class, () -> ended.bind(List.of()));
	}

	/**
	 * A retired value is destroyed once the readers that bound it end, even while another reader
	 * that bound a different value remains, so an owner whose readers always overlap does not
	 * keep every value it retired.
	 */
	@Test(timeout = 30000)
	public void overlappingReadersDoNotKeepValuesTheyDidNotBind() {
		SharedResources<PackedCollection> shared = sharedMemory();
		PackedCollection first = new PackedCollection(4);
		shared.add(first);

		SharedResources<PackedCollection>.Reader running = shared.begin();
		running.bind(List.of(first));
		shared.release();

		List<PackedCollection> later = new ArrayList<>();

		for (int i = 0; i < 4; i++) {
			PackedCollection value = new PackedCollection(4);
			later.add(value);
			shared.add(value);

			SharedResources<PackedCollection>.Reader reader = shared.begin();
			reader.bind(List.of(value));
			shared.release();
			assertFalse("a value bound by a reader must survive the release", value.isDestroyed());

			reader.end();
			assertTrue("a retired value no reader bound must be destroyed", value.isDestroyed());
		}

		assertFalse("the value of the remaining reader must survive", first.isDestroyed());
		running.end();
		assertTrue(first.isDestroyed());
		assertTrue(later.stream().allMatch(PackedCollection::isDestroyed));
	}

	/**
	 * A value destroyed by something other than the release, while it is still held, is
	 * memory destroyed by code that does not own it: that is reported, never treated as a value
	 * that is merely unavailable.
	 */
	@Test(timeout = 30000)
	public void valueDestroyedElsewhereIsReported() {
		SharedResources<PackedCollection> shared = sharedMemory();
		PackedCollection value = new PackedCollection(4);
		shared.add(value);

		value.destroy();
		assertTrue("a held value is still held after a foreign destroy", shared.holds(value));
		Assert.assertThrows(IllegalStateException.class, () -> shared.holdsAll(List.of(value)));
		shared.release();
	}

	/**
	 * A value whose destruction fails does not prevent the other values released with it from
	 * being destroyed, whether the release or the end of a reader destroys them, and the
	 * failure is reported.
	 */
	@Test(timeout = 30000)
	public void failedDestroyDoesNotKeepOtherValues() {
		for (boolean reading : new boolean[] { false, true }) {
			SharedResources<PackedCollection> shared = sharedMemory();
			PackedCollection failing = new PackedCollection(4) {
				@Override
				public void destroy() {
					super.destroy();
					throw new IllegalStateException("deallocation failed");
				}
			};
			PackedCollection other = new PackedCollection(4);
			shared.add(failing);
			shared.add(other);

			Runnable destroying = shared::release;

			if (reading) {
				SharedResources<PackedCollection>.Reader reader = shared.begin();
				reader.bind(List.of(failing, other));
				shared.release();
				assertFalse(other.isDestroyed());
				destroying = reader::end;
			}

			IllegalStateException failure = Assert.assertThrows(IllegalStateException.class, destroying::run);
			Assert.assertEquals("deallocation failed", failure.getMessage());
			assertTrue("the value after the failing one must be destroyed", other.isDestroyed());
		}
	}
}
