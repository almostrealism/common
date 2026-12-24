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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.audio.format.test.AudioFormatFixtures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Verifies {@link FileWaveDataProviderNode#isSupported(String)}, the single
 * definition of "an audio file the library reads" shared by the file tree and by
 * sample-pack import.
 */
public class FileWaveDataProviderNodeTest extends TestSuiteBase {

	/**
	 * A {@code .wav} name is supported regardless of case, a name shorter than the
	 * extension is handled without throwing, a staged {@code .part} and a
	 * {@code .zip} are not supported, and a null name is not supported.
	 */
	@Test(timeout = 60000)
	public void supportIsCaseInsensitiveWavExtension() {
		Assert.assertTrue(FileWaveDataProviderNode.isSupported("a.wav"));
		Assert.assertTrue(FileWaveDataProviderNode.isSupported("A.WAV"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported("x"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported("a.wav.part"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported("pack.zip"));
		Assert.assertFalse(FileWaveDataProviderNode.isSupported(null));
	}

	/**
	 * Every extension in the shared supported list passes the gate in any letter
	 * case — AIFF ({@code .aif}, {@code .aiff}, {@code .aifc}), FLAC and MP3 as
	 * well as WAV — and formats outside the list (OGG, M4A, MIDI, text) do not.
	 */
	@Test(timeout = 60000)
	public void supportCoversEveryReadableFormat() {
		for (String name : List.of("a.wav", "a.aif", "a.aiff", "a.aifc", "a.flac", "a.mp3",
				"B.AIF", "B.AIFF", "B.FLAC", "B.Mp3", "dir.flac/x.wav")) {
			Assert.assertTrue(name, FileWaveDataProviderNode.isSupported(name));
		}

		for (String name : List.of("a.ogg", "a.m4a", "a.mid", "a.txt", "a.flac.part", "flac", "mp3")) {
			Assert.assertFalse(name, FileWaveDataProviderNode.isSupported(name));
		}

		Assert.assertEquals(Set.of(".wav", ".aif", ".aiff", ".aifc", ".flac", ".mp3"),
				AudioFileType.supportedExtensions());
	}

	/**
	 * Scanning a folder holding one file of each format plus a non-audio file
	 * yields a readable provider for every audio file and none for the text file,
	 * without error.
	 *
	 * @throws IOException if the fixtures cannot be copied
	 */
	@Test(timeout = 60000)
	public void mixedFormatFolderYieldsProvidersForAudioOnly() throws IOException {
		Path dir = Files.createTempDirectory("mixed-format-scan");
		AudioFormatFixtures.copy(AudioFormatFixtures.STEREO_WAV, dir, "a.wav");
		AudioFormatFixtures.copy(AudioFormatFixtures.STEREO_AIFF, dir, "b.aiff");
		AudioFormatFixtures.copy(AudioFormatFixtures.MONO_FLAC, dir, "c.flac");
		AudioFormatFixtures.copy(AudioFormatFixtures.STEREO_MP3, dir, "d.mp3");
		Files.writeString(dir.resolve("notes.txt"), "not audio");

		Map<String, FileWaveDataProvider> providers = new TreeMap<>();
		for (FileWaveDataProviderNode child : new FileWaveDataProviderNode(dir.toFile()).getChildren()) {
			FileWaveDataProvider provider = child.get();
			if (provider != null) providers.put(child.getName(), provider);
		}

		Assert.assertEquals(List.of("a.wav", "b.aiff", "c.flac", "d.mp3"), List.copyOf(providers.keySet()));
		for (Map.Entry<String, FileWaveDataProvider> entry : providers.entrySet()) {
			Assert.assertTrue(entry.getKey(), entry.getValue().isReadable());
			Assert.assertTrue(entry.getKey(), entry.getValue().getCountLong() > 0);
		}
	}

	/**
	 * A walk of a library root never leaves it through a symbolic link and never
	 * loops on one: a link to a directory outside the root, a link to a file outside
	 * it, a link back to the root and a link from a subdirectory to its parent are
	 * all left alone. The walk finds exactly the audio files that lie under the root,
	 * once each, and nothing it passes is deleted or changed.
	 *
	 * @throws IOException if the fixtures or links cannot be created
	 */
	@Test(timeout = 60000)
	public void walkDoesNotFollowSymbolicLinks() throws IOException {
		Path base = Files.createTempDirectory("symlink-walk");
		Path root = Files.createDirectories(base.resolve("library"));
		Path sub = Files.createDirectories(root.resolve("sub"));
		Path outside = Files.createDirectories(base.resolve("outside"));

		AudioFormatFixtures.copy(AudioFormatFixtures.STEREO_WAV, root, "in-root.wav");
		AudioFormatFixtures.copy(AudioFormatFixtures.STEREO_WAV, sub, "in-sub.wav");
		AudioFormatFixtures.copy(AudioFormatFixtures.MONO_FLAC, outside, "outside.flac");
		byte[] outsideBytes = Files.readAllBytes(outside.resolve("outside.flac"));

		Files.createSymbolicLink(root.resolve("outside-dir"), outside);
		Files.createSymbolicLink(root.resolve("outside-file.flac"), outside.resolve("outside.flac"));
		Files.createSymbolicLink(root.resolve("loop"), root);
		Files.createSymbolicLink(sub.resolve("up"), sub.getParent());

		List<String> found = new FileWaveDataProviderNode(root.toFile()).children()
				.map(FileWaveDataProviderNode::get)
				.filter(Objects::nonNull)
				.map(FileWaveDataProvider::getKey)
				.sorted().toList();

		Assert.assertEquals(List.of(
				root.resolve("in-root.wav").toFile().getCanonicalPath(),
				sub.resolve("in-sub.wav").toFile().getCanonicalPath()), found);

		Assert.assertArrayEquals("a file reached through a link is left unchanged",
				outsideBytes, Files.readAllBytes(outside.resolve("outside.flac")));
		for (Path link : List.of(root.resolve("outside-dir"), root.resolve("outside-file.flac"),
				root.resolve("loop"), sub.resolve("up"))) {
			Assert.assertTrue("link left in place: " + link, Files.isSymbolicLink(link));
		}
	}

	/**
	 * A directory whose entries cannot be listed has no children, so a walk from it
	 * visits only the directory itself and finds no provider, rather than failing. The directory is modelled by a file
	 * that reports being a directory but lists nothing, which is what an unreadable
	 * directory reports for any user, so the outcome does not depend on who runs
	 * the test.
	 */
	@Test(timeout = 60000)
	public void unlistableDirectoryHasNoChildren() {
		File unlistable = new File("unlistable-library") {
			@Override
			public boolean isDirectory() { return true; }

			@Override
			public File[] listFiles() { return null; }
		};

		FileWaveDataProviderNode node = new FileWaveDataProviderNode(unlistable);
		Assert.assertFalse(node.isLeaf());
		Assert.assertTrue(node.getChildren().isEmpty());
		Assert.assertEquals("a walk visits only the directory itself",
				List.of(node), node.children().toList());
		Assert.assertNull(node.get());
	}
}
