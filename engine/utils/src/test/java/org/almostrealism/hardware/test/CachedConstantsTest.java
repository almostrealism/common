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
import org.almostrealism.hardware.CachedConstants;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * A release of the constant values an operation cached never destroys a value while an
 * invocation is in flight: the value is destroyed when the last such invocation ends, and a
 * value the release destroyed cannot be bound again; one destroyed by other code is reported.
 */
public class CachedConstantsTest extends TestSuiteBase {
	/** A release with no invocation in flight destroys every value at once. */
	@Test(timeout = 30000)
	public void releaseWithoutInvocationsDestroys() {
		CachedConstants constants = new CachedConstants();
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
		CachedConstants constants = new CachedConstants();
		PackedCollection allocated = new PackedCollection(4);
		PackedCollection value = allocated.repeat(3);
		constants.add(value, allocated);

		CachedConstants.Invocation invocation = constants.begin();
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
		CachedConstants constants = new CachedConstants();
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		assertTrue(constants.holdsAll(List.of(value)));
		CachedConstants.Invocation first = constants.begin();
		first.bind(List.of(value));
		CachedConstants.Invocation second = constants.begin();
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
		CachedConstants.Invocation third = constants.begin();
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
		CachedConstants constants = new CachedConstants();
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		CachedConstants.Invocation invocation = constants.begin();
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
		CachedConstants constants = new CachedConstants();
		CachedConstants.Invocation invocation = constants.begin();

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
		CachedConstants constants = new CachedConstants();
		PackedCollection first = new PackedCollection(4);
		constants.add(first);

		CachedConstants.Invocation running = constants.begin();
		running.bind(List.of(first));
		constants.release();

		List<PackedCollection> later = new ArrayList<>();

		for (int i = 0; i < 4; i++) {
			PackedCollection value = new PackedCollection(4);
			later.add(value);
			constants.add(value);

			CachedConstants.Invocation invocation = constants.begin();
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
		CachedConstants constants = new CachedConstants();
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
			CachedConstants constants = new CachedConstants();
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
				CachedConstants.Invocation invocation = constants.begin();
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
}
