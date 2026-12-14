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

import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.format.AudioFileHeader;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_AIFF;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_FLAC;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_AIFF;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_FLAC;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_WAV;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.assertFails;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.channel;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.join;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.file;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.id3v1;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.write;

/**
 * The header probe behind {@link FileWaveDataProvider}'s sample-rate, frame-count,
 * channel-count and duration getters reads AIFF, FLAC and MP3 without decoding,
 * agrees with a full decode, and turns damaged files into unreadable files
 * (recorded as corrupt) instead of exceptions escaping a scan. Content identity
 * stays the hash of the file's bytes.
 */
public class AudioFileProbeTest extends TestSuiteBase {

	/**
	 * A provider for each new format is readable, and its header getters agree
	 * with what {@link WaveData#load(File)} returns for the same file.
	 */
	@Test(timeout = 60000)
	public void providerHeaderAgreesWithLoad() throws IOException {
		for (String name : List.of(STEREO_FLAC, STEREO_AIFF, STEREO_MP3, MONO_FLAC, MONO_AIFF, MONO_MP3)) {
			FileWaveDataProvider provider = new FileWaveDataProvider(file(name));
			Assert.assertTrue(name + " should be readable", provider.isReadable());

			WaveData data = WaveData.load(file(name));
			Assert.assertEquals(name, data.getSampleRate(), provider.getSampleRate());
			Assert.assertEquals(name, data.getChannelCount(), provider.getChannelCount());
			Assert.assertEquals(name, data.getFrameCount(), provider.getCountLong());
			Assert.assertEquals(name, data.getFrameCount() / (double) data.getSampleRate(),
					provider.getDuration(), 1e-9);
		}
	}

	/**
	 * Garbage bytes under each supported extension, a FLAC with a bad marker and
	 * a truncated AIFF are unreadable: the probe reports an {@link IOException},
	 * the provider's first header read reports it (as it always has for an
	 * unreadable WAV) and records the file as corrupt, and from then on
	 * {@link FileWaveDataProvider#isReadable()} is false and the getters answer
	 * their defaults without reopening the file.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void damagedFilesAreUnreadable() throws IOException {
		Path dir = Files.createTempDirectory("damaged-audio");
		byte[] garbage = "this is not audio at all, just some text bytes".getBytes(StandardCharsets.US_ASCII);

		byte[] aiff = Files.readAllBytes(file(STEREO_AIFF).toPath());
		byte[] flac = Files.readAllBytes(file(STEREO_FLAC).toPath());
		byte[] badMarker = flac.clone();
		badMarker[0] = 'X';

		List<File> damaged = List.of(
				write(dir, "garbage.wav", garbage),
				write(dir, "garbage.aiff", garbage),
				write(dir, "garbage.flac", garbage),
				write(dir, "garbage.mp3", garbage),
				write(dir, "marker.flac", badMarker),
				write(dir, "truncated.aiff", Arrays.copyOf(aiff, aiff.length / 2)));

		for (File f : damaged) {
			assertFails(f.getName(), IOException.class, () -> AudioFileType.readHeader(f));

			// The first header read reports the failure (the provider's contract for an
			// unreadable file) and records the file as corrupt
			FileWaveDataProvider provider = new FileWaveDataProvider(f);
			assertFails(f.getName(), RuntimeException.class, provider::getSampleRate);

			Assert.assertFalse(f.getName() + " should be unreadable", provider.isReadable());
			Assert.assertFalse(f.getName() + " should be recorded as corrupt",
					new FileWaveDataProvider(f).isReadable());
			Assert.assertEquals(f.getName(), 0, provider.getSampleRate());
			Assert.assertEquals(f.getName(), 0, provider.getCountLong());
			Assert.assertEquals(f.getName(), 0, provider.getChannelCount());
		}
	}

	/**
	 * A FLAC cut short keeps a valid header (STREAMINFO is at the start) but fails
	 * to decode cleanly with an {@link IOException}, and a provider that hits
	 * that failure records the file as corrupt so it reads as unreadable from
	 * then on.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void truncatedFlacFailsCleanlyOnLoad() throws IOException {
		Path dir = Files.createTempDirectory("truncated-flac");
		byte[] flac = Files.readAllBytes(file(STEREO_FLAC).toPath());
		File truncated = write(dir, "truncated.flac", Arrays.copyOf(flac, flac.length * 2 / 3));

		Assert.assertEquals(4410, AudioFileType.readHeader(truncated).getFrameCount());
		assertFails("truncated load", IOException.class, () -> WaveData.load(truncated));

		FileWaveDataProvider provider = new FileWaveDataProvider(truncated);
		Assert.assertTrue(provider.isReadable());
		assertFails("provider load", RuntimeException.class, provider::get);
		Assert.assertFalse("A failed load marks the file corrupt",
				new FileWaveDataProvider(truncated).isReadable());
	}

	/**
	 * Damaged bytes inside otherwise valid files never surface as anything but an
	 * {@link IOException}: for each lossless and lossy fixture, overwriting a run
	 * of bytes past the header either still decodes or fails with an
	 * {@link IOException}, so a scan can always treat the file as unreadable.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void corruptedPayloadsFailOnlyWithIOException() throws IOException {
		Path dir = Files.createTempDirectory("corrupted-audio");
		Random random = new Random(42);

		for (String name : List.of(STEREO_FLAC, MONO_FLAC, STEREO_MP3, MONO_MP3, STEREO_AIFF)) {
			byte[] original = Files.readAllBytes(file(name).toPath());

			for (int trial = 0; trial < 20; trial++) {
				byte[] damaged = original.clone();
				int start = 64 + random.nextInt(damaged.length - 128);
				for (int i = start; i < Math.min(damaged.length, start + 32); i++) {
					damaged[i] = (byte) random.nextInt(256);
				}

				File f = write(dir, trial + "-" + name, damaged);
				try {
					WaveData.load(f);
				} catch (IOException expected) {
					// Reported as unreadable, which is the only permitted failure
				}
			}
		}
	}

	/**
	 * Tags and junk around MPEG frames do not change what is decoded: an MP3 with
	 * a leading ID3v2 tag (whose payload contains a false frame sync) and a
	 * trailing ID3v1 tag reports the same header and decodes to the same samples
	 * as the untagged file. An MP3 cut mid-frame drops only the incomplete frame.
	 *
	 * @throws IOException if a fixture cannot be written or decoded
	 */
	@Test(timeout = 60000)
	public void mp3TagsAndTruncationAreTolerated() throws IOException {
		Path dir = Files.createTempDirectory("tagged-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());

		byte[] payload = new byte[40];
		payload[3] = (byte) 0xFF;
		payload[4] = (byte) 0xFB;
		payload[5] = (byte) 0x90;
		ByteArrayOutputStream tagged = new ByteArrayOutputStream();
		tagged.write(new byte[] { 'I', 'D', '3', 3, 0, 0, 0, 0, 0, (byte) payload.length });
		tagged.write(payload);
		tagged.write(mp3);
		tagged.write(id3v1());
		File taggedFile = write(dir, "tagged.mp3", tagged.toByteArray());

		AudioFileHeader plain = AudioFileType.readHeader(file(STEREO_MP3));
		AudioFileHeader withTags = AudioFileType.readHeader(taggedFile);
		Assert.assertEquals(plain.getFrameCount(), withTags.getFrameCount());

		WaveData expected = WaveData.load(file(STEREO_MP3));
		WaveData actual = WaveData.load(taggedFile);
		for (int c = 0; c < 2; c++) {
			Assert.assertArrayEquals(channel(expected, c), channel(actual, c), 0.0);
		}

		File truncated = write(dir, "truncated.mp3", Arrays.copyOf(mp3, mp3.length - 100));
		AudioFileHeader cut = AudioFileType.readHeader(truncated);
		Assert.assertEquals(plain.getFrameCount() - 1152, cut.getFrameCount());
		Assert.assertEquals(cut.getFrameCount(), WaveData.load(truncated).getFrameCount());
	}

	/**
	 * A file holding a single MPEG frame followed by a recognised trailing tag
	 * (an ID3v1 tag ending the file, or an APE tag) is read as that one frame,
	 * while the same frame followed by unrecognised bytes is still rejected, so a
	 * stray sync in leftover data is not taken as audio.
	 *
	 * @throws IOException if a fixture cannot be written or decoded
	 */
	@Test(timeout = 60000)
	public void singleMp3FrameWithTrailingTagIsRead() throws IOException {
		Path dir = Files.createTempDirectory("single-frame-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());

		// The fixture starts with a 128 kbit/s, 44.1 kHz layer III frame without
		// padding: 144 * 128000 / 44100 = 417 bytes, and the next frame follows it
		int frameLength = 417;
		Assert.assertEquals((byte) 0xFF, mp3[frameLength]);
		byte[] frame = Arrays.copyOf(mp3, frameLength);

		byte[] ape = new byte[64];
		System.arraycopy("APETAGEX".getBytes(StandardCharsets.US_ASCII), 0, ape, 0, 8);

		for (byte[] tail : List.of(id3v1(), ape)) {
			File f = write(dir, "single-" + tail.length + ".mp3", join(frame, tail));
			Assert.assertEquals(f.getName(), 1152, AudioFileType.readHeader(f).getFrameCount());
			Assert.assertEquals(f.getName(), 1152, WaveData.load(f).getFrameCount());
		}

		byte[] junk = new byte[200];
		Arrays.fill(junk, (byte) 'J');
		File unrecognised = write(dir, "single-junk.mp3", join(frame, junk));
		assertFails("frame followed by junk", IOException.class, () -> AudioFileType.readHeader(unrecognised));
	}

	/**
	 * An MP3 is read from the file in a bounded window rather than loaded whole:
	 * a leading ID3v2 tag much larger than that window (filled with false frame
	 * syncs) before the frames, and a trailing ID3v1 tag after them, still give
	 * the same header and the same samples as the untagged file.
	 *
	 * @throws IOException if a fixture cannot be written or decoded
	 */
	@Test(timeout = 60000)
	public void mp3BehindLargeTagDecodesIdentically() throws IOException {
		Path dir = Files.createTempDirectory("large-tag-mp3");
		byte[] mp3 = Files.readAllBytes(file(STEREO_MP3).toPath());

		int size = 300_000;
		byte[] payload = new byte[size];
		for (int i = 0; i < size; i += 97) payload[i] = (byte) 0xFF;
		byte[] header = { 'I', 'D', '3', 3, 0, 0,
				(byte) ((size >>> 21) & 0x7F), (byte) ((size >>> 14) & 0x7F),
				(byte) ((size >>> 7) & 0x7F), (byte) (size & 0x7F) };

		File tagged = write(dir, "large-tag.mp3", join(join(header, payload), join(mp3, id3v1())));

		Assert.assertEquals(AudioFileType.readHeader(file(STEREO_MP3)).getFrameCount(),
				AudioFileType.readHeader(tagged).getFrameCount());

		WaveData expected = WaveData.load(file(STEREO_MP3));
		WaveData actual = WaveData.load(tagged);
		for (int c = 0; c < 2; c++) {
			Assert.assertArrayEquals(channel(expected, c), channel(actual, c), 0.0);
		}
	}

	/**
	 * Validation reads the whole payload, not only the header: a FLAC cut short
	 * keeps a header that reads, but fails {@link AudioFileType#validateAs(File)},
	 * while the intact file validates with the same header a probe reports. The
	 * check uses the format it is asked for, not the file's name, so a staged
	 * file with a temporary name can be validated.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void validationReadsTheWholePayload() throws IOException {
		Path dir = Files.createTempDirectory("validate-flac");
		byte[] flac = Files.readAllBytes(file(STEREO_FLAC).toPath());
		File truncated = write(dir, "truncated.tmp", Arrays.copyOf(flac, flac.length * 2 / 3));
		File intact = write(dir, "intact.tmp", flac);

		Assert.assertEquals(4410, AudioFileType.FLAC.getDecoder().readHeader(truncated).getFrameCount());
		assertFails("truncated validation", IOException.class, () -> AudioFileType.FLAC.validateAs(truncated));

		AudioFileHeader header = AudioFileType.FLAC.validateAs(intact);
		Assert.assertEquals(4410, header.getFrameCount());
		Assert.assertEquals(AudioFileType.readHeader(file(STEREO_FLAC)).getSampleRate(), header.getSampleRate());

		for (String name : List.of(STEREO_AIFF, STEREO_MP3, STEREO_WAV)) {
			AudioFileType type = AudioFileType.forFileName(name);
			Assert.assertEquals(name, AudioFileType.readHeader(file(name)).getFrameCount(),
					type.validateAs(file(name)).getFrameCount());
		}
	}

	/**
	 * Content identity is unchanged and byte-based for every format: two
	 * byte-identical MP3 copies share an identifier, while a WAV and an MP3 of
	 * the same master (and a WAV and a lossless FLAC of it) do not.
	 *
	 * @throws IOException if a fixture cannot be copied
	 */
	@Test(timeout = 60000)
	public void identityIsTheFileBytes() throws IOException {
		Path dir = Files.createTempDirectory("identity");
		File first = AudioFormatFixtures.copy(STEREO_MP3, dir, "first.mp3");
		File second = AudioFormatFixtures.copy(STEREO_MP3, dir, "second.mp3");

		String mp3 = new FileWaveDataProvider(first).getIdentifier();
		Assert.assertNotNull(mp3);
		Assert.assertEquals(mp3, new FileWaveDataProvider(second).getIdentifier());

		String wav = new FileWaveDataProvider(file(STEREO_WAV)).getIdentifier();
		Assert.assertNotEquals(wav, mp3);
		Assert.assertNotEquals(wav, new FileWaveDataProvider(file(STEREO_FLAC)).getIdentifier());
	}
}
