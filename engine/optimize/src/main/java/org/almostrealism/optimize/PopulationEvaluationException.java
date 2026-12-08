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
 * Reports that one or more genome evaluations failed during a single
 * {@link PopulationOptimizer#iterate() cycle}, so that a failed cycle is visible
 * to its caller rather than ending quietly.
 *
 * <p>A cycle evaluates every genome of its population, disabling each as it
 * finishes whether it succeeded or failed, so one genome's failure never leaves
 * a genome active nor stops the genomes after it from being evaluated. When any
 * genome fails the cycle still reports the failure by throwing this exception
 * once every genome has been attempted, carrying the number that failed, the
 * number evaluated, and the {@link #getCause() first failure} as its cause — so
 * the caller learns both how much of the cycle failed and why, instead of seeing
 * the cycle finish with some networks silently unscored.</p>
 */
public class PopulationEvaluationException extends RuntimeException {
	/** The number of genome evaluations that failed in the cycle. */
	private final int failedCount;

	/** The number of genomes the cycle evaluated in all. */
	private final int evaluatedCount;

	/**
	 * Creates an exception describing how many of a cycle's genome evaluations failed.
	 *
	 * @param failedCount    the number of genome evaluations that failed
	 * @param evaluatedCount the number of genomes the cycle evaluated in all
	 * @param firstCause     the first failure encountered, kept as the cause
	 */
	public PopulationEvaluationException(int failedCount, int evaluatedCount, Throwable firstCause) {
		super(failedCount + " of " + evaluatedCount + " genome evaluation(s) failed" +
				(firstCause == null ? "" : "; first failure: " + firstCause), firstCause);
		this.failedCount = failedCount;
		this.evaluatedCount = evaluatedCount;
	}

	/**
	 * Returns the number of genome evaluations that failed in the cycle.
	 *
	 * @return the failed count
	 */
	public int getFailedCount() { return failedCount; }

	/**
	 * Returns the number of genomes the cycle evaluated in all.
	 *
	 * @return the evaluated count
	 */
	public int getEvaluatedCount() { return evaluatedCount; }
}
