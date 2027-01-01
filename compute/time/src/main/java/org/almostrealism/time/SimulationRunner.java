/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.time;

import io.almostrealism.concurrent.Submittable;
import io.almostrealism.compute.Process;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Lifecycle;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.lifecycle.Setup;
import io.almostrealism.profile.OperationProfile;
import io.almostrealism.relation.Producer;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * Owns the loop that steps a recurrent dynamical system forward in time.
 *
 * <p>{@link SimulationRunner} is to simulation what {@code ModelOptimizer} is to training and
 * {@code DiffusionSampler} is to sampling: <strong>{@link SimulationRunner} owns the simulation
 * loop.</strong> A system (a neural population, a physical system, an ODE integrator) implements
 * {@link Temporal}, describing one time step as a computation graph in {@link #tick()}; a caller
 * configures a runner around it and calls {@link #run(long)}. No other class writes a
 * {@code for (long step ...)} loop around a compiled step.</p>
 *
 * <h2>What the runner adds to {@link TemporalRunner}</h2>
 * <ul>
 *   <li><strong>A host loop of single steps.</strong> The supertype is always constructed with
 *       {@code iter = 1}, so the step is never fused into an in-kernel
 *       {@link org.almostrealism.hardware.computations.Loop}. Such a loop lets every kernel thread
 *       iterate on its own with no barrier between iterations, which is correct only for
 *       element-local steps; a globally coupled step needs a global synchronization per step.
 *       There is deliberately no way to request several steps per dispatch. The host does not
 *       provide that synchronization by waiting: every step is submitted chained on the
 *       completion of the work submitted before it, and the backend that runs it orders it
 *       after that work (see {@link #run(long)}).</li>
 *   <li><strong>A device-resident step counter</strong> ({@link #getStep()}): a single-element
 *       collection that the system's own graph can consume, for example as time
 *       ({@link #time()}) for a driven input. It is reset by a compiled operation when the
 *       simulation starts and advanced by a compiled operation appended to the step, so the host
 *       never writes it and never reads it back. The host keeps a matching {@code long} count
 *       ({@link #getStepCount()}) for scheduling, which is orchestration, not computation.</li>
 *   <li><strong>Boundary inputs</strong> ({@link #addInput(int, Supplier)}) and
 *       <strong>boundary listeners</strong> ({@link #addBoundaryListener(int, LongConsumer)}),
 *       which run before every {@code interval}-th step.</li>
 *   <li><strong>Recording</strong> ({@link #record(Producer, int, int)}) of any producer of the
 *       state into a device buffer every {@code interval} steps, after the step, or before it
 *       ({@link #recordBeforeStep(Producer, int, int)}), which also captures the initial
 *       condition.</li>
 * </ul>
 *
 * <h2>The step contract</h2>
 * <p>The step is dispatched as a sequence of operations: every top-level operation of the
 * system's (flattened) {@link Temporal#tick()} is compiled and dispatched on its own, followed by
 * the counter advance, and each boundary between two such operations is a global
 * synchronization. A single operation is one kernel, so it must not read state that it also
 * writes when other elements' values of that state are involved. A coupled update therefore
 * writes a next-state collection in one operation and copies it back over the state in a later
 * operation of the same step. Element-local updates (each element reads only its own previous
 * value) may update the state in place. Honoring this is the system's responsibility; an
 * {@link OperationList} that carries its own compute requirements is kept intact by flattening
 * and may compile to a single kernel, so it must itself be element-local.</p>
 *
 * <h2>Order of one step</h2>
 * <ol>
 *   <li>Boundary listeners that are due are called with the index of the step about to run,
 *       once every operation submitted before them has completed.</li>
 *   <li>Boundary inputs that are due are submitted, in the order they were added.</li>
 *   <li>Before-step recordings that are due write one sample, so they capture the state the
 *       step reads, including whatever a boundary input wrote at that step.</li>
 *   <li>The compiled step runs (the system's tick, then the counter advance).</li>
 *   <li>After-step recordings that are due write one sample.</li>
 * </ol>
 * <p>A listener or input with interval {@code k} is due before steps {@code 0, k, 2k, ...}; a
 * recording with interval {@code k} samples the state after steps {@code k, 2k, ...}, so its
 * sample {@code j} holds the state at time {@code (j + 1) * k * dt}. A before-step recording with
 * interval {@code k} samples before steps {@code 0, k, 2k, ...}, so its sample {@code j} holds the
 * state entering step {@code j * k}, and with {@code k = 1} row {@code t} is the state that step
 * {@code t} reads. The system's setup, if the
 * system is a {@link Setup}, runs once, together with the counter reset, before the first step
 * of the first {@link #run(long)} (and again after {@link #reset()}).</p>
 *
 * <h2>Inherited entry points</h2>
 * <p>As a {@link TemporalRunner}, this class is also a {@link Supplier} of {@link Runnable}, a
 * {@link Temporal} and a {@link Setup}. Every inherited member that would run the compiled step
 * goes through the same bookkeeping as {@link #run(long)}: {@link #get()} and
 * {@link #getContinue()} return a runnable that performs {@code run(1)}, and {@link #tick()}
 * supplies that runnable. The tick so returned is not a computation, so wrapping this runner in
 * another {@link TemporalRunner} with {@code iter > 1} produces a host loop of full steps. The
 * system's setup and the counter reset are the supertype's setup, compiled and released by it;
 * {@link #setup()} supplies a runnable that dispatches them only if they have not run since
 * construction or the last {@link #reset()}, so composing this runner as a {@link Setup} cannot
 * run the system's setup a second time.
 * {@link #getScope(io.almostrealism.kernel.KernelStructureContext)} throws, as it does for every
 * {@link TemporalRunner}, so the runner cannot be embedded as a computation.</p>
 *
 * <h2>Step counter precision</h2>
 * <p>The counter is a floating-point collection. On FP32 backends it counts exactly only up to
 * 2<sup>24</sup> steps. A system that derives time as {@code step * dt} in FP32 loses resolution
 * earlier, because the product has a 24-bit mantissa and its quantum grows with the step
 * count. A {@link Recording} gives its slot update the row index and the row width
 * separately, and the write position {@code index * width} is formed on integers inside the
 * kernel, so a buffer of more than 2<sup>24</sup> elements is written to the right rows. The row
 * index is itself the floating-point sample counter, which shares the counter's 2<sup>24</sup>
 * limit, so it is the number of samples (the {@code capacity}), not the number of elements
 * ({@code capacity * width}), that an FP32 backend bounds.</p>
 *
 * <h2>Example</h2>
 * <pre>{@code
 * DifferentiableTemporal population = ...;   // tick() updates the population state as Producers
 * SimulationRunner runner = new SimulationRunner(population, 1e-4);
 * SimulationRunner.Recording rates = runner.record(cp(population.getState()), 10, 1000);
 * runner.run(10000);
 * PackedCollection samples = rates.getBuffer();   // read on the host after run returns
 * runner.destroy();
 * }</pre>
 *
 * @see TemporalRunner
 * @see Temporal
 *
 * @author Michael Murray
 */
public class SimulationRunner extends TemporalRunner {
	/** The system being stepped. */
	private final Temporal system;

	/** The duration of one step, in the system's time unit. */
	private final double dt;

	/** The device-resident step counter. */
	private final PackedCollection step;

	/** Whether {@link #step} was allocated by this runner and is released by {@link #destroy()}. */
	private final boolean ownsStep;

	/** Whether setup has been submitted since construction or the last {@link #reset()}. */
	private boolean setupDone;

	/** The number of steps submitted since construction or the last {@link #reset()}. */
	private long stepCount;

	/** Compiled boundary inputs, each with its interval. */
	private final List<Scheduled<Runnable>> inputs;

	/** Host boundary listeners, each with its interval. */
	private final List<Scheduled<LongConsumer>> listeners;

	/**
	 * The recordings created by {@link #record(Producer, int, int)} and
	 * {@link #recordBeforeStep(Producer, int, int)}.
	 */
	private final List<Recording> recordings;

	/** The issue of one step, returned by the inherited entry points. */
	private final EntryPoint singleStep;

	/**
	 * Creates a runner that allocates and owns its step counter.
	 *
	 * @param system the system to step; if it is a {@link Setup}, its setup runs once before the
	 *               first step
	 * @param dt     the duration of one step
	 */
	public SimulationRunner(Temporal system, double dt) {
		this(system, dt, new PackedCollection(1), true);
	}

	/**
	 * Creates a runner around a step counter supplied by the caller. This is the constructor for a
	 * system whose graph consumes the counter (for example as {@code p(step)} for time), since the
	 * system's tick is built when the runner is constructed. The runner resets and advances the
	 * counter but does not release it.
	 *
	 * @param system the system to step; if it is a {@link Setup}, its setup runs once before the
	 *               first step
	 * @param dt     the duration of one step
	 * @param step   a single-element collection to hold the step counter
	 * @throws IllegalArgumentException if {@code step} does not have exactly one element
	 */
	public SimulationRunner(Temporal system, double dt, PackedCollection step) {
		this(system, dt, step, false);
	}

	/**
	 * Creates a runner around a step counter supplied by the caller, recording per-operation
	 * timing in the given profile.
	 *
	 * @param system  the system to step
	 * @param dt      the duration of one step
	 * @param step    a single-element collection to hold the step counter
	 * @param profile the profile used when compiling the step, setup, inputs and recordings
	 */
	public SimulationRunner(Temporal system, double dt, PackedCollection step,
							OperationProfile profile) {
		this(system, dt, step, false);
		setProfile(profile);
	}

	/**
	 * Shared constructor.
	 *
	 * @param system   the system to step
	 * @param dt       the duration of one step
	 * @param step     the single-element step counter
	 * @param ownsStep whether this runner releases {@code step} when destroyed
	 */
	private SimulationRunner(Temporal system, double dt, PackedCollection step, boolean ownsStep) {
		super(setupOperations(system, step), stepOperations(system, step), 1);
		this.system = system;
		this.dt = dt;
		this.step = step;
		this.ownsStep = ownsStep;
		this.inputs = new ArrayList<>();
		this.listeners = new ArrayList<>();
		this.recordings = new ArrayList<>();
		this.singleStep = new EntryPoint(dependsOn -> submit(1, dependsOn));
	}

	/**
	 * Builds the step: the system's tick followed by the counter advance, flattened and marked
	 * so that every top-level operation is dispatched on its own (see the step contract).
	 *
	 * <p>The flattened list is optimized before it is compiled, as every process must be.
	 * Optimization is what isolates a reduction such as a large {@code matmul} into a looped
	 * kernel; compiled unoptimized, the reduction is generated as one unrolled expression per
	 * output element, which for rows of about ten thousand terms exceeds the stack space a
	 * Metal kernel may use. The optimized list keeps compilation disabled, so its top-level
	 * operations are still dispatched one at a time.</p>
	 *
	 * @param system the system being stepped
	 * @param step   the step counter
	 * @return the step operations
	 */
	private static Supplier<Runnable> stepOperations(Temporal system, PackedCollection step) {
		CollectionFeatures f = CollectionFeatures.getInstance();
		OperationList op = new OperationList("Simulation Step", false);
		op.add(system.tick());
		op.add(f.a("Advance Simulation Step", f.cp(step), f.add(f.cp(step), f.c(1.0))));
		return Process.optimized(op.flatten());
	}

	/**
	 * Builds the setup: the system's setup, if it has one, followed by the counter reset. This is
	 * the first operation built by the constructor, so it also validates the counter.
	 *
	 * @param system the system being stepped
	 * @param step   the step counter
	 * @return the setup operations
	 * @throws IllegalArgumentException if {@code step} does not have exactly one element
	 */
	private static OperationList setupOperations(Temporal system, PackedCollection step) {
		if (step == null || step.getMemLength() != 1) {
			throw new IllegalArgumentException("The step counter must be a single-element collection");
		}

		CollectionFeatures f = CollectionFeatures.getInstance();
		OperationList op = new OperationList("Simulation Setup", false);
		if (system instanceof Setup) op.add(((Setup) system).setup());
		op.add(f.a("Reset Simulation Step", f.cp(step), f.c(0.0)));
		return op.flatten();
	}

	/** Returns the system being stepped. */
	public Temporal getSystem() { return system; }

	/** Returns the duration of one step. */
	public double getTimeStep() { return dt; }

	/**
	 * Returns the device-resident step counter. Before a step runs it holds the index of that
	 * step, so a system's tick that reads it sees {@code 0} during the first step.
	 *
	 * @return the single-element step counter
	 */
	public PackedCollection getStep() { return step; }

	/**
	 * Returns the simulated time at the start of the current step, {@code step * dt}, as a
	 * producer for use in a system's graph. See the class documentation on precision.
	 *
	 * @return a producer of the current simulated time
	 */
	public CollectionProducer time() {
		return cp(step).multiply(dt);
	}

	/**
	 * Returns the number of steps submitted since construction or the last {@link #reset()}. This is
	 * the host-side count used for scheduling; it equals the device counter once a run has
	 * completed, the first run after construction or {@link #reset()} being what resets that counter.
	 *
	 * @return the host step count
	 */
	public long getStepCount() { return stepCount; }

	/**
	 * Adds a compiled operation that runs before every {@code interval}-th step (before steps
	 * {@code 0, interval, 2 * interval, ...}). It is typically an assignment that folds an
	 * external collection into the system's state. The operation is compiled now, with the
	 * runner's profile, and released by {@link #destroy()}.
	 *
	 * @param interval  the number of steps between dispatches; must be positive
	 * @param operation the operation to dispatch
	 * @throws IllegalArgumentException if {@code interval} is not positive
	 */
	public void addInput(int interval, Supplier<Runnable> operation) {
		OperationList op = new OperationList("Simulation Input", false);
		op.add(operation);
		Runnable compiled = op.get(getProfile());

		try {
			inputs.add(new Scheduled<>(interval, compiled));
		} catch (IllegalArgumentException e) {
			Destroyable.destroy(compiled);
			throw e;
		}
	}

	/**
	 * Adds a host listener called with the index of the step about to run, before every
	 * {@code interval}-th step and before the boundary inputs due at that step. This is the one
	 * place in the loop where host code runs: it is where a closed loop (an external simulator
	 * writing into a collection that a boundary input folds into the state) is attached. A
	 * listener must not read the system's state back from the device on every call.
	 *
	 * <p>The listener is submitted in the loop as a host operation (see
	 * {@link Submittable#of(Runnable)}): it runs once everything submitted before it has
	 * completed, so the host waits only at the steps where a listener is due. Work that should
	 * stay on the device, such as folding an external collection into the state, belongs in an
	 * {@link #addInput(int, Supplier) input}, which is chained like the step itself.</p>
	 *
	 * @param interval the number of steps between calls; must be positive
	 * @param listener the listener
	 * @throws IllegalArgumentException if {@code interval} is not positive
	 */
	public void addBoundaryListener(int interval, LongConsumer listener) {
		listeners.add(new Scheduled<>(interval, listener));
	}

	/**
	 * Drives the simulation into a sequence of {@code frameCount} frames, invoking {@code frame}
	 * once at each frame boundary with the index of the frame about to be observed. This is the
	 * render-agnostic frame driver: the hook is where a host consumer of the state runs (it rebuilds
	 * renderable geometry and renders it, writes a field visualisation, checkpoints, and so on),
	 * while this runner remains the only thing that steps the physics.
	 *
	 * <p>It {@link #addBoundaryListener(int, LongConsumer) attaches a boundary listener} at interval
	 * {@code stepsPerFrame} that maps the step index to a frame index, then {@link #run(long) runs}
	 * {@code frameCount * stepsPerFrame} steps. A boundary listener is due before steps
	 * {@code 0, stepsPerFrame, 2 * stepsPerFrame, ...}, so the hook sees frame {@code 0} at the
	 * initial condition and frame {@code f} after {@code f * stepsPerFrame} steps, for exactly
	 * {@code frameCount} frames. The hook must not advance the simulation itself; honoring that is
	 * what keeps this runner the sole owner of the step loop.</p>
	 *
	 * <p>This is a one-shot top-level drive: it should be called on a runner that has not been
	 * advanced (or has just been {@link #reset()}), since the frame index is derived from the
	 * global step counter. The boundary listener it registers is removed when the drive returns,
	 * including when a step throws, so a later {@link #run(long)} on the same runner observes no
	 * further frame; a caller needing a listener that persists across runs composes
	 * {@link #addBoundaryListener(int, LongConsumer)} and {@link #run(long)} directly. A
	 * {@code frameCount} of {@code 0} is a no-op: no listener is registered.</p>
	 *
	 * @param stepsPerFrame the number of steps between frames; must be positive
	 * @param frameCount    the number of frames to observe; must not be negative
	 * @param frame         the per-frame hook, called with the frame index
	 * @throws IllegalArgumentException if {@code stepsPerFrame} is not positive or {@code frameCount}
	 *                                  is negative
	 */
	public void runFrames(int stepsPerFrame, int frameCount, IntConsumer frame) {
		if (stepsPerFrame <= 0) {
			throw new IllegalArgumentException("stepsPerFrame must be positive (" + stepsPerFrame + ")");
		}
		if (frameCount < 0) {
			throw new IllegalArgumentException("Cannot render a negative number of frames (" + frameCount + ")");
		}
		if (frameCount == 0) {
			return;
		}

		Scheduled<LongConsumer> scheduled =
				new Scheduled<>(stepsPerFrame, step -> frame.accept((int) (step / stepsPerFrame)));
		listeners.add(scheduled);

		try {
			run((long) frameCount * stepsPerFrame);
		} finally {
			listeners.remove(scheduled);
		}
	}

	/**
	 * Records {@code selected} into a device buffer of {@code capacity} samples after every
	 * {@code interval}-th step. The buffer is read on the host only when the caller asks for it,
	 * after {@link #run(long)} returns. A run that would record more than {@code capacity}
	 * samples fails before any step runs.
	 *
	 * @param selected any producer of (a selection of) the state
	 * @param interval the number of steps between samples; must be positive
	 * @param capacity the maximum number of samples; must be positive
	 * @return the recording, owned and released by this runner
	 * @throws IllegalArgumentException if {@code interval} or {@code capacity} is not positive
	 */
	public Recording record(Producer<PackedCollection> selected, int interval, int capacity) {
		Recording recording = new Recording(selected, interval, capacity, getProfile());
		recordings.add(recording);
		return recording;
	}

	/**
	 * Records {@code selected} into a device buffer of {@code capacity} samples <em>before</em>
	 * every {@code interval}-th step: before steps {@code 0, interval, 2 * interval, ...}. Row
	 * {@code j} holds the value entering step {@code j * interval}, so with {@code interval = 1}
	 * row {@code t} is the state step {@code t} reads, and row 0 is the initial condition. The
	 * sample is written after the boundary listeners and inputs due at that step and immediately
	 * before the step, so it captures any state an input wrote there. The buffer, slot update,
	 * sample index and row addressing are those of {@link #record(Producer, int, int)}. A run that
	 * would record more than {@code capacity} samples fails before any step runs.
	 *
	 * @param selected any producer of (a selection of) the state
	 * @param interval the number of steps between samples; must be positive
	 * @param capacity the maximum number of samples; must be positive
	 * @return the recording, owned and released by this runner
	 * @throws IllegalArgumentException if {@code interval} or {@code capacity} is not positive
	 */
	public Recording recordBeforeStep(Producer<PackedCollection> selected, int interval, int capacity) {
		Recording recording = new BeforeStepRecording(selected, interval, capacity, getProfile());
		recordings.add(recording);
		return recording;
	}

	/**
	 * Runs {@code steps} steps of the simulation: issues them as {@link #submit(long, Semaphore)}
	 * does and waits once for the last completion, so the state may be read when this method
	 * returns.
	 *
	 * @param steps the number of steps to run; must not be negative
	 * @throws IllegalArgumentException if {@code steps} is negative
	 * @throws IllegalStateException    if a recording would exceed its capacity
	 */
	public void run(long steps) {
		Semaphore completion = submit(steps, null);
		if (completion != null) completion.waitFor();
	}

	/**
	 * Issues {@code steps} steps of the simulation, ordered after {@code dependsOn}, and returns
	 * their completion without waiting for it, so that a caller chains a run with the work around
	 * it. This is the simulation loop: each iteration
	 * dispatches compiled operations and performs {@code long} arithmetic for scheduling, and
	 * nothing in it evaluates a producer or reads device memory.
	 *
	 * <p>The {@link #getStepCount() step count} and the recordings' sample counts are those of the
	 * steps issued, so a later run is scheduled, and checked against the capacities, as if this
	 * one had finished. The state, the step counter and the recordings must not be read or written
	 * on the host until the completion has fired.</p>
	 *
	 * <p>Everything the loop issues is a {@link Submittable}, submitted in the order of the loop
	 * with the completion of the work submitted before it: due listeners, due inputs, due
	 * before-step recordings, the step and due after-step recordings. The loop itself never
	 * decides when to wait; each submission is ordered after its dependency by whatever runs it.
	 * A compiled operation is submitted to its
	 * backend, which chains it without a host wait (a backend that batches dispatches, such as
	 * Metal, accumulates many steps into one command buffer). A boundary listener is host code,
	 * so it takes part as a host submission (see {@link Submittable#of(Runnable)}), which waits
	 * for the work ahead of it, runs, and leaves nothing in flight: that is the one place in a
	 * step where the host waits, and only at steps where a listener is due.
	 * If a submission fails, the work already submitted is waited for before the failure
	 * propagates. The setup and the steps a failed run issued are counted as issued, so
	 * {@link #reset()} must return the simulation to its initial condition before it is run
	 * again.</p>
	 *
	 * @param steps     the number of steps to run; must not be negative
	 * @param dependsOn the completion the first operation must be ordered after, or {@code null}
	 * @return the completion of the last operation, or {@code null} if nothing remains in flight
	 * @throws IllegalArgumentException if {@code steps} is negative
	 * @throws IllegalStateException    if a recording would exceed its capacity
	 */
	public Semaphore submit(long steps, Semaphore dependsOn) {
		if (steps < 0) {
			throw new IllegalArgumentException("Cannot run a negative number of steps (" + steps + ")");
		}

		for (Recording recording : recordings) {
			recording.checkCapacity(stepCount, steps);
		}

		Semaphore pending = submitSetupIfPending(dependsOn);

		try {
			Submittable compiledStep = Submittable.of(super.getContinue());

			for (long i = 0; i < steps; i++) {
				long index = stepCount;

				for (Scheduled<LongConsumer> listener : listeners) {
					if (listener.isDue(index)) {
						pending = Submittable.of(() -> listener.getAction().accept(index)).submit(pending);
					}
				}

				for (Scheduled<Runnable> input : inputs) {
					if (input.isDue(index)) pending = Submittable.of(input.getAction()).submit(pending);
				}

				for (Recording recording : recordings) {
					if (recording.isDueBeforeStep(index)) {
						pending = recording.write(pending);
					}
				}

				pending = compiledStep.submit(pending);
				stepCount++;

				for (Recording recording : recordings) {
					if (recording.isDueAfterStep(stepCount)) {
						pending = recording.write(pending);
					}
				}
			}
		} catch (RuntimeException | Error e) {
			if (pending != null) pending.waitForSettled(e);
			throw e;
		}

		return pending;
	}

	/**
	 * Returns the simulation to its initial condition, as {@link #reset(Semaphore)} does, and
	 * waits for the reset to complete.
	 */
	public void reset() {
		Semaphore completion = reset(null);
		if (completion != null) completion.waitFor();
	}

	/**
	 * Issues the return of the simulation to its initial condition, ordered after
	 * {@code dependsOn}: the host step count and every recording's sample count return to zero,
	 * the system's setup (and the counter reset) run again before the next step, and, if the
	 * system is a {@link Lifecycle}, its {@link Lifecycle#reset()} is called, as
	 * {@link Temporal#iter(int, boolean)} does. That call is host code, so it is a host submission
	 * (see {@link Submittable#of(Runnable)}). Compiled operations are kept, so a second simulation
	 * needs no recompilation.
	 *
	 * @param dependsOn the completion the reset must be ordered after, or {@code null}
	 * @return the completion of the reset, or {@code null} if nothing remains in flight
	 */
	public Semaphore reset(Semaphore dependsOn) {
		stepCount = 0;
		setupDone = false;

		List<Submittable> resets = new ArrayList<>();
		recordings.forEach(recording -> resets.add(recording::reset));
		if (system instanceof Lifecycle) resets.add(Submittable.of(((Lifecycle) system)::reset));
		return Submittable.chain(resets, dependsOn);
	}

	/**
	 * Submits the compiled setup (the system's setup and the counter reset), ordered after
	 * {@code dependsOn}, if it has not been submitted since construction or the last
	 * {@link #reset()}.
	 *
	 * @param dependsOn the completion the setup must be ordered after, or {@code null}
	 * @return the completion of the setup, or {@code dependsOn} if it was not pending
	 */
	protected Semaphore submitSetupIfPending(Semaphore dependsOn) {
		if (setupDone) return dependsOn;

		Semaphore completion = Submittable.of(getCompiledSetup()).submit(dependsOn);
		setupDone = true;
		return completion;
	}

	/**
	 * Returns a supplier of an operation that {@link #submitSetupIfPending submits} the setup only
	 * if it is pending, so that composing this runner as a {@link Setup} runs the system's setup
	 * at most once per simulation. The operation is {@link Submittable}, so an
	 * {@link OperationList} chains what follows it on the completion of the setup; the setup is
	 * waited for only when the operation is run on its own.
	 *
	 * @return a supplier of an operation that issues pending setup
	 */
	@Override
	public Supplier<Runnable> setup() {
		return () -> new EntryPoint(this::submitSetupIfPending);
	}

	/**
	 * Returns an operation that performs one step, so that a caller using this runner as a
	 * {@link Supplier} keeps the step counter, schedules and recordings in step. The system's
	 * setup still runs only once. The operation is {@link Submittable}: submitted, it is
	 * {@link #submit(long, Semaphore) submit(1, dependsOn)}, and run on its own it is
	 * {@link #run(long) run(1)}.
	 *
	 * @return an operation that issues one step
	 */
	@Override
	public Runnable get() { return singleStep; }

	/**
	 * Returns the operation that performs one step, as {@link #get()} does.
	 *
	 * @return an operation that issues one step
	 */
	@Override
	public Runnable getContinue() { return singleStep; }

	/**
	 * Returns a supplier of the operation that performs one step. It is a plain supplier,
	 * not a computation, so a {@link TemporalRunner} that wraps this runner with
	 * {@code iter > 1} produces a host loop of full steps rather than an in-kernel loop.
	 *
	 * @return a supplier of the operation returned by {@link #getContinue()}
	 */
	@Override
	public Supplier<Runnable> tick() { return this::getContinue; }

	/**
	 * Releases the compiled inputs and recordings, the recording buffers, and the step counter if
	 * this runner allocated it, and delegates to {@link TemporalRunner#destroy()} for the setup
	 * and the step. Every release is attempted even when an earlier one fails.
	 */
	@Override
	public void destroy() {
		List<Runnable> releases = new ArrayList<>();
		inputs.forEach(input -> releases.add(() -> Destroyable.destroy(input.getAction())));
		recordings.forEach(recording -> releases.add(recording::destroy));
		releases.add(super::destroy);
		if (ownsStep) releases.add(step::destroy);

		Try.runAll(releases);
		inputs.clear();
		recordings.clear();
		listeners.clear();
	}

	/**
	 * The executable form of an operation this runner issues, returned where the inherited
	 * contract calls for a {@link Runnable}. Submitted, it is chained like any compiled operation;
	 * run on its own, it submits with no dependency and waits once for the completion.
	 */
	private static final class EntryPoint implements Runnable, Submittable {
		/** The operation this entry point issues. */
		private final Submittable operation;

		/**
		 * @param operation the operation to issue
		 */
		EntryPoint(Submittable operation) { this.operation = operation; }

		@Override
		public Semaphore submit(Semaphore dependsOn) { return operation.submit(dependsOn); }

		@Override
		public void run() {
			Semaphore completion = submit(null);
			if (completion != null) completion.waitFor();
		}
	}

	/**
	 * An action dispatched on a fixed step interval.
	 *
	 * @param <T> the type of the action
	 */
	private static final class Scheduled<T> {
		/** The number of steps between dispatches. */
		private final int interval;
		/** The action. */
		private final T action;

		/**
		 * @param interval the number of steps between dispatches; must be positive
		 * @param action   the action
		 * @throws IllegalArgumentException if {@code interval} is not positive
		 */
		Scheduled(int interval, T action) {
			if (interval <= 0) {
				throw new IllegalArgumentException("interval must be positive (" + interval + ")");
			}

			this.interval = interval;
			this.action = action;
		}

		/** Returns the action. */
		T getAction() { return action; }

		/**
		 * Returns whether the action is due before the given step.
		 *
		 * @param step the index of the step about to run
		 * @return true when {@code step} is a multiple of the interval
		 */
		boolean isDue(long step) { return step % interval == 0; }
	}

	/**
	 * A device-resident recording of a producer of a simulation's state, created by
	 * {@link SimulationRunner#record(Producer, int, int)}.
	 *
	 * <p>The recording owns a buffer of shape {@code (capacity, width)}, where {@code width} is
	 * the size of the recorded producer, and a device-resident sample index. One write is a
	 * single compiled operation list: a {@link CollectionFeatures#withRow row write} that replaces
	 * row {@code index} of the buffer with the recorded values, assigned back over the buffer,
	 * then an advance of the index. Each output element of the row write reads only its own
	 * element of the buffer, so writing the buffer in the kernel that reads it is safe. The cost of
	 * a write is proportional to {@code capacity * width}.</p>
	 */
	public static class Recording implements Destroyable {
		/** The number of steps between samples. */
		private final int interval;
		/** The maximum number of samples. */
		private final int capacity;
		/** The number of elements per sample. */
		private final int width;
		/** The sample buffer, shape {@code (capacity, width)}, allocated by this recording. */
		@Owned
		private PackedCollection buffer;
		/** The device-resident index of the next sample, allocated by this recording. */
		@Owned
		private PackedCollection index;
		/** The compiled write of one sample (including the index advance). */
		private final Runnable write;
		/** The compiled reset of {@link #index} to zero. */
		private final Runnable resetIndex;
		/** The number of samples submitted, kept on the host for capacity checks. */
		private long sampleCount;

		/**
		 * Creates a recording, compiles its write and index reset, and resets the index. If any of
		 * these fails, everything already allocated or compiled is released before the failure
		 * propagates.
		 *
		 * @param selected the producer to record
		 * @param interval the number of steps between samples
		 * @param capacity the maximum number of samples
		 * @param profile  the profile used when compiling, or {@code null}
		 * @throws IllegalArgumentException if {@code interval} or {@code capacity} is not positive
		 */
		protected Recording(Producer<PackedCollection> selected, int interval, int capacity,
							OperationProfile profile) {
			if (interval <= 0 || capacity <= 0) {
				throw new IllegalArgumentException("interval and capacity must be positive ("
						+ interval + ", " + capacity + ")");
			}

			CollectionFeatures f = CollectionFeatures.getInstance();
			this.interval = interval;
			this.capacity = capacity;
			this.width = f.shape(selected).getTotalSize();
			this.buffer = new PackedCollection(f.shape(capacity, width));
			this.index = new PackedCollection(1);

			OperationList op = new OperationList("Simulation Recording", false);
			op.add(f.a("Record Simulation Sample", f.cp(buffer),
					f.withRow(f.cp(buffer), f.cp(index), selected)));
			op.add(f.a("Advance Recording Index", f.cp(index), f.add(f.cp(index), f.c(1.0))));

			OperationList reset = new OperationList("Reset Recording Index", false);
			reset.add(f.a("Reset Recording Index", f.cp(index), f.c(0.0)));

			Runnable compiledWrite = null;
			Runnable compiledReset = null;

			try {
				compiledWrite = op.get(profile);
				compiledReset = reset.get(profile);
				compiledReset.run();
			} catch (RuntimeException e) {
				Destroyable.destroy(compiledWrite);
				Destroyable.destroy(compiledReset);
				buffer.destroy();
				index.destroy();
				throw e;
			}

			this.write = compiledWrite;
			this.resetIndex = compiledReset;
		}

		/** Returns the number of steps between samples. */
		public int getInterval() { return interval; }

		/**
		 * Returns whether a sample is due immediately before the step with the given index, after
		 * the boundary inputs due there. A recording created by
		 * {@link SimulationRunner#record(Producer, int, int)} never samples before a step.
		 *
		 * @param index the index of the step about to run
		 * @return false
		 */
		public boolean isDueBeforeStep(long index) { return false; }

		/**
		 * Returns whether a sample is due immediately after a step, when {@code stepCount} steps
		 * have run including that one: whenever {@code stepCount} is a multiple of the interval.
		 *
		 * @param stepCount the number of steps run so far, including the step just completed
		 * @return true when {@code stepCount} is a multiple of the interval
		 */
		public boolean isDueAfterStep(long stepCount) { return stepCount % interval == 0; }

		/** Returns the maximum number of samples. */
		public int getCapacity() { return capacity; }

		/** Returns the number of elements per sample. */
		public int getWidth() { return width; }

		/** Returns the number of samples submitted so far, all written once the run has completed. */
		public long getSampleCount() { return sampleCount; }

		/**
		 * Returns the sample buffer, shape {@code (capacity, width)}; row {@code j} holds sample
		 * {@code j} for {@code j < getSampleCount()}.
		 *
		 * @return the sample buffer
		 */
		public PackedCollection getBuffer() { return buffer; }

		/**
		 * Throws if running {@code steps} more steps from host step {@code from} would write more
		 * samples than the capacity.
		 *
		 * @param from  the host step count before the run
		 * @param steps the number of steps to run
		 * @throws IllegalStateException if the capacity would be exceeded
		 */
		protected void checkCapacity(long from, long steps) {
			long projected = sampleCount + dueCount(from, steps);
			if (projected > capacity) {
				throw new IllegalStateException("Running " + steps + " steps would record "
						+ projected + " samples, exceeding the capacity of " + capacity);
			}
		}

		/**
		 * Returns the number of samples a run of {@code steps} steps from host step {@code from}
		 * takes: the multiples of the interval in {@code (from, from + steps]}, the after-step
		 * boundaries.
		 *
		 * @param from  the host step count before the run
		 * @param steps the number of steps to run
		 * @return the number of samples the run writes
		 */
		protected long dueCount(long from, long steps) {
			return (from + steps) / interval - from / interval;
		}

		/**
		 * Submits the write of one sample, ordered after {@code dependsOn}.
		 *
		 * @param dependsOn the completion the write must be ordered after, or {@code null}
		 * @return the completion of the write, or {@code null} if it has already completed
		 */
		protected Semaphore write(Semaphore dependsOn) {
			Semaphore written = Submittable.of(write).submit(dependsOn);
			sampleCount++;
			return written;
		}

		/**
		 * Submits the return of the sample index to zero, ordered after {@code dependsOn}.
		 *
		 * @param dependsOn the completion the reset must be ordered after, or {@code null}
		 * @return the completion of the reset, or {@code null} if it has already completed
		 */
		protected Semaphore reset(Semaphore dependsOn) {
			Semaphore completion = Submittable.of(resetIndex).submit(dependsOn);
			sampleCount = 0;
			return completion;
		}

		/**
		 * Releases the compiled operations and then, through the overridden {@code destroy()},
		 * the {@link Owned} buffer and index they write. Every release is attempted even when an
		 * earlier one fails.
		 */
		@Override
		public void destroy() {
			Try.runAll(List.of(
					() -> Destroyable.destroy(write),
					() -> Destroyable.destroy(resetIndex),
					() -> Destroyable.super.destroy()));
		}
	}

	/**
	 * A {@link Recording} that samples before the step rather than after it, created by
	 * {@link SimulationRunner#recordBeforeStep(Producer, int, int)}. It is due before steps
	 * {@code 0, k, 2k, ...}, so a run of {@code steps} steps from host step {@code from} samples at
	 * the multiples of the interval in {@code [from, from + steps)}, and its capacity projection
	 * counts those instead of the after-step boundaries. Both projections agree whenever
	 * {@code from} and {@code steps} are multiples of the interval.
	 */
	public static class BeforeStepRecording extends Recording {
		/**
		 * Creates a before-step recording.
		 *
		 * @param selected the producer to record
		 * @param interval the number of steps between samples
		 * @param capacity the maximum number of samples
		 * @param profile  the profile used when compiling, or {@code null}
		 * @throws IllegalArgumentException if {@code interval} or {@code capacity} is not positive
		 */
		protected BeforeStepRecording(Producer<PackedCollection> selected, int interval, int capacity,
									  OperationProfile profile) {
			super(selected, interval, capacity, profile);
		}

		/**
		 * Returns whether a sample is due before the step with the given index: whenever the index
		 * is a multiple of the interval, so step 0 is sampled and row 0 is the initial condition.
		 *
		 * @param index the index of the step about to run
		 * @return true when {@code index} is a multiple of the interval
		 */
		@Override
		public boolean isDueBeforeStep(long index) { return index % getInterval() == 0; }

		/**
		 * Returns false: this recording never samples after a step.
		 *
		 * @param stepCount the number of steps run so far
		 * @return false
		 */
		@Override
		public boolean isDueAfterStep(long stepCount) { return false; }

		/**
		 * Returns the number of multiples of the interval in {@code [from, from + steps)}, the
		 * before-step boundaries a run of {@code steps} steps from host step {@code from} visits.
		 *
		 * @param from  the host step count before the run
		 * @param steps the number of steps to run
		 * @return the number of samples the run writes
		 */
		@Override
		protected long dueCount(long from, long steps) {
			return ceilDiv(from + steps) - ceilDiv(from);
		}

		/**
		 * Returns {@code ceil(value / interval)} for a non-negative value.
		 *
		 * @param value a non-negative step count
		 * @return the number of multiples of the interval in {@code [0, value)}
		 */
		private long ceilDiv(long value) {
			return (value + getInterval() - 1) / getInterval();
		}
	}
}
