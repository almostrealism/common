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

package org.almostrealism.optimize.test;

import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.time.Duration;
import java.util.List;

/**
 * Tests for {@link TrainingResult#isFinite()}, which reports whether a training
 * run produced a usable loss record.
 */
public class TrainingResultTest extends TestSuiteBase {

	/**
	 * Creates a result with the given loss histories and placeholder metrics.
	 */
	private static TrainingResult result(List<Double> train, List<Double> validation) {
		return new TrainingResult(train, validation, train.size(), 0,
				Double.MAX_VALUE, Duration.ZERO, false);
	}

	/** Finite training losses with no validation set are a usable record. */
	@Test(timeout = 10000)
	public void finiteTrainingLosses() {
		Assert.assertTrue(result(List.of(1.5, 0.7, 0.4), List.of()).isFinite());
	}

	/** A run that completed no epoch has no loss record at all. */
	@Test(timeout = 10000)
	public void noEpochsIsNotFinite() {
		Assert.assertFalse(result(List.of(), List.of()).isFinite());
	}

	/** A NaN or infinite training loss marks a diverged run. */
	@Test(timeout = 10000)
	public void divergedTrainingLossIsNotFinite() {
		Assert.assertFalse(result(List.of(1.0, Double.NaN), List.of()).isFinite());
		Assert.assertFalse(result(List.of(Double.POSITIVE_INFINITY), List.of()).isFinite());
	}

	/** A non-finite validation loss also marks the record unusable. */
	@Test(timeout = 10000)
	public void divergedValidationLossIsNotFinite() {
		Assert.assertFalse(result(List.of(1.0, 0.5), List.of(0.9, Double.NaN)).isFinite());
		Assert.assertTrue(result(List.of(1.0, 0.5), List.of(0.9, 0.6)).isFinite());
	}
}
