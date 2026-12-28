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

package org.almostrealism.space.test;

import org.almostrealism.algebra.Gradient;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.physics.Clock;
import org.almostrealism.physics.RigidBody;
import org.almostrealism.primitives.RigidSphere;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.space.Animation;
import org.almostrealism.space.Scene;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Behavioral tests for {@link Animation}'s configuration accessors, clock management,
 * scene cloning, and the empty-scene average-velocity edge case.
 */
public class AnimationTest extends TestSuiteBase {

	/** A fresh animation starts with a clock, zero time, and default flags off. */
	@Test(timeout = 10000)
	public void defaultState() {
		Animation<ShadableSurface> anim = new Animation<>();
		Assert.assertNotNull(anim.getClock());
		Assert.assertEquals(0.0, anim.getTime(), 1e-12);
		Assert.assertEquals(0.0, anim.getTickDuration(), 1e-12);
		Assert.assertFalse(anim.getSleepEachFrame());
		Assert.assertFalse(anim.getRenderEachFrame());
		Assert.assertFalse(anim.getLogEachFrame());
		Assert.assertNull(anim.getOutputDirectory());
	}

	/** Iteration count round-trips. */
	@Test(timeout = 10000)
	public void iterations() {
		Animation<ShadableSurface> anim = new Animation<>();
		anim.setIterations(42);
		Assert.assertEquals(42, anim.getIterations());
	}

	/** Frames-per-second is stored as the reciprocal frame duration. */
	@Test(timeout = 10000)
	public void framesPerSecond() {
		Animation<ShadableSurface> anim = new Animation<>();
		anim.setFPS(25.0);
		Assert.assertEquals(1.0 / 25.0, anim.getFrameDuration(), 1e-12);
	}

	/**
	 * The frame count is the number of frames {@link Animation#run()} writes: the iteration count
	 * divided by the iterations-per-frame ({@code frameDuration / tickDuration}), discarding a
	 * trailing partial frame, and never the physics-step count when several steps elapse per frame.
	 * With a velocity-dependent time step a frame is written every iteration, so the frame count then
	 * equals the iteration count. The durations {@code 0.5} and {@code 0.125} are exact in IEEE-754,
	 * so {@code 0.5 / 0.125} is exactly {@code 4.0} and the assertions need no tolerance.
	 */
	@Test(timeout = 10000)
	public void frameCount() {
		TickAnimation anim = new TickAnimation(0.125);
		anim.setFPS(2.0);

		anim.setIterations(100);
		Assert.assertEquals(25, anim.getFrameCount());

		anim.setIterations(103);
		Assert.assertEquals(25, anim.getFrameCount());

		anim.setVDT(0.5);
		Assert.assertEquals(103, anim.getFrameCount());
	}

	/**
	 * When a frame is shorter than a physics tick ({@code frameDuration < tickDuration}) the
	 * iterations-per-frame ratio truncates to zero, and a frame is then written every iteration, so
	 * the frame count equals the iteration count. {@code 0.25} and {@code 1.0} are exact in IEEE-754,
	 * so {@code 0.25 / 1.0} is exactly {@code 0.25} and the assertion needs no tolerance.
	 */
	@Test(timeout = 10000)
	public void frameCountWhenFrameShorterThanTick() {
		TickAnimation anim = new TickAnimation(1.0);
		anim.setFPS(4.0);
		anim.setIterations(7);
		Assert.assertEquals(7, anim.getFrameCount());
	}

	/**
	 * A {@link Animation#run() run} configured with a frame shorter than a physics tick
	 * ({@code frameDuration < tickDuration}, no velocity-dependent step) completes without an
	 * {@link ArithmeticException}: the iterations-per-frame divisor is clamped to at least one, so the
	 * frame-boundary modulo in {@code run()} never divides by zero. The run writes its state snapshots
	 * into a temporary directory so the working directory is left untouched.
	 */
	@Test(timeout = 10000)
	public void runDoesNotDivideByZeroWhenFrameShorterThanTick() throws IOException {
		File dir = Files.createTempDirectory("animation-run").toFile();

		TickAnimation anim = new TickAnimation(1.0);
		anim.setFPS(4.0);
		anim.setIterations(3);
		anim.setOutputDirectory(dir.getAbsolutePath() + File.separator);

		anim.run();

		Assert.assertEquals(3, anim.getFrameCount());
	}

	/**
	 * A run integrates the rigid bodies of the scene under the sum of the added forces, each
	 * evaluated at the location of the body after every step, and skips a force function that gives
	 * no gradient for the body. A unit mass at rest at {@code (1, 0, 0)}, pulled toward the origin
	 * by {@code -x} and down by {@code (0, -2, 0)}, with {@code dt = 0.5}:
	 * <ul>
	 *   <li>after step 1 it is still at rest and the force is {@code (-1, -2, 0)}</li>
	 *   <li>after step 2 it is at {@code (1, 0, 0)} with velocity {@code (-0.5, -1, 0)}</li>
	 *   <li>after step 3 it is at {@code (0.75, -0.5, 0)} with velocity {@code (-1, -2, 0)} and the
	 *       force is {@code (-0.75, -1.5, 0)}</li>
	 * </ul>
	 */
	@Test(timeout = 120000)
	public void runAppliesForcesToRigidBodies() throws IOException {
		RigidSphere body = rigidSphere(0.0);
		body.getState().setLocation(new Vector(1.0, 0.0, 0.0));

		TickAnimation anim = tickAnimation(0.5, 3);
		anim.add(new Sphere());
		anim.add(body);
		Gradient<?> spring = point -> minus(point);
		Gradient<?> gravity = point -> vector(0.0, -2.0, 0.0);
		Function<RigidBody, Gradient<?>> perBody = b -> b == body ? gravity : null;
		Function<RigidBody, Gradient<?>> none = b -> null;
		anim.addForce(spring);
		anim.addForce(perBody);
		anim.addForce(none);
		Assert.assertEquals(List.of(body), anim.getRigidBodies());

		anim.run();

		assertVector(0.75, -0.5, 0.0, body.getState().getLocation());
		assertVector(-1.0, -2.0, 0.0, body.getState().getLinearVelocity());
		assertVector(-0.75, -1.5, 0.0, body.getState().getForce());
		Assert.assertEquals(1.5, anim.getTime(), 0.0);
	}

	/**
	 * With a velocity time step each step after the first lasts the configured value divided by
	 * the mean speed: at speed 4 and a value of 2, steps of 0.25 and then 0.5 move the body by
	 * {@code 4 (0.25 + 0.5) = 3}.
	 */
	@Test(timeout = 120000)
	public void velocityTimeStepFollowsMeanSpeed() throws IOException {
		RigidSphere body = rigidSphere(4.0);

		TickAnimation anim = tickAnimation(0.25, 2);
		anim.setVDT(2.0);
		anim.add(body);
		anim.run();

		assertVector(3.0, 0.0, 0.0, body.getState().getLocation());
		Assert.assertEquals(0.75, anim.getTime(), 1e-6);
		Assert.assertEquals(0.5, anim.getTickDuration(), 1e-6);
	}

	/**
	 * With several bodies the velocity time step follows the mean of their speeds, read from the
	 * states the run binds into one system: speeds 6 and 2 average to 4, so with a value of 2 the
	 * steps last 0.25 and then 0.5, and the bodies move by {@code 6 * 0.75 = 4.5} and
	 * {@code 2 * 0.75 = 1.5}.
	 */
	@Test(timeout = 120000)
	public void velocityTimeStepFollowsMeanSpeedOfAllBodies() throws IOException {
		RigidSphere fast = rigidSphere(6.0);
		RigidSphere slow = rigidSphere(2.0);

		TickAnimation anim = tickAnimation(0.25, 2);
		anim.setVDT(2.0);
		anim.add(fast);
		anim.add(new Sphere());
		anim.add(slow);
		anim.run();

		assertVector(4.5, 0.0, 0.0, fast.getState().getLocation());
		assertVector(1.5, 0.0, 0.0, slow.getState().getLocation());
		Assert.assertEquals(0.75, anim.getTime(), 1e-6);
		Assert.assertEquals(0.5, anim.getTickDuration(), 1e-6);
	}

	/**
	 * A second run continues from the states of the first, also when a body was added between
	 * them, which moves the states into the banks of a new system: at speed 4 the first body
	 * moves by {@code 4 * 0.5 = 2} in each run of one step, and the body added after the first run,
	 * at speed 2, moves by {@code 1} in the second run only.
	 */
	@Test(timeout = 120000)
	public void addedBodyJoinsTheNextRun() throws IOException {
		RigidSphere first = rigidSphere(4.0);
		RigidSphere second = rigidSphere(2.0);
		second.getState().setLocation(new Vector(0.0, 50.0, 0.0));

		TickAnimation anim = tickAnimation(0.5, 1);
		anim.add(first);
		anim.run();
		assertVector(2.0, 0.0, 0.0, first.getState().getLocation());

		anim.add(second);
		anim.run();
		assertVector(4.0, 0.0, 0.0, first.getState().getLocation());
		assertVector(1.0, 50.0, 0.0, second.getState().getLocation());
		assertVector(4.0, 0.0, 0.0, first.getState().getLinearVelocity());
		Assert.assertEquals(3.0, anim.getAverageLinearVelocity().evaluate().toDouble(0), 1e-6);
	}

	/**
	 * A body that leaves the scene keeps its state when the system it was part of is replaced, or
	 * released because no body is left: it stays where the last run it took part in moved it, and
	 * joins a later run from there.
	 */
	@Test(timeout = 120000)
	public void removedBodyKeepsItsState() throws IOException {
		RigidSphere first = rigidSphere(4.0);
		RigidSphere second = rigidSphere(2.0);
		second.getState().setLocation(new Vector(0.0, 50.0, 0.0));

		TickAnimation anim = tickAnimation(0.5, 1);
		anim.add(first);
		anim.add(second);
		anim.run();

		anim.remove(second);
		anim.run();
		assertVector(4.0, 0.0, 0.0, first.getState().getLocation());
		assertVector(1.0, 50.0, 0.0, second.getState().getLocation());
		assertVector(1.0, 50.0, 0.0, second.getLocation());

		anim.remove(first);
		anim.run();
		assertVector(4.0, 0.0, 0.0, first.getState().getLocation());
		assertVector(4.0, 0.0, 0.0, first.getState().getLinearVelocity());

		anim.add(second);
		anim.run();
		assertVector(2.0, 50.0, 0.0, second.getState().getLocation());
	}

	/**
	 * A frame is written after its last iteration and a trailing partial frame only advances the
	 * time: five steps of {@code 0.5} at one frame per second write images after the second and
	 * the fourth iteration, at the locations and times reached then, and end at time {@code 2.5}.
	 */
	@Test(timeout = 120000)
	public void framesAreWrittenAtFrameBoundaries() throws IOException {
		RigidSphere body = rigidSphere(1.0);
		List<Integer> iterations = new ArrayList<>();
		List<Double> times = new ArrayList<>();
		List<Double> positions = new ArrayList<>();

		TickAnimation anim = new TickAnimation(0.5) {
			@Override
			public void writeImage(int i, String instance) {
				iterations.add(i);
				times.add(getTime());
				positions.add(body.getState().getLocation().getX());
			}
		};
		anim.setFPS(1.0);
		anim.setIterations(5);
		anim.setRenderEachFrame(true);
		anim.setOutputDirectory(Files.createTempDirectory("animation-run").toFile().getAbsolutePath()
				+ File.separator);
		anim.add(body);
		anim.run();

		Assert.assertEquals(List.of(1, 3), iterations);
		Assert.assertEquals(List.of(1.0, 2.0), times);
		assertEquals(1.0, positions.get(0), 1e-5);
		assertEquals(2.0, positions.get(1), 1e-5);
		Assert.assertEquals(2.5, anim.getTime(), 0.0);
		assertVector(2.5, 0.0, 0.0, body.getState().getLocation());
	}

	/**
	 * The listener is ticked once per frame, on the device chain of the run: four steps of
	 * {@code 0.5} at one frame per second are two frames, so a listener whose tick adds one to a
	 * counter leaves it at two. With a velocity time step a frame is written every step, so the
	 * listener is ticked four times.
	 */
	@Test(timeout = 120000)
	public void listenerTicksOncePerFrame() throws IOException {
		try (PackedCollection frames = new PackedCollection(1);
			 PackedCollection steps = new PackedCollection(1)) {
			TickAnimation anim = tickAnimation(0.5, 4);
			anim.add(rigidSphere(1.0));
			anim.setListener(() -> a(cp(frames), cp(frames).add(1.0)));
			anim.run();
			Assert.assertEquals(2.0, frames.toDouble(0), 0.0);

			TickAnimation variable = tickAnimation(0.5, 4);
			variable.setVDT(1.0);
			variable.add(rigidSphere(1.0));
			variable.setListener(() -> a(cp(steps), cp(steps).add(1.0)));
			variable.run();
			Assert.assertEquals(4.0, steps.toDouble(0), 0.0);
		}
	}

	/**
	 * Returns an animation that writes its state into a new temporary directory.
	 *
	 * @param tickDuration the duration of each physics tick in seconds
	 * @param iterations   the number of iterations
	 * @return the animation
	 */
	private static TickAnimation tickAnimation(double tickDuration, int iterations) throws IOException {
		File dir = Files.createTempDirectory("animation-run").toFile();
		TickAnimation anim = new TickAnimation(tickDuration);
		anim.setFPS(1.0);
		anim.setIterations(iterations);
		anim.setOutputDirectory(dir.getAbsolutePath() + File.separator);
		return anim;
	}

	/**
	 * Asserts the components of a simulated vector within {@code 1e-5}, well above the rounding of
	 * a few single-precision steps on values of order one.
	 *
	 * @param x      the expected x component
	 * @param y      the expected y component
	 * @param z      the expected z component
	 * @param actual the vector
	 */
	private void assertVector(double x, double y, double z, Vector actual) {
		assertEquals(x, actual.getX(), 1e-5);
		assertEquals(y, actual.getY(), 1e-5);
		assertEquals(z, actual.getZ(), 1e-5);
	}

	/** The boolean rendering/logging/sleep flags round-trip. */
	@Test(timeout = 10000)
	public void booleanFlags() {
		Animation<ShadableSurface> anim = new Animation<>();
		anim.setSleepEachFrame(true);
		anim.setRenderEachFrame(true);
		anim.setLogEachFrame(true);
		Assert.assertTrue(anim.getSleepEachFrame());
		Assert.assertTrue(anim.getRenderEachFrame());
		Assert.assertTrue(anim.getLogEachFrame());
	}

	/** The output directory round-trips. */
	@Test(timeout = 10000)
	public void outputDirectory() {
		Animation<ShadableSurface> anim = new Animation<>();
		anim.setOutputDirectory("/tmp/frames/");
		Assert.assertEquals("/tmp/frames/", anim.getOutputDirectory());
	}

	/** A replacement clock is stored and returned. */
	@Test(timeout = 10000)
	public void clockReplacement() {
		Animation<ShadableSurface> anim = new Animation<>();
		Clock clock = new Clock();
		anim.setClock(clock);
		Assert.assertSame(clock, anim.getClock());
	}

	/** getScene returns a Scene clone distinct from the animation instance. */
	@Test(timeout = 10000)
	public void getSceneReturnsClone() {
		Animation<ShadableSurface> anim = new Animation<>();
		Scene scene = anim.getScene();
		Assert.assertNotNull(scene);
		Assert.assertNotSame(anim, scene);
	}

	/** An empty scene reports a mean linear velocity of 0.0, per the documented contract. */
	@Test(timeout = 10000)
	public void averageVelocityOfEmptySceneIsZero() {
		Animation<ShadableSurface> anim = new Animation<>();
		Assert.assertEquals(0.0, anim.getAverageLinearVelocity().evaluate().toDouble(0), 0.0);
	}

	/**
	 * A scene containing only non-{@link org.almostrealism.physics.RigidBody} surfaces reports 0.0,
	 * because there are no rigid bodies to average over even though the scene is not empty.
	 */
	@Test(timeout = 10000)
	public void averageVelocityIgnoresNonRigidSurfaces() {
		Animation<ShadableSurface> anim = new Animation<>();
		anim.add(new Sphere());
		Assert.assertEquals(0.0, anim.getAverageLinearVelocity().evaluate().toDouble(0), 0.0);
	}

	/**
	 * The average is taken over the rigid bodies alone. A single rigid body of speed 3.0 sharing the
	 * scene with a static, non-rigid {@link Sphere} reports 3.0, not the 1.5 that would result from
	 * dividing by the total surface count. Both {@code sqrt(3^2)} and {@code 3.0/1} are exact in
	 * IEEE-754, so the assertion needs no tolerance.
	 */
	@Test(timeout = 10000)
	public void averageVelocityCountsOnlyRigidBodies() {
		RigidSphere body = rigidSphere(3.0);

		Animation<ShadableSurface> anim = new Animation<>();
		anim.add(body);
		anim.add(new Sphere());

		Assert.assertEquals(3.0, anim.getAverageLinearVelocity().evaluate().toDouble(0), 0.0);
	}

	/**
	 * With two rigid bodies the average is the mean of their speeds: speeds 4.0 and 2.0 average to
	 * {@code (4.0 + 2.0) / 2 = 3.0} exactly.
	 */
	@Test(timeout = 10000)
	public void averageVelocityIsMeanOfRigidBodySpeeds() {
		RigidSphere fast = rigidSphere(4.0);
		RigidSphere slow = rigidSphere(2.0);

		Animation<ShadableSurface> anim = new Animation<>();
		anim.add(fast);
		anim.add(slow);

		Assert.assertEquals(3.0, anim.getAverageLinearVelocity().evaluate().toDouble(0), 0.0);
	}

	/**
	 * Creates a {@link RigidSphere} whose linear velocity is directed along the x-axis with the given
	 * magnitude and whose remaining rigid-body state (position, forces, torques, angular velocity) is
	 * zero. Because the velocity lies on a single axis, {@code getLinearVelocity().length()} equals
	 * {@code speed} exactly in IEEE-754, which is what the average-velocity assertions rely on.
	 *
	 * @param speed  the desired linear velocity magnitude.
	 * @return a rigid sphere with the requested speed.
	 */
	private static RigidSphere rigidSphere(double speed) {
		return new RigidSphere(new Vector(0.0, 0.0, 0.0), new Vector(0.0, 0.0, 0.0),
				new Vector(speed, 0.0, 0.0), new Vector(0.0, 0.0, 0.0),
				new Vector(0.0, 0.0, 0.0), new Vector(0.0, 0.0, 0.0),
				1.0, 1.0, 1.0, 4);
	}

	/**
	 * An {@link Animation} that exposes its protected tick-duration setter, so a test can configure
	 * the physics time step and exercise the frame-count derivation.
	 */
	private static class TickAnimation extends Animation<ShadableSurface> {
		/**
		 * Creates an animation with the given physics time step.
		 *
		 * @param tickDuration the duration of each physics tick in seconds
		 */
		private TickAnimation(double tickDuration) {
			setTickDuration(tickDuration);
		}
	}
}
