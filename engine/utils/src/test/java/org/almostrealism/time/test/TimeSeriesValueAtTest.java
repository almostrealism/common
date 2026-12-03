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

package org.almostrealism.time.test;

import org.almostrealism.time.TemporalScalar;
import org.almostrealism.time.TimeSeries;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for {@link TimeSeries#valueAt(double)}.
 *
 * <p>The {@code valueAt} javadoc promises, as step 2 of its procedure, that
 * "If an exact match exists, return it directly." These tests pin that contract
 * for the leftmost stored entry, where the interpolation path cannot reach it:
 * a query exactly at the first (or only) entry has no predecessor to interpolate
 * from, so unless the exact-match case is handled the method returns {@code null}
 * for a timestamp that is present in the series. The hardware-accelerated twin
 * {@link org.almostrealism.time.AcceleratedTimeSeries#valueAt(double)} already
 * returns the stored value in exactly this situation.</p>
 */
public class TimeSeriesValueAtTest extends TestSuiteBase {

	/**
	 * A query exactly at the only stored entry must return that entry (step 2 of
	 * the {@code valueAt} contract), not {@code null}.
	 */
	@Test(timeout = 10000)
	public void exactMatchAtSolePointReturnsValue() {
		TimeSeries series = new TimeSeries();
		series.add(new TemporalScalar(1.0, 5.0));

		TemporalScalar result = series.valueAt(1.0);

		Assert.assertNotNull("exact match at the only entry must return it, not null", result);
		Assert.assertEquals(5.0, result.getValue(), 1e-9);
	}

	/**
	 * A query exactly at the leftmost of several entries must return that entry,
	 * not {@code null}: the exact match takes precedence over the (impossible)
	 * interpolation from a non-existent predecessor.
	 */
	@Test(timeout = 10000)
	public void exactMatchAtLeftmostPointReturnsValue() {
		TimeSeries series = new TimeSeries();
		series.add(new TemporalScalar(1.0, 2.0));
		series.add(new TemporalScalar(2.0, 3.0));

		TemporalScalar result = series.valueAt(1.0);

		Assert.assertNotNull("exact match at the leftmost entry must return it, not null", result);
		Assert.assertEquals(2.0, result.getValue(), 1e-9);
	}

	/**
	 * Exact matches at interior and trailing entries, and interpolation around
	 * them, must continue to resolve to the stored / interpolated values so the
	 * exact-match handling does not regress the ordinary path. The interior
	 * entry (2.0) has both a predecessor (0.0) and a successor (4.0), so the
	 * exact-match branch is exercised for an entry surrounded on both sides.
	 */
	@Test(timeout = 10000)
	public void interiorExactMatchAndInterpolationStillWork() {
		TimeSeries series = new TimeSeries();
		series.add(new TemporalScalar(0.0, 1.0));
		series.add(new TemporalScalar(2.0, 3.0));
		series.add(new TemporalScalar(4.0, 5.0));

		Assert.assertEquals("interior exact match (predecessor and successor present)",
				3.0, series.valueAt(2.0).getValue(), 1e-9);
		Assert.assertEquals("trailing exact match", 5.0, series.valueAt(4.0).getValue(), 1e-9);
		Assert.assertEquals("interpolation before the interior point",
				2.0, series.valueAt(1.0).getValue(), 1e-9);
		Assert.assertEquals("interpolation after the interior point",
				4.0, series.valueAt(3.0).getValue(), 1e-9);
		Assert.assertNull("a query before all entries has no predecessor", series.valueAt(-1.0));
	}

	/**
	 * The {@code valueAt} contract promises "A new {@link TemporalScalar}", so an
	 * exact match must not hand back the series' stored entry: mutating the
	 * result must not corrupt future queries. Since {@link TemporalScalar} is
	 * mutable, this pins the copy-on-return behavior of the exact-match path.
	 */
	@Test(timeout = 10000)
	public void exactMatchReturnsIndependentCopy() {
		TimeSeries series = new TimeSeries();
		series.add(new TemporalScalar(1.0, 5.0));

		TemporalScalar result = series.valueAt(1.0);
		Assert.assertNotNull(result);
		result.setValue(999.0);

		Assert.assertEquals("mutating the returned scalar must not change the stored entry",
				5.0, series.valueAt(1.0).getValue(), 1e-9);
	}
}
