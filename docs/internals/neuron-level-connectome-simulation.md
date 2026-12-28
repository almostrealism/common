# Simulating a Neuron-Level Connectome

This page follows one capability end to end: loading a real brain circuit as a signed
compressed-sparse-row connectome, and running a spiking simulation of leaky integrate-and-fire
neurons with exponentially decaying synaptic potentials (in millivolts, not conductances) over it that
reproduces, spike for spike, a Brian2 reference run of the same circuit under the same inputs. With
its default constants the network's equations are those of the whole-brain model of Shiu et al.
(2024), "A Drosophila computational brain model reveals sensorimotor processing", which its authors
simulate with Brian2; the committed fixtures validate the platform against Brian2 on that model's
equations at test scale, while reproducing the full published whole-brain experiment is larger,
rate-based work on the curated datasets (section 7). Each piece has thorough Javadoc; this page
shows how the pieces fit together, from a dataset on disk to a recorded raster.

This is a different, finer model than the one in
[Simulating a Spiking Neural Population](neural-population-simulation.md). That page is the
**aggregate** path: a `LeakyIntegrateAndFirePopulation` or `RatePopulation`, where one collection
stands for a whole population's state and connectivity is a dense matrix. This page is the
**neuron-level** path: every neuron of a named connectome is one unit, every stored synapse is one
edge of a sparse matrix, and the connectivity is the measured wiring of a brain. Read the
population page first for the shared machinery — device-resident state, the ring-buffer delay, the
exact-exponential LIF step, the reproducible `CounterRandom` drive, and `SimulationRunner` as the
loop owner — which this page links rather than restates.

The worked example is `NeuronLevelConnectomeSimulationExamplesTest` in `studio/bioscience`
(`org.almostrealism.bioscience.connectome.test`). Code blocks on this page are taken from that test
unless they are marked as fragments. The test asserts every quantitative claim the page makes on
the committed synthetic connectome, so the page cannot silently drift from the code.

---

## 1. What the model is and where each part lives

The subsystem spans four modules, each holding the part that matches its place in the stack:

| Part | Module | Classes / files |
|---|---|---|
| The CSR ordering and the sparse product | `compute/algebra` (`org.almostrealism.collect`) | `CompressedRowTraversalOrdering`, the `matmul` lowering |
| The loop that steps the network forward | `compute/time` (`org.almostrealism.time`) | `SimulationRunner`, `Temporal` |
| The neuron and the Poisson-input `Block`s | `domain/biology` (`org.almostrealism.biology.neuron`) | `ExponentialSynapseNeurons`, `PoissonInput` |
| The connectome loader, the network, the PDSL step and the ingest scripts | `studio/bioscience` (`org.almostrealism.bioscience.connectome`, `scripts/`) | `NeuronConnectome`, `ConnectomeNetwork`, `/pdsl/connectome.pdsl`, `connectome_csr.py`, `brian2_reference.py` |

The split follows the "what does not belong here" rule of the module READMEs. A general sparse or
tensor operation belongs in `compute/`, where every domain can use it, so the compressed-sparse-row
ordering and the product that reads it live there. A biological model that needs neither `ar-ml`
nor a third-party data format belongs in `domain/biology`, where lower layers can use it — so the
neuron and the Poisson input, which are pure dynamics, live there as `Block`s. Code that reads a
third-party connectome format through the engine's tensor machinery, or composes a whole network,
belongs in `studio/bioscience`, which depends on both `ar-biology` and `ar-ml`. No model owns the
loop that drives it: that loop belongs to `SimulationRunner` in `compute/time`.

The neuron and the Poisson input are Java types rather than PDSL primitives because their dynamics
need comparisons (threshold, refractory) and persistent state (membrane, synapse, countdown) that
PDSL cannot express yet. As `Block`s they are still placed in a PDSL pipe by naming them
(section 4), so the network around them is composed in PDSL even though its two innermost stages
are Java.

---

## 2. The CSR connectome representation

`connectome_csr.py` reduces every supported dataset — MaleCNS, the FlyWire snapshots distributed
with Shiu et al. (2024), and a small synthetic connectome drawn from a fixed seed — to one form, so
one Java loader reads them all. For `N` neurons and `E` stored edges it writes a directory holding
a tensor file and a neuron table, which together are the connectome, plus metadata and provenance
files:

- `connectome.safetensors`, read through `StateDictionary`, holding
  - `row_offsets` (`[N + 1]`): where each postsynaptic neuron's edges begin and end,
  - `presynaptic` (`[E]`): the presynaptic neuron of each stored edge,
  - `weights` (`[E]`): the presynaptic neuron's sign times the synapse count, and
  - `signs` (`[N]`): +1 or -1 per neuron (inhibitory neurons carry -1);
- `neurons.tsv`: a header line, then the body id, type, superclass, class, predicted
  transmitter and side of every neuron, tab-separated, in index order. The side is `L`, `R` or `M`
  (midline): the soma side, or for a sensory neuron, whose soma lies outside the nervous system,
  the side its axon enters on; FlyWire's tables carry no side, so it is empty there. Body ids are kept out of the tensors
  because FlyWire root ids exceed the `2^53` a tensor value holds exactly;
- `connectome.json`: the dataset, the filters, the sign rule and the totals (neurons, edges,
  synapses);
- `spot-checks.json`: the degrees, synapse totals and strongest partners of selected neurons,
  recomputed from the source table by body id;
- `README.md` and `SHA256SUMS`: the provenance and construction of the directory, and the checksum
  of every file in it.

`NeuronConnectome` reads only the first two; the loader tests read the metadata and spot checks
(see the end of this section).

Rows are **postsynaptic** neurons. The matrix is therefore `W[post, pre] = sign(pre) * count`, and
the summed signed synaptic input arriving at every neuron is the product `W s` of the matrix and
the spike vector `s`. `NeuronConnectome.getWeights()` returns this `W` as an `[N, N]`
`PackedCollection` whose shape carries a `CompressedRowTraversalOrdering` and whose memory holds
only the `E` stored entries. `matmul` recognises such a matrix — when its ordering enumerates its
rows — and compiles it to a sparse product that visits only the stored synapses, so

```java
matmul(cp(connectome.getWeights()), spikes)
```

is the summed signed synapse count arriving at every neuron, computed without ever forming a dense
`[N, N]` matrix. At connectome scale that matters: a dense `166k x 166k` FP32 MaleCNS matrix would
be about 110 GB, while the stored edges are a few hundred megabytes. The compressed-sparse-row
layout, and how an ordered collection is read as a kernel input, are described in
[Shape and Traversal](shape-and-traversal.md#indexset-and-traversalordering) and
[Dynamic Indexing](dynamic-indexing.md#sparse-matrices-compressed-sparse-row-ordering); this page
relies on them rather than re-deriving them.

### Event-driven propagation

The forward product visits every stored synapse each step, whether or not its presynaptic neuron
fired. When few neurons spike, `MatrixFeatures.scatterProduct` computes the same vector from the
spiking neurons alone: given the **source-major** matrix `transpose(W)`, whose rows list each
presynaptic neuron's *outgoing* edges, it launches one kernel thread per presynaptic neuron, and
each active one adds its outgoing weights into its targets.

```java
OperationList propagate = scatterProduct(p(input), cp(outgoing), spikes);  // outgoing = transpose(W)
```

Two firing neurons may share a target, so every addition is an atomic accumulation
(`io.almostrealism.code.AtomicAccumulation`, rendered by each backend's
`LanguageOperations.atomicAccumulation`: a native atomic add on Metal and CUDA, a compare-and-swap
loop on OpenCL and in native code; a backend that cannot express one refuses). The returned list
first resets `input` to zero in place and then scatters, as two separately dispatched operations,
because a kernel cannot order one thread's reset before another thread's addition. The scatter is
an isolation target, so a compiling list the product is flattened into keeps the two in separate
kernels once optimized; such a list must be optimized before it is run. `scatterAdd` is the
scatter alone, which adds into what the destination holds. The order of concurrent additions is
undefined, so the result equals `W s` exactly when every partial sum is exactly representable —
as it is for the integer weights and a binary spike vector while sums stay below `2^24` at
FP32 — and to within rounding otherwise. Neither path is selected automatically: `matmul` always
takes the forward product, and a caller that knows its activity is sparse chooses
`scatterProduct`. On Metal, with 50,000 neurons and 400 synapses each, the event-driven step is
about five times faster at 0.1–1% activity and loses to the forward product once between a
quarter and a half of the neurons fire.

`NeuronConnectome` knows the file layout and nothing about dynamics. It owns the loaded tensors and
the index collections of the ordering, exposes the body id and annotations of every neuron
(`getBodyId`, `getType`, `getSide`, `indexOf`, `indicesOfType`), builds an input-set `mask(...)` over a chosen
handful of neurons, and releases its native state in `destroy()`. `NeuronConnectomeTest` and
`NeuronConnectomeChecks` validate a loaded connectome against the totals and spot checks the script
records beside it.

---

## 3. The neuron model

`ExponentialSynapseNeurons` (`domain/biology`) is a population of leaky integrate-and-fire neurons
whose synaptic potential decays exponentially. Each neuron has a membrane potential `v` and a
synaptic potential `g`:

```
dv/dt = (v0 - v + g) / tauMembrane
dg/dt = -g / tauSynapse
```

The step advances this coupled linear system by its **exact propagator** over one step, not by a
forward-Euler approximation:

```
v <- v0 + (v - v0) * dm + g * k
g <- g * ds
```

with `dm = exp(-dt / tauMembrane)`, `ds = exp(-dt / tauSynapse)` and
`k = tauSynapse / (tauSynapse - tauMembrane) * (ds - dm)`, all computed once in the constructor.

As a `Block` its input is `2 * count` values: the first `count` are membrane kicks (an external
drive, such as a Poisson input) added to `v`, and the second `count` are the weighted spikes
arriving from the network, added to `g`. One step is a list of element-local assignments over
device-resident state, in the order of a Brian2 time step — state update, threshold, input, reset:

1. the refractory countdown decreases by one, stopping at zero; a neuron whose countdown is zero is
   **active**;
2. an active neuron advances by the exact propagator above;
3. an active neuron whose `v` exceeds the threshold spikes;
4. the input of an active neuron is added (the kick to `v`, the synaptic input to `g`); a
   refractory neuron's input is **discarded**, as Brian2 discards input to a variable it holds
   during refractoriness;
5. a neuron that spiked is reset: `v` to the reset potential, `g` to zero, and its countdown to the
   refractory period in steps;
6. each spike is added to the neuron's spike count.

The refractory period in steps is computed the way Brian2 converts a duration to steps,
`(int) ((period + 1e-3 * dt) / dt)`, and a neuron spiking at step `s` is held through steps `s + 1`
to `s + period - 1`. `exemptFromRefractoryPeriod(mask)` removes the period for a chosen set of
neurons: a spike never holds them, which is how Brian2 models a neuron under a Poisson drive. The
population owns its state but not the loop; `setup()` returns every neuron to rest with no spikes
counted. `silenceOutput(mask)` silences a chosen set of neurons the way Shiu et al.'s model does
(section 5): they are stepped, spike and are counted as before, but the spike vector the block
pushes on is zero for them, so nothing downstream receives their spikes. The step is forward-only: a spike is a comparison, so there is no gradient through it (the
same limit the population page states).

With the model's default constants `ConnectomeNetwork` fills these parameters with the values of
Shiu et al. (2024), in milliseconds and millivolts:

| Constant | Value | Meaning |
|---|---|---|
| `DT` | 0.1 ms | step duration |
| `REST_POTENTIAL` / `RESET_POTENTIAL` | -52 mV | resting and reset potential |
| `THRESHOLD_POTENTIAL` | -45 mV | spike threshold |
| `MEMBRANE_TIME` | 20 ms | membrane time constant |
| `SYNAPTIC_TIME` | 5 ms | synaptic time constant |
| `REFRACTORY_PERIOD` | 2.2 ms | refractory period |
| `DELAY` | 1.8 ms | synaptic delay |
| `SYNAPSE_WEIGHT` | 0.275 mV | the synaptic potential of one synapse |
| `POISSON_SYNAPSES` | 250 | one Poisson spike kicks the membrane by this times the synapse weight (68.75 mV at `SYNAPSE_WEIGHT`) |

---

## 4. One connectome step

One network step is the PDSL layer `connectome_step` in `/pdsl/connectome.pdsl`:

```
// One time step of a spiking connectome; see ConnectomeNetwork.
layer connectome_step(weights: weight, synapse_weight: scalar,
                      ring: weight, replica_shape: shape, read_row: producer([1]), write_row: producer([1]),
                      poisson: block, neurons: block) {
    poisson
    reshape(replica_shape)
    concat_blocks(
        { identity() },
        { cache_read(ring, read_row); reshape(replica_shape); dense(weights); scale(synapse_weight) })
    neurons
    cache_write(ring, write_row)
}
```

Reading it top to bottom, over one step:

- the external drive flows in (`[replicas * N]`, one membrane kick per neuron per replica, zero
  unless something stimulates it), and `poisson` — the `PoissonInput` `Block` named in the layer —
  adds its kicks to it;
- the delayed spikes are read from the delay line `ring` at `read_row`, the row written `DELAY`
  steps earlier, put through `dense(weights)` — the sparse product with the connectome's signed
  synapse counts of section 2 — and scaled by `synapse_weight`, giving the synaptic input;
- `concat_blocks` places the drive (`identity()`) and that synaptic input side by side into the
  `2 * N` input the neuron block expects: membrane kicks, then synaptic input;
- `neurons` — the `ExponentialSynapseNeurons` `Block` — takes both and emits this step's spikes;
- `cache_write` writes those spikes into the delay line at `write_row`, so they will be read
  `DELAY` steps later.

The delay line has `DELAY/DT + 1` rows of `replicas * N` spikes. On step `k` it is written at row
`k mod rows` and read at row `(k + 1) mod rows` — the row written `DELAY` steps earlier — so the
read never sees the row the same step writes. The read-one-behind, write-this-step discipline is
the ring-buffer delay the population page explains in full; here it is expressed with PDSL's
`cache_read`/`cache_write` over a shared ring rather than a population's own buffer.

`PoissonInput` (`domain/biology`) is the counterpart of a Brian2 `PoissonInput` with one source per
target: on every step each selected neuron independently receives a fixed kick with probability
`rate * dt`. Its draws come from a `CounterRandom` indexed by the simulation's step counter, so the
drive is reproducible on every backend and `setSeed(...)` moves to an independent stream for the
next trial. The rate is either one value shared by a target mask, or a rate per neuron read from a
collection on every step; `ConnectomeNetwork` uses the second, so that sets of neurons can be driven
at different rates. See the population page's
[reproducible random drive](neural-population-simulation.md) section for `CounterRandom` and the
`2^24` seed/counter bound.

---

## 5. Running it

`ConnectomeNetwork` is a `Temporal`: its `tick()` returns one `connectome_step` as a
`Supplier<Runnable>`, and `getRunner()` returns the `SimulationRunner` that steps it over its step
counter. The runner owns the loop (see [Simulation Loop Examples](simulation-loop-examples.md)).
The network is also a `Setup`: `setup()` returns every neuron to rest, empties the delay line, and
writes each replica's Poisson targets, so each run after a reset is a fresh trial.

The worked example loads the committed synthetic connectome and drives it with the membrane-kick
schedule of its committed Brian2 reference. The drive is a `[steps, N]` collection stored sparsely
through a `CompressedRowTraversalOrdering` — one compressed row of kicks per step — so a schedule
that touches a handful of neurons each step occupies only those entries in memory rather than a
dense `steps * N` grid of mostly zeros. Its storage is sparse, but its per-step read is not the
stored-entry enumeration the connectome's sparse product performs: `scheduled` reads the current
step's row at every one of the `replicas * N` logical positions, each resolved through the
ordering's bounded per-row search (an absent kick reads as zero), so each step still expands the
row to one drive value per neuron per replica. The ordering saves storage, not per-step reads:

```java
connectome = NeuronConnectome.load(synthetic());
n = connectome.getNeuronCount();

StateDictionary reference = new StateDictionary(
        resourceDirectory(BRIAN2_RESOURCE + "manifest.json").getPath());
int[] events = reference.require("spikes").toIntArray();

schedule = CompressedRowTraversalOrdering.of(n, reference.require("kick_offsets"),
        reference.require("kick_neurons"));
drive = new PackedCollection(shape(steps, n), 0, reference.require("kick_values"), 0, schedule);

network = new ConnectomeNetwork(connectome, drive, synapseWeight, replicas, 0.0, 0, driven);
```

The driven neurons are passed as the network's stimulated set with a Poisson rate of `0.0`: the
kicks themselves come from the deterministic `drive` schedule, but passing the set exempts those
neurons from the refractory period, as Brian2 does for Poisson-driven neurons (section 3). The
`synapseWeight` is read from the reference manifest, not left at the model default: the synthetic
reference uses an amplified **4.0 mV** per synapse (its `synapse_mv`), chosen so a 40-neuron toy
connectome propagates activity, rather than the model's own `SYNAPSE_WEIGHT` of 0.275 mV (which the
sugar-circuit reference does use). The run and the recording follow the same discipline as the
population page — record on the device, read the buffer once after the run, never read state back
mid-loop:

```java
runner = network.getRunner();
raster = runner.record(cp(network.getNeurons().getSpikes()), 1, steps);
runner.run(steps);
```

`meanRates(trials, steps[, seed])` runs a number of trials — as many at once as there are replicas,
each pass reseeding the Poisson input — resets between passes, and returns each neuron's mean firing
rate in hertz. Under the deterministic schedule above, with no Poisson draws, it returns each
neuron's reference spike count scaled to hertz:

```java
double[] rates = network.meanRates(1, steps).evaluate().toArray();
// rates[i] == counts[i] * 1000 / (steps * DT)
```

**Replicas.** The network may hold several independent replicas of the connectome stepped together:
every neuron, every Poisson draw and every row of the delay line is repeated per replica, while the
connectome itself is shared, so the synaptic input of all replicas is **one** sparse product over a
batch. Replicas are the trials of an experiment run at once; with one replica the network is a
single brain. The worked example runs three replicas under the same schedule and checks that each
emits the reference's spikes, so the batched product keeps them apart.

**Silencing and opposing stimulation.** The authors' `model.run_exp` expresses an experiment as a
set of neurons driven at `r_poi` (`neu_exc`), an optional second set driven at `r_poi2`
(`neu_exc2`), and a set of silenced neurons (`neu_slnc`). `ConnectomeNetwork` expresses the same
experiment: the set given at construction, `stimulate(rate, neurons...)` for each further set at
its own rate, and `silence(neurons...)`:

```java
network = new ConnectomeNetwork(connectome, null, SYNAPSE_WEIGHT, trials, 100.0, 0, sugar);
network.stimulate(40.0, bitter);
network.silence(candidate);
double[] rates = network.meanRates(trials, steps).evaluate().toArray();
```

Both must be called before the network is first stepped or set up, because the compiled setup
writes the sets it saw. A neuron is driven at one rate, so a neuron in two sets is rejected. (The
authors' model would give it two independent inputs; `brian2_reference.py experiment` refuses such
an experiment too.) Every replica is stimulated and silenced alike.

What silencing means is the model's, read from the `model.py` whose checksum the Brian2 references
record: its `silence` sets `w` to zero on every synapse whose **presynaptic** index is the silenced
neuron's. The model repository's own README describes silencing as "to and from" the neuron, but
its code changes only the outgoing synapses. This is *output* silencing, not clamping. A silenced neuron still integrates its input
and may still spike, and its spikes appear in the model's spike table and in `meanRates`; none of
them reaches another neuron. A clamped neuron, held below threshold, would have no spikes of its
own, although downstream activity would be the same. The platform applies the zero once, to the
neuron's output (`ExponentialSynapseNeurons.silenceOutput`), which leaves the delay line holding
only transmitted spikes and the connectome untouched. A readout that should show a silenced neuron
as inactive must exclude it explicitly rather than read its rate as zero.

**Per-replica stimulus and simulated-activity datasets.** `model.run_exp` stimulates every trial
alike. Training data for models that learn from the simulated brain needs each trial under its own
stimulus, so the network also takes a Poisson rate and an onset for every neuron of every replica:
`stimulateReplicas(rates, onsets)`, two producers of `[replicas * N]` values (hertz and steps) that
the setup evaluates on every reset. `PoissonInput.startAt(onsets)` gives each neuron the step from
which it receives kicks; before it the kick probability is zero, after it the draws are untouched,
so a neuron whose onset is zero receives exactly the kicks it would without onsets. A neuron with a
positive per-replica rate is driven for the whole trial, so, like the neurons of a stimulated set,
it has no refractory period.

`StimulusProtocol` is a declared distribution over named, disjoint groups of neurons. In each trial
each group is stimulated with a probability; a stimulated group gets a rate drawn uniformly from an
interval and an onset drawn uniformly from the whole steps up to a latest onset. The draws are made
on the device by a `CounterRandom` keyed by a seed, with a counter (`STREAM`, one below the seed
limit) that no step reaches, so the protocol and the Poisson input can share a seed and still draw
independently. `protocol.stimulate(network)` installs it and returns the `Draw` whose seed selects
the next run's stimulus.

`ActivityDataset.generate(network, protocol, recorded, binSteps, bins, trials, seed)` runs the
trials as many at once as there are replicas, pass `p` with seed `seed + p` for both streams. It
records the cumulative spike counts of the recorded neurons of every replica (a gather through a
`SplitIndexTraversalOrdering` view of `getSpikeCounts()`) once per bin, and after each pass one
compiled operation differences consecutive samples and scales them to hertz. Nothing is evaluated
inside the simulation loop and no value is computed on the host. The dataset holds `rates`
`[trials, bins, recorded]`, the per-bin `stimulus` `[trials, bins, groups]` (each group's rate times
the fraction of the bin at or after its onset) and each trial's `active`, `stimulus_rates` and
`onsets` per group. `save(directory)` writes them as one protobuf collection library,
`activity.pb`, read back with `StateDictionary`, and a `manifest.json` with the connectome's
SHA-256, the seed, the bin and trial sizes, the recorded indices and body ids, the protocol and the
wall time. Safetensors is not written: the project reads that format and writes protobuf. The
dataset is also an `org.almostrealism.optimize.Dataset`: it yields one `ValueTarget` per trial, the
trial's `stimulus` `[bins, groups]` as the input and its `rates` `[bins, recorded]` as the expected
output, both views of the dataset's collections, so a model trained by `ModelOptimizer` reads it
directly.

```java
StimulusProtocol protocol = new StimulusProtocol(List.of("sugar", "bitter"),
        new int[][] { sugar, bitter }, 0.5, 50.0, 200.0, 50.0);
ConnectomeNetwork network = new ConnectomeNetwork(connectome, 30, 0.0, 0);
ActivityDataset dataset = ActivityDataset.generate(network, protocol, recorded, 100, 100, 2010, 0);
dataset.save(new File("results/activity-flywire-630"));
```

`ActivityDatasetTest` checks on the committed sugar circuit that a dataset is a pure function of its
seed (two runs with one seed are identical collection for collection and byte for byte on disk;
another seed differs), that each neuron's bins sum to its spike count, that the one protocol
`meanRates` can express gives `meanRates`, that a replica's activity under a randomised protocol
equals that of a network whose replicas all receive its condition with the same seed, and that bins
of one step equal the spikes recorded step by step. `ActivityDatasetThroughputTest` is the
long-running measurement; its results are in section 6.

**Lifecycle.** Destroy the network first — which releases the runner, the compiled step, the
recordings, the neurons and the Poisson input — then the connectome and the collections the drive
read. The connectome belongs to the caller, so the network never destroys it.

---

## 6. Cross-validation against Brian2

`brian2_reference.py` runs the model's own neuron and synapse equations in Brian2, the simulator
Shiu et al. wrote them for, and writes a reference the Java test must reproduce. Its `synthetic`
mode runs a converted connectome under a fixed, seeded schedule of membrane kicks and writes that
schedule and every spike that follows as dense `(step, neuron)` events (the kicks in compressed
rows by step, which is how the Java test builds its drive). Because the schedule makes the run
deterministic, the platform's spikes must match Brian2's exactly.

`ConnectomeNetworkTest` is the correctness test. It asserts that, under the reference's schedule and
synapse weight, the network emits the spikes Brian2 emits: each neuron's count exactly, each spike
within one step of the reference's, and at most one spike in a thousand displaced at all. The
one-step allowance is for FP32 only — Brian2 integrates in FP64, and an FP32 backend can put a
membrane that the reference leaves a hair above threshold just below it, so the neuron crosses one
step later. A NumPy FP64 run of the same step reproduces every spike; an FP32 run shifts one. A run
with fewer than a thousand spikes therefore must match **exactly**. The synthetic reference, at 486
spikes, is such a run, so `NeuronLevelConnectomeSimulationExamplesTest` asserts a spike-for-spike
match with no timing allowance, which holds on any backend.

The same test also runs the FlyWire 630 "sugar circuit" — the 451 neurons that fire in the Brian2
sugar experiment, with every edge joining them, at the model's own 0.275 mV synapse weight — and
requires the network to reproduce Brian2's 7,917 spikes over half a second, MN9 firing near its
whole-brain rate. That run has more than a thousand spikes, so it is held to the one-step FP32
allowance above (an FP64 NumPy run reproduces every spike; an FP32 run shifts exactly one), **not**
the exact match the synthetic fixture gets. The two committed fixtures therefore carry different
per-fixture contracts: the synthetic connectome exact, the sugar circuit exact up to a single
one-step FP32 shift. Both fixtures ship committed, so these run everywhere. Neither is a
reproduction of the full published whole-brain experiment. That is the rate-based validation on the
curated datasets in `ConnectomeNetworkDatasetTest`, which compares trial-averaged rates with the
authors' `model.run_exp` run in Brian2 on the same connectome. It passes on Metal for FlyWire 630
(the paper's 21 sugar GRNs) and for MaleCNS (the sugar GRN types `LB3a`–`LB3d`, both sides) at 100,
150 and 200 Hz: MN9 within 5%, a median relative difference of at most 1.3% and a 90th
percentile of at most 4.3% over every neuron above 10 Hz.

**Silencing and opposing stimulation.** `brian2_reference.py synthetic --silence 2,7 --text` writes the
committed fixture `synthetic-silenced-brian2`: the synthetic schedule with neurons 2 and 7 silenced
by the model's rule, 405 spikes. `--text` writes the kicks' compressed rows and the spike events as
the integer arrays of one JSON file, `events.json`, so the fixture is committed as text; every
kick is the manifest's `kick_mv`, so the text form leaves the kick values out. Neuron 2 is kicked and inhibitory, and silencing it releases
neuron 17, which never fires without silencing. Neuron 7 is not kicked and fires through the
connectome. Both keep spiking while silenced (41 and 11 spikes), so the fixture tells output
silencing from clamping and from no silencing at all. `ConnectomeNetworkTest.silencedMatchesBrian2Spikes`
reproduces it exactly, spike for spike, in two replicas.

On FlyWire 630 `brian2_reference.py experiment` runs the authors' `model.run_exp` on the converted
connectome with `--silence-ids` or `--stimulate2-ids` and `--rate2`, which it passes on as
`neu_slnc`, `neu_exc2` and `r_poi2`. `ConnectomeNetworkDatasetTest` compares the platform with two
such references under its existing tolerances (30 trials of 1 s, all as replicas, Metal on a Mac
Studio):

| Experiment | MN9 (platform / Brian2) | Median | 90th percentile | Top-50 overlap | Wall time |
|---|---|---|---|---|---|
| Sugar 100 Hz, the fastest neuron of the 100 Hz sugar run silenced (`sugar100HzFastestSilenced`) | 69.8 / 72.5 Hz (3.8%) | 1.2% | 3.4% | 50 | 5.8 min |
| Sugar 100 Hz against bitter 40 Hz (`sugar100HzAgainstBitter40Hz`) | 46.4 / 48.6 Hz (4.7%) | 1.9% | 4.8% | 50 | 6.1 min |

The silenced neuron fires at about 115 Hz with or without silencing, and silencing it raises MN9
from 66.5 Hz to 72.5 Hz in Brian2. The bitter neurons are the 21 the authors drive against sugar in
their `figures.ipynb`. Bitter input at 40 Hz lowers MN9 by about a third.

The opposing-taste experiment is run at 40 Hz rather than at an equal 100 Hz because the MN9
tolerance cannot be met at 100 Hz by any simulation. There, MN9 falls to about 5 Hz, about 150
spikes over 30 trials, and two Brian2 runs of the same experiment give 5.0 and 4.5 Hz, 11% apart.
Holding a 5 Hz MN9 to 5% would take several hundred trials. Even at 40 Hz the
margin is not large: three Brian2 runs differ pairwise by 3–8% on MN9, by medians of 1.8–3.3% and
by 90th percentiles of 4.5–10%, so one Brian2 run of an experiment can sit outside the tolerances
relative to another. The tolerances were set from sugar experiments, in which MN9 and the active
population fire faster. A readout of a weakly driven neuron needs more trials, or a criterion that
scales with its spike count, and not a looser bound.

Each connectome also has a negative control: the experiment's rate (150 Hz), trials and synapse
weight, given instead to as many positions spread evenly over the connectome, less any that fall on
the stimulated class. The two controls carry different criteria:

| Control | Input | Criterion | Measured on Metal |
|---|---|---|---|
| FlyWire 630, `nonGustatoryInputLeavesMn9Silent` | 21 positions, less the sugar GRNs | MN9 silent, 0 ± 0.5 Hz | 0.0 Hz |
| MaleCNS, `maleCnsNonGustatoryInputIsSelectiveForMn9` | 77 positions, less the gustatory class (77 driven) | each MN9 at most 5% of its rate in the Brian2 150 Hz sugar reference | left 3.77 Hz (2.4% of 156.10 Hz), right 0.83 Hz (2.2% of 37.93 Hz) |

MaleCNS is held to selectivity rather than silence because the published model itself is not silent
there (section 7): the authors' `model.run_exp` in Brian2, given the identical control input, fires
the left MN9 at 1.17 Hz and, in an independent repeat, 1.50 Hz (0.75% and 0.96% of its sugar rate),
and no correct simulation can do better than the reference. A silence criterion on MaleCNS would test
the model, not the platform. Shiu et al. (Nature, 2024) built and calibrated the model on FlyWire:
the single-synapse weight `w_syn` is the model's only free parameter, and they chose it so that
activating the sugar GRNs at 100 Hz drove MN9 to roughly 80% of its maximal firing. That one
FlyWire-calibrated weight, applied unchanged to the denser MaleCNS connectome, is why MaleCNS
ignites activity across much of the network under any input of the sugar-set size. What the paper
validated is **input selectivity**, checked experimentally rather than against a silence criterion:
of 11 predicted MN9 activators, 10 were confirmed in a 106-cell-type optogenetic screen, and 91%
of 164 testable predictions held. The selectivity bound here is the faithful translation of that to
a new connectome. The authors' own control is **shuffled connectivity** — the connectivity weights
shuffled at random while preserving the global weight distribution — against which MN9 was activated
in 100% of real-connectome simulations and in only 1 of 100 shuffled ones; **the paper reports no
control that drives random non-gustatory neurons and requires MN9 to stay silent.** The authors also
caution that absolute firing-rate predictions are unlikely to be accurate, so a criterion resting on
the ratio of two rates, rather than on an absolute rate, is the appropriate one. The 5% fraction is the
same relative scale as the MN9
agreement tolerance above, a factor of 5–7 above both Brian2 runs, and still fails any model in which
arbitrary input drives MN9 to a twentieth of its sugar response. The margin is not large: under this
weaker input the activity varies widely between trials, and one Brian2 run on a different 77-neuron
set (without the premotor neuron `GNG103`) reached a ratio of 4.5% on the left MN9. The test's input
set and Poisson seed are fixed, so a rerun on the same host repeats its result, but a change to the
spreading rule, the excluded class, the seed or the number of replicas puts the control on different
input. The three MaleCNS comparisons, not the control, are what catch a platform regression.

### Shuffled-connectome control

The authors' own control is now reproducible. `connectome_shuffle.py` shuffles a neuron-level edge
list in one of two modes, and both conversion scripts import it, so
`connectome_csr.py --shuffle <mode> --seed <s>` (compressed rows) and
`male_cns_cell_types.py --shuffle <mode> --seed <s>` (the cell-type matrix the rate model loads)
write the same shuffled brain at the two levels. The edges are put in (postsynaptic, presynaptic)
order before any random draw, so a mode and seed name one shuffle whichever script reads them.

| Mode | What moves | What is preserved |
|---|---|---|
| `weights` | the stored signed weights, `sign(pre) * count`, permuted across the edges (Shiu et al.) | the edge set, every neuron's in- and out-degree, the multiset of signed weights |
| `degree` | edge endpoints: `a -> b, c -> d` become `a -> d, c -> b`, 20 rounds of proposals pairing every edge, refusing a new self connection or duplicate | every neuron's in- and out-degree, its outgoing weights (so its sign), the multiset of signed weights |

Under `weights` an edge carries the sign of the weight it received, so a neuron's outgoing edges may
differ in sign; the `signs` tensor still records each neuron's transmitter. The spot checks of
`connectome_csr.py` are made on the connectome before shuffling (they compare it with the source
table) and are not written, since they describe the real rows rather than the shuffled ones; the
shuffle is then checked against the invariants of its mode. Mode and seed are
recorded in `connectome.json` (or `shuffle.json` for a type matrix) and the README, and a shuffle is
written only to a directory that does not yet exist. `test_connectome_shuffle.py` proves the
invariants, determinism per seed (and independence of the input order), and that the shuffled type
matrix equals the type aggregation of the shuffled compressed rows, on the synthetic dataset. On
FlyWire 630 a weight shuffle converts in about 30 s (4 GB peak) and a degree shuffle in about 2
minutes (about 9.7 accepted swaps per edge); each directory is about 116 MB.

`ConnectomeShuffleDatasetTest` runs the sugar experiment of `sugar100Hz` (the 21 sugar GRNs at
100 Hz, the 30 trials of the Brian2 reference as replicas of one pass) on the real connectome and
its shuffles. Its numbers were fixed before any run:

- **Sample.** 100 weight shuffles, seeds 0–99, and 10 real runs with Poisson seeds 0–9. Every
  shuffled run uses Poisson seed 0, so it differs from real run 0 only in its wiring.
- **Activated.** MN9's trial-averaged rate is at least 5% of its rate in the real-connectome Brian2
  reference at 100 Hz (66.53 Hz, so 3.33 Hz) — the relative scale of the MaleCNS control above.
- **Pass.** MN9 is activated in all 10 real runs and in at most 5 of the 100 shuffled runs. Were
  the true shuffled rate the paper's 1%, six or more would occur with probability below 0.1%. A
  count above 5 is a finding to investigate, never a bound to raise.
- **Report.** The count of activated shuffled runs with its exact (Clopper-Pearson) 95% interval,
  and MN9's rates over the shuffles (`activatedShuffles=`, `interval95=`, `mn9ShuffledRates=`). The
  degree shuffle is reported the same way by `degreeShuffleReport`, with no pass bound, since the
  paper has no figure for it.

**Result: the weight control passes.** The full sample was run on an Apple M5 Ultra Mac Studio
(macOS, 36 CPU cores, `AR_HARDWARE_DRIVER` unset, so the JNI, Metal and OpenCL contexts were all
configured), in FP32, with the data built on that host from the authors' tables (the
`source_sha256` of `connectome.json` is that of the earlier conversion). Its Brian2 100 Hz reference
was regenerated there and gives MN9 67.03 Hz, so the threshold is 3.35 Hz; the earlier host's
reference gave 66.53 Hz (3.33 Hz). Every run below is classified the same under either threshold.

| Runs | Seeds | MN9 rate | Activated | 95% interval |
|---|---|---|---|---|
| Brian2 reference, real connectome | — | 67.03 Hz | — | — |
| Real connectome | Poisson 0–9 | 66.33, 66.80, 66.47, 66.10, 66.17, 67.43, 69.07, 68.63, 68.47, 66.77 Hz (mean 67.22) | 10 of 10 | — |
| Weight shuffles | shuffle 0–99, Poisson 0 | 0.0 Hz in every run (median 0.0) | 0 of 100 | [0, 0.036] |
| Degree shuffles | shuffle 0–99, Poisson 0 | 0.0 Hz in every run (median 0.0) | 0 of 100 | [0, 0.036] |

`weightShuffleControl` passed: MN9 is activated in all 10 real runs and in none of the 100
weight-shuffled runs (`activatedShuffles=0 interval95=[0.0, 0.03621669264517642]`), within the
bound of 5. The paper reports 1 of 100; 0 of 100 is consistent with it. `degreeShuffleReport`
recorded the same outcome for the degree-preserving shuffle. Real run 0 reproduces the earlier
host's 66.33 Hz exactly.

Every shuffled run gives MN9 exactly 0.0 Hz, and the control records only MN9, so on its own it
cannot tell a shuffled brain that is silent beyond the driven neurons from one whose activity
merely misses MN9. `ConnectomeNetwork.activity(rates)` answers that: from the trial-averaged rates
it computes, as reductions over the whole network on the device, the number of neurons with a
nonzero rate, how many of them lie outside the stimulated sets, the mean rate of the active
neurons and the mean rate of the stimulated neurons. `ConnectomeShuffleDatasetTest#shuffledActivityReport`
applies it to the Brian2 reference, real run 0 and the first shuffles of each mode, every run
with Poisson seed 0, and logs each summary (`activeNeurons=`, `activeUnstimulated=`,
`meanActiveRate=`, `meanStimulatedRate=`, `mn9Rate=`). It fails unless the stimulated neurons fire
in every run, the reference, the real run and every shuffle reach neurons beyond the stimulated
ones, and every shuffle reaches fewer of them than the real run. Those conditions were written after
the runs below had been observed; unlike the bounds of the control, they were not fixed in advance.
CI does not run this test, which needs the full datasets; what CI runs is
`ConnectomeNetworkTest#activitySummarisesRates`, which checks the summary against the rates on the
synthetic connectome.

**Result: shuffled networks are not silent, but carry far less activity.** On the same Apple M5
Ultra host (36 cores, FP32, `AR_HARDWARE_DRIVER` unset), about 130 s per run:

| Run | Active neurons | Active beyond the 21 GRNs | Mean active rate | Mean GRN rate | MN9 |
|---|---|---|---|---|---|
| Brian2 reference, real connectome | 400 | 379 | 23.91 Hz | 98.58 Hz | 67.03 Hz |
| Real connectome, Poisson 0 | 415 | 394 | 23.15 Hz | 98.92 Hz | 66.33 Hz |
| Weight shuffle 0 | 47 | 26 | 47.49 Hz | 99.48 Hz | 0.0 Hz |
| Weight shuffle 1 | 53 | 32 | 45.17 Hz | 98.97 Hz | 0.0 Hz |
| Degree shuffle 0 | 121 | 100 | 20.55 Hz | 98.91 Hz | 0.0 Hz |
| Degree shuffle 1 | 114 | 93 | 21.52 Hz | 98.91 Hz | 0.0 Hz |

The stimulus is delivered alike: the sugar GRNs fire at about 99 Hz in every run, real or
shuffled. So the MN9 result is not an artefact of how the shuffled networks are stimulated. The
activity does spread beyond the GRNs in every shuffle, but to 26–32 neurons under a weight shuffle
and 93–100 under a degree shuffle, against 394 on the real connectome (379 in Brian2). A weight
shuffle's few active neurons fire faster on average (about 46 Hz) than the real network's. The
0 of 100 result is therefore specific to MN9 in the sense the question asked: shuffled brains do
carry activity, but the real wiring is what routes the sugar input to the much larger population
that includes MN9. This is a sample of two shuffles of each mode; the full 100 of each were not
summarised, and no run of the test's default of three of each is recorded here. To repeat it with
more shuffles of each mode (`AR_SHUFFLE_ACTIVITY_SAMPLES`, default 3, and the test fails when it is
set lower; at about 130 s per run, more than about 8 exceeds the test's 40-minute timeout):

```bash
mvn test -pl studio/bioscience -Dtest='ConnectomeShuffleDatasetTest#shuffledActivityReport' \
    -DargLine="-DAR_LONG_TESTS=enabled -DAR_SHUFFLE_ACTIVITY_SAMPLES=5"
```

with `AR_FLYWIRE_630_CSR`, `AR_FLYWIRE_630_SHUFFLES` and `AR_FLYWIRE_BRIAN2_REFERENCE` naming the
converted connectome, its shuffles and the Brian2 reference directory when they are not under the
default `models-derived` directory. These runs are simulated each time; they are not recorded in
the ledger below.

Each experiment took 128–137 s on average (165 s for the real runs, measured while the shuffles
were being written on the same CPU), 7.8 hours of simulation for the 210 runs. Writing a weight
shuffle took 29 s; a degree shuffle took 16 minutes on average with ten written at once beside the
simulations.

**The record and how to repeat it.** Every run is appended, as it finishes, to the ledger
`studio/bioscience/src/test/resources/connectome/shuffle-control/flywire-630-sugar-100Hz.tsv`
(`AR_FLYWIRE_630_SHUFFLE_LEDGER` names another file). A line holds the kind, the shuffle and Poisson
seeds, the SHA-256 of the connectome tensors and of the reference manifest, the trials, steps and
synapse weight, MN9's rate, the wall-clock seconds, the data contexts, the platform and the time. A
run is read back from the ledger only when all of its identifying fields match; activation is
recomputed from the rate. Those fields do not cover the neuron table, so before any shuffled rate is
simulated or read back, the test requires every shuffle to list the same body id at every index as
the real connectome. The full control is therefore resumable:

1. Write the shuffles from `studio/bioscience/scripts`, in the environment of `requirements.txt`
   (Brian2 needs a NumPy that still has `ndarray.ptp`), with `<mode>` `weights` and `degree` and
   `<s>` each of 0–99:

   ```bash
   python connectome_csr.py --dataset flywire-630 --source <flywire-783 directory> \
       --shuffle <mode> --seed <s> --output <models-derived>/flywire/csr-630-shuffles/<mode>-<s>
   ```

2. Record the runs not yet in the ledger, repeating until it holds all of them. Each invocation
   starts no run it expects to end after `AR_SHUFFLE_CONTROL_MINUTES` (default 30) and measures the
   kinds `AR_SHUFFLE_CONTROL_KINDS` names (default `real,weights,degree`):

   ```bash
   mvn test -pl studio/bioscience -Dtest='ConnectomeShuffleDatasetTest#recordShuffleControl' \
       -DargLine="-DAR_LONG_TESTS=enabled"
   ```

3. Evaluate: `#weightShuffleControl`, then `#degreeShuffleReport`. With a complete ledger they read
   every run from it and take a few minutes; any run still missing is simulated first.

A ledger written for other data or another reference is not reused: those runs are simulated again
and appended.

### Descending-neuron to motor-neuron recruitment on MaleCNS

MaleCNS includes the ventral nerve cord and its motor neurons, which FlyWire does not. This
experiment stimulates descending neurons and reads out leg and neck motor-neuron pools, compared
with weight-shuffled MaleCNS connectomes. `DescendingMotorRecruitmentTest` runs it.

**Parameterisation.** The published Shiu et al. model, unchanged: every edge of at least one
synapse (`connectome_csr.py --min-count 1`) and 0.275 mV per synapse. The calibration sweep in
section 7 found no synapse threshold or weight that makes MaleCNS sparse while sugar still drives
both MN9s, and its paper-rule point (F) is this one. The results therefore describe the published
model on MaleCNS, where much of the network becomes active under moderate input. They do not
describe a calibrated MaleCNS model.

**Protocol and criteria.** These were fixed before any MaleCNS run:

- **Stimulated.** One descending type per experiment: `DNp01` (the giant fibre), `DNa01`, `DNa02`
  (steering) and `DNp09` (forward walking). Every neuron of the type is stimulated, both sides,
  with Poisson input at 100 Hz. Each experiment runs 30 trials of 1 s as replicas of one pass,
  with Poisson seed 0.
- **Pools.** A pool is the set of neurons whose superclass ends in `_motor` and whose type begins
  with `MNfl`, `MNml`, `MNhl` or `MNnm` (the nerve cord's motor-neuron naming for the front,
  middle and hind leg and the neck), both sides together. The readout is the pool's mean rate,
  averaged on the device by `matmul(connectome.groupAverages(pools), rates)`. The fraction of the
  pool above 10 Hz and the network-wide count of neurons above 10 Hz are reported beside it. A type
  or pool with no neuron fails the test, and the failure message lists the superclasses present.
- **Control.** 19 weight shuffles of the same conversion (seeds 0–18), each with the same
  stimulated neurons and Poisson seed.
- **Significance.** For each pair of type and pool, the one-sided empirical p-value is
  `(1 + #shuffles with pool rate >= real) / 20`. Ties count against the real connectome, and the
  smallest possible value is 0.05.
- **Recruited.** A pool is recruited when `p <= 0.05`, which means the real rate exceeds every
  shuffle's, and the real pool rate is at least 1 Hz.
- **Family.** Of the 16 cells, about 0.8 would pass by chance. The claim that descending
  stimulation recruits motor pools beyond the shuffled control holds when at least 4 cells are
  recruited. If the 16 cells were independent nulls, this would happen with probability about
  0.7%. They share the shuffles, so that figure is approximate. A failure is a result to record,
  not a bound to raise.
- **Validity.** In every run, the stimulated neurons must fire at a mean of at least 50 Hz.

**Status: not yet run on MaleCNS.** The dataset is not on the hosts where the experiment was
written, so no recruitment figure exists yet. The table below is filled in from the
`recruitment=` log lines of the full run. Two checks did run there, on the committed 40-neuron
synthetic connectome on a Linux aarch64 container with the native CPU backend (FP64):
`poolReadoutIsTheMeanOfNeuronRates` (type `T0` stimulated at 100 Hz, 5 trials of 0.2 s, Poisson
seed 0, at the synthetic reference's 4.0 mV, with `T1`–`T4` as pools) and `empiricalSignificance`.
They check that the readout and the statistics work as specified. They are not results.

| Descending type | Front leg | Middle leg | Hind leg | Neck |
|---|---|---|---|---|
| `DNp01` | — | — | — | — |
| `DNa01` | — | — | — | — |
| `DNa02` | — | — | — | — |
| `DNp09` | — | — | — | — |

The full run needs:

1. Writing the 19 shuffles from `studio/bioscience/scripts`, in the environment of
   `requirements.txt`, for each seed `<s>` from 0 to 18:

   ```bash
   python connectome_csr.py --dataset male-cns --source /Users/Shared/models/male-cns-v1.0 \
       --shuffle weights --seed <s> --output /Users/Shared/models-derived/male-cns/csr-shuffles/weights-<s>
   ```

   To use a different parent directory, set `AR_MALE_CNS_SHUFFLES`. The real connectome is
   `AR_MALE_CNS_CSR`, which defaults to `male-cns/csr`.
2. Running `DescendingMotorRecruitmentTest#recruitmentSample` first, with `-DAR_LONG_TESTS=enabled`
   as for the shuffle control above. It runs `DNp01` on the real connectome and two shuffles in
   about 27 minutes, at about 9 minutes per MaleCNS experiment on Metal. It confirms that the type
   and pool names match the annotations and that the stimulated neurons fire. Then run
   `#recruitmentTable`: 80 experiments, about 12 hours on the Mac Studio, with a 24-hour timeout.
   Record the host, backend, wall time per run (`wallSeconds=`) and the `recruitment=` and
   `recruitedCells=` lines here.

### Simulated-activity dataset throughput

`ActivityDatasetThroughputTest` generates at least 2,000 trial-seconds under a randomised protocol
and reports the throughput in trial-seconds per wall second (`trialSecondsPerWallSecond=`). It is
long-running and excluded from the pipeline profile, and a test whose data is missing fails.

**Fixture result (native CPU, not the full connectome).** The FlyWire data was not on the host that
ran this, so the measurement is on the committed sugar circuit (451 neurons, 21,785 edges). The
fixture has no type annotations and is not a substitute for the brain-scale figure below.

| Condition | Value |
|---|---|
| Host | Linux aarch64 container, 10 CPUs, 4 GB memory limit |
| Backend | JNI native CPU, FP64 (OpenCL unavailable) |
| Protocol | the 21 sugar neurons in 3 groups of 7, each stimulated with probability 0.5, 50–200 Hz, onset 0–50 ms |
| Sizes | 100 replicas, 2,000 trials of 1 s, 100 bins of 10 ms, 256 recorded (unstimulated) neurons |
| Seed | 0 |
| Wall time | 1,827.9 s for 2,000 trial-seconds (a first run that failed only in saving: 1,839.9 s) |
| Throughput | **1.09 trial-seconds per wall second** (1.094; first run 1.087) |
| Mean recorded rate | 9.266 Hz in both runs |
| Output | `activity.pb` 207 MB, `manifest.json` 7 KB (not committed) |

The step itself sets this rate: the same network without recording or per-replica stimulus runs
10,000 steps of 100 replicas in 89.8 s on this host (1.11 trial-seconds per wall second), so
binning and the randomised stimulus cost about 2%. The first attempt at this run exhausted direct
memory. On the native backend the simulation loop issued thousands of chained steps ahead of the
few that could run, and each held a temporary buffer the size of its output. That was a receiver
defect, fixed in `NativeExecution` (see
[asynchronous-submission.md](asynchronous-submission.md)), not a property of the generator. The first
complete run then failed in `save` with a 900 MB heap: protobuf encoding builds the
51.2-million-value `rates` collection on the Java heap. It passed with `-Xmx2g` and a 1,500 MB
direct-memory limit.

**Brain-scale run, not yet recorded.** `flywire630TrialSeconds` generates 2,010 trial-seconds on
the FlyWire 630 connectome. The protocol has sugar and bitter groups of 21 neurons, the other
sugar-circuit neurons are recorded, and it uses 30 replicas and seed 0. It must run where
`AR_FLYWIRE_630_CSR` (or the default `/Users/Shared/models-derived` location) holds the data:

```bash
mvn test -pl studio/bioscience -Dtest='ActivityDatasetThroughputTest#flywire630TrialSeconds' \
    -DargLine="-DAR_LONG_TESTS=enabled"
```

It has a 12-hour timeout. Its throughput and wall time belong in this section once it has run.

---

## 7. Known limits

- **Forward-only dynamics.** The spike is a comparison and the Poisson draw is a comparison, both
  with zero derivative almost everywhere, and the repository defines no surrogate gradient. There is
  no backpropagation through spiking dynamics; the network is for simulation, not training. (Same
  limit as the population page.)
- **One mask for every replica.** The stimulated sets, their rates and the silenced neurons are the
  same in every replica and are fixed once the network has been stepped. Per-replica protocols
  are not supported.
- **The neuron and Poisson `Block`s are Java, not PDSL.** Their comparisons and persistent state are
  outside what PDSL can express today, so they are Java `Block`s placed in the PDSL pipe by name.
  Replacing them with PDSL primitives is open work, not done here.
- **FP32 timing on larger runs.** On a run of more than a thousand spikes an FP32 backend may shift
  a rare spike by one step relative to a FP64 reference (section 6). The committed synthetic
  reference is below that and matches exactly.
- **`2^24` bounds on FP32 backends.** These bound the `CounterRandom` seed and counter and the
  `SimulationRunner` step counter, exactly as the population page describes. The delay line, the
  drive schedule and a `Recording` address an element by row, forming `row * rowSize + i` on
  integers inside the kernel, so their *element* count is not bounded this way: a network of 30
  replicas of FlyWire 630 (a 72.6M-element delay line) runs every trial of an experiment in one
  pass. A `Recording`'s sample count (its `capacity`) is still a floating-point counter and shares
  the step counter's 2^24 bound, but its element count (`capacity * width`) is not.
- **MaleCNS is not a sparse regime for this model.** With the Shiu et al. synapse weight and every
  edge kept, MaleCNS (about 743 synapses per neuron, against 414 in FlyWire 630) ignites widespread
  activity (about 13k neurons above 10 Hz) under any input of the size of the sugar GRN set. MN9
  still separates sugar input from other input by a factor of 20 or more, but the negative control
  finds it at a few hertz rather than silent, in Brian2 as in the platform. Under that weaker input
  the trial-to-trial variance is large: two Brian2 runs differ by a median of about 24%. This is a
  settled property of the published model on this connectome, not a platform defect: the MaleCNS
  control is held to selectivity (section 6), and the model is run unchanged rather than adapted
  with a synapse-count threshold or a MaleCNS-specific weight, neither of which the authors set or
  the data determines. The calibration sweep below tried both and found neither gives a sparse
  MaleCNS model that still drives both MN9s. The platform's MaleCNS results are therefore "the
  published model on MaleCNS", not a biologically calibrated MaleCNS model. The dataset tests
  (`NeuronConnectomeDatasetTest`, `ConnectomeNetworkDatasetTest`) require their curated datasets on
  every host — a missing dataset fails the test, it is never gated into a skip — and are excluded
  from the pipeline profile as long-running.
- **Throughput.** One brain runs far slower than real time. `ConnectomeThroughputBenchmarkTest`
  (the same dataset rules apply) steps one replica of MaleCNS (164,506 neurons, 25.1M edges) under
  sugar-GRN Poisson input. On a Mac Studio (M1 Ultra) a step takes 8.2 ms on Metal (FP32), 0.012
  simulated seconds per wall-clock second, and 20.4 ms on native (FP64). The sparse product
  dominates: alone it takes 7.8 ms of the Metal step and 11.4 ms of the native one, because it
  reads every edge each step while only about 90 neurons spike. On native the delay-line write is
  next, at 4.0 ms, because `cacheWrite` sweeps every row of the ring. The network's tensors hold
  80.3M elements (321 MB in FP32), 94% of them the compressed connectome. See
  [simulation-loop-examples.md](simulation-loop-examples.md#measured-overhead) for the full
  breakdown.

### MaleCNS calibration sweep: min-count and `w_syn`

This is a research study, not a gate: it does not change the MaleCNS comparisons, the MaleCNS
negative control or the model the platform runs. It asks whether a synapse-count threshold or a
MaleCNS-specific synapse weight would bring the published model into a sparse regime on MaleCNS
comparable to the one it has on FlyWire 630. The criteria and sweep points below were fixed
**before** any MaleCNS run of the sweep; the only data read before fixing them were the FlyWire 630
Brian2 sugar references, which supply the comparison values.

**Method.** Every run is the authors' `model.run_exp`, unchanged, through `brian2_reference.py
experiment`, with Poisson input to the 77 MaleCNS sugar GRNs (cell types `LB3a`–`LB3d`, both sides),
**30 trials** of 1 s each, at **100 Hz and 200 Hz** (the input rates at the ends of the FlyWire
reference sweep, which has 233–295 neurons above 10 Hz). `brian2_reference.py summarize` computes
every quantity below from the run's spike table. A connectome with a threshold `k` is a new
`connectome_csr.py --min-count k` conversion under `models-derived/male-cns/`; the shared
`male-cns/csr` is never reconverted. MN9 is the two MaleCNS MN9s (body ids 10331 and 16949); a
criterion on MN9 must hold for **each** of them.

**FlyWire 630 comparison values** (the existing 30-trial Brian2 references, `w_syn` 0.275 mV):

| Input | Neurons above 10 Hz (incl. the 21 driven) | MN9 rate | MN9 onset median / IQR |
|---|---|---|---|
| 100 Hz | 233 | 66.5 Hz | 38.6 / 7.7 ms |
| 150 Hz | 268 | 82.7 Hz | 30.7 / 4.1 ms |
| 200 Hz | 295 | 92.7 Hz | 27.5 / 3.4 ms |

**Pre-registered criteria.** A sweep point passes only if all three hold at both 100 Hz and 200 Hz.
The negative control is deliberately not a criterion.

1. **Sugar drives MN9:** each MN9 fires at a mean rate above 10 Hz over the 30 trials.
2. **Comparable sparsity:** the number of neurons whose mean rate is above 10 Hz (driven neurons
   included, as in the FlyWire count) lies within a factor of two of FlyWire's at the same input
   rate: 117–466 at 100 Hz, 148–590 at 200 Hz. The factor of two allows for MaleCNS including the
   ventral nerve cord and driving 77 rather than 21 neurons.
3. **Stable onset:** each MN9 fires in at least 27 of the 30 trials, and the interquartile range
   over trials of its first-spike time is at most twice FlyWire's at the same input rate, and never
   required below 10 ms: at most 15.3 ms at 100 Hz, at most 10 ms at 200 Hz.

**Pre-registered sweep points.**

| Point | Connectome | `w_syn` |
|---|---|---|
| A | `--min-count 1` (the existing conversion; its existing 30-trial references are reused) | 0.275 mV |
| B | `--min-count 2` | 0.275 mV |
| C | `--min-count 3` | 0.275 mV |
| D | `--min-count 5` | 0.275 mV |
| E | `--min-count 1` | 0.153 mV, 0.275 x 414.4 / 743.6, scaled by synapse density |
| F | `--min-count 1` | the paper's rule, calibrated as below |

**The paper's rule (point F).** Shiu et al. chose `w_syn` so that 100 Hz sugar GRN input gives
roughly 80% of maximal MN9 firing. Here "maximal" is the MN9 rate under 200 Hz input at the same
`w_syn`, the highest rate of the published sweep, and the MaleCNS MN9 rate is the mean of the two
MN9s. Under this definition the published 0.275 mV gives 66.5 / 92.7 = 0.72 on FlyWire 630. The
target ratio is 0.80, accepted within 0.72–0.88. The search uses 10-trial runs: starting from the
ratios of points A and E (if either is already within the band, it is point F), it halves `w_syn`
until the ratio falls below 0.88, then bisects the bracketing interval geometrically for at most
three steps, and takes the first `w_syn` whose ratio is within the band (or, failing that, the one
closest to 0.80). That `w_syn` is then run at 30 trials and judged by the three criteria. Because
`--synapse-weight` also sets the authors' Poisson kick (`w_syn * f_poi`), a lower `w_syn` keeps the
kick above the 7 mV from rest to threshold for any `w_syn` above 0.028 mV.

**Results.** All runs are Brian2 `model.run_exp`, 30 trials, under
`models-derived/male-cns/calibration/` on the node that holds the dataset; `brian2_reference.py
summarize --watch 10331,16949` printed every number below. MN9 L is body 10331 and MN9 R is body
16949. "Active" counts neurons above 10 Hz over all trials, driven neurons included (the 77 driven
neurons are among them in every run). The thresholded conversions keep the neurons and drop edges:

| Connectome | Edges per neuron | Synapses per neuron |
|---|---|---|
| FlyWire 630 | 115.3 | 414.4 |
| MaleCNS `--min-count 1` | 152.8 | 743.6 |
| MaleCNS `--min-count 2` | 91.4 | 682.1 |
| MaleCNS `--min-count 3` | 62.9 | 625.2 |
| MaleCNS `--min-count 5` | 37.3 | 538.6 |

Point A, `--min-count 1`, 0.275 mV (the existing references):

| Input | Active | MN9 L rate, trials, onset median / IQR | MN9 R rate, trials, onset median / IQR |
|---|---|---|---|
| 100 Hz | 13,842 | 143.7 Hz, 30/30, 22.0 / 2.0 ms | 30.7 Hz, 30/30, 41.9 / 9.6 ms |
| 200 Hz | 13,767 | 159.4 Hz, 30/30, 19.2 / 0.8 ms | 40.5 Hz, 30/30, 37.1 / **11.7** ms |

Point B, `--min-count 2`, 0.275 mV:

| Input | Active | MN9 L | MN9 R |
|---|---|---|---|
| 100 Hz | 12,253 | 132.9 Hz, 30/30, 22.2 / 1.5 ms | 22.4 Hz, 30/30, 41.5 / 8.3 ms |
| 200 Hz | 12,183 | 158.0 Hz, 30/30, 19.7 / 2.1 ms | 37.2 Hz, 30/30, 39.6 / **15.2** ms |

Point C, `--min-count 3`, 0.275 mV:

| Input | Active | MN9 L | MN9 R |
|---|---|---|---|
| 100 Hz | 11,349 | 145.3 Hz, 30/30, 22.4 / 1.4 ms | 24.4 Hz, 30/30, 47.6 / 7.0 ms |
| 200 Hz | 11,279 | 161.3 Hz, 30/30, 19.5 / 0.8 ms | 31.8 Hz, 30/30, 42.6 / **12.3** ms |

Point D, `--min-count 5`, 0.275 mV:

| Input | Active | MN9 L | MN9 R |
|---|---|---|---|
| 100 Hz | 10,361 | 152.5 Hz, 30/30, 23.1 / 2.8 ms | 22.9 Hz, 30/30, 55.1 / 13.7 ms |
| 200 Hz | 10,273 | 164.4 Hz, 30/30, 19.7 / 0.8 ms | 24.4 Hz, 30/30, 52.9 / **17.1** ms |

Point E, `--min-count 1`, 0.153 mV:

| Input | Active | MN9 L | MN9 R |
|---|---|---|---|
| 100 Hz | 6,391 | 65.8 Hz, 30/30, 43.9 / 5.3 ms | **0 Hz, 0/30** |
| 200 Hz | 6,478 | 104.1 Hz, 30/30, 30.7 / 1.4 ms | **0 Hz, 0/30** |

Point F, the paper's rule: the mean MN9 ratio, rate under 100 Hz over rate under 200 Hz, is
87.22 / 99.95 = 0.873 at point A and 32.9 / 52.1 = 0.632 at point E. Point A is within the
0.72–0.88 band, so under the pre-registered procedure point F **is** point A (0.275 mV), with the
result above, and no 10-trial search was run.

Verdicts against the pre-registered criteria (every point is judged at both rates):

| Point | 1. Sugar drives MN9 | 2. Active within 117–466 / 148–590 | 3. Stable onset | Result |
|---|---|---|---|---|
| A (k 1, 0.275 mV) | pass | **fail** (13,842 / 13,767) | **fail** at 200 Hz (MN9 R IQR 11.7 ms) | fail |
| B (k 2, 0.275 mV) | pass | **fail** (12,253 / 12,183) | **fail** at 200 Hz (15.2 ms) | fail |
| C (k 3, 0.275 mV) | pass | **fail** (11,349 / 11,279) | **fail** at 200 Hz (12.3 ms) | fail |
| D (k 5, 0.275 mV) | pass | **fail** (10,361 / 10,273) | **fail** at 200 Hz (17.1 ms) | fail |
| E (k 1, 0.153 mV) | **fail** (MN9 R silent) | **fail** (6,391 / 6,478) | **fail** (MN9 R never fires) | fail |
| F (= A, 0.275 mV) | pass | **fail** | **fail** at 200 Hz | fail |

**Exploratory, not pre-registered.** Because the pre-registered rule landed on 0.275 mV at the edge
of its band, one further weight was run to see what a ratio nearer 0.80 looks like: 0.205 mV, the
geometric midpoint of points A and E, at `--min-count 1`. Its ratio is 59.4 / 75.0 = 0.792. It is
active at 10,317 / 10,346 neurons, MN9 L 114.1 / 134.4 Hz (IQR 1.5 / 1.4 ms), MN9 R 4.8 / 15.7 Hz
(30/30 trials, IQR 20.8 / 21.4 ms): it fails criterion 1 at 100 Hz, and criteria 2 and 3. Point B
also happens to sit at 0.796.

**Conclusion.** No sweep point passes; the published model has no point in this sweep at which it is
sparse on MaleCNS. Criterion 2 fails everywhere by a factor of at least 11 over its upper bound: the
lowest count, 6,391 at 0.153 mV, is still about 27 times FlyWire's 233. Neither knob reaches the
FlyWire regime before it breaks the sugar response. Raising the synapse threshold to 5 removes 76%
of the edges but only 28% of the synapses (538.6 per neuron, still above FlyWire's 414.4), and
lowers the active count by a quarter (13.8k to 10.3k). Lowering the weight to the density-scaled
0.153 mV halves the active count but silences MN9 R entirely. The left MN9 is strongly and reliably
driven at every point, with an onset IQR of at most 5.3 ms. The right MN9 is the weakly driven one,
and its onset jitter is what fails criterion 3 at 200 Hz. The dense regime itself is not
intermittent: within each run the per-trial active count stays within about 6% of its median at
0.275 mV, and within about 15% at 0.153 mV. The paper's calibration rule does not determine a
MaleCNS weight under this definition: the ratio approaches 1 as MN9 L saturates, it is not monotone
in the threshold (0.873, 0.796, 0.878, 0.929 for k = 1, 2, 3, 5), and the published weight gives
0.72 on FlyWire, so the paper's "roughly 80%" probably uses a different maximal rate than the 200 Hz
one used here. These results support the existing decision in this section and in section 6: run the
published model unchanged and hold the MaleCNS control to selectivity, since neither a synapse-count
threshold nor a scaled weight yields a calibrated sparse MaleCNS model. Only Brian2 was run for the
sweep, because it is the model's own simulator and the `ConnectomeNetworkDatasetTest` comparisons
already establish that the platform reproduces it on MaleCNS.

---

## 8. Related files

| Path | What it holds |
|---|---|
| `studio/bioscience/src/main/java/org/almostrealism/bioscience/connectome/NeuronConnectome.java` | The CSR connectome loader: tensors, neuron table, `getWeights`, `mask`, `groupAverages` |
| `studio/bioscience/src/main/java/org/almostrealism/bioscience/connectome/ConnectomeNetwork.java` | The spiking network, the model constants, replicas, `meanRates`, `getRunner` |
| `studio/bioscience/src/main/resources/pdsl/connectome.pdsl` | The `connectome_step` layer |
| `domain/biology/src/main/java/org/almostrealism/biology/neuron/ExponentialSynapseNeurons.java` | The exact-exponential LIF neuron `Block` |
| `domain/biology/src/main/java/org/almostrealism/biology/neuron/PoissonInput.java` | The reproducible Poisson-input `Block` |
| `compute/algebra/src/main/java/org/almostrealism/collect/CompressedRowTraversalOrdering.java` | The compressed-sparse-row ordering the matrix and the drive carry |
| `compute/algebra/src/main/java/org/almostrealism/algebra/computations/SegmentedScatterAddComputation.java` | The event-driven (scatter-add) propagation from the active presynaptic neurons |
| `studio/bioscience/scripts/connectome_csr.py` | Reduces each dataset to the signed CSR safetensors form |
| `studio/bioscience/scripts/connectome_shuffle.py` | The shuffled-connectome controls (`weights`, `degree`) both conversion scripts use |
| `studio/bioscience/scripts/brian2_reference.py` | The Brian2 cross-validation oracle |
| `studio/bioscience/src/test/java/org/almostrealism/bioscience/connectome/test/ConnectomeShuffleDatasetTest.java` | The shuffled-connectome control on FlyWire 630 |
| `studio/bioscience/src/test/java/org/almostrealism/bioscience/connectome/test/ShuffleRunLedger.java` | The ledger of recorded control runs, which makes the control resumable |
| `studio/bioscience/src/test/resources/connectome/shuffle-control/flywire-630-sugar-100Hz.tsv` | The recorded runs of the full control |
| `studio/bioscience/src/test/java/org/almostrealism/bioscience/connectome/test/DescendingMotorRecruitmentTest.java` | Descending-neuron to motor-neuron recruitment on MaleCNS against weight shuffles |
| `studio/bioscience/src/test/java/org/almostrealism/bioscience/connectome/test/NeuronLevelConnectomeSimulationExamplesTest.java` | The worked example of this page and its assertions |
| `studio/bioscience/src/test/java/org/almostrealism/bioscience/connectome/test/ConnectomeNetworkTest.java` | The Brian2 spike-for-spike correctness test |
| `studio/bioscience/src/test/java/org/almostrealism/bioscience/connectome/test/NeuronConnectomeTest.java` | The connectome loader against the committed fixtures |
| `studio/bioscience/src/test/resources/connectome/synthetic` | The committed synthetic connectome (40 neurons, 111 edges) |
| `studio/bioscience/src/test/resources/connectome/synthetic-brian2` | Its committed Brian2 reference (schedule and spikes) |
| `studio/bioscience/src/test/resources/connectome/synthetic-silenced-brian2` | The same schedule with neurons 2 and 7 silenced, as the authors' model silences them |

## See also

- [Simulating a Spiking Neural Population](neural-population-simulation.md): the aggregate LIF/rate
  population path, and the shared machinery (device-resident state, ring-buffer delay, exact
  exponential, `CounterRandom`, `SimulationRunner`) this page builds on
- [Simulation Loop Examples](simulation-loop-examples.md): the loop-owner rules, the step contract,
  and the measured dispatch overhead
- [Shape and Traversal](shape-and-traversal.md#indexset-and-traversalordering): ordered collections
  as kernel inputs
- [Dynamic Indexing](dynamic-indexing.md#sparse-matrices-compressed-sparse-row-ordering): the
  compressed-sparse-row layout and integer-exact indices above `2^24`
- [PDSL Language Reference](pdsl-language.md): the PDSL the `connectome_step` layer is written in
- [`studio/bioscience` README](../../studio/bioscience/README.md) and
  [`domain/biology` README](../../domain/biology/README.md)
