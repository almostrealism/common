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

package org.almostrealism.optimize;

/**
 * Thrown when a fitness-evaluation cycle finishes with one or more genomes left
 * unscored because their evaluation failed. The genomes that did score are kept
 * and sorted into the population as usual; this exception reports how many of the
 * evaluated genomes could not be scored so a caller can tell the user.
 *
 * <p>The cycle is allowed to run to completion rather than aborting on the first
 * failure, so a single failing genome (for example one that exhausts device
 * memory) does not discard the work already done for the rest of the population.</p>
 *
 * @author Michael Murray
 */
public class PopulationEvaluationException extends RuntimeException {
	/** The number of genomes the cycle attempted to evaluate. */
	private final int evaluatedCount;

	/** The number of genomes whose evaluation failed. */
	private final int failedCount;

	/**
	 * Creates an exception reporting a partially failed evaluation cycle.
	 *
	 * @param evaluatedCount the number of genomes the cycle attempted to evaluate
	 * @param failedCount    the number of those genomes whose evaluation failed
	 * @param cause          the first failure encountered, or {@code null}
	 */
	public PopulationEvaluationException(int evaluatedCount, int failedCount, Throwable cause) {
		super(failedCount + " of " + evaluatedCount + " evaluations failed", cause);
		this.evaluatedCount = evaluatedCount;
		this.failedCount = failedCount;
	}

	/**
	 * Returns the number of genomes the cycle attempted to evaluate.
	 *
	 * @return the evaluated count
	 */
	public int getEvaluatedCount() { return evaluatedCount; }

	/**
	 * Returns the number of genomes whose evaluation failed.
	 *
	 * @return the failed count
	 */
	public int getFailedCount() { return failedCount; }
}
