/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio.data.test;

import io.almostrealism.uml.Signature;
import org.almostrealism.audio.WavFile;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.sources.BufferDetails;
import org.almostrealism.audio.test.support.TestAudioDataFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;

/**
 * Tests for {@link WaveData} covering construction, data access,
 * duration calculations, channel handling, and save/load operations.
 */
public class WaveDataTest extends TestSuiteBase implements TestAudioDataFeatures {

	/** Test sample rate derived from {@link OutputLine}. */
	private static final int TEST_SAMPLE_RATE = OutputLine.sampleRate;

	/** Tolerance for floating-point comparisons in duration and sample rate tests. */
	private static final double EPSILON = 0.0001;

	/**
	 * Tests basic construction with explicit channel and frame counts.
	 */
	@Test(timeout = 30000)
	public void constructWithDimensions() {
		WaveData data = new WaveData(2, 44100, TEST_SAMPLE_RATE);

		Assert.assertEquals("Should have 2 channels", 2, data.getChannelCount());
		Assert.assertEquals("Should have 44100 frames", 44100, data.getFrameCount());
		Assert.assertEquals("Sample rate should match", TEST_SAMPLE_RATE, data.getSampleRate());

		data.destroy();
	}

	/**
	 * Tests construction from a PackedCollection.
	 */
	@Test(timeout = 30000)
	public void constructFromPackedCollection() {
		PackedCollection samples = sineWave(440.0, 1.0);
		WaveData data = new WaveData(samples, TEST_SAMPLE_RATE);

		Assert.assertEquals("Should have 1 channel", 1, data.getChannelCount());
		Assert.assertEquals("Frame count should match sample count",
				samples.getMemLength(), data.getFrameCount());
	}

	/**
	 * Tests duration calculation.
	 */
	@Test(timeout = 30000)
	public void durationCalculation() {
		// 1 second at 44100 Hz
		PackedCollection samples = silence(TEST_SAMPLE_RATE);
		WaveData data = new WaveData(samples, TEST_SAMPLE_RATE);

		Assert.assertEquals("Duration should be 1.0 second", 1.0, data.getDuration(), EPSILON);

		// 0.5 seconds
		PackedCollection halfSecond = silence(TEST_SAMPLE_RATE / 2);
		WaveData halfData = new WaveData(halfSecond, TEST_SAMPLE_RATE);

		Assert.assertEquals("Duration should be 0.5 seconds", 0.5, halfData.getDuration(), EPSILON);
	}

	/**
	 * Tests channel data retrieval for mono audio.
	 */
	@Test(timeout = 30000)
	public void getChannelDataMono() {
		PackedCollection samples = sineWave(440.0, 0.1);
		WaveData data = new WaveData(samples, TEST_SAMPLE_RATE);

		PackedCollection channel0 = data.getChannelData(0);
		Assert.assertNotNull("Channel 0 should not be null", channel0);
		Assert.assertEquals("Channel data length should match frame count",
				data.getFrameCount(), channel0.getMemLength());

		// Verify data is accessible
		double firstSample = channel0.toDouble(0);
		Assert.assertTrue("First sample should be finite", Double.isFinite(firstSample));
	}

	/**
	 * Tests invalid channel access throws exception.
	 */
	@Test(timeout = 5000, expected = IndexOutOfBoundsException.class)
	public void getChannelDataInvalidNegative() {
		PackedCollection samples = silence(1000);
		WaveData data = new WaveData(samples, TEST_SAMPLE_RATE);
		data.getChannelData(-1);
	}

	/**
	 * Tests range extraction with time-based parameters.
	 */
	@Test(timeout = 30000)
	public void rangeExtractionTime() {
		// Create 2 seconds of audio
		PackedCollection samples = sineWave(440.0, 2.0);
		WaveData data = new WaveData(samples, TEST_SAMPLE_RATE);

		// Extract 0.5 seconds starting at 0.5 seconds
		WaveData range = data.range(0, 0.5, 0.5);

		Assert.assertEquals("Range duration should be 0.5 seconds", 0.5, range.getDuration(), EPSILON);
		Assert.assertEquals("Range should have correct frame count",
				(int) (0.5 * TEST_SAMPLE_RATE), range.getFrameCount());
	}

	/**
	 * Tests range extraction with sample-based parameters.
	 */
	@Test(timeout = 30000)
	public void rangeExtractionSamples() {
		PackedCollection samples = ramp(10000);
		WaveData data = new WaveData(samples, TEST_SAMPLE_RATE);

		// Extract samples 1000-2000
		WaveData range = data.range(0, 1000, 1000);

		Assert.assertEquals("Range should have 1000 frames", 1000, range.getFrameCount());

		// Verify the range starts at the right place (ramp value at position 1000)
		double expectedStart = 1000.0 / 9999.0; // ramp goes from 0 to 1
		double actualStart = range.getChannelData(0).toDouble(0);
		Assert.assertEquals("Range should start at correct position", expectedStart, actualStart, 0.001);
	}

	/**
	 * Builds a WaveData from channel-major samples.
	 *
	 * @param channels the channel count
	 * @param frames   the frames per channel
	 * @param samples  the channel-major sample values, length {@code channels * frames}
	 * @return the WaveData
	 */
	private WaveData waveData(int channels, int frames, double... samples) {
		PackedCollection data = channels == 1 ?
				new PackedCollection(frames) : new PackedCollection(channels, frames);
		data.set(0, samples);
		return new WaveData(data, TEST_SAMPLE_RATE);
	}

	/**
	 * Tests that a mono source is duplicated across every target channel and that
	 * frames beyond the source length are zero-padded.
	 */
	@Test(timeout = 30000)
	public void conformMonoFillsEveryChannelAndZeroPads() {
		WaveData mono = waveData(1, 4, 1.0, 2.0, 3.0, 4.0);

		PackedCollection conformed = mono.conform(mono.getSampleRate(), 2, 8).evaluate();

		Assert.assertEquals(2, conformed.getShape().getDimensions());
		Assert.assertEquals(2, conformed.getShape().length(0));
		Assert.assertEquals(8, conformed.getShape().length(1));

		for (int channel = 0; channel < 2; channel++) {
			Assert.assertEquals(1.0, conformed.toDouble(channel * 8), 1e-9);
			Assert.assertEquals(4.0, conformed.toDouble(channel * 8 + 3), 1e-9);
			Assert.assertEquals(0.0, conformed.toDouble(channel * 8 + 4), 1e-9);
			Assert.assertEquals(0.0, conformed.toDouble(channel * 8 + 7), 1e-9);
		}
	}

	/**
	 * Tests that a source longer than the target frame count is truncated.
	 */
	@Test(timeout = 30000)
	public void conformTruncatesLongerSource() {
		WaveData mono = waveData(1, 8, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0);

		PackedCollection conformed = mono.conform(mono.getSampleRate(), 1, 4).evaluate();

		Assert.assertEquals(4, conformed.getShape().length(1));
		Assert.assertEquals(1.0, conformed.toDouble(0), 1e-9);
		Assert.assertEquals(4.0, conformed.toDouble(3), 1e-9);
	}

	/**
	 * Tests that conforming a source already of the requested size into a collection the caller
	 * owns copies it: releasing or overwriting the conformed samples leaves the source as it was.
	 */
	@Test(timeout = 30000)
	public void conformCopiesSourceOfTheSameSize() {
		WaveData mono = waveData(1, 4, 1.0, 2.0, 3.0, 4.0);

		PackedCollection conformed = mono.conform(mono.getSampleRate(), 1, 4).into(new PackedCollection(1, 4)).evaluate();
		Assert.assertEquals(4.0, conformed.toDouble(3), 1e-9);

		conformed.clear();
		Assert.assertEquals(1.0, mono.getData().toDouble(0), 1e-9);
		conformed.destroy();
		Assert.assertEquals(4.0, mono.getData().toDouble(3), 1e-9);
	}

	/**
	 * Tests that each channel of a multi-channel source is preserved independently.
	 */
	@Test(timeout = 30000)
	public void conformPreservesStereoChannels() {
		// Channel-major: channel 0 = [1,2,3,4], channel 1 = [5,6,7,8].
		WaveData stereo = waveData(2, 4, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0);

		PackedCollection conformed = stereo.conform(stereo.getSampleRate(), 2, 4).evaluate();

		Assert.assertEquals(1.0, conformed.toDouble(0), 1e-9);
		Assert.assertEquals(4.0, conformed.toDouble(3), 1e-9);
		Assert.assertEquals(5.0, conformed.toDouble(4), 1e-9);
		Assert.assertEquals(8.0, conformed.toDouble(7), 1e-9);
	}

	/**
	 * Tests that a source with more channels than the target is truncated to the
	 * target channel count, keeping the leading channels and dropping the rest.
	 */
	@Test(timeout = 30000)
	public void conformTruncatesExtraChannels() {
		// Channel-major: channel 0 = [1,2,3,4], channel 1 = [5,6,7,8].
		WaveData stereo = waveData(2, 4, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0);

		PackedCollection conformed = stereo.conform(stereo.getSampleRate(), 1, 4).evaluate();

		Assert.assertEquals(1, conformed.getShape().length(0));
		Assert.assertEquals(4, conformed.getShape().length(1));
		Assert.assertEquals(1.0, conformed.toDouble(0), 1e-9);
		Assert.assertEquals(2.0, conformed.toDouble(1), 1e-9);
		Assert.assertEquals(3.0, conformed.toDouble(2), 1e-9);
		Assert.assertEquals(4.0, conformed.toDouble(3), 1e-9);
	}

	/**
	 * Tests that a source with fewer channels than the target has its last channel
	 * duplicated into the additional target channels, rather than being zero-filled.
	 */
	@Test(timeout = 30000)
	public void conformDuplicatesLastChannel() {
		// Channel-major: channel 0 = [1,2,3,4], channel 1 = [5,6,7,8].
		WaveData stereo = waveData(2, 4, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0);

		PackedCollection conformed = stereo.conform(stereo.getSampleRate(), 3, 4).evaluate();

		Assert.assertEquals(3, conformed.getShape().length(0));
		Assert.assertEquals(4, conformed.getShape().length(1));

		// Channel 0 preserved.
		Assert.assertEquals(1.0, conformed.toDouble(0), 1e-9);
		Assert.assertEquals(4.0, conformed.toDouble(3), 1e-9);
		// Channel 1 preserved.
		Assert.assertEquals(5.0, conformed.toDouble(4), 1e-9);
		Assert.assertEquals(8.0, conformed.toDouble(7), 1e-9);
		// Channel 2 duplicates the last source channel (channel 1).
		Assert.assertEquals(5.0, conformed.toDouble(8), 1e-9);
		Assert.assertEquals(8.0, conformed.toDouble(11), 1e-9);
	}

	/**
	 * Tests that the last source channel is repeated into several additional target channels
	 * while every channel is truncated: the repeated row is the truncated last channel, not the
	 * beginning of the source and not its full length.
	 */
	@Test(timeout = 30000)
	public void conformRepeatsTruncatedLastChannelIntoSeveralChannels() {
		// Channel-major: channel 0 = [1..6], channel 1 = [11..16].
		WaveData stereo = waveData(2, 6,
				1.0, 2.0, 3.0, 4.0, 5.0, 6.0,
				11.0, 12.0, 13.0, 14.0, 15.0, 16.0);

		PackedCollection conformed = stereo.conform(stereo.getSampleRate(), 4, 4).evaluate();

		Assert.assertEquals(4, conformed.getShape().length(0));
		Assert.assertEquals(4, conformed.getShape().length(1));

		double[] expected = {
				1.0, 2.0, 3.0, 4.0,
				11.0, 12.0, 13.0, 14.0,
				11.0, 12.0, 13.0, 14.0,
				11.0, 12.0, 13.0, 14.0
		};
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals("index " + i, expected[i], conformed.toDouble(i), 1e-9);
		}
	}

	/**
	 * Tests BufferDetails retrieval.
	 */
	@Test(timeout = 30000)
	public void bufferDetails() {
		PackedCollection samples = silence(TEST_SAMPLE_RATE * 2); // 2 seconds
		WaveData data = new WaveData(samples, TEST_SAMPLE_RATE);

		BufferDetails details = data.getBufferDetails();

		Assert.assertNotNull("BufferDetails should not be null", details);
		Assert.assertEquals("Sample rate should match", TEST_SAMPLE_RATE, details.getSampleRate());
		Assert.assertEquals("Duration should match", 2.0, details.getDuration(), EPSILON);
	}

	/**
	 * Tests sample rate modification.
	 */
	@Test(timeout = 30000)
	public void setSampleRate() {
		PackedCollection samples = silence(44100);
		WaveData data = new WaveData(samples, 44100);

		Assert.assertEquals("Initial duration at 44100 Hz", 1.0, data.getDuration(), EPSILON);

		// Change sample rate - same frame count, different duration
		data.setSampleRate(22050);

		Assert.assertEquals("New sample rate should be set", 22050, data.getSampleRate());
		Assert.assertEquals("Duration should double at half sample rate", 2.0, data.getDuration(), EPSILON);
	}

	/**
	 * Tests save and load roundtrip with mono audio.
	 */
	@Test(timeout = 30000)
	public void saveAndLoadRoundtripMono() throws IOException {
		// Create mono test data - 1 second of sine wave
		int frames = TEST_SAMPLE_RATE;
		PackedCollection monoData = sineWave(440.0, 1.0);

		WaveData original = new WaveData(monoData, TEST_SAMPLE_RATE);

		// Create temp file
		File tempFile = Files.createTempFile("wave_test_", ".wav").toFile();
		tempFile.deleteOnExit();

		try {
			// Save
			boolean saved = original.save(tempFile);
			Assert.assertTrue("Save should succeed", saved);
			Assert.assertTrue("File should exist", tempFile.exists());
			Assert.assertTrue("File should have content", tempFile.length() > 0);

			// Load
			WaveData loaded = WaveData.load(tempFile);

			Assert.assertEquals("Loaded sample rate should match",
					original.getSampleRate(), loaded.getSampleRate());
			// Note: WAV saving may convert mono to stereo internally
			Assert.assertTrue("Loaded should have at least 1 channel",
					loaded.getChannelCount() >= 1);
			Assert.assertEquals("Loaded frame count should match",
					original.getFrameCount(), loaded.getFrameCount());

			// Verify some sample values (allowing for WAV quantization)
			PackedCollection originalChannel = original.getChannelData(0);
			PackedCollection loadedChannel = loaded.getChannelData(0);

			// Check a sample in the middle
			int sampleIndex = frames / 2;
			double originalValue = originalChannel.toDouble(sampleIndex);
			double loadedValue = loadedChannel.toDouble(sampleIndex);

			// WAV files have quantization error, so allow tolerance
			Assert.assertEquals("Sample values should be close",
					originalValue, loadedValue, 0.01);

			loaded.destroy();
		} finally {
			original.destroy();
			tempFile.delete();
		}
	}

	/**
	 * Saving with a root note records it as a {@code smpl} chunk that the reader exposes, and the
	 * audio reads back as the same samples the plain save would have written.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 30000)
	public void saveWithRootNoteRecordsUnityNote() throws IOException {
		WaveData data = waveData(2, 4, 0.1, 0.2, 0.3, 0.4, -0.1, -0.2, -0.3, -0.4);

		File file = Files.createTempFile("wave_root_note_", ".wav").toFile();
		file.deleteOnExit();

		try {
			Assert.assertTrue(data.save(file, 55));

			try (WavFile wav = WavFile.openWavFile(file)) {
				Assert.assertEquals("root note is recorded in the smpl chunk", 55, wav.getUnityNote());
			}

			WaveData loaded = WaveData.load(file);
			try {
				Assert.assertEquals(4, loaded.getFrameCount());
				for (int f = 0; f < 4; f++) {
					Assert.assertEquals("left frame " + f,
							data.getChannelData(0).toDouble(f), loaded.getChannelData(0).toDouble(f), 0.001);
					Assert.assertEquals("right frame " + f,
							data.getChannelData(1).toDouble(f), loaded.getChannelData(1).toDouble(f), 0.001);
				}
			} finally {
				loaded.destroy();
			}
		} finally {
			data.destroy();
			file.delete();
		}
	}

	/**
	 * A plain save, with no root note, writes a file with no {@code smpl} chunk, and that file is
	 * byte-for-byte identical to one the root-note save produces once its 44-byte {@code smpl} chunk
	 * is removed; the root-note file is exactly that much longer.
	 *
	 * @throws IOException if a file cannot be written or read
	 */
	@Test(timeout = 30000)
	public void saveWithoutRootNoteOmitsSamplerChunk() throws IOException {
		WaveData data = waveData(2, 4, 0.1, 0.2, 0.3, 0.4, -0.1, -0.2, -0.3, -0.4);

		File plain = Files.createTempFile("wave_plain_", ".wav").toFile();
		File noted = Files.createTempFile("wave_noted_", ".wav").toFile();
		plain.deleteOnExit();
		noted.deleteOnExit();

		try {
			Assert.assertTrue(data.save(plain));
			Assert.assertTrue(data.save(noted, 60));

			try (WavFile wav = WavFile.openWavFile(plain)) {
				Assert.assertEquals("a plain save writes no smpl chunk", -1, wav.getUnityNote());
			}

			byte[] plainBytes = Files.readAllBytes(plain.toPath());
			byte[] notedBytes = Files.readAllBytes(noted.toPath());

			Assert.assertEquals("the smpl chunk adds exactly its 44 bytes",
					plainBytes.length + 44, notedBytes.length);
		} finally {
			data.destroy();
			plain.delete();
			noted.delete();
		}
	}

	/**
	 * A save whose frames cannot all be written reports failure, so a file cut short part way
	 * through never counts as saved. The file is a named pipe whose reader leaves once the
	 * frames have begun, and the audio is larger than a pipe holds.
	 *
	 * @throws Exception if the pipe cannot be made or its reader does not finish
	 */
	@Test(timeout = 30000)
	public void saveCutShortReportsFailure() throws Exception {
		Assume.assumeFalse("needs named pipes", System.getProperty("os.name").startsWith("Windows"));

		File directory = Files.createTempDirectory("wave_pipe_").toFile();
		File pipe = new File(directory, "pipe.wav");
		Assert.assertEquals(0, new ProcessBuilder("mkfifo", pipe.getPath()).start().waitFor());

		Thread reader = new Thread(() -> {
			try (FileInputStream in = new FileInputStream(pipe)) {
				in.readNBytes(4096);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}, "wave-pipe-reader");
		reader.setDaemon(true);
		reader.start();

		WaveData data = new WaveData(2, 40000, TEST_SAMPLE_RATE);

		try {
			Assert.assertFalse("a file cut short must not count as saved", data.save(pipe));
			reader.join();
		} finally {
			data.destroy();
			pipe.delete();
			directory.delete();
		}
	}

	/**
	 * Tests destroy properly cleans up resources.
	 */
	@Test(timeout = 30000)
	public void destroyReleasesResources() {
		PackedCollection samples = sineWave(440.0, 1.0);
		WaveData data = new WaveData(samples, TEST_SAMPLE_RATE);

		Assert.assertNotNull("Data should exist before destroy", data.getData());

		data.destroy();

		Assert.assertNull("Data should be null after destroy", data.getData());
	}

	/**
	 * Tests with different sample rates.
	 */
	@Test(timeout = 30000)
	public void differentSampleRates() {
		int[] sampleRates = {22050, 44100, 48000, 96000};

		for (int rate : sampleRates) {
			PackedCollection samples = new PackedCollection(rate); // 1 second worth
			WaveData data = new WaveData(samples, rate);

			Assert.assertEquals("Sample rate should match for " + rate, rate, data.getSampleRate());
			Assert.assertEquals("Duration should be 1 second for " + rate, 1.0, data.getDuration(), EPSILON);

			data.destroy();
		}
	}

	/**
	 * Tests FFT functionality returns correct shape.
	 */
	@Test(timeout = 30000)
	public void fftReturnsCorrectShape() {
		// Create at least FFT_BINS worth of samples
		int frames = WaveData.FFT_BINS * 4;
		PackedCollection samples = sineWave(440.0,
				(double) frames / TEST_SAMPLE_RATE, TEST_SAMPLE_RATE);
		WaveData data = new WaveData(samples, TEST_SAMPLE_RATE);

		PackedCollection fftResult = data.fft(0);

		Assert.assertNotNull("FFT result should not be null", fftResult);
		Assert.assertTrue("FFT result should have data", fftResult.getMemLength() > 0);

		fftResult.destroy();
		data.destroy();
	}

	/**
	 * Tests that {@link WaveData#peakDbfs()} reports the largest absolute
	 * sample of mono audio in dBFS, counting a negative excursion by its
	 * magnitude.
	 */
	@Test(timeout = 30000)
	public void peakDbfsMono() {
		WaveData data = waveData(1, 4, 0.1, -0.5, 0.25, 0.0);
		Assert.assertEquals(20 * Math.log10(0.5), data.peakDbfs(), 1e-6);

		WaveData fullScale = waveData(1, 2, 0.0, 1.0);
		Assert.assertEquals(0.0, fullScale.peakDbfs(), 1e-6);
	}

	/**
	 * Tests that padding a short mono clip keeps its samples, zero-fills the tail,
	 * stays rank 1 and keeps the sample rate.
	 */
	@Test(timeout = 30000)
	public void padToExtendsMonoWithTrailingSilence() {
		WaveData data = waveData(1, 3, 0.5, -0.25, 0.75);
		WaveData padded = data.padTo(6);

		Assert.assertNotSame(data, padded);
		Assert.assertEquals(1, padded.getData().getShape().getDimensions());
		Assert.assertEquals(1, padded.getChannelCount());
		Assert.assertEquals(6, padded.getFrameCount());
		Assert.assertEquals(TEST_SAMPLE_RATE, padded.getSampleRate());

		double[] expected = {0.5, -0.25, 0.75, 0.0, 0.0, 0.0};
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals("frame " + i, expected[i], padded.getData().toDouble(i), EPSILON);
		}

		Assert.assertEquals("source is untouched", 3, data.getFrameCount());
	}

	/**
	 * Tests that padding multi-channel audio keeps every channel's samples and
	 * zero-fills each channel's tail independently.
	 */
	@Test(timeout = 30000)
	public void padToExtendsEveryChannel() {
		WaveData data = waveData(2, 2, 0.1, 0.2, -0.3, -0.4);
		WaveData padded = data.padTo(4);

		Assert.assertEquals(2, padded.getChannelCount());
		Assert.assertEquals(4, padded.getFrameCount());

		double[] left = {0.1, 0.2, 0.0, 0.0};
		double[] right = {-0.3, -0.4, 0.0, 0.0};
		for (int i = 0; i < 4; i++) {
			Assert.assertEquals("left " + i, left[i], padded.getChannelData(0).toDouble(i), EPSILON);
			Assert.assertEquals("right " + i, right[i], padded.getChannelData(1).toDouble(i), EPSILON);
		}
	}

	/**
	 * Tests the boundary: audio already at (or beyond) the requested length is
	 * returned as the same instance rather than copied.
	 */
	@Test(timeout = 30000)
	public void padToReturnsSameInstanceWhenLongEnough() {
		WaveData data = waveData(1, 4, 0.1, 0.2, 0.3, 0.4);

		Assert.assertSame(data, data.padTo(4));
		Assert.assertSame(data, data.padTo(1));
		Assert.assertSame(data, data.padTo(0));
	}

	/**
	 * Tests that digital silence reports negative infinity rather than a
	 * finite level.
	 */
	@Test(timeout = 30000)
	public void peakDbfsSilence() {
		WaveData data = waveData(2, 3, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
		Assert.assertEquals(Double.NEGATIVE_INFINITY, data.peakDbfs(), 0.0);
	}

	/**
	 * Tests that the peak of multichannel audio is taken across every channel,
	 * so a peak that is only in the last channel is found.
	 */
	@Test(timeout = 30000)
	public void peakDbfsMultichannel() {
		WaveData data = waveData(3, 2,
				0.01, 0.02,
				-0.03, 0.04,
				0.0, -0.8);
		Assert.assertEquals(20 * Math.log10(0.8), data.peakDbfs(), 1e-6);
	}

	/**
	 * Tests that {@link WaveData#mono()} mixes multichannel audio down to the
	 * per-frame mean of its channels.
	 */
	@Test(timeout = 30000)
	public void monoAveragesChannels() {
		WaveData data = waveData(2, 3,
				0.2, -0.4, 1.0,
				0.6, 0.4, -1.0);
		double[] mono = data.mono().evaluate().toArray(0, 3);
		Assert.assertArrayEquals(new double[] { 0.4, 0.0, 0.0 }, mono, 1e-6);
	}

	/**
	 * Tests that {@link WaveData#mono()} returns single-channel audio unchanged.
	 */
	@Test(timeout = 30000)
	public void monoOfSingleChannelIsUnchanged() {
		WaveData data = waveData(1, 4, 0.1, -0.2, 0.3, -0.4);
		double[] mono = data.mono().evaluate().toArray(0, 4);
		Assert.assertArrayEquals(new double[] { 0.1, -0.2, 0.3, -0.4 }, mono, 1e-6);
	}

	/**
	 * Tests that {@link WaveData#monoPadded(int, int)} copies the first frames of
	 * single-channel audio and leaves every later value zero, including the frames
	 * of the audio it was not asked for.
	 */
	@Test(timeout = 30000)
	public void monoPaddedCopiesSingleChannelAndZeroPads() {
		WaveData data = waveData(1, 4, 0.1, -0.2, 0.3, -0.4);
		try (PackedCollection padded = data.monoPadded(3, 6)) {
			Assert.assertEquals(6, padded.getShape().getTotalSize());
			Assert.assertArrayEquals(new double[] { 0.1, -0.2, 0.3, 0.0, 0.0, 0.0 },
					padded.toArray(0, 6), 1e-6);
		}
	}

	/**
	 * Tests that {@link WaveData#monoPadded(int, int)} mixes multichannel audio
	 * down to the per-frame mean of its channels, as {@link WaveData#mono()} does,
	 * and zero-fills past the requested frames.
	 */
	@Test(timeout = 30000)
	public void monoPaddedAveragesChannels() {
		WaveData data = waveData(2, 3,
				0.2, -0.4, 1.0,
				0.6, 0.4, -1.0);
		try (PackedCollection padded = data.monoPadded(3, 5)) {
			Assert.assertArrayEquals(new double[] { 0.4, 0.0, 0.0, 0.0, 0.0 },
					padded.toArray(0, 5), 1e-6);
		}

		try (PackedCollection truncated = data.monoPadded(1, 4)) {
			Assert.assertArrayEquals(new double[] { 0.4, 0.0, 0.0, 0.0 },
					truncated.toArray(0, 4), 1e-6);
		}
	}

	/**
	 * Tests that {@link WaveData#monoPadded(int, int)} rejects a frame count that
	 * is negative, exceeds the audio, or exceeds the requested length.
	 */
	@Test(timeout = 30000)
	public void monoPaddedRejectsFramesOutOfRange() {
		WaveData data = waveData(1, 4, 0.1, -0.2, 0.3, -0.4);
		assertMonoPaddedRejects(data, -1, 4);
		assertMonoPaddedRejects(data, 5, 8);
		assertMonoPaddedRejects(data, 4, 3);
	}

	/**
	 * Asserts that {@link WaveData#monoPadded(int, int)} throws
	 * {@link IllegalArgumentException} for the given arguments.
	 */
	private void assertMonoPaddedRejects(WaveData data, int frames, int length) {
		try {
			data.monoPadded(frames, length).destroy();
		} catch (IllegalArgumentException expected) {
			return;
		}

		Assert.fail("monoPadded(" + frames + ", " + length + ") should be rejected");
	}

	/**
	 * Tests that a spectrogram is the log magnitude of the transform relative to its peak, with
	 * time across, the lowest frequency in the last row and the same value in every color.
	 */
	@Test(timeout = 120000)
	public void spectrogramIsNormalizedLogMagnitude() {
		WaveData audio = new WaveData(new PackedCollection(3 * WaveData.FFT_BINS).randnFill(), TEST_SAMPLE_RATE);
		assertSpectrogram(audio, false);
		audio.destroy();
	}

	/**
	 * Tests the pooled spectrogram, which is the one written for a rendered clip, of thirty
	 * seconds of audio.
	 */
	@Test(timeout = 240000)
	public void pooledSpectrogramOfLongClip() {
		WaveData audio = new WaveData(new PackedCollection(30 * TEST_SAMPLE_RATE).randnFill(), TEST_SAMPLE_RATE);
		assertSpectrogram(audio, true);
		audio.destroy();
	}

	/**
	 * Asserts that the spectrogram of the first channel has the value computed from its
	 * {@link WaveData#fft(int, boolean) spectrum} at every pixel.
	 *
	 * @param audio   the audio, which is not silent
	 * @param pooling whether the spectrum is pooled
	 */
	private void assertSpectrogram(WaveData audio, boolean pooling) {
		PackedCollection spectrum = audio.fft(0, pooling);
		int slices = spectrum.getShape().length(0);
		int bins = spectrum.getShape().length(1);
		double[] magnitude = spectrum.toArray();

		double peak = 0.0;
		for (double m : magnitude) peak = Math.max(peak, m);
		Assert.assertTrue(peak > 0.0);

		PackedCollection image = audio.spectrogramImage(cp(spectrum)).evaluate();
		Assert.assertArrayEquals(new int[] { bins, slices, 3 }, image.getShape().extent());

		double[] pixels = image.toArray();
		spectrum.destroy();
		image.destroy();

		for (int b = 0; b < bins; b++) {
			for (int t = 0; t < slices; t++) {
				double expected = Math.log1p(magnitude[t * bins + b]) / Math.log1p(peak);
				for (int c = 0; c < 3; c++) {
					Assert.assertEquals(expected, pixels[((bins - 1 - b) * slices + t) * 3 + c], 1e-5);
				}
			}
		}
	}

	/** Tests that the spectrogram of silence is black. */
	@Test(timeout = 120000)
	public void spectrogramOfSilenceIsBlack() {
		WaveData silence = new WaveData(new PackedCollection(2 * WaveData.FFT_BINS), TEST_SAMPLE_RATE);
		for (double pixel : silence.spectrogramImage(cp(silence.fft(0, false))).evaluate().toArray()) {
			Assert.assertEquals(0.0, pixel, 0.0);
		}
	}

	/**
	 * Tests the image of a spectrogram given as {@code [frames, bins]} without a trailing axis.
	 * The magnitudes are 0, {@code e - 1} and {@code e^2 - 1}, so {@code log(1 + magnitude)} is
	 * 0, 1 or 2. That puts every brightness at 0, 0.5 or 1, and each pixel is checked against
	 * its frame and its flipped bin.
	 */
	@Test(timeout = 120000)
	public void spectrogramImageOfTwoDimensionalSpectrum() {
		try (PackedCollection spectrum =
					 pack(6.38905609893065, 0.0, 1.718281828459045, 0.0, 1.718281828459045, 0.0)) {
			try (PackedCollection image = spectrogramImage(cp(spectrum).reshape(2, 3)).evaluate()) {
				Assert.assertArrayEquals(new int[] { 3, 2, 3 }, image.getShape().extent());

				double[] expected = { 0.5, 0.0, 0.0, 0.5, 1.0, 0.0 };
				double[] pixels = image.toArray();
				for (int p = 0; p < expected.length; p++) {
					for (int c = 0; c < 3; c++) {
						Assert.assertEquals("pixel " + p, expected[p], pixels[p * 3 + c], 1e-5);
					}
				}
			}
		}
	}

	/**
	 * Tests that {@link WaveData#signature()} depends only on the audio: two
	 * separately built instances holding the same samples have the same signature,
	 * which {@link Signature#of(Object)} reports too, and it is a 64-character
	 * lower-case SHA-256 hexadecimal digest.
	 */
	@Test(timeout = 30000)
	public void signatureIsTheSameForTheSameAudio() {
		String first = waveData(2, 3, 0.1, -0.2, 0.3, 0.4, -0.5, 0.6).signature();
		String second = waveData(2, 3, 0.1, -0.2, 0.3, 0.4, -0.5, 0.6).signature();

		Assert.assertEquals(first, second);
		Assert.assertEquals(first, Signature.of(waveData(2, 3, 0.1, -0.2, 0.3, 0.4, -0.5, 0.6)));
		Assert.assertTrue(first, first.matches("[0-9a-f]{64}"));
	}

	/**
	 * Tests that {@link WaveData#signature()} tells apart audio that differs in a
	 * single sample, in its channel layout with the same sample values, or only in
	 * its sample rate.
	 */
	@Test(timeout = 30000)
	public void signatureDiffersForDifferentAudio() {
		String base = waveData(2, 2, 0.1, 0.2, 0.3, 0.4).signature();

		Assert.assertNotEquals(base, waveData(2, 2, 0.1, 0.2, 0.3, 0.41).signature());
		Assert.assertNotEquals(base, waveData(1, 4, 0.1, 0.2, 0.3, 0.4).signature());

		PackedCollection samples = new PackedCollection(2, 2);
		samples.set(0, 0.1, 0.2, 0.3, 0.4);
		Assert.assertNotEquals(base, new WaveData(samples, TEST_SAMPLE_RATE / 2).signature());
	}

	/**
	 * Tests that {@link WaveData#signature()} covers every sample of audio longer
	 * than the block it reads from the host at a time: changing only the last
	 * sample, which lies beyond the first block, changes the signature.
	 */
	@Test(timeout = 30000)
	public void signatureCoversSamplesBeyondTheFirstBlock() {
		int frames = 100000;
		PackedCollection first = sineWave(440.0, (double) frames / TEST_SAMPLE_RATE);
		PackedCollection second = sineWave(440.0, (double) frames / TEST_SAMPLE_RATE);
		int last = first.getMemLength() - 1;
		Assert.assertTrue(last > 1 << 16);

		Assert.assertEquals(new WaveData(first, TEST_SAMPLE_RATE).signature(),
				new WaveData(second, TEST_SAMPLE_RATE).signature());

		// The sine wave's amplitude is DEFAULT_AMPLITUDE (0.5), so no sample of it is
		// ever 1.0: writing that literal changes the last sample and nothing else.
		Assert.assertTrue(Math.abs(second.toDouble(last)) < 1.0);
		second.setMem(last, 1.0);
		Assert.assertNotEquals(new WaveData(first, TEST_SAMPLE_RATE).signature(),
				new WaveData(second, TEST_SAMPLE_RATE).signature());
	}

	/**
	 * Tests that {@link WaveData#sample(int, java.util.function.Supplier)} applies the
	 * factor to every frame of the chosen channel, as a computation that leaves the
	 * source samples unchanged.
	 */
	@Test(timeout = 30000)
	public void sampleAppliesFactorToEveryFrameOfChannel() {
		int frames = 64;
		WaveData source = new WaveData(
				integers(0, 2 * frames).reshape(2, frames).evaluate(), TEST_SAMPLE_RATE);

		WaveData scaled = new WaveData(source.sample(1, () -> in -> multiply(in, c(2.0))).evaluate(), TEST_SAMPLE_RATE);
		Assert.assertEquals(frames, scaled.getFrameCount());

		double[] values = scaled.getData().toArray();
		for (int i = 0; i < frames; i++) {
			Assert.assertEquals("frame " + i, 2.0 * (frames + i), values[i], 0.0);
			Assert.assertEquals(frames + i, source.getChannelData(1).toDouble(i), 0.0);
		}

		scaled.destroy();
		source.destroy();
	}

	/**
	 * Tests that the factor given to {@link WaveData#sample(int, java.util.function.Supplier)}
	 * is applied with the audio's own sample rate and frame positions as the sampling context,
	 * so a factor that reads {@link WaveData#time()} sees the time of each frame at that rate,
	 * not at the default output rate.
	 */
	@Test(timeout = 30000)
	public void sampleFactorSeesTimeOfEachFrameAtTheAudioSampleRate() {
		int frames = 64;
		int sampleRate = 8000;
		Assert.assertNotEquals(OutputLine.sampleRate, sampleRate);

		WaveData source = new WaveData(integers(0, frames).reshape(1, frames).evaluate(), sampleRate);
		PackedCollection timed = source.sample(0, () -> in -> add(in, source.time())).evaluate();
		Assert.assertEquals(frames, timed.getShape().getTotalSize());

		double[] values = timed.toArray();
		for (int i = 0; i < frames; i++) {
			Assert.assertEquals("frame " + i, i + (double) i / sampleRate, values[i], 1e-4);
		}

		timed.destroy();
		source.destroy();
	}
}
