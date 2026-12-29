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
import io.almostrealism.uml.Nameable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.stats.SphericalProbabilityDistribution;

/**
 * Sums one sample from each of several child distributions. The sum is normalized by default,
 * which {@link #setNormalizeResult(boolean)} can turn off.
 *
 * @author  Michael Murray
 */
public class OverlayBRDF extends DirectionDistribution implements Nameable {
	/** The distributions whose samples are summed. */
	private final SphericalProbabilityDistribution[] children;

	/** Whether the summed sample is normalized. */
	private boolean norm = true;

	/** The name of this distribution. */
	private String name;

	/**
	 * Creates an overlay of the given distributions.
	 *
	 * @param children the distributions whose samples are summed
	 */
	public OverlayBRDF(SphericalProbabilityDistribution[] children) {
		this.children = children;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>This is the sum of one {@link SphericalProbabilityDistribution#getSample(Producer, Producer)
	 * sample} of each child, normalized when {@link #getNormalizeResult()} is set.</p>
	 */
	@Override
	public CollectionProducer direction(Producer<PackedCollection> in, Producer<PackedCollection> orient) {
		CollectionProducer result = zeros(shape(orient));

		for (SphericalProbabilityDistribution child : children) {
			result = result.add(child.getSample(in, orient));
		}

		return norm ? normalize(result) : result;
	}

	/**
	 * Sets whether the summed sample is normalized.
	 *
	 * @param norm true to normalize the sum
	 */
	public void setNormalizeResult(boolean norm) { this.norm = norm; }

	/**
	 * Returns whether the summed sample is normalized.
	 *
	 * @return true if the sum is normalized
	 */
	public boolean getNormalizeResult() { return this.norm; }

	@Override
	public void setName(String n) { this.name = n; }

	@Override
	public String getName() { return name; }
}
