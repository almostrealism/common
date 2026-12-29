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

package org.almostrealism.space.distribution;

import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.GeometryFeatures;
import org.almostrealism.space.Length;
import org.almostrealism.stats.SphericalProbabilityDistribution;

/**
 * A {@link SphericalProbabilityDistribution} that chooses an outgoing direction at a surface and
 * scales it by a multiplier.
 *
 * <p>Both arguments to {@link #getSample(Producer, Producer)} are unit vectors: {@code in} points
 * from the surface back towards where the photon came from, and {@code orient} is the surface
 * normal on the same side as {@code in}. Each may be one vector, shaped {@code (3)}, or a batch of
 * vectors, shaped {@code (N, 3)}: the outgoing direction is a computation over them
 * ({@link #direction(Producer, Producer)}), so the directions of a whole batch of photons are
 * chosen by one kernel and nothing is computed on the host.</p>
 */
public abstract class DirectionDistribution implements SphericalProbabilityDistribution, Length,
		CodeFeatures, GeometryFeatures {
	/** The factor every sampled direction is scaled by. */
	private double multiplier = 1.0;

	/**
	 * Returns the computation of the outgoing direction, before it is scaled by the multiplier.
	 *
	 * @param in     the unit vector from the surface towards the photon's origin, shaped
	 *               {@code (3)} or {@code (N, 3)}
	 * @param orient the unit surface normal on the same side as {@code in}, with the shape of
	 *               {@code in}
	 * @return the outgoing direction, with the shape of {@code orient}
	 */
	public abstract CollectionProducer direction(Producer<PackedCollection> in, Producer<PackedCollection> orient);

	/**
	 * {@inheritDoc}
	 *
	 * <p>This is the {@link #direction(Producer, Producer) direction} scaled by the
	 * {@link #getMultiplier() multiplier}.</p>
	 */
	@Override
	public Producer<PackedCollection> getSample(Producer<PackedCollection> in, Producer<PackedCollection> orient) {
		CollectionProducer d = direction(in, orient);
		return multiplier == 1.0 ? d : d.multiply(multiplier);
	}

	@Override
	public double getMultiplier() { return multiplier; }

	@Override
	public void setMultiplier(double m) { this.multiplier = m; }
}
