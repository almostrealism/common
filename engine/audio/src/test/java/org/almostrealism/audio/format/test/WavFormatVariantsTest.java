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

import org.almostrealism.audio.WavFile;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads the WAV variants beyond plain integer PCM: IEEE float (format code 3,
 * 32- and 64-bit samples) and {@code WAVE_FORMAT_EXTENSIBLE} (code 0xFFFE) whose
 * sub-format is integer PCM or IEEE float, in mono and multi-channel layouts.
 *
 * <p>Every fixture is built byte by byte inside the test by {@link #riff},
 * {@link #basicFormat} and {@link #extensibleFormat} from a small table of known
 * integer sample values, so no binary file is committed. The float fixtures store
 * {@code k / 2^(bits - 1)} for the same integers {@code k} an integer-PCM fixture
 * stores, and both must decode to exactly the same normalised values, which is the
 * scaling the integer path applies ({@code k / 2^(8n - 1)} for an {@code n}-byte
 * sample). Every value used is exactly representable in single precision, so the
 * comparison is exact whatever precision the staging buffer uses.</p>
 *
 * <p>Malformed headers (a truncated format chunk, a sub-format that is neither PCM
 * nor float, sizes that do not agree, a data chunk longer than the file) must fail
 * with an {@link IOException} naming the problem, before any sample memory is
 * allocated.</p>
 */
public class WavFormatVariantsTest extends TestSuiteBase {
	/** Plain integer PCM format code. */
	private static final int PCM = 1;

	/** IEEE float format code. */
	private static final int IEEE_FLOAT = 3;

	/** {@code WAVE_FORMAT_EXTENSIBLE} format code. */
	private static final int EXTENSIBLE = 0xFFFE;

	/** Sample rate of every fixture. */
	private static final int RATE = 48000;

	/** Known 16-bit sample values, including both full-scale extremes. */
	private static final int[] SAMPLES_16 = {0, 16384, -16384, 32767, -32768, 1, -1, 8192};

	/** Known 24-bit sample values, including both full-scale extremes. */
	private static final int[] SAMPLES_24 = {0, 4194304, -4194304, 8388607, -8388608, 1, -1, 123456};

	/**
	 * A 32-bit IEEE-float mono file holding {@code k / 2^15} decodes to exactly the
	 * values a 16-bit integer file holding {@code k} decodes to, and to the known
	 * values themselves.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void float32MonoMatchesSixteenBitPcm() throws IOException {
		Path dir = Files.createTempDirectory("wav-float32");
		File pcm = write(dir, "pcm16.wav", riff(basicFormat(PCM, 1, 16), integers(SAMPLES_16, 2, 0)));
		File flt = write(dir, "float32.wav", riff(basicFormat(IEEE_FLOAT, 1, 32), floats(SAMPLES_16, 15)));

		double[] expected = normalised(SAMPLES_16, 15);
		assertDecodes(pcm, 1, expected);
		assertDecodes(flt, 1, expected);
	}

	/**
	 * A 64-bit IEEE-float stereo file decodes each channel to exactly the values a
	 * 24-bit integer stereo file of the same samples decodes to.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void float64StereoMatchesTwentyFourBitPcm() throws IOException {
		Path dir = Files.createTempDirectory("wav-float64");
		int[] interleaved = interleave(SAMPLES_24, reversed(SAMPLES_24));
		File pcm = write(dir, "pcm24.wav", riff(basicFormat(PCM, 2, 24), integers(interleaved, 3, 0)));
		File flt = write(dir, "float64.wav", riff(basicFormat(IEEE_FLOAT, 2, 64), doubles(interleaved, 23)));

		double[] expected = normalised(interleaved, 23);
		assertDecodes(pcm, 2, expected);
		assertDecodes(flt, 2, expected);
	}

	/**
	 * An extensible header wrapping 24-bit integer PCM in stereo decodes exactly as
	 * the plain 24-bit integer file of the same samples, and reports its valid bits
	 * and channel mask.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void extensiblePcmMatchesPlainPcm() throws IOException {
		Path dir = Files.createTempDirectory("wav-ext-pcm");
		int[] interleaved = interleave(SAMPLES_24, reversed(SAMPLES_24));
		File ext = write(dir, "ext-pcm24.wav",
				riff(extensibleFormat(2, 24, 24, 0x3, PCM), integers(interleaved, 3, 0)));

		assertDecodes(ext, 2, normalised(interleaved, 23));

		try (WavFile w = WavFile.openWavFile(ext)) {
			Assert.assertEquals(24, w.getValidBits());
			Assert.assertEquals(0x3, w.getChannelMask());
			Assert.assertFalse(w.isFloatingPoint());
		}
	}

	/**
	 * An extensible header declaring 24 valid bits in a 32-bit container, with four
	 * channels, decodes the left-justified samples to the same values as 24-bit
	 * integer PCM.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void extensiblePcmInWiderContainerMatchesPcm() throws IOException {
		Path dir = Files.createTempDirectory("wav-ext-pcm32");
		int[] interleaved = interleave(SAMPLES_24, reversed(SAMPLES_24), SAMPLES_24, reversed(SAMPLES_24));
		File ext = write(dir, "ext-pcm24in32.wav",
				riff(extensibleFormat(4, 32, 24, 0x33, PCM), integers(interleaved, 4, 8)));

		assertDecodes(ext, 4, normalised(interleaved, 23));

		try (WavFile w = WavFile.openWavFile(ext)) {
			Assert.assertEquals(24, w.getValidBits());
			Assert.assertEquals(4, w.getNumChannels());
		}
	}

	/**
	 * An extensible header wrapping 32-bit IEEE float, in mono and in four channels,
	 * decodes exactly to the known values.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void extensibleFloatDecodesKnownValues() throws IOException {
		Path dir = Files.createTempDirectory("wav-ext-float");
		File mono = write(dir, "ext-float-mono.wav",
				riff(extensibleFormat(1, 32, 32, 0x4, IEEE_FLOAT), floats(SAMPLES_16, 15)));
		int[] quad = interleave(SAMPLES_16, reversed(SAMPLES_16), SAMPLES_16, reversed(SAMPLES_16));
		File four = write(dir, "ext-float-quad.wav",
				riff(extensibleFormat(4, 32, 32, 0x33, IEEE_FLOAT), floats(quad, 15)));

		assertDecodes(mono, 1, normalised(SAMPLES_16, 15));
		assertDecodes(four, 4, normalised(quad, 15));

		try (WavFile w = WavFile.openWavFile(four)) {
			Assert.assertTrue(w.isFloatingPoint());
		}
	}

	/**
	 * A float file read through the integer frame readers fails clearly, since its
	 * samples are not integers, instead of returning raw bit patterns.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void floatFileRefusesIntegerFrames() throws IOException {
		Path dir = Files.createTempDirectory("wav-float-int");
		File flt = write(dir, "float32.wav", riff(basicFormat(IEEE_FLOAT, 1, 32), floats(SAMPLES_16, 15)));

		assertRejected(flt, "floating-point", w -> w.readFrames(new int[SAMPLES_16.length], SAMPLES_16.length));
		assertRejected(flt, "floating-point", w -> w.readFrames(new long[SAMPLES_16.length], SAMPLES_16.length));
		assertRejected(flt, "floating-point", w -> w.readFrames(new int[1][SAMPLES_16.length], SAMPLES_16.length));
		assertRejected(flt, "floating-point", w -> w.readFrames(new long[1][SAMPLES_16.length], SAMPLES_16.length));
	}

	/**
	 * The interleaved and the per-channel {@code double} readers return float
	 * samples unscaled.
	 *
	 * @throws IOException if the fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void floatFileReadsIntoDoubleArrays() throws IOException {
		Path dir = Files.createTempDirectory("wav-float-double");
		int[] interleaved = interleave(SAMPLES_16, reversed(SAMPLES_16));
		File flt = write(dir, "float32.wav", riff(basicFormat(IEEE_FLOAT, 2, 32), floats(interleaved, 15)));
		int frames = SAMPLES_16.length;

		try (WavFile w = WavFile.openWavFile(flt)) {
			double[] flat = new double[interleaved.length];
			Assert.assertEquals(frames, w.readFrames(flat, frames));
			Assert.assertArrayEquals(normalised(interleaved, 15), flat, 0.0);
		}

		try (WavFile w = WavFile.openWavFile(flt)) {
			double[][] channels = new double[2][frames];
			Assert.assertEquals(frames, w.readFrames(channels, frames));
			Assert.assertArrayEquals(normalised(SAMPLES_16, 15), channels[0], 0.0);
			Assert.assertArrayEquals(normalised(reversed(SAMPLES_16), 15), channels[1], 0.0);
		}
	}

	/**
	 * The integer readers return each sample's whole container, so 24 valid bits in a
	 * 32-bit container read as the 24-bit values once shifted by the padding bits.
	 *
	 * @throws IOException if the fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void integerFramesHoldTheWholeContainer() throws IOException {
		Path dir = Files.createTempDirectory("wav-ext-int");
		File ext = write(dir, "ext-pcm24in32.wav",
				riff(extensibleFormat(1, 32, 24, 0x4, PCM), integers(SAMPLES_24, 4, 8)));

		try (WavFile w = WavFile.openWavFile(ext)) {
			int[] stored = new int[SAMPLES_24.length];
			Assert.assertEquals(stored.length, w.readFrames(stored, stored.length));
			Assert.assertEquals(8, w.getPaddingBits());

			for (int i = 0; i < stored.length; i++) {
				Assert.assertEquals(SAMPLES_24[i] << 8, stored[i]);
				Assert.assertEquals(SAMPLES_24[i], stored[i] >> w.getPaddingBits());
			}
		}
	}

	/**
	 * Eight valid bits in a 16-bit container are signed and scaled by the container,
	 * not read as the unsigned samples of an 8-bit container.
	 *
	 * @throws IOException if the fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void eightValidBitsInWiderContainerAreSigned() throws IOException {
		Path dir = Files.createTempDirectory("wav-ext-pcm8in16");
		int[] samples = {0, 64, -64, 127, -128, 1, -1, 32};
		File ext = write(dir, "ext-pcm8in16.wav",
				riff(extensibleFormat(1, 16, 8, 0x4, PCM), integers(samples, 2, 8)));

		assertDecodes(ext, 1, normalised(samples, 7));
	}

	/**
	 * An extensible header declaring zero valid bits uses the container width.
	 *
	 * @throws IOException if the fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void zeroValidBitsMeansWholeContainer() throws IOException {
		Path dir = Files.createTempDirectory("wav-ext-valid0");
		File ext = write(dir, "ext-valid0.wav",
				riff(extensibleFormat(1, 16, 0, 0x4, PCM), integers(SAMPLES_16, 2, 0)));

		assertDecodes(ext, 1, normalised(SAMPLES_16, 15));
		try (WavFile w = WavFile.openWavFile(ext)) {
			Assert.assertEquals(16, w.getValidBits());
		}
	}

	/**
	 * Format chunks longer than their fields need (the usual 18-byte float chunk, an
	 * odd-sized one with its pad byte, and an extensible one with trailing bytes)
	 * leave the reader at the next chunk.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void longerFormatChunksAreSkippedToTheirEnd() throws IOException {
		Path dir = Files.createTempDirectory("wav-long-fmt");
		double[] expected = normalised(SAMPLES_16, 15);

		for (int size : new int[]{17, 18, 41, 60}) {
			byte[] fmt = Arrays.copyOf(basicFormat(IEEE_FLOAT, 1, 32), size);
			assertDecodes(write(dir, "float-" + size + ".wav", riff(fmt, floats(SAMPLES_16, 15))), 1, expected);
		}

		for (int size : new int[]{41, 60}) {
			byte[] fmt = Arrays.copyOf(extensibleFormat(1, 16, 16, 0x4, PCM), size);
			assertDecodes(write(dir, "ext-" + size + ".wav", riff(fmt, integers(SAMPLES_16, 2, 0))), 1, expected);
		}
	}

	/**
	 * A container too wide to read a sample from, or one that is not whole bytes, is
	 * rejected even when its valid bits are acceptable; so are float samples with
	 * unused bits, and zero or out-of-range basic fields.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void unreadableSampleLayoutsFail() throws IOException {
		Path dir = Files.createTempDirectory("wav-layouts");

		assertRejected(write(dir, "wide.wav",
				riff(extensibleFormat(1, 72, 24, 0x4, PCM), new byte[72])), "72-bit container", null);
		assertRejected(write(dir, "partial.wav",
				riff(extensibleFormat(1, 20, 20, 0x4, PCM), new byte[24])), "whole bytes", null);
		assertRejected(write(dir, "float-valid.wav",
				riff(extensibleFormat(1, 32, 24, 0x4, IEEE_FLOAT), new byte[32])), "floating-point", null);
		assertRejected(write(dir, "channels.wav",
				riff(basicFormat(PCM, 0, 16), new byte[16])), "Number of channels", null);
		assertRejected(write(dir, "bits-low.wav",
				riff(basicFormat(PCM, 1, 1), new byte[16])), "less than 2", null);
		assertRejected(write(dir, "bits-high.wav",
				riff(basicFormat(PCM, 1, 72), new byte[72])), "greater than 64", null);

		byte[] noAlign = basicFormat(PCM, 1, 16);
		putLe(noAlign, 12, 0, 2);
		assertRejected(write(dir, "align.wav", riff(noAlign, new byte[16])), "Block Align", null);
	}

	/**
	 * A folder of the float and extensible variants yields a readable file-backed
	 * provider for each file.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void folderOfVariantsYieldsReadableProviders() throws IOException {
		Path dir = Files.createTempDirectory("wav-variants-scan");
		int[] stereo = interleave(SAMPLES_24, reversed(SAMPLES_24));
		write(dir, "a-float32.wav", riff(basicFormat(IEEE_FLOAT, 1, 32), floats(SAMPLES_16, 15)));
		write(dir, "b-float64.wav", riff(basicFormat(IEEE_FLOAT, 2, 64), doubles(stereo, 23)));
		write(dir, "c-ext-pcm.wav", riff(extensibleFormat(2, 24, 24, 0x3, PCM), integers(stereo, 3, 0)));
		write(dir, "d-ext-float.wav", riff(extensibleFormat(2, 32, 32, 0x3, IEEE_FLOAT), floats(stereo, 23)));

		Map<String, FileWaveDataProvider> providers = new TreeMap<>();
		for (FileWaveDataProviderNode child : new FileWaveDataProviderNode(dir.toFile()).getChildren()) {
			FileWaveDataProvider provider = child.get();
			if (provider != null) providers.put(child.getName(), provider);
		}

		Assert.assertEquals(List.of("a-float32.wav", "b-float64.wav", "c-ext-pcm.wav", "d-ext-float.wav"),
				List.copyOf(providers.keySet()));
		for (Map.Entry<String, FileWaveDataProvider> entry : providers.entrySet()) {
			Assert.assertTrue(entry.getKey(), entry.getValue().isReadable());
			Assert.assertEquals(entry.getKey(), SAMPLES_16.length, entry.getValue().getCountLong());
		}
	}

	/**
	 * Compression codes other than PCM, IEEE float and extensible (here ADPCM, 2)
	 * still fail with a clear message.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void unsupportedCompressionCodeFails() throws IOException {
		Path dir = Files.createTempDirectory("wav-adpcm");
		File adpcm = write(dir, "adpcm.wav", riff(basicFormat(2, 1, 16), integers(SAMPLES_16, 2, 0)));
		assertRejected(adpcm, "Compression Code 2 not supported", null);
	}

	/**
	 * An extensible header whose sub-format is neither PCM nor IEEE float, or whose
	 * GUID does not carry the standard {@code KSDATAFORMAT} suffix, fails clearly.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void unsupportedSubFormatFails() throws IOException {
		Path dir = Files.createTempDirectory("wav-ext-sub");
		File adpcm = write(dir, "ext-adpcm.wav",
				riff(extensibleFormat(1, 16, 16, 0x4, 2), integers(SAMPLES_16, 2, 0)));
		assertRejected(adpcm, "sub-format", null);

		byte[] fmt = extensibleFormat(1, 16, 16, 0x4, PCM);
		fmt[39] ^= 0x01;
		File foreign = write(dir, "ext-foreign.wav", riff(fmt, integers(SAMPLES_16, 2, 0)));
		assertRejected(foreign, "sub-format", null);
	}

	/**
	 * Extensible format chunks too short to hold the extension, whether declared
	 * short or cut off by the end of the file, fail clearly.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void truncatedFormatChunkFails() throws IOException {
		Path dir = Files.createTempDirectory("wav-ext-truncated");

		byte[] declaredShort = Arrays.copyOf(extensibleFormat(1, 16, 16, 0x4, PCM), 18);
		putLe(declaredShort, 16, 0, 2);
		File shortChunk = write(dir, "ext-short.wav", riff(declaredShort, integers(SAMPLES_16, 2, 0)));
		assertRejected(shortChunk, "extensible", null);

		byte[] smallExtension = extensibleFormat(1, 16, 16, 0x4, PCM);
		putLe(smallExtension, 16, 10, 2);
		File smallCb = write(dir, "ext-small-cb.wav", riff(smallExtension, integers(SAMPLES_16, 2, 0)));
		assertRejected(smallCb, "extensible", null);

		byte[] full = riff(extensibleFormat(1, 16, 16, 0x4, PCM), new byte[0]);
		byte[] cut = Arrays.copyOf(full, 12 + 8 + 24);
		putLe(cut, 4, cut.length - 8, 4);
		File cutOff = write(dir, "ext-cut.wav", cut);
		assertRejected(cutOff, "end of file", null);

		byte[] tiny = Arrays.copyOf(basicFormat(PCM, 1, 16), 10);
		File tinyFmt = write(dir, "fmt-tiny.wav", riff(tiny, integers(SAMPLES_16, 2, 0)));
		assertRejected(tinyFmt, "format chunk", null);
	}

	/**
	 * A format chunk declaring more bytes than the file holds fails at that chunk,
	 * rather than being skipped past the end of the file and reported later as a
	 * missing chunk.
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void oversizedFormatChunkFails() throws IOException {
		Path dir = Files.createTempDirectory("wav-fmt-oversized");

		byte[] bytes = riff(basicFormat(PCM, 1, 16), integers(SAMPLES_16, 2, 0));
		putLe(bytes, 12 + 4, 0x10000, 4);
		assertRejected(write(dir, "fmt-long.wav", bytes), "exceeds", null);
	}

	/**
	 * Chunks the reader does not recognise (an odd-sized {@code LIST} chunk with its
	 * pad byte ahead of the format chunk, and an even-sized {@code JUNK} chunk between
	 * the format and data chunks) are skipped to their end, so the samples after them
	 * decode exactly; an unknown chunk declaring more bytes than the file holds fails
	 * at that chunk.
	 *
	 * @throws IOException if a fixture cannot be written or read
	 */
	@Test(timeout = 60000)
	public void unknownChunksAreSkipped() throws IOException {
		Path dir = Files.createTempDirectory("wav-unknown-chunks");
		byte[] plain = riff(basicFormat(PCM, 1, 16), integers(SAMPLES_16, 2, 0));
		int dataOffset = 12 + 8 + 16;

		byte[] list = chunk("LIST", new byte[]{'I', 'N', 'F'});
		byte[] junk = chunk("JUNK", new byte[]{1, 2, 3, 4, 5, 6});
		byte[] withChunks = splice(splice(plain, dataOffset, junk), 12, list);
		assertDecodes(write(dir, "unknown.wav", withChunks), 1, normalised(SAMPLES_16, 15));

		byte[] oversized = splice(plain, dataOffset, chunk("JUNK", new byte[4]));
		putLe(oversized, dataOffset + 4, 0x10000, 4);
		assertRejected(write(dir, "unknown-long.wav", oversized), "exceeds", null);
	}

	/**
	 * Builds a chunk with the given identifier and body, followed by a pad byte when
	 * the body has an odd length.
	 *
	 * @param id   the four-character chunk identifier
	 * @param body the chunk body
	 * @return the chunk bytes
	 */
	private static byte[] chunk(String id, byte[] body) {
		ByteBuffer out = ByteBuffer.allocate(8 + body.length + body.length % 2).order(ByteOrder.LITTLE_ENDIAN);
		out.put(id.getBytes(StandardCharsets.US_ASCII)).putInt(body.length).put(body);
		return out.array();
	}

	/**
	 * Inserts a chunk into RIFF file bytes at the given offset and updates the RIFF
	 * size field to match.
	 *
	 * @param file   the RIFF file bytes
	 * @param offset the offset to insert at
	 * @param chunk  the chunk bytes
	 * @return the new file bytes
	 */
	private static byte[] splice(byte[] file, int offset, byte[] chunk) {
		byte[] out = new byte[file.length + chunk.length];
		System.arraycopy(file, 0, out, 0, offset);
		System.arraycopy(chunk, 0, out, offset, chunk.length);
		System.arraycopy(file, offset, out, offset + chunk.length, file.length - offset);
		putLe(out, 4, out.length - 8, 4);
		return out;
	}

	/**
	 * Writing refuses a layout the basic format chunk cannot declare or the writer
	 * cannot quantise into: valid bits outside 2 to 64, a channel count outside 1 to
	 * 65535, a frame wider than the 2-byte block align, and a byte rate wider than the
	 * 4-byte average-bytes-per-second field.
	 */
	@Test(timeout = 60000)
	public void unwritableFormatFails() {
		assertUnwritable(1, 65, RATE, "valid bits");
		assertUnwritable(1, 1, RATE, "valid bits");
		assertUnwritable(0, 16, RATE, "channels");
		assertUnwritable(65535, 16, RATE, "block align");
		assertUnwritable(2, 16, 1L << 30, "byte rate");
	}

	/**
	 * The largest byte rate the average-bytes-per-second field can declare for 16-bit
	 * stereo is accepted, and the header holds it unwrapped.
	 *
	 * @throws IOException if the file cannot be written
	 */
	@Test(timeout = 60000)
	public void largestByteRateIsWritten() throws IOException {
		long rate = (1L << 30) - 1;
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (WavFile w = WavFile.newWavFile(out, 2, 1, 16, rate)) {
			w.writeFrames(new double[2], 1);
		}

		ByteBuffer header = ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
		Assert.assertEquals("sample rate", rate, Integer.toUnsignedLong(header.getInt(24)));
		Assert.assertEquals("byte rate", 4 * rate, Integer.toUnsignedLong(header.getInt(28)));
	}

	/**
	 * A sample, once read as a normalised value, is written back as the same sample: writing is
	 * the exact inverse of reading, at the unsigned depths, at depths narrower than their
	 * container, and at the widest signed depths, both full scales included. Above 53 bits a
	 * double holds only every {@code step}-th sample near full scale, so the samples used there
	 * are multiples of that step; at every other depth they are neighbours of full scale.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void readSamplesAreWrittenBackUnchanged() throws IOException {
		for (int bits : new int[] {4, 8, 12, 16, 20, 24, 32, 53, 63, 64}) {
			boolean signed = bits > 8;
			long max = signed ? Long.MAX_VALUE >> (64 - bits) : (1L << bits) - 1;
			long min = signed ? -max - 1 : 0;
			long step = 1L << Math.max(0, bits - 54);
			long[] samples = {min, min + step, max, max + 1 - 2 * step, signed ? 0 : max / 2, 1,
					signed ? -1 : max / 2 + 1, (max / 3) & -step};
			int padding = 8 * ((bits + 7) / 8) - bits;

			long[][] stored = new long[1][samples.length];
			for (int i = 0; i < samples.length; i++) stored[0][i] = samples[i] << padding;

			ByteArrayOutputStream original = new ByteArrayOutputStream();
			try (WavFile w = WavFile.newWavFile(original, 1, samples.length, bits, RATE)) {
				Assert.assertEquals(samples.length, w.writeFrames(stored, samples.length));
			}

			double[][] values = new double[1][samples.length];
			Path dir = Files.createTempDirectory("wav-rewrite");
			try (WavFile r = WavFile.openWavFile(write(dir, "read-" + bits + ".wav", original.toByteArray()))) {
				Assert.assertEquals(samples.length, r.readFrames(values, samples.length));
			}

			ByteArrayOutputStream rewritten = new ByteArrayOutputStream();
			try (WavFile w = WavFile.newWavFile(rewritten, 1, samples.length, bits, RATE)) {
				Assert.assertEquals(samples.length, w.writeFrames(values, samples.length));
			}

			Assert.assertArrayEquals(bits + "-bit samples written back", original.toByteArray(), rewritten.toByteArray());
		}
	}

	/**
	 * At 64 bits, where a sample has more bits than a double has mantissa, the values just
	 * below full scale are written as the exact power-of-two scaling of the value: strictly
	 * decreasing as the value decreases, positive, and capped at the largest sample only for
	 * {@code +1.0} itself. Negative full scale is the smallest sample.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 60000)
	public void sixtyFourBitValuesNearFullScaleAreExact() throws IOException {
		int count = 64;
		double[][] values = new double[1][count + 1];
		for (int i = 0; i < count; i++) values[0][i] = 1.0 - Math.scalb((double) i, -53);
		values[0][count] = -1.0;

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (WavFile w = WavFile.newWavFile(out, 1, count + 1, 64, RATE)) {
			Assert.assertEquals(count + 1, w.writeFrames(values, count + 1));
		}

		long[][] stored = new long[1][count + 1];
		Path dir = Files.createTempDirectory("wav-near-full-scale");
		try (WavFile r = WavFile.openWavFile(write(dir, "near-full-scale-64.wav", out.toByteArray()))) {
			Assert.assertEquals(count + 1, r.readFrames(stored, count + 1));
		}

		Assert.assertEquals("positive full scale", Long.MAX_VALUE, stored[0][0]);
		for (int i = 1; i < count; i++) {
			Assert.assertEquals("1 - " + i + " ulp", Long.MAX_VALUE - ((long) i << 10) + 1, stored[0][i]);
			Assert.assertTrue("decreasing at " + i, stored[0][i] < stored[0][i - 1]);
			Assert.assertTrue("positive at " + i, stored[0][i] > 0);
		}
		Assert.assertEquals("negative full scale", Long.MIN_VALUE, stored[0][count]);
	}

	/**
	 * Asserts that creating a writer for the given layout fails with a message
	 * containing {@code expected}.
	 *
	 * @param channels  the channel count
	 * @param validBits the valid bits per sample
	 * @param rate      the sample rate in Hz
	 * @param expected  text the exception message must contain
	 */
	private static void assertUnwritable(int channels, int validBits, long rate, String expected) {
		try (WavFile w = WavFile.newWavFile(new ByteArrayOutputStream(), channels, 1, validBits, rate)) {
			Assert.fail(channels + " channels of " + validBits + " bits: expected an IOException");
		} catch (IOException e) {
			Assert.assertTrue("message \"" + e.getMessage() + "\" lacks \"" + expected + "\"",
					String.valueOf(e.getMessage()).contains(expected));
		}
	}

	/**
	 * Header sizes that do not agree with each other fail clearly: a block align
	 * that does not match the channels and container, valid bits wider than the
	 * container, a float sample width other than 32 or 64 bits, and a data chunk
	 * declaring more bytes than the file holds (which must fail before the reader
	 * would allocate for it).
	 *
	 * @throws IOException if a fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void disagreeingSizesFail() throws IOException {
		Path dir = Files.createTempDirectory("wav-sizes");

		byte[] badAlign = extensibleFormat(2, 24, 24, 0x3, PCM);
		putLe(badAlign, 12, 4, 2);
		assertRejected(write(dir, "align.wav", riff(badAlign, integers(SAMPLES_16, 2, 0))), "Block Align", null);

		byte[] wideValid = extensibleFormat(1, 16, 24, 0x4, PCM);
		assertRejected(write(dir, "valid.wav", riff(wideValid, integers(SAMPLES_16, 2, 0))), "valid bits", null);

		assertRejected(write(dir, "float24.wav", riff(basicFormat(IEEE_FLOAT, 1, 24), integers(SAMPLES_24, 3, 0))),
				"floating-point", null);

		byte[] valid = riff(basicFormat(PCM, 1, 16), integers(SAMPLES_16, 2, 0));
		putLe(valid, 12 + 8 + 16 + 4, 0x7FFFFFF0L, 4);
		assertRejected(write(dir, "data-long.wav", valid), "exceeds", null);
	}

	/**
	 * Decodes a file through the audio-file decoding path and asserts its channel
	 * count and its interleaved samples exactly.
	 *
	 * @param file        the file
	 * @param channels    the expected channel count
	 * @param interleaved the expected normalised samples, interleaved
	 * @throws IOException if decoding fails
	 */
	private static void assertDecodes(File file, int channels, double[] interleaved) throws IOException {
		WaveData data = AudioFileType.decode(file);
		Assert.assertEquals(file.getName(), channels, data.getChannelCount());
		Assert.assertEquals(file.getName(), RATE, data.getSampleRate());

		int frames = interleaved.length / channels;
		Assert.assertEquals(file.getName(), frames, data.getFrameCount());
		for (int c = 0; c < channels; c++) {
			double[] actual = AudioFormatFixtures.channel(data, c);
			for (int f = 0; f < frames; f++) {
				Assert.assertEquals(file.getName() + " channel " + c + " frame " + f,
						interleaved[f * channels + c], actual[f], 0.0);
			}
		}
	}

	/**
	 * Asserts that opening a file (and then running {@code read}, when given) fails
	 * with an {@link IOException} whose message contains {@code expected}.
	 *
	 * @param file     the file
	 * @param expected text the failure message must contain
	 * @param read     an action run on the opened file, or null to test opening only
	 */
	private static void assertRejected(File file, String expected, ReadAction read) {
		try (WavFile w = WavFile.openWavFile(file)) {
			if (read != null) read.run(w);
		} catch (IOException e) {
			Assert.assertTrue(file.getName() + ": message \"" + e.getMessage() + "\" lacks \"" + expected + "\"",
					String.valueOf(e.getMessage()).contains(expected));
			return;
		}

		Assert.fail(file.getName() + ": expected an IOException containing \"" + expected + "\"");
	}

	/** An action on an opened {@link WavFile}. */
	@FunctionalInterface
	private interface ReadAction {
		/**
		 * Runs the action.
		 *
		 * @param w the opened file
		 * @throws IOException if reading fails
		 */
		void run(WavFile w) throws IOException;
	}

	/**
	 * Builds the 16-byte body of a basic format chunk.
	 *
	 * @param code     the format code
	 * @param channels the channel count
	 * @param bits     the bits per sample
	 * @return the format chunk body
	 */
	private static byte[] basicFormat(int code, int channels, int bits) {
		byte[] fmt = new byte[16];
		int blockAlign = channels * ((bits + 7) / 8);
		putLe(fmt, 0, code, 2);
		putLe(fmt, 2, channels, 2);
		putLe(fmt, 4, RATE, 4);
		putLe(fmt, 8, (long) RATE * blockAlign, 4);
		putLe(fmt, 12, blockAlign, 2);
		putLe(fmt, 14, bits, 2);
		return fmt;
	}

	/**
	 * Builds the 40-byte body of a {@code WAVE_FORMAT_EXTENSIBLE} format chunk.
	 *
	 * @param channels      the channel count
	 * @param containerBits the bits per sample container
	 * @param validBits     the valid bits per sample
	 * @param channelMask   the speaker position mask
	 * @param subFormat     the format code carried in the sub-format GUID
	 * @return the format chunk body
	 */
	private static byte[] extensibleFormat(int channels, int containerBits, int validBits,
										   int channelMask, int subFormat) {
		byte[] fmt = Arrays.copyOf(basicFormat(EXTENSIBLE, channels, containerBits), 40);
		putLe(fmt, 16, 22, 2);
		putLe(fmt, 18, validBits, 2);
		putLe(fmt, 20, channelMask, 4);
		putLe(fmt, 24, subFormat, 2);
		byte[] suffix = {0x00, 0x00, 0x00, 0x00, 0x10, 0x00, (byte) 0x80, 0x00,
				0x00, (byte) 0xAA, 0x00, 0x38, (byte) 0x9B, 0x71};
		System.arraycopy(suffix, 0, fmt, 26, suffix.length);
		return fmt;
	}

	/**
	 * Assembles a RIFF/WAVE file from a format chunk body and sample data.
	 *
	 * @param fmt  the format chunk body
	 * @param data the sample data
	 * @return the file bytes
	 */
	private static byte[] riff(byte[] fmt, byte[] data) {
		int fmtPad = fmt.length % 2;
		int dataPad = data.length % 2;
		ByteBuffer out = ByteBuffer.allocate(12 + 8 + fmt.length + fmtPad + 8 + data.length + dataPad)
				.order(ByteOrder.LITTLE_ENDIAN);
		out.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(out.capacity() - 8).put(new byte[]{'W', 'A', 'V', 'E'});
		out.put(new byte[]{'f', 'm', 't', ' '}).putInt(fmt.length).put(fmt).put(new byte[fmtPad]);
		out.put(new byte[]{'d', 'a', 't', 'a'}).putInt(data.length).put(data).put(new byte[dataPad]);
		return out.array();
	}

	/**
	 * Encodes integer samples little-endian, left-justified in their container.
	 *
	 * @param samples        the integer samples
	 * @param bytesPerSample the container width in bytes
	 * @param padding        the zero low bits below each sample
	 * @return the sample bytes
	 */
	private static byte[] integers(int[] samples, int bytesPerSample, int padding) {
		byte[] out = new byte[samples.length * bytesPerSample];
		for (int i = 0; i < samples.length; i++) {
			putLe(out, i * bytesPerSample, (long) samples[i] << padding, bytesPerSample);
		}
		return out;
	}

	/**
	 * Encodes {@code k / 2^shift} as little-endian 32-bit floats.
	 *
	 * @param samples the integer samples {@code k}
	 * @param shift   the power of two to divide by
	 * @return the sample bytes
	 */
	private static byte[] floats(int[] samples, int shift) {
		ByteBuffer out = ByteBuffer.allocate(samples.length * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (int k : samples) out.putFloat((float) Math.scalb((double) k, -shift));
		return out.array();
	}

	/**
	 * Encodes {@code k / 2^shift} as little-endian 64-bit floats.
	 *
	 * @param samples the integer samples {@code k}
	 * @param shift   the power of two to divide by
	 * @return the sample bytes
	 */
	private static byte[] doubles(int[] samples, int shift) {
		ByteBuffer out = ByteBuffer.allocate(samples.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (int k : samples) out.putDouble(Math.scalb((double) k, -shift));
		return out.array();
	}

	/**
	 * Returns {@code k / 2^shift} for each sample, the integer path's normalisation.
	 *
	 * @param samples the integer samples
	 * @param shift   the power of two to divide by
	 * @return the normalised samples
	 */
	private static double[] normalised(int[] samples, int shift) {
		double[] out = new double[samples.length];
		for (int i = 0; i < samples.length; i++) out[i] = Math.scalb((double) samples[i], -shift);
		return out;
	}

	/**
	 * Interleaves equally long channels.
	 *
	 * @param channels the channels
	 * @return the interleaved samples
	 */
	private static int[] interleave(int[]... channels) {
		int frames = channels[0].length;
		int[] out = new int[frames * channels.length];
		for (int f = 0; f < frames; f++) {
			for (int c = 0; c < channels.length; c++) out[f * channels.length + c] = channels[c][f];
		}
		return out;
	}

	/**
	 * Returns the samples in reverse order.
	 *
	 * @param samples the samples
	 * @return a reversed copy
	 */
	private static int[] reversed(int[] samples) {
		int[] out = new int[samples.length];
		for (int i = 0; i < samples.length; i++) out[i] = samples[samples.length - 1 - i];
		return out;
	}

	/**
	 * Writes a little-endian value of the given width into a byte array.
	 *
	 * @param bytes    the byte array
	 * @param pos      the starting offset
	 * @param value    the value to write
	 * @param numBytes the number of bytes to write
	 */
	private static void putLe(byte[] bytes, int pos, long value, int numBytes) {
		for (int b = 0; b < numBytes; b++) {
			bytes[pos + b] = (byte) (value & 0xFF);
			value >>= 8;
		}
	}

	/**
	 * Writes a fixture file.
	 *
	 * @param dir   the directory
	 * @param name  the file name
	 * @param bytes the content
	 * @return the file
	 * @throws IOException if it cannot be written
	 */
	private static File write(Path dir, String name, byte[] bytes) throws IOException {
		return AudioFormatFixtures.write(dir, name, bytes);
	}
}
