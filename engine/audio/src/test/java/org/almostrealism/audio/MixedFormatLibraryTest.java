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

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.audio.format.test.AudioFormatFixtures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A library rooted at a folder of mixed formats analyses every audio file: a
 * WAV, an AIFF, a FLAC and an MP3 each produce {@link WaveDetails} (none is
 * skipped as unreadable) carrying frequency analysis and the file's native
 * channel count, while the non-audio file and a damaged FLAC beside them are
 * skipped without failing the scan.
 */
public class MixedFormatLibraryTest extends TestSuiteBase {

	/**
	 * Every format in a mixed folder is analysed after a refresh.
	 *
	 * @throws Exception if the library fails
	 */
	@Test(timeout = 180000)
	public void mixedFolderAnalysesEveryFormat() throws Exception {
		Path root = Files.createTempDirectory("mixed-format-library");
		List<File> audio = List.of(
				AudioFormatFixtures.copy(AudioFormatFixtures.STEREO_WAV, root, "tone.wav"),
				AudioFormatFixtures.copy(AudioFormatFixtures.MONO_AIFF, root, "tone.aiff"),
				AudioFormatFixtures.copy(AudioFormatFixtures.STEREO_FLAC, root, "tone.flac"),
				AudioFormatFixtures.copy(AudioFormatFixtures.MONO_MP3, root, "tone.mp3"));
		Files.writeString(root.resolve("readme.txt"), "not audio");
		File broken = AudioFormatFixtures.write(root, "broken.flac",
				"not a flac stream".getBytes(StandardCharsets.US_ASCII));

		AudioLibrary library = new AudioLibrary(root.toFile(), 44100);
		try {
			library.refresh().get(120, TimeUnit.SECONDS);

			for (File f : audio) {
				WaveDetails details = library.getDetailsForFileAwait(f.getAbsolutePath(), false);
				Assert.assertNotNull(f.getName() + " was not analysed", details);

				Assert.assertTrue(f.getName(), details.getFrameCount() > 0);
				Assert.assertTrue(f.getName() + " should carry frequency analysis",
						details.getFreqFrameCount() > 0);
				Assert.assertEquals(f.getName(), AudioFileType.readHeader(f).getChannelCount(),
						details.getChannelCount());
			}

			Assert.assertNull("A damaged file is skipped as unreadable, not analysed",
					library.getDetailsForFileAwait(broken.getAbsolutePath(), false));
		} finally {
			library.stop(5);
		}
	}
}
