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

package org.almostrealism.studio.ml.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.audio.AudioAttentionConditioner;
import org.almostrealism.ml.audio.AutoEncoder;
import org.almostrealism.ml.audio.DiffusionModel;
import org.almostrealism.ml.audio.PingPongSamplingStrategy;
import org.almostrealism.studio.ml.AudioDiffusionGenerator;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

/**
 * Exercises {@link AudioDiffusionGenerator} as an
 * {@link org.almostrealism.ml.audio.AudioDiffusionPipeline}: the prompt overloads condition the
 * token ids for the duration, run the sampler, and return a producer of the decoded audio that
 * provides the decoded collection itself rather than a copy, so evaluating it hands the caller the
 * one collection the generation allocated. A generator without a conditioner refuses a prompt.
 */
public class AudioDiffusionGeneratorPipelineTest extends TestSuiteBase {

	/** The batched latent shape the stub sampler diffuses. */
	private static final TraversalPolicy LATENT = new TraversalPolicy(1, 2, 4);

	/** Number of decoded samples per channel. */
	private static final int SAMPLES = 8;

	/**
	 * Generating from a prompt conditions exactly those tokens for the duration, decodes an
	 * unbatched latent, and evaluates to the decoded collection itself (the same memory), not a copy.
	 */
	@Test(timeout = 60000)
	public void generateFromPromptReturnsTheDecodedAudioByReference() {
		RecordingConditioner conditioner = new RecordingConditioner();
		StubAutoEncoder autoEncoder = new StubAutoEncoder();
		AudioDiffusionGenerator generator = generator(conditioner, autoEncoder);

		long[] prompt = {4, 8, 15};
		PackedCollection audio = generator.generate(3L, prompt, 2.5).evaluate();

		assertEquals(1, conditioner.tokens.size());
		assertArrayEquals(prompt, conditioner.tokens.get(0));
		assertEquals(2.5, conditioner.seconds.get(0), 0.0);

		assertEquals(1, autoEncoder.decoded.size());
		PackedCollection decoded = autoEncoder.decoded.get(0);
		assertEquals(new TraversalPolicy(2, SAMPLES), audio.getShape());
		assertTrue("evaluating the producer must not copy the decoded audio",
				audio.getMem() == decoded.getMem());
		assertEquals(decoded.getOffset(), audio.getOffset());
		for (int i = 0; i < 2 * SAMPLES; i++) {
			assertEquals(0.25 * i, audio.toDouble(i), 0.0);
		}
	}

	/**
	 * Generating from a start latent with a {@code null} prompt passes the conditioner an empty
	 * token array, and also evaluates to the decoded collection itself.
	 */
	@Test(timeout = 60000)
	public void generateFromLatentWithNullPromptConditionsNoTokens() {
		RecordingConditioner conditioner = new RecordingConditioner();
		StubAutoEncoder autoEncoder = new StubAutoEncoder();
		AudioDiffusionGenerator generator = generator(conditioner, autoEncoder);

		PackedCollection start = new PackedCollection(LATENT).fill(0.5);
		PackedCollection audio = generator.generateFrom(9L, null, 1.0, 0.5, start).evaluate();

		assertEquals(1, conditioner.tokens.size());
		assertEquals(0, conditioner.tokens.get(0).length);
		assertEquals(1.0, conditioner.seconds.get(0), 0.0);
		assertEquals(1, autoEncoder.decoded.size());
		assertTrue(audio.getMem() == autoEncoder.decoded.get(0).getMem());
		assertEquals(0.5, start.toDouble(0), 0.0);
	}

	/**
	 * The pipeline accessors report the collaborators the generator was created with, the latent
	 * shape the sampler diffuses, and the decoded sample rate.
	 */
	@Test(timeout = 60000)
	public void reportsItsCollaborators() {
		RecordingConditioner conditioner = new RecordingConditioner();
		AudioDiffusionGenerator generator = generator(conditioner, new StubAutoEncoder());

		assertTrue(generator.getConditioner() == conditioner);
		assertTrue(generator.getDiffusionModel() instanceof ZeroModel);
		assertEquals(LATENT, generator.getLatentShape());
		assertEquals(44100.0, generator.getSampleRate(), 0.0);
		assertNotNull(generator.getSampler());
	}

	/**
	 * A generator created without a conditioner refuses both prompt overloads before sampling.
	 */
	@Test(timeout = 60000)
	public void refusesAPromptWithoutAConditioner() {
		StubAutoEncoder autoEncoder = new StubAutoEncoder();
		AudioDiffusionGenerator generator = new AudioDiffusionGenerator(
				new ZeroModel(), autoEncoder, new PingPongSamplingStrategy(), 2, LATENT);

		assertNull(generator.getConditioner());
		assertThrows(IllegalStateException.class, () -> generator.generate(1L, new long[] {1}, 1.0));
		assertThrows(IllegalStateException.class, () ->
				generator.generateFrom(1L, new long[] {1}, 1.0, 0.5, new PackedCollection(LATENT)));
		assertEquals(0, autoEncoder.decoded.size());
	}

	/**
	 * Audio whose peak (3.75) exceeds full scale is saved with every sample of both channels scaled
	 * by the one factor that brings that peak to 0.95, and the decoded audio itself is not modified.
	 */
	@Test(timeout = 60000)
	public void savesLoudAudioLimitedToTheTargetPeak() throws IOException {
		assertSaved(0.25, 0.95 / 3.75);
	}

	/** Audio that never exceeds full scale (peak 0.75) is saved at its original level. */
	@Test(timeout = 60000)
	public void savesQuietAudioUnchanged() throws IOException {
		assertSaved(0.05, 1.0);
	}

	/** A file that cannot be written is reported to the caller rather than logged as saved. */
	@Test(timeout = 60000)
	public void saveFailureIsReported() throws IOException {
		File file = File.createTempFile("generated", ".tmp");

		try {
			// A path below a regular file can never be created
			assertThrows(IOException.class, () -> generator(new RecordingConditioner(), new StubAutoEncoder())
					.generateAndSave(3L, file.toPath().resolve("output.wav")));
		} finally {
			file.delete();
		}
	}

	/**
	 * Generates and saves the stub decoder's ramp, then reads the file back and compares every
	 * sample, to within the resolution of the 24-bit file.
	 *
	 * @param step  the increment of the decoded ramp
	 * @param scale the factor the saved samples are expected to be scaled by
	 * @throws IOException if the file cannot be written or read
	 */
	private void assertSaved(double step, double scale) throws IOException {
		StubAutoEncoder autoEncoder = new StubAutoEncoder(step);
		File file = File.createTempFile("generated", ".wav");

		try {
			generator(new RecordingConditioner(), autoEncoder).generateAndSave(3L, file.toPath());

			assertEquals(1, autoEncoder.decoded.size());
			PackedCollection decoded = autoEncoder.decoded.get(0);

			try (WaveData saved = WaveData.load(file)) {
				assertEquals(44100, saved.getSampleRate());
				assertEquals(2, saved.getChannelCount());
				assertEquals(SAMPLES, saved.getFrameCount());

				for (int i = 0; i < 2 * SAMPLES; i++) {
					assertEquals(step * i * scale, saved.getData().toDouble(i), 1e-6);
					assertEquals(step * i, decoded.toDouble(i), 1e-6);
				}
			}
		} finally {
			file.delete();
		}
	}

	/**
	 * Creates a two-step generator over the zero model.
	 *
	 * @param conditioner the conditioner
	 * @param autoEncoder the autoencoder
	 * @return the generator
	 */
	protected AudioDiffusionGenerator generator(AudioAttentionConditioner conditioner, AutoEncoder autoEncoder) {
		return new AudioDiffusionGenerator(conditioner, new ZeroModel(), autoEncoder,
				new PingPongSamplingStrategy(), 2, LATENT);
	}

	/**
	 * A conditioner that records the token ids and duration of every call.
	 */
	private static class RecordingConditioner implements AudioAttentionConditioner {
		/** The token ids of each call. */
		private final List<long[]> tokens = new ArrayList<>();

		/** The duration of each call. */
		private final List<Double> seconds = new ArrayList<>();

		@Override
		public ConditionerOutput runConditioners(long[] tokenIds, double durationSeconds) {
			tokens.add(tokenIds);
			seconds.add(durationSeconds);
			return new ConditionerOutput(new PackedCollection(1, 2, 3),
					new PackedCollection(1, 2), new PackedCollection(1, 3));
		}
	}

	/**
	 * A denoiser predicting zero, returning one buffer it owns on every call.
	 */
	private static class ZeroModel implements DiffusionModel {
		/** The prediction buffer. */
		private final PackedCollection prediction = new PackedCollection(LATENT);

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										PackedCollection crossAttnCond, PackedCollection globalCond) {
			return prediction;
		}
	}

	/**
	 * An autoencoder that requires an unbatched latent and decodes it to a fresh ramp of stereo
	 * samples, recording each decoded collection.
	 */
	private static class StubAutoEncoder implements AutoEncoder, CollectionFeatures {
		/** Each collection a decode produced. */
		private final List<PackedCollection> decoded = new ArrayList<>();

		/** The increment between consecutive samples of the decoded ramp. */
		private final double step;

		/** Creates an autoencoder decoding a ramp that rises by 0.25 per sample. */
		private StubAutoEncoder() { this(0.25); }

		/**
		 * Creates an autoencoder decoding a ramp with the given increment.
		 *
		 * @param step the increment between consecutive samples
		 */
		private StubAutoEncoder(double step) { this.step = step; }

		@Override
		public Producer<PackedCollection> encode(Producer<PackedCollection> input) {
			throw new UnsupportedOperationException();
		}

		@Override
		public Producer<PackedCollection> decode(Producer<PackedCollection> latent) {
			if (!shape(latent).equals(LATENT.subset(1))) {
				throw new IllegalArgumentException("expected an unbatched latent but received " + shape(latent));
			}

			PackedCollection audio = integers(0, 2 * SAMPLES).multiply(step).evaluate();

			decoded.add(audio);
			return cp(audio);
		}

		@Override
		public double getSampleRate() { return 44100.0; }

		@Override
		public double getLatentSampleRate() { return 44100.0 / 2048.0; }

		@Override
		public double getMaximumDuration() { return 1.0; }
	}
}
