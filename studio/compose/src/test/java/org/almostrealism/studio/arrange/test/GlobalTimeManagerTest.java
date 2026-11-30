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

package org.almostrealism.studio.arrange.test;

import org.almostrealism.studio.arrange.GlobalTimeManager;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Pins the pure reset-registration and position-mapping behavior of {@link GlobalTimeManager}
 * that does not depend on the ticking clock: resets are kept sorted, the registration cap is
 * enforced, and {@link GlobalTimeManager#positionForFrame(long)} degenerates to the identity
 * when no reset applies. The live-clock behavior is covered separately by
 * {@code GlobalTimeManagerResetTest}; these cases exercise the bookkeeping around it.
 */
public class GlobalTimeManagerTest extends TestSuiteBase {

	/** Frames per measure for the identity-style measure-to-frame mapping used here. */
	private static final int FRAMES_PER_MEASURE = 100;

	/**
	 * Registered reset measures must be kept in ascending order regardless of the order they are
	 * added, because {@link GlobalTimeManager#positionForFrame(long)} and the {@code TimeCell}
	 * slot assignment both rely on that ordering.
	 */
	@Test(timeout = 60000)
	public void addResetKeepsMeasuresSorted() {
		GlobalTimeManager time = new GlobalTimeManager(m -> m * FRAMES_PER_MEASURE);
		time.addReset(5);
		time.addReset(1);
		time.addReset(3);

		Assert.assertEquals("resets must be sorted ascending",
				List.of(1, 3, 5), time.getResets());
	}

	/**
	 * Registering more than {@link GlobalTimeManager#MAX_RESETS} resets must be rejected, because
	 * the backing {@code TimeCell} has only that many reset slots.
	 */
	@Test(timeout = 60000)
	public void addResetRejectsBeyondMaximum() {
		GlobalTimeManager time = new GlobalTimeManager(m -> m * FRAMES_PER_MEASURE);
		for (int i = 0; i < GlobalTimeManager.MAX_RESETS; i++) {
			time.addReset(i);
		}
		Assert.assertEquals(GlobalTimeManager.MAX_RESETS, time.getResets().size());
		try {
			time.addReset(GlobalTimeManager.MAX_RESETS);
			Assert.fail("registering beyond the maximum must throw");
		} catch (IllegalArgumentException expected) {
			// expected
		}
		Assert.assertEquals("a rejected reset must not be recorded",
				GlobalTimeManager.MAX_RESETS, time.getResets().size());
	}

	/**
	 * With no resets registered, the arrangement position equals the absolute frame for every
	 * input — the reset schedule is empty, so nothing wraps.
	 */
	@Test(timeout = 60000)
	public void positionForFrameIsIdentityWithoutResets() {
		GlobalTimeManager time = new GlobalTimeManager(m -> m * FRAMES_PER_MEASURE);
		Assert.assertEquals(0, time.positionForFrame(0));
		Assert.assertEquals(1234, time.positionForFrame(1234));
	}

	/**
	 * A reset whose measure maps to frame zero must be ignored by
	 * {@link GlobalTimeManager#positionForFrame(long)}: the guard requires a strictly positive
	 * reset frame, so a measure-0 reset cannot wrap the position back onto itself at frame 0.
	 */
	@Test(timeout = 60000)
	public void positionForFrameIgnoresZeroResetFrame() {
		GlobalTimeManager time = new GlobalTimeManager(m -> m * FRAMES_PER_MEASURE);
		time.addReset(0);
		Assert.assertEquals("a reset at frame 0 is ignored", 500, time.positionForFrame(500));
	}

	/**
	 * A single reset must wrap the position to zero at the reset frame and count up from there,
	 * and must leave frames before the reset unchanged.
	 */
	@Test(timeout = 60000)
	public void positionForFrameWrapsAtSingleReset() {
		GlobalTimeManager time = new GlobalTimeManager(m -> m * FRAMES_PER_MEASURE);
		time.addReset(4);

		Assert.assertEquals("before the reset, position is the absolute frame",
				399, time.positionForFrame(399));
		Assert.assertEquals("at the reset frame the position wraps to zero",
				0, time.positionForFrame(400));
		Assert.assertEquals("after the reset the position counts up from zero",
				50, time.positionForFrame(450));
	}
}
