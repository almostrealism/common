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

package org.almostrealism.audio;

import org.almostrealism.audio.line.BufferOutputLine;
import org.almostrealism.audio.line.MockOutputLine;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;

/**
 * Verifies that the audio test helpers in {@link AudioTestFeatures} accept the
 * signals they describe and reject the ones they do not, and that the synthetic
 * signals and WAV files they generate have the advertised content. A helper that
 * never fails would silently weaken every test built on it, so each assertion
 * helper is checked on both a passing and a failing input.
 */
public class AudioTestFeaturesTest extends TestSuiteBase implements AudioTestFeatures {

	/** Sample rate used for the generated test signals. */
	private static final int RATE = 8000;

	/**
	 * Returns a one-second buffer holding a 440 Hz sine of the given amplitude.
	 *
	 * @param amplitude the sine amplitude
	 * @return the captured buffer
	 */
	private BufferOutputLine sineBuffer(double amplitude) {
		BufferOutputLine line = new BufferOutputLine(RATE, RATE);
		line.write(generateTestSine(440.0, amplitude, 1.0, RATE));
		return line;
	}

	/** The generated sine has the requested length, amplitude and starting phase. */
	@Test(timeout = 60000)
	public void generatedSineHasTheRequestedShape() {
		PackedCollection sine = generateTestSine(1000.0, 0.25, 0.5, RATE);

		Assert.assertEquals(RATE / 2, sine.getMemLength());
		Assert.assertEquals("sine starts at zero phase", 0.0, sine.toDouble(0), 1e-6);
		Assert.assertEquals("a quarter period in is the peak", 0.25, sine.toDouble(2), 1e-6);
		Assert.assertEquals("half a period in crosses zero", 0.0, sine.toDouble(4), 1e-6);
		Assert.assertEquals("three quarters in is the trough", -0.25, sine.toDouble(6), 1e-6);

		PackedCollection defaultRate = generateTestSine(440.0, 0.5, 0.01);
		Assert.assertEquals((int) (0.01 * OutputLine.sampleRate), defaultRate.getMemLength());
	}

	/** Audio and silence checks distinguish a written sine from an empty buffer. */
	@Test(timeout = 60000)
	public void audioAndSilenceChecks() {
		BufferOutputLine sine = sineBuffer(0.5);
		BufferOutputLine empty = bufferOutput(RATE);

		assertHasAudio(sine);
		assertSilent(empty);
		assertRejected(() -> assertHasAudio(empty));
		assertRejected(() -> assertSilent(sine));
	}

	/** The frequency check accepts the written frequency and rejects a distant one. */
	@Test(timeout = 60000)
	public void frequencyCheck() {
		BufferOutputLine sine = sineBuffer(0.5);

		assertFrequencyApprox(sine, 440.0);
		assertFrequencyApprox(sine, 450.0, 15.0);
		assertRejected(() -> assertFrequencyApprox(sine, 880.0));
		assertRejected(() -> assertFrequencyApprox(sine, 450.0, 1.0));
	}

	/** Peak, RMS and clipping checks use the sine's peak and its RMS of amplitude over root two. */
	@Test(timeout = 60000)
	public void amplitudeChecks() {
		BufferOutputLine sine = sineBuffer(0.5);

		assertPeakAmplitudeInRange(sine, 0.49, 0.51);
		assertPeakAmplitudeApprox(sine, 0.5, 0.001);
		assertRmsAmplitudeApprox(sine, 0.5 / Math.sqrt(2.0), 0.005);
		assertNoClipping(sine);

		assertRejected(() -> assertPeakAmplitudeInRange(sine, 0.6, 1.0));
		assertRejected(() -> assertPeakAmplitudeInRange(sine, 0.0, 0.4));
		assertRejected(() -> assertPeakAmplitudeApprox(sine, 0.8, 0.01));
		assertRejected(() -> assertRmsAmplitudeApprox(sine, 0.5, 0.01));

		BufferOutputLine loud = sineBuffer(1.5);
		assertRejected(() -> assertNoClipping(loud));
	}

	/** Frame and duration checks compare against what was actually written. */
	@Test(timeout = 60000)
	public void frameAndDurationChecks() {
		BufferOutputLine sine = sineBuffer(0.5);
		assertMinFramesWritten(sine, RATE);
		assertMinDurationWritten(sine, 1.0);
		assertRejected(() -> assertMinFramesWritten(sine, RATE + 1));
		assertRejected(() -> assertMinDurationWritten(sine, 1.5));

		MockOutputLine mock = mockOutput(256);
		assertRejected(() -> assertMinFramesWritten(mock, 1));
		mock.write(new PackedCollection(100));
		assertMinFramesWritten(mock, 100);
		assertRejected(() -> assertMinFramesWritten(mock, 101));

		Assert.assertEquals(OutputLine.sampleRate, bufferOutput().getBufferSize());
		Assert.assertEquals(0, mockOutput().getFramesWritten());
	}

	/**
	 * Correlation is 1 for identical signals, -1 for an inverted copy, and 0 when
	 * either signal has no variance.
	 */
	@Test(timeout = 60000)
	public void correlation() {
		PackedCollection sine = generateTestSine(440.0, 0.5, 0.1, RATE);
		PackedCollection inverted = generateTestSine(440.0, -0.5, 0.1, RATE);
		PackedCollection flat = new PackedCollection(sine.getMemLength());

		Assert.assertEquals(1.0, computeCorrelation(sine, sine), 1e-9);
		Assert.assertEquals(-1.0, computeCorrelation(sine, inverted), 1e-9);
		Assert.assertEquals("a constant signal has no correlation", 0.0, computeCorrelation(sine, flat), 0.0);

		assertAudioSimilar(sine, sine, 0.99);
		assertRejected(() -> assertAudioSimilar(sine, inverted, 0.5));
	}

	/**
	 * The shared default WAV file is created once per JVM and holds two seconds of
	 * mono audio at the output line's sample rate.
	 */
	@Test(timeout = 60000)
	public void defaultTestWavIsSharedAndWellFormed() throws IOException {
		File first = getTestWavFile();
		Assert.assertEquals(first, getTestWavFile());
		Assert.assertEquals(first.getAbsolutePath(), getTestWavPath());

		try (WavFile wav = WavFile.openWavFile(first)) {
			Assert.assertEquals(1, wav.getNumChannels());
			Assert.assertEquals(OutputLine.sampleRate, wav.getSampleRate());
			Assert.assertEquals(2L * OutputLine.sampleRate, wav.getNumFrames());
		}
	}

	/** A custom WAV file is generated fresh on every call, with the requested length. */
	@Test(timeout = 60000)
	public void customTestWavIsFreshAndHasTheRequestedLength() throws IOException {
		File a = getTestWavFile(220.0, 0.5);
		File b = getTestWavFile(220.0, 0.5);
		Assert.assertNotEquals("each call creates a new file", a, b);

		try (WavFile wav = WavFile.openWavFile(a)) {
			int frames = (int) (0.5 * OutputLine.sampleRate);
			Assert.assertEquals(frames, wav.getNumFrames());

			double[][] samples = new double[1][frames];
			wav.readFrames(samples, frames);
			double peak = 0.0;
			for (double s : samples[0]) peak = Math.max(peak, Math.abs(s));
			Assert.assertEquals("melodic tone is written at 0.8 amplitude", 0.8, peak, 0.01);
		}
	}

	/** Test WAV files longer than five seconds are refused. */
	@Test(timeout = 60000)
	public void overlongTestWavIsRefused() {
		assertThrown(IllegalArgumentException.class, () -> getTestWavFile(440.0, 5.5));
		assertThrown(IllegalArgumentException.class,
				() -> getNamedTestWavFile("audio-test-features-overlong", 440.0, 6.0, true));
	}

	/**
	 * Named WAV files are cached by name, and a percussive file decays: its final
	 * quarter is much quieter than its first.
	 */
	@Test(timeout = 60000)
	public void namedPercussiveWavIsCachedAndDecays() throws IOException {
		String name = "audio-test-features-hit";
		File hit = getNamedTestWavFile(name, 200.0, 1.0, true);
		Assert.assertEquals(hit, getNamedTestWavFile(name, 999.0, 2.0, false));
		Assert.assertEquals(hit.getAbsolutePath(), getNamedTestWavPath(name, 200.0, 1.0, true));
		Assert.assertNotEquals(hit, getNamedTestWavFile(name + "-tone", 200.0, 1.0, false));

		try (WavFile wav = WavFile.openWavFile(hit)) {
			int frames = (int) wav.getNumFrames();
			Assert.assertEquals(OutputLine.sampleRate, frames);

			double[][] samples = new double[1][frames];
			wav.readFrames(samples, frames);
			int quarter = frames / 4;
			double head = rms(samples[0], 0, quarter);
			double tail = rms(samples[0], frames - quarter, frames);
			Assert.assertTrue("percussive head " + head + " should exceed tail " + tail, head > 10 * tail);
		}
	}

	/**
	 * Returns the RMS of a range of samples.
	 *
	 * @param samples the samples
	 * @param from    the first index, inclusive
	 * @param to      the last index, exclusive
	 * @return the RMS of the range
	 */
	private double rms(double[] samples, int from, int to) {
		double sum = 0.0;
		for (int i = from; i < to; i++) sum += samples[i] * samples[i];
		return Math.sqrt(sum / (to - from));
	}

	/**
	 * Asserts that an assertion helper rejects its input by throwing an
	 * {@link AssertionError}.
	 *
	 * @param check the helper invocation expected to fail
	 */
	private void assertRejected(Runnable check) {
		assertThrown(AssertionError.class, check);
	}

	/**
	 * Asserts that the given action throws an exception of the given type.
	 *
	 * @param type   the expected exception type
	 * @param action the action expected to throw
	 */
	private void assertThrown(Class<? extends Throwable> type, Runnable action) {
		try {
			action.run();
		} catch (Throwable t) {
			if (type.isInstance(t)) return;
			throw new AssertionError("expected " + type.getSimpleName() + " but caught " + t, t);
		}

		throw new AssertionError("expected " + type.getSimpleName() + " but nothing was thrown");
	}
}
