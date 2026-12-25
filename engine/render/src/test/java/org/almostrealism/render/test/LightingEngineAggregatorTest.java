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

package org.almostrealism.render.test;

import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.raytrace.LightingEngineAggregator;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;
import java.util.List;

/**
 * Verifies the supersampled pixel grid that {@link LightingEngineAggregator#setDimensions} computes
 * on the device for kernel mode.
 */
public class LightingEngineAggregatorTest extends TestSuiteBase {

	/**
	 * Every pixel of a grid {@code 41} pixels wide, a width whose single-precision reciprocal is
	 * not exact, holds its own column and row, so the first pixel of every row is in that row.
	 */
	@Test(timeout = 60000)
	public void pixelLocationsOfNonPowerOfTwoWidth() throws IOException {
		assertPixelLocations(41, 3, 1, 1);
	}

	/**
	 * With supersampling the column is divided by the horizontal factor and the row by the
	 * vertical one, each from the position on the supersampled grid.
	 */
	@Test(timeout = 60000)
	public void pixelLocationsAreScaledBySupersampling() throws IOException {
		assertPixelLocations(7, 5, 2, 3);
	}

	/**
	 * Sets the dimensions of an aggregator without lighting engines and asserts that the location
	 * of every supersampled pixel is {@code (column / ssw, row / ssh)}.
	 *
	 * @param width  the image width
	 * @param height the image height
	 * @param ssw    the horizontal supersampling factor
	 * @param ssh    the vertical supersampling factor
	 */
	private void assertPixelLocations(int width, int height, int ssw, int ssh) throws IOException {
		ExposedPixelLocations aggregator = new ExposedPixelLocations();
		aggregator.setDimensions(width, height, ssw, ssh);

		int totalWidth = width * ssw;
		int totalHeight = height * ssh;
		OperationProfileNode profile = new OperationProfileNode("pixelLocations" + ssw + "x" + ssh);
		PackedCollection locations;

		try {
			initKernelMetrics(profile);
			locations = aggregator.locations(totalWidth, totalHeight).evaluate();
		} finally {
			logKernelMetrics(profile);
			profile.save("results/pixelLocations" + ssw + "x" + ssh + ".xml");
		}

		assertEquals(2 * totalWidth * totalHeight, locations.getMemLength());

		for (int p = 0; p < totalWidth * totalHeight; p++) {
			assertEquals("x of pixel " + p, (p % totalWidth) / (double) ssw, locations.toDouble(2 * p), 1e-6);
			assertEquals("y of pixel " + p, (p / totalWidth) / (double) ssh, locations.toDouble(2 * p + 1), 1e-6);
		}
	}

	/** An aggregator in kernel mode, with no surfaces or lights, that exposes its pixel locations. */
	private static class ExposedPixelLocations extends LightingEngineAggregator {
		/** Creates an aggregator with no lighting engines. */
		ExposedPixelLocations() {
			super(null, List.of(), List.of(), null, true);
		}

		/**
		 * Returns the location of every supersampled pixel.
		 *
		 * @param totalWidth  the supersampled width
		 * @param totalHeight the supersampled height
		 * @return the pixel locations
		 */
		CollectionProducer locations(int totalWidth, int totalHeight) {
			return pixelLocations(totalWidth, totalHeight);
		}
	}
}
