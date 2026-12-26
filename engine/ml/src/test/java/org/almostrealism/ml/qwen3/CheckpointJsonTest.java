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

package org.almostrealism.ml.qwen3;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.almostrealism.ml.CheckpointJson;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Tests for {@link CheckpointJson}: each reader returns the value a field is published with and
 * rejects an absent field or one of another JSON type, instead of coercing it to a default.
 */
public class CheckpointJsonTest extends TestSuiteBase {
	/** A section holding one field of every JSON type. */
	private static final String SECTION = "{\"i\":7,\"big\":3000000000,\"f\":1.5,\"e\":1e-6,"
			+ "\"b\":true,\"s\":\"x\",\"o\":{},\"a\":[1],\"n\":null,\"is\":\"7\",\"bs\":\"true\"}";

	/**
	 * Parses a JSON section.
	 *
	 * @param json the text
	 * @return the parsed node
	 * @throws IOException if the text is not JSON
	 */
	private static JsonNode parse(String json) throws IOException {
		return new ObjectMapper().readTree(json);
	}

	/**
	 * Asserts that reading a field fails with an {@link IllegalArgumentException} naming it.
	 *
	 * @param field the field's name
	 * @param read  the read
	 */
	private static void assertRejected(String field, Runnable read) {
		try {
			read.run();
			Assert.fail("'" + field + "' was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("'" + field + "'"));
		}
	}

	/** Integers are read exactly; fractions, out-of-range values and other types are rejected. */
	@Test(timeout = 5000)
	public void integerRequiresAnIntegralNumberInRange() throws IOException {
		JsonNode section = parse(SECTION);
		Assert.assertEquals(7, CheckpointJson.integer(section, "i"));
		for (String field : new String[] { "big", "f", "e", "b", "s", "o", "a", "n", "is", "missing" }) {
			assertRejected(field, () -> CheckpointJson.integer(section, field));
		}
	}

	/** Numbers of any form are read; strings, booleans and containers are rejected. */
	@Test(timeout = 5000)
	public void numberRequiresANumber() throws IOException {
		JsonNode section = parse(SECTION);
		Assert.assertEquals(7.0, CheckpointJson.number(section, "i"), 0.0);
		Assert.assertEquals(1.5, CheckpointJson.number(section, "f"), 0.0);
		Assert.assertEquals(1e-6, CheckpointJson.number(section, "e"), 0.0);
		for (String field : new String[] { "b", "s", "o", "a", "n", "is", "missing" }) {
			assertRejected(field, () -> CheckpointJson.number(section, field));
		}
	}

	/** Booleans are read; a string spelling of one, a number or null is rejected. */
	@Test(timeout = 5000)
	public void boolRequiresABoolean() throws IOException {
		JsonNode section = parse(SECTION);
		Assert.assertTrue(CheckpointJson.bool(section, "b"));
		Assert.assertFalse(CheckpointJson.bool(parse("{\"b\":false}"), "b"));
		for (String field : new String[] { "i", "s", "bs", "n", "o", "missing" }) {
			assertRejected(field, () -> CheckpointJson.bool(section, field));
		}
	}

	/** An absent optional boolean is false, and a present one must still be a boolean. */
	@Test(timeout = 5000)
	public void optionalBoolDefaultsOnlyWhenAbsent() throws IOException {
		JsonNode section = parse(SECTION);
		Assert.assertFalse(CheckpointJson.optionalBool(section, "missing"));
		Assert.assertTrue(CheckpointJson.optionalBool(section, "b"));
		for (String field : new String[] { "i", "bs", "n" }) {
			assertRejected(field, () -> CheckpointJson.optionalBool(section, field));
		}
	}

	/** Strings and objects are read only when the field has that type. */
	@Test(timeout = 5000)
	public void textAndObjectRequireTheirTypes() throws IOException {
		JsonNode section = parse(SECTION);
		Assert.assertEquals("x", CheckpointJson.text(section, "s"));
		Assert.assertTrue(CheckpointJson.object(section, "o").isObject());
		for (String field : new String[] { "i", "b", "o", "a", "n", "missing" }) {
			assertRejected(field, () -> CheckpointJson.text(section, field));
		}
		for (String field : new String[] { "i", "s", "a", "n", "missing" }) {
			assertRejected(field, () -> CheckpointJson.object(section, field));
		}
	}

	/**
	 * An array of strings is read in order, and an empty one is an empty list; an array holding
	 * anything but strings, a single string, any other type and an absent field are rejected.
	 */
	@Test(timeout = 5000)
	public void textsRequiresAnArrayOfStrings() throws IOException {
		JsonNode section = parse("{\"t\":[\"sliding\",\"full\",\"sliding\"],\"empty\":[],"
				+ "\"mixed\":[\"full\",1],\"nulls\":[null],\"nested\":[[\"x\"]]}");
		Assert.assertEquals(List.of("sliding", "full", "sliding"), CheckpointJson.texts(section, "t"));
		Assert.assertEquals(List.of(), CheckpointJson.texts(section, "empty"));
		for (String field : new String[] { "mixed", "nulls", "nested", "missing" }) {
			assertRejected(field, () -> CheckpointJson.texts(section, field));
		}

		JsonNode scalars = parse(SECTION);
		for (String field : new String[] { "s", "a", "o", "n", "i" }) {
			assertRejected(field, () -> CheckpointJson.texts(scalars, field));
		}
	}

	/**
	 * A file is read only when its top level is an object: an empty file, an array, a scalar
	 * and {@code null} are all rejected.
	 *
	 * @throws IOException if a temporary file cannot be written
	 */
	@Test(timeout = 5000)
	public void readRequiresATopLevelObject() throws IOException {
		Path file = Files.createTempFile("checkpoint", ".json");
		try {
			Files.writeString(file, "{\"a\": 1}");
			Assert.assertEquals(1, CheckpointJson.integer(CheckpointJson.read(file), "a"));

			for (String content : new String[] { "", "[1, 2]", "3", "\"text\"", "null" }) {
				Files.writeString(file, content);
				try {
					CheckpointJson.read(file);
					Assert.fail("a file holding '" + content + "' was accepted");
				} catch (IllegalArgumentException expected) {
					Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("JSON object"));
				}
			}
		} finally {
			Files.deleteIfExists(file);
		}
	}
}
