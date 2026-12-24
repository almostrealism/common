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

package org.almostrealism.model;

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationProfile;
import io.almostrealism.relation.Producer;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionContainer;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.Learning;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.time.DifferentiableTemporal;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.time.TemporalAdjoint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A {@link TrainableModel} that trains a recurrent {@link DifferentiableTemporal} system by
 * backpropagation through time, so that {@code ModelOptimizer} drives it exactly as it drives a
 * compiled layer graph.
 *
 * <p>A sample is a drive sequence {@code (T, n_in)} and, optionally, an initial state. The output
 * is the readout {@code h} recorded every {@code k} steps, {@code (T/k, width)}. Each loop has
 * its owner: {@code ModelOptimizer} owns epochs and samples, a forward {@link SimulationRunner}
 * owns the forward steps, and an adjoint {@link SimulationRunner} stepping a
 * {@link TemporalAdjoint} owns the backward steps. This class contains no loop over steps,
 * samples or epochs.</p>
 *
 * <h2>Passes</h2>
 * <ul>
 *   <li>{@link #submitForward} copies the drive sequence and the initial state (zeros when none
 *       is given) into owned buffers, resets the forward runner and runs {@code T} steps. Boundary
 *       inputs write the initial state before step 0 (after the system's reset and setup, which
 *       may clear the state) and row {@code t} of the drive sequence before step {@code t}. The
 *       forward records, before each step, the state (the trajectory) and the drive, and after
 *       the last step the final state {@code r_T}.</li>
 *   <li>{@link #submitBackward} copies the loss gradient into an owned buffer, resets the adjoint
 *       runner, runs {@code T} adjoint steps, copies {@code ∂L/∂r_0} out and applies the parameter
 *       updates. The adjoint reads only what the forward recorded, never the caller's drive,
 *       initial state or gradient collections, so a caller may bind others for the next pass as
 *       soon as a call returns.</li>
 * </ul>
 * <p>Every operation of a pass is chained on the one before it, the steps through
 * {@link SimulationRunner#submit(long, Semaphore)}, and the pass returns the completion of the
 * last without waiting for it. Passes on one model must be ordered by their {@code dependsOn}, as
 * {@code ModelOptimizer} orders them. The contents of the collections given to a pass must not
 * change, and its results must not be read, until its completion has fired.</p>
 *
 * <h2>Parameters</h2>
 * <p>The model holds one {@link ParameterUpdate} slot per entry of
 * {@link DifferentiableTemporal#getParameters()}, each initially {@link ParameterUpdate#disabled()},
 * so a model on which nothing is set trains nothing. {@link #setParameterUpdate(ParameterUpdate)}
 * installs an update on every parameter; {@link #setParameterUpdate(String, ParameterUpdate)}
 * replaces one. A parameter whose update is not {@link
 * ParameterUpdate#isAppliedTo(org.almostrealism.hardware.MemoryData) applied to} the parameter's
 * collection (a disabled update, or one {@link ParameterUpdate#excluding(java.util.Collection)
 * excluding} frozen weights), and a parameter whose collection is
 * {@link org.almostrealism.hardware.MemoryData#isReadOnly() read-only} whatever its update,
 * gets no accumulator, no VJP operation and no update. The adjoint,
 * its runner and the update list are built on the first {@link #submitBackward}, from the slots
 * as they stand then; a setter called after that throws, because the set of accumulators is
 * fixed.</p>
 *
 * <h2>Contracts</h2>
 * <ul>
 *   <li>The readout {@code h} is a function of the state alone (see {@link TemporalAdjoint}); a
 *       trainable readout is not supported, and the first backward pass rejects a readout that
 *       reads the drive or a trained parameter.</li>
 *   <li>A second backward after one forward reproduces the first's gradients only when the
 *       first's updates left the parameters unchanged: the final state is restored, the
 *       parameters are not.</li>
 *   <li>{@code dt} is the duration every runner of the model is built with. It is not checked
 *       against the system's own time step, which the system does not expose; the caller passes
 *       the same value the system was built with.</li>
 * </ul>
 *
 * <h2>Ownership</h2>
 * <p>The model borrows the system, its collections and the readout, and releases none of them; the
 * caller releases them after the model. Collections passed to a submission are read only by the
 * copy that submission runs. The model owns its drive-sequence, initial-state and loss-gradient
 * buffers and their containers, the drive and initial-state gradients, the forward step counter, the
 * forward runner and its recordings, and (once built) the adjoint, its runner and the update
 * list; {@link #destroy()} releases all of them. {@link #getOutput()} and the gradient accessors
 * return model-owned collections that a caller must not destroy and that are unusable after
 * {@link #destroy()}. The installed {@link ParameterUpdate}s are not released by the model.</p>
 *
 * @see TemporalAdjoint
 * @see DifferentiableTemporal
 *
 * @author Michael Murray
 */
public class TrajectoryModel implements TrainableModel, Learning, CodeFeatures {
	/** The system being trained, borrowed. */
	private final DifferentiableTemporal system;

	/** The duration every runner is built with. */
	private final double dt;

	/** The forward horizon {@code T}. */
	private final int steps;

	/** The readout, a function of the state alone, borrowed. */
	private final CollectionProducer readout;

	/** The readout interval {@code k}. */
	private final int readoutInterval;

	/** The profile the runners compile with, or {@code null}. */
	private final OperationProfile profile;

	/** The update slots, keyed by parameter name in the system's order. */
	private final Map<String, ParameterUpdate<PackedCollection>> updates;

	/** The drive sequence of the current pass, {@code (T, n_in)}. */
	private PackedCollection driveSequence;

	/** The initial state of the current pass. */
	private PackedCollection initialState;

	/** The loss gradient of the current pass, {@code (T/k, width)}. */
	private PackedCollection lossGradient;

	/** The container binding the caller's drive sequence for the copy. */
	private CollectionContainer driveInput;

	/** The container binding the caller's initial state for the copy. */
	private CollectionContainer initialStateInput;

	/** The container binding the caller's loss gradient for the copy. */
	private CollectionContainer gradientInput;

	/** The gradient with respect to the drive, {@code (T, n_in)}. */
	private PackedCollection driveGradient;

	/** The gradient with respect to the initial state. */
	private PackedCollection initialStateGradient;

	/** The step counter of the forward runner. */
	private PackedCollection forwardStep;

	/** The compiled copy of the bound drive sequence. */
	private Runnable copyDrive;

	/** The compiled copy of the bound initial state. */
	private Runnable copyInitialState;

	/** The compiled zeroing of the initial state. */
	private Runnable zeroInitialState;

	/** The compiled copy of the bound loss gradient. */
	private Runnable copyLossGradient;

	/** The forward runner. */
	private SimulationRunner forward;

	/** The trajectory, a before-step recording of the state. */
	private SimulationRunner.Recording trajectory;

	/** The drive recording, a before-step recording of the drive. */
	private SimulationRunner.Recording drives;

	/** The final state {@code r_T}. */
	private SimulationRunner.Recording finalState;

	/** The readout recording, the model output. */
	private SimulationRunner.Recording output;

	/** The adjoint, built on the first backward. */
	private TemporalAdjoint adjoint;

	/** The adjoint runner, built on the first backward. */
	private SimulationRunner adjointRunner;

	/** The compiled copy of {@code λ} into {@link #initialStateGradient}. */
	private Runnable copyAdjointState;

	/** The compiled parameter updates. */
	private Runnable parameterUpdates;

	/**
	 * Creates a trajectory model and its forward runner. The adjoint is built on the first
	 * backward pass.
	 *
	 * @param system          the system to train, borrowed
	 * @param dt              the duration every runner is built with; must be positive
	 * @param steps           the horizon {@code T}; must be positive and a multiple of
	 *                        {@code readoutInterval}
	 * @param readout         the readout {@code h}, a function of the state alone, borrowed
	 * @param readoutInterval the readout interval {@code k}; must be positive
	 * @throws IllegalArgumentException if {@code dt}, {@code steps} or {@code readoutInterval} is
	 *                                  invalid, checked in that order
	 */
	public TrajectoryModel(DifferentiableTemporal system, double dt, int steps,
						   CollectionProducer readout, int readoutInterval) {
		this(system, dt, steps, readout, readoutInterval, null);
	}

	/**
	 * Creates a trajectory model whose forward and adjoint runners record per-operation timing in
	 * the given profile.
	 *
	 * @param system          the system to train, borrowed
	 * @param dt              the duration every runner is built with; must be positive
	 * @param steps           the horizon {@code T}; must be positive and a multiple of
	 *                        {@code readoutInterval}
	 * @param readout         the readout {@code h}, a function of the state alone, borrowed
	 * @param readoutInterval the readout interval {@code k}; must be positive
	 * @param profile         the profile the runners compile with, or {@code null} for none
	 * @throws IllegalArgumentException if {@code dt}, {@code steps} or {@code readoutInterval} is
	 *                                  invalid, checked in that order
	 */
	public TrajectoryModel(DifferentiableTemporal system, double dt, int steps,
						   CollectionProducer readout, int readoutInterval, OperationProfile profile) {
		if (!(dt > 0.0)) {
			throw new IllegalArgumentException("dt must be positive (" + dt + ")");
		}

		int readouts = TemporalAdjoint.readoutCount(steps, readoutInterval);
		if (readout == null) {
			throw new IllegalArgumentException("readout must not be null");
		}

		this.system = system;
		this.dt = dt;
		this.steps = steps;
		this.readout = readout;
		this.readoutInterval = readoutInterval;
		this.profile = profile;

		Map<String, ParameterUpdate<PackedCollection>> slots = new LinkedHashMap<>();
		system.getParameters().keySet().forEach(name -> slots.put(name, ParameterUpdate.disabled()));
		this.updates = slots;

		try {
			buildForward(readouts);
		} catch (RuntimeException | Error e) {
			destroy();
			throw e;
		}
	}

	/**
	 * Allocates the owned buffers and builds the forward runner, its inputs and recordings.
	 *
	 * @param readouts the number of readouts a pass records, {@code T/k}
	 */
	private void buildForward(int readouts) {
		PackedCollection state = system.getState();
		PackedCollection drive = system.getDrive();
		TraversalPolicy stateShape = state.getShape();
		int driveSize = drive.getShape().getTotalSize();
		int width = shape(readout).getTotalSize();

		driveSequence = new PackedCollection(shape(steps, driveSize));
		initialState = new PackedCollection(stateShape);
		lossGradient = new PackedCollection(shape(readouts, width));
		driveGradient = new PackedCollection(shape(steps, driveSize));
		initialStateGradient = new PackedCollection(stateShape);
		forwardStep = new PackedCollection(1);

		driveInput = container(driveSequence.getShape());
		initialStateInput = container(stateShape);
		gradientInput = container(lossGradient.getShape());

		copyDrive = a("copyDriveSequence", cp(driveSequence), driveInput).get();
		copyInitialState = a("copyInitialState", cp(initialState), initialStateInput).get();
		zeroInitialState = a("zeroInitialState", cp(initialState), zeros(stateShape)).get();
		copyLossGradient = a("copyLossGradient", cp(lossGradient), gradientInput).get();

		forward = new SimulationRunner(system, dt, forwardStep, profile);
		forward.addInput(steps, a("trajectoryInitialState", cp(state), cp(initialState)));
		forward.addInput(1, a("trajectoryDrive", cp(drive),
				rows(shape(1, driveSize), cp(driveSequence), cp(forwardStep)).reshape(drive.getShape())));
		trajectory = forward.recordBeforeStep(cp(state), 1, steps);
		drives = forward.recordBeforeStep(cp(drive), 1, steps);
		finalState = forward.record(cp(state), steps, 1);
		output = forward.record(readout, readoutInterval, readouts);
	}

	/**
	 * Builds the adjoint, its runner and the update list from the slots as they stand. The build
	 * is all or nothing: if any part of it fails, what was already built is released and the model
	 * is left as it was before, without an adjoint, so the slots may still be changed and the next
	 * backward pass builds again.
	 */
	private void buildAdjoint() {
		Map<String, PackedCollection> parameters = system.getParameters();
		List<String> trainable = new ArrayList<>();
		List<Producer<PackedCollection>> targets = new ArrayList<>();
		updates.forEach((name, update) -> {
			PackedCollection parameter = parameters.get(name);
			if (!parameter.isReadOnly() && update.isAppliedTo(parameter)) {
				trainable.add(name);
				targets.add(cp(parameter));
			}
		});

		TemporalAdjoint built = new TemporalAdjoint(system, steps, trajectory.getBuffer(),
				drives.getBuffer(), finalState.getBuffer(), readout, readoutInterval, lossGradient,
				driveGradient, targets);

		try {
			adjointRunner = built.runner(dt, profile);
			copyAdjointState = a("copyInitialStateGradient", cp(initialStateGradient),
					cp(built.getAdjointState())).get();

			OperationList list = new OperationList("Trajectory Parameter Updates");
			for (int i = 0; i < trainable.size(); i++) {
				String name = trainable.get(i);
				list.add(updates.get(name).apply(name, cp(parameters.get(name)),
						cp(built.getAccumulators().get(i))));
			}

			parameterUpdates = Process.optimized(list).get();
		} catch (RuntimeException | Error e) {
			List<Runnable> releases = new ArrayList<>();
			addRelease(releases, adjointRunner);
			addRelease(releases, copyAdjointState);
			addRelease(releases, built);
			adjointRunner = null;
			copyAdjointState = null;
			parameterUpdates = null;

			try {
				Try.runAll(releases);
			} catch (RuntimeException | Error releaseFailure) {
				e.addSuppressed(releaseFailure);
			}

			throw e;
		}

		adjoint = built;
	}

	/** Returns the system being trained. */
	public DifferentiableTemporal getSystem() { return system; }

	/** Returns the forward horizon {@code T}. */
	public int getSteps() { return steps; }

	/** Returns the readout interval {@code k}. */
	public int getReadoutInterval() { return readoutInterval; }

	/** Returns the readout recording's buffer shape, {@code (T/k, width)}. */
	@Override
	public TraversalPolicy getOutputShape() { return output.getBuffer().getShape(); }

	/**
	 * Returns the readout recording's buffer, {@code (T/k, width)}, owned by the model.
	 *
	 * @return the output collection
	 */
	@Override
	public PackedCollection getOutput() { return output.getBuffer(); }

	/**
	 * Returns {@code ∂L/∂u} as {@code (T, n_in)}, owned by the model. Its contents may be read
	 * only after a backward pass has completed and before the next one is issued.
	 *
	 * @return the drive gradient
	 */
	public PackedCollection getDriveGradient() { return driveGradient; }

	/**
	 * Returns {@code ∂L/∂r_0} in the state's shape, owned by the model, with the same reading rule
	 * as {@link #getDriveGradient()}.
	 *
	 * @return the initial-state gradient
	 */
	public PackedCollection getInitialStateGradient() { return initialStateGradient; }

	/**
	 * Returns the adjoint built by the first backward pass, or {@code null} before it.
	 *
	 * @return the adjoint, owned by the model
	 */
	public TemporalAdjoint getAdjoint() { return adjoint; }

	/**
	 * Installs {@code update} on every parameter of the system.
	 *
	 * @param update the update; must not be null
	 * @throws IllegalStateException if the first backward pass has already built the adjoint
	 */
	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		requireUnbuilt(update);
		updates.replaceAll((name, current) -> update);
	}

	/**
	 * Installs {@code update} on the parameter with the given name.
	 *
	 * @param name   a key of {@link DifferentiableTemporal#getParameters()}
	 * @param update the update; must not be null
	 * @throws IllegalArgumentException if the name is unknown
	 * @throws IllegalStateException    if the first backward pass has already built the adjoint
	 */
	public void setParameterUpdate(String name, ParameterUpdate<PackedCollection> update) {
		requireUnbuilt(update);
		if (!updates.containsKey(name)) {
			throw new IllegalArgumentException("Unknown parameter " + name
					+ "; the parameters are " + updates.keySet());
		}

		updates.put(name, update);
	}

	/**
	 * Throws if the update is null or the slots are already fixed.
	 *
	 * @param update the update to install
	 */
	private void requireUnbuilt(ParameterUpdate<PackedCollection> update) {
		if (update == null) {
			throw new IllegalArgumentException("update must not be null");
		} else if (adjoint != null) {
			throw new IllegalStateException("Parameter updates must be set before the first backward pass");
		}
	}

	/** Throws if the model has been destroyed. */
	private void requireLive() {
		if (forward == null) throw new IllegalStateException("The model has been destroyed");
	}

	/**
	 * Issues the forward pass of one sample.
	 *
	 * @param dependsOn the completion the pass must be ordered after, or {@code null}
	 * @param input     the drive sequence, {@code (T, n_in)}
	 * @param args      optionally the initial state, in the state's shape, as argument 0
	 * @return the completion of the pass, or {@code null} if nothing it issued remains in flight
	 * @throws IllegalArgumentException if a collection has the wrong shape
	 */
	@Override
	public Semaphore submitForward(Semaphore dependsOn, PackedCollection input, PackedCollection... args) {
		requireLive();
		Shape.requireShape("drive sequence", input, driveSequence.getShape());
		PackedCollection initial = args.length > 0 ? args[0] : null;
		if (initial != null) Shape.requireShape("initial state", initial, initialState.getShape());

		driveInput.set(input);
		if (initial != null) initialStateInput.set(initial);
		return Submittable.chain(List.of(
				Submittable.of(copyDrive),
				Submittable.of(initial == null ? zeroInitialState : copyInitialState),
				forward::reset,
				pending -> forward.submit(steps, pending)), dependsOn);
	}

	/**
	 * Issues the backward pass for the most recent forward, building the adjoint on the first call.
	 *
	 * @param dependsOn the completion the pass must be ordered after, or {@code null}
	 * @param gradient  the gradient of the loss with respect to the output, {@code (T/k, width)}
	 * @return the completion of the pass, or {@code null} if nothing it issued remains in flight
	 * @throws IllegalArgumentException if the gradient has the wrong shape, or, on the first call,
	 *                                  if the readout reads the drive or a trained parameter
	 */
	@Override
	public Semaphore submitBackward(Semaphore dependsOn, PackedCollection gradient) {
		requireLive();
		Shape.requireShape("gradient", gradient, lossGradient.getShape());
		if (adjoint == null) buildAdjoint();

		gradientInput.set(gradient);
		return Submittable.chain(List.of(
				Submittable.of(copyLossGradient),
				adjointRunner::reset,
				pending -> adjointRunner.submit(steps, pending),
				Submittable.of(copyAdjointState),
				Submittable.of(parameterUpdates)), dependsOn);
	}

	/**
	 * Releases everything the model owns, even when one release fails, and clears its references
	 * so that a second call is a no-op. Valid before the first backward pass.
	 */
	@Override
	public void destroy() {
		List<Runnable> releases = new ArrayList<>();
		addRelease(releases, adjointRunner);
		addRelease(releases, adjoint);
		addRelease(releases, forward);
		addRelease(releases, copyAdjointState);
		addRelease(releases, parameterUpdates);
		addRelease(releases, copyDrive);
		addRelease(releases, copyInitialState);
		addRelease(releases, zeroInitialState);
		addRelease(releases, copyLossGradient);
		addRelease(releases, driveSequence);
		addRelease(releases, initialState);
		addRelease(releases, lossGradient);
		addRelease(releases, driveGradient);
		addRelease(releases, initialStateGradient);
		addRelease(releases, forwardStep);

		adjointRunner = null;
		adjoint = null;
		forward = null;
		copyAdjointState = null;
		parameterUpdates = null;
		copyDrive = null;
		copyInitialState = null;
		zeroInitialState = null;
		copyLossGradient = null;
		driveSequence = null;
		initialState = null;
		lossGradient = null;
		driveGradient = null;
		initialStateGradient = null;
		forwardStep = null;

		Try.runAll(releases);
	}

	/**
	 * Adds the release of {@code target} to the list when it exists.
	 *
	 * @param releases the releases to run
	 * @param target   the object to release, or {@code null}
	 */
	private static <T> void addRelease(List<Runnable> releases, T target) {
		if (target != null) releases.add(() -> Destroyable.destroy(target));
	}
}
