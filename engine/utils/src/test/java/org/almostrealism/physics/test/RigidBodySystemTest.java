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

package org.almostrealism.physics.test;

import io.almostrealism.compute.Process;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.physics.RigidBody;
import org.almostrealism.physics.RigidBodyFeatures;
import org.almostrealism.physics.RigidBodySystem;
import org.almostrealism.primitives.RigidPlane;
import org.almostrealism.primitives.RigidSphere;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Tests the rigid-body integration and impulse response computed by {@link RigidBodySystem} and
 * {@link RigidBody.State} against values worked out by hand.
 *
 * <p>The tolerance is {@code 1e-5}: every expected value is a few arithmetic operations on
 * quantities of order one, and the kernels may run in single precision, whose unit roundoff is
 * about {@code 6e-8}, so the accumulated error is well below it while any error in a formula
 * (a missing term, a wrong sign or a wrong factor) changes a result by far more.</p>
 *
 * <p>The earlier host loop in the animation could not resolve a contact whose normal it received
 * from a sphere-sphere or plane-sphere {@link RigidBody#contact contact}: those normals
 * point from the first body toward the second, while the loop treated them as pointing the other
 * way, so it saw every approach as a separation and applied no impulse. It also gave the second
 * body an angular impulse of the wrong sign, and the sphere-sphere contact point was an offset
 * rather than a position. These tests check the physically correct response.</p>
 */
public class RigidBodySystemTest extends TestSuiteBase {
	/** The tolerance for comparing simulated values; see the class documentation. */
	private static final double TOLERANCE = 1e-5;

	/** The zero vector. */
	private static final Vector ZERO = new Vector(0.0, 0.0, 0.0);

	/**
	 * Returns a sphere of unit radius with the given location, velocity, mass and restitution.
	 *
	 * @param location the location
	 * @param velocity the linear velocity
	 * @param mass     the mass
	 * @param e        the coefficient of restitution
	 * @return the sphere
	 */
	private RigidSphere sphere(Vector location, Vector velocity, double mass, double e) {
		return new RigidSphere(location, ZERO, velocity, ZERO, ZERO, ZERO, mass, e, 1.0, 4);
	}

	/**
	 * Runs the given number of steps of the given system, each of the given length, with a
	 * {@link SimulationRunner}.
	 *
	 * @param system the system
	 * @param dt     the length of each step
	 * @param steps  the number of steps
	 */
	private void run(RigidBodySystem system, double dt, int steps) {
		system.setTimeStep(dt);
		SimulationRunner runner = new SimulationRunner(system, dt);
		runner.run(steps);
		runner.destroy();
	}

	/**
	 * Runs a change to the state of one body.
	 *
	 * @param change the operations of the change
	 */
	private void run(OperationList change) {
		Process.optimized(change.flatten()).get().run();
	}

	/**
	 * Asserts that a contact is the given point and normal, with its flag set.
	 *
	 * @param point   the expected contact point, {x, y, z}
	 * @param normal  the expected normal, {x, y, z}
	 * @param contact the computation of the contact
	 */
	private void assertContact(double[] point, double[] normal, CollectionProducer contact) {
		PackedCollection result = contact.evaluate();
		assertEquals(RigidBodyFeatures.CONTACT_SIZE, result.getMemLength());
		assertVector(point[0], point[1], point[2], new Vector(result, 0));
		assertVector(normal[0], normal[1], normal[2], new Vector(result, 3));
		assertEquals(1.0, result.toDouble(6), 0.0);
	}

	/**
	 * Asserts that a vector has the expected components.
	 *
	 * @param x      the expected x component
	 * @param y      the expected y component
	 * @param z      the expected z component
	 * @param actual the vector
	 */
	private void assertVector(double x, double y, double z, Vector actual) {
		assertEquals(x, actual.getX(), TOLERANCE);
		assertEquals(y, actual.getY(), TOLERANCE);
		assertEquals(z, actual.getZ(), TOLERANCE);
	}

	/**
	 * One explicit Euler step of a body with every term non-zero. With mass {@code 2}, inertia
	 * {@code diag(2, 4, 5)}, location {@code (1, 2, 3)}, rotation {@code (0, 1, 0)}, velocity
	 * {@code (1, -1, 2)}, angular velocity {@code (1, 0, 0)}, force {@code (2, 0, -4)} and torque
	 * {@code (0, 0, 10)}, over {@code dt = 0.5}:
	 * <ul>
	 *   <li>{@code x' = x + v dt = (1.5, 1.5, 4)}</li>
	 *   <li>{@code r' = r + (w x r) dt = (0, 1, 0) + (0, 0, 1) 0.5 = (0, 1, 0.5)}</li>
	 *   <li>{@code p' = m v + f dt = (2, -2, 4) + (1, 0, -2) = (3, -2, 2)}, {@code v' = (1.5, -1, 1)}</li>
	 *   <li>{@code l' = I w + t dt = (2, 0, 0) + (0, 0, 5) = (2, 0, 5)}, {@code w' = (1, 0, 1)}</li>
	 * </ul>
	 */
	@Test(timeout = 120000)
	public void updateIntegratesEveryTerm() {
		RigidBody.State state = new RigidBody.State();
		state.init(new Vector(1.0, 2.0, 3.0), new Vector(0.0, 1.0, 0.0),
				new Vector(1.0, -1.0, 2.0), new Vector(1.0, 0.0, 0.0),
				new Vector(2.0, 0.0, -4.0), new Vector(0.0, 0.0, 10.0),
				2.0, new TransformMatrix(new double[][] {
						{2.0, 0.0, 0.0, 0.0},
						{0.0, 4.0, 0.0, 0.0},
						{0.0, 0.0, 5.0, 0.0},
						{0.0, 0.0, 0.0, 1.0}}), 1.0);

		run(state.update(c(0.5)));

		assertVector(1.5, 1.5, 4.0, state.getLocation());
		assertVector(0.0, 1.0, 0.5, state.getRotation());
		assertVector(3.0, -2.0, 2.0, state.getLinearMomentum());
		assertVector(1.5, -1.0, 1.0, state.getLinearVelocity());
		assertVector(2.0, 0.0, 5.0, state.getAngularMomentum());
		assertVector(1.0, 0.0, 1.0, state.getAngularVelocity());
		assertVector(2.0, 0.0, -4.0, state.getForce());
		assertVector(0.0, 0.0, 10.0, state.getTorque());
	}

	/**
	 * A linear impulse adds to the momentum and the velocity follows from it: mass {@code 2},
	 * velocity {@code (1, 0, 0)}, impulse {@code (0, 4, 0)} gives momentum {@code (2, 4, 0)} and
	 * velocity {@code (1, 2, 0)}.
	 */
	@Test(timeout = 120000)
	public void linearImpulseUpdatesVelocity() {
		RigidSphere s = sphere(ZERO, new Vector(1.0, 0.0, 0.0), 2.0, 1.0);
		run(s.getState().impulse(vector(0.0, 4.0, 0.0), vector(0.0, 0.0, 0.0)));

		assertVector(2.0, 4.0, 0.0, s.getState().getLinearMomentum());
		assertVector(1.0, 2.0, 0.0, s.getState().getLinearVelocity());
	}

	/**
	 * Successive impulses accumulate, each acting only on its own momentum. With
	 * mass {@code 2}, inertia {@code diag(2, 4, 5)} and velocity {@code (1, 0, 0)}:
	 * <ul>
	 *   <li>a linear impulse {@code (0, 4, 0)} gives {@code p = (2, 4, 0)},
	 *       {@code v = (1, 2, 0)}</li>
	 *   <li>an angular impulse {@code (2, 4, 5)} gives {@code l = (2, 4, 5)}, {@code w = (1, 1, 1)}
	 *       and leaves the linear momentum alone</li>
	 *   <li>a linear impulse {@code (2, 0, 0)} gives {@code p = (4, 4, 0)},
	 *       {@code v = (2, 2, 0)} and leaves the angular momentum alone</li>
	 *   <li>both at once, {@code (0, 0, -2)} and {@code (0, -4, 0)}, give {@code p = (4, 4, -2)},
	 *       {@code v = (2, 2, -1)}, {@code l = (2, 0, 5)} and {@code w = (1, 0, 1)}</li>
	 * </ul>
	 */
	@Test(timeout = 120000)
	public void repeatedImpulsesAccumulate() {
		RigidBody.State state = new RigidBody.State();
		state.init(ZERO, ZERO, new Vector(1.0, 0.0, 0.0), ZERO, ZERO, ZERO,
				2.0, new TransformMatrix(new double[][] {
						{2.0, 0.0, 0.0, 0.0},
						{0.0, 4.0, 0.0, 0.0},
						{0.0, 0.0, 5.0, 0.0},
						{0.0, 0.0, 0.0, 1.0}}), 1.0);

		run(state.impulse(vector(0.0, 4.0, 0.0), vector(0.0, 0.0, 0.0)));
		assertVector(2.0, 4.0, 0.0, state.getLinearMomentum());
		assertVector(1.0, 2.0, 0.0, state.getLinearVelocity());
		assertVector(0.0, 0.0, 0.0, state.getAngularMomentum());

		run(state.impulse(vector(0.0, 0.0, 0.0), vector(2.0, 4.0, 5.0)));
		assertVector(2.0, 4.0, 0.0, state.getLinearMomentum());
		assertVector(2.0, 4.0, 5.0, state.getAngularMomentum());
		assertVector(1.0, 1.0, 1.0, state.getAngularVelocity());

		run(state.impulse(vector(2.0, 0.0, 0.0), vector(0.0, 0.0, 0.0)));
		assertVector(4.0, 4.0, 0.0, state.getLinearMomentum());
		assertVector(2.0, 2.0, 0.0, state.getLinearVelocity());
		assertVector(2.0, 4.0, 5.0, state.getAngularMomentum());

		run(state.impulse(vector(0.0, 0.0, -2.0), vector(0.0, -4.0, 0.0)));
		assertVector(4.0, 4.0, -2.0, state.getLinearMomentum());
		assertVector(2.0, 2.0, -1.0, state.getLinearVelocity());
		assertVector(2.0, 0.0, 5.0, state.getAngularMomentum());
		assertVector(1.0, 0.0, 1.0, state.getAngularVelocity());
		assertVector(0.0, 0.0, 0.0, state.getLocation());
	}

	/**
	 * An impulse applied after the state has moved into the bank of a system acts on the bank,
	 * although an impulse was already applied while the state held its own memory: mass
	 * {@code 2}, velocity {@code (1, 0, 0)}, an impulse {@code (0, 4, 0)} before the system is
	 * built and {@code (0, 0, 2)} after it give velocity {@code (1, 2, 1)}, so one step of
	 * {@code 0.5} moves the body to {@code (0.5, 1, 0.5)}.
	 */
	@Test(timeout = 120000)
	public void impulseAfterBindingActsOnTheBank() {
		RigidSphere s = sphere(ZERO, new Vector(1.0, 0.0, 0.0), 2.0, 1.0);
		run(s.getState().impulse(vector(0.0, 4.0, 0.0), vector(0.0, 0.0, 0.0)));

		RigidBodySystem system = new RigidBodySystem(List.of(s), body -> zeros(shape(3)));
		run(s.getState().impulse(vector(0.0, 0.0, 2.0), vector(0.0, 0.0, 0.0)));
		assertVector(1.0, 2.0, 1.0, s.getState().getLinearVelocity());

		run(system, 0.5, 1);
		assertVector(0.5, 1.0, 0.5, s.getState().getLocation());
		assertVector(1.0, 2.0, 1.0, s.getState().getLinearVelocity());
	}

	/**
	 * Destroying a system leaves its bodies usable: the state and the geometry keep the location
	 * the system moved the body to, and the body can join another system. A body that has moved on
	 * to another system before the first is destroyed stays in the banks of the second.
	 */
	@Test(timeout = 120000)
	public void bodiesOutliveTheirSystem() {
		RigidSphere s = sphere(ZERO, new Vector(1.0, 0.0, 0.0), 2.0, 1.0);
		RigidBodySystem system = new RigidBodySystem(List.of(s), body -> zeros(shape(3)));
		run(system, 0.5, 1);
		system.destroy();

		assertVector(0.5, 0.0, 0.0, s.getState().getLocation());
		assertVector(0.5, 0.0, 0.0, s.getLocation());
		assertVector(2.0, 0.0, 0.0, s.getState().getLinearMomentum());

		RigidBodySystem second = new RigidBodySystem(List.of(s), body -> zeros(shape(3)));
		RigidBodySystem third = new RigidBodySystem(List.of(s), body -> zeros(shape(3)));
		second.destroy();
		run(third, 0.5, 1);
		assertVector(1.0, 0.0, 0.0, s.getState().getLocation());
		assertVector(1.0, 0.0, 0.0, s.getLocation());
		third.destroy();
	}

	/**
	 * Integrating three bodies together in a system gives the same states as integrating each one
	 * on its own, and the bodies move apart without touching, so no impulse is applied.
	 */
	@Test(timeout = 120000)
	public void systemIntegrationMatchesEachBody() {
		RigidSphere a = sphere(new Vector(0.0, 0.0, 0.0), new Vector(1.0, 0.0, 0.0), 1.0, 1.0);
		RigidSphere b = sphere(new Vector(10.0, 0.0, 0.0), new Vector(0.0, 2.0, 0.0), 2.0, 1.0);
		RigidSphere c = sphere(new Vector(0.0, 10.0, 0.0), new Vector(0.0, 0.0, -3.0), 4.0, 1.0);
		RigidSphere reference = sphere(new Vector(10.0, 0.0, 0.0), new Vector(0.0, 2.0, 0.0), 2.0, 1.0);

		RigidBodySystem system = new RigidBodySystem(List.of(a, b, c), body -> zeros(shape(3)));
		run(system, 0.25, 1);
		run(reference.getState().update(c(0.25)));

		assertVector(0.25, 0.0, 0.0, a.getState().getLocation());
		assertVector(1.0, 0.0, 0.0, a.getState().getLinearVelocity());
		assertVector(10.0, 0.5, 0.0, b.getState().getLocation());
		assertVector(0.0, 10.0, -0.75, c.getState().getLocation());
		assertVector(0.0, 0.0, -12.0, c.getState().getLinearMomentum());

		Vector expected = reference.getState().getLocation();
		assertVector(expected.getX(), expected.getY(), expected.getZ(), b.getState().getLocation());
		assertEquals(2.0, system.meanSpeed().evaluate().toDouble(0), TOLERANCE);
	}

	/**
	 * Two equal spheres closing head on with restitution {@code 1} exchange their velocities. With
	 * {@code m = 1}, closing speed {@code 2} and the normal along the line of centres (so the arms
	 * are parallel to the normal and contribute no rotational term),
	 * {@code j = (1 + 1) 2 / (1 + 1) = 2}.
	 */
	@Test(timeout = 120000)
	public void elasticHeadOnCollisionExchangesVelocities() {
		RigidSphere a = sphere(new Vector(0.0, 0.0, 0.0), new Vector(1.0, 0.0, 0.0), 1.0, 1.0);
		RigidSphere b = sphere(new Vector(1.9, 0.0, 0.0), new Vector(-1.0, 0.0, 0.0), 1.0, 1.0);

		run(new RigidBodySystem(List.of(a, b), body -> zeros(shape(3))), 0.0, 1);

		assertVector(-1.0, 0.0, 0.0, a.getState().getLinearVelocity());
		assertVector(1.0, 0.0, 0.0, b.getState().getLinearVelocity());
		assertVector(0.0, 0.0, 0.0, a.getState().getAngularVelocity());
		assertVector(0.0, 0.0, 0.0, b.getState().getAngularVelocity());
	}

	/**
	 * With restitution {@code 0.5} the impulse is {@code j = 1.5 * 2 / 2 = 1.5}, so the velocities
	 * {@code 1} and {@code -1} become {@code -0.5} and {@code 0.5}.
	 */
	@Test(timeout = 120000)
	public void inelasticHeadOnCollision() {
		RigidSphere a = sphere(new Vector(0.0, 0.0, 0.0), new Vector(1.0, 0.0, 0.0), 1.0, 0.5);
		RigidSphere b = sphere(new Vector(1.9, 0.0, 0.0), new Vector(-1.0, 0.0, 0.0), 1.0, 0.5);

		run(new RigidBodySystem(List.of(a, b), body -> zeros(shape(3))), 0.0, 1);

		assertVector(-0.5, 0.0, 0.0, a.getState().getLinearVelocity());
		assertVector(0.5, 0.0, 0.0, b.getState().getLinearVelocity());
	}

	/** Overlapping spheres that are already moving apart receive no impulse. */
	@Test(timeout = 120000)
	public void separatingSpheresAreLeftAlone() {
		RigidSphere a = sphere(new Vector(0.0, 0.0, 0.0), new Vector(-1.0, 0.0, 0.0), 1.0, 1.0);
		RigidSphere b = sphere(new Vector(1.9, 0.0, 0.0), new Vector(1.0, 0.0, 0.0), 1.0, 1.0);

		run(new RigidBodySystem(List.of(a, b), body -> zeros(shape(3))), 0.0, 1);

		assertVector(-1.0, 0.0, 0.0, a.getState().getLinearVelocity());
		assertVector(1.0, 0.0, 0.0, b.getState().getLinearVelocity());
	}

	/**
	 * A sphere falling onto a heavy plane bounces, whichever of the two comes first. With plane mass
	 * {@code M = 1e6}, sphere mass {@code 1}, restitution {@code 1} and closing speed {@code 1}, the
	 * contact point is the projection of the centre onto the plane, so the arms are parallel to the
	 * normal and {@code j = 2 / (1 + 1/M)}; the sphere's velocity becomes {@code -1 + j}.
	 */
	@Test(timeout = 120000)
	public void sphereBouncesOnPlaneInEitherOrder() {
		double heavy = 1e6;
		double expected = -1.0 + 2.0 / (1.0 + 1.0 / heavy);

		for (boolean planeFirst : new boolean[] { true, false }) {
			RigidPlane plane = new RigidPlane(ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, heavy, 1.0);
			RigidSphere ball = sphere(new Vector(0.0, 0.5, 0.0), new Vector(0.0, -1.0, 0.0), 1.0, 1.0);

			List<RigidBody> bodies = planeFirst ? List.of(plane, ball) : List.of(ball, plane);
			run(new RigidBodySystem(bodies, body -> zeros(shape(3))), 0.0, 1);

			assertVector(0.0, expected, 0.0, ball.getState().getLinearVelocity());
			assertEquals(-(1.0 + expected), plane.getState().getLinearMomentum().getY(), TOLERANCE);
		}
	}

	/**
	 * The force function is evaluated after each integration, so the force it gives first acts in
	 * the following step: a resting unit mass under a force of {@code (0, -10, 0)} with
	 * {@code dt = 0.5} is still at rest after one step and has velocity {@code (0, -5, 0)} after two.
	 */
	@Test(timeout = 120000)
	public void forceActsFromTheNextStep() {
		RigidSphere s = sphere(ZERO, ZERO, 1.0, 1.0);
		RigidBodySystem system = new RigidBodySystem(List.of(s),
				body -> vector(0.0, -10.0, 0.0));

		run(system, 0.5, 1);
		assertVector(0.0, 0.0, 0.0, s.getState().getLinearVelocity());
		assertVector(0.0, -10.0, 0.0, s.getState().getForce());

		run(system, 0.5, 1);
		assertVector(0.0, -5.0, 0.0, s.getState().getLinearVelocity());
		assertVector(0.0, 0.0, 0.0, s.getState().getLocation());
	}

	/**
	 * The normal of a sphere-plane intersection points from the sphere toward the plane, as for
	 * every other pair: from a sphere above the plane it points down, and the contact point is the
	 * projection of the centre onto the plane.
	 */
	@Test(timeout = 120000)
	public void sphereOnPlaneNormalPointsTowardPlane() {
		RigidPlane plane = new RigidPlane();
		RigidSphere ball = sphere(new Vector(2.0, 0.5, 3.0), ZERO, 1.0, 1.0);

		assertContact(new double[] {2.0, 0.0, 3.0}, new double[] {0.0, -1.0, 0.0}, ball.contact(plane));
	}

	/**
	 * The contact point of two spheres is a position on the first sphere, along the line between
	 * the centres, even when the first sphere is not at the origin.
	 */
	@Test(timeout = 120000)
	public void sphereContactPointIsAPosition() {
		RigidSphere a = sphere(new Vector(5.0, 1.0, 0.0), ZERO, 1.0, 1.0);
		RigidSphere b = sphere(new Vector(5.0, 2.5, 0.0), ZERO, 1.0, 1.0);

		assertContact(new double[] {5.0, 2.0, 0.0}, new double[] {0.0, 1.0, 0.0}, a.contact(b));
	}

	/**
	 * A system of many bodies responds to every contact among them in one step: twelve unit spheres
	 * form six separate pairs, ten apart, giving 66 pairs that can touch of which six do. In pair
	 * {@code i} the closing velocities {@code i + 1} and {@code -(i + 1)} of two equal, perfectly
	 * elastic spheres are exchanged.
	 */
	@Test(timeout = 120000)
	public void manyBodiesRespondTogether() {
		List<RigidBody> bodies = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			bodies.add(sphere(new Vector(0.0, 10.0 * i, 0.0), new Vector(i + 1.0, 0.0, 0.0), 1.0, 1.0));
			bodies.add(sphere(new Vector(1.9, 10.0 * i, 0.0), new Vector(-(i + 1.0), 0.0, 0.0), 1.0, 1.0));
		}

		run(new RigidBodySystem(bodies, body -> zeros(shape(3))), 0.0, 1);

		for (int i = 0; i < 6; i++) {
			assertVector(-(i + 1.0), 0.0, 0.0, bodies.get(2 * i).getState().getLinearVelocity());
			assertVector(i + 1.0, 0.0, 0.0, bodies.get(2 * i + 1).getState().getLinearVelocity());
		}
	}

	/**
	 * A state destroys the memory it allocated for its values when it moves into the bank of a
	 * system, and never destroys the bank: the vector obtained before the move is re-pointed to
	 * the bank rather than left on the released memory, the sphere shares it as its location,
	 * after the sphere is destroyed the bank still holds its values, a second destroy releases
	 * nothing further, and the bank is released by the system.
	 */
	@Test(timeout = 60000)
	public void stateReleasesOnlyItsOwnMemory() {
		RigidSphere s = sphere(new Vector(1.0, 2.0, 3.0), ZERO, 2.0, 0.5);
		RigidBody.State state = s.getState();
		Vector initial = state.getLocation();
		assertFalse(initial.isDestroyed());

		RigidBodySystem system = new RigidBodySystem(List.of(s), body -> zeros(shape(3)));
		Vector bound = state.getLocation();
		Assert.assertSame(initial, bound);
		Assert.assertSame(bound, s.getLocation());
		assertFalse(initial.isDestroyed());
		assertVector(1.0, 2.0, 3.0, bound);
		assertEquals(2.0, state.getMass(), 0.0);
		assertEquals(0.5, state.getRestitution(), 0.0);

		s.destroy();
		s.destroy();
		assertFalse(bound.isDestroyed());
		assertVector(1.0, 2.0, 3.0, bound);

		system.destroy();
		assertTrue(bound.isDestroyed());
	}

	/**
	 * The adjusted time step is the distance divided by the mean speed: speeds 6 and 2 average to
	 * 4, so a distance of 2 gives a step of 0.5. When every body is at rest the step is the
	 * distance itself rather than a division by zero.
	 */
	@Test(timeout = 60000)
	public void adjustTimeStepFollowsMeanSpeed() {
		RigidSphere fast = sphere(new Vector(0.0, 0.0, 0.0), new Vector(6.0, 0.0, 0.0), 1.0, 1.0);
		RigidSphere slow = sphere(new Vector(0.0, 10.0, 0.0), new Vector(0.0, 0.0, -2.0), 1.0, 1.0);
		RigidBodySystem moving = new RigidBodySystem(List.of(fast, slow), body -> zeros(shape(3)));
		moving.setTimeStep(0.1);
		assertEquals(0.1, moving.timeStep().evaluate().toDouble(0), TOLERANCE);

		moving.adjustTimeStep(2.0).get().run();
		assertEquals(0.5, moving.timeStep().evaluate().toDouble(0), TOLERANCE);

		RigidSphere still = sphere(new Vector(0.0, 0.0, 0.0), ZERO, 1.0, 1.0);
		RigidBodySystem resting = new RigidBodySystem(List.of(still), body -> zeros(shape(3)));
		resting.setTimeStep(0.1);
		resting.adjustTimeStep(3.0).get().run();
		assertEquals(3.0, resting.timeStep().evaluate().toDouble(0), TOLERANCE);

		moving.destroy();
		resting.destroy();
	}

	/** A system without bodies has no bank to allocate and is rejected. */
	@Test(timeout = 30000, expected = IllegalArgumentException.class)
	public void systemNeedsABody() {
		new RigidBodySystem(List.of(), body -> zeros(shape(3)));
	}

	/**
	 * The response to a contact off the line of centres is the same whether or not the graph is
	 * optimized. Two unit masses with unit inertia at {@code (0, 0, 0)} and {@code (2, 0, 0)}
	 * close at speed {@code 2} along x and touch at {@code (1, 0.5, 0)}, so each contributes
	 * {@code 0.25} of rotational resistance, {@code j = 2 * 2 / 2.5 = 1.6}, the velocities along
	 * x become {@code -0.6} and {@code 0.6} and the angular momenta along z {@code 0.8} and
	 * {@code -0.8}.
	 */
	@Test(timeout = 120000)
	public void responseIsIndependentOfOptimization() {
		RigidBodyFeatures features = new RigidBodyFeatures() { };
		PackedCollection states = new PackedCollection(shape(2, RigidBodyFeatures.STATE_ROWS, 3));
		int second = RigidBodyFeatures.STATE_ROWS * 3;
		states.setMem(second + 3 * RigidBodyFeatures.LOCATION, 2.0);
		states.setMem(3 * RigidBodyFeatures.LINEAR_MOMENTUM, 1.0);
		states.setMem(3 * RigidBodyFeatures.LINEAR_VELOCITY, 1.0);
		states.setMem(second + 3 * RigidBodyFeatures.LINEAR_MOMENTUM, -1.0);
		states.setMem(second + 3 * RigidBodyFeatures.LINEAR_VELOCITY, -1.0);

		PackedCollection inertias = pack(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0,
				1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0).reshape(shape(2, 3, 3));
		PackedCollection properties = pack(1.0, 1.0, 1.0, 1.0).reshape(shape(2, 2));
		PackedCollection contact = pack(1.0, 0.5, 0.0, 1.0, 0.0, 0.0, 1.0)
				.reshape(shape(1, RigidBodyFeatures.CONTACT_SIZE));

		// Optimizing a graph caches its optimized form, so each evaluation builds its own
		Supplier<CollectionProducer> response = () -> features.respond(cp(states), cp(inertias),
				cp(properties), cp(contact), c(0.0), c(1.0), zeros(shape(2, 3)));
		PackedCollection direct = response.get().evaluateExplicit();
		PackedCollection optimized = response.get().evaluate();

		for (PackedCollection result : List.of(optimized, direct)) {
			assertEquals(-0.6, result.toDouble(3 * RigidBodyFeatures.LINEAR_VELOCITY), TOLERANCE);
			assertEquals(0.6, result.toDouble(second + 3 * RigidBodyFeatures.LINEAR_VELOCITY), TOLERANCE);
			assertEquals(0.8, result.toDouble(3 * RigidBodyFeatures.ANGULAR_MOMENTUM + 2), TOLERANCE);
			assertEquals(-0.8, result.toDouble(second + 3 * RigidBodyFeatures.ANGULAR_MOMENTUM + 2), TOLERANCE);
		}
	}
}
