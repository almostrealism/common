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

package org.almostrealism.ml;

import org.almostrealism.ml.audio.DistributionShift;
import org.almostrealism.ml.audio.FluxDistributionShift;

/**
 * The staggered noise schedule of chunk-wise autoregressive diffusion: a sequence (of video
 * frames, for example) is cut into chunks, and consecutive chunks are denoised concurrently at
 * progressively different noise levels, so that an earlier chunk is always at least as clean as
 * a later one, the earliest chunk of the window finishes first, and generation can continue for
 * as many chunks as are wanted.
 *
 * <p>Every chunk passes through the same {@code steps} denoising steps, over a grid of
 * {@code steps + 1} times running from {@code times[0]} (pure noise) to {@code times[steps]}
 * (clean), in the flow-matching convention in which a larger time is cleaner. At most
 * {@code window} chunks are denoised together, and each chunk starts
 * {@code stepsPerStage = steps / window} steps after the one before it: at global step
 * {@code g}, chunk {@code c} is at its own step {@code g - c * stepsPerStage}. A chunk is
 * active while its own step lies in {@code [0, steps)}; once the step at which it reaches
 * {@code steps} has been integrated it is fully denoised and leaves the window, which is also
 * the moment the next chunk enters it. Generating {@code chunks} chunks takes
 * {@code stepsPerStage * (chunks + window - 1)} global steps.</p>
 *
 * <p>This is pure bookkeeping over step indices and the time grid: it holds no tensors, and the
 * sampling loop that consumes it does every numerical operation on the device.</p>
 */
public class ChunkDenoisingSchedule {

	/** The number of chunks generated. */
	private final int chunks;

	/** The number of denoising steps every chunk passes through. */
	private final int steps;

	/** The greatest number of chunks denoised together. */
	private final int window;

	/** The time grid, {@code steps + 1} values from noise to clean. */
	private final double[] times;

	/**
	 * Creates a schedule over an explicit time grid.
	 *
	 * @param chunks the number of chunks generated
	 * @param steps  the number of denoising steps every chunk passes through
	 * @param window the greatest number of chunks denoised together, a divisor of {@code steps}
	 * @param times  the time grid, {@code steps + 1} non-decreasing values from noise to clean
	 * @throws IllegalArgumentException if a count is not positive, {@code window} does not divide
	 *                                  {@code steps}, or the grid has the wrong length or decreases
	 */
	public ChunkDenoisingSchedule(int chunks, int steps, int window, double[] times) {
		if (chunks < 1 || steps < 1 || window < 1 || steps % window != 0) {
			throw new IllegalArgumentException("A chunk schedule needs positive counts with the window ("
					+ window + ") dividing the steps (" + steps + ")");
		}

		if (times.length != steps + 1) {
			throw new IllegalArgumentException("The time grid needs " + (steps + 1) + " values, not "
					+ times.length);
		}

		for (int i = 0; i < steps; i++) {
			if (times[i + 1] < times[i]) {
				throw new IllegalArgumentException("The time grid decreases at step " + i);
			}
		}

		this.chunks = chunks;
		this.steps = steps;
		this.window = window;
		this.times = times.clone();
	}

	/**
	 * Creates a schedule whose time grid is the square of a uniform grid passed through a
	 * resolution shift: {@code u = (k / steps)^2} and {@code t_k = u / (shift - (shift - 1) * u)},
	 * which runs from 0 (noise) to 1 (clean) and, for a shift above one, spends more steps near
	 * the noisy end.
	 *
	 * <p>The grid is the rectified-flow schedule every shifted sampler uses,
	 * {@link DistributionShift#schedule(int, double, int, double)} of the {@link FluxDistributionShift}
	 * with {@code alpha = shift}, built with a spacing of two: it gives the noise levels
	 * {@code sigma_k = 1 - t_k} in the noise-is-larger direction, since
	 * {@code 1 - shift * s / (1 + (shift - 1) * s)} with {@code s = 1 - u} equals
	 * {@code u / (shift - (shift - 1) * u)}. Only the clean-is-larger time direction is specific
	 * to this schedule.</p>
	 *
	 * @param chunks the number of chunks generated
	 * @param steps  the number of denoising steps every chunk passes through
	 * @param window the greatest number of chunks denoised together, a divisor of {@code steps}
	 * @param shift  the resolution shift, at least one
	 * @return the schedule
	 * @throws IllegalArgumentException if the shift is below one or the counts are invalid
	 */
	public static ChunkDenoisingSchedule shiftedSquare(int chunks, int steps, int window, double shift) {
		if (!(shift >= 1.0)) {
			throw new IllegalArgumentException("The resolution shift must be at least one, not " + shift);
		}

		double[] sigmas = new FluxDistributionShift(shift).schedule(steps, 1.0, 0, 2.0);
		double[] times = new double[steps + 1];
		for (int k = 0; k <= steps; k++) {
			times[k] = 1.0 - sigmas[k];
		}

		return new ChunkDenoisingSchedule(chunks, steps, window, times);
	}

	/**
	 * Returns the number of chunks generated.
	 *
	 * @return the number of chunks generated
	 */
	public int getChunks() { return chunks; }

	/**
	 * Returns the number of denoising steps every chunk passes through.
	 *
	 * @return the number of denoising steps every chunk passes through
	 */
	public int getSteps() { return steps; }

	/**
	 * Returns the greatest number of chunks denoised together.
	 *
	 * @return the greatest number of chunks denoised together
	 */
	public int getWindow() { return window; }

	/**
	 * Returns the number of steps between the starts of consecutive chunks.
	 *
	 * @return the number of steps between the starts of consecutive chunks
	 */
	public int getStepsPerStage() { return steps / window; }

	/**
	 * Returns the number of global steps needed to denoise every chunk.
	 *
	 * @return the number of global steps needed to denoise every chunk
	 */
	public int getTotalSteps() { return getStepsPerStage() * (chunks + window - 1); }

	/**
	 * Returns the time at index {@code k} of the grid.
	 *
	 * @param k the grid index, from 0 (noise) to {@code steps} (clean)
	 * @return the time
	 */
	public double time(int k) { return times[k]; }

	/**
	 * Returns the denoising step a chunk is at before global step {@code globalStep} is
	 * integrated: 0 for a chunk that has not started, {@code steps} for one that is fully
	 * denoised, and otherwise the number of steps already integrated for it.
	 *
	 * @param chunk      the chunk index
	 * @param globalStep the global step
	 * @return the chunk's step, in {@code [0, steps]}
	 */
	public int stepOf(int chunk, int globalStep) {
		return Math.max(0, Math.min(steps, globalStep - chunk * getStepsPerStage()));
	}

	/**
	 * Returns the time of a chunk before global step {@code globalStep} is integrated:
	 * {@link #time(int) time}{@code (}{@link #stepOf}{@code )}.
	 *
	 * @param chunk      the chunk index
	 * @param globalStep the global step
	 * @return the chunk's time
	 */
	public double timeOf(int chunk, int globalStep) {
		return times[stepOf(chunk, globalStep)];
	}

	/**
	 * Returns whether a chunk is being denoised at the given global step.
	 *
	 * @param chunk      the chunk index
	 * @param globalStep the global step
	 * @return true when the chunk's own step lies in {@code [0, steps)}
	 */
	public boolean isActive(int chunk, int globalStep) {
		int own = globalStep - chunk * getStepsPerStage();
		return chunk >= 0 && chunk < chunks && own >= 0 && own < steps;
	}

	/**
	 * Returns the first chunk denoised at the given global step.
	 *
	 * @param globalStep the global step
	 * @return the earliest active chunk
	 */
	public int firstActiveChunk(int globalStep) {
		return Math.max(0, Math.floorDiv(globalStep - steps, getStepsPerStage()) + 1);
	}

	/**
	 * Returns one past the last chunk denoised at the given global step.
	 *
	 * @param globalStep the global step
	 * @return the end of the active chunks
	 */
	public int endActiveChunk(int globalStep) {
		return Math.min(chunks, globalStep / getStepsPerStage() + 1);
	}

	/**
	 * Returns the time increment the integration of global step {@code globalStep} applies to an
	 * active chunk: {@code time(s + 1) - time(s)} for its step {@code s}, and zero for a chunk
	 * that is not active.
	 *
	 * @param chunk      the chunk index
	 * @param globalStep the global step
	 * @return the time increment
	 */
	public double stepSize(int chunk, int globalStep) {
		if (!isActive(chunk, globalStep)) {
			return 0.0;
		}

		int s = stepOf(chunk, globalStep);
		return times[s + 1] - times[s];
	}

	/**
	 * Returns the chunk that becomes fully denoised, and so leaves the window, when global step
	 * {@code globalStep} is integrated.
	 *
	 * @param globalStep the global step
	 * @return the chunk released by that step, or -1 if none is
	 */
	public int releasedChunk(int globalStep) {
		int candidate = (globalStep + 1 - steps) / getStepsPerStage();
		boolean exact = (globalStep + 1 - steps) >= 0 && (globalStep + 1 - steps) % getStepsPerStage() == 0;
		return exact && candidate < chunks ? candidate : -1;
	}
}
