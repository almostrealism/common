/*
 * Copyright 2017 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.algebra;

import org.almostrealism.collect.CollectionProducer;

/**
 * Interface for objects that contain a collection of particle positions (vertices).
 *
 * <p>
 * {@link ParticleGroup} provides the computation of the particle positions, shaped
 * {@code (N, 3)}, where each row is a single particle's 3D coordinates {x, y, z}. The positions
 * are a computation rather than an array so that a consumer can compose them with the rest of its
 * graph; only the top of the call stack evaluates them. This interface is typically used in:
 * <ul>
 *   <li>Particle systems and simulations</li>
 *   <li>Point cloud representations</li>
 *   <li>Geometry and mesh processing</li>
 *   <li>Physics simulations</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * public class SimpleParticleSystem implements ParticleGroup, CollectionFeatures {
 *     private final PackedCollection particles;
 *
 *     public SimpleParticleSystem(int count) {
 *         particles = new PackedCollection(shape(count, 3));
 *     }
 *
 *     public CollectionProducer getParticleVertices() {
 *         return cp(particles);
 *     }
 * }
 *
 * // Usage: the positions compose with further computation
 * CollectionProducer centred = group.getParticleVertices().subtract(cp(centre));
 * }</pre>
 *
 * @author  Michael Murray
 * @see Vector
 */
public interface ParticleGroup {
	/**
	 * Returns the computation of the particle positions.
	 *
	 * @return the particle vertices, shaped {@code (N, 3)}, where each row is {x, y, z}
	 */
	CollectionProducer getParticleVertices();
}
