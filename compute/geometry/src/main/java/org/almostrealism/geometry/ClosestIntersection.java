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
import java.util.function.Function;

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

	/** Each operand's distance, with a miss replaced by {@link #MISS}. */
	private final List<CollectionProducer> hits;

	/** The smallest of {@link #hits}, or null when there are no operands. */
	private final CollectionProducer closest;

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

		hits = new ArrayList<>();

		if (s.isEmpty()) {
			closest = null;
			distance = c(-1.0);
			add(c(0.0, 0.0, 0.0, 0.0, 0.0, 0.0));
			return;
		}

		CollectionProducer nearest = null;

		for (ContinuousField in : s) {
			Producer<PackedCollection> d = in.getDistance();
			CollectionProducer hit = greaterThan(d, c(0.0), d, c(MISS), true);
			hits.add(hit);
			nearest = nearest == null ? hit : min(nearest, hit);
		}

		this.closest = nearest;
		this.distance = greaterThan(closest, c(MISS / 2), c(-1.0), closest);
		add(select(in -> in.get(0)));
	}

	/**
	 * Builds the graph that yields, for the closest operand, the value the given function
	 * produces from that operand; the earliest operand wins a tie.
	 *
	 * @param value the per-operand value to select from
	 * @return a producer for the closest operand's value
	 */
	private Producer<PackedCollection> select(Function<ContinuousField, Producer<PackedCollection>> value) {
		Producer<PackedCollection> selected = value.apply(s.get(s.size() - 1));
		for (int i = s.size() - 2; i >= 0; i--) {
			selected = lessThan(hits.get(i), closest, value.apply(s.get(i)), selected, true);
		}

		return selected;
	}

	@Override
	public Producer<PackedCollection> getDistance() { return distance; }

	/**
	 * Returns the closest operand's own {@link ContinuousField#getNormalAt} at the given
	 * point, so a shader reads the same quantity whether the intersection it receives is a
	 * single surface's or the closest of several.
	 *
	 * @param point the point at which to get the normal (typically the intersection point)
	 * @return a producer for the closest operand's normal, or a zero vector when there are
	 *         no operands
	 */
	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> point) {
		if (s.isEmpty()) return c(0.0, 0.0, 0.0);
		return select(in -> in.getNormalAt(point));
	}
}
