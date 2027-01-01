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

import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.notes.NoteAudio;
import org.almostrealism.audio.notes.NoteAudioProvider;
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.music.notes.FileNoteSource;
import org.almostrealism.music.notes.TreeNoteSource;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.List;

/**
 * Tests that changing the root or the file of a source whose notes were already created
 * changes what those notes play, so the edit is heard at the next render rather than only
 * once the source is loaded again.
 */
public class NoteSourceRootChangeTest extends TestSuiteBase {
	/** The folder of the files the sources read. */
	@Rule
	public final TemporaryFolder folder = new TemporaryFolder();

	/** Asserts that a source offers one note, pitched from the given root. */
	private static void assertRoot(KeyPosition<?> root, List<NoteAudio> notes) {
		Assert.assertEquals(1, notes.size());
		Assert.assertEquals(root, ((NoteAudioProvider) notes.get(0)).getRoot());
	}

	/** The note a single-file source already created takes the new root and stays the same note. */
	@Test(timeout = 30000)
	public void fileSourceNoteFollowsTheRoot() {
		FileNoteSource source = new FileNoteSource("/a.wav", WesternChromatic.C1);
		source.setTuning(new DefaultKeyboardTuning());
		NoteAudioProvider note = (NoteAudioProvider) source.getNotes().get(0);
		Assert.assertEquals(2.0, note.getPitchRatio(WesternChromatic.C2), 1e-9);

		source.setRoot(WesternChromatic.C2);
		assertRoot(WesternChromatic.C2, source.getNotes());
		Assert.assertSame(note, source.getNotes().get(0));
		Assert.assertEquals(1.0, note.getPitchRatio(WesternChromatic.C2), 1e-9);
	}

	/** A single-file source whose note was already created offers a note of its new file, at the same root. */
	@Test(timeout = 30000)
	public void fileSourceNoteFollowsTheFile() {
		FileNoteSource source = new FileNoteSource("/a.wav", WesternChromatic.C2, new DefaultKeyboardTuning());
		NoteAudio before = source.getNotes().get(0);

		source.setSource("/b.wav");
		assertRoot(WesternChromatic.C2, source.getNotes());
		NoteAudioProvider after = (NoteAudioProvider) source.getNotes().get(0);
		Assert.assertNotSame(before, after);
		Assert.assertEquals("/b.wav", ((FileWaveDataProvider) after.getProvider()).getResourcePath());

		source.setSource("/b.wav");
		Assert.assertSame(after, source.getNotes().get(0));
	}

	/**
	 * The notes a filter source already built take the new root, and those of a source
	 * created over a tree are at the root it was created with.
	 */
	@Test(timeout = 30000)
	public void filterSourceNotesFollowTheRoot() throws IOException {
		folder.newFile("a.wav");
		TreeNoteSource source = new TreeNoteSource(
				new FileWaveDataProviderNode(folder.getRoot()), WesternChromatic.C1);
		assertRoot(WesternChromatic.C1, source.getNotes());

		source.setRoot(WesternChromatic.C3);
		assertRoot(WesternChromatic.C3, source.getNotes());
	}
}
