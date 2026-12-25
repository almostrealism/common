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
 * A release of the constant values an operation cached never destroys a value that an
 * invocation in flight bound: the value is destroyed when the last such invocation ends, and a
 * value destroyed already cannot be bound again.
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
		Assert.assertNull("a destroyed value must not be bound", constants.bind(List.of(value)));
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

		Runnable first = constants.bind(List.of(value));
		Runnable second = constants.bind(List.of(value));
		assertNotNull(first);
		assertNotNull(second);

		constants.release();
		assertFalse("a value bound by an invocation in flight must survive the release",
				value.isDestroyed());

		first.run();
		first.run();
		assertFalse("the value must survive until every invocation that bound it has ended",
				value.isDestroyed());

		Runnable third = constants.bind(List.of(value));
		assertNotNull("a retired value that is not destroyed yet may still be bound", third);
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

		Runnable invocation = constants.bind(List.of(value));
		assertNotNull(invocation);
		invocation.run();
		assertFalse("a value the snapshot can still carry over must not be destroyed",
				value.isDestroyed());

		constants.release();
		assertTrue(value.isDestroyed());
	}
}
