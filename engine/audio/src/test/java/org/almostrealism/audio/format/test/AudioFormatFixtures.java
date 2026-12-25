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
import org.junit.Assert;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Access to the committed decode fixtures in {@code src/test/resources/audio-formats}
 * (see the {@code README.md} and {@code manifest.csv} there) and the small signal
 * measurements the format tests share.
 */
public final class AudioFormatFixtures {
	/** Stereo, 44.1 kHz, 16-bit master: 440 Hz left, a 660 Hz-dominated mix right. */
	public static final String STEREO_WAV = "stereo-44k-16.wav";

	/** {@link #STEREO_WAV} encoded losslessly as FLAC. */
	public static final String STEREO_FLAC = "stereo-44k-16.flac";

	/** {@link #STEREO_WAV} stored as AIFF. */
	public static final String STEREO_AIFF = "stereo-44k-16.aiff";

	/** {@link #STEREO_WAV} encoded as MP3. */
	public static final String STEREO_MP3 = "stereo-44k.mp3";

	/** Mono, 48 kHz, 24-bit master: a 1 kHz tone. */
	public static final String MONO_WAV = "mono-48k-24.wav";

	/** {@link #MONO_WAV} encoded losslessly as FLAC. */
	public static final String MONO_FLAC = "mono-48k-24.flac";

	/** {@link #MONO_WAV} stored as AIFF. */
	public static final String MONO_AIFF = "mono-48k-24.aiff";

	/** {@link #MONO_WAV} encoded as MP3. */
	public static final String MONO_MP3 = "mono-48k.mp3";

	/**
	 * A stereo master like {@link #STEREO_WAV}, made at 22.05 kHz and encoded as
	 * MPEG-2 layer III (576 samples per frame).
	 */
	public static final String STEREO_22K_MP3 = "stereo-22k.mp3";

	/**
	 * A mono 1 kHz master like {@link #MONO_WAV}, made at 11.025 kHz and encoded as
	 * MPEG-2.5 layer III (576 samples per frame).
	 */
	public static final String MONO_11K_MP3 = "mono-11k.mp3";

	/**
	 * A mono 300 Hz tone with sharp noise bursts at 8 kHz, encoded as MPEG-2.5
	 * layer III at a constant 32 kbit/s (288-byte frames, no informational
	 * frame); nearly every frame uses short blocks.
	 */
	public static final String BURSTS_8K_MP3 = "bursts-8k.mp3";

	/** {@link #BURSTS_8K_MP3} decoded by an independent decoder, as 16-bit WAV. */
	public static final String BURSTS_8K_REFERENCE = "bursts-8k-reference.wav";

	/**
	 * A stereo tone with sharp noise bursts at 24 kHz, encoded as joint-stereo
	 * MPEG-2 layer III at a constant 48 kbit/s (no informational frame), with
	 * short blocks around each burst and mid/side coding switched on and off.
	 */
	public static final String BURSTS_24K_MP3 = "bursts-24k.mp3";

	/** {@link #BURSTS_24K_MP3} decoded by an independent decoder, as 16-bit WAV. */
	public static final String BURSTS_24K_REFERENCE = "bursts-24k-reference.wav";

	/** Frames in every stereo master. */
	public static final int STEREO_FRAMES = 4410;

	/** Frames in every mono master. */
	public static final int MONO_FRAMES = 2400;

	/** Not instantiable. */
	private AudioFormatFixtures() { }

	/**
	 * Returns a committed fixture.
	 *
	 * @param name the fixture's file name
	 * @return the fixture file
	 */
	public static File file(String name) {
		URL url = AudioFormatFixtures.class.getResource("/audio-formats/" + name);
		Assert.assertNotNull("Missing fixture " + name, url);

		try {
			return new File(url.toURI());
		} catch (URISyntaxException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * Copies a fixture into a directory under a new name.
	 *
	 * @param name   the fixture's file name
	 * @param dir    the destination directory
	 * @param target the new file name
	 * @return the copy
	 * @throws IOException if the copy fails
	 */
	public static File copy(String name, Path dir, String target) throws IOException {
		return Files.copy(file(name).toPath(), dir.resolve(target)).toFile();
	}

	/**
	 * Writes bytes to a new file.
	 *
	 * @param dir    the destination directory
	 * @param target the file name
	 * @param bytes  the content
	 * @return the file
	 * @throws IOException if the write fails
	 */
	public static File write(Path dir, String target, byte[] bytes) throws IOException {
		return Files.write(dir.resolve(target), bytes).toFile();
	}

	/**
	 * Returns an empty ID3v1 tag.
	 *
	 * @return the tag's 128 bytes
	 */
	public static byte[] id3v1() {
		byte[] tag = new byte[128];
		tag[0] = 'T';
		tag[1] = 'A';
		tag[2] = 'G';
		return tag;
	}

	/**
	 * Returns an ID3v2.4 tag with a payload of a given size, the payload holding
	 * false frame syncs so that a scanner which reads into the tag would find
	 * them.
	 *
	 * @param size the payload size in bytes, below 2^28
	 * @return the tag's 10-byte header followed by its payload
	 */
	public static byte[] id3v2(int size) {
		byte[] header = { 'I', 'D', '3', 4, 0, 0,
				(byte) ((size >>> 21) & 0x7F), (byte) ((size >>> 14) & 0x7F),
				(byte) ((size >>> 7) & 0x7F), (byte) (size & 0x7F) };
		byte[] payload = new byte[size];
		for (int i = 0; i < size; i += 13) payload[i] = (byte) 0xFF;
		return join(header, payload);
	}

	/**
	 * Returns an APEv2 tag: a 32-byte header, an item area of a given size and a
	 * 32-byte footer. The header and footer both declare the tag size as the item
	 * area plus the footer, as the format specifies.
	 *
	 * @param items the size of the item area in bytes
	 * @return the tag's bytes
	 */
	public static byte[] ape(int items) {
		return join(join(apeHeader(items, true), new byte[items]), apeHeader(items, false));
	}

	/**
	 * Returns an APEv2 tag header or footer.
	 *
	 * @param items  the size of the tag's item area in bytes
	 * @param header true for the header, false for the footer
	 * @return the 32 bytes
	 */
	public static byte[] apeHeader(int items, boolean header) {
		ByteBuffer buffer = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
		buffer.put("APETAGEX".getBytes(StandardCharsets.US_ASCII));
		buffer.putInt(2000);
		buffer.putInt(items + 32);
		buffer.putInt(0);
		buffer.putInt(header ? 0xA0000000 : 0x80000000);
		return buffer.array();
	}

	/**
	 * Concatenates two byte arrays.
	 *
	 * @param first  the leading bytes
	 * @param second the trailing bytes
	 * @return the concatenation
	 */
	public static byte[] join(byte[] first, byte[] second) {
		byte[] out = Arrays.copyOf(first, first.length + second.length);
		System.arraycopy(second, 0, out, first.length, second.length);
		return out;
	}

	/**
	 * Returns one channel of decoded audio.
	 *
	 * @param data    the audio
	 * @param channel the channel
	 * @return the samples
	 */
	public static double[] channel(WaveData data, int channel) {
		return data.getChannelData(channel).toArray(0, data.getFrameCount());
	}

	/**
	 * Returns the energy of a signal at one frequency (Goertzel algorithm),
	 * normalised by the signal length.
	 *
	 * @param samples    the signal
	 * @param sampleRate its sample rate in Hz
	 * @param frequency  the frequency to measure in Hz
	 * @return the normalised energy
	 */
	public static double energyAt(double[] samples, int sampleRate, double frequency) {
		double coefficient = 2 * Math.cos(2 * Math.PI * frequency / sampleRate);
		double previous = 0;
		double beforePrevious = 0;

		for (double sample : samples) {
			double current = sample + coefficient * previous - beforePrevious;
			beforePrevious = previous;
			previous = current;
		}

		double power = previous * previous + beforePrevious * beforePrevious
				- coefficient * previous * beforePrevious;
		return power / ((double) samples.length * samples.length);
	}

	/**
	 * Returns the largest absolute sample in a signal.
	 *
	 * @param samples the signal
	 * @return the peak magnitude
	 */
	public static double peak(double[] samples) {
		double peak = 0;
		for (double sample : samples) peak = Math.max(peak, Math.abs(sample));
		return peak;
	}

	/**
	 * Asserts that an action fails with an exception of a given type.
	 *
	 * @param message the assertion message
	 * @param type    the expected exception type
	 * @param action  the action
	 */
	public static void assertFails(String message, Class<? extends Throwable> type, Action action) {
		try {
			action.run();
		} catch (Throwable t) {
			Assert.assertTrue(message + ": expected " + type.getSimpleName() + " but got " + t,
					type.isInstance(t));
			return;
		}

		Assert.fail(message + ": expected " + type.getSimpleName());
	}

	/** An action that may throw. */
	@FunctionalInterface
	public interface Action {
		/**
		 * Runs the action.
		 *
		 * @throws Exception if the action fails
		 */
		void run() throws Exception;
	}
}
