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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A JSON object read from one of the files a Hugging Face checkpoint publishes beside its
 * weights ({@code config.json}, {@code vocab.json}, {@code tokenizer_config.json}), or one of
 * the objects nested inside such a file.
 *
 * <p>Every value is read strictly. A checkpoint's JSON decides the shape of the model built
 * from it, so a value of the wrong JSON type (a boolean where a count is expected, a word
 * where a token id is expected, an array where a mapping is expected) is refused with an
 * error naming where it was found, rather than coerced to {@code 0}, {@code false} or an
 * empty mapping. A number may be given as a JSON string of that number, as the checkpoint
 * readers have always accepted.</p>
 *
 * @author Michael Murray
 */
public class CheckpointJson {
	/** Parses the files this class reads. */
	private static final ObjectMapper JSON = new ObjectMapper();

	/** Where this object was found, such as {@code config.json thinker_config}. */
	private final String location;

	/** The object itself. */
	private final JsonNode node;

	/**
	 * Wraps a JSON object.
	 *
	 * @param location where the object was found, for error messages
	 * @param node     the object
	 * @throws IllegalArgumentException if the node is not a JSON object
	 */
	protected CheckpointJson(String location, JsonNode node) {
		if (node == null || !node.isObject()) {
			throw new IllegalArgumentException("Expected a JSON object for " + location);
		}

		this.location = location;
		this.node = node;
	}

	/**
	 * Reads a checkpoint file whose content is one JSON object.
	 *
	 * @param file the file
	 * @return the file's object
	 * @throws IOException if the file cannot be read or parsed, or does not hold a JSON object
	 */
	public static CheckpointJson read(Path file) throws IOException {
		JsonNode root = JSON.readTree(file.toFile());
		if (root == null || !root.isObject()) {
			throw new IOException("Expected a JSON object in " + file);
		}

		return new CheckpointJson(String.valueOf(file.getFileName()), root);
	}

	/**
	 * Returns the object this object holds under a name.
	 *
	 * @param name the property's name
	 * @return the nested object
	 * @throws IllegalArgumentException if the property is absent or is not a JSON object
	 */
	public CheckpointJson requireObject(String name) {
		return new CheckpointJson(location + " " + name, require(name));
	}

	/**
	 * Returns an integer property.
	 *
	 * @param name the property's name
	 * @return its value
	 * @throws IllegalArgumentException if the property is absent or is not an integer
	 */
	public int requireInt(String name) {
		return toInt(location + " " + name, require(name));
	}

	/**
	 * Returns a numeric property.
	 *
	 * @param name the property's name
	 * @return its value
	 * @throws IllegalArgumentException if the property is absent or is not a number
	 */
	public double requireDouble(String name) {
		JsonNode value = require(name);
		if (value.isNumber()) return value.doubleValue();
		if (value.isTextual()) {
			try {
				return Double.parseDouble(value.textValue());
			} catch (NumberFormatException e) {
				throw invalid(name, "a number", value);
			}
		}

		throw invalid(name, "a number", value);
	}

	/**
	 * Returns a boolean property.
	 *
	 * @param name the property's name
	 * @return its value
	 * @throws IllegalArgumentException if the property is absent or is not a boolean
	 */
	public boolean requireBoolean(String name) {
		return toBoolean(name, require(name));
	}

	/**
	 * Returns a boolean property that is false when absent, such as an added token's
	 * {@code special}.
	 *
	 * @param name the property's name
	 * @return its value, or false when it is absent or null
	 * @throws IllegalArgumentException if the property is present and is not a boolean
	 */
	public boolean flag(String name) {
		JsonNode value = node.get(name);
		return value != null && !value.isNull() && toBoolean(name, value);
	}

	/**
	 * Returns a string property.
	 *
	 * @param name the property's name
	 * @return its value
	 * @throws IllegalArgumentException if the property is absent or is not a string
	 */
	public String requireText(String name) {
		JsonNode value = require(name);
		if (!value.isTextual()) throw invalid(name, "a string", value);
		return value.textValue();
	}

	/**
	 * Returns every property of this object as an integer, in the order the file gives them,
	 * as a vocabulary maps each token to its id.
	 *
	 * @return each property's name and integer value
	 * @throws IllegalArgumentException if any property is not an integer
	 */
	public Map<String, Integer> intEntries() {
		Map<String, Integer> entries = new LinkedHashMap<>();
		node.properties().forEach(e ->
				entries.put(e.getKey(), toInt(location + " " + e.getKey(), e.getValue())));
		return entries;
	}

	/**
	 * Returns every property of this object as an object, in the order the file gives them,
	 * as {@code added_tokens_decoder} maps each token id to its description.
	 *
	 * @return each property's name and object value
	 * @throws IllegalArgumentException if any property is not a JSON object
	 */
	public Map<String, CheckpointJson> objectEntries() {
		Map<String, CheckpointJson> entries = new LinkedHashMap<>();
		node.properties().forEach(e ->
				entries.put(e.getKey(), new CheckpointJson(location + " " + e.getKey(), e.getValue())));
		return entries;
	}

	/**
	 * Returns a property that must be present.
	 *
	 * @param name the property's name
	 * @return its value
	 * @throws IllegalArgumentException if the property is absent or null
	 */
	private JsonNode require(String name) {
		JsonNode value = node.get(name);
		if (value == null || value.isNull()) {
			throw new IllegalArgumentException("Missing " + name + " in " + location);
		}

		return value;
	}

	/**
	 * Converts a property's value to a boolean, accepting a JSON boolean or the string
	 * {@code true} or {@code false}.
	 *
	 * @param name  the property's name
	 * @param value its value
	 * @return the boolean
	 * @throws IllegalArgumentException if the value is neither
	 */
	private boolean toBoolean(String name, JsonNode value) {
		if (value.isBoolean()) return value.booleanValue();
		if (value.isTextual() && "true".equalsIgnoreCase(value.textValue())) return true;
		if (value.isTextual() && "false".equalsIgnoreCase(value.textValue())) return false;
		throw invalid(name, "a boolean", value);
	}

	/**
	 * Builds the error for a property whose value has the wrong type.
	 *
	 * @param name     the property's name
	 * @param expected what the value should have been
	 * @param value    the value found
	 * @return the error
	 */
	private IllegalArgumentException invalid(String name, String expected, JsonNode value) {
		return invalidValue(location + " " + name, expected, value);
	}

	/**
	 * Converts a value to an {@code int}, accepting a JSON integer that fits, or a string
	 * holding one.
	 *
	 * @param where where the value was found, for the error message
	 * @param value the value
	 * @return the integer
	 * @throws IllegalArgumentException if the value is not such an integer
	 */
	private static int toInt(String where, JsonNode value) {
		if (value.isIntegralNumber() && value.canConvertToInt()) return value.intValue();
		if (value.isTextual()) {
			try {
				return Integer.parseInt(value.textValue().trim());
			} catch (NumberFormatException e) {
				throw invalidValue(where, "an integer", value);
			}
		}

		throw invalidValue(where, "an integer", value);
	}

	/**
	 * Builds the error for a value of the wrong type.
	 *
	 * @param where    where the value was found
	 * @param expected what the value should have been
	 * @param value    the value found
	 * @return the error
	 */
	private static IllegalArgumentException invalidValue(String where, String expected, JsonNode value) {
		return new IllegalArgumentException("Expected " + expected + " for " + where + " but found " + value);
	}
}
