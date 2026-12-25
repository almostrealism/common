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

package org.almostrealism.io;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.OptionalInt;

/**
 * Locks the contract of {@link SystemUtils#getInt(String)}: surrounding whitespace is
 * ignored, a blank value counts as missing, and a value that is not an integer gives
 * an empty result.
 */
public class SystemUtilsGetIntTest {
	/** A disposable property key used only by these tests. */
	private static final String KEY = "AR_TEST_GET_INT_PROPERTY";

	/** Original value of {@link #KEY}, captured before each test for restore. */
	private String original;

	/** Captures the property these tests mutate so it can be restored. */
	@Before
	public void captureProperty() {
		original = System.getProperty(KEY);
	}

	/** Restores the property to its value before the test. */
	@After
	public void restoreProperty() {
		if (original == null) {
			System.clearProperty(KEY);
		} else {
			System.setProperty(KEY, original);
		}
	}

	/**
	 * Returns the result of {@link SystemUtils#getInt(String)} with {@link #KEY} set to
	 * the given value.
	 *
	 * @param value the value to set
	 * @return the parsed result
	 */
	private static OptionalInt read(String value) {
		System.setProperty(KEY, value);
		return SystemUtils.getInt(KEY);
	}

	/** A missing value gives an empty result. */
	@Test(timeout = 30000)
	public void missingValueIsEmpty() {
		System.clearProperty(KEY);
		Assert.assertFalse(SystemUtils.getInt(KEY).isPresent());
	}

	/** Integers, including zero and negatives, are returned unchanged. */
	@Test(timeout = 30000)
	public void integerIsParsed() {
		Assert.assertEquals(OptionalInt.of(250), read("250"));
		Assert.assertEquals(OptionalInt.of(0), read("0"));
		Assert.assertEquals(OptionalInt.of(-3), read("-3"));
	}

	/** Surrounding whitespace is ignored. */
	@Test(timeout = 30000)
	public void whitespaceIsTrimmed() {
		Assert.assertEquals(OptionalInt.of(7), read(" 7 "));
		Assert.assertEquals(OptionalInt.of(12), read("12\n"));
	}

	/** A blank value counts as missing. */
	@Test(timeout = 30000)
	public void blankValueIsEmpty() {
		Assert.assertFalse(read("").isPresent());
		Assert.assertFalse(read("   ").isPresent());
	}

	/** A value that is not an integer gives an empty result. */
	@Test(timeout = 30000)
	public void invalidValueIsEmpty() {
		Assert.assertFalse(read("lots").isPresent());
		Assert.assertFalse(read("12.5").isPresent());
	}
}
