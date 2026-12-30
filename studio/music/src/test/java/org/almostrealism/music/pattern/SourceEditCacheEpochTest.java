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

package org.almostrealism.music.pattern;

import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.notes.NoteAudio;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.music.notes.FileNoteSource;
import org.almostrealism.music.notes.NoteAudioChoice;
import org.almostrealism.music.notes.NoteAudioSource;
import org.almostrealism.music.notes.PatternNoteAudio;
import org.almostrealism.music.notes.TreeNoteSource;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tests that the edits of a choice's sources that move what a pattern's notes resolve to
 * ({@link NoteAudioChoice#addSource}, {@link NoteAudioChoice#replaceSource},
 * {@link NoteAudioChoice#removeSources}, {@link TreeNoteSource#refresh},
 * {@link PatternSystemManager#addChoice} and {@link PatternSystemManager#removeChoice}) advance the pattern note-audio cache epoch
 * themselves, since the cache is keyed by pattern elements, which those edits leave as
 * they are. Edits that change nothing leave the epoch alone.
 */
public class SourceEditCacheEpochTest extends TestSuiteBase {
	/** The folder of the libraries a filter source reads. */
	@Rule
	public final TemporaryFolder folder = new TemporaryFolder();

	/** Creates a source for a path that offers no notes and holds no audio, without reading a file. */
	private static NoteAudioSource source(String path) {
		return new FileNoteSource(path, WesternChromatic.C1) {
			@Override public List<PatternNoteAudio> getPatternNotes() { return List.of(); }

			@Override public List<NoteAudio> getLoadedNotes() { return List.of(); }
		};
	}

	/** Creates a choice holding the given sources, in order. */
	private static NoteAudioChoice choice(NoteAudioSource... sources) {
		NoteAudioChoice choice = new NoteAudioChoice("drums");
		choice.setSources(new ArrayList<>(List.of(sources)));
		return choice;
	}

	/**
	 * Runs an edit and returns whether it advanced the cache epoch.
	 *
	 * @param edit the edit
	 * @return whether the epoch changed
	 */
	private static boolean advancesEpoch(Runnable edit) {
		int before = PatternLayerManager.currentCacheEpoch();
		edit.run();
		return PatternLayerManager.currentCacheEpoch() != before;
	}

	/** Adding a source puts it last and advances the epoch. */
	@Test(timeout = 10000)
	public void addSourceAdvancesTheEpoch() {
		NoteAudioSource held = source("/a.wav");
		NoteAudioSource added = source("/b.wav");
		NoteAudioChoice choice = choice(held);

		Assert.assertTrue(advancesEpoch(() -> choice.addSource(added)));
		Assert.assertEquals(List.of(held, added), choice.getSources());
	}

	/** Refreshing a filter source, as after a change of its filter, advances the epoch. */
	@Test(timeout = 10000)
	public void refreshingAFilterSourceAdvancesTheEpoch() {
		Assert.assertTrue(advancesEpoch(new TreeNoteSource()::refresh));
	}

	/**
	 * A setting of a filter source that changes which notes it offers, or how they sound,
	 * advances the epoch when its value changes; setting the value it already has does not.
	 */
	@Test(timeout = 10000)
	public void filterSourceSettingsAdvanceTheEpochOnlyWhenTheyChange() {
		TreeNoteSource source = new TreeNoteSource();
		Map<String, Runnable> settings = Map.of(
				"root", () -> source.setRoot(WesternChromatic.C3),
				"tempo", () -> source.setBpm(120.0),
				"split", () -> source.setSplitDurationBeats(0.5),
				"forward", () -> source.setForwardPlayback(false),
				"reverse", () -> source.setReversePlayback(true),
				"synthesizer", () -> source.setUseSynthesizer(true));

		settings.forEach((name, set) -> {
			Assert.assertTrue(name + " changed", advancesEpoch(set));
			Assert.assertFalse(name + " did not change", advancesEpoch(set));
		});
	}

	/**
	 * Giving a filter source another folder, as opening another library does, advances the
	 * epoch; giving it a tree of the folder it already read does not.
	 */
	@Test(timeout = 10000)
	public void filterSourceTreeAdvancesTheEpochOnlyWhenItChanges() throws IOException {
		File first = folder.newFolder("first");
		File second = folder.newFolder("second");
		TreeNoteSource source = new TreeNoteSource();

		Assert.assertTrue(advancesEpoch(() -> source.setTree(new FileWaveDataProviderNode(first))));
		Assert.assertFalse(advancesEpoch(() -> source.setTree(new FileWaveDataProviderNode(first))));
		Assert.assertTrue(advancesEpoch(() -> source.setTree(new FileWaveDataProviderNode(second))));
	}

	/** Changing the root of a single-file source advances the epoch; setting the root it has does not. */
	@Test(timeout = 10000)
	public void fileSourceRootAdvancesTheEpochOnlyWhenItChanges() {
		FileNoteSource source = new FileNoteSource("/a.wav", WesternChromatic.C1);
		Runnable set = () -> source.setRoot(WesternChromatic.C3);

		Assert.assertTrue(advancesEpoch(set));
		Assert.assertFalse(advancesEpoch(set));
	}

	/** Changing the file of a single-file source advances the epoch; setting the file it has does not. */
	@Test(timeout = 10000)
	public void fileSourceFileAdvancesTheEpochOnlyWhenItChanges() {
		FileNoteSource source = new FileNoteSource("/a.wav", WesternChromatic.C1);
		Runnable set = () -> source.setSource("/b.wav");

		Assert.assertTrue(advancesEpoch(set));
		Assert.assertFalse(advancesEpoch(set));
	}

	/** Adding a choice puts it last and advances the epoch. */
	@Test(timeout = 10000)
	public void addChoiceAdvancesTheEpoch() {
		NoteAudioChoice held = choice(source("/a.wav"));
		NoteAudioChoice added = choice(source("/b.wav"));
		PatternSystemManager manager = new PatternSystemManager(
				new ArrayList<>(List.of(held)), new ArrayList<>());

		Assert.assertTrue(advancesEpoch(() -> manager.addChoice(added)));
		Assert.assertEquals(List.of(held, added), manager.getChoices());
	}

	/** Replacing a source advances the epoch; a replacement that changes nothing does not. */
	@Test(timeout = 10000)
	public void replaceSourceAdvancesTheEpochOnlyWhenItReplaces() {
		NoteAudioSource held = source("/a.wav");
		NoteAudioChoice choice = choice(held);

		Assert.assertFalse(advancesEpoch(() -> Assert.assertEquals(NoteAudioChoice.Replacement.ABSENT,
				choice.replaceSource(source("/absent.wav"), source("/b.wav")))));
		Assert.assertTrue(advancesEpoch(() -> Assert.assertEquals(NoteAudioChoice.Replacement.REPLACED,
				choice.replaceSource(held, source("/c.wav")))));
	}

	/** Removing sources advances the epoch; removing none of the choice's sources does not. */
	@Test(timeout = 10000)
	public void removeSourcesAdvancesTheEpochOnlyWhenItRemoves() {
		NoteAudioSource held = source("/a.wav");
		NoteAudioChoice choice = choice(held, source("/b.wav"));

		Assert.assertFalse(advancesEpoch(() -> choice.removeSources(List.of(source("/absent.wav")))));
		Assert.assertTrue(advancesEpoch(() -> choice.removeSources(List.of(held))));
	}

	/** Removing a choice advances the epoch; removing one the manager does not hold does not. */
	@Test(timeout = 10000)
	public void removeChoiceAdvancesTheEpochOnlyWhenItRemoves() {
		NoteAudioChoice held = choice(source("/a.wav"));
		PatternSystemManager manager = new PatternSystemManager(
				new ArrayList<>(List.of(held)), new ArrayList<>());

		Assert.assertFalse(advancesEpoch(() -> Assert.assertFalse(manager.removeChoice(choice(source("/b.wav"))))));
		Assert.assertTrue(advancesEpoch(() -> Assert.assertTrue(manager.removeChoice(held))));
	}
}
