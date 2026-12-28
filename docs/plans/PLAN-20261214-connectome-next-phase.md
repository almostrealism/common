---
status: proposed
created: 2026-12-14
closed:
tracker: [b73ce415-f330-4d9a-94be-a0d7df742cc0, d843800e-a708-45de-a67d-5cd94fe60cf4, 341792b9-088d-41c1-897c-94b0cac94c44, ebd6abf9-83c5-4201-8df2-36fde453a79f, 0bf9dc23-377b-4c24-b4d7-1a6b02549a61, 29ff0e92-b829-42b7-aea1-47c00c8ae715, 81a70f1b-bc22-4670-b2d1-56de78108208, 27b10238-1dc4-4a45-a6c9-164d8e66fd1e, 4c16df7b-f9aa-4534-a6bb-6c773963262d, 90d9b25e-b68a-4f6a-b683-3f56faba8808, a0fb9785-2e15-4b09-9951-bfde64b78544, 4d006648-437c-41cc-a9d9-a4d15f84678b, 1c8cf378-09bc-46fd-89df-8573814ecb1a, 91f7092d-c775-47ea-9b7c-2b1cbfaa85eb]
---

# The Next Phase of the Connectome Model-Organism Programme

**Tracker task:** `b73ce415`, "Plan the next phase of the connectome model-organism programme
(options up to an attached transformer)". **Programme plan:** `CONNECTOME_MODEL_ORGANISM.md`.
**Release for the proposed steps:** the release after the one named by the root `pom.xml`
version.

This is a planning document. It changes no code. It records where the programme stands after
Phase 1, assesses each later direction against today's codebase, recommends an ordered next phase
with steps sized for one agent job each, and lists the questions the owner needs to answer before
the steps are marked ready. Every step except S3 is filed as a backlog task; S3 is proposed as
additions to two existing tasks instead (see "Filed tasks").

---

## 1. Where Phase 1 left things

### Delivered

All twelve Phase 1 tasks of the programme plan are closed, along with the follow-ups that the gate
needed.

| Capability | Where | Notes |
|---|---|---|
| Sparse `TraversalOrdering` as kernel input; integer-exact indices on FP32 backends; integer safetensors/protobuf payloads | `base/collect`, `base/code`, `engine/ml` | General platform work. It is what makes 25M-edge CSR arrays exact on Metal. |
| CSR sparse matrix and product (`CompressedRowTraversalOrdering`, `SegmentedWeightedSumComputation`, reached through `matmul`) | `compute/algebra` | Data-dependent row loop. No ELL fallback was needed. |
| CSR transpose over the same memory (`CollectionProducer.transpose()` → `TraversalOrdering.transpose`) and **reduced deltas of the sparse product** for both the input and the stored values (`SegmentedOuterProductComputation`) | `compute/algebra` | The structural vector–Jacobian products that the programme plan listed as "later phase" **already exist** (`CompressedRowDeltaTests`). |
| Event-driven propagation primitive: `MatrixFeatures.scatterProduct` / `scatterAdd` (`SegmentedScatterAddComputation`) with an `AtomicAccumulation` rendered per backend | `compute/algebra`, `base/code` | About 5× faster than the forward product at 0.1–1% activity on Metal (50k × 400 synthetic). **Not wired into `ConnectomeNetwork`.** |
| Counter-based in-kernel random numbers (`CounterRandom`) | `compute/algebra` | Reproducible Poisson drive on every backend. |
| Simulation loop owner `SimulationRunner` | `compute/time` | `record(...)`, boundary inputs, step counter. |
| Spiking population models: `LeakyIntegrateAndFirePopulation` (aggregate), `ExponentialSynapseNeurons` + `PoissonInput` (neuron level, `Block`s) | `domain/graph`, `domain/biology` | Forward only. |
| `RatePopulation` (dense, exponential-Euler, bounded) | `domain/graph` | Every operation in its step has a delta. Nothing trains it yet. |
| Loaders and network: `NeuronConnectome`, `CellTypeConnectome`, `ConnectomeNetwork` (PDSL `connectome_step`, replicas, `meanRates`) | `studio/bioscience` | Shiu et al. constants by default. |
| Ingest and oracle scripts: `connectome_csr.py` (MaleCNS, FlyWire 630/783, synthetic), `male_cns_cell_types.py`, `brian2_reference.py` (`synthetic`, `circuit`, `sugar`, `experiment`) | `studio/bioscience/scripts` | Python tests run in CI. |
| Durable docs | `docs/internals/neuron-level-connectome-simulation.md`, `neural-population-simulation.md`, `simulation-loop-examples.md` | Examples are guarded by `NeuronLevelConnectomeSimulationExamplesTest`. |

### Measured

- **Correctness.** The synthetic connectome matches Brian2 exactly, spike for spike (486
  spikes). The FlyWire 630 sugar circuit matches Brian2's 7,917 spikes to within one FP32 one-step
  shift. Whole-brain rate parity against the authors' `model.run_exp` holds on FlyWire 630 and on
  MaleCNS at 100, 150 and 200 Hz: MN9 within 5%, median relative difference ≤ 1.3%, 90th
  percentile ≤ 4.3% over neurons above 10 Hz (Metal).
- **Negative control.** On FlyWire 630, MN9 stays silent (0.0 Hz). On MaleCNS the control is held
  to selectivity, MN9 at no more than 5% of its sugar rate: measured 2.4% left and 2.2% right. The
  published model ignites about 13k neurons on MaleCNS under any input the size of the sugar set,
  and does so in Brian2 as well. This is a property of the model on that connectome, not a
  platform defect.
- **Throughput** (Mac Studio, M1 Ultra, 128 GB; MaleCNS: 164,506 neurons, 25.1M edges; one
  replica):

  | Backend | Step | Simulated s per wall s | Sparse product |
  |---|---|---|---|
  | Metal FP32 | 8.24 ms | 0.0121 | 7.81 ms (95%), about 39 GB/s |
  | native FP64 | 20.4 ms | 0.0049 | 11.4–11.7 ms; ring write 4.0 ms |

  On Metal, the dense cell-type `RatePopulation` (11,751²) takes 11.4 ms per step. A 30-trial
  MaleCNS experiment with all trials as replicas takes about 9 minutes on Metal; the FlyWire 630
  sugar experiment takes about 8. One simulated second of one MaleCNS brain takes about 82 s of
  wall time. The network's tensors hold about 321 MB in FP32, 94% of it the connectome.
- **Training stack** (for comparison): `CausalLanguageModel`, with 115k parameters, trains from
  scratch on Metal at batch 1 in about 20 minutes for 6,000 steps, and beats its unigram baseline
  by 1.48 bits per byte. Dense layers use reduced vector–Jacobian products. Normalization,
  attention and gated products still contract full Jacobians, which costs gigabytes of temporary
  memory, so the runs need `AR_HARDWARE_MEMORY_SCALE=6`. The fine-tuning feasibility plan
  (`PLAN-20261210-fine-tuning-feasibility.md`) withdrew the earlier "infeasible" verdict for small
  `DiffusionTransformer`s: after three compile defects were fixed, a cold training step takes
  14–21 s and does not grow with embedding width from 8 to 256, and an embed-64 run finishes in
  about 35 s. Production sizes (embed 1024, depth 16) remain unmeasured. A **small** transformer is
  therefore trainable on this platform today, within minutes to tens of minutes per run. A large
  one is unproven.

### Open (already on the tracker)

| Task | State on 2026-12-14 | What it gates |
|---|---|---|
| `064d0c80` MaleCNS calibration (min-count, `w_syn`), criteria registered before any run | **In progress** (`project/malecns-calibration`). Early points: published parameters (point A) fail the activity-count and onset-stability criteria; density-scaled `w_syn` 0.153 (point E) silences the right MN9. | Whether a MaleCNS parameterisation exists that is as sparse as FlyWire. This decides which connectome the learned-component experiments run on (Q1). |
| `8d193a19` segmented weighted-sum kernel bandwidth | Job submitted (`project/connectome-sparse-kernel`) | The cost of every dense-over-CSR product, including the rate model's dense matmul shape. |
| `eccd1bc2` event-driven propagation in the connectome step | Backlog, current release | About 95% of the Metal step. Projected (not measured) at about 0.2 simulated s per wall s on Metal. |
| `b419fa7a` benchmark on CUDA (DGX Spark), OpenCL (AMD Halo), M4 Max, Mac minis | Backlog, no release | Whether the other machines can share the simulation load at all. |
| `9f205a80` `cacheWrite` sweeps the whole ring | Backlog | 21% of the native step. |
| `47023630` stream compaction for the scatter-add | Backlog | Only matters once event-driven is wired in. |
| `ee955a45` `NeuronConnectome.mask(...)` long overflow | Backlog, current release | Any experiment that builds a large input mask through `evaluate()`. |
| `90ee1ce4` profile records issue time, not device time, on Metal/OpenCL | Backlog | Per-kernel breakdowns on GPUs. |
| `5d7712a2` wire `studio/bioscience` into the CI matrix | Ready, current release | CI coverage for everything below. |
| `bcd9f74e` align the connectome types onto the `Graph` hierarchy | Backlog | Design hygiene. Not a blocker. |

### Missing (found in this survey, not yet tracked)

- **No backpropagation through time** for any `Temporal` system. `ModelOptimizer` trains
  feed-forward `Model`s. Nothing runs a recurrent system backward over a stored trajectory.
  `per-pixel-rendering.md` records that unrolling dependent steps into one graph does not compile
  in reasonable time (8 steps did not finish in 10 minutes), so building the full unrolled graph
  is not a fallback either.
- **No surrogate gradient.** The spike and the Poisson draw are comparisons, with zero derivative
  almost everywhere.
- **No silencing, lesion or inhibition-by-stimulation** in `ConnectomeNetwork`. Its `silence`
  field is only a zero drive. Shiu et al.'s silencing experiments, and the programme's "lesion the
  implant's region" control, cannot be expressed.
- **No shuffled-connectome control.** Shiu et al.'s own control, and Phase 3's "degree-preserving
  shuffle", have no tooling.
- **No PDSL `record(...)` / intervention vocabulary.** The programme plan's mapping of PDSL
  interpretability constructs to an implant depends on Phase 3 of
  `PDSL_FOR_RESEARCH_AND_EDUCATION.md`. That plan is in progress and has not reached it.
- **No body bridge.** No NeuroMechFly, MuJoCo or Python-simulator code exists anywhere in the
  repository.

---

## 2. Assessment of each later direction

The machines are the Mac Studio (M1 Ultra, 128 GB; the only one with measurements), the DGX Spark
(CUDA, 128 GB unified memory), the AMD Halo (OpenCL/ROCm; the CI `ar-ci-cl` host) and the Mac
minis. **None of the non-Mac-Studio machines has run the connectome step** (`b419fa7a`). CUDA
breadth for this graph (CSR product, `CounterRandom`, cache ring, atomics) is unverified. The
Mac minis' memory is not recorded anywhere in the repository (Q6). All estimates below are
therefore anchored on the Mac Studio. Anything labelled a projection is not a measurement.

### 2.1 An attached transformer trained on simulated activity

"Attached transformer" covers three distinct things. Their costs differ by orders of magnitude.

**(a) A read-only decoder.** A small causal transformer that sees `C` recorded channels at a
fixed site and predicts a downstream quantity, for example MN9 or descending-neuron rates, a few
bins ahead. This is the "read" half of an interface.

- *Feasibility: high, today.* It is a continuous-input sequence model: a dense input projection
  in place of a token embedding, `MeanSquaredError` (which exists in `engine/optimize`) as the
  loss, and `ModelOptimizer` as the loop. All of its operators are ones the language model
  already trains. It needs no gradient through the brain.
- *Data.* Recorded, binned activity under varied stimuli. `SimulationRunner.record` already writes
  device-side recordings, but it only *samples* a producer every `interval` steps; it does not
  accumulate spikes into bins. Binned rates come from recording the cumulative
  `ExponentialSynapseNeurons.getSpikeCounts()` once per bin and differencing consecutive samples
  (S4). Example: 2,000 one-second trials of FlyWire 630 or MaleCNS, with 10 ms bins and up to 256
  recorded neurons, is about 51M values (about 200 MB). Projected time to simulate it: about
  10 hours on the Mac Studio at today's replica throughput (30 one-second trials per 9 minutes,
  about 0.056 trial-seconds per wall second). If `eccd1bc2` reaches its projected 0.2 simulated s
  per wall s for **one** brain, the same data takes about 10,000 s (2.8 hours) stepping one
  replica at a time. It falls below that only if the event-driven step keeps replicas batched
  (2.3, S3), which is unmeasured, so 2.8 hours is the figure to schedule against. The rate model
  gives the same kind of data far faster.
- *Compute to train.* Each configuration is comparable to the documentation language model: tens
  of minutes on one Mac. A sweep of channel count × site × 3 seeds, about 36 runs, is
  embarrassingly parallel, so it is the natural work for the Mac minis and the DGX Spark once
  `b419fa7a` shows they run the stack.
- *Scientific value: moderate on its own, high as the first curve the programme produces.*
  "Decodable information against channel count and site" is one axis of the deliverable curves.
  With the shuffled-connectome control (2.4) it measures how much of the decodability is due to
  the wiring. It also exercises the training stack on non-text sequences.
- *Risks.* The decoder can learn the stimulus rather than the brain, because the stimulus is
  visible upstream. Mitigation: the recorded site excludes the stimulated neurons, and a
  ridge-regression baseline is reported beside it. Leakage through the stimulated neurons'
  direct partners is not yet controlled (Risk 2, Q13). On MaleCNS under the published
  parameters, the widespread activity regime may make every site trivially informative (Q1).
- *Dependencies.* None hard. `eccd1bc2` and `8d193a19` decide how much data is affordable, and
  `064d0c80` decides which connectome is the substrate.

**(b) A write-only stimulator.** It chooses stimulation on `C` fixed input channels to drive a
target readout.

- *Feasibility: high.* `PopulationOptimizer` (`engine/optimize`), evolutionary over `Temporal`
  systems with a `HealthScore`, is the black-box regime the programme plan wants as its
  comparison arm, and it needs no gradients. On the rate model each evaluation takes milliseconds
  per step. On the spiking model each evaluation is a short simulation, and replicas evaluate a
  generation's members in parallel.
- *Value.* It provides the black-box baseline that every gradient result is compared against.
- *Dependencies.* `eccd1bc2` for the spiking version, and the silencing step (2.4) for lesion
  controls.

**(c) A closed-loop implant trained through the brain.** The transformer reads `C` channels and
writes `C'` channels, with bounded output, and is trained with gradients that pass through the
simulated brain. This is the programme's Phase 3 core.

- *Spiking brain: not feasible in the next phase.* It needs surrogate gradients and
  backpropagation through time. At 0.0121 simulated s per wall s, even one gradient step through a
  second of spiking activity costs minutes of forward time alone. The throughput plan reached the
  same conclusion: "the coarser rate model remains the realistic Phase 3 path unless the
  remainder also shrinks" (the remainder being the 0.43 ms of the step outside the product).
- *Rate brain: feasible after two missing capabilities.* `RatePopulation`'s step is
  differentiable with respect to what it reads from device memory: `matmul` and its dense reduced
  delta, `tanh`, `rectify` and element-wise operations over the weights, the row scale, the rates
  and the input. Its gain and its decay (`exp(-dt / tau)`), however, are `final double` fields
  multiplied into the step as constants, so no delta with respect to them exists; neither does a
  bias term, and the row scale is already taken by the type-size normalisation
  (`CellTypeConnectome.inverseTypeSizes()`). Training gain, bias or time constants therefore first
  needs **trainable parameters on `RatePopulation`** (S7). The larger gap is
  **backpropagation through time for a `Temporal`**. It has to
  record the forward trajectory through `SimulationRunner`, then run an adjoint step backward:
  `λ_{t-1} = (∂r_t/∂r_{t-1})ᵀ λ_t + ∂L/∂r_{t-1}`. Each adjoint step is a reduced delta
  (`ReduceAxis.OUT`) of one compiled forward step, accumulated into parameter gradients. Rough
  cost (a projection): a forward step is 11.4 ms on the 11,751-type matrix, and the adjoint step
  is about 2–3× that, so a 200-step horizon takes about 7–10 s per gradient. A few thousand
  iterations take hours on one Mac Studio. Memory is trivial: 200 × 11,751 states.
- *Architecture risk.* The project rule is that `ModelOptimizer` owns training loops and
  `SimulationRunner` owns simulation loops. A BPTT trainer touches both. The design has to be
  settled before code is written, so it is its own planning step (S6) and needs owner approval
  (Q3).
- *Dependencies.* S6/S7 (BPTT), S8 (a rate model fitted to the spiking model, so that results on
  the rate brain mean something about the spiking one), and S1/S2 for the controls.

### 2.2 Other learned components

| Component | Feasibility | Value | Dependencies |
|---|---|---|---|
| **Trainable cell-type rate model** (Lappalainen-style). Fit per-type gain and bias, and optionally time constants, so that the rate model's responses match the spiking network's per-type mean rates across many stimulus conditions. Hold some conditions out. | High once BPTT exists. A steady-state variant needs only a short unroll. | High. It turns the rate model from an untuned proxy into a calibrated surrogate of the spiking model, and it is the brain that the implant (2.1c) trains through. | S6/S7 (BPTT, and the per-type gain, bias and decay parameters S7 adds, since today's gain and decay are compiled-in constants), and the activity data of S4 as targets. |
| **Learned per-type synaptic scale** in place of the single `w_syn` | Same machinery as above. | Directly relevant to `064d0c80`: if no hand-chosen `w_syn` makes MaleCNS sparse, a fitted per-type scale is the principled alternative. The risk is overfitting a model with no recorded-activity ground truth. | `064d0c80` outcome; S8. |
| **Surrogate gradients for the spiking model** | Medium: a custom delta for the comparison in `ExponentialSynapseNeurons`. | Low in the next phase. Throughput makes spiking BPTT unaffordable, and the rate path answers the same questions first. | `eccd1bc2`, and much more throughput. **Defer.** |
| **Learned emulator of the brain** (a transformer that predicts the next activity of a large population) | Same stack as 2.1a, but with high-dimensional outputs. | Enables a third training regime: implant gradients through an emulator instead of through the brain. It is interesting, but it is a research project in itself. | S4, S5. **Defer** until the decoder curves exist. |
| **Plasticity at mushroom-body synapses** (programme Phase 4) | Low. It needs an ethics decision (the programme's own Ethics section) and a task. | Phase 4. | Owner. **Out of scope** for the next phase. |

### 2.3 Scale and performance

- *State.* Correct everywhere it was run, but slow: 95% of the Metal step is a bandwidth-bound
  product that reads every edge while about 91 of 164,506 neurons spike.
- *Already tracked.* `8d193a19` (kernel) and `eccd1bc2` (event-driven) are the two big levers.
  `9f205a80`, `47023630` and `ee955a45` are the smaller ones. `b419fa7a` adds the other machines.
  One unknown remains for `eccd1bc2`: `scatterProduct` was benchmarked for one activity vector,
  and `ConnectomeNetwork` steps replicas as one batch. The event-driven step must preserve that
  batching. Otherwise replicas, which are the main source of trial throughput today, would be
  lost.
- *Not yet tracked, but recommended:* a **replica-scaling measurement**. Throughput in trial
  seconds per wall second at 1, 8 and 30 replicas, before and after `eccd1bc2`, on every machine
  that runs the step. Everything in 2.1 and 2.2 is priced in trial seconds, not in single-brain
  speed. Together with the batching requirement above, this is S3, which is proposed as an
  addition to two existing tasks rather than as a new task (Q5): the requirement that the
  event-driven step keeps replicas batched goes into `eccd1bc2`, and the measurement on every
  machine goes into `b419fa7a`.
- *Value.* It is an enabler only. Its acceptance is measured, not scientific.
- *Compute.* The CSR connectome is 321 MB, so any of the machines can hold many replicas. The
  CUDA path on the DGX Spark is the main unknown.

### 2.4 New behaviours and experiments (without a body)

| Experiment | Feasibility | Value | Needs |
|---|---|---|---|
| **Shuffled-connectome control.** Shiu et al.'s weight shuffle that preserves the weight distribution (MN9 activated in 100% of real runs and in 1 of 100 shuffled ones), plus a degree-preserving variant. | High. A `connectome_csr.py` option plus a dataset test. | **High.** It is the control every later claim needs, and it is the authors' own control, which the platform has not yet reproduced. | Nothing. |
| **Silencing and inhibitory stimulation.** Shiu et al.'s silencing experiments (silencing a candidate neuron removes MN9 activation), and stimulating one set against another (e.g. bitter against sugar input). | High. A per-neuron mask that zeroes a neuron's outgoing contribution, matching the authors' `model.run_exp` (S2 defines the semantics), in the `connectome_step` path, plus a `brian2_reference.py experiment` option. | High. It is the paper's main prediction mechanism, and it provides the "lesion" control of Phase 3. | Nothing. Parity with Brian2 on the fixtures. |
| **Descending → motor neuron readout on MaleCNS (VNC).** Stimulate a descending type and record leg or neck motor-neuron pools. | Medium. It needs only the identities (from annotations) and an experiment. | Medium-high. It is the first use of what MaleCNS adds over FlyWire (motor neurons), and it is the output side of any later body coupling. | Q1 (MaleCNS parameterisation). |
| **Central-complex heading representation, open loop.** Drive the ring-attractor inputs and test whether the EPG population holds a localised bump after input offset. | Medium. Identities are in the MaleCNS annotations; the converted FlyWire datasets carry none (Q10). The criterion must be fixed before the run. | **High as a gate test for Phase 2.** The programme's Phase 2 gate is "a stable heading representation". Whether the Shiu-parameter model can hold one at all, before any body exists, decides whether Phase 2 needs a different neuron model. A null result here is cheap and very informative. | Q1, S1 for the control. |
| **Closed loop with NeuroMechFly (programme Phase 2)** | Low in the next phase. There is no bridge. A Python bridge's placement may need a new module, which agents may not create. At 0.012 simulated s per wall s, one second of closed loop takes 82 s. The programme's ethics decisions (nociception, plasticity, duration cap) are required "before Phase 2". | High eventually. | Owner decisions (Q4), `eccd1bc2`, and the CX bump result. **Defer.** |

### 2.5 Other datasets

| Dataset | Feasibility | Value | Notes |
|---|---|---|---|
| FlyWire 783 | Already converted (`connectome_csr.py --dataset flywire-783`). | It is the better-reconstructed FlyWire version and includes the optic lobes. Running the sugar experiment on it is cheap. | No new ingest. Recommend it as a secondary substrate. |
| **Larval *Drosophila* whole-brain connectome** (Winding et al., Science 2023; about 3,000 neurons) | High for ingest: a small adjacency table, and it fits a **dense** matrix (about 9M entries). | **High for iteration speed.** A whole, small brain on which every learned-component experiment runs in seconds rather than hours. It is ideal for developing BPTT, the decoder and the implant before moving them to an adult connectome. | The owner must download it, because agents cannot reach external sites. There is no Brian2 reference for the Shiu model on it, so it is a development substrate, not a validation one. Optional step S12. |
| *C. elegans* (302 neurons) | Medium. It needs gap junctions, which the model lacks. | Low for this programme. | Not recommended. |
| MaleCNS per-synapse tables | Feasible (about 22 GB). | Only for spatial detail, which no next-phase step needs. | Not recommended. |
| Recorded fly neural activity (whole-brain imaging) | Low. It needs a large new validation pipeline. | Very high in principle: the only ground truth for the learned components. | Later phase. Flagged in Q7. |

---

## 3. Recommendation

**The next phase is "learn from the simulated brain, read-only first".** Its gate:

> A decoding curve — held-out prediction quality of a downstream readout against recorded
> channel count and site — produced by a small transformer trained on simulated activity, with the
> real connectome compared against its shuffled control and against a linear baseline; and a
> trained rate model of the same brain on which a gradient-trained closed-loop implant is compared
> with a black-box-trained one, under the network-alone and lesion controls (or a
> well-characterised null).

The phase deliberately stays on two substrates that are affordable today: the spiking network for
data, and the cell-type rate model for anything trained through the brain. It defers the body,
surrogate gradients and spiking BPTT until throughput and the CX bump result justify them.

### Order

```
Stage A (parallel; no dependencies on each other)
  [064d0c80 calibration — in flight]   [8d193a19 sparse kernel — in flight]   [eccd1bc2 event-driven]
  S1 shuffled-connectome control        S2 silencing / inhibitory stimulation
  S6 BPTT design (plan only)
Stage B
  S3 replica batching + scaling, folded into eccd1bc2 and b419fa7a (Q5; no task of its own)
  S4 simulated-activity dataset generator           (after S2; scale after eccd1bc2)
  S7 BPTT for RatePopulation                        (after S6 approved; Q11)
  S10 CX heading-bump test                          (after S1; substrate per Q1)
  S11 descending → motor neuron readout on MaleCNS  (after S1; substrate per Q1)
Stage C
  S5a continuous-input decoder transformer          (after S4)
  S5b decoder sweep: channels × site × real/shuffled (after S5a, S1)
  S8 trainable cell-type rate model                 (after S7, S4, S1; Q10)
  S9 black-box stimulation with PopulationOptimizer (after S2; spiking part after eccd1bc2)
Stage D — the phase gate
  S13 closed-loop implant prototype on the trained rate model (after S5a, S8, S9, S1, S2)
Optional
  S12 larval connectome ingest as a fast development substrate (owner download)
```

### Steps

Each step is one agent job. Its acceptance criteria are the "done when" of its tracker task; for
S3, which has no task of its own, they go into the two existing tasks it names once Q5 is
answered. Where a step runs on a full dataset, its test is long-running and excluded from the
pipeline profile, as the existing dataset tests are. A missing dataset fails the test; it never
skips.

**S1 — Shuffled-connectome controls.** Add `--shuffle {weights,degree} --seed s` to
`connectome_csr.py`. The `weights` mode reproduces Shiu et al.: it permutes the stored weights
across edges, which preserves the global weight distribution. The `degree` mode is a
degree-preserving edge swap. Both write new directories with provenance and checksums. Add a
dataset test that runs the FlyWire 630 sugar experiment on N shuffles.
The rate-model controls of S8 and S13 consume a cell-type matrix, which `connectome_csr.py` does
not write: `CellTypeConnectome` loads only the output of `male_cns_cell_types.py`, which
aggregates the MaleCNS release itself. S1 therefore implements the shuffle once, on the neuron-level
edge list, in a helper both scripts import, and gives `male_cns_cell_types.py` the same
`--shuffle {weights,degree} --seed s` options: it aggregates the shuffled edge list to types
exactly as it aggregates the real one, with the same type assignment, sizes and annotations,
and records the shuffle mode and seed in the provenance. The same seed then yields a CSR and a
type matrix of the same shuffled brain. Shuffling the dense type matrix directly is a different,
weaker control and is not used.
*Acceptance:* Python tests prove that the shuffle preserves the stated invariants (weight multiset;
per-neuron in/out degree) and is deterministic per seed, and that the shuffled type matrix equals
the type aggregation of the shuffled CSR edges (on the synthetic dataset, whose neurons carry
types). On FlyWire 630, the dataset test runs the sugar experiment as `ConnectomeNetworkDatasetTest`
runs it (the paper's 21 sugar GRNs at 100 Hz, the same trials as replicas), with these numbers
fixed in the task before any run:
- *Sample.* N = 100 weight shuffles, seeds 0–99, matching the paper's denominator, and 10 real
  runs that differ only in the Poisson seed.
- *Activated.* A run activates MN9 when MN9's trial-averaged rate is at least 5% of its rate in
  the real-connectome Brian2 reference at 100 Hz. This is the relative scale the MaleCNS
  selectivity control already uses (internals page, section 6); an absolute rate is not used,
  for the reason given there.
- *Pass.* MN9 is activated in all 10 real runs, and in at most 5 of the 100 shuffled runs. If
  the true shuffled rate were the paper's 1%, six or more activations would occur with
  probability below 0.1%. A count above 5 is a finding to report and investigate, never a
  bound to raise.
- *Report.* The count of activated shuffled runs with its 95% binomial interval, and the
  distribution of MN9 rates over the shuffles. The `degree` mode is run and reported the same
  way; the paper has no figure for it, so it has no pass bound.

Results are written into the internals page, section 6.
*Cost.* At about 8 minutes per FlyWire 630 sugar experiment on the Mac Studio, 100 shuffles take
about 13 hours per mode, plus the time to write 100 shuffled datasets. That is far beyond the
40-minute limit on a test run an agent may start. The 10 real runs also exceed it, at about
80 minutes, because each run already uses all 30 replicas. The agent's job therefore ends with
the Python invariant tests passing and the dataset test passing on one real run and a few
shuffles (for example, 3), about 32 minutes in one run. The 100-shuffle, 10-real-run result is a
long-running test, excluded from the pipeline profile like the existing dataset tests, and
someone with the machine time runs it (Q12). S1 is not done until that result is recorded.

**S2 — Silencing and opposing stimulation in `ConnectomeNetwork`.** Add a per-neuron silencing
mask and support for two stimulated sets at different rates. Add the matching options to
`brian2_reference.py experiment`, which today passes only `neu_exc` to the authors'
`model.run_exp`. Place general pieces by the generality ladder: a mask on a population belongs
with the neuron model, not with the connectome loader.
*Semantics.* There are two ways to silence a neuron, and they are not equivalent. (i) *Output
silencing* zeroes the neuron's outgoing synaptic contribution: the neuron still integrates its
input and may still spike, and those spikes are counted by `getSpikeCounts()` and `meanRates`,
but none of them reaches a postsynaptic neuron. (ii) *Clamping* holds the membrane below
threshold, so the neuron never spikes and its own count is zero. Downstream activity is the same
under both; the silenced neurons' own spike counts differ. S2 implements the authors' semantics.
As recalled from the published `model.py`, that is (i): silencing sets the weights of the
silenced neurons' outgoing synapses to zero. The checkout is not in this repository, so S2 first
confirms this in the `model.py` whose checksum `brian2_reference.py` records, and states the
result in its javadoc. If the authors clamp instead, S2 implements (ii), and S13 is revised to
match (see below). Under (i), every comparison against Brian2, including the spike-for-spike
fixture, includes the silenced neurons and their spikes, exactly as Brian2's spike table does.
Any readout that should show a silenced neuron as inactive excludes it explicitly; it does not
read its rate as zero. In S2 the mask is shared by every replica. Per-replica masks are part of
S4's per-replica protocol question, not S2.
*Acceptance:* the synthetic fixture with a silenced set matches Brian2 spike for spike, as a
committed fixture run in CI. The silenced set includes at least one neuron that spikes while
silenced, so that the test tells (i) from (ii). On FlyWire 630, one silencing experiment and one
sugar-plus-second-set experiment from the authors' own model match `model.run_exp` within the
existing rate tolerances.

**S3 — Replica batching and scaling (no task of its own).** S3 is not filed as a task. It is
proposed as additions to two existing tasks (Q5). In `eccd1bc2`: the event-driven step keeps
the replicas of one `ConnectomeNetwork` in one batch, as the dense step does. In `b419fa7a`: the
throughput in trial seconds per wall second at 1, 8 and 30 replicas, before and after `eccd1bc2`,
on every machine that runs the step (2.3). Until the owner answers Q5, neither tracker
description carries these additions.
*Acceptance:* `eccd1bc2` reports per-replica spike counts that equal those of separate
single-replica runs, and its throughput at 30 replicas; `b419fa7a` reports the 1/8/30-replica
table per machine.

**S4 — Simulated-activity dataset generator.** A `studio/bioscience` type that runs a
`ConnectomeNetwork` (or a `RatePopulation`) under a seeded, randomised stimulus protocol:
randomly chosen sensory types, rates and onsets drawn from a declared distribution. It produces
binned rates for a declared neuron set, and the stimulus per bin, and writes safetensors plus a
manifest (connectome checksum, seed, protocol, bins, recorded identities). Replicas carry trials.
`ConnectomeNetwork` cannot run such a protocol today. Its stimulated set is fixed at
construction and repeated identically over every replica; its Poisson rate is fixed (the kick
probability in `PoissonInput` is a constructor-time constant); it has no onset; and its optional
drive schedule is shared by every replica and adds deterministic kicks, not Poisson ones.
`meanRates` varies only the Poisson seed. S4 must therefore add the missing capability and say
where it goes: per-replica targets and per-replica rates (or a per-replica rate tensor read by
`PoissonInput`), and an onset, placed with `PoissonInput` and the network rather than in the
generator. The fallback, which needs no new capability, is one condition per pass with the
replicas as repeats of it; it costs the replica batching whenever conditions outnumber repeats,
and S4 states which it chose.
`SimulationRunner.record` samples a producer at a fixed interval and does not aggregate, so the
binning is explicit: record the selected entries of the cumulative spike counter
(`ExponentialSynapseNeurons.getSpikeCounts()`, which is reset by the population's setup) with an
interval of one bin, so that sample `k` is the count after bin `k`; then, once the pass's buffer
is read, form per-bin counts as the difference of consecutive samples (the first sample against
zero) and divide by the bin width. The differencing is a producer over the read buffer (two
offset views subtracted), not a host loop. For a `RatePopulation`, the rate itself is sampled
(or a running per-bin sum, if bin averages rather than end-of-bin values are wanted; the step
declares which). No `.evaluate()` runs inside the loop; the recording is read once per pass.
*Acceptance:* a CI test on the sugar-circuit fixture shows the output is deterministic per seed;
that the per-bin counts of each recorded neuron sum to its total from `getSpikeCounts()` at the
end of the trial; that, for the one protocol `meanRates` can express (a single fixed
stimulated set at a single rate from step zero, varied only by seed), the binned rates averaged
over bins and trials equal `meanRates` for the same seeds; that, if S4 takes the per-replica
route, a randomized protocol with per-replica conditions gives each replica the same counts as
a separate single-condition run with that replica's set, rate, onset and seed (the reference for
the protocol `meanRates` cannot express); and, on a short run with a single-step bin, that the
per-bin counts equal the spikes recorded step by step. A long-running test generates at least 2,000
trial-seconds on the chosen substrate and records the throughput.

**S5a — Continuous-input decoder transformer.** A `Model` (a `...Model` extending the model type)
with a configuration extending the existing transformer configuration. It has a dense input
projection over `C` channels, causal attention blocks, and a regression head predicting a target
set `k` bins ahead. It is trained by `ModelOptimizer` with `MeanSquaredError`. Any missing piece
of the continuous-input path goes into `engine/ml` (general), not `studio/bioscience`. A ridge
regression on the same windows is the baseline.
*Acceptance:* a CI test on a small committed slice of S4 data, where loss falls and gradients
match finite differences on a miniature configuration. A long-running run on the full S4 data
reports held-out R² against the baseline.

**S5b — Decoder sweep: the first programme curve.** Sweep channel count over {4, 16, 64, 256},
three sites (sensory-adjacent, premotor, random, always excluding stimulated neurons), real
against weight-shuffled connectome (S1), with 3 seeds each. Whether the sites also exclude the
stimulated neurons' direct partners, and whether a stimulus-only baseline is added, is Q13.
*Acceptance:* a table and plot of held-out R² against channels per site and connectome, with
seed spread, written to an internals page. The step is done whether the result is positive or
null, as long as the null is characterised.

**S6 — BPTT for `Temporal` systems: design plan.** A plan document, with no code, that settles:
where the trajectory is stored (a `SimulationRunner` recording); how the adjoint step is formed
(the reduced delta of one compiled step, `ReduceAxis.OUT`); how parameter gradients accumulate;
checkpointing for long horizons; how the work sits under `ModelOptimizer`'s ownership of training
loops and `SimulationRunner`'s ownership of simulation loops without breaking either rule; which
module it belongs in; which `RatePopulation` quantities become trainable parameters and how
(below); and the validation method (finite differences on a small population).
*Acceptance:* the plan is approved by the owner (Q3).

**S7 — BPTT for `RatePopulation`.** Implement S6's design. Today only the weights, the row scale,
the rates and the input are read from device memory by the step; the gain and the decay are
`final double` constants compiled into the kernel, and there is no bias. S8 fits per-type gain and
bias and optionally per-type time constants, so S7 also makes these parameters of the step: a gain
of `n` values (or one value) and a bias of `n` values, read as collections, and optionally a
decay of `n` values. The existing scalar constructor keeps its behaviour (a uniform gain, zero
bias), so the committed `CellTypeRateChecks` fixtures are unaffected. The row scale is not reused
as the per-type gain: `CellTypeRateChecks` builds the model with
`CellTypeConnectome.inverseTypeSizes()` as the row scale, and that normalisation stays separate
from the fitted gain.
*Acceptance:* gradients with respect to the weights, row scale, per-type gain, bias and input
(and decay, if S7 adds it) agree with central finite differences on a small population over
horizons of 1, 10 and 100 steps, on native and Metal. A model built through the scalar constructor
gives the same rates as before on the 250-type sugar-circuit fixture
(`CellTypeSugarCircuitTest`). A 200-step gradient on that fixture is timed and recorded.

**S8 — Trainable cell-type rate model.** Fit per-type gain and bias, and optionally per-type time
constants and a per-type synaptic scale, so that the rate model's per-type rates match the spiking
network's per-type mean rates (from S4) over a training set of stimulus conditions. Report on
held-out conditions.
*Acceptance:* held-out per-type rate error against the untuned rate model and against a
shuffled-connectome rate model fitted the same way. The criteria are fixed before the run.

**S9 — Black-box stimulation (write-only).** Use `PopulationOptimizer` to choose stimulation
patterns on `C` fixed input channels that drive a target readout (a descending neuron, or MN9
without sugar input). Run it first on the rate model and then on the spiking network.
*Acceptance:* the optimised stimulation beats random stimulation of the same channel budget on
held-out seeds, on both substrates. Report the curve of readout against channel budget.

**S10 — Central-complex heading-bump test (open loop).** Identify EPG, PEN and Δ7 populations from
the annotations. Fix the criteria before any run: bump width, persistence after input offset, and
whether the bump shifts under PEN asymmetry. Run on the chosen substrate and on its shuffled
control.
*Acceptance:* a pass or fail against the registered criteria, written up. A fail is a valid
result, and it is the input to the Phase 2 decision (Q4).

**S11 — Descending → motor-neuron readout on MaleCNS.** Stimulate a small set of descending types
and record the leg or neck motor-neuron pools. Report which motor pools each descending type
recruits, against the shuffled control.
*Acceptance:* a recruitment table with real-against-shuffled significance, with criteria fixed in
advance. It must state which MaleCNS parameterisation was used (Q1).

**S12 (optional) — Larval *Drosophila* connectome ingest.** A `connectome_csr.py` dataset for the
Winding et al. whole-brain connectome, with spot checks and a `NeuronConnectomeTest`-style loader
test, and a dense `RatePopulation` built on it.
*Acceptance:* the converted directory validates against its spot checks. One spiking and one rate
run finish, with throughput recorded. *Blocked on the owner downloading the data.*

**S13 — Closed-loop implant prototype on the trained rate model (the phase gate).** A small
transformer reads `C` rate-model types and writes bounded input to `C'` types, at fixed sites. The
task is to hold a target readout at a commanded level. It is trained (i) by gradients through the
trained rate model of S8, using S7, and (ii) by `PopulationOptimizer`, as in S9. The controls
are: the network alone with identical inputs and outputs; the shuffled connectome (S1); and the
connected region lesioned.
The lesion control cannot reuse S2 directly. S2's mask is per neuron and lives in the spiking
`connectome_step` path; `RatePopulation` has one unit per cell type and no mask at all. S13
therefore adds a per-type lesion to the rate model and fixes its mapping from S2's neuron set
before any run: a type is lesioned (its output held at zero) when every one of its neurons is in
the silenced set, and the implant's lesioned region is chosen as whole types so that this is the
only case the control uses. Partial silencing of a type (scaling the type's output by its
surviving fraction) is not used for any result; it is Q9. `CellTypeConnectome`'s matrix sums
the synapse counts of a type's members, so that scaling is right only if the silenced neurons
carry an average share of their type's synapses, which the type matrix cannot check. The spiking
side of the comparison silences the same whole types through S2's mask, so the two substrates
lesion the same neurons. Both lesions remove output, which is S2's output silencing (i). Under
(i), a silenced spiking neuron can still fire, while a lesioned rate-model type has rate zero.
The lesion control therefore compares only the readout and the unlesioned types, never the
lesioned types' own activity. If S2 finds that the authors clamp instead (ii), the rate-model
lesion still holds the type's output at zero, and that rule is unchanged.
*Acceptance:* task error for each regime and control, over at least 3 seeds, with the gradient
against black-box gap reported. A characterised null is a valid outcome.

### What this phase does not do

- No body or NeuroMechFly bridge (programme Phase 2).
- No surrogate gradients and no spiking BPTT.
- No plasticity.
- No new Maven module. If a body bridge or a dedicated connectome module becomes necessary, the
  owner creates it (Q4).
- No change to the Phase 1 gate tests or their tolerances.

---

## 4. Risks

1. **Substrate choice.** If `064d0c80` finds no parameterisation that makes MaleCNS sparse, every
   MaleCNS experiment runs in a regime where much of the brain is active, and decoding results on
   it may be trivially positive. Mitigation: run the learned-component steps on FlyWire 630/783
   first, and use MaleCNS where its VNC is the point (S11). This mitigation covers only the
   spiking steps (S4, S5a/b, S10). The cell-type rate model exists only for MaleCNS:
   `male_cns_cell_types.py` reads the MaleCNS release, and `connectome_csr.py` writes empty type
   annotations for the FlyWire datasets. S7, S8 and S13 therefore run on MaleCNS whatever Q1
   decides, unless a FlyWire cell-type aggregation is added first (Q10). The same gap affects S10
   on FlyWire, whose EPG, PEN and Δ7 identities are not in the converted data.
2. **Stimulus leakage.** Decoders that see stimulated neurons, or their immediate partners, learn
   the stimulus. Mitigation as the steps stand: S5b's sites exclude the stimulated neurons, and
   the ridge baseline is reported beside the transformer. Neither addresses the immediate
   partners. The ridge baseline is fed the same recorded channels, so it measures only the gain
   from nonlinearity, not leakage. Whether S5b also excludes the stimulated neurons' direct
   postsynaptic partners, and whether it adds a stimulus-only baseline (the same target predicted
   from the per-bin stimulus S4 already writes), is open (Q13).
3. **The rate model is not the spiking model.** Implant results on the rate brain transfer only if
   S8 makes the rate model a faithful surrogate. S8's held-out error is the guard. If it is poor,
   S13's result is about the rate model, and must be stated as such.
4. **BPTT design against the loop-ownership rules.** Mitigation: S6 is a separate planning step
   with owner approval before S7.
5. **Throughput on the other machines is unknown.** If CUDA or OpenCL cannot run the connectome
   step, all simulation load lands on the Mac Studio. Mitigation: `b419fa7a` runs early, and the
   rate model and the larval substrate (S12) are cheap enough to run anywhere.
6. **Training-stack memory.** Attention and normalization gradients still contract full
   Jacobians. A decoder with long windows or wide embeddings can exhaust device memory.
   Mitigation: start S5a at the documentation language model's scale (embed 64, depth 2, context
   64), which is known to train.

---

## 5. Open questions for the owner

1. **Substrate.** Which connectome is primary for the learned-component steps: FlyWire 630/783
   (sparse regime, validated), or MaleCNS under whatever `064d0c80` concludes? The recommendation
   is FlyWire first, MaleCNS for the VNC.
2. **Decoder target.** Is MN9 (the validated readout) the right first target, or should the first
   curve target descending neurons, as the output side of a future body?
3. **BPTT placement.** Is a BPTT trainer for `Temporal` systems acceptable under the
   loop-ownership rules if `ModelOptimizer` owns the outer loop and `SimulationRunner` owns the
   forward and adjoint stepping? S6 proposes the details. The owner decides.
4. **Phase 2 timing.** Should the body (NeuroMechFly) wait for the CX bump result (S10) and for
   `eccd1bc2`, as recommended? The programme's ethics decisions (nociception, plasticity, a cap on
   duration) are required before Phase 2 in any case. Where would a Python bridge live, given
   that agents cannot create modules?
5. **Replica scaling.** Should the replica-scaling measurement and the "event-driven keeps replicas
   batched" requirement be added to `eccd1bc2` and `b419fa7a`, rather than filed as a new task?
   And should `b419fa7a`, which has no release, move into the release with this phase?
6. **Machines.** What memory do the Mac minis have, and are the DGX Spark and the AMD Halo
   available to agents for long simulation runs, or only as CI runners?
7. **Ground truth.** Is validating any learned component against recorded fly activity in scope
   for a later phase? If so, which dataset? It is the only check that is not a model checking a
   model.
8. **Larval connectome.** Should S12 be pursued? It needs the data downloaded to the shared model
   directory.
9. **Lesions on the rate model.** S13 restricts the rate-model lesion control to whole cell
   types, because a type is a single unit there. Is that restriction acceptable, or does the
   programme need partial-type lesions (for example, silencing one identified neuron of a large
   type)? If it does, the rate model needs a defined partial-lesion rule (output scaled by the
   surviving fraction, or the type split into silenced and surviving sub-types), and that rule
   would need its own validation against the spiking network under S2's mask.
10. **Rate-model substrate.** The rate path (S7, S8, S13) has a cell-type matrix only for
    MaleCNS, and the converted FlyWire datasets carry no cell types (Risk 1). If FlyWire is the
    primary substrate (Q1), should a step be added that ingests FlyWire cell-type annotations and
    aggregates FlyWire to a type matrix (a FlyWire mode of `male_cns_cell_types.py`, or a type
    column in `connectome_csr.py`'s FlyWire output)? Otherwise S8 fits a MaleCNS rate model to
    MaleCNS spiking data, which puts the phase gate on the substrate Risk 1 warns about.
11. **Trainable rate-model parameters.** S7 makes `RatePopulation`'s gain, a new bias and
    optionally its decay into parameters read from device memory, because today they are
    compile-time constants with no gradient. `RatePopulation` lives in `domain/graph` and is
    general, so the change is proposed on that class rather than on a subclass in
    `studio/bioscience`. Is changing that class acceptable? And is per-type gain plus bias the
    parameterisation S8 should fit, or does the owner want per-type time constants from the
    start, which makes the decay a parameter too?
12. **Shuffle count and who runs it.** S1 fixes N = 100 weight shuffles, an activation
    threshold of 5% of MN9's real-connectome rate, and a pass bound of at most 5 activated
    shuffles. Are those the right numbers? The full run takes about 13 hours per shuffle mode on
    the Mac Studio, which no agent test run may take. Who runs it, and on which machine? Or
    should S1 accept fewer shuffles until `eccd1bc2` makes the step cheaper? A smaller sample
    cannot simply scale the bound: at 30 shuffles, 5 × 30/100 = 1.5 gives a bound of 1 or 2,
    which a true 1% shuffled rate exceeds about 4% or 0.3% of the time. The bound that keeps the same guarantee
    as S1 (a true 1% rate fails with probability below 0.1%) is at most 3 of 30 (about 0.02%).
13. **Leakage controls for the decoder.** S5b excludes the stimulated neurons from every site,
    but not their direct postsynaptic partners, and its only baseline (ridge regression on the
    same channels) cannot separate decoding of the brain from decoding of the stimulus (Risk 2).
    Should S5b also exclude one-hop partners of the stimulated set, and report a stimulus-only
    baseline, with the decoder's result stated as its margin over that baseline? Both are cheap,
    since S4 records the stimulus per bin; one-hop exclusion shrinks the sensory-adjacent site,
    which may then need to be redefined.

---

## 6. Filed tasks

Every step above except S3 is filed as a backlog task in the release after the current one. None
is marked ready. Blockers are stated in each task's description rather than set as tracker
blockers, which only a planner may set, so the owner can adjust the order on approval.

The task descriptions were written with the first draft of this plan, and review has since
changed S1 (the shared shuffle helper, the `male_cns_cell_types.py --shuffle` options, and the
fixed sample size, activation threshold and pass bound), S2
(output silencing as the authors define it, and a fixture that tells it apart from clamping), S4
(the per-replica protocol gap and the binning by differenced spike counts), S7 (trainable gain,
bias and optional decay, and the scalar-constructor regression check), S8 (its dependency on S1
and Q10) and S13 (the whole-type lesion on the rate model). Their tracker descriptions do not yet
carry those changes; S7's, for example, still asks for a gain gradient that today's
`RatePopulation` cannot produce. Only a planner may edit them. **Where a description and this
plan differ, the plan is authoritative**, and each of those six descriptions is to be brought in
line with it before the task is marked ready.

| Step | Task | Depends on |
|---|---|---|
| S1 shuffled-connectome controls | `d843800e` | — |
| S2 silencing and opposing stimulation | `341792b9` | — |
| S4 simulated-activity dataset generator | `ebd6abf9` | S2 for silencing protocols; scale from `eccd1bc2`, `8d193a19` |
| S5a continuous-input decoder transformer | `0bf9dc23` | S4 |
| S5b decoder sweep | `29ff0e92` | S5a, S1 |
| S6 BPTT design plan | `81a70f1b` | — |
| S7 BPTT for `RatePopulation` | `27b10238` | S6 approved; Q11 |
| S8 trainable cell-type rate model | `4c16df7b` | S7, S4; S1 for its shuffled-control type matrix; Q10 |
| S9 black-box stimulation | `90d9b25e` | S2; spiking part after `eccd1bc2` |
| S10 CX heading-bump test | `a0fb9785` | S1; Q1 / `064d0c80` |
| S11 descending → motor-neuron readout | `4d006648` | S1; Q1 / `064d0c80`; `ee955a45` if large masks |
| S12 larval connectome ingest (optional) | `1c8cf378` | owner download |
| S13 closed-loop implant prototype (gate) | `91f7092d` | S5a, S8, S9, S1, S2 |
