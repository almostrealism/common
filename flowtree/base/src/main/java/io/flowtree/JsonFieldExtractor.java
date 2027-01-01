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

package io.flowtree;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.almostrealism.io.JsonString;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Lightweight JSON field extraction utilities that avoid external library dependencies.
 *
 * <p>These methods extract primitive values from JSON strings using simple
 * string parsing. They are designed for cases where a full JSON parser
 * is not available or warranted (e.g., parsing CLI output fragments).</p>
 *
 * <p>These are intentionally simple and do not handle all JSON edge cases.
 * For complex JSON processing, use a proper JSON library instead.</p>
 */
public final class JsonFieldExtractor {

	/**
	 * Shared {@link ObjectMapper} instance for JSON parsing operations.
	 * {@link ObjectMapper} is thread-safe for reading once constructed with
	 * default configuration; callers must not reconfigure this instance.
	 */
	public static final ObjectMapper MAPPER = new ObjectMapper();

	/** Private constructor — all methods are static; this class is not instantiated. */
	private JsonFieldExtractor() { }

	/**
	 * Returns the text value of {@code field} on {@code node}, or {@code null}
	 * when the field is absent or not a textual node.
	 *
	 * @param node  the parent JSON object node
	 * @param field the field name to look up
	 * @return the string value, or {@code null}
	 */
	public static String getTextOrNull(JsonNode node, String field) {
		if (node == null) return null;
		JsonNode child = node.get(field);
		return (child != null && child.isTextual()) ? child.asText() : null;
	}

	/**
	 * Returns {@code true} when the JSON object contains the named field at the
	 * top level, {@code false} when the field is absent or the input cannot be
	 * parsed as a JSON object.
	 *
	 * <p>Unlike {@link #extractBoolean(String, String)}, which returns
	 * {@code false} for both an absent field and an explicit {@code false} value,
	 * this method distinguishes between the two cases so callers can decide
	 * whether to apply a field-absent default vs. an explicit override.</p>
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return {@code true} if and only if the top-level JSON object contains {@code field}
	 */
	public static boolean hasField(String json, String field) {
		if (json == null) return false;
		try {
			JsonNode root = MAPPER.readTree(json);
			return root != null && root.has(field);
		} catch (Exception e) {
			return false;
		}
	}

	/**
	 * Returns the boolean value of a top-level field, read from the parsed JSON
	 * object rather than by scanning the raw text.
	 *
	 * <p>Unlike {@link #extractBoolean(String, String)}, which matches the first
	 * {@code "field"} token anywhere in the raw string, this reads the field from
	 * the top-level object. The raw scan is spoofable by a same-named key nested
	 * in an <em>earlier</em> field — an unescaped object key such as the inner
	 * {@code "field"} of {@code {"wrapper":{"field":true},"field":false}} — which
	 * it matches ahead of the genuine top-level field. (A {@code "field":true}
	 * fragment inside a string <em>value</em> cannot trigger this: serialization
	 * escapes the inner quotes to {@code \"field\"}, so the {@code "field"} token
	 * only appears for a real key.) Use this for a trust-sensitive control flag
	 * whose value must not be spoofable by request content, for the same reason
	 * {@link #extractStrictStringArray(String, String)} parses structurally.</p>
	 *
	 * @param json         the JSON object string
	 * @param field        the field name
	 * @param defaultValue the value returned when the input is not a JSON object,
	 *                     the field is absent, or the field is not a boolean
	 * @return the field's boolean value, or {@code defaultValue}
	 */
	public static boolean getBoolean(String json, String field, boolean defaultValue) {
		if (json == null) return defaultValue;
		try {
			JsonNode root = MAPPER.readTree(json);
			if (root == null || !root.isObject()) return defaultValue;
			JsonNode node = root.get(field);
			return (node != null && node.isBoolean()) ? node.asBoolean() : defaultValue;
		} catch (Exception e) {
			return defaultValue;
		}
	}

	/**
	 * Returns the numeric value of a top-level field, read from the parsed JSON
	 * object rather than by scanning the raw text.
	 *
	 * <p>Unlike {@link #extractInt(String, String)}, which matches the first
	 * {@code "field"} token anywhere in the raw string, this reads the field from
	 * the top-level object, so a same-named key nested in an earlier field — or a
	 * {@code "field":N} fragment inside another field's string value — cannot
	 * change the result. Use it for a value whose integrity must not be spoofable
	 * by request content, for the same reason {@link #getBoolean(String, String, boolean)}
	 * exists. A top-level numeric string ({@code "field":"5"}) is accepted too.</p>
	 *
	 * <p>The value is returned exactly as parsed: it is not truncated, and it may
	 * be non-finite ({@code "Infinity"}, {@code "NaN"}, or a literal too large for
	 * a {@code double}). A caller that needs a whole number or a finite amount
	 * validates the returned value itself rather than having it silently
	 * coerced.</p>
	 *
	 * @param json  the JSON object string
	 * @param field the field name
	 * @return the numeric value, or {@code null} when the input is not a JSON
	 *         object, the field is absent, or its value is neither a number nor a
	 *         numeric string
	 */
	public static Double getNumber(String json, String field) {
		if (json == null) return null;
		try {
			JsonNode root = MAPPER.readTree(json);
			if (root == null || !root.isObject()) return null;
			JsonNode node = root.get(field);
			return node == null ? null : numericValue(node);
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * Extracts a string field from a JSON string.
	 * Handles JSON escape sequences including Unicode escapes.
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return the string value, or null if not found
	 */
	public static String extractString(String json, String field) {
		if (json == null) return null;

		int fieldStart = json.indexOf("\"" + field + "\"");
		if (fieldStart < 0) return null;

		int colonPos = json.indexOf(":", fieldStart);
		if (colonPos < 0) return null;

		int afterColon = colonPos + 1;
		while (afterColon < json.length() && json.charAt(afterColon) == ' ') {
			afterColon++;
		}

		if (afterColon + 4 <= json.length() &&
				json.substring(afterColon, afterColon + 4).equals("null")) {
			return null;
		}

		int valueStart = json.indexOf("\"", colonPos) + 1;
		if (valueStart <= 0) return null;

		StringBuilder sb = new StringBuilder();
		for (int i = valueStart; i < json.length(); i++) {
			char c = json.charAt(i);
			if (c == '\\') {
				EscapeDecode escape = decodeEscape(json, i);
				sb.append(escape.decoded());
				i += escape.consumed() - 1;
			} else if (c == '"') {
				break;
			} else {
				sb.append(c);
			}
		}

		return sb.toString();
	}

	/**
	 * Extracts a string field that names something, where an empty value names
	 * nothing: an empty string reads as absent, exactly like a missing field or
	 * an explicit {@code null}, so every consumer of the value sees one form of
	 * "not given" and applies its default.
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return the non-empty string value, or {@code null} when the field is
	 *         absent, {@code null} or empty
	 */
	public static String extractNonEmptyString(String json, String field) {
		String value = extractString(json, field);
		return value == null || value.isEmpty() ? null : value;
	}

	/**
	 * Extracts a string field from a JSON object, rejecting a value that is not
	 * a JSON string.
	 *
	 * <p>{@link #extractString(String, String)} is lenient: it scans for the
	 * next quoted run after the field's colon, so a non-string value such as
	 * {@code {"branch":123,"other":"x"}} reads as whatever quoted text appears
	 * next rather than being refused. Use this method where a malformed value
	 * must be rejected rather than silently coerced, such as a request field
	 * that selects the branch a CI run starts for.</p>
	 *
	 * @param json  the JSON object string
	 * @param field the field name
	 * @return the string value, or {@code null} when the field is absent or
	 *         explicitly {@code null}
	 * @throws IllegalArgumentException if {@code json} is not a JSON object, or
	 *         the field's value is neither {@code null} nor a string
	 */
	public static String extractStrictString(String json, String field) {
		JsonNode node = requiredObjectField(json, field);
		if (node == null) return null;
		if (!node.isTextual()) {
			throw new IllegalArgumentException(field + " must be a string");
		}
		return node.asText();
	}

	/**
	 * Extracts a boolean field from a JSON string.
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return the boolean value, or false if not found
	 */
	public static boolean extractBoolean(String json, String field) {
		if (json == null) return false;

		int fieldStart = json.indexOf("\"" + field + "\"");
		if (fieldStart < 0) return false;

		int colonPos = json.indexOf(":", fieldStart);
		if (colonPos < 0) return false;

		String rest = json.substring(colonPos + 1).trim();
		return rest.startsWith("true");
	}

	/**
	 * Passes a boolean field to {@code action} when the field is present, and does nothing
	 * otherwise. This is how a request applies an optional override: presence decides, so an
	 * explicit {@code false} is applied while an absent field leaves the default untouched.
	 *
	 * <p>Presence and value are both read from the top-level object, as
	 * {@link #getBoolean(String, String, boolean)} reads them, so a same-named key nested in
	 * another field neither marks the override nor supplies its value. A present value that is
	 * not a JSON boolean is applied as {@code false}.</p>
	 *
	 * @param json   the JSON string
	 * @param field  the field name
	 * @param action receives the field's value when it is present
	 */
	public static void ifBooleanPresent(String json, String field, Consumer<Boolean> action) {
		if (hasField(json, field)) action.accept(getBoolean(json, field, false));
	}

	/**
	 * Extracts an integer field from a JSON string.
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return the integer value, or 0 if not found
	 */
	public static int extractInt(String json, String field) {
		if (json == null) return 0;

		int fieldStart = json.indexOf("\"" + field + "\"");
		if (fieldStart < 0) return 0;

		int colonPos = json.indexOf(":", fieldStart);
		if (colonPos < 0) return 0;

		String numString = extractNumericString(json.substring(colonPos + 1).trim(), false);
		try {
			return Integer.parseInt(numString);
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/**
	 * Extracts a long field from a JSON string.
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return the long value, or 0 if not found
	 */
	public static long extractLong(String json, String field) {
		if (json == null) return 0;

		int fieldStart = json.indexOf("\"" + field + "\"");
		if (fieldStart < 0) return 0;

		int colonPos = json.indexOf(":", fieldStart);
		if (colonPos < 0) return 0;

		String numString = extractNumericString(json.substring(colonPos + 1).trim(), false);
		try {
			return Long.parseLong(numString);
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/**
	 * Extracts a double field from a JSON string.
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return the double value, or 0.0 if not found
	 */
	public static double extractDouble(String json, String field) {
		if (json == null) return 0.0;

		int fieldStart = json.indexOf("\"" + field + "\"");
		if (fieldStart < 0) return 0.0;

		int colonPos = json.indexOf(":", fieldStart);
		if (colonPos < 0) return 0.0;

		String numString = extractNumericString(json.substring(colonPos + 1).trim(), true);
		try {
			return Double.parseDouble(numString);
		} catch (NumberFormatException e) {
			return 0.0;
		}
	}

	/**
	 * Extracts a JSON array of strings from a JSON string.
	 *
	 * <p>Decodes the same escape sequences as {@link #extractString(String, String)}
	 * ({@code " \ n r t b f /} and {@code \\u} hex escapes) via the shared
	 * {@link #decodeEscape(CharSequence, int)} helper, even though the two methods
	 * track their scan position differently (this one advances {@code j} directly
	 * rather than relying on a for-loop increment).</p>
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return list of string values from the array
	 */
	public static List<String> extractStringArray(String json, String field) {
		List<String> result = new ArrayList<>();
		if (json == null) return result;

		int fieldStart = json.indexOf("\"" + field + "\"");
		if (fieldStart < 0) return result;

		int colonPos = json.indexOf(":", fieldStart);
		if (colonPos < 0) return result;

		int arrayStart = json.indexOf("[", colonPos);
		if (arrayStart < 0) return result;

		int arrayEnd = matchingBracket(json, arrayStart);
		if (arrayEnd < 0) return result;

		String arrayContent = json.substring(arrayStart + 1, arrayEnd);
		if (arrayContent.trim().isEmpty()) return result;

		int i = 0;
		while (i < arrayContent.length()) {
			int quoteStart = arrayContent.indexOf("\"", i);
			if (quoteStart < 0) break;

			StringBuilder value = new StringBuilder();
			int j = quoteStart + 1;
			while (j < arrayContent.length()) {
				char c = arrayContent.charAt(j);
				if (c == '\\') {
					EscapeDecode escape = decodeEscape(arrayContent, j);
					value.append(escape.decoded());
					j += escape.consumed();
				} else if (c == '"') {
					break;
				} else {
					value.append(c);
					j++;
				}
			}

			result.add(value.toString());
			i = j + 1;
		}

		return result;
	}

	/**
	 * Extracts a top-level field that must be a JSON array of strings, rejecting
	 * any other shape rather than coercing it.
	 *
	 * <p>{@link #extractStringArray(String, String)} is lenient: a string value
	 * reads as whatever array appears next in the document, and non-string
	 * elements are skipped. Use this method where a malformed value must be
	 * refused, such as a request field that grants permissions.</p>
	 *
	 * @param json  the JSON object string
	 * @param field the field name
	 * @return the array's strings in order, or {@code null} when the field is
	 *         absent or explicitly {@code null}
	 * @throws IllegalArgumentException if {@code json} is not a JSON object, or
	 *         the field is neither {@code null} nor an array of strings
	 */
	public static List<String> extractStrictStringArray(String json, String field) {
		JsonNode node = requiredObjectField(json, field);
		if (node == null) return null;
		if (!node.isArray()) {
			throw new IllegalArgumentException(field + " must be an array of strings");
		}
		List<String> result = new ArrayList<>();
		for (JsonNode element : node) {
			if (!element.isTextual()) {
				throw new IllegalArgumentException(field + " must be an array of strings");
			}
			result.add(element.asText());
		}
		return result;
	}

	/**
	 * Parses {@code json} as a JSON object and returns the value of {@code field},
	 * or {@code null} when that value is absent or an explicit JSON {@code null}.
	 * This is the shared object-parse prelude of the strict extractors
	 * {@link #extractStrictString(String, String)} and
	 * {@link #extractStrictStringArray(String, String)}, so their JSON-shape and
	 * parse-error handling cannot diverge; each caller then validates the
	 * returned node's type for its own expected shape.
	 *
	 * @param json  the JSON object string
	 * @param field the field name to look up
	 * @return the field's value node, or {@code null} when it is absent or
	 *         explicitly {@code null}
	 * @throws IllegalArgumentException if {@code json} cannot be parsed, or does
	 *         not parse to a JSON object
	 */
	private static JsonNode requiredObjectField(String json, String field) {
		JsonNode root;
		try {
			root = json == null ? null : MAPPER.readTree(json);
		} catch (Exception e) {
			throw new IllegalArgumentException("Invalid JSON body", e);
		}
		if (root == null || !root.isObject()) {
			throw new IllegalArgumentException("Expected a JSON object");
		}
		JsonNode node = root.get(field);
		return (node == null || node.isNull()) ? null : node;
	}

	/**
	 * Counts the number of object entries in a JSON array field.
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return the number of top-level objects in the array, or 0 if not found
	 */
	public static int countArrayEntries(String json, String field) {
		if (json == null) return 0;

		int fieldIdx = json.indexOf("\"" + field + "\"");
		if (fieldIdx < 0) return 0;

		int colonIdx = json.indexOf(":", fieldIdx);
		if (colonIdx < 0) return 0;

		int arrStart = json.indexOf("[", colonIdx);
		if (arrStart < 0) return 0;

		int arrEnd = matchingBracket(json, arrStart);
		if (arrEnd < 0) return 0;

		String arrContent = json.substring(arrStart + 1, arrEnd).trim();
		if (arrContent.isEmpty()) return 0;

		int count = 0;
		int pos = 0;
		while (pos < arrContent.length()) {
			int objStart = indexOfUnquoted(arrContent, pos, '{');
			if (objStart < 0) break;

			int objEnd = matchingDelimiter(arrContent, objStart, '{', '}');
			if (objEnd < 0) break;

			count++;
			pos = objEnd + 1;
		}

		return count;
	}

	/**
	 * Extracts values of a specific string field from each object in a JSON array.
	 *
	 * <p>For example, given JSON containing {@code "items": [{"name": "a"}, {"name": "b"}]}
	 * and parameters {@code arrayField="items", objectField="name"}, returns
	 * {@code ["a", "b"]}.</p>
	 *
	 * @param json        the JSON string
	 * @param arrayField  the name of the array field
	 * @param objectField the name of the string field within each array object
	 * @return list of extracted string values, empty if not found
	 */
	public static List<String> extractFieldFromArrayObjects(String json, String arrayField,
															String objectField) {
		List<String> result = new ArrayList<>();
		if (json == null) return result;

		int fieldIdx = json.indexOf("\"" + arrayField + "\"");
		if (fieldIdx < 0) return result;

		int colonIdx = json.indexOf(":", fieldIdx);
		if (colonIdx < 0) return result;

		int arrStart = json.indexOf("[", colonIdx);
		if (arrStart < 0) return result;

		int arrEnd = matchingBracket(json, arrStart);
		if (arrEnd < 0) return result;

		// Walk through each object in the array and extract the target field
		String arrContent = json.substring(arrStart + 1, arrEnd);
		int pos = 0;
		while (pos < arrContent.length()) {
			int objStart = indexOfUnquoted(arrContent, pos, '{');
			if (objStart < 0) break;

			int objEnd = matchingDelimiter(arrContent, objStart, '{', '}');
			if (objEnd < 0) break;

			String objBody = arrContent.substring(objStart, objEnd + 1);
			String value = extractString(objBody, objectField);
			if (value != null) {
				result.add(value);
			}

			pos = objEnd + 1;
		}

		return result;
	}

	/**
	 * Extracts a flat JSON object of string key-value pairs from a field.
	 *
	 * <p>For example, given JSON containing {@code "requiredLabels": {"platform": "macos", "gpu": "true"}},
	 * calling {@code extractStringObject(json, "requiredLabels")} returns a map
	 * with entries {@code platform→macos} and {@code gpu→true}.</p>
	 *
	 * @param json  the JSON string
	 * @param field the field name
	 * @return a map of string key-value pairs, empty if not found
	 */
	public static Map<String, String> extractStringObject(String json, String field) {
		return extractObject(json, field, value -> value.isTextual() ? value.asText() : null);
	}

	/**
	 * Extracts a flat JSON object whose values are numbers, returning them as
	 * a map of string key to {@link Double}. Both numeric values
	 * ({@code {"claude": 0.42}}) and numeric strings ({@code {"claude": "0.42"}})
	 * are accepted; values that are neither are skipped.
	 *
	 * @param json  the JSON string
	 * @param field the field name whose value is the object to extract
	 * @return a map of key to numeric value, empty if not found or unparseable
	 */
	public static Map<String, Double> extractDoubleObject(String json, String field) {
		return extractObject(json, field, JsonFieldExtractor::numericValue);
	}

	/**
	 * Interprets a JSON node as a {@link Double}, accepting both numeric nodes
	 * ({@code 0.42}) and numeric string nodes ({@code "0.42"}). Returns
	 * {@code null} for any other node so the caller skips it.
	 *
	 * @param value the JSON node to interpret
	 * @return the numeric value, or {@code null} when the node is neither a
	 *         number nor a numeric string
	 */
	private static Double numericValue(JsonNode value) {
		if (value.isNumber()) {
			return value.asDouble();
		}
		if (value.isTextual()) {
			try {
				return Double.parseDouble(value.asText());
			} catch (NumberFormatException ignored) {
				return null;
			}
		}
		return null;
	}

	/**
	 * Extracts a flat JSON object into a map, applying {@code valueMapper} to
	 * each member value. Members for which the mapper returns {@code null} are
	 * skipped, so the mapper doubles as a filter. Shared scaffolding behind
	 * {@link #extractStringObject(String, String)},
	 * {@link #extractDoubleObject(String, String)}, and
	 * {@link #parseStringObject(String)}.
	 *
	 * @param json        the JSON string
	 * @param field       the field name whose value is the object to extract;
	 *                    {@code null} uses the root of {@code json} directly
	 * @param valueMapper converts a member's value node to the map value, or
	 *                    returns {@code null} to omit the member
	 * @param <T>         the map value type
	 * @return a map of key to mapped value, preserving member order; empty when
	 *         the field is absent, not an object, or the JSON is unparseable
	 */
	private static <T> Map<String, T> extractObject(String json, String field,
			Function<JsonNode, T> valueMapper) {
		Map<String, T> result = new LinkedHashMap<>();
		if (json == null) return result;

		try {
			JsonNode root = MAPPER.readTree(json);
			JsonNode obj = (field == null) ? root : root.get(field);
			if (obj == null || !obj.isObject()) return result;

			Iterator<Map.Entry<String, JsonNode>> fields = obj.fields();
			while (fields.hasNext()) {
				Map.Entry<String, JsonNode> entry = fields.next();
				T value = valueMapper.apply(entry.getValue());
				if (value != null) {
					result.put(entry.getKey(), value);
				}
			}
		} catch (Exception e) {
			// Return whatever parsed before the failure
		}

		return result;
	}

	/**
	 * Parses a flat JSON object of string key-value pairs from the root of the
	 * given JSON. This is the root-level counterpart to
	 * {@link #extractStringObject(String, String)}, which navigates to a named
	 * field first.
	 *
	 * @param json a JSON object string such as {@code {"A":"1","B":"2"}}
	 * @return a map of string key-value pairs, empty if {@code json} is null,
	 *         not an object, or fails to parse
	 */
	public static Map<String, String> parseStringObject(String json) {
		return extractObject(json, null, value -> value.isTextual() ? value.asText() : null);
	}

	/**
	 * Serializes a flat map of string key-value pairs to a JSON object string.
	 * The inverse of {@link #parseStringObject(String)}.
	 *
	 * @param map the map to serialize; null or empty yields {@code "{}"}
	 * @return a JSON object string such as {@code {"A":"1","B":"2"}}
	 */
	public static String toJsonObject(Map<String, String> map) {
		if (map == null || map.isEmpty()) return "{}";

		try {
			return new ObjectMapper().writeValueAsString(map);
		} catch (Exception e) {
			return "{}";
		}
	}

	/**
	 * Serializes a list of strings to a JSON array string. The inverse of
	 * {@link #extractStrictStringArray(String, String)} for one field's value.
	 *
	 * @param values the strings to serialize; null or empty yields {@code "[]"}
	 * @return a JSON array string such as {@code ["a","b"]}
	 */
	public static String toJsonArray(List<String> values) {
		if (values == null || values.isEmpty()) return "[]";

		try {
			return MAPPER.writeValueAsString(values);
		} catch (Exception e) {
			return "[]";
		}
	}

	/**
	 * Extracts the last JSON object line from newline-delimited JSON output
	 * that matches the specified {@code "type"} value.
	 *
	 * <p>Claude Code with {@code --output-format json} emits one JSON object
	 * per line (NDJSON). Per-turn objects appear early in the output with
	 * partial metrics, while the final {@code "type":"result"} line contains
	 * session-level totals. This method scans backward to find that result
	 * line, avoiding the first-occurrence problem that afflicts forward
	 * searches on the full output.</p>
	 *
	 * @param ndjson    the full NDJSON output (newline-delimited JSON objects)
	 * @param typeValue the value of the {@code "type"} field to match
	 *                  (e.g., {@code "result"}), or {@code null} to return
	 *                  the last JSON object regardless of type
	 * @return the matched JSON object line, or {@code null} if not found
	 */
	public static String extractLastJsonObject(String ndjson, String typeValue) {
		if (ndjson == null || ndjson.isEmpty()) return null;

		String fallback = null;
		int end = ndjson.length();

		while (end > 0) {
			int lineEnd = end;
			int lineStart = ndjson.lastIndexOf('\n', end - 1);
			lineStart = (lineStart < 0) ? 0 : lineStart + 1;

			// Skip blank lines
			String line = ndjson.substring(lineStart, lineEnd).trim();
			end = lineStart > 0 ? lineStart - 1 : 0;

			if (!line.startsWith("{")) continue;

			if (typeValue == null) {
				return line;
			}

			if (line.contains("\"type\"") && line.contains("\"" + typeValue + "\"")) {
				return line;
			}

			if (fallback == null) {
				fallback = line;
			}
		}

		return fallback;
	}

	/**
	 * Returns every balanced JSON object — each {@code {...}} that is not
	 * contained within an object already returned — found in {@code s}, in the
	 * order they appear.
	 *
	 * <p>Braces inside string literals are ignored via the same
	 * {@link #skipString(CharSequence, int)} scan the other structural lookups
	 * use, so a {@code '{'} or {@code '}'} inside a string value neither starts
	 * nor ends an object. This is the string-aware counterpart to a raw
	 * brace-depth scan, which miscounts depth at a literal brace and so fails
	 * to locate an object whose string values carry one — {@code {"note":"a } b"}}
	 * is a single balanced object, not a truncated one.</p>
	 *
	 * <p>An object nested inside a returned object is part of that object and is
	 * not returned separately; an object that appears inside an array element is
	 * returned, since the array is not itself an object the scan descends into.
	 * An unbalanced trailing {@code '{'} with no matching {@code '}'} ends the
	 * scan, so the objects found before it are still returned.</p>
	 *
	 * @param s the source text; {@code null} yields an empty list
	 * @return the balanced JSON objects in document order
	 */
	public static List<String> topLevelObjects(CharSequence s) {
		List<String> objects = new ArrayList<>();
		if (s == null) return objects;

		int i = 0;
		while (i < s.length()) {
			char c = s.charAt(i);
			if (c == '"') {
				i = skipString(s, i);
			} else if (c == '{') {
				int end = matchingDelimiter(s, i, '{', '}');
				if (end < 0) break;
				objects.add(s.subSequence(i, end + 1).toString());
				i = end + 1;
			} else {
				i++;
			}
		}

		return objects;
	}

	/**
	 * Escapes a string for safe inclusion in a JSON string literal. The
	 * encoding itself is {@link JsonString#escaped()}, shared with JSON
	 * writers outside flowtree; this entry point remains because it is where
	 * every flowtree JSON renderer already looks for it.
	 *
	 * @param s the string to escape, or {@code null}
	 * @return  the escaped string, or an empty string if {@code s} is {@code null}
	 */
	public static String escapeJson(String s) {
		return new JsonString(s).escaped();
	}

	/**
	 * Appends a {@link Map} of {@code String} to {@code Double} as a JSON object
	 * to the given {@link StringBuilder}, using proper JSON key escaping.
	 * Shared implementation for serializing cost breakdowns in stats reporting.
	 *
	 * <p>Output format: {@code {"key1":1.0,"key2":2.0}}</p>
	 *
	 * @param sb     the builder to append to (caller adds any surrounding fields)
	 * @param keyName the JSON key name for this object
	 * @param map    the map to serialize; {@code null} or empty produces an empty object
	 */
	public static void appendDoubleMapJson(StringBuilder sb, String keyName, Map<String, Double> map) {
		sb.append(",\"").append(keyName).append("\":{");
		boolean first = true;
		if (map != null) {
			for (Map.Entry<String, Double> e : map.entrySet()) {
				if (!first) sb.append(",");
				first = false;
				sb.append("\"")
					.append(escapeJson(e.getKey()))
					.append("\":")
					.append(e.getValue() != null ? e.getValue() : 0.0);
			}
		}
		sb.append("}");
	}

	/**
	 * Appends a {@link Map} of {@code String} to {@code Long} as a JSON object
	 * to the given {@link StringBuilder}, using proper JSON key escaping. The
	 * long-valued counterpart of {@link #appendDoubleMapJson}, for the count and
	 * duration breakdowns stats reporting produces alongside cost breakdowns.
	 *
	 * <p>Output format: {@code {"key1":1,"key2":2}}</p>
	 *
	 * @param sb      the builder to append to (caller adds any surrounding fields)
	 * @param keyName the JSON key name for this object
	 * @param map     the map to serialize; {@code null} or empty produces an empty object
	 */
	public static void appendLongMapJson(StringBuilder sb, String keyName, Map<String, Long> map) {
		sb.append(",\"").append(keyName).append("\":{");
		boolean first = true;
		if (map != null) {
			for (Map.Entry<String, Long> e : map.entrySet()) {
				if (!first) sb.append(",");
				first = false;
				sb.append("\"")
					.append(escapeJson(e.getKey()))
					.append("\":")
					.append(e.getValue() != null ? e.getValue() : 0L);
			}
		}
		sb.append("}");
	}

	/**
	 * Extracts a numeric string from the beginning of the input.
	 *
	 * <p>When {@code allowDecimal} is set the fraction and exponent parts of a
	 * JSON number are kept, so {@code 5.0E-4} — the form Jackson and
	 * {@link Double#toString(double)} use below {@code 1e-3} — is not cut
	 * short at the {@code E}. Exponent characters are accepted only after the
	 * number has started.</p>
	 *
	 * <p>Only the field's own value is read: the number must start at the
	 * beginning of {@code rest}, or just inside the opening quote of a numeric
	 * string, and the scan ends at the first character that cannot continue it.
	 * A value that is not a number ({@code null}, a boolean, a non-numeric
	 * string) yields an empty string, so the caller returns its "not found"
	 * default instead of a number read from a later field.</p>
	 *
	 * @param rest         the string to extract from (already trimmed after the colon)
	 * @param allowDecimal whether to include decimal point and exponent characters
	 * @return the extracted numeric string, empty when the value is not a number
	 */
	private static String extractNumericString(String rest, boolean allowDecimal) {
		StringBuilder numStr = new StringBuilder();
		int start = rest.startsWith("\"") ? 1 : 0;
		for (int i = start; i < rest.length(); i++) {
			char c = rest.charAt(i);
			boolean exponent = allowDecimal && numStr.length() > 0
					&& (c == 'e' || c == 'E' || c == '+');
			if (c == '-' || (c >= '0' && c <= '9') || (allowDecimal && c == '.') || exponent) {
				numStr.append(c);
			} else {
				break;
			}
		}
		return numStr.toString();
	}

	/**
	 * Finds the index of the {@code ]} that closes the array whose opening
	 * {@code [} is at {@code openIndex}. Nested arrays are matched by depth,
	 * and brackets that appear inside a string literal — {@code ["a]b"]} is
	 * valid JSON, since {@code ]} needs no escaping inside a string — are
	 * ignored, as are escaped quotes within such strings.
	 *
	 * <p>Shared by {@link #extractStringArray(String, String)},
	 * {@link #countArrayEntries(String, String)}, and
	 * {@link #extractFieldFromArrayObjects(String, String, String)} so the
	 * three agree on where an array ends rather than each stopping at the
	 * first {@code ]} regardless of context.</p>
	 *
	 * @param s         the source text
	 * @param openIndex the index of the opening {@code [}
	 * @return the index of the matching {@code ]}, or {@code -1} when the
	 *         array is not closed
	 */
	private static int matchingBracket(CharSequence s, int openIndex) {
		return matchingDelimiter(s, openIndex, '[', ']');
	}

	/**
	 * Finds the index of the {@code close} delimiter that balances the
	 * {@code open} delimiter at {@code openIndex}. Nesting is matched by depth,
	 * and delimiters that appear inside a string literal are ignored, as are
	 * escaped quotes within such strings — {@code {"k":"a}b"}} is a single
	 * object whose {@code }} inside the value is not its closing brace.
	 *
	 * <p>Generalizes {@link #matchingBracket(CharSequence, int)} (which passes
	 * {@code [} / {@code ]}) so object scans can share the same string-aware
	 * balancing with {@code {} / {@code }} rather than counting braces raw,
	 * where a brace inside a string value would corrupt the depth.</p>
	 *
	 * @param s         the source text
	 * @param openIndex the index of the opening {@code open} delimiter
	 * @param open      the opening delimiter character
	 * @param close     the closing delimiter character
	 * @return the index of the balancing {@code close}, or {@code -1} when it
	 *         is not found
	 */
	private static int matchingDelimiter(CharSequence s, int openIndex, char open, char close) {
		int depth = 0;
		for (int i = openIndex; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '"') {
				i = skipString(s, i) - 1;
			} else if (c == open) {
				depth++;
			} else if (c == close) {
				depth--;
				if (depth == 0) return i;
			}
		}
		return -1;
	}

	/**
	 * Finds the index of the first {@code target} character at or after
	 * {@code from} that lies outside a JSON string literal. Characters inside a
	 * string literal — and the escapes within it — are skipped, so a brace that
	 * is part of a string value is not mistaken for structural punctuation.
	 *
	 * <p>The object-scanning loops in {@link #countArrayEntries(String, String)}
	 * and {@link #extractFieldFromArrayObjects(String, String, String)} use this
	 * to locate each object's opening {@code {}, mirroring the string-awareness
	 * that {@link #matchingDelimiter(CharSequence, int, char, char)} already
	 * applies to the closing {@code }} via the shared {@link #skipString(CharSequence, int)}
	 * routine. A plain {@code indexOf} would find a brace inside a string element
	 * or field value and desynchronize the scan.
	 * {@code from} must point at a position outside any string literal — the
	 * loops begin at the start of the array content and resume just past a
	 * balanced object, both of which satisfy that.</p>
	 *
	 * @param s      the source text
	 * @param from   the index to begin scanning from, outside any string literal
	 * @param target the character to find outside string literals
	 * @return the index of the first unquoted {@code target}, or {@code -1} when
	 *         none remains
	 */
	private static int indexOfUnquoted(CharSequence s, int from, char target) {
		for (int i = from; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '"') {
				i = skipString(s, i) - 1;
			} else if (c == target) {
				return i;
			}
		}
		return -1;
	}

	/**
	 * Advances past the JSON string literal that opens at {@code openQuoteIndex}
	 * and returns the index of the first character after its closing quote.
	 * Escaped characters within the string — including an escaped quote — are
	 * consumed rather than ending the string, so {@code "a\""} is a single
	 * literal. When the string is never closed the end of the input is returned.
	 *
	 * <p>This is the one JSON string/escape state machine shared by
	 * {@link #matchingDelimiter(CharSequence, int, char, char)} and
	 * {@link #indexOfUnquoted(CharSequence, int, char)}: both scan structural
	 * characters while treating a {@code "} as the start of a region to skip, so
	 * braces, brackets, and other punctuation inside a string are never mistaken
	 * for structure. Keeping the escape handling here means a future fix to it
	 * cannot diverge between the two scanners.</p>
	 *
	 * @param s              the source text
	 * @param openQuoteIndex the index of the opening {@code "}
	 * @return the index just past the closing {@code "}, or {@code s.length()}
	 *         when the string is not closed
	 */
	private static int skipString(CharSequence s, int openQuoteIndex) {
		for (int i = openQuoteIndex + 1; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '\\') {
				i++;
			} else if (c == '"') {
				return i + 1;
			}
		}
		return s.length();
	}

	/**
	 * The result of decoding one JSON escape sequence: the character it
	 * represents, and how many source characters — including the leading
	 * backslash — the escape sequence occupies.
	 *
	 * @param decoded  the character the escape sequence represents, or the
	 *                 literal backslash when the sequence is unrecognized or
	 *                 truncated
	 * @param consumed the number of characters consumed, counted from the
	 *                 backslash
	 */
	private record EscapeDecode(char decoded, int consumed) { }

	/**
	 * Decodes the JSON escape sequence beginning at {@code backslashIndex} in
	 * {@code s}. Shared by {@link #extractString(String, String)} and
	 * {@link #extractStringArray(String, String)} so their escape-decoding
	 * logic cannot drift apart.
	 *
	 * <p>Recognizes {@code " \ n r t b f /} and {@code \\u} hex escapes. An
	 * unrecognized escape, or a {@code \\u} escape with fewer than four hex
	 * digits remaining or an unparseable hex value, decodes to the literal
	 * backslash and consumes only that one character, leaving the character
	 * after the backslash to be scanned on its own.</p>
	 *
	 * @param s              the source text
	 * @param backslashIndex the index of the {@code \} character
	 * @return the decoded character and the number of characters consumed
	 */
	private static EscapeDecode decodeEscape(CharSequence s, int backslashIndex) {
		int length = s.length();
		if (backslashIndex + 1 >= length) {
			return new EscapeDecode(s.charAt(backslashIndex), 1);
		}

		char next = s.charAt(backslashIndex + 1);
		switch (next) {
			case '"': return new EscapeDecode('"', 2);
			case '\\': return new EscapeDecode('\\', 2);
			case 'n': return new EscapeDecode('\n', 2);
			case 'r': return new EscapeDecode('\r', 2);
			case 't': return new EscapeDecode('\t', 2);
			case 'b': return new EscapeDecode('\b', 2);
			case 'f': return new EscapeDecode('\f', 2);
			case '/': return new EscapeDecode('/', 2);
			case 'u':
				if (backslashIndex + 5 < length) {
					String hex = s.subSequence(backslashIndex + 2, backslashIndex + 6).toString();
					try {
						return new EscapeDecode((char) Integer.parseInt(hex, 16), 6);
					} catch (NumberFormatException e) {
						return new EscapeDecode(s.charAt(backslashIndex), 1);
					}
				}
				return new EscapeDecode(s.charAt(backslashIndex), 1);
			default:
				return new EscapeDecode(s.charAt(backslashIndex), 1);
		}
	}
}
