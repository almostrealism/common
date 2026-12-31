/*
 * Copyright 2025 Michael Murray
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
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.computations.GeneratedColorProducer;
import org.almostrealism.geometry.ClosestIntersection;
import org.almostrealism.geometry.Intersectable;
import org.almostrealism.geometry.Intersection;
import org.almostrealism.geometry.Locatable;
import org.almostrealism.geometry.Positioned;
import org.almostrealism.geometry.RayFeatures;

/**
 * Represents a point light source that emanates light from a specific location in 3D space.
 *
 * <p>A {@code PointLight} simulates an omnidirectional light source (like a light bulb)
 * where light radiates equally in all directions from a single point. The light intensity
 * is scaled by a distance-based factor using configurable attenuation coefficients; depending
 * on those coefficients, the factor may increase or decrease with distance.</p>
 *
 * <h2>Distance Attenuation</h2>
 * <p>Light color is scaled by a quadratic function of the distance:</p>
 * <pre>
 * attenuated_color = color * (da * d^2 + db * d + dc)
 * </pre>
 * <p>Where:</p>
 * <ul>
 *   <li>{@code da} - quadratic coefficient</li>
 *   <li>{@code db} - linear coefficient</li>
 *   <li>{@code dc} - constant coefficient</li>
 *   <li>{@code d} - distance from light to surface point</li>
 * </ul>
 *
 * <h2>Common Attenuation Configurations</h2>
 * <ul>
 *   <li>{@code (0, 0, 1)} - No attenuation (constant brightness)</li>
 * </ul>
 *
 * <h2>Example Usage</h2>
 * <pre>{@code
 * // Create a white point light at position (5, 5, 5)
 * PointLight light = new PointLight(new Vector(5, 5, 5), 1.0, new RGB(1.0, 1.0, 1.0));
 *
 * // Scale the color by a factor that grows with the squared distance
 * light.setAttenuationCoefficients(1.0, 0.0, 0.0);
 *
 * // Get the attenuated color at a specific point
 * Producer<PackedCollection> colorAtSurface = light.getColorAt(surfacePointProducer);
 * }</pre>
 *
 * <h2>Placement</h2>
 * <p>A {@code PointLight} is {@link Locatable}: its location is a {@link Vector} set through
 * {@link #setLocation(Vector)}, and the float-based {@link Positioned} view delegates to it. It
 * can be placed by the same code that places geometry and cameras, as can the planar light
 * of the physics module, which is also {@link Locatable}.</p>
 *
 * @see Light
 * @see AmbientLight
 * @see DirectionalAmbientLight
 * @see Locatable
 * @author Michael Murray
 */
public class PointLight implements Light, Locatable, Positioned, RayFeatures, RGBFeatures {
	/** The intensity of this point light, used as a multiplier on the color. */
	private double intensity;

	/** The base color emitted by this point light. */
	private RGB color;

	/** The 3D position of this point light in world space. */
	private Vector location;

	/** Quadratic attenuation coefficient (multiplied by distance squared). */
	private double da;

	/** Linear attenuation coefficient (multiplied by distance). */
	private double db;

	/** Constant attenuation coefficient (no distance dependence). */
	private double dc;

	/** Constructs a PointLight object with the default intensity and color at the origin. */
	public PointLight() {
		this.setIntensity(1.0);
		this.setColor(new RGB(1.0, 1.0, 1.0));
		
		this.setLocation(new Vector(0.0, 0.0, 0.0));
		
		this.setAttenuationCoefficients(0.0, 0.0, 1.0);
	}
	
	/** Constructs a {@link PointLight} with the specified location and default intensity and color. */
	public PointLight(Vector location) {
		this.setIntensity(1.0);
		this.setColor(new RGB(1.0, 1.0, 1.0));

		this.setLocation(location);

		this.setAttenuationCoefficients(0.0, 0.0, 1.0);
	}
	
	/** Constructs a PointLight object with the specified intensity and default color at the origin. */
	public PointLight(double intensity) {
		this.setIntensity(intensity);
		this.setColor(new RGB(1.0, 1.0, 1.0));
		
		this.setLocation(new Vector(0.0, 0.0, 0.0));
		
		this.setAttenuationCoefficients(0.0, 0.0, 1.0);
	}
	
	/** Constructs a PointLight object with the specified intensity and color at the origin. */
	public PointLight(double intensity, RGB color) {
		this.setIntensity(intensity);
		this.setColor(color);
		
		this.setLocation(new Vector(0.0, 0.0, 0.0));
		
		this.setAttenuationCoefficients(0.0, 0.0, 1.0);
	}
	
	/** Constructs a PointLight object with the specified location, intensity, and color. */
	public PointLight(Vector location, double intensity, RGB color) {
		this.setIntensity(intensity);
		this.setColor(color);
		
		this.setLocation(location);
		
		this.setAttenuationCoefficients(0.0, 0.0, 1.0);
	}
	
	/**
	 * Sets the intensity of this PointLight object to the specified double value.
	 */
	@Override
	public void setIntensity(double intensity) { this.intensity = intensity; }
	
	/**
	 * Sets the color of this PointLight object to the color represented by the specified RGB object.
	 */
	@Override
	public void setColor(RGB color) { this.color = color; }
	
	/**
	 * Sets the location of this PointLight object to the location represented by the specified Vector object.
	 */
	@Override
	public void setLocation(Vector location) {
		this.location = location;
	}
	
	/**
	 * Sets the coefficients a, b, and c for the quadratic function used for distance attenuation
	 * of the light represented by this PointLight object to the specified double values.
	 */
	public void setAttenuationCoefficients(double a, double b, double c) {
		this.da = a;
		this.db = b;
		this.dc = c;
	}
	
	/**
	 * Sets the coefficients a, b, and c for the quadratic function used for distance attenuation
	 * of the light represented by this PointLight object to the specified double values.
	 */
	public void setAttenuationCoefficients(double[] a) {
		this.da = a[0];
		this.db = a[1];
		this.dc = a[2];
	}
	
	/**
	 * Sets the coefficients a, b, and c for the quadratic function used for distance attenuation
	 * of the light represented by this PointLight object to the specified double values.
	 */
	public void setAttenuationCoefficients(Vector a) {
		this.da = a.getX();
		this.db = a.getY();
		this.dc = a.getZ();
	}
	
	/** Returns the intensity of this PointLight object as a double value. */
	@Override
	public double getIntensity() { return this.intensity; }
	
	/** Returns the color of this PointLight object as an RGB object. */
	@Override
	public RGB getColor() { return this.color; }
	
	/**
	 * Returns the color of the light represented by this PointLight object at the
	 * specified point as an RGB object.
	 */
	@Override
	public Producer<PackedCollection> getColorAt(Producer<PackedCollection> point) {
		Producer<PackedCollection> d = lengthSq(add(point, minus(v(location))));

		return GeneratedColorProducer.fromProducer(this, attenuation(da, db, dc, v(getRadiance()), d));
	}

	/** Returns the location of this {@link PointLight} as a {@link Vector}. */
	public Vector getLocation() { return this.location; }
	
	/**
	 * Returns the coefficients a, b, and c for the quadratic function used for distance
	 * attenuation of the light represented by this PointLight object as an array of
	 * double values.
	 */
	public double[] getAttenuationCoefficients() {
		double[] d = {this.da, this.db, this.dc};
		
		return d;
	}
	
	/** Returns "Point Light". */
	@Override
	public String toString() { return "Point Light"; }

	/**
	 * Sets the light direction of the context to the normalized direction from the
	 * intersection point toward this {@link PointLight}, then asks the surface to shade.
	 * The color is left unattenuated; the shaders are responsible for adjusting it
	 * based on intensity.
	 *
	 * @param surface  the surface being lit
	 * @param context  the shading context carrying the intersection being lit
	 * @return a {@link Producer} yielding the shaded {@link RGB} color
	 */
	@Override
	public Producer<PackedCollection> lightingCalculation(ShadableSurface surface, ShaderContext context) {
		CollectionProducer point = origin(context.getIntersection().get(0));
		Producer<PackedCollection> direction = add(point, minus(v(getLocation())));
		direction = minus(normalize(direction));
		context.setLightDirection(direction);
		return surface.shade(context);
	}

	/**
	 * Casts a shadow ray from the point toward this {@link PointLight}. A surface hit beyond
	 * {@link Intersection#e} and no farther than the light itself blocks the light; a hit
	 * behind the light does not.
	 *
	 * @param surfaces the surfaces that may block the light
	 * @param point    a {@link Producer} yielding the 3D point to test
	 * @return a {@link Producer} yielding black where the point is shadowed and white otherwise
	 */
	@Override
	public Producer<PackedCollection> shadowMask(Iterable<Intersectable> surfaces, Producer<PackedCollection> point) {
		CollectionProducer toLight = subtract(v(getLocation()), point);
		Producer<PackedCollection> distance =
				new ClosestIntersection((Producer) ray(point, normalize(toLight)), surfaces).getDistance();
		return greaterThan(distance, c(Intersection.e),
				lessThan(distance, length(toLight), black(), white(), true), white());
	}

	@Override
	public void setPosition(float x, float y, float z) {
		this.setLocation(new Vector(x, y, z));
	}

	@Override
	public float[] getPosition() {
		return new float[] { (float) location.getX(), (float) location.getY(), (float) location.getZ() };
	}
}
