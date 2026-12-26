/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.ml.mdlm;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.diffusion.DiffusionModel;
import org.almostrealism.ml.diffusion.DiffusionSampler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

/**
 * Tests of {@link MaskedDiffusionSamplingStrategy}, the MDLM reverse process, on a tiny vocabulary
 * with hand-constructed denoiser outputs. The device computation of each step is compared with a
 * host transcription, in this test, of the reference's {@code _ddpm_caching_update} and
 * {@code _sample_categorical}, so a step is shown to unmask exactly the positions, and to exactly the
 * tokens, the published rule selects.
 */
public class MaskedDiffusionSamplingStrategyTest extends TestSuiteBase {
	/** Vocabulary size, the mask token included. */
	private static final int VOCAB = 6;

	/** The mask token, the last entry as in the reference. */
	private static final int MASK = VOCAB - 1;

	/** Batch size of the sequences. */
	private static final int BATCH = 2;

	/** Positions per sequence. */
	private static final int SEQ_LEN = 8;

	/** Seed of the random inputs. */
	private static final long SEED = 7L;

	/** The strategy under test, with the reference schedule. */
	private final MaskedDiffusionSamplingStrategy strategy =
			new MaskedDiffusionSamplingStrategy(vocabularyConfig(VOCAB, MASK));

	/**
	 * The schedule is the reference's {@code linspace(1, eps, steps + 1)} followed by zero, the noise
	 * removal, and a run needs at least one ancestral step.
	 */
	@Test(timeout = 60000)
	public void scheduleMatchesReference() {
		double eps = MaskedDiffusionSamplingStrategy.DEFAULT_EPSILON;
		double[] ts = strategy.getTimesteps(0, 5);
		Assert.assertEquals(6, ts.length);
		for (int i = 0; i < 5; i++) {
			Assert.assertEquals(1.0 - i * (1.0 - eps) / 4, ts[i], 1e-12);
		}

		Assert.assertEquals(eps, ts[4], 0.0);
		Assert.assertEquals(0.0, ts[5], 0.0);

		try {
			strategy.getTimesteps(0, 1);
			Assert.fail("A run without an ancestral step must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}

	/**
	 * The smallest noise level must lie strictly between zero and one, and a valid one ends the
	 * ancestral schedule before the noise removal.
	 */
	@Test(timeout = 60000)
	public void epsilonMustBeInUnitInterval() {
		for (double eps : new double[] { 0.0, 1.0, -0.1, 1.5, Double.NaN }) {
			try {
				new MaskedDiffusionSamplingStrategy(vocabularyConfig(VOCAB, MASK), eps);
				Assert.fail("epsilon " + eps + " must be rejected");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("epsilon"));
			}
		}

		double[] ts = new MaskedDiffusionSamplingStrategy(vocabularyConfig(VOCAB, MASK), 0.25).getTimesteps(0, 3);
		Assert.assertArrayEquals(new double[] { 1.0, 0.625, 0.25, 0.0 }, ts, 1e-12);
	}

	/**
	 * The uniform noise of a categorical draw is taken from the {@link Random} when its producer is
	 * created, so creating it without evaluating advances the random state exactly as creating and
	 * evaluating it does. {@link DiffusionSampler} skips earlier steps' noise this way.
	 */
	@Test(timeout = 60000)
	public void creatingNoiseProducerAdvancesRandom() {
		int[] shape = { BATCH, SEQ_LEN };

		Random created = new Random(SEED);
		strategy.sampleNoise(shape, created).destroy();

		Random evaluated = new Random(SEED);
		strategy.sampleNoise(shape, evaluated).evaluate().destroy();

		long untouched = new Random(SEED).nextLong();
		long afterCreate = created.nextLong();
		Assert.assertEquals(evaluated.nextLong(), afterCreate);
		Assert.assertNotEquals("Creating the noise producer must advance the random state", untouched, afterCreate);
	}

	/**
	 * The SUBS parameterization: at a masked position, the log-softmax of the logits with the mask
	 * entry removed; at an unmasked position, zero for its own token and the removed-logit value for
	 * every other entry.
	 */
	@Test(timeout = 60000)
	public void substitutionMatchesReference() {
		Random random = new Random(SEED);
		PackedCollection tokens = randomTokens(random, 0.5);
		PackedCollection logits = randomLogits(random);

		double[] actual = strategy.substitutionLogProbabilities(cp(logits), cp(tokens)).evaluate().toArray();
		double[] expected = referenceSubstitution(tokens.toArray(), logits.toArray());

		for (int i = 0; i < expected.length; i++) {
			double tolerance = 1e-4 * Math.max(1.0, Math.abs(expected[i]));
			Assert.assertEquals("entry " + i, expected[i], actual[i], tolerance);
		}
	}

	/**
	 * With a hand-constructed denoiser output and hand-constructed uniform noise, a step unmasks the
	 * positions whose Gumbel draw favours a token, leaves masked the position whose draw favours the
	 * mask, and does not touch the unmasked position.
	 */
	@Test(timeout = 60000)
	public void stepUnmasksHandConstructedSelection() {
		int vocab = 4;
		MaskedDiffusionSamplingStrategy small = new MaskedDiffusionSamplingStrategy(vocabularyConfig(vocab, 3), 1e-5);
		PackedCollection tokens = pack(3, 1, 3, 3).reshape(shape(1, 4));
		PackedCollection logits = new PackedCollection(shape(1, 4, vocab));
		PackedCollection noise = pack(
				0.5, 0.5, 0.999, 0.5,
				0.5, 0.5, 0.5, 0.5,
				0.5, 0.5, 0.5, 0.999,
				0.999, 0.5, 0.5, 0.5).reshape(shape(1, 4, 4));

		double[] next = small.step(cp(tokens), cp(logits), c(1.0), c(0.5), cp(noise)).evaluate().toArray();
		Assert.assertArrayEquals(new double[] { 2, 1, 3, 0 }, next, 0.0);
	}

	/**
	 * On random logits, random noise and a partly masked sequence, every step of a schedule chooses
	 * the same token at every position as the host transcription of the published rule.
	 */
	@Test(timeout = 120000)
	public void stepMatchesReferenceRule() {
		Random random = new Random(SEED);
		double[] ts = strategy.getTimesteps(0, 4);
		for (int s = 0; s < ts.length - 1; s++) {
			PackedCollection tokens = randomTokens(random, 0.6);
			PackedCollection logits = randomLogits(random);
			PackedCollection noise = ts[s + 1] > 0 ? strategy.sampleNoise(new int[] { BATCH, SEQ_LEN }, random).evaluate() : null;

			double[] actual = strategy.step(cp(tokens), cp(logits), c(ts[s]), c(ts[s + 1]),
					noise == null ? null : cp(noise)).evaluate().toArray();
			double[] expected = referenceStep(tokens.toArray(), logits.toArray(), ts[s], ts[s + 1],
					noise == null ? null : noise.toArray());
			Assert.assertArrayEquals("step from t=" + ts[s], expected, actual, 0.0);
		}
	}

	/**
	 * A sequence with no mask token is a fixed point of every step, whatever the denoiser says and
	 * whatever the noise, including the noise-removal step.
	 */
	@Test(timeout = 60000)
	public void unmaskedSequenceIsFixedPoint() {
		Random random = new Random(SEED);
		PackedCollection sequence = randomTokens(random, 0.0);
		double[] tokens = sequence.toArray();
		PackedCollection logits = randomLogits(random);

		PackedCollection noise = strategy.sampleNoise(new int[] { BATCH, SEQ_LEN }, random).evaluate();
		Assert.assertArrayEquals(tokens, strategy.step(cp(sequence), cp(logits),
				c(0.7), c(0.3), cp(noise)).evaluate().toArray(), 0.0);
		Assert.assertArrayEquals(tokens, strategy.step(cp(sequence), cp(logits),
				c(1e-5), c(0.0), null).evaluate().toArray(), 0.0);
	}

	/**
	 * The noise-removal step gives every masked position its most probable token, never the mask,
	 * even where the mask token has the largest logit.
	 */
	@Test(timeout = 60000)
	public void noiseRemovalTakesMostProbableToken() {
		Random random = new Random(SEED);
		PackedCollection tokens = randomTokens(random, 1.0);
		PackedCollection maskFavoured = cp(randomLogits(random)).add(
				cp(pack(0, 0, 0, 0, 0, 100)).repeat(BATCH * SEQ_LEN).reshape(BATCH, SEQ_LEN, VOCAB))
				.evaluate();
		double[] logits = maskFavoured.toArray();

		double[] next = strategy.step(cp(tokens), cp(maskFavoured), c(1e-5), c(0.0), null).evaluate().toArray();
		for (int p = 0; p < BATCH * SEQ_LEN; p++) {
			int best = 0;
			for (int v = 1; v < MASK; v++) {
				if (logits[p * VOCAB + v] > logits[p * VOCAB + best]) best = v;
			}

			Assert.assertEquals("position " + p, best, next[p], 0.0);
		}
	}

	/**
	 * Forward noising masks exactly the positions whose first uniform value is below the noise level.
	 */
	@Test(timeout = 60000)
	public void addNoiseMasksBelowNoiseLevel() {
		Random random = new Random(SEED);
		PackedCollection sequence = randomTokens(random, 0.0);
		double[] tokens = sequence.toArray();
		PackedCollection noise = strategy.sampleNoise(new int[] { BATCH, SEQ_LEN }, random).evaluate();
		double[] u = noise.toArray();

		double[] masked = strategy.addNoise(cp(sequence), cp(PackedCollection.of(0.5)), cp(noise)).evaluate().toArray();
		for (int p = 0; p < BATCH * SEQ_LEN; p++) {
			Assert.assertEquals("position " + p, u[p * VOCAB] < 0.5 ? MASK : tokens[p], masked[p], 0.0);
		}
	}

	/**
	 * Through the {@link DiffusionSampler}, a run from the all-mask sequence leaves no mask, the same
	 * seed reproduces the same sequence, another seed gives another, and a run started from a prompt
	 * keeps the prompt's tokens.
	 */
	@Test(timeout = 120000)
	public void samplerIsReproducibleAndKeepsPrompt() {
		TraversalPolicy tokens = shape(BATCH, SEQ_LEN);
		PackedCollection logits = randomLogits(new Random(SEED));
		DiffusionSampler sampler = new DiffusionSampler(new FixedLogits(logits), strategy, 0, tokens)
				.setNumInferenceSteps(6)
				.setVerbose(false);

		double[] first = sampler.sample(11L, null, null).toArray();
		double[] again = sampler.sample(11L, null, null).toArray();
		double[] other = sampler.sample(12L, null, null).toArray();

		Assert.assertArrayEquals(first, again, 0.0);
		Assert.assertFalse("different seeds should give different sequences",
				Arrays.equals(first, other));
		for (double token : first) {
			Assert.assertTrue("token " + token, token >= 0 && token < MASK);
		}

		PackedCollection prompt = pack(3, 0, 5, 5, 5, 5, 5, 5, 4, 5, 5, 5, 5, 5, 5, 5).reshape(tokens);
		double[] completed = sampler.sample(prompt, 11L, null, null).toArray();
		Assert.assertEquals(3, completed[0], 0.0);
		Assert.assertEquals(0, completed[1], 0.0);
		Assert.assertEquals(4, completed[SEQ_LEN], 0.0);
		for (double token : completed) {
			Assert.assertTrue("token " + token, token >= 0 && token < MASK);
		}
	}

	/**
	 * Through {@link DiffusionSampler#sampleFrom}, a clean sequence is partly re-masked by
	 * {@link MaskedDiffusionSamplingStrategy#addNoise} and denoised from the middle of the schedule,
	 * the skipped steps discarding the vocabulary-sized uniform draws they would have made: the same
	 * seed reproduces the same sequence, no mask remains, and every position the re-masking left alone
	 * keeps its token.
	 */
	@Test(timeout = 120000)
	public void samplerSampleFromRemasksAndCompletes() {
		TraversalPolicy tokens = shape(BATCH, SEQ_LEN);
		Random random = new Random(SEED);
		PackedCollection logits = randomLogits(random);
		PackedCollection clean = randomTokens(random, 0.0);
		double[] original = clean.toArray();
		DiffusionSampler sampler = new DiffusionSampler(new FixedLogits(logits), strategy, 0, tokens)
				.setNumInferenceSteps(6)
				.setVerbose(false);

		double[] first = sampler.sampleFrom(clean, 0.5, 11L, null, null).toArray();
		double[] again = sampler.sampleFrom(clean, 0.5, 11L, null, null).toArray();
		Assert.assertArrayEquals(first, again, 0.0);

		double[] uniforms = strategy.sampleNoise(new int[] { BATCH, SEQ_LEN }, new Random(11L)).evaluate().toArray();
		double startT = strategy.getTimesteps(0, 6)[3];
		for (int p = 0; p < BATCH * SEQ_LEN; p++) {
			Assert.assertTrue("token " + first[p], first[p] >= 0 && first[p] < MASK);
			if (uniforms[p * VOCAB] >= startT) {
				Assert.assertEquals("unmasked position " + p, original[p], first[p], 0.0);
			}
		}
	}

	/**
	 * Through {@link DiffusionSampler#sampleChunked}, one chunk following the strategy's schedule
	 * gives the same sequence as the scalar run, although its last step is given noise: a position
	 * whose noise level becomes zero takes its most probable token regardless.
	 */
	@Test(timeout = 120000)
	public void singleChunkMatchesScalarSchedule() {
		PackedCollection logits = randomLogits(new Random(SEED));
		DiffusionSampler sampler = new DiffusionSampler(new FixedLogits(logits),
				new MaskedDiffusionSamplingStrategy(vocabularyConfig(VOCAB, MASK), 0.25), 0, shape(BATCH, SEQ_LEN))
				.setNumInferenceSteps(3)
				.setVerbose(false);
		PackedCollection times = pack(1.0, 0.625, 0.25, 0.0).reshape(shape(4, 1));

		double[] expected = sampler.sample(11L, null, null).toArray();
		double[] actual = sampler.sampleChunked(11L, times, null, null).toArray();
		Assert.assertArrayEquals(expected, actual, 0.0);
	}

	/**
	 * A configuration of the smallest denoiser over the given vocabulary, which is all a strategy
	 * reads of it.
	 *
	 * @param vocab     number of tokens, the mask token included
	 * @param maskIndex index of the mask token
	 * @return the configuration
	 */
	private static MaskedDiffusionConfig vocabularyConfig(int vocab, int maskIndex) {
		return new MaskedDiffusionConfig(vocab, maskIndex, SEQ_LEN, 2, 1, 1, 2, BATCH, false);
	}

	/**
	 * Random token ids, each the mask token with the given probability, drawn on the device from
	 * uniform values of the given source.
	 *
	 * @param random      the source
	 * @param maskedShare the probability of the mask token
	 * @return {@code (BATCH, SEQ_LEN)} token ids
	 */
	private PackedCollection randomTokens(Random random, double maskedShare) {
		PackedCollection token = new PackedCollection(shape(BATCH, SEQ_LEN)).randFill(random);
		PackedCollection masked = new PackedCollection(shape(BATCH, SEQ_LEN)).randFill(random);
		return greaterThan(c(maskedShare), cp(masked), c(MASK), floor(cp(token).multiply(MASK))).evaluate();
	}

	/**
	 * Random logits of a spread that makes the denoising distribution far from uniform.
	 *
	 * @param random the source
	 * @return {@code (BATCH, SEQ_LEN, VOCAB)} logits
	 */
	private PackedCollection randomLogits(Random random) {
		return cp(new PackedCollection(shape(BATCH, SEQ_LEN, VOCAB)).randnFill(random)).multiply(3.0).evaluate();
	}

	/**
	 * Host transcription of the reference's {@code _subs_parameterization}.
	 *
	 * @param tokens the token ids
	 * @param logits the logits
	 * @return the log-probabilities
	 */
	private static double[] referenceSubstitution(double[] tokens, double[] logits) {
		double removed = MaskedDiffusionSamplingStrategy.REMOVED_LOGIT;
		double[] out = new double[logits.length];
		for (int p = 0; p < tokens.length; p++) {
			int base = p * VOCAB;
			if (tokens[p] != MASK) {
				for (int v = 0; v < VOCAB; v++) out[base + v] = v == tokens[p] ? 0.0 : removed;
				continue;
			}

			double max = Double.NEGATIVE_INFINITY;
			double[] row = new double[VOCAB];
			for (int v = 0; v < VOCAB; v++) {
				row[v] = logits[base + v] + (v == MASK ? removed : 0.0);
				max = Math.max(max, row[v]);
			}

			double sum = 0.0;
			for (int v = 0; v < VOCAB; v++) sum += Math.exp(row[v] - max);
			for (int v = 0; v < VOCAB; v++) out[base + v] = row[v] - max - Math.log(sum);
		}

		return out;
	}

	/**
	 * Host transcription of the reference's {@code _ddpm_caching_update} with
	 * {@code _sample_categorical}, and of the noise removal when {@code noise} is null.
	 *
	 * @param tokens the token ids at {@code t}
	 * @param logits the logits
	 * @param t      the noise level of the tokens
	 * @param s      the noise level of the result
	 * @param noise  the uniform values, or null for the noise removal
	 * @return the token ids at {@code s}
	 */
	private static double[] referenceStep(double[] tokens, double[] logits, double t, double s, double[] noise) {
		double[] logProbs = referenceSubstitution(tokens, logits);
		double offset = MaskedDiffusionSamplingStrategy.GUMBEL_OFFSET;
		double[] next = new double[tokens.length];
		for (int p = 0; p < tokens.length; p++) {
			if (tokens[p] != MASK) {
				next[p] = tokens[p];
				continue;
			}

			int best = 0;
			double bestScore = Double.NEGATIVE_INFINITY;
			for (int v = 0; v < VOCAB; v++) {
				int i = p * VOCAB + v;
				double score = Math.exp(logProbs[i]);
				if (noise != null) {
					double q = v == MASK ? s : score * (t - s);
					score = q / (offset - Math.log(noise[i] + offset));
				}

				if (score > bestScore) {
					bestScore = score;
					best = v;
				}
			}

			next[p] = best;
		}

		return next;
	}

	/**
	 * A denoiser stand-in that returns the same logits for every input, as a model-owned buffer.
	 */
	private static final class FixedLogits implements DiffusionModel {
		/** The logits returned for every input. */
		private final PackedCollection logits;

		/**
		 * Creates the stand-in.
		 *
		 * @param logits the logits to return
		 */
		FixedLogits(PackedCollection logits) {
			this.logits = logits;
		}

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										PackedCollection crossAttnCond, PackedCollection globalCond) {
			return logits;
		}

		@Override
		public void destroy() {
			logits.destroy();
		}
	}
}
