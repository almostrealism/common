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

package org.almostrealism.ml.diffusion;

/**
 * How a DDIM sampler picks {@code n} inference timesteps out of {@code N} training timesteps
 * (Lin et al., "Common Diffusion Noise Schedules and Sample Steps are Flawed", table 2).
 *
 * <ul>
 *   <li>{@link #LINSPACE}: {@code round(i * (N - 1) / (n - 1))} for {@code i = n - 1 .. 0}, from the
 *       last training timestep down to zero.</li>
 *   <li>{@link #LEADING}: {@code i * floor(N / n)} for {@code i = n - 1 .. 0}, starting at zero, as the
 *       latent diffusion family samples (usually with a steps offset of one).</li>
 *   <li>{@link #TRAILING}: {@code round(N - i * N / n) - 1} for {@code i = 0 .. n - 1}, starting at
 *       the last training timestep, with halves rounded to the even integer as in the reference.</li>
 * </ul>
 *
 * @see DiffusionNoiseScheduler#getDDIMTimesteps(int, TimestepSpacing, int)
 */
public enum TimestepSpacing {
	/**
	 * Evenly spaced from the last training timestep down to zero, inclusive of both. A single
	 * inference step samples at the highest-noise timestep alone, since sampling must begin from
	 * pure noise.
	 */
	LINSPACE {
		/** Any number of inference steps can be spread over the range, repeating timesteps. */
		@Override
		protected int maximumSteps(int trainingSteps) { return Integer.MAX_VALUE; }

		@Override
		protected int timestep(int index, int trainingSteps, int inferenceSteps) {
			if (inferenceSteps == 1) return trainingSteps - 1;

			double step = (double) (trainingSteps - 1) / (inferenceSteps - 1);
			return (int) Math.round((inferenceSteps - 1 - index) * step);
		}
	},

	/** Integer multiples of {@code floor(N / n)}, starting from zero. */
	LEADING {
		@Override
		protected int timestep(int index, int trainingSteps, int inferenceSteps) {
			return (inferenceSteps - 1 - index) * (trainingSteps / inferenceSteps);
		}
	},

	/** Evenly spaced backwards from the last training timestep, rounding halves to even. */
	TRAILING {
		@Override
		protected int timestep(int index, int trainingSteps, int inferenceSteps) {
			return (int) Math.rint(trainingSteps - index * ((double) trainingSteps / inferenceSteps)) - 1;
		}
	};

	/**
	 * Picks {@code inferenceSteps} of {@code trainingSteps} training timesteps, in descending order.
	 *
	 * @param trainingSteps the number of training timesteps
	 * @param inferenceSteps the number of inference steps
	 * @return the timestep indices, in descending order
	 * @throws IllegalArgumentException if {@code inferenceSteps} is less than one, or (for the
	 *         leading and trailing spacings) more than {@code trainingSteps}
	 */
	public int[] timesteps(int trainingSteps, int inferenceSteps) {
		int maximum = maximumSteps(trainingSteps);
		if (inferenceSteps < 1 || inferenceSteps > maximum) {
			throw new IllegalArgumentException("numInferenceSteps must be between 1 and " + maximum
					+ " (was " + inferenceSteps + ")");
		}

		int[] timesteps = new int[inferenceSteps];
		for (int i = 0; i < inferenceSteps; i++) {
			timesteps[i] = timestep(i, trainingSteps, inferenceSteps);
		}
		return timesteps;
	}

	/**
	 * The most inference steps this spacing can pick from the training timesteps: by default one
	 * for each of them.
	 *
	 * @param trainingSteps the number of training timesteps
	 * @return the largest number of inference steps accepted
	 */
	protected int maximumSteps(int trainingSteps) { return trainingSteps; }

	/**
	 * The training timestep of the inference step at {@code index}, counting from the first
	 * (noisiest) step.
	 *
	 * @param index the position of the inference step, from zero
	 * @param trainingSteps the number of training timesteps
	 * @param inferenceSteps the number of inference steps
	 * @return the training timestep
	 */
	protected abstract int timestep(int index, int trainingSteps, int inferenceSteps);
}
