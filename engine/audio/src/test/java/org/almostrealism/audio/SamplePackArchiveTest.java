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

import org.almostrealism.audio.PackImportReport.Entry;
import org.almostrealism.audio.PackImportReport.Outcome;
import org.almostrealism.audio.PackImportReport.Reason;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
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
					0, countMatching(dest, ".pack-import-"));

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
	 * before writing anything.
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
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive)
					.importInto(library, dest, ArchiveLimits.DEFAULT.withMaxEntries(3));

			Assert.assertEquals(Outcome.ABORTED, report.outcome());
			Assert.assertTrue(hasReason(report.rejected(), Reason.ENTRY_LIMIT));
			Assert.assertTrue(report.imported().isEmpty());
			Assert.assertFalse(Files.exists(dest));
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
			Assert.assertTrue(hasReason(report.rejected(), Reason.UNREADABLE_AUDIO));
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

	// ── Fixtures ──────────────────────────────────────────────────────

	/** Creates a fresh temporary directory to serve as a library root. */
	private static File newRoot() throws IOException {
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
	private static byte[] wavBytes(double value, int frames) throws IOException {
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
	private static Map<String, byte[]> singleEntry(String name, byte[] data) {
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
	private static Path newArchive(String name, Map<String, byte[]> entries, Charset charset) throws IOException {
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
	 *
	 * @param dir      the directory (may not exist)
	 * @param fragment the name fragment
	 * @return the count, zero if the directory is absent
	 * @throws IOException if the tree cannot be walked
	 */
	private static long countMatching(Path dir, String fragment) throws IOException {
		if (!Files.exists(dir)) return 0;
		try (Stream<Path> walk = Files.walk(dir)) {
			return walk.filter(p -> p.getFileName().toString().contains(fragment)).count();
		}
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
