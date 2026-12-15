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

import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.io.Console;
import org.almostrealism.io.archive.Archive;
import org.almostrealism.io.archive.ArchiveEntry;
import org.almostrealism.io.archive.ArchiveLimits;
import org.almostrealism.io.archive.ArchiveReport;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * A ZIP archive of samples (a sample pack) that can be imported into an
 * {@link AudioLibrary}. It is a specialization of the general-purpose
 * {@link Archive}: {@code Archive} owns the ZIP reading and the safe extraction
 * engine, and this type teaches that engine what a sample pack is — which entries
 * are audio the library reads, how a streamed file is validated as audio of its format, and how
 * content already in the library is recognised — then runs the audio-side commit
 * (indexing and analysis) once extraction has placed the files.
 *
 * <h2>What an import does</h2>
 * <p>{@link #importInto(AudioLibrary, Path)} expands the archive into a destination
 * directory inside the library, one entry at a time and streaming, so the archive
 * is never held in memory. It keeps the archive's own folder structure, places
 * every supported audio file in the library tree, indexes each by content and
 * queues it for analysis, and returns a {@link PackImportReport} describing what was
 * imported, skipped and rejected. The archive itself is never stored as a library
 * item, because a {@code .zip} is not a format the library reads.</p>
 *
 * <h2>Idempotence</h2>
 * <p>Every entry is identified by the MD5 of its bytes — the library's own
 * identifier — while it streams. Content already in the library, or earlier in this
 * archive, is skipped as {@link ArchiveReport.Reason#ALREADY_PRESENT} and no file is
 * written, so re-importing the same archive places nothing new.</p>
 *
 * <p>Origin recording (attaching the pack name and source to each analysed record)
 * is added in a later phase, once the sample-origin metadata model is available;
 * this type imports without it.</p>
 *
 * @see AudioLibrary
 * @see PackImportReport
 * @see Archive
 */
public class SamplePackArchive extends Archive {
	/**
	 * Creates an archive for the ZIP file at the given path. The file is not read
	 * until {@link #entries()} or an import is requested.
	 *
	 * @param archive a path to a ZIP file on disk; a caller that only has a stream
	 *                writes it to a temporary file first, because reading the
	 *                central directory needs random access
	 */
	public SamplePackArchive(Path archive) {
		super(archive);
	}

	/**
	 * Returns the pack name: the archive's file name without a trailing
	 * {@code .zip} extension.
	 *
	 * @return the pack name
	 */
	public String getPackName() {
		return getName();
	}

	/**
	 * Imports the archive into the library under the default limits and with no
	 * source description.
	 *
	 * @param library     the library to import into
	 * @param destination the destination directory; a relative path is resolved
	 *                    against the library root, an absolute path is used as given
	 * @return the import report
	 * @throws IOException if the archive cannot be opened or the destination cannot
	 *                     be created
	 */
	public PackImportReport importInto(AudioLibrary library, Path destination) throws IOException {
		return importInto(library, destination, ArchiveLimits.DEFAULT);
	}

	/**
	 * Imports the archive into the library under caller-set limits and with no
	 * source description.
	 *
	 * @param library     the library to import into
	 * @param destination the destination directory; a relative path is resolved
	 *                    against the library root, an absolute path is used as given.
	 *                    The resolved path is normalized so {@code ..} segments cannot
	 *                    direct directory creation outside the library root
	 * @param limits      the safety bounds to enforce
	 * @return the import report
	 * @throws IOException              if the archive cannot be opened or the
	 *                                  destination cannot be created
	 * @throws IllegalArgumentException if the destination resolves outside the
	 *                                  library root
	 */
	public PackImportReport importInto(AudioLibrary library, Path destination,
									   ArchiveLimits limits) throws IOException {
		Path libraryRoot = Paths.get(library.getRoot().getResourcePath());
		Path resolved = (destination.isAbsolute() ? destination : libraryRoot.resolve(destination)).normalize();
		Path confined = confineToRoot(resolved, libraryRoot);

		PackImport extraction = new PackImport(this, library, confined, libraryRoot, limits);
		ArchiveReport report = extraction.run();
		return new PackImportReport(getPackName(), report, extraction.commit(report));
	}

	@Override
	public Console console() {
		return CellFeatures.console;
	}

	/**
	 * Verifies that the resolved destination's nearest existing ancestor lies inside
	 * the library root, before any directory is created, and returns the destination
	 * rebuilt on that ancestor's real path. Checking the real path defeats a
	 * {@code ..} or a link that would otherwise let directory creation escape the root.
	 *
	 * <p>Rebuilding on the real path is what lets a library whose root is reached
	 * through a symbolic link — a platform alias such as a temporary directory under a
	 * linked system folder, or a user's linked music folder — be imported into at all:
	 * the general extraction engine refuses any destination that crosses a symbolic
	 * link, and the returned path crosses none among its existing components. The
	 * components that do not yet exist are appended unchanged.</p>
	 *
	 * @param resolved    the normalized destination
	 * @param libraryRoot the library root
	 * @return the destination expressed on the real path of its nearest existing ancestor
	 * @throws IOException              if a real path cannot be read
	 * @throws IllegalArgumentException if the destination is outside the library
	 */
	private static Path confineToRoot(Path resolved, Path libraryRoot) throws IOException {
		Path libReal = libraryRoot.toRealPath();
		Path ancestor = resolved;
		while (ancestor != null && !Files.exists(ancestor)) {
			ancestor = ancestor.getParent();
		}
		Path ancestorReal = ancestor == null ? null : ancestor.toRealPath();
		if (ancestorReal == null || !ancestorReal.startsWith(libReal)) {
			throw new IllegalArgumentException(
					"Destination " + resolved + " is outside library root " + libraryRoot);
		}
		return ancestorReal.resolve(ancestor.relativize(resolved));
	}

	/**
	 * The sample-pack specialization of {@link Archive.Extraction}. It teaches the
	 * general extraction engine what a sample pack is — the formats it accepts, how a
	 * streamed file is validated and how library content is recognised — and holds
	 * the library the import deduplicates against and commits to.
	 */
	private static final class PackImport extends Archive.Extraction {
		/** The library this import writes into. */
		private final AudioLibrary library;

		/** The library root, used to confine dedup hits to files inside it. */
		private final Path libraryRoot;

		/**
		 * Creates a sample-pack import operation.
		 *
		 * @param archive     the sample-pack archive
		 * @param library     the library to import into
		 * @param destination the resolved destination directory
		 * @param libraryRoot the library root
		 * @param limits      the safety bounds
		 */
		private PackImport(SamplePackArchive archive, AudioLibrary library,
						   Path destination, Path libraryRoot, ArchiveLimits limits) {
			super(archive, destination, limits);
			this.library = library;
			this.libraryRoot = libraryRoot;
		}

		@Override
		protected boolean accepts(ArchiveEntry entry) {
			return FileWaveDataProviderNode.isSupported(entry.fileName());
		}

		/**
		 * Validates the staged bytes with the decoder the entry's extension selects
		 * (the staged file itself has a staging name), reading the whole payload
		 * through {@link AudioFileType#validateAs(File)} rather than only the
		 * header. The content is valid when the file would decode and its header
		 * reports a positive sample rate — the {@link FileWaveDataProvider#isReadable()}
		 * rule — so a member named with a supported extension but holding other
		 * bytes, or holding a valid header over a truncated or damaged payload, is
		 * rejected here instead of failing later during analysis. The check goes to
		 * the decoder directly and stages nothing, so nothing is cached against the
		 * temporary path.
		 */
		@Override
		protected boolean isValidContent(ArchiveEntry entry, Path staged) {
			AudioFileType type = AudioFileType.forFileName(entry.fileName());
			if (type == null) return false;

			try {
				return type.validateAs(staged.toFile()).getSampleRate() > 0;
			} catch (IOException e) {
				return false;
			}
		}

		@Override
		protected void invalidate(Path target) {
			FileWaveDataProvider.forget(target.toString());
		}

		@Override
		protected void begin() {
			library.indexFiles();
		}

		/**
		 * Resolves a content identifier to a library file already holding it. The
		 * library index is built from {@link FileWaveDataProvider}'s path-keyed
		 * identifier cache, which a file rewritten in place since it was cached
		 * leaves stale, so an indexed hit is re-hashed from its current bytes (and
		 * re-indexed under them) before it is trusted. The library tree canonicalizes
		 * links, so an index entry can name a file outside the library root; such a
		 * file is never trusted as a dedup hit, and the entry is placed inside the
		 * library instead.
		 *
		 * @param identity the content identifier
		 * @return the library file, or {@code null}
		 */
		@Override
		protected Path locateExisting(String identity) {
			File indexed = library.indexedFileFor(identity);
			if (indexed != null && indexed.isFile() && isWithinLibrary(indexed.toPath())) {
				FileWaveDataProvider.forget(indexed.toString());
				if (identity.equals(library.indexFile(indexed))) return indexed.toPath();
			}
			return null;
		}

		/**
		 * Returns whether a file's real path, following any links, lies inside the
		 * library root. A file whose real path cannot be read is treated as outside.
		 *
		 * @param file the file to check
		 * @return true if the file resolves to a location inside the library root
		 */
		private boolean isWithinLibrary(Path file) {
			try {
				return file.toRealPath().startsWith(libraryRoot.toRealPath());
			} catch (IOException e) {
				return false;
			}
		}

		/**
		 * Commits a completed extraction: indexes each placed file by content and
		 * submits every imported and already-present sample for analysis, recovering
		 * an analysis failure so the returned promise still completes.
		 *
		 * <p>By the time this runs the pack has been extracted safely into the library
		 * tree, so it is best-effort and never throws: a failure to index or to submit
		 * analysis for one file is logged and skipped, because the file is in place and
		 * a later {@link AudioLibrary#refresh()} indexes and analyses it anyway. On an
		 * aborted extraction nothing was placed, so there is nothing to commit and the
		 * promise completes immediately.</p>
		 *
		 * @param report the extraction report
		 * @return a promise that completes once the imported samples have been analysed
		 */
		private CompletableFuture<Void> commit(ArchiveReport report) {
			if (report.outcome() != ArchiveReport.Outcome.COMPLETED) {
				return CompletableFuture.completedFuture(null);
			}

			for (ArchiveReport.Entry entry : report.extracted()) {
				try {
					String libraryId = library.indexFile(entry.file().toFile());
					if (libraryId != null && !libraryId.equals(entry.identifier())) {
						archive.warn("Indexed identifier " + libraryId + " for " + entry.file()
								+ " differs from streamed digest " + entry.identifier());
					}
				} catch (RuntimeException e) {
					archive.warn("Could not index " + entry.file() + "; a later refresh will index it", e);
				}
			}

			Set<Path> analysisTargets = new LinkedHashSet<>();
			for (ArchiveReport.Entry entry : report.extracted()) analysisTargets.add(entry.file());
			for (ArchiveReport.Entry entry : report.skipped()) {
				if (entry.reason() == ArchiveReport.Reason.ALREADY_PRESENT && entry.file() != null) {
					analysisTargets.add(entry.file());
				}
			}

			List<CompletableFuture<Void>> chains = new ArrayList<>();
			for (Path target : analysisTargets) {
				try {
					chains.add(library.getDetailsForFile(target.toString(), false)
							.handle((details, error) -> {
								if (error != null) archive.warn("Analysis failed for " + target, error);
								return (Void) null;
							}));
				} catch (RuntimeException e) {
					archive.warn("Could not submit analysis for " + target + "; a later refresh will analyse it", e);
				}
			}

			return CompletableFuture.allOf(chains.toArray(new CompletableFuture[0]));
		}
	}
}
