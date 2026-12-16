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

package org.almostrealism.io.archive;

import java.nio.file.Path;
import java.util.List;

/**
 * The result of extracting an {@link Archive} into a destination directory: the
 * fate of every examined entry, split into what was extracted, skipped and
 * rejected.
 *
 * <p>On {@link Outcome#COMPLETED} every entry was examined and placed, skipped or
 * rejected on its own merits. On {@link Outcome#ABORTED} an archive-level problem
 * (a limit, a destination I/O failure, or interruption) stopped the extraction:
 * the files it had placed were rolled back, so {@link #extracted()} is empty,
 * while {@link #skipped()} and {@link #rejected()} still describe what was examined
 * before the abort — including the entry at which it aborted — so a caller can show
 * why it stopped.</p>
 *
 * <p>The reasons are deliberately content-neutral: an {@link Archive} decides which
 * entries it {@link Archive.Extraction#accepts(ArchiveEntry) accepts} and whether a
 * streamed entry {@link Archive.Extraction#isValidContent(ArchiveEntry, Path) holds valid content},
 * so a specialization for a particular kind of archive reuses this vocabulary rather
 * than inventing its own.</p>
 *
 * @param destination the directory the archive was expanded into
 * @param outcome     whether the extraction completed or was aborted
 * @param extracted   entries placed as new files
 * @param skipped     entries not placed because they were an unaccepted format, OS
 *                    metadata, or already present by content
 * @param rejected    entries refused as unsafe or unusable, and on an abort the
 *                    entry that triggered it
 */
public record ArchiveReport(Path destination, Outcome outcome,
							List<Entry> extracted, List<Entry> skipped, List<Entry> rejected) {

	/** Whether the extraction ran to the end or was aborted and rolled back. */
	public enum Outcome {
		/** Every entry was examined; placed files remain in the destination. */
		COMPLETED,
		/** An archive-level problem rolled the extraction back; nothing was placed. */
		ABORTED
	}

	/** Why an entry was skipped or rejected, or why an extraction aborted. */
	public enum Reason {
		// skipped
		/** Not a format the extraction accepts. */
		UNSUPPORTED_FORMAT,
		/** An OS metadata entry ({@code __MACOSX}, {@code .DS_Store}, …). */
		METADATA,
		/** Content already in the destination or earlier in this archive. */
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
		/** A streamed entry whose bytes did not pass the extraction's content check. */
		INVALID_CONTENT,
		/** An entry that could not be inflated, is encrypted, or is inconsistent. */
		CORRUPT_ENTRY,
		// the entry at which an abort happened
		/** The archive declares or contains more entries than allowed. */
		ENTRY_LIMIT,
		/** A size limit (total or per entry) was crossed. */
		SIZE_LIMIT,
		/** An entry expanded beyond the allowed compression ratio. */
		RATIO_LIMIT,
		/** The destination could not be written, or the extraction was interrupted. */
		IO_FAILURE
	}

	/**
	 * One archive entry's fate.
	 *
	 * @param name       the entry's name as the archive spells it
	 * @param reason     why it was skipped or rejected, or {@code null} for an
	 *                   extracted entry
	 * @param file       the placed file for an extracted entry, the existing file
	 *                   for an already-present one, or {@code null} when not applicable
	 * @param identifier the entry's content identifier, or {@code null} when it
	 *                   was never computed
	 */
	public record Entry(String name, Reason reason, Path file, String identifier) { }
}
