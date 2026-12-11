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
import org.almostrealism.io.archive.ArchiveReport.Outcome;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

/**
 * Verifies how {@link SamplePackArchive} cleans up staging directories that an
 * earlier, interrupted import left in the destination. Only a directory the
 * importer created — one named with {@link Archive#STAGING_PREFIX} that
 * carries the {@link Archive#STAGING_MARKER} file — and that is older
 * than a day is removed. A library directory that merely shares the prefix, or a
 * marked directory that is still recent, survives the next import untouched. It also
 * verifies that the destination handed to the extraction engine is expressed on the
 * library root's real path, so a root reached through a symbolic link is importable.
 */
public class SamplePackArchiveStagingTest extends TestSuiteBase {

	/** The number of frames in each fixture WAV. */
	private static final int FRAMES = 4410;

	/** A modification time well beyond the one-day staleness threshold. */
	private static final FileTime ANCIENT = FileTime.fromMillis(0);

	/**
	 * An old directory carrying the importer's ownership marker is removed by the
	 * next import into the same destination.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void markedStaleStagingRemoved() throws Exception {
		Path stale = runImportBeside(Archive.STAGING_PREFIX + "dead", true, ANCIENT);
		Assert.assertFalse("an importer-owned stale staging directory must be removed",
				Files.exists(stale));
	}

	/**
	 * An old directory that shares the staging prefix but carries no ownership
	 * marker belongs to someone else, so it and its contents survive an import.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void unmarkedPrefixedDirectoryKept() throws Exception {
		Path foreign = runImportBeside(Archive.STAGING_PREFIX + "user", false, ANCIENT);
		Assert.assertTrue("a prefixed directory without the marker must not be deleted",
				Files.isRegularFile(foreign.resolve("keep.wav")));
	}

	/**
	 * A marked staging directory younger than a day may belong to an import still
	 * running in another process, so it survives.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void recentMarkedStagingKept() throws Exception {
		Path recent = runImportBeside(Archive.STAGING_PREFIX + "live", true,
				FileTime.fromMillis(System.currentTimeMillis()));
		Assert.assertTrue("a recent staging directory must not be deleted",
				Files.isRegularFile(recent.resolve("keep.wav")));
	}

	/**
	 * A marker whose name is a directory rather than a regular file does not
	 * establish ownership, so the old prefixed directory survives.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void markerDirectoryDoesNotEstablishOwnership() throws Exception {
		File root = SamplePackArchiveTest.newRoot();
		Path dest = root.toPath().resolve("incoming");
		Path foreign = dest.resolve(Archive.STAGING_PREFIX + "odd");
		Files.createDirectories(foreign.resolve(Archive.STAGING_MARKER));
		Files.setLastModifiedTime(foreign, ANCIENT);

		importOne(root, dest);
		Assert.assertTrue("a directory named like the marker must not grant ownership",
				Files.isDirectory(foreign.resolve(Archive.STAGING_MARKER)));
	}

	/**
	 * A library whose root is reached through a symbolic link is still importable:
	 * the importer expresses the destination on the root's real path before handing
	 * it to the extraction engine, which refuses a destination crossing a link. The
	 * extracted file lands in the linked directory and is visible through the link.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void libraryRootThroughSymbolicLinkImports() throws Exception {
		File real = SamplePackArchiveTest.newRoot();
		Path linked = Files.createTempDirectory("linked-library").resolve("root");
		try {
			Files.createSymbolicLink(linked, real.toPath());
		} catch (UnsupportedOperationException e) {
			return;
		}

		importOne(linked.toFile(), linked.resolve("incoming"));
		Assert.assertTrue("the pack is placed in the real library directory",
				Files.isRegularFile(real.toPath().resolve("incoming/Pack/k.wav")));
		Assert.assertTrue("the link itself is not replaced", Files.isSymbolicLink(linked));
	}

	/**
	 * Creates a prefixed directory in a fresh destination, optionally marked as
	 * importer-owned, holding one file and carrying the given modification time,
	 * then runs a completed import into that destination.
	 *
	 * @param name     the directory name
	 * @param marked   whether to write the ownership marker
	 * @param modified the directory's modification time
	 * @return the directory path
	 * @throws Exception if the fixture or import fails
	 */
	private static Path runImportBeside(String name, boolean marked, FileTime modified) throws Exception {
		File root = SamplePackArchiveTest.newRoot();
		Path dest = root.toPath().resolve("incoming");
		Path dir = dest.resolve(name);
		Files.createDirectories(dir);
		Files.write(dir.resolve("keep.wav"), SamplePackArchiveTest.wavBytes(0.7, FRAMES));
		if (marked) Files.createFile(dir.resolve(Archive.STAGING_MARKER));
		Files.setLastModifiedTime(dir, modified);

		importOne(root, dest);
		return dir;
	}

	/**
	 * Imports a one-entry pack into the destination and checks that it completes.
	 *
	 * @param root the library root
	 * @param dest the destination inside it
	 * @throws Exception if the fixture or import fails
	 */
	private static void importOne(File root, Path dest) throws Exception {
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path archive = SamplePackArchiveTest.newArchive("pack",
					SamplePackArchiveTest.singleEntry("Pack/k.wav", SamplePackArchiveTest.wavBytes(0.1, FRAMES)),
					StandardCharsets.UTF_8);
			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);
			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertTrue(Files.isRegularFile(dest.resolve("Pack/k.wav")));
		} finally {
			library.stop(5);
		}
	}
}
