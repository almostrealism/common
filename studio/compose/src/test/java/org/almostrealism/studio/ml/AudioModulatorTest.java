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

package org.almostrealism.studio.ml;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.ml.AudioModelStubs.StubAutoEncoder;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Tests {@link AudioModulator}'s duration capping, deterministic latent projection to stereo
 * audio, file output, and lifecycle. The autoencoder is a stub whose {@code decode} is the
 * identity, so the projected audio is the composer's interpolated latent reshaped into two
 * channels of the requested length.
 */
public class AudioModulatorTest extends TestSuiteBase {
	/** Audio sample rate reported by the stub autoencoder. */
	private static final int SAMPLE_RATE = 8000;

	/** Maximum audio duration reported by the stub autoencoder, in seconds. */
	private static final double MAX_DURATION = 0.01;

	/** Latent interpolation dimension and position length. */
	private static final int DIM = 8;

	/** Number of channel samples in the stub latent. */
	private static final int SAMPLES = (int) (MAX_DURATION * SAMPLE_RATE);

	/**
	 * The modulator defaults its duration to the autoencoder maximum and caps any larger
	 * target at that maximum, while a smaller target is honored.
	 */
	@Test(timeout = 60000)
	public void durationIsCappedAtMaximum() {
		try (AudioModulator modulator = modulator()) {
			Assert.assertEquals(MAX_DURATION, modulator.getAudioDuration(), 1e-12);

			modulator.setAudioDuration(1.0);
			Assert.assertEquals(MAX_DURATION, modulator.getAudioDuration(), 1e-12);

			modulator.setAudioDuration(MAX_DURATION / 2);
			Assert.assertEquals(MAX_DURATION / 2, modulator.getAudioDuration(), 1e-12);
		}
	}

	/**
	 * Projecting a position vector yields stereo audio shaped {@code (2, finalSamples)}, finite
	 * in every cell, and identical across two modulators built with the same seed and inputs.
	 */
	@Test(timeout = 60000)
	public void projectionIsStereoAndDeterministic() {
		PackedCollection position = position();
		double[] first;
		double[] second;

		try (AudioModulator modulator = modulator()) {
			PackedCollection result = modulator.project(position);
			Assert.assertArrayEquals(new int[] { 2, SAMPLES }, result.getShape().extent());
			first = result.toArray();
		}

		try (AudioModulator modulator = modulator()) {
			second = modulator.project(position).toArray();
		}

		for (double v : first) {
			Assert.assertTrue("projection should be finite", Double.isFinite(v));
		}
		Assert.assertArrayEquals(first, second, 0.0);
	}

	/**
	 * Shortening the duration shortens the projected audio to {@code duration * sampleRate}
	 * samples per channel.
	 */
	@Test(timeout = 60000)
	public void projectionHonorsShortenedDuration() {
		try (AudioModulator modulator = modulator()) {
			modulator.setAudioDuration(MAX_DURATION / 2);
			PackedCollection result = modulator.project(position());
			Assert.assertArrayEquals(new int[] { 2, SAMPLES / 2 }, result.getShape().extent());
		}
	}

	/**
	 * Generating audio to a file writes a stereo WAV that reloads with the sample rate and
	 * frame count implied by the projection.
	 */
	@Test(timeout = 60000)
	public void generateAudioWritesStereoWav() throws IOException {
		File output = Files.createTempFile("audio-modulator", ".wav").toFile();
		output.deleteOnExit();

		try (AudioModulator modulator = modulator()) {
			modulator.generateAudio(position(), output);
		}

		Assert.assertTrue("output file should exist", output.exists());

		WaveData loaded = WaveData.load(output);
		Assert.assertEquals(2, loaded.getChannelCount());
		Assert.assertEquals(SAMPLES, loaded.getFrameCount());
		Assert.assertEquals(SAMPLE_RATE, loaded.getSampleRate());
	}

	/** Closing the modulator destroys the underlying autoencoder. */
	@Test(timeout = 60000)
	public void closeDestroysAutoencoder() {
		StubAutoEncoder autoencoder = new StubAutoEncoder(SAMPLE_RATE, 21.5, MAX_DURATION);
		AudioModulator modulator = new AudioModulator(autoencoder, DIM, 5L);
		modulator.addFeatures(features());

		modulator.close();

		Assert.assertTrue("autoencoder should be destroyed", autoencoder.isDestroyed());
	}

	/** Creates a modulator seeded for reproducibility with one feature source added. */
	private AudioModulator modulator() {
		AudioModulator modulator = new AudioModulator(
				new StubAutoEncoder(SAMPLE_RATE, 21.5, MAX_DURATION), DIM, 5L);
		modulator.addFeatures(features());
		return modulator;
	}

	/** Returns a deterministic latent feature source shaped {@code (2, SAMPLES)}. */
	private PackedCollection features() {
		return integers(0, 2 * SAMPLES).reshape(shape(2, SAMPLES)).evaluate();
	}

	/** Returns a fixed interpolation position of length {@link #DIM}. */
	private PackedCollection position() {
		return pack(0.5, -0.2, 0.9, 0.1, -0.7, 0.3, 0.4, -0.1);
	}
}
