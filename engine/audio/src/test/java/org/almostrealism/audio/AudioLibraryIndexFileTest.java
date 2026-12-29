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
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

/**
 * Verifies that {@link AudioLibrary#indexFile(File)} indexes a single file the
 * library has just been given, so it resolves by content through
 * {@link AudioLibrary#indexedFileFor(String)} before the next full
 * {@link AudioLibrary#refresh()} — which, for a large library, is many minutes
 * away.
 */
public class AudioLibraryIndexFileTest extends TestSuiteBase {

	/**
	 * A file handed to the library is immediately resolvable by its content
	 * identifier through the index, and indexing advances the generation.
	 */
	@Test(timeout = 60000)
	public void indexedFileResolvesByContentImmediately() throws IOException {
		File root = Files.createTempDirectory("audio-library-index-test").toFile();
		root.deleteOnExit();

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			File file = new File(root, "added.wav");
			Files.write(file.toPath(), "wave-content".getBytes());

			long before = library.getIndexGeneration();
			String identifier = library.indexFile(file);

			Assert.assertNotNull("indexFile returned no identifier", identifier);
			Assert.assertEquals(file, library.indexedFileFor(identifier));
			Assert.assertEquals(before + 1, library.getIndexGeneration());
		} finally {
			library.stop(5);
		}
	}

	/** A null file indexes nothing and resolves to no identifier. */
	@Test(timeout = 60000)
	public void indexingNullFileIndexesNothing() throws IOException {
		File root = Files.createTempDirectory("audio-library-index-test").toFile();
		root.deleteOnExit();

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			long before = library.getIndexGeneration();
			Assert.assertNull(library.indexFile(null));
			Assert.assertEquals(before, library.getIndexGeneration());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A file that is not there has no content identifier to index under, so
	 * indexing it returns no identifier and leaves the generation untouched —
	 * the unreadable-file case the method documents.
	 */
	@Test(timeout = 60000)
	public void indexingUnreadableFileIndexesNothing() throws IOException {
		File root = Files.createTempDirectory("audio-library-index-test").toFile();
		root.deleteOnExit();

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			File missing = new File(root, "not-there.wav");

			long before = library.getIndexGeneration();
			Assert.assertNull(library.indexFile(missing));
			Assert.assertEquals(before, library.getIndexGeneration());
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A path given new content after its identity was cached is indexed under the
	 * content it holds now, with no forgetting by the caller, and the identifier of
	 * the content that left the path no longer resolves to it. Once the path can no
	 * longer be read, indexing it again drops it from the index.
	 */
	@Test(timeout = 60000)
	public void aRewrittenPathIsIndexedUnderItsCurrentContent() throws IOException {
		File root = Files.createTempDirectory("audio-library-index-test").toFile();
		root.deleteOnExit();

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			File file = new File(root, "placed.wav");
			Files.write(file.toPath(), "old-content".getBytes());
			String old = library.indexFile(file);
			Assert.assertEquals(old, new FileWaveDataProvider(file).getIdentifier());

			Files.write(file.toPath(), "new-content".getBytes());
			String current = library.indexFile(file);

			Assert.assertEquals(FileWaveDataProvider.computeIdentifier(file), current);
			Assert.assertNotEquals(old, current);
			Assert.assertEquals(file, library.indexedFileFor(current));
			Assert.assertNull("the old content left the path", library.indexedFileFor(old));

			Assert.assertTrue(file.delete());
			Assert.assertNull(library.indexFile(file));
			Assert.assertNull("an unreadable path is not indexed", library.indexedFileFor(current));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A file rewritten in place since it was indexed is indexed again under the content
	 * it holds now, and a lookup of what it held before no longer returns it once
	 * confirmed.
	 */
	@Test(timeout = 60000)
	public void rewrittenFileIsIndexedByItsCurrentContent() throws IOException {
		File root = Files.createTempDirectory("audio-library-index-test").toRealPath().toFile();
		root.deleteOnExit();

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			File file = new File(root, "rewritten.wav");
			Files.write(file.toPath(), "first-content".getBytes());
			String first = library.indexFile(file);
			Assert.assertEquals(file, library.confirmedFileFor(first));

			Files.write(file.toPath(), "second-content".getBytes());
			Assert.assertNull("the old content is not in the library any more", library.confirmedFileFor(first));

			String second = library.indexFile(file);
			Assert.assertNotEquals("the file was identified by its old content", first, second);
			Assert.assertEquals(file, library.confirmedFileFor(second));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A lookup limited to the files a caller accepts passes over a copy it does not
	 * accept, whether the copies are indexed or found by searching the tree, and
	 * resolves to nothing when no copy is accepted.
	 */
	@Test(timeout = 60000)
	public void aLookupPassesOverCopiesTheCallerDoesNotAccept() throws IOException {
		File root = Files.createTempDirectory("audio-library-index-test").toFile().getCanonicalFile();
		root.deleteOnExit();

		File first = new File(root, "a.wav");
		File second = new File(root, "b.wav");
		Files.write(first.toPath(), "wave-content".getBytes());
		Files.write(second.toPath(), "wave-content".getBytes());

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			String identifier = new FileWaveDataProvider(first).getIdentifier();

			for (File accepted : List.of(first, second)) {
				Assert.assertEquals("found by searching the tree", accepted, library.fileFor(identifier, accepted::equals));
			}

			library.indexFile(first);
			Assert.assertNull("the index holds no accepted copy", library.indexedFileFor(identifier, second::equals));
			Assert.assertEquals("a copy the index lacks is still found", second, library.fileFor(identifier, second::equals));

			library.indexFile(second);
			Assert.assertEquals(first, library.indexedFileFor(identifier));
			Assert.assertEquals(second, library.indexedFileFor(identifier, second::equals));
			Assert.assertNull(library.fileFor(identifier, file -> false));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Indexing single files does not make the index complete: only a walk of the tree
	 * does, and it stays so as files are indexed and forgotten until it is discarded.
	 */
	@Test(timeout = 60000)
	public void onlyAWalkOfTheTreeCompletesTheIndex() throws IOException {
		File root = Files.createTempDirectory("audio-library-index-test").toFile();
		root.deleteOnExit();

		File file = new File(root, "added.wav");
		Files.write(file.toPath(), "wave-content".getBytes());

		AudioLibrary library = new AudioLibrary(root, 44100);

		try {
			Assert.assertFalse(library.isFileIndexComplete());
			library.indexFile(file);
			Assert.assertEquals(1, library.getIndexedFileCount());
			Assert.assertFalse("one file was indexed, not the tree", library.isFileIndexComplete());

			library.indexFiles();
			Assert.assertTrue(library.isFileIndexComplete());
			library.forgetFile(file);
			library.indexFile(file);
			Assert.assertTrue(library.isFileIndexComplete());

			library.clearFileIndex();
			Assert.assertFalse(library.isFileIndexComplete());
		} finally {
			library.stop(5);
		}
	}
}
