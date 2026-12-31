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
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The clips the format tests decode, and the small signal measurements those
 * tests share.
 *
 * <p>No clip is stored: each is synthesised and encoded by test code when it is
 * first asked for, into a temporary directory that is deleted when the process
 * ends. {@link PcmAudio} writes the uncompressed containers, {@link FlacEncoder}
 * the FLAC and {@link Layer3Encoder} the MP3, so no external tool is needed. The
 * clips are the same on every run. {@code audio-formats/manifest.csv} in the test
 * resources lists them (see the {@code README.md} there).</p>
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
	 * frame); most frames use short blocks.
	 */
	public static final String BURSTS_8K_MP3 = "bursts-8k.mp3";

	/** What {@link #BURSTS_8K_MP3} decodes to by {@link Layer3Stream#reference()}, as 16-bit WAV. */
	public static final String BURSTS_8K_REFERENCE = "bursts-8k-reference.wav";

	/**
	 * A stereo tone with sharp noise bursts at 24 kHz, encoded as joint-stereo
	 * MPEG-2 layer III at a constant 48 kbit/s (no informational frame), with
	 * short blocks around each burst and mid/side coding switched on and off.
	 */
	public static final String BURSTS_24K_MP3 = "bursts-24k.mp3";

	/** What {@link #BURSTS_24K_MP3} decodes to by {@link Layer3Stream#reference()}, as 16-bit WAV. */
	public static final String BURSTS_24K_REFERENCE = "bursts-24k-reference.wav";

	/** Frames in every stereo master. */
	public static final int STEREO_FRAMES = 4410;

	/** Frames in every mono master. */
	public static final int MONO_FRAMES = 2400;

	/** The clips generated so far, by name. */
	private static final Map<String, File> GENERATED = new ConcurrentHashMap<>();

	/** Not instantiable. */
	private AudioFormatFixtures() { }

	/**
	 * Returns a clip, generating it if it does not exist yet, or the manifest that
	 * lists the clips. The file is shared by every test, so it must not be modified.
	 *
	 * @param name the clip's file name, or {@code manifest.csv}
	 * @return the file
	 */
	public static File file(String name) {
		return GENERATED.computeIfAbsent(name, key -> {
			try {
				Path dir = Files.createTempDirectory("audio-formats");
				dir.toFile().deleteOnExit();
				File file = write(dir, key, content(key));
				file.deleteOnExit();
				return file;
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		});
	}

	/**
	 * Generates the content of a clip, or reads that of the manifest.
	 *
	 * @param name the file name
	 * @return the file's bytes
	 * @throws IOException if the manifest cannot be read
	 */
	private static byte[] content(String name) throws IOException {
		PcmAudio stereo = stereoMaster(44100, 16, STEREO_FRAMES);
		PcmAudio mono = monoMaster(48000, 24, MONO_FRAMES);

		switch (name) {
			case STEREO_WAV: return stereo.toWav();
			case STEREO_AIFF: return stereo.toAiff();
			case STEREO_FLAC: return new FlacEncoder(stereo).encode();
			case STEREO_MP3:
				return new Layer3Encoder(stereo).encodeVariable(128, 256, 256, 192, 128, 128).toByteArray();
			case MONO_WAV: return mono.toWav();
			case MONO_AIFF: return mono.toAiff();
			case MONO_FLAC: return new FlacEncoder(mono).encode();
			case MONO_MP3: return new Layer3Encoder(mono).encode(128, true).toByteArray();
			case STEREO_22K_MP3:
				return new Layer3Encoder(stereoMaster(22050, 16, 2205)).encode(64, true).toByteArray();
			case MONO_11K_MP3:
				return new Layer3Encoder(monoMaster(11025, 16, 1200)).encode(40, true).toByteArray();
			case BURSTS_8K_MP3: return bursts8k().toByteArray();
			case BURSTS_8K_REFERENCE: return bursts8k().reference().toWav();
			case BURSTS_24K_MP3: return bursts24k().toByteArray();
			case BURSTS_24K_REFERENCE: return bursts24k().reference().toWav();
			case "manifest.csv":
				try (InputStream in = AudioFormatFixtures.class.getResourceAsStream("/audio-formats/" + name)) {
					Assert.assertNotNull("Missing " + name, in);
					return in.readAllBytes();
				}
			default: throw new IllegalArgumentException("No such clip: " + name);
		}
	}

	/**
	 * Synthesises a stereo master: 440 Hz on the left, a mix dominated by 660 Hz
	 * on the right, low noise and a silent tail.
	 *
	 * @param rate   the sample rate in Hz
	 * @param bits   the sample size in bits
	 * @param frames the length in frames
	 * @return the audio
	 */
	static PcmAudio stereoMaster(int rate, int bits, int frames) {
		Random random = new Random(7);
		double[] left = new double[frames];
		double[] right = new double[frames];
		for (int i = 0; i < frames - frames / 8; i++) {
			left[i] = 0.5 * tone(rate, 440, i) + 0.002 * random.nextGaussian();
			right[i] = 0.25 * left[i] + 0.4 * tone(rate, 660, i);
		}
		return PcmAudio.quantize(rate, bits, left, right);
	}

	/**
	 * Synthesises a mono master: 1 kHz with low noise.
	 *
	 * @param rate   the sample rate in Hz
	 * @param bits   the sample size in bits
	 * @param frames the length in frames
	 * @return the audio
	 */
	static PcmAudio monoMaster(int rate, int bits, int frames) {
		Random random = new Random(11);
		double[] samples = new double[frames];
		for (int i = 0; i < frames; i++) samples[i] = 0.6 * tone(rate, 1000, i) + 0.001 * random.nextGaussian();
		return PcmAudio.quantize(rate, bits, samples);
	}

	/**
	 * Synthesises a 16-bit master of a tone with sharp noise bursts, each a
	 * hundredth of a second long and decaying, which make an encoder use short
	 * blocks. In stereo, the right channel is a quieter copy with a second tone.
	 *
	 * @param rate      the sample rate in Hz
	 * @param channels  the channel count, 1 or 2
	 * @param frames    the length in frames
	 * @param frequency the frequency of the tone in Hz
	 * @param level     its amplitude
	 * @param period    the time from one burst to the next in seconds
	 * @return the audio
	 */
	static PcmAudio burstMaster(int rate, int channels, int frames, double frequency, double level, double period) {
		Random random = new Random(5);
		int step = (int) (period * rate);
		double[] left = new double[frames];
		double[] right = new double[frames];

		for (int i = 0; i < frames; i++) {
			left[i] = level * tone(rate, frequency, i);
			int sinceBurst = i - step / 3;
			if (sinceBurst >= 0 && sinceBurst % step < rate / 100) {
				left[i] += 0.8 * Math.exp(-200.0 * (sinceBurst % step) / rate) * (2 * random.nextDouble() - 1);
			}
			right[i] = 0.8 * left[i] + 0.1 * tone(rate, 660, i);
		}

		return channels == 1 ? PcmAudio.quantize(rate, 16, left) : PcmAudio.quantize(rate, 16, left, right);
	}

	/**
	 * Returns a sample of a sine tone.
	 *
	 * @param rate      the sample rate in Hz
	 * @param frequency the frequency in Hz
	 * @param index     the sample's index
	 * @return the sample
	 */
	private static double tone(int rate, double frequency, int index) {
		return Math.sin(2 * Math.PI * frequency * index / rate);
	}

	/**
	 * Encodes the clip {@link #BURSTS_8K_MP3}.
	 *
	 * @return the stream
	 */
	private static Layer3Stream bursts8k() {
		return new Layer3Encoder(burstMaster(8000, 1, 4000, 300, 0.2, 0.125)).encode(32, false);
	}

	/**
	 * Encodes the clip {@link #BURSTS_24K_MP3}.
	 *
	 * @return the stream
	 */
	private static Layer3Stream bursts24k() {
		return new Layer3Encoder(burstMaster(24000, 2, 7200, 440, 0.3, 0.1)).encode(48, false);
	}

	/**
	 * Copies a clip into a directory under a new name.
	 *
	 * @param name   the clip's file name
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
