/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.physics.test;

import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.PointLight;
import org.almostrealism.color.RGBFeatures;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.color.ShaderContext;
import org.almostrealism.physics.RigidBodyStateShader;
import org.almostrealism.primitives.RigidSphere;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests {@link RigidBodyStateShader}: the colour of the shader it wraps is scaled by where the
 * magnitude of the velocity or force lies in the configured range, the light direction becomes the
 * direction of that vector, and the state of the body is only read.
 *
 * <p>The tolerance is {@code 1e-5}: the expected values are a few single-precision operations on
 * quantities of order one to ten.</p>
 */
public class RigidBodyStateShaderTest extends TestSuiteBase implements RGBFeatures {
	/** The tolerance for comparing colours and directions; see the class documentation. */
	private static final double TOLERANCE = 1e-5;

	/** The zero vector. */
	private static final Vector ZERO = new Vector(0.0, 0.0, 0.0);

	/** The linear velocity of the body, of magnitude 5. */
	private static final Vector VELOCITY = new Vector(3.0, 0.0, 4.0);

	/** The force on the body, of magnitude 10. */
	private static final Vector FORCE = new Vector(0.0, -6.0, 8.0);

	/**
	 * Returns a sphere moving with {@link #VELOCITY} under {@link #FORCE}.
	 *
	 * @return the body
	 */
	private RigidSphere body() {
		return new RigidSphere(ZERO, ZERO, VELOCITY, ZERO, FORCE, ZERO, 1.0, 1.0, 1.0, 4);
	}

	/**
	 * Returns a state shader around a shader of constant colour {@code (0.5, 1, 0.25)}.
	 *
	 * @param type the state property
	 * @param min  the magnitude that gives black
	 * @param max  the magnitude that gives the full colour
	 * @return the shader
	 */
	private RigidBodyStateShader<ShaderContext> shader(int type, double min, double max) {
		return new RigidBodyStateShader<>(type, min, max, (p, f) -> rgb(0.5, 1.0, 0.25));
	}

	/**
	 * Asserts that shading a new {@link #body() body} gives the constant colour scaled by the
	 * given intensity.
	 *
	 * @param intensity the expected intensity
	 * @param shader    the shader
	 */
	private void assertIntensity(double intensity, RigidBodyStateShader<ShaderContext> shader) {
		assertValues(shader.shade(new ShaderContext(body(), new PointLight()), null).evaluate(),
				0.5 * intensity, intensity, 0.25 * intensity);
	}

	/**
	 * Asserts the three components of a colour or vector.
	 *
	 * @param actual   the value
	 * @param expected the expected components
	 */
	private void assertValues(PackedCollection actual, double... expected) {
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], actual.toDouble(i), TOLERANCE);
		}
	}

	/** A speed of 5 is halfway through the range 2 to 8, and a force of 10 is 4/5 through 2 to 12. */
	@Test(timeout = 60000)
	public void intensityFollowsMagnitude() {
		assertIntensity(0.5, shader(RigidBodyStateShader.VELOCITY, 2.0, 8.0));
		assertIntensity(0.8, shader(RigidBodyStateShader.FORCE, 2.0, 12.0));
	}

	/** A magnitude below the range gives black and one above it the full colour. */
	@Test(timeout = 60000)
	public void intensityIsBounded() {
		assertIntensity(0.0, shader(RigidBodyStateShader.VELOCITY, 6.0, 8.0));
		assertIntensity(1.0, shader(RigidBodyStateShader.VELOCITY, 1.0, 3.0));
	}

	/**
	 * The light direction is the unit vector along the velocity or force, and shading leaves the
	 * velocity and force of the body as they were rather than normalizing them in place.
	 */
	@Test(timeout = 60000)
	public void lightDirectionIsUnitVectorAndStateIsUnchanged() {
		RigidSphere body = body();
		ShaderContext context = new ShaderContext(body, new PointLight());

		shader(RigidBodyStateShader.VELOCITY, 0.0, 10.0).shade(context, null).evaluate();
		assertValues(context.getLightDirection().evaluate(), 0.6, 0.0, 0.8);

		shader(RigidBodyStateShader.FORCE, 0.0, 10.0).shade(context, null).evaluate();
		assertValues(context.getLightDirection().evaluate(), 0.0, -0.6, 0.8);

		assertValues(body.getState().getLinearVelocity(), 3.0, 0.0, 4.0);
		assertValues(body.getState().getForce(), 0.0, -6.0, 8.0);
	}

	/** A surface that is not a rigid body has no state to show, and is white. */
	@Test(timeout = 60000)
	public void otherSurfacesAreWhite() {
		ShadableSurface surface = new Sphere();
		assertValues(shader(RigidBodyStateShader.VELOCITY, 0.0, 1.0)
				.shade(new ShaderContext(surface, new PointLight()), null).evaluate(), 1.0, 1.0, 1.0);
	}
}
