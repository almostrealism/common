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
import org.almostrealism.spatial.SpatialData;
import org.almostrealism.spatial.SpatialElement;
import org.almostrealism.spatial.SpatialGroup;
import org.almostrealism.spatial.SpatialSurface;
import org.almostrealism.spatial.SpatialValue;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Behavioral tests for the small spatial element value types:
 * {@link SpatialElement}, {@link SpatialValue}, {@link SpatialGroup},
 * {@link SpatialData}, and {@link SpatialSurface}.
 */
public class SpatialElementsTest extends TestSuiteBase {

	/**
	 * A no-position {@link SpatialElement} reports a null position, and a set
	 * position is returned verbatim.
	 */
	@Test(timeout = 30000)
	public void spatialElementPosition() {
		SpatialElement empty = new SpatialElement();
		Assert.assertNull(empty.getPosition());

		Vector p = new Vector(1, 2, 3);
		SpatialElement element = new SpatialElement(p);
		Assert.assertSame(p, element.getPosition());

		Vector replacement = new Vector(4, 5, 6);
		element.setPosition(replacement);
		Assert.assertSame(replacement, element.getPosition());
	}

	/**
	 * The two-argument {@link SpatialValue} constructor defaults temperature to
	 * zero, dot to false, alt to false, and index to -1.
	 */
	@Test(timeout = 30000)
	public void spatialValueDefaults() {
		Vector p = new Vector(7, 8, 9);
		SpatialValue<String> value = new SpatialValue<>(p, 2.5);

		Assert.assertSame(p, value.getPosition());
		Assert.assertEquals(2.5, value.getValue(), 1e-9);
		Assert.assertEquals(0.0, value.getTemperature(), 1e-9);
		Assert.assertFalse(value.isDot());
		Assert.assertFalse(value.isAlt());
		Assert.assertEquals(-1, value.getIndex());
		Assert.assertNull(value.getReferent());
	}

	/**
	 * The full {@link SpatialValue} constructor records every property, and the
	 * setters round-trip each of them.
	 */
	@Test(timeout = 30000)
	public void spatialValueSettersRoundTrip() {
		SpatialValue<String> value =
				new SpatialValue<>(new Vector(), 1.0, 0.25, true, true);
		Assert.assertEquals(0.25, value.getTemperature(), 1e-9);
		Assert.assertTrue(value.isDot());
		Assert.assertTrue(value.isAlt());

		value.setValue(9.0);
		value.setTemperature(0.75);
		value.setDot(false);
		value.setAlt(false);
		value.setIndex(42);
		value.setReferent("source");

		Assert.assertEquals(9.0, value.getValue(), 1e-9);
		Assert.assertEquals(0.75, value.getTemperature(), 1e-9);
		Assert.assertFalse(value.isDot());
		Assert.assertFalse(value.isAlt());
		Assert.assertEquals(42, value.getIndex());
		Assert.assertEquals("source", value.getReferent());
	}

	/**
	 * A default {@link SpatialGroup} sits at the origin with an empty but mutable
	 * child list, and children added to that list are retained.
	 */
	@Test(timeout = 30000)
	public void spatialGroupChildren() {
		SpatialGroup group = new SpatialGroup();
		Assert.assertEquals(0.0, group.getPosition().getX(), 1e-9);
		Assert.assertEquals(0.0, group.getPosition().getY(), 1e-9);
		Assert.assertEquals(0.0, group.getPosition().getZ(), 1e-9);
		Assert.assertTrue(group.getElements().isEmpty());

		SpatialElement child = new SpatialElement(new Vector(1, 0, 0));
		group.getElements().add(child);
		Assert.assertEquals(1, group.getElements().size());
		Assert.assertSame(child, group.getElements().get(0));

		List<SpatialElement> replacement = new ArrayList<>();
		replacement.add(new SpatialElement(new Vector(2, 0, 0)));
		replacement.add(new SpatialElement(new Vector(3, 0, 0)));
		group.setElements(replacement);
		Assert.assertEquals(2, group.getElements().size());
	}

	/**
	 * A positioned {@link SpatialGroup} keeps its position, confirming it behaves
	 * as a positioned {@link SpatialElement}.
	 */
	@Test(timeout = 30000)
	public void spatialGroupPosition() {
		SpatialGroup group = new SpatialGroup(new Vector(5, 6, 7));
		Assert.assertEquals(5.0, group.getPosition().getX(), 1e-9);
		Assert.assertEquals(6.0, group.getPosition().getY(), 1e-9);
		Assert.assertEquals(7.0, group.getPosition().getZ(), 1e-9);
	}

	/**
	 * {@link SpatialData#getKey()} is null when no timeseries is present and
	 * mirrors the timeseries key once one is set; the index accessor round-trips.
	 */
	@Test(timeout = 30000)
	public void spatialDataIndexAndKey() {
		SpatialData<StubSpatialTimeseries> empty = new SpatialData<>();
		Assert.assertNull(empty.getKey());
		Assert.assertNull(empty.getTimeseries());

		StubSpatialTimeseries ts = new StubSpatialTimeseries("channel-key");
		SpatialData<StubSpatialTimeseries> data = new SpatialData<>(3, ts);
		Assert.assertEquals(3, data.getIndex());
		Assert.assertSame(ts, data.getTimeseries());
		Assert.assertEquals("channel-key", data.getKey());

		data.setIndex(8);
		Assert.assertEquals(8, data.getIndex());

		data.setTimeseries(null);
		Assert.assertNull(data.getKey());
	}

	/**
	 * {@link SpatialSurface} exposes the element it wraps and rejects ray
	 * operations it does not implement.
	 */
	@Test(timeout = 30000)
	public void spatialSurfaceWrapsElementAndRejectsRayOps() {
		SpatialElement element = new SpatialElement(new Vector(1, 1, 1));
		SpatialSurface surface = new SpatialSurface(element);
		Assert.assertSame(element, surface.getElement());

		try {
			surface.getNormalAt(null);
			Assert.fail("getNormalAt should be unsupported");
		} catch (UnsupportedOperationException expected) {
			// expected
		}

		try {
			surface.intersectAt(null);
			Assert.fail("intersectAt should be unsupported");
		} catch (UnsupportedOperationException expected) {
			// expected
		}
	}
}
