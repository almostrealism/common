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

package org.almostrealism.physics;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.Curve;

/**
 * A {@link Volume} represents a region of space in three dimensions
 * bounded by a {@link Curve}. In combination with an instance of
 * {@link org.almostrealism.physics.Absorber}, a {@link Volume}
 * defines a solid object.
 *
 * <p>The geometry of a volume is a set of computations: {@link #containment(Producer)},
 * {@link #intersection(Producer, Producer)}, {@link #surfaceCoordinates(Producer)} and
 * {@link #spatialCoordinates(Producer)} each build a graph over their arguments, so a volume can
 * be composed with the computation that uses it (another volume, a photon step) and optimized
 * together with it. The host forms, {@link #inside(Producer)}, {@link #intersect(Vector, Vector)},
 * {@link #getSurfaceCoords(Producer)} and {@link #getSpatialCoords(double[])}, evaluate those
 * computations for callers that decide something about a single photon on the host, such as an
 * absorber that chooses whether to keep it.</p>
 *
 * <p>An intersection is shaped {@code (2)}: the distance and a flag that is {@code 1} when the
 * line meets the volume ahead of its starting point and {@code 0} when it does not, in which case
 * the distance is zero, so an intersection never holds a sentinel distance; the host form reports
 * a miss as {@link #MISS}. {@link VolumeFeatures} builds and combines intersections.</p>
 *
 * @author  Michael Murray
 */
public interface Volume<T> extends Curve<T>, CollectionFeatures {
	/**
	 * The distance {@link #intersect(Vector, Vector)} returns when the line does not meet the
	 * volume ahead of its starting point.
	 */
	double MISS = Double.MAX_VALUE - 1.0;

	/**
	 * Returns the computation of whether a point is within this volume.
	 *
	 * @param x the point, shaped {@code (3)}
	 * @return {@code 1} if the point is within this volume and {@code 0} otherwise, shaped
	 *         {@code (1)}
	 */
	CollectionProducer containment(Producer<PackedCollection> x);

	/**
	 * Returns the computation of where the line from the given position along the given direction
	 * first meets this volume ahead of the position: the distance, in multiples of the length of
	 * the direction, and a flag that says whether it meets the volume at all.
	 *
	 * @param p the position, shaped {@code (3)}
	 * @param d the direction, shaped {@code (3)}
	 * @return the distance and the flag, shaped {@code (2)}
	 */
	CollectionProducer intersection(Producer<PackedCollection> p, Producer<PackedCollection> d);

	/**
	 * Returns the computation of the 2D coordinates on the surface of this volume at the specified
	 * point in 3D.
	 *
	 * @param xyz the position in spatial coordinates, shaped {@code (3)}
	 * @return {@code (u, v)}, the position in surface coordinates (between 0.0 and 1.0)
	 */
	CollectionProducer surfaceCoordinates(Producer<PackedCollection> xyz);

	/**
	 * Returns the computation of the 3D coordinates on the surface of this volume at the specified
	 * point in 2D surface coordinates.
	 *
	 * @param uv the position in surface coordinates (between 0.0 and 1.0), shaped {@code (2)}
	 * @return the position in spatial coordinates, shaped {@code (3)}
	 */
	CollectionProducer spatialCoordinates(Producer<PackedCollection> uv);

	/**
	 * Checks if a point is within this volume, by evaluating {@link #containment(Producer)}.
	 *
	 * @param x  {x, y, z} - The point in space to test.
	 * @return  True if the point is within this volume, false otherwise.
	 */
	default boolean inside(Producer<PackedCollection> x) {
		return containment(x).evaluate().toDouble(0) != 0.0;
	}

	/**
	 * Evaluates {@link #intersection(Producer, Producer)}: the distance along the line defined by
	 * the specified position and direction vectors at which the line meets this volume.
	 *
	 * @param p  The position.
	 * @param d  The direction.
	 * @return  The distance, or {@link #MISS} if the line does not meet the volume ahead of the
	 *          position.
	 */
	default double intersect(Vector p, Vector d) {
		PackedCollection result = intersection(cp(p), cp(d)).evaluate();
		return result.toDouble(1) == 0.0 ? MISS : result.toDouble(0);
	}

	/**
	 * Evaluates {@link #surfaceCoordinates(Producer)}.
	 *
	 * <p>A constant position is evaluated first and read from memory, as
	 * {@link #getSpatialCoords(double[])} reads its coordinates, so that the computation has the
	 * same structure for every constant position and simplifications of constant operands do not
	 * evaluate parts of it while the graph is built.</p>
	 *
	 * @param xyz  {x, y, z} - Position in spatial coordinates.
	 * @return  {u, v} - Position in surface coordinates (u,v between 0.0 and 1.0).
	 */
	default double[] getSurfaceCoords(Producer<PackedCollection> xyz) {
		Producer<PackedCollection> position = xyz.isConstant() ? cp(xyz.evaluate()) : xyz;
		return surfaceCoordinates(position).evaluate().toArray();
	}

	/**
	 * Evaluates {@link #spatialCoordinates(Producer)}.
	 *
	 * <p>The coordinates are evaluated first and read from memory rather than embedded in the
	 * graph as constants, so the computation has the same structure whatever the coordinates
	 * are, and simplifications of constant operands do not evaluate parts of it while the graph
	 * is built. The evaluated coordinates are released once the result is read.</p>
	 *
	 * @param uv  {u, v} - Position in surface coordinates (u,v between 0.0 and 1.0).
	 * @return  {x, y, z} - Position in spatial coordinates.
	 */
	default double[] getSpatialCoords(double[] uv) {
		try (PackedCollection coordinates = c(uv).evaluate()) {
			return spatialCoordinates(cp(coordinates)).evaluate().toArray();
		}
	}
}
