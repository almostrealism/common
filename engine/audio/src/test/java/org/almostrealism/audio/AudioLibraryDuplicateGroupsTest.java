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

import org.almostrealism.audio.data.ContentGroup;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;

/**
 * Verifies that {@link AudioLibrary#getContentGroups()} reports the byte-identical
 * files in a library as groups, follows files added through
 * {@link AudioLibrary#indexFile(File)} and files deleted from disk, and never
 * changes a file it reports.
 */
public class AudioLibraryDuplicateGroupsTest extends TestSuiteBase {

	/**
	 * Two identical kicks form the only group after {@link AudioLibrary#indexFiles()},
	 * and the unique snare is in no group.
	 */
	@Test(timeout = 60000)
	public void identicalFilesFormOneGroup() throws IOException {
		File root = newRoot();
		File kick = write(root, "kick.wav", "kick-content");
		File kickCopy = write(root, "kick copy.wav", "kick-content");
		File snare = write(root, "snare.wav", "snare-content");

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			Assert.assertTrue(library.getContentGroups().duplicateGroups().isEmpty());
			Assert.assertEquals(2, library.indexFiles());

			List<ContentGroup> groups = library.getContentGroups().duplicateGroups();
			Assert.assertEquals(1, groups.size());
			Assert.assertEquals(canonical(List.of(kick, kickCopy)), groups.get(0).files());

			String snareId = library.indexFile(snare);
			library.indexFile(kick);
			Assert.assertEquals(List.of(snare.getCanonicalFile()),
					library.getContentGroups().filesFor(snareId));
			Assert.assertEquals(groups, library.getContentGroups().duplicateGroups());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A third identical file added through {@link AudioLibrary#indexFile(File)} joins
	 * the existing group, and a new identical pair forms a second group.
	 */
	@Test(timeout = 60000)
	public void indexedFilesJoinAndFormGroups() throws IOException {
		File root = newRoot();
		File kick = write(root, "kick.wav", "kick-content");
		File kickCopy = write(root, "kick copy.wav", "kick-content");

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			library.indexFiles();

			File third = write(root, "kick third.wav", "kick-content");
			String kickId = library.indexFile(third);
			Assert.assertEquals(canonical(List.of(kick, kickCopy, third)),
					canonical(library.getContentGroups().duplicateGroups().get(0).files()));

			File hat = write(root, "hat.wav", "hat-content");
			File hatCopy = write(root, "hat copy.wav", "hat-content");
			String hatId = library.indexFile(hat);
			library.indexFile(hatCopy);

			List<ContentGroup> groups = library.getContentGroups().duplicateGroups();
			Assert.assertEquals(2, groups.size());
			ContentGroup hats = groups.stream().filter(g -> g.identifier().equals(hatId)).findFirst().orElseThrow();
			Assert.assertEquals(canonical(List.of(hat, hatCopy)), canonical(hats.files()));
			Assert.assertTrue(groups.stream().anyMatch(g -> g.identifier().equals(kickId)));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Deleting a copy on disk hides it from its group when the groups are next read,
	 * and a rebuild of the index agrees.
	 */
	@Test(timeout = 60000)
	public void deletedCopyLeavesTheGroup() throws IOException {
		File root = newRoot();
		File kick = write(root, "kick.wav", "kick-content");
		File kickCopy = write(root, "kick copy.wav", "kick-content");
		write(root, "kick third.wav", "kick-content");

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			library.indexFiles();
			Assert.assertTrue(new File(root, "kick third.wav").delete());
			Assert.assertEquals(canonical(List.of(kick, kickCopy)),
					library.getContentGroups().duplicateGroups().get(0).files());

			Assert.assertTrue(kickCopy.delete());
			Assert.assertTrue(library.getContentGroups().duplicateGroups().isEmpty());

			library.indexFiles();
			Assert.assertTrue(library.getContentGroups().duplicateGroups().isEmpty());
		} finally {
			library.stop(5);
		}
	}

	/** Reading the groups leaves every file in place, byte for byte. */
	@Test(timeout = 60000)
	public void queryOnlyReads() throws IOException {
		File root = newRoot();
		File kick = write(root, "kick.wav", "kick-content");
		File kickCopy = write(root, "kick copy.wav", "kick-content");

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			library.indexFiles();
			Assert.assertEquals(1, library.getContentGroups().duplicateGroups().size());

			Assert.assertEquals("kick-content", Files.readString(kick.toPath()));
			Assert.assertEquals("kick-content", Files.readString(kickCopy.toPath()));
		} finally {
			library.stop(5);
		}
	}

	/** Creates an empty library root that is deleted on exit. */
	private static File newRoot() throws IOException {
		File root = Files.createTempDirectory("audio-library-duplicates-test").toFile();
		root.deleteOnExit();
		return root;
	}

	/** Writes a file under the root; the identifier hashes the bytes, so it need not be a valid WAV. */
	private static File write(File root, String name, String content) throws IOException {
		File file = new File(root, name);
		Files.writeString(file.toPath(), content);
		file.deleteOnExit();
		return file;
	}

	/** Returns the canonical form of each file, ordered by path as group members are. */
	private static List<File> canonical(List<File> files) {
		return files.stream().map(File::toPath).map(path -> {
			try {
				return path.toRealPath().toFile();
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}).sorted(Comparator.comparing(File::getPath)).toList();
	}
}
