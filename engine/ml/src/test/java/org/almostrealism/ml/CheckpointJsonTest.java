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

package org.almostrealism.ml;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Tests that {@link CheckpointJson} reads well-formed checkpoint values and refuses a value of
 * the wrong JSON type instead of coercing it to a default.
 */
public class CheckpointJsonTest extends TestSuiteBase {
	/**
	 * Writes a JSON document to a temporary file and reads it.
	 *
	 * @param json the document
	 * @return the file's object
	 * @throws IOException if the file cannot be written or read
	 */
	private static CheckpointJson read(String json) throws IOException {
		Path file = Files.createTempFile("checkpoint", ".json");
		try {
			Files.writeString(file, json);
			return CheckpointJson.read(file);
		} finally {
			Files.delete(file);
		}
	}

	/**
	 * Asserts that reading a value fails with the given type of exception.
	 *
	 * @param expected the exception type
	 * @param read     the read expected to fail
	 */
	private static void assertRefused(Class<? extends Exception> expected, Callable<?> read) {
		Object value;
		try {
			value = read.call();
		} catch (Exception e) {
			Assert.assertTrue("Expected " + expected.getSimpleName() + " but caught " + e,
					expected.isInstance(e));
			return;
		}

		Assert.fail("Expected " + expected.getSimpleName() + " but read " + value);
	}

	/**
	 * Well-formed values, including numbers written as JSON strings, read as their values.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 5000)
	public void readsWellFormedValues() throws IOException {
		CheckpointJson config = read("{\"section\": {\"count\": 8, \"quoted\": \"12\", \"theta\": 1e6,"
				+ " \"eps\": \"1e-6\", \"norm\": true, \"name\": \"x\"}}");
		CheckpointJson section = config.requireObject("section");
		Assert.assertEquals(8, section.requireInt("count"));
		Assert.assertEquals(12, section.requireInt("quoted"));
		Assert.assertEquals(1e6, section.requireDouble("theta"), 0.0);
		Assert.assertEquals(1e-6, section.requireDouble("eps"), 0.0);
		Assert.assertTrue(section.requireBoolean("norm"));
		Assert.assertTrue(section.flag("norm"));
		Assert.assertFalse(section.flag("absent"));
		Assert.assertEquals("x", section.requireText("name"));
	}

	/**
	 * A boolean, a word, a fraction or an object where a number is expected is refused, as is
	 * a number where a boolean or a string is expected.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 5000)
	public void refusesValuesOfTheWrongType() throws IOException {
		CheckpointJson config = read("{\"flag\": true, \"word\": \"not-an-id\", \"fraction\": 1.5,"
				+ " \"object\": {}, \"number\": 3}");
		assertRefused(IllegalArgumentException.class, () -> config.requireInt("flag"));
		assertRefused(IllegalArgumentException.class, () -> config.requireInt("word"));
		assertRefused(IllegalArgumentException.class, () -> config.requireInt("fraction"));
		assertRefused(IllegalArgumentException.class, () -> config.requireInt("object"));
		assertRefused(IllegalArgumentException.class, () -> config.requireInt("absent"));
		assertRefused(IllegalArgumentException.class, () -> config.requireDouble("flag"));
		assertRefused(IllegalArgumentException.class, () -> config.requireDouble("word"));
		assertRefused(IllegalArgumentException.class, () -> config.requireBoolean("number"));
		assertRefused(IllegalArgumentException.class, () -> config.flag("word"));
		assertRefused(IllegalArgumentException.class, () -> config.requireText("number"));
		assertRefused(IllegalArgumentException.class, () -> config.requireObject("number"));
	}

	/**
	 * Every entry of a vocabulary reads as an integer id in file order, and an entry that is
	 * not one fails the whole read rather than collapsing onto id 0.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 5000)
	public void readsIntegerEntriesStrictly() throws IOException {
		Map<String, Integer> ids = read("{\"b\": 1, \"a\": 0}").intEntries();
		Assert.assertEquals(Map.of("a", 0, "b", 1), ids);
		Assert.assertEquals("b", ids.keySet().iterator().next());

		CheckpointJson malformed = read("{\"a\": 0, \"b\": \"not-an-id\"}");
		assertRefused(IllegalArgumentException.class, malformed::intEntries);
		assertRefused(IllegalArgumentException.class,
				() -> read("{\"a\": 0, \"b\": true}").objectEntries());
	}

	/**
	 * A file whose content is not a JSON object is refused when it is read.
	 */
	@Test(timeout = 5000)
	public void refusesAFileThatIsNotAnObject() {
		assertRefused(IOException.class, () -> read("[0, 1]"));
		assertRefused(IOException.class, () -> read("7"));
	}
}
