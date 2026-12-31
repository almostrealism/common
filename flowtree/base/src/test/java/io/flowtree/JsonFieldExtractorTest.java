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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for the JSON escape decoding performed by {@link JsonFieldExtractor}.
 *
 * <p>{@link JsonFieldExtractor#extractString(String, String)} and
 * {@link JsonFieldExtractor#extractStringArray(String, String)} both walk a
 * quoted JSON string value and translate backslash escape sequences. They must
 * decode the same set of escapes: a value read from a scalar field and the same
 * value read from an array element are the same JSON string and must come back
 * identical.</p>
 */
public class JsonFieldExtractorTest extends TestSuiteBase {

	/**
	 * The escaped-solidus sequence {@code \/} is a legal JSON escape for
	 * {@code /} (RFC 8259), and many producers emit it. Reading such a value
	 * from an array element must yield the unescaped {@code /}, matching what
	 * {@link JsonFieldExtractor#extractString(String, String)} already does for
	 * a scalar field.
	 */
	@Test(timeout = 10000)
	public void arrayElementDecodesEscapedSolidus() {
		String json = "{\"listeners\":[\"https:\\/\\/hook.example.com\\/notify\"]}";

		List<String> values = JsonFieldExtractor.extractStringArray(json, "listeners");

		Assert.assertEquals(1, values.size());
		Assert.assertEquals("https://hook.example.com/notify", values.get(0));
	}

	/**
	 * An empty string, a missing field and an explicit {@code null} all read as
	 * absent through {@link JsonFieldExtractor#extractNonEmptyString}, while a
	 * non-empty value is returned as {@code extractString} reads it.
	 */
	@Test(timeout = 10000)
	public void nonEmptyStringReadsEmptyAsAbsent() {
		Assert.assertNull(JsonFieldExtractor.extractNonEmptyString("{\"repoUrl\":\"\"}", "repoUrl"));
		Assert.assertNull(JsonFieldExtractor.extractNonEmptyString("{\"repoUrl\":null}", "repoUrl"));
		Assert.assertNull(JsonFieldExtractor.extractNonEmptyString("{\"other\":\"x\"}", "repoUrl"));
		Assert.assertEquals("https://example.com/r.git",
				JsonFieldExtractor.extractNonEmptyString("{\"repoUrl\":\"https:\\/\\/example.com\\/r.git\"}", "repoUrl"));
	}

	/**
	 * The array decoder and the scalar decoder must agree on the same value.
	 * {@code extractString} decodes {@code \/}, {@code \b}, and {@code \f}; the
	 * array decoder must decode them identically rather than leaving stray
	 * backslashes behind.
	 */
	@Test(timeout = 10000)
	public void arrayAndScalarDecodersAgree() {
		String scalar = "{\"v\":\"a\\/b\\b\\fc\"}";
		String array = "{\"v\":[\"a\\/b\\b\\fc\"]}";

		String fromScalar = JsonFieldExtractor.extractString(scalar, "v");
		List<String> fromArray = JsonFieldExtractor.extractStringArray(array, "v");

		Assert.assertEquals("a/b\b\fc", fromScalar);
		Assert.assertEquals(1, fromArray.size());
		Assert.assertEquals(fromScalar, fromArray.get(0));
	}

	/**
	 * A {@code ']'} inside a string element is a literal character, not an
	 * array terminator — {@code ["ssh://git@[::1]/repo.git", "other"]} is
	 * valid JSON. Locating the array end with the first {@code ']'} (as the
	 * old implementation did) truncates the list and corrupts the element
	 * that carries the bracket, which is exactly what an IPv6 git URL in
	 * {@code dependentRepos} would trigger.
	 */
	@Test(timeout = 10000)
	public void arrayElementContainingCloseBracket() {
		String json = "{\"dependentRepos\":[\"ssh://git@[::1]/repo.git\", \"other\"]}";

		List<String> values = JsonFieldExtractor.extractStringArray(json, "dependentRepos");

		Assert.assertEquals(2, values.size());
		Assert.assertEquals("ssh://git@[::1]/repo.git", values.get(0));
		Assert.assertEquals("other", values.get(1));
	}

	/**
	 * A {@code ']'} reached via an escaped quote must still be treated as
	 * being inside the string: the escape closes over the quote, not the
	 * string, so {@code inString} must remain {@code true} through the
	 * {@code ']'} that follows it.
	 */
	@Test(timeout = 10000)
	public void arrayElementContainingEscapedQuoteAndBracket() {
		String json = "{\"v\":[\"a\\\"]b\", \"c\"]}";

		List<String> values = JsonFieldExtractor.extractStringArray(json, "v");

		Assert.assertEquals(2, values.size());
		Assert.assertEquals("a\"]b", values.get(0));
		Assert.assertEquals("c", values.get(1));
	}

	/**
	 * An array with no closing bracket has no match for
	 * {@link JsonFieldExtractor#extractStringArray(String, String)} to find,
	 * so it must return an empty list rather than throwing or scanning past
	 * the end of the input.
	 */
	@Test(timeout = 10000)
	public void unclosedArrayReturnsEmptyList() {
		String json = "{\"v\":[\"a\", \"b\"";

		List<String> values = JsonFieldExtractor.extractStringArray(json, "v");

		Assert.assertTrue(values.isEmpty());
	}

	/**
	 * {@link JsonFieldExtractor#countArrayEntries(String, String)} shares the
	 * same {@code matchingBracket} array-end lookup as
	 * {@link JsonFieldExtractor#extractStringArray(String, String)}, so a
	 * {@code ']'} inside a string field of one of the counted objects must
	 * not be mistaken for the array's own closing bracket.
	 */
	@Test(timeout = 10000)
	public void countArrayEntriesWithBracketInStringField() {
		String json = "{\"items\":[{\"url\":\"ssh://git@[::1]/repo.git\"},{\"url\":\"b\"}]}";

		int count = JsonFieldExtractor.countArrayEntries(json, "items");

		Assert.assertEquals(2, count);
	}

	/**
	 * {@link JsonFieldExtractor#extractFieldFromArrayObjects(String, String, String)}
	 * also shares {@code matchingBracket}; a {@code ']'} inside a sibling
	 * field's string value must not truncate the array before every object
	 * is visited.
	 */
	@Test(timeout = 10000)
	public void extractFieldFromArrayObjectsWithBracketInOtherField() {
		String json = "{\"items\":[{\"name\":\"a\",\"url\":\"ssh://git@[::1]/repo.git\"},"
				+ "{\"name\":\"b\",\"url\":\"c\"}]}";

		List<String> names = JsonFieldExtractor.extractFieldFromArrayObjects(json, "items", "name");

		Assert.assertEquals(2, names.size());
		Assert.assertEquals("a", names.get(0));
		Assert.assertEquals("b", names.get(1));
	}

	/**
	 * A {@code '}'} inside a string field of an array object is a literal
	 * character, not the object's closing brace. Counting braces without
	 * tracking string literals (as the old implementation did) prematurely
	 * closes the first object and desynchronizes the depth counter, so the
	 * second object is never counted. {@code matchingBracket} already ignores
	 * brackets inside strings; {@link JsonFieldExtractor#countArrayEntries(String, String)}
	 * must ignore braces inside strings the same way.
	 */
	@Test(timeout = 10000)
	public void countArrayEntriesWithBraceInStringField() {
		String json = "{\"items\":[{\"a\":\"}\"},{\"a\":\"x\"}]}";

		int count = JsonFieldExtractor.countArrayEntries(json, "items");

		Assert.assertEquals(2, count);
	}

	/**
	 * A {@code '}'} inside a string value must not be mistaken for the closing
	 * brace of the object that contains it. Scanning object bounds by raw brace
	 * depth (ignoring string literals) truncates the object body at the literal
	 * brace, so {@link JsonFieldExtractor#extractFieldFromArrayObjects(String, String, String)}
	 * returns a corrupted value for the field that carries the brace.
	 */
	@Test(timeout = 10000)
	public void extractFieldFromArrayObjectsWithBraceInFieldValue() {
		String json = "{\"items\":[{\"name\":\"a}b\",\"x\":1},{\"name\":\"c\"}]}";

		List<String> names = JsonFieldExtractor.extractFieldFromArrayObjects(json, "items", "name");

		Assert.assertEquals(2, names.size());
		Assert.assertEquals("a}b", names.get(0));
		Assert.assertEquals("c", names.get(1));
	}

	/**
	 * A {@code '{'} inside a <em>string element</em> of an array is a literal
	 * character, not the start of an object. Locating objects with a plain
	 * {@code indexOf("{")} finds the brace inside the string and counts the
	 * string element as an object, so {@link JsonFieldExtractor#countArrayEntries(String, String)}
	 * must ignore braces inside string literals the same way its closing-brace
	 * scan ({@code matchingDelimiter}) already does. The array here holds a
	 * single string {@code "a{}b"} and zero objects.
	 */
	@Test(timeout = 10000)
	public void countArrayEntriesIgnoresBraceInStringElement() {
		String json = "{\"items\":[\"a{}b\"]}";

		int count = JsonFieldExtractor.countArrayEntries(json, "items");

		Assert.assertEquals(0, count);
	}

	/**
	 * A lone {@code '{'} inside a string element must not be mistaken for an
	 * object start. When object starts are located with a plain
	 * {@code indexOf("{")}, the brace inside the string {@code "{"} is treated
	 * as an object open; its balancing {@code '}'} is then sought past the end
	 * of the real object, so the scan desynchronizes and the genuine object's
	 * field is never extracted. The array here holds a string {@code "{"} and
	 * one object whose {@code name} is {@code real}.
	 */
	@Test(timeout = 10000)
	public void extractFieldFromArrayObjectsIgnoresBraceInStringElement() {
		String json = "{\"items\":[\"{\",{\"name\":\"real\"}]}";

		List<String> names = JsonFieldExtractor.extractFieldFromArrayObjects(json, "items", "name");

		Assert.assertEquals(List.of("real"), names);
	}

	/**
	 * An escaped quote inside a string element must not end the string early for
	 * the object-start scan. The element {@code "a\"{"} contains an escaped quote
	 * followed by a literal {@code '{'}; if the shared {@code skipString} escape
	 * handling were bypassed on the {@code indexOfUnquoted} path, the escaped
	 * quote would be read as the string's close, the following {@code '{'} would
	 * be mistaken for an object start, and the scan would desynchronize. The
	 * array here holds that string element and one object whose {@code name} is
	 * {@code real}.
	 */
	@Test(timeout = 10000)
	public void extractFieldFromArrayObjectsIgnoresEscapedQuoteThenBraceInStringElement() {
		String json = "{\"items\":[\"a\\\"{\",{\"name\":\"real\"}]}";

		List<String> names = JsonFieldExtractor.extractFieldFromArrayObjects(json, "items", "name");

		Assert.assertEquals(List.of("real"), names);
	}

	/** A well-formed array of strings is returned in order, escapes decoded. */
	@Test(timeout = 10000)
	public void strictStringArrayReturnsValuesInOrder() {
		String json = "{\"roles\":[\"planner\",\"a\\/b\"],\"other\":[\"x\"]}";

		Assert.assertEquals(List.of("planner", "a/b"),
				JsonFieldExtractor.extractStrictStringArray(json, "roles"));
		Assert.assertEquals(List.of(),
				JsonFieldExtractor.extractStrictStringArray("{\"roles\":[]}", "roles"));
	}

	/** An absent field and an explicit {@code null} both read as {@code null}. */
	@Test(timeout = 10000)
	public void strictStringArrayAbsentOrNullIsNull() {
		Assert.assertNull(JsonFieldExtractor.extractStrictStringArray("{\"a\":1}", "roles"));
		Assert.assertNull(JsonFieldExtractor.extractStrictStringArray("{\"roles\":null}", "roles"));
	}

	/**
	 * A string value is refused. The lenient extractor would instead read the
	 * next array in the document — here {@code other} — as the field's value.
	 */
	@Test(timeout = 10000)
	public void strictStringArrayRejectsScalarValue() {
		String json = "{\"roles\":\"planner\",\"other\":[\"steward\"]}";

		Assert.assertEquals(List.of("steward"), JsonFieldExtractor.extractStringArray(json, "roles"));
		assertRejected(json);
	}

	/** Non-string elements are refused rather than silently skipped. */
	@Test(timeout = 10000)
	public void strictStringArrayRejectsNonStringElements() {
		assertRejected("{\"roles\":[\"planner\",1]}");
		assertRejected("{\"roles\":[\"planner\",null]}");
		assertRejected("{\"roles\":[[\"planner\"]]}");
		assertRejected("{\"roles\":{\"planner\":true}}");
	}

	/** A body that is not a JSON object is refused. */
	@Test(timeout = 10000)
	public void strictStringArrayRejectsMalformedBody() {
		assertRejected("{\"roles\":[\"planner\"");
		assertRejected("[\"planner\"]");
		assertRejected(null);
	}

	/** A well-formed string value is returned, escapes decoded. */
	@Test(timeout = 10000)
	public void strictStringReturnsValue() {
		Assert.assertEquals("feature/x",
				JsonFieldExtractor.extractStrictString("{\"branch\":\"feature\\/x\"}", "branch"));
	}

	/** An absent field and an explicit {@code null} both read as {@code null}. */
	@Test(timeout = 10000)
	public void strictStringAbsentOrNullIsNull() {
		Assert.assertNull(JsonFieldExtractor.extractStrictString("{\"a\":1}", "branch"));
		Assert.assertNull(JsonFieldExtractor.extractStrictString("{\"branch\":null}", "branch"));
	}

	/**
	 * A non-string value is refused. The lenient extractor would instead read
	 * the next quoted run in the document — here {@code other}'s key — as the
	 * field's value.
	 */
	@Test(timeout = 10000)
	public void strictStringRejectsNonStringValue() {
		String json = "{\"branch\":123,\"other\":\"feature/x\"}";

		Assert.assertEquals("other", JsonFieldExtractor.extractString(json, "branch"));
		assertStringRejected(json);
		assertStringRejected("{\"branch\":[\"feature/x\"]}");
		assertStringRejected("{\"branch\":{\"name\":\"feature/x\"}}");
	}

	/** A body that is not a JSON object is refused. */
	@Test(timeout = 10000)
	public void strictStringRejectsMalformedBody() {
		assertStringRejected("{\"branch\":\"feature/x\"");
		assertStringRejected("\"feature/x\"");
		assertStringRejected(null);
	}

	/**
	 * The core of the opencode brace-in-string fix: a {@code '}'} inside a
	 * string value is a literal, not the object's close, so a single balanced
	 * object is returned intact rather than truncated at the literal brace.
	 */
	@Test(timeout = 10000)
	public void topLevelObjectsIgnoresBraceInStringValue() {
		String json = "{\"note\":\"a } b\"}";

		Assert.assertEquals(List.of(json), JsonFieldExtractor.topLevelObjects(json));
	}

	/**
	 * An object nested inside another is part of that object and is not returned
	 * on its own; the scan descends into the outer object's braces as a unit.
	 */
	@Test(timeout = 10000)
	public void topLevelObjectsDoesNotReturnNestedObjectsSeparately() {
		String json = "{\"outer\":{\"inner\":1}}";

		Assert.assertEquals(List.of(json), JsonFieldExtractor.topLevelObjects(json));
	}

	/**
	 * Several independent objects — here separated by surrounding noise and a
	 * newline, as a log stream would carry them — are each returned, in the
	 * order they appear in the document.
	 */
	@Test(timeout = 10000)
	public void topLevelObjectsReturnsEachObjectInOrder() {
		String json = "prefix {\"a\":1}\nmiddle {\"b\":2} suffix";

		Assert.assertEquals(List.of("{\"a\":1}", "{\"b\":2}"),
				JsonFieldExtractor.topLevelObjects(json));
	}

	/**
	 * An object that appears as an array element is returned, because the array
	 * brackets are not an object the scan descends into.
	 */
	@Test(timeout = 10000)
	public void topLevelObjectsReturnsObjectsInsideArrays() {
		String json = "[{\"a\":1},{\"b\":2}]";

		Assert.assertEquals(List.of("{\"a\":1}", "{\"b\":2}"),
				JsonFieldExtractor.topLevelObjects(json));
	}

	/**
	 * An unbalanced trailing {@code '{'} with no matching close ends the scan,
	 * but the balanced objects found before it are still returned.
	 */
	@Test(timeout = 10000)
	public void topLevelObjectsReturnsObjectsBeforeUnbalancedBrace() {
		String json = "{\"a\":1} {\"b\":";

		Assert.assertEquals(List.of("{\"a\":1}"),
				JsonFieldExtractor.topLevelObjects(json));
	}

	/**
	 * An escaped quote inside a string value does not end the string, so a brace
	 * after it remains inside the literal and is not mistaken for structure.
	 */
	@Test(timeout = 10000)
	public void topLevelObjectsHandlesEscapedQuoteInStringValue() {
		String json = "{\"note\":\"a \\\" } b\"}";

		Assert.assertEquals(List.of(json), JsonFieldExtractor.topLevelObjects(json));
	}

	/** A {@code null} source yields an empty list rather than throwing. */
	@Test(timeout = 10000)
	public void topLevelObjectsReturnsEmptyListForNull() {
		Assert.assertEquals(List.of(), JsonFieldExtractor.topLevelObjects(null));
	}

	/** Text with no object at all yields an empty list. */
	@Test(timeout = 10000)
	public void topLevelObjectsReturnsEmptyListWhenNoObjectPresent() {
		Assert.assertEquals(List.of(), JsonFieldExtractor.topLevelObjects("no objects here"));
	}

	/**
	 * Jackson — the writer behind {@code JobCompletionEvent.toJson()}, whose
	 * {@code costUsd} the controller reads back with {@code extractDouble} —
	 * renders a double below {@code 1e-3} or at least {@code 1e7} in exponent
	 * form ({@code 5.0E-4}). The exponent is part of the JSON number; dropping
	 * it reads a $0.0005 job as $5.00.
	 */
	@Test(timeout = 10000)
	public void extractDoubleReadsExponentNotationWrittenByJackson() throws Exception {
		String json = JsonFieldExtractor.MAPPER.writeValueAsString(
				Map.of("small", 0.0005, "large", 2.5e7, "negative", -1.25e-5));

		Assert.assertTrue("Jackson should emit exponent form: " + json, json.contains("E-4"));
		Assert.assertEquals(0.0005, JsonFieldExtractor.extractDouble(json, "small"), 1e-12);
		Assert.assertEquals(2.5e7, JsonFieldExtractor.extractDouble(json, "large"), 1e-6);
		Assert.assertEquals(-1.25e-5, JsonFieldExtractor.extractDouble(json, "negative"), 1e-15);
	}

	/** Lower-case and explicitly signed exponents are equally valid JSON numbers. */
	@Test(timeout = 10000)
	public void extractDoubleReadsLowerCaseAndSignedExponents() {
		String json = "{\"a\":2.5e-3,\"b\":1E+2,\"c\":4}";

		Assert.assertEquals(0.0025, JsonFieldExtractor.extractDouble(json, "a"), 1e-12);
		Assert.assertEquals(100.0, JsonFieldExtractor.extractDouble(json, "b"), 1e-9);
		Assert.assertEquals(4.0, JsonFieldExtractor.extractDouble(json, "c"), 1e-9);
	}

	/**
	 * {@link JsonFieldExtractor#toJsonArray(List)} renders a {@code null} or
	 * empty list as the empty JSON array {@code []}, so a submit response with
	 * no accepted merge resolutions carries a well-formed empty array rather
	 * than {@code null} or a dropped field.
	 */
	@Test(timeout = 10000)
	public void toJsonArrayNullOrEmptyYieldsEmptyArray() {
		Assert.assertEquals("[]", JsonFieldExtractor.toJsonArray(null));
		Assert.assertEquals("[]", JsonFieldExtractor.toJsonArray(List.of()));
	}

	/**
	 * A list of ordinary strings is rendered as a JSON array in order, with each
	 * element quoted. The exact text matters because a caller reads the submit
	 * response back as JSON.
	 */
	@Test(timeout = 10000)
	public void toJsonArraySerializesValuesInOrder() {
		Assert.assertEquals("[\"a\",\"b\",\"c\"]",
				JsonFieldExtractor.toJsonArray(List.of("a", "b", "c")));
	}

	/**
	 * Characters with special meaning in JSON — a double quote, a backslash, a
	 * forward slash in a path — are escaped so the output is valid JSON that
	 * {@link JsonFieldExtractor#extractStrictStringArray(String, String)} reads
	 * back to the original strings. A naive string concatenation would emit an
	 * unescaped quote and corrupt the array.
	 */
	@Test(timeout = 10000)
	public void toJsonArrayEscapesSpecialCharactersAndRoundTrips() {
		List<String> values = List.of(".github/workflows/ci.yml", "a\"b", "c\\d");

		String json = JsonFieldExtractor.toJsonArray(values);

		Assert.assertEquals(values,
				JsonFieldExtractor.extractStrictStringArray("{\"paths\":" + json + "}", "paths"));
	}

	/**
	 * {@link JsonFieldExtractor#getBoolean(String, String, boolean)} reads the
	 * top-level field's explicit value, and falls back to the default when the
	 * field is absent, {@code null}, non-boolean, or the body is not an object.
	 */
	@Test(timeout = 10000)
	public void getBooleanReadsTopLevelValueOrDefault() {
		Assert.assertTrue(JsonFieldExtractor.getBoolean("{\"flag\":true}", "flag", false));
		Assert.assertFalse(JsonFieldExtractor.getBoolean("{\"flag\":false}", "flag", true));
		Assert.assertTrue(JsonFieldExtractor.getBoolean("{\"other\":1}", "flag", true));
		Assert.assertFalse(JsonFieldExtractor.getBoolean("{\"other\":1}", "flag", false));
		Assert.assertTrue(JsonFieldExtractor.getBoolean("{\"flag\":null}", "flag", true));
		Assert.assertTrue(JsonFieldExtractor.getBoolean("{\"flag\":\"true\"}", "flag", true));
		Assert.assertFalse(JsonFieldExtractor.getBoolean("{\"flag\":\"true\"}", "flag", false));
		Assert.assertTrue(JsonFieldExtractor.getBoolean("not json", "flag", true));
		Assert.assertFalse(JsonFieldExtractor.getBoolean(null, "flag", false));
	}

	/**
	 * The robustness the structural read buys: a same-named key nested in an
	 * <em>earlier</em> field must not be read as the top-level flag. The raw-text
	 * {@link JsonFieldExtractor#extractBoolean(String, String)} matches that first
	 * {@code "flag"} token and reports the nested {@code true}; {@code getBoolean}
	 * reads the genuine top-level {@code false}. (A literal {@code "flag":true}
	 * inside a string <em>value</em> cannot trigger this — serialization escapes
	 * the inner quotes to {@code \"flag\"}, so the {@code "flag"} token only
	 * appears for a real key — but a nested object key is unescaped and does.)
	 */
	@Test(timeout = 10000)
	public void getBooleanReadsTopLevelFieldNotAnEarlierNestedKey() {
		String json = "{\"wrapper\":{\"flag\":true},\"flag\":false}";

		Assert.assertTrue("raw-text scan matches the earlier nested key",
				JsonFieldExtractor.extractBoolean(json, "flag"));
		Assert.assertFalse("structural read honours the real top-level field",
				JsonFieldExtractor.getBoolean(json, "flag", false));
	}

	/**
	 * {@link JsonFieldExtractor#getNumber(String, String)} reads the top-level
	 * field's numeric value, accepting a numeric string, and returns {@code null}
	 * when the field is absent, null, non-numeric, or the body is not an object.
	 */
	@Test(timeout = 10000)
	public void getNumberReadsTopLevelValueOrNull() {
		Assert.assertEquals(Double.valueOf(5000), JsonFieldExtractor.getNumber("{\"maxTurns\":5000}", "maxTurns"));
		Assert.assertEquals(Double.valueOf(42), JsonFieldExtractor.getNumber("{\"maxTurns\":\"42\"}", "maxTurns"));
		Assert.assertEquals(Double.valueOf(75.5), JsonFieldExtractor.getNumber("{\"maxBudgetUsd\":75.5}", "maxBudgetUsd"));
		Assert.assertEquals(Double.valueOf(1.5), JsonFieldExtractor.getNumber("{\"maxBudgetUsd\":\"1.5\"}", "maxBudgetUsd"));
		Assert.assertNull(JsonFieldExtractor.getNumber("{\"other\":1}", "maxTurns"));
		Assert.assertNull(JsonFieldExtractor.getNumber("{\"maxTurns\":null}", "maxTurns"));
		Assert.assertNull(JsonFieldExtractor.getNumber("{\"maxTurns\":\"many\"}", "maxTurns"));
		Assert.assertNull(JsonFieldExtractor.getNumber("not json", "maxTurns"));
		Assert.assertNull(JsonFieldExtractor.getNumber(null, "maxTurns"));
	}

	/**
	 * {@link JsonFieldExtractor#getNumber(String, String)} returns the value as
	 * parsed, without truncating a fraction or hiding a non-finite value, so the
	 * caller can refuse it rather than receive a silently coerced number.
	 */
	@Test(timeout = 10000)
	public void getNumberDoesNotCoerceFractionalOrNonFiniteValues() {
		Assert.assertEquals(Double.valueOf(1.5), JsonFieldExtractor.getNumber("{\"seconds\":1.5}", "seconds"));
		Assert.assertTrue(JsonFieldExtractor.getNumber("{\"usd\":\"Infinity\"}", "usd").isInfinite());
		Assert.assertTrue(JsonFieldExtractor.getNumber("{\"usd\":1e400}", "usd").isInfinite());
		Assert.assertTrue(JsonFieldExtractor.getNumber("{\"usd\":\"NaN\"}", "usd").isNaN());
	}

	/**
	 * A same-named key nested in an <em>earlier</em> field must not be read as the
	 * top-level numeric value. The raw-text {@link JsonFieldExtractor#extractInt(String, String)}
	 * matches that first token and reports the nested number; {@code getNumber} reads
	 * the genuine top-level value, the same robustness
	 * {@link #getBooleanReadsTopLevelFieldNotAnEarlierNestedKey()} documents.
	 */
	@Test(timeout = 10000)
	public void getNumberReadsTopLevelFieldNotAnEarlierNestedKey() {
		String json = "{\"meta\":{\"maxTurns\":5000},\"maxTurns\":75}";

		Assert.assertEquals("raw-text scan matches the earlier nested key",
				5000, JsonFieldExtractor.extractInt(json, "maxTurns"));
		Assert.assertEquals("structural read honours the real top-level field",
				Double.valueOf(75), JsonFieldExtractor.getNumber(json, "maxTurns"));
		Assert.assertNull("a key that exists only nested is absent at the top level",
				JsonFieldExtractor.getNumber("{\"meta\":{\"maxTurns\":5000}}", "maxTurns"));
	}

	/**
	 * A field whose value is not a number must read as the documented "not found"
	 * default, never as a number taken from a later part of the document. The
	 * numeric extractors start scanning at the field's value; a {@code null},
	 * boolean, or non-numeric string there has no digits, and the scan must stop
	 * rather than run on into the next field.
	 *
	 * <p>This is the shape of a submit body that sets an optional limit to an
	 * explicit {@code null}: {@code FlowTreeApiEndpoint} treats the field as present
	 * and applies {@code extractInt}, so reading on would install the value of
	 * {@code delaySeconds} as the job's wall-clock hours. The same scan would give a
	 * mailbox line with {@code "seq":null} the sequence number of whatever digits
	 * its {@code text} carries.</p>
	 */
	@Test(timeout = 10000)
	public void numericExtractorsDoNotReadPastANonNumericValue() {
		String submit = "{\"prompt\":\"p\",\"maxWallClockHours\":null,\"delaySeconds\":3600}";
		Assert.assertEquals(0, JsonFieldExtractor.extractInt(submit, "maxWallClockHours"));
		Assert.assertEquals(3600, JsonFieldExtractor.extractInt(submit, "delaySeconds"));

		Assert.assertEquals(0, JsonFieldExtractor.extractInt(
				"{\"maxReviewPasses\":true,\"maxDeduplicationPasses\":4}", "maxReviewPasses"));
		Assert.assertEquals(0L, JsonFieldExtractor.extractLong(
				"{\"seq\":null,\"text\":\"retry 12 times\"}", "seq"));
		Assert.assertEquals(0.0, JsonFieldExtractor.extractDouble(
				"{\"costUsd\":\"NaN\",\"numTurns\":12}", "costUsd"), 0.0);
		Assert.assertEquals(0, JsonFieldExtractor.extractInt(
				"{\"limit\":\"unlimited\",\"other\":[7]}", "limit"));
	}

	/**
	 * A number written as a JSON string is still read, as it was before the scan
	 * was bounded to the field's own value, and both the plain and quoted forms
	 * stop at the end of that value.
	 */
	@Test(timeout = 10000)
	public void numericExtractorsReadQuotedAndPlainNumbers() {
		Assert.assertEquals(4, JsonFieldExtractor.extractInt("{\"hours\":\"4\",\"x\":9}", "hours"));
		Assert.assertEquals(-7L, JsonFieldExtractor.extractLong("{\"n\": -7 ,\"x\":9}", "n"));
		Assert.assertEquals(2.5e-3, JsonFieldExtractor.extractDouble("{\"c\":\"2.5e-3\"}", "c"), 1e-12);
		Assert.assertEquals(12, JsonFieldExtractor.extractInt("{\"n\":12}", "n"));
	}

	/** Asserts that the strict extractor refuses {@code json}'s {@code roles} field. */
	private static void assertRejected(String json) {
		try {
			JsonFieldExtractor.extractStrictStringArray(json, "roles");
			Assert.fail("Expected IllegalArgumentException for " + json);
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}

	/**
	 * Asserts that {@link JsonFieldExtractor#extractStrictString} refuses
	 * {@code json} for the {@code branch} field with a non-null message.
	 *
	 * @param json the JSON body expected to be rejected
	 */
	private static void assertStringRejected(String json) {
		try {
			JsonFieldExtractor.extractStrictString(json, "branch");
			Assert.fail("Expected IllegalArgumentException for " + json);
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}

	/**
	 * {@link JsonFieldExtractor#appendLongMapJson} renders a leading-comma
	 * member holding the map in insertion order, escapes keys, writes a
	 * {@code null} value as {@code 0}, and renders a {@code null} or empty map
	 * as an empty object.
	 */
	@Test(timeout = 10000)
	public void appendLongMapJsonRendersMembers() {
		Map<String, Long> map = new LinkedHashMap<>();
		map.put("n1", 3600000L);
		map.put("a\"b", null);
		StringBuilder sb = new StringBuilder("{\"x\":1");
		JsonFieldExtractor.appendLongMapJson(sb, "busy", map);
		Assert.assertEquals("{\"x\":1,\"busy\":{\"n1\":3600000,\"a\\\"b\":0}", sb.toString());

		StringBuilder empty = new StringBuilder();
		JsonFieldExtractor.appendLongMapJson(empty, "busy", Map.of());
		Assert.assertEquals(",\"busy\":{}", empty.toString());

		StringBuilder nul = new StringBuilder();
		JsonFieldExtractor.appendLongMapJson(nul, "busy", null);
		Assert.assertEquals(",\"busy\":{}", nul.toString());
	}

	/**
	 * {@link JsonFieldExtractor#ifBooleanPresent} applies a present field, including an explicit
	 * {@code false}, and never invokes the action for an absent field.
	 */
	@Test(timeout = 10000)
	public void ifBooleanPresentAppliesOnlyPresentFields() {
		List<Boolean> applied = new ArrayList<>();
		String body = "{\"on\":true,\"off\":false}";
		JsonFieldExtractor.ifBooleanPresent(body, "on", applied::add);
		JsonFieldExtractor.ifBooleanPresent(body, "off", applied::add);
		JsonFieldExtractor.ifBooleanPresent(body, "missing", applied::add);
		Assert.assertEquals(List.of(true, false), applied);
	}

	/**
	 * {@link JsonFieldExtractor#ifBooleanPresent} takes the value from the top-level field, so a
	 * same-named key nested earlier in the body cannot override it, and a nested key alone does
	 * not count as present. A present non-boolean value is applied as {@code false}.
	 */
	@Test(timeout = 10000)
	public void ifBooleanPresentReadsTopLevelValue() {
		List<Boolean> applied = new ArrayList<>();
		JsonFieldExtractor.ifBooleanPresent("{\"wrapper\":{\"x\":true},\"x\":false}", "x", applied::add);
		JsonFieldExtractor.ifBooleanPresent("{\"wrapper\":{\"x\":false},\"x\":true}", "x", applied::add);
		JsonFieldExtractor.ifBooleanPresent("{\"wrapper\":{\"x\":true}}", "x", applied::add);
		JsonFieldExtractor.ifBooleanPresent("{\"x\":\"true\"}", "x", applied::add);
		Assert.assertEquals(List.of(false, true, false), applied);
	}
}
