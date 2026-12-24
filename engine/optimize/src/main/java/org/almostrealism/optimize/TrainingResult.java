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

import java.time.Duration;
import java.util.Collections;
import java.util.List;

/**
 * Result of a training run containing loss history and metrics.
 *
 * <p>This class provides access to training statistics, validation metrics,
 * and convergence information after a training session completes.</p>
 *
 * @see ModelOptimizer
 * @author Michael Murray
 */
public class TrainingResult {

	/** Training loss value recorded at the end of each epoch. */
	private final List<Double> trainLossHistory;

	/** Validation loss value recorded at the end of each epoch; empty when no validation set was used. */
	private final List<Double> validationLossHistory;

	/** Total number of training steps (batches) processed across all epochs. */
	private final int totalSteps;

	/** Index of the epoch that achieved the lowest validation loss. */
	private final int bestEpoch;

	/** The lowest validation loss achieved during training. */
	private final double bestValidationLoss;

	/** Wall-clock duration of the entire training run. */
	private final Duration trainingTime;

	/** Whether training was halted early by the early-stopping criterion. */
	private final boolean earlyStopped;

	/** Whether training was halted because the loss diverged, which is an early stop. */
	private final boolean diverged;

	/**
	 * Creates a training result for a run that did not diverge.
	 *
	 * @param trainLossHistory Training loss per epoch
	 * @param validationLossHistory Validation loss per epoch (may be empty)
	 * @param totalSteps Total number of training steps
	 * @param bestEpoch Epoch with best validation loss
	 * @param bestValidationLoss Best validation loss achieved
	 * @param trainingTime Total training duration
	 * @param earlyStopped Whether training stopped early
	 */
	public TrainingResult(List<Double> trainLossHistory,
						  List<Double> validationLossHistory,
						  int totalSteps,
						  int bestEpoch,
						  double bestValidationLoss,
						  Duration trainingTime,
						  boolean earlyStopped) {
		this(trainLossHistory, validationLossHistory, totalSteps, bestEpoch,
				bestValidationLoss, trainingTime, earlyStopped, false);
	}

	/**
	 * Creates a training result.
	 *
	 * @param trainLossHistory Training loss per epoch
	 * @param validationLossHistory Validation loss per epoch (may be empty)
	 * @param totalSteps Total number of training steps
	 * @param bestEpoch Epoch with best validation loss
	 * @param bestValidationLoss Best validation loss achieved
	 * @param trainingTime Total training duration
	 * @param earlyStopped Whether training stopped early
	 * @param diverged Whether training stopped because the loss diverged
	 * @throws IllegalArgumentException if {@code diverged} is set without {@code earlyStopped}
	 */
	public TrainingResult(List<Double> trainLossHistory,
						  List<Double> validationLossHistory,
						  int totalSteps,
						  int bestEpoch,
						  double bestValidationLoss,
						  Duration trainingTime,
						  boolean earlyStopped,
						  boolean diverged) {
		if (diverged && !earlyStopped) {
			throw new IllegalArgumentException("A diverged run is an early stop");
		}

		this.trainLossHistory = Collections.unmodifiableList(trainLossHistory);
		this.validationLossHistory = Collections.unmodifiableList(validationLossHistory);
		this.totalSteps = totalSteps;
		this.bestEpoch = bestEpoch;
		this.bestValidationLoss = bestValidationLoss;
		this.trainingTime = trainingTime;
		this.earlyStopped = earlyStopped;
		this.diverged = diverged;
	}

	/**
	 * Returns the training loss history (one value per epoch).
	 */
	public List<Double> getTrainLossHistory() {
		return trainLossHistory;
	}

	/**
	 * Returns the validation loss history (one value per epoch).
	 * May be empty if no validation data was provided.
	 */
	public List<Double> getValidationLossHistory() {
		return validationLossHistory;
	}

	/**
	 * Returns the number of training steps taken in this training run (this call to
	 * {@link ModelOptimizer#optimize(int)}), one per dataset entry, so one per batch when the
	 * dataset is batched.
	 */
	public int getTotalSteps() {
		return totalSteps;
	}

	/**
	 * Returns the epoch with the best validation loss.
	 */
	public int getBestEpoch() {
		return bestEpoch;
	}

	/**
	 * Returns the best validation loss achieved.
	 */
	public double getBestValidationLoss() {
		return bestValidationLoss;
	}

	/**
	 * Returns the total training duration.
	 */
	public Duration getTrainingTime() {
		return trainingTime;
	}

	/**
	 * Returns whether training stopped early due to early stopping.
	 */
	public boolean isEarlyStopped() {
		return earlyStopped;
	}

	/**
	 * Returns whether training stopped because the epoch-average loss diverged (see
	 * {@link ModelOptimizer#setDivergenceThreshold(double)}). A diverged run is also
	 * {@link #isEarlyStopped() early stopped}, but it has not {@link #converged() converged}.
	 */
	public boolean isDiverged() {
		return diverged;
	}

	/**
	 * Returns the final training loss (last epoch).
	 */
	public double getFinalTrainLoss() {
		return trainLossHistory.isEmpty() ? Double.NaN : trainLossHistory.get(trainLossHistory.size() - 1);
	}

	/**
	 * Returns the final validation loss (last epoch).
	 */
	public double getFinalValidationLoss() {
		return validationLossHistory.isEmpty() ? Double.NaN : validationLossHistory.get(validationLossHistory.size() - 1);
	}

	/**
	 * Returns the number of epochs completed.
	 */
	public int getEpochsCompleted() {
		return trainLossHistory.size();
	}

	/**
	 * Returns whether training produced a usable loss record: at least one epoch
	 * completed, and every recorded training and validation loss is finite.  A run
	 * that diverged to {@code NaN} or infinity, or that completed no epoch, is not.
	 *
	 * @return {@code true} if at least one epoch completed and every recorded loss is finite
	 */
	public boolean isFinite() {
		if (trainLossHistory.isEmpty()) return false;
		return trainLossHistory.stream().allMatch(Double::isFinite)
				&& validationLossHistory.stream().allMatch(Double::isFinite);
	}

	/**
	 * Returns whether training converged based on validation loss improvement.
	 * Returns true if:
	 * - Early stopping was triggered for any reason other than divergence
	 * - Training completed all epochs with validation loss decreasing
	 * A run that {@link #isDiverged() diverged} has not converged.
	 */
	public boolean converged() {
		if (diverged) {
			return false;
		}

		if (earlyStopped) {
			return true;
		}

		if (validationLossHistory.size() < 2) {
			// Can't determine convergence without validation history
			return trainLossHistory.size() >= 2 &&
					trainLossHistory.get(trainLossHistory.size() - 1) <
							trainLossHistory.get(trainLossHistory.size() - 2);
		}

		// Check if validation loss was still decreasing at the end
		double lastLoss = validationLossHistory.get(validationLossHistory.size() - 1);
		double prevLoss = validationLossHistory.get(validationLossHistory.size() - 2);
		return lastLoss <= prevLoss;
	}

	/**
	 * Returns the improvement ratio (initial loss / final loss).
	 * Values greater than 1 indicate improvement.
	 */
	public double getImprovementRatio() {
		if (trainLossHistory.size() < 2) {
			return 1.0;
		}
		double initialLoss = trainLossHistory.get(0);
		double finalLoss = trainLossHistory.get(trainLossHistory.size() - 1);
		return finalLoss > 0 ? initialLoss / finalLoss : 1.0;
	}

	@Override
	public String toString() {
		return String.format(
				"TrainingResult{epochs=%d, steps=%d, finalTrainLoss=%.6f, bestValLoss=%.6f, time=%s, earlyStopped=%s}",
				getEpochsCompleted(), totalSteps, getFinalTrainLoss(), bestValidationLoss,
				formatDuration(trainingTime), earlyStopped
		);
	}

	/**
	 * Formats a duration as a human-readable string (e.g., "2h 3m 15s").
	 *
	 * @param duration the duration to format
	 * @return a compact string representation of the duration
	 */
	private String formatDuration(Duration duration) {
		long hours = duration.toHours();
		long minutes = duration.toMinutesPart();
		long seconds = duration.toSecondsPart();

		if (hours > 0) {
			return String.format("%dh %dm %ds", hours, minutes, seconds);
		} else if (minutes > 0) {
			return String.format("%dm %ds", minutes, seconds);
		} else {
			return String.format("%ds", seconds);
		}
	}
}
