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

import static org.almostrealism.audio.format.test.AudioFormatFixtures.BURSTS_24K_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.BURSTS_24K_REFERENCE;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.BURSTS_8K_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.BURSTS_8K_REFERENCE;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_11K_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_22K_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.assertFails;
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
 * encoded tone. Streams with short blocks match an independent decoder sample
 * for sample, and missing reservoir bytes, invalid side information and a
 * mode extension outside joint stereo are handled as the format requires.
 */
public class Mpeg2Mp3DecodeTest extends TestSuiteBase {
	/** Samples per channel in an MPEG-2 or MPEG-2.5 layer III frame. */
	private static final int FRAME = 576;

	/** Frames in the 22.05 kHz stereo master. */
	private static final int STEREO_MASTER_FRAMES = 2205;

	/** Frames in the 11.025 kHz mono master. */
	private static final int MONO_MASTER_FRAMES = 1200;

	/** Samples per channel the reference decoder drops from the start of its decode. */
	private static final int REFERENCE_DELAY = 529;

	/** Largest difference allowed from a reference decode: two 16-bit steps, for rounding. */
	private static final double ROUNDING = 2.0 / 32768;

	/** Length in bytes of every frame of the 8 kHz, 32 kbit/s fixture. */
	private static final int BURSTS_8K_FRAME_BYTES = 288;

	/** Length in bytes of an unpadded frame of the 24 kHz, 48 kbit/s fixture. */
	private static final int BURSTS_24K_FRAME_BYTES = 144;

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
	 * Short blocks, mid/side switching and the 8 kHz band layout of MPEG-2.5
	 * decode like an independent decoder: after its decoder delay, every sample
	 * of the reference decode is matched to within rounding.
	 *
	 * @throws IOException if a fixture cannot be decoded
	 */
	@Test(timeout = 60000)
	public void shortBlocksMatchReferenceDecoder() throws IOException {
		assertMatchesReference(BURSTS_8K_MP3, BURSTS_8K_REFERENCE, 8000, 1);
		assertMatchesReference(BURSTS_24K_MP3, BURSTS_24K_REFERENCE, 24000, 2);
	}

	/**
	 * A stream cut after its first frame has lost the bytes the next frame's
	 * main data starts in: that frame decodes as silence rather than garbage or
	 * a failure, the length still matches the header, and the decoder recovers,
	 * producing exactly the samples of the whole stream from the third frame on:
	 * the second frame overlaps the silent one, and the filterbank history the
	 * third frame starts from still holds that overlap.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void missingReservoirDecodesAsSilence() throws IOException {
		Path dir = Files.createTempDirectory("mpeg2-reservoir");
		byte[] mp3 = Files.readAllBytes(file(BURSTS_8K_MP3).toPath());
		Assert.assertEquals((byte) 0xFF, mp3[BURSTS_8K_FRAME_BYTES]);

		File cut = write(dir, "cut.mp3", Arrays.copyOfRange(mp3, BURSTS_8K_FRAME_BYTES, mp3.length));
		double[] whole = channel(WaveData.load(file(BURSTS_8K_MP3)), 0);
		double[] samples = channel(WaveData.load(cut), 0);

		Assert.assertEquals(whole.length - FRAME, samples.length);
		Assert.assertEquals(samples.length, AudioFileType.MP3.validateAs(cut).getFrameCount());
		Assert.assertEquals(0.0, peak(Arrays.copyOfRange(samples, 0, FRAME)), 0.0);
		Assert.assertTrue("second frame should be audible", peak(Arrays.copyOfRange(samples, FRAME, 2 * FRAME)) > 0.01);

		for (int i = 3 * FRAME; i < samples.length; i++) {
			Assert.assertEquals("sample " + i, whole[i + FRAME], samples[i], 0.0);
		}
	}

	/**
	 * A frame whose side information is invalid (more big values than a
	 * granule holds) ends decoding there: validation reports the file as
	 * damaged, while the header and decode keep the frame count, with the audio
	 * before the damaged frame intact and silence from it on.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void invalidSideInformationStopsDecoding() throws IOException {
		Path dir = Files.createTempDirectory("mpeg2-side-info");
		byte[] mp3 = Files.readAllBytes(file(BURSTS_24K_MP3).toPath());
		long frames = AudioFileType.readHeader(file(BURSTS_24K_MP3)).getFrameCount();
		int damagedFrame = 5;
		int offset = frameOffset(mp3, damagedFrame);
		Assert.assertEquals("fixture frames carry no CRC", 1, mp3[offset + 1] & 1);

		byte[] damaged = mp3.clone();
		damaged[offset + 6] |= 0x03;
		damaged[offset + 7] |= (byte) 0xFE;
		File file = write(dir, "damaged.mp3", damaged);

		Assert.assertEquals(frames, AudioFileType.readHeader(file).getFrameCount());
		assertFails("validation", IOException.class, () -> AudioFileType.MP3.validateAs(file));

		WaveData data = WaveData.load(file);
		Assert.assertEquals(frames, data.getFrameCount());
		double[] whole = channel(WaveData.load(file(BURSTS_24K_MP3)), 0);
		double[] left = channel(data, 0);
		int end = damagedFrame * FRAME;
		Assert.assertArrayEquals(Arrays.copyOf(whole, end), Arrays.copyOf(left, end), 0.0);
		Assert.assertEquals(0.0, peak(Arrays.copyOfRange(left, end, left.length)), 0.0);
		Assert.assertTrue(peak(Arrays.copyOfRange(whole, end, whole.length)) > 0.1);
	}

	/**
	 * The mode extension of a header that is not joint stereo is ignored: a
	 * plain-stereo frame with the intensity stereo bit set decodes exactly as it
	 * does without it. The frames of the 24 kHz fixture that use neither
	 * mid/side nor intensity coding are rewritten as plain stereo, which leaves
	 * their decoding unchanged, once without and once with that bit.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void modeExtensionIgnoredOutsideJointStereo() throws IOException {
		Path dir = Files.createTempDirectory("mpeg2-mode-extension");
		byte[] mp3 = Files.readAllBytes(file(BURSTS_24K_MP3).toPath());
		byte[] plain = mp3.clone();
		byte[] flagged = mp3.clone();
		int rewritten = 0;

		for (int offset = 0; offset < mp3.length; offset += frameLength(mp3, offset)) {
			if ((mp3[offset + 3] & 0xF0) != 0x40) continue;
			plain[offset + 3] = (byte) (mp3[offset + 3] & 0x0F);
			flagged[offset + 3] = (byte) (0x10 | (mp3[offset + 3] & 0x0F));
			rewritten++;
		}

		Assert.assertTrue("fixture should have joint-stereo frames without mid/side", rewritten >= 3);

		WaveData expected = WaveData.load(file(BURSTS_24K_MP3));
		for (File f : new File[] { write(dir, "plain.mp3", plain), write(dir, "flagged.mp3", flagged) }) {
			WaveData data = WaveData.load(f);
			for (int c = 0; c < 2; c++) {
				Assert.assertArrayEquals(f.getName() + " channel " + c,
						channel(expected, c), channel(data, c), 0.0);
			}
		}
	}

	/**
	 * Asserts that an MP3 decodes like its reference decode, which starts after
	 * the reference decoder's delay.
	 *
	 * @param name      the MP3 fixture
	 * @param reference the WAV fixture holding the reference decode
	 * @param rate      the expected sample rate
	 * @param channels  the expected channel count
	 * @throws IOException if a fixture cannot be decoded
	 */
	private static void assertMatchesReference(String name, String reference, int rate, int channels)
			throws IOException {
		WaveData data = WaveData.load(file(name));
		WaveData expected = WaveData.load(file(reference));
		Assert.assertEquals(name, rate, data.getSampleRate());
		Assert.assertEquals(name, channels, data.getChannelCount());
		Assert.assertEquals(name, 0, data.getFrameCount() % FRAME);
		Assert.assertEquals(name, data.getFrameCount() - REFERENCE_DELAY, expected.getFrameCount());

		for (int c = 0; c < channels; c++) {
			double[] actual = channel(data, c);
			double[] wanted = channel(expected, c);
			Assert.assertTrue(name + " reference peak " + peak(wanted), peak(wanted) > 0.5);

			for (int i = 0; i < wanted.length; i++) {
				Assert.assertEquals(name + " channel " + c + " sample " + i,
						wanted[i], actual[i + REFERENCE_DELAY], ROUNDING);
			}
		}
	}

	/**
	 * Returns the offset of a frame in a stream of frames.
	 *
	 * @param mp3   the frames, back to back from the first byte
	 * @param index the frame's index
	 * @return the offset of its first byte
	 */
	private static int frameOffset(byte[] mp3, int index) {
		int offset = 0;
		for (int i = 0; i < index; i++) offset += frameLength(mp3, offset);
		return offset;
	}

	/**
	 * Returns the length of a frame of {@link AudioFormatFixtures#BURSTS_24K_MP3},
	 * whose frames are 144 bytes, or 145 with the padding bit set.
	 *
	 * @param mp3    the frames
	 * @param offset the offset of the frame
	 * @return the frame's length in bytes
	 */
	private static int frameLength(byte[] mp3, int offset) {
		Assert.assertEquals("frame sync at " + offset, (byte) 0xFF, mp3[offset]);
		return BURSTS_24K_FRAME_BYTES + ((mp3[offset + 2] >> 1) & 1);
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
