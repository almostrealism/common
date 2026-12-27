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

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;

/**
 * Builds and combines the intersections that {@link Volume#intersection} computes: a distance
 * and a hit flag, shaped {@code (2)}.
 *
 * @author Michael Murray
 */
public interface VolumeFeatures extends CollectionFeatures {
	/**
	 * Returns an intersection at the given distance that is a hit where the given flag is
	 * {@code 1} and a miss where it is {@code 0}.
	 *
	 * @param distance the distance, shaped {@code (1)}
	 * @param hit      the flag, shaped {@code (1)}
	 * @return the intersection, shaped {@code (2)}
	 */
	default CollectionProducer intersectionAt(CollectionProducer distance, CollectionProducer hit) {
		return concat(shape(2), distance, c(1.0)).multiply(hit);
	}

	/**
	 * Returns the intersection of the given candidates that is nearest: the hit with the smallest
	 * distance, or a miss when none of them is a hit. A volume made of several parts (faces,
	 * walls) intersects a line where the nearest of its parts does.
	 *
	 * <p>The candidates are ranked by distance, with every miss ranked at one more than twice the
	 * largest distance among the candidates, and the {@link #indexOfMin(Producer) first} of the
	 * lowest is selected. No distance is negative, so a miss ranks behind every hit at any
	 * magnitude, where one more than a large distance would round to it. The selected candidate is
	 * returned as it is, with its own hit flag, so whether the result is a hit never depends on
	 * the value a miss is ranked at.</p>
	 *
	 * @param candidates the intersections to choose from, each shaped {@code (2)}; at least one
	 * @return the nearest intersection, shaped {@code (2)}
	 */
	default CollectionProducer nearest(CollectionProducer... candidates) {
		if (candidates.length == 1) return candidates[0];

		CollectionProducer all = concat(candidates).reshape(candidates.length, 2);
		CollectionProducer distances = subset(shape(candidates.length, 1), all, 0, 0);
		CollectionProducer hits = subset(shape(candidates.length, 1), all, 0, 1);
		CollectionProducer missed = max(distances.reshape(candidates.length)).multiply(2.0).add(1.0);

		CollectionProducer ranks = greaterThan(hits, c(0.0), distances, missed);
		return rows(shape(2), all, indexOfMin(ranks.reshape(candidates.length)));
	}
}
