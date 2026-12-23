/*
 * Copyright 2020 Michael Murray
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

package org.almostrealism.space;

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.Intersectable;
import org.almostrealism.geometry.Ray;

/**
 * Similar to {@link Intersectable}, implementors of {@link DistanceEstimator} provide
 * an estimated distance along a {@link Ray} that could lead to an intersection.
 *
 * <p>The estimate is a computation over a ray producer, {@link #estimateDistance(Producer)},
 * so that it can be composed with the rest of a graph: a ray-marching loop advances the ray
 * origin by each estimate and asks for the next one, and the whole march is one graph rather
 * than one evaluation per step. {@link #estimateDistance(Ray)} evaluates that computation for
 * a single ray, for callers at a host boundary.</p>
 *
 * @author Michael Murray
 */
public interface DistanceEstimator {
	/**
	 * Returns a computation of the estimated distance along the given ray to the nearest
	 * potential surface intersection.
	 *
	 * @param ray the ray to estimate against, as a {@link Ray}-shaped producer (origin then
	 *            direction)
	 * @return the estimated distance, shaped {@code (1)} (may be an underestimate; negative
	 *         values indicate no intersection)
	 */
	CollectionProducer estimateDistance(Producer<PackedCollection> ray);

	/**
	 * Evaluates {@link #estimateDistance(Producer)} for a single ray. This is a convenience for
	 * callers at a host boundary; code that estimates distances repeatedly, such as a march,
	 * composes the producer form instead.
	 *
	 * @param r the ray to estimate against
	 * @return an estimated distance value (may be an underestimate; negative values indicate no intersection)
	 */
	// TODO(review): DistanceEstimationLightingEngine still calls this per march step, building and evaluating a graph each time
	default double estimateDistance(Ray r) {
		return estimateDistance(CollectionFeatures.getInstance().cp(r)).evaluate().toDouble();
	}
}
