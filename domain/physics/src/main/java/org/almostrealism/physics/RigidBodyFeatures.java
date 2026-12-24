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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.algebra.VectorFeatures;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;

import java.util.List;

/**
 * Producer graphs for rigid-body dynamics over a batch of bodies.
 *
 * <p>The state of {@code N} bodies is one collection shaped {@code (N, 8, 3)}: for each body the
 * rows {@link #LOCATION}, {@link #ROTATION}, {@link #LINEAR_MOMENTUM}, {@link #ANGULAR_MOMENTUM},
 * {@link #LINEAR_VELOCITY}, {@link #ANGULAR_VELOCITY}, {@link #FORCE} and {@link #TORQUE}. The
 * constant properties of the bodies are two further collections: the inverse inertia tensors,
 * shaped {@code (N, 3, 3)}, and the scalar properties, shaped {@code (N, 2)}, holding
 * {@link #MASS} and {@link #RESTITUTION}. Every method here builds a computation of the
 * next state from these collections; none of them evaluates anything, so a whole simulation step
 * compiles to kernels that run over all bodies at once.</p>
 *
 * <p>A contact between two bodies is a collection shaped {@code (7)}: the contact point, the unit
 * normal pointing from the first body toward the second, and a flag that is {@code 1} when the
 * bodies touch and {@code 0} otherwise (see {@link RigidBody#contact(RigidBody)}).</p>
 *
 * @see RigidBodySystem
 * @author Michael Murray
 */
public interface RigidBodyFeatures extends VectorFeatures, MatrixFeatures {
	/** Row of a body's state holding its location. */
	int LOCATION = 0;

	/** Row of a body's state holding its rotation vector. */
	int ROTATION = 1;

	/** Row of a body's state holding its linear momentum. */
	int LINEAR_MOMENTUM = 2;

	/** Row of a body's state holding its angular momentum. */
	int ANGULAR_MOMENTUM = 3;

	/** Row of a body's state holding its linear velocity. */
	int LINEAR_VELOCITY = 4;

	/** Row of a body's state holding its angular velocity. */
	int ANGULAR_VELOCITY = 5;

	/** Row of a body's state holding the force applied to it. */
	int FORCE = 6;

	/** Row of a body's state holding the torque applied to it. */
	int TORQUE = 7;

	/** The number of rows in the state of one body. */
	int STATE_ROWS = 8;

	/** Position of the mass within the scalar properties of a body. */
	int MASS = 0;

	/** Position of the coefficient of restitution within the scalar properties of a body. */
	int RESTITUTION = 1;

	/** The number of scalar properties of one body. */
	int PROPERTY_COUNT = 2;

	/** The number of values in a contact: point, normal and flag. */
	int CONTACT_SIZE = 7;

	/**
	 * Returns one row of every body's state.
	 *
	 * @param states the states of the bodies, shaped {@code (N, 8, 3)}
	 * @param row    the row to select, such as {@link #LOCATION}
	 * @return the selected row of every body, shaped {@code (N, 3)}
	 */
	default CollectionProducer stateRow(Producer<PackedCollection> states, int row) {
		int n = shape(states).length(0);
		return subset(shape(n, 1, 3), states, 0, row, 0).reshape(n, 3);
	}

	/**
	 * Returns one scalar property of every body.
	 *
	 * @param properties the scalar properties of the bodies, shaped {@code (N, 2)}
	 * @param property   the property to select, {@link #MASS} or {@link #RESTITUTION}
	 * @return the selected property of every body, shaped {@code (N, 1)}
	 */
	default CollectionProducer bodyProperty(Producer<PackedCollection> properties, int property) {
		int n = shape(properties).length(0);
		return subset(shape(n, 1), properties, 0, property);
	}

	/**
	 * Returns the mean of the lengths of the linear velocities of the given bodies.
	 *
	 * @param bodies the bodies, at least one
	 * @return the mean linear speed, shaped {@code (1)}
	 */
	default CollectionProducer meanLinearSpeed(List<RigidBody> bodies) {
		Producer[] speeds = bodies.stream()
				.map(body -> length(cp(body.getState().getLinearVelocity())))
				.toArray(Producer[]::new);
		return concat(0, speeds).sum().divide(bodies.size());
	}

	/**
	 * Multiplies each vector by its own 3x3 matrix, as the inverse inertia tensor of a body maps its
	 * angular momentum to its angular velocity.
	 *
	 * @param matrices the matrices, shaped {@code (N, 3, 3)}
	 * @param vectors  the vectors, shaped {@code (N, 3)}
	 * @return the products, shaped {@code (N, 3)}
	 */
	default CollectionProducer transformEach(Producer<PackedCollection> matrices,
											 Producer<PackedCollection> vectors) {
		int n = shape(vectors).length(0);
		CollectionProducer repeated = repeat(3, traverse(1, vectors)).reshape(n, 3, 3);
		return multiply(c(matrices), repeated).sum(2).reshape(n, 3);
	}

	/**
	 * Returns the mean linear speed of the bodies: the mean of the lengths of their linear
	 * velocities.
	 *
	 * @param velocities the linear velocities of the bodies, shaped {@code (N, 3)}
	 * @return the mean speed, shaped {@code (1)}
	 */
	default CollectionProducer meanSpeed(Producer<PackedCollection> velocities) {
		int n = shape(velocities).length(0);
		return length(traverse(1, velocities)).reshape(shape(n).traverse(0)).sum().divide(n);
	}

	/**
	 * Builds the operations that replace the states of the bodies by the given computation of
	 * their next states. A computation of the next states reads the states of other bodies (a
	 * contact couples two of them), so it is assigned to a separate buffer and copied over the
	 * states by a later operation, and the two operations are dispatched one after the other.
	 *
	 * @param states     the states of the bodies, shaped {@code (N, 8, 3)}
	 * @param next       a buffer of the same shape as the states
	 * @param nextStates the computation of the next states, shaped {@code (N, 8, 3)}
	 * @return the operations
	 */
	default OperationList advance(Producer<PackedCollection> states, Producer<PackedCollection> next,
								  Producer<PackedCollection> nextStates) {
		OperationList op = new OperationList("Rigid Body Advance", false);
		op.add(a(next, nextStates));
		op.add(a(states, next));
		return op;
	}

	/**
	 * Builds the explicit Euler step of every body over the time step {@code dt}:
	 * <pre>
	 * x' = x + v dt          r' = r + (I<sup>-1</sup> l &times; r) dt
	 * p' = p + f dt          l' = l + t dt
	 * v' = p' / m            w' = I<sup>-1</sup> l'
	 * </pre>
	 * Force and torque are carried over unchanged.
	 *
	 * @param states         the states of the bodies, shaped {@code (N, 8, 3)}
	 * @param inverseInertia the inverse inertia tensors, shaped {@code (N, 3, 3)}
	 * @param properties     the scalar properties, shaped {@code (N, 2)}
	 * @param dt             the time step, shaped {@code (1)}
	 * @return the next states, shaped {@code (N, 8, 3)}
	 */
	default CollectionProducer integrate(Producer<PackedCollection> states,
										 Producer<PackedCollection> inverseInertia,
										 Producer<PackedCollection> properties,
										 Producer<PackedCollection> dt) {
		int n = shape(states).length(0);
		CollectionProducer step = repeat(n, dt).reshape(n, 1);

		CollectionProducer x = stateRow(states, LOCATION);
		CollectionProducer r = stateRow(states, ROTATION);
		CollectionProducer p = stateRow(states, LINEAR_MOMENTUM);
		CollectionProducer l = stateRow(states, ANGULAR_MOMENTUM);
		CollectionProducer v = stateRow(states, LINEAR_VELOCITY);
		CollectionProducer f = stateRow(states, FORCE);
		CollectionProducer t = stateRow(states, TORQUE);

		CollectionProducer spin = crossProduct(transformEach(inverseInertia, l), r);
		CollectionProducer nextP = p.add(scale(f, step));
		CollectionProducer nextL = l.add(scale(t, step));

		return bodyState(x.add(scale(v, step)), r.add(scale(spin, step)),
				nextP, nextL, inverseInertia, properties, f, t);
	}

	/**
	 * Builds the states that result from adding a linear and an angular impulse to every body:
	 * the momenta grow by the impulses and the velocities are recomputed from them. Location,
	 * rotation, force and torque are carried over unchanged.
	 *
	 * @param states          the states of the bodies, shaped {@code (N, 8, 3)}
	 * @param inverseInertia  the inverse inertia tensors, shaped {@code (N, 3, 3)}
	 * @param properties      the scalar properties, shaped {@code (N, 2)}
	 * @param linearImpulse   the linear impulse of every body, shaped {@code (N, 3)}
	 * @param angularImpulse  the angular impulse of every body, shaped {@code (N, 3)}
	 * @return the next states, shaped {@code (N, 8, 3)}
	 */
	default CollectionProducer applyImpulse(Producer<PackedCollection> states,
											Producer<PackedCollection> inverseInertia,
											Producer<PackedCollection> properties,
											Producer<PackedCollection> linearImpulse,
											Producer<PackedCollection> angularImpulse) {
		return applyImpulse(states, inverseInertia, properties, linearImpulse, angularImpulse,
				stateRow(states, FORCE));
	}

	/**
	 * Builds the states that result from adding a linear and an angular impulse to every body and
	 * replacing the force applied to every body. The torque is carried over unchanged.
	 *
	 * @param states          the states of the bodies, shaped {@code (N, 8, 3)}
	 * @param inverseInertia  the inverse inertia tensors, shaped {@code (N, 3, 3)}
	 * @param properties      the scalar properties, shaped {@code (N, 2)}
	 * @param linearImpulse   the linear impulse of every body, shaped {@code (N, 3)}
	 * @param angularImpulse  the angular impulse of every body, shaped {@code (N, 3)}
	 * @param force           the new force on every body, shaped {@code (N, 3)}
	 * @return the next states, shaped {@code (N, 8, 3)}
	 */
	default CollectionProducer applyImpulse(Producer<PackedCollection> states,
											Producer<PackedCollection> inverseInertia,
											Producer<PackedCollection> properties,
											Producer<PackedCollection> linearImpulse,
											Producer<PackedCollection> angularImpulse,
											Producer<PackedCollection> force) {
		return bodyState(stateRow(states, LOCATION), stateRow(states, ROTATION),
				stateRow(states, LINEAR_MOMENTUM).add(linearImpulse),
				stateRow(states, ANGULAR_MOMENTUM).add(angularImpulse),
				inverseInertia, properties, force, stateRow(states, TORQUE));
	}

	/**
	 * Assembles the states of the bodies from their rows, deriving the velocities from the momenta:
	 * {@code v = p / m} and {@code w = I}<sup>-1</sup>{@code  l}.
	 *
	 * @param location        the locations, shaped {@code (N, 3)}
	 * @param rotation        the rotation vectors, shaped {@code (N, 3)}
	 * @param linearMomentum  the linear momenta, shaped {@code (N, 3)}
	 * @param angularMomentum the angular momenta, shaped {@code (N, 3)}
	 * @param inverseInertia  the inverse inertia tensors, shaped {@code (N, 3, 3)}
	 * @param properties      the scalar properties, shaped {@code (N, 2)}
	 * @param force           the forces, shaped {@code (N, 3)}
	 * @param torque          the torques, shaped {@code (N, 3)}
	 * @return the states, shaped {@code (N, 8, 3)}
	 */
	default CollectionProducer bodyState(Producer<PackedCollection> location,
									 Producer<PackedCollection> rotation,
									 Producer<PackedCollection> linearMomentum,
									 Producer<PackedCollection> angularMomentum,
									 Producer<PackedCollection> inverseInertia,
									 Producer<PackedCollection> properties,
									 Producer<PackedCollection> force,
									 Producer<PackedCollection> torque) {
		int n = shape(location).length(0);
		CollectionProducer linearVelocity = c(linearMomentum).divide(bodyProperty(properties, MASS));
		CollectionProducer angularVelocity = transformEach(inverseInertia, angularMomentum);

		return concat(1,
				reshape(shape(n, 1, 3), location), reshape(shape(n, 1, 3), rotation),
				reshape(shape(n, 1, 3), linearMomentum), reshape(shape(n, 1, 3), angularMomentum),
				reshape(shape(n, 1, 3), linearVelocity), reshape(shape(n, 1, 3), angularVelocity),
				reshape(shape(n, 1, 3), force), reshape(shape(n, 1, 3), torque));
	}

	/**
	 * Builds the impulse-based response to a set of contacts, applied simultaneously.
	 *
	 * <p>For each contact between bodies {@code a} and {@code b}, with contact point {@code c},
	 * unit normal {@code n} from {@code a} toward {@code b}, arms {@code ra = c - xa} and
	 * {@code rb = c - xb}, the closing speed is
	 * {@code s = n . ((va + wa x ra) - (vb + wb x rb))} and the impulse magnitude is</p>
	 * <pre>
	 * j = (1 + e) s / (1/ma + 1/mb + n . ((Ia<sup>-1</sup>(ra x n)) x ra) + n . ((Ib<sup>-1</sup>(rb x n)) x rb))
	 * </pre>
	 * <p>where {@code e} is the mean of the two coefficients of restitution. The impulse is applied
	 * only when the contact flag is set and the bodies are approaching ({@code s > 0}): body
	 * {@code b} receives {@code j n} and angular impulse {@code rb x j n}, body {@code a} receives
	 * {@code -j n} and {@code ra x -j n}. Every impulse is computed from the velocities before any
	 * of them is applied, and the impulses on each body are summed.</p>
	 *
	 * @param states          the states of the bodies, shaped {@code (N, 8, 3)}
	 * @param inverseInertia  the inverse inertia tensors, shaped {@code (N, 3, 3)}
	 * @param properties      the scalar properties, shaped {@code (N, 2)}
	 * @param contacts        the contacts, shaped {@code (P, 7)}
	 * @param first           the index of the first body of each contact, shaped {@code (P)}
	 * @param second          the index of the second body of each contact, shaped {@code (P)}
	 * @param force           the new force on every body, shaped {@code (N, 3)}
	 * @return the states after the response, shaped {@code (N, 8, 3)}
	 */
	default CollectionProducer respond(Producer<PackedCollection> states,
									   Producer<PackedCollection> inverseInertia,
									   Producer<PackedCollection> properties,
									   Producer<PackedCollection> contacts,
									   Producer<PackedCollection> first,
									   Producer<PackedCollection> second,
									   Producer<PackedCollection> force) {
		int n = shape(states).length(0);
		int pairs = shape(contacts).length(0);
		int n = shape(states).length(0);
		CollectionProducer firstIncidence = oneHotRows(n, first).transpose().reshape(n, pairs);
		CollectionProducer secondIncidence = oneHotRows(n, second).transpose().reshape(n, pairs);

		CollectionProducer point = subset(shape(pairs, 3), contacts, 0, 0);
		CollectionProducer normal = subset(shape(pairs, 3), contacts, 0, 3);
		CollectionProducer touching = subset(shape(pairs, 1), contacts, 0, 6);

		TraversalPolicy perContact = shape(pairs, 3);
		CollectionProducer armA = point.subtract(rows(perContact, stateRow(states, LOCATION), first));
		CollectionProducer armB = point.subtract(rows(perContact, stateRow(states, LOCATION), second));
		CollectionProducer pointVelocityA = rows(perContact, stateRow(states, LINEAR_VELOCITY), first)
				.add(crossProduct(rows(perContact, stateRow(states, ANGULAR_VELOCITY), first), armA));
		CollectionProducer pointVelocityB = rows(perContact, stateRow(states, LINEAR_VELOCITY), second)
				.add(crossProduct(rows(perContact, stateRow(states, ANGULAR_VELOCITY), second), armB));
		CollectionProducer closing = dotProduct(normal, pointVelocityA.subtract(pointVelocityB))
				.reshape(pairs, 1);

		CollectionProducer inverseMassA = rows(shape(pairs, 1), bodyProperty(properties, MASS), first).pow(-1.0);
		CollectionProducer inverseMassB = rows(shape(pairs, 1), bodyProperty(properties, MASS), second).pow(-1.0);
		CollectionProducer restitution = rows(shape(pairs, 1), bodyProperty(properties, RESTITUTION), first)
				.add(rows(shape(pairs, 1), bodyProperty(properties, RESTITUTION), second)).multiply(0.5);

		CollectionProducer denominator = inverseMassA.add(inverseMassB)
				.add(angularResistance(inverseInertia, first, armA, normal))
				.add(angularResistance(inverseInertia, second, armB, normal));
		CollectionProducer approaching = greaterThan(closing, c(0.0), c(1.0), c(0.0));
		CollectionProducer magnitude = restitution.add(1.0).multiply(closing)
				.divide(denominator).multiply(touching).multiply(approaching);

		CollectionProducer impulse = scale(normal, magnitude);
		CollectionProducer firstIncidence = oneHotRows(n, first).transpose().reshape(n, pairs);
		CollectionProducer secondIncidence = oneHotRows(n, second).transpose().reshape(n, pairs);
		CollectionProducer linear = sumPerBody(secondIncidence, impulse)
				.subtract(sumPerBody(firstIncidence, impulse));
		CollectionProducer angular = sumPerBody(secondIncidence, crossProduct(armB, impulse))
				.subtract(sumPerBody(firstIncidence, crossProduct(armA, impulse)));

		return applyImpulse(states, inverseInertia, properties, linear, angular, force);
	}

	/**
	 * Sums the per-contact vectors that belong to each body: the product of the incidence matrix
	 * of the bodies and contacts (the transposed {@link #oneHotRows one-hot rows} of the body of
	 * each contact) with the per-contact vectors.
	 *
	 * @param incidence  {@code (N, P)}: {@code 1} where body {@code i} takes part in contact
	 *                   {@code k}, otherwise {@code 0}: the transpose of the
	 *                   {@link #oneHotRows one-hot rows} of the body of each contact
	 * @param perContact the vectors of the contacts, shaped {@code (P, 3)}
	 * @return the sum of the vectors of the contacts of each body, shaped {@code (N, 3)}
	 */
	default CollectionProducer sumPerBody(Producer<PackedCollection> incidence,
										  Producer<PackedCollection> perContact) {
		int n = shape(incidence).length(0);
		return matmul(traverse(0, incidence), traverse(0, perContact)).reshape(n, 3);
	}

	/**
	 * Returns the rotational term a body contributes to the denominator of a contact impulse,
	 * {@code n . ((I}<sup>-1</sup>{@code (r x n)) x r)}.
	 *
	 * @param inverseInertia the inverse inertia tensors of all bodies, shaped {@code (N, 3, 3)}
	 * @param bodies         the body of each contact, shaped {@code (P)}
	 * @param arm            the arm from each body's location to the contact point, {@code (P, 3)}
	 * @param normal         the contact normals, shaped {@code (P, 3)}
	 * @return the rotational terms, shaped {@code (P, 1)}
	 */
	default CollectionProducer angularResistance(Producer<PackedCollection> inverseInertia,
												 Producer<PackedCollection> bodies,
												 Producer<PackedCollection> arm,
												 Producer<PackedCollection> normal) {
		int pairs = shape(arm).length(0);
		int n = shape(inverseInertia).length(0);
		CollectionProducer tensors = rows(shape(pairs, 9), reshape(shape(n, 9), inverseInertia), bodies)
				.reshape(pairs, 3, 3);
		return dotProduct(normal, crossProduct(transformEach(tensors, crossProduct(arm, normal)), arm))
				.reshape(pairs, 1);
	}
}
