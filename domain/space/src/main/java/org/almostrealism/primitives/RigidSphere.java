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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.ParticleGroup;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.Light;
import org.almostrealism.color.SurfaceLight;
import org.almostrealism.geometry.Camera;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.physics.RigidBody;

import java.awt.*;
import java.util.Arrays;


/**
 * A sphere that participates in rigid-body simulation, provides particle-group vertices
 * for rendering, and optionally acts as a spherical area light.
 *
 * <p>The sphere owns its {@link State} and the directions of its particle-group vertices, and
 * {@link #destroy()} releases them.</p>
 *
 * @author  Michael Murray
 */
public class RigidSphere extends Sphere implements RigidBody, ParticleGroup, SurfaceLight, Destroyable {
	/** The current rigid-body simulation state (position, velocity, inertia, forces). */
	@Owned
	private State state;

	/** Optional {@link SphericalLight} placed at the sphere surface, or {@code null} if disabled. */
	private SphericalLight light;

	/**
	 * The offsets of the particle-group vertices from the centre of a unit sphere, shaped
	 * {@code (radialSample * radialSample, 3)}.
	 */
	@Owned
	private PackedCollection unitVertices;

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
		
		double a = (2.0 / 5.0) * mass * radius * radius;
		
		this.unitVertices = unitVertices(radialSample);

		this.state = new State();
		this.state.init(x, r, v, w, f, t, mass, new TransformMatrix(new double[][] {{a, 0.0, 0.0, 0.0},
																			{0.0, a, 0.0, 0.0},
																			{0.0, 0.0, a, 0.0},
																			{0.0, 0.0, 0.0, 1.0}}), e);
		super.setLocation(this.state.x);
	}

	/**
	 * Returns the directions from the centre of a sphere to its particle-group vertices: for
	 * {@code i} and {@code j} below {@code radialSample}, with {@code theta = 2 pi i / radialSample}
	 * and {@code phi = 2 pi j / radialSample}, row {@code i * radialSample + j} is
	 * {@code (cos phi sin theta, sin phi sin theta, cos theta)}. The angles depend only on the
	 * sample counts, so this is computed once, when the sphere is built.
	 *
	 * @param radialSample the number of samples along each angular axis
	 * @return the unit directions, shaped {@code (radialSample * radialSample, 3)}
	 */
	private static PackedCollection unitVertices(int radialSample) {
		double[] directions = new double[radialSample * radialSample * 3];

		for (int i = 0; i < radialSample; i++) {
			double theta = 2 * Math.PI * i / radialSample;

			for (int j = 0; j < radialSample; j++) {
				double phi = 2 * Math.PI * j / radialSample;
				int k = 3 * (i * radialSample + j);
				directions[k] = Math.cos(phi) * Math.sin(theta);
				directions[k + 1] = Math.sin(phi) * Math.sin(theta);
				directions[k + 2] = Math.cos(theta);
			}
		}

		CollectionFeatures features = CollectionFeatures.getInstance();
		return features.pack(features.shape(radialSample * radialSample, 3), directions);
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
		double r = super.getSize();
		double a = (2.0 / 5.0) * this.state.getMass() * r * r;

		this.state.setInertia(new TransformMatrix(new double[][] {{a, 0.0, 0.0, 0.0},
														{0.0, a, 0.0, 0.0},
														{0.0, 0.0, a, 0.0},
														{0.0, 0.0, 0.0, 1.0}}));

		this.state.setAngularVelocity(this.state.getAngularVelocity());

		super.setLocation(this.state.getLocation());

		if (this.light != null) {
			this.light.setLocation(super.getLocation());
			this.light.setSize(1.01 * r);
		}
	}
	
	/**
	 * Returns the distance from the surface of this sphere to the given point, negative inside.
	 *
	 * @param point the point, shaped {@code (3)}
	 * @return the distance, shaped {@code (1)}
	 */
	@Override
	public CollectionProducer surfaceDistance(Producer<PackedCollection> point) {
		return length(subtract(point, cp(state.getLocation()))).subtract(c(getRadius()));
	}

	/**
	 * Returns the outward normal of this sphere in the direction of the given point.
	 *
	 * @param point the point, shaped {@code (3)}
	 * @return the unit normal, shaped {@code (3)}
	 */
	@Override
	public CollectionProducer surfaceNormal(Producer<PackedCollection> point) {
		return normalize(subtract(point, cp(state.getLocation())));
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
	public double[][] getParticleVertices() {
		int count = unitVertices.getShape().length(0);
		double[] positions = cp(unitVertices).multiply(getRadius())
				.add(repeat(count, cp(state.getLocation())).reshape(count, 3))
				.evaluate().toArray();

		double[][] vertices = new double[count][];
		for (int k = 0; k < count; k++) {
			vertices[k] = Arrays.copyOfRange(positions, 3 * k, 3 * k + 3);
		}

		return vertices;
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
