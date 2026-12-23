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

import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_11K_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_22K_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.channel;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.energyAt;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.file;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.id3v1;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.join;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.peak;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.write;

/**
 * MP3s at the lower sample rates of the MPEG-2 (16, 22.05, 24 kHz) and MPEG-2.5
 * (8, 11.025, 12 kHz) extensions read like MPEG-1 MP3s: the header reports the
 * native rate and channel count and a frame count of whole 576-sample frames,
 * the decode produces exactly that many frames, and the decoded audio is the
 * encoded tone.
 */
public class Mpeg2Mp3DecodeTest extends TestSuiteBase {
	/** Samples per channel in an MPEG-2 or MPEG-2.5 layer III frame. */
	private static final int FRAME = 576;

	/** Frames in the 22.05 kHz stereo master. */
	private static final int STEREO_MASTER_FRAMES = 2205;

	/** Frames in the 11.025 kHz mono master. */
	private static final int MONO_MASTER_FRAMES = 1200;

	/**
	 * The header count equals the decoded and validated count, is a whole number
	 * of 576-sample frames covering the master, and the rate and channel count
	 * are the native ones.
	 *
	 * @throws IOException if a fixture cannot be read
	 */
	@Test(timeout = 60000)
	public void headerFrameCountMatchesDecode() throws IOException {
		assertReads(STEREO_22K_MP3, 22050, 2, STEREO_MASTER_FRAMES);
		assertReads(MONO_11K_MP3, 11025, 1, MONO_MASTER_FRAMES);
	}

	/**
	 * The decoded audio is the encoded tone in the right channel: 440 Hz
	 * dominates the left channel of the stereo master and 660 Hz is in the right
	 * channel only (the fixture is joint stereo, so this also checks mid/side
	 * decoding), and 1 kHz dominates the mono master.
	 *
	 * @throws IOException if a fixture cannot be decoded
	 */
	@Test(timeout = 60000)
	public void decodedContentIsTheEncodedTone() throws IOException {
		WaveData stereo = WaveData.load(file(STEREO_22K_MP3));
		double[] left = channel(stereo, 0);
		double[] right = channel(stereo, 1);

		Assert.assertTrue("660 Hz should be in the right channel",
				energyAt(right, 22050, 660) > 100 * energyAt(left, 22050, 660));
		Assert.assertTrue("440 Hz should dominate the left channel",
				energyAt(left, 22050, 440) > 100 * energyAt(left, 22050, 1000));
		Assert.assertTrue("left peak " + peak(left), peak(left) > 0.3 && peak(left) < 0.8);

		double[] mono = channel(WaveData.load(file(MONO_11K_MP3)), 0);
		Assert.assertTrue("1 kHz should dominate the mono MP3",
				energyAt(mono, 11025, 1000) > 100 * energyAt(mono, 11025, 440));
		Assert.assertTrue("mono peak " + peak(mono), peak(mono) > 0.4 && peak(mono) < 0.9);
	}

	/**
	 * Two copies of a stream back to back, with a trailing tag, read as one
	 * stream of twice the frames whose second half is audible, and a final frame
	 * cut short drops only that frame.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void joinedAndTruncatedStreams() throws IOException {
		Path dir = Files.createTempDirectory("mpeg2-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_22K_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_22K_MP3)).getFrameCount();

		File joined = write(dir, "joined.mp3", join(join(mp3, mp3), id3v1()));
		Assert.assertEquals(2 * single, AudioFileType.readHeader(joined).getFrameCount());
		Assert.assertEquals(2 * single, AudioFileType.MP3.validateAs(joined).getFrameCount());

		double[] samples = channel(WaveData.load(joined), 0);
		Assert.assertEquals(2 * single, samples.length);
		double first = peak(Arrays.copyOfRange(samples, 0, (int) single));
		double second = peak(Arrays.copyOfRange(samples, (int) single, samples.length));
		Assert.assertTrue("second copy should be audible: " + second + " vs " + first, second > first / 2);

		File truncated = write(dir, "truncated.mp3", Arrays.copyOf(mp3, mp3.length - 20));
		Assert.assertEquals(single - FRAME, AudioFileType.readHeader(truncated).getFrameCount());
		Assert.assertEquals(single - FRAME, WaveData.load(truncated).getFrameCount());
	}

	/**
	 * Asserts that a fixture's header, decode and validation agree.
	 *
	 * @param name     the fixture
	 * @param rate     the expected sample rate
	 * @param channels the expected channel count
	 * @param master   the frame count of the master the fixture was encoded from
	 * @throws IOException if the fixture cannot be read
	 */
	private static void assertReads(String name, int rate, int channels, int master) throws IOException {
		AudioFileHeader header = AudioFileType.readHeader(file(name));
		Assert.assertEquals(name, rate, header.getSampleRate());
		Assert.assertEquals(name, channels, header.getChannelCount());
		Assert.assertEquals(name, 0, header.getFrameCount() % FRAME);
		Assert.assertTrue(name, header.getFrameCount() >= master);

		WaveData data = WaveData.load(file(name));
		Assert.assertEquals(name, header.getFrameCount(), data.getFrameCount());
		Assert.assertEquals(name, rate, data.getSampleRate());
		Assert.assertEquals(name, channels, data.getChannelCount());
		Assert.assertEquals(name, header.getFrameCount(), AudioFileType.MP3.validateAs(file(name)).getFrameCount());
	}
}
