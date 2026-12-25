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

package org.almostrealism.ml.clap;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Verifies {@link TagVocabulary#label(double[])}: scores are paired with the tag labels
 * in tag order, and a score array of the wrong length is rejected.
 */
public class TagVocabularyLabelTest extends TestSuiteBase {

	/** The vocabulary the tests label scores with. */
	private static final TagVocabulary VOCABULARY = TagVocabulary.of(List.of("kick", "snare", "hat"));

	/** Each score is keyed by the label of the tag at its position, in tag order. */
	@Test(timeout = 10000)
	public void scoresAreLabelledInTagOrder() {
		Map<String, Double> labelled = VOCABULARY.label(new double[] {0.9, 0.05, 0.3});

		Assert.assertEquals(List.of("kick", "snare", "hat"), new ArrayList<>(labelled.keySet()));
		Assert.assertEquals(0.9, labelled.get("kick"), 0.0);
		Assert.assertEquals(0.05, labelled.get("snare"), 0.0);
		Assert.assertEquals(0.3, labelled.get("hat"), 0.0);
		Assert.assertThrows("the labels are read-only", UnsupportedOperationException.class,
				() -> labelled.put("clap", 1.0));
	}

	/** Too few, too many or no scores are rejected, naming how many there were. */
	@Test(timeout = 10000)
	public void wrongLengthIsRejected() {
		IllegalArgumentException few = Assert.assertThrows(IllegalArgumentException.class,
				() -> VOCABULARY.label(new double[] {0.1, 0.2}));
		Assert.assertEquals("Got 2 scores for a vocabulary of 3 tags", few.getMessage());

		Assert.assertThrows(IllegalArgumentException.class, () -> VOCABULARY.label(new double[4]));

		IllegalArgumentException none = Assert.assertThrows(IllegalArgumentException.class,
				() -> VOCABULARY.label(null));
		Assert.assertEquals("Got no scores for a vocabulary of 3 tags", none.getMessage());
	}
}
