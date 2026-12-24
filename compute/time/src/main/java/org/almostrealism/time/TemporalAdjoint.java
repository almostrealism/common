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

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Setup;
import io.almostrealism.profile.OperationProfile;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionSlotUpdateComputation;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemoryRegionList;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * The backward sweep of backpropagation through time, written as a dynamical system that a
 * {@link SimulationRunner} steps: its state is the adjoint {@code λ = ∂L/∂r_{t+1}} of a
 * {@link DifferentiableTemporal} whose forward trajectory was recorded.
 *
 * <p>For the forward step {@code r_{t+1} = F(r_t, u_t, θ)} and a readout {@code y_j = h(r_{(j+1)k})}
 * recorded every {@code k} steps, adjoint step {@code m} handles forward time
 * {@code t = T − 1 − m}, where {@code m} is the value of the step counter of the runner that steps
 * this adjoint. One step is four operations, each a global synchronization:</p>
 * <ol>
 *   <li><em>Restore.</em> Row {@code t} of the trajectory is written into the system's state and
 *       row {@code t} of the drive recording into its drive, gathered on integer row offsets
 *       keyed on the device counter.</li>
 *   <li><em>Parameter and drive VJPs.</em> For every target {@code θ_i}, its accumulator gains
 *       {@code F.delta(θ_i, OUT, λ)}; row {@code t} of the drive gradient is written with
 *       {@code F.delta(u, OUT, λ)}.</li>
 *   <li><em>State VJP.</em> {@code λNext = F.delta(r, OUT, λ)}, a coupled read of {@code λ}, so it
 *       writes a separate buffer.</li>
 *   <li><em>Copy back.</em> {@code λ = λNext}.</li>
 * </ol>
 * <p>Every graph is the size of one forward step plus its reduced delta: no Jacobian is formed and
 * nothing spans more than one step.</p>
 *
 * <h2>Boundary input</h2>
 * <p>{@link #runner(double, OperationProfile)} builds the runner that steps this adjoint over the
 * adjoint's own step counter and adds one boundary input to it. The <em>readout injection</em>,
 * due before adjoint steps {@code m = 0, k, 2k, ...} (exactly the forward times {@code T − m} that
 * are positive multiples of {@code k}), adds {@code h.delta(r, OUT, G_j)} to {@code λ} with
 * {@code j = (T − m)/k − 1}. Before step {@code m} the state holds {@code r_{T−m}}: the final state
 * before step 0, written by {@link #setup()}, and the row step {@code m − 1} restored
 * afterwards.</p>
 *
 * <h2>Contracts</h2>
 * <ul>
 *   <li><strong>Readout.</strong> {@code h} must be a function of the state alone: built over
 *       {@code cp(getState())} and values that never change during or between runs. It must not
 *       read the drive (before an injection the drive holds the row one step later than the one
 *       the forward paired with that readout) or a parameter (its readout contribution to the
 *       parameter gradient would be missing, because the injection accumulates into {@code λ}
 *       only). The constructor rejects a readout that reads the memory of the drive or of a
 *       target.</li>
 *   <li><strong>Parameters.</strong> The restore covers the state, not the parameters: every VJP
 *       reads {@code θ} at its current value. Running the sweep again after the parameters were
 *       updated pairs the old trajectory with the new parameters.</li>
 *   <li><strong>State after the sweep.</strong> After {@code run(T)} the accumulators hold
 *       {@code ∂L/∂θ_i}, {@link #getAdjointState()} holds {@code ∂L/∂r_0}, the drive gradient holds
 *       {@code ∂L/∂u_t} for every {@code t}, and the system's state holds {@code r_0} (its drive
 *       {@code u_0}). A caller that wants {@code r_T} back re-runs the forward.</li>
 * </ul>
 *
 * <h2>Lifecycle</h2>
 * <p>The setup, run by the runner before the first step of a sweep and again after a reset, puts
 * the system and the adjoint in the state a sweep starts from: it writes the recorded final state
 * {@code r_T} into the system's state, whatever happened to the (borrowed) system since the
 * forward, and zeroes {@code λ}, the accumulators and the drive gradient. The adjoint owns
 * {@code λ}, {@code λNext}, the accumulators and its step counter; {@link #destroy()} releases all
 * of them. It borrows the system, the
 * trajectory, drive and final-state buffers, the readout, the loss gradient, the drive gradient
 * and the targets, and releases none of them. A runner it builds belongs to the caller, who
 * destroys it before the adjoint.</p>
 *
 * @see DifferentiableTemporal
 * @see SimulationRunner#recordBeforeStep(Producer, int, int)
 *
 * @author Michael Murray
 */
public class TemporalAdjoint implements Temporal, Setup, Destroyable {
	/** The system whose step is differentiated. */
	private final DifferentiableTemporal system;

	/** The forward horizon {@code T}. */
	private final int steps;

	/** The readout interval {@code k}. */
	private final int readoutInterval;

	/** The trajectory, {@code T} rows of the state; row {@code t} is {@code r_t}. */
	private final PackedCollection trajectory;

	/** The drive recording, {@code T} rows of the drive; row {@code t} is {@code u_t}. */
	private final PackedCollection drives;

	/** The recorded final state {@code r_T}. */
	private final PackedCollection finalState;

	/** The readout {@code h}, a function of the state alone. */
	private final CollectionProducer readout;

	/** The gradient of the loss with respect to the recorded readouts, {@code (T/k, width)}. */
	private final PackedCollection lossGradient;

	/** The gradient with respect to the drive, {@code T} rows of the drive. */
	private final PackedCollection driveGradient;

	/** The producers the parameter gradients are taken with respect to. */
	private final List<Producer<PackedCollection>> targets;

	/** The step counter of the runners this adjoint builds, holding {@code m}; owned. */
	private final PackedCollection step;

	/** The adjoint state {@code λ}. */
	private final PackedCollection lambda;

	/** The next adjoint state written by the state VJP. */
	private final PackedCollection lambdaNext;

	/** One accumulator per target, in the order of {@link #targets}. */
	private final List<PackedCollection> accumulators;

	/**
	 * Creates the adjoint of a recorded forward run.
	 *
	 * @param system          the system whose step is differentiated
	 * @param steps           the forward horizon {@code T}; must be positive
	 * @param trajectory      {@code T} rows of the state, row {@code t} holding {@code r_t}
	 *                        (a before-step recording at interval 1)
	 * @param drives          {@code T} rows of the drive, row {@code t} holding {@code u_t}
	 * @param finalState      the final state {@code r_T}
	 * @param readout         the readout {@code h}, a function of the state alone
	 * @param readoutInterval the readout interval {@code k}; must be positive and divide
	 *                        {@code T}
	 * @param lossGradient    the gradient of the loss with respect to the readouts,
	 *                        {@code T/k} rows of the readout's size
	 * @param driveGradient   the buffer the drive gradient is written into, {@code T} rows of
	 *                        the drive
	 * @param targets         the producers to accumulate the parameter gradient for
	 * @throws IllegalArgumentException if a shape or interval is inconsistent, or the readout reads
	 *                                  the memory of the drive or of a target
	 */
	public TemporalAdjoint(DifferentiableTemporal system, int steps,
						   PackedCollection trajectory, PackedCollection drives,
						   PackedCollection finalState, CollectionProducer readout, int readoutInterval,
						   PackedCollection lossGradient, PackedCollection driveGradient,
						   List<Producer<PackedCollection>> targets) {
		int readouts = readoutCount(steps, readoutInterval);
		int stateSize = system.getState().getShape().getTotalSize();
		int driveSize = system.getDrive().getShape().getTotalSize();
		int width = shape(readout).getTotalSize();

		this.system = system;
		this.steps = steps;
		this.readoutInterval = readoutInterval;
		this.trajectory = Shape.requireShape("trajectory", trajectory, shape(steps, stateSize));
		this.drives = Shape.requireShape("drives", drives, shape(steps, driveSize));
		this.finalState = Shape.requireShape("finalState", finalState, shape(1, stateSize));
		this.readout = readout;
		this.lossGradient = Shape.requireShape("lossGradient", lossGradient, shape(readouts, width));
		this.driveGradient = Shape.requireShape("driveGradient", driveGradient, shape(steps, driveSize));
		this.targets = Collections.unmodifiableList(new ArrayList<>(targets));
		requireStateReadout();

		this.step = new PackedCollection(1);
		this.lambda = new PackedCollection(system.getState().getShape());
		this.lambdaNext = new PackedCollection(system.getState().getShape());

		List<PackedCollection> acc = new ArrayList<>();
		for (Producer<PackedCollection> target : this.targets) {
			acc.add(new PackedCollection(shape(target)));
		}

		this.accumulators = Collections.unmodifiableList(acc);
	}

	/**
	 * Returns the number of readouts a run of {@code steps} steps records at one every
	 * {@code readoutInterval} steps, rejecting a horizon and interval that do not fit each other.
	 *
	 * @param steps           the forward horizon {@code T}
	 * @param readoutInterval the readout interval {@code k}
	 * @return {@code T / k}
	 * @throws IllegalArgumentException if either is not positive, or {@code T} is not a multiple of
	 *                                  {@code k}
	 */
	public static int readoutCount(int steps, int readoutInterval) {
		if (steps <= 0) {
			throw new IllegalArgumentException("steps must be positive (" + steps + ")");
		} else if (readoutInterval <= 0) {
			throw new IllegalArgumentException("readoutInterval must be positive (" + readoutInterval + ")");
		} else if (steps % readoutInterval != 0) {
			throw new IllegalArgumentException("steps (" + steps
					+ ") must be a multiple of readoutInterval (" + readoutInterval + ")");
		}

		return steps / readoutInterval;
	}

	/**
	 * Throws if the readout reads the memory of the drive or of a target, whose contribution to
	 * the gradient through the readout the injection would silently omit.
	 */
	private void requireStateReadout() {
		MemoryRegionList reads = MemoryRegionList.providers(Process.asProcess(readout));

		if (reads.overlaps(MemoryRegionList.providers(Process.asProcess(cp(system.getDrive()))))) {
			throw new IllegalArgumentException("readout must be a function of the state alone, but reads the drive");
		}

		for (Producer<PackedCollection> target : targets) {
			if (reads.overlaps(MemoryRegionList.providers(Process.asProcess(target)))) {
				throw new IllegalArgumentException(
						"readout must be a function of the state alone, but reads a target");
			}
		}
	}

	/** Returns the system whose step is differentiated. */
	public DifferentiableTemporal getSystem() { return system; }

	/** Returns the forward horizon {@code T}. */
	public int getSteps() { return steps; }

	/** Returns the readout interval {@code k}. */
	public int getReadoutInterval() { return readoutInterval; }

	/** Returns the step counter, owned by this adjoint, of every runner it builds. */
	public PackedCollection getStep() { return step; }

	/**
	 * Returns the adjoint state {@code λ}. After a full sweep it holds {@code ∂L/∂r_0}.
	 *
	 * @return the adjoint state, owned by this adjoint
	 */
	public PackedCollection getAdjointState() { return lambda; }

	/** Returns the targets the parameter gradients are taken with respect to. */
	public List<Producer<PackedCollection>> getTargets() { return targets; }

	/**
	 * Returns the accumulators, one per target in the order of {@link #getTargets()}; after a
	 * full sweep accumulator {@code i} holds the gradient with respect to target {@code i}.
	 *
	 * @return the accumulators, owned by this adjoint
	 */
	public List<PackedCollection> getAccumulators() { return accumulators; }

	/** Returns the borrowed buffer the drive gradient is written into. */
	public PackedCollection getDriveGradient() { return driveGradient; }

	/**
	 * Returns the forward time {@code t = T − 1 − m} for the adjoint step the counter holds.
	 *
	 * @return a single-element producer of the forward time
	 */
	protected CollectionProducer forwardTime() {
		return c((double) (steps - 1)).subtract(cp(step));
	}

	/**
	 * Returns row {@code t} of {@code buffer}, a collection of {@code T} rows of {@code shape},
	 * gathered with an integer row offset.
	 *
	 * @param buffer the recording
	 * @param shape  the shape of one row
	 * @return a producer of the row
	 */
	protected CollectionProducer rowAtForwardTime(PackedCollection buffer, TraversalPolicy shape) {
		return rows(shape(1, shape.getTotalSize()), cp(buffer), forwardTime()).reshape(shape);
	}

	/**
	 * Returns the vector-Jacobian product of the step with respect to the state,
	 * {@code F.delta(r, OUT, λ)}: the producer the state VJP of each adjoint step assigns.
	 *
	 * @return a producer of the next adjoint state
	 */
	public CollectionProducer stateGradient() {
		return system.nextState().delta(cp(system.getState()), ReduceAxis.OUT, cp(lambda));
	}

	/**
	 * Prepares a sweep: writes the recorded final state {@code r_T} into the system's state, which
	 * the first readout injection reads, and zeroes {@code λ}, every accumulator and the drive
	 * gradient.
	 *
	 * @return the setup operations
	 */
	@Override
	public Supplier<Runnable> setup() {
		PackedCollection state = system.getState();
		OperationList setup = new OperationList("Temporal Adjoint Setup");
		setup.add(a("adjointRestoreFinalState", cp(state), cp(finalState).reshape(state.getShape())));
		setup.add(a("zeroAdjoint", cp(lambda), zeros(lambda.getShape())));
		for (PackedCollection acc : accumulators) {
			setup.add(a("zeroAccumulator", cp(acc), zeros(acc.getShape())));
		}
		setup.add(a("zeroDriveGradient", cp(driveGradient), zeros(driveGradient.getShape())));
		return setup;
	}

	/**
	 * Returns one adjoint step: the restore, the parameter and drive VJPs, the state VJP and the
	 * copy back, as separate operations.
	 *
	 * @return the operations of one adjoint step
	 */
	@Override
	public Supplier<Runnable> tick() {
		PackedCollection state = system.getState();
		PackedCollection drive = system.getDrive();
		CollectionProducer next = system.nextState();
		int driveSize = drive.getShape().getTotalSize();

		OperationList tick = new OperationList("Temporal Adjoint Step");
		tick.add(a("adjointRestoreState", cp(state), rowAtForwardTime(trajectory, state.getShape())));
		tick.add(a("adjointRestoreDrive", cp(drive), rowAtForwardTime(drives, drive.getShape())));

		for (int i = 0; i < targets.size(); i++) {
			PackedCollection acc = accumulators.get(i);
			tick.add(a("adjointAccumulate", cp(acc),
					cp(acc).add(next.delta(targets.get(i), ReduceAxis.OUT, cp(lambda)))));
		}

		CollectionProducer driveVjp = next.delta(cp(drive), ReduceAxis.OUT, cp(lambda))
				.reshape(shape(driveSize));
		tick.add(a("adjointDriveGradient", cp(driveGradient),
				new CollectionSlotUpdateComputation(driveGradient.getShape(), 1,
						steps * driveSize, driveSize, driveSize,
						cp(driveGradient), driveVjp, forwardTime())));

		tick.add(a("adjointStateGradient", cp(lambdaNext), stateGradient()));
		tick.add(a("adjointCopyBack", cp(lambda), cp(lambdaNext)));
		return tick;
	}

	/**
	 * Returns the readout injection: {@code λ += h.delta(r, OUT, G_j)} with
	 * {@code j = (T − m)/k − 1}, read from the loss gradient with an integer row offset.
	 *
	 * @return the injection operation
	 */
	public Supplier<Runnable> readoutInjection() {
		TraversalPolicy readoutShape = shape(readout);
		CollectionProducer row = c((double) steps).subtract(cp(step))
				.divide(readoutInterval).subtract(1.0);
		CollectionProducer gradient = rows(shape(1, readoutShape.getTotalSize()), cp(lossGradient), row)
				.reshape(readoutShape);
		return a("adjointReadoutInjection", cp(lambda),
				cp(lambda).add(readout.delta(cp(system.getState()), ReduceAxis.OUT, gradient)));
	}

	/**
	 * Builds the runner that steps this adjoint: a {@link SimulationRunner} over this adjoint and
	 * its step counter, with the readout injection (interval {@code k}) as a boundary input. The
	 * runner borrows the counter; the caller owns the runner and destroys it before this adjoint.
	 *
	 * @param dt      the duration of one step, the forward's time step
	 * @param profile the profile the runner compiles with, or {@code null} for none
	 * @return a new runner whose {@code run(T)} performs the full backward sweep
	 */
	public SimulationRunner runner(double dt, OperationProfile profile) {
		SimulationRunner runner = new SimulationRunner(this, dt, step, profile);
		runner.addInput(readoutInterval, readoutInjection());
		return runner;
	}

	/**
	 * Releases {@code λ}, {@code λNext}, the accumulators and the step counter; nothing borrowed
	 * is released.
	 */
	@Override
	public void destroy() {
		List<Runnable> releases = new ArrayList<>();
		releases.add(lambda::destroy);
		releases.add(lambdaNext::destroy);
		releases.add(step::destroy);
		accumulators.forEach(acc -> releases.add(acc::destroy));
		Try.runAll(releases);
	}
}
