/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.geometry;

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.ArrayList;
import java.util.List;

/**
 * Finds the closest intersection point among multiple surfaces for a given ray.
 * This class is central to ray tracing, where rays must be tested against many
 * surfaces to find the nearest hit point.
 *
 * <p>The selection is a computation graph over each operand's {@link ContinuousField#getDistance()},
 * so any {@link ContinuousField} (including another {@link ClosestIntersection}) is a valid operand.
 * The nearest non-negative distance wins, and the earliest operand wins a tie.</p>
 *
 * <p>Usage example:</p>
 * <pre>{@code
 * List<Intersectable<PackedCollection>> surfaces = scene.getSurfaces();
 * ClosestIntersection closest = new ClosestIntersection(ray, surfaces);
 * Producer<Ray> hitNormal = closest.get(0);  // Gets intersection position and normal
 * }</pre>
 *
 * @author Michael Murray
 * @see Intersectable
 * @see ContinuousField
 */
public class ClosestIntersection extends ArrayList<Producer<PackedCollection>>
		implements ContinuousField, RayFeatures {
	/** Distance used in place of a miss while comparing candidates. */
	private static final double MISS = 1e30;

	/** The collection of surface intersection fields to test against. */
	private final List<ContinuousField> s;

	/** The distance to the closest intersection, or -1 when no operand is hit. */
	private final Producer<PackedCollection> distance;

	/**
	 * Constructs a ClosestIntersection finder for the given ray and surfaces.
	 *
	 * @param ray the ray to test for intersections
	 * @param surfaces the collection of surfaces to test against
	 */
	public ClosestIntersection(Producer<Ray> ray, Iterable<Intersectable> surfaces) {
		s = new ArrayList<>();

		for (Intersectable<?> in : surfaces) {
			ContinuousField f = in.intersectAt(ray);
			if (f != null) s.add(f);
		}

		if (s.isEmpty()) {
			distance = c(-1.0);
			add(c(0.0, 0.0, 0.0, 0.0, 0.0, 0.0));
			return;
		}

		List<CollectionProducer> hits = new ArrayList<>();
		CollectionProducer closest = null;

		for (ContinuousField in : s) {
			Producer<PackedCollection> d = in.getDistance();
			CollectionProducer hit = greaterThan(d, c(0.0), d, c(MISS), true);
			hits.add(hit);
			closest = closest == null ? hit : min(closest, hit);
		}

		Producer<PackedCollection> selected = s.get(s.size() - 1).get(0);
		for (int i = s.size() - 2; i >= 0; i--) {
			selected = lessThan(hits.get(i), closest, s.get(i).get(0), selected, true);
		}

		this.distance = greaterThan(closest, c(MISS / 2), c(-1.0), closest);
		add(selected);
	}

	@Override
	public Producer<PackedCollection> getDistance() { return distance; }

	/**
	 * Returns the surface normal at the closest intersection point.
	 *
	 * @param point the point at which to get the normal (typically the intersection point)
	 * @return a producer for the surface normal vector at the closest intersection
	 */
	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> point) {
		// TODO(review): ShadableIntersection.getNormalAt returns the viewer direction, which shaders read; this now differs
		return direction(get(0));
	}
}
