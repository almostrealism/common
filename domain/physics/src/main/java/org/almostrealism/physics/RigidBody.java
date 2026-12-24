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

package org.almostrealism.physics;

import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.Camera;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.geometry.TransformMatrixFeatures;
import org.almostrealism.time.Temporal;

import java.awt.*;
import java.util.ArrayList;
import java.util.List;

/**
 * A simulated rigid body: an object with a {@link State} (location, rotation, linear and angular
 * momentum and the corresponding velocities, force and torque) and a collision surface.
 *
 * <p>The collision surface is described through the interface, so that a contact between any two
 * bodies is a computation built from their surfaces: {@link #surfaceDistance(Producer)} and
 * {@link #surfaceNormal(Producer)} describe the surface as seen from a point, and
 * {@link #getContactRadius()} says whether the body is a ball about its location. Two bodies can
 * touch when at least one of them is such a ball; see {@link #contact(RigidBody)}.</p>
 *
 * @see RigidBodySystem
 * @author  Michael Murray
 */
public interface RigidBody {
	/**
	 * Returns the distance from the collision surface of this body to the given point. For a
	 * closed surface the distance is negative inside it.
	 *
	 * @param point the point, shaped {@code (3)}
	 * @return the distance, shaped {@code (1)}
	 */
	CollectionProducer surfaceDistance(Producer<PackedCollection> point);

	/**
	 * Returns the unit normal of the collision surface of this body at the surface point nearest
	 * the given point, oriented toward that point.
	 *
	 * @param point the point, shaped {@code (3)}
	 * @return the normal, shaped {@code (3)}
	 */
	CollectionProducer surfaceNormal(Producer<PackedCollection> point);

	/**
	 * Returns the radius of the ball about the location of this body that is its collision
	 * surface, or zero when the surface is not such a ball.
	 *
	 * @return the contact radius, or zero
	 */
	double getContactRadius();

	/**
	 * Returns the computation of the contact between this body and the given body, or
	 * {@code null} when neither body is a ball (neither has a positive
	 * {@link #getContactRadius() contact radius}), so that no contact between them can be
	 * computed. Which form is built is decided from the declared radii, never from simulated
	 * values, so the same computation serves every step of a simulation.
	 *
	 * <p>The contact is shaped {@code (7)}: the contact point, the unit normal pointing from this
	 * body toward the other, and a flag that is {@code 1} when the ball is within its radius of the
	 * other surface (touching counts as contact) and {@code 0} otherwise. The contact point is the
	 * point of the non-ball surface nearest the centre of the ball; when both bodies are balls, it
	 * is on the surface of this body, along the line between the centres.</p>
	 *
	 * @param other the other body
	 * @return the contact computation, or {@code null}
	 */
	default CollectionProducer contact(RigidBody other) {
		if (other.getContactRadius() > 0.0) {
			return contactWithBall(other.getState().getLocation(), other.getContactRadius(), 1.0);
		} else if (getContactRadius() > 0.0) {
			return other.contactWithBall(getState().getLocation(), getContactRadius(), -1.0);
		}

		return null;
	}

	/**
	 * Returns the computation of the contact between the collision surface of this body and a
	 * ball. See {@link #contact(RigidBody)} for the layout of the result.
	 *
	 * @param centre      the centre of the ball
	 * @param radius      the radius of the ball
	 * @param orientation {@code 1} for a normal pointing from this body toward the ball,
	 *                    {@code -1} for the opposite
	 * @return the contact computation, shaped {@code (7)}
	 */
	default CollectionProducer contactWithBall(Vector centre, double radius, double orientation) {
		RigidBodyFeatures f = RigidBodyFeatures.getInstance();
		CollectionProducer point = f.cp(centre);
		CollectionProducer normal = surfaceNormal(point);
		CollectionProducer distance = surfaceDistance(point);
		CollectionProducer touching = f.greaterThan(f.c(radius), distance, f.c(1.0), f.c(0.0), true);
		return f.concat(f.shape(RigidBodyFeatures.CONTACT_SIZE),
				point.subtract(normal.multiply(distance)), normal.multiply(orientation), touching);
	}

	/**
	 * Evaluates the {@link #contact(RigidBody) contact} of this body with the specified body. This
	 * is a host boundary for callers that inspect a single contact; a simulation composes
	 * {@link #contact(RigidBody)} instead.
	 *
	 * @param b the other body
	 * @return {contact point, unit normal pointing from this body toward {@code b}}, or a zero
	 *         length array if the bodies do not touch
	 */
	default Vector[] intersect(RigidBody b) {
		CollectionProducer contact = contact(b);
		if (contact == null) return new Vector[0];

		PackedCollection result = contact.evaluate();
		if (result.toDouble(RigidBodyFeatures.CONTACT_SIZE - 1) == 0.0) return new Vector[0];
		return new Vector[] { new Vector(result, 0), new Vector(result, 3) };
	}

	/**
	 * Draws a 2D projection of this rigid body onto the specified {@link Graphics} context.
	 *
	 * @param c      the camera defining the view projection
	 * @param g      the graphics context to draw into
	 * @param ox     x-axis offset for the drawing origin
	 * @param oy     y-axis offset for the drawing origin
	 * @param scale  scale factor for the projection
	 */
	void draw(Camera c, Graphics g, double ox, double oy, double scale);

	/**
	 * Updates any visual or derived state of this rigid body to reflect the current physics state.
	 * This is also called when the memory holding the state moves (see {@link RigidBodySystem}),
	 * so anything that refers to the vectors of the state must refer to them again here.
	 */
	void updateModel();

	/**
	 * Returns the physics state object for this rigid body.
	 *
	 * @return the {@link State} holding position, momentum, velocity, force, and torque
	 */
	State getState();

	/**
	 * Physics state for one simulated rigid body.
	 *
	 * <p>The vectors of the state are rows of one collection shaped {@code (8, 3)}, laid out as
	 * {@link RigidBodyFeatures} describes, and the inverse inertia tensor and the inverse mass and
	 * coefficient of restitution are two further collections; the public vector fields are views
	 * of those rows. Every change to the state is a computation over these collections
	 * ({@link RigidBodyFeatures}), so the state of many bodies can be held in one bank and
	 * advanced by one kernel ({@link RigidBodySystem}). Setters copy the given values into the
	 * views; the views must not be reassigned. When the state moves into a bank its views are
	 * replaced, so callers keep the {@link RigidBody} or the {@link State}, not the vectors.</p>
	 *
	 * <p>A state owns the memory it allocates: its working buffers, and the collections that hold
	 * its values until it moves into a bank, which it destroys when it moves. A bank is owned by
	 * whoever allocated it (such as a {@link RigidBodySystem}), never by the state.</p>
	 */
	class State implements RigidBodyFeatures, TransformMatrixFeatures, Destroyable {
		/** {@code true} once {@link #init} has been called; prevents double-initialization. */
		private boolean inited = false;

		/** Listeners notified each time {@link #update(double)} advances the state. */
		protected ArrayList<Temporal> listeners;

		/** The rows of the state, shaped {@code (8, 3)}. */
		private PackedCollection data;

		/** The inverse of the upper 3x3 block of the inertia tensor, shaped {@code (3, 3)}. */
		private PackedCollection inverseInertia;

		/** The inverse mass and the coefficient of restitution, shaped {@code (2)}. */
		private PackedCollection properties;

		/**
		 * The collections this state allocated to hold its values, until it moves into a bank;
		 * {@code null} once it has moved.
		 */
		@Owned
		private List<PackedCollection> ownBanks;

		/** The time step of {@link #update(double)}, shaped {@code (1)}. */
		@Owned
		private PackedCollection step;

		/** The next state, written by the compiled update before it is copied into {@link #data}. */
		@Owned
		private PackedCollection next;

		/** The compiled {@link #update(double)} step, built on first use for the current memory. */
		private Evaluable<? extends PackedCollection> integration;

		/**
		 * The linear impulse followed by the angular impulse applied by {@link #applyImpulses()},
		 * shaped {@code (6)}.
		 */
		@Owned
		private PackedCollection impulses;

		/** The compiled response to {@link #impulses}, built on first use for the current memory. */
		private Evaluable<? extends PackedCollection> impulseResponse;

		/** Coefficient of restitution (bounciness) for collision response. */
		private double e;

		/** Mass of the simulated body in simulation mass units. */
		private double mass;

		/** Moment of inertia matrix; transforms angular velocity to angular momentum. */
		private TransformMatrix in;

		/** Position in world space; a view of row {@link #LOCATION}. */
		public Vector x;

		/** Orientation represented as a rotation vector; a view of row {@link #ROTATION}. */
		public Vector r;

		/** Linear momentum (mass * velocity); a view of row {@link #LINEAR_MOMENTUM}. */
		public Vector p;

		/** Angular momentum (inertia * angular velocity); a view of row {@link #ANGULAR_MOMENTUM}. */
		public Vector l;

		/** Linear velocity; a view of row {@link #LINEAR_VELOCITY}. */
		public Vector v;

		/** Angular velocity; a view of row {@link #ANGULAR_VELOCITY}. */
		public Vector w;

		/** Net force currently applied to the body; a view of row {@link #FORCE}. */
		public Vector f;

		/** Net torque currently applied to the body; a view of row {@link #TORQUE}. */
		public Vector t;

		/** Creates a state whose memory is its own, holding zeros until {@link #init} is called. */
		public State() {
			this.step = new PackedCollection(1);
			this.next = new PackedCollection(shape(1, STATE_ROWS, 3));
			this.impulses = new PackedCollection(shape(6));
			List<PackedCollection> banks = List.of(new PackedCollection(shape(1, STATE_ROWS, 3)),
					new PackedCollection(shape(1, 3, 3)), new PackedCollection(shape(1, PROPERTY_COUNT)));
			bind(banks.get(0), banks.get(1), banks.get(2), 0);
			this.ownBanks = new ArrayList<>(banks);
		}

		/**
		 * Initializes this RigidBody object with the specified location, rotation,
		 * linear and angular velocity, force, and torque. The values are copied.
		 *
		 * @param x  location
		 * @param r  rotation
		 * @param v  linear velocity
		 * @param w  angular velocity
		 * @param f  force
		 * @param t  torque
		 * @param mass  total mass of the simulated rigid body
		 * @param inertia  moment of inertia matrix
		 * @param e  coefficient of restitution
		 */
		public void init(Vector x, Vector r, Vector v, Vector w, Vector f, Vector t,
				double mass, TransformMatrix inertia, double e) {
			if (this.inited) throw new RuntimeException("Rigid body state has already been initialized.");

			this.listeners = new ArrayList<>();

			setLocation(x);
			setRotation(r);
			setForce(f);
			setTorque(t);
			this.e = e;
			setInertia(inertia);
			this.w.setFrom(0, w);
			this.v.setFrom(0, v);
			setMass(mass);

			this.inited = true;
		}

		/**
		 * Moves this state into row {@code index} of the given banks, copying its current values,
		 * and makes its vectors views of that row. Views obtained before the move no longer
		 * refer to this state, and the collections this state allocated for itself are destroyed.
		 *
		 * @param states         the state bank, shaped {@code (N, 8, 3)}
		 * @param inertias       the inverse inertia bank, shaped {@code (N, 3, 3)}
		 * @param scalars        the scalar property bank, shaped {@code (N, 2)}
		 * @param index          the row of the banks this state moves to
		 */
		public void bind(PackedCollection states, PackedCollection inertias,
						 PackedCollection scalars, int index) {
			int stateSize = STATE_ROWS * 3;
			PackedCollection nextData = states.range(shape(1, STATE_ROWS, 3), index * stateSize);
			PackedCollection nextInertia = inertias.range(shape(1, 3, 3), index * 9);
			PackedCollection nextProperties = scalars.range(shape(1, PROPERTY_COUNT), index * PROPERTY_COUNT);

			if (data != null) {
				nextData.setFrom(0, data);
				nextInertia.setFrom(0, inverseInertia);
				nextProperties.setFrom(0, properties);
			}

			this.data = nextData;
			this.inverseInertia = nextInertia;
			this.properties = nextProperties;
			this.integration = null;
			this.impulseResponse = null;

			this.x = new Vector(states, index * stateSize + LOCATION * 3);
			this.r = new Vector(states, index * stateSize + ROTATION * 3);
			this.p = new Vector(states, index * stateSize + LINEAR_MOMENTUM * 3);
			this.l = new Vector(states, index * stateSize + ANGULAR_MOMENTUM * 3);
			this.v = new Vector(states, index * stateSize + LINEAR_VELOCITY * 3);
			this.w = new Vector(states, index * stateSize + ANGULAR_VELOCITY * 3);
			this.f = new Vector(states, index * stateSize + FORCE * 3);
			this.t = new Vector(states, index * stateSize + TORQUE * 3);

			if (ownBanks != null) {
				ownBanks.forEach(PackedCollection::destroy);
				ownBanks = null;
			}
		}

		/**
		 * Advances this state by the given time step, as {@link #integrate} describes, and
		 * notifies the update listeners.
		 *
		 * @param time  Time increment
		 */
		public void update(double time) {
			if (integration == null) {
				integration = Process.optimized(integrate(cp(data), cp(inverseInertia),
						cp(properties), cp(step))).get();
			}

			step.fill(time);
			advance(integration);
			notifyListeners();
		}

		/** Runs every update listener of this state. */
		public void notifyListeners() {
			for (Temporal listener : listeners) listener.tick().get().run();
		}

		/**
		 * Evaluates the given computation of the next state into a separate buffer and copies it
		 * into the state, so that no element of the state is read after it has been written.
		 *
		 * @param nextState the computation of the next state, shaped {@code (1, 8, 3)}
		 */
		private void advance(Evaluable<? extends PackedCollection> nextState) {
			nextState.into(next).evaluate();
			data.setFrom(0, next);
		}

		/**
		 * Applies a linear impulse to the body: the linear momentum grows by the impulse and the
		 * linear velocity is recomputed from it.
		 *
		 * @param impulse  the impulse vector to add to linear momentum
		 */
		public void linearImpulse(Producer<PackedCollection> impulse) {
			impulse(impulse, zeros(shape(3)));
		}

		/**
		 * Applies a linear impulse to the body.
		 *
		 * @param impulse  the impulse vector to add to linear momentum
		 * @see #linearImpulse(Producer)
		 */
		public void linearImpulse(Vector impulse) { impulse(impulse, new Vector()); }

		/**
		 * Applies an angular impulse to the body: the angular momentum grows by the impulse and
		 * the angular velocity is recomputed from it.
		 *
		 * @param impulse  the angular impulse vector to add to angular momentum
		 */
		public void angularImpulse(Vector impulse) { impulse(new Vector(), impulse); }

		/**
		 * Applies a linear and an angular impulse, given as values, to the body. The values are
		 * copied into the impulse buffer of this state, so no computation of them is compiled.
		 *
		 * @param linear  the impulse to add to linear momentum
		 * @param angular the impulse to add to angular momentum
		 * @see #impulse(Producer, Producer)
		 */
		public void impulse(Vector linear, Vector angular) {
			impulses.setFrom(0, linear);
			impulses.setFrom(3, angular);
			applyImpulses();
		}

		/**
		 * Applies a linear and an angular impulse to the body in one computation. The impulses are
		 * evaluated into a buffer of this state, and the response to them is compiled once for the
		 * current memory of the state and reused by every later impulse.
		 *
		 * @param linear  the impulse to add to linear momentum, shaped {@code (3)}
		 * @param angular the impulse to add to angular momentum, shaped {@code (3)}
		 */
		public void impulse(Producer<PackedCollection> linear, Producer<PackedCollection> angular) {
			concat(shape(6), linear, angular).into(impulses).evaluate();
			applyImpulses();
		}

		/** Adds the impulses held in {@link #impulses} to the momenta and refreshes the velocities. */
		private void applyImpulses() {
			if (impulseResponse == null) {
				impulseResponse = Process.optimized(applyImpulse(cp(data), cp(inverseInertia),
						cp(properties), cp(impulses.range(shape(1, 3), 0)),
						cp(impulses.range(shape(1, 3), 3)))).get();
			}

			advance(impulseResponse);
		}

		/**
		 * Registers a listener that is notified each time the state is updated.
		 *
		 * @param l  the listener to add
		 */
		public void addUpdateListener(Temporal l) { this.listeners.add(l); }

		/**
		 * Sets the mass of this body and recomputes its linear momentum ({@code m v}) and
		 * angular momentum ({@code I w}, from the {@link #getInertia() inertia tensor}, which
		 * does not depend on this mass) to remain consistent with the current velocities.
		 *
		 * @param mass  the new mass value
		 */
		public void setMass(double mass) {
			this.mass = mass;
			writeProperties();
			cp(this.v).multiply(mass).into(this.p).evaluate();
			refreshAngularMomentum();
		}

		/** Writes the inverse mass and the coefficient of restitution into the scalar properties. */
		private void writeProperties() {
			this.properties.fill(1.0 / this.mass, this.e);
		}

		/** Recomputes the angular momentum as the inertia tensor applied to the angular velocity. */
		private void refreshAngularMomentum() {
			transformAsOffset(this.in, cp(this.w)).into(this.l).evaluate();
		}

		public double getMass() { return this.mass; }
		public double getRestitution() { return this.e; }
		public TransformMatrix getInertia() { return this.in; }

		/**
		 * Sets the coefficient of restitution of this body.
		 *
		 * @param e the coefficient of restitution
		 */
		public void setRestitution(double e) {
			this.e = e;
			writeProperties();
		}

		/**
		 * Sets the inertia tensor of this body and stores its inverse for the computations of
		 * the angular velocity. The angular momentum is left as it is; see
		 * {@link #setAngularVelocity(Vector)} to make it consistent with the angular velocity.
		 *
		 * @param inertia the moment of inertia matrix
		 */
		public void setInertia(TransformMatrix inertia) {
			this.in = inertia;
			subset(shape(3, 3), reshape(shape(4, 4), cp(inertia.getInverse())), 0, 0)
					.into(this.inverseInertia).evaluate();
		}

		/**
		 * Sets the location by copying the given vector.
		 *
		 * @param x the new location
		 */
		public void setLocation(Vector x) { this.x.setFrom(0, x); }

		/**
		 * Sets the rotation by copying the given vector.
		 *
		 * @param r the new rotation
		 */
		public void setRotation(Vector r) { this.r.setFrom(0, r); }

		/**
		 * Sets the linear velocity and updates linear momentum accordingly.
		 *
		 * @param v  the new linear velocity vector
		 */
		public void setLinearVelocity(Vector v) {
			this.v.setFrom(0, v);
			cp(this.v).multiply(this.mass).into(this.p).evaluate();
		}

		/**
		 * Sets the angular velocity and updates angular momentum accordingly, as the
		 * {@link #getInertia() inertia tensor} applied to the angular velocity.
		 *
		 * @param w  the new angular velocity vector
		 */
		public void setAngularVelocity(Vector w) {
			this.w.setFrom(0, w);
			refreshAngularMomentum();
		}

		/**
		 * Sets the force by copying the given vector.
		 *
		 * @param f the new force
		 */
		public void setForce(Vector f) { this.f.setFrom(0, f); }

		/**
		 * Sets the torque by copying the given vector.
		 *
		 * @param t the new torque
		 */
		public void setTorque(Vector t) { this.t.setFrom(0, t); }

		public Vector getLocation() { return this.x; }
		public Vector getRotation() { return this.r; }
		public Vector getLinearMomentum() { return this.p; }
		public Vector getAngularMomentum() { return this.l; }
		public Vector getLinearVelocity() { return this.v; }
		public Vector getAngularVelocity() { return this.w; }
		public Vector getForce() { return this.f; }
		public Vector getTorque() { return this.t; }

		/**
		 * Returns a string representation of this state showing position, momentum, velocity, and force.
		 *
		 * @return a formatted string of the form {@code {position momentum velocity force}}
		 */
		@Override
		public String toString() {
			return "{" + this.x + " " + this.p + " " + this.v + " " + this.f + "}";
		}
	}
}
