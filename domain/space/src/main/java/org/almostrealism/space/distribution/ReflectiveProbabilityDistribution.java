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

/**
 * A perfect mirror: the outgoing direction is the reflection of the incoming one about the
 * surface normal, {@code 2 (in . orient) orient - in}, normalized
 * (see {@link org.almostrealism.geometry.GeometryFeatures#reflect(Producer, Producer)}).
 *
 * @author  Michael Murray
 */
public class ReflectiveProbabilityDistribution extends DirectionDistribution {
	@Override
	public CollectionProducer direction(Producer<PackedCollection> in, Producer<PackedCollection> orient) {
		return normalize(reflect(in, orient));
	}

	@Override
	public String toString() { return "Reflective Distribution"; }
}
