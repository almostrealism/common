---
status: completed
created: 2026-12-15
closed: 2026-12-22
tracker: [81a70f1b-bc22-4670-b2d1-56de78108208, 27b10238-1dc4-4a45-a6c9-164d8e66fd1e]
---

# Backpropagation Through Time for `Temporal` Systems

**Tracker task:** `81a70f1b`, "Plan: backpropagation through time for Temporal systems (adjoint
stepping under ModelOptimizer and SimulationRunner)". This plan is step S6 of
[`PLAN-20261214-connectome-next-phase.md`](PLAN-20261214-connectome-next-phase.md) (now on
`master`). It answers that
plan's Q3 (BPTT placement) and proposes an answer to its Q11 (trainable rate-model parameters).
**Implementation task:** `27b10238` (S7). It waits for the owner to approve this plan, and
section 9 proposes splitting it into one-job steps.

This is a planning document. It changes no code. Every claim about current behaviour below was
checked against the source on the branch this plan was written on. The class and method names
proposed for new code are proposals; the owner may rename them (Q-B).

---

## 1. The problem

The platform can step a recurrent `Temporal` system forward (`SimulationRunner`) and can
differentiate one computation graph (`CollectionProducer.delta`). Nothing runs a recurrent system
*backward* over a stored trajectory. That is the one capability missing between the
differentiable cell-type `RatePopulation` and training anything (its own parameters, a decoder
or an implant) through the simulated brain.

Three facts constrain the design.

1. **Unrolling dependent steps into one graph does not compile.** The rule comes from
   `docs/internals/per-pixel-rendering.md`, section 4. A recurrence written as one producer
   expression nests each step inside the next, and because each step reads the previous state
   more than once, the expression grows exponentially. Four unrolled ray-march steps took 7.8 s
   to compile, and eight did not finish in 10 minutes. A BPTT graph built by calling `delta` on
   a `T`-step unrolled forward would inherit that growth twice over. **Every graph in this design
   is the size of one step.**
2. **A fused in-kernel loop is wrong for a coupled step.** `SimulationRunner` always builds its
   `TemporalRunner` with `iter = 1`, because an in-kernel `Loop` has no global barrier between
   iterations and `RatePopulation`'s step reads every unit through `W r`. The adjoint step reads
   `Wᵀ λ`, which is coupled in the same way. So it too must be a host loop of single steps, and
   per the simulation-loop rule only `SimulationRunner` writes that loop.
3. **Two loop-ownership rules apply.** `ModelOptimizer` owns training loops: no
   `for (int epoch ...)` outside it, and no caller calls `forward`/`backward` itself.
   `SimulationRunner` owns simulation loops: no `for (long step ...)` around a compiled step
   outside it. A BPTT trainer has an outer loop (epochs × samples), a forward stepping loop and
   a backward stepping loop. This design assigns each of them to its owner and adds no fourth
   loop anywhere (section 5).

---

## 2. What exists today

| Piece | Where | Relevant behaviour |
|---|---|---|
| `Temporal` | `compute/time`, `org.almostrealism.time` | `tick()` returns one step as a `Supplier<Runnable>`. Nothing exposes the next-state *producer* |
| `SimulationRunner` | `compute/time` | Owns the step loop. Supports a caller-supplied device step counter (`SimulationRunner(system, dt, step)`), boundary inputs (`addInput(interval, op)`, dispatched *before* steps `0, k, 2k, ...`), host boundary listeners (`addBoundaryListener`, also before the step, ahead of inputs), and `record(producer, interval, capacity)`. A recording samples *after* steps `k, 2k, ...`, so the initial state is never recorded. `reset()` keeps compiled operations; `run(steps)` chains submissions and waits once at the end |
| `Recording` | nested in `SimulationRunner` | Device buffer `(capacity, width)` written by `CollectionSlotUpdateComputation`, with a device sample index and integer row addressing (exact past 2²⁴ elements) |
| `RatePopulation` | `domain/graph`, `org.almostrealism.graph` | `r' = decay·r + (1−decay)·f(gain · s ⊙ (W r) + input)`, `f(x) = rMax·tanh(max(x,0)/rMax)`. `weights` and `rowScale` are borrowed and read from device memory. `input`, `rates` and `next` are owned. **`gain` and `decay` are `final double` fields compiled into the kernel as constants. There is no bias.** `tick()` is two operations: the update into `next`, then the copy back |
| `CollectionProducer.delta(target, ReduceAxis.OUT, g)` | `compute/algebra` | Vector-Jacobian product `gᵀ J`, shaped like the target, formed without materializing `J`. `matmul`, `tanh`, `rectify` and the element-wise operations have reduced rules (`docs/internals/automatic-differentiation.md`). Targets are matched by `Producer.refersTo` (match roots) |
| `DefaultGradientPropagation` | `domain/graph`, `org.almostrealism.layers` | The existing per-layer pattern: input and weight gradients are `function.delta(x, OUT, gradient)`, and each weight's `ParameterUpdate` applies its gradient in the same compiled backward |
| `ParameterUpdate`, `Learning` | `domain/graph`, `org.almostrealism.layers` | `apply(name, weights, gradient) → Supplier<Runnable>`; `scaled(lr)`, `disabled()`. `AdamOptimizer` (`engine/optimize`) implements it |
| `CompiledModel` | `domain/graph`, `org.almostrealism.model` | Concrete class with protected constructors. **`ModelOptimizer` uses exactly four of its members:** `getOutputShape()`, `getOutput()`, `submitForward(dependsOn, input, args...)` and `submitBackward(dependsOn, gradient)` |
| `ModelOptimizer` | `engine/optimize` | Per sample: `submitForward`, then the loss gradient into a device collection, then the loss terms, a host wait for the scalar loss, then `submitBackward(gradient)`. Epochs, validation, patience and early stopping are all here |
| `Submittable.of(Runnable)` | `base/code`, `io.almostrealism.concurrent` | A plain `Runnable` becomes a host submission: it waits for its dependency, runs synchronously and returns `null` |

Module dependencies, from the `pom.xml` files: `ar-optimize` → `ar-graph` → `ar-heredity` →
`ar-time` → `ar-geometry` → `ar-algebra`. `ar-time` therefore sees `CollectionProducer.delta`,
`ar-graph` sees `SimulationRunner`, and `ar-optimize` sees both. Nothing below `ar-graph` sees
`ParameterUpdate` or `CompiledModel`.

---

## 3. The mathematics, fixed once

Forward, for `t = 0 … T−1`:

```
r_{t+1} = F(r_t, u_t, θ)
```

Here `r` is the state, `u_t` the drive at step `t` and `θ` the parameters (collections read by
the step). A readout `y_j = h(r_{(j+1)k})` is recorded every `k` steps, giving `T/k` samples.
`T` must be a multiple of `k`: otherwise the after-step recording holds `floor(T/k)` samples,
`r_T` is not a readout, and the injection row of 4.3 is undefined. A partial tail is not given a
meaning; `TrajectoryModel`'s constructor rejects non-positive `T` or `k` and then `T % k != 0`
(4.5). The loss is
`L = ℓ(y, target)`, which `ModelOptimizer`'s `LossProvider` computes. Its gradient `G = ∂L/∂y` has the shape of the recorded readout.

Adjoint, with `a_t = ∂L/∂r_t`:

```
a_T     = ∂L/∂r_T                                   (readout injection at t = T)
for t = T−1 … 0:
  ∂L/∂θ += (∂F/∂θ |_{r_t,u_t})ᵀ a_{t+1}             = delta(F, θ,   OUT, a_{t+1})
  ∂L/∂u_t = (∂F/∂u |_{r_t,u_t})ᵀ a_{t+1}             = delta(F, u,   OUT, a_{t+1})
  a_t     = (∂F/∂r |_{r_t,u_t})ᵀ a_{t+1}             = delta(F, r,   OUT, a_{t+1})
            + [t % k == 0, t > 0] · delta(h, r, OUT, G_{t/k − 1}) |_{r_t}
```

`a_0` is the gradient with respect to the initial state. This is the recurrence that the task
writes as `λ_{t−1} = (∂r_t/∂r_{t−1})ᵀ λ_t + ∂L/∂r_{t−1}`, indexed from the state each step
reads. Every term is an `OUT`-reduced delta of a *one-step* producer, evaluated at a restored
`(r_t, u_t)`. None of them forms a Jacobian, and none spans more than one step.

---

## 4. Design

### 4.1 Exposing the step as a producer: `DifferentiableTemporal`

`delta` needs the next-state *producer* `F`, but `Temporal.tick()` returns only the compiled
assignments. Add a small interface to `compute/time` (`org.almostrealism.time`):

```java
public interface DifferentiableTemporal extends Temporal {
    /** The state the step reads and replaces, e.g. RatePopulation's rates. */
    PackedCollection getState();

    /** The external drive the step reads (written by the caller or a boundary input). */
    PackedCollection getDrive();

    /** The producer of the next state, built over cp(getState()), cp(getDrive()) and the
        parameters. It is the same producer tick() assigns into the next-state buffer. */
    CollectionProducer nextState();

    /** The device-read collections the step depends on and a trainer may update, keyed by a
        name that is stable for the system and unique within it, in a fixed iteration order. */
    Map<String, PackedCollection> getParameters();
}
```

The parameter names are what a trainer addresses parameters by (4.4) and what each
`ParameterUpdate.apply(name, weights, gradient)` receives, so they are part of the contract and
not merely labels. `RatePopulation`'s are listed in section 7.

The iteration order is part of the contract too, but only for reproducibility. It is the order
in which `TrajectoryModel` builds its update slots (4.4), the adjoint's accumulators and VJP
operations, and the compiled update list. No result depends on it, because every update reads a
finished accumulator (4.4). An implementation returns an unmodifiable, insertion-ordered map
built once, so repeated calls return the same names in the same order and a caller cannot add
or remove entries. The map's values are the collections themselves, not copies, because a
trainer updates them in place.

The contract is that `tick()` must be exactly "assign `nextState()` to a next buffer, then copy
it back". `RatePopulation` already has this shape, so it builds its tick from `nextState()`
rather than inlining the expression. The interface does not supply a default `tick()`, because
the next-state buffer and the operation names belong to the system.

**State completeness.** The rest of the design restores a system from what it recorded: every
sample starts from an initial state written into `getState()` (4.5), the adjoint restores
`(r_t, u_t)` into `getState()` and `getDrive()` (4.3), and a checkpoint replay restores a
segment start into `getState()` after `reset()` and setup have run (4.7). That is correct only
if `getState()` and `getDrive()` are *everything* the step reads that changes from step to step.
The interface therefore states, in its javadoc, that:

- `nextState()` depends only on `getState()`, `getDrive()`, the collections of
  `getParameters()` and values that never change during or between runs (for example
  `RatePopulation`'s borrowed row scale and coupling matrix when they are not trained). There is
  no hidden recurrent state: no step counter of the system's own, no random state, and no
  buffer other than `getState()` whose value carries from one step into the next.
- A **scratch buffer** is allowed: a collection the tick writes in full before it reads it,
  within the same tick, so that no step reads a value an earlier step left there. The
  next-state buffer of the tick contract below is the case this permits: `RatePopulation`'s
  `rateUpdate` assigns every element of `next`, and only the following `rateCopyBack` reads it.
  `nextState()` itself must not read a scratch buffer, and nothing records or restores one,
  because its contents before a tick never affect that tick's result. A buffer that a step
  reads before writing, or writes only in part, is recurrent state and must be packed into
  `getState()`.
- If the system is a `Setup` or a `Lifecycle`, its `setup()` and `reset()` may write
  `getState()` (which the boundary inputs of 4.5 and 4.7 then overwrite) but must not change
  `getDrive()`'s meaning, the parameters or anything else `nextState()` reads. A trainer's
  updates would otherwise be undone between samples, or a replay would start from a state that
  was never recorded.

This is a documented contract, not a runtime check. A system that needs more recurrent state
packs it into `getState()` (the next paragraph), which then makes it recorded and restored like
the rest. Step 5 tests the contract through `TrajectoryModel` with a small test system that is a
`Setup` and a `Lifecycle` whose setup and reset overwrite `getState()` with a nonzero constant:
its readouts and gradients must equal those of the same system without the hooks. Step 7 repeats
that test under checkpoint replay.

One state collection is deliberate (Q-F). A system with several state vectors (membrane plus
conductance) packs them into one collection, or the interface is widened when such a system
first needs gradients. Spiking systems are out of scope in any case (section 10).

### 4.2 Storing the trajectory: a before-step `SimulationRunner` recording

The adjoint step at time `t` needs `r_t`, the state the forward step *read*. Today's
`Recording` samples after steps `k, 2k, ...`, so `r_0` is never stored, and the stored rows are
offset by one from what the adjoint wants. Add a sampling phase to recordings:

- `SimulationRunner.record(selected, interval, capacity)` keeps its meaning (after the step).
- A new `SimulationRunner.recordBeforeStep(selected, interval, capacity)` (name open, Q-E)
  samples before the step. Row `j` then holds the state entering step `j·interval`, and with
  `interval = 1` row `t` is `r_t`. The buffer, slot update, sample index and integer row
  addressing are those of the existing `Recording`. The scheduling point, the `isDue` rule
  (`step % interval == 0` evaluated on the step about to run, as for inputs) and the capacity
  projection differ.
- **Capacity projection.** `Recording.checkCapacity(from, steps)` today projects
  `sampleCount + (from + steps) / interval − from / interval`, which counts the multiples of
  `interval` in `(from, from + steps]`, the after-step boundaries. A before-step recording
  samples at the multiples in `[from, from + steps)`, so its projection is
  `sampleCount + ceil((from + steps) / interval) − ceil(from / interval)`. Reusing the after-step
  rule is wrong on a resumed run: at `from = 1, steps = 1, interval = 2` it predicts a sample
  (step 2) that a before-step recording does not take, and at `from = 2, steps = 1` it predicts
  none while step 2 is sampled, so a run could write past capacity. The phase therefore owns
  its own projection (an overridden `checkCapacity`, or a phase-dependent count of due
  indices), and both rules agree whenever `from` and `steps` are multiples of `interval`.
- **Ordering contract.** `run` today submits, per step: due listeners, due inputs, the compiled
  step, due (after-step) recordings. A before-step recording is submitted **after the due
  listeners and inputs and immediately before the compiled step**, so it captures any state a
  boundary input wrote at that step (for example the initial-state input of 4.5 or the replay
  restore of 4.7). Recording before the inputs would store a row that is not the state the step
  read. The "Order of one step" list in `SimulationRunner`'s class javadoc gains this item, and
  step 1's acceptance test covers it with an input that writes the recorded state.

The trajectory is therefore a `SimulationRunner` recording, owned and released by the runner,
written on the device and never read by the host. Memory is `T × n` values without
checkpointing, plus the `n`-value final-state recording of 4.3. For the 11,751-type matrix at
`T = 200` the trajectory is 2.35 M values (9.4 MB in FP32), and the final state adds 11,751.
The drive recording of 4.5 adds `T × n_in` values, which is at most the same again when the drive
is per unit, and the owned drive-sequence buffer of 4.5 adds another `T × n_in`.

### 4.3 The adjoint as a `Temporal` stepped by its own `SimulationRunner`

The key decision is that **the backward sweep is itself a dynamical system**, with state
`λ = a_{t+1}`, and a `SimulationRunner` steps it. A new class in `compute/time`,
`TemporalAdjoint implements Temporal, Setup, Destroyable` (name open, Q-B), is built from a
`DifferentiableTemporal`, the trajectory, drive and final-state recordings, the readout `h`, the
loss-gradient
buffer `G` (in `TrajectoryModel` an owned buffer the model fills on each backward, never the
caller's collection; see 4.5), and a list of `(target producer, accumulator collection)` pairs.
It also takes
the device step counter of the runner that will step it, through the existing caller-supplied
counter constructor of `SimulationRunner`. Its adjoint step counter `m` maps to forward time
`t = T − 1 − m`. (Throughout this plan `k` is only the readout interval and `m` only the adjoint
step index; the two are never the same quantity.) It owns `λ`, `λNext` and the accumulators, and
borrows everything it is built from; the ownership table at the end of 4.5 is the full split.

**Setup** (run by the runner before the first step, and again after `reset()`): zero `λ`, every
accumulator and the drive-gradient buffer.

**Tick**, one adjoint step, as separate top-level operations. Each boundary is a global
synchronization, per the step contract:

1. *Restore.* `a(cp(state), row t of the trajectory)` and `a(cp(drive), row t of the drive
   recording)`. The drive recording is the forward runner's own record of the drive each step
   read (4.5), not the caller's drive sequence. Both rows are gathers keyed on the device
   counter (`t = T−1−m`), formed as in
   `docs/internals/dynamic-indexing.md` ("Gather"), with the row offset formed on integers as
   `Recording` does.
2. *Parameter and drive VJPs.* For each trainable target `θ_i`:
   `a(cp(acc_i), cp(acc_i).add(F.delta(θ_i, OUT, cp(λ))))`. The drive gradient row `t` is
   written into a `(T, n_in)` buffer with a `CollectionSlotUpdateComputation` (as `Recording`
   does). Every operation here reads `λ` and the restored state, and writes neither.
3. *State VJP.* `a(cp(λNext), F.delta(cp(state), OUT, cp(λ)))`. This is a coupled read of `λ`
   through `Wᵀ`, so it writes a separate buffer.
4. *Copy back.* `a(cp(λ), cp(λNext))`.

**Readout injection** is a *boundary input* of the adjoint runner at the readout interval `k`:
`a(cp(λ), cp(λ).add(h.delta(cp(state), OUT, row of G)))`. It is element-local in `λ`. Before
adjoint step `m` the state collection holds `r_{T−m}`: before step 0 it holds the forward
run's final state `r_T`, written there by the final-state restore below, and afterwards it holds
whatever step `m−1` restored. The input is
due before adjoint steps `m = 0, k, 2k, ...`, which are exactly the times `T − m` that are
positive multiples of `k` (given `T % k == 0`). So the injection lands at every readout sample,
including `a_T`, and correctly never at `t = 0`. The sample row is `(T − m)/k − 1`, from the
device counter.

**Final-state restore.** The injection at `m = 0` must read `r_T`, but nothing about the
adjoint's own state guarantees it: the sweep ends with the state collection at `r_0` (below),
and the system is borrowed (4.5), so any other runner over it may have moved it since the
forward. Relying on "the forward ran last" would make a second backward after one forward wrong,
which `CompiledModel` permits (its backward reads the inputs its forward recorded). The forward
therefore also records the final state, as an after-step recording of `cp(getState())` at
interval `T` with capacity 1 (its one sample, after step `T`, is `r_T`), and the adjoint runner
gets a boundary input at interval `T`, registered *before* the readout injection, that writes
that row into the state collection. It is due only before adjoint step 0, and `run` dispatches
due inputs in registration order, so the injection at `m = 0` reads `r_T` whatever happened to
the system in between. It costs `n` values. Under checkpointing (4.7) the first replay already
leaves `r_T` in the state before the inputs run, so the restore writes the same value again;
it is kept so that both paths share one adjoint.

The restore covers the state only, not the parameters. Every VJP in steps 2–3 and the injection
reads `θ` at its current value, and the update list (4.4) runs at the end of each backward. So a
second backward after one forward reproduces the first's gradients only when the first's updates
left `θ` unchanged (a disabled or capturing update, as in section 8). After a real update it
pairs the old trajectory with the new `θ`, which is not the gradient of any loss. `CompiledModel`
behaves the same way: `DefaultGradientPropagation` forms both the input delta and the weight
gradients over the weight producers, which also read current values. `ModelOptimizer` issues
one backward per forward, so training never reaches this case. Whether to document it, snapshot
`θ`, or reject the call is Q-S.

**Readout contract.** The injection evaluates `h` and its delta at whatever the collections `h`
reads hold *during the adjoint sweep*, and the sweep restores only `getState()` and
`getDrive()`. So `h` is correct only if it is a function of the state alone: a producer built
over `cp(getState())` and values that never change during or between runs (for example a fixed
projection matrix). It must not read `getDrive()`, the collections of `getParameters()` or any
other mutable collection. The drive is the concrete failure. The forward records `y_j` after
step `(j+1)k − 1`, when the drive holds `u_{(j+1)k−1}`, but before adjoint step `m > 0` the
drive holds `u_{T−m}`, the row step `m − 1` restored, which is one step later. An `h` that read
the drive would therefore be differentiated at a drive the forward never paired with that state
(and at `m = 0` at the right one, so the error would not even be uniform). A trainable
parameter read by `h` would be evaluated at the right value, because updates apply only after the
sweep, but its readout contribution to `∂L/∂θ` would be silently missing, since the injection
accumulates into `λ` only. A trainable readout (a decoder) is therefore not supported by this
design; it is Q-O. The contract is documented on `TemporalAdjoint` and `TrajectoryModel`. The
constructors could also enforce the checkable part by walking `h`'s input tree and rejecting
it when any input `refersTo` (`Producer.refersTo`, which compares match roots) a producer over
`getDrive()` or a parameter collection. That check carries the same matching caveat as risk 1
(section 11), and it cannot see a mutable collection the system does not name; whether to add it
is part of Q-O.

Every graph in steps 1–4 and the injection is the size of one forward step plus its reduced
delta. `SimulationRunner.stepOperations` already passes the flattened tick through
`Process.optimized`, so the `matmul` and its transposed reduced delta are isolated the same way
the forward's are. Nothing here calls `isolate()` by hand.

After `adjointRunner.run(T)`: the accumulators hold `∂L/∂θ_i`, `λ` holds `∂L/∂r_0`, the
drive-gradient buffer holds `∂L/∂u_t` for every `t`, and the system's state collection holds
`r_0`. The last point is documented on the class: a caller that wants `r_T` back re-runs the
forward.

### 4.4 Parameter-gradient accumulation

- Accumulators are owned collections, one per *trainable* target, zeroed by the adjoint's setup.
  So an accumulated gradient is per sample, matching `ModelOptimizer`'s per-sample backward.
- **The parameter-to-update mapping.** `Learning` declares only one method,
  `setParameterUpdate(update)`, which installs a single strategy everywhere. It does not
  enumerate parameters, and `RatePopulation` does not implement it. The mapping is therefore
  owned by the trajectory model (4.5), keyed by the names of
  `DifferentiableTemporal.getParameters()` (4.1), and modelled on `DefaultGradientPropagation`,
  which pairs the `Learning` setter with a per-weight `setParameterUpdate(int index, update)`:
  - The constructor builds one update slot per entry of `getParameters()`, every slot initially
    `ParameterUpdate.disabled()`. A model on which nothing is set trains nothing, and the
    coupling matrix stays frozen unless the caller asks for it (Q-G).
  - `TrajectoryModel implements Learning`. `setParameterUpdate(update)` installs `update` on every
    parameter, which is what `Learning` means for every other implementation.
  - `setParameterUpdate(String name, update)` replaces one slot. An unknown name is rejected with
    an exception naming the known parameters rather than ignored.
  - The slots are read when the `TemporalAdjoint`, its `SimulationRunner` and the update list
    are **constructed**, and that happens on the first `submitBackward`, not in the
    `TrajectoryModel` constructor. Deferring compilation alone would not work: the
    `SimulationRunner` constructor calls `stepOperations(system, step)`, which calls
    `system.tick()` immediately, so a `TemporalAdjoint` whose `tick()` builds one VJP per
    enabled target fixes its targets when its runner is built. A runner built in the model's
    constructor would capture the all-`disabled()` defaults, and no later setter could add an
    accumulator. As with `DefaultGradientPropagation`, updates must therefore be assigned before
    the first backward pass. A setter called after that construction throws rather than being
    silently ignored, because the set of accumulators is fixed by then. (Rebuilding the adjoint
    when a slot changes is possible but is not proposed; see Q-M.)
  - Whether the all-parameters setter should include the coupling matrix is Q-K.
- A parameter whose update is `ParameterUpdate.disabled()` gets **no accumulator and no VJP
  operation at all**. Today nothing can tell that an update is the disabled one:
  `ParameterUpdate.disabled()` returns a fresh lambda on every call, the interface has no
  query, and `DefaultGradientPropagation` never needs one because it simply applies the empty
  `OperationList`. Comparing against a stored instance or `instanceof` would break the
  "honor the interface" rule (an `AdamOptimizer` wrapped around a frozen parameter would not
  match either). The proposal is therefore a `default boolean isEnabled()` on
  `ParameterUpdate`, returning `true`, which `disabled()` overrides to return `false` (a named
  implementation rather than a lambda). Adding a default method is source- and
  binary-compatible. That change is part of step 5; the alternative is Q-N. This matters for
  cost: the gradient with respect to an `n × n`
  `W` is an `n²` outer-product accumulation per step, which at 11,751 types is 138 M
  multiply-adds per adjoint step. The fitted parameters of the connectome plan's S8 are `n`
  values each.
- After the sweep, one compiled `OperationList` applies `update_i.apply(name_i, p(θ_i),
  p(acc_i))` for every trainable parameter, with `name_i` the parameter's key in
  `getParameters()`. This is exactly how `DefaultGradientPropagation`
  folds gradients into a layer's backward, so `AdamOptimizer` works unchanged. One hazard that
  `DefaultGradientPropagation` now guards against does not arise here: it builds every weight's
  update only after all weight gradients are formed, and materialises a gradient into its own
  buffer when that gradient reads a weight updated earlier in the same list
  (`readsEarlierWeight`). Here every update reads a finished accumulator, never an expression
  over another parameter, so the order of the updates cannot change what any of them reads.
  The implementation must keep it that way: no update may be given a producer over another
  parameter `θ_j` in place of its accumulator.
- `TemporalAdjoint`'s targets are arbitrary producers, not only `getParameters()`. That lets the
  step 3 test take the gradient with respect to `RatePopulation`'s borrowed row-scale producer,
  which is not a trainable parameter (it is the type-size normalisation). `TrajectoryModel` has
  slots only for the names in `getParameters()`, so a gradient with respect to the row scale is
  checked against `TemporalAdjoint` directly, not through the model.

### 4.5 The trajectory model: what `ModelOptimizer` drives

A class in `domain/graph`, `org.almostrealism.model`, provisionally `TrajectoryModel` (Q-B),
composes:

- the `DifferentiableTemporal` system;
- a **forward** `SimulationRunner` over the system with a caller-supplied counter, a boundary
  input at interval 1 writing row `t` of the owned drive-sequence buffer (filled by each
  `submitForward`, below) into `getDrive()`, a before-step
  recording of the state at interval 1 (the trajectory), a before-step recording of `getDrive()`
  at interval 1 (the drive recording, which the adjoint restores from), an after-step
  recording of the state at interval `T` with capacity 1 (the final state `r_T`, which the
  adjoint's final-state restore of 4.3 reads), and an after-step recording of the readout `h` at
  interval `k` (the model output);
- an **adjoint** `SimulationRunner` over a `TemporalAdjoint` (4.3), both built on the first
  `submitBackward` from the update slots as they stand then (4.4);
- one `ParameterUpdate` per parameter (`Learning`), and the compiled update list (4.4).

Its contract is the one `ModelOptimizer` needs:

| Member | Behaviour |
|---|---|
| `getOutputShape()` / `getOutput()` | The readout recording buffer, `(T/k, width)` |
| constructor | Takes the system, the step duration `dt`, `T`, the readout `h` (a function of the state alone; see the readout contract in 4.3) and its interval `k`. `dt` is what every runner the model builds is constructed with (see "The runners' `dt`" below); it is checked `dt > 0` first. Then checks, in this order and each with an `IllegalArgumentException` naming the values: `T > 0`, `k > 0`, then `T % k == 0` (section 3). The positivity checks come first because `T % 0` throws `ArithmeticException` and a negative `k` can pass the modulus test, failing later and less clearly in `SimulationRunner`'s interval check. With step 7, an optional checkpoint interval `C` is validated next, the same way (4.7). Builds the forward runner and its recordings; does not build the adjoint (4.4) |
| `submitForward(dependsOn, drive, initialState?)` | Takes the drive sequence `(T, n_in)` (primary input) and the optional initial state (argument 0). Then, as one host submission: copy them into the model's owned drive-sequence and initial-state buffers, `forward.reset()`, then `forward.run(T)`. The initial state is written by a boundary input of the forward runner at interval `T`, so it is due only before step 0 of that run (see the ordering note below). That input is registered unconditionally and copies from the owned initial-state buffer, which the submission fills with the caller's state or with zeros when none is given, so every sample starts from the stated state and never from what the previous pass left behind |
| `submitBackward(dependsOn, G)` | On the first call, builds the `TemporalAdjoint`, the adjoint runner and the update list from the current slots (4.4), with the readout injection compiled against the model's owned loss-gradient buffer `(T/k, width)`. Then, as one host submission: copy *this call's* `G` into that owned buffer (see "How a pass binds the caller's collections" below; `G` of a shape other than `(T/k, width)` is rejected with `IllegalArgumentException` when the call is made), `adjoint.reset()`, `adjoint.run(T)`, then the compiled parameter updates |
| `getDriveGradient()` / `getInitialStateGradient()` | Members of `TrajectoryModel` only, **not** of `TrainableModel` (4.6; names open with Q-B). They return `∂L/∂u` as `(T, n_in)` and `∂L/∂r_0` as the state's shape. Both are owned collections allocated by the constructor, so they exist before the first backward. The adjoint is built to write the drive gradient into the first, and the backward submission copies `λ` into the second after `adjoint.run(T)`. As with `CompiledModel`'s input gradient, the contents may be read only after that backward's completion has fired and before the next `submitBackward` is issued. `ModelOptimizer` never reads them; they are for a test or a caller holding the model directly (Q-I) |

Both submissions are host submissions (`Submittable.of`), because each contains a
`SimulationRunner.run` that ends in its own wait. Without checkpointing that costs one host
synchronization per pass, which is negligible against `T` steps. Inside each run the steps are
chained without host waits, as today, because the runner's boundary inputs and recordings are
compiled operations (`Submittable.of` returns a compiled operation unchanged). Checkpointing
(4.7) changes this for the backward pass: its replay is driven by a boundary *listener*, which
is host code, and adds about `2T/C` host synchronizations per backward.

*The runners' `dt`.* Every `SimulationRunner` constructor requires a `dt`, and
`DifferentiableTemporal` (4.1) exposes none, so the model takes it from the caller rather than
inventing one. In `SimulationRunner` today `dt` changes no step: it is stored and read only by
`getTimeStep()` and by `time()`, which forms `step · dt` for a system that reads simulated time.
The step's own timestep is the system's business (`RatePopulation` compiles its `dt` into
`exp(−dt/τ)`, section 7), and `nextState()` may not read a runner's `time()`, because the
step counter is not part of the restored state (the state-completeness contract of 4.1). The
caller therefore passes the same `dt` the system was built with, so that a recording or
listener that reads `time()` on the forward runner sees forward time; the model does not check
that the two agree, because the interface does not expose the system's value. The forward
runner and the replay runner (4.7) are built with it. The adjoint runner is built with it too,
only because the constructor needs a value: its counter is the adjoint index `m`, so its
`time()` is `m · dt`, not forward time, and nothing in the adjoint reads it. The alternative,
adding `double getTimeStep()` to `DifferentiableTemporal`, would make the agreement exact but
asks every implementation for a value a system with no fixed timestep does not have; it is Q-Q.

*Why the initial state is a boundary input, not a write before the run.* `SimulationRunner.reset()`
calls `Lifecycle.reset()` on the system when it is a `Lifecycle`, and the system's `setup()` (when
it is a `Setup`) is dispatched at the start of the next `run`, before step 0. Either can clear the
state. A host-side write placed before `reset()` is lost to the first; one placed between
`reset()` and `run(T)` is still lost to the second. A boundary input due before step 0 runs after
both, which holds for every `DifferentiableTemporal`, not only for systems that reset nothing.
(`RatePopulation` today is neither a `Setup` nor a `Lifecycle`, so either order would work for it;
the contract must not depend on that.) The same ordering is required of the replay restore in 4.7.

*Why "zeros if absent" needs its own write.* Neither `reset()` nor setup clears `RatePopulation`'s
state, and after a backward pass the state collection holds `r_0` (4.3). A sample submitted
without an initial state would otherwise start from that stale `r_0`. The zero state is therefore
an explicit write by the same boundary input, from a zero-filled owned buffer, and step 5 tests
two consecutive samples without an initial state.

*Why the backward reads only what the forward recorded.* `ModelOptimizer.optimize` issues the
next sample's `submitForward` immediately after the previous sample's `submitBackward`, with only
the backward's completion as its dependency. `CompiledModel` documents the matching contract:
inputs and the output gradient are "bound to the pass as it is issued", so a caller may hand the
next pass other inputs as soon as the call returns. `TrajectoryModel` keeps the same contract:

- The submitted operation captures the drive and initial-state collections passed to *that*
  call and copies them into the model's owned buffers as its first compiled operation. The
  model keeps no field holding "the current binding" that a later call could replace before an
  earlier submission reads it. The owned buffers are read only by the forward run. The adjoint
  never reads them. It restores `u_t` from the drive recording
  and `r_t` from the trajectory, both written by the forward of the same sample. The next
  sample's forward, which overwrites both recordings, is ordered after this backward's
  completion. Rebinding the drive for sample `i + 1` therefore cannot change the gradients of
  sample `i`.
- `G` is handled the same way. The adjoint, and with it the readout injection, is compiled once
  (on the first backward), so the injection must not read the `G` collection of whichever call
  happened to build it. `ModelOptimizer` itself passes one collection, its `gradient` field
  (allocated once in the output's shape and overwritten for each sample), but the
  `TrainableModel` contract cannot rely on that: another caller may pass a different collection
  for every sample, as step 5's test does. The injection reads the model's owned loss-gradient
  buffer instead, and each backward submission first copies its own `G` into that buffer. The caller's `G` must not change until that copy
  has run, which is `CompiledModel`'s rule too (its contents must not change until the
  backward's completion fires). `ModelOptimizer` respects it because it writes the next loss
  gradient only after the next forward, which is ordered after this backward.

*How a pass binds the caller's collections.* The copies above are compiled once, so they cannot
close over a particular caller collection either. Each reads through a `CollectionContainer`
(`compute/algebra`, `org.almostrealism.collect.computations`, created with
`CollectionCreationFeatures.container(shape)`): an operation compiled once against a container
reads whichever collection is set on it when the operation is issued. This is the mechanism
`CompiledModel` already uses: its `InputContainer` extends `CollectionContainer`, and
`submitBackward` sets the output-gradient container before submitting the compiled backward.
`TrajectoryModel` keeps one container each for the drive sequence, the initial state and `G`.
The container is set *inside* the submitted host operation, from the collection that call
captured, immediately before the compiled copy runs. It is not set when the call is made, so a
later call made before an earlier submission runs cannot redirect that earlier copy. The shape
check runs when the call is made, as `InputContainer.set` does.

With the host submissions above, each call runs its whole pass before it returns
(`Submittable.of` waits for the dependency, runs the operation and returns `null`), so today
nothing overlaps anyway. The contract is stated so that it stays correct if the passes are
later issued without that host wait. It costs the drive recording's memory (4.2). Even then,
one model owns one forward runner, one adjoint runner and one set of recordings, so passes on
one model cannot run concurrently: each submission must be ordered after the previous pass by
its `dependsOn`, which `ModelOptimizer` does. Making passes asynchronous would therefore also
have to reject (or serialize) a submission that is not so ordered; that is not part of this plan.

*Ownership and release.* `TrajectoryModel` is `Destroyable` through `TrainableModel` (4.6), and
`ModelOptimizer` never destroys the model it is given (it has no `destroy()`; its
`setLossFunction` releases only its own loss operations and terms buffer). So the caller that
built the model releases it, as with `CompiledModel` today. The split follows the platform's
existing rules: `RatePopulation` borrows `weights` and `rowScale`, and `SimulationRunner`
releases the compiled inputs, recordings and step operations it built (and a step counter only
when it allocated one) but never the `Temporal` it steps.

| Resource | Owner | Released by |
|---|---|---|
| The `DifferentiableTemporal` system and its collections (state, drive, parameters) | **The caller** (borrowed) | The caller, after the model is destroyed |
| The readout producer `h` and any collection it reads | **The caller** (borrowed) | The caller |
| The drive, initial-state and `G` collections passed to a submission | **The caller** (read only by the copy that submission runs; 4.5) | The caller, once that pass has completed |
| The owned drive-sequence, initial-state and loss-gradient buffers, their three `CollectionContainer`s, the drive-gradient and initial-state-gradient collections, and the two device step counters (supplied to the runners, so neither runner releases them) | `TrajectoryModel` | `TrajectoryModel.destroy()` |
| The forward runner, its boundary inputs and its four recordings (trajectory, drive, final state, readout) | `TrajectoryModel` | `forward.destroy()`, called by `TrajectoryModel.destroy()` |
| The `TemporalAdjoint`, its runner, its final-state-restore and readout-injection inputs and the compiled update list, when the first backward built them (4.4) | `TrajectoryModel` | `TrajectoryModel.destroy()`, skipped for whatever was never built |
| `λ`, `λNext` and the accumulators | `TemporalAdjoint` | `TemporalAdjoint.destroy()`. It borrows the trajectory, drive and final-state recordings, the loss-gradient buffer and the drive-gradient buffer, and releases none of them |

Consequences the implementation must state in its javadoc:

- `getOutput()` is the forward runner's readout recording buffer, and the gradient accessors
  return model-owned collections. A caller must not destroy any of them, and none is usable after
  `TrajectoryModel.destroy()`.
- The `ParameterUpdate`s installed through `Learning` are not released by the model. Today
  `AdamOptimizer.apply` allocates its state collections (step count, gradient copy, first and
  second moments) on every call, and nothing releases them: `AdamOptimizer` is not
  `Destroyable`, and neither `DefaultGradientPropagation` nor `CompiledModel` frees them. The
  compiled update list of 4.4 calls `apply` once per trainable parameter, so `TrajectoryModel`
  inherits exactly the retention a layer model has today and adds none. Fixing that is a change to
  `ParameterUpdate`'s lifecycle across every model, not part of this plan. It is filed as a
  separate backlog task.
- `destroy()` releases everything it owns even when one release fails
  (`Destroyable.releaseAll`, as `SimulationRunner.destroy()` does), clears its references so a
  second call is a no-op, and is valid before the first backward, when the adjoint does not yet
  exist. A second call must not reach `TemporalRunner.destroy()` again, which today destroys its
  compiled operations without clearing them.
- With checkpointing (4.7), the replay runner, its segment recording, the checkpoint recording and
  the one-element `offset` collection join the model-owned rows above.

Borrowing the system rather than owning it is a proposal, not the only option; it is Q-P.

### 4.6 Extracting the interface `ModelOptimizer` depends on

`ModelOptimizer` takes a concrete `CompiledModel` but uses only the four members listed in
section 2. The proposal (Q-C) is to extract them into an interface in `domain/graph`,
`org.almostrealism.model`, provisionally `TrainableModel extends Destroyable`. `CompiledModel`
implements it, and `ModelOptimizer`'s field widens to it. New constructors
`ModelOptimizer(TrainableModel)` and `ModelOptimizer(TrainableModel, Supplier<Dataset<?>>)` are
added, and the two existing public `CompiledModel` constructors **stay, delegating to them**.
Replacing those constructors' parameter type instead would be source-compatible but not
binary-compatible: a downstream client compiled against `ModelOptimizer(CompiledModel)` links
against that exact descriptor and would fail with `NoSuchMethodError` until recompiled. Keeping
both overloads is unambiguous, because a `CompiledModel` argument selects the more specific
`CompiledModel` overload. That same rule governs the delegation itself. Today
`ModelOptimizer(CompiledModel, Supplier)` holds the body and `ModelOptimizer(CompiledModel)`
calls `this(model, null)`. Once the body moves to `ModelOptimizer(TrainableModel, Supplier)`,
an uncast `this(model, dataset)` inside `ModelOptimizer(CompiledModel, Supplier)` selects that
constructor again, which `javac` rejects as a recursive constructor invocation. The compatibility
constructor therefore delegates with an explicit cast, `this((TrainableModel) model, dataset)`.
`ModelOptimizer(CompiledModel)` may keep its `this(model, null)`, which resolves to the
`CompiledModel` two-argument overload and from there to the `TrainableModel` one. The `Model`
constructors still compile a `Model` into a `CompiledModel` and delegate as today. No behaviour
of any existing caller changes. `TrajectoryModel` implements the
same interface.

`TrainableModel` declares those four members and nothing else, so it carries no input gradient.
`CompiledModel` has no getter for one either: its input gradient is only the return value of
the blocking `backward(gradient)`, which `ModelOptimizer` does not call. The drive and
initial-state gradients of 4.5 are therefore `TrajectoryModel` accessors, reached by holding a
`TrajectoryModel` rather than a `TrainableModel`. A model chained *behind* another through
`ModelOptimizer` would need an input-gradient member on `TrainableModel` and a way for
`ModelOptimizer` to route it, which this plan does not propose. The implant case is not built
that way anyway: section 10 composes the implant into the same `DifferentiableTemporal`.

The alternative is to subclass `CompiledModel` through its protected constructor. It is
rejected because `CompiledModel` describes a compiled layer graph: its `InputContainer` list,
memory-sharing regimes, `setup` runnable and `reset()` semantics are all layer-graph concepts.
A trajectory model would inherit them as dead or misleading state, which breaks the rule that a
class is what its name says.

---

### 4.7 Checkpointing for long horizons

Without checkpointing, memory is `T·n` values. That is trivial at the connectome plan's horizons
(9.4 MB for 200 steps of 11,751 types), so checkpointing is the last step, built only when a
horizon needs it (Q-H). The design is settled now so that the earlier steps do not preclude it.

- The forward's trajectory recording becomes a **checkpoint recording**: before-step, at
  interval `C`, capacity `T/C`, where row `j` holds `r_{jC}`. `T % C == 0` is required. With
  `C ≈ √T` the memory is about `2√T·n`.
- A **replay `SimulationRunner`** over the same system holds a before-step recording at interval
  1 with capacity `C`, which is the segment trajectory. The replay's drive input (interval 1)
  reads row `offset + step` of the forward's drive recording, so a replay never reads a binding
  the caller may already have replaced (4.5). `offset` is a one-element device collection holding
  the segment start, written by a compiled operation from the adjoint counter. It is read **only
  by the replay**: the forward's drive input stays the 4.5 gather of row `step` of the owned
  drive-sequence buffer and does not read `offset`. Sharing one offset-keyed gather between the
  two runners would make the forward correct only while `offset` happens to hold 0, which a full
  sweep leaves behind (its last segment write is `T − C − (T − C) = 0`) but a backward that
  throws part-way does not, so the next forward would silently read shifted drive rows. The drive
  recording itself is not checkpointed. It stays `T × n_in`, which Q-H should weigh when the
  drive is per unit.
- The adjoint runner gets a **boundary listener at interval `C`**. Before adjoint
  steps `m = 0, C, 2C, ...` it dispatches a compiled write of `offset ← T − C − m` (from the
  adjoint counter), then `replay.reset()` and `replay.run(C)`. The state restore (state ←
  checkpoint row `offset / C`, which is `T/C − 1 − m/C`) is a **boundary input of the replay
  runner at interval `C`**, so it is due only before replay step 0. It therefore runs after the system's
  `Lifecycle.reset()` and `setup()`, for the reason given at the end of 4.5, and before the
  replay's before-step recording, per the ordering contract of 4.2.
  For segment `p = m/C`, replaying `C` steps from `r_{T−(p+1)C}` ends with the state at
  `r_{T−pC}`, which is `r_{T−m}`. That is exactly the state the readout injection due at the
  same boundary must read, and listeners run before inputs. The adjoint's restore reads segment
  row `C − 1 − (m mod C)`, which is `r_{T−1−m}`.
- **Interaction with the readout interval.** The listener is due at multiples of `C` and the
  injection at multiples of `k`; both are adjoint-runner schedules, and `run` dispatches every
  due listener before every due input at the same step, so no relation between `C` and `k` is
  required beyond `T % C == 0` and `T % k == 0`. Step 7 tests a `C` that is not a multiple of
  `k`, for example `T = 120, C = 10, k = 4`.
- **How `C` is given and validated.** Checkpointing is switched on by an optional checkpoint
  interval `C` passed to the `TrajectoryModel` constructor; without it the model is the
  uncheckpointed one of 4.5 and allocates no replay runner, checkpoint recording or `offset`.
  When `C` is given, the constructor checks it after `T` and `k` and in the same way: `C > 0`
  first, then `T % C == 0`, each with an `IllegalArgumentException` naming the values, because
  `T % 0` throws `ArithmeticException` and a negative `C` can pass the modulus test (the
  reasoning of the `T`/`k` checks in 4.5).
- **Degenerate intervals.** Every `C` with `1 ≤ C ≤ T` and `T % C == 0` is valid and gives the
  uncheckpointed gradients. `C = T` is one segment: the checkpoint recording holds only `r_0`,
  the single replay re-runs the whole horizon, and the listener fires once, before adjoint step
  0. `C = 1` stores every state in the checkpoint recording and replays one step per adjoint
  step, so it saves nothing and only adds cost. Neither is rejected, since both are correct; the
  memory-optimal choice remains `C ≈ √T`.
- **When the replay runner is built.** The replay runner and its segment recording depend only on
  the system, so they are built by the constructor with the forward runner, not deferred to the
  first backward as the adjoint is (4.4). The listener that drives them is registered on the
  adjoint runner when that runner is built. Each replay begins with `replay.reset()`, which
  returns the segment recording's sample count to zero (`SimulationRunner.reset()` resets every
  recording), so `run(C)` fits the capacity `C` on every segment.
- **State after the sweep.** The last adjoint step `m = T − 1` restores segment row
  `C − 1 − ((T − 1) mod C) = 0`, which is `r_0`, so the end state of 4.3 (state `r_0`, drive
  `u_0`) holds with checkpointing on as well.
- Cost: one forward, one full replay and one adjoint, about `2F + A` of device work instead of
  `F + A`. **Plus host synchronizations.** `SimulationRunner.run` submits a due listener as a
  host submission (`Submittable.of` of the listener), which waits for all adjoint work submitted
  before it, and the listener's `replay.run(C)` ends in its own `waitFor()`. Each of the `T/C`
  segments therefore costs two host waits, about `2T/C` per backward (about `2√T` at
  `C ≈ √T`, so 28 at `T = 200`), against one without checkpointing. On a backend that batches
  dispatches (Metal accumulates steps into one command buffer) each wait also ends a batch, so
  the adjoint is batched per segment rather than per pass. This is accepted, not hidden: step 7
  measures it (section 9). Removing it would need the replay to be issued as a compiled
  submission chained into the adjoint run instead of a host listener, which `SimulationRunner`
  cannot do today because `run` always ends in a wait; that is Q-R.
- Correctness rests on the replay being deterministic. `RatePopulation`'s step has no atomics
  and no random numbers, but the acceptance test (section 9, step 7) compares checkpointed and
  uncheckpointed gradients on both backends rather than assuming it.

---

## 5. Who owns which loop

| Loop | Owner | How the other side takes part |
|---|---|---|
| Epochs × samples, validation, patience, early stopping | **`ModelOptimizer.optimize(epochs)`**, unchanged | It calls `submitForward`, the loss gradient and `submitBackward` on a `TrainableModel`, exactly as for a layer model |
| Forward steps `t = 0 … T−1` | **The forward `SimulationRunner.run(T)`** | `TrajectoryModel.submitForward` calls `run` once. It is a pass, not a loop |
| Adjoint steps `m = 0 … T−1` | **The adjoint `SimulationRunner.run(T)`** | `TrajectoryModel.submitBackward` calls `run` once |
| Replay segments (checkpointing, 4.7) | **The adjoint runner's boundary listener schedule**, plus the **replay `SimulationRunner.run(C)`** | The listener is the documented host hook. It dispatches a compiled restore and one `run(C)` of a different runner, which owns its own steps |

`TrajectoryModel`, `TemporalAdjoint` and the system contain no `for` loop over epochs, samples
or steps. Neither rule is bent: `ModelOptimizer` still owns the training loop and is the only
caller of forward/backward, and `SimulationRunner` still owns every loop over compiled steps.
This is the proposed answer to the connectome plan's Q3.

A user trains a population as the training-loop examples show: build a `Dataset` of
`ValueTarget.of(driveSequence, targetReadout)` (with the initial state attached through
`withArguments(initialState)`, which `ModelOptimizer` passes on as argument 0), wrap the
system in a `TrajectoryModel`, install `AdamOptimizer` on the parameters to fit by name
(`setParameterUpdate("gain", adam)`, 4.4), and call
`new ModelOptimizer(trajectoryModel, () -> dataset).optimize(epochs)` once.

---

## 6. Module placement

The capability is general, so nothing goes in `studio/bioscience` or `domain/biology`.

| Piece | Module / package | Why there |
|---|---|---|
| `DifferentiableTemporal` | `compute/time`, `org.almostrealism.time` | It is a `Temporal` that exposes its step as a producer. It needs only `ar-algebra` (`CollectionProducer`), which `ar-time` already reaches. The next user is any ODE or physics integrator, not only a neural one |
| `recordBeforeStep` | `compute/time`, `SimulationRunner` | A recording schedule belongs on the loop owner. It is also useful for initial-condition logging generally |
| `TemporalAdjoint` | `compute/time`, `org.almostrealism.time` | It is a `Temporal` built from `delta` and a recording. It needs no layer or optimizer type |
| `TrainableModel` (extracted) | `domain/graph`, `org.almostrealism.model` | Beside `CompiledModel`, which implements it |
| `TrajectoryModel` | `domain/graph`, `org.almostrealism.model` | It needs `ParameterUpdate` and `Learning` (`ar-graph`) and `SimulationRunner` (`ar-time`, reachable). It owns no loop, so the `domain/` rule against training loops is respected. `ModelOptimizer` stays in `engine/optimize` |
| `RatePopulation` changes | `domain/graph`, `org.almostrealism.graph` | The class is general, so it is changed in place rather than subclassed in `studio/bioscience` (Q11) |
| Tests | `engine/utils/src/test/java` | It reaches every module above. `RatePopulationTest` and `GradientTestFeatures` live there. The 250-type fixture timing stays in `studio/bioscience` beside `CellTypeSugarCircuitTest` |
| Internals page | `docs/internals/backpropagation-through-time.md`, linked from `automatic-differentiation.md`, `simulation-loop-examples.md` and `training-loop-examples.md` | Durable documentation. Code never points at this plan |

No new Maven module and no `pom.xml` change is needed.

---

## 7. `RatePopulation` changes (Q11)

Today the step is `r' = decay·r + (1−decay)·f(gain · s ⊙ (W r) + input)`, with `gain` and
`decay = exp(−dt/τ)` held as `final double` constants. The proposal:

```
r' = d ⊙ r + (1 − d) ⊙ f(g ⊙ s ⊙ (W r) + b + input),     d = exp(−dt / τ)
```

- **Gain `g`:** a collection of 1 or `n` values, read from device memory (broadcast when 1).
- **Bias `b`:** a new collection of `n` values, zeros by default.
- **Time constant `τ`:** a collection of 1 or `n` values. `d` is formed *in the graph* as
  `exp(−dt / τ)`, so its gradient with respect to `τ` comes from the written formula, per
  `compute/CLAUDE.md`'s "the formula is the program". `dt` stays a constructor constant.
  Whether `τ` is trained, and how its positivity is kept, is Q-D. The convexity argument for
  bounded rates needs `0 ≤ d ≤ 1`, which holds for any `τ > 0`.
- **No raw `τ` is trainable.** A `getParameters()` entry is something a trainer may update with
  any `ParameterUpdate`: `setParameterUpdate(update)` installs the caller's update on every
  slot (4.4), and nothing obliges that update (an `AdamOptimizer`, say) to keep a value
  positive. An unchecked precondition on a collection the platform itself offers for training
  would let an ordinary optimizer step drive `τ` to zero or below, with no error raised (see
  "Constructors" below for what follows). So the plan does not expose `τ` itself as a
  parameter. Which of two shapes step 2 builds depends on Q-D, which must be answered first:
  - *Log-parameterization (the proposal).* The trained collection is `ρ`, `τ = exp(ρ)` is
    formed in the graph, and `τ` is positive for every finite `ρ`, so no update can break the
    precondition. The parameter key names `ρ` (below).
  - *Any other answer.* `τ` stays a device-read collection, out of `getParameters()`, so no
    `TrajectoryModel` slot can update it. Its gradient is still available: like the row scale,
    it is checked against `TemporalAdjoint` directly with `cp(τ)` as an explicit target (4.4).
    A floor applied by the update rule is not enough on its own, because the floor would live
    in one particular `ParameterUpdate` and the slot accepts any.
- **Broadcast and its gradient.** A one-value `g` or `τ` is used for every unit, so the gradient
  with respect to it is the *sum* over units of the per-unit gradients, and it has the
  collection's shape `(1)`, not `(n)`. The broadcast is written in the graph as an explicit
  repetition of the one value to `n` (`repeat`), not left to an implicit shape-1 operand of the
  element-wise product. `PackedCollectionRepeat.deltaDependent` has a reduced rule for exactly
  this: its `OUT`-reduced delta sums the weights of the copies of each element and passes them on
  to the input. Whether an implicit shape-1 operand of `CollectionProductComputation` reduces the
  same way has not been checked, so the plan does not rely on it. The same expression is built for
  1 and `n` values except for that repetition, so the scalar and per-unit populations stay one
  program (`compute/CLAUDE.md`, "One Request, One Program"). Section 8 checks the summed gradient
  by finite differences.
- **Row scale `s`:** unchanged. It stays a borrowed producer for the type-size normalisation,
  and it is not reused as the gain.
- **Constructors.** The existing scalar constructor keeps its signature and behaviour. It
  allocates *owned* one-element `g` and `τ` collections filled with the given values and a
  zero `b`, and releases them in `destroy()`. A new constructor takes borrowed `g`, `b` and `τ`
  collections, with the same lifetime rule as `weights`. Its parameters are, in order,
  `(weights, rowScale, gain, bias, timeConstant, dt, rMax)`, so the three collections come in the
  order of `getParameters()` below and the scalars that stay constants keep the scalar
  constructor's relative order. The arities differ (six against seven), so no call is ambiguous
  between the two. `gain`, `bias` and `timeConstant` must be non-null; `rowScale` stays optional
  as today. `dt` and `rMax` are checked exactly as the scalar constructor checks them today
  (`dt > 0`, `rMax > 0`, else `IllegalArgumentException`), and the scalar constructor keeps its
  `tau > 0` check before it fills the owned `τ`. It validates the collections' sizes the way the
  existing constructor validates the row scale (`shape(rowScale).getTotalSizeLong() != count`
  throws `IllegalArgumentException`): `g` and `τ` must each hold exactly 1 or `n` values and `b`
  exactly `n`, and any other total size throws an `IllegalArgumentException` naming the
  parameter, its size and `n`, before anything is allocated. Without that check a wrong-sized
  collection would be silently broadcast or would fail only when the step compiles. The check
  reads shapes only. It does not check that `τ` is positive, because that would be a host read
  of a borrowed collection whose values the caller may change after construction. Since a raw
  `τ` is never a trainable parameter (above), only the caller writes it. What a non-positive
  `τ` does is therefore a documented precondition on the borrowed collection, not a checked
  one: `τ < 0` gives `d > 1`,
  which breaks the convexity bound so the rates can grow without limit, and `τ = 0` makes
  `−dt/τ` infinite, so its gradient is not finite. The javadoc states that every element of
  `τ` must stay positive while a compiled step reads it. `g` has no sign constraint, as the
  scalar gain has none today, and `b` none either. One code path only: the scalar
  constructor does not keep compile-time constants, because two kernels for one request is
  exactly what `compute/CLAUDE.md` forbids.
- **`DifferentiableTemporal`:** `getState()` is `rates`, `getDrive()` is `input`, and
  `nextState()` is the expression above, which `tick()` now assigns. `getParameters()` returns,
  in this order, `"weights"` → `W`, `"gain"` → `g` and `"bias"` → `b`, followed, only under
  the log-parameterization, by `"logTimeConstant"` → `ρ` (names open with Q-B). Neither `τ`
  (see "No raw `τ` is trainable") nor the row-scale producer is a parameter. The key names `ρ`
  rather than `τ` because a key is what a `ParameterUpdate` receives, and a key naming `τ` over a
  collection holding `log τ` would mislead every trainer. The map holds the collections whatever
  their size, so `"gain"` (and `"logTimeConstant"`) map to one-value collections for a
  population built with the scalar constructor, and the gradients a trainer receives for them
  have shape `(1)` (the summed gradient described under "Broadcast and its gradient").
- **Getters.** `getGain()` and `getDecay()` today are public and return `double`s. In this
  repository only `RatePopulationTest` calls them (`CellTypeRateChecks`, `CellTypeRateModelTest`
  and `CellTypeSugarCircuitTest` construct populations but do not call either getter). The
  draft proposal was that `getGain()` becomes the gain collection and `getDecay()` is replaced by
  `getTimeConstant()`. That is a source- and binary-incompatible change to a public class of an
  open-source library, and updating in-repository callers does not protect downstream consumers.
  The non-breaking alternative is to keep `getGain()`/`getDecay()` with their signatures
  (deprecated, and defined only when gain and `τ` are single values) and add distinct accessors
  for the collections, e.g. `getGainValues()` and `getTimeConstants()`. But a `double` getter
  over a device-read collection is a host read, which the plan otherwise avoids. Which way to go
  is Q-J. Either way, an existing test may be edited for an intended API change but not weakened.

*Equivalence.* Reading `g` and `τ` from memory instead of folding constants can change FP32
rounding in the last place. The acceptance bound for "unchanged behaviour" is therefore stated
explicitly in step 2 (section 9), not assumed to be bitwise.

---

## 8. Validation

### Finite-difference harness

The loss is `L(θ) = MSE(readout, fixed target)` over the whole horizon. The population is small
(`n = 8`) with a dense random `W`, `s` a non-trivial positive producer, and per-unit `g`, `b`
and `τ`. Readout `h` is the identity on 4 of the 8 units at interval `k = 1` (and `k = 5` for
`T ∈ {10, 100}`, to exercise the injection schedule). The drive is strictly positive, chosen so
that every pre-activation along the trajectory stays at least a fixed margin above the
rectifier's kink. The test records the pre-activation and asserts that margin, because a
central difference across the kink is meaningless. Every element of `τ` is chosen far above
`ε`, so it stays positive under the perturbation (the precondition of section 7). The harness
runs twice: once
with per-unit `g` and `τ` (`n` values each), and once with one-value `g` and `τ` broadcast to
all units. The second run checks that the gradient of a broadcast parameter has shape `(1)` and
is the sum over units (section 7, "Broadcast and its gradient"). The per-unit run alone cannot
catch a broadcast whose reduced delta returns one unit's gradient, or `n` copies of it. For each
horizon `T ∈ {1, 10, 100}`:

- **Loss and `G`.** Both come from `MeanSquaredError` (`engine/optimize`), the `LossProvider`
  `ModelOptimizer` uses: `L` is the mean of its `loss(output, target)` terms and `G` is its
  `gradient(output, target)`, evaluated test-side after the forward and passed to
  `submitBackward`. The harness therefore checks the same `G` a training run would inject.
- **Analytic:** one `TrajectoryModel` forward plus backward, with every parameter enabled: `W`
  (8 sampled entries), `g`, `b` and, under the log-parameterization, `ρ` (section 7), plus the
  drive gradient `∂L/∂u` (sampled rows, including
  `u_0`) and `∂L/∂r_0`, read from `getDriveGradient()` and `getInitialStateGradient()` after
  the backward's completion (4.5). Each parameter slot holds
  a test-side `ParameterUpdate` whose `apply(name, weights, gradient)` copies `gradient` into a
  per-name test collection and leaves `weights` unchanged. The parameters are then the same for
  the analytic and numeric sides, and the raw accumulated gradient is what is compared. The
  row scale `s` is not a `TrajectoryModel` parameter (4.4), and neither is a raw `τ` (section
  7); their gradients are checked in step 3's `TemporalAdjoint` test, `τ`'s as an explicit
  `cp(τ)` target and `s`'s with `s` as a borrowed collection wrapped in a producer so that the
  numeric side can perturb its elements.
- **Numeric:** `(L(θ + εe_i) − L(θ − εe_i)) / 2ε`, each `L` a forward pass. The perturbation
  and the scalar loss read are test-side, at the top of the call stack, where `.evaluate()` and
  host reads are allowed. Perturbing `r_0` and `u` means perturbing the initial-state and
  drive collections passed to `submitForward`.
- **Pass:** `|a − n| ≤ rtol·max(|a|, |n|) + atol` for every checked coordinate, with
  `ε, rtol, atol = 1e-6, 1e-5, 1e-9` at FP64 precision and `1e-2, 2e-2, 1e-5` at FP32. The test
  picks the row from the precision the active backend actually runs at, not from the backend's
  name. The tolerances are fixed when the test is first committed and are never loosened
  afterwards.
- **Non-triviality guards:** at `T = 100`, `|∂L/∂u_0|` and `|∂L/∂r_0|` exceed a floor, which
  proves the adjoint really propagated back 100 steps. At `T = 1` the analytic gradient also
  equals a direct one-step `delta` of the readout loss built without the adjoint machinery.
- **Structure:** using `GradientTestFeatures.largestComputation`, as `ReducedDeltaRulesTest`
  does, no computation in the adjoint's state-VJP graph is larger than the forward step's
  largest. No `n × n` Jacobian is formed for the state path.

### Backends

The FD tests live in `engine/utils`. CI runs that module on the native lane and on the Metal
(`test-mac`) lane, and pull-request runs include the Metal lane. An agent session on Linux can
run only the native side, so Metal acceptance is the CI Metal lane result on the step's pull
request (or an owner run with `AR_HARDWARE_DRIVER=mtl`), never "verified locally".

### Scale check

On the 250-type sugar-circuit fixture (`CellTypeSugarCircuitTest`'s data, `studio/bioscience`),
a 200-step forward plus backward with `g`, `b` (and `ρ`, under the log-parameterization of
section 7) trainable is timed. The ratio
adjoint/forward is recorded on the internals page and compared with the connectome plan's
projection (2–3× the 11.4 ms forward step at 11,751 types). An `ar-profile-analyzer` profile of
one adjoint step is saved with it, so a reduced delta that falls back to `jacobianContraction`
shows up as an oversized operation.

---

## 9. Steps (one job each)

The order is a dependency chain. Steps 1 and 4 are independent of each other and of step 2.

**Step 1: `DifferentiableTemporal` and before-step recording** (`compute/time`).
Add the interface (4.1), with the tick and state-completeness contracts in its javadoc, and
`recordBeforeStep` (4.2).
*Acceptance:* a new test steps a small element-local system with
`recordBeforeStep(state, 1, T)` and asserts that row `t` equals the state entering step `t`
(row 0 is the initial condition) and that `record(...)` is unchanged. A boundary input that
writes the recorded state before step 0 is captured in row 0 (the ordering contract of 4.2).
Interval > 1 and `reset()` are covered, and the before-step capacity check is tested on
resumed runs that do not start on an interval boundary (`interval = 2`: `run(1)` then
`run(1)` from step 1, and a run of 1 starting at step 2), asserting both that a run filling
the capacity exactly is accepted and that one more sample is rejected before any write. The
existing `SimulationRunner` tests in `engine/utils` pass. No other class changes.

**Step 2: `RatePopulation` parameters** (`domain/graph`; needs Q11/Q-D/Q-J).
Section 7.
*Acceptance:* `RatePopulationTest` passes, with getter edits only if Q-J chooses the breaking
change, and unedited otherwise. New tests: a per-unit gain equal to the scalar reproduces the
scalar population's rates; a bias of `b` equals driving the scalar population with
`input + b`; a per-unit `τ` equal to the scalar reproduces it; and `destroy()` releases the
owned `g`/`b`/`τ` but not borrowed ones. The collection constructor rejects, with
`IllegalArgumentException` and before allocating anything, a `g` or `τ` whose size is neither 1
nor `n` (tested with 0, 2 and `n + 1` values at `n = 8`) and a `b` whose size is not `n` (tested
with 1 and `n + 1` values), one test per parameter. It also rejects a null `g`, `b` or `τ`, and
a non-positive `dt` or `rMax`, as the scalar constructor does. A one-value `g` and `τ` reproduce
the scalar population, and `getParameters()` returns the keys of section 7 in that order on
every call, with no key for a raw `τ`. `CellTypeSugarCircuitTest` and
`CellTypeRateModelTest` pass unchanged in their assertions. On the 250-type fixture the
scalar-constructor rates agree with the pre-change rates to 1e-6 relative (recorded from
`master` in the same job). `RatePopulation implements DifferentiableTemporal`, and `tick()`
assigns `nextState()`.

**Step 3: `TemporalAdjoint`** (`compute/time`).
Section 4.3, with explicit targets and accumulators, readout injection and drive gradient.
*Acceptance:* driven by a `SimulationRunner` in a test (not through any model), on an `n = 8`
`RatePopulation` with a hand-supplied `G`, the accumulators, `λ` and the drive gradient match
central finite differences of `Σ G·readout` at `T ∈ {1, 10}`, native. The targets include the
time constant (`cp(τ)`, or `cp(ρ)` under the log-parameterization of section 7; a raw `τ` is
never a `TrajectoryModel` parameter) and the row-scale producer `s` (over a borrowed collection
the test perturbs), which is not a
`TrajectoryModel` parameter and so is checked only here (4.4, section 8). A test asserts that the
restore reads the correct trajectory row at every adjoint step `m` (`t = T−1−m`), that the
injection lands at exactly the readout times, and that the injection at `m = 0` reads the
recorded `r_T` even when the test overwrites the state collection before the adjoint run (the
final-state restore of 4.3). Besides the identity readout of section 8, one
case uses a non-linear readout of the state alone (a fixed projection followed by `tanh`), so
that `h.delta` is not the identity and the readout contract of 4.3 is exercised. The structural
assertion of section 8 holds. A `Temporal` other than `RatePopulation` (a linear system
`r' = A r + u`, whose adjoint is known in closed form) passes the same checks, so the class is
not tied to one system.

**Step 4: Extract `TrainableModel`** (`domain/graph`, `engine/optimize`; needs Q-C).
Section 4.6. A pure refactor.
*Acceptance:* `CompiledModel implements TrainableModel`. `ModelOptimizer` holds and accepts a
`TrainableModel`, and gains `TrainableModel` constructors. Every existing public constructor,
including both `CompiledModel` ones, keeps its exact signature (binary compatibility, 4.6) and
behaves identically.
`ModelOptimizerTests` and `SyntheticDenseTrainingTest` pass. No production caller changes beyond
the type widening.

**Step 5: `TrajectoryModel` and the FD validation** (`domain/graph`, tests in `engine/utils`;
after steps 1–4).
Sections 4.4, 4.5, 5 and 8.
*Acceptance:* the full section 8 harness passes at `T ∈ {1, 10, 100}` on native in the session
and on the Metal CI lane of the pull request. A training test fits a student population's
`g` and `b` to a teacher population's readouts with `AdamOptimizer` through one
`ModelOptimizer.optimize(epochs)` call: the loss falls by a fixed factor, and the fitted `g`/`b`
approach the teacher's. The new classes contain no loop over steps, samples or epochs, and the
code-policy check passes. A disabled parameter has no accumulator and no VJP operation
(asserted on the compiled adjoint), both for a slot left at its default and for one explicitly
set to `ParameterUpdate.disabled()` after `setParameterUpdate(update)` enabled every slot
(Q-K, Q-N); `ParameterUpdate.isEnabled()` (or the Q-N alternative) lands in this step. The
parameter mapping of 4.4 is tested: a new model trains nothing; `setParameterUpdate(name, update)` enables exactly that parameter; an unknown name and
a setter called after the first backward both throw. A parameter enabled by name after the model
is constructed but before the first backward does get an accumulator and a nonzero gradient,
which guards the construction order of 4.4. The constructor rejects `dt = 0` and `dt < 0`,
then `T = 0`, `T < 0`, `k = 0` and `k < 0`, with `IllegalArgumentException` (not
`ArithmeticException`), and then `T % k != 0`.
Per-pass binding (4.5) is tested as the submissions actually behave: `Submittable.of` returns
only after the pass has run, so "before the backward completes" cannot be observed and is not
claimed. Instead, after sample 1's `submitForward` returns, the test overwrites the drive and
initial-state collections it passed, then calls `submitBackward`, and asserts that the
gradients equal those of an untouched run of sample 1. This shows the adjoint reads only the
recordings. Two consecutive forwards with no initial state both start from zero: the second
sample's readout equals that sample run on a fresh model, even though the preceding backward
left the state at `r_0`. Two consecutive backward passes are given two *distinct* `G`
collections (not one collection overwritten), and the second pass's gradients equal those of
the second `G` on a fresh model, which shows the once-compiled injection reads the owned
loss-gradient buffer rather than the first call's collection (4.5). This test issues the two
backward passes after **one** forward, as `CompiledModel` permits, with every slot holding the
capturing `ParameterUpdate` of section 8 (so the first pass leaves `θ` unchanged; see the
final-state restore in 4.3), and uses the non-linear readout of step 3, so it also checks the
final-state restore of 4.3: the first sweep leaves the state at `r_0`, and with an identity
readout `h.delta` does not depend on the state, so a missing restore would pass unnoticed. A
second case runs a separate `SimulationRunner` over the borrowed system between the forward and
the backward, and the gradients are unchanged. A `G` of the wrong shape is rejected. The
state-completeness contract of 4.1 is tested with a system whose `Setup` and `Lifecycle` hooks
overwrite its state: readouts and gradients equal those of the same system without the hooks.
The ownership table of 4.5 is tested: after `TrajectoryModel.destroy()` the
system's state, drive and parameter collections and the caller's drive, initial-state and `G`
collections are still usable (a fresh `SimulationRunner` over the same system runs and reads
them), while the model-owned buffers are released. `destroy()` is called once before any backward
(no adjoint built) and once after a training run, and calling it a second time is a no-op.
`TemporalAdjoint.destroy()` releases `λ`, `λNext` and its accumulators but not the recordings or
buffers it was given.

**Step 6: Scale measurement and the internals page** (`studio/bioscience` test, `docs/internals`).
The section 8 scale check on the 250-type fixture, plus
`docs/internals/backpropagation-through-time.md` (the loop table of section 5, the adjoint step,
the restore/injection timing, and the measured ratio), linked from the three related pages.
*Acceptance:* a test that runs and records the 200-step forward-plus-backward time, saved
profile included. The page states measured numbers only, labelled with the machine and backend.

**Step 7: Checkpointing** (`domain/graph`, `compute/time`, plus the step 6 `studio/bioscience`
test for the timing below; only when a horizon needs it, Q-H).
Section 4.7.
*Acceptance:* at `T = 100, C = 10, k = 5` and at `T = 120, C = 10, k = 4` (a checkpoint
interval that is not a multiple of the readout interval, 4.7) the checkpointed gradients equal
the uncheckpointed gradients to
the FP tolerance of section 8 (exactly, if the replay is bitwise deterministic on that backend;
the test reports which), on native and on the Metal lane. Peak state-recording memory is
`(T/C + C + 1)·n` (checkpoints, segment and the one-row final state of 4.3), asserted from the
recording capacities. The drive recording, `T·n_in`, is not part of that bound. The degenerate
intervals `C = 1` and `C = T` (at `T = 10, k = 5`) also equal the uncheckpointed gradients.
The constructor rejects `C = 0` and `C < 0` with `IllegalArgumentException` (not
`ArithmeticException`), and then `T % C != 0`. The replay's drive input and the listener's
`offset` write are the only operations built over `offset`; the forward's drive input is the
4.5 gather and does not read it (4.7). That is a property of how the operations are built,
checked in review, because a partial sweep cannot be provoked from a `DifferentiableTemporal`
whose tick is only the compiled assign-and-copy of 4.1. The step 5 test of a system with
state-overwriting `Setup`/`Lifecycle` hooks (4.1) passes with checkpointing on, since each
replay runs `reset()` and setup before its restore. The host synchronizations of 4.7 are
measured, not asserted: on the 250-type fixture of the section 8 scale check, at `T = 200`
with `C = 10` and `C = 20`, the test reports the checkpointed and uncheckpointed backward wall
times on each backend, and the internals page states the ratio next to the `2F + A`
device-work estimate, so the cost of the `2T/C` waits is visible.

Steps 1–6 replace the single S7 task `27b10238`; the connectome plan's S7 does not ask for
checkpointing, so step 7 is not part of that replacement. After approval, `27b10238` is
re-scoped to step 5, steps 1–4 are filed as tasks it depends on, and step 6 is filed as a task
that depends on it. Step 7 depends on step 5 and is filed only if the owner answers Q-H with
"now". Otherwise it is not filed, and section 4.7 keeps its design until a horizon needs it.
None of this filing is done before approval (Q-A).

---

## 10. What this plan does not do

- **Spiking systems.** `LeakyIntegrateAndFirePopulation` and `ExponentialSynapseNeurons` spike
  through comparisons, whose derivative is zero almost everywhere, and the platform has no
  surrogate gradient. `DifferentiableTemporal` is not implemented for them. A surrogate gradient
  would be a new primitive with its own owner approval.
- **The implant.** Training an implant through the brain makes the implant part of the system,
  `F(r, u, θ_brain, θ_implant)`. With this design that is one `DifferentiableTemporal` composing
  both, and nothing new in the adjoint. Composing systems is left to the implant step.
- **Truncated BPTT, stochastic drives, batched replicas.** A batch of trajectories is a later
  widening of the state shape. It is not designed here.

---

## 11. Risks

1. **Delta target matching on collections.** `delta` finds a target by `refersTo` (match
   roots). The design assumes that a `cp(collection)` built inside `nextState()` and a
   `cp(collection)` passed as a target match. If they do not, the system must expose the very
   producer instances it builds with. Step 3 tests this first, and the fix stays inside
   `DifferentiableTemporal` (return target producers rather than collections) if needed.
2. **The rectifier kink.** Gradients are exact almost everywhere. FD tests stay clear of the
   kink by construction (section 8). Training at the kink is ordinary subgradient behaviour.
3. **FP32 adjoint accuracy over long horizons.** An FP32 adjoint accumulated over hundreds of
   steps may drift from FP64. The `T = 100` Metal tolerance is the guard. If it fails honestly,
   the finding is reported and the tolerance is not raised.
4. **Cost of the weight gradient** (4.4). It is disabled by default, and enabling it at 11,751
   types is a deliberate, measured choice (Q-G).
5. **Gradients of broadcast parameters.** A one-value `g` or `τ` needs its gradient summed over
   units (section 7). The plan routes the broadcast through `repeat`, whose reduced rule is
   documented in `PackedCollectionRepeat`. If that rule's preconditions do not hold for the
   shape `RatePopulation` builds, `deltaDependent` falls back to the general implementation.
   That fallback is correct but may form a Jacobian. The broadcast run of the section 8 harness
   checks the value, and its structural assertion checks the size.
6. **Host submissions per pass.** Forward and backward each end with a host wait. This is
   negligible per sample, but it serializes samples. Batched replicas would be the remedy, and
   they are out of scope. With checkpointing (step 7) the backward adds about `2T/C` host waits
   and splits the adjoint's dispatch batches at every segment (4.7); step 7 measures that cost,
   and Q-R asks whether it is acceptable.

---

## 12. Open questions for the owner

- **Q-A (the connectome plan's Q3). Loop placement.** Is the division in section 5 acceptable?
  `ModelOptimizer` owns epochs and samples, unchanged except for the type it accepts. One
  `SimulationRunner` owns forward stepping, a second owns adjoint stepping, and a replay runner
  owns segment stepping under the adjoint's boundary listener. The trajectory model owns no
  loop. And may `27b10238` be split into the steps of section 9?
- **Q-B. Names.** `DifferentiableTemporal`, `TemporalAdjoint`, `TrajectoryModel`,
  `TrainableModel`, `recordBeforeStep`: are these acceptable, or does the owner prefer others?
- **Q-C. Interface extraction.** Is extracting `TrainableModel` from `CompiledModel` (and
  widening `ModelOptimizer` to it) acceptable, rather than subclassing `CompiledModel`?
- **Q-D (part of the connectome plan's Q11). Time constants.** Should step 2 make `τ` a
  device-read collection from the start, as proposed? And should the time constant be trainable
  through `TrajectoryModel` at all? Section 7 offers exactly two shapes: a log-parameterization
  inside `RatePopulation` (`τ = exp(ρ)`, with `ρ` the parameter), which keeps `τ > 0` for any
  update, or no trainable time constant. A floor applied by the update rule, or no constraint
  plus a small learning rate, does not make a raw `τ` safe to expose (below), so neither is a
  third option. The proposal is
  the log-parameterization, applied only when `τ` is trainable, through a separate constructor.
  That constructor is not specified in section 7, which lists only the scalar constructor and the
  collection constructor taking `τ` directly. If the owner chooses it, section 7 needs a third
  constructor (or a flag on the second) taking `ρ`, and `getParameters()` gains the
  `"logTimeConstant"` key. Whatever the answer, section 7 never exposes a raw `τ` through
  `getParameters()`: `setParameterUpdate(update)` would hand it to any update, and a step that
  drives it to zero or below makes the dynamics unbounded or the gradient not finite with no
  error raised. Under any answer other than the log-parameterization, `τ` is therefore not
  trainable through `TrajectoryModel` at all, and only its gradient is tested (against
  `TemporalAdjoint`). This has to be answered before step 2 starts, because it decides
  `RatePopulation`'s constructors and parameter keys.
- **Q-E. Recording phase.** Is `recordBeforeStep` acceptable as a second method, or should
  `record` take a phase argument?
- **Q-F. One state collection.** Is restricting `DifferentiableTemporal` to a single state
  collection acceptable until a multi-state differentiable system exists?
- **Q-G. Coupling-matrix gradient.** Should `W` be trainable at all at connectome scale (an
  `n²` accumulation per adjoint step), or is it frozen by default and enabled only for small
  systems, as proposed?
- **Q-H. Checkpointing.** Should checkpointing (step 7) be filed now, or only once a horizon
  exceeds what fits without it? At the connectome plan's horizons the trajectory is under 10 MB.
- **Q-I. Gradient outputs.** Should the drive and initial-state gradients (`∂L/∂u`,
  `∂L/∂r_0`) be part of step 5, as proposed? They are `TrajectoryModel` accessors outside
  `TrainableModel` (4.6), so step 5 uses them only in its finite-difference harness, and no
  `ModelOptimizer` run can consume them. If the implant is composed into one
  `DifferentiableTemporal` (section 10), nothing in this plan needs them beyond that test, and
  step 5 could return parameter gradients only. Should they stay, or should an input-gradient
  member be added to `TrainableModel` for a model chained behind another?
- **Q-J. `RatePopulation` getter compatibility.** Section 7 needs per-unit gain and `τ`. Should
  `getGain()`/`getDecay()` change type (a breaking change to a public API, with only
  `RatePopulationTest` affected in this repository), or stay as deprecated scalar getters
  beside new collection accessors? The latter keeps downstream code compiling but needs a host
  read, or a stored copy of the scalar, to answer a `double` getter.
- **Q-K. Scope of the all-parameters setter.** `Learning.setParameterUpdate(update)` means "this
  update everywhere" for every existing implementation, and 4.4 keeps that meaning, so it also
  enables the coupling matrix's `n²` gradient (Q-G). Is that acceptable, given that a caller who
  wants `W` frozen must then disable it by name? The alternative is for the all-parameters
  setter to skip parameters a system marks as frozen by default. That is cheaper at connectome
  scale, but it gives `Learning` a meaning here that it has nowhere else.
- **Q-L. Copying the caller's drive per pass.** 4.5 copies the drive sequence into an owned
  buffer at the start of each forward, so the forward never reads a collection the caller may
  reuse. That costs a `T × n_in` copy per sample and a second `T × n_in` buffer. The alternative
  is for the forward to read the caller's collection directly and to require, as `CompiledModel`
  does for `G`, that it stays unchanged until the forward completes. With today's synchronous
  submissions both are correct; the copy matters only if passes become asynchronous. Which does
  the owner prefer?
- **Q-M. When the trainable set is fixed.** 4.4 builds the adjoint on the first `submitBackward`
  because `SimulationRunner` builds its step in its constructor, so the trainable set is frozen
  from then on and a later setter throws. That matches `DefaultGradientPropagation`, but rules
  out schedules that unfreeze a parameter partway through training. The alternatives are to
  rebuild the adjoint and its runner when a slot changes (a recompile per change), or to take
  the parameter-to-update map in the `TrajectoryModel` constructor and drop the setters'
  post-construction use. Is the first-backward freeze acceptable?
- **Q-N. How a frozen parameter is recognised.** 4.4 proposes `ParameterUpdate.isEnabled()`
  (default `true`, `false` for `disabled()`), so a slot holding a disabled update costs nothing
  and Q-K's "disable `W` by name" really removes the `n²` accumulation. The alternative keeps
  `ParameterUpdate` unchanged and has `TrajectoryModel` track trainability itself: a slot is
  either unset (frozen, no accumulator) or holds an update, with a separate
  `freeze(name)`/clear operation. That avoids touching a widely implemented interface but means
  `setParameterUpdate(name, ParameterUpdate.disabled())` would still build an accumulator and
  a VJP whose result is discarded. Which does the owner prefer?
- **Q-O. Readouts with inputs other than the state.** 4.3 requires the readout `h` to be a
  function of the state alone, because the sweep restores only the state and the drive, and the
  drive it restores before an injection is one step later than the one the forward paired with
  that readout. Is that restriction acceptable for now? It excludes a trainable decoder inside
  `h` and a readout that reads the drive directly (a feed-through term). Lifting it would mean
  recording and restoring every readout input at the readout times and adding `h`'s own
  parameter VJPs to the injection. Separately, should the constructors reject a readout that
  visibly reads the drive or a parameter (the input-tree check of 4.3), or should the
  restriction stay a documented contract only?
- **Q-P. Who releases the system.** The ownership table at the end of 4.5 has `TrajectoryModel`
  borrow the `DifferentiableTemporal`, its parameter collections and the readout `h`, and release
  only what it allocated, matching `RatePopulation`'s borrowed weights and `SimulationRunner`,
  which never destroys the system it steps. The cost is that a caller wrapping a population in a
  model releases two objects, in order (the model, then the population). The alternative is for
  the model to take ownership and destroy the system with itself, which is simpler for a
  one-model-per-population caller, but it prevents reusing one population across models (for
  example a training model and a separate evaluation runner). Is borrowing acceptable?
- **Q-Q. Where the runners' `dt` comes from.** `SimulationRunner` needs a `dt`, which today only
  feeds `getTimeStep()` and `time()`. 4.5 proposes that the `TrajectoryModel` constructor take it
  from the caller, unchecked against the system's own timestep, which the interface cannot see.
  The alternative is a `double getTimeStep()` on `DifferentiableTemporal`, which makes the two
  agree by construction but requires every differentiable system to name one timestep. Which
  does the owner prefer?
- **Q-R. Host waits under checkpointing.** 4.7 drives each segment's replay from a boundary
  listener, so a checkpointed backward costs about `2T/C` host synchronizations (about `2√T`
  at `C ≈ √T`) and the adjoint's dispatch batches end at every segment. Is that acceptable for
  the horizons Q-H has in mind, with step 7 measuring it? The alternative is to let a
  `SimulationRunner` run be issued as a submission that returns its last completion instead of
  waiting, so the replay could be chained into the adjoint as a boundary input. That is a change
  to `compute/time` beyond this plan, and it would have to follow the asynchronous-submission
  contract (`docs/internals/asynchronous-submission.md`): ordering stays with the receiver, and
  its meaning must not depend on the backend.
- **Q-S. Repeated backward after one forward.** An earlier draft of 4.3 assumed the state
  collection still held `r_T` when a backward began, which holds only when that backward
  directly follows its forward; the first sweep leaves `r_0` there. 4.3 now records `r_T` and
  restores it before the first injection (`n` values), so a second backward after one forward,
  which `CompiledModel` permits, gives the same gradients **provided the first backward's
  updates left the parameters unchanged**. The restore does not snapshot `θ`: after a real
  update the second sweep pairs the old trajectory with the new `θ` (final-state restore, 4.3),
  as a repeated `CompiledModel` backward does today. The alternatives are (a) keep no final
  state and have `submitBackward` reject (with `IllegalStateException`) a call not preceded by
  its own `submitForward`, which saves the `n` values and also excludes the stale-`θ` case, but
  gives `TrajectoryModel` a usage rule `CompiledModel` does not have, and (b) snapshot every
  parameter on each forward and have the VJPs read the snapshot, which makes a repeated backward
  exact but costs a copy of every enabled parameter per sample (`n²` values for `W`) and VJPs
  bound to the copies instead of `getParameters()`. Is the restore, with the parameter caveat
  documented on the class, acceptable?
