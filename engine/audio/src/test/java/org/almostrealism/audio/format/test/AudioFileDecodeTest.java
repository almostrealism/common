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
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_AIFF;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_FLAC;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_FRAMES;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.MONO_WAV;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_AIFF;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_FLAC;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_FRAMES;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_MP3;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.STEREO_WAV;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.assertFails;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.channel;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.join;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.energyAt;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.file;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.id3v1;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.peak;

/**
 * Decoding AIFF, FLAC and MP3 through {@link WaveData#load(File)} produces the
 * same representation the WAV path produces: a {@code [channels, frames]}
 * collection at the file's native sample rate and channel count, normalised to
 * {@code [-1.0, 1.0]}, with left and right in order. Lossless formats decode to
 * exactly the samples of a WAV of the same master.
 */
public class AudioFileDecodeTest extends TestSuiteBase {

	/**
	 * An {@code .mp3} file that holds MPEG-1 layer I or II reads at its native rate,
	 * with 384 or 1152 samples for each frame. The layer I frames hold a steady value
	 * in the lowest subband, which is audible; the layer II frames allocate no bits to
	 * any subband, which is silence.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void lowerLayersDecode() throws IOException {
		Path dir = Files.createTempDirectory("mpeg-layers");
		int frames = 6;
		BitWriter layer1 = new BitWriter();
		BitWriter layer2 = new BitWriter();

		for (int i = 0; i < frames; i++) {
			// 48 kHz mono without a CRC: 128 kbit/s in layer I, 64 kbit/s in layer II
			layer1.write(0xFFFF44C0L, 32);
			layer1.write(3, 4);
			layer1.write(new byte[15]);
			layer1.write(0, 4);
			layer1.write(6, 6);
			for (int slot = 0; slot < 12; slot++) layer1.write(12, 4);
			while (layer1.length() < (i + 1) * 128 * 8) layer1.write(0, 1);

			layer2.write(0xFFFD44C0L, 32);
			layer2.write(new byte[192 - 4]);
		}

		File first = AudioFormatFixtures.write(dir, "layer1.mp3", layer1.toByteArray());
		File second = AudioFormatFixtures.write(dir, "layer2.mp3", layer2.toByteArray());

		for (File f : List.of(first, second)) {
			WaveData data = WaveData.load(f);
			Assert.assertEquals(f.getName(), 48000, data.getSampleRate());
			Assert.assertEquals(f.getName(), 1, data.getChannelCount());
			Assert.assertEquals(f.getName(), frames * (f == first ? 384 : 1152), data.getFrameCount());
			Assert.assertEquals(f.getName(), data.getFrameCount(),
					AudioFileType.MP3.validateAs(f).getFrameCount());
		}

		Assert.assertTrue(peak(channel(WaveData.load(first), 0)) > 0.05);
		Assert.assertEquals(0.0, peak(channel(WaveData.load(second), 0)), 0.0);
	}

	/**
	 * Every fixture decodes at its native rate and channel count (48 kHz mono
	 * stays 48 kHz mono; 44.1 kHz stereo stays stereo), within the normalised
	 * range, with audible content.
	 *
	 * @throws IOException if a fixture cannot be decoded
	 */
	@Test(timeout = 60000)
	public void nativeRateAndChannelsArePreserved() throws IOException {
		for (String name : List.of(STEREO_WAV, STEREO_FLAC, STEREO_AIFF, STEREO_MP3)) {
			assertShape(name, 44100, 2);
		}

		for (String name : List.of(MONO_WAV, MONO_FLAC, MONO_AIFF, MONO_MP3)) {
			assertShape(name, 48000, 1);
		}
	}

	/**
	 * A lossless FLAC and an AIFF of the same master decode to exactly the
	 * samples the WAV path produces, for 16-bit stereo and 24-bit mono — the
	 * normalisation parity that makes the formats analyse identically.
	 *
	 * @throws IOException if a fixture cannot be decoded
	 */
	@Test(timeout = 60000)
	public void losslessFormatsMatchWav() throws IOException {
		assertSameSamples(STEREO_WAV, STEREO_FLAC, STEREO_FRAMES);
		assertSameSamples(STEREO_WAV, STEREO_AIFF, STEREO_FRAMES);
		assertSameSamples(MONO_WAV, MONO_FLAC, MONO_FRAMES);
		assertSameSamples(MONO_WAV, MONO_AIFF, MONO_FRAMES);
	}

	/**
	 * Channel order is kept: the 660 Hz component lives only in the right
	 * channel of the stereo master, and every stereo format decodes it into
	 * channel 1, not channel 0. For the lossy MP3 this is also the check that the
	 * decoded signal is the encoded tone rather than noise: the mono MP3 carries
	 * its 1 kHz tone far above other frequencies.
	 *
	 * @throws IOException if a fixture cannot be decoded
	 */
	@Test(timeout = 60000)
	public void channelOrderAndContentSurviveDecoding() throws IOException {
		for (String name : List.of(STEREO_FLAC, STEREO_AIFF, STEREO_MP3)) {
			WaveData data = WaveData.load(file(name));
			double left = energyAt(channel(data, 0), 44100, 660);
			double right = energyAt(channel(data, 1), 44100, 660);
			Assert.assertTrue(name + ": 660 Hz should be in the right channel (left "
					+ left + ", right " + right + ")", right > 100 * left);
		}

		WaveData mono = WaveData.load(file(MONO_MP3));
		double[] samples = channel(mono, 0);
		double tone = energyAt(samples, 48000, 1000);
		double other = energyAt(samples, 48000, 440);
		Assert.assertTrue("1 kHz should dominate the mono MP3 (" + tone + " vs " + other + ")",
				tone > 100 * other);
	}

	/**
	 * The header probe reports exactly the frame count a decode produces for
	 * every format, so callers that size buffers from the header before loading
	 * neither truncate nor over-allocate. For MP3 that count is a whole number of
	 * MPEG frames (1152 samples each) and covers at least the encoded master.
	 *
	 * @throws IOException if a fixture cannot be read
	 */
	@Test(timeout = 60000)
	public void headerFrameCountIsAuthoritative() throws IOException {
		for (String name : List.of(STEREO_WAV, STEREO_FLAC, STEREO_AIFF, STEREO_MP3,
				MONO_WAV, MONO_FLAC, MONO_AIFF, MONO_MP3)) {
			AudioFileHeader header = AudioFileType.readHeader(file(name));
			WaveData data = WaveData.load(file(name));

			Assert.assertEquals(name, header.getFrameCount(), data.getFrameCount());
			Assert.assertEquals(name, header.getSampleRate(), data.getSampleRate());
			Assert.assertEquals(name, header.getChannelCount(), data.getChannelCount());
		}

		AudioFileHeader mp3 = AudioFileType.readHeader(file(STEREO_MP3));
		Assert.assertEquals(0, mp3.getFrameCount() % 1152);
		Assert.assertTrue(mp3.getFrameCount() >= STEREO_FRAMES);
	}

	/**
	 * Every fixture listed in {@code manifest.csv} reports, through the header
	 * probe, the rate, channel count and frame count the manifest records.
	 *
	 * @throws IOException if the manifest or a fixture cannot be read
	 */
	@Test(timeout = 60000)
	public void manifestMatchesHeaders() throws IOException {
		List<String> rows = Files.readAllLines(file("manifest.csv").toPath());
		Assert.assertEquals("file,format,rate,channels,frames,license,provenance", rows.get(0));
		Assert.assertEquals(14, rows.size() - 1);

		for (String row : rows.subList(1, rows.size())) {
			String[] columns = row.split(",", 7);
			AudioFileHeader header = AudioFileType.readHeader(file(columns[0]));
			Assert.assertEquals(columns[0], AudioFileType.valueOf(columns[1].toUpperCase(Locale.ROOT)),
					AudioFileType.forFileName(columns[0]));
			Assert.assertEquals(columns[0], Integer.parseInt(columns[2]), header.getSampleRate());
			Assert.assertEquals(columns[0], Integer.parseInt(columns[3]), header.getChannelCount());
			Assert.assertEquals(columns[0], Long.parseLong(columns[4]), header.getFrameCount());
		}
	}

	/**
	 * Uncompressed AIFF-C is read for each compression type that stores plain
	 * samples — big-endian ({@code NONE}), little-endian ({@code sowt}) and
	 * 32-bit float ({@code fl32}) — and decodes to the same values as the
	 * equivalent WAV; a real codec ({@code ima4}) is reported as unreadable.
	 *
	 * @throws IOException if a fixture cannot be written or decoded
	 */
	@Test(timeout = 60000)
	public void aiffCVariants() throws IOException {
		Path dir = Files.createTempDirectory("aifc-variants");
		short[] values = { 0, 16384, -16384, 32767, -32768, 1234 };

		byte[] bigEndian = new byte[values.length * 2];
		byte[] littleEndian = new byte[values.length * 2];
		byte[] floats = new byte[values.length * 4];
		for (int i = 0; i < values.length; i++) {
			bigEndian[2 * i] = (byte) (values[i] >> 8);
			bigEndian[2 * i + 1] = (byte) values[i];
			littleEndian[2 * i] = (byte) values[i];
			littleEndian[2 * i + 1] = (byte) (values[i] >> 8);
			int bits = Float.floatToIntBits(values[i] / 32768f);
			for (int b = 0; b < 4; b++) floats[4 * i + b] = (byte) (bits >> (24 - 8 * b));
		}

		for (String[] variant : new String[][] { { "NONE", "be" }, { "sowt", "le" }, { "fl32", "float" } }) {
			byte[] data = "be".equals(variant[1]) ? bigEndian : "le".equals(variant[1]) ? littleEndian : floats;
			int bits = "float".equals(variant[1]) ? 32 : 16;
			File f = AudioFormatFixtures.write(dir, variant[0] + ".aifc",
					aifc(variant[0], 1, values.length, bits, data));

			double[] decoded = channel(WaveData.load(f), 0);
			Assert.assertEquals(values.length, decoded.length);
			for (int i = 0; i < values.length; i++) {
				Assert.assertEquals(variant[0] + " sample " + i, values[i] / 32768.0, decoded[i], 1e-7);
			}
		}

		File codec = AudioFormatFixtures.write(dir, "ima4.aifc", aifc("ima4", 1, 64, 16, new byte[34]));
		assertFails("ima4", IOException.class, () -> AudioFileType.readHeader(codec));
	}

	/**
	 * A file whose content does not match its extension is not rescued by
	 * content sniffing: a FLAC stream named {@code .wav}, and WAV bytes named
	 * {@code .flac}, {@code .aiff} or {@code .mp3}, each fail with an
	 * {@link IOException} from the decoder the extension selects.
	 *
	 * @throws IOException if a fixture cannot be copied
	 */
	@Test(timeout = 60000)
	public void extensionDecidesTheDecoder() throws IOException {
		Path dir = Files.createTempDirectory("misnamed-audio");
		File flacAsWav = AudioFormatFixtures.copy(STEREO_FLAC, dir, "flac.wav");
		assertFails("flac.wav", IOException.class, () -> WaveData.load(flacAsWav));

		for (String extension : List.of(".flac", ".aiff", ".mp3")) {
			File misnamed = AudioFormatFixtures.copy(STEREO_WAV, dir, "wav" + extension);
			assertFails(extension, IOException.class, () -> AudioFileType.readHeader(misnamed));
			assertFails(extension, IOException.class, () -> WaveData.load(misnamed));
		}

		File unknown = AudioFormatFixtures.copy(STEREO_WAV, dir, "tone.ogg");
		assertFails("tone.ogg", IOException.class, () -> WaveData.load(unknown));
	}

	/**
	 * A hardware failure while a file is decoded, such as reaching the memory limit,
	 * is not the file's fault: it reaches the caller as it is, while any other
	 * unchecked failure inside a decoder is reported as a malformed file.
	 *
	 * @throws IOException if the fixture cannot be copied
	 */
	@Test(timeout = 60000)
	public void hardwareFailureIsNotAMalformedFile() throws IOException {
		Path dir = Files.createTempDirectory("hardware-failure");
		String path = AudioFormatFixtures.copy(STEREO_WAV, dir, "tone.wav").getPath();

		HardwareException full = new HardwareException("Memory max reached");
		Assert.assertSame(full, Assert.assertThrows(HardwareException.class,
				() -> AudioFileType.decode(failingFile(path, full))));

		IllegalStateException damaged = new IllegalStateException("out of range");
		Assert.assertSame(damaged, Assert.assertThrows(IOException.class,
				() -> AudioFileType.decode(failingFile(path, damaged))).getCause());
	}

	/**
	 * Returns a file that can be opened, but fails partway through being decoded, when the
	 * WAV decoder compares its length with the header's.
	 *
	 * @param path    the path of an existing WAV file
	 * @param failure what decoding it fails with
	 * @return the file
	 */
	private static File failingFile(String path, RuntimeException failure) {
		return new File(path) {
			@Override
			public long length() { throw failure; }
		};
	}

	/**
	 * A FLAC whose {@code STREAMINFO} declares far more frames than the file
	 * holds fails with an {@link IOException} rather than allocating the declared
	 * length up front: a count just under the Java array bound is reported as a
	 * truncated stream, and a count beyond it is rejected before decoding.
	 *
	 * @throws IOException if a fixture cannot be copied or patched
	 */
	@Test(timeout = 60000)
	public void declaredFlacLengthIsNotTrusted() throws IOException {
		Path dir = Files.createTempDirectory("flac-declared-length");

		for (long declared : new long[] { 0x7FFFFF00L, 0xFFFFFFFFFL }) {
			File patched = declareFlacFrames(dir, declared);
			assertFails(Long.toHexString(declared), IOException.class, () -> WaveData.load(patched));
		}
	}

	/**
	 * A FLAC whose frames hold more audio than its {@code STREAMINFO} declares
	 * fails with an {@link IOException} instead of silently dropping samples:
	 * both when a frame runs past the declared total, and when a whole extra
	 * frame follows once the declared total has been decoded. The fixture holds
	 * a 4096-frame block followed by a 314-frame block.
	 *
	 * @throws IOException if a fixture cannot be copied or patched
	 */
	@Test(timeout = 60000)
	public void flacAudioBeyondDeclaredLengthIsRejected() throws IOException {
		Path dir = Files.createTempDirectory("flac-overrun");

		for (long declared : new long[] { STEREO_FRAMES - 1, 4096 }) {
			File patched = declareFlacFrames(dir, declared);
			assertFails(Long.toString(declared), IOException.class, () -> WaveData.load(patched));
		}
	}

	/**
	 * Data after the last audio frame that is not another frame, such as a
	 * trailing ID3v1 tag, does not prevent a FLAC from decoding to its declared
	 * length.
	 *
	 * @throws IOException if the fixture cannot be decoded
	 */
	@Test(timeout = 60000)
	public void flacTrailingTagIsIgnored() throws IOException {
		Path dir = Files.createTempDirectory("flac-trailing-tag");
		byte[] tagged = join(Files.readAllBytes(file(STEREO_FLAC).toPath()), id3v1());

		File file = AudioFormatFixtures.write(dir, "tagged.flac", tagged);
		Assert.assertEquals(STEREO_FRAMES, WaveData.load(file).getFrameCount());
	}

	/**
	 * A FLAC whose {@code STREAMINFO} leaves the total unknown (a streamed encode)
	 * still ignores a trailing ID3v1 tag: the header counts the frames by
	 * decoding and the load decodes them, both without reading the tag as a frame.
	 * Without any decodable frame the same stream is unreadable, whether the
	 * metadata is followed by the tag alone or by nothing.
	 *
	 * @throws IOException if a fixture cannot be written or decoded
	 */
	@Test(timeout = 60000)
	public void streamedFlacTrailingTagIsIgnored() throws IOException {
		Path dir = Files.createTempDirectory("flac-streamed-tag");
		byte[] streamed = Files.readAllBytes(declareFlacFrames(dir, 0).toPath());

		File tagged = AudioFormatFixtures.write(dir, "streamed-tagged.flac", join(streamed, id3v1()));
		Assert.assertEquals(STEREO_FRAMES, AudioFileType.readHeader(tagged).getFrameCount());
		Assert.assertEquals(STEREO_FRAMES, WaveData.load(tagged).getFrameCount());

		byte[] metadataOnly = Arrays.copyOf(streamed, flacAudioOffset(streamed));
		File empty = AudioFormatFixtures.write(dir, "streamed-empty.flac", metadataOnly);
		File tagOnly = AudioFormatFixtures.write(dir, "streamed-tag-only.flac", join(metadataOnly, id3v1()));
		for (File f : List.of(empty, tagOnly)) {
			assertFails(f.getName(), IOException.class, () -> AudioFileType.readHeader(f));
			assertFails(f.getName(), IOException.class, () -> WaveData.load(f));
		}
	}

	/**
	 * A leading ID3v2 tag, which some tools prepend to FLAC files, is skipped:
	 * the 10-byte tag header ({@code ID3}, major and minor version, flags, then a
	 * four-byte sync-safe size) is read in order, so the stream after the tag
	 * reads, validates and decodes to the same audio as the untagged file. A tag
	 * whose size needs more than one sync-safe byte, and one with a footer, are
	 * both covered.
	 *
	 * @throws IOException if a fixture cannot be written or decoded
	 */
	@Test(timeout = 60000)
	public void flacLeadingId3v2TagIsSkipped() throws IOException {
		Path dir = Files.createTempDirectory("flac-leading-id3v2");
		byte[] flac = Files.readAllBytes(file(STEREO_FLAC).toPath());
		WaveData untagged = WaveData.load(file(STEREO_FLAC));

		for (int flags : new int[] { 0x00, 0x10 }) {
			String name = "id3v2-" + flags + ".flac";
			File tagged = AudioFormatFixtures.write(dir, name, join(id3v2(300, flags), flac));

			Assert.assertEquals(name, STEREO_FRAMES, AudioFileType.readHeader(tagged).getFrameCount());
			Assert.assertEquals(name, STEREO_FRAMES, AudioFileType.FLAC.validateAs(tagged).getFrameCount());

			WaveData data = WaveData.load(tagged);
			Assert.assertEquals(name, STEREO_FRAMES, data.getFrameCount());
			for (int c = 0; c < untagged.getChannelCount(); c++) {
				Assert.assertArrayEquals(name + " channel " + c, channel(untagged, c), channel(data, c), 0.0);
			}
		}
	}

	/**
	 * Builds an ID3v2.4 tag whose body is padding, with a footer when the flags
	 * say so.
	 *
	 * @param size  the body size in bytes, written as a sync-safe integer
	 * @param flags the header flags; {@code 0x10} adds a 10-byte footer
	 * @return the tag
	 */
	private static byte[] id3v2(int size, int flags) {
		boolean footer = (flags & 0x10) != 0;
		byte[] tag = new byte[10 + size + (footer ? 10 : 0)];
		byte[] header = { 'I', 'D', '3', 4, 0, (byte) flags,
				(byte) ((size >>> 21) & 0x7F), (byte) ((size >>> 14) & 0x7F),
				(byte) ((size >>> 7) & 0x7F), (byte) (size & 0x7F) };
		System.arraycopy(header, 0, tag, 0, 10);

		if (footer) {
			header[0] = '3';
			header[1] = 'D';
			header[2] = 'I';
			System.arraycopy(header, 0, tag, 10 + size, 10);
		}

		return tag;
	}

	/**
	 * An AIFF declaring a very wide frame (tens of thousands of 64-bit channels)
	 * decodes with a read buffer bounded independently of that width, instead of
	 * sizing the buffer as a fixed number of frames and requesting gigabytes.
	 *
	 * @throws IOException if the fixture cannot be written or decoded
	 */
	@Test(timeout = 60000)
	public void wideAiffFrameUsesBoundedBuffer() throws IOException {
		Path dir = Files.createTempDirectory("aiff-wide-frame");
		int channels = Short.MAX_VALUE;
		byte[] samples = new byte[channels * 8];
		// First channel at half scale, as a big-endian 64-bit integer
		samples[0] = 0x40;

		File wide = AudioFormatFixtures.write(dir, "wide.aifc", aifc("NONE", channels, 1, 64, samples));
		WaveData data = WaveData.load(wide);
		Assert.assertEquals(channels, data.getChannelCount());
		Assert.assertEquals(1, data.getFrameCount());
		Assert.assertEquals(0.5, channel(data, 0)[0], 1e-9);
		Assert.assertEquals(0.0, channel(data, channels - 1)[0], 0.0);
	}

	/**
	 * Returns the offset of the first audio frame of a FLAC stream, just past its
	 * last metadata block.
	 *
	 * @param bytes the stream, starting with the {@code fLaC} marker
	 * @return the offset of the first audio frame
	 */
	private static int flacAudioOffset(byte[] bytes) {
		int position = 4;
		boolean last = false;

		while (!last) {
			last = (bytes[position] & 0x80) != 0;
			int length = ((bytes[position + 1] & 0xFF) << 16)
					| ((bytes[position + 2] & 0xFF) << 8) | (bytes[position + 3] & 0xFF);
			position += 4 + length;
		}

		return position;
	}

	/**
	 * Copies the stereo FLAC fixture with its {@code STREAMINFO} total frame
	 * count replaced.
	 *
	 * @param dir      the directory to write the copy into
	 * @param declared the total frame count to declare
	 * @return the patched copy
	 * @throws IOException if the fixture cannot be copied or patched
	 */
	private static File declareFlacFrames(Path dir, long declared) throws IOException {
		File patched = AudioFormatFixtures.copy(STEREO_FLAC, dir, Long.toHexString(declared) + ".flac");
		byte[] bytes = Files.readAllBytes(patched.toPath());

		// STREAMINFO is the first metadata block; its 36-bit total-samples field
		// starts in the low nibble of byte 13 of the block body, which follows the
		// 4-byte "fLaC" marker and the 4-byte block header
		bytes[21] = (byte) ((bytes[21] & 0xF0) | (int) ((declared >>> 32) & 0x0F));
		for (int i = 0; i < 4; i++) bytes[22 + i] = (byte) (declared >>> (24 - 8 * i));
		Files.write(patched.toPath(), bytes);
		return patched;
	}

	/**
	 * Decodes a fixture and checks its rate, channel count, normalised range and
	 * that it is not silent.
	 *
	 * @param name     the fixture
	 * @param rate     the expected native sample rate
	 * @param channels the expected native channel count
	 * @throws IOException if the fixture cannot be decoded
	 */
	private void assertShape(String name, int rate, int channels) throws IOException {
		WaveData data = WaveData.load(file(name));
		Assert.assertEquals(name, rate, data.getSampleRate());
		Assert.assertEquals(name, channels, data.getChannelCount());

		for (int c = 0; c < channels; c++) {
			double peak = peak(channel(data, c));
			Assert.assertTrue(name + " channel " + c + " peak " + peak, peak > 0.1 && peak <= 1.0);
		}
	}

	/**
	 * Asserts two fixtures decode to identical samples.
	 *
	 * @param reference the WAV fixture
	 * @param other     the lossless fixture to compare
	 * @param frames    the expected frame count
	 * @throws IOException if a fixture cannot be decoded
	 */
	private void assertSameSamples(String reference, String other, int frames) throws IOException {
		WaveData expected = WaveData.load(file(reference));
		WaveData actual = WaveData.load(file(other));
		Assert.assertEquals(other, frames, expected.getFrameCount());
		Assert.assertEquals(other, frames, actual.getFrameCount());
		Assert.assertEquals(other, expected.getChannelCount(), actual.getChannelCount());

		for (int c = 0; c < expected.getChannelCount(); c++) {
			Assert.assertArrayEquals(other + " channel " + c,
					channel(expected, c), channel(actual, c), 1e-7);
		}
	}

	/**
	 * Builds an AIFF-C file at 44.1 kHz.
	 *
	 * @param compression the four-character compression type
	 * @param channels    the channel count
	 * @param frames      the frame count
	 * @param bits        the sample size
	 * @param samples     the sample bytes
	 * @return the file's bytes
	 * @throws IOException never
	 */
	private static byte[] aifc(String compression, int channels, int frames, int bits, byte[] samples)
			throws IOException {
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		DataOutputStream out = new DataOutputStream(body);
		out.writeBytes("AIFC");

		out.writeBytes("COMM");
		out.writeInt(24);
		out.writeShort(channels);
		out.writeInt(frames);
		out.writeShort(bits);
		// 44100 as an 80-bit extended float
		out.write(new byte[] { 0x40, 0x0E, (byte) 0xAC, 0x44, 0, 0, 0, 0, 0, 0 });
		out.writeBytes(compression);
		out.writeShort(0);

		out.writeBytes("SSND");
		out.writeInt(8 + samples.length);
		out.writeInt(0);
		out.writeInt(0);
		out.write(samples);
		if (samples.length % 2 == 1) out.write(0);

		ByteArrayOutputStream file = new ByteArrayOutputStream();
		DataOutputStream form = new DataOutputStream(file);
		form.writeBytes("FORM");
		form.writeInt(body.size());
		form.write(body.toByteArray());
		return file.toByteArray();
	}
}
