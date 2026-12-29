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
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Set;

/**
 * Verifies {@link LibraryFiles}, the file tree and content index an {@link AudioLibrary} resolves
 * identifiers through: that {@link LibraryFiles#rescan} lists each unanalysed item once however
 * many paths hold it, that lookups fall through a missing index entry to the tree, and that
 * forgetting a file removes it from the index without hiding it from the tree.
 */
public class LibraryFilesTest extends TestSuiteBase {

	/**
	 * Creates a fresh library directory, resolved to its canonical path because the tree records
	 * canonical paths.
	 */
	private static File libraryDirectory() throws IOException {
		File root = Files.createTempDirectory("library-files-test").toFile().getCanonicalFile();
		root.deleteOnExit();
		return root;
	}

	/** Writes the given text as the content of a file in the directory and returns the file. */
	private static File write(File dir, String name, String content) throws IOException {
		File file = new File(dir, name);
		Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
		file.deleteOnExit();
		return file;
	}

	/** Returns the content identifier the library assigns to the given text: its MD5 in hex. */
	private static String md5(String content) throws NoSuchAlgorithmException {
		byte[] digest = MessageDigest.getInstance("MD5").digest(content.getBytes(StandardCharsets.UTF_8));
		return String.format("%032x", new BigInteger(1, digest));
	}

	/**
	 * Content stored under two paths is listed once by a rescan, distinct content is listed
	 * separately, files that are not audio are ignored, and the walk installs a new index that
	 * resolves every identifier it found.
	 */
	@Test(timeout = 60000)
	public void rescanListsDuplicatedContentOnceAndInstallsIndex() throws Exception {
		File dir = libraryDirectory();
		write(dir, "a.wav", "shared-content");
		write(dir, "b.wav", "shared-content");
		File distinct = write(dir, "c.wav", "distinct-content");
		write(dir, "notes.txt", "not-audio");

		LibraryFiles files = new LibraryFiles(new FileWaveDataProviderNode(dir));
		long before = files.getIndex().getGeneration();

		LibraryFiles.Scan scan = files.rescan(id -> false);

		Assert.assertEquals(2, scan.unanalysed().size());
		Assert.assertTrue(scan.found().contains(md5("shared-content")));
		Assert.assertTrue(scan.found().contains(md5("distinct-content")));
		Assert.assertFalse(scan.found().contains(md5("not-audio")));

		Assert.assertEquals(before + 1, files.getIndex().getGeneration());
		Assert.assertEquals(distinct, files.getIndex().fileFor(md5("distinct-content")));
		File shared = files.getIndex().fileFor(md5("shared-content"));
		Assert.assertNotNull(shared);
		Assert.assertTrue(shared.getName().equals("a.wav") || shared.getName().equals("b.wav"));
	}

	/**
	 * Content the predicate reports as analysed is left out of the unanalysed list, but is still
	 * recorded in the index the rescan installs.
	 */
	@Test(timeout = 60000)
	public void rescanOmitsAnalysedContentButStillIndexesIt() throws Exception {
		File dir = libraryDirectory();
		File analysed = write(dir, "done.wav", "analysed-content");
		File pending = write(dir, "todo.wav", "pending-content");

		LibraryFiles files = new LibraryFiles(new FileWaveDataProviderNode(dir));
		String analysedId = md5("analysed-content");

		LibraryFiles.Scan scan = files.rescan(analysedId::equals);

		Assert.assertEquals(1, scan.unanalysed().size());
		WaveDataProvider listed = scan.unanalysed().get(0);
		Assert.assertEquals(md5("pending-content"), listed.getIdentifier());
		Assert.assertEquals(pending.getPath(), listed.getKey());
		Assert.assertTrue(scan.found().contains(analysedId));
		Assert.assertEquals(analysed, files.getIndex().fileFor(analysedId));
	}

	/** A rescan of an empty library lists nothing, finds nothing, and still installs an index. */
	@Test(timeout = 60000)
	public void rescanOfEmptyLibraryFindsNothing() throws Exception {
		LibraryFiles files = new LibraryFiles(new FileWaveDataProviderNode(libraryDirectory()));

		LibraryFiles.Scan scan = files.rescan(id -> false);

		Assert.assertTrue(scan.unanalysed().isEmpty());
		Assert.assertFalse(scan.found().contains(md5("anything")));
		Assert.assertTrue(files.getIndex().isPresent());
		Assert.assertEquals(0, files.getIndex().size());
	}

	/**
	 * With no index, {@link LibraryFiles#fileFor} finds a file by searching the tree, and answers
	 * null for blank, null and unknown identifiers.
	 */
	@Test(timeout = 60000)
	public void fileForSearchesTreeWithoutIndex() throws Exception {
		File dir = libraryDirectory();
		File file = write(dir, "only.wav", "only-content");

		LibraryFiles files = new LibraryFiles(new FileWaveDataProviderNode(dir));

		Assert.assertFalse(files.getIndex().isPresent());
		Assert.assertEquals(file, files.fileFor(md5("only-content")));
		Assert.assertEquals(md5("only-content"), files.find(md5("only-content")).getIdentifier());
		Assert.assertNull(files.fileFor(null));
		Assert.assertNull(files.fileFor("  "));
		Assert.assertNull(files.fileFor(md5("missing-content")));
		Assert.assertNull(files.find(md5("missing-content")));
	}

	/**
	 * {@link LibraryFiles#identifiers()} reports each distinct content once and ignores files the
	 * tree does not read; {@link LibraryFiles#indexFiles()} indexes the same set.
	 */
	@Test(timeout = 60000)
	public void identifiersAndIndexFilesCountDistinctContent() throws Exception {
		File dir = libraryDirectory();
		write(dir, "one.wav", "first");
		write(dir, "copy.wav", "first");
		write(dir, "two.wav", "second");
		write(dir, "readme.txt", "ignored");

		LibraryFiles files = new LibraryFiles(new FileWaveDataProviderNode(dir));

		Assert.assertEquals(Set.of(md5("first"), md5("second")), files.identifiers());
		Assert.assertEquals(2, files.indexFiles());
		Assert.assertEquals(2, files.getIndex().size());
	}

	/**
	 * {@link LibraryFiles#ensureIndexed()} walks the tree when only single files have been
	 * indexed, and does not walk it again once a rescan or an earlier call has.
	 */
	@Test(timeout = 60000)
	public void ensureIndexedWalksOnlyWhenNoWalkIsInstalled() throws Exception {
		File dir = libraryDirectory();
		File present = write(dir, "present.wav", "present");
		File single = write(dir, "single.wav", "single");

		LibraryFiles files = new LibraryFiles(new FileWaveDataProviderNode(dir));
		files.indexFile(single);
		files.ensureIndexed();
		Assert.assertEquals(present, files.getIndex().fileFor(md5("present")));

		long before = files.getIndex().getGeneration();
		files.ensureIndexed();
		Assert.assertEquals(before, files.getIndex().getGeneration());

		LibraryFiles rescanned = new LibraryFiles(new FileWaveDataProviderNode(dir));
		rescanned.rescan(id -> false);
		before = rescanned.getIndex().getGeneration();
		rescanned.ensureIndexed();
		Assert.assertEquals(before, rescanned.getIndex().getGeneration());
	}

	/**
	 * Forgetting a file removes it from the index, but a lookup still finds it by searching the
	 * tree while it remains there; forgetting null changes nothing.
	 */
	@Test(timeout = 60000)
	public void forgetRemovesFileFromIndexOnly() throws Exception {
		File dir = libraryDirectory();
		File file = write(dir, "kept.wav", "kept-content");
		String identifier = md5("kept-content");

		LibraryFiles files = new LibraryFiles(new FileWaveDataProviderNode(dir));
		Assert.assertEquals(identifier, files.indexFile(file));
		Assert.assertEquals(file, files.getIndex().fileFor(identifier));

		files.forget(null);
		Assert.assertEquals(file, files.getIndex().fileFor(identifier));

		files.forget(file);
		Assert.assertNull(files.getIndex().fileFor(identifier));
		Assert.assertEquals(file, files.fileFor(identifier));
	}

	/**
	 * An index entry naming a file that has since been deleted does not hide the content: the
	 * lookup falls through to the tree and resolves to the remaining copy. Indexing null indexes
	 * nothing.
	 */
	@Test(timeout = 60000)
	public void staleIndexEntryFallsThroughToTree() throws Exception {
		File dir = libraryDirectory();
		File indexed = write(dir, "first.wav", "copied-content");
		File copy = write(dir, "second.wav", "copied-content");
		String identifier = md5("copied-content");

		LibraryFiles files = new LibraryFiles(new FileWaveDataProviderNode(dir));
		Assert.assertNull(files.indexFile(null));
		Assert.assertFalse(files.getIndex().isPresent());

		Assert.assertEquals(identifier, files.indexFile(indexed));
		Assert.assertEquals(indexed, files.fileFor(identifier));

		Assert.assertTrue(indexed.delete());
		Assert.assertNull(files.getIndex().fileFor(identifier));
		Assert.assertEquals(copy, files.fileFor(identifier));
	}

	/**
	 * A file or directory under the root that is a symbolic link to something outside the root
	 * contributes nothing: no file outside the root is listed, hashed or indexed through it, while
	 * the files that lie under the root are.
	 */
	@Test(timeout = 60000)
	public void linksOutOfTheRootAreNotIndexed() throws Exception {
		File base = libraryDirectory();
		File dir = new File(base, "library");
		File outside = new File(base, "outside");
		Assert.assertTrue(dir.mkdir());
		Assert.assertTrue(outside.mkdir());

		write(dir, "inside.wav", "inside-content");
		File secret = write(outside, "secret.wav", "outside-file-content");
		write(outside, "other.wav", "outside-dir-content");
		Files.createSymbolicLink(new File(dir, "link.wav").toPath(), secret.toPath());
		Files.createSymbolicLink(new File(dir, "elsewhere").toPath(), outside.toPath());

		LibraryFiles files = new LibraryFiles(new FileWaveDataProviderNode(dir));

		Assert.assertEquals(Set.of(md5("inside-content")), files.identifiers());
		LibraryFiles.Scan scan = files.rescan(id -> false);
		Assert.assertEquals(1, scan.unanalysed().size());
		Assert.assertFalse(scan.found().contains(md5("outside-file-content")));
		Assert.assertFalse(scan.found().contains(md5("outside-dir-content")));
		Assert.assertNull(files.fileFor(md5("outside-file-content")));
		Assert.assertNull(files.fileFor(md5("outside-dir-content")));
	}

	/**
	 * A file listed as a plain file under the root and replaced by a symbolic link to a file
	 * outside the root before it is read is not read: the walk neither hashes nor indexes the file
	 * the link now names. The replacement is made after the root is listed and before any listed
	 * entry is read, the window a walk cannot avoid.
	 */
	@Test(timeout = 60000)
	public void fileReplacedByALinkAfterListingIsNotRead() throws Exception {
		File base = libraryDirectory();
		File dir = new File(base, "library");
		File outside = new File(base, "outside");
		Assert.assertTrue(dir.mkdir());
		Assert.assertTrue(outside.mkdir());

		File listed = write(dir, "listed.wav", "listed-content");
		write(dir, "kept.wav", "kept-content");
		File secret = write(outside, "secret.wav", "outside-content");

		FileWaveDataProviderNode root = new FileWaveDataProviderNode(dir) {
			@Override
			public Collection<FileWaveDataProviderNode> getChildren() {
				Collection<FileWaveDataProviderNode> children = super.getChildren();

				try {
					if (!Files.isSymbolicLink(listed.toPath())) {
						Files.delete(listed.toPath());
						Files.createSymbolicLink(listed.toPath(), secret.toPath());
					}
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}

				return children;
			}
		};

		LibraryFiles files = new LibraryFiles(root);
		LibraryFiles.Scan scan = files.rescan(id -> false);

		Assert.assertTrue("the link was put in place", Files.isSymbolicLink(listed.toPath()));
		Assert.assertTrue(scan.found().contains(md5("kept-content")));
		Assert.assertFalse("a file outside the root was indexed", scan.found().contains(md5("outside-content")));
		Assert.assertEquals(1, scan.unanalysed().size());
		Assert.assertEquals(md5("kept-content"), scan.unanalysed().get(0).getIdentifier());
		Assert.assertNull(files.fileFor(md5("outside-content")));
	}
}
