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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.time.Temporal;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * A set of {@link RigidBody rigid bodies} whose states are advanced together, one simulation step
 * at a time.
 *
 * <h2>State</h2>
 * <p>The states of the {@code N} bodies are moved into one bank shaped {@code (N, 8, 3)} (see
 * {@link RigidBody.State#bind}), with the inverse inertia tensors in a bank shaped
 * {@code (N, 3, 3)} and the inverse masses and coefficients of restitution in a bank shaped
 * {@code (N, 2)}. The time step is a collection of one value.</p>
 *
 * <h2>Step</h2>
 * <p>{@link #tick()} describes one step as operations over every body at once:</p>
 * <ol>
 *   <li>the explicit Euler {@link RigidBodyFeatures#integrate integration} of every body;</li>
 *   <li>the force on every body, from the given force function, evaluated at the integrated
 *       locations, together with the {@link RigidBodyFeatures#respond impulse response} to every
 *       contact, computed from the integrated velocities;</li>
 *   <li>the update listeners of every body.</li>
 * </ol>
 * <p>Each of the first two is assigned to a separate buffer and copied over the bank by a later
 * operation ({@link RigidBodyFeatures#advance}), so that no element of the state is read after it
 * has been written. The contacts are {@link RigidBody#contact(RigidBody) computed} for every pair
 * of bodies that can touch, and the response applies an impulse only where the computed contact
 * flag is set and the bodies are approaching. The impulses of all contacts are computed from the
 * velocities before any of them is applied and summed per body.</p>
 *
 * <p>{@link #step(double)} is the step boundary: it sets the time step and runs the step, which is
 * compiled once, when the bodies are bound, as the step of a
 * {@link org.almostrealism.time.SimulationRunner} is.</p>
 *
 * <h2>Host decisions</h2>
 * <p>The host decides only the structure: which bodies take part, which pairs can touch (from the
 * declared contact radii), and the length of each time step. The geometry of each contact, such
 * as the radius of a sphere, is part of the compiled step, so a change to it after the bodies are
 * bound is not seen by the step, and neither is an update listener added after it.</p>
 *
 * <h2>Memory</h2>
 * <p>The instance owns its banks and {@link #destroy()} releases them. The states of its bodies
 * are views of those banks, so the bodies must not be used once it is destroyed.</p>
 *
 * @author Michael Murray
 */
public class RigidBodySystem implements RigidBodyFeatures, Temporal, Destroyable {
	/** The bodies, in bank order. */
	private final List<RigidBody> bodies;

	/** The force function the bodies were bound with. */
	private final Function<RigidBody, Producer<PackedCollection>> force;

	/** The states of the bodies, shaped {@code (N, 8, 3)}. */
	@Owned
	private PackedCollection states;

	/** The inverse inertia tensors of the bodies, shaped {@code (N, 3, 3)}. */
	@Owned
	private PackedCollection inertias;

	/** The inverse masses and coefficients of restitution of the bodies, shaped {@code (N, 2)}. */
	@Owned
	private PackedCollection scalars;

	/** The next states, assigned by each step before being copied into {@link #states}. */
	@Owned
	private PackedCollection next;

	/** The time step, shaped {@code (1)}. */
	@Owned
	private PackedCollection dt;

	/** The pairs of bodies that can touch, as {@link #touchingPairs()} returns them. */
	private final List<int[]> touching;

	/** The compiled {@link #tick()}, run by {@link #step(double)}. */
	private final Runnable compiledStep;

	/**
	 * Builds a system of the given bodies, moving their states into its banks.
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
			this.bodies.get(i).updateModel();
		}

		this.touching = touchingPairs();
		this.compiledStep = Process.optimized(tick().flatten()).get();
	}

	/**
	 * Returns the operations of one step of every body, over the time step held in {@link #dt}
	 * (see the class description).
	 *
	 * @return the step operations
	 */
	@Override
	public OperationList tick() {
		CollectionProducer forces = concat(0, bodies.stream().map(force)
				.map(f -> reshape(shape(1, 3), f)).toArray(Producer[]::new));

		OperationList op = new OperationList("Rigid Body System Step", false);
		op.add(advance(cp(states), cp(next), integrate(cp(states), cp(inertias), cp(scalars), cp(dt))));
		op.add(advance(cp(states), cp(next), response(forces)));
		bodies.forEach(body -> op.add(body.getState().updateListeners()));
		return op;
	}

	/**
	 * Returns the pairs {@code (j, k)}, {@code j < k}, of bodies that can touch: those for which
	 * {@link RigidBody#contact(RigidBody)} gives a computation. Which pairs these are is decided
	 * from the declared contact radii, never from simulated values.
	 *
	 * @return the indices of the two bodies of every pair that can touch, in order of {@code j}
	 *         then {@code k}
	 */
	private List<int[]> touchingPairs() {
		List<int[]> pairs = new ArrayList<>();

		for (int j = 0; j < bodies.size(); j++) {
			for (int k = j + 1; k < bodies.size(); k++) {
				if (bodies.get(j).contact(bodies.get(k)) != null) pairs.add(new int[] { j, k });
			}
		}

		return pairs;
	}

	/**
	 * Returns the index of one body of every pair that can touch, as a constant: the structure
	 * the host decides, which is part of the expression rather than an argument of the kernel.
	 *
	 * @param member {@code 0} for the first body of every pair, {@code 1} for the second
	 * @return the indices, shaped {@code (P)}
	 */
	private CollectionProducer pairIndices(int member) {
		return c(touching.stream().mapToDouble(pair -> pair[member]).toArray());
	}

	/**
	 * Builds the computation of the states after the forces are replaced and every contact is
	 * responded to.
	 *
	 * @param forces the force on every body, shaped {@code (N, 3)}
	 * @return the computation of the next states
	 */
	private CollectionProducer response(CollectionProducer forces) {
		int n = bodies.size();

		if (touching.isEmpty()) {
			return applyImpulse(cp(states), cp(inertias), cp(scalars),
					zeros(shape(n, 3)), zeros(shape(n, 3)), forces);
		}

		Producer[] contacts = touching.stream()
				.map(pair -> bodies.get(pair[0]).contact(bodies.get(pair[1])).reshape(1, CONTACT_SIZE))
				.toArray(Producer[]::new);
		return respond(cp(states), cp(inertias), cp(scalars), concat(0, contacts),
				pairIndices(0), pairIndices(1), forces);
	}

	/**
	 * Returns the bodies, in bank order.
	 *
	 * @return the bodies
	 */
	public List<RigidBody> getBodies() { return bodies; }

	/**
	 * Advances every body by the given time step, then runs the update listeners of every body.
	 * This is the step boundary.
	 *
	 * @param time the time step
	 */
	public void step(double time) {
		dt.fill(time);
		compiledStep.run();
	}

	/**
	 * Returns the computation of the mean linear speed of the bodies.
	 *
	 * @return the mean of the lengths of the linear velocities, shaped {@code (1)}
	 * @see RigidBodyFeatures#meanSpeed(Producer)
	 */
	public CollectionProducer meanSpeed() {
		return meanSpeed(stateRow(cp(states), LINEAR_VELOCITY));
	}
}
