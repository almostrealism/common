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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.ape;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.apeHeader;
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

	/** Offset of the second of the stereo fixture's frames, just past the 417-byte first frame. */
	private static final int SECOND_FRAME = 417;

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
	 * A damaged sync on the second frame is reported rather than taken as a sign
	 * that the first frame is leading junk, which would let the scan start at a
	 * later intact run and silently drop the frames before it.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void damagedSecondFrameIsRejected() throws IOException {
		Path dir = Files.createTempDirectory("damaged-second-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		Assert.assertEquals((byte) 0xFF, mp3[SECOND_FRAME]);

		byte[] plain = mp3.clone();
		plain[SECOND_FRAME] = 0x00;

		byte[] tagged = join(id3v2(64), mp3);
		tagged[64 + 10 + SECOND_FRAME] = 0x00;

		assertDamaged(write(dir, "second-plain.mp3", plain));
		assertDamaged(write(dir, "second-tagged.mp3", tagged));
	}

	/**
	 * Leading junk is still skipped, but a damaged sync on the second frame after
	 * that junk is reported rather than letting the first-frame search pass over
	 * the real first frame and start at the intact run after the damage. A
	 * stray sync in the junk whose frame ends more than one frame before the
	 * audio is still taken as junk.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void damagedSecondFrameAfterJunkIsRejected() throws IOException {
		Path dir = Files.createTempDirectory("junk-damaged-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount();

		byte[] junk = new byte[37];
		Arrays.fill(junk, (byte) 'J');

		byte[] strayJunk = new byte[3000];
		Arrays.fill(strayJunk, (byte) 'J');
		System.arraycopy(mp3, 0, strayJunk, 100, 4);

		for (byte[] lead : new byte[][] { junk, strayJunk }) {
			File clean = write(dir, "junk-" + lead.length + ".mp3", join(lead, mp3));
			Assert.assertEquals(clean.getName(), single, AudioFileType.readHeader(clean).getFrameCount());
			Assert.assertEquals(clean.getName(), single, WaveData.load(clean).getFrameCount());
		}

		byte[] damaged = join(junk, mp3);
		damaged[junk.length + SECOND_FRAME] = 0x00;
		assertDamaged(write(dir, "junk-second-damaged.mp3", damaged));
	}

	/**
	 * After an embedded ID3v2 tag only zero padding may precede the next run of
	 * frames: junk before it, a damaged first frame after the tag, or garbage
	 * running to the end of the file are all reported as damage rather than
	 * skipped or read as the end of the audio, while zero padding is accepted.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void onlyPaddingMayFollowAnEmbeddedTag() throws IOException {
		Path dir = Files.createTempDirectory("after-tag-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount();

		byte[] tag = id3v2(100);
		byte[] junk = new byte[37];
		Arrays.fill(junk, (byte) 'J');

		File padded = write(dir, "padded.mp3", join(join(mp3, tag), join(new byte[300], mp3)));
		Assert.assertEquals(2 * single, AudioFileType.readHeader(padded).getFrameCount());
		Assert.assertEquals(2 * single, WaveData.load(padded).getFrameCount());

		byte[] corruptFirst = join(join(mp3, tag), mp3);
		corruptFirst[mp3.length + tag.length] = 0x00;

		assertDamaged(write(dir, "junk-before-run.mp3", join(join(mp3, tag), join(junk, mp3))));
		assertDamaged(write(dir, "corrupt-first-after-tag.mp3", corruptFirst));
		assertDamaged(write(dir, "garbage-to-end.mp3", join(join(mp3, tag), junk)));
	}

	/**
	 * Bytes spelling {@code ID3} followed by a reserved major version are not an
	 * ID3v2 tag, so a stream meeting them between runs is reported as damaged
	 * rather than skipping their declared size.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void reservedId3VersionIsDamage() throws IOException {
		Path dir = Files.createTempDirectory("reserved-id3-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());

		for (byte version : new byte[] { 0, 1, 5 }) {
			byte[] tag = id3v2(100);
			tag[3] = version;
			assertDamaged(write(dir, "version-" + version + ".mp3", join(join(mp3, tag), mp3)));
		}
	}

	/**
	 * Trailers that real files carry after the last frame end the stream without
	 * changing the frame count: zero padding to the end of the file (alone or
	 * before an ID3v1 tag), an extended ID3v1 {@code TAG+} block and a Lyrics3v2
	 * block before an ID3v1 tag. A Lyrics3 marker without the ID3v1 tag it must
	 * precede is still damage.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void commonTrailersEndTheStream() throws IOException {
		Path dir = Files.createTempDirectory("trailers-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount();

		byte[] extended = new byte[227];
		System.arraycopy("TAG+".getBytes(StandardCharsets.US_ASCII), 0, extended, 0, 4);
		Arrays.fill(extended, 4, 64, (byte) 'x');

		byte[] lyrics = "LYRICSBEGININD0000210000000LYR00010some lyrics000037LYRICS200"
				.getBytes(StandardCharsets.US_ASCII);

		byte[][] tails = { new byte[500], join(new byte[50], id3v1()),
				join(extended, id3v1()), join(lyrics, id3v1()) };

		for (int i = 0; i < tails.length; i++) {
			File f = write(dir, "trailer-" + i + ".mp3", join(mp3, tails[i]));
			Assert.assertEquals(f.getName(), single, AudioFileType.readHeader(f).getFrameCount());
			Assert.assertEquals(f.getName(), single, AudioFileType.MP3.validateAs(f).getFrameCount());
			Assert.assertEquals(f.getName(), single, WaveData.load(f).getFrameCount());
		}

		assertDamaged(write(dir, "lyrics-without-id3v1.mp3", join(mp3, lyrics)));
	}

	/**
	 * An APE tag ends the stream only when it is the end of the file (alone or
	 * before an ID3v1 tag); an APE tag followed by more frames, or one whose
	 * declared size runs past the end of the file, is damage rather than a reason
	 * to drop the frames after it.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void apeTagEndsTheStreamOnlyAtTheEnd() throws IOException {
		Path dir = Files.createTempDirectory("ape-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount();

		byte[][] tails = { ape(40), join(ape(40), id3v1()), apeHeader(0, false) };
		for (int i = 0; i < tails.length; i++) {
			File f = write(dir, "ape-" + i + ".mp3", join(mp3, tails[i]));
			Assert.assertEquals(f.getName(), single, AudioFileType.readHeader(f).getFrameCount());
			Assert.assertEquals(f.getName(), single, WaveData.load(f).getFrameCount());
		}

		byte[] overlong = ape(40);
		overlong[12] = 100;

		assertDamaged(write(dir, "ape-between-runs.mp3", join(join(mp3, ape(40)), mp3)));
		assertDamaged(write(dir, "ape-overlong.mp3", join(mp3, overlong)));
		assertDamaged(write(dir, "ape-footer-with-items.mp3", join(mp3, apeHeader(40, false))));
	}

	/**
	 * An APE tag written without a header (as APEv1 always is, and APEv2 may be)
	 * ends the stream when the size its footer declares reaches back exactly to the
	 * end of the last frame, whether the item area starts with a zero byte or not,
	 * and whether the tag ends the file or precedes an ID3v1 tag. A footer whose
	 * declared size does not reach back to the last frame is damage.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void footerOnlyApeTagEndsTheStream() throws IOException {
		Path dir = Files.createTempDirectory("ape-footer-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount();

		byte[] items = new byte[40];
		Arrays.fill(items, (byte) 'x');
		byte[] zeroLed = new byte[40];
		zeroLed[4] = 'x';

		byte[][] tails = {
				join(items, apeHeader(40, false)),
				join(zeroLed, apeHeader(40, false)),
				join(join(items, apeHeader(40, false)), id3v1()) };
		for (int i = 0; i < tails.length; i++) {
			File f = write(dir, "ape-footer-" + i + ".mp3", join(mp3, tails[i]));
			Assert.assertEquals(f.getName(), single, AudioFileType.readHeader(f).getFrameCount());
			Assert.assertEquals(f.getName(), single, WaveData.load(f).getFrameCount());
		}

		assertDamaged(write(dir, "ape-footer-short.mp3", join(mp3, join(items, apeHeader(30, false)))));
		assertDamaged(write(dir, "ape-footer-long.mp3", join(mp3, join(items, apeHeader(50, false)))));
		assertDamaged(write(dir, "ape-footer-between-runs.mp3",
				join(join(join(mp3, items), apeHeader(40, false)), mp3)));
	}

	/**
	 * An APE tag header cut short by the end of the file after the last frame is
	 * reported as damage at its offset, not as a read past the end of the file.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void truncatedApeHeaderIsDamage() throws IOException {
		Path dir = Files.createTempDirectory("truncated-ape-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());

		byte[] truncated = Arrays.copyOf(apeHeader(0, true), 20);
		assertDamaged(write(dir, "ape-header-truncated.mp3", join(mp3, truncated)));
	}

	/**
	 * An ID3v2 tag after the audio whose declared size runs past the end of the
	 * file is a truncated tag, which is reported as damage rather than accepted as
	 * a trailer with the malformed tail silently discarded.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void truncatedId3v2TagIsDamage() throws IOException {
		Path dir = Files.createTempDirectory("truncated-id3-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());

		byte[] tag = id3v2(200);
		byte[] truncated = Arrays.copyOf(tag, tag.length - 1);

		byte[] overlong = id3v2(200);
		overlong[7] = 64;
		overlong[9] = 0;

		assertDamaged(write(dir, "truncated-tail.mp3", join(mp3, truncated)));
		assertDamaged(write(dir, "overlong-between.mp3", join(join(mp3, overlong), mp3)));
	}

	/**
	 * A file whose frame headers are all intact but whose audio payload cannot be
	 * decoded keeps a header that reads, since the header read only walks frame
	 * headers, yet fails validation, which decodes every frame, and fails decoding.
	 * The first frame's side information points its audio data 511 bytes back,
	 * before the start of the stream, where no bit reservoir exists. The intact
	 * file validates to the same frame count its header reports.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void undecodablePayloadFailsValidation() throws IOException {
		Path dir = Files.createTempDirectory("payload-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount();
		Assert.assertEquals(single, AudioFileType.MP3.validateAs(file(STEREO_MP3)).getFrameCount());

		Assert.assertEquals("fixture frames carry no CRC", 1, mp3[1] & 1);
		byte[] payload = mp3.clone();
		payload[4] = (byte) 0xFF;
		payload[5] |= (byte) 0x80;

		File damaged = write(dir, "payload.mp3", payload);
		Assert.assertEquals(single, AudioFileType.readHeader(damaged).getFrameCount());
		assertFails("payload validation", IOException.class, () -> AudioFileType.MP3.validateAs(damaged));
		assertFails("payload decode", IOException.class, () -> WaveData.load(damaged));
	}

	/**
	 * A run of a single frame followed by zero padding is read like a longer run:
	 * after an embedded ID3v2 tag, with the padding running to the end of the file
	 * or to an ID3v1 tag, and after leading junk. A single frame followed by
	 * padding and then more audio is still damage, since only tags may follow
	 * that padding.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void paddedSingleFrameRunIsRead() throws IOException {
		Path dir = Files.createTempDirectory("padded-single-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());
		long single = AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount();
		Assert.assertEquals((byte) 0xFF, mp3[SECOND_FRAME]);
		byte[] frame = Arrays.copyOf(mp3, SECOND_FRAME);

		byte[] junk = new byte[37];
		Arrays.fill(junk, (byte) 'J');

		File afterTag = write(dir, "after-tag.mp3", join(join(mp3, id3v2(100)), join(frame, new byte[300])));
		Assert.assertEquals(single + 1152, AudioFileType.readHeader(afterTag).getFrameCount());
		Assert.assertEquals(single + 1152, WaveData.load(afterTag).getFrameCount());

		File beforeId3v1 = write(dir, "before-id3v1.mp3",
				join(join(mp3, id3v2(100)), join(join(frame, new byte[300]), id3v1())));
		Assert.assertEquals(single + 1152, AudioFileType.readHeader(beforeId3v1).getFrameCount());

		File afterJunk = write(dir, "after-junk.mp3", join(junk, join(frame, new byte[300])));
		Assert.assertEquals(1152, AudioFileType.readHeader(afterJunk).getFrameCount());
		Assert.assertEquals(1152, WaveData.load(afterJunk).getFrameCount());

		assertDamaged(write(dir, "padding-then-audio.mp3",
				join(join(mp3, id3v2(100)), join(join(frame, new byte[300]), mp3))));
	}

	/**
	 * An APE tag header that declares a size smaller than the 32-byte footer every
	 * tag with a header must carry is malformed, so it does not end the stream even
	 * when that size happens to reach the end of the file; it is damage.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void undersizedApeHeaderIsDamage() throws IOException {
		Path dir = Files.createTempDirectory("undersized-ape-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());

		byte[] empty = apeHeader(0, true);
		empty[12] = 0;

		byte[] partial = apeHeader(0, true);
		partial[12] = 16;

		assertDamaged(write(dir, "ape-size-0.mp3", join(mp3, empty)));
		assertDamaged(write(dir, "ape-size-16.mp3", join(mp3, join(partial, new byte[16]))));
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
