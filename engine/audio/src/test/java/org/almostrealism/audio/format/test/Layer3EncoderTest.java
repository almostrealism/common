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

import fr.delthas.javamp3.Sound;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Random;

import static org.almostrealism.audio.format.test.AudioFormatFixtures.burstMaster;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.channel;
import static org.almostrealism.audio.format.test.AudioFormatFixtures.write;

/**
 * Holds the MP3s the tests generate, and the reference decode that goes with
 * them, to something other than the module's own decoder.
 *
 * <p>The module decodes layer III itself. {@code javamp3}, a third-party library that
 * the module uses for the other layers, also decodes MPEG-1 layer III, so an MPEG-1
 * stream that it decodes to {@link Layer3Stream#reference()} shows that the encoder's
 * bitstream and Huffman codes, and the reference's requantisation and filterbank, are
 * what an independent decoder takes them to be. The streams it is given leave out the
 * two features it misreads (see {@link Layer3Encoder}). The module's decoder has to
 * decode every stream, with those features too.</p>
 */
public class Layer3EncoderTest extends TestSuiteBase {
	/** Largest difference allowed from a reference decode: two 16-bit steps, for rounding. */
	private static final double ROUNDING = 2.0 / 32768;

	/** Every sample rate of layer III. */
	private static final int[] RATES = { 8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000 };

	/** The block types of successive granules, so that each has every kind it can have beside it. */
	private static final int[] BLOCK_TYPES =
			{ 0, 1, Layer3Format.MIXED, 3, 0, 0, 1, Layer3Format.SHORT, Layer3Format.MIXED, Layer3Format.SHORT, 3 };

	/**
	 * Streams with short blocks, transitional blocks, mid/side coding, a bit
	 * reservoir and every way of coding scalefactors decode by the third-party
	 * decoder, and by the module's, to the reference, at each MPEG-1 sample rate, in
	 * mono and stereo.
	 *
	 * @throws IOException if a stream cannot be written or decoded
	 */
	@Test(timeout = 120000)
	public void referenceMatchesThirdPartyDecoder() throws IOException {
		for (int rate : new int[] { 32000, 44100, 48000 }) {
			for (int channels = 1; channels <= 2; channels++) {
				PcmAudio master = burstMaster(rate, channels, rate / 5, 440, 0.3, 0.07);
				Layer3Stream stream = new Layer3Encoder(master, true).encode(64 * channels, false);
				assertThirdPartyMatchesReference(rate + "-" + channels, stream);
				assertMatchesReference(rate + "-" + channels, stream);
			}
		}
	}

	/**
	 * The module decodes streams that use table B for quadruples and mid/side coding
	 * of short blocks to the reference, at every sample rate, in mono and stereo.
	 *
	 * @throws IOException if a stream cannot be written or decoded
	 */
	@Test(timeout = 120000)
	public void encodedStreamsDecode() throws IOException {
		for (int rate : RATES) {
			for (int channels = 1; channels <= 2; channels++) {
				PcmAudio master = burstMaster(rate, channels, rate / 5, 440, 0.3, 0.07);
				assertMatchesReference("full-" + rate + "-" + channels,
						new Layer3Encoder(master).encode(64 * channels, false));
			}
		}
	}

	/**
	 * The module decodes what the encoder never chooses to the reference, at every
	 * sample rate, in mono and stereo: mixed blocks, intensity stereo with and without
	 * mid/side stereo, scalefactors shared between granules, and frames with a CRC.
	 *
	 * @throws IOException if a stream cannot be written or decoded
	 */
	@Test(timeout = 120000)
	public void mixedBlocksAndIntensityStereoDecode() throws IOException {
		for (int rate : RATES) {
			for (int channels = 1; channels <= 2; channels++) {
				assertMatchesReference("random-" + rate + "-" + channels,
						randomStream(new Layer3Format(rate, channels), 44));
			}
		}
	}

	/**
	 * Every pair of every Huffman table, with either sign, is decoded as it was
	 * written: by the module's decoder in MPEG-1 and MPEG-2, in frames of the highest
	 * bitrate, and by the third-party decoder. The latter's stream has a silent second
	 * channel, because {@code javamp3} has no room for the data of so long a frame
	 * when it is mono.
	 *
	 * @throws IOException if a stream cannot be written or decoded
	 */
	@Test(timeout = 120000)
	public void everyHuffmanCodeDecodes() throws IOException {
		Layer3Stream stereo = tablesStream(new Layer3Format(44100, 2), 320);
		assertThirdPartyMatchesReference("tables-stereo", stereo);
		assertMatchesReference("tables-stereo", stereo);
		assertMatchesReference("tables-44100", tablesStream(new Layer3Format(44100, 1), 320));
		assertMatchesReference("tables-22050", tablesStream(new Layer3Format(22050, 1), 160));
	}

	/**
	 * The reference decode of every kind of stream is the audio that was encoded,
	 * later by {@link Layer3Encoder#DELAY} samples, so the streams carry the
	 * signals the tests take them to carry.
	 */
	@Test(timeout = 120000)
	public void streamsCarryTheMaster() {
		for (int rate : new int[] { 8000, 11025, 22050, 24000, 32000, 44100, 48000 }) {
			PcmAudio master = burstMaster(rate, 1, rate / 2, 440, 0.3, 0.125);
			double[] encoded = master.normalized(0);
			double[] decoded = new Layer3Encoder(master).encode(64, false).reference().normalized(0);
			Assert.assertTrue(decoded.length >= encoded.length + Layer3Encoder.DELAY);

			double signal = 0;
			double noise = 0;
			for (int i = 0; i < encoded.length; i++) {
				double error = decoded[i + Layer3Encoder.DELAY] - encoded[i];
				signal += encoded[i] * encoded[i];
				noise += error * error;
			}

			double ratio = 10 * Math.log10(signal / noise);
			log("rate=" + rate + " signalToNoise=" + ratio);
			Assert.assertTrue(rate + " Hz: signal to noise ratio of " + ratio + " dB", ratio > 15);
		}
	}

	/**
	 * Returns a stream of frames with CRCs whose granules have random values and
	 * parameters. The block types follow {@link #BLOCK_TYPES}, and in stereo the
	 * frames go through the four combinations of mid/side and intensity stereo.
	 *
	 * @param format the format
	 * @param frames the number of frames
	 * @return the stream
	 */
	static Layer3Stream randomStream(Layer3Format format, int frames) {
		Layer3Stream stream = new Layer3Stream(format, true, true);
		Random random = new Random(format.rate() + format.channels());

		for (int f = 0; f < frames; f++) {
			boolean intensity = format.channels() == 2 && f % 2 == 1;
			boolean midSide = format.channels() == 2 && f % 4 >= 2;
			Layer3Granule[][] granules = new Layer3Granule[format.granules()][format.channels()];

			for (int c = 0; c < format.channels(); c++) {
				int[] first = null;
				boolean sharing = false;

				for (int g = 0; g < granules.length; g++) {
					int blockType = BLOCK_TYPES[(f * granules.length + g) % BLOCK_TYPES.length];
					boolean positions = intensity && c == 1;
					int[] codes = format.mpeg1() ? new int[] { 9, 13, 8, 15 }
							: positions ? new int[] { 205, 401, 492, 300 } : new int[] { 197, 446, 507, 333 };
					int compress = codes[random.nextInt(codes.length)];
					int[] widths = format.scalefactorWidths(blockType, compress, positions);
					int[] scalefactors = new int[widths.length];
					for (int i = 0; i < widths.length; i++) scalefactors[i] = random.nextInt(1 << widths[i]);

					// Granules of long blocks can take whole groups from the first
					sharing = g == 1 && first != null && blockType != Layer3Format.SHORT && blockType != Layer3Format.MIXED;
					int groups = sharing ? random.nextInt(16) : 0;
					for (int i = 0; i < 21 && sharing; i++) {
						if ((groups & (8 >> (i < 6 ? 0 : (i - 1) / 5))) != 0) scalefactors[i] = first[i];
					}
					if (blockType != Layer3Format.SHORT && blockType != Layer3Format.MIXED) first = scalefactors;

					boolean preflag = format.mpeg1() ? blockType < Layer3Format.SHORT && random.nextBoolean()
							: !positions && compress >= 500;
					granules[g][c] = new Layer3Granule(format, blockType, compress, scalefactors, positions,
							random.nextBoolean(), preflag, random.nextInt(3), random.nextInt(3), random.nextInt(3));
					granules[g][c].shareGroups(groups);

					int used = 2 * (positions ? random.nextInt(60) : 60 + random.nextInt(140));
					int[] values = new int[Layer3Format.GRANULE];
					for (int i = 0; i < used; i++) values[i] = random.nextInt(i < 60 ? 31 : 3) - (i < 60 ? 15 : 1);
					granules[g][c].set(values, unitGain(values) - 4, -1);
				}
			}

			stream.add(format.mpeg1() ? 320 : 160, midSide, intensity, granules);
		}

		return stream;
	}

	/**
	 * Returns the global gain at which a granule without scalefactors has about unit
	 * energy.
	 *
	 * @param values the quantised values
	 * @return the global gain
	 */
	private static int unitGain(int[] values) {
		double energy = 1;
		for (int value : values) energy += Math.pow(Math.abs(value), 8.0 / 3);
		return 210 - (int) Math.ceil(2 * Math.log(energy) / Math.log(2));
	}

	/**
	 * Returns a stream using every Huffman table in its first channel, any other
	 * being silent.
	 *
	 * @param format  the format
	 * @param bitrate a bitrate in kbit/s at which any table's pairs fit in a frame
	 * @return the stream
	 */
	private static Layer3Stream tablesStream(Layer3Format format, int bitrate) {
		Layer3Stream stream = new Layer3Stream(format, true);
		Random random = new Random(3);

		for (int t = 1; t < Layer3HuffmanCode.TABLES; t++) {
			Layer3HuffmanCode code = Layer3HuffmanCode.table(t);
			if (code == null) continue;

			int size = Math.min(code.maximum(), Layer3HuffmanCode.ESCAPE) + 1;
			for (int half = 0; half < 2; half++) {
				int[] values = new int[Layer3Format.GRANULE];
				for (int pair = half; pair < size * size; pair += 2) {
					values[pair - half] = value(pair / size, code, random);
					values[pair - half + 1] = value(pair % size, code, random);
				}

				int gain = unitGain(values);
				Layer3Granule[][] granules = new Layer3Granule[format.granules()][format.channels()];
				for (Layer3Granule[] granule : granules) {
					for (int c = 0; c < granule.length; c++) granule[c] = new Layer3Granule(format);
					granule[0].set(values, gain, t);
				}
				stream.add(bitrate, false, false, granules);
			}
		}

		return stream;
	}

	/**
	 * Returns a value that a code word stands for: with escapes, the largest or a
	 * random one of the values that share the word.
	 *
	 * @param coded  the value as the word codes it
	 * @param code   the table
	 * @param random the source of the choice and the sign
	 * @return the value
	 */
	private static int value(int coded, Layer3HuffmanCode code, Random random) {
		int range = code.maximum() - Layer3HuffmanCode.ESCAPE;
		int value = coded;
		if (coded == Layer3HuffmanCode.ESCAPE && range > 0) {
			value += random.nextInt(4) == 0 ? range : random.nextInt(range + 1);
		}
		return random.nextBoolean() ? value : -value;
	}

	/**
	 * Asserts that the module decodes a stream to its reference.
	 *
	 * @param name   a name for the file
	 * @param stream the stream
	 * @throws IOException if the stream cannot be written or decoded
	 */
	private void assertMatchesReference(String name, Layer3Stream stream) throws IOException {
		File file = write(Files.createTempDirectory("layer3"), name + ".mp3", stream.toByteArray());
		WaveData data = WaveData.load(file);
		PcmAudio expected = stream.reference();
		Assert.assertEquals(name, expected.rate(), data.getSampleRate());
		Assert.assertEquals(name, expected.channels(), data.getChannelCount());
		Assert.assertEquals(name, expected.frames(), data.getFrameCount());

		for (int c = 0; c < expected.channels(); c++) {
			assertMatches(name + " channel " + c, expected.normalized(c), channel(data, c));
		}
	}

	/**
	 * Asserts that {@code javamp3} decodes a stream to its reference.
	 *
	 * @param name   a name for the stream
	 * @param stream the stream
	 * @throws IOException if the stream cannot be decoded
	 */
	private void assertThirdPartyMatchesReference(String name, Layer3Stream stream) throws IOException {
		PcmAudio expected = stream.reference();
		byte[] decoded;
		try (Sound sound = new Sound(new ByteArrayInputStream(stream.toByteArray()))) {
			decoded = sound.readAllBytes();
		}

		Assert.assertEquals(name, 2 * expected.channels() * expected.frames(), decoded.length);
		ByteBuffer samples = ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN);
		for (int c = 0; c < expected.channels(); c++) {
			double[] actual = new double[expected.frames()];
			for (int i = 0; i < actual.length; i++) {
				actual[i] = samples.getShort(2 * (i * expected.channels() + c)) / 32768.0;
			}
			assertMatches(name + " by javamp3, channel " + c, expected.normalized(c), actual);
		}
	}

	/**
	 * Asserts that decoded samples are the expected ones to within rounding.
	 *
	 * @param name   a name for the samples
	 * @param wanted the expected samples
	 * @param actual the decoded samples
	 */
	private void assertMatches(String name, double[] wanted, double[] actual) {
		double largest = 0;
		for (int i = 0; i < wanted.length; i++) {
			largest = Math.max(largest, Math.abs(wanted[i] - actual[i]));
			Assert.assertEquals(name + " sample " + i, wanted[i], actual[i], ROUNDING);
		}

		log("stream=" + name + " largestDifference=" + largest * 32768);
	}
}
