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

import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipException;

/**
 * A ZIP archive on disk that can be read and safely extracted. An archive is the
 * subject of the operation: its entries, their paths, their declared sizes and
 * their safety all belong to the archive, which is why reading the catalogue and
 * extracting live here.
 *
 * <h2>What an extraction does</h2>
 * <p>{@link #extractInto(Path, ArchiveLimits)} expands the archive into a
 * destination directory, one entry at a time and streaming, so the archive is
 * never held in memory. It keeps the archive's own folder structure, places every
 * {@link Extraction#accepts(ArchiveEntry) accepted} entry under the destination,
 * identifies each by the content hash it computes while streaming, and returns an
 * {@link ArchiveReport} describing what was extracted, skipped and rejected.</p>
 *
 * <h2>Safety</h2>
 * <p>Each entry's path is checked for zip-slip, absolute names and pre-existing
 * symlinks ({@link ArchiveEntry#resolveWithin(Path)} and the placement check in
 * {@link Extraction}); symbolic-link entries, encrypted entries and duplicate names
 * are rejected from the central directory ({@link #entries()}); and the expanded
 * size, entry count and compression ratio are bounded by {@link ArchiveLimits}. An
 * entry-level problem rejects that entry and the extraction continues; an
 * archive-level problem rolls the whole extraction back.</p>
 *
 * <h2>Specialization</h2>
 * <p>A particular kind of archive is handled by subclassing {@link Extraction} and
 * overriding its hooks — which entries it {@link Extraction#accepts(ArchiveEntry)},
 * whether a streamed entry {@link Extraction#isValidContent(ArchiveEntry, Path) holds valid
 * content}, and where equivalent content {@link Extraction#locateExisting(String)
 * already lives} — then returning that subclass from {@link #extraction(Path,
 * ArchiveLimits)}. The subclass owns the specialized state (for example a library to
 * deduplicate against) while this class owns the ZIP reading and the extraction
 * engine.</p>
 *
 * @see ArchiveEntry
 * @see ArchiveReport
 * @see ArchiveLimits
 */
public class Archive implements ConsoleFeatures {
	/** Signature of a local file header. */
	private static final long LOCAL_HEADER = 0x04034b50L;

	/** The fixed length of a local file header, before its name and extra field. */
	private static final int LOCAL_HEADER_LENGTH = 30;

	/** The fixed length of a central-directory file header, before its variable fields. */
	private static final int CENTRAL_HEADER_LENGTH = 46;

	/** The value of a 32-bit size or offset field whose real value is in a ZIP64 extra field. */
	private static final long ZIP64_SENTINEL = 0xFFFFFFFFL;

	/** The header id of the ZIP64 extended-information extra field. */
	private static final int ZIP64_EXTRA = 0x0001;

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

	/** How old a leftover staging directory must be before a later extraction removes it. */
	private static final long STALE_STAGING_MILLIS = 24L * 60 * 60 * 1000;

	/** The name prefix of an extraction's staging directory. */
	public static final String STAGING_PREFIX = ".archive-extract-";

	/**
	 * The file an extraction writes into its staging directory to mark it as owned
	 * by the extractor. Stale-staging cleanup removes only directories carrying it,
	 * so an unrelated directory that merely shares {@link #STAGING_PREFIX} is never
	 * deleted.
	 */
	public static final String STAGING_MARKER = ".archive-extract-owner";

	/** The charset used for entry names without the UTF-8 general-purpose flag. */
	private static final Charset IBM437 = Charset.forName("IBM437");

	/** The ZIP file on disk. */
	private final Path archive;

	/**
	 * Creates an archive for the ZIP file at the given path. The file is not read
	 * until {@link #entries()} or an extraction is requested.
	 *
	 * @param archive a path to a ZIP file on disk; a caller that only has a stream
	 *                writes it to a temporary file first, because reading the
	 *                central directory needs random access
	 */
	public Archive(Path archive) {
		this.archive = archive;
	}

	/**
	 * Returns the archive file on disk.
	 *
	 * @return the archive path
	 */
	public Path getArchivePath() {
		return archive;
	}

	/**
	 * Returns the archive's name: its file name without a trailing {@code .zip}
	 * extension.
	 *
	 * @return the archive name
	 */
	public String getName() {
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
	 * <p>This catalogue read applies no entry-count limit; an extraction reads the
	 * catalogue with its {@link ArchiveLimits#maxEntries()} instead, so an archive
	 * declaring more entries than allowed is refused before any record is parsed.</p>
	 *
	 * @return the archive's entries
	 * @throws IOException if the file is not a ZIP, its central directory is
	 *                     malformed, or an entry name cannot be decoded
	 */
	public List<ArchiveEntry> entries() throws IOException {
		try (RandomAccessFile file = new RandomAccessFile(archive.toFile(), "r")) {
			return readCentralDirectory(file, Long.MAX_VALUE).entries();
		}
	}

	/**
	 * Extracts the archive into the destination under the default limits.
	 *
	 * @param destination the destination directory, already resolved to an absolute,
	 *                    normalized path the caller has vetted
	 * @return the extraction report
	 * @throws IOException if the archive cannot be opened or the destination cannot
	 *                     be created
	 */
	public ArchiveReport extractInto(Path destination) throws IOException {
		return extractInto(destination, ArchiveLimits.DEFAULT);
	}

	/**
	 * Extracts the archive into the destination under caller-set limits.
	 *
	 * <p>The destination must not cross a symbolic link in any of its existing
	 * components, including platform aliases such as a temporary directory under a
	 * linked system folder; such a destination is refused with an
	 * {@link IOException}. A caller holding a path that may run through a link it
	 * trusts expresses the destination on the real path of that trusted prefix
	 * ({@link Path#toRealPath}) before calling.</p>
	 *
	 * @param destination the destination directory, already resolved to an absolute,
	 *                    normalized path the caller has vetted
	 * @param limits      the safety bounds to enforce
	 * @return the extraction report
	 * @throws IOException if the archive cannot be opened or the destination cannot
	 *                     be created
	 */
	public ArchiveReport extractInto(Path destination, ArchiveLimits limits) throws IOException {
		return extraction(destination, limits).run();
	}

	/**
	 * Returns the extraction operation for one run into the given destination. The
	 * base implementation returns a plain {@link Extraction} that accepts every
	 * entry and validates none; a specialization overrides this to return its own
	 * {@link Extraction} subclass.
	 *
	 * @param destination the destination directory
	 * @param limits      the safety bounds
	 * @return the extraction operation
	 */
	protected Extraction extraction(Path destination, ArchiveLimits limits) {
		return new Extraction(this, destination, limits);
	}

	/**
	 * Reads the central directory out of an open archive file. The
	 * end-of-central-directory record is found by scanning backwards for its
	 * signature and accepting only a candidate whose declared comment length
	 * reaches exactly the end of the file, so a copy of the signature embedded
	 * in a real record's comment does not select a fake, empty catalogue.
	 *
	 * <p>The declared entry count is checked against {@code maxEntries} before the
	 * directory is read into memory or any record is parsed, so the work done for a
	 * hostile archive is bounded by the limit rather than by the archive's size.
	 * The parse then requires the directory to hold exactly the declared number of
	 * records, which is what makes the declared count a sound bound.</p>
	 *
	 * @param file       the archive, opened read-only
	 * @param maxEntries the most entries the archive may declare
	 * @return the catalogue, in central-directory order
	 * @throws IOException  if the structure is malformed or a name cannot be decoded
	 * @throws ArchiveAbort with {@link ArchiveReport.Reason#ENTRY_LIMIT} if the
	 *                      archive declares more than {@code maxEntries} entries
	 */
	private Catalogue readCentralDirectory(RandomAccessFile file, long maxEntries) throws IOException {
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
		if (totalEntries < 0) {
			throw new IOException("Malformed entry count: " + archive);
		}
		if (totalEntries > maxEntries) {
			throw new ArchiveAbort(ArchiveReport.Reason.ENTRY_LIMIT, getName());
		}
		if (totalEntries > centralSize / CENTRAL_HEADER_LENGTH) {
			throw new IOException("Entry count does not fit the central directory: " + archive);
		}

		byte[] central = new byte[(int) centralSize];
		file.seek(centralOffset);
		file.readFully(central);
		return new Catalogue(parseCentralHeaders(central, totalEntries), centralOffset);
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
	 * the records read so far, so an extraction never expands a partial archive.
	 * A directory whose bytes are not fully consumed by the declared records is
	 * rejected too: an understated count would otherwise hide later records that
	 * another reader of the archive would still see but that were never
	 * safety-classified.
	 *
	 * @param central      the central-directory bytes
	 * @param totalEntries the count the archive declares
	 * @return the records, exactly {@code totalEntries} of them
	 * @throws IOException if a header runs past the directory, a record is missing,
	 *                     or a name cannot be decoded
	 */
	private List<CentralRecord> parseCentralHeaders(byte[] central, long totalEntries) throws IOException {
		ByteBuffer cb = ByteBuffer.wrap(central).order(ByteOrder.LITTLE_ENDIAN);
		List<CentralRecord> entries = new ArrayList<>();

		int p = 0;
		for (long index = 0; index < totalEntries; index++) {
			if (p + 46 > central.length || (cb.getInt(p) & 0xFFFFFFFFL) != CENTRAL_HEADER) {
				throw new IOException("Malformed central directory: " + archive);
			}

			int versionMadeBy = cb.getShort(p + 4) & 0xFFFF;
			int host = (versionMadeBy >>> 8) & 0xFF;
			int flag = cb.getShort(p + 8) & 0xFFFF;
			int method = cb.getShort(p + 10) & 0xFFFF;
			long crc = cb.getInt(p + 16) & 0xFFFFFFFFL;
			long compressedSize = cb.getInt(p + 20) & 0xFFFFFFFFL;
			long size = cb.getInt(p + 24) & 0xFFFFFFFFL;
			int nameLength = cb.getShort(p + 28) & 0xFFFF;
			int extraLength = cb.getShort(p + 30) & 0xFFFF;
			int commentLength = cb.getShort(p + 32) & 0xFFFF;
			long externalAttributes = cb.getInt(p + 38) & 0xFFFFFFFFL;
			long localHeaderOffset = cb.getInt(p + 42) & 0xFFFFFFFFL;

			long recordEnd = (long) p + 46 + nameLength + extraLength + commentLength;
			if (recordEnd > central.length) {
				throw new IOException("Malformed central directory: " + archive);
			}
			if (localHeaderOffset == ZIP64_SENTINEL) {
				localHeaderOffset = zip64LocalHeaderOffset(cb, p + 46 + nameLength, extraLength,
						size, compressedSize);
			}

			byte[] nameBytes = Arrays.copyOfRange(central, p + 46, p + 46 + nameLength);
			boolean utf8 = (flag & 0x800) != 0;
			String name = decodeName(nameBytes, utf8);
			int unixMode = host == 3 ? (int) ((externalAttributes >>> 16) & 0xFFFF) : 0;
			boolean encrypted = (flag & 0x1) != 0;

			ArchiveEntry entry = new ArchiveEntry(name, compressedSize, size, unixMode, encrypted);
			entries.add(new CentralRecord(entry, method, crc, localHeaderOffset));
			p += 46 + nameLength + extraLength + commentLength;
		}

		if (p != central.length) {
			throw new IOException("Central directory holds more records than declared: " + archive);
		}

		return entries;
	}

	/**
	 * Reads the 64-bit local-header offset of a central-directory record whose
	 * 32-bit offset field holds the ZIP64 sentinel, as every record past the first
	 * 4 GiB of a ZIP64 archive does. The ZIP64 extended-information extra field
	 * holds, in order, the expanded size, the compressed size and the offset, each
	 * present only when its 32-bit field is the sentinel, so the size fields that
	 * precede the offset are skipped exactly when they are present.
	 *
	 * <p>A record with no well-formed ZIP64 field gets an offset of {@code -1}, which
	 * {@link CentralRecord#open} refuses as an unreadable entry: one malformed record
	 * is rejected on its own rather than failing the whole catalogue.</p>
	 *
	 * @param cb             the central directory, little-endian
	 * @param extraStart     the position of the record's extra field
	 * @param extraLength    the length of the record's extra field
	 * @param size           the record's 32-bit expanded size
	 * @param compressedSize the record's 32-bit compressed size
	 * @return the local-header offset, or {@code -1} if the record does not carry one
	 */
	private static long zip64LocalHeaderOffset(ByteBuffer cb, int extraStart, int extraLength,
											   long size, long compressedSize) {
		int skip = (size == ZIP64_SENTINEL ? 8 : 0) + (compressedSize == ZIP64_SENTINEL ? 8 : 0);
		int extraEnd = extraStart + extraLength;

		int q = extraStart;
		while (q + 4 <= extraEnd) {
			int id = cb.getShort(q) & 0xFFFF;
			int length = cb.getShort(q + 2) & 0xFFFF;
			if (q + 4 + length > extraEnd) return -1;
			if (id == ZIP64_EXTRA) {
				return length >= skip + 8 ? cb.getLong(q + 4 + skip) : -1;
			}
			q += 4 + length;
		}

		return -1;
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
	 * A single in-progress extraction of an archive into one destination. It owns
	 * the mutable state of that operation — the staging area, the running byte
	 * count, the files and directories it has created, and the per-entry outcomes —
	 * and its steps (expand, place, roll back) operate on that state. It exists as
	 * its own object so that state is cohesive and the steps read in order, rather
	 * than being threaded through many parameters of the enclosing archive.
	 *
	 * <p>A specialization overrides the hooks — {@link #accepts(ArchiveEntry)},
	 * {@link #isValidContent(ArchiveEntry, Path)}, {@link #locateExisting(String)},
	 * {@link #begin()}, {@link #invalidate(Path)} — and holds any specialized state
	 * it needs (for example a library to deduplicate against). The engine here is
	 * unaware of what the archive contains.</p>
	 */
	public static class Extraction {
		/** The archive being extracted. */
		protected final Archive archive;

		/** The resolved destination directory. */
		private final Path destination;

		/** The safety bounds enforced against the archive. */
		private final ArchiveLimits limits;

		/** Entries placed as new files. */
		private final List<ArchiveReport.Entry> extracted = new ArrayList<>();

		/** Entries not placed because unaccepted, metadata or already present. */
		private final List<ArchiveReport.Entry> skipped = new ArrayList<>();

		/** Entries refused as unsafe or unusable, plus any abort entry. */
		private final List<ArchiveReport.Entry> rejected = new ArrayList<>();

		/** Files this extraction placed, in creation order, for rollback. */
		private final List<Path> createdFiles = new ArrayList<>();

		/** Directories this extraction created, in creation order, for rollback. */
		private final List<Path> createdDirs = new ArrayList<>();

		/** Content identifiers placed earlier in this extraction, for within-archive dedup. */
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
		 * Creates an extraction operation.
		 *
		 * @param archive     the archive to extract
		 * @param destination the resolved destination directory
		 * @param limits      the safety bounds
		 */
		protected Extraction(Archive archive, Path destination, ArchiveLimits limits) {
			this.archive = archive;
			this.destination = destination;
			this.limits = limits;
		}

		/**
		 * Returns whether this extraction wants to place the given entry. An entry
		 * it does not accept is skipped as {@link ArchiveReport.Reason#UNSUPPORTED_FORMAT}
		 * and never streamed. The base implementation accepts every (non-metadata,
		 * non-symlink, non-directory) entry; a specialization narrows this to the
		 * formats it handles.
		 *
		 * @param entry the entry under consideration
		 * @return true if the entry should be streamed and placed
		 */
		protected boolean accepts(ArchiveEntry entry) {
			return true;
		}

		/**
		 * Returns whether a streamed file holds content this extraction considers
		 * valid. A file that fails is rejected as {@link ArchiveReport.Reason#INVALID_CONTENT}
		 * and not placed. The base implementation accepts any streamed bytes; a
		 * specialization validates the content's format (for example a media header).
		 * The staged file has a staging name, not the entry's name, so a
		 * specialization that interprets content by file name or extension reads
		 * it from {@code entry}.
		 *
		 * @param entry  the archive entry the staged file was streamed from
		 * @param staged the staged file
		 * @return true if the content is valid
		 */
		protected boolean isValidContent(ArchiveEntry entry, Path staged) {
			return true;
		}

		/**
		 * Resolves a content identifier to a file already known to hold it outside
		 * this extraction — for example an existing file in a library being
		 * deduplicated against. The base implementation knows of no such store and
		 * returns {@code null}; within-archive duplicates are handled by the engine
		 * regardless. A returned file is reported as the already-present location.
		 *
		 * @param identity the content identifier
		 * @return the known file, or {@code null}
		 */
		protected Path locateExisting(String identity) {
			return null;
		}

		/**
		 * Invalidates whatever a specialization has cached about a target path before
		 * this extraction writes to it, so a stale cache cannot mask new content. The
		 * base implementation does nothing.
		 *
		 * @param target the path about to be written or re-read
		 */
		protected void invalidate(Path target) {
		}

		/**
		 * A hook called once the up-front limits have passed and the destination is
		 * ready, before any entry is streamed. A specialization uses it to prepare
		 * the state its hooks rely on (for example building a content index). The
		 * base implementation does nothing.
		 *
		 * @throws IOException if preparation fails
		 */
		protected void begin() throws IOException {
		}

		/**
		 * Returns a fresh content digest. The base implementation returns MD5, whose
		 * lower-case hex identifier matches the common content identifier used across
		 * the project.
		 *
		 * @return a new message digest
		 */
		protected MessageDigest newDigest() {
			try {
				return MessageDigest.getInstance("MD5");
			} catch (NoSuchAlgorithmException e) {
				throw new IllegalStateException(e);
			}
		}

		/**
		 * Runs the extraction: prepares the destination, reads and classifies the
		 * catalogue, enforces the up-front limits, then streams and places the
		 * accepted entries, rolling back and reporting {@link ArchiveReport.Outcome#ABORTED}
		 * on any archive-level problem.
		 *
		 * <p>Every failure rolls back first — including one during destination
		 * preparation after some of the destination's ancestors were already created —
		 * so a failure never leaves a half-extracted archive or a stray directory
		 * behind. The exceptions the API documents — an unreadable archive or
		 * destination — are rethrown after the rollback rather than turned into a
		 * report.</p>
		 *
		 * @return the extraction report
		 * @throws IOException if the archive cannot be opened or the destination
		 *                     cannot be prepared
		 */
		public final ArchiveReport run() throws IOException {
			try {
				prepareDestination();
				return extract();
			} catch (ArchiveAbort abort) {
				rollback();
				return aborted(abort.reason, abort.entryName);
			} catch (IOException | RuntimeException e) {
				rollback();
				throw e;
			}
		}

		/**
		 * Reads and classifies the catalogue, enforces the up-front limits, then
		 * streams and places the accepted entries. The catalogue and every entry's
		 * data are read through one open handle on the archive, so the entries
		 * extracted are the entries that were classified. Each entry is read from its
		 * own data region, so a record that cannot be read — an encrypted entry, an
		 * unknown compression method, a corrupt stream — is rejected on its own while
		 * the rest of the archive is still extracted.
		 *
		 * @return the completed report
		 * @throws IOException  if the archive cannot be read or staging cannot be created
		 * @throws ArchiveAbort on an archive-level problem
		 */
		private ArchiveReport extract() throws IOException {
			try (RandomAccessFile file = new RandomAccessFile(archive.getArchivePath().toFile(), "r")) {
				Catalogue catalogue = archive.readCentralDirectory(file, limits.maxEntries());

				Set<String> duplicates = duplicateNames(catalogue.records());
				List<Planned> toStream = classify(catalogue.records(), duplicates);

				long declaredTotal = 0;
				for (Planned planned : toStream) declaredTotal += Math.max(0, planned.entry().size());

				if (declaredTotal > limits.maxExpandedBytes()
						|| declaredTotal > Files.getFileStore(destinationReal).getUsableSpace()) {
					throw new ArchiveAbort(ArchiveReport.Reason.SIZE_LIMIT, archive.getName());
				}

				begin();

				try {
					staging = Files.createTempDirectory(destinationReal, STAGING_PREFIX);
					Files.createFile(staging.resolve(STAGING_MARKER));

					for (Planned planned : toStream) {
						streamEntry(file.getChannel(), catalogue.dataEnd(), planned);
					}
				} finally {
					deleteStaging();
				}
			}

			return new ArchiveReport(destination, ArchiveReport.Outcome.COMPLETED,
					List.copyOf(extracted), List.copyOf(skipped), List.copyOf(rejected));
		}

		/**
		 * Prepares the destination: refuses a destination reached through a
		 * pre-existing symbolic link, creates it if missing (recording that it did
		 * so), resolves its real path and removes any stale staging directory left by
		 * a dead JVM.
		 *
		 * <p>The symbolic-link refusal gives the general archive API its own
		 * containment guarantee: {@link #extractInto(Path)} is handed only a lexical
		 * destination, with no notion of a surrounding root, so a symbolic link on
		 * that path would otherwise let {@link #createDirectoriesTracking(Path)}
		 * follow the link and materialise the destination outside the path it was
		 * given before its real path is ever read. A specialization that confines the
		 * destination to a root still relies on this, because an in-root link could
		 * redirect creation elsewhere inside the root.</p>
		 *
		 * @throws IOException if the destination is reached through a symbolic link,
		 *                     cannot be created, or its real path cannot be read
		 */
		private void prepareDestination() throws IOException {
			if (crossesSymbolicLink(destination)) {
				throw new IOException("Destination path crosses a symbolic link: " + destination);
			}
			createDirectoriesTracking(destination);
			destinationReal = destination.toRealPath();
			cleanStaleStaging();
		}

		/**
		 * Returns whether any existing component of a path is a symbolic link.
		 * Creating directories under such a component follows the link, so a
		 * destination reached through one would be materialised outside the lexical
		 * path the extraction was given. Components that do not exist cannot be links,
		 * so they are skipped implicitly.
		 *
		 * @param path the path whose components to inspect
		 * @return true if an existing component is a symbolic link
		 */
		private static boolean crossesSymbolicLink(Path path) {
			for (Path p = path; p != null; p = p.getParent()) {
				if (Files.isSymbolicLink(p)) return true;
			}
			return false;
		}

		/**
		 * Removes staging directories in the destination that an earlier extraction
		 * left behind and that are older than a day. A directory qualifies only when
		 * its name carries {@link #STAGING_PREFIX} and it contains the regular-file
		 * {@link #STAGING_MARKER} an extraction writes on creation; a directory that
		 * only shares the prefix belongs to someone else and is left alone. Symbolic
		 * links are never followed.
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
		 * which other readers of the archive resolve ambiguously by name.
		 *
		 * @param catalogue the archive's records
		 * @return the duplicated names
		 */
		private Set<String> duplicateNames(List<CentralRecord> catalogue) {
			Set<String> seen = new HashSet<>();
			Set<String> duplicates = new HashSet<>();
			for (CentralRecord record : catalogue) {
				String name = record.entry().name();
				if (!seen.add(name)) duplicates.add(name);
			}
			return duplicates;
		}

		/**
		 * Classifies every entry: symbolic links are rejected first (before the
		 * directory skip, so a directory symlink is rejected rather than ignored),
		 * then directory entries are recorded as nothing. The archive-safety
		 * rejections — encrypted, duplicate and ZIP64-sized entries — come next, so
		 * that an encrypted or duplicate record is rejected before extraction even
		 * when its name is metadata or an unaccepted format; only then are metadata
		 * and unaccepted entries recorded as skipped and path-unsafe entries
		 * rejected, returning the accepted entries that will be streamed with their
		 * resolved targets.
		 *
		 * @param catalogue  the archive's records
		 * @param duplicates the duplicated names
		 * @return the entries to stream
		 */
		private List<Planned> classify(List<CentralRecord> catalogue, Set<String> duplicates) {
			List<Planned> toStream = new ArrayList<>();

			for (CentralRecord record : catalogue) {
				ArchiveEntry entry = record.entry();
				if (entry.isSymlink()) {
					rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.SYMLINK, null, null));
					continue;
				}
				if (entry.isDirectory()) continue;

				if (entry.encrypted()) {
					rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.CORRUPT_ENTRY, null, null));
				} else if (duplicates.contains(entry.name())) {
					rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.DUPLICATE_ENTRY, null, null));
				} else if (entry.requiresZip64()) {
					rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.CORRUPT_ENTRY, null, null));
				} else if (entry.isMetadata()) {
					skipped.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.METADATA, null, null));
				} else if (!accepts(entry)) {
					skipped.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.UNSUPPORTED_FORMAT, null, null));
				} else {
					ArchiveEntry.Resolution resolution = entry.resolveWithin(destinationReal);
					if (resolution.isRejected()) {
						rejected.add(new ArchiveReport.Entry(entry.name(), resolution.rejection(), null, null));
					} else {
						toStream.add(new Planned(record, resolution.target()));
					}
				}
			}

			return toStream;
		}

		/**
		 * Streams one entry to staging with its digest and the size counters,
		 * validates its content, deduplicates by content, and places it, recording
		 * the per-entry outcome. An entry whose data cannot be read is rejected as
		 * {@link ArchiveReport.Reason#CORRUPT_ENTRY}. Throws {@link ArchiveAbort} on
		 * an archive-level problem.
		 *
		 * @param channel the open archive
		 * @param dataEnd the position where entry data ends and the central directory begins
		 * @param planned the entry to stream and its resolved target
		 */
		private void streamEntry(FileChannel channel, long dataEnd, Planned planned) {
			ArchiveEntry entry = planned.entry();
			Path part = staging.resolve((partCounter++) + ".part");
			MessageDigest digest = newDigest();
			long written = 0;

			try (InputStream in = planned.record().open(channel, dataEnd);
				 OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW)) {
				byte[] buffer = new byte[STREAM_BUFFER];
				while (true) {
					if (Thread.interrupted()) {
						Thread.currentThread().interrupt();
						throw new ArchiveAbort(ArchiveReport.Reason.IO_FAILURE, entry.name());
					}

					int read = in.read(buffer);
					if (read < 0) break;
					if (read == 0) continue;

					out.write(buffer, 0, read);
					digest.update(buffer, 0, read);
					written += read;
					totalWritten += read;

					if (written > limits.maxEntryBytes() || totalWritten > limits.maxExpandedBytes()) {
						throw new ArchiveAbort(ArchiveReport.Reason.SIZE_LIMIT, entry.name());
					}
					if (written > RATIO_CHECK_FLOOR && entry.compressedSize() > 0
							&& written > entry.compressedSize() * (long) limits.maxCompressionRatio()) {
						throw new ArchiveAbort(ArchiveReport.Reason.RATIO_LIMIT, entry.name());
					}
				}
			} catch (ZipException e) {
				deleteQuietly(part);
				rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.CORRUPT_ENTRY, null, null));
				return;
			} catch (IOException e) {
				deleteQuietly(part);
				throw new ArchiveAbort(ArchiveReport.Reason.IO_FAILURE, entry.name());
			}

			if (!isValidContent(entry, part)) {
				deleteQuietly(part);
				rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.INVALID_CONTENT, null, null));
				return;
			}

			String identity = HexFormat.of().formatHex(digest.digest());
			Path known = knownFile(identity);
			if (known != null) {
				deleteQuietly(part);
				skipped.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.ALREADY_PRESENT, known, identity));
				return;
			}

			place(entry, part, planned.target(), identity);
		}

		/**
		 * Places a staged file at its target without following links or replacing an
		 * existing file, recording the outcome. An existing regular-file target
		 * holding the same content is {@link ArchiveReport.Reason#ALREADY_PRESENT};
		 * one holding different content is {@link ArchiveReport.Reason#PATH_CONFLICT}.
		 * A target that is not a regular file (a symbolic link, directory, FIFO or
		 * device) is rejected as {@link ArchiveReport.Reason#PATH_CONFLICT} without
		 * being opened, so the extraction never reads or blocks on a non-regular file
		 * at the target path.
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
					rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.UNSAFE_PATH, null, null));
					return;
				}

				Path nonDirectory = existingNonDirectoryAncestor(parent);
				if (nonDirectory != null) {
					deleteQuietly(part);
					rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.PATH_CONFLICT, nonDirectory, null));
					return;
				}

				createDirectoriesTracking(parent);

				if (!parent.toRealPath().startsWith(destinationReal)) {
					deleteQuietly(part);
					rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.UNSAFE_PATH, null, null));
					return;
				}

				invalidate(target);
				Files.move(part, target);
			} catch (FileAlreadyExistsException e) {
				deleteQuietly(part);
				if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
					rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.PATH_CONFLICT, target, null));
					return;
				}
				String existing = identityOf(target);
				if (identity.equals(existing)) {
					skipped.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.ALREADY_PRESENT, target, identity));
				} else {
					rejected.add(new ArchiveReport.Entry(entry.name(), ArchiveReport.Reason.PATH_CONFLICT, target, null));
				}
				return;
			} catch (IOException e) {
				deleteQuietly(part);
				throw new ArchiveAbort(ArchiveReport.Reason.IO_FAILURE, entry.name());
			}

			createdFiles.add(target);
			placedByIdentity.put(identity, target);
			extracted.add(new ArchiveReport.Entry(entry.name(), null, target, identity));
		}

		/**
		 * Returns the content identity of an existing file by hashing its bytes with
		 * {@link #newDigest()}, after {@link #invalidate(Path) invalidating} any cache
		 * a specialization keeps for it. A file whose bytes cannot be read is treated
		 * as having no identity, so it is never mistaken for an already-present match.
		 *
		 * @param file the file to identify
		 * @return the lower-case hex identity, or {@code null} if it cannot be read
		 */
		private String identityOf(Path file) {
			invalidate(file);
			MessageDigest digest = newDigest();
			byte[] buffer = new byte[STREAM_BUFFER];
			try (InputStream in = Files.newInputStream(file)) {
				int read;
				while ((read = in.read(buffer)) >= 0) {
					if (read > 0) digest.update(buffer, 0, read);
				}
			} catch (IOException e) {
				return null;
			}
			return HexFormat.of().formatHex(digest.digest());
		}

		/**
		 * Resolves a content identifier to a file already known to hold it: one
		 * placed earlier in this extraction, or one the specialization
		 * {@link #locateExisting(String) locates} outside it.
		 *
		 * @param identity the content identifier
		 * @return the known file, or {@code null}
		 */
		private Path knownFile(String identity) {
			Path existing = locateExisting(identity);
			if (existing != null) return existing;
			return placedByIdentity.get(identity);
		}

		/**
		 * Returns whether a directory lies inside the destination with no symbolic
		 * link between the destination and it, and its nearest existing ancestor
		 * resolves inside the destination. This is checked before any directory is
		 * created, so a pre-existing link in the destination can neither carry a
		 * descendant outside it (for example {@code destination/Drums -> /outside})
		 * nor silently redirect an entry to another place inside it
		 * ({@code destination/alias -> destination/real} would write
		 * {@code alias/x} to {@code real/x}). A dangling link is rejected the same way.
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
		 * Returns the nearest existing ancestor of a parent directory that is not a
		 * directory, or {@code null} when the parent can be created. When an entry's
		 * parent path runs through a pre-existing regular file, FIFO or device — for
		 * example an archive carrying {@code Pack/k1.wav} while a regular file already
		 * occupies {@code Pack} — that component cannot hold the entry. This is a
		 * per-entry destination conflict, reported as
		 * {@link ArchiveReport.Reason#PATH_CONFLICT} so the extraction continues with
		 * the other entries, rather than being discovered as an {@link IOException}
		 * from {@link Files#move(Path, Path, java.nio.file.CopyOption...)} that would
		 * abort and roll back the whole archive. Every component above the nearest
		 * existing ancestor necessarily exists and is a directory, so only that
		 * ancestor can be the conflict. Symbolic-link ancestors are already refused by
		 * {@link #ancestorWithinDestination(Path)} before this runs.
		 *
		 * @param parent the target's parent directory
		 * @return the conflicting non-directory ancestor, or {@code null} if none
		 */
		private static Path existingNonDirectoryAncestor(Path parent) {
			Path existing = parent;
			while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
				existing = existing.getParent();
			}
			if (existing != null && !Files.isDirectory(existing, LinkOption.NOFOLLOW_LINKS)) {
				return existing;
			}
			return null;
		}

		/**
		 * Creates the missing ancestors of a directory, recording each directory
		 * this extraction creates in creation order for rollback.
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
		 * Builds the aborted report, recording the entry (or the archive, for an
		 * archive-level limit) at which the abort happened.
		 *
		 * @param reason    why the extraction aborted
		 * @param entryName the entry name, or the archive name for an archive-level abort
		 * @return the aborted report
		 */
		private ArchiveReport aborted(ArchiveReport.Reason reason, String entryName) {
			rejected.add(new ArchiveReport.Entry(entryName, reason, null, null));
			return new ArchiveReport(destination, ArchiveReport.Outcome.ABORTED,
					List.of(), List.copyOf(skipped), List.copyOf(rejected));
		}

		/**
		 * Removes everything this extraction created: placed files in reverse order,
		 * then the directories it created if empty (deepest first). The destination
		 * and any ancestors this extraction had to create are tracked in creation
		 * order alongside the per-entry directories, so they are removed here too.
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
				archive.warn("Could not delete " + path + " during archive-extraction cleanup", e);
			}
		}

		/**
		 * Deletes a directory tree, warning rather than failing on any file it
		 * cannot remove. A symbolic link is removed as a link and never descended
		 * into, so a link whose target is outside the destination can never cause
		 * files outside it to be deleted.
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
	 * An accepted entry's central-directory record paired with the destination path
	 * it resolved to.
	 *
	 * @param record the entry's central-directory record
	 * @param target the absolute target path it will be placed at
	 */
	private record Planned(CentralRecord record, Path target) {
		/**
		 * Returns the planned entry.
		 *
		 * @return the archive entry
		 */
		ArchiveEntry entry() {
			return record.entry();
		}
	}

	/**
	 * The central directory of an archive: its records in directory order and the
	 * position at which the directory starts, which is also where every entry's
	 * data must end.
	 *
	 * @param records the central-directory records
	 * @param dataEnd the offset of the central directory
	 */
	private record Catalogue(List<CentralRecord> records, long dataEnd) {
		/**
		 * Returns the entries the records describe.
		 *
		 * @return the entries, in central-directory order
		 */
		List<ArchiveEntry> entries() {
			List<ArchiveEntry> entries = new ArrayList<>(records.size());
			for (CentralRecord record : records) entries.add(record.entry());
			return entries;
		}
	}

	/**
	 * One central-directory record: the entry it describes plus what is needed to
	 * read that entry's data on its own — its compression method, its declared
	 * CRC-32 and the offset of its local header.
	 *
	 * @param entry             the entry the record describes
	 * @param method            the compression method
	 * @param crc               the declared CRC-32 of the expanded content
	 * @param localHeaderOffset the offset of the entry's local file header
	 */
	private record CentralRecord(ArchiveEntry entry, int method, long crc, long localHeaderOffset) {
		/**
		 * Opens this entry's expanded content. The local header is read to find where
		 * the data starts; the header and the whole compressed region must lie
		 * before {@code dataEnd}, so an entry can never read the central directory or
		 * past the end of the archive.
		 *
		 * @param channel the open archive
		 * @param dataEnd the offset of the central directory
		 * @return the entry's expanded content
		 * @throws ZipException if the local header is missing or malformed, the data
		 *                      region lies outside the entry data, or the entry
		 *                      cannot be read (encrypted, unsupported method)
		 * @throws IOException  if the archive cannot be read
		 */
		InputStream open(FileChannel channel, long dataEnd) throws IOException {
			if (entry.encrypted()) {
				throw new ZipException("Encrypted entry: " + entry.name());
			}
			if (localHeaderOffset < 0 || localHeaderOffset > dataEnd - LOCAL_HEADER_LENGTH) {
				throw new ZipException("Local header outside the entry data: " + entry.name());
			}

			ByteBuffer header = ByteBuffer.allocate(LOCAL_HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN);
			while (header.hasRemaining()) {
				if (channel.read(header, localHeaderOffset + header.position()) <= 0) {
					throw new ZipException("Local header truncated: " + entry.name());
				}
			}
			if ((header.getInt(0) & 0xFFFFFFFFL) != LOCAL_HEADER) {
				throw new ZipException("Missing local header: " + entry.name());
			}

			long dataStart = localHeaderOffset + LOCAL_HEADER_LENGTH
					+ (header.getShort(26) & 0xFFFF) + (header.getShort(28) & 0xFFFF);
			if (dataStart + entry.compressedSize() > dataEnd) {
				throw new ZipException("Entry data outside the archive data: " + entry.name());
			}

			return new EntryDataStream(channel, dataStart, entry.compressedSize(), method, entry.size(), crc);
		}
	}

	/**
	 * Thrown inside an extraction to unwind to the archive-level rollback, carrying
	 * the reason and the entry at which the abort happened.
	 */
	private static final class ArchiveAbort extends RuntimeException {
		/** Why the extraction aborted. */
		private final ArchiveReport.Reason reason;

		/** The entry at which it aborted, or the archive name for an archive-level abort. */
		private final String entryName;

		/**
		 * Creates an abort signal.
		 *
		 * @param reason    why the extraction aborted
		 * @param entryName the entry (or archive) at which it aborted
		 */
		private ArchiveAbort(ArchiveReport.Reason reason, String entryName) {
			super(reason + " at " + entryName);
			this.reason = reason;
			this.entryName = entryName;
		}
	}
}
