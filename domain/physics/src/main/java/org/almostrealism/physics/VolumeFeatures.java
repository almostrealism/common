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
	 * The distance a missed candidate is pushed to by {@link #nearest(CollectionProducer...)} so
	 * that any hit is nearer. It is far beyond any distance in a simulated scene and well within
	 * the range of single precision.
	 */
	double UNREACHABLE = 1.0e30;

	/**
	 * Returns an intersection at the given distance that is a hit where the given flag is
	 * {@code 1} and a miss where it is {@code 0}.
	 *
	 * @param distance the distance, shaped {@code (1)}
	 * @param hit      the flag, shaped {@code (1)}
	 * @return the intersection, shaped {@code (2)}
	 */
	default CollectionProducer intersectionAt(CollectionProducer distance, CollectionProducer hit) {
		return concat(shape(2), distance.multiply(hit), hit);
	}

	/**
	 * Returns the intersection of the given candidates that is nearest: the hit with the smallest
	 * distance, or a miss when none of them is a hit. A volume made of several parts (faces,
	 * walls) intersects a line where the nearest of its parts does. The choice is a chain of
	 * element-wise minima, so it needs no reduction and composes into any kernel.
	 *
	 * @param candidates the intersections to choose from, each shaped {@code (2)}; at least one
	 * @return the nearest intersection, shaped {@code (2)}
	 */
	default CollectionProducer nearest(CollectionProducer... candidates) {
		if (candidates.length == 1) return candidates[0];

		CollectionProducer key = null;
		for (CollectionProducer candidate : candidates) {
			CollectionProducer distance = subset(shape(1), candidate, 0);
			CollectionProducer miss = subset(shape(1), candidate, 1).multiply(-1.0).add(1.0);
			CollectionProducer candidateKey = distance.add(miss.multiply(UNREACHABLE));
			key = key == null ? candidateKey : min(key, candidateKey);
		}

		return intersectionAt(key, greaterThan(c(UNREACHABLE / 2.0), key, c(1.0), c(0.0)));
	}
}
