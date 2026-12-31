/*
 * Copyright 2016 Michael Murray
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
import org.almostrealism.algebra.VectorFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.ClosestIntersection;
import org.almostrealism.geometry.ContinuousField;
import org.almostrealism.geometry.Intersectable;
import org.almostrealism.geometry.Intersection;
import org.almostrealism.geometry.Curve;

import java.util.Collection;
import java.util.List;

/**
 * Represents a directional light source that illuminates from a specific direction.
 *
 * <p>A {@code DirectionalAmbientLight} extends {@link AmbientLight} to provide light
 * from a specific direction, similar to sunlight. Unlike point lights, directional
 * lights have parallel rays and do not attenuate with distance - the light direction
 * is the same everywhere in the scene.</p>
 *
 * <h2>Direction Convention</h2>
 * <p>The direction vector represents the direction <em>from which</em> the light
 * enters the scene (i.e., pointing from the light source toward the scene).
 * By default, light comes from above: {@code (0, -1, 0)}.</p>
 *
 * <h2>Use Cases</h2>
 * <ul>
 *   <li>Simulating sunlight (infinitely distant light source)</li>
 *   <li>Creating consistent shadows across large scenes</li>
 *   <li>Architectural visualization with predictable lighting</li>
 * </ul>
 *
 * <h2>Example Usage</h2>
 * <pre>{@code
 * // Create sunlight coming from upper-right
 * Vector sunDirection = new Vector(1, -1, 0.5);
 * DirectionalAmbientLight sun = new DirectionalAmbientLight(1.0, new RGB(1.0, 0.95, 0.8), sunDirection);
 *
 * // The light direction is used for shading calculations
 * Producer<PackedCollection> shadedColor = sun.lightingCalculation(intersection, surface, otherSurfaces, otherLights, context);
 * }</pre>
 *
 * @see AmbientLight
 * @see PointLight
 * @see Light
 * @author Michael Murray
 */
public class DirectionalAmbientLight extends AmbientLight implements VectorFeatures {
  /** The direction from which this light originates, pointing toward the scene. */
  private Vector direction;

	/**
	 * Constructs a DirectionalAmbientLight object with the default direction, intensity, and color.
	 */
	public DirectionalAmbientLight() {
		super(1.0, new RGB(1.0, 1.0, 1.0));
		this.setDirection(new Vector(0.0, -1.0, 0.0));
	}
	
	/**
	 * Constructs a {@link DirectionalAmbientLight} with default intensity and color and the direction
	 * represented by the specified {@link Vector}.
	 */
	public DirectionalAmbientLight(Vector direction) {
		super(1.0, new RGB(1.0, 1.0, 1.0));
		this.setDirection(direction);
	}
	
	/**
	  Constructs a DirectionalAmbientLight object with the direction, intensity, and color represented by the specified values.
	*/
	
	public DirectionalAmbientLight(double intensity, RGB color, Vector direction) {
		super(intensity, color);
		this.setDirection(direction);
	}
	
	/**
	 * Sets the direction of this {@link DirectionalAmbientLight} to the direction represented by the
	 * specified {@link Vector}.
	 */
	public void setDirection(Vector direction) {
		this.direction = direction;
	}
	
	/**
	 * Returns the direction of this DirectionalAmbientLight object as a Vector object.
	 */
	public Vector getDirection() {
		return this.direction;
	}

	/**
	 * Performs the lighting calculations for the specified surface at the specified point of intersection
	 * on that surface using the lighting data from the specified DirectionalAmbientLight object and returns
	 * an RGB object that represents the color of the point. A list of all other surfaces in the scene must
	 * be specified for reflection/shadowing. This list does not include the specified surface for which
	 * the lighting calculations are to be done.
	 *
	 * @param intersection  The intersection point on the surface to be shaded.
	 * @param surface  The Surface object to use for shading calculations.
	 * @param otherSurfaces  An array of Surface objects that are also in the scene.
	 * @param p  A {@link ShaderContext} that stores all parameters that are persisted
	 *           during a single set of ray casting events (reflections, refractions,
	 *           etc.) (null is accepted).
	 */
	public Producer<PackedCollection> lightingCalculation(ContinuousField intersection, Curve<PackedCollection> surface,
											 Collection<? extends ShadableSurface> otherSurfaces,
											 List<Light> otherLights, ShaderContext p) {
		Producer<PackedCollection> color;

		Vector l = (getDirection().divide(getDirection().length())).minus();

		if (p == null) {
			color = surface instanceof Shadable ? ((Shadable) surface).shade(new ShaderContext(intersection, v(l), this, otherLights, otherSurfaces)) : null;
		} else {
			p.setIntersection(intersection);
			p.setLightDirection(v(l));
			p.setLight(this);
			p.setOtherLights(otherLights);
			p.setOtherSurfaces(otherSurfaces);

			color = surface instanceof Shadable ? ((Shadable) surface).shade(p) : null;
		}

		return color;
	}

	/**
	 * Sets the light direction of the context to the reverse of the normalized direction
	 * of this {@link DirectionalAmbientLight}, then asks the surface to shade.
	 *
	 * @param surface  the surface being lit
	 * @param context  the shading context carrying the intersection being lit
	 * @return a {@link Producer} yielding the shaded {@link RGB} color
	 */
	@Override
	public Producer<PackedCollection> lightingCalculation(ShadableSurface surface, ShaderContext context) {
		Vector l = (getDirection().divide(getDirection().length())).minus();
		context.setLightDirection(v(l));
		return surface.shade(context);
	}

	/**
	 * Casts a shadow ray from the point against the direction of this light, which is
	 * infinitely far away: any surface hit beyond {@link Intersection#e} along the ray
	 * blocks the light.
	 *
	 * @param surfaces the surfaces that may block the light
	 * @param point    a {@link Producer} yielding the 3D point to test
	 * @return a {@link Producer} yielding black where the point is shadowed and white otherwise
	 */
	@Override
	public Producer<PackedCollection> shadowMask(Iterable<Intersectable> surfaces, Producer<PackedCollection> point) {
		Producer<PackedCollection> distance =
				new ClosestIntersection((Producer) ray(point, v(getDirection().minus())), surfaces).getDistance();
		return greaterThan(distance, c(Intersection.e), black(), white());
	}

	/**
	 * Returns "Directional Ambient Light".
	 */
	@Override
	public String toString() {
		return "Directional Ambient Light";
	}
}
