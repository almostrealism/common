/*
 * Copyright 2020 Michael Murray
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

package org.almostrealism.color;

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.BoundingSolid;
import org.almostrealism.geometry.Intersectable;

/**
 * The {@link ShadableSurface} interface is implemented by any 3d object which may be
 * intersected by a 3d ray. These objects must supply methods for calculating
 * ray-surface intersections.
 */
public interface ShadableSurface extends ShadableCurve, Intersectable<PackedCollection> {
	/**
	 * Returns true if the front side of this Surface object should be shaded.
	 * The "front side" is the side that the Vector object returned by the
	 * {@link #getNormalAt(io.almostrealism.relation.Producer)} method for this
	 * {@link ShadableSurface} points outward from.
	 */
	boolean getShadeFront();
	
	/**
	 * Returns true if the back side of this Surface object should be shaded.
	 * The "back side" is the side that the vector opposite the Vector object
	 * returned by the {@link #getNormalAt(io.almostrealism.relation.Producer)}
	 * method for this {@link ShadableSurface} points outward from.
	 */
	boolean getShadeBack();

	/**
	 * Return a {@link BoundingSolid} that represents the minimum bounded
	 * solid that contains this {@link ShadableSurface}.
	 * Returns null for certain types of {@link ShadableSurface} objects
	 * which do not have measurable bounds. E.g. Plane.
	 */
	BoundingSolid calculateBoundingSolid();

	/**
	 * Returns the distance from a point to the nearest point of this {@link ShadableSurface},
	 * which is zero for a point on the surface. Like {@link #calculateBoundingSolid()}, this
	 * returns null for a {@link ShadableSurface} that does not supply its distance.
	 *
	 * @param point  the point, in the same space as the argument of
	 *               {@link #getNormalAt(io.almostrealism.relation.Producer)}
	 * @return a producer for the unsigned distance, or null if it is unknown
	 */
	default Producer<PackedCollection> distanceTo(Producer<PackedCollection> point) { return null; }
}
