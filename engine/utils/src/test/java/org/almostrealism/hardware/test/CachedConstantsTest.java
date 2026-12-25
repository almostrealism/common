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

import java.util.List;

/**
 * A release of the constant values an operation cached never destroys a value while an
 * invocation is in flight: the value is destroyed when the last such invocation ends, and a
 * value destroyed already, by the release or otherwise, cannot be bound again.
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
	 * A release while invocations are in flight keeps the values until the last of them ends,
	 * and ending one more than once does not end another.
	 */
	@Test(timeout = 30000)
	public void releaseWaitsForInvocationsInFlight() {
		CachedConstants constants = new CachedConstants();
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		assertTrue(constants.holdsAll(List.of(value)));
		Runnable first = constants.begin();
		Runnable second = constants.begin();

		constants.release();
		assertFalse("a value bound by an invocation in flight must survive the release",
				value.isDestroyed());

		first.run();
		first.run();
		assertFalse("the value must survive until every invocation that bound it has ended",
				value.isDestroyed());

		assertTrue("a retired value that is not destroyed yet may still be bound",
				constants.holdsAll(List.of(value)));
		Runnable third = constants.begin();
		second.run();
		assertFalse(value.isDestroyed());

		third.run();
		assertTrue("the last invocation to end must destroy the released value", value.isDestroyed());
	}

	/** A value that was not released stays alive when the invocations that bound it end. */
	@Test(timeout = 30000)
	public void endingInvocationsKeepsLiveValues() {
		CachedConstants constants = new CachedConstants();
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		Runnable invocation = constants.begin();
		invocation.run();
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
		Runnable invocation = constants.begin();

		PackedCollection value = new PackedCollection(4);
		constants.add(value);
		constants.release();
		assertFalse("a value prepared by an invocation in flight must survive the release",
				value.isDestroyed());
		assertTrue(constants.holdsAll(List.of(value)));

		invocation.run();
		assertTrue(value.isDestroyed());
	}

	/**
	 * A value destroyed by something other than the release, as the exit of a heap stage
	 * destroys what was created in it, cannot be bound, although it is still held.
	 */
	@Test(timeout = 30000)
	public void valueDestroyedElsewhereCannotBeBound() {
		CachedConstants constants = new CachedConstants();
		PackedCollection value = new PackedCollection(4);
		constants.add(value);

		value.destroy();
		assertFalse("a value destroyed elsewhere must not be bound", constants.holdsAll(List.of(value)));
		constants.release();
	}
}
