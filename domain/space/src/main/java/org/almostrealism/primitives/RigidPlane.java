/*
 * Copyright 2018 Michael Murray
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
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.Camera;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.physics.RigidBody;
import org.almostrealism.space.Plane;

import java.awt.*;


/**
 * An infinite physical plane that participates in rigid-body simulation,
 * whose collision surface is the plane itself, so it collides with bodies that are balls,
 * such as {@link RigidSphere}, on either side of it.
 *
 * @author  Michael Murray
 */
public class RigidPlane extends Plane implements RigidBody {
	/** The current rigid-body simulation state (position, velocity, forces). */
	private final State state;

	/** Constructs a default {@link RigidPlane} at the origin with zero velocity and unit mass. */
	public RigidPlane() {
		this(new Vector(0.0, 0.0, 0.0),
				new Vector(0.0, 0.0, 0.0),
				new Vector(0.0, 0.0, 0.0),
				new Vector(0.0, 0.0, 0.0),
				new Vector(0.0, 0.0, 0.0),
				new Vector(0.0, 0.0, 0.0),
				1.0, 1.0);
	}

	/**
	 * Constructs a new Plane object using the specified initial rigid body state values.
	 * 
	 * @param x  location
	 * @param r  rotation
	 * @param v  linear velocity
	 * @param w  angular velocity
	 * @param f  force
	 * @param t  torque
	 * @param mass  mass
	 * @param e  coefficient of restitution
	 */
	public RigidPlane(Vector x, Vector r, Vector v, Vector w, Vector f, Vector t, double mass, double e) {
		super(Plane.XZ);
		
		this.state = new State();
		this.state.init(x, r, v, w, f, t, mass, new TransformMatrix(new double[][] {{1.0, 0.0, 0.0, 0.0},
				{0.0, 1.0, 0.0, 0.0},
				{0.0, 0.0, 1.0, 0.0},
				{0.0, 0.0, 0.0, 1.0}}), e);
	}
	
	/**
	 * Returns the distance from this plane to the given point, which is not signed: the plane
	 * collides with bodies on either side of it.
	 *
	 * @param point the point, shaped {@code (3)}
	 * @return the distance, shaped {@code (1)}
	 */
	@Override
	public CollectionProducer surfaceDistance(Producer<PackedCollection> point) {
		return abs(elevation(point));
	}

	/**
	 * Returns the normal of this plane on the side of the given point. A point on the plane is
	 * treated as below it.
	 *
	 * @param point the point, shaped {@code (3)}
	 * @return the unit normal toward the point, shaped {@code (3)}
	 */
	@Override
	public CollectionProducer surfaceNormal(Producer<PackedCollection> point) {
		return c(getNormalAt(point)).multiply(greaterThan(elevation(point), c(0.0), c(1.0), c(-1.0)));
	}

	/**
	 * Returns the signed distance of the given point above this plane, along its normal.
	 *
	 * @param point the point, shaped {@code (3)}
	 * @return the signed distance, shaped {@code (1)}
	 */
	protected CollectionProducer elevation(Producer<PackedCollection> point) {
		return dotProduct(subtract(point, cp(state.getLocation())), getNormalAt(point));
	}

	/** A plane is not a ball, so it collides only with bodies that are. */
	@Override
	public double getContactRadius() { return 0.0; }

	/**
	 * @see  RigidBody#draw(Camera, Graphics, double, double, double)
	 */
	@Override
	public void draw(Camera c, Graphics g, double ox, double oy, double scale) {
	}
	
	/**
	 * @see  RigidBody#updateModel()
	 */
	@Override
	public void updateModel() {
		// Vector rn = super.r.divide(super.r.length());
		
		// this.rotateXMatrix = TransformMatrix.createRotateXMatrix(Math.acos(rn.getX()));
		// this.rotateYMatrix = TransformMatrix.createRotateYMatrix(Math.acos(rn.getY()));
		// this.rotateZMatrix = TransformMatrix.createRotateZMatrix(Math.acos(rn.getZ()));
		
		refreshViews();
	}

	/** Places this plane at the location of the state. */
	@Override
	public void refreshViews() { super.setLocation(this.state.getLocation()); }

	/** Returns the current rigid-body simulation state. */
	@Override
	public State getState() { return this.state; }
}
