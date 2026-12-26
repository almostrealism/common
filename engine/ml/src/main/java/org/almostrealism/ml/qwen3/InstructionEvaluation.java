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

import java.util.LinkedHashMap;
import java.util.Map;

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
	 * Returns the figures as named metrics, such as a {@link org.almostrealism.ml.ModelBundle}
	 * records, each name beginning with a prefix.
	 *
	 * @param prefix the prefix of every name, such as {@code held_out_}
	 * @return the metrics, in a stable order
	 */
	public Map<String, Double> toMetrics(String prefix) {
		Map<String, Double> metrics = new LinkedHashMap<>();
		metrics.put(prefix + "examples", (double) examples);
		metrics.put(prefix + "verdict_accuracy", verdictAccuracy);
		metrics.put(prefix + "majority_verdict_accuracy", majorityVerdictAccuracy);
		metrics.put(prefix + "mean_nll", meanNegativeLogLikelihood);
		metrics.put(prefix + "perplexity", perplexity());
		return metrics;
	}
}
