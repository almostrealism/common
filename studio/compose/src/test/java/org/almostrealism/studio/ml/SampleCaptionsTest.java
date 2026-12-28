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

package org.almostrealism.studio.ml;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Tests the parts of {@link SampleCaptions} that do not need a captioner checkpoint: the caption
 * file's persistence, the resume behaviour of {@link SampleCaptions#captionLibrary(File, int)}
 * over samples that are already described, and the command line's rejection of malformed
 * options before any checkpoint is loaded.
 */
public class SampleCaptionsTest extends TestSuiteBase {

	/**
	 * Captions saved to a file that does not exist yet are written in full, leave no temporary
	 * file behind, and are read back unchanged (including non-ASCII text) by a new instance.
	 */
	@Test(timeout = 60000)
	public void saveCreatesFileAndRoundTrips() throws IOException {
		Path dir = Files.createTempDirectory("sample-captions");
		File file = dir.resolve("captions.json").toFile();
		Files.writeString(file.toPath(), "{\"a/kick.wav\":\"A punchy kick — dry\"}", StandardCharsets.UTF_8);

		SampleCaptions captions = new SampleCaptions(file, null, SampleCaptions.DEFAULT_TOKENS);
		Assert.assertEquals("A punchy kick — dry", captions.getCaptions().get("a/kick.wav"));

		Files.delete(file.toPath());
		captions.save();
		Assert.assertTrue(file.exists());
		Assert.assertFalse(dir.resolve("captions.json.tmp").toFile().exists());

		SampleCaptions reread = new SampleCaptions(file, null, SampleCaptions.DEFAULT_TOKENS);
		Assert.assertEquals(Map.of("a/kick.wav", "A punchy kick — dry"), reread.getCaptions());

		captions.save();
		Assert.assertEquals(Map.of("a/kick.wav", "A punchy kick — dry"),
				new SampleCaptions(file, null, SampleCaptions.DEFAULT_TOKENS).getCaptions());
	}

	/**
	 * A caption file that does not exist opens as empty and is not created until it is saved,
	 * and an empty JSON file opens as empty rather than failing.
	 */
	@Test(timeout = 60000)
	public void missingOrEmptyFileOpensEmpty() throws IOException {
		Path dir = Files.createTempDirectory("sample-captions");
		File missing = dir.resolve("missing.json").toFile();
		Assert.assertTrue(new SampleCaptions(missing, null, 1).getCaptions().isEmpty());
		Assert.assertFalse(missing.exists());

		File empty = dir.resolve("empty.json").toFile();
		Files.writeString(empty.toPath(), "", StandardCharsets.UTF_8);
		Assert.assertTrue(new SampleCaptions(empty, null, 1).getCaptions().isEmpty());
	}

	/**
	 * A library whose audio files are all described already is resumed without captioning
	 * anything (so the captioner is never consulted), files that are not audio are ignored, and a
	 * count of zero captions nothing even when samples lack captions.
	 */
	@Test(timeout = 60000)
	public void captionLibrarySkipsDescribedSamples() throws IOException {
		Path root = Files.createTempDirectory("sample-library");
		Files.createDirectories(root.resolve("drums"));
		Files.writeString(root.resolve("drums/kick.wav"), "not read", StandardCharsets.UTF_8);
		Files.writeString(root.resolve("notes.txt"), "not audio", StandardCharsets.UTF_8);

		File file = Files.createTempDirectory("sample-captions").resolve("captions.json").toFile();
		String key = root.relativize(root.resolve("drums/kick.wav")).toString();
		Files.writeString(file.toPath(), "{\"" + key + "\":\"A kick\"}", StandardCharsets.UTF_8);

		SampleCaptions captions = new SampleCaptions(file, null, 1);
		Assert.assertEquals(0, captions.captionLibrary(root.toFile(), Integer.MAX_VALUE));
		Assert.assertEquals(Map.of(key, "A kick"), captions.getCaptions());

		Files.writeString(root.resolve("drums/snare.wav"), "not read", StandardCharsets.UTF_8);
		Assert.assertEquals(0, captions.captionLibrary(root.toFile(), 0));
		Assert.assertEquals(1, captions.getCaptions().size());
	}

	/**
	 * An option given without a value is rejected before any checkpoint is loaded, rather than
	 * silently ignored.
	 */
	@Test(timeout = 60000)
	public void mainRejectsOptionWithoutValue() throws IOException {
		assertMainRejects(IllegalArgumentException.class, "Option --count has no value",
				"checkpoint", "samples", "captions.json", "--count");
	}

	/** An option the command does not know is rejected before any checkpoint is loaded. */
	@Test(timeout = 60000)
	public void mainRejectsUnknownOption() throws IOException {
		assertMainRejects(IllegalArgumentException.class, "Unknown option --speed",
				"checkpoint", "samples", "captions.json", "--speed", "2");
	}

	/**
	 * A negative count is refused, rather than captioning nothing without saying why: by
	 * {@link SampleCaptions#captionLibrary(File, int)} before the library is listed, and by the
	 * command line before any checkpoint is loaded.
	 */
	@Test(timeout = 60000)
	public void negativeCountIsRefused() throws IOException {
		File file = Files.createTempDirectory("sample-captions").resolve("captions.json").toFile();
		File missingRoot = new File(file.getParentFile(), "no-such-library");
		SampleCaptions captions = new SampleCaptions(file, null, 1);
		for (int count : new int[] { -1, Integer.MIN_VALUE }) {
			try {
				captions.captionLibrary(missingRoot, count);
				Assert.fail("captionLibrary accepted a count of " + count);
			} catch (IllegalArgumentException e) {
				Assert.assertEquals("Cannot caption " + count + " samples", e.getMessage());
			}
		}

		Assert.assertFalse(file.exists());
		assertMainRejects(IllegalArgumentException.class, "Cannot caption -1 samples",
				"checkpoint", "samples", "captions.json", "--count", "-1");
	}

	/**
	 * Captions are saved with their paths in sorted order, keep markup characters and quotes
	 * intact through a save and a read, and the same captions always save to the same text.
	 */
	@Test(timeout = 60000)
	public void saveIsSortedAndPreservesMarkup() throws IOException {
		Path dir = Files.createTempDirectory("sample-captions");
		File file = dir.resolve("captions.json").toFile();
		Files.writeString(file.toPath(), "{\"z/snare.wav\":\"<b>tight</b> & \\\"bright\\\"\",\"a/kick.wav\":\"low\"}",
				StandardCharsets.UTF_8);

		new SampleCaptions(file, null, 1).save();
		String saved = Files.readString(file.toPath(), StandardCharsets.UTF_8);
		Assert.assertTrue(saved, saved.indexOf("a/kick.wav") < saved.indexOf("z/snare.wav"));
		Assert.assertEquals(Map.of("a/kick.wav", "low", "z/snare.wav", "<b>tight</b> & \"bright\""),
				new SampleCaptions(file, null, 1).getCaptions());

		new SampleCaptions(file, null, 1).save();
		Assert.assertEquals(saved, Files.readString(file.toPath(), StandardCharsets.UTF_8));
	}

	/**
	 * A caption file that is not valid JSON, or is JSON but not an object, is refused when it is
	 * opened, so that its contents are never overwritten by a later save.
	 */
	@Test(timeout = 60000)
	public void malformedFileIsRefused() throws IOException {
		Path dir = Files.createTempDirectory("sample-captions");
		File file = dir.resolve("captions.json").toFile();
		for (String contents : new String[] { "[\"a/kick.wav\"]", "\"a/kick.wav\"", "{\"a/kick.wav\":}" }) {
			Files.writeString(file.toPath(), contents, StandardCharsets.UTF_8);
			try {
				new SampleCaptions(file, null, 1);
				Assert.fail("A caption file holding " + contents + " was opened");
			} catch (IOException expected) {
				Assert.assertNotNull(expected.getMessage());
			}
		}
	}

	/** A malformed numeric option value is rejected before any checkpoint is loaded. */
	@Test(timeout = 60000)
	public void mainRejectsMalformedCount() throws IOException {
		assertMainRejects(NumberFormatException.class, "For input string: \"many\"",
				"checkpoint", "samples", "captions.json", "--count", "many");
	}

	/**
	 * Asserts that {@link SampleCaptions#main(String[])} rejects its arguments with an exception
	 * of the given type and message.
	 *
	 * @param type    the type of exception expected
	 * @param message the message expected
	 * @param args    the command line
	 * @param <E>     the type of exception expected
	 * @throws IOException if the command unexpectedly reaches the checkpoint and fails to read it
	 */
	private static <E extends RuntimeException> void assertMainRejects(Class<E> type, String message,
																	   String... args) throws IOException {
		try {
			SampleCaptions.main(args);
		} catch (RuntimeException e) {
			Assert.assertEquals(type, e.getClass());
			Assert.assertEquals(message, e.getMessage());
			return;
		}

		Assert.fail("SampleCaptions accepted " + String.join(" ", args));
	}
}
