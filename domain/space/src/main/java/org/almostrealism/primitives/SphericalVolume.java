/*
 * Copyright 2019 Michael Murray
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
import org.almostrealism.geometry.GeometryFeatures;
import org.almostrealism.physics.Volume;
import org.almostrealism.physics.VolumeFeatures;

/**
 * A solid ball centred on the origin, for confining an absorber; points on the surface are inside.
 * Unlike {@link Sphere}, it is not a renderable surface.
 *
 * <p>Surface coordinates are latitude and longitude, each scaled to [0, 1]: {@code u} runs from the
 * south pole ({@code z = -radius}) to the north pole, and {@code v} runs once around the
 * {@code z} axis starting from the negative {@code x} axis.</p>
 *
 * @author  Michael Murray
 */
public class SphericalVolume implements Volume<Object>, VolumeFeatures, GeometryFeatures, CodeFeatures {
	/** The radius of the ball. */
	private double radius;

	/** Creates a ball of radius one. */
	public SphericalVolume() { this(1.0); }

	/**
	 * Creates a ball of the given radius.
	 *
	 * @param radius the radius
	 */
	public SphericalVolume(double radius) { this.radius = radius; }

	/**
	 * Sets the radius of the ball.
	 *
	 * @param r the radius
	 */
	public void setRadius(double r) { this.radius = r; }

	/**
	 * Returns the radius of the ball.
	 *
	 * @return the radius
	 */
	public double getRadius() { return this.radius; }

	/**
	 * A ball carries no value field, so this returns null.
	 *
	 * @param point ignored
	 * @return null
	 */
	@Override
	public Producer getValueAt(Producer point) {
		return null;
	}

	/**
	 * Returns the unit vector from the centre towards the given position.
	 *
	 * @param x the position
	 * @return the outward unit normal
	 */
	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> x) {
		return normalize(x);
	}

	/** A point is inside when its distance from the centre is at most the radius. */
	@Override
	public CollectionProducer containment(Producer<PackedCollection> x) {
		return greaterThan(c(radius * radius), lengthSq(x), c(1.0), c(0.0), true);
	}

	/**
	 * Returns the computation of the distance along the given direction, in multiples of its
	 * length, from the given point to the nearest point ahead of it on the surface. The line
	 * {@code p + t d} meets the sphere where {@code g t^2 + 2 b t + c = 0}, with {@code g = d . d},
	 * {@code b = p . d} and {@code c = p . p - r^2}; the nearer of the two roots that is not behind
	 * the point is the hit, and there is none when the discriminant {@code b^2 - g c} is negative.
	 *
	 * @param p the starting point
	 * @param d the direction
	 * @return the distance to the surface and the hit flag
	 */
	@Override
	public CollectionProducer intersection(Producer<PackedCollection> p, Producer<PackedCollection> d) {
		CollectionProducer b = dotProduct(p, d);
		CollectionProducer c = lengthSq(p).subtract(radius * radius);
		CollectionProducer g = lengthSq(d);
		CollectionProducer discriminant = b.multiply(b).subtract(g.multiply(c));
		CollectionProducer meets = greaterThan(discriminant, c(0.0), c(1.0), c(0.0), true);
		CollectionProducer root = sqrt(max(discriminant, c(0.0)));

		CollectionProducer near = b.minus().subtract(root).divide(g);
		CollectionProducer far = b.minus().add(root).divide(g);
		return nearest(
				intersectionAt(near, meets.multiply(greaterThan(near, c(0.0), c(1.0), c(0.0), true))),
				intersectionAt(far, meets.multiply(greaterThan(far, c(0.0), c(1.0), c(0.0), true))));
	}

	/**
	 * Returns the point at the given latitude and longitude, each scaled to [0, 1], on the
	 * surface of the ball.
	 *
	 * @param uv the latitude and longitude
	 * @return the point
	 */
	@Override
	public CollectionProducer spatialCoordinates(Producer<PackedCollection> uv) {
		CollectionProducer latitude = c(uv, 0).subtract(0.5).multiply(Math.PI);
		CollectionProducer longitude = c(uv, 1).subtract(0.5).multiply(2.0 * Math.PI);
		CollectionProducer ring = cos(latitude).multiply(radius);
		return vector(ring.multiply(cos(longitude)), ring.multiply(sin(longitude)), sin(latitude).multiply(radius));
	}

	/**
	 * Returns the latitude and longitude, each scaled to [0, 1], of the direction of the given
	 * point from the centre; the centre itself maps to {@code (0.5, 0.5)}.
	 *
	 * @param xyz the point
	 * @return the latitude and longitude
	 */
	@Override
	public CollectionProducer surfaceCoordinates(Producer<PackedCollection> xyz) {
		CollectionProducer x = c(xyz, 0);
		CollectionProducer y = c(xyz, 1);
		CollectionProducer z = c(xyz, 2);
		CollectionProducer latitude = atan2(z, sqrt(x.multiply(x).add(y.multiply(y))));
		return concat(shape(2), latitude.divide(Math.PI).add(0.5),
				atan2(y, x).divide(2.0 * Math.PI).add(0.5));
	}
}
