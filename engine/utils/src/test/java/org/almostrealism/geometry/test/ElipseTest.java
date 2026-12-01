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

package org.almostrealism.geometry.test;

import org.almostrealism.geometry.Elipse;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies that {@link Elipse#getSample()} draws points from the whole ellipse.
 *
 * <p>{@code getSample()} rejection-samples the unit disk and maps the accepted
 * {@code (u, v)} onto {@code major * u + minor * v}. For the sample to cover the
 * ellipse uniformly — as its javadoc promises and as the photon spread in
 * {@code AbsorberHashSet.spread(...)} relies on — {@code u} and {@code v} must
 * each range over {@code [-1, 1]}. {@link Math#random()} returns {@code [0, 1)},
 * so both coefficients are non-negative on every draw and the sampler only ever
 * reaches the single quadrant where the point projects non-negatively onto both
 * axes.</p>
 *
 * <p>For the conic section configured below the major axis lies along {@code +x}
 * and the minor axis along {@code +y}, so the defect is observable directly as
 * the sign of the returned coordinates: with the quadrant restriction every
 * sample has {@code x >= 0} and {@code y >= 0}.</p>
 */
public class ElipseTest extends TestSuiteBase {

	/** Number of samples drawn; large enough that a full-ellipse sampler covers every quadrant. */
	private static final int SAMPLE_COUNT = 4000;

	/**
	 * Loads a conic section whose major axis points along {@code +x} and whose minor axis points
	 * along {@code +y}, then confirms the sampler reaches points on the far side of each axis.
	 *
	 * <p>The apex is the origin, the axis is {@code +z}, and the reference surface point is
	 * {@code (1, 0, 1)}; the resulting major axis is a positive multiple of {@code (1, 0, 0)} and
	 * the minor axis a positive multiple of {@code (0, 1, 0)}. A sampler that covers the whole
	 * ellipse must therefore return points with negative {@code x} and points with negative
	 * {@code y}. The quadrant-restricted implementation returns neither.</p>
	 */
	@Test(timeout = 30000)
	public void sampleCoversWholeEllipseNotOneQuadrant() {
		Elipse.loadConicSection(
				new double[] { 1.0, 0.0, 1.0 },
				new double[] { 0.0, 0.0, 0.0 },
				new double[] { 0.0, 0.0, 1.0 },
				0.3);

		int negativeMajor = 0;
		int negativeMinor = 0;

		for (int i = 0; i < SAMPLE_COUNT; i++) {
			double[] s = Elipse.getSample();
			if (s[0] < 0.0) negativeMajor++;
			if (s[1] < 0.0) negativeMinor++;
		}

		Assert.assertTrue(
				"Expected samples on the negative-major side of the ellipse, but got none of "
						+ SAMPLE_COUNT + "; the sampler is confined to one quadrant",
				negativeMajor > 0);
		Assert.assertTrue(
				"Expected samples on the negative-minor side of the ellipse, but got none of "
						+ SAMPLE_COUNT + "; the sampler is confined to one quadrant",
				negativeMinor > 0);
	}
}
