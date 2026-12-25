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

package org.almostrealism.physics;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.LightingContext;
import org.almostrealism.color.RGBFeatures;
import org.almostrealism.color.Shader;
import org.almostrealism.color.ShaderContext;
import org.almostrealism.geometry.DiscreteField;
import org.almostrealism.geometry.RayFeatures;

/**
 * A {@link RigidBodyStateShader} can be used to modify the display of other shaders based on a property
 * of the state of a RigidBody object. A RigidBodyStateShader modifies the light direction and intensity
 * based on the direction and intensity of either the velocity or force experienced by a rigid body.
 * 
 * @author  Michael Murray
 */
public class RigidBodyStateShader<T extends ShaderContext> implements Shader<T>, RGBFeatures, RayFeatures {
	/** Type code indicating that shading is driven by the body's linear velocity magnitude. */
	public static final int VELOCITY = 1;

	/** Type code indicating that shading is driven by the body's net force magnitude. */
	public static final int FORCE = 2;

	/** The state property type code; either {@link #VELOCITY} or {@link #FORCE}. */
	private final int type;

	/** Minimum value of the state property, mapped to zero intensity. */
	private final double min;

	/** Maximum value of the state property, mapped to full intensity. */
	private final double max;

	/** The underlying shader used to shade the surface after the light direction has been modified. */
	private final Shader<T> shader;
	
	/**
	 * Constructs a new RigidBodyStateShader object that shades based on the
	 * state property specified by the integer type code.
	 * 
	 * @param type  Integer type code.
	 * @param min  Minimum value of state property.
	 * @param max  Maximum value of state property.
	 * @param s  Shader instance to use for shading.
	 */
	public RigidBodyStateShader(int type, double min, double max, Shader<T> s) {
		if (type > 2 || type < 1) throw new IllegalArgumentException("Invalid type code: " + type);
		
		this.type = type;
		
		this.min = min;
		this.max = max;
		
		this.shader = s;
	}
	
	/**
	 * Returns the integer type code for this RigidBodyStateShader object.
	 *
	 * @return  The integer type code for this RigidBodyStateShader object.
	 */
	public int getType() { return this.type; }

	/**
	 * Returns the Shader object stored by this RigidBodyStateShader object.
	 *
	 * @return  The Shader object stored by this RigidBodyStateShader object.
	 */
	public Shader<T> getShader() { return this.shader; }
	
	/**
	 * @see org.almostrealism.color.Shader#shade(LightingContext, DiscreteField)
	 */
	@Override
	public Producer<PackedCollection> shade(T p, DiscreteField f) {
		if (!(p.getSurface() instanceof RigidBody))
			return white();

		RigidBody.State state = ((RigidBody) p.getSurface()).getState();

		Vector d = this.type == RigidBodyStateShader.VELOCITY ? state.getLinearVelocity() : state.getForce();

		CollectionProducer m = bound(length(cp(d)).subtract(this.min).divide(this.max - this.min), 0.0, 1.0);
		p.setLightDirection(normalize(cp(d)));

		return multiply(rgb(m, m, m), shader.shade(p, f));
	}
}
