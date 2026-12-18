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

package org.almostrealism.audio.format.test;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.format.AudioFileHeader;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.assertFails;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.channel;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.file;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.id3v1;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.id3v2;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.join;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.peak;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.write;

/**
 * An MP3 whose frame walk meets something other than a frame header in the
 * middle of the stream is never read as ending there: an embedded ID3v2 tag
 * between two runs of frames (as concatenated files carry) is skipped and both
 * runs are counted and decoded, while a damaged frame sync is rejected with an
 * {@link IOException} by the header read, validation and decode alike, instead
 * of importing only the audio before it.
 */
public class Mp3StreamContinuityTest extends TestSuiteBase {

	/**
	 * Offset of the fourth of the stereo fixture's six (variable bitrate) frames,
	 * so that three intact frames precede it.
	 */
	private static final int FOURTH_FRAME = 2087;

	/**
	 * Two runs of the stereo fixture's frames with an ID3v2 tag between them, and
	 * a leading and trailing tag around them, report and decode the frames of
	 * both runs, and the second run decodes to audio rather than silence.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void embeddedId3v2TagIsSkipped() throws IOException {
		Path dir = Files.createTempDirectory("embedded-id3-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount();

		File joined = write(dir, "joined.mp3",
				join(join(id3v2(64), mp3), join(join(id3v2(500), mp3), id3v1())));

		AudioFileHeader header = AudioFileType.readHeader(joined);
		Assert.assertEquals(2 * single, header.getFrameCount());
		Assert.assertEquals(2 * single, AudioFileType.MP3.validateAs(joined).getFrameCount());

		WaveData data = WaveData.load(joined);
		Assert.assertEquals(2 * single, data.getFrameCount());

		for (int c = 0; c < 2; c++) {
			double[] samples = channel(data, c);
			double first = peak(Arrays.copyOfRange(samples, 0, (int) single));
			double second = peak(Arrays.copyOfRange(samples, (int) single, samples.length));
			Assert.assertTrue("first run should be audible: " + first, first > 0.05);
			Assert.assertTrue("second run should be audible: " + second + " vs " + first, second > first / 2);
		}
	}

	/**
	 * An ID3v2 tag appended after the last frame ends the stream like a trailing
	 * ID3v1 tag does, without adding or losing frames.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void appendedId3v2TagEndsTheStream() throws IOException {
		Path dir = Files.createTempDirectory("appended-id3-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount();

		File appended = write(dir, "appended.mp3", join(mp3, id3v2(200)));
		Assert.assertEquals(single, AudioFileType.readHeader(appended).getFrameCount());
		Assert.assertEquals(single, WaveData.load(appended).getFrameCount());
	}

	/**
	 * A corrupted sync byte between two runs of frames, or inside the first run,
	 * makes the header read, validation and decode all fail with an
	 * {@link IOException}, so import rejects the file instead of keeping only the
	 * frames before the damage.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void damagedSyncIsRejected() throws IOException {
		Path dir = Files.createTempDirectory("damaged-sync-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		Assert.assertEquals((byte) 0xFF, mp3[0]);
		Assert.assertEquals((byte) 0xFF, mp3[FOURTH_FRAME]);

		byte[] betweenRuns = join(mp3, mp3);
		betweenRuns[mp3.length] = 0x00;

		byte[] withinRun = join(mp3, mp3);
		withinRun[FOURTH_FRAME] = 0x00;

		for (byte[] bytes : new byte[][] { betweenRuns, withinRun }) {
			File damaged = write(dir, "damaged-" + Arrays.hashCode(bytes) + ".mp3", bytes);
			assertDamaged(damaged);
		}
	}

	/**
	 * Asserts that every read of a file reports it as damaged.
	 *
	 * @param damaged the file
	 */
	private static void assertDamaged(File damaged) {
		String name = damaged.getName();
		assertFails(name + " header", IOException.class, () -> AudioFileType.readHeader(damaged));
		assertFails(name + " validation", IOException.class, () -> AudioFileType.MP3.validateAs(damaged));
		assertFails(name + " decode", IOException.class, () -> WaveData.load(damaged));

		try {
			AudioFileType.readHeader(damaged);
		} catch (IOException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().startsWith("damaged MPEG stream at offset "));
		}
	}
}
