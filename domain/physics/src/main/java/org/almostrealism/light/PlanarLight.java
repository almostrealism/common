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

package org.almostrealism.light;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.algebra.VectorFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.Light;
import org.almostrealism.color.PointLight;
import org.almostrealism.color.RGB;
import org.almostrealism.color.RGBFeatures;
import org.almostrealism.color.SurfaceLight;
import org.almostrealism.geometry.Locatable;

/**
 * A planar area light source that emits photons from a rectangular surface.
 * <p>
 * The {@code PlanarLight} models a flat luminaire with configurable width, height,
 * surface normal, and orientation vector. Emission positions are sampled uniformly
 * across the plane, and emission directions are either normal to the surface or
 * distributed over a hemisphere (based on the {@code lightProp} flag).
 * </p>
 */
public class PlanarLight extends LightBulb implements SurfaceLight, Locatable, VectorFeatures, RGBFeatures {
	/** Width of the emission plane in scene units (typically micrometers). */
	private double w;

	/** Height of the emission plane in scene units (typically micrometers). */
	private double h;

	/** Unit vector normal to the plane surface, pointing in the primary emission direction. */
	private Vector normal;

	/** Vector pointing upward across the plane surface; {@link #across()} is derived from this. */
	private Vector up;

	/** When {@code true}, emission directions are distributed over a hemisphere; otherwise normal only. */
	private boolean lightProp = false;

	/** Optional color tint applied to all light samples produced by this planar light. */
	private RGB color;

	/** World-space location of the center of this planar light. */
	private Vector location;
	
	/**
	 * Sets the width of the planar light (usually measured in micrometers).
	 *
	 * @param w  The width of the planar light (usually measured in micrometers).
	 */
	public void setWidth(double w) { this.w = w; }

	/**
	 * Returns the width of the planar light (usually measured in micrometers).
	 */
	public double getWidth() { return this.w; }

	/**
	 * Sets the height of the planar light (usually measured in micrometers).
	 *
	 * @param h  The height of the planar light (usually measured in micrometers).
	 */
	public void setHeight(double h) { this.h = h; }

	/**
	 * Returns the height of the planar light (usually measured in micrometers).
	 */
	public double getHeight() { return this.h; }

	/**
	 * Sets the vector normal to the absorption plane.
	 *
	 * @param p  {x, y, z} - The vector normal to the absorption plane.
	 */
	public void setSurfaceNormal(Vector p) { this.normal = p; }

	/**
	 * Returns the vector normal to the absorption plane.
	 *
	 * @return  {x, y, z} - The vector normal to the absorption plane.
	 */
	public Vector getSurfaceNormal() { return this.normal; }

	/**
	 * Sets the vector pointing upwards across the surface of this absorption plane.
	 *
	 * @param p  {x, y, z} - The vector pointing upwards across the surface of this
	 *           absorption plane. This vector must be orthagonal to the surface normal.
	 */
	public void setOrientation(Vector p) { this.up = p; }

	/**
	 * Returns the vector pointing upwards across the surface of this absorption plane.
	 *
	 * @return  {x, y, z} - The vector pointing upwards across the surface of this
	 *           absorption plane.
	 */
	public Vector getOrientation() { return this.up; }

	/**
	 * Sets whether light emission direction is distributed over a hemisphere or is normal only.
	 *
	 * @param t  true sets the direction of light to be in a uniform semisphere
	 * 			 normal to the plane. false sets the direction to be normal to
	 *           the plane.
	 */
	public void setLightPropagation(boolean t) { this.lightProp = t; }
	
	public boolean getLightPropagation() { return this.lightProp; }

	@Override
	public Producer<PackedCollection> getColorAt(Producer<PackedCollection> point) {
		return v(getColor());
	}

	/**
	 * Returns the direction of the next photon: the surface normal, or, when
	 * {@link #setLightPropagation(boolean) light propagation} is over a hemisphere, a direction
	 * uniform over the hemisphere on the side of the normal.
	 */
	@Override
	public Producer<PackedCollection> emit() {
		super.last += super.delta;
		return this.lightProp ?
				hemisphericalDirection(v(this.normal), rand(shape(1, 2))) : v(this.normal);
	}

	/** Returns the surface normal, which is the same everywhere on this light. */
	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> x) { return v(this.normal); }

	/** Returns the vector across the surface, the cross product of the orientation and the normal. */
	private CollectionProducer across() { return crossProduct(v(this.up), v(this.normal)); }

	/**
	 * Returns a point uniform over the surface, relative to the location of this light, computed
	 * from new uniform surface coordinates on each call.
	 */
	@Override
	public Producer<PackedCollection> getEmitPosition() {
		return spatialCoordinates(rand(shape(2)));
	}

	/**
	 * Returns points on the surface, relative to the location of this light, from their surface
	 * coordinates, the inverse of {@link #surfaceCoordinates(Producer)}.
	 *
	 * @param uv the surface coordinates, shaped {@code (2)}, or {@code (N, 2)} for many points
	 * @return the point, shaped {@code (3)}, or {@code (N, 3)} for many
	 */
	@Override
	public CollectionProducer spatialCoordinates(Producer<PackedCollection> uv) {
		return rectanglePoints(uv, across(), v(this.up), this.w, this.h);
	}

	/** Returns the surface coordinates of a point relative to the location of this light. */
	@Override
	public CollectionProducer surfaceCoordinates(Producer<PackedCollection> xyz) {
		return rectangleCoordinates(xyz, across(), v(this.up), this.w, this.h);
	}

	@Override
	public void setIntensity(double intensity) { }

	@Override
	public double getIntensity() { return 1.0; }

	@Override
	public void setColor(RGB color) { this.color = color; }

	@Override
	public RGB getColor() { return this.color; }

	@Override
	public void setLocation(Vector l) { this.location = l; }

	/**
	 * Returns point lights at random positions on the surface of this light, each carrying an
	 * equal share of its intensity. The positions of all samples are one computation, the
	 * {@link #spatialCoordinates(Producer) spatial coordinates} of a batch of random surface
	 * coordinates offset by the location of the light; each sample holds a
	 * position of its own within the result.
	 *
	 * @param total the number of samples
	 * @return the samples
	 */
	@Override
	public Light[] getSamples(int total) {
		Light[] l = new Light[total];
		if (total == 0) return l;

		PackedCollection positions = spatialCoordinates(rand(shape(total, 2)))
				.add(repeat(total, v(this.location)).reshape(total, 3))
				.evaluate();

		double in = 1.0 / total;

		for (int i = 0; i < total; i++) {
			RGB sampleColor = this.color != null ? this.color : new RGB(1.0, 1.0, 1.0);
			l[i] = new PointLight(new Vector(positions, 3 * i), in, sampleColor);
		}

		return l;
	}

	@Override
	public Light[] getSamples() { return this.getSamples(20); }
}
