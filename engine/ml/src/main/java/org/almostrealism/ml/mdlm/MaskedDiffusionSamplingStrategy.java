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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.ml.diffusion.SamplingStrategy;

import java.util.Random;
import java.util.stream.IntStream;

/**
 * The reverse process of a masked diffusion language model with the log-linear schedule, as the MDLM
 * reference samples it ({@code ddpm_cache} predictor with noise removal): a {@link SamplingStrategy}
 * for the {@link org.almostrealism.ml.diffusion.DiffusionSampler}, whose "latent" is a
 * {@code (batch, seqLen)} sequence of token ids and whose model output is the denoiser's logits.
 *
 * <p>The noise level {@code t} of a sequence is the probability that a position is masked. Sampling
 * starts from a sequence of mask tokens at {@code t = 1}. A step from {@code t} to {@code s < t}
 * turns the logits into the denoising distribution with the SUBS parameterization
 * ({@link #substitutionLogProbabilities}), and then, independently at every masked position, keeps the
 * mask with probability {@code s / t} or replaces it with a token drawn from that distribution; an
 * unmasked position never changes. The draw is the reference's Gumbel-max form: the scores
 * {@code q = p (t - s)} for every token and {@code q = s} for the mask token are divided by
 * {@code -log(u)} for one uniform {@code u} per score, and the largest wins. The last step, from the
 * smallest noise level to zero, is the reference's noise removal: every position still masked takes
 * its most probable token.</p>
 *
 * <p>Which positions unmask, and to what, is decided on the device: a step is one producer graph over
 * the current tokens, the logits and the uniform noise, ending in a per-position {@code argmax}. The
 * host only draws the uniform noise (one value per position and vocabulary entry, as the reference
 * draws it) and walks the schedule, which {@link org.almostrealism.ml.diffusion.DiffusionSampler} owns.</p>
 *
 * <p>The reference reuses the previous step's denoising distribution when a step changed no token
 * (its cache). With a denoiser that does not read the noise level, as the released checkpoint does
 * not, that distribution is the same whether it is reused or recomputed, so the sampler's plain
 * evaluation of every step gives the same tokens; the cache is an optimization not replicated here.</p>
 *
 * @see MaskedDiffusionLanguageModel
 */
public class MaskedDiffusionSamplingStrategy implements SamplingStrategy, LayerFeatures {
	/** Smallest noise level the reference schedule reaches before noise removal. */
	public static final double DEFAULT_EPSILON = 1e-5;

	/** The value the reference adds to a logit it removes ({@code neg_infinity}). */
	public static final double REMOVED_LOGIT = -1000000.0;

	/** The offset the reference adds inside and outside the logarithm of its Gumbel noise. */
	public static final double GUMBEL_OFFSET = 1e-10;

	/** Number of tokens, the mask token included, of the denoiser's configuration. */
	private final int vocabSize;

	/** Index of the mask token, of the denoiser's configuration. */
	private final int maskIndex;

	/** Smallest noise level of the schedule before noise removal. */
	private final double epsilon;

	/**
	 * Creates the strategy for a model of the given configuration, with the reference schedule.
	 *
	 * @param config the configuration of the denoiser
	 */
	public MaskedDiffusionSamplingStrategy(MaskedDiffusionConfig config) {
		this(config, DEFAULT_EPSILON);
	}

	/**
	 * Creates the strategy for a model of the given configuration. The vocabulary and the mask token
	 * are those of the configuration, which has already checked that the mask is a token.
	 *
	 * @param config  the configuration of the denoiser
	 * @param epsilon smallest noise level of the schedule before noise removal, in {@code (0, 1)}
	 * @throws IllegalArgumentException if {@code epsilon} is out of range
	 */
	public MaskedDiffusionSamplingStrategy(MaskedDiffusionConfig config, double epsilon) {
		if (!(epsilon > 0.0 && epsilon < 1.0)) {
			throw new IllegalArgumentException("epsilon must be in (0, 1), not " + epsilon);
		}

		this.vocabSize = config.vocabSize;
		this.maskIndex = config.maskIndex;
		this.epsilon = epsilon;
	}

	/**
	 * Returns the noise levels of a run of {@code numInferenceSteps} denoiser evaluations: the
	 * reference's {@code linspace(1, epsilon, numInferenceSteps)}, whose consecutive pairs are the
	 * {@code numInferenceSteps - 1} ancestral steps, followed by zero, the target of the final
	 * noise-removal step. The reference's {@code steps} setting is therefore
	 * {@code numInferenceSteps - 1}. The schedule is continuous in time, so {@code numSteps} is not read.
	 *
	 * @param numSteps          not read
	 * @param numInferenceSteps number of denoiser evaluations, at least two
	 * @return {@code numInferenceSteps + 1} noise levels from one down to zero
	 * @throws IllegalArgumentException if {@code numInferenceSteps} is less than two
	 */
	@Override
	public double[] getTimesteps(int numSteps, int numInferenceSteps) {
		if (numInferenceSteps < 2) {
			throw new IllegalArgumentException("A masked diffusion run needs at least one ancestral step and "
					+ "the noise removal, not " + numInferenceSteps + " evaluations");
		}

		double dt = (1.0 - epsilon) / (numInferenceSteps - 1);
		double[] timesteps = new double[numInferenceSteps + 1];
		for (int i = 0; i < numInferenceSteps; i++) {
			timesteps[i] = 1.0 - i * dt;
		}

		timesteps[numInferenceSteps - 1] = epsilon;
		timesteps[numInferenceSteps] = 0.0;
		return timesteps;
	}

	/**
	 * Returns the starting sequence: every position the mask token.
	 *
	 * @param shape  the shape of the token sequence, {@code (batch, seqLen)}
	 * @param random not read; the start is not random
	 * @return a producer of a sequence of mask tokens
	 */
	@Override
	public CollectionProducer sampleInitialNoise(int[] shape, Random random) {
		return constant(new TraversalPolicy(shape), maskIndex);
	}

	/**
	 * Draws the noise of one step: one uniform value in {@code [0, 1)} per position and vocabulary
	 * entry, as the reference draws it for its Gumbel-max sampling.
	 *
	 * <p>The draw is made on the host so that a seed reproduces the reference's draw exactly. It is
	 * {@code seqLen * vocabSize} values per sequence and step (about 51 million at the released
	 * {@code 1024 x 50258}), so at that size it can cost more than the denoiser; drawing on the device,
	 * or only at masked positions, is the planned remedy once that is measured.</p>
	 *
	 * @param shape  the shape of the token sequence, {@code (batch, seqLen)}
	 * @param random the source of the noise
	 * @return a producer of the noise, {@code (batch, seqLen, vocabSize)}
	 */
	@Override
	public CollectionProducer sampleNoise(int[] shape, Random random) {
		int[] noiseShape = IntStream.concat(IntStream.of(shape), IntStream.of(vocabSize)).toArray();
		return rand(new TraversalPolicy(noiseShape), random);
	}

	/**
	 * Masks a clean sequence to noise level {@code t}: each position becomes the mask token when its
	 * first uniform value of {@code noise} is below {@code t}, the reference's {@code q_xt}.
	 *
	 * @param cleanSample the token ids, {@code (batch, seqLen)}
	 * @param t           the probability that a position is masked, one value or one per position
	 * @param noise       noise drawn by {@link #sampleNoise}, {@code (batch, seqLen, vocabSize)}
	 * @return the masked sequence
	 */
	@Override
	public CollectionProducer addNoise(CollectionProducer cleanSample, CollectionProducer t, CollectionProducer noise) {
		TraversalPolicy tokens = shape(cleanSample);
		int batch = tokens.length(0);
		int seqLen = tokens.length(1);
		CollectionProducer uniform = noise.reshape(batch, seqLen, vocabSize)
				.subset(shape(batch, seqLen, 1), 0, 0, 0).reshape(batch, seqLen);
		return greaterThan(t, uniform, c(maskIndex), cleanSample.reshape(batch, seqLen));
	}

	/**
	 * One step of the reverse process from noise level {@code t} to {@code tPrev}. Every masked
	 * position keeps the mask with probability {@code tPrev / t} or takes a token drawn from the
	 * denoising distribution; where {@code tPrev} is zero, or with no noise, it takes the most
	 * probable token (the noise removal). Unmasked positions are copied.
	 *
	 * @param x           the token ids, {@code (batch, seqLen)}
	 * @param modelOutput the denoiser's logits, {@code (batch, seqLen, vocabSize)}
	 * @param t           the noise level of {@code x}, one value or one per position
	 * @param tPrev       the noise level of the result, in the shape of {@code t}
	 * @param noise       noise drawn by {@link #sampleNoise}, or null for the noise-removal step
	 * @return the token ids at {@code tPrev}, {@code (batch, seqLen)}
	 */
	@Override
	public CollectionProducer step(CollectionProducer x, CollectionProducer modelOutput,
								   CollectionProducer t, CollectionProducer tPrev, CollectionProducer noise) {
		TraversalPolicy shape = outputShape(shape(x), shape(modelOutput));
		int batch = shape.length(0);
		int seqLen = shape.length(1);

		CollectionProducer tokens = x.reshape(batch, seqLen);
		CollectionProducer probabilities = substitutionLogProbabilities(modelOutput.reshape(shape), tokens).exp();

		CollectionProducer scores;
		if (noise == null) {
			scores = probabilities;
		} else {
			CollectionProducer level = noiseLevels(shape, t);
			CollectionProducer target = noiseLevels(shape, tPrev);
			CollectionProducer maskColumn = maskColumn(shape);
			CollectionProducer transition = probabilities.multiply(level.subtract(target))
					.multiply(maskColumn.multiply(-1.0).add(1.0))
					.add(maskColumn.multiply(target));
			CollectionProducer gumbel = c(GUMBEL_OFFSET).subtract(log(noise.reshape(shape).add(GUMBEL_OFFSET)));
			scores = greaterThan(target, c(0.0), transition.divide(gumbel), probabilities);
		}

		CollectionProducer drawn = indexOfMax(scores.traverse(2)).reshape(batch, seqLen);
		return equals(tokens, c(maskIndex), drawn, tokens);
	}

	/**
	 * The clean sequence the logits imply: every masked position takes its most probable token, which
	 * is the noise removal, whatever the noise level.
	 */
	@Override
	public CollectionProducer cleanSample(CollectionProducer x, CollectionProducer modelOutput, CollectionProducer t) {
		return step(x, modelOutput, t, c(0.0), null);
	}

	/**
	 * The noise level of every entry of a {@code (batch, seqLen, vocabSize)} tensor.
	 *
	 * @param shape the tensor shape
	 * @param t     the noise level, one value for the whole tensor or one per position
	 * @return the noise levels, as a tensor of that shape
	 */
	private CollectionProducer noiseLevels(TraversalPolicy shape, CollectionProducer t) {
		int positions = shape.length(0) * shape.length(1);
		return broadcast(shape, 1, shape(t).getTotalSize() == 1 ? repeat(positions, t) : t);
	}

	/**
	 * The reference's SUBS parameterization of the denoiser: the log-probabilities of the clean token
	 * at every position. At a masked position they are the log-softmax of the logits with the mask
	 * token's logit lowered by {@link #REMOVED_LOGIT}, so the clean token is never the mask; at an
	 * unmasked position the clean token is the position's own token with certainty, zero for it and
	 * {@link #REMOVED_LOGIT} for every other entry.
	 *
	 * @param logits the denoiser's logits, {@code (batch, seqLen, vocabSize)}
	 * @param tokens the token ids the denoiser read, {@code (batch, seqLen)}
	 * @return the log-probabilities, {@code (batch, seqLen, vocabSize)}
	 */
	public CollectionProducer substitutionLogProbabilities(Producer<PackedCollection> logits,
														   Producer<PackedCollection> tokens) {
		TraversalPolicy shape = shape(logits);
		CollectionProducer masked = broadcast(shape, 1, equals(tokens, c(maskIndex)));
		CollectionProducer column = vocabularyIndex(shape);
		CollectionProducer own = equals(column, broadcast(shape, 1, tokens));

		CollectionProducer denoised = logSoftmax(c(logits).add(maskColumn(shape).multiply(REMOVED_LOGIT)));
		CollectionProducer carried = own.add(-1.0).multiply(-REMOVED_LOGIT);
		return denoised.multiply(masked).add(carried.multiply(masked.multiply(-1.0).add(1.0)));
	}

	/**
	 * The vocabulary index of every entry of a {@code (batch, seqLen, vocabSize)} tensor.
	 *
	 * @param shape the tensor shape
	 * @return the index along the last axis, as a tensor of that shape
	 */
	private CollectionProducer vocabularyIndex(TraversalPolicy shape) {
		return broadcast(shape, 2, integers(0, vocabSize).repeat(0, shape.length(0)));
	}

	/**
	 * One where an entry of a {@code (batch, seqLen, vocabSize)} tensor is the mask token, zero elsewhere.
	 *
	 * @param shape the tensor shape
	 * @return the indicator, as a tensor of that shape
	 */
	private CollectionProducer maskColumn(TraversalPolicy shape) {
		return equals(vocabularyIndex(shape), c(maskIndex));
	}

	/**
	 * Checks that the logits score this strategy's vocabulary at every position of the tokens.
	 *
	 * @param tokens the shape of the token ids
	 * @param logits the shape of the logits
	 * @return the shape of the logits, {@code (batch, seqLen, vocabSize)}
	 * @throws IllegalArgumentException if the shapes do not agree
	 */
	private TraversalPolicy outputShape(TraversalPolicy tokens, TraversalPolicy logits) {
		TraversalPolicy shape = shape(tokens.length(0), tokens.length(1), vocabSize);
		if (logits.getTotalSize() != shape.getTotalSize()) {
			throw new IllegalArgumentException("Logits " + logits + " do not score " + vocabSize
					+ " tokens at every position of " + tokens);
		}

		return shape;
	}
}
