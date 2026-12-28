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

import org.almostrealism.io.archive.ArchiveEntry;
import org.almostrealism.io.archive.ArchiveReport.Entry;
import org.almostrealism.io.archive.ArchiveReport.Reason;
import org.almostrealism.util.TestSuiteBase;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The shared fixture of the {@link SamplePackArchive} tests: a fresh library root,
 * generated WAV content, archives built with {@link ZipOutputStream} (no binary
 * fixtures are checked in), and the queries the tests make of an import's report
 * and of the file system.
 */
public abstract class SamplePackArchiveTestBase extends TestSuiteBase {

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
	static ArchiveEntry find(List<ArchiveEntry> catalogue, String name) {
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
	static boolean hasReason(List<Entry> entries, Reason reason) {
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
	static long countMatching(Path dir, String fragment) throws IOException {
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
}
