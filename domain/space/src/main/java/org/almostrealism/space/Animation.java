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

package org.almostrealism.space;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Gradient;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.physics.Clock;
import org.almostrealism.physics.RigidBody;
import org.almostrealism.physics.RigidBodyFeatures;
import org.almostrealism.physics.RigidBodySystem;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.time.Temporal;

import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A physics-based animation engine that extends {@link Scene} to simulate rigid body
 * dynamics and render frames over a series of time steps.
 *
 * <p>The animation loop advances each rigid body's state using a configurable time step
 * ({@code dt}), evaluates applied forces (gravity, custom fields, etc.), detects and
 * resolves collisions using impulse-based collision response, and optionally renders
 * an image and/or writes a properties snapshot at each frame.
 *
 * <p>The number of physics iterations ({@code itr}) and the simulation time step ({@code dt})
 * are set independently from the frame rate ({@code fdt}). Multiple physics steps can be
 * executed per rendered frame.
 *
 * <p>If a velocity-dependent time step ({@code vdt}) is configured, the step size is
 * the configured value divided by the average object speed, computed as part of each step for
 * the one after it.
 *
 * @param <T> the type of surface objects in this animation, must extend {@link ShadableSurface}
 * @author Michael Murray
 * @see Scene
 * @see RigidBody
 */
public class Animation<T extends ShadableSurface> extends Scene<T> implements Runnable, RigidBodyFeatures, ConsoleFeatures {
	/** Number of physics iterations to execute. */
	private int itr;

	/** Physics time step per iteration (seconds). */
	private double dt;

	/** Duration of each rendered frame (seconds); inverse of frames per second. */
	private double fdt;

	/** Velocity-dependent time step divisor; if greater than 0.0, overrides {@code dt} each frame. */
	private double vdt;

	/** Total simulated time elapsed since the start of the animation (seconds). */
	private double totalTime;

	/** When true, the animation thread sleeps for the actual frame duration between frames. */
	private boolean sleep;

	/** When true, an image is rendered and written at each frame. */
	private boolean render;

	/** When true, a properties file with simulation state is written at each frame. */
	private boolean logState;

	/** Forces applied to rigid bodies during each iteration. */
	private final List<Function<RigidBody, Gradient<?>>> forces;

	/** Directory path for output files (state files, rendered images, encode scripts). */
	private String dir;

	/** Physics clock tracking simulated time. */
	private Clock clock;

	/** Optional listener notified at each rendered frame tick. */
	private Temporal listener;

	/**
	 * The system that holds the states of the rigid bodies of the most recent {@link #run()}, or
	 * {@code null} before the first run with rigid bodies. It is reused while the rigid bodies of
	 * the scene stay the same and replaced, releasing its banks, when they change.
	 */
	private RigidBodySystem system;

	/**
	 * Constructs a new {@link Animation} with an empty scene, an initialized physics clock,
	 * and no forces, lights, or camera.
	 */
	public Animation() {
		this.forces = new ArrayList<>();
		this.clock = new Clock();
	}

	/**
	 * Adds a gradient force to the set of forces that will be evaluated each iteration.
	 *
	 * @param f  The Force object to add.
	 */
	public void addForce(Gradient f) { addForce((Function<RigidBody, Gradient<?>>) rb -> f); }

	/**
	 * Adds a {@link Function} that produces a gradient force to the set of forces that
	 * will be evaluated each iteration.
	 *
	 * @param f  The force {@link Function} to add.
	 */
	public void addForce(Function<RigidBody, Gradient<?>> f) { forces.add(f); }

	/**
	 * Sets the total number of physics iterations to execute when the animation is run.
	 *
	 * @param itr the number of iterations
	 */
	public void setIterations(int itr) { this.itr = itr; }

	/**
	 * Returns the total number of physics iterations to execute.
	 *
	 * @return the number of iterations
	 */
	public int getIterations() { return this.itr; }

	/**
	 * Sets the physics time step duration.
	 *
	 * @param dt the duration of each physics tick in seconds
	 */
	protected void setTickDuration(double dt) { this.dt = dt; }

	/**
	 * Returns the physics time step duration.
	 *
	 * @return the duration of each physics tick in seconds
	 */
	public double getTickDuration() { return dt; }

	/**
	 * Sets the number of frames to render per second.
	 *
	 * @param fps  The number of frames per second.
	 */
	public void setFPS(double fps) { this.fdt = 1.0 / fps; }

	/**
	 * Returns the duration of each rendered frame in seconds.
	 *
	 * @return the frame duration in seconds
	 */
	public double getFrameDuration() { return this.fdt; }

	/**
	 * Returns the number of physics iterations that elapse per rendered frame,
	 * {@code getFrameDuration() / getTickDuration()} truncated to an integer, but never fewer than
	 * one: when a frame is shorter than a physics tick (so the ratio would truncate to zero) a frame
	 * is written every iteration. This is the divisor {@link #run()} uses to decide frame boundaries
	 * and {@link #getFrameCount()} uses to count frames, so both agree.
	 *
	 * @return the number of physics iterations per rendered frame, at least one
	 */
	private int iterationsPerFrame() {
		return Math.max(1, (int) (this.fdt / this.dt));
	}

	/**
	 * Returns the number of frames a {@link #run() run} writes. A frame is written every
	 * {@link #iterationsPerFrame() iterations-per-frame} iterations, so the frame count is fewer than
	 * {@link #getIterations() the iteration count} whenever several physics ticks elapse per frame,
	 * and equal to it when a frame is written every iteration — either because a velocity-dependent
	 * time step is configured, or because a frame is shorter than a physics tick.
	 *
	 * @return the number of frames written by a run
	 */
	public int getFrameCount() {
		if (this.vdt > 0.0) {
			return this.itr;
		}

		return this.itr / iterationsPerFrame();
	}

	/**
	 * If the value of vdt is set to anything greater than 0.0, the time interval for each
	 * iteration will be set so that it is the value of vdt divided by the average velocity
	 * of the objects in the screen.
	 */
	public void setVDT(double vdt) { this.vdt = vdt; }

	/**
	 * Returns the total time in seconds since the start of the simulation.
	 *
	 * @return  The total time in seconds since the start of the simulation.
	 */
	public double getTime() { return this.totalTime; }

	/**
	 * Sets the physics clock used to track simulated time.
	 *
	 * @param c the clock to use
	 */
	public void setClock(Clock c) { this.clock = c; }

	/**
	 * Returns the physics clock tracking simulated time.
	 *
	 * @return the physics clock
	 */
	public Clock getClock() { return this.clock; }

	/** Delegates to {@link Scene#clone()}. */
	public Scene getScene() { return (Scene) super.clone(); }

	/**
	 * Sets the sleep each frame flag.
	 *
	 * @param sleep  True if the simulation thread should wait the actual time between frames,
	 *               false otherwise.
	 */
	public void setSleepEachFrame(boolean sleep) { this.sleep = sleep; }

	/**
	 * Returns whether the animation thread sleeps for the real frame duration between frames.
	 *
	 * @return true if the thread sleeps, false otherwise
	 */
	public boolean getSleepEachFrame() { return this.sleep; }

	/**
	 * Returns {@code true} if the simulation will render an image for each frame.
	 *
	 * @return  True if the simulation will render an image for each frame, false otherwise.
	 */
	public boolean getRenderEachFrame() { return render; }

	/**
	 * Sets whether the simulation should render an image for each frame.
	 *
	 * @param render  True if the simulation should render an image for each frame, false otherwise.
	 */
	public void setRenderEachFrame(boolean render) { this.render = render; }

	/**
	 * Computes the average linear velocity magnitude over all {@link RigidBody} objects in the scene.
	 * Non-{@link RigidBody} surfaces are excluded from both the sum and the divisor, so the result is
	 * the mean speed of the rigid bodies alone and is unaffected by any static geometry sharing the scene.
	 *
	 * <p>The bodies are bound into the {@link RigidBodySystem} of this animation, the same one
	 * {@link #run()} steps, and the computation is that system's
	 * {@link RigidBodySystem#meanSpeed() mean speed}, which reads its single states bank.</p>
	 *
	 * @return the mean linear velocity magnitude of the rigid bodies, or 0.0 if the scene contains
	 *         none, shaped {@code (1)}
	 */
	public CollectionProducer getAverageLinearVelocity() {
		List<RigidBody> bodies = getRigidBodies();
		if (bodies.isEmpty()) return c(0.0);

		return rigidBodySystem(bodies).meanSpeed();
	}

	/**
	 * Returns the surfaces of this scene that are {@link RigidBody rigid bodies}, in scene order.
	 *
	 * @return the rigid bodies of this scene
	 */
	public List<RigidBody> getRigidBodies() {
		List<RigidBody> bodies = new ArrayList<>();

		for (ShadableSurface s : this) {
			if (s instanceof RigidBody) bodies.add((RigidBody) s);
		}

		return bodies;
	}

	/**
	 * Returns the force on the given body: the sum of the normals of the gradients that the
	 * {@link #addForce(Function) force functions} give for it, at the location of the body, or
	 * zero when there are none.
	 *
	 * @param body the body
	 * @return the force, shaped {@code (3)}
	 */
	protected Producer<PackedCollection> force(RigidBody body) {
		List<Producer<?>> applied = new ArrayList<>();

		for (Function<RigidBody, Gradient<?>> f : forces) {
			Gradient<?> gradient = f.apply(body);
			if (gradient != null) applied.add(gradient.getNormalAt(cp(body.getState().getLocation())));
		}

		return applied.isEmpty() ? zeros(shape(3)) : add(applied);
	}

	/**
	 * Sets the output directory for state files, rendered images, and encode scripts.
	 *
	 * @param dir the directory path (with trailing separator), or null to use the working directory
	 */
	public void setOutputDirectory(String dir) { this.dir = dir; }

	/**
	 * Returns the output directory for state files and rendered images.
	 *
	 * @return the directory path, or null if not set
	 */
	public String getOutputDirectory() { return this.dir; }

	/**
	 * Returns {@code true} if the simulation will output a properties file for each frame.
	 *
	 * @return  True if the simulation will output a properties file for each frame, false otherwise.
	 */
	public boolean getLogEachFrame() { return this.logState; }

	/**
	 * Sets whether the simulation should output a properties file for each frame.
	 *
	 * @param log  True if the simulation should output a properties file for each frame, false otherwise.
	 */
	public void setLogEachFrame(boolean log) { this.logState = log; }

	/**
	 * Sets a listener that is ticked once per rendered frame during the animation, before the
	 * first step of the frame (every step with a velocity time step).
	 *
	 * @param l the temporal listener to notify
	 */
	public void setListener(Temporal l) { this.listener = l; }

	/**
	 * Runs the animation. The rigid bodies of the scene form a {@link RigidBodySystem}, or a system
	 * with nothing to step when there are none, and a {@link SimulationRunner} owns the loop over
	 * its {@link #step(RigidBodySystem) steps}. The host work of the animation is a boundary
	 * listener of that runner, due at the first step of every frame: it
	 * {@link #completeIterations completes} the iterations of the frame before it. The host waits
	 * for the device only there, so the steps within a frame are submitted without a wait. With a
	 * velocity time step every step is a frame.
	 * The tick of the {@link #setListener(Temporal) listener} is an input of the runner, chained
	 * with the steps, so it is dispatched before the first step of every frame.
	 */
	@Override
	public void run() {
		log("Starting simulation (" + this.itr + "): dt = " + this.dt + "  fdt = " + this.fdt);

		String instance = "0";

		try {
			Properties pr = new Properties();
			pr.load(new FileInputStream(this.dir == null ? "instance" : (this.dir + "instance")));
			instance = pr.getProperty("instance");
		} catch (FileNotFoundException fnf) {
			log("Instance file not found. Zero will be used.");
		} catch (IOException ioe) {
			log("Error reading instance file. Zero will be used.");
		}

		int perFrame = this.vdt > 0.0 ? 1 : iterationsPerFrame();
		String name = instance;

		RigidBodySystem system = rigidBodySystem(getRigidBodies());
		if (system != null) system.setTimeStep(this.dt);
		SimulationRunner runner = new SimulationRunner(() -> step(system), this.dt);

		try {
			runner.addBoundaryListener(perFrame, step -> {
				if (step > 0) completeIterations((int) step, perFrame, perFrame, name, system);
				awaitFrame();
			});

			if (this.listener != null) {
				runner.addInput(perFrame, this.listener.tick());
			}

			runner.run(this.itr);

			if (this.itr > 0) {
				completeIterations(this.itr, (this.itr - 1) % perFrame + 1, perFrame, name, system);
			}
		} finally {
			runner.destroy();
		}

		this.writeEncodeScript(instance);
	}

	/**
	 * Returns one step of the animation: the step of the rigid bodies and, with a
	 * {@link #setVDT(double) velocity time step}, the
	 * {@link RigidBodySystem#adjustTimeStep(double) adjustment} of the time step of the next one.
	 *
	 * @param system the system of the rigid bodies, or {@code null} when there are none
	 * @return the operations of the step, empty when there are no rigid bodies
	 */
	private Supplier<Runnable> step(RigidBodySystem system) {
		OperationList step = new OperationList("Animation Step", false);
		if (system == null) return step;

		step.add(system.tick());
		if (this.vdt > 0.0) step.add(system.adjustTimeStep(this.vdt));
		return step;
	}

	/**
	 * Returns the system that holds the states of the given bodies: the system of the previous
	 * run when it holds exactly these bodies, otherwise a new one. A replaced system is destroyed
	 * once the bodies have moved into the new one, so each set of bodies holds one set of banks;
	 * a body that has left the scene {@link RigidBodySystem#destroy() keeps} its state in memory of
	 * its own.
	 *
	 * @param bodies the rigid bodies of the scene, in scene order
	 * @return the system, or {@code null} when there are no bodies
	 */
	private RigidBodySystem rigidBodySystem(List<RigidBody> bodies) {
		if (system != null && system.getBodies().equals(bodies)) return system;

		RigidBodySystem previous = system;
		system = bodies.isEmpty() ? null : new RigidBodySystem(bodies, this::force);
		if (previous != null) previous.destroy();
		return system;
	}

	/**
	 * Sleeps for the duration of a frame, at the start of one, when
	 * {@link #setSleepEachFrame(boolean) sleeping} is enabled.
	 */
	private void awaitFrame() {
		if (!getSleepEachFrame()) return;

		try {
			Thread.sleep((int) (this.fdt * 1000));
		} catch (InterruptedException ie) {
			warn(ie.getMessage(), ie);
		}
	}

	/**
	 * Does the host work that follows the iterations of a frame: advances the total time and writes
	 * the frame, unless the run ended before the frame did. With a velocity time step a frame is one
	 * iteration, and the time step that it computed for the next one is read here, because the
	 * record of the next frame holds it.
	 *
	 * @param end      the number of iterations that have run
	 * @param count    how many of them have run since the previous frame
	 * @param perFrame the number of iterations per frame
	 * @param instance the simulation instance identifier
	 * @param system   the system of the rigid bodies, or null when there are none
	 */
	private void completeIterations(int end, int count, int perFrame,
									String instance, RigidBodySystem system) {
		this.totalTime = this.totalTime + count * this.dt;

		if (count == perFrame) writeFrame(end - 1, instance);

		if (this.vdt > 0.0) {
			this.dt = system == null ? this.vdt : system.timeStep().evaluate().toDouble(0);
			log("dt = " + this.dt);
		}
	}

	/**
	 * Writes a frame: stores the simulation state, and writes the image when
	 * {@link #setRenderEachFrame(boolean) rendering} is enabled.
	 *
	 * @param i        the index of the iteration that ended the frame
	 * @param instance the simulation instance identifier
	 */
	private void writeFrame(int i, String instance) {
		try {
			long time = System.currentTimeMillis();
			Properties p = this.generateProperties();

			log("Writing simulation state: " + time);

			String head = "Simulation state for instance " + instance + ": " + this.totalTime;

			if (this.logState)
				p.store(new FileOutputStream(dir == null ? (time + ".state") : (dir + time + ".state")), head);
			p.store(new FileOutputStream(dir == null ? "latest.state" : (dir + "latest.state")), head);
		} catch (IOException ioe) {
			log("IO error writing state " + i * this.dt);
		}

		if (this.render) this.writeImage(i, instance);
	}

	/**
	 * Generates a {@link Properties} object containing the current simulation state,
	 * including time step, total elapsed time, frame duration, and velocity time step.
	 *
	 * @return a properties snapshot of the simulation state
	 */
	public Properties generateProperties() {
		Properties p = new Properties();

		p.setProperty("simulation.dt", String.valueOf(this.dt));
		p.setProperty("simulation.time", String.valueOf(this.totalTime));
		p.setProperty("simulation.fdt", String.valueOf(this.fdt));
		p.setProperty("simulation.vdt", String.valueOf(this.vdt));

		return p;
	}

	/**
	 * Restores simulation state from a previously saved {@link Properties} snapshot.
	 *
	 * @param p the properties object containing simulation state values
	 */
	public void loadProperties(Properties p) {
		this.fdt = Double.parseDouble(p.getProperty("simulation.fdt", "1.0"));
		this.vdt = Double.parseDouble(p.getProperty("simulation.vdt", "-1.0"));
		this.totalTime = Double.parseDouble(p.getProperty("simulation.time", "0.0"));

		dt = Double.parseDouble(p.getProperty("simulation.dt", "1"));
	}

	/**
	 * Writes a rendered image for the specified frame to the output directory.
	 * Subclasses override this method to implement actual image rendering.
	 *
	 * @param i        the iteration index
	 * @param instance the simulation instance identifier
	 */
	public void writeImage(int i, String instance) { }

	/**
	 * Writes a script that can be used to encode the rendered frames into a video.
	 * Subclasses override this method to produce the actual encode script.
	 *
	 * @param instance the simulation instance identifier
	 */
	public void writeEncodeScript(String instance) { }
}
