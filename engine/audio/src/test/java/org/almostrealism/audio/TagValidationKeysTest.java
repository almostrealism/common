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

package org.almostrealism.audio;

import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the marker-safety contract that {@link TagValidationKeys} enforces when it
 * serializes a tag version into the line-oriented validation marker: the separators
 * {@code U+001F} and {@code U+001E}, a newline and a carriage return are refused in
 * either field, because each would break the marker's line structure or make its
 * model/vocabulary boundary ambiguous. Surrounding whitespace is preserved (the marker
 * reader no longer trims, so it round-trips), and the combined {@code validationKey}
 * cannot alias a different {@code (model, tagVersion)} pair even when the feature model
 * identifier contains a separator.
 */
public class TagValidationKeysTest extends TestSuiteBase {

	/** A {@code null} version serializes to {@code null}. */
	@Test(timeout = 60000)
	public void aNullVersionSerializesToNull() {
		Assert.assertNull(TagValidationKeys.tagVersionString(null));
	}

	/** An ordinary version serializes to {@code model + FIELD + vocabulary}. */
	@Test(timeout = 60000)
	public void anOrdinaryVersionSerializes() {
		Assert.assertEquals("clapv1",
				TagValidationKeys.tagVersionString(new TagModelVersion("clap", "v1")));
	}

	/** Surrounding whitespace is preserved verbatim so the version round-trips exactly. */
	@Test(timeout = 60000)
	public void surroundingWhitespaceIsPreserved() {
		Assert.assertEquals(" clapv1 ",
				TagValidationKeys.tagVersionString(new TagModelVersion(" clap", "v1 ")));
	}

	/** A newline in a field would break the line-oriented marker and is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void aNewlineIsRejected() {
		TagValidationKeys.tagVersionString(new TagModelVersion("clap\nv2", "v1"));
	}

	/** A carriage return in a field is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void aCarriageReturnIsRejected() {
		TagValidationKeys.tagVersionString(new TagModelVersion("clap", "v1\r"));
	}

	/** The field separator (U+001F) is rejected inside a field. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void theFieldSeparatorIsRejected() {
		TagValidationKeys.tagVersionString(new TagModelVersion("clapv2", "v1"));
	}

	/** The record separator (U+001E) is rejected inside a field. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void theRecordSeparatorIsRejected() {
		TagValidationKeys.tagVersionString(new TagModelVersion("clap", "v1"));
	}

	/** Neither field present yields a {@code null} combined key, leaving completeness unchecked. */
	@Test(timeout = 60000)
	public void anAbsentModelAndTagYieldNoKey() {
		Assert.assertNull(TagValidationKeys.validationKey(null, null));
	}

	/**
	 * A feature model identifier that contains the record separator cannot alias a
	 * different {@code (model, tagVersion)} pair, because the model is length-prefixed.
	 */
	@Test(timeout = 60000)
	public void theCombinedKeyIsInjectiveAcrossASeparatorInTheModel() {
		String withSeparatorInModel =
				TagValidationKeys.validationKey("afoov", null);
		String withTagVersion =
				TagValidationKeys.validationKey("a", "foov");
		Assert.assertNotEquals(withSeparatorInModel, withTagVersion);
	}
}
