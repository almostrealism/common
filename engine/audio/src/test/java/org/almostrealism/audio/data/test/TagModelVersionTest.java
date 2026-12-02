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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies that {@link TagModelVersion} rejects at its boundary the values that would
 * corrupt the line-oriented validation marker it is serialized into: a {@code null}
 * field, and any field carrying a newline, carriage return or one of the marker's
 * control-character separators.
 */
public class TagModelVersionTest extends TestSuiteBase {

	/** Ordinary values are accepted and preserved. */
	@Test(timeout = 60000)
	public void ordinaryValuesAreAccepted() {
		TagModelVersion version = new TagModelVersion("clap", "v1");
		Assert.assertEquals("clap", version.modelIdentifier());
		Assert.assertEquals("v1", version.vocabularyVersion());
	}

	/** A null field is rejected, as before. */
	@Test(timeout = 60000, expected = NullPointerException.class)
	public void aNullModelIdentifierIsRejected() {
		new TagModelVersion(null, "v1");
	}

	/** A null vocabulary version is rejected, as before. */
	@Test(timeout = 60000, expected = NullPointerException.class)
	public void aNullVocabularyVersionIsRejected() {
		new TagModelVersion("clap", null);
	}

	/** A newline would break the line-oriented marker and is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void aNewlineInTheModelIdentifierIsRejected() {
		new TagModelVersion("clap\nv2", "v1");
	}

	/** A carriage return is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void aCarriageReturnInTheVocabularyVersionIsRejected() {
		new TagModelVersion("clap", "v1\r");
	}

	/** The field separator the serialization uses (U+001F) is rejected inside a field. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void theFieldSeparatorIsRejected() {
		new TagModelVersion("clapv2", "v1");
	}

	/** The record separator the serialization uses (U+001E) is rejected inside a field. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void theRecordSeparatorIsRejected() {
		new TagModelVersion("clap", "v1");
	}
	/** A trailing space would be dropped by the marker reader's trim and is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void aTrailingSpaceInTheVocabularyVersionIsRejected() {
		new TagModelVersion("clap", "v1 ");
	}

	/** A leading space would be dropped by the marker reader's trim and is rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void aLeadingSpaceInTheModelIdentifierIsRejected() {
		new TagModelVersion(" clap", "v1");
	}
}
