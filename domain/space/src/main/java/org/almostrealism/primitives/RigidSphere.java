/*
 * Copyright 2020 Michael Murray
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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.ParticleGroup;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.Light;
import org.almostrealism.color.SurfaceLight;
import org.almostrealism.geometry.Camera;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.physics.RigidBody;

import java.awt.*;


/**
 * A sphere that participates in rigid-body simulation, provides particle-group vertices
 * for rendering, and optionally acts as a spherical area light.
 *
 * <p>The sphere owns its {@link State}, and {@link #destroy()} releases it.</p>
 *
 * @author  Michael Murray
 */
public class RigidSphere extends Sphere implements RigidBody, ParticleGroup, SurfaceLight, Destroyable {
	/** The current rigid-body simulation state (position, velocity, inertia, forces). */
	@Owned
	private State state;

	/** Optional {@link SphericalLight} placed at the sphere surface, or {@code null} if disabled. */
	private SphericalLight light;

	/** The number of particle-group vertices along each angular axis of the sphere. */
	private final int radialSample;

	/**
	 * Constructs a new Sphere object using (0.0, 0.0, 0.0) for all vector values
	 * 1.0 for mass, 1.0 for the coefficient of restitution, and 4 for the radial sample.
	 */
	public RigidSphere() {
		this(new Vector(0.0, 0.0, 0.0), new Vector(0.0, 0.0, 0.0),
			new Vector(0.0, 0.0, 0.0), new Vector(0.0, 0.0, 0.0),
			new Vector(0.0, 0.0, 0.0), new Vector(0.0, 0.0, 0.0),
			1.0, 1.0, 1.0, 4);
	}
	
	/**
	 * Constructs a new Sphere object using the specified initial rigid body state values.
	 * 
	 * @param x  location
	 * @param r  rotation
	 * @param v  linear velocity
	 * @param w  angular velocity
	 * @param f  force
	 * @param t  torque
	 * @param mass  mass
	 * @param e  coefficient of restitution
	 * @param radius  radius
	 */
	public RigidSphere(Vector x, Vector r, Vector v, Vector w, Vector f, Vector t,
					double mass, double e, double radius, int radialSample) {
		super(x, radius);
		this.radialSample = radialSample;

		this.state = new State();
		this.state.init(x, r, v, w, f, t, mass, inertia(c(mass), radius), e);
		super.setLocation(this.state.x);
	}

	/**
	 * Returns the inertia tensor of a uniform solid ball about its centre: {@code (2 / 5) m r^2}
	 * about every axis.
	 *
	 * @param mass   the mass of the ball, shaped {@code (1)}
	 * @param radius the radius of the ball
	 * @return the inertia tensor
	 */
	private TransformMatrix inertia(CollectionProducer mass, double radius) {
		CollectionProducer moment = mass.multiply((2.0 / 5.0) * radius * radius);
		return new TransformMatrix(scaleMatrix(vector(moment, moment, moment)).evaluate(), 0);
	}

	/**
	 * Returns the directions from the centre of a sphere to its particle-group vertices: for
	 * {@code i} and {@code j} below {@code radialSample}, with {@code theta = 2 pi i / radialSample}
	 * and {@code phi = 2 pi j / radialSample}, row {@code i * radialSample + j} is
	 * {@code (cos phi sin theta, sin phi sin theta, cos theta)}.
	 *
	 * @return the unit directions, shaped {@code (radialSample * radialSample, 3)}
	 */
	protected CollectionProducer unitVertices() {
		int count = radialSample * radialSample;
		double step = 2 * Math.PI / radialSample;
		TraversalPolicy grid = shape(radialSample, radialSample);
		CollectionProducer theta = gridIndex(grid, 0).reshape(count, 1).multiply(step);
		CollectionProducer phi = gridIndex(grid, 1).reshape(count, 1).multiply(step);
		return cylindricalPoint(sin(theta), phi, cos(theta));
	}
	
	/**
	 * Sets the radius of this sphere and updates the inertia tensor and vertex positions.
	 *
	 * @param radius the new radius value
	 */
	public void setRadius(double radius) {
		super.setSize(radius);
		this.updateModel();
	}
	
	/** Returns the radius of this sphere. */
	public double getRadius() { return super.getSize(); }

	/**
	 * Updates the inertia tensor, rotation matrices, vertex positions, and
	 * associated light location/size to reflect the current state.
	 */
	@Override
	public void updateModel() {
		this.state.setInertia(inertia(this.state.mass(), getRadius()));

		if (this.light != null) this.light.setSize(1.01 * getRadius());

		refreshViews();
	}

	/** Places this sphere, and its light, at the location of the state. */
	@Override
	public void refreshViews() {
		super.setLocation(this.state.getLocation());

		if (this.light != null) this.light.setLocation(super.getLocation());
	}

	/**
	 * Returns the outward normal of this sphere in the direction of the given point.
	 *
	 * @param point the point, shaped {@code (3)}
	 * @return the unit normal, shaped {@code (3)}
	 */
	@Override
	public CollectionProducer surfaceNormal(Producer<PackedCollection> point) {
		return normalize(subtract(point, cp(getLocation())));
	}

	/** The collision surface of a sphere is the ball of its radius about its location. */
	@Override
	public double getContactRadius() { return getRadius(); }

	/**
	 * Delegates to {@link #getValueAt(Producer)}.
	 */
	@Override
	public Producer<PackedCollection> getColorAt(Producer<PackedCollection> point) { return getValueAt(point); }

	/**
	 * @see org.almostrealism.algebra.ParticleGroup#getParticleVertices()
	 */
	@Override
	public CollectionProducer getParticleVertices() {
		int count = radialSample * radialSample;
		return unitVertices().multiply(getRadius())
				.add(repeat(count, cp(state.getLocation())).reshape(count, 3));
	}
	
	/**
	 * @see RigidBody#getState()
	 */
	@Override
	public State getState() { return this.state; }
	
	/**
	 * @see RigidBody#draw(Camera, Graphics, double, double, double)
	 */
	@Override
	public void draw(Camera c, Graphics g, double ox, double oy, double scale) {
		// TODO  ParticleGroupRenderer.draw(this, (PinholeCamera)c, g, ox, oy, scale, 0.1, 1.0, 20);
		throw new UnsupportedOperationException();
	}
	
	/**
	 * Enables or disables the built-in {@link SphericalLight} for this sphere.
	 *
	 * @param on {@code true} to create and attach a spherical light; {@code false} to remove it
	 */
	public void setLighting(boolean on) {
		if (on) {
			this.light = new SphericalLight();
			this.updateModel();
		} else {
			this.light = null;
		}
	}
	
	/**
	 * Sets the SphericalLight object used by this Sphere object.
	 * 
	 * @param light  SphericalLight object to use.
	 */
	public void setLight(SphericalLight light) {
		this.light = light;
		this.updateModel();
	}
	
	/**
	 * Returns the {@link SphericalLight} object stored by this Sphere object.
	 *
	 * @return  The SphericalLight object stored by this Sphere object.
	 */
	public SphericalLight getLight() { return this.light; }

	/** @see SurfaceLight#getSamples(int) */
	@Override
	public Light[] getSamples(int samples) {
		if (this.light == null)
			return new Light[0];
		else
			return this.light.getSamples(samples);
	}
	
	/** @see SurfaceLight#getSamples() */
	@Override
	public Light[] getSamples() {
		if (this.light == null)
			return new Light[0];
		else
			return this.light.getSamples();
	}
	
	/** @see org.almostrealism.color.Light#setIntensity(double) */
	@Override
	public void setIntensity(double intensity) { if (this.light != null) this.light.setIntensity(intensity); }

	/** @see org.almostrealism.color.Light#getIntensity() */
	@Override
	public double getIntensity() { return this.light == null ? 0.0 : this.light.getIntensity(); }
}
