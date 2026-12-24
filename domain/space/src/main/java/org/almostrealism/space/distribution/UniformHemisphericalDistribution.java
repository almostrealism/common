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

package org.almostrealism.space.distribution;

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.Random;

/**
 * Scatters uniformly over the hemisphere on the side of the surface normal, regardless of the
 * incoming direction.
 *
 * <p>A direction uniform over the sphere is computed from two uniform values in {@code [0, 1)}
 * and negated when it is on the far side of the normal
 * ({@link org.almostrealism.geometry.GeometryFeatures#hemisphericalDirection(Producer, Producer)}).
 * The uniform values come from a {@link org.almostrealism.collect.computations.RandomProducer} drawn from the source given to
 * the constructor, so a seeded source reproduces the same directions; whether the values are
 * drawn on the host and supplied to the kernel as an input collection, or computed inside the
 * kernel from the seed, is the application-wide choice of {@code AR_RANDOM}. Callers that have
 * their own uniform values supply them to {@code hemisphericalDirection} directly.</p>
 */
public class UniformHemisphericalDistribution extends DirectionDistribution {
	/** The source the uniform values are drawn from, or {@code null} for the default source. */
	private final Random source;

	/** Creates a distribution that draws from the default random source. */
	public UniformHemisphericalDistribution() { this(null); }

	/**
	 * Creates a distribution that draws from the given source.
	 *
	 * @param source the source the uniform values are drawn from, or {@code null} for the default
	 *               source (unseeded unless configured)
	 */
	public UniformHemisphericalDistribution(Random source) { this.source = source; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Each call draws new uniform values, one pair per direction.</p>
	 */
	@Override
	public CollectionProducer direction(Producer<PackedCollection> in, Producer<PackedCollection> orient) {
		long count = shape(orient).getTotalSizeLong() / 3;
		return hemisphericalDirection(orient, rand(shape((int) count, 2), source));
	}

	@Override
	public String toString() { return "Hemispherical Distribution"; }
}
