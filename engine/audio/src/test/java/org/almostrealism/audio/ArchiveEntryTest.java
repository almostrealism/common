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

import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.io.archive.ArchiveEntry;
import org.almostrealism.io.archive.ArchiveReport.Reason;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Verifies the entry-level safety rules of {@link ArchiveEntry}: path
 * normalisation and zip-slip rejection in {@link ArchiveEntry#resolveWithin(Path)},
 * the metadata and symlink classifiers, and the shared support predicate. These
 * are pure checks that need no library.
 */
public class ArchiveEntryTest extends TestSuiteBase {

	/** A unix symlink mode ({@code 0120777}) in the external-attribute position. */
	private static final int SYMLINK_MODE = 0120777;

	/** A unix regular-file mode ({@code 0100644}). */
	private static final int REGULAR_MODE = 0100644;

	/**
	 * Builds a regular (non-symlink, unencrypted) entry with the given name.
	 *
	 * @param name the entry name
	 * @return the entry
	 */
	private ArchiveEntry entry(String name) {
		return new ArchiveEntry(name, 10, 20, REGULAR_MODE, false);
	}

	/**
	 * A plain nested name resolves to the matching path inside the destination.
	 *
	 * @throws IOException if the temporary destination cannot be created
	 */
	@Test(timeout = 60000)
	public void nestedNameResolvesInside() throws IOException {
		Path dest = Files.createTempDirectory("archive-entry-test").toRealPath();
		ArchiveEntry.Resolution resolution = entry("Pack/Kicks/k1.wav").resolveWithin(dest);

		Assert.assertFalse(resolution.isRejected());
		Assert.assertEquals(dest.resolve("Pack").resolve("Kicks").resolve("k1.wav"), resolution.target());
	}

	/**
	 * A {@code ..} segment that stays inside is normalised and accepted, while one
	 * that escapes, an absolute name, a drive prefix, a backslash escape and a NUL
	 * are each rejected with their specific reason.
	 *
	 * @throws IOException if the temporary destination cannot be created
	 */
	@Test(timeout = 60000)
	public void normalisationTableHoldsEachReason() throws IOException {
		Path dest = Files.createTempDirectory("archive-entry-test").toRealPath();

		Assert.assertFalse("a/../b.wav stays inside", entry("a/../b.wav").resolveWithin(dest).isRejected());
		Assert.assertEquals(dest.resolve("b.wav"), entry("a/../b.wav").resolveWithin(dest).target());

		Assert.assertEquals(Reason.UNSAFE_PATH, entry("../evil.wav").resolveWithin(dest).rejection());
		Assert.assertEquals(Reason.UNSAFE_PATH, entry("a/../../evil.wav").resolveWithin(dest).rejection());
		Assert.assertEquals(Reason.UNSAFE_PATH, entry("..\\evil.wav").resolveWithin(dest).rejection());
		Assert.assertEquals(Reason.ABSOLUTE_PATH, entry("/abs.wav").resolveWithin(dest).rejection());
		Assert.assertEquals(Reason.ABSOLUTE_PATH, entry("C:/win.wav").resolveWithin(dest).rejection());
		Assert.assertEquals(Reason.UNSAFE_PATH, entry("bad\0name.wav").resolveWithin(dest).rejection());
	}

	/** Metadata entries are recognised anywhere in the path or as the file name. */
	@Test(timeout = 60000)
	public void metadataRecognised() {
		Assert.assertTrue(entry("__MACOSX/Pack/._k1.wav").isMetadata());
		Assert.assertTrue(entry("Pack/.DS_Store").isMetadata());
		Assert.assertTrue(entry("Pack/._k1.wav").isMetadata());
		Assert.assertTrue(entry("Pack/Thumbs.db").isMetadata());
		Assert.assertTrue(entry("Pack/desktop.ini").isMetadata());
		Assert.assertFalse(entry("Pack/kick.wav").isMetadata());
	}

	/** The symlink classifier reads the unix file-type bits of the mode. */
	@Test(timeout = 60000)
	public void symlinkReadFromModeBits() {
		Assert.assertTrue(new ArchiveEntry("link.wav", 4, 4, SYMLINK_MODE, false).isSymlink());
		Assert.assertFalse(new ArchiveEntry("file.wav", 4, 4, REGULAR_MODE, false).isSymlink());
		Assert.assertFalse("mode 0 (non-unix host) is not a link",
				new ArchiveEntry("file.wav", 4, 4, 0, false).isSymlink());
	}

	/**
	 * The tree's support predicate, which {@link SamplePackArchive} uses to decide
	 * which entries it accepts, admits only a case-insensitive {@code .wav} name.
	 */
	@Test(timeout = 60000)
	public void supportFollowsTreePredicate() {
		Assert.assertTrue(FileWaveDataProviderNode.isSupported("kick.wav"));
		Assert.assertTrue(FileWaveDataProviderNode.isSupported("kick.WAV"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported("readme.txt"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported("inner.zip"));
	}

	/** A directory entry (trailing separator) is recognised as such. */
	@Test(timeout = 60000)
	public void directoryRecognised() {
		Assert.assertTrue(entry("Pack/Kicks/").isDirectory());
		Assert.assertFalse(entry("Pack/Kicks/k1.wav").isDirectory());
	}

	/**
	 * Either declared size at the {@code 0xffffffff} sentinel marks the entry as
	 * requiring ZIP64, while ordinary sizes do not.
	 */
	@Test(timeout = 60000)
	public void zip64SentinelRecognised() {
		Assert.assertFalse(new ArchiveEntry("k.wav", 10, 20, REGULAR_MODE, false).requiresZip64());
		Assert.assertTrue("sentinel uncompressed size requires ZIP64",
				new ArchiveEntry("k.wav", 10, 0xFFFFFFFFL, REGULAR_MODE, false).requiresZip64());
		Assert.assertTrue("sentinel compressed size requires ZIP64",
				new ArchiveEntry("k.wav", 0xFFFFFFFFL, 20, REGULAR_MODE, false).requiresZip64());
	}
}
