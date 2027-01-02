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

package org.almostrealism.io;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests {@link CompleteFileWrite}: a write that is cut short part way leaves no file under
 * the target's name (or the old one, for a replacing write), a new file never replaces a
 * file that is already there, and a replacing write does.
 */
public class CompleteFileWriteTest {
	/** The folder the test writes in. */
	private Path folder;

	/** Creates the folder. */
	@Before
	public void setUp() throws IOException {
		folder = Files.createTempDirectory("complete-file-write");
	}

	/** Deletes the folder. */
	@After
	public void tearDown() throws IOException {
		try (Stream<Path> entries = Files.walk(folder)) {
			entries.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
		}
	}

	/** Lists the folder's entries by name. */
	private List<String> entries() throws IOException {
		try (Stream<Path> entries = Files.list(folder)) {
			return entries.map(p -> p.getFileName().toString()).sorted().toList();
		}
	}

	/**
	 * A write that fails after writing half of its content (as a copy cut short by the
	 * application quitting, or a full disk, would) leaves neither the target nor a partial
	 * file behind.
	 *
	 * @throws IOException if the folder cannot be listed
	 */
	@Test(timeout = 60000)
	public void writeCutShortLeavesNothing() throws IOException {
		Path target = folder.resolve("Kick.wav");

		try {
			CompleteFileWrite.newFile(target).write(partial -> {
				try (OutputStream out = Files.newOutputStream(partial)) {
					out.write(new byte[4096]);
				}
				throw new IOException("cut short");
			});
			fail("the failure is reported");
		} catch (IOException e) {
			assertEquals("cut short", e.getMessage());
		}

		assertFalse("no truncated file under the target's name", Files.exists(target));
		assertEquals(List.of(), entries());
	}

	/**
	 * A complete copy appears under the target's name with all its content, and the
	 * partial file it was written through is gone.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void completeCopyIsPublished() throws IOException {
		Path source = Files.write(folder.resolve("source.bin"), new byte[] { 1, 2, 3, 4 });
		Path target = folder.resolve("Copy.wav");

		CompleteFileWrite.newFile(target).write(CompleteFileWrite.copyOf(source));

		assertArrayEquals(new byte[] { 1, 2, 3, 4 }, Files.readAllBytes(target));
		assertEquals(List.of("Copy.wav", "source.bin"), entries());
	}

	/**
	 * Text replaces what is under the target's name, encoded as UTF-8, and the partial
	 * file it was written through is gone.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void textReplacesTheTarget() throws IOException {
		Path target = Files.writeString(folder.resolve("notes.json"), "old");

		CompleteFileWrite.replacing(target).write(CompleteFileWrite.text("{\"word\": \"été\"}\n"));

		assertEquals("{\"word\": \"été\"}\n", Files.readString(target, StandardCharsets.UTF_8));
		assertEquals(List.of("notes.json"), entries());
	}

	/**
	 * A file already under the target's name (for example one handed to another
	 * application earlier) is never replaced.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void existingFileIsNeverReplaced() throws IOException {
		Path source = Files.write(folder.resolve("source.bin"), new byte[] { 9, 9 });
		Path target = Files.write(folder.resolve("Taken.wav"), new byte[] { 1 });

		try {
			CompleteFileWrite.newFile(target).write(CompleteFileWrite.copyOf(source));
			fail("the existing file is reported");
		} catch (FileAlreadyExistsException expected) {
			assertArrayEquals(new byte[] { 1 }, Files.readAllBytes(target));
		}

		assertEquals(List.of("Taken.wav", "source.bin"), entries());
	}

	/**
	 * On a file system without hard links (here a ZIP file's), a new file is still
	 * published complete and still never replaces one, and a failure to publish carries
	 * the reason the link could not be made.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void newFileWithoutHardLinksNeverReplaces() throws IOException {
		Path source = Files.write(folder.resolve("source.bin"), new byte[] { 1, 2, 3 });
		Path other = Files.write(folder.resolve("other.bin"), new byte[] { 9 });

		try (FileSystem zip = FileSystems.newFileSystem(folder.resolve("fs.zip"), Map.of("create", "true"))) {
			Path target = zip.getPath("/Kick.wav");
			CompleteFileWrite.newFile(target).write(CompleteFileWrite.copyOf(source));
			assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(target));

			try {
				CompleteFileWrite.newFile(target).write(CompleteFileWrite.copyOf(other));
				fail("the existing file is reported");
			} catch (FileAlreadyExistsException expected) {
				assertEquals("the link's failure is reported too", 1, expected.getSuppressed().length);
			}

			assertArrayEquals(new byte[] { 1, 2, 3 }, Files.readAllBytes(target));
			try (Stream<Path> entries = Files.list(zip.getPath("/"))) {
				assertEquals("no partial file is left", 1, entries.count());
			}
		}
	}

	/**
	 * A replacing write puts the new content in place of the old, rather than appending
	 * to it, and leaves only the file.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void replacingWriteReplacesExistingFile() throws IOException {
		Path target = folder.resolve("records.jsonl");
		Files.writeString(target, "old content that is longer than the new one\n", StandardCharsets.UTF_8);

		CompleteFileWrite.replacing(target).write(partial -> Files.writeString(partial, "new\n", StandardCharsets.UTF_8));

		assertEquals("new\n", Files.readString(target, StandardCharsets.UTF_8));
		assertEquals(List.of("records.jsonl"), entries());
	}

	/**
	 * A replacing write that fails part way leaves the old file untouched and no partial
	 * file behind.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void failedReplacingWriteKeepsOldFile() throws IOException {
		Path target = folder.resolve("split.json");
		Files.writeString(target, "kept\n", StandardCharsets.UTF_8);

		try {
			CompleteFileWrite.replacing(target).write(partial -> {
				Files.writeString(partial, "half", StandardCharsets.UTF_8);
				throw new IOException("disk full");
			});
			fail("the failure is reported");
		} catch (IOException expected) {
			assertEquals("disk full", expected.getMessage());
		}

		assertEquals("kept\n", Files.readString(target, StandardCharsets.UTF_8));
		assertEquals(List.of("split.json"), entries());
	}

	/**
	 * A writer that writes nothing makes publishing fail, and nothing is left behind.
	 *
	 * @throws IOException if the folder cannot be listed
	 */
	@Test(timeout = 60000)
	public void writerThatWritesNothingFails() throws IOException {
		Path target = folder.resolve("examples.jsonl");

		try {
			CompleteFileWrite.replacing(target).write(partial -> { });
			fail("Publishing a partial file that was never written must fail");
		} catch (IOException expected) {
			// The partial file does not exist, so it cannot be published
		}

		assertFalse(Files.exists(target));
		assertEquals(List.of(), entries());
	}

	/**
	 * Partial file names are hidden, beside the target, unique, and never have the form
	 * (identifier.extension) of a file named after its content, or the target's extension.
	 */
	@Test(timeout = 60000)
	public void partialNameIsHiddenAndUnique() {
		Path target = folder.resolve("0123456789abcdef0123456789abcdef.wav");
		Path first = CompleteFileWrite.newFile(target).partial();
		Path second = CompleteFileWrite.replacing(target).partial();

		assertEquals(target.getParent(), first.getParent());
		assertNotEquals(first, second);

		String name = first.getFileName().toString();
		assertTrue(name, name.startsWith("."));
		assertTrue(name, name.endsWith(".part"));
		assertFalse(name, name.matches("[0-9a-f]{32}\\.[^.]+"));
		assertFalse("a partial file is not taken for a file of the target's format", name.endsWith(".wav"));
	}

	/**
	 * Every partial file name is recognised as one, and the names of files a reader uses
	 * (the target, another hidden file, a file merely ending in {@code .part}) are not.
	 */
	@Test(timeout = 60000)
	public void partialNamesAreRecognised() {
		Path target = folder.resolve("progress.json");
		assertTrue(CompleteFileWrite.isPartial(CompleteFileWrite.replacing(target).partial()));
		assertTrue(CompleteFileWrite.isPartial(CompleteFileWrite.newFile(target).partial()));

		for (String name : List.of("progress.json", "0123456789abcdef0123456789abcdef.wav", ".DS_Store",
				"adapter.part", ".part", ".")) {
			assertFalse(name, CompleteFileWrite.isPartial(target.resolveSibling(name)));
		}

		assertFalse("a root has no file name", CompleteFileWrite.isPartial(target.getRoot()));
	}

	/**
	 * A file whose name is as long as the file system allows can still be written: the
	 * partial file's name is not made from the target's, so it never exceeds the limit.
	 *
	 * @throws IOException if the file cannot be written
	 */
	@Test(timeout = 60000)
	public void longestNameCanBeWritten() throws IOException {
		Path source = Files.write(folder.resolve("source.bin"), new byte[] { 1, 2, 3 });
		String name = "a".repeat(251) + ".wav";

		CompleteFileWrite.newFile(folder.resolve(name)).write(CompleteFileWrite.copyOf(source));
		CompleteFileWrite.replacing(folder.resolve(name)).write(CompleteFileWrite.copyOf(source));

		assertEquals(List.of(name, "source.bin"), entries());
	}
}
