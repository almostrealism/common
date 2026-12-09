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

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * The result of importing a {@link SamplePackArchive} into an audio library: the
 * fate of every examined entry, split into what was imported, skipped and
 * rejected, plus a promise that completes once the imported samples have been
 * analysed.
 *
 * <p>On {@link Outcome#COMPLETED} every entry was examined and placed, skipped or
 * rejected on its own merits. On {@link Outcome#ABORTED} an archive-level problem
 * (a limit, a destination I/O failure, or interruption) stopped the import: the
 * files it had placed were rolled back, so {@link #imported()} is empty, while
 * {@link #skipped()} and {@link #rejected()} still describe what was examined
 * before the abort — including the entry at which it aborted — so a caller can
 * show why it stopped.</p>
 *
 * @param packName    the pack name recorded for this import
 * @param destination the directory the archive was expanded into
 * @param outcome     whether the import completed or was aborted
 * @param imported    entries placed as new library files
 * @param skipped     entries not placed because they were unsupported, OS
 *                    metadata, or already present by content
 * @param rejected    entries refused as unsafe or unusable, and on an abort the
 *                    entry that triggered it
 * @param analysis    completes once every imported and already-present sample has
 *                    been analysed; never {@code null}
 */
public record PackImportReport(String packName, Path destination, Outcome outcome,
							   List<Entry> imported, List<Entry> skipped, List<Entry> rejected,
							   CompletableFuture<Void> analysis) {

	/** Whether the import ran to the end or was aborted and rolled back. */
	public enum Outcome {
		/** Every entry was examined; placed files remain in the library. */
		COMPLETED,
		/** An archive-level problem rolled the import back; nothing was placed. */
		ABORTED
	}

	/** Why an entry was skipped or rejected, or why an import aborted. */
	public enum Reason {
		// skipped
		/** Not a format the library reads (not a {@code .wav}). */
		UNSUPPORTED_FORMAT,
		/** An OS metadata entry ({@code __MACOSX}, {@code .DS_Store}, …). */
		METADATA,
		/** Content already in the library or earlier in this archive. */
		ALREADY_PRESENT,
		// rejected
		/** A path that escapes the destination, or a NUL in the name. */
		UNSAFE_PATH,
		/** An absolute path (leading slash, drive prefix, or UNC prefix). */
		ABSOLUTE_PATH,
		/** A symbolic-link entry; links are never followed or written. */
		SYMLINK,
		/** Two entries share a name, so neither can be read unambiguously. */
		DUPLICATE_ENTRY,
		/** A different file already sits at the entry's destination path. */
		PATH_CONFLICT,
		/** A {@code .wav} entry whose bytes are not a readable WAV. */
		UNREADABLE_AUDIO,
		/** An entry that could not be inflated, is encrypted, or is inconsistent. */
		CORRUPT_ENTRY,
		// the entry at which an abort happened
		/** The archive declares or contains more entries than allowed. */
		ENTRY_LIMIT,
		/** A size limit (total or per entry) was crossed. */
		SIZE_LIMIT,
		/** An entry expanded beyond the allowed compression ratio. */
		RATIO_LIMIT,
		/** The destination could not be written, or the import was interrupted. */
		IO_FAILURE
	}

	/**
	 * One archive entry's fate.
	 *
	 * @param name       the entry's name as the archive spells it
	 * @param reason     why it was skipped or rejected, or {@code null} for an
	 *                   imported entry
	 * @param file       the library file: the newly placed file for an imported
	 *                   entry, the existing file for an already-present one, or
	 *                   {@code null} when not applicable
	 * @param identifier the entry's content identifier, or {@code null} when it
	 *                   was never computed
	 */
	public record Entry(String name, Reason reason, Path file, String identifier) { }
}
