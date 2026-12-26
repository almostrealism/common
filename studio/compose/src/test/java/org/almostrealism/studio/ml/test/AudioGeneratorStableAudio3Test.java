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
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.ml.audio.AudioAttentionConditioner;
import org.almostrealism.ml.audio.AudioDiffusionPipeline;
import org.almostrealism.ml.audio.ConditioningMode;
import org.almostrealism.ml.audio.DiffusionModel;
import org.almostrealism.ml.audio.DiffusionSampler;
import org.almostrealism.ml.audio.DiffusionTransformerConfig;
import org.almostrealism.ml.audio.SAMEAutoEncoder;
import org.almostrealism.ml.audio.StableAudio3;
import org.almostrealism.ml.audio.TimestepEncoding;
import org.almostrealism.studio.ml.AudioGenerator;
import org.almostrealism.studio.ml.CompiledModelAutoEncoder;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Drives native {@link StableAudio3} through the high-level {@link AudioGenerator} over small
 * synthetic components: a SAME autoencoder of three latent channels, a one-block transformer with
 * the released model's conditioning layout, and a conditioner that returns fixed tensors. The
 * generator takes its latent shape from the model rather than the older model's fixed
 * {@code [1, 64, 256]}, and for the same seed, prompt, duration and strength it produces exactly
 * the audio that calling the model directly produces, both from noise and from a start latent
 * composed of encoded clips.
 */
public class AudioGeneratorStableAudio3Test extends TestSuiteBase {

	/** Audio sample rate of the small pipeline, in Hz. */
	private static final double SAMPLE_RATE = 100.0;

	/** Longest clip the small pipeline generates, in seconds. */
	private static final double MAX_SECONDS = 0.2;

	/** Headroom generated beyond the requested duration, in seconds. */
	private static final double HEADROOM = 0.1;

	/** Duration requested from the generator, in seconds. */
	private static final double SECONDS = 0.15;

	/** Latent channels of the small autoencoder. */
	private static final int LATENT = 3;

	/** Transformer width, and the width of the conditioning tokens and global conditioning. */
	private static final int DIM = 16;

	/** Number of conditioning tokens. */
	private static final int COND_TOKENS = 4;

	/** Length of the composer's interpolation weight vectors. */
	private static final int COMPOSER_DIM = 2;

	/** Prompt token ids; the conditioner ignores them, so their values are arbitrary. */
	private static final long[] PROMPT = {5, 7, 9};

	/**
	 * Generating from noise through the generator yields the model's own audio for the same seed,
	 * prompt and duration, at the model's sample rate, and the generator reports the model's
	 * batched latent shape, sampler, conditioner and transformer.
	 */
	@Test(timeout = 300000)
	public void generatesFromNoiseAsTheModelDoes() {
		SAMEAutoEncoder autoencoder = new SAMEAutoEncoderTestFixture().quietAutoEncoder(LATENT, new Random(41));
		StableAudio3 model = model(autoencoder);
		AudioGenerator generator = generator(model, autoencoder);
		try {
			assertEquals(new TraversalPolicy(1, LATENT, model.getLatentLength()),
					generator.getGenerator().getLatentShape());
			assertTrue(generator.getGenerator() == model);
			assertTrue(generator.getSampler() == model.getSampler());
			assertTrue(generator.getConditioner() == model.getConditioner());
			assertTrue(generator.getDiffusionModel() == model.getDiffusionModel());

			AtomicReference<Double> progress = new AtomicReference<>(0.0);
			generator.setProgressMonitor(progress::set);
			generator.setAudioDurationSeconds(SECONDS);

			WaveData viaGenerator = generator.generateAudio(null, PROMPT, 11L);
			assertEquals(1.0, progress.get(), 0.0);
			assertEquals(SAMPLE_RATE, viaGenerator.getSampleRate(), 0.0);

			try (PackedCollection direct = model.generate(11L, PROMPT, SECONDS).evaluate()) {
				assertSameAudio(direct, viaGenerator.getData());
			}
		} finally {
			generator.destroy();
		}
	}

	/**
	 * Blending through the generator — clips encoded with the model's autoencoder, composed by the
	 * generator's composer at a position and diffused at a strength — yields the model's own audio
	 * for that composed latent, and keeps part of the composition, so it differs from generating
	 * from noise.
	 */
	@Test(timeout = 300000)
	public void blendsAComposedLatentAsTheModelDoes() {
		SAMEAutoEncoder autoencoder = new SAMEAutoEncoderTestFixture().quietAutoEncoder(LATENT, new Random(43));
		StableAudio3 model = model(autoencoder);
		AudioGenerator generator = generator(model, autoencoder);
		CompiledModelAutoEncoder encoder = (CompiledModelAutoEncoder) generator.getAutoencoder();
		TraversalPolicy unbatched = generator.getGenerator().getLatentShape().subset(1);
		try {
			generator.getComposer().addSource(cp(encode(encoder, 31).reshape(unbatched)), cp(pack(1.0, 0.0)));
			generator.getComposer().addSource(cp(encode(encoder, 37).reshape(unbatched)), cp(pack(0.0, 1.0)));
			generator.setAudioDurationSeconds(SECONDS);
			generator.setStrength(0.5);

			PackedCollection position = pack(0.75, 0.5);
			WaveData blended = generator.generateAudio(position, PROMPT, 13L);
			PackedCollection start = generator.getComposer().getInterpolatedLatent(cp(position)).evaluate()
					.reshape(model.getLatentShape());

			try (PackedCollection direct = model.generateFrom(13L, PROMPT, SECONDS, 0.5, start).evaluate()) {
				assertSameAudio(direct, blended.getData());
			}

			try (PackedCollection noise = model.generate(13L, PROMPT, SECONDS).evaluate()) {
				double difference = 0.0;
				for (int i = 0; i < noise.getShape().getTotalSize(); i++) {
					difference += Math.abs(noise.toDouble(i) - blended.getData().toDouble(i));
				}

				assertTrue("a blend at strength 0.5 must keep part of the composed latent", difference > 1e-4);
			}
		} finally {
			generator.destroy();
		}
	}

	/**
	 * The start latent the generator composes for a blend belongs to the generator, not to the
	 * pipeline, which neither modifies nor releases it: it is released once the audio is
	 * evaluated, while generating from noise hands the pipeline no start latent at all.
	 */
	@Test(timeout = 300000)
	public void releasesTheComposedStartLatent() {
		SAMEAutoEncoder autoencoder = new SAMEAutoEncoderTestFixture().quietAutoEncoder(LATENT, new Random(47));
		StableAudio3 model = model(autoencoder);
		RecordingPipeline pipeline = new RecordingPipeline(model);
		CompiledModelAutoEncoder encoder = CompiledModelAutoEncoder.encoderOnly(autoencoder, 1,
				model.getAudioLength(), SAMPLE_RATE, MAX_SECONDS);
		AudioGenerator generator = new AudioGenerator(null, pipeline, encoder, COMPOSER_DIM, 3L);
		TraversalPolicy unbatched = model.getLatentShape().subset(1);
		try {
			generator.setAudioDurationSeconds(SECONDS);
			generator.generateAudio(null, PROMPT, 17L);
			assertTrue("generating from noise passes no start latent", pipeline.start == null);

			generator.getComposer().addSource(cp(encode(encoder, 53).reshape(unbatched)), cp(pack(1.0, 0.0)));
			generator.getComposer().addSource(cp(encode(encoder, 59).reshape(unbatched)), cp(pack(0.0, 1.0)));
			generator.setStrength(0.5);

			WaveData blended = generator.generateAudio(pack(0.25, 0.75), PROMPT, 17L);
			assertTrue("a blend passes the composed start latent", pipeline.start != null);
			assertEquals(model.getLatentShape(), pipeline.start.getShape());
			assertTrue("the composed start latent is released", pipeline.start.isDestroyed());
			assertFalse("the audio outlives the start latent", blended.getData().isDestroyed());
		} finally {
			generator.destroy();
		}
	}

	/**
	 * Asserts that two clips are the same audio, sample for sample, and that the comparison is
	 * meaningful: the clip has the requested length, is not silent, and is not saturated at the
	 * generator's clamp, where unequal latents would decode to equal samples.
	 *
	 * @param expected the audio the model produced directly
	 * @param actual   the audio the generator produced
	 */
	protected void assertSameAudio(PackedCollection expected, PackedCollection actual) {
		assertEquals(expected.getShape(), actual.getShape());
		assertEquals((int) (SECONDS * SAMPLE_RATE), actual.getShape().length(1));

		double[] e = expected.toArray();
		double[] a = actual.toArray();
		int inside = 0;
		double energy = 0.0;
		for (int i = 0; i < e.length; i++) {
			assertEquals("sample " + i, e[i], a[i], 0.0);
			if (Math.abs(a[i]) < 0.99) inside++;
			energy += a[i] * a[i];
		}

		assertTrue("the audio is silent", energy > 0.0);
		assertTrue("the audio saturates the clamp at " + (e.length - inside) + " of " + e.length + " samples",
				inside == e.length);
	}

	/**
	 * Encodes a synthetic clip of the compiled audio length and copies the latent out of the
	 * encoder's output buffer, which the next encode overwrites.
	 *
	 * @param encoder the compiled autoencoder
	 * @param seed    seed of the clip's samples
	 * @return the batched latent
	 */
	protected PackedCollection encode(CompiledModelAutoEncoder encoder, long seed) {
		PackedCollection audio = new PackedCollection(encoder.getAudioShape()).randnFill(new Random(seed));
		return encoder.encode(cp(audio)).get().evaluate().clone();
	}

	/**
	 * The generator over the model, with an autoencoder compiled for the model's audio length so
	 * that the clips it encodes have the model's latent length.
	 *
	 * @param model       the native model
	 * @param autoencoder the autoencoder the model decodes with
	 * @return the generator, which releases the model and the compiled autoencoder
	 */
	protected AudioGenerator generator(StableAudio3 model, SAMEAutoEncoder autoencoder) {
		CompiledModelAutoEncoder encoder = CompiledModelAutoEncoder.encoderOnly(autoencoder, 1,
				model.getAudioLength(), SAMPLE_RATE, MAX_SECONDS);
		return new AudioGenerator(null, model, encoder, COMPOSER_DIM, 3L);
	}

	/**
	 * The small native model: the released transformer's conditioning layout (adaptive layer-norm,
	 * memory tokens, a local additive input and a padding mask) at width {@link #DIM} with one
	 * block and freshly allocated weights, the fixed conditioner, and the given autoencoder.
	 *
	 * @param autoencoder the autoencoder whose decoder the model compiles
	 * @return the model
	 */
	protected StableAudio3 model(SAMEAutoEncoder autoencoder) {
		DiffusionTransformerConfig config = new DiffusionTransformerConfig(
				LATENT, DIM, 1, 2, 1, DIM, DIM, "rf_denoiser", 1, COND_TOKENS)
				.withConditioningMode(ConditioningMode.ADALN)
				.withMemoryTokens(2)
				.withLocalAddCondDim(LATENT + 1)
				.withTimestepEncoding(TimestepEncoding.EXPO)
				.withNormalization(NormalizationType.RMS)
				.withPaddingMask(true);

		return new StableAudio3(config, null, new FixedConditioner(), autoencoder,
				SAMPLE_RATE, MAX_SECONDS, HEADROOM, StableAudio3.MAX_SAMPLES).setSteps(2).setVerbose(false);
	}

	/**
	 * A pipeline that delegates to a model and records the start latent of its latest generation.
	 */
	private static class RecordingPipeline implements AudioDiffusionPipeline {
		/** The model every call is delegated to. */
		private final AudioDiffusionPipeline model;

		/** The start latent of the latest generation, or {@code null} after a generation from noise. */
		private PackedCollection start;

		/**
		 * Creates a pipeline delegating to the given model.
		 *
		 * @param model the model
		 */
		RecordingPipeline(AudioDiffusionPipeline model) { this.model = model; }

		@Override
		public double getSampleRate() { return model.getSampleRate(); }

		@Override
		public TraversalPolicy getLatentShape() { return model.getLatentShape(); }

		@Override
		public AudioAttentionConditioner getConditioner() { return model.getConditioner(); }

		@Override
		public DiffusionModel getDiffusionModel() { return model.getDiffusionModel(); }

		@Override
		public DiffusionSampler getSampler() { return model.getSampler(); }

		@Override
		public CollectionProducer generate(long seed, long[] prompt, double seconds) {
			start = null;
			return model.generate(seed, prompt, seconds);
		}

		@Override
		public CollectionProducer generateFrom(long seed, long[] prompt, double seconds,
											   double strength, PackedCollection startLatent) {
			start = startLatent;
			return model.generateFrom(seed, prompt, seconds, strength, startLatent);
		}

		@Override
		public void destroy() { model.destroy(); }
	}

	/**
	 * A conditioner returning the same seeded conditioning for every prompt and duration.
	 */
	private static class FixedConditioner implements AudioAttentionConditioner {
		/** The cross-attention input, shape {@code [1, COND_TOKENS, DIM]}. */
		private final PackedCollection cross =
				new PackedCollection(new TraversalPolicy(1, COND_TOKENS, DIM)).randnFill(new Random(5));

		/** The cross-attention mask, shape {@code [1, COND_TOKENS]}. */
		private final PackedCollection mask = new PackedCollection(new TraversalPolicy(1, COND_TOKENS)).fill(1.0);

		/** The global conditioning, shape {@code [1, DIM]}. */
		private final PackedCollection global =
				new PackedCollection(new TraversalPolicy(1, DIM)).randnFill(new Random(6));

		@Override
		public ConditionerOutput runConditioners(long[] tokenIds, double durationSeconds) {
			return new ConditionerOutput(cross, mask, global);
		}

		@Override
		public void destroy() {
			cross.destroy();
			mask.destroy();
			global.destroy();
		}
	}
}
