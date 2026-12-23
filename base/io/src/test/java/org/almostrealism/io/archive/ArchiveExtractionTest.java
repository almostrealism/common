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

import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Exercises the general-purpose {@link Archive} extraction engine directly,
 * through the content-neutral base {@link Archive.Extraction} (which accepts every
 * entry and validates none), rather than through a specialization. These are the
 * behaviours a direct user of the {@link Archive#extractInto(Path)} API relies on,
 * independent of any audio-specific subclass.
 */
public class ArchiveExtractionTest {

	/**
	 * Writes a ZIP holding the given entries, in iteration order, to a file under
	 * the given directory.
	 *
	 * @param dir     the directory to write into
	 * @param name    the archive file name
	 * @param entries the entry names and their bytes
	 * @return the archive path
	 * @throws Exception if the archive cannot be written
	 */
	private Path writeArchive(Path dir, String name, Map<String, byte[]> entries) throws Exception {
		return writeArchive(dir, name, entries, null);
	}

	/**
	 * Writes a ZIP holding the given entries, in iteration order, giving one entry
	 * a single 8-byte placeholder extra field that {@link ZipBytes} can rewrite.
	 *
	 * @param dir         the directory to write into
	 * @param name        the archive file name
	 * @param entries     the entry names and their bytes
	 * @param placeholder the entry to give the placeholder extra field, or null for none
	 * @return the archive path
	 * @throws Exception if the archive cannot be written
	 */
	private Path writeArchive(Path dir, String name, Map<String, byte[]> entries,
							  String placeholder) throws Exception {
		Path archive = dir.resolve(name);
		try (OutputStream file = Files.newOutputStream(archive);
			 ZipOutputStream zip = new ZipOutputStream(file, StandardCharsets.UTF_8)) {
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				ZipEntry zipEntry = new ZipEntry(entry.getKey());
				if (entry.getKey().equals(placeholder)) {
					zipEntry.setExtra(new byte[] { (byte) 0xFE, (byte) 0x7F, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0 });
				}
				zip.putNextEntry(zipEntry);
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
		return archive;
	}

	/**
	 * Returns whether any entry in the list carries the given reason.
	 *
	 * @param entries the report entries
	 * @param reason  the reason to look for
	 * @return true if an entry has that reason
	 */
	private boolean hasReason(List<ArchiveReport.Entry> entries, ArchiveReport.Reason reason) {
		return entries.stream().anyMatch(e -> e.reason() == reason);
	}

	/**
	 * A normal archive places every entry, keeping the archive's folder structure,
	 * and reports {@link ArchiveReport.Outcome#COMPLETED}.
	 *
	 * @throws Exception if the fixture or extraction fails
	 */
	@Test(timeout = 60000)
	public void normalExtractionPlacesEveryEntry() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-normal").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		entries.put("Pack/sub/b.txt", "bravo".getBytes(StandardCharsets.UTF_8));

		Path archive = writeArchive(work, "pack.zip", entries);
		Path dest = work.resolve("out");

		ArchiveReport report = new Archive(archive).extractInto(dest);

		Assert.assertEquals(ArchiveReport.Outcome.COMPLETED, report.outcome());
		Assert.assertEquals(2, report.extracted().size());
		Assert.assertTrue(report.rejected().isEmpty());
		Assert.assertTrue(Files.isRegularFile(dest.resolve("Pack/a.txt")));
		Assert.assertTrue(Files.isRegularFile(dest.resolve("Pack/sub/b.txt")));
	}

	/**
	 * An encrypted record is rejected on its own as
	 * {@link ArchiveReport.Reason#CORRUPT_ENTRY} and never written, while the
	 * other entries of the same archive are still extracted: it is an entry-level
	 * problem and does not abort or roll back the extraction.
	 *
	 * @throws Exception if the fixture or extraction fails
	 */
	@Test(timeout = 60000)
	public void encryptedEntryRejectedPerEntry() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-encrypted").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		entries.put("Pack/secret.txt", "hidden".getBytes(StandardCharsets.UTF_8));
		entries.put("Pack/b.txt", "bravo".getBytes(StandardCharsets.UTF_8));

		Path archive = writeArchive(work, "pack.zip", entries);
		ZipBytes.of(archive).orCentralFlag("Pack/secret.txt", 0x1).write(archive);
		Path dest = work.resolve("out");

		ArchiveReport report = new Archive(archive).extractInto(dest);

		Assert.assertEquals(ArchiveReport.Outcome.COMPLETED, report.outcome());
		Assert.assertEquals(2, report.extracted().size());
		Assert.assertEquals(1, report.rejected().size());
		Assert.assertEquals("Pack/secret.txt", report.rejected().get(0).name());
		Assert.assertEquals(ArchiveReport.Reason.CORRUPT_ENTRY, report.rejected().get(0).reason());
		Assert.assertArrayEquals("alpha".getBytes(StandardCharsets.UTF_8),
				Files.readAllBytes(dest.resolve("Pack/a.txt")));
		Assert.assertArrayEquals("bravo".getBytes(StandardCharsets.UTF_8),
				Files.readAllBytes(dest.resolve("Pack/b.txt")));
		Assert.assertFalse(Files.exists(dest.resolve("Pack/secret.txt")));
	}

	/**
	 * An archive whose end-of-central-directory record declares more entries than
	 * {@link ArchiveLimits#maxEntries()} is aborted with
	 * {@link ArchiveReport.Reason#ENTRY_LIMIT} from the declared count alone, before
	 * any central-directory record is parsed: the forged directory here holds far
	 * fewer records than it declares, so a parse would fail on the missing records
	 * instead of reporting the limit.
	 *
	 * @throws Exception if the fixture or extraction fails
	 */
	@Test(timeout = 60000)
	public void declaredEntryCountAbortsBeforeParse() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-declared").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		entries.put("b.txt", "bravo".getBytes(StandardCharsets.UTF_8));

		Path archive = writeArchive(work, "pack.zip", entries);
		ZipBytes.of(archive).declareEntryCount(60000).write(archive);
		Path dest = work.resolve("out");

		ArchiveReport report = new Archive(archive).extractInto(dest, ArchiveLimits.DEFAULT.withMaxEntries(10));

		Assert.assertEquals(ArchiveReport.Outcome.ABORTED, report.outcome());
		Assert.assertTrue(hasReason(report.rejected(), ArchiveReport.Reason.ENTRY_LIMIT));
		Assert.assertTrue(report.extracted().isEmpty());
		Assert.assertFalse("the destination created by the extraction is rolled back", Files.exists(dest));
	}

	/**
	 * The catalogue read with no limit still reads an archive whose declared count
	 * is exact, and still rejects one whose declared count exceeds the records it
	 * holds, so bounding the parse by the declared count does not loosen the
	 * consistency check between the count and the directory.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void overstatedEntryCountStillMalformed() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-overstated").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		Path archive = writeArchive(work, "pack.zip", entries);
		Assert.assertEquals(1, new Archive(archive).entries().size());

		ZipBytes.of(archive).declareEntryCount(2).write(archive);
		try {
			new Archive(archive).entries();
			Assert.fail("a directory declaring more records than it holds must be rejected");
		} catch (IOException expected) {
			// the second declared record is missing
		}
	}

	/**
	 * A record whose 32-bit local-header offset is the ZIP64 sentinel, as every
	 * record past the first 4 GiB of a ZIP64 archive is, is read from the offset in
	 * its ZIP64 extra field and extracted with its exact content, alongside a record
	 * that uses the 32-bit field.
	 *
	 * @throws Exception if the fixture or extraction fails
	 */
	@Test(timeout = 60000)
	public void zip64LocalHeaderOffsetExtracted() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-zip64-offset").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		entries.put("Pack/far.txt", "far away content".repeat(64).getBytes(StandardCharsets.UTF_8));

		Path archive = writeArchive(work, "pack.zip", entries, "Pack/far.txt");
		ZipBytes.of(archive).moveLocalOffsetToZip64Extra("Pack/far.txt", true).write(archive);
		Path dest = work.resolve("out");

		ArchiveReport report = new Archive(archive).extractInto(dest);

		Assert.assertEquals(ArchiveReport.Outcome.COMPLETED, report.outcome());
		Assert.assertTrue(report.rejected().isEmpty());
		Assert.assertEquals(2, report.extracted().size());
		Assert.assertArrayEquals(entries.get("Pack/far.txt"), Files.readAllBytes(dest.resolve("Pack/far.txt")));
		Assert.assertArrayEquals(entries.get("Pack/a.txt"), Files.readAllBytes(dest.resolve("Pack/a.txt")));
	}

	/**
	 * A record whose local-header offset is the ZIP64 sentinel but whose ZIP64 extra
	 * field is too short to hold the offset is rejected on its own as
	 * {@link ArchiveReport.Reason#CORRUPT_ENTRY}; the catalogue is still read and
	 * the other entry is extracted.
	 *
	 * @throws Exception if the fixture or extraction fails
	 */
	@Test(timeout = 60000)
	public void zip64OffsetMissingRejectedPerEntry() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-zip64-missing").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		entries.put("Pack/lost.txt", "lost".getBytes(StandardCharsets.UTF_8));

		Path archive = writeArchive(work, "pack.zip", entries, "Pack/lost.txt");
		ZipBytes.of(archive).moveLocalOffsetToZip64Extra("Pack/lost.txt", false).write(archive);
		Path dest = work.resolve("out");

		ArchiveReport report = new Archive(archive).extractInto(dest);

		Assert.assertEquals(ArchiveReport.Outcome.COMPLETED, report.outcome());
		Assert.assertEquals(1, report.extracted().size());
		Assert.assertEquals(1, report.rejected().size());
		Assert.assertEquals("Pack/lost.txt", report.rejected().get(0).name());
		Assert.assertEquals(ArchiveReport.Reason.CORRUPT_ENTRY, report.rejected().get(0).reason());
		Assert.assertArrayEquals(entries.get("Pack/a.txt"), Files.readAllBytes(dest.resolve("Pack/a.txt")));
		Assert.assertFalse(Files.exists(dest.resolve("Pack/lost.txt")));
	}

	/**
	 * A central record whose local-header offset points at bytes without the local
	 * header signature is rejected on its own as
	 * {@link ArchiveReport.Reason#CORRUPT_ENTRY}; the other entries are extracted.
	 *
	 * @throws Exception if the fixture or extraction fails
	 */
	@Test(timeout = 60000)
	public void missingLocalHeaderRejectedPerEntry() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-no-local").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		entries.put("Pack/broken.txt", "broken".getBytes(StandardCharsets.UTF_8));
		entries.put("Pack/b.txt", "bravo".getBytes(StandardCharsets.UTF_8));

		Path archive = writeArchive(work, "pack.zip", entries);
		ZipBytes.of(archive).clearLocalSignature("Pack/broken.txt").write(archive);
		Path dest = work.resolve("out");

		ArchiveReport report = new Archive(archive).extractInto(dest);

		assertOnlyRejected(report, dest, entries, "Pack/broken.txt");
	}

	/**
	 * A central record whose local-header offset lies in the central directory
	 * rather than the entry data is rejected on its own as
	 * {@link ArchiveReport.Reason#CORRUPT_ENTRY}, so a record can never be read
	 * from the directory bytes; the other entries are extracted.
	 *
	 * @throws Exception if the fixture or extraction fails
	 */
	@Test(timeout = 60000)
	public void localHeaderInCentralDirectoryRejectedPerEntry() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-local-in-central").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		entries.put("Pack/stray.txt", "stray".getBytes(StandardCharsets.UTF_8));
		entries.put("Pack/b.txt", "bravo".getBytes(StandardCharsets.UTF_8));

		Path archive = writeArchive(work, "pack.zip", entries);
		ZipBytes bytes = ZipBytes.of(archive);
		bytes.setLocalHeaderOffset("Pack/stray.txt", bytes.centralDirectoryOffset()).write(archive);
		Path dest = work.resolve("out");

		ArchiveReport report = new Archive(archive).extractInto(dest);

		assertOnlyRejected(report, dest, entries, "Pack/stray.txt");
	}

	/**
	 * Asserts that an extraction completed with exactly one entry rejected as
	 * {@link ArchiveReport.Reason#CORRUPT_ENTRY} and not written, and that every
	 * other entry was placed with its exact content.
	 *
	 * @param report   the extraction report
	 * @param dest     the extraction destination
	 * @param entries  the archive's entry names and bytes
	 * @param rejected the name of the entry expected to be rejected
	 * @throws IOException if an extracted file cannot be read
	 */
	private void assertOnlyRejected(ArchiveReport report, Path dest, Map<String, byte[]> entries,
									String rejected) throws IOException {
		Assert.assertEquals(ArchiveReport.Outcome.COMPLETED, report.outcome());
		Assert.assertEquals(1, report.rejected().size());
		Assert.assertEquals(rejected, report.rejected().get(0).name());
		Assert.assertEquals(ArchiveReport.Reason.CORRUPT_ENTRY, report.rejected().get(0).reason());
		Assert.assertEquals(entries.size() - 1, report.extracted().size());
		Assert.assertFalse(Files.exists(dest.resolve(rejected)));
		for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
			if (entry.getKey().equals(rejected)) continue;
			Assert.assertArrayEquals(entry.getValue(), Files.readAllBytes(dest.resolve(entry.getKey())));
		}
	}

	/**
	 * When an entry's parent path runs through a pre-existing regular file, that one
	 * entry is reported as {@link ArchiveReport.Reason#PATH_CONFLICT} and the
	 * extraction continues: it does not fail the {@link Files#move} as an I/O error
	 * that would abort and roll back the whole archive. An unrelated entry alongside
	 * it is still placed.
	 *
	 * @throws Exception if the fixture or extraction fails
	 */
	@Test(timeout = 60000)
	public void nonDirectoryParentReportedAsPerEntryConflict() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-conflict").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("Pack/a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		entries.put("Other/b.txt", "bravo".getBytes(StandardCharsets.UTF_8));

		Path archive = writeArchive(work, "pack.zip", entries);
		Path dest = work.resolve("out");
		Files.createDirectories(dest);
		Files.write(dest.resolve("Pack"), "a regular file where a directory is needed"
				.getBytes(StandardCharsets.UTF_8));

		ArchiveReport report = new Archive(archive).extractInto(dest);

		Assert.assertEquals("a non-directory parent must not abort the whole archive",
				ArchiveReport.Outcome.COMPLETED, report.outcome());
		Assert.assertTrue("the blocked entry is a per-entry path conflict",
				hasReason(report.rejected(), ArchiveReport.Reason.PATH_CONFLICT));
		Assert.assertEquals("the unrelated entry is still placed", 1, report.extracted().size());
		Assert.assertTrue(Files.isRegularFile(dest.resolve("Other/b.txt")));
		Assert.assertTrue("the blocking file is left untouched", Files.isRegularFile(dest.resolve("Pack")));
	}

	/**
	 * A destination reached through a pre-existing symbolic link is refused before
	 * any directory is created, so the general API — which has no containment root —
	 * cannot be made to materialise its destination outside the lexical path it was
	 * given. Nothing is written at the link's target.
	 *
	 * @throws Exception if the fixture is written
	 */
	@Test(timeout = 60000)
	public void destinationThroughSymbolicLinkRejected() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-symlink").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		Path archive = writeArchive(work, "pack.zip", entries);

		Path outside = Files.createDirectory(work.resolve("outside"));
		Path root = Files.createDirectory(work.resolve("root"));
		Files.createSymbolicLink(root.resolve("link"), outside);

		Path dest = root.resolve("link").resolve("new");
		try {
			new Archive(archive).extractInto(dest);
			Assert.fail("a destination reached through a symbolic link must be rejected");
		} catch (IOException expected) {
			// the destination crosses a symbolic link
		}

		Assert.assertFalse("nothing is created at the link target",
				Files.exists(outside.resolve("new")));
	}

	/**
	 * When destination preparation fails after it has already created some of the
	 * destination's missing ancestors, the extraction rolls those ancestors back
	 * before rethrowing. Here the first missing ancestor is created successfully and
	 * the next one fails because its name exceeds the file system's name-length
	 * limit, so the failure lands between two directory creations.
	 *
	 * @throws Exception if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void failedPreparationRollsBackCreatedAncestors() throws Exception {
		Path work = Files.createTempDirectory("archive-extract-prepare").toRealPath();
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("a.txt", "alpha".getBytes(StandardCharsets.UTF_8));
		Path archive = writeArchive(work, "pack.zip", entries);

		Path created = work.resolve("created");
		Path dest = created.resolve("n".repeat(400));
		try {
			new Archive(archive).extractInto(dest);
			Assert.fail("an uncreatable destination must be reported as an IOException");
		} catch (IOException expected) {
			// the over-long directory name cannot be created
		}

		Assert.assertFalse("the ancestor created before the failure is rolled back",
				Files.exists(created));
		Assert.assertTrue("the pre-existing parent is left in place", Files.isDirectory(work));
	}
}
