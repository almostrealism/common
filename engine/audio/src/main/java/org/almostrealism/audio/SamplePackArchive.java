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
import org.almostrealism.audio.PackImportReport.Entry;
import org.almostrealism.audio.PackImportReport.Outcome;
import org.almostrealism.audio.PackImportReport.Reason;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.apache.commons.codec.binary.Hex;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * A ZIP archive of samples (a sample pack) that can be imported into an
 * {@link AudioLibrary}. The archive is the subject of the operation: its entries,
 * their paths, their declared sizes and their safety all belong to the archive,
 * so importing lives here rather than on the library (which is also at its source
 * length limit and needs nothing from the archive beyond its public API).
 *
 * <h2>What an import does</h2>
 * <p>{@link #importInto(AudioLibrary, Path)} expands the archive into a
 * destination directory inside the library, one entry at a time and streaming, so
 * the archive is never held in memory. It keeps the archive's own folder
 * structure, places every supported audio file in the library tree, indexes each
 * by content and queues it for analysis, and returns a {@link PackImportReport}
 * describing what was imported, skipped and rejected. The archive itself is never
 * stored as a library item.</p>
 *
 * <h2>Safety</h2>
 * <p>Each entry's path is checked for zip-slip, absolute names and pre-existing
 * symlinks ({@link ArchiveEntry#resolveWithin(Path)} and the placement check
 * here); symbolic-link entries, encrypted entries and duplicate names are
 * rejected from the central directory ({@link #entries()}); and the expanded size,
 * entry count and compression ratio are bounded by {@link ArchiveLimits}. An
 * entry-level problem rejects that entry and the import continues; an
 * archive-level problem rolls the whole import back.</p>
 *
 * <h2>Idempotence</h2>
 * <p>Every entry is identified by the MD5 of its bytes — the library's own
 * identifier — while it streams. Content already in the library, or earlier in
 * this archive, is skipped as {@link Reason#ALREADY_PRESENT} and no file is
 * written, so re-importing the same archive places nothing new.</p>
 *
 * <p>Origin recording (attaching the pack name and source to each analysed
 * record) is added in a later phase, once the sample-origin metadata model is
 * available; this type imports without it.</p>
 *
 * @see AudioLibrary
 * @see PackImportReport
 * @see ArchiveLimits
 */
public class SamplePackArchive implements ConsoleFeatures {
	/** Signature of a central-directory file header. */
	private static final long CENTRAL_HEADER = 0x02014b50L;

	/** Signature of the end-of-central-directory record. */
	private static final long END_OF_CENTRAL_DIRECTORY = 0x06054b50L;

	/** Signature of the ZIP64 end-of-central-directory locator. */
	private static final long ZIP64_LOCATOR = 0x07064b50L;

	/** Signature of the ZIP64 end-of-central-directory record. */
	private static final long ZIP64_END_OF_CENTRAL_DIRECTORY = 0x06064b50L;

	/** Largest region scanned backwards for the end-of-central-directory: 64 KiB plus the record. */
	private static final int MAX_EOCD_SCAN = (64 * 1024) + 22;

	/** The buffer size used while streaming an entry to staging. */
	private static final int STREAM_BUFFER = 64 * 1024;

	/** The written-byte threshold past which the compression ratio is enforced. */
	private static final long RATIO_CHECK_FLOOR = 1L << 20;

	/** How old a leftover staging directory must be before a later import removes it. */
	private static final long STALE_STAGING_MILLIS = 24L * 60 * 60 * 1000;

	/** The name prefix of an import's staging directory. */
	static final String STAGING_PREFIX = ".pack-import-";

	/**
	 * The file an import writes into its staging directory to mark it as owned by
	 * the importer. Stale-staging cleanup removes only directories carrying it, so
	 * an unrelated directory that merely shares {@link #STAGING_PREFIX} is never deleted.
	 */
	static final String STAGING_MARKER = ".pack-import-owner";

	/** The charset used for entry names without the UTF-8 general-purpose flag. */
	private static final Charset IBM437 = Charset.forName("IBM437");

	/** The ZIP file on disk. */
	private final Path archive;

	/**
	 * Creates an archive for the ZIP file at the given path. The file is not read
	 * until {@link #entries()} or an import is requested.
	 *
	 * @param archive a path to a ZIP file on disk; a caller that only has a stream
	 *                writes it to a temporary file first, because reading the
	 *                central directory needs random access
	 */
	public SamplePackArchive(Path archive) {
		this.archive = archive;
	}

	/**
	 * Returns the pack name: the archive's file name without a trailing
	 * {@code .zip} extension.
	 *
	 * @return the pack name
	 */
	public String getPackName() {
		String fileName = archive.getFileName().toString();
		if (fileName.toLowerCase().endsWith(".zip")) {
			return fileName.substring(0, fileName.length() - 4);
		}
		return fileName;
	}

	/**
	 * Reads the archive's central directory and returns one {@link ArchiveEntry}
	 * per record, in central-directory order. This reads only the central
	 * directory — never entry data — so symbolic-link entries (recognised from the
	 * unix mode in the external attributes), encrypted entries and the entry count
	 * are known before any entry is inflated.
	 *
	 * @return the archive's entries
	 * @throws IOException if the file is not a ZIP, its central directory is
	 *                     malformed, or an entry name cannot be decoded
	 */
	public List<ArchiveEntry> entries() throws IOException {
		try (RandomAccessFile file = new RandomAccessFile(archive.toFile(), "r")) {
			return readCentralDirectory(file);
		}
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
		return new PackImport(library, resolved, libraryRoot, limits).run();
	}

	@Override
	public Console console() {
		return CellFeatures.console;
	}

	/**
	 * Reads the central directory out of an open archive file. The
	 * end-of-central-directory record is found by scanning backwards for its
	 * signature and accepting only a candidate whose declared comment length
	 * reaches exactly the end of the file, so a copy of the signature embedded
	 * in a real record's comment does not select a fake, empty catalogue.
	 *
	 * @param file the archive, opened read-only
	 * @return the entries, in central-directory order
	 * @throws IOException if the structure is malformed or a name cannot be decoded
	 */
	private List<ArchiveEntry> readCentralDirectory(RandomAccessFile file) throws IOException {
		long length = file.length();
		int scan = (int) Math.min(length, MAX_EOCD_SCAN);
		byte[] tail = new byte[scan];
		file.seek(length - scan);
		file.readFully(tail);
		ByteBuffer tb = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);

		int eocd = -1;
		for (int i = scan - 22; i >= 0; i--) {
			if ((tb.getInt(i) & 0xFFFFFFFFL) != END_OF_CENTRAL_DIRECTORY) continue;

			int commentLength = tb.getShort(i + 20) & 0xFFFF;
			if (i + 22 + commentLength == scan) {
				eocd = i;
				break;
			}
		}
		if (eocd < 0) {
			throw new IOException("Not a ZIP archive (no end-of-central-directory record): " + archive);
		}

		long totalEntries = tb.getShort(eocd + 10) & 0xFFFF;
		long centralSize = tb.getInt(eocd + 12) & 0xFFFFFFFFL;
		long centralOffset = tb.getInt(eocd + 16) & 0xFFFFFFFFL;

		if (centralOffset == 0xFFFFFFFFL || totalEntries == 0xFFFF || centralSize == 0xFFFFFFFFL) {
			long[] zip64 = readZip64(file, tb, eocd);
			if (zip64 != null) {
				totalEntries = zip64[0];
				centralSize = zip64[1];
				centralOffset = zip64[2];
			}
		}

		if (centralOffset < 0 || centralSize < 0 || centralOffset > length
				|| centralSize > length - centralOffset) {
			throw new IOException("Central directory lies outside the archive: " + archive);
		}
		if (centralSize > Integer.MAX_VALUE) {
			throw new IOException("Central directory too large: " + archive);
		}

		byte[] central = new byte[(int) centralSize];
		file.seek(centralOffset);
		file.readFully(central);
		return parseCentralHeaders(central, totalEntries);
	}

	/**
	 * Follows the ZIP64 locator that precedes the end-of-central-directory record
	 * and reads the ZIP64 record's entry count, central-directory size and offset.
	 *
	 * @param file the archive
	 * @param tb   the end-of-directory tail buffer
	 * @param eocd the index of the end-of-central-directory record within the tail
	 * @return {@code [totalEntries, centralSize, centralOffset]}, or {@code null}
	 *         if there is no ZIP64 locator
	 * @throws IOException if the ZIP64 record is malformed
	 */
	private long[] readZip64(RandomAccessFile file, ByteBuffer tb, int eocd) throws IOException {
		int locator = eocd - 20;
		if (locator < 0 || (tb.getInt(locator) & 0xFFFFFFFFL) != ZIP64_LOCATOR) {
			return null;
		}

		long recordOffset = tb.getLong(locator + 8);
		byte[] record = new byte[56];
		file.seek(recordOffset);
		file.readFully(record);
		ByteBuffer rb = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN);
		if ((rb.getInt(0) & 0xFFFFFFFFL) != ZIP64_END_OF_CENTRAL_DIRECTORY) {
			throw new IOException("Malformed ZIP64 end-of-central-directory record: " + archive);
		}

		return new long[] { rb.getLong(32), rb.getLong(40), rb.getLong(48) };
	}

	/**
	 * Parses exactly the declared number of central-directory headers into entries.
	 * A directory that holds fewer records than it declares — the next header runs
	 * past the directory bytes, or does not carry the central-header signature — is
	 * a truncated or corrupt archive and is rejected rather than silently returning
	 * the records read so far, so the importer never expands a partial archive.
	 * A directory whose bytes are not fully consumed by the declared records is
	 * rejected too: an understated count would otherwise hide later records that
	 * {@link ZipFile#getEntry} still sees but that were never safety-classified.
	 *
	 * @param central      the central-directory bytes
	 * @param totalEntries the count the archive declares
	 * @return the entries, exactly {@code totalEntries} of them
	 * @throws IOException if a header runs past the directory, a record is missing,
	 *                     or a name cannot be decoded
	 */
	private List<ArchiveEntry> parseCentralHeaders(byte[] central, long totalEntries) throws IOException {
		ByteBuffer cb = ByteBuffer.wrap(central).order(ByteOrder.LITTLE_ENDIAN);
		List<ArchiveEntry> entries = new ArrayList<>();

		int p = 0;
		for (long index = 0; index < totalEntries; index++) {
			if (p + 46 > central.length || (cb.getInt(p) & 0xFFFFFFFFL) != CENTRAL_HEADER) {
				throw new IOException("Malformed central directory: " + archive);
			}

			int versionMadeBy = cb.getShort(p + 4) & 0xFFFF;
			int host = (versionMadeBy >>> 8) & 0xFF;
			int flag = cb.getShort(p + 8) & 0xFFFF;
			long compressedSize = cb.getInt(p + 20) & 0xFFFFFFFFL;
			long size = cb.getInt(p + 24) & 0xFFFFFFFFL;
			int nameLength = cb.getShort(p + 28) & 0xFFFF;
			int extraLength = cb.getShort(p + 30) & 0xFFFF;
			int commentLength = cb.getShort(p + 32) & 0xFFFF;
			long externalAttributes = cb.getInt(p + 38) & 0xFFFFFFFFL;

			long recordEnd = (long) p + 46 + nameLength + extraLength + commentLength;
			if (recordEnd > central.length) {
				throw new IOException("Malformed central directory: " + archive);
			}

			byte[] nameBytes = Arrays.copyOfRange(central, p + 46, p + 46 + nameLength);
			boolean utf8 = (flag & 0x800) != 0;
			String name = decodeName(nameBytes, utf8);
			int unixMode = host == 3 ? (int) ((externalAttributes >>> 16) & 0xFFFF) : 0;
			boolean encrypted = (flag & 0x1) != 0;

			entries.add(new ArchiveEntry(name, compressedSize, size, unixMode, encrypted));
			p += 46 + nameLength + extraLength + commentLength;
		}

		if (p != central.length) {
			throw new IOException("Central directory holds more records than declared: " + archive);
		}

		return entries;
	}

	/**
	 * Decodes an entry name, as UTF-8 when the general-purpose flag bit 11 is set
	 * and as IBM437 otherwise, failing rather than substituting replacement
	 * characters when the bytes do not decode.
	 *
	 * @param bytes the raw name bytes from the central directory
	 * @param utf8  whether the UTF-8 flag is set
	 * @return the decoded name
	 * @throws IOException if the name cannot be decoded
	 */
	private static String decodeName(byte[] bytes, boolean utf8) throws IOException {
		Charset charset = utf8 ? StandardCharsets.UTF_8 : IBM437;
		try {
			return charset.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT)
					.decode(ByteBuffer.wrap(bytes))
					.toString();
		} catch (CharacterCodingException e) {
			throw new IOException("unreadable entry names", e);
		}
	}

	/**
	 * Returns a fresh MD5 digest, which produces the same lower-case hex as the
	 * library's content identifier.
	 *
	 * @return a new MD5 message digest
	 */
	private static MessageDigest md5() {
		try {
			return MessageDigest.getInstance("MD5");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * A single in-progress import of this archive into one library. It owns the
	 * mutable state of that operation — the staging area, the running byte count,
	 * the files and directories it has created, and the per-entry outcomes — and
	 * its steps (expand, place, roll back, commit) operate on that state. It exists
	 * as its own object so that state is cohesive and the steps read in order,
	 * rather than being threaded through many parameters of the enclosing archive.
	 */
	private final class PackImport {
		/** The library this import writes into. */
		private final AudioLibrary library;

		/** The resolved destination directory inside the library. */
		private final Path destination;

		/** The library root, used to check the destination lies within it. */
		private final Path libraryRoot;

		/** The safety bounds enforced against the archive. */
		private final ArchiveLimits limits;

		/** Entries placed as new library files. */
		private final List<Entry> imported = new ArrayList<>();

		/** Entries not placed because unsupported, metadata or already present. */
		private final List<Entry> skipped = new ArrayList<>();

		/** Entries refused as unsafe or unusable, plus any abort entry. */
		private final List<Entry> rejected = new ArrayList<>();

		/** Files this import placed, in creation order, for rollback. */
		private final List<Path> createdFiles = new ArrayList<>();

		/** Directories this import created, in creation order, for rollback. */
		private final List<Path> createdDirs = new ArrayList<>();

		/** Content identifiers placed earlier in this import, for within-archive dedup. */
		private final Map<String, Path> placedByIdentity = new HashMap<>();

		/** The real path of the destination, taken once after it is created. */
		private Path destinationReal;

		/** The staging directory entries are streamed into before placement. */
		private Path staging;

		/** The running total of bytes written, the authoritative size check. */
		private long totalWritten;

		/** The counter that names successive staging files. */
		private int partCounter;

		/**
		 * Creates an import operation.
		 *
		 * @param library     the library to import into
		 * @param destination the resolved destination directory
		 * @param libraryRoot the library root
		 * @param limits      the safety bounds
		 */
		private PackImport(AudioLibrary library, Path destination, Path libraryRoot, ArchiveLimits limits) {
			this.library = library;
			this.destination = destination;
			this.libraryRoot = libraryRoot;
			this.limits = limits;
		}

		/**
		 * Runs the import: prepares the destination, reads and classifies the
		 * catalogue, enforces the up-front limits, then streams and places the
		 * supported entries, rolling back and reporting {@link Outcome#ABORTED} on
		 * any archive-level problem.
		 *
		 * <p>Once the destination has been prepared (and possibly created by this
		 * import), every later failure during extraction rolls back first. An
		 * {@link IOException} while reading the catalogue or opening the archive, or
		 * a failure while streaming an entry, therefore removes the files and the
		 * destination this import created before the exception propagates, so a
		 * failure never leaves a half-imported pack behind. The exceptions the API
		 * documents — an unreadable archive or destination — are preserved: they are
		 * rethrown after the rollback rather than turned into a report. Closing the
		 * archive is part of extraction too, so a failure to close it rolls back the
		 * placed-but-not-yet-committed pack while no library state references it. The
		 * commit phase ({@link #commit()}) runs only after the archive has been closed
		 * and extraction has succeeded, and is best-effort, so it never throws and a
		 * placed pack is never rolled back by a library-side indexing or analysis
		 * hiccup.</p>
		 *
		 * @return the import report
		 * @throws IOException if the archive cannot be opened or the destination
		 *                     cannot be prepared
		 */
		private PackImportReport run() throws IOException {
			prepareDestination();

			try {
				List<ArchiveEntry> catalogue = entries();
				if (catalogue.size() > limits.maxEntries()) {
					rollback();
					return aborted(Reason.ENTRY_LIMIT, getPackName());
				}

				Set<String> duplicates = duplicateNames(catalogue);
				List<Planned> toStream = classify(catalogue, duplicates);

				long declaredTotal = 0;
				for (Planned planned : toStream) declaredTotal += Math.max(0, planned.entry().size());

				if (declaredTotal > limits.maxExpandedBytes()
						|| declaredTotal > Files.getFileStore(destinationReal).getUsableSpace()) {
					rollback();
					return aborted(Reason.SIZE_LIMIT, getPackName());
				}

				library.indexFiles();

				try (ZipFile zip = new ZipFile(archive.toFile(), IBM437)) {
					staging = Files.createTempDirectory(destinationReal, STAGING_PREFIX);
					Files.createFile(staging.resolve(STAGING_MARKER));

					for (Planned planned : toStream) {
						streamEntry(zip, planned);
					}
				} catch (PackImportAbort abort) {
					rollback();
					return aborted(abort.reason, abort.entryName);
				} finally {
					deleteStaging();
				}
			} catch (IOException | RuntimeException e) {
				rollback();
				throw e;
			}

			return commit();
		}

		/**
		 * Validates that the destination lies inside the library root, creates it
		 * if missing (recording that it did so), resolves its real path and removes
		 * any stale staging directory left by a dead JVM.
		 *
		 * @throws IOException              if the destination cannot be created or
		 *                                  its real path cannot be read
		 * @throws IllegalArgumentException if the destination is outside the library
		 */
		private void prepareDestination() throws IOException {
			Path libReal = libraryRoot.toRealPath();
			Path ancestor = destination;
			while (ancestor != null && !Files.exists(ancestor)) {
				ancestor = ancestor.getParent();
			}
			if (ancestor == null || !ancestor.toRealPath().startsWith(libReal)) {
				throw new IllegalArgumentException(
						"Destination " + destination + " is outside library root " + libraryRoot);
			}

			createDirectoriesTracking(destination);

			destinationReal = destination.toRealPath();
			cleanStaleStaging();
		}

		/**
		 * Removes staging directories in the destination that an earlier import left
		 * behind and that are older than a day. A directory qualifies only when its
		 * name carries {@link #STAGING_PREFIX} and it contains the regular-file
		 * {@link #STAGING_MARKER} an import writes on creation; a directory that only
		 * shares the prefix belongs to someone else and is left alone. Symbolic links
		 * are never followed.
		 */
		private void cleanStaleStaging() {
			File[] children = destinationReal.toFile().listFiles();
			if (children == null) return;

			long cutoff = System.currentTimeMillis() - STALE_STAGING_MILLIS;
			for (File child : children) {
				Path childPath = child.toPath();
				if (Files.isSymbolicLink(childPath)) continue;
				if (child.isDirectory() && child.getName().startsWith(STAGING_PREFIX)
						&& Files.isRegularFile(childPath.resolve(STAGING_MARKER), LinkOption.NOFOLLOW_LINKS)
						&& child.lastModified() < cutoff) {
					deleteRecursively(childPath);
				}
			}
		}

		/**
		 * Returns the names that appear on more than one central-directory record,
		 * which cannot be read unambiguously through {@link ZipFile#getEntry}.
		 *
		 * @param catalogue the archive's entries
		 * @return the duplicated names
		 */
		private Set<String> duplicateNames(List<ArchiveEntry> catalogue) {
			Set<String> seen = new HashSet<>();
			Set<String> duplicates = new HashSet<>();
			for (ArchiveEntry entry : catalogue) {
				if (!seen.add(entry.name())) duplicates.add(entry.name());
			}
			return duplicates;
		}

		/**
		 * Classifies every entry: symbolic links are rejected first (before the
		 * directory skip, so a directory symlink is rejected rather than ignored),
		 * then directory entries are recorded as nothing. The archive-safety
		 * rejections — encrypted, duplicate and ZIP64-sized entries — come next, so
		 * that an encrypted or duplicate record is rejected before extraction even
		 * when its name is metadata or an unsupported format; only then are metadata
		 * and unsupported entries recorded as skipped and path-unsafe entries
		 * rejected, returning the supported entries that will be streamed with their
		 * resolved targets. An entry whose declared sizes need ZIP64
		 * (a size field at the {@code 0xffffffff} sentinel) is rejected as
		 * {@link Reason#CORRUPT_ENTRY}, because the central directory then understates
		 * its size and the up-front size and ratio bounds cannot be trusted for it.
		 *
		 * @param catalogue  the archive's entries
		 * @param duplicates the duplicated names
		 * @return the entries to stream
		 */
		private List<Planned> classify(List<ArchiveEntry> catalogue, Set<String> duplicates) {
			List<Planned> toStream = new ArrayList<>();

			for (ArchiveEntry entry : catalogue) {
				if (entry.isSymlink()) {
					rejected.add(new Entry(entry.name(), Reason.SYMLINK, null, null));
					continue;
				}
				if (entry.isDirectory()) continue;

				if (entry.encrypted()) {
					rejected.add(new Entry(entry.name(), Reason.CORRUPT_ENTRY, null, null));
				} else if (duplicates.contains(entry.name())) {
					rejected.add(new Entry(entry.name(), Reason.DUPLICATE_ENTRY, null, null));
				} else if (entry.requiresZip64()) {
					rejected.add(new Entry(entry.name(), Reason.CORRUPT_ENTRY, null, null));
				} else if (entry.isMetadata()) {
					skipped.add(new Entry(entry.name(), Reason.METADATA, null, null));
				} else if (!entry.isSupported()) {
					skipped.add(new Entry(entry.name(), Reason.UNSUPPORTED_FORMAT, null, null));
				} else {
					ArchiveEntry.Resolution resolution = entry.resolveWithin(destinationReal);
					if (resolution.isRejected()) {
						rejected.add(new Entry(entry.name(), resolution.rejection(), null, null));
					} else {
						toStream.add(new Planned(entry, resolution.target()));
					}
				}
			}

			return toStream;
		}

		/**
		 * Streams one entry to staging with its digest and the size counters,
		 * checks its WAV header, deduplicates by content, and places it, recording
		 * the per-entry outcome. Throws {@link PackImportAbort} on an archive-level
		 * problem.
		 *
		 * @param zip     the open archive
		 * @param planned the entry to stream and its resolved target
		 */
		private void streamEntry(ZipFile zip, Planned planned) {
			ArchiveEntry entry = planned.entry();
			ZipEntry zipEntry = zip.getEntry(entry.name());
			if (zipEntry == null) {
				rejected.add(new Entry(entry.name(), Reason.CORRUPT_ENTRY, null, null));
				return;
			}

			Path part = staging.resolve((partCounter++) + ".part");
			MessageDigest digest = md5();
			long written = 0;

			try (InputStream in = zip.getInputStream(zipEntry);
				 OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW)) {
				byte[] buffer = new byte[STREAM_BUFFER];
				while (true) {
					if (Thread.interrupted()) {
						Thread.currentThread().interrupt();
						throw new PackImportAbort(Reason.IO_FAILURE, entry.name());
					}

					int read = in.read(buffer);
					if (read < 0) break;
					if (read == 0) continue;

					out.write(buffer, 0, read);
					digest.update(buffer, 0, read);
					written += read;
					totalWritten += read;

					if (written > limits.maxEntryBytes() || totalWritten > limits.maxExpandedBytes()) {
						throw new PackImportAbort(Reason.SIZE_LIMIT, entry.name());
					}
					if (written > RATIO_CHECK_FLOOR && entry.compressedSize() > 0
							&& written > entry.compressedSize() * (long) limits.maxCompressionRatio()) {
						throw new PackImportAbort(Reason.RATIO_LIMIT, entry.name());
					}
				}
			} catch (ZipException e) {
				deleteQuietly(part);
				rejected.add(new Entry(entry.name(), Reason.CORRUPT_ENTRY, null, null));
				return;
			} catch (IOException e) {
				deleteQuietly(part);
				throw new PackImportAbort(Reason.IO_FAILURE, entry.name());
			}

			if (!isReadableWav(part)) {
				deleteQuietly(part);
				rejected.add(new Entry(entry.name(), Reason.UNREADABLE_AUDIO, null, null));
				return;
			}

			String identity = Hex.encodeHexString(digest.digest());
			Path known = knownFile(identity);
			if (known != null) {
				deleteQuietly(part);
				skipped.add(new Entry(entry.name(), Reason.ALREADY_PRESENT, known, identity));
				return;
			}

			place(entry, part, planned.target(), identity);
		}

		/**
		 * Places a staged file at its target without following links or replacing an
		 * existing file, recording the outcome. An existing regular-file target
		 * holding the same content is {@link Reason#ALREADY_PRESENT}; one holding
		 * different content is {@link Reason#PATH_CONFLICT}. A target that is not a
		 * regular file (a symbolic link, directory, FIFO or device) is rejected as
		 * {@link Reason#PATH_CONFLICT} without being opened, so the import never reads
		 * or blocks on a non-regular file at the target path.
		 *
		 * @param entry    the entry being placed
		 * @param part     the staged file
		 * @param target   the resolved target path
		 * @param identity the entry's content identifier
		 */
		private void place(ArchiveEntry entry, Path part, Path target, String identity) {
			try {
				Path parent = target.getParent();
				if (!ancestorWithinDestination(parent)) {
					deleteQuietly(part);
					rejected.add(new Entry(entry.name(), Reason.UNSAFE_PATH, null, null));
					return;
				}

				createDirectoriesTracking(parent);

				if (!parent.toRealPath().startsWith(destinationReal)) {
					deleteQuietly(part);
					rejected.add(new Entry(entry.name(), Reason.UNSAFE_PATH, null, null));
					return;
				}

				FileWaveDataProvider.forget(target.toString());
				Files.move(part, target);
			} catch (FileAlreadyExistsException e) {
				deleteQuietly(part);
				if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
					rejected.add(new Entry(entry.name(), Reason.PATH_CONFLICT, target, null));
					return;
				}
				FileWaveDataProvider.forget(target.toString());
				String existing = new FileWaveDataProvider(target.toString()).getIdentifier();
				if (identity.equals(existing)) {
					skipped.add(new Entry(entry.name(), Reason.ALREADY_PRESENT, target, identity));
				} else {
					rejected.add(new Entry(entry.name(), Reason.PATH_CONFLICT, target, null));
				}
				return;
			} catch (IOException e) {
				deleteQuietly(part);
				throw new PackImportAbort(Reason.IO_FAILURE, entry.name());
			}

			createdFiles.add(target);
			placedByIdentity.put(identity, target);
			imported.add(new Entry(entry.name(), null, target, identity));
		}

		/**
		 * Returns whether a staged file is a readable WAV. A malformed header makes
		 * {@link FileWaveDataProvider#isReadable()} throw on its first read (it marks
		 * the file corrupt as it does so), so that throw is treated here as "not
		 * readable" — the corrupt entry is rejected rather than propagated. The
		 * staged path is unique and is moved or deleted next, so whatever the probe
		 * cached about it is forgotten afterwards rather than accumulating.
		 *
		 * @param staged the staged file
		 * @return true if the file reads as a WAV
		 */
		private boolean isReadableWav(Path staged) {
			try {
				return new FileWaveDataProvider(staged.toString()).isReadable();
			} catch (RuntimeException e) {
				return false;
			} finally {
				FileWaveDataProvider.forget(staged.toString());
			}
		}

		/**
		 * Resolves a content identifier to a file already known to hold it: an
		 * existing library file, or one placed earlier in this import. A stored
		 * record whose file is gone is not known, so the content is placed again.
		 *
		 * <p>The library index is built from {@link FileWaveDataProvider}'s
		 * path-keyed identifier cache, which a file rewritten in place since it was
		 * cached leaves stale. An indexed hit is therefore re-hashed from its current
		 * bytes (and re-indexed under them) before it is trusted, so a file that no
		 * longer holds the content never makes an entry {@link Reason#ALREADY_PRESENT}.</p>
		 *
		 * <p>The library tree canonicalizes links, so an index entry can name a file
		 * outside the library root. Such a file is never read or trusted as a dedup
		 * hit: the entry is placed inside the library instead.</p>
		 *
		 * @param identity the content identifier
		 * @return the known file, or {@code null}
		 */
		private Path knownFile(String identity) {
			File indexed = library.indexedFileFor(identity);
			if (indexed != null && indexed.isFile() && isWithinLibrary(indexed.toPath())) {
				FileWaveDataProvider.forget(indexed.toString());
				if (identity.equals(library.indexFile(indexed))) return indexed.toPath();
			}

			return placedByIdentity.get(identity);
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
		 * Returns whether a directory lies inside the destination with no symbolic
		 * link between the destination and it, and its nearest existing ancestor
		 * resolves inside the destination. This is checked before any directory is
		 * created, so a pre-existing link in the destination can neither carry a
		 * descendant outside the library (for example
		 * {@code destination/Drums -> /outside}) nor silently redirect an entry to
		 * another place inside it ({@code destination/alias -> destination/real}
		 * would write {@code alias/x.wav} to {@code real/x.wav}). A dangling link is
		 * rejected the same way.
		 *
		 * @param dir the directory whose ancestry to check
		 * @return true if no link lies on the path and the nearest existing ancestor
		 *         lies within the destination
		 * @throws IOException if a real path cannot be read
		 */
		private boolean ancestorWithinDestination(Path dir) throws IOException {
			if (dir == null || !dir.startsWith(destinationReal)) return false;

			for (Path p = dir; !p.equals(destinationReal); p = p.getParent()) {
				if (Files.isSymbolicLink(p)) return false;
			}

			Path existing = dir;
			while (existing != null && !Files.exists(existing)) {
				existing = existing.getParent();
			}
			return existing != null && existing.toRealPath().startsWith(destinationReal);
		}

		/**
		 * Creates the missing ancestors of a directory, recording each directory
		 * this import creates in creation order for rollback.
		 *
		 * @param dir the directory to create
		 * @throws IOException if a directory cannot be created
		 */
		private void createDirectoriesTracking(Path dir) throws IOException {
			if (dir == null || Files.exists(dir)) return;

			Deque<Path> toCreate = new ArrayDeque<>();
			Path current = dir;
			while (current != null && !Files.exists(current)) {
				toCreate.push(current);
				current = current.getParent();
			}

			for (Path create : toCreate) {
				Files.createDirectory(create);
				createdDirs.add(create);
			}
		}

		/**
		 * Commits the import: indexes each placed file by content and submits every
		 * imported and already-present sample for analysis, recovering an analysis
		 * failure so the returned promise still completes.
		 *
		 * <p>By the time this runs the pack has been extracted safely into the
		 * library tree, so it is best-effort and never throws: a failure to index or
		 * to submit analysis for one file is logged and skipped, because the file is
		 * in place and a later {@link AudioLibrary#refresh()} indexes and analyses it
		 * anyway. This is what keeps a transient library-side failure from reaching
		 * {@link #run()}'s rollback and deleting an already-extracted pack, and it
		 * ensures the library only ever holds index entries and analysis for files
		 * that remain on disk.</p>
		 *
		 * @return the completed report
		 */
		private PackImportReport commit() {
			for (Entry entry : imported) {
				try {
					String libraryId = library.indexFile(entry.file().toFile());
					if (libraryId != null && !libraryId.equals(entry.identifier())) {
						warn("Indexed identifier " + libraryId + " for " + entry.file()
								+ " differs from streamed digest " + entry.identifier());
					}
				} catch (RuntimeException e) {
					warn("Could not index " + entry.file() + "; a later refresh will index it", e);
				}
			}

			Set<Path> analysisTargets = new LinkedHashSet<>();
			for (Entry entry : imported) analysisTargets.add(entry.file());
			for (Entry entry : skipped) {
				if (entry.reason() == Reason.ALREADY_PRESENT && entry.file() != null) {
					analysisTargets.add(entry.file());
				}
			}

			List<CompletableFuture<Void>> chains = new ArrayList<>();
			for (Path target : analysisTargets) {
				try {
					chains.add(library.getDetailsForFile(target.toString(), false)
							.handle((details, error) -> {
								if (error != null) warn("Analysis failed for " + target, error);
								return (Void) null;
							}));
				} catch (RuntimeException e) {
					warn("Could not submit analysis for " + target + "; a later refresh will analyse it", e);
				}
			}

			CompletableFuture<Void> analysis =
					CompletableFuture.allOf(chains.toArray(new CompletableFuture[0]));

			return new PackImportReport(getPackName(), destination, Outcome.COMPLETED,
					List.copyOf(imported), List.copyOf(skipped), List.copyOf(rejected), analysis);
		}

		/**
		 * Builds the aborted report, recording the entry (or the archive, for an
		 * archive-level limit) at which the abort happened.
		 *
		 * @param reason    why the import aborted
		 * @param entryName the entry name, or the pack name for an archive-level abort
		 * @return the aborted report
		 */
		private PackImportReport aborted(Reason reason, String entryName) {
			rejected.add(new Entry(entryName, reason, null, null));
			return new PackImportReport(getPackName(), destination, Outcome.ABORTED,
					List.of(), List.copyOf(skipped), List.copyOf(rejected),
					CompletableFuture.completedFuture(null));
		}

		/**
		 * Removes everything this import created: placed files in reverse order,
		 * then the directories it created if empty (deepest first). The destination
		 * and any ancestors this import had to create are tracked in creation order
		 * alongside the per-entry directories, so they are removed here too.
		 */
		private void rollback() {
			for (int i = createdFiles.size() - 1; i >= 0; i--) {
				deleteQuietly(createdFiles.get(i));
			}
			for (int i = createdDirs.size() - 1; i >= 0; i--) {
				Path dir = createdDirs.get(i);
				if (isEmptyDirectory(dir)) deleteQuietly(dir);
			}
		}

		/** Deletes the staging directory and whatever remains in it. */
		private void deleteStaging() {
			if (staging != null) deleteRecursively(staging);
		}

		/**
		 * Returns whether a path is an empty directory.
		 *
		 * @param dir the path to test
		 * @return true if it is a directory with no children
		 */
		private boolean isEmptyDirectory(Path dir) {
			File file = dir.toFile();
			if (!file.isDirectory()) return false;
			String[] children = file.list();
			return children != null && children.length == 0;
		}

		/**
		 * Deletes a file, warning rather than failing if it cannot be removed, so a
		 * cleanup failure never hides the outcome that triggered it.
		 *
		 * @param path the file to delete
		 */
		private void deleteQuietly(Path path) {
			try {
				Files.deleteIfExists(path);
			} catch (IOException e) {
				warn("Could not delete " + path + " during sample-pack import cleanup", e);
			}
		}

		/**
		 * Deletes a directory tree, warning rather than failing on any file it
		 * cannot remove. A symbolic link is removed as a link and never descended
		 * into, so a link whose target is outside the library can never cause files
		 * outside it to be deleted.
		 *
		 * @param root the directory to delete
		 */
		private void deleteRecursively(Path root) {
			if (Files.isSymbolicLink(root)) {
				deleteQuietly(root);
				return;
			}
			File[] children = root.toFile().listFiles();
			if (children != null) {
				for (File child : children) deleteRecursively(child.toPath());
			}
			deleteQuietly(root);
		}
	}

	/**
	 * A supported entry paired with the destination path it resolved to.
	 *
	 * @param entry  the archive entry
	 * @param target the absolute target path it will be placed at
	 */
	private record Planned(ArchiveEntry entry, Path target) { }

	/**
	 * Thrown inside an import to unwind to the archive-level rollback, carrying the
	 * reason and the entry at which the abort happened.
	 */
	private static final class PackImportAbort extends RuntimeException {
		/** Why the import aborted. */
		private final Reason reason;

		/** The entry at which it aborted, or the pack name for an archive-level abort. */
		private final String entryName;

		/**
		 * Creates an abort signal.
		 *
		 * @param reason    why the import aborted
		 * @param entryName the entry (or pack) at which it aborted
		 */
		private PackImportAbort(Reason reason, String entryName) {
			super(reason + " at " + entryName);
			this.reason = reason;
			this.entryName = entryName;
		}
	}
}
