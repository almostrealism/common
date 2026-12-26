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

import org.almostrealism.io.archive.ArchiveReport;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * The result of importing a {@link SamplePackArchive} into an audio library. It is
 * the general {@link ArchiveReport} of the extraction, enriched with the two things
 * that are specific to a sample-pack import: the pack name recorded for it, and a
 * promise that completes once the imported samples have been analysed.
 *
 * <p>The extraction's own vocabulary carries over unchanged: on
 * {@link ArchiveReport.Outcome#COMPLETED} every entry was examined and placed,
 * skipped or rejected on its own merits; on {@link ArchiveReport.Outcome#ABORTED}
 * an archive-level problem rolled the placed files back, so {@link #imported()} is
 * empty while {@link #skipped()} and {@link #rejected()} still describe what was
 * examined. An entry rejected as {@link ArchiveReport.Reason#INVALID_CONTENT} is one
 * whose bytes are not readable audio of the format its extension names.</p>
 *
 * <p>An imported or already-present entry whose origin could not be recorded is
 * listed in {@link #unrecorded()}: its file is in the library, but it was not queued
 * for analysis and its import should be treated as failed, so the caller can keep the
 * archive and import it again to record the origin.</p>
 *
 * @param packName   the pack name recorded for this import
 * @param archive    the general extraction report: the fate of every examined entry
 * @param unrecorded the imported and already-present entries whose origin could not be
 *                   recorded; empty when every origin was recorded or none was asked for
 * @param analysis   completes once every imported and already-present sample whose
 *                   origin was recorded has been analysed; never {@code null}
 */
public record PackImportReport(String packName, ArchiveReport archive,
							   List<ArchiveReport.Entry> unrecorded,
							   CompletableFuture<Void> analysis) {

	/**
	 * Creates a report, copying the unrecorded entries.
	 */
	public PackImportReport {
		unrecorded = unrecorded == null ? List.of() : List.copyOf(unrecorded);
	}

	/**
	 * Creates a report in which every requested origin was recorded.
	 *
	 * @param packName the pack name recorded for this import
	 * @param archive  the general extraction report
	 * @param analysis completes once the imported samples have been analysed
	 */
	public PackImportReport(String packName, ArchiveReport archive, CompletableFuture<Void> analysis) {
		this(packName, archive, List.of(), analysis);
	}

	/**
	 * Returns whether every imported and already-present entry had its origin recorded,
	 * as asked for. An import with failures here should be reported as failed.
	 *
	 * @return {@code true} if no entry is {@link #unrecorded()}
	 */
	public boolean originsRecorded() {
		return unrecorded.isEmpty();
	}

	/**
	 * Returns the directory the archive was expanded into.
	 *
	 * @return the destination
	 */
	public Path destination() {
		return archive.destination();
	}

	/**
	 * Returns whether the import completed or was aborted and rolled back.
	 *
	 * @return the outcome
	 */
	public ArchiveReport.Outcome outcome() {
		return archive.outcome();
	}

	/**
	 * Returns the entries placed as new library files.
	 *
	 * @return the imported entries
	 */
	public List<ArchiveReport.Entry> imported() {
		return archive.extracted();
	}

	/**
	 * Returns the entries not placed because they were unsupported, OS metadata, or
	 * already present by content.
	 *
	 * @return the skipped entries
	 */
	public List<ArchiveReport.Entry> skipped() {
		return archive.skipped();
	}

	/**
	 * Returns how many entries were skipped for the given reason, for example how many
	 * were already present by content.
	 *
	 * @param reason the reason an entry was skipped
	 * @return the number of {@link #skipped()} entries with that reason
	 */
	public long skippedCount(ArchiveReport.Reason reason) {
		return skipped().stream().filter(entry -> entry.reason() == reason).count();
	}

	/**
	 * Returns the entries refused as unsafe or unusable, and on an abort the entry
	 * that triggered it.
	 *
	 * @return the rejected entries
	 */
	public List<ArchiveReport.Entry> rejected() {
		return archive.rejected();
	}
}
