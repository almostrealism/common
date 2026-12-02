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
 * Verifies the {@link TagModelVersion} construction contract: a {@code null} field is
 * rejected, but any non-{@code null} pair is accepted and preserved exactly. The record
 * stays lenient on purpose — it is constructed both for a live tag provider and when a
 * persisted tag set is decoded, so applying a stricter marker-safety contract here would
 * throw while reopening a store that holds historical provenance. Marker-safety is
 * enforced instead where the version is serialized into the marker, covered by
 * {@code TagValidationKeysTest}.
 */
public class TagModelVersionTest extends TestSuiteBase {

	/** Ordinary values are accepted and preserved. */
	@Test(timeout = 60000)
	public void ordinaryValuesAreAccepted() {
		TagModelVersion version = new TagModelVersion("clap", "v1");
		Assert.assertEquals("clap", version.modelIdentifier());
		Assert.assertEquals("v1", version.vocabularyVersion());
	}

	/** A null field is rejected. */
	@Test(timeout = 60000, expected = NullPointerException.class)
	public void aNullModelIdentifierIsRejected() {
		new TagModelVersion(null, "v1");
	}

	/** A null vocabulary version is rejected. */
	@Test(timeout = 60000, expected = NullPointerException.class)
	public void aNullVocabularyVersionIsRejected() {
		new TagModelVersion("clap", null);
	}

	/**
	 * Values the live provider path never produces — surrounding whitespace, and even a
	 * control character that would be refused at the serialization boundary — are still
	 * accepted and preserved verbatim by the record, so a tag set persisted with such a
	 * version decodes rather than throwing while a store is reopened.
	 */
	@Test(timeout = 60000)
	public void persistedProvenanceIsPreservedExactly() {
		TagModelVersion whitespace = new TagModelVersion(" clap", "v1 ");
		Assert.assertEquals(" clap", whitespace.modelIdentifier());
		Assert.assertEquals("v1 ", whitespace.vocabularyVersion());

		TagModelVersion control = new TagModelVersion("clapv2", "v1\n");
		Assert.assertEquals("clapv2", control.modelIdentifier());
		Assert.assertEquals("v1\n", control.vocabularyVersion());
	}
}
