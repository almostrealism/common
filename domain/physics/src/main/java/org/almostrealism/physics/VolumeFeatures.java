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

package org.almostrealism.physics;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.VectorFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * Builds and combines the intersections that {@link Volume#intersection} computes: a distance
 * and a hit flag, shaped {@code (2)}, and maps between the points of a flat rectangle and their
 * surface coordinates for the volumes and lights that have such a surface.
 *
 * @author Michael Murray
 */
public interface VolumeFeatures extends VectorFeatures {
	/**
	 * The distance that {@link #indexOfNearest} adds to every distance it compares. It is far
	 * below the rounding of any distance between surfaces, and its reciprocal is representable in
	 * single precision.
	 */
	double NEAREST_DISTANCE = 1e-30;

	/**
	 * Returns an intersection at the given distance that is a hit where the given flag is
	 * {@code 1} and a miss where it is {@code 0}. The distance of a miss is zero, whatever was
	 * computed for it: a line that never meets a surface may have no finite distance to it.
	 *
	 * @param distance the distance, shaped {@code (1)}
	 * @param hit      the flag, shaped {@code (1)}
	 * @return the intersection, shaped {@code (2)}
	 */
	default CollectionProducer intersectionAt(CollectionProducer distance, CollectionProducer hit) {
		return concat(shape(2), greaterThan(hit, c(0.0), distance, c(0.0)), hit);
	}

	/**
	 * Returns the intersection of the given candidates that is nearest: the hit with the smallest
	 * distance, or a miss when none of them is a hit. A volume made of several parts (faces,
	 * walls) intersects a line where the {@link #indexOfNearest nearest} of its parts does. The
	 * selected candidate is returned as it is, with its own hit flag.
	 *
	 * @param candidates the intersections to choose from, each shaped {@code (2)}; at least one
	 * @return the nearest intersection, shaped {@code (2)}
	 */
	default CollectionProducer nearest(CollectionProducer... candidates) {
		if (candidates.length == 1) return candidates[0];

		CollectionProducer all = concat(candidates).reshape(candidates.length, 2);
		return rows(shape(2), all, indexOfNearest(slice(1, 0, 1, all), slice(1, 1, 1, all)));
	}

	/**
	 * Returns the index of the smallest distance among the eligible candidates, or of the
	 * smallest distance of all when none is eligible.
	 *
	 * <p>An ineligible candidate is ranked by its distance and an eligible one by the negative
	 * reciprocal of its distance, and the {@link #indexOfMin(Producer) first} of the lowest is
	 * selected. The negative reciprocal grows with the distance and keeps its relative precision,
	 * and it is below zero, so every eligible candidate ranks ahead of every ineligible one at any
	 * magnitude. {@link #NEAREST_DISTANCE} is added to each distance before the reciprocal, so
	 * that the rank of a distance of zero is finite.</p>
	 *
	 * @param distances the distance of every candidate, none of them negative
	 * @param eligible  {@code 1} for each candidate that may be selected and {@code 0} for the
	 *                  others, with as many values as {@code distances}
	 * @return the index of the selected candidate, shaped {@code (1)}
	 */
	default CollectionProducer indexOfNearest(Producer<PackedCollection> distances,
											  Producer<PackedCollection> eligible) {
		TraversalPolicy candidates = shape(shape(distances).getTotalSize());
		CollectionProducer distance = c(distances).reshape(candidates);
		return indexOfMin(greaterThan(c(eligible).reshape(candidates), c(0.0),
				c(-1.0).divide(distance.add(NEAREST_DISTANCE)), distance));
	}

	/**
	 * Returns points on a flat rectangle centred on the origin from their surface coordinates:
	 * {@code u} runs along the across axis over the width and {@code v} down the up axis over the
	 * height.
	 *
	 * @param uv     the surface coordinates, shaped {@code (2)} or {@code (N, 2)}
	 * @param across the unit vector along the width, shaped {@code (3)}
	 * @param up     the unit vector along the height, shaped {@code (3)}
	 * @param width  the width of the rectangle
	 * @param height the height of the rectangle
	 * @return the points, shaped {@code (3)} or {@code (N, 3)}
	 */
	default CollectionProducer rectanglePoints(Producer<PackedCollection> uv, Producer<PackedCollection> across,
											   Producer<PackedCollection> up, double width, double height) {
		TraversalPolicy shape = shape(uv);
		int count = shape.getTotalSize() / 2;
		CollectionProducer coordinates = c(uv).reshape(count, 2);
		CollectionProducer u = slice(1, 0, 1, coordinates).subtract(0.5).multiply(width);
		CollectionProducer v = slice(1, 1, 1, coordinates).multiply(-1.0).add(0.5).multiply(height);
		CollectionProducer points = scale(repeat(count, across).reshape(count, 3), u)
				.add(scale(repeat(count, up).reshape(count, 3), v));
		return shape.getDimensions() == 1 ? points.reshape(3) : points;
	}

	/**
	 * Returns the surface coordinates of a point on a flat rectangle centred on the origin, the
	 * inverse of {@link #rectanglePoints}.
	 *
	 * @param point  the point, shaped {@code (3)}
	 * @param across the unit vector along the width, shaped {@code (3)}
	 * @param up     the unit vector along the height, shaped {@code (3)}
	 * @param width  the width of the rectangle
	 * @param height the height of the rectangle
	 * @return the surface coordinates, shaped {@code (2)}
	 */
	default CollectionProducer rectangleCoordinates(Producer<PackedCollection> point, Producer<PackedCollection> across,
													Producer<PackedCollection> up, double width, double height) {
		return concat(shape(2), dotProduct(point, across).divide(width).add(0.5),
				dotProduct(point, up).divide(height).multiply(-1.0).add(0.5));
	}
}
