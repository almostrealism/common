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

import org.almostrealism.ml.audio.FluxDistributionShift;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests {@link ChunkDenoisingSchedule}: a hand-worked small case, the published time grid, the
 * window positions of the published examples, and the invariants of the staggered schedule over
 * many configurations.
 */
public class ChunkDenoisingScheduleTest extends TestSuiteBase {

	/**
	 * Three chunks of four steps with a window of two (two steps between chunk starts) over the
	 * grid 0, 0.25, 0.5, 0.75, 1, worked by hand. Before each global step the chunks are at
	 * the steps
	 * <pre>
	 *   g   c0  c1  c2
	 *   0    0   0   0     only c0 active
	 *   1    1   0   0
	 *   2    2   0   0     c1 starts
	 *   3    3   1   0     c0 integrates its last step and leaves
	 *   4    4   2   0     c2 starts
	 *   5    4   3   1     c1 integrates its last step and leaves
	 *   6    4   4   2
	 *   7    4   4   3     c2 integrates its last step and leaves
	 * </pre>
	 * so 8 global steps in all, each chunk releasing exactly when it reaches step 4.
	 */
	@Test(timeout = 10000)
	public void handWorkedCase() {
		ChunkDenoisingSchedule schedule = new ChunkDenoisingSchedule(3, 4, 2,
				new double[] { 0.0, 0.25, 0.5, 0.75, 1.0 });
		assertEquals(2, schedule.getStepsPerStage());
		assertEquals(8, schedule.getTotalSteps());

		int[][] expected = {
				{ 0, 0, 0 }, { 1, 0, 0 }, { 2, 0, 0 }, { 3, 1, 0 },
				{ 4, 2, 0 }, { 4, 3, 1 }, { 4, 4, 2 }, { 4, 4, 3 } };
		boolean[][] active = {
				{ true, false, false }, { true, false, false }, { true, true, false }, { true, true, false },
				{ false, true, true }, { false, true, true }, { false, false, true }, { false, false, true } };
		int[] released = { -1, -1, -1, 0, -1, 1, -1, 2 };

		for (int g = 0; g < 8; g++) {
			for (int c = 0; c < 3; c++) {
				assertEquals("step of chunk " + c + " at " + g, expected[g][c], schedule.stepOf(c, g));
				assertEquals("time of chunk " + c + " at " + g, expected[g][c] * 0.25, schedule.timeOf(c, g), 0.0);
				assertEquals("chunk " + c + " active at " + g, active[g][c], schedule.isActive(c, g));
				assertEquals("step size of chunk " + c + " at " + g,
						active[g][c] ? 0.25 : 0.0, schedule.stepSize(c, g), 1e-12);
			}

			assertEquals("released at " + g, released[g], schedule.releasedChunk(g));
		}
	}

	/**
	 * The shifted-square grid of 64 steps with a shift of 3 runs from 0 to 1, and at step 32
	 * (where the square of the uniform grid is 1/4) it is (1/4) / (3 - 2 / 4) = 0.1.
	 */
	@Test(timeout = 10000)
	public void shiftedSquareGrid() {
		ChunkDenoisingSchedule schedule = ChunkDenoisingSchedule.shiftedSquare(8, 64, 4, 3.0);
		assertEquals(0.0, schedule.time(0), 0.0);
		assertEquals(1.0, schedule.time(64), 1e-12);
		assertEquals(0.1, schedule.time(32), 1e-12);
		assertEquals(16, schedule.getStepsPerStage());
		assertEquals(16 * (8 + 4 - 1), schedule.getTotalSteps());
	}

	/**
	 * The shifted-square grid is the rectified-flow schedule of the Flux shift with a spacing of
	 * two, read in the clean-is-larger direction: {@code time(k) == 1 - sigma_k}.
	 */
	@Test(timeout = 10000)
	public void shiftedSquareIsTheFluxSchedule() {
		ChunkDenoisingSchedule schedule = ChunkDenoisingSchedule.shiftedSquare(2, 32, 4, 3.0);
		double[] sigmas = new FluxDistributionShift(3.0).schedule(32, 1.0, 0, 2.0);
		for (int k = 0; k <= 32; k++) {
			assertEquals("time " + k, 1.0 - sigmas[k], schedule.time(k), 0.0);
		}
	}

	/**
	 * The active chunks at the first step of each stage are the windows of the published
	 * example of eight chunks and a window of four: starting chunks
	 * 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7 and ending chunks 1, 2, 3, 4, 5, 6, 7, 8, 8, 8, 8.
	 */
	@Test(timeout = 10000)
	public void publishedWindowExample() {
		ChunkDenoisingSchedule schedule = ChunkDenoisingSchedule.shiftedSquare(8, 64, 4, 3.0);
		int[] start = { 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7 };
		int[] end = { 1, 2, 3, 4, 5, 6, 7, 8, 8, 8, 8 };
		for (int stage = 0; stage < start.length; stage++) {
			for (int d = 0; d < schedule.getStepsPerStage(); d++) {
				int g = stage * schedule.getStepsPerStage() + d;
				assertEquals("first chunk at " + g, start[stage], schedule.firstActiveChunk(g));
				assertEquals("end chunk at " + g, end[stage], schedule.endActiveChunk(g));
			}
		}
	}

	/**
	 * Over many configurations: an earlier chunk is never noisier than a later one, at most
	 * {@code window} chunks are active, the active chunks are exactly those the first/end
	 * bounds give, every chunk is released exactly once, at the step that brings it to the
	 * clean end of the grid, and the step sizes of a chunk sum to the whole grid.
	 */
	@Test(timeout = 30000)
	public void invariants() {
		int[][] configurations = { { 1, 4, 1 }, { 5, 6, 3 }, { 7, 12, 4 }, { 9, 8, 8 }, { 4, 10, 1 } };
		for (int[] configuration : configurations) {
			int chunks = configuration[0];
			int steps = configuration[1];
			int window = configuration[2];
			ChunkDenoisingSchedule schedule = ChunkDenoisingSchedule.shiftedSquare(chunks, steps, window, 3.0);
			String label = chunks + "/" + steps + "/" + window;

			int[] releases = new int[chunks];
			double[] travelled = new double[chunks];
			for (int g = 0; g < schedule.getTotalSteps(); g++) {
				int count = 0;
				for (int c = 0; c < chunks; c++) {
					if (c > 0) {
						assertTrue(label + " chunk " + (c - 1) + " noisier than " + c + " at " + g,
								schedule.timeOf(c - 1, g) >= schedule.timeOf(c, g));
					}

					boolean inBounds = c >= schedule.firstActiveChunk(g) && c < schedule.endActiveChunk(g);
					assertEquals(label + " bounds of chunk " + c + " at " + g, inBounds, schedule.isActive(c, g));
					if (schedule.isActive(c, g)) count++;
					travelled[c] += schedule.stepSize(c, g);
				}

				assertTrue(label + " window exceeded at " + g, count <= window && count >= 1);

				int released = schedule.releasedChunk(g);
				if (released >= 0) {
					releases[released]++;
					assertEquals(label + " chunk " + released + " released before it is clean",
							steps, schedule.stepOf(released, g + 1));
					assertEquals(label + " chunk " + released + " clean one step early",
							steps - 1, schedule.stepOf(released, g));
				}
			}

			for (int c = 0; c < chunks; c++) {
				assertEquals(label + " releases of chunk " + c, 1, releases[c]);
				assertEquals(label + " path of chunk " + c, 1.0, travelled[c], 1e-9);
			}
		}
	}
}
