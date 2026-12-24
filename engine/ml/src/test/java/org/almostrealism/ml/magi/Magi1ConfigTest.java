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

package org.almostrealism.ml.magi;

import org.almostrealism.ml.ChunkDenoisingSchedule;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests the runtime bookkeeping of {@link Magi1Config} that the denoiser tests do not reach:
 * the validation of the model shape, the published key ranges returned by
 * {@link Magi1Config#lookback(int)}, the staggered schedule, the token count of a chunk and the
 * per-layer checkpoint names.
 */
public class Magi1ConfigTest extends TestSuiteBase {

	/**
	 * The four quarters of the 64 steps attend 5, 4, 3 and 2 chunks, a clean chunk attends only
	 * itself, and a step outside {@code [0, 64]} is rejected.
	 */
	@Test(timeout = 10000)
	public void lookbackFollowsPublishedKeyRanges() {
		Magi1Config config = Magi1Config.base4_5B();
		int[] steps = { 0, 15, 16, 31, 32, 47, 48, 63, 64 };
		int[] expected = { 5, 5, 4, 4, 3, 3, 2, 2, 1 };
		for (int i = 0; i < steps.length; i++) {
			assertEquals("lookback at step " + steps[i], expected[i], config.lookback(steps[i]));
		}

		Assert.assertThrows(IllegalArgumentException.class, () -> config.lookback(-1));
		Assert.assertThrows(IllegalArgumentException.class, () -> config.lookback(65));
	}

	/**
	 * The schedule has the published 64 steps in a window of 4 chunks, and its grid is the
	 * shifted square with a shift of 3: {@code t(32) = 0.25 / (3 - 2 * 0.25) = 0.1}.
	 */
	@Test(timeout = 10000)
	public void scheduleUsesPublishedGrid() {
		ChunkDenoisingSchedule schedule = Magi1Config.base4_5B().schedule(3);
		assertEquals(3, schedule.getChunks());
		assertEquals(64, schedule.getSteps());
		assertEquals(4, schedule.getWindow());
		assertEquals(16, schedule.getStepsPerStage());
		assertEquals(96, schedule.getTotalSteps());
		assertEquals(0.0, schedule.time(0), 1e-12);
		assertEquals(0.1, schedule.time(32), 1e-12);
		assertEquals(1.0, schedule.time(64), 1e-12);
	}

	/**
	 * A chunk of 6 latent frames of 8×8 in 1×2×2 patches is 6 × 4 × 4 = 96 tokens, and the
	 * layer prefix, rotary bands and patch accessor match the published configuration.
	 */
	@Test(timeout = 10000)
	public void tokenCountAndNames() {
		Magi1Config config = Magi1Config.base4_5B();
		assertEquals(96, config.tokensPerChunk(8, 8));
		assertEquals(6 * 15 * 20, config.tokensPerChunk(30, 40));
		assertEquals("videodit_blocks.layers.3.", config.layerPrefix(3));
		assertEquals(16, config.getRopeBands());

		int[] patch = config.getPatch();
		patch[0] = 7;
		assertEquals(1, config.getPatch()[0]);
	}

	/**
	 * Changing the layer count keeps the model shape and adds or removes 26 checkpoint tensors
	 * per layer beside the 14 tensors outside the layers.
	 */
	@Test(timeout = 10000)
	public void withLayersKeepsShape() {
		Magi1Config base = Magi1Config.base4_5B();
		Magi1Config one = base.withLayers(1);
		assertEquals(1, one.getLayers());
		assertEquals(base.getHiddenSize(), one.getHiddenSize());
		assertEquals(base.getHeads(), one.getHeads());
		assertEquals(base.getQueryGroups(), one.getQueryGroups());
		assertEquals(40, one.checkpointShapes().size());
		assertEquals(66, base.withLayers(2).checkpointShapes().size());
		assertTrue(one.checkpointShapes().containsKey("videodit_blocks.layers.0.mlp.linear_fc2.weight"));
		assertFalse(one.checkpointShapes().containsKey("videodit_blocks.layers.1.mlp.linear_fc2.weight"));
	}

	/**
	 * An inconsistent model shape is rejected with an {@link IllegalArgumentException}, including
	 * zero key/value or projection groups, which would otherwise fail with a division by zero.
	 */
	@Test(timeout = 10000)
	public void rejectsInconsistentShapes() {
		int[] patch = { 1, 2, 2 };
		Assert.assertThrows("zero key/value groups", IllegalArgumentException.class,
				() -> new Magi1Config(1, 128, 256, 2, 0, 64, 4, patch, 32, 8, 32, 2));
		Assert.assertThrows("zero projection groups", IllegalArgumentException.class,
				() -> new Magi1Config(1, 128, 256, 2, 1, 64, 4, patch, 32, 8, 32, 0));
		Assert.assertThrows("heads times head width differs from the width", IllegalArgumentException.class,
				() -> new Magi1Config(1, 120, 256, 2, 1, 64, 4, patch, 32, 8, 32, 2));
		Assert.assertThrows("groups do not divide the heads", IllegalArgumentException.class,
				() -> new Magi1Config(1, 192, 256, 3, 2, 64, 4, patch, 32, 8, 32, 1));
		Assert.assertThrows("projection groups do not divide the heads", IllegalArgumentException.class,
				() -> new Magi1Config(1, 192, 256, 3, 1, 64, 4, patch, 32, 8, 32, 2));
		Assert.assertThrows("head width not a multiple of 8", IllegalArgumentException.class,
				() -> new Magi1Config(1, 120, 256, 2, 1, 60, 4, patch, 32, 8, 32, 2));
		Assert.assertThrows("two patch axes", IllegalArgumentException.class,
				() -> new Magi1Config(1, 128, 256, 2, 1, 64, 4, new int[] { 2, 2 }, 32, 8, 32, 2));
		Assert.assertThrows("no patch", IllegalArgumentException.class,
				() -> new Magi1Config(1, 128, 256, 2, 1, 64, 4, null, 32, 8, 32, 2));

		assertEquals(2, new Magi1Config(1, 128, 256, 2, 1, 64, 4, patch, 32, 8, 32, 2).getHeads());
	}
}
