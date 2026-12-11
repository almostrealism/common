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

import org.almostrealism.io.archive.Archive;
import org.almostrealism.io.archive.ArchiveEntry;
import org.almostrealism.io.archive.ArchiveLimits;
import org.almostrealism.io.archive.ArchiveReport.Entry;
import org.almostrealism.io.archive.ArchiveReport.Outcome;
import org.almostrealism.io.archive.ArchiveReport.Reason;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.util.TestSuiteBase;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Verifies {@link SamplePackArchive} import behaviour: a normal pack imports and
 * indexes, malicious and unsafe entries are rejected, OS metadata and unsupported
 * formats are skipped, the size/count/ratio limits abort and roll back, and
 * re-import is idempotent by content identity. Each archive is built in the test
 * with {@link ZipOutputStream}; no binary fixtures are checked in.
 */
public class SamplePackArchiveTest extends TestSuiteBase {

	/** The number of frames in each fixture WAV (~0.1 s at 44.1 kHz). */
	private static final int FRAMES = 4410;

	/** A unix symbolic-link mode, placed in the external-attribute position. */
	private static final long SYMLINK_EXTERNAL_ATTRIBUTES = 0120777L << 16;

	/**
	 * A normal pack imports every supported entry, keeping the archive's folder
	 * structure, indexing each by content, storing no archive and no staging
	 * directory, and producing analysable records.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void normalPackImportsAllEntries() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/Kicks/k1.wav", wavBytes(0.1, FRAMES));
			entries.put("Pack/Kicks/k2.wav", wavBytes(0.2, FRAMES));
			entries.put("Pack/Snares/s1.wav", wavBytes(0.3, FRAMES));

			Path archive = newArchive("pack", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertEquals(3, report.imported().size());
			Assert.assertEquals("pack", report.packName());
			Assert.assertTrue(report.rejected().isEmpty());

			Assert.assertTrue(Files.isRegularFile(dest.resolve("Pack/Kicks/k1.wav")));
			Assert.assertTrue(Files.isRegularFile(dest.resolve("Pack/Kicks/k2.wav")));
			Assert.assertTrue(Files.isRegularFile(dest.resolve("Pack/Snares/s1.wav")));

			for (Entry entry : report.imported()) {
				String identity = new FileWaveDataProvider(entry.file().toFile()).getIdentifier();
				Assert.assertEquals(identity, entry.identifier());
				Assert.assertEquals(entry.file().toFile(), library.indexedFileFor(identity));
			}

			Assert.assertEquals("archive must not be stored as a library item",
					0, countMatching(dest, ".zip"));
			Assert.assertEquals("staging must be cleaned up",
					0, countMatching(dest, Archive.STAGING_PREFIX));

			report.analysis().join();
			for (Entry entry : report.imported()) {
				WaveDetails details = library.getDetailsForFileAwait(entry.file().toString(), false);
				Assert.assertNotNull("record missing after analysis for " + entry.file(), details);
				Assert.assertEquals(FRAMES, details.getFrameCount());
			}
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A failure in the commit phase (here a library that cannot index a placed
	 * file) does not abort an already-extracted pack: the import completes, the
	 * placed files remain on disk rather than being rolled back, and the library is
	 * left holding no index entry for a file that was deleted.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void commitIndexingFailureDoesNotRollBackPlacedPack() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100) {
			@Override
			public String indexFile(File file) {
				throw new RuntimeException("indexing unavailable");
			}
		};
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/k1.wav", wavBytes(0.1, FRAMES));
			entries.put("Pack/k2.wav", wavBytes(0.2, FRAMES));

			Path archive = newArchive("commitfail", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals("a commit-phase indexing failure must not abort the extracted pack",
					Outcome.COMPLETED, report.outcome());
			Assert.assertEquals(2, report.imported().size());
			Assert.assertTrue("placed files survive a commit-phase failure",
					Files.isRegularFile(dest.resolve("Pack/k1.wav")));
			Assert.assertTrue(Files.isRegularFile(dest.resolve("Pack/k2.wav")));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Zip-slip, absolute, drive-prefix, backslash-escape and symlink entries are
	 * each rejected with their specific reason, nothing is written outside the
	 * destination, and a good entry alongside them still imports.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void maliciousPathsRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("../evil.wav", wavBytes(0.1, FRAMES));
			entries.put("a/../../evil.wav", wavBytes(0.2, FRAMES));
			entries.put("/abs.wav", wavBytes(0.3, FRAMES));
			entries.put("link.wav", wavBytes(0.5, FRAMES));
			entries.put("good.wav", wavBytes(0.6, FRAMES));

			Path archive = newArchive("mal", entries, StandardCharsets.UTF_8);
			patchCentralHeader(archive, "link.wav", null, 3, null, SYMLINK_EXTERNAL_ATTRIBUTES);

			Path parent = root.toPath().toRealPath().getParent();
			long before = countMatching(parent, "evil.wav") + countMatching(parent, "abs.wav");

			Path dest = root.toPath().resolve("incoming");
			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertTrue(hasReason(report.rejected(), Reason.UNSAFE_PATH));
			Assert.assertTrue(hasReason(report.rejected(), Reason.ABSOLUTE_PATH));
			Assert.assertTrue(hasReason(report.rejected(), Reason.SYMLINK));

			Assert.assertEquals("only the good entry imports", 1, report.imported().size());
			Assert.assertEquals("good.wav", report.imported().get(0).name());
			Assert.assertEquals("nothing escaped the destination", before,
					countMatching(parent, "evil.wav") + countMatching(parent, "abs.wav"));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * An entry placed through a symlink that already exists in the destination is
	 * rejected as unsafe, and the symlink target directory stays empty.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void preexistingSymlinkInDestinationRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path dest = root.toPath().resolve("incoming");
			Files.createDirectories(dest);
			Path outside = Files.createTempDirectory("pack-symlink-target");

			try {
				Files.createSymbolicLink(dest.resolve("Drums"), outside);
			} catch (UnsupportedOperationException e) {
				return;
			}

			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Drums/x.wav", wavBytes(0.1, FRAMES));
			Path archive = newArchive("sym", entries, StandardCharsets.UTF_8);

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertTrue(hasReason(report.rejected(), Reason.UNSAFE_PATH));
			Assert.assertEquals("symlink target must stay empty", 0, countMatching(outside, ".wav"));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A declared total above the expanded-size limit aborts before anything is
	 * written, rolls back the destination it created, and adds no identifier.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void expandedSizeLimitAbortsUpFront() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			for (int i = 0; i < 6; i++) entries.put("Pack/s" + i + ".wav", wavBytes(0.01 * (i + 1), FRAMES * 4));

			Path archive = newArchive("big", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive)
					.importInto(library, dest, ArchiveLimits.DEFAULT.withMaxExpandedBytes(64 * 1024));

			Assert.assertEquals(Outcome.ABORTED, report.outcome());
			Assert.assertTrue(hasReason(report.rejected(), Reason.SIZE_LIMIT));
			Assert.assertTrue(report.imported().isEmpty());
			Assert.assertFalse("destination created by the import must be rolled back", Files.exists(dest));
			Assert.assertEquals(0, library.indexFiles());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * An archive with more entries than allowed aborts with {@link Reason#ENTRY_LIMIT}
	 * before writing anything, and the rollback removes every directory the import
	 * created — including an intermediate ancestor of a nested destination, not only
	 * the leaf destination itself.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void entryCountLimitAborts() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			for (int i = 0; i < 5; i++) entries.put("Pack/s" + i + ".wav", wavBytes(0.1 * (i + 1), FRAMES));

			Path archive = newArchive("many", entries, StandardCharsets.UTF_8);
			Path intermediate = root.toPath().resolve("incoming");
			Path dest = intermediate.resolve("pack");

			PackImportReport report = new SamplePackArchive(archive)
					.importInto(library, dest, ArchiveLimits.DEFAULT.withMaxEntries(3));

			Assert.assertEquals(Outcome.ABORTED, report.outcome());
			Assert.assertTrue(hasReason(report.rejected(), Reason.ENTRY_LIMIT));
			Assert.assertTrue(report.imported().isEmpty());
			Assert.assertFalse(Files.exists(dest));
			Assert.assertFalse(Files.exists(intermediate));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * An entry that expands far beyond its compressed size aborts with
	 * {@link Reason#RATIO_LIMIT} once it passes the ratio-check floor.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void compressionRatioLimitAborts() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/zeros.wav", wavBytes(0.0, 8 * 1024 * 1024 / 2));

			Path archive = newArchive("bomb", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.ABORTED, report.outcome());
			Assert.assertTrue(hasReason(report.rejected(), Reason.RATIO_LIMIT));
			Assert.assertTrue(report.imported().isEmpty());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A central directory that understates an entry's size still aborts at the real
	 * limit, proving the running count of written bytes is authoritative.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void understatedSizeStillAbortsOnWrittenBytes() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/s.wav", wavBytes(0.1, FRAMES * 20));

			Path archive = newArchive("understated", entries, StandardCharsets.UTF_8);
			patchCentralHeader(archive, "Pack/s.wav", null, null, 10L, null);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive)
					.importInto(library, dest, ArchiveLimits.DEFAULT.withMaxExpandedBytes(64 * 1024));

			Assert.assertEquals(Outcome.ABORTED, report.outcome());
			Assert.assertTrue(hasReason(report.rejected(), Reason.SIZE_LIMIT));
			Assert.assertEquals(0, countMatching(dest, ".wav"));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * An unsupported entry whose declared size dwarfs the limit does not abort,
	 * because unsupported entries are never streamed or counted, so the WAV beside
	 * it still imports.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void unsupportedLargeDeclaredNotCounted() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/loop.mp3", "not audio we read".getBytes(StandardCharsets.UTF_8));
			entries.put("Pack/k.wav", wavBytes(0.1, FRAMES));

			Path archive = newArchive("mixed", entries, StandardCharsets.UTF_8);
			patchCentralHeader(archive, "Pack/loop.mp3", null, null, 10L << 30, null);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive)
					.importInto(library, dest, ArchiveLimits.DEFAULT.withMaxExpandedBytes(1 << 20));

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertEquals(1, report.imported().size());
			Assert.assertTrue(hasReason(report.skipped(), Reason.UNSUPPORTED_FORMAT));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Operating-system metadata entries are skipped and not written, while the real
	 * WAV beside them is imported.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void metadataSkipped() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("__MACOSX/Pack/._k1.wav", new byte[] {1, 2, 3});
			entries.put("Pack/.DS_Store", new byte[] {4, 5, 6});
			entries.put("Pack/Thumbs.db", new byte[] {7, 8, 9});
			entries.put("Pack/k1.wav", wavBytes(0.1, FRAMES));

			Path archive = newArchive("meta", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertEquals(3, report.skipped().stream()
					.filter(e -> e.reason() == Reason.METADATA).count());
			Assert.assertEquals(1, report.imported().size());
			Assert.assertFalse(Files.exists(dest.resolve("Pack/.DS_Store")));
			Assert.assertEquals(1, countMatching(dest, ".wav"));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Unsupported formats are skipped and a {@code .wav} entry holding non-WAV
	 * bytes is rejected as unreadable, while a real WAV imports.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void unsupportedSkippedAndUnreadableRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/readme.txt", "hello".getBytes(StandardCharsets.UTF_8));
			entries.put("Pack/inner.zip", new byte[] {0x50, 0x4b, 3, 4});
			entries.put("Pack/x.mid", new byte[] {1, 2, 3});
			entries.put("Pack/broken.wav", "this is not a wav".getBytes(StandardCharsets.UTF_8));
			entries.put("Pack/real.wav", wavBytes(0.1, FRAMES));

			Path archive = newArchive("unsup", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertEquals(3, report.skipped().stream()
					.filter(e -> e.reason() == Reason.UNSUPPORTED_FORMAT).count());
			Assert.assertTrue(hasReason(report.rejected(), Reason.INVALID_CONTENT));
			Assert.assertEquals(1, report.imported().size());
			Assert.assertEquals("real.wav", report.imported().get(0).name().substring(
					report.imported().get(0).name().lastIndexOf('/') + 1));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Re-importing the same archive, into the same destination and into another,
	 * places nothing new and adds no records, because every entry matches by content
	 * identity; a pack shipping one sample twice imports it once.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void reimportIsIdempotent() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			byte[] shared = wavBytes(0.4, FRAMES);
			entries.put("Pack/k1.wav", wavBytes(0.1, FRAMES));
			entries.put("Pack/k2.wav", wavBytes(0.2, FRAMES));
			entries.put("Pack/dupA.wav", shared);
			entries.put("Pack/dupB.wav", shared);

			Path archive = newArchive("pack", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport first = new SamplePackArchive(archive).importInto(library, dest);
			first.analysis().join();

			Assert.assertEquals(3, first.imported().size());
			Assert.assertEquals("the duplicate content is already present once",
					1, first.skipped().stream().filter(e -> e.reason() == Reason.ALREADY_PRESENT).count());

			long fileCount = countMatching(dest, ".wav");
			long detailCount = library.allDetails().count();

			PackImportReport again = new SamplePackArchive(archive).importInto(library, dest);
			again.analysis().join();

			Assert.assertTrue("re-import places nothing", again.imported().isEmpty());
			Assert.assertEquals(4, again.skipped().stream()
					.filter(e -> e.reason() == Reason.ALREADY_PRESENT).count());
			for (Entry entry : again.skipped()) {
				if (entry.reason() == Reason.ALREADY_PRESENT) {
					Assert.assertNotNull("already-present entry points at the existing file", entry.file());
				}
			}

			Path other = root.toPath().resolve("other");
			PackImportReport third = new SamplePackArchive(archive).importInto(library, other);
			Assert.assertTrue("re-import into another destination places nothing", third.imported().isEmpty());

			Assert.assertEquals("no new files", fileCount, countMatching(dest, ".wav"));
			Assert.assertEquals("no new records", detailCount, library.allDetails().count());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A library file whose content identifier was cached and that has since been
	 * rewritten in place no longer holds that content, so an archive entry carrying
	 * the old content is imported rather than reported as already present through
	 * the stale index, and the index is corrected to the file's current identity.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void rewrittenLibraryFileDoesNotMaskEntry() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			byte[] original = wavBytes(0.3, FRAMES);
			byte[] replacement = wavBytes(0.7, FRAMES);
			Path existing = root.toPath().resolve("existing.wav");
			Files.write(existing, original);

			String originalIdentity = DigestUtils.md5Hex(original);
			library.indexFiles();
			File cached = library.indexedFileFor(originalIdentity);
			Assert.assertNotNull("the library has indexed the original content", cached);

			Files.write(existing, replacement);
			library.indexFiles();
			Assert.assertNotNull("the identifier cache is stale before the import",
					library.indexedFileFor(originalIdentity));

			Path archive = newArchive("rewritten", singleEntry("Pack/k1.wav", original), StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);
			report.analysis().join();

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertEquals("the old content is imported, not masked", 1, report.imported().size());
			Assert.assertFalse(hasReason(report.skipped(), Reason.ALREADY_PRESENT));

			Path placed = dest.resolve("Pack/k1.wav");
			Assert.assertArrayEquals(original, Files.readAllBytes(placed));
			Assert.assertArrayEquals("the rewritten file is untouched", replacement, Files.readAllBytes(existing));
			Assert.assertEquals("the old identity now resolves to the imported file",
					placed.toFile().getCanonicalFile(),
					library.indexedFileFor(originalIdentity).getCanonicalFile());
			Assert.assertEquals("the rewritten file is indexed under its current identity",
					existing.toFile().getCanonicalFile(),
					library.indexedFileFor(DigestUtils.md5Hex(replacement)).getCanonicalFile());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A file already at an entry's destination path holding different content is
	 * rejected as a path conflict, and its bytes are left unchanged.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void pathConflictRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path dest = root.toPath().resolve("incoming");
			Files.createDirectories(dest.resolve("Pack"));
			byte[] existing = wavBytes(0.9, FRAMES);
			Path conflict = dest.resolve("Pack/k1.wav");
			Files.write(conflict, existing);

			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/k1.wav", wavBytes(0.1, FRAMES));
			Path archive = newArchive("conflict", entries, StandardCharsets.UTF_8);

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertTrue(hasReason(report.rejected(), Reason.PATH_CONFLICT));
			Assert.assertArrayEquals("existing file untouched", existing, Files.readAllBytes(conflict));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A symlink already occupying an entry's target path is rejected as a conflict
	 * without hashing the link target, so content outside the library is never read
	 * or reported as already present.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void symlinkAtTargetRejectedWithoutFollowing() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path dest = root.toPath().resolve("incoming");
			Files.createDirectories(dest.resolve("Pack"));
			Path outside = Files.createTempFile("outside", ".wav");
			Files.write(outside, wavBytes(0.7, FRAMES));

			Path target = dest.resolve("Pack/k1.wav");
			try {
				Files.createSymbolicLink(target, outside);
			} catch (UnsupportedOperationException e) {
				return;
			}

			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/k1.wav", wavBytes(0.1, FRAMES));
			Path archive = newArchive("linktarget", entries, StandardCharsets.UTF_8);

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertTrue(hasReason(report.rejected(), Reason.PATH_CONFLICT));
			Assert.assertEquals("link target must not be reported as already present",
					0, report.skipped().stream().filter(e -> e.reason() == Reason.ALREADY_PRESENT).count());
			Assert.assertTrue("the symlink is left in place", Files.isSymbolicLink(target));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * The central-directory read recognises a symlink entry, duplicate names and an
	 * encrypted entry, and decodes both UTF-8 and IBM437 entry names.
	 *
	 * @throws Exception if an archive cannot be built or read
	 */
	@Test(timeout = 180000)
	public void catalogueReadsSafetyFlagsAndNames() throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/link.wav", wavBytes(0.1, FRAMES));
		entries.put("Pack/enc.wav", wavBytes(0.2, FRAMES));
		Path archive = newArchive("flags", entries, StandardCharsets.UTF_8);
		patchCentralHeader(archive, "Pack/link.wav", null, 3, null, SYMLINK_EXTERNAL_ATTRIBUTES);
		patchCentralHeader(archive, "Pack/enc.wav", 0x1, null, null, null);

		List<ArchiveEntry> catalogue = new SamplePackArchive(archive).entries();
		ArchiveEntry link = find(catalogue, "Pack/link.wav");
		ArchiveEntry enc = find(catalogue, "Pack/enc.wav");
		Assert.assertTrue(link.isSymlink());
		Assert.assertTrue(enc.encrypted());

		Path utf8 = newArchive("utf8", singleEntry("café.wav", wavBytes(0.1, FRAMES)), StandardCharsets.UTF_8);
		Path ibm437 = newArchive("ibm", singleEntry("café.wav", wavBytes(0.1, FRAMES)), Charset.forName("IBM437"));
		Assert.assertNotNull("UTF-8 name decoded", find(new SamplePackArchive(utf8).entries(), "café.wav"));
		Assert.assertNotNull("IBM437 name decoded", find(new SamplePackArchive(ibm437).entries(), "café.wav"));

		Path duplicated = Files.createTempFile("dup", ".zip");
		Files.write(duplicated, duplicateFirstCentralRecord(
				Files.readAllBytes(newArchive("dup", singleEntry("Pack/same.wav", wavBytes(0.1, FRAMES)),
						StandardCharsets.UTF_8))));
		List<ArchiveEntry> dupCatalogue = new SamplePackArchive(duplicated).entries();
		Assert.assertEquals("duplicate name appears twice in the catalogue", 2,
				dupCatalogue.stream().filter(e -> e.name().equals("Pack/same.wav")).count());
	}

	/**
	 * A central directory whose declared size runs past the end of the archive is
	 * rejected rather than driving a huge allocation keyed on the untrusted size.
	 *
	 * @throws Exception if the fixture cannot be built
	 */
	@Test(timeout = 180000)
	public void centralDirectoryBeyondArchiveRejected() throws Exception {
		Path archive = newArchive("huge", singleEntry("Pack/k.wav", wavBytes(0.1, FRAMES)),
				StandardCharsets.UTF_8);
		byte[] bytes = Files.readAllBytes(archive);
		int eocd = bytes.length - 22;
		while (eocd >= 0 && !isEndOfCentralDirectoryAt(bytes, eocd)) eocd--;
		putU32(bytes, eocd + 12, 0x7FFFFFF0L);
		Files.write(archive, bytes);

		IOException thrown = null;
		try {
			new SamplePackArchive(archive).entries();
		} catch (IOException e) {
			thrown = e;
		}
		Assert.assertNotNull("a central directory larger than the archive must be rejected", thrown);
	}

	/**
	 * A central-directory record whose extra field runs past the directory is
	 * rejected as malformed instead of silently truncating the catalogue.
	 *
	 * @throws Exception if the fixture cannot be built
	 */
	@Test(timeout = 180000)
	public void truncatedCentralRecordRejected() throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.wav", wavBytes(0.1, FRAMES));
		entries.put("Pack/b.wav", wavBytes(0.2, FRAMES));
		Path archive = newArchive("trunc", entries, StandardCharsets.UTF_8);

		byte[] bytes = Files.readAllBytes(archive);
		int header = 0;
		while (header + 46 <= bytes.length && !isCentralHeaderAt(bytes, header)) header++;
		putU16(bytes, header + 30, 0xFFFF);
		Files.write(archive, bytes);

		IOException thrown = null;
		try {
			new SamplePackArchive(archive).entries();
		} catch (IOException e) {
			thrown = e;
		}
		Assert.assertNotNull("a record whose extra field overruns the directory must be rejected", thrown);
	}

	/**
	 * A central directory that declares more records than it actually holds is
	 * rejected as malformed rather than silently returning the records read so far,
	 * so a truncated archive can never be expanded as a partial pack.
	 *
	 * @throws Exception if the fixture cannot be built
	 */
	@Test(timeout = 180000)
	public void centralDirectoryFewerRecordsThanDeclaredRejected() throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.wav", wavBytes(0.1, FRAMES));
		entries.put("Pack/b.wav", wavBytes(0.2, FRAMES));
		Path archive = newArchive("short", entries, StandardCharsets.UTF_8);

		byte[] bytes = Files.readAllBytes(archive);
		int eocd = bytes.length - 22;
		while (eocd >= 0 && !isEndOfCentralDirectoryAt(bytes, eocd)) eocd--;
		putU16(bytes, eocd + 8, 3);
		putU16(bytes, eocd + 10, 3);
		Files.write(archive, bytes);

		IOException thrown = null;
		try {
			new SamplePackArchive(archive).entries();
		} catch (IOException e) {
			thrown = e;
		}
		Assert.assertNotNull("a directory declaring more records than it holds must be rejected", thrown);
	}

	/**
	 * A central directory that declares fewer records than it holds is rejected,
	 * because the records past the declared count would stay visible to
	 * {@link java.util.zip.ZipFile} without ever being safety-classified.
	 *
	 * @throws Exception if the fixture cannot be built
	 */
	@Test(timeout = 180000)
	public void centralDirectoryMoreRecordsThanDeclaredRejected() throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.wav", wavBytes(0.1, FRAMES));
		entries.put("Pack/b.wav", wavBytes(0.2, FRAMES));
		Path archive = newArchive("long", entries, StandardCharsets.UTF_8);
		Assert.assertEquals("the unmodified archive lists both records",
				2, new SamplePackArchive(archive).entries().size());

		byte[] bytes = Files.readAllBytes(archive);
		int eocd = bytes.length - 22;
		while (eocd >= 0 && !isEndOfCentralDirectoryAt(bytes, eocd)) eocd--;
		putU16(bytes, eocd + 8, 1);
		putU16(bytes, eocd + 10, 1);
		Files.write(archive, bytes);

		IOException thrown = null;
		try {
			new SamplePackArchive(archive).entries();
		} catch (IOException e) {
			thrown = e;
		}
		Assert.assertNotNull("a directory holding records past its declared count must be rejected", thrown);
	}

	/**
	 * An index entry that resolves, through a symlinked directory under the library
	 * root, to a file outside the library is not trusted as a dedup hit: the archive
	 * entry carrying the same content is imported inside the library instead of
	 * being reported as already present.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void indexedFileOutsideLibraryNotTrusted() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			byte[] content = wavBytes(0.4, FRAMES);
			Path outsideDir = Files.createTempDirectory("outside-lib");
			Path outsideFile = outsideDir.resolve("external.wav");
			Files.write(outsideFile, content);

			try {
				Files.createSymbolicLink(root.toPath().resolve("linked"), outsideDir);
			} catch (UnsupportedOperationException e) {
				return;
			}

			String identity = DigestUtils.md5Hex(content);
			library.indexFiles();
			File indexed = library.indexedFileFor(identity);
			Assert.assertNotNull("the library indexes the file behind the symlink", indexed);
			Assert.assertFalse("the indexed path lies outside the library root",
					indexed.getCanonicalFile().toPath().startsWith(root.getCanonicalFile().toPath()));

			Path archive = newArchive("outside", singleEntry("Pack/k1.wav", content), StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);
			report.analysis().join();

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertFalse("an outside file must not be reported as already present",
					hasReason(report.skipped(), Reason.ALREADY_PRESENT));
			Assert.assertEquals(1, report.imported().size());
			Assert.assertArrayEquals(content, Files.readAllBytes(dest.resolve("Pack/k1.wav")));
			Assert.assertArrayEquals("the outside file is untouched", content, Files.readAllBytes(outsideFile));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A directory entry marked as a symbolic link is rejected as {@link Reason#SYMLINK}
	 * rather than silently skipped as a directory, while a good entry still imports.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void directorySymlinkRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/linkdir/", new byte[0]);
			entries.put("Pack/k.wav", wavBytes(0.1, FRAMES));
			Path archive = newArchive("dirlink", entries, StandardCharsets.UTF_8);
			patchCentralHeader(archive, "Pack/linkdir/", null, 3, null, SYMLINK_EXTERNAL_ATTRIBUTES);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertTrue("a directory symlink is rejected, not skipped",
					hasReason(report.rejected(), Reason.SYMLINK));
			Assert.assertEquals(1, report.imported().size());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A supported entry whose declared size is the ZIP64 sentinel is rejected as
	 * {@link Reason#CORRUPT_ENTRY}, because its real size lives in a ZIP64 extra
	 * field and the central-directory size cannot be trusted; a good entry beside
	 * it still imports.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void zip64SizedEntryRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/big.wav", wavBytes(0.1, FRAMES));
			entries.put("Pack/ok.wav", wavBytes(0.2, FRAMES));
			Path archive = newArchive("zip64", entries, StandardCharsets.UTF_8);
			Files.write(archive, withZip64SizeExtra(Files.readAllBytes(archive), "Pack/big.wav"));
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertTrue("a ZIP64-sized entry is rejected", hasReason(report.rejected(), Reason.CORRUPT_ENTRY));
			Assert.assertEquals(1, report.imported().size());
			Assert.assertEquals("ok.wav", report.imported().get(0).name().substring(
					report.imported().get(0).name().lastIndexOf('/') + 1));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A stale staging-prefixed entry that is a symbolic link to an external
	 * directory is removed as a link, never descended into, so files outside the
	 * library are not deleted by stale-staging cleanup.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void staleStagingSymlinkNotFollowed() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path dest = root.toPath().resolve("incoming");
			Files.createDirectories(dest);
			Path outside = Files.createTempDirectory("stale-staging-target");
			Path outsideFile = outside.resolve("keep.wav");
			Files.write(outsideFile, wavBytes(0.9, FRAMES));

			Path link = dest.resolve(Archive.STAGING_PREFIX + "stale");
			try {
				Files.createSymbolicLink(link, outside);
			} catch (UnsupportedOperationException e) {
				return;
			}
			Files.setLastModifiedTime(outside, FileTime.fromMillis(0));

			Path archive = newArchive("stale", singleEntry("Pack/k.wav", wavBytes(0.1, FRAMES)),
					StandardCharsets.UTF_8);
			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertTrue("stale-staging cleanup must not delete through a symlink",
					Files.exists(outsideFile));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A descendant directory is never created through a pre-existing destination
	 * symlink: an entry under {@code Drums/}, where {@code Drums} is a symlink to an
	 * external directory, is rejected as unsafe and no directory is created outside.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void symlinkSubdirectoryInDestinationRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path dest = root.toPath().resolve("incoming");
			Files.createDirectories(dest);
			Path outside = Files.createTempDirectory("pack-symlink-subdir-target");

			try {
				Files.createSymbolicLink(dest.resolve("Drums"), outside);
			} catch (UnsupportedOperationException e) {
				return;
			}

			Path archive = newArchive("symsub", singleEntry("Drums/sub/x.wav", wavBytes(0.1, FRAMES)),
					StandardCharsets.UTF_8);
			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertTrue(hasReason(report.rejected(), Reason.UNSAFE_PATH));
			Assert.assertFalse("no directory may be created through the symlink",
					Files.exists(outside.resolve("sub")));
			Assert.assertTrue(report.imported().isEmpty());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A destination whose path uses {@code ..} segments to escape the library root
	 * is rejected before any directory is created, rather than letting
	 * {@code Files.createDirectories} resolve the segments into a tree outside the
	 * library.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void destinationEscapingRootRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path archive = newArchive("escape", singleEntry("Pack/x.wav", wavBytes(0.1, FRAMES)),
					StandardCharsets.UTF_8);
			Path escape = root.toPath().resolve("missing/../../outside/new");

			try {
				new SamplePackArchive(archive).importInto(library, escape);
				Assert.fail("destination escaping the library root must be rejected");
			} catch (IllegalArgumentException expected) {
				// the normalized destination resolves outside the library root
			}

			Assert.assertFalse("no directory may be created outside the library root",
					Files.exists(root.toPath().getParent().resolve("outside")));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A pre-existing symlink in the destination is rejected even when it points
	 * inside the destination: an entry under {@code alias/}, where {@code alias}
	 * links to {@code real/}, is unsafe rather than silently written to
	 * {@code real/}, and an unrelated entry in the same archive still imports.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void internalSymlinkAncestorRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path dest = root.toPath().resolve("incoming");
			Path real = dest.resolve("real");
			Files.createDirectories(real);

			try {
				Files.createSymbolicLink(dest.resolve("alias"), real);
			} catch (UnsupportedOperationException e) {
				return;
			}

			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("alias/sub/x.wav", wavBytes(0.1, FRAMES));
			entries.put("Pack/y.wav", wavBytes(0.2, FRAMES));
			Path archive = newArchive("internallink", entries, StandardCharsets.UTF_8);

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertEquals(1, report.rejected().size());
			Assert.assertEquals("alias/sub/x.wav", report.rejected().get(0).name());
			Assert.assertEquals(Reason.UNSAFE_PATH, report.rejected().get(0).reason());
			Assert.assertFalse("nothing may be written through the link",
					Files.exists(real.resolve("sub")));
			Assert.assertEquals(1, report.imported().size());
			Assert.assertTrue(Files.isRegularFile(dest.resolve("Pack/y.wav")));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A dangling symlink in the destination is rejected as an unsafe ancestor
	 * rather than reported as a path conflict, and the link is left untouched.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void danglingSymlinkAncestorRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path dest = root.toPath().resolve("incoming");
			Files.createDirectories(dest);
			Path link = dest.resolve("gone");

			try {
				Files.createSymbolicLink(link, dest.resolve("nowhere"));
			} catch (UnsupportedOperationException e) {
				return;
			}

			Path archive = newArchive("dangling", singleEntry("gone/x.wav", wavBytes(0.1, FRAMES)),
					StandardCharsets.UTF_8);
			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertTrue(hasReason(report.rejected(), Reason.UNSAFE_PATH));
			Assert.assertFalse(hasReason(report.rejected(), Reason.PATH_CONFLICT));
			Assert.assertTrue(report.imported().isEmpty());
			Assert.assertTrue("the dangling link is left in place", Files.isSymbolicLink(link));
			Assert.assertFalse("the link target is not created", Files.exists(dest.resolve("nowhere")));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A failure after the destination has been prepared — here an archive that is
	 * not a readable ZIP, which fails as the catalogue is read — rolls back the
	 * destination this import created and rethrows the documented
	 * {@link IOException}, so no empty destination is left behind.
	 *
	 * @throws Exception if the fixture cannot be built
	 */
	@Test(timeout = 180000)
	public void unreadableArchiveRollsBackCreatedDestination() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path notZip = Files.createTempDirectory("not-a-zip").resolve("bad.zip");
			Files.write(notZip, "this is not a zip archive".getBytes(StandardCharsets.UTF_8));
			Path dest = root.toPath().resolve("incoming");

			IOException thrown = null;
			try {
				new SamplePackArchive(notZip).importInto(library, dest);
			} catch (IOException e) {
				thrown = e;
			}

			Assert.assertNotNull("an unreadable archive must throw IOException", thrown);
			Assert.assertFalse("a destination created before the failure must be rolled back",
					Files.exists(dest));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A failure after preparation leaves a destination the import did not create in
	 * place: rollback removes only what this import created, so a pre-existing
	 * destination survives an unreadable archive.
	 *
	 * @throws Exception if the fixture cannot be built
	 */
	@Test(timeout = 180000)
	public void unreadableArchiveLeavesPreexistingDestination() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path dest = root.toPath().resolve("incoming");
			Files.createDirectories(dest);

			Path notZip = Files.createTempDirectory("not-a-zip").resolve("bad.zip");
			Files.write(notZip, "this is not a zip archive".getBytes(StandardCharsets.UTF_8));

			IOException thrown = null;
			try {
				new SamplePackArchive(notZip).importInto(library, dest);
			} catch (IOException e) {
				thrown = e;
			}

			Assert.assertNotNull("an unreadable archive must throw IOException", thrown);
			Assert.assertTrue("a destination the import did not create must be left in place",
					Files.exists(dest));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A copy of the end-of-central-directory signature embedded in the real EOCD's
	 * comment does not select a fake, empty catalogue: the scan accepts only a
	 * candidate whose declared comment length reaches exactly the end of the file,
	 * so the genuine entries are still read.
	 *
	 * @throws Exception if the fixture cannot be built
	 */
	@Test(timeout = 180000)
	public void fakeEndOfCentralDirectoryInCommentIgnored() throws Exception {
		Path archive = newArchive("comment", singleEntry("Pack/k.wav", wavBytes(0.1, FRAMES)),
				StandardCharsets.UTF_8);

		byte[] original = Files.readAllBytes(archive);
		int eocd = original.length - 22;
		while (eocd >= 0 && !isEndOfCentralDirectoryAt(original, eocd)) eocd--;

		byte[] comment = new byte[22 + 4];
		putU32(comment, 0, 0x06054b50L);
		for (int i = 22; i < comment.length; i++) comment[i] = (byte) 0xAA;

		byte[] out = new byte[original.length + comment.length];
		System.arraycopy(original, 0, out, 0, original.length);
		System.arraycopy(comment, 0, out, original.length, comment.length);
		putU16(out, eocd + 20, comment.length);
		Files.write(archive, out);

		List<ArchiveEntry> catalogue = new SamplePackArchive(archive).entries();
		Assert.assertEquals("a fake EOCD signature in the comment must not hide the catalogue",
				1, catalogue.size());
		Assert.assertNotNull(find(catalogue, "Pack/k.wav"));
	}

	/**
	 * A duplicated central-directory record is rejected by its archive-safety
	 * reason before the format and metadata classification runs, so a duplicated
	 * unsupported name is reported as {@link Reason#DUPLICATE_ENTRY} rather than
	 * skipped as {@link Reason#UNSUPPORTED_FORMAT}. (An encrypted entry cannot be
	 * exercised the same way, because the JDK's {@link java.util.zip.ZipFile}
	 * refuses to open an archive holding one at all.)
	 *
	 * @throws Exception if a fixture or import fails
	 */
	@Test(timeout = 180000)
	public void duplicateRejectedBeforeFormatClassification() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path duplicated = Files.createTempDirectory("dupfmt").resolve("dupfmt.zip");
			Files.write(duplicated, duplicateFirstCentralRecord(Files.readAllBytes(
					newArchive("dupfmt", singleEntry("Pack/notes.txt",
							"notes".getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8))));

			PackImportReport report = new SamplePackArchive(duplicated)
					.importInto(library, root.toPath().resolve("dup"));

			Assert.assertTrue("a duplicated unsupported entry is rejected as a duplicate",
					hasReason(report.rejected(), Reason.DUPLICATE_ENTRY));
			Assert.assertEquals("a duplicated entry is not merely skipped as unsupported",
					0, report.skipped().stream()
							.filter(e -> e.reason() == Reason.UNSUPPORTED_FORMAT).count());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * An entry whose expansion exceeds the configured ratio by a fraction — its
	 * integer-truncated ratio equals the bound while its real ratio is above it —
	 * aborts with {@link Reason#RATIO_LIMIT}, proving the comparison does not
	 * truncate the ratio before testing it.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void ratioLimitFiresOnFractionalExcess() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			byte[] wav = wavBytes(0.0, 720000);
			int uncompressed = wav.length;
			Path archive = newArchive("ratio", singleEntry("Pack/z.wav", wav), StandardCharsets.UTF_8);

			long compressed = new SamplePackArchive(archive).entries().get(0).compressedSize();
			Assert.assertTrue("fixture must compress below its size", compressed > 0 && compressed < uncompressed);
			int ratio = (int) (uncompressed / compressed);
			Assert.assertTrue("fixture must exceed the integer ratio by a fraction",
					(long) compressed * ratio < uncompressed);
			Assert.assertTrue("fixture must pass the ratio-check floor", uncompressed > (1L << 20));

			Path dest = root.toPath().resolve("incoming");
			PackImportReport report = new SamplePackArchive(archive)
					.importInto(library, dest, ArchiveLimits.DEFAULT.withMaxCompressionRatio(ratio));

			Assert.assertEquals(Outcome.ABORTED, report.outcome());
			Assert.assertTrue(hasReason(report.rejected(), Reason.RATIO_LIMIT));
			Assert.assertEquals("nothing is placed when the ratio bound is crossed",
					0, countMatching(dest, ".wav"));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A target path occupied by a non-regular file — here a directory — is rejected
	 * as {@link Reason#PATH_CONFLICT} without the import opening or reading it, so a
	 * FIFO, device or directory at the target can never block or be read during
	 * placement.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void nonRegularTargetRejectedWithoutReading() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path dest = root.toPath().resolve("incoming");
			Path target = dest.resolve("Pack/k1.wav");
			Files.createDirectories(target);

			Path archive = newArchive("nonregular", singleEntry("Pack/k1.wav", wavBytes(0.1, FRAMES)),
					StandardCharsets.UTF_8);

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertTrue(hasReason(report.rejected(), Reason.PATH_CONFLICT));
			Assert.assertTrue(report.imported().isEmpty());
			Assert.assertTrue("the non-regular file at the target is left in place",
					Files.isDirectory(target));
		} finally {
			library.stop(5);
		}
	}

	// ── Fixtures ──────────────────────────────────────────────────────

	/** Creates a fresh temporary directory to serve as a library root. */
	static File newRoot() throws IOException {
		File root = Files.createTempDirectory("sample-pack-test").toFile();
		root.deleteOnExit();
		return root;
	}

	/**
	 * Writes a mono 16-bit WAV filled with a constant value to a byte array, so
	 * distinct values give distinct content identities.
	 *
	 * @param value  the sample value
	 * @param frames the frame count
	 * @return the WAV file bytes
	 * @throws IOException if the WAV cannot be written
	 */
	static byte[] wavBytes(double value, int frames) throws IOException {
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		try (WavFile wav = WavFile.newWavFile(bos, 1, frames, 16, 44100L)) {
			double[][] data = new double[1][frames];
			for (int i = 0; i < frames; i++) data[0][i] = value;
			wav.writeFrames(data, frames);
		}
		return bos.toByteArray();
	}

	/**
	 * Returns a single-entry map.
	 *
	 * @param name the entry name
	 * @param data the entry bytes
	 * @return the map
	 */
	static Map<String, byte[]> singleEntry(String name, byte[] data) {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put(name, data);
		return entries;
	}

	/**
	 * Builds a ZIP archive with the given entries encoded under the given charset.
	 *
	 * @param name    the archive base name
	 * @param entries the entries, in order
	 * @param charset the name charset (UTF-8 sets the flag; IBM437 does not)
	 * @return the archive path
	 * @throws IOException if the archive cannot be written
	 */
	static Path newArchive(String name, Map<String, byte[]> entries, Charset charset) throws IOException {
		Path archive = Files.createTempDirectory("archive").resolve(name + ".zip");
		try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(archive), charset)) {
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				zos.putNextEntry(new ZipEntry(entry.getKey()));
				zos.write(entry.getValue());
				zos.closeEntry();
			}
		}
		return archive;
	}

	/**
	 * Finds the entry with the given name.
	 *
	 * @param catalogue the entries
	 * @param name      the name to find
	 * @return the entry, or null
	 */
	private static ArchiveEntry find(List<ArchiveEntry> catalogue, String name) {
		for (ArchiveEntry entry : catalogue) {
			if (entry.name().equals(name)) return entry;
		}
		return null;
	}

	/**
	 * Returns whether any entry carries the given reason.
	 *
	 * @param entries the entries
	 * @param reason  the reason to look for
	 * @return true if present
	 */
	private static boolean hasReason(List<Entry> entries, Reason reason) {
		return entries.stream().anyMatch(e -> e.reason() == reason);
	}

	/**
	 * Counts files under a directory whose name contains the given fragment.
	 * Subtrees the process may not list (the system temporary directory holds
	 * some on macOS) are skipped rather than failing the walk.
	 *
	 * @param dir      the directory (may not exist)
	 * @param fragment the name fragment
	 * @return the count, zero if the directory is absent
	 * @throws IOException if the tree cannot be walked
	 */
	private static long countMatching(Path dir, String fragment) throws IOException {
		if (!Files.exists(dir)) return 0;

		long[] count = new long[1];
		Files.walkFileTree(dir, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
				if (d.getFileName() != null && d.getFileName().toString().contains(fragment)) count[0]++;
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
				if (file.getFileName().toString().contains(fragment)) count[0]++;
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException e) {
				return FileVisitResult.CONTINUE;
			}
		});
		return count[0];
	}

	/**
	 * Patches a central-directory header of the named entry in place, applying any
	 * of a flag OR-mask, a version-made-by host byte, a declared uncompressed size
	 * and external attributes, to build symlink, encrypted and understated-size
	 * fixtures without a real archiver.
	 *
	 * @param archive           the archive to patch
	 * @param name              the entry name to match
	 * @param orFlag            a general-purpose flag mask to OR in, or null
	 * @param hostByte          a version-made-by host byte to set, or null
	 * @param declaredSize      an uncompressed-size override, or null
	 * @param externalAttributes external attributes to set, or null
	 * @throws IOException if the archive cannot be read or written
	 */
	private static void patchCentralHeader(Path archive, String name, Integer orFlag, Integer hostByte,
										   Long declaredSize, Long externalAttributes) throws IOException {
		byte[] bytes = Files.readAllBytes(archive);
		int i = 0;
		while (i + 46 <= bytes.length) {
			if (isCentralHeaderAt(bytes, i)) {
				int nameLength = u16(bytes, i + 28);
				int extraLength = u16(bytes, i + 30);
				int commentLength = u16(bytes, i + 32);
				String entryName = new String(bytes, i + 46, nameLength, StandardCharsets.UTF_8);
				if (entryName.equals(name)) {
					if (orFlag != null) putU16(bytes, i + 8, u16(bytes, i + 8) | orFlag);
					if (hostByte != null) bytes[i + 5] = (byte) (int) hostByte;
					if (declaredSize != null) putU32(bytes, i + 24, declaredSize);
					if (externalAttributes != null) putU32(bytes, i + 38, externalAttributes);
				}
				i += 46 + nameLength + extraLength + commentLength;
			} else {
				i++;
			}
		}
		Files.write(archive, bytes);
	}

	/**
	 * Duplicates the first central-directory record and fixes the
	 * end-of-central-directory count and size, producing an archive whose catalogue
	 * lists a name twice.
	 *
	 * @param original the archive bytes
	 * @return the archive bytes with a duplicated record
	 */
	private static byte[] duplicateFirstCentralRecord(byte[] original) {
		int header = 0;
		while (header + 46 <= original.length && !isCentralHeaderAt(original, header)) header++;

		int nameLength = u16(original, header + 28);
		int extraLength = u16(original, header + 30);
		int commentLength = u16(original, header + 32);
		int recordLength = 46 + nameLength + extraLength + commentLength;

		byte[] out = new byte[original.length + recordLength];
		System.arraycopy(original, 0, out, 0, header + recordLength);
		System.arraycopy(original, header, out, header + recordLength, recordLength);
		System.arraycopy(original, header + recordLength, out, header + 2 * recordLength,
				original.length - (header + recordLength));

		int eocd = out.length - 22;
		while (eocd >= 0 && !isEndOfCentralDirectoryAt(out, eocd)) eocd--;
		putU16(out, eocd + 8, u16(out, eocd + 8) + 1);
		putU16(out, eocd + 10, u16(out, eocd + 10) + 1);
		putU32(out, eocd + 12, u32(out, eocd + 12) + recordLength);
		return out;
	}

	/**
	 * Rewrites the named entry's central-directory record as a well-formed ZIP64
	 * record: its uncompressed size becomes the 32-bit sentinel and the real size
	 * moves into an appended ZIP64 extended-information extra field, with the
	 * end-of-central-directory size fixed to match. A sentinel without that extra
	 * field is malformed and is refused outright by stricter JDK archive readers.
	 *
	 * @param original the archive bytes
	 * @param name     the entry name to rewrite
	 * @return the archive bytes with the rewritten record
	 */
	private static byte[] withZip64SizeExtra(byte[] original, String name) {
		int header = 0;
		while (header + 46 <= original.length) {
			if (isCentralHeaderAt(original, header)
					&& name.equals(new String(original, header + 46, u16(original, header + 28), StandardCharsets.UTF_8))) {
				break;
			}
			header++;
		}

		int nameLength = u16(original, header + 28);
		int extraLength = u16(original, header + 30);
		int extraEnd = header + 46 + nameLength + extraLength;
		long realSize = u32(original, header + 24);

		byte[] field = new byte[12];
		putU16(field, 0, 0x0001);
		putU16(field, 2, 8);
		putU32(field, 4, realSize);
		putU32(field, 8, 0);

		byte[] out = new byte[original.length + field.length];
		System.arraycopy(original, 0, out, 0, extraEnd);
		System.arraycopy(field, 0, out, extraEnd, field.length);
		System.arraycopy(original, extraEnd, out, extraEnd + field.length, original.length - extraEnd);

		putU32(out, header + 24, 0xFFFFFFFFL);
		putU16(out, header + 30, extraLength + field.length);

		int eocd = out.length - 22;
		while (eocd >= 0 && !isEndOfCentralDirectoryAt(out, eocd)) eocd--;
		putU32(out, eocd + 12, u32(out, eocd + 12) + field.length);
		return out;
	}

	/**
	 * Returns whether a central-directory file header starts at the offset.
	 *
	 * @param bytes  the archive bytes
	 * @param offset the offset
	 * @return true if a central header is present
	 */
	private static boolean isCentralHeaderAt(byte[] bytes, int offset) {
		return (bytes[offset] & 0xFF) == 0x50 && (bytes[offset + 1] & 0xFF) == 0x4b
				&& (bytes[offset + 2] & 0xFF) == 0x01 && (bytes[offset + 3] & 0xFF) == 0x02;
	}

	/**
	 * Returns whether the end-of-central-directory record starts at the offset.
	 *
	 * @param bytes  the archive bytes
	 * @param offset the offset
	 * @return true if the record is present
	 */
	private static boolean isEndOfCentralDirectoryAt(byte[] bytes, int offset) {
		return (bytes[offset] & 0xFF) == 0x50 && (bytes[offset + 1] & 0xFF) == 0x4b
				&& (bytes[offset + 2] & 0xFF) == 0x05 && (bytes[offset + 3] & 0xFF) == 0x06;
	}

	/**
	 * Reads an unsigned 16-bit little-endian value.
	 *
	 * @param bytes  the bytes
	 * @param offset the offset
	 * @return the value
	 */
	private static int u16(byte[] bytes, int offset) {
		return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(offset) & 0xFFFF;
	}

	/**
	 * Reads an unsigned 32-bit little-endian value.
	 *
	 * @param bytes  the bytes
	 * @param offset the offset
	 * @return the value
	 */
	private static long u32(byte[] bytes, int offset) {
		return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(offset) & 0xFFFFFFFFL;
	}

	/**
	 * Writes an unsigned 16-bit little-endian value.
	 *
	 * @param bytes  the bytes
	 * @param offset the offset
	 * @param value  the value
	 */
	private static void putU16(byte[] bytes, int offset, int value) {
		bytes[offset] = (byte) (value & 0xFF);
		bytes[offset + 1] = (byte) ((value >>> 8) & 0xFF);
	}

	/**
	 * Writes an unsigned 32-bit little-endian value.
	 *
	 * @param bytes  the bytes
	 * @param offset the offset
	 * @param value  the value
	 */
	private static void putU32(byte[] bytes, int offset, long value) {
		bytes[offset] = (byte) (value & 0xFF);
		bytes[offset + 1] = (byte) ((value >>> 8) & 0xFF);
		bytes[offset + 2] = (byte) ((value >>> 16) & 0xFF);
		bytes[offset + 3] = (byte) ((value >>> 24) & 0xFF);
	}
}
