# Almost Realism Bioscience Module (`ar-bioscience`)

The bioscience module combines the biological models of `ar-biology` with the
machine-learning engine of `ar-ml`.

## Purpose

This module exists to:

1. **Couple simulated organisms to trained networks**, for example an artificial network that
   reads from a chosen set of simulated neurons and writes back into others.
2. **Ingest biological datasets** through the engine's model and tensor formats.
3. **Host bioscience applications** that need both a biological model and the ML engine.

## What belongs here

- Anything that needs both `ar-biology` and `ar-ml`.
- Loaders that read third-party biological data formats into the platform's collections.
- Experiments and applications that study a biological model with machine-learning tools.

## Contents

- `org.almostrealism.bioscience.connectome.CellTypeConnectome`: a connectome aggregated to cell
  types (a dense, signed type-by-type matrix with type names, sizes and annotations), loaded
  from the output of the conversion script below.
- `org.almostrealism.bioscience.connectome.NeuronConnectome`: a connectome at the level of
  individual neurons, a signed synapse-count matrix in compressed sparse rows (rows are
  postsynaptic neurons) with the body id and annotations (type, superclass, class, transmitter and
  side) of every neuron. Its weight matrix is a
  collection whose shape carries a `CompressedRowTraversalOrdering`, so `matmul` with it is a
  sparse product. It is loaded from the output of `connectome_csr.py`.
- `org.almostrealism.bioscience.connectome.ConnectomeNetwork`: a spiking network over a
  `NeuronConnectome`, by default the whole-brain model of Shiu et al. (2024). One time step is the
  PDSL layer `connectome_step` in `src/main/resources/pdsl/connectome.pdsl`: an external drive and
  Poisson kicks go to the membrane, the spikes of 1.8 ms earlier go through the connectome (a sparse
  `dense`) to the synapse, the `ExponentialSynapseNeurons` of `ar-biology` emit the step's spikes,
  and those enter a delay line (`cache_read`/`cache_write`). It is stepped by a `SimulationRunner`,
  and `meanRates` runs the trials of an experiment. As in the authors' `model.run_exp`, further
  neuron sets can be driven at their own rates (`stimulate`) and neurons silenced (`silence`), which
  zeroes their outgoing synapses while they keep spiking.
  [Simulating a Neuron-Level Connectome](../../docs/internals/neuron-level-connectome-simulation.md)
  walks the whole pipeline — from a dataset through `connectome_csr.py` to a `NeuronConnectome`, the
  sparse synaptic product, the `connectome_step` PDSL layer, and a `SimulationRunner` run
  cross-validated against Brian2.
- `org.almostrealism.bioscience.connectome.StimulusProtocol` and `ActivityDataset`: seeded,
  randomised stimulus protocols over named neuron groups (`stimulateReplicas` gives every replica
  its own rates and onsets), and the generator that runs them through a `ConnectomeNetwork` and
  saves binned firing rates, with the per-bin stimulus and a manifest, as a dataset that is a pure
  function of its seed.
- `scripts/`: Python scripts that convert third-party biological datasets into the formats the
  Java loaders read. `male_cns.py` reads and filters the MaleCNS tables and holds the shared
  safetensors and checksum helpers; `flywire.py` reads the FlyWire tables distributed with the
  Shiu et al. (2024) model; `larva.py` reads the larval whole-brain connectome of Winding et al.
  (2023) (see [The larval connectome](#the-larval-connectome) below);
  `male_cns_cell_types.py` writes the cell-type matrix;
  `male_cns_cell_types.py rates` runs the rate model's sugar experiment on that matrix in FP64 and
  `male_cns_cell_types.py circuit` cuts the committed cell-type sugar circuit out of it (below);
  `connectome_csr.py` writes the neuron-level compressed rows of MaleCNS, either FlyWire
  snapshot, the larval connectome, or a small synthetic connectome (the committed test fixture under
  `src/test/resources/connectome/synthetic` is its output); `brian2_reference.py` writes the Brian2
  references the network is checked against: `synthetic` runs the model's equations on a converted
  connectome under a seeded kick schedule (the committed fixture under
  `src/test/resources/connectome/synthetic-brian2`), `circuit` cuts the sugar circuit out of
  FlyWire 630 and runs it the same way (both fixtures below), `sugar` runs the authors' own
  model for the sugar experiment and writes the mean rate of every neuron, and `experiment` runs
  the same unchanged model on any converted connectome (MaleCNS, for example), driving the neurons
  named by body id or cell type (optionally only those on one side), optionally a second set at
  its own rate (`--stimulate2-*`, `--rate2`) and silenced neurons (`--silence-*`), and writes the
  same outputs (`synthetic --silence 2,7 --text` writes the committed `synthetic-silenced-brian2` fixture, its events as JSON);
  `summarize --watch <body ids> <run dir> ...` reads `sugar` or `experiment` outputs and prints
  the quantities a calibration is judged on (neurons above 10 Hz, and each watched neuron's mean
  rate, trials fired and first-spike median and interquartile range). A kick-schedule
  reference stores the kicks and the spikes as `(step, neuron)` events. Brian2 is needed only for
  these runs. Their dependencies are listed in `scripts/requirements.txt`. They are tested by
  `scripts/test_male_cns.py` (standard library only), `scripts/test_connectome_csr.py`,
  `scripts/test_larva.py` and `scripts/test_male_cns_cell_types.py` (these need numpy):

  ```bash
  python3 -m unittest discover -s studio/bioscience/scripts -p "test_*.py"
  ```

  CI's `python-tests` job runs them through `tools/tests/test_bioscience_scripts.py`, which imports
  their test cases so that discovery under `tools/tests` collects them.

### What CI runs, and the full experiments

The full datasets are too large for the repository and for the runners, so the committed fixtures
are cut to a size every runner can afford and the same simulation code is exercised against them
under the pipeline test profile; the full experiments run only when asked for. CI runs the Python
conversion-script tests (the `python-tests` job, above), the sparse-matrix ordering that backs the
loader (`CompressedRowOrderedComputationTests` in `engine/utils`), and this module's Java tests
under the pipeline profile in the `Run Bioscience Tests` step of every media lane:

- `src/test/resources/connectome/sugar-circuit` is the FlyWire 630 sugar circuit: the 451
  neurons that fire in the Brian2 sugar experiment at 200 Hz (including the 21 sugar GRNs and
  MN9) and the 21,785 edges joining them, written by `brian2_reference.py circuit` through
  `connectome_csr.py`, with spot checks recomputed from the FlyWire table.
  `src/test/resources/connectome/sugar-circuit-brian2` is Brian2's run of it at the model's own
  synapse weight under 200 Hz kicks to the sugar GRNs: 7917 spikes in 0.5 s, MN9 at 96 Hz against
  92.7 Hz in the whole brain. `NeuronConnectomeTest` checks the circuit as a converted dataset and
  `ConnectomeNetworkTest` requires the network to reproduce Brian2's spikes: every neuron's count
  exactly, each spike within one step, and at most one in a thousand displaced. The allowance is
  for FP32 backends only: a NumPy run of the same step in FP64 reproduces all 7917 spikes, and in
  FP32 it shifts one spike by one step, which is what the network does on Metal. The synthetic
  reference, with fewer than a thousand spikes, must match exactly.
- `src/test/resources/connectome/cell-type-sugar-circuit` is a 250-type sub-matrix of the MaleCNS
  cell-type matrix (about 200 KB) for the rate model's sugar experiment, written by
  `male_cns_cell_types.py circuit` with spot checks recomputed from the MaleCNS edge table. It holds
  the sugar GRNs `LB3a`–`LB3d`, the control types `CellTypeRateModelTest` draws (the script ports
  its `java.util.Random` draw), MN9, and the active types whose activity reaches MN9 most strongly
  within two synapses; `type_sizes` keep their full-matrix values. The cut is refused unless the
  `rates` reference's manifest records the SHA-256 of every matrix file the experiment read (the
  weights safetensors, `cell-types.txt` and `cell-type-annotations.tsv`) and each equals the
  matrix's, and unless `rates.safetensors` agrees with that manifest: every run's final MN9 rate
  and count of active types must be the ones it records. Its tensors are text
  (`cell-type-weights.tsv`, the non-zero entries, and `cell-type-counts.tsv`), which
  `CellTypeConnectome.load` reads when a directory has no safetensors file; it stages the counts
  in single precision and so refuses any count above 2^24, which it could not hold exactly. The full run activates about
  9,500 types, so the cut is not exact: MN9 reaches 78.7 (GRN) and 52.8 (control) on it against
  84.2 and 47.7 on the full matrix, a margin of 26.0 against 36.6. Its `rate-reference.json` holds
  every kept type's FP64 rate in both driven runs, and its README the cut's deviation.
  `CellTypeSugarCircuitTest` checks the spot checks and requires `RatePopulation`, stepped by
  `SimulationRunner`, to reach every recorded rate within 1e-2 and to keep at least 90% of the
  margin; the baseline must stay exactly zero. It reads the driven types from the fixture but
  requires them to be the experiment's: nothing in the baseline, `LB3a`–`LB3d` in the GRN run, and
  one distinct sensory, non-gustatory type within 20% of each GRN type's outgoing synapses as the
  control.
  `CellTypeRateModelTest.matchesRateReference` closes the trace on the full matrix: it requires
  the platform's full-matrix runs to reach the rates the `rates` mode recorded, within the same
  allowance. It does not take the reference's word for what was driven: the control must be the
  set the Java test draws, and the reference's driven types, matrix checksum and MN9 rates must be
  the ones the committed circuit records. Measured on a Mac Studio, the largest difference from the FP64 rates over every type
  is 1.2e-4 on the circuit in FP32 (native and Metal) and 1.1e-13 on native FP64, and on the full
  matrix 1.2e-3 on Metal and 1.1e-12 on native FP64.
- The tests on the full datasets (`NeuronConnectomeDatasetTest`, `ConnectomeNetworkDatasetTest`,
  `LarvalConnectomeDatasetTest`, `CellTypeConnectomeTest`, `CellTypeRateModelTest`) are declared
  `@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)`: excluded from
  pipeline-profile runs, and run locally when long tests are enabled
  (`AR_LONG_TESTS=enabled`).
  When one runs, a missing dataset fails it on every host: they require their data through
  `TestFeatures.requireResourceIn` with `ComputeRequirement.GPU, ComputeRequirement.CPU`, so none
  of them skips because data is absent.

### Converted datasets

The converted datasets live outside the repository, by default under
`/Users/Shared/models-derived`, and the dataset tests read them from there (or from the
directory named by the property in parentheses):

| Dataset | Command | Directory |
|---|---|---|
| MaleCNS | `connectome_csr.py --dataset male-cns --source <male-cns release>` | `male-cns/csr` (`AR_MALE_CNS_CSR`) |
| FlyWire 630 | `connectome_csr.py --dataset flywire-630 --source <flywire-783 directory>` | `flywire/csr-630` (`AR_FLYWIRE_630_CSR`) |
| FlyWire 783 | `connectome_csr.py --dataset flywire-783 --source <flywire-783 directory>` | `flywire/csr-783` (`AR_FLYWIRE_783_CSR`) |
| Larva (Winding et al. 2023) | `connectome_csr.py --dataset larva --source <larva directory>` | `larva/csr` (`AR_LARVA_CSR`) |
| Cell types | `male_cns_cell_types.py --source <male-cns release>` | `male-cns/cell-type-matrix` (`AR_MALE_CNS_CELL_TYPES`) |
| Cell-type rate reference | `male_cns_cell_types.py rates --matrix <models-derived>/male-cns/cell-type-matrix --output <models-derived>/male-cns/cell-type-rate-reference` | `male-cns/cell-type-rate-reference` (`AR_MALE_CNS_CELL_TYPE_RATES`) |
| Brian2 sugar references | `brian2_reference.py sugar --repo <model repo> --rate <100, 150 or 200> --processes <n> --output <models-derived>/flywire/brian2-reference/sugarR_630_<rate>Hz` | `flywire/brian2-reference/sugarR_630_<rate>Hz` (`AR_FLYWIRE_BRIAN2_REFERENCE`, the parent directory) |
| MaleCNS Brian2 references | `brian2_reference.py experiment --repo <model repo> --connectome <male-cns/csr> --name male-cns_<rate>Hz --stimulate-types LB3a,LB3b,LB3c,LB3d --rate <100, 150 or 200> --trials 30 --processes <n> --output <models-derived>/male-cns/brian2-reference/male-cns_<rate>Hz` | `male-cns/brian2-reference/male-cns_<rate>Hz` (`AR_MALE_CNS_BRIAN2_REFERENCE`, the parent directory) |

`--processes` sets how many trials Brian2 runs in parallel and defaults to 1, which runs the 30
trials one after another. The recorded MaleCNS references were generated with `--processes 15`,
which takes about 6 minutes per rate; with the default the same reference takes many times longer.

The committed sugar circuit fixtures are regenerated from the source tables and the 200 Hz
reference with:

    brian2_reference.py circuit --source <flywire-783 directory> \
        --rates <models-derived>/flywire/brian2-reference/sugarR_630_200Hz \
        --connectome-output src/test/resources/connectome/sugar-circuit \
        --output src/test/resources/connectome/sugar-circuit-brian2

The committed cell-type sugar circuit is regenerated from the source tables, the full matrix and
its rate reference with:

    male_cns_cell_types.py circuit --source <male-cns release> \
        --matrix <models-derived>/male-cns/cell-type-matrix \
        --rates <models-derived>/male-cns/cell-type-rate-reference \
        --output src/test/resources/connectome/cell-type-sugar-circuit

`ConnectomeNetworkDatasetTest` runs the experiment each Brian2 reference's manifest describes
(stimulated neurons, rate, trials, trial length and synapse weight; all trials as replicas in one
pass) on FlyWire 630 and on MaleCNS, and requires agreement with the Brian2 rates within the spread
of two independent Brian2 runs: MN9 within 5%, a median relative difference of at most 3% and a
90th percentile of at most 8% over neurons above 10 Hz, and at least 48 of the 50 fastest neurons in
common. The sugar experiment on FlyWire 630 (30 trials of 1 s) takes about 8 minutes. A MaleCNS
reference, written with `--name male-cns_<rate>Hz`, needs no change to the test: the stimulated set
and the synapse weight come from its manifest. The MaleCNS sugar-sensing GRNs are the labellar
bristle types `LB3a`–`LB3d` on both sides (77 neurons): MaleCNS matches all four to the FlyWire type
`LB3`, and they are the gustatory types with the strongest two-synapse input to MN9 (bodies 10331
and 16949). Under them MN9 fires at about 145–160 Hz (left) and 30–40 Hz (right), and the network's
rates agree with Brian2's within the tolerance above at 100, 150 and 200 Hz. A MaleCNS experiment
takes about 9 minutes on Metal and needs `AR_HARDWARE_MEMORY_SCALE=6`.

On MaleCNS the model is not as sparse as on FlyWire. At the model's own synapse weight, any input of
this size (sugar GRNs or not) ignites widespread activity across about 13k neurons, so the published
model fires MN9 at a few hertz under the negative control's input, in Brian2 as well as on the
platform. The MaleCNS control (`maleCnsNonGustatoryInputIsSelectiveForMn9`) is therefore held to
selectivity rather than silence: each MN9 at no more than 5% of its rate in the Brian2 150 Hz sugar
reference. The FlyWire control still requires MN9 silent. See
[the internals page](../../docs/internals/neuron-level-connectome-simulation.md), section 6.

### The larval connectome

The whole-brain connectome of the first-instar *Drosophila* larva, about 3,000 neurons, is a
development substrate rather than a validation one: there is no Brian2 reference for it, but a
whole small brain runs in seconds, and as a dense matrix (about 9M entries) it is small enough for
a `RatePopulation` and for training through time.

- **Citation.** Winding, M., Pedigo, B. D., Barnes, C. L., et al. "The connectome of an insect
  brain." *Science* 379, eadd9330 (2023). doi:10.1126/science.add9330.
- **Source.** The adjacency matrices distributed as supplementary data of that article: one CSV
  per edge type and one summing them, `all-all_connectivity_matrix.csv`, which `larva.py` reads by
  default (`--matrix` names another, for example a single edge type).
- **Licence.** The terms are those under which the article's supplementary data is distributed.
  They were not confirmed while the ingest was written; whoever downloads the data reads them on
  the article's supplementary-materials page and records them in the converted directory. The
  data and anything converted from it stay outside this repository.

`larva.py` reads the matrix in the article's layout: a label cell then the CATMAID skeleton id of
every neuron on the first line (their order is the neuron index), then one line per neuron, its
skeleton id followed by its synapse count onto each column; the row is the presynaptic neuron. The
matrices carry no transmitter, so the signs come from an optional `neuron-annotations.tsv` beside
the matrix, a table in this project's format (`skeleton_id`, `type`, `superclass`, `class`,
`transmitter`, `side`, tab-separated) prepared from the article's annotations: GABA and glutamate
are inhibitory, as in Shiu et al. (2024), and every neuron it does not list, or every neuron when
there is no table, is excitatory. `connectome.json` records which rule was applied. The reader
rejects, naming the file, line and column, an empty or label-only header, a skeleton id that is
not a positive integer or is repeated, a row of the wrong width, a row whose id is not a header
column, a header neuron without a row, and a count that is not a finite non-negative integer; the
annotation table is rejected for a wrong header or width, an unknown or repeated id, or a side
other than `L`, `R`, `M` or empty. `connectome_csr.py` then rejects any edge index outside the
neurons and any repeated edge, as for every dataset.

To run the real ingest, place `all-all_connectivity_matrix.csv` (and, optionally,
`neuron-annotations.tsv`) in one directory, by convention `/Users/Shared/models/larva-winding-2023`,
and run

    connectome_csr.py --dataset larva --source /Users/Shared/models/larva-winding-2023 \
        --output /Users/Shared/models-derived/larva/csr

A `SHA256SUMS` beside the source files is checked when present. `LarvalConnectomeDatasetTest` then
checks the totals and spot checks and runs one spiking (`ConnectomeNetwork`) and one dense rate
(`RatePopulation`) run, logging `perStepMicros=` and `simulatedPerWallSecond=` for each.

The committed `src/test/resources/connectome/larva-source` is a hand-made ten-neuron source in the
same layout, holding none of the real data, and `larva-fixture` is its conversion, written with
`--text` so that its tensors are the text layout `connectome-tensors.json` (JSON integer arrays,
which `NeuronConnectome.load` reads when a directory has no `connectome.safetensors`);
`scripts/test_larva.py` requires the conversion to reproduce the committed fixture and exercises
every rejection above, and `LarvalConnectomeTest` runs the same Java checks and runs on it in CI.

## Tests

Unlike the `domain/` modules, this module has test sources of its own, in
`org.almostrealism.bioscience.connectome.test`:

- `CellTypeConnectomeLoadTest` loads a small synthetic directory written in the script's layout,
  as a safetensors file and as the text layout a committed fixture uses. It needs no external data.
- `CellTypeSugarCircuitTest` runs the rate model's sugar experiment on the committed cell-type
  sugar circuit, the scaled-down counterpart of `CellTypeRateModelTest`. It runs in CI.
- `NeuronConnectomeTest`, `ConnectomeNetworkTest`, `NeuronLevelConnectomeSimulationExamplesTest`
  and `LarvalConnectomeTest` run on the committed fixtures described above, and `ExponentialSynapseNeuronsTest` (in
  `org.almostrealism.biology.neuron.test`) checks the neuron model on its own. These run in CI.
- `CellTypeConnectomeTest` and `CellTypeRateModelTest` (a `RatePopulation` with one unit per cell
  type), `NeuronConnectomeDatasetTest`, `ConnectomeNetworkDatasetTest` and
  `LarvalConnectomeDatasetTest` run on the converted
  datasets, which are not in the repository. They are long-running and excluded from the pipeline
  profile, and when they run, a missing dataset fails them (see the table above for each
  directory and the property that overrides it).

## What does not belong here

- Biological models that do not need `ar-ml`. Put them in `domain/biology`, where lower
  layers can use them.

## Dependencies

- `ar-biology`
- `ar-ml`
