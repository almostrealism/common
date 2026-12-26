# Backpropagation Through Time for `Temporal` Systems

How the platform trains a recurrent system that a `SimulationRunner` steps: the step is exposed as
a producer (`DifferentiableTemporal`), the forward trajectory is recorded on the device, and the
backward sweep is itself a dynamical system (`TemporalAdjoint`) that a second `SimulationRunner`
steps. `TrajectoryModel` packages both passes behind the interface `ModelOptimizer` drives
(`TrainableModel`), so a recurrent system trains exactly as a layer model does.

Every graph involved is the size of **one** step. Nothing unrolls the recurrence into one
expression (which grows exponentially, see [Per-Pixel Kernel Rendering](per-pixel-rendering.md)),
and nothing forms a Jacobian.

---

## 1. The mathematics

Forward, for `t = 0 … T−1`, with state `r`, drive `u` and parameters `θ`:

```
r_{t+1} = F(r_t, u_t, θ)          y_j = h(r_{(j+1)k})   (a readout every k steps, T % k == 0)
```

The loss `L = ℓ(y, target)` is computed by `ModelOptimizer`'s `LossProvider`, whose gradient
`G = ∂L/∂y` has the shape of the recorded readout. The adjoint `a_t = ∂L/∂r_t` runs backward:

```
a_T     = ∂L/∂r_T                                            (readout injection at t = T)
for t = T−1 … 0:
  ∂L/∂θ  += F.delta(θ, OUT, a_{t+1})       evaluated at (r_t, u_t)
  ∂L/∂u_t = F.delta(u, OUT, a_{t+1})
  a_t     = F.delta(r, OUT, a_{t+1}) + [t % k == 0, t > 0] · h.delta(r, OUT, G_{t/k − 1})
```

`a_0` is the gradient with respect to the initial state. Every term is an `OUT`-reduced delta of a
one-step producer (see [Automatic Differentiation](automatic-differentiation.md)).

---

## 2. The pieces

| Piece | Module | Role |
|---|---|---|
| `DifferentiableTemporal` | `compute/time` | A `Temporal` exposing `getState()`, `getDrive()`, `nextState()` (the producer `F`) and `getParameters()` (named, insertion-ordered, unmodifiable). Its javadoc states the tick and state-completeness contracts |
| `SimulationRunner.recordBeforeStep` | `compute/time` | A recording that samples *before* the step, after the due listeners and inputs, so row `t` at interval 1 is `r_t` (row 0 the initial condition). It has its own capacity projection, the multiples of the interval in `[from, from + steps)` |
| `TemporalAdjoint` | `compute/time` | The backward sweep as a `Temporal`, `Setup` and `Destroyable`, stepped by its own `SimulationRunner` |
| `TrainableModel` | `domain/graph` | The four members `ModelOptimizer` uses; `CompiledModel` and `TrajectoryModel` implement it |
| `TrajectoryModel` | `domain/graph` | Forward runner, recordings, adjoint runner and parameter updates behind `TrainableModel` and `Learning` |
| `ParameterUpdate.isFrozen(update, data)` | `domain/graph` | Whether a parameter's memory is frozen: always for read-only memory, whatever the update answers, and otherwise when the update is not `isAppliedTo` it (`disabled()`, or data an update is `excluding`). A frozen parameter gets no accumulator and no VJP |
| `RatePopulation` | `domain/graph` | The first `DifferentiableTemporal`: gain, bias and time constant are device-read collections |

---

## 3. Who owns which loop

| Loop | Owner |
|---|---|
| Epochs × samples, validation, early stopping | `ModelOptimizer.optimize(epochs)`, unchanged |
| Forward steps `t = 0 … T−1` | The forward `SimulationRunner.submit(T, …)` inside `TrajectoryModel.submitForward` |
| Adjoint steps `m = 0 … T−1` | The adjoint `SimulationRunner.submit(T, …)` inside `TrajectoryModel.submitBackward` |

`TrajectoryModel`, `TemporalAdjoint` and the system contain no loop over epochs, samples or steps.
A user trains a population as any other model:

```java
RatePopulation population = new RatePopulation(weights, rowScale, gain, bias, tau, dt, rMax);
TrajectoryModel model = new TrajectoryModel(population, dt, T, cp(population.getState()), k);
model.setParameterUpdate("gain", new AdamOptimizer(0.05, 0.9, 0.999));
model.setParameterUpdate("bias", new AdamOptimizer(0.05, 0.9, 0.999));

// each sample: input = drive sequence (T, n), argument 0 = initial state
Dataset<PackedCollection> data = Dataset.of(List.of(
        ValueTarget.<PackedCollection>of(drive, targetReadout).withArguments(initialState)));
new ModelOptimizer(model, () -> data).optimize(epochs);
```

`TrajectoryModelTrainingTest` (`engine/utils`) is this example, fitting a student population's gain
and bias to a teacher's readouts.

---

## 4. The forward pass

`submitForward(dependsOn, drive, initialState?)` chains every operation of the pass on the one
before it and returns the last completion without waiting for it: it copies the caller's drive
sequence and initial state (zeros when none is given) into owned buffers through
`CollectionContainer`s bound as the pass is issued, resets the forward runner
(`SimulationRunner.reset(dependsOn)`) and issues `T` steps (`SimulationRunner.submit`). The forward
runner has:

- a boundary input at interval `T` writing the initial state, due only before step 0, so it runs
  *after* the system's `Lifecycle.reset()` and `Setup.setup()` (either may clear the state);
- a boundary input at interval 1 writing row `t` of the drive sequence into `getDrive()` (an
  integer row gather, `CollectionFeatures.rows`);
- a before-step recording of the state (the trajectory) at interval 1;
- an after-step recording of the state at interval `T`, capacity 1 (the final state `r_T`);
- an after-step recording of the readout `h` at interval `k`: the model output, `(T/k, width)`.

The drive is not recorded: step `t` reads the row the interval-1 input wrote, so the owned drive
sequence already holds what every step read. The backward pass reads only the recordings and the
model's own copies of the drive sequence and loss gradient, never the caller's collections, so a
caller may bind another drive and initial state for the next pass as soon as a call returns. The
contents of the collections given to a pass must not change until its completion has fired.

---

## 5. The adjoint step

Adjoint step `m` handles forward time `t = T − 1 − m` (from the adjoint runner's device counter).
It is four kinds of operation, each a global synchronization per the step contract:

1. **Restore**: row `t` of the trajectory into the state, row `t` of the drive sequence into the
   drive.
2. **Parameter and drive VJPs**: each trained parameter's accumulator gains
   `F.delta(θ, OUT, λ)`; row `t` of the drive gradient is written by
   `CollectionFeatures.withRow`, the row write that pairs with the `rows` gather.
3. **State VJP**: `λNext = F.delta(r, OUT, λ)`, a coupled read of `λ` (through `Wᵀ`), so into a
   separate buffer.
4. **Copy back**: `λ = λNext`.

The adjoint builds its own runner, `TemporalAdjoint.runner(dt, profile)`, over a step counter
the adjoint owns. Its setup, which the runner runs before the first step and again after every
reset, zeroes `λ`, the accumulators and the drive gradient, sets a readout row counter to `T/k − 1`
and writes the recorded `r_T` into the state, so the first injection reads it whatever happened to
the borrowed system since the forward. The runner has one boundary input, the **readout
injection** at interval `k`, which adds `h.delta(r, OUT, G_j)` to `λ` with `j = (T − m)/k − 1`. It
is due before adjoint steps `0, k, 2k, ...`, which are exactly the forward times that are positive
multiples of `k`, so successive injections read rows `T/k − 1, ..., 0` in turn. The row is gathered
directly from the loss gradient at the counter, which each injection then decrements, as a
recording advances its sample index; no division of the step counter is involved, so the row is
exact whatever rounding the backend applies.

After `run(T)` the accumulators hold `∂L/∂θ`, `λ` holds `∂L/∂r_0`, the drive gradient holds
`∂L/∂u_t` for every `t`, and the state holds `r_0`. The model then copies `λ` out and applies the
compiled update list, `update.apply(name, p(θ), p(accumulator))` for each trained parameter.

### Contracts

- **Readout.** `h` must be a function of the state alone. Before an injection the drive holds the
  row one step later than the one the forward paired with that readout, and a parameter read by
  `h` would get no readout contribution to its gradient, so `TemporalAdjoint` rejects a readout
  that reads the memory of the drive or of a target, or whose memory cannot be found by walking
  its process tree (a producer that closes over a collection, for example).
- **Parameters at the time of the sweep.** The setup of a sweep restores `r_T`, not `θ`. A
  second backward after one forward reproduces the first's gradients only if the first's updates
  left `θ` unchanged, as for a repeated `CompiledModel` backward. `ModelOptimizer` issues one
  backward per forward.
- **Trainable set fixed at the first backward.** `SimulationRunner` builds its step in its
  constructor, so the adjoint (one VJP per trained parameter) is built on the first
  `submitBackward`. A `setParameterUpdate` call after that throws `IllegalStateException`.
- **`dt`.** `TrajectoryModel` takes the runners' `dt` from the caller. It only scales the runners'
  simulated time, which no pass reads, so it is not checked against the system's own time step.

---

## 6. `RatePopulation` as a differentiable system

```
r' = d ⊙ r + (1 − d) ⊙ f(g ⊙ s ⊙ (W r) + b + input),     d = exp(−dt / τ)
```

`g` and `τ` hold one value or one per unit, `b` one per unit, all read from device memory. A
one-value `g` or `τ` is broadcast by the product or quotient that reads it, so its gradient is the
sum over units and has shape `(1)`. `getParameters()` returns `"weights"`, `"gain"`, `"bias"`. A raw
time constant is never a parameter, because an arbitrary update could drive it to zero or below
(`τ ≤ 0` breaks the bound on the rates or makes the decay's gradient not finite); its gradient is
still available from `TemporalAdjoint` with `cp(τ)` as an explicit target. A trainable time
constant is log-parameterized: `RatePopulation.withLogTimeConstant(...)` takes `ρ = log τ`, forms
`τ = exp(ρ)` in the graph, and adds `"logTimeConstant"` as a fourth parameter, so `τ > 0` for any
update. The scalar constructor
allocates one-value gain and time constant and a zero bias, which the step reads as it reads
borrowed ones; `getParameters()` returns the collections themselves, and `getTimeConstant()` the
time constant, which `getParameters()` omits unless it is log-parameterized.

The adjoint step of this system, with the gain, bias, time constant and row scale as targets, forms
no computation larger than the forward step's largest (`TemporalAdjointTest.stepFormsNoJacobian`);
only the gradient of `W` has `n × n` values, by nature. The rectifier in it is `max(x, 0)`, and the
element-wise maximum and minimum (`CollectionExtremumComputation`) declare their element-wise
partial, one for the operand that is selected and zero for the other, so no diagonal `n × n`
Jacobian is contracted.

---

## 7. Measured cost

Measured by `CellTypeTrajectoryTest.forwardBackwardTiming` (`studio/bioscience`) on a Mac Studio
(Apple silicon): the committed 250-type MaleCNS sugar circuit, `T = 200`, the full state as the
readout every 10 steps, gain and bias trainable, each figure the mean of three passes after one
warm-up pass (which includes compilation). The test saves the operation profile of the run as
`cellTypeTrajectory` in the module's results directory, for `ar-profile-analyzer`.

| Backend | First pass (compile) | Forward | Backward | Backward / forward | Per adjoint step |
|---|---|---|---|---|---|
| JNI, FP64 | 4.9 s | 112 ms | 719 ms | 6.4 | 3.6 ms |
| JNI, FP32 | 4.5 s | 686 ms | 1,930 ms | 2.8 | 9.7 ms |
| Metal, FP32 | 3.7 s | 501 ms | 1,669 ms | 3.3 | 8.3 ms |

The design projected the adjoint step at 2–3× the forward step; the measured ratio is 2.8–3.3 on
FP32 and 6.4 on FP64. At this size every step is dominated by dispatch and by the recordings, not
by arithmetic: a `Recording` write rewrites its whole `(capacity, width)` buffer (the slot update
keeps every other row), so the forward's interval-1 recording costs `O(T · n)` per step, and the
largest single operations in the profile are such writes. The figures were measured when the
forward also recorded the drive at interval 1, a write it no longer makes. The same test asserts that
every captured gradient is finite and not all zero.

With the gain and time constant read from memory, the scalar-constructor population still reaches
the rates of the constant-folded program it replaced
(`CellTypeTrajectoryTest.scalarRatesMatchConstantProgram`): to 2.8e-15 relative at FP64, and
within 1.3e-4 at FP32 (on Metal and JNI alike), the size of the FP32 error each program has
against the FP64 rates.

---

## 8. Known limits

- **Checkpointing is not implemented.** Memory is `T × n` for the trajectory plus `T × n_in` for
  the owned drive sequence and the same again for the drive gradient. At the connectome scale of
  11,751 types and `T = 200` the trajectory is 2.35 M values.
- **One state collection.** A system with several state vectors packs them into one.
- **No trainable readout.** See the readout contract.
- **Spiking systems** have no surrogate gradient and do not implement `DifferentiableTemporal`.
- **Passes share the model's buffers.** Passes on one model must be ordered by their `dependsOn`.
- **FP32 finite differences.** The tests compare against central differences with
  `ε, rtol, atol = 1e-6, 1e-5, 1e-9` at FP64 and `1e-2, 2e-2, 1e-5` at FP32; their fixtures keep
  every value of order one so an FP32 forward pass's rounding stays below the FP32 row. No
  perturbation crosses the rectifier's kink: every pre-activation stays well above it, or, for the
  silent units of `TemporalAdjointTest.populationSilentUnits`, well below it.

---

## Related files

| Path | What it holds |
|---|---|
| `compute/time/src/main/java/org/almostrealism/time/DifferentiableTemporal.java` | The interface and its contracts |
| `compute/time/src/main/java/org/almostrealism/time/TemporalAdjoint.java` | The adjoint sweep |
| `compute/time/src/main/java/org/almostrealism/time/SimulationRunner.java` | `recordBeforeStep`, `BeforeStepRecording` |
| `domain/graph/src/main/java/org/almostrealism/model/TrainableModel.java` | What `ModelOptimizer` drives |
| `domain/graph/src/main/java/org/almostrealism/model/TrajectoryModel.java` | The trajectory model |
| `domain/graph/src/main/java/org/almostrealism/graph/RatePopulation.java` | The differentiable rate population |
| `compute/algebra/src/main/java/org/almostrealism/collect/computations/CollectionExtremumComputation.java` | The element-wise maximum and minimum, and so the rectifier, with their element-wise partials |
| `engine/utils/src/test/java/org/almostrealism/time/test/TemporalAdjointTest.java` | The adjoint against finite differences and a closed form |
| `engine/utils/src/test/java/org/almostrealism/time/test/TrajectoryModelTest.java` | The finite-difference harness and the model's contracts |
| `engine/utils/src/test/java/org/almostrealism/time/test/TrajectoryModelTrainingTest.java` | Training through `ModelOptimizer` |
| `studio/bioscience/src/test/java/org/almostrealism/bioscience/connectome/test/CellTypeTrajectoryTest.java` | The 250-type timing and profile |

## See also

- [Automatic Differentiation](automatic-differentiation.md): the `delta` contract every VJP uses
- [Simulation Loop Examples](simulation-loop-examples.md): the loop owner, recordings and the step contract
- [Training Loop Examples](training-loop-examples.md): `ModelOptimizer` patterns
- [Simulating a Spiking Neural Population](neural-population-simulation.md): `RatePopulation` and the spiking populations
