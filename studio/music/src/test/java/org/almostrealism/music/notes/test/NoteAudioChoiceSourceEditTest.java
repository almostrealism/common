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

import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.notes.NoteAudio;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.music.notes.FileNoteSource;
import org.almostrealism.music.notes.NoteAudioChoice;
import org.almostrealism.music.notes.NoteAudioSource;
import org.almostrealism.music.notes.PatternNoteAudio;
import org.almostrealism.music.notes.SimplePatternNote;
import org.almostrealism.music.pattern.PatternSystemManager;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests {@link NoteAudioChoice#replaceSource}, {@link NoteAudioChoice#removeSources} and
 * {@link NoteAudioChoice#releaseCachedAudio}: the choice that drops a source keeps the rest
 * of its list as it was and releases the dropped source's cached audio. Also tests which
 * notes a choice offers from its sources ({@link NoteAudioChoice#getValidPatternNotes}).
 */
public class NoteAudioChoiceSourceEditTest extends TestSuiteBase implements AudioTestFeatures {

	/**
	 * A single-file source whose loaded note counts the times its cached audio is released.
	 */
	private static final class CountingSource extends FileNoteSource {
		/** The number of times the note's cached audio was released. */
		private final AtomicInteger released = new AtomicInteger();

		/** The note this source reports as loaded. */
		private final NoteAudio note = (NoteAudio) Proxy.newProxyInstance(NoteAudio.class.getClassLoader(),
				new Class<?>[] { NoteAudio.class }, (proxy, method, args) -> {
					if ("releaseCachedAudio".equals(method.getName())) released.incrementAndGet();
					return null;
				});

		/** The pattern notes this source offers. */
		private final List<PatternNoteAudio> patternNotes;

		/** Creates a source for the file at a path, offering one valid pattern note. */
		CountingSource(String path) { this(path, note(true)); }

		/** Creates a source for the file at a path, offering the given pattern notes. */
		CountingSource(String path, PatternNoteAudio... patternNotes) {
			super(path, WesternChromatic.C1);
			this.patternNotes = List.of(patternNotes);
		}

		/** Returns the counting note. */
		@Override public List<NoteAudio> getLoadedNotes() { return List.of(note); }

		/** Returns the pattern notes given at construction, without reading the file. */
		@Override public List<PatternNoteAudio> getPatternNotes() { return patternNotes; }
	}

	/** Creates a choice holding the given sources, in order. */
	private static NoteAudioChoice choice(NoteAudioSource... sources) {
		NoteAudioChoice choice = new NoteAudioChoice("drums");
		choice.setSources(List.of(sources));
		return choice;
	}

	/** Replacing a source puts the new one in its position and releases only the one taken out. */
	@Test(timeout = 10000)
	public void replaceSourceKeepsThePositionAndReleasesTheOldSource() {
		CountingSource first = new CountingSource("/a.wav");
		CountingSource middle = new CountingSource("/b.wav");
		CountingSource last = new CountingSource("/c.wav");
		CountingSource replacement = new CountingSource("/d.wav");
		NoteAudioChoice choice = choice(first, middle, last);

		Assert.assertEquals(NoteAudioChoice.Replacement.REPLACED, choice.replaceSource(middle, replacement));
		Assert.assertEquals(List.of(first, replacement, last), choice.getSources());
		Assert.assertEquals(1, middle.released.get());
		Assert.assertEquals(0, first.released.get() + last.released.get() + replacement.released.get());
	}

	/** A source that is not in the choice is not replaced, and nothing is released. */
	@Test(timeout = 10000)
	public void replaceSourceIgnoresASourceNotInTheChoice() {
		CountingSource held = new CountingSource("/a.wav");
		CountingSource absent = new CountingSource("/b.wav");
		NoteAudioChoice choice = choice(held);

		Assert.assertEquals(NoteAudioChoice.Replacement.ABSENT, choice.replaceSource(absent, new CountingSource("/c.wav")));
		Assert.assertEquals(List.of(held), choice.getSources());
		Assert.assertEquals(0, held.released.get() + absent.released.get());
	}

	/**
	 * A source that offers a different number of valid pattern notes than the one it would
	 * replace (one that cannot be played, or one that offers more) is refused: putting it in
	 * would move what every other note's selection resolves to. Nothing changes and nothing
	 * is released.
	 */
	@Test(timeout = 10000)
	public void replaceSourceRefusesASourceOfferingADifferentNumberOfNotes() {
		CountingSource first = new CountingSource("/a.wav");
		CountingSource middle = new CountingSource("/b.wav");
		CountingSource last = new CountingSource("/c.wav");
		NoteAudioChoice choice = choice(first, middle, last);
		List<PatternNoteAudio> offered = choice.getValidPatternNotes();

		Assert.assertEquals(NoteAudioChoice.Replacement.REFUSED,
				choice.replaceSource(middle, new CountingSource("/unplayable.wav", note(false))));
		Assert.assertEquals(NoteAudioChoice.Replacement.REFUSED,
				choice.replaceSource(middle, new CountingSource("/empty.wav", new PatternNoteAudio[0])));
		Assert.assertEquals(NoteAudioChoice.Replacement.REFUSED,
				choice.replaceSource(middle, new CountingSource("/two.wav", note(true), note(true))));

		Assert.assertEquals(List.of(first, middle, last), choice.getSources());
		Assert.assertEquals(offered, choice.getValidPatternNotes());
		Assert.assertEquals(0, first.released.get() + middle.released.get() + last.released.get());
	}

	/**
	 * A source whose file was deleted after it was read is refused, although the header it
	 * read is still known, so a deleted file never takes the place of a sound that plays.
	 */
	@Test(timeout = 60000)
	public void replaceSourceRefusesAFileDeletedSinceItWasRead() throws IOException {
		File file = File.createTempFile("deleted-replacement", ".wav");
		try {
			Files.copy(new File(getNamedTestWavPath("SourceEditReplacement.wav", 450, 1.0, true)).toPath(),
					file.toPath(), StandardCopyOption.REPLACE_EXISTING);
			CountingSource held = new CountingSource("/a.wav");
			NoteAudioChoice choice = choice(held);
			FileNoteSource deleted = new FileNoteSource(file.getPath(), WesternChromatic.C1);
			Assert.assertEquals("the file was read", 1, deleted.getValidPatternNotes().size());

			Files.delete(file.toPath());
			Assert.assertEquals(NoteAudioChoice.Replacement.REFUSED, choice.replaceSource(held, deleted));
			Assert.assertEquals(List.of(held), choice.getSources());
			Assert.assertEquals(0, held.released.get());
		} finally {
			Files.deleteIfExists(file.toPath());
		}
	}

	/** Removing sources releases each one removed, and only those. */
	@Test(timeout = 10000)
	public void removeSourcesReleasesTheRemovedSources() {
		CountingSource first = new CountingSource("/a.wav");
		CountingSource middle = new CountingSource("/b.wav");
		CountingSource last = new CountingSource("/c.wav");
		CountingSource absent = new CountingSource("/d.wav");
		NoteAudioChoice choice = choice(first, middle, last);

		choice.removeSources(List.of(first, last, absent));
		Assert.assertEquals(List.of(middle), choice.getSources());
		Assert.assertEquals(1, first.released.get());
		Assert.assertEquals(1, last.released.get());
		Assert.assertEquals(0, middle.released.get() + absent.released.get());
	}

	/**
	 * A source gives only the notes that can be played, and a choice offers those of its
	 * sources in source order, so a source with none adds nothing.
	 */
	@Test(timeout = 10000)
	public void onlyValidPatternNotesAreOfferedInSourceOrder() {
		PatternNoteAudio first = note(true);
		PatternNoteAudio broken = note(false);
		PatternNoteAudio second = note(true);
		PatternNoteAudio last = note(true);
		NoteAudioSource mixed = offering(first, broken, second);
		NoteAudioSource unplayable = offering(broken);
		NoteAudioSource empty = offering();
		NoteAudioSource playable = offering(last);

		Assert.assertEquals(List.of(first, second), mixed.getValidPatternNotes());
		Assert.assertEquals(List.of(), unplayable.getValidPatternNotes());
		Assert.assertEquals(List.of(), empty.getValidPatternNotes());
		Assert.assertEquals(List.of(first, second, last),
				choice(mixed, unplayable, empty, playable).getValidPatternNotes());
	}

	/** Creates a pattern note that is valid or not. */
	private static PatternNoteAudio note(boolean valid) {
		return new SimplePatternNote(null) {
			@Override public boolean isValid() { return valid; }
		};
	}

	/** Creates a source that gives the given pattern notes. */
	private static NoteAudioSource offering(PatternNoteAudio... notes) {
		return new FileNoteSource("/notes.wav", WesternChromatic.C1) {
			@Override public List<PatternNoteAudio> getPatternNotes() { return List.of(notes); }
		};
	}

	/** Releasing a whole choice releases every source once and keeps them all in it. */
	@Test(timeout = 10000)
	public void releaseCachedAudioReleasesEverySource() {
		CountingSource first = new CountingSource("/a.wav");
		CountingSource last = new CountingSource("/b.wav");
		NoteAudioChoice choice = choice(first, last);

		choice.releaseCachedAudio();
		Assert.assertEquals(List.of(first, last), choice.getSources());
		Assert.assertEquals(1, first.released.get());
		Assert.assertEquals(1, last.released.get());
	}

	/**
	 * Removing a choice from the pattern manager that holds it releases each of its sources
	 * once; a choice the manager does not hold is left alone.
	 */
	@Test(timeout = 10000)
	public void removeChoiceReleasesTheRemovedChoice() {
		CountingSource removedSource = new CountingSource("/a.wav");
		CountingSource keptSource = new CountingSource("/b.wav");
		CountingSource absentSource = new CountingSource("/c.wav");
		NoteAudioChoice removed = choice(removedSource);
		NoteAudioChoice kept = choice(keptSource);
		PatternSystemManager manager = new PatternSystemManager(
				new ArrayList<>(List.of(removed, kept)), new ArrayList<>());

		Assert.assertTrue(manager.removeChoice(removed));
		Assert.assertFalse(manager.removeChoice(choice(absentSource)));
		Assert.assertEquals(List.of(kept), manager.getChoices());
		Assert.assertEquals(1, removedSource.released.get());
		Assert.assertEquals(0, keptSource.released.get() + absentSource.released.get());
	}

	/**
	 * A choice uses a path when one of its sources does, and asking a copy of its sources
	 * gives the same answer as asking the choice.
	 */
	@Test(timeout = 10000)
	public void aPathIsUsedWhenOneOfTheSourcesUsesIt() {
		NoteAudioChoice choice = choice(new CountingSource("/a.wav"), new CountingSource("/b.wav"));
		List<NoteAudioSource> copy = List.copyOf(choice.getSources());

		Assert.assertTrue(choice.checkResourceUsed("/b.wav"));
		Assert.assertTrue(NoteAudioSource.checkResourceUsed(copy, "/b.wav"));
		Assert.assertFalse(choice.checkResourceUsed("/c.wav"));
		Assert.assertFalse(NoteAudioSource.checkResourceUsed(copy, "/c.wav"));
		Assert.assertFalse(NoteAudioSource.checkResourceUsed(List.of(), "/a.wav"));
	}
}
