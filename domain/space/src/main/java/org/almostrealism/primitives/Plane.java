/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.primitives;

import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.physics.Volume;
import org.almostrealism.physics.VolumeFeatures;

/**
 * An infinite-extent physical plane used as a base for absorption and pinhole-camera
 * surfaces.
 *
 * <p>The plane is characterised by its surface normal, an "up" orientation vector,
 * a physical thickness (the absorption slab depth), and width/height extents that
 * bound the active region.  It implements {@link org.almostrealism.physics.Volume}
 * so that photon-absorption physics can query whether a point lies inside the volume.</p>
 *
 * @author  Michael Murray
 */
public class Plane implements Volume<RGB>, VolumeFeatures, CodeFeatures {
	/** Width of the active region (typically in micrometres). */
	protected double w;

	/** Height of the active region (typically in micrometres). */
	protected double h;

	/** Half-thickness of the plane slab used for photon absorption tests. */
	protected double thick = 0.5;

	/** Unit vector pointing "up" across the surface; defines the V axis. */
	protected double[] up;

	/** Unit vector pointing "across" the surface; defined as {@code up} cross {@code normal}. */
	protected double[] across;

	/** Producer that evaluates to the outward surface-normal vector. */
	protected Producer<PackedCollection> normal;
	
	/**
	 * Sets the thickness of the absorption slab.
	 *
	 * @param t  The thickness of the plane (usually measured in micrometers).
	 */
	public void setThickness(double t) { this.thick = t; }

	/**
	 * Returns the thickness of the absorption slab.
	 *
	 * @return  The thickness of the plane (usually measured in micrometers).
	 */
	public double getThickness() { return this.thick; }

	/**
	 * Sets the width of the active region.
	 *
	 * @param w  The width of the plane (usually measured in micrometers).
	 */
	public void setWidth(double w) { this.w = w; }

	/**
	 * Returns the width of the active region (usually measured in micrometers).
	 */
	public double getWidth() { return this.w; }

	/**
	 * Sets the height of the active region.
	 *
	 * @param h  The height of the plane (usually measured in micrometers).
	 */
	public void setHeight(double h) { this.h = h; }

	/**
	 * Returns the height of the active region (usually measured in micrometers).
	 */
	public double getHeight() { return this.h; }

	/**
	 * Sets the outward surface-normal vector for this plane.
	 *
	 * @param p  {x, y, z} - The vector normal to the absorption plane.
	 */
	public void setSurfaceNormal(Producer<PackedCollection> p) {
		this.normal = p; this.across = null;
	}

	/**
	 * Returns the outward surface-normal vector for this plane.
	 *
	 * @return  {x, y, z} - The vector normal to the plane.
	 */
	public Producer<PackedCollection> getSurfaceNormal() { return this.normal; }

	/**
	 * Sets the orientation vector pointing upward across the surface.
	 *
	 * @param p  {x, y, z} - The vector pointing upwards across the surface of this
	 *           absorption plane. This vector must be orthagonal to the surface normal.
	 */
	public void setOrientation(double[] p) { this.up = p; this.across = null; }

	/**
	 * Returns the orientation vector pointing upward across the surface.
	 *
	 * @return  {x, y, z} - The vector pointing upwards across the surface of this
	 *           absorption plane.
	 */
	public double[] getOrientation() { return this.up; }
	
	/**
	 * Returns the vector that points across the surface (i.e., the U axis),
	 * computing it from {@link #up} and {@link #normal} on first call.
	 *
	 * @return the cached across vector
	 * @see #acrossAxis()
	 */
	public double[] getAcross() {
		if (this.across == null)
			this.across = acrossAxis().evaluate().toArray();

		return this.across;
	}

	/**
	 * Returns the up axis as a constant vector.
	 *
	 * @return the up axis, shaped {@code (3)}
	 */
	protected CollectionProducer upAxis() { return vector(up[0], up[1], up[2]); }

	/**
	 * Returns the computation of the across axis, {@code up} cross {@code normal}.
	 *
	 * @return the across axis, shaped {@code (3)}
	 */
	protected CollectionProducer acrossAxis() { return crossProduct(upAxis(), normal); }

	/**
	 * Returns the component of the given point along the given axis. The products of the
	 * components are summed explicitly rather than reduced, so that a query which reads several
	 * projections (an intersection tests containment at both faces, a box compares its walls) is
	 * one kernel instead of one kernel per projection.
	 *
	 * @param x    the point, shaped {@code (3)}
	 * @param axis the axis, shaped {@code (3)}
	 * @return the component, shaped {@code (1)}
	 */
	protected CollectionProducer along(Producer<PackedCollection> x, Producer<PackedCollection> axis) {
		return x(x).multiply(x(axis)).add(y(x).multiply(y(axis))).add(z(x).multiply(z(axis)));
	}

	/**
	 * Returns the signed distance of the given point from the middle of the slab, along the
	 * normal.
	 *
	 * @param x the point, relative to the centre of the plane, shaped {@code (3)}
	 * @return the signed distance, shaped {@code (1)}
	 */
	public CollectionProducer elevation(Producer<PackedCollection> x) {
		return dotProduct(x, normal);
	}

	/**
	 * A point is inside when it is no further from the middle of the slab than its
	 * half-thickness along the normal, half the height along the up axis and half the width
	 * along the across axis.
	 *
	 * @param x the point, relative to the centre of the plane
	 * @return {@code 1} inside and {@code 0} outside
	 */
	@Override
	public CollectionProducer containment(Producer<PackedCollection> x) {
		return within(abs(elevation(x)), this.thick)
				.multiply(within(abs(dotProduct(x, upAxis())), this.h / 2.0))
				.multiply(within(abs(dotProduct(x, acrossAxis())), this.w / 2.0));
	}

	/**
	 * Returns {@code 1} where the given value is at most the given limit and {@code 0} elsewhere.
	 *
	 * @param value the value, shaped {@code (1)}
	 * @param limit the limit
	 * @return the flag, shaped {@code (1)}
	 */
	private CollectionProducer within(CollectionProducer value, double limit) {
		return greaterThan(c(limit), value, c(1.0), c(0.0), true);
	}

	/**
	 * Returns the computation of the distance along the given direction, in multiples of its
	 * length, from the given point to the nearest face of the slab ahead of it within the active
	 * region. A direction parallel to the slab meets neither face.
	 *
	 * @param p the starting point
	 * @param d the direction
	 * @return the distance to the nearest face and the hit flag
	 */
	@Override
	public CollectionProducer intersection(Producer<PackedCollection> p, Producer<PackedCollection> d) {
		CollectionProducer a = elevation(p);
		CollectionProducer b = elevation(d);
		CollectionProducer crosses = greaterThan(abs(b), c(0.0), c(1.0), c(0.0));
		CollectionProducer rate = b.add(crosses.multiply(-1.0).add(1.0));

		return nearest(face(p, d, a, rate, crosses, 1.0), face(p, d, a, rate, crosses, -1.0));
	}

	/**
	 * Returns the hit on one face of the slab: it counts if it is ahead of the starting point and
	 * within the active region. The region is tested at the hit moved half way back towards the
	 * middle of the slab, so that the test does not depend on rounding at the face itself.
	 *
	 * @param p       the starting point
	 * @param d       the direction
	 * @param a       the elevation of the starting point along the normal
	 * @param rate    the rate of change of the elevation along the direction, replaced by one where
	 *                the direction is parallel to the slab so that the distance stays finite
	 * @param crosses {@code 1} where the direction is not parallel to the slab
	 * @param side    {@code 1} for the face on the side the normal points to, {@code -1} for the
	 *                other
	 * @return the hit, shaped {@code (2)}
	 */
	private CollectionProducer face(Producer<PackedCollection> p, Producer<PackedCollection> d,
									CollectionProducer a, CollectionProducer rate,
									CollectionProducer crosses, double side) {
		CollectionProducer t = a.multiply(-1.0).add(side * this.thick).divide(rate);
		CollectionProducer probe = c(p).add(c(d).multiply(t))
				.subtract(c(normal).multiply(side * this.thick / 2.0));
		CollectionProducer hit = greaterThan(t, c(0.0), c(1.0), c(0.0), true)
				.multiply(containment(probe)).multiply(crosses);
		return intersectionAt(t, hit);
	}

	@Override
	public Producer getValueAt(Producer point) { return null; }

	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> x) { return normal; }

	/**
	 * Returns the point at the given surface coordinates: {@code u} runs along the across axis over
	 * the width and {@code v} down the up axis over the height, both centred on the plane.
	 *
	 * @param uv the surface coordinates
	 * @return the point
	 */
	@Override
	public CollectionProducer spatialCoordinates(Producer<PackedCollection> uv) {
		return acrossAxis().multiply(c(uv, 0).subtract(0.5).multiply(this.w))
				.add(upAxis().multiply(c(uv, 1).multiply(-1.0).add(0.5).multiply(this.h)));
	}

	/**
	 * Returns the surface coordinates of the given point, the inverse of
	 * {@link #spatialCoordinates(Producer)} for points on the plane.
	 *
	 * @param xyz the point
	 * @return the surface coordinates
	 */
	@Override
	public CollectionProducer surfaceCoordinates(Producer<PackedCollection> xyz) {
		return concat(shape(2), dotProduct(xyz, acrossAxis()).divide(this.w).add(0.5),
				dotProduct(xyz, upAxis()).divide(this.h).multiply(-1.0).add(0.5));
	}
}
