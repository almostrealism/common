/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.music.notes;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.notes.NoteAudioProvider;
import org.almostrealism.audio.notes.NoteAudio;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.audio.tone.KeyboardTuning;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.music.pattern.PatternLayerManager;

import java.io.File;
import java.util.List;
import java.util.Objects;

/**
 * A {@link NoteAudioSource} backed by a single audio file.
 *
 * <p>Loads the file lazily on the first call to {@link #getNotes()}, creating a
 * {@link NoteAudioProvider} for the specified root key position.</p>
 *
 * @see NoteAudioSource
 */
public class FileNoteSource implements NoteAudioSource {
	/** The path to the source audio file. */
	private String source;

	/** The root key position for this audio source. */
	private KeyPosition<?> root;

	/** The keyboard tuning applied to the note provider. */
	private KeyboardTuning tuning;

	/** The lazily-initialized note provider. */
	private NoteAudioProvider note;

	/** Creates a {@code FileNoteSource} with a null source file. */
	public FileNoteSource() { this(null); }

	/**
	 * Creates a {@code FileNoteSource} for the given file with default root key {@code C1}.
	 *
	 * @param sourceFile path to the audio file
	 */
	public FileNoteSource(String sourceFile) {
		this(sourceFile, WesternChromatic.C1);
	}

	/**
	 * Creates a {@code FileNoteSource} for the given file and root key position.
	 *
	 * @param sourceFile path to the audio file
	 * @param root       the root key position
	 */
	public FileNoteSource(String sourceFile, KeyPosition<?> root) {
		this(sourceFile, root, null);
	}

	/**
	 * Creates a {@code FileNoteSource} for the given file, root key position and
	 * tuning, as a source added to a scene's category is made: every source of a
	 * category plays in the scene's tuning.
	 *
	 * @param sourceFile path to the audio file
	 * @param root       the root key position
	 * @param tuning     the keyboard tuning, or {@code null} for none yet
	 */
	public FileNoteSource(String sourceFile, KeyPosition<?> root, KeyboardTuning tuning) {
		this.source = sourceFile;
		this.root = root;
		this.tuning = tuning;
	}

	@Override
	public void setTuning(KeyboardTuning tuning) {
		this.tuning = tuning;
		if (note != null) {
			note.setTuning(tuning);
		}
	}

	@Override
	public String getOrigin() { return source; }

	public String getSource() { return source; }

	/**
	 * Sets the path of the audio file. If it changed, the note already created for the old
	 * file releases its cached audio and is created again for the new one when next asked
	 * for, and the note audio that patterns rendered from this source is discarded at their
	 * next render ({@link PatternLayerManager#invalidateCaches()}).
	 *
	 * @param source path to the audio file
	 */
	public void setSource(String source) {
		if (!Objects.equals(this.source, source)) {
			this.source = source;
			if (note != null) note.releaseCachedAudio();
			note = null;
			PatternLayerManager.invalidateCaches();
		}
	}

	public KeyPosition<?> getRoot() { return root; }

	/**
	 * Sets the root key position. A stored root is the name of a key, resolved by
	 * {@link KeyPosition#of(String)}. If it changed, the note already created takes the new
	 * root, and the note audio that patterns rendered from this source is discarded at their
	 * next render ({@link PatternLayerManager#invalidateCaches()}).
	 */
	@JsonDeserialize(using = KeyPositionDeserializer.Named.class)
	public void setRoot(KeyPosition<?> root) {
		if (!Objects.equals(this.root, root)) {
			this.root = root;
			if (note != null) note.setRoot(root);
			PatternLayerManager.invalidateCaches();
		}
	}

	/**
	 * Returns a singleton list containing the note provider for this file,
	 * creating it lazily if needed.
	 *
	 * @return list with the single note provider
	 */
	@Override
	public List<NoteAudio> getNotes() {
		if (note == null) {
			note = NoteAudioProvider.create(source, root);
			note.setTuning(tuning);
		}

		return List.of(note);
	}

	/**
	 * Forgets what was read of this source's file when the file is gone
	 * ({@link FileWaveDataProvider#forgetFile}). A provider keeps the header it read, so
	 * without this a source that was played before its file was deleted would still offer
	 * its note.
	 */
	@Override
	public void refresh() {
		if (source == null) return;

		File file = new File(source);
		if (!file.isFile()) FileWaveDataProvider.forgetFile(file);
	}

	/**
	 * Returns the note provider if it has been created, without creating it.
	 *
	 * @return a singleton list with the provider, or an empty list if not yet loaded
	 */
	@Override
	public List<NoteAudio> getLoadedNotes() {
		return note == null ? List.of() : List.of(note);
	}

	@Override
	public boolean checkResourceUsed(String canonicalPath) {
		return source != null && source.equals(canonicalPath);
	}
}
