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

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.StreamSupport;

/**
 * Strict readers for the JSON files a Hugging Face checkpoint publishes beside its weights
 * ({@code config.json}, {@code vocab.json}, {@code tokenizer_config.json}).
 *
 * <p>Jackson's {@code asInt()}, {@code asBoolean()} and {@code asDouble()} coerce a value of the
 * wrong type to a default (a string {@code "bad"} becomes {@code 0} or {@code false}), and
 * {@code properties()} of an array or scalar is simply empty. A malformed checkpoint would then
 * load with different settings or a missing vocabulary. Every reader here instead requires the
 * value to have the JSON type the field is published with, and rejects anything else with an
 * {@link IllegalArgumentException} naming the field.</p>
 */
public final class CheckpointJson {
	/** Parses the checkpoint's JSON files. */
	private static final ObjectMapper JSON = new ObjectMapper();

	/** Not instantiated. */
	private CheckpointJson() { }

	/**
	 * Reads a JSON file whose top level is an object.
	 *
	 * @param file the file
	 * @return its top-level object
	 * @throws IOException if the file cannot be read or is not JSON
	 * @throws IllegalArgumentException if the file is empty or its top level is not an object
	 */
	public static JsonNode read(Path file) throws IOException {
		JsonNode root = JSON.readTree(file.toFile());
		if (root == null || !root.isObject()) {
			throw new IllegalArgumentException(file + " does not hold a JSON object");
		}

		return root;
	}

	/**
	 * Returns a field whose value is a JSON object.
	 *
	 * @param parent the object holding the field
	 * @param field  the field's name
	 * @return the field's value
	 * @throws IllegalArgumentException if the field is absent or not an object
	 */
	public static JsonNode object(JsonNode parent, String field) {
		return require(parent, field, JsonNode::isObject, "an object");
	}

	/**
	 * Returns a field whose value is an integer that fits in an {@code int}.
	 *
	 * @param parent the object holding the field
	 * @param field  the field's name
	 * @return the field's value
	 * @throws IllegalArgumentException if the field is absent, not an integer, or out of range
	 */
	public static int integer(JsonNode parent, String field) {
		return require(parent, field, v -> v.isIntegralNumber() && v.canConvertToInt(),
				"an integer").intValue();
	}

	/**
	 * Returns a field whose value is a JSON number.
	 *
	 * @param parent the object holding the field
	 * @param field  the field's name
	 * @return the field's value
	 * @throws IllegalArgumentException if the field is absent or not a number
	 */
	public static double number(JsonNode parent, String field) {
		return require(parent, field, JsonNode::isNumber, "a number").doubleValue();
	}

	/**
	 * Returns a field whose value is a JSON boolean.
	 *
	 * @param parent the object holding the field
	 * @param field  the field's name
	 * @return the field's value
	 * @throws IllegalArgumentException if the field is absent or not a boolean
	 */
	public static boolean bool(JsonNode parent, String field) {
		return require(parent, field, JsonNode::isBoolean, "a boolean").booleanValue();
	}

	/**
	 * Returns a field whose value, when present, is a JSON boolean; an absent field is
	 * {@code false}.
	 *
	 * @param parent the object holding the field
	 * @param field  the field's name
	 * @return the field's value, or false when it is absent
	 * @throws IllegalArgumentException if the field is present but not a boolean
	 */
	public static boolean optionalBool(JsonNode parent, String field) {
		return parent.has(field) && bool(parent, field);
	}

	/**
	 * Returns a field whose value is a JSON string.
	 *
	 * @param parent the object holding the field
	 * @param field  the field's name
	 * @return the field's value
	 * @throws IllegalArgumentException if the field is absent or not a string
	 */
	public static String text(JsonNode parent, String field) {
		return require(parent, field, JsonNode::isTextual, "a string").textValue();
	}

	/**
	 * Returns a field whose value is a JSON array of strings, such as the per-layer
	 * {@code layer_types} of a decoder that alternates attention kinds.
	 *
	 * @param parent the object holding the field
	 * @param field  the field's name
	 * @return the strings, in order
	 * @throws IllegalArgumentException if the field is absent, not an array, or holds anything
	 *                                  other than strings
	 */
	public static List<String> texts(JsonNode parent, String field) {
		JsonNode array = require(parent, field,
				v -> v.isArray() && StreamSupport.stream(v.spliterator(), false).allMatch(JsonNode::isTextual),
				"an array of strings");
		List<String> values = new ArrayList<>();
		array.forEach(v -> values.add(v.textValue()));
		return values;
	}

	/**
	 * Returns a field's value after checking it has the expected JSON type.
	 *
	 * @param parent   the object holding the field
	 * @param field    the field's name
	 * @param accepted whether a value has the expected type
	 * @param expected the expected type, for the error message
	 * @return the field's value
	 * @throws IllegalArgumentException if the field is absent or {@code accepted} rejects it
	 */
	private static JsonNode require(JsonNode parent, String field, Predicate<JsonNode> accepted,
									String expected) {
		JsonNode value = parent.get(field);
		if (value == null) {
			throw new IllegalArgumentException("No value for property '" + field + "'");
		}
		if (!accepted.test(value)) {
			throw new IllegalArgumentException("'" + field + "' is " + value + ", not " + expected);
		}

		return value;
	}
}
