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

import org.almostrealism.spatial.SpatialTimeseries;
import org.almostrealism.spatial.SpatialValue;
import org.almostrealism.spatial.TemporalSpatialContext;

import java.util.ArrayList;
import java.util.List;

/**
 * A minimal {@link SpatialTimeseries} fixture that reports a fixed key and is
 * always empty, used by spatial hub and payload tests that only need a
 * timeseries identity.
 */
final class StubSpatialTimeseries implements SpatialTimeseries {
	/** The key reported by this stub timeseries. */
	private final String key;

	/**
	 * Creates a stub timeseries with the given key.
	 *
	 * @param key the key to report
	 */
	StubSpatialTimeseries(String key) {
		this.key = key;
	}

	@Override
	public String getKey() { return key; }

	@Override
	public List<SpatialValue> elements(TemporalSpatialContext context) { return new ArrayList<>(); }

	@Override
	public double getDuration(TemporalSpatialContext context) { return 0.0; }

	@Override
	public boolean isEmpty() { return true; }
}
