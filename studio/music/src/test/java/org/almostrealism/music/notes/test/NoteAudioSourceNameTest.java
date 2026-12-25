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

import org.almostrealism.audio.data.FileWaveDataProviderFilter;
import org.almostrealism.music.notes.FileNoteSource;
import org.almostrealism.music.notes.NoteAudioSource;
import org.almostrealism.music.notes.TreeNoteSource;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks the name a {@link NoteAudioSource} derives from its origin
 * ({@link NoteAudioSource#getOriginName()}) and the name it is shown by
 * ({@link NoteAudioSource#getName()}). Neither reads audio, so the files named
 * here need not exist.
 */
public class NoteAudioSourceNameTest extends TestSuiteBase {

	/** The origin's name is its last path segment, or the whole origin without separators. */
	@Test(timeout = 30000)
	public void originNameIsTheLastPathSegment() {
		Assert.assertEquals("kick.wav", new FileNoteSource("/samples/drums/kick.wav").getOriginName());
		Assert.assertEquals("kick.wav", new FileNoteSource("kick.wav").getOriginName());
		Assert.assertEquals("", new FileNoteSource("/samples/drums/").getOriginName());
	}

	/** A source without an origin has an empty origin name, never the text "null". */
	@Test(timeout = 30000)
	public void sourceWithoutOriginHasEmptyName() {
		FileNoteSource source = new FileNoteSource();

		Assert.assertNull(source.getOrigin());
		Assert.assertEquals("", source.getOriginName());
		Assert.assertEquals("", source.getName());
	}

	/** By default a source is shown by its origin's name. */
	@Test(timeout = 30000)
	public void nameDefaultsToOriginName() {
		NoteAudioSource source = new FileNoteSource("/samples/drums/kick.wav");
		Assert.assertEquals(source.getOriginName(), source.getName());
	}

	/** A source with a more descriptive name keeps it, while its origin name is unchanged. */
	@Test(timeout = 30000)
	public void descriptiveNameDoesNotChangeOriginName() {
		TreeNoteSource source = new TreeNoteSource();
		source.getFilters().add(FileWaveDataProviderFilter.nameStartsWith("kick"));
		Assert.assertEquals("", source.getOriginName());
		Assert.assertTrue(source.getName(), source.getName().endsWith("\"kick\""));
	}
}
