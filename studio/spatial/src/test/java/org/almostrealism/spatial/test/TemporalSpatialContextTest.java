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

package org.almostrealism.spatial.test;

import org.almostrealism.algebra.Vector;
import org.almostrealism.spatial.TemporalSpatialContext;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Behavioral tests for {@link TemporalSpatialContext} coordinate mapping modes
 * not exercised by the spatial-frequency happy path: channel-based layout,
 * horizontal layout, and the zoom scaling rules on the time axis.
 */
public class TemporalSpatialContextTest extends TestSuiteBase {

	/**
	 * In channel mode the Y axis carries the channel (spacing 10) and the fixed
	 * time scale of 3 applies; the vertical layout maps directly, the horizontal
	 * layout swaps the band and layer roles.
	 */
	@Test(timeout = 30000)
	public void channelModePositioning() {
		TemporalSpatialContext context = new TemporalSpatialContext(() -> 1.0, false);
		Assert.assertFalse(context.isSpatialFrequency());

		Vector vertical = context.position(2.0, 3.0, 1.0, 0.5);
		Assert.assertEquals(6.0, vertical.getX(), 1e-9);
		Assert.assertEquals(30.0, vertical.getY(), 1e-9);
		Assert.assertEquals(40.0, vertical.getZ(), 1e-9);

		Vector horizontal = context.position(2.0, 3.0, 1.0, 0.5, false);
		Assert.assertEquals(6.0, horizontal.getX(), 1e-9);
		Assert.assertEquals(20.0, horizontal.getY(), 1e-9);
		Assert.assertEquals(-80.0, horizontal.getZ(), 1e-9);
	}

	/**
	 * In channel mode {@link TemporalSpatialContext#inverse} recovers time and
	 * layer, reports no frequency, and never reports a channel.
	 */
	@Test(timeout = 30000)
	public void channelModeInverse() {
		TemporalSpatialContext context = new TemporalSpatialContext(() -> 1.0, false);
		Vector position = context.position(2.0, 3.0, 1.0, 0.5);

		TemporalSpatialContext.TemporalCoordinates coords = context.inverse(position);
		Assert.assertEquals(2.0, coords.time(), 1e-9);
		Assert.assertEquals(0.0, coords.frequency(), 1e-9);
		Assert.assertEquals(1, coords.layer());
		Assert.assertEquals(0, coords.channel());

		Assert.assertEquals(2.0, context.seconds(position), 1e-9);
	}

	/**
	 * With zoom enabled and a short duration the time scale is clamped to
	 * {@link TemporalSpatialContext#MAX_ZOOM}.
	 */
	@Test(timeout = 30000)
	public void zoomScaleIsCappedAtMaxZoom() {
		TemporalSpatialContext context = new TemporalSpatialContext();
		context.setDuration(0.1);

		Vector pos = context.position(1.0, 0, 0, 0.5);
		Assert.assertEquals(TemporalSpatialContext.MAX_ZOOM, pos.getX(), 1e-9);
	}

	/**
	 * Disabling zoom reverts the time axis to the fixed default scale even when a
	 * duration is set.
	 */
	@Test(timeout = 30000)
	public void disablingZoomUsesDefaultScale() {
		TemporalSpatialContext context = new TemporalSpatialContext();
		context.setDuration(10.0);
		Assert.assertTrue(context.isZoom());

		context.setZoom(false);
		Assert.assertFalse(context.isZoom());

		Vector pos = context.position(1.0, 0, 0, 0.5);
		Assert.assertEquals(3.0, pos.getX(), 1e-9);
	}

	/**
	 * The seconds/time conversions apply the temporal scale in both directions.
	 */
	@Test(timeout = 30000)
	public void secondsTimeConversionsUseTemporalScale() {
		TemporalSpatialContext context = new TemporalSpatialContext(() -> 4.0, true);
		Assert.assertEquals(8.0, context.getSecondsToTime().applyAsDouble(2.0), 1e-9);
		Assert.assertEquals(2.0, context.getTimeToSeconds().applyAsDouble(8.0), 1e-9);
	}
}
