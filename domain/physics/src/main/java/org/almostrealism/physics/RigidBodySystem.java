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

package org.almostrealism.physics;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.time.Temporal;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A set of {@link RigidBody rigid bodies} whose states are advanced together, one simulation step
 * at a time. The system is a {@link Temporal}: its {@link #tick()} describes one step as a list of
 * operations over every body at once, and the loop that repeats it belongs to the caller's
 * {@link org.almostrealism.time.SimulationRunner}.
 *
 * <h2>State</h2>
 * <p>The states of the {@code N} bodies are moved into one bank shaped {@code (N, 8, 3)} (see
 * {@link RigidBody.State#bind}), with the inverse inertia tensors in a bank shaped
 * {@code (N, 3, 3)} and the masses and coefficients of restitution in a bank shaped
 * {@code (N, 2)}. The time step is a collection of one value, set by {@link #setTimeStep(double)}
 * or, from the speeds of the bodies, by the operation {@link #adjustTimeStep(double)}.</p>
 *
 * <h2>Step</h2>
 * <p>One step is two coupled updates, each over every body at once:</p>
 * <ol>
 *   <li>the explicit Euler {@link RigidBodyFeatures#integrate integration} of every body;</li>
 *   <li>the force on every body, from the given force function, evaluated at the integrated
 *       locations, together with the {@link RigidBodyFeatures#respond impulse response} to every
 *       contact, computed from the integrated velocities.</li>
 * </ol>
 * <p>Each update is assigned to a next-state collection and copied back over the bank by a later
 * operation of the same step, so that no element of the state is read after it has been written.
 * The contacts are {@link RigidBody#contact(RigidBody) computed} for every pair of bodies that can
 * touch, and the response applies an impulse only where the computed contact flag is set and the
 * bodies are approaching, so no host code inspects a simulated value. The impulses of all contacts
 * are computed from the velocities before any of them is applied and summed per body. The step
 * ends with the update listeners of every body.</p>
 *
 * <h2>Host decisions</h2>
 * <p>The host decides only the structure: which bodies take part and which pairs can touch (from
 * the declared contact radii). The geometry of each contact, such
 * as the radius of a sphere, is part of the step, so a change to it after the step is built is not
 * seen by it.</p>
 *
 * <h2>Memory</h2>
 * <p>The system owns its banks and {@link #destroy()} releases them. The states of its bodies are
 * views of those banks until they move into another system. A state that is still in the banks
 * when they are released first moves back into memory of its own, with its current values, so a
 * body outlives the systems it has been part of.</p>
 *
 * @author Michael Murray
 */
public class RigidBodySystem implements RigidBodyFeatures, Temporal, Destroyable {
	/** The bodies of the system, in bank order. */
	private final List<RigidBody> bodies;

	/** The force on each body, as a computation shaped {@code (3)}. */
	private final Function<RigidBody, Producer<PackedCollection>> force;

	/** The states of the bodies, shaped {@code (N, 8, 3)}. */
	@Owned
	private PackedCollection states;

	/** The inverse inertia tensors of the bodies, shaped {@code (N, 3, 3)}. */
	@Owned
	private PackedCollection inertias;

	/** The masses and coefficients of restitution of the bodies, shaped {@code (N, 2)}. */
	@Owned
	private PackedCollection scalars;

	/** The next states, assigned by each update before being copied into {@link #states}. */
	@Owned
	private PackedCollection next;

	/** The time step, shaped {@code (1)}. */
	@Owned
	private PackedCollection dt;

	/**
	 * Builds a system of the given bodies, moving their states into the banks of the system.
	 *
	 * @param bodies the bodies, at least one
	 * @param force  the force on a body, as a computation shaped {@code (3)}; it is evaluated after
	 *               the integration of each step, so a computation over the location of the body
	 *               sees the integrated location
	 */
	public RigidBodySystem(List<RigidBody> bodies, Function<RigidBody, Producer<PackedCollection>> force) {
		if (bodies.isEmpty()) {
			throw new IllegalArgumentException("A rigid body system needs at least one body");
		}

		this.bodies = new ArrayList<>(bodies);
		this.force = force;
		int n = this.bodies.size();

		this.states = new PackedCollection(shape(n, STATE_ROWS, 3));
		this.next = new PackedCollection(shape(n, STATE_ROWS, 3));
		this.dt = new PackedCollection(1);
		this.inertias = new PackedCollection(shape(n, 3, 3));
		this.scalars = new PackedCollection(shape(n, PROPERTY_COUNT));

		for (int i = 0; i < n; i++) {
			this.bodies.get(i).getState().bind(states, inertias, scalars, i);
			this.bodies.get(i).refreshViews();
		}
	}

	/**
	 * Returns one step of every body: the integration and then the force and contact response,
	 * each assigned to the next states and copied back over the bank, followed by the update
	 * listeners of every body.
	 *
	 * @return the operations of one step
	 */
	@Override
	public Supplier<Runnable> tick() {
		OperationList step = new OperationList("Rigid Body Step", false);
		step.add(advance("Rigid Body Integration", cp(states), cp(next),
				integrate(cp(states), cp(inertias), cp(scalars), cp(dt))));
		step.add(advance("Rigid Body Response", cp(states), cp(next), response()));
		bodies.forEach(body -> step.add(body.getState().notification()));
		return step;
	}

	/**
	 * Builds the computation of the states after the forces are replaced and every contact is
	 * responded to. The pairs that can touch are the pairs {@code (j, k)}, {@code j < k}, for which
	 * {@link RigidBody#contact(RigidBody)} gives a computation.
	 *
	 * @return the computation of the next states
	 */
	private CollectionProducer response() {
		int n = bodies.size();
		CollectionProducer forces = concat(0, bodies.stream().map(force)
				.map(f -> reshape(shape(1, 3), f)).toArray(Producer[]::new));

		List<Producer<PackedCollection>> contacts = new ArrayList<>();
		List<int[]> pairs = new ArrayList<>();

		for (int j = 0; j < n; j++) {
			for (int k = j + 1; k < n; k++) {
				CollectionProducer contact = bodies.get(j).contact(bodies.get(k));

				if (contact != null) {
					contacts.add(contact.reshape(1, CONTACT_SIZE));
					pairs.add(new int[] { j, k });
				}
			}
		}

		if (contacts.isEmpty()) {
			return applyImpulse(cp(states), cp(inertias), cp(scalars),
					zeros(shape(n, 3)), zeros(shape(n, 3)), forces);
		}

		return respond(cp(states), cp(inertias), cp(scalars),
				concat(0, contacts.toArray(new Producer[0])),
				pairMembers(pairs, 0), pairMembers(pairs, 1), forces);
	}

	/**
	 * Returns the index of one of the two bodies of every pair, as a constant. The pairs are part
	 * of the structure of the step, which the host decides.
	 *
	 * @param pairs  the pairs of bodies
	 * @param member the body of each pair, {@code 0} or {@code 1}
	 * @return the indices, shaped {@code (P)}
	 */
	private CollectionProducer pairMembers(List<int[]> pairs, int member) {
		return c(pairs.stream().mapToDouble(pair -> pair[member]).toArray());
	}

	/**
	 * Returns the mean linear speed of the bodies: the mean of the lengths of the
	 * {@link #LINEAR_VELOCITY linear velocities} in the states bank.
	 *
	 * @return the mean speed, shaped {@code (1)}
	 */
	public CollectionProducer meanSpeed() {
		int n = bodies.size();
		return length(1, stateRow(cp(states), LINEAR_VELOCITY)).reshape(shape(n).traverse(0)).mean();
	}

	/**
	 * Returns the bodies of this system, in bank order.
	 *
	 * @return the bodies
	 */
	public List<RigidBody> getBodies() { return bodies; }

	/**
	 * Returns the time step that the next {@link #tick() step} advances the bodies by.
	 *
	 * @return the time step, shaped {@code (1)}
	 */
	public CollectionProducer timeStep() { return cp(dt); }

	/**
	 * Returns the operation that sets the {@link #timeStep() time step} so that a body moving at
	 * the {@link #meanSpeed() mean speed} travels the given distance during it. When every body is
	 * at rest the time step is the given value itself. A simulation whose steps shorten as the
	 * bodies speed up runs this after each {@link #tick() step}.
	 *
	 * @param distance the distance to travel in one step
	 * @return the operation
	 */
	public Supplier<Runnable> adjustTimeStep(double distance) {
		CollectionProducer speed = meanSpeed();
		return a("Rigid Body Time Step", cp(dt),
				greaterThan(speed, c(0.0), c(distance).divide(speed), c(distance)));
	}

	/**
	 * Sets the time step that the next {@link #tick() step} advances the bodies by.
	 *
	 * @param time the time step
	 */
	public void setTimeStep(double time) {
		dt.fill(time);
	}

	/**
	 * Releases the banks of this system, after every body whose state is still in them has
	 * {@link RigidBody.State#leave moved} into memory of its own. A body that has itself been
	 * destroyed no longer has a state to move.
	 */
	@Override
	public void destroy() {
		if (states != null) {
			bodies.stream()
					.filter(body -> body.getState() != null && body.getState().leave(states))
					.forEach(RigidBody::refreshViews);
		}

		Destroyable.super.destroy();
	}
}
