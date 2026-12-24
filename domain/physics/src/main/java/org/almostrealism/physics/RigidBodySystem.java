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

import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * A set of {@link RigidBody rigid bodies} whose states are advanced together, one simulation step
 * at a time, by computations compiled once when the system is built.
 *
 * <h2>State</h2>
 * <p>The states of the {@code N} bodies are moved into one bank shaped {@code (N, 8, 3)} (see
 * {@link RigidBody.State#bind}), with the inverse inertia tensors in a bank shaped
 * {@code (N, 3, 3)} and the inverse masses and coefficients of restitution in a bank shaped
 * {@code (N, 2)}. The time step is a collection of one value.</p>
 *
 * <h2>Step</h2>
 * <p>{@link #step(double)} evaluates two compiled computations, each over every body at once:</p>
 * <ol>
 *   <li>the explicit Euler {@link RigidBodyFeatures#integrate integration} of every body;</li>
 *   <li>the force on every body, from the given force function, evaluated at the integrated
 *       locations, together with the {@link RigidBodyFeatures#respond impulse response} to every
 *       contact, computed from the integrated velocities.</li>
 * </ol>
 * <p>Each is evaluated into a separate buffer and copied into the bank, so that no element of the
 * state is read after it has been written. The contacts are
 * {@link RigidBody#contact(RigidBody) computed} for every pair of bodies that can touch, and the
 * response applies an impulse only where the computed contact flag is set and the bodies are
 * approaching, so no host code inspects a simulated value. The impulses of all contacts are
 * computed from the velocities before any of them is applied and summed per body.</p>
 *
 * <h2>Host decisions</h2>
 * <p>The host decides only the structure: which bodies take part, which pairs can touch (from the
 * declared contact radii), and the length of each time step. The geometry of each contact, such
 * as the radius of a sphere, is part of the compiled computation, so a change to it after the
 * system is built is not seen by the system.</p>
 *
 * <h2>Memory</h2>
 * <p>The system owns its banks and {@link #destroy()} releases them. The states of its bodies are
 * views of those banks, so the bodies must not be used once the system is destroyed.</p>
 *
 * @author Michael Murray
 */
public class RigidBodySystem implements RigidBodyFeatures, Destroyable {
	/** The bodies of the system, in bank order. */
	private final List<RigidBody> bodies;

	/** The states of the bodies, shaped {@code (N, 8, 3)}. */
	@Owned
	private PackedCollection states;

	/** The inverse inertia tensors of the bodies, shaped {@code (N, 3, 3)}. */
	@Owned
	private PackedCollection inertias;

	/** The inverse masses and coefficients of restitution of the bodies, shaped {@code (N, 2)}. */
	@Owned
	private PackedCollection scalars;

	/** The next states, written by a compiled computation before being copied into {@link #states}. */
	@Owned
	private PackedCollection next;

	/** The time step, shaped {@code (1)}. */
	@Owned
	private PackedCollection dt;

	/** The compiled integration of every body. */
	private final Evaluable<? extends PackedCollection> integration;

	/** The compiled force and contact response of every body. */
	private final Evaluable<? extends PackedCollection> response;

	/** The compiled mean linear speed of the bodies. */
	private final Evaluable<? extends PackedCollection> speed;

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
		int n = this.bodies.size();

		this.states = new PackedCollection(shape(n, STATE_ROWS, 3));
		this.next = new PackedCollection(shape(n, STATE_ROWS, 3));
		this.dt = new PackedCollection(1);
		this.inertias = new PackedCollection(shape(n, 3, 3));
		this.scalars = new PackedCollection(shape(n, PROPERTY_COUNT));

		for (int i = 0; i < n; i++) {
			this.bodies.get(i).getState().bind(states, inertias, scalars, i);
			this.bodies.get(i).updateModel();
		}

		this.integration = Process.optimized(integrate(cp(states), cp(inertias), cp(scalars), cp(dt))).get();

		CollectionProducer forces = concat(0, this.bodies.stream().map(force)
				.map(f -> reshape(shape(1, 3), f)).toArray(Producer[]::new));
		this.response = Process.optimized(response(forces)).get();
		this.speed = Process.optimized(length(stateRow(cp(states), LINEAR_VELOCITY))
				.reshape(shape(n).traverse(0)).sum().divide(n)).get();
	}

	/**
	 * Builds the computation of the states after the forces are replaced and every contact is
	 * responded to. The pairs that can touch are the pairs {@code (j, k)}, {@code j < k}, for which
	 * {@link RigidBody#contact(RigidBody)} gives a computation.
	 *
	 * @param forces the force on every body, shaped {@code (N, 3)}
	 * @return the computation of the next states
	 */
	private CollectionProducer response(CollectionProducer forces) {
		int n = bodies.size();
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

		CollectionProducer first = concat(0, pairs.stream().map(pair -> c((double) pair[0]))
				.toArray(Producer[]::new));
		CollectionProducer second = concat(0, pairs.stream().map(pair -> c((double) pair[1]))
				.toArray(Producer[]::new));

		return respond(cp(states), cp(inertias), cp(scalars),
				concat(0, contacts.toArray(new Producer[0])), first, second,
				incidence(first, n), incidence(second, n),
				forces);
	}

	/**
	 * Returns the bodies of this system, in bank order.
	 *
	 * @return the bodies
	 */
	public List<RigidBody> getBodies() { return bodies; }

	/**
	 * Advances every body by the given time step, then notifies the update listeners of every
	 * body.
	 *
	 * @param time the time step
	 */
	public void step(double time) {
		dt.fill(time);
		advance(integration);
		advance(response);
		bodies.forEach(body -> body.getState().notifyListeners());
	}

	/**
	 * Evaluates the given computation of the next states into a separate buffer and copies it into
	 * the state bank.
	 *
	 * @param nextStates the computation of the next states
	 */
	private void advance(Evaluable<? extends PackedCollection> nextStates) {
		nextStates.into(next).evaluate();
		states.setFrom(0, next);
	}

	/**
	 * Returns the mean linear speed of the bodies.
	 *
	 * @return the mean of the lengths of the linear velocities
	 */
	public double getAverageLinearVelocity() {
		return speed.evaluate().toDouble(0);
	}
}
