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

package org.almostrealism.music.notes.test;

import org.almostrealism.music.notes.PatternNote;
import org.almostrealism.music.notes.PatternNoteAudioChoice;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests the equals/hashCode contract of {@link PatternNote} and of the
 * {@link PatternNoteAudioChoice} layers it is built from: equality must be
 * null-safe for uninitialized and delegate-mode notes, and equal objects must
 * have equal hash codes.
 */
public class PatternNoteEqualityTest extends TestSuiteBase {

	/**
	 * Asserts that two objects are equal in both directions and share a hash code.
	 *
	 * @param a   the first object
	 * @param b   the second object
	 * @param <T> the type of the objects compared
	 */
	private <T> void assertEqualWithEqualHash(T a, T b) {
		Assert.assertEquals(a, b);
		Assert.assertEquals(b, a);
		Assert.assertEquals("equal objects must have equal hash codes", a.hashCode(), b.hashCode());
	}

	/** Positive and negative zero selections compare equal and must hash alike. */
	@Test(timeout = 30000)
	public void choiceSignedZeroHashesAlike() {
		assertEqualWithEqualHash(new PatternNoteAudioChoice(0.0), new PatternNoteAudioChoice(-0.0));
	}

	/** Selections differing below the comparison granularity compare equal and must hash alike. */
	@Test(timeout = 30000)
	public void choiceSubGranularityDifferenceHashesAlike() {
		assertEqualWithEqualHash(new PatternNoteAudioChoice(0.5), new PatternNoteAudioChoice(0.5 + 1e-12));
	}

	/** Selections differing above the comparison granularity are not equal. */
	@Test(timeout = 30000)
	public void choiceDistinctSelectionsDiffer() {
		Assert.assertNotEquals(new PatternNoteAudioChoice(0.5), new PatternNoteAudioChoice(0.25));
		Assert.assertNotEquals(new PatternNoteAudioChoice(0.5), "0.5");
	}

	/** Two uninitialized notes, with every field null, are equal and hash alike. */
	@Test(timeout = 30000)
	public void uninitializedNotes() {
		assertEqualWithEqualHash(new PatternNote(), new PatternNote());
	}

	/** Delegate-mode notes with a null filter compare by delegate without failing. */
	@Test(timeout = 30000)
	public void delegateWithNullFilter() {
		PatternNote a = new PatternNote(new PatternNoteAudioChoice(0.5), null);
		PatternNote b = new PatternNote(new PatternNoteAudioChoice(0.5), null);
		assertEqualWithEqualHash(a, b);

		Assert.assertNotEquals(a, new PatternNote(new PatternNoteAudioChoice(0.25), null));
		Assert.assertNotEquals(a, new PatternNote());
		Assert.assertNotEquals(new PatternNote(), a);
		Assert.assertNotEquals(a, new PatternNote(0.5));
	}

	/** Layer-mode notes compare by layers, including selections equal at comparison granularity. */
	@Test(timeout = 30000)
	public void layeredNotes() {
		assertEqualWithEqualHash(new PatternNote(0.5, 0.25), new PatternNote(0.5, 0.25));
		assertEqualWithEqualHash(new PatternNote(0.0), new PatternNote(-0.0));
		Assert.assertNotEquals(new PatternNote(0.5, 0.25), new PatternNote(0.5, 0.75));
	}

	/** The aggregation choice is deliberately not part of note equality. */
	@Test(timeout = 30000)
	public void aggregationChoiceIgnored() {
		PatternNote a = new PatternNote(0.5);
		PatternNote b = new PatternNote(0.5);
		a.setAggregationChoice(0.1);
		b.setAggregationChoice(0.9);
		assertEqualWithEqualHash(a, b);
	}
}
