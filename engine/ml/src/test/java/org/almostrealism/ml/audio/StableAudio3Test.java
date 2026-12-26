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

package org.almostrealism.ml.audio;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.ml.AttentionVariant;
import org.almostrealism.ml.DiffusionTransformerWeightFixture;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.TransformerResamplingShapeTest;
import org.almostrealism.ml.t5gemma.T5GemmaConfig;
import org.almostrealism.ml.t5gemma.T5GemmaEncoder;
import org.almostrealism.ml.t5gemma.T5GemmaWeightFixture;
import org.almostrealism.ml.tokenization.SentencePieceTokenizerFixture;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;

import java.util.Random;

/**
 * End-to-end tests of {@link StableAudio3} over small synthetic components: the generated clip
 * has the requested length and channel count, the transformer's padding mask covers the requested
 * duration plus the headroom, and guided generation over a negative prompt produces finite audio
 * within the clamp.
 */
public class StableAudio3Test extends TransformerResamplingShapeTest {

	/** Audio sample rate of the small pipeline, in Hz. */
	private static final double SAMPLE_RATE = 100.0;

	/** Longest clip the small pipeline generates, in seconds. */
	private static final double MAX_SECONDS = 0.2;

	/** Headroom generated beyond the requested duration, in seconds. */
	private static final double HEADROOM = 0.1;

	/** Token positions the small prompt encoder is compiled for. */
	private static final int PROMPT_LENGTH = 8;

	/** Fourier feature count of the small duration embedder. */
	private static final int FOURIER = 8;

	/** Transformer width of the small pipeline. */
	private static final int DIM = 16;

	/**
	 * Gain on the small decoder's output for the blending tests, keeping the decoded audio inside
	 * the generator's clamp so that a difference in latent shows as a difference in audio.
	 */
	private static final double DECODER_GAIN = 0.03;

	/** Builder of the small autoencoder. */
	private final SAMEAutoEncoderFixture autoencoders = new SAMEAutoEncoderFixture();

	/**
	 * A clip of the requested duration has one row per audio channel and exactly the samples the
	 * duration spans, and the padding mask marks the frames covering the duration plus the headroom
	 * as valid: 15 samples plus 10 of headroom span 25 samples, which need 7 of the 8 frames of
	 * four samples each.
	 */
	@Test(timeout = 240000)
	public void generatesRequestedDurationWithPaddingMask() {
		StableAudio3 model = smallModel().setSteps(2).setVerbose(false);
		try {
			assertEquals(8, model.getLatentLength());
			assertEquals(7, model.validFrames(0.15));
			assertEquals(4, model.validFrames(0.05));
			assertEquals(8, model.validFrames(MAX_SECONDS));

			PackedCollection audio = model.generate(7, new long[]{5, 7, 9}, 0.15).evaluate();
			assertEquals(2, audio.getShape().getDimensions());
			assertEquals(SAMEAutoEncoderFixture.CHANNELS, audio.getShape().length(0));
			assertEquals(15, audio.getShape().length(1));

			PackedCollection mask = model.getPaddingMask();
			for (int i = 0; i < 8; i++) {
				assertEquals("frame " + i, i < 7 ? 1.0 : 0.0, mask.toDouble(i), 0.0);
			}

			model.generate(7, new long[]{5, 7, 9}, 0.05).evaluate();
			assertEquals(1.0, mask.toDouble(3), 0.0);
			assertEquals(0.0, mask.toDouble(4), 0.0);
		} finally {
			model.destroy();
		}
	}

	/**
	 * A prompt given as text is tokenized and generates a clip of the requested duration, the same
	 * as the equivalent token ids would. This covers the path a caller actually uses — the
	 * tokenizer, the conditioner, the transformer and the decoder — without released weights, so it
	 * runs wherever the rest of this class does.
	 *
	 * @throws IOException if the fixture tokenizer cannot be written or read
	 */
	@Test(timeout = 240000)
	public void generatesFromTextWhenGivenATokenizer() throws IOException {
		StableAudio3 model = smallModel().setSteps(2).setVerbose(false);

		try {
			model.setTokenizer(new SentencePieceTokenizerFixture().tokenizer());

			try (PackedCollection audio =
						model.generateFromText(7, SentencePieceTokenizerFixture.PROMPT, 0.15).evaluate()) {
				assertEquals(2, audio.getShape().getDimensions());
				assertEquals(SAMEAutoEncoderFixture.CHANNELS, audio.getShape().length(0));
				assertEquals(15, audio.getShape().length(1));

				for (int i = 0; i < audio.getShape().getTotalSize(); i++) {
					double value = audio.toDouble(i);
					assertTrue("sample " + i + " is " + value, Double.isFinite(value));
					assertTrue("sample " + i + " outside the clamp: " + value, Math.abs(value) <= 1.0);
				}
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * Prompt text without a tokenizer is refused, naming what to supply, rather than generating
	 * from nothing.
	 */
	@Test(timeout = 240000)
	public void textWithoutATokenizerIsRejected() {
		StableAudio3 model = smallModel().setVerbose(false);

		try {
			model.generateFromText(7, "a prompt", 0.15);
			Assert.fail("text was accepted without a tokenizer");
		} catch (IllegalStateException expected) {
			assertTrue(expected.getMessage().contains("setTokenizer"));
		} finally {
			model.destroy();
		}
	}

	/**
	 * A {@code null} text prompt selects the unconditional prompt and is not tokenized, so
	 * {@link StableAudio3#setTextGuidance(double, String)} accepts it on a model that was never given
	 * a tokenizer -- the contrast with {@link #textWithoutATokenizerIsRejected()}, where a non-null
	 * prompt on the same tokenizer-less model is refused. This pins the documented contract that the
	 * null branch is taken before the tokenizer is consulted.
	 */
	@Test(timeout = 240000)
	public void nullPromptNeedsNoTokenizer() {
		StableAudio3 model = smallModel().setVerbose(false);

		try {
			Assert.assertSame(model, model.setTextGuidance(3.0, null));
		} finally {
			model.destroy();
		}
	}

	/**
	 * A {@code null} token-id prompt selects the unconditional prompt: {@link StableAudio3#generate}
	 * normalizes it to an empty array rather than passing {@code null} into the conditioner, where the
	 * prompt encoder would dereference it. The clip has the requested shape and its samples are finite
	 * and within the clamp, so the unconditional path runs end to end.
	 */
	@Test(timeout = 240000)
	public void nullTokenPromptSelectsUnconditional() {
		StableAudio3 model = smallModel().setSteps(2).setVerbose(false);
		try {
			try (PackedCollection audio = model.generate(7, (long[]) null, 0.15).evaluate()) {
				assertEquals(2, audio.getShape().getDimensions());
				assertEquals(SAMEAutoEncoderFixture.CHANNELS, audio.getShape().length(0));
				assertEquals(15, audio.getShape().length(1));
				for (int i = 0; i < audio.getShape().getTotalSize(); i++) {
					double value = audio.toDouble(i);
					assertTrue("sample " + i + " is " + value, Double.isFinite(value));
					assertTrue("sample " + i + " outside the clamp: " + value, Math.abs(value) <= 1.0);
				}
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * An empty text prompt selects the unconditional prompt and is not tokenized, so
	 * {@link StableAudio3#generateFromText(long, String, double)} accepts it on a model that was never
	 * given a tokenizer -- the same contract {@link #nullPromptNeedsNoTokenizer()} pins for a
	 * {@code null} prompt, and the contrast with {@link #textWithoutATokenizerIsRejected()}. The clip
	 * has the requested shape, so the empty branch runs end to end without a tokenizer.
	 */
	@Test(timeout = 240000)
	public void emptyTextPromptNeedsNoTokenizer() {
		StableAudio3 model = smallModel().setSteps(2).setVerbose(false);
		try {
			try (PackedCollection audio = model.generateFromText(7, "", 0.15).evaluate()) {
				assertEquals(2, audio.getShape().getDimensions());
				assertEquals(SAMEAutoEncoderFixture.CHANNELS, audio.getShape().length(0));
				assertEquals(15, audio.getShape().length(1));
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * {@link StableAudio3#validFrames(double)} covers the frames of the combined duration and
	 * headroom sample count, not the sum of each truncated to samples separately: at 33Hz the
	 * headroom spans 3.3 samples and the requested duration spans 17.8, so truncating each before
	 * adding gives 20 covered samples (5 of the 6 compiled frames) while truncating their 21.1-sample
	 * sum gives 21 (6 frames) — the frame that the combined span actually reaches.
	 */
	@Test(timeout = 240000)
	public void validFramesCombinesDurationAndHeadroomBeforeTruncating() {
		double duration = 17.8 / 33.0;
		StableAudio3 model = smallModel(duration, 33.0).setVerbose(false);
		try {
			assertEquals(6, model.getLatentLength());
			assertEquals(6, model.validFrames(duration));
		} finally {
			model.destroy();
		}
	}

	/**
	 * Guided generation over a negative prompt runs the conditioner and transformer for both
	 * prompts and produces finite audio within {@code [-1, 1]}.
	 */
	@Test(timeout = 240000)
	public void guidedGenerationIsFiniteAndBounded() {
		StableAudio3 model = smallModel().setSteps(2).setVerbose(false).setGuidance(3.0, new long[]{11});
		try {
			PackedCollection audio = model.generate(3, new long[]{5, 7, 9}, 0.1).evaluate();
			assertFinite(audio);
			for (int i = 0; i < audio.getShape().getTotalSize(); i++) {
				assertTrue(Math.abs(audio.toDouble(i)) <= 1.0);
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * A generator of the medium model's structure — the transformer with
	 * {@link AttentionVariant#PAIRED_DIFFERENTIAL paired differential} self- and cross-attention and
	 * an autoencoder of the SAME-L structure (sliding-window attention, a sine-gated decoder layer) —
	 * produces a clip of the requested length that is finite, within the clamp and not silent, through
	 * the same conditioner, sampler and padding mask as the small structure.
	 */
	@Test(timeout = 240000)
	public void mediumStructureGeneratesRequestedDuration() {
		SAMEAutoEncoderFixture slidingAutoencoders = new SAMEAutoEncoderFixture(true);
		SAMEAutoEncoder autoencoder = slidingAutoencoders.autoencoder(slidingAutoencoders.weights(DECODER_GAIN));
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder, AttentionVariant.PAIRED_DIFFERENTIAL)
				.setSteps(2).setVerbose(false);
		try {
			assertEquals(7, model.validFrames(0.15));

			PackedCollection audio = model.generate(7, new long[]{5, 7, 9}, 0.15).evaluate();
			assertEquals(SAMEAutoEncoderFixture.CHANNELS, audio.getShape().length(0));
			assertEquals(15, audio.getShape().length(1));
			assertFinite(audio);

			double peak = cp(audio).flatten().abs().max().evaluate().toDouble();
			assertTrue("audio must stay within the clamp", peak <= 1.0);
			assertTrue("audio must not be silent", peak > 0.0);
		} finally {
			model.destroy();
		}
	}

	/**
	 * A duration beyond the one the model was built for is rejected.
	 */
	@Test(timeout = 240000)
	public void overlongDurationIsRejected() {
		StableAudio3 model = smallModel().setVerbose(false);
		try {
			model.generate(1, new long[]{5}, MAX_SECONDS + 0.1);
			throw new AssertionError("an overlong duration must be rejected");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage().contains(String.valueOf(MAX_SECONDS)));
		} finally {
			model.destroy();
		}
	}

	/**
	 * A positive duration too short to span a whole sample is rejected at {@link StableAudio3#generate}
	 * rather than rounding to a zero sample count and returning an empty clip.
	 */
	@Test(timeout = 240000)
	public void subSampleDurationIsRejected() {
		StableAudio3 model = smallModel().setVerbose(false);
		double tooShort = 0.5 / SAMPLE_RATE;
		try {
			model.generate(1, new long[]{5}, tooShort);
			throw new AssertionError("a duration shorter than one sample must be rejected");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage().contains(String.valueOf(tooShort)));
		} finally {
			model.destroy();
		}
	}

	/**
	 * A maximum duration whose sample count exceeds the longest clip the decoder can produce is
	 * rejected at construction rather than accepted and truncated later.
	 */
	@Test(timeout = 240000)
	public void overlongMaximumIsRejected() {
		double tooLong = (double) StableAudio3.MAX_SAMPLES / SAMPLE_RATE + 1.0;
		try {
			smallModel(tooLong);
			throw new AssertionError("a maximum duration beyond the decoder length must be rejected");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage().contains(String.valueOf(tooLong)));
		}
	}

	/**
	 * The longest clip is a property of the released model, not a single constant: a generator built
	 * for models whose longest clip is shorter than the requested maximum plus headroom (here 29
	 * samples against the 30 that 0.2 seconds with 0.1 seconds of headroom cover at 100 Hz) is
	 * rejected, and the message names that model's bound rather than {@link StableAudio3#MAX_SAMPLES}.
	 * A bound at the aligned length of those 30 samples is accepted and caps the decoded clip.
	 */
	@Test(timeout = 240000)
	public void maximumBeyondTheModelsLongestClipIsRejected() {
		int covered = (int) ((MAX_SECONDS + HEADROOM) * SAMPLE_RATE);
		assertEquals(30, covered);
		try {
			smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoders.autoencoder(), AttentionVariant.STANDARD, covered - 1);
			throw new AssertionError("a maximum duration beyond the model's longest clip must be rejected");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("beyond the " + (covered - 1) + " "));
			assertFalse(e.getMessage(), e.getMessage().contains(String.valueOf(StableAudio3.MAX_SAMPLES)));
		}

		SAMEAutoEncoder autoencoder = autoencoders.autoencoder();
		int bound = autoencoder.alignedAudioLength(covered);
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder, AttentionVariant.STANDARD, bound);
		try {
			assertEquals(bound, model.getAudioLength());
			assertEquals(autoencoder.latentLength(bound), model.getLatentLength());
		} finally {
			model.destroy();
		}
	}

	/**
	 * A longest clip that is not an aligned length of the autoencoder would clamp the decoder to an
	 * unaligned latent length; it is rejected at construction with the aligned length to use, even
	 * though it covers the requested maximum and headroom.
	 */
	@Test(timeout = 240000)
	public void unalignedLongestClipIsRejected() {
		int covered = (int) ((MAX_SECONDS + HEADROOM) * SAMPLE_RATE);
		int aligned = autoencoders.autoencoder().alignedAudioLength(covered);
		int unaligned = aligned + 1;
		int next = autoencoders.autoencoder().alignedAudioLength(unaligned);
		assertTrue("the fixture has an alignment step above one sample", next > unaligned);
		try {
			smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoders.autoencoder(), AttentionVariant.STANDARD, unaligned);
			throw new AssertionError("an unaligned longest clip must be rejected");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("maxSamples " + unaligned + " is not an aligned length"));
			assertTrue(e.getMessage(), e.getMessage().endsWith("use " + next));
		}
	}

	/**
	 * A positive maximum duration too short to span a whole sample is rejected at construction: it
	 * rounds to a zero sample count, which would otherwise compile a decoder over empty shapes.
	 */
	@Test(timeout = 240000)
	public void subSampleMaximumIsRejected() {
		double tooShort = 0.5 / SAMPLE_RATE;
		try {
			smallModel(tooShort);
			throw new AssertionError("a maximum duration shorter than one sample must be rejected");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage().contains(String.valueOf(tooShort)));
		}
	}

	/**
	 * A non-finite duration bypasses the {@code (0, maxSeconds]} comparison, since a {@code NaN}
	 * comparison against either bound evaluates to false; it must still be rejected, both at
	 * construction and at {@link StableAudio3#generate}.
	 */
	@Test(timeout = 240000)
	public void nonFiniteDurationIsRejected() {
		try {
			smallModel(Double.NaN);
			throw new AssertionError("a non-finite maximum duration must be rejected");
		} catch (IllegalArgumentException e) {
			// expected
		}

		StableAudio3 model = smallModel().setVerbose(false);
		try {
			model.generate(1, new long[]{5}, Double.NaN);
			throw new AssertionError("a non-finite duration must be rejected");
		} catch (IllegalArgumentException e) {
			// expected
		} finally {
			model.destroy();
		}
	}

	/**
	 * A non-finite sample rate is rejected at construction rather than propagated into
	 * {@link StableAudio3#seconds} conversions, where a {@code NaN} or infinite rate would
	 * silently produce an unusable sample count.
	 */
	@Test(timeout = 240000)
	public void nonFiniteSampleRateIsRejected() {
		try {
			smallModel(MAX_SECONDS, Double.NaN);
			throw new AssertionError("a non-finite sample rate must be rejected");
		} catch (IllegalArgumentException e) {
			// expected
		}
	}

	/**
	 * A non-finite guidance scale is rejected rather than propagated into
	 * {@link ClassifierFreeGuidance}, where {@code NaN != 1.0} would enable guidance and
	 * multiply the guided result by {@code NaN}.
	 */
	@Test(timeout = 240000)
	public void nonFiniteGuidanceScaleIsRejected() {
		StableAudio3 model = smallModel().setVerbose(false);
		try {
			model.setGuidance(Double.NaN, new long[]{11});
			throw new AssertionError("a non-finite guidance scale must be rejected");
		} catch (IllegalArgumentException e) {
			// expected
		} finally {
			model.destroy();
		}
	}

	/**
	 * Blending at strength zero runs no diffusion: two clips are encoded with the model's own
	 * autoencoder, their latents are composed by averaging, and the generated audio is the decoder's
	 * reconstruction of that composed latent, clamped and truncated to the requested duration. The
	 * composed latent the caller supplied is neither modified nor released by the generation.
	 */
	@Test(timeout = 240000)
	public void blendAtStrengthZeroDecodesTheStartLatent() {
		SAMEAutoEncoder autoencoder = autoencoders.autoencoder(autoencoders.weights(DECODER_GAIN));
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder).setSteps(2).setVerbose(false);
		try {
			PackedCollection start = composedLatent(model, autoencoder);
			double[] before = start.toArray();

			PackedCollection decoded = evalBlock(autoencoder.decoder(1, model.getLatentLength()), start);
			int samples = model.getAudioLength();

			try (PackedCollection audio = model.generateFrom(7, new long[]{5, 7, 9}, 0.15, 0.0, start).evaluate()) {
				assertEquals(SAMEAutoEncoderFixture.CHANNELS, audio.getShape().length(0));
				assertEquals(15, audio.getShape().length(1));

				for (int c = 0; c < SAMEAutoEncoderFixture.CHANNELS; c++) {
					for (int i = 0; i < 15; i++) {
						double expected = decoded.toDouble(c * samples + i);
						assertTrue("decoded sample " + i + " saturates the clamp: " + expected, Math.abs(expected) < 1.0);
						assertEquals("channel " + c + " sample " + i, expected, audio.toDouble(c * 15 + i), 1e-5);
					}
				}
			}

			Assert.assertArrayEquals(before, start.toArray(), 0.0);
		} finally {
			model.destroy();
		}
	}

	/**
	 * Blending at strength one starts from the top of the schedule, where the start latent is
	 * replaced entirely by noise, so it produces the same audio as plain text-to-audio generation
	 * from the same seed and prompt. An intermediate strength keeps part of the start latent and so
	 * differs from both.
	 */
	@Test(timeout = 240000)
	public void blendAtStrengthOneMatchesTextToAudio() {
		SAMEAutoEncoder autoencoder = autoencoders.autoencoder(autoencoders.weights(DECODER_GAIN));
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder).setSteps(2).setVerbose(false);
		long[] prompt = {5, 7, 9};
		try {
			PackedCollection start = composedLatent(model, autoencoder);

			try (PackedCollection plain = model.generate(11, prompt, 0.15).evaluate();
				 PackedCollection full = model.generateFrom(11, prompt, 0.15, 1.0, start).evaluate();
				 PackedCollection partial = model.generateFrom(11, prompt, 0.15, 0.5, start).evaluate()) {
				assertEquals(plain.getShape().getTotalSize(), full.getShape().getTotalSize());

				double partialDifference = 0.0;
				for (int i = 0; i < plain.getShape().getTotalSize(); i++) {
					assertTrue("sample " + i + " saturates the clamp: " + plain.toDouble(i), Math.abs(plain.toDouble(i)) < 1.0);
					assertEquals("sample " + i, plain.toDouble(i), full.toDouble(i), 1e-6);
					assertTrue("sample " + i + " is " + partial.toDouble(i), Double.isFinite(partial.toDouble(i)));
					partialDifference += Math.abs(partial.toDouble(i) - plain.toDouble(i));
				}

				assertTrue("an intermediate strength must keep part of the start latent", partialDifference > 1e-3);
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * A start latent of a length other than the one the model is compiled for is rejected rather
	 * than reshaped, and a missing one is rejected rather than treated as a request for noise.
	 */
	@Test(timeout = 240000)
	public void blendRejectsMismatchedStartLatent() {
		StableAudio3 model = smallModel().setSteps(2).setVerbose(false);
		try (PackedCollection shortLatent = new PackedCollection(
				shape(1, SAMEAutoEncoderFixture.LATENT, model.getLatentLength() - 1))) {
			try {
				model.generateFrom(7, new long[]{5}, 0.15, 0.5, shortLatent);
				throw new AssertionError("a start latent of the wrong length must be rejected");
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains("shape"));
			}

			try {
				model.generateFrom(7, new long[]{5}, 0.15, 0.5, null);
				throw new AssertionError("a missing start latent must be rejected");
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage().contains("generate"));
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * A strength outside {@code [0, 1]} — including a non-finite one, which would otherwise fall
	 * through both bounds and run as full strength — is rejected rather than clamped.
	 */
	@Test(timeout = 240000)
	public void blendRejectsStrengthOutsideUnitInterval() {
		StableAudio3 model = smallModel().setSteps(2).setVerbose(false);
		try (PackedCollection start = new PackedCollection(
				shape(1, SAMEAutoEncoderFixture.LATENT, model.getLatentLength()))) {
			for (double strength : new double[] {-0.1, 1.1, Double.NaN}) {
				try {
					model.generateFrom(7, new long[]{5}, 0.15, strength, start);
					throw new AssertionError("strength " + strength + " must be rejected");
				} catch (IllegalArgumentException expected) {
					assertTrue(expected.getMessage().contains("Strength"));
				}
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * The text blend entry point forwards to {@link StableAudio3#generateFrom(long, long[], double,
	 * double, PackedCollection)} with the tokenized prompt and the same seed, duration, strength and
	 * start latent, so an empty prompt — which tokenizes to no tokens and needs no tokenizer —
	 * produces the same audio either way. This pins the argument order: a text overload that swapped
	 * {@code seconds} and {@code strength} would diffuse from a different point of the schedule and
	 * truncate to a different length, so the two would differ.
	 */
	@Test(timeout = 240000)
	public void textBlendForwardsToTokenBlend() {
		SAMEAutoEncoder autoencoder = autoencoders.autoencoder(autoencoders.weights(DECODER_GAIN));
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder).setSteps(2).setVerbose(false);
		try {
			PackedCollection start = composedLatent(model, autoencoder);

			try (PackedCollection viaText = model.generateFromText(13, "", 0.15, 0.5, start).evaluate();
				 PackedCollection viaTokens = model.generateFrom(13, new long[0], 0.15, 0.5, start).evaluate()) {
				assertEquals(viaTokens.getShape().getTotalSize(), viaText.getShape().getTotalSize());
				for (int i = 0; i < viaTokens.getShape().getTotalSize(); i++) {
					assertEquals("sample " + i, viaTokens.toDouble(i), viaText.toDouble(i), 1e-6);
				}
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * The sampler the model shares across generations produces the latent a sampler created for
	 * a single generation would: after a generation at two steps and another after changing to
	 * three, the second clip equals the decoding of a latent sampled by a fresh ping-pong sampler of
	 * three steps over the same conditioning, clamped and truncated as the model does. A guided
	 * generation in between leaves no guidance behind on the shared sampler.
	 */
	@Test(timeout = 240000)
	public void sharedSamplerMatchesAFreshSampler() {
		SAMEAutoEncoder autoencoder = autoencoders.autoencoder(autoencoders.weights(DECODER_GAIN));
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder).setSteps(2).setVerbose(false);
		long[] prompt = {5, 7, 9};
		try {
			model.generate(3, prompt, 0.15).evaluate().destroy();
			model.setGuidance(3.0, new long[]{11});
			model.generate(3, prompt, 0.15).evaluate().destroy();
			model.setGuidance(1.0, null).setSteps(3);

			try (PackedCollection audio = model.generate(17, prompt, 0.15).evaluate()) {
				AudioAttentionConditioner.ConditionerOutput condition =
						model.getConditioner().runConditioners(prompt, 0.15);
				PackedCollection context = condition.getCrossAttentionInput().clone();
				PackedCollection global = condition.getGlobalCond().clone();
				PackedCollection latent = new DiffusionSampler(model.getDiffusionModel(),
						new PingPongSamplingStrategy(LogSNRShift.fixed(StableAudio3.LOG_SNR_START, StableAudio3.LOG_SNR_END)),
						3, model.getLatentShape()).setVerbose(false).sample(17, context, global);
				PackedCollection decoded = evalBlock(autoencoder.decoder(1, model.getLatentLength()), latent);
				int samples = model.getAudioLength();

				for (int c = 0; c < SAMEAutoEncoderFixture.CHANNELS; c++) {
					for (int i = 0; i < 15; i++) {
						double expected = Math.max(-1.0, Math.min(1.0, decoded.toDouble(c * samples + i)));
						assertEquals("channel " + c + " sample " + i, expected, audio.toDouble(c * 15 + i), 1e-6);
					}
				}

				context.destroy();
				global.destroy();
				latent.destroy();
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * The keep mask follows the released pipeline: over the audio samples it is zero in the
	 * generated region and past the duration, and each latent frame takes its first sample. At
	 * 100Hz with frames of four samples, regenerating {@code [0.05, 0.1)} of a 0.15 second clip
	 * zeroes samples 5 to 9 and from 15 on, so frames starting at samples 0, 4 and 12 are kept.
	 */
	@Test(timeout = 240000)
	public void keepMaskFollowsTheReleasedConvention() {
		StableAudio3 model = smallModel().setVerbose(false);
		try {
			Assert.assertArrayEquals(new double[] {1, 1, 0, 1, 0, 0, 0, 0},
					model.keepMask(0.15, 0.05, 0.1).evaluate().toArray(), 0.0);
		} finally {
			model.destroy();
		}
	}

	/**
	 * The transformer's local additive input for an inpainting holds the keep mask in its first
	 * channel and the source latent multiplied by the mask in the others, and it is zero again
	 * after the inpainting, so that plain generation keeps seeing the zeros it supplies.
	 */
	@Test(timeout = 240000)
	public void inpaintingConditionsTheTransformerOnMaskAndSource() {
		SAMEAutoEncoder autoencoder = autoencoders.autoencoder(autoencoders.weights(DECODER_GAIN));
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder).setSteps(2).setVerbose(false);
		try {
			PackedCollection source = composedLatent(model, autoencoder);
			double[] mask = model.keepMask(0.15, 0.05, 0.1).evaluate().toArray();
			double[] condition = model.localCondition(source, model.keepMask(0.15, 0.05, 0.1)).evaluate().toArray();
			int frames = model.getLatentLength();
			int latent = SAMEAutoEncoderFixture.LATENT;
			assertEquals((latent + 1) * frames, condition.length);

			for (int t = 0; t < frames; t++) {
				assertEquals("mask " + t, mask[t], condition[t], 0.0);
				for (int c = 0; c < latent; c++) {
					assertEquals("channel " + c + " frame " + t, source.toDouble(c * frames + t) * mask[t],
							condition[(c + 1) * frames + t], 1e-6);
				}
			}

			model.inpaint(5, new long[]{5, 7, 9}, 0.15, source, 0.05, 0.1).evaluate().destroy();
			assertEquals(0L, model.getDiffusionModel().getLocalAddCond().count(v -> v != 0.0));
		} finally {
			model.destroy();
		}
	}

	/**
	 * Inpainting keeps the source in the kept frames and generates the others: the kept frames of
	 * the sampled latent are exactly the source's and every generated frame differs from it.
	 * Changing which region is generated changes only the frames either mask generates; the frames
	 * both masks keep are the source's in both.
	 */
	@Test(timeout = 240000)
	public void inpaintingPreservesTheKeptFrames() {
		SAMEAutoEncoder autoencoder = autoencoders.autoencoder(autoencoders.weights(DECODER_GAIN));
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder).setSteps(2).setVerbose(false);
		long[] prompt = {5, 7, 9};
		try {
			PackedCollection source = composedLatent(model, autoencoder);
			double[] first = model.keepMask(0.15, 0.05, 0.1).evaluate().toArray();
			double[] second = model.keepMask(0.15, 0.1, 0.15).evaluate().toArray();

			try (PackedCollection a = model.sampleLatent(11, prompt, 0.15, 1.0, null, source, model.keepMask(0.15, 0.05, 0.1));
				 PackedCollection b = model.sampleLatent(11, prompt, 0.15, 1.0, null, source, model.keepMask(0.15, 0.1, 0.15))) {
				int frames = model.getLatentLength();
				double changed = 0.0;
				for (int c = 0; c < SAMEAutoEncoderFixture.LATENT; c++) {
					for (int t = 0; t < frames; t++) {
						int i = c * frames + t;
						assertFrame(first[t], source.toDouble(i), a.toDouble(i), "first mask, channel " + c + " frame " + t);
						assertFrame(second[t], source.toDouble(i), b.toDouble(i), "second mask, channel " + c + " frame " + t);
						if (first[t] == 1.0 && second[t] == 1.0) {
							assertEquals("frame " + t + " is kept by both masks", a.toDouble(i), b.toDouble(i), 0.0);
						} else {
							changed += Math.abs(a.toDouble(i) - b.toDouble(i));
						}
					}
				}

				assertTrue("frames that either mask generates must differ between the masks", changed > 1e-4);
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * The keep mask and the masked source reach the model: with the kept frames left to the model,
	 * as the released pipeline leaves them, an inpainting differs from plain generation with the
	 * same seed and prompt, and two inpaintings with different masks differ from each other.
	 */
	@Test(timeout = 240000)
	public void theMaskReachesTheModel() {
		SAMEAutoEncoder autoencoder = autoencoders.autoencoder(autoencoders.weights(DECODER_GAIN));
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder).setSteps(2).setVerbose(false)
				.setPreserveSource(false);
		long[] prompt = {5, 7, 9};
		try {
			PackedCollection source = composedLatent(model, autoencoder);
			try (PackedCollection plain = model.sampleLatent(11, prompt, 0.15, 1.0, null, null, null);
				 PackedCollection a = model.sampleLatent(11, prompt, 0.15, 1.0, null, source, model.keepMask(0.15, 0.05, 0.1));
				 PackedCollection b = model.sampleLatent(11, prompt, 0.15, 1.0, null, source, model.keepMask(0.15, 0.1, 0.15))) {
				assertTrue("an inpainting must differ from plain generation", difference(plain, a) > 1e-4);
				assertTrue("inpaintings with different masks must differ", difference(a, b) > 1e-4);
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * Continuation keeps the beginning of the source and generates the rest, and the decoded clip
	 * has the requested length, finite samples within the clamp.
	 */
	@Test(timeout = 240000)
	public void continuationGeneratesTheRequestedClip() {
		SAMEAutoEncoder autoencoder = autoencoders.autoencoder(autoencoders.weights(DECODER_GAIN));
		StableAudio3 model = smallModel(MAX_SECONDS, SAMPLE_RATE, autoencoder).setSteps(2).setVerbose(false);
		try (PackedCollection audio = model.continuation(3, new long[]{5, 7, 9}, 0.15,
				composedLatent(model, autoencoder), 0.08).evaluate()) {
			assertEquals(SAMEAutoEncoderFixture.CHANNELS, audio.getShape().length(0));
			assertEquals(15, audio.getShape().length(1));
			assertEquals(0L, audio.count(v -> !Double.isFinite(v) || Math.abs(v) > 1.0));
		} finally {
			model.destroy();
		}
	}

	/**
	 * Asserts that a frame of a preserved inpainting is the source's where it is kept and differs
	 * from it where it is generated.
	 *
	 * @param keep   the frame's keep mask value
	 * @param source the source value
	 * @param actual the inpainted value
	 * @param label  the label of the value
	 */
	private void assertFrame(double keep, double source, double actual, String label) {
		if (keep == 1.0) {
			assertEquals(label + " is kept", source, actual, 1e-6);
		} else {
			assertTrue(label + " is generated", Math.abs(source - actual) > 1e-6);
		}
	}

	/**
	 * The sum of the absolute differences of two collections of the same size.
	 *
	 * @param a the first collection
	 * @param b the second collection
	 * @return the total difference
	 */
	private double difference(PackedCollection a, PackedCollection b) {
		double total = 0.0;
		for (int i = 0; i < a.getShape().getTotalSize(); i++) {
			total += Math.abs(a.toDouble(i) - b.toDouble(i));
		}

		return total;
	}

	/**
	 * Encodes two synthetic clips of the model's compiled audio length with the given autoencoder
	 * and composes their latents by averaging, in the batched latent shape the model accepts.
	 *
	 * @param model       the model whose compiled lengths the clips are encoded for
	 * @param autoencoder the autoencoder the model was built with
	 * @return the composed latent, shape {@code [1, LATENT, latentLength]}
	 */
	private PackedCollection composedLatent(StableAudio3 model, SAMEAutoEncoder autoencoder) {
		int samples = model.getAudioLength();
		TraversalPolicy latentShape = shape(1, SAMEAutoEncoderFixture.LATENT, model.getLatentLength());
		TraversalPolicy audioShape = shape(1, SAMEAutoEncoderFixture.CHANNELS, samples);

		PackedCollection first = evalBlock(autoencoder.encoder(1, samples),
				new PackedCollection(audioShape).randnFill(new Random(31)));
		PackedCollection second = evalBlock(autoencoder.encoder(1, samples),
				new PackedCollection(audioShape).randnFill(new Random(37)));
		return cp(first.reshape(latentShape)).add(cp(second.reshape(latentShape))).multiply(0.5).evaluate();
	}

	/**
	 * The small pipeline compiled for clips of up to {@link #MAX_SECONDS}.
	 *
	 * @return the model
	 */
	private StableAudio3 smallModel() {
		return smallModel(MAX_SECONDS);
	}

	/**
	 * The small pipeline compiled for clips of up to the given duration at {@link #SAMPLE_RATE}.
	 *
	 * @param maxSeconds the longest duration the model is compiled for
	 * @return the model
	 */
	private StableAudio3 smallModel(double maxSeconds) {
		return smallModel(maxSeconds, SAMPLE_RATE);
	}

	/**
	 * The small pipeline: a two-layer prompt encoder of width 16, a duration embedder of the same
	 * width, a one-block transformer with adaptive layer-norm conditioning, two memory tokens, a
	 * local additive input and a padding mask, and the small autoencoder.
	 *
	 * @param maxSeconds the longest duration the model is compiled for
	 * @param sampleRate the audio sample rate the model is compiled for
	 * @return the model
	 */
	private StableAudio3 smallModel(double maxSeconds, double sampleRate) {
		return smallModel(maxSeconds, sampleRate, autoencoders.autoencoder());
	}

	/**
	 * The small pipeline over the given autoencoder, so a test can encode clips with the same
	 * weights the model decodes with.
	 *
	 * @param maxSeconds  the longest duration the model is compiled for
	 * @param sampleRate  the audio sample rate the model is compiled for
	 * @param autoencoder the autoencoder whose decoder the model compiles
	 * @return the model
	 */
	private StableAudio3 smallModel(double maxSeconds, double sampleRate, SAMEAutoEncoder autoencoder) {
		return smallModel(maxSeconds, sampleRate, autoencoder, AttentionVariant.STANDARD);
	}

	/**
	 * The small pipeline over the given autoencoder, with the transformer's attention of the given
	 * variant.
	 *
	 * @param maxSeconds  the longest duration the model is compiled for
	 * @param sampleRate  the audio sample rate the model is compiled for
	 * @param autoencoder the autoencoder whose decoder the model compiles
	 * @param variant     the attention variant of the transformer
	 * @return the model
	 */
	private StableAudio3 smallModel(double maxSeconds, double sampleRate, SAMEAutoEncoder autoencoder,
									AttentionVariant variant) {
		return smallModel(maxSeconds, sampleRate, autoencoder, variant, StableAudio3.MAX_SAMPLES);
	}

	/**
	 * The small pipeline over the given autoencoder, with the transformer's attention of the given
	 * variant, for models whose longest clip is {@code maxSamples} samples.
	 *
	 * @param maxSeconds  the longest duration the model is compiled for
	 * @param sampleRate  the audio sample rate the model is compiled for
	 * @param autoencoder the autoencoder whose decoder the model compiles
	 * @param variant     the attention variant of the transformer
	 * @param maxSamples  the longest clip the models produce, in samples
	 * @return the model
	 */
	private StableAudio3 smallModel(double maxSeconds, double sampleRate, SAMEAutoEncoder autoencoder,
									AttentionVariant variant, int maxSamples) {
		T5GemmaWeightFixture prompts = new T5GemmaWeightFixture();
		T5GemmaConfig encoderConfig = prompts.smallConfig(PROMPT_LENGTH);
		Random random = new Random(21);
		NumberConditioner duration = NumberConditioner.expo(0.0, 384.0, DIM, FOURIER, 0.5, 10000.0,
				prompts.random(random, DIM, FOURIER), prompts.random(random, DIM));
		StableAudio3Conditioner conditioner = new StableAudio3Conditioner(
				new T5GemmaEncoder(encoderConfig, new StateDictionary(prompts.weights(encoderConfig, 3))),
				prompts.random(random, DIM), duration);

		DiffusionTransformerConfig config = new DiffusionTransformerConfig(
				SAMEAutoEncoderFixture.LATENT, DIM, 1, 2, 1, DIM, DIM, "rf_denoiser", 1, PROMPT_LENGTH + 1)
				.withConditioningMode(ConditioningMode.ADALN)
				.withMemoryTokens(2)
				.withLocalAddCondDim(SAMEAutoEncoderFixture.LATENT + 1)
				.withTimestepEncoding(TimestepEncoding.EXPO)
				.withNormalization(NormalizationType.RMS)
				.withPaddingMask(true)
				.withAttentionVariant(variant);
		StateDictionary transformerWeights = new StateDictionary(new DiffusionTransformerWeightFixture().weights(config));

		return new StableAudio3(config, transformerWeights, conditioner, autoencoder,
				sampleRate, maxSeconds, HEADROOM, maxSamples);
	}
}
