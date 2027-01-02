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

package org.almostrealism.ml.qwen3;

import org.almostrealism.optimize.TrainingResult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The figures {@link InstructionTuning#score} reports for a set of held-out instruction
 * examples, with the decoder as it stands (its adapters, trained or not, applied).
 *
 * @param examples                  the number of examples evaluated
 * @param verdictAccuracy           the fraction of examples whose verdict, the first token of the
 *                                  answer, is the token the decoder ranks highest at the position
 *                                  that predicts it, given the clips and the question
 * @param majorityVerdictAccuracy   the trivial baseline: the fraction of examples whose verdict is
 *                                  the verdict most common among the training examples, which a
 *                                  model that ignores the clips and the question scores by giving it
 *                                  every time
 * @param meanNegativeLogLikelihood the mean over the examples of each answer's mean negative log
 *                                  likelihood per token, in nats, the end of the message included
 */
public record InstructionEvaluation(int examples, double verdictAccuracy, double majorityVerdictAccuracy,
									double meanNegativeLogLikelihood) {

	/** The name, after the prefix, of the {@link #examples()} metric. */
	public static final String EXAMPLES = "examples";

	/** The name, after the prefix, of the {@link #verdictAccuracy()} metric. */
	public static final String VERDICT_ACCURACY = "verdict_accuracy";

	/** The name, after the prefix, of the {@link #majorityVerdictAccuracy()} metric. */
	public static final String MAJORITY_VERDICT_ACCURACY = "majority_verdict_accuracy";

	/** The name, after the prefix, of the {@link #meanNegativeLogLikelihood()} metric. */
	public static final String MEAN_NLL = "mean_nll";

	/** The name, after the prefix, of the {@link #perplexity()} metric. */
	public static final String PERPLEXITY = "perplexity";

	/** The prefix of the held-out figures before tuning, in the metrics of {@link #comparison}. */
	public static final String BEFORE_PREFIX = "held_out_before_";

	/** The prefix of the held-out figures after tuning, in the metrics of {@link #comparison}. */
	public static final String AFTER_PREFIX = "held_out_";

	/** The name of the last training loss, in the metrics of {@link #comparison}. */
	public static final String FINAL_TRAIN_LOSS = "final_train_loss";

	/**
	 * Returns the perplexity of the answers: the exponential of
	 * {@link #meanNegativeLogLikelihood()}.
	 *
	 * @return the perplexity per answer token
	 */
	public double perplexity() {
		return Math.exp(meanNegativeLogLikelihood);
	}

	/**
	 * Returns whether every figure is finite, the {@link #perplexity()} among them, which overflows
	 * for a mean negative log likelihood that is itself finite but very large.
	 *
	 * @return {@code true} if every metric {@link #toMetrics} gives is finite
	 */
	public boolean isFinite() {
		return toMetrics("").values().stream().allMatch(Double::isFinite);
	}

	/**
	 * Returns the figures as named metrics, such as a {@link org.almostrealism.ml.ModelBundle}
	 * records, each name beginning with a prefix.
	 *
	 * @param prefix the prefix of every name, such as {@link #AFTER_PREFIX}
	 * @return the metrics, in a stable order
	 */
	public Map<String, Double> toMetrics(String prefix) {
		Map<String, Double> metrics = new LinkedHashMap<>();
		metrics.put(prefix + EXAMPLES, (double) examples);
		metrics.put(prefix + VERDICT_ACCURACY, verdictAccuracy);
		metrics.put(prefix + MAJORITY_VERDICT_ACCURACY, majorityVerdictAccuracy);
		metrics.put(prefix + MEAN_NLL, meanNegativeLogLikelihood);
		metrics.put(prefix + PERPLEXITY, perplexity());
		return metrics;
	}

	/**
	 * Reads figures written by {@link #toMetrics} with the same prefix.
	 *
	 * @param metrics the metrics
	 * @param prefix  the prefix of every name
	 * @return the figures, or empty when the metrics do not hold them all
	 */
	public static Optional<InstructionEvaluation> fromMetrics(Map<String, Double> metrics, String prefix) {
		Double examples = metrics.get(prefix + EXAMPLES);
		Double verdictAccuracy = metrics.get(prefix + VERDICT_ACCURACY);
		Double majorityVerdictAccuracy = metrics.get(prefix + MAJORITY_VERDICT_ACCURACY);
		Double meanNegativeLogLikelihood = metrics.get(prefix + MEAN_NLL);
		if (examples == null || verdictAccuracy == null || majorityVerdictAccuracy == null
				|| meanNegativeLogLikelihood == null) {
			return Optional.empty();
		}

		return Optional.of(new InstructionEvaluation((int) Math.round(examples), verdictAccuracy,
				majorityVerdictAccuracy, meanNegativeLogLikelihood));
	}

	/**
	 * Returns the metrics an adapter records of its tuning: the held-out figures before it
	 * ({@link #BEFORE_PREFIX}) and after it ({@link #AFTER_PREFIX}), and the
	 * {@link TrainingResult#getFinalTrainLoss() last training loss} ({@link #FINAL_TRAIN_LOSS}). A
	 * tuning that diverged has none: its adapters are not to be kept, so a program that records the
	 * metrics as it saves them never saves such adapters. The training diverged when its result is
	 * not {@link TrainingResult#isFinite() finite} in every epoch or
	 * {@link TrainingResult#isDiverged() stopped as divergent}; the figures after it diverged when
	 * any of them is not {@link #isFinite() finite}.
	 *
	 * @param before   the held-out figures before tuning
	 * @param after    the held-out figures after tuning
	 * @param training the report of the training between them
	 * @return the metrics, in a stable order
	 * @throws IllegalArgumentException if the training or the held-out figures after it diverged
	 */
	public static Map<String, Double> comparison(InstructionEvaluation before, InstructionEvaluation after,
												 TrainingResult training) {
		if (!training.isFinite() || training.isDiverged() || !after.isFinite()) {
			throw new IllegalArgumentException("The tuning diverged: the training is " + training
					+ " and the held-out figures after it are " + after);
		}

		Map<String, Double> metrics = new LinkedHashMap<>(before.toMetrics(BEFORE_PREFIX));
		metrics.putAll(after.toMetrics(AFTER_PREFIX));
		metrics.put(FINAL_TRAIN_LOSS, training.getFinalTrainLoss());
		return metrics;
	}
}
