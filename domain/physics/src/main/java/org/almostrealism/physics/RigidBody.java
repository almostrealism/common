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
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.Camera;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.geometry.TransformMatrixFeatures;
import org.almostrealism.hardware.OperationList;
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
public interface RigidBody extends RigidBodyFeatures {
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
		CollectionProducer point = cp(centre);
		CollectionProducer normal = surfaceNormal(point);
		CollectionProducer distance = surfaceDistance(point);
		CollectionProducer touching = greaterThan(c(radius), distance, c(1.0), c(0.0), true);
		return concat(shape(CONTACT_SIZE),
				point.subtract(normal.multiply(distance)), normal.multiply(orientation), touching);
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
	 */
	void updateModel();

	/**
	 * Refers again to the vectors of the {@link #getState() state}, which are replaced when the
	 * memory holding it moves into or out of the banks of a {@link RigidBodySystem}. The values
	 * of the state are the same before and after the move, so nothing is computed from them.
	 */
	void refreshViews();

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
	 * {@link RigidBodyFeatures} describes, and the inverse inertia tensor and the mass and
	 * coefficient of restitution are two further collections; the public vector fields are views
	 * of those rows. Every change to the state is a computation over these collections
	 * ({@link RigidBodyFeatures}), so the state of many bodies can be held in one bank and
	 * advanced by one kernel ({@link RigidBodySystem}). {@link #update(Producer)} and
	 * {@link #impulse(Producer, Producer)} describe changes to this body alone, as operations
	 * that the caller composes and runs. Setters copy the given values into the views; the views
	 * must not be reassigned. When the state moves into a bank its views are replaced, so callers
	 * keep the {@link RigidBody} or the {@link State}, not the vectors.</p>
	 *
	 * <p>A state owns the memory it allocates: its working buffer, and the collections that hold
	 * its values until it moves into a bank, which it destroys when it moves. A bank is owned by
	 * whoever allocated it (such as a {@link RigidBodySystem}), never by the state, and the state
	 * {@link #leave leaves} it, for memory of its own again, before it is released.</p>
	 */
	class State implements RigidBodyFeatures, TransformMatrixFeatures, Destroyable {
		/** {@code true} once {@link #init} has been called; prevents double-initialization. */
		private boolean inited = false;

		/** Listeners notified each time a {@link #update(Producer) step} advances the state. */
		protected ArrayList<Temporal> listeners;

		/** The state bank that {@link #data} is a row of. */
		private PackedCollection bank;

		/** The rows of the state, shaped {@code (8, 3)}. */
		private PackedCollection data;

		/** The inverse of the upper 3x3 block of the inertia tensor, shaped {@code (3, 3)}. */
		private PackedCollection inverseInertia;

		/** The mass and the coefficient of restitution, shaped {@code (2)}. */
		private PackedCollection properties;

		/**
		 * The collections this state allocated to hold its values, until it moves into a bank;
		 * {@code null} once it has moved.
		 */
		@Owned
		private List<PackedCollection> ownBanks;

		/** The next state, assigned by each change before it is copied into {@link #data}. */
		@Owned
		private PackedCollection next;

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
			this.next = new PackedCollection(shape(1, STATE_ROWS, 3));
			bindOwn();
		}

		/** Moves this state into newly allocated memory of its own. */
		private void bindOwn() {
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
			this.w.setFrom(0, w);
			this.v.setFrom(0, v);
			setInertia(inertia);
			setRestitution(e);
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
			PackedCollection nextData = states.get(index, shape(1, STATE_ROWS, 3));
			PackedCollection nextInertia = inertias.get(index, shape(1, 3, 3));
			PackedCollection nextProperties = scalars.get(index, shape(1, PROPERTY_COUNT));

			if (data != null) {
				nextData.setFrom(0, data);
				nextInertia.setFrom(0, inverseInertia);
				nextProperties.setFrom(0, properties);
			}

			this.bank = states;
			this.data = nextData;
			this.inverseInertia = nextInertia;
			this.properties = nextProperties;

			this.x = Vector.view(data, LOCATION);
			this.r = Vector.view(data, ROTATION);
			this.p = Vector.view(data, LINEAR_MOMENTUM);
			this.l = Vector.view(data, ANGULAR_MOMENTUM);
			this.v = Vector.view(data, LINEAR_VELOCITY);
			this.w = Vector.view(data, ANGULAR_VELOCITY);
			this.f = Vector.view(data, FORCE);
			this.t = Vector.view(data, TORQUE);

			if (ownBanks != null) {
				ownBanks.forEach(PackedCollection::destroy);
				ownBanks = null;
			}
		}

		/**
		 * Moves this state out of the given state bank into memory of its own, copying its current
		 * values, so that the bank can be released while the state stays usable. A state that is
		 * not in the bank, because it has moved on to another one, or that has been destroyed is
		 * left as it is.
		 *
		 * @param states the state bank to leave
		 * @return true if the state moved, so that its vectors have been replaced
		 */
		public boolean leave(PackedCollection states) {
			if (bank != states || next == null) return false;

			bindOwn();
			return true;
		}

		/**
		 * Returns one step of this state alone: the explicit Euler {@link #integrate integration}
		 * over the given time step, followed by the update listeners. Many bodies are advanced
		 * together, and their contacts resolved, by a {@link RigidBodySystem}.
		 *
		 * @param time the time step, shaped {@code (1)}
		 * @return the operations of the step
		 */
		public OperationList update(Producer<PackedCollection> time) {
			OperationList op = new OperationList("Rigid Body Update", false);
			op.add(advance("Rigid Body Integration", cp(data), cp(next),
					integrate(cp(data), cp(inverseInertia), cp(properties), time)));
			op.add(notification());
			return op;
		}

		/**
		 * Returns the ticks of every update listener of this state, which a step that advances the
		 * state runs after it.
		 *
		 * @return the listener ticks, empty when there are none
		 */
		public OperationList notification() {
			OperationList op = new OperationList("Rigid Body Listeners", false);
			if (listeners != null) listeners.forEach(listener -> op.add(listener.tick()));
			return op;
		}

		/**
		 * Returns the operations that apply a linear and an angular impulse to the body: the
		 * momenta grow by the impulses and the velocities are recomputed from them, as
		 * {@link #applyImpulse} describes.
		 *
		 * @param linear  the impulse to add to linear momentum, shaped {@code (3)}
		 * @param angular the impulse to add to angular momentum, shaped {@code (3)}
		 * @return the operations of the change
		 */
		public OperationList impulse(Producer<PackedCollection> linear, Producer<PackedCollection> angular) {
			return advance("Rigid Body Impulse", cp(data), cp(next),
					applyImpulse(cp(data), cp(inverseInertia), cp(properties),
							reshape(shape(1, 3), linear), reshape(shape(1, 3), angular),
							stateRow(cp(data), FORCE)));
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
			this.properties.get(MASS, shape(1)).fill(mass);
			assign(cp(this.v).multiply(mass()), this.p);
			refreshAngularMomentum();
		}

		/**
		 * Computes a value into the memory of this state. The computation is optimized first, as
		 * {@link Producer#evaluate(Object...)} does, which {@link Producer#into(Object)} does not.
		 *
		 * @param value       the value to compute
		 * @param destination the part of the state that receives it
		 */
		private void assign(Producer<PackedCollection> value, PackedCollection destination) {
			Process.optimized(value).get().into(destination).evaluate();
		}

		/** Recomputes the angular momentum as the inertia tensor applied to the angular velocity. */
		private void refreshAngularMomentum() {
			assign(transformAsOffset(this.in, cp(this.w)), this.l);
		}

		/**
		 * Returns the mass as a computation over the memory of this state, from which values that
		 * depend on the mass are computed.
		 *
		 * @return the mass, shaped {@code (1)}
		 */
		public CollectionProducer mass() { return cp(this.properties.get(MASS, shape(1))); }

		public double getMass() { return this.properties.toDouble(MASS); }
		public double getRestitution() { return this.properties.toDouble(RESTITUTION); }
		public TransformMatrix getInertia() { return this.in; }

		/**
		 * Sets the coefficient of restitution of this body.
		 *
		 * @param e the coefficient of restitution
		 */
		public void setRestitution(double e) {
			this.properties.get(RESTITUTION, shape(1)).fill(e);
		}

		/**
		 * Sets the inertia tensor of this body and stores its inverse for the computations of
		 * the angular velocity. The angular momentum is recomputed to remain consistent with the
		 * current angular velocity.
		 *
		 * @param inertia the moment of inertia matrix
		 */
		public void setInertia(TransformMatrix inertia) {
			this.in = inertia;
			assign(subset(shape(3, 3), reshape(shape(4, 4), cp(inertia.getInverse())), 0, 0),
					this.inverseInertia);
			refreshAngularMomentum();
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
			assign(cp(this.v).multiply(mass()), this.p);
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
