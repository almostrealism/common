---
status: completed
created: 2026-12-10
closed: 2026-12-11
tracker: [130005e1-0dad-45d6-ae16-2d050fcf4f99]
---

# Decide the MaleCNS negative-control criterion

**Tracker task:** `130005e1-0dad-45d6-ae16-2d050fcf4f99`: *Decide the MaleCNS negative-control
criterion: the Shiu model fires MN9 under non-gustatory input in Brian2 too*.
**Release:** the release under development, whose name matches the version in the root `pom.xml`.

## Decision needed

`ConnectomeNetworkDatasetTest.maleCnsNonGustatoryInputLeavesMn9Silent` requires both MaleCNS MN9s
to stay at 0 ± 0.5 Hz under 150 Hz Poisson input spread over roughly 77 non-gustatory neurons. The
helper spreads as many positions as the sugar reference stimulates (77), evenly over the connectome,
and drops any that fall on the gustatory class, logging the surviving count as `controlNeurons`, so
the control set can be slightly under 77. On Metal the platform fires the left MN9 at 3.77 Hz.
The authors' own unchanged
`model.run_exp` in Brian2, given exactly the same input, fires it at 1.17 Hz and, in an
independent repeat, 1.50 Hz. The criterion cannot be met by fixing the simulation, because
the reference fails it as well. The owner has to choose one of these:

1. **Restate criterion 2 for MaleCNS as selectivity.** Under control input each MN9 fires at no
   more than a stated fraction (5% proposed) of its rate under sugar-GRN input. This changes
   an existing test's assertion.
2. **Re-adapt MaleCNS** so the unchanged Shiu et al. model no longer ignites widespread
   activity under a 77-neuron input. That means a `--min-count` threshold, a MaleCNS-specific
   `w_syn`, or a restricted body set. All MaleCNS assets are then regenerated and the four
   MaleCNS tests rerun.

**Recommendation: option 1**, applied only to MaleCNS. The FlyWire 630 control
(`nonGustatoryInputLeavesMn9Silent`) keeps its "silent" assertion, which it meets at 0.0 Hz.
The short form of the reasoning:

- The gate exists to show that the platform runs the published model correctly on a real
  connectome. It does: AR matches Brian2 at all three sugar rates, and on the control AR sits
  inside Brian2's own run-to-run spread.
- Option 2 brings in a parameter that the authors never set for this connectome, and no value
  of it is given by the data (see "Why there is no principled re-adaptation value" below). If
  that value were picked by whether the control goes silent, a parameter would be fitted to a test.
- Option 2 also removes the "unchanged published model" claim that gives the passing comparisons
  their meaning.

The re-adaptation question is still scientifically interesting, so this plan files it as a
separate, non-gating sensitivity study. It should not be how the gate is passed.

Nothing in this plan is implemented until the owner records the choice on the tracker task. The
implementation steps below assume option 1. If the owner picks option 2, the steps for it are
under "If option 2 is chosen instead".

## Current state

### What has been measured (connectome Phase 1 gate, `PLAN-20261124-malecns-shiu-gate.md`, Outcome)

All runs were on the macOS/Metal host (`Hardware[MTL]`, `AR_HARDWARE_MEMORY_SCALE=6`), with 30 trials of
1 s and the Shiu et al. defaults in both simulators: `w_syn` 0.275 mV, Poisson kick 68.75 mV,
every edge of ≥ 1 synapse at annotation minconf 0.5, sign −1 for GABA/glutamate and +1 otherwise.

| Run | Left MN9 (Hz) | Right MN9 (Hz) |
|---|---|---|
| Sugar (`LB3a`–`LB3d`, both sides, 77 neurons), 100 Hz, AR / Brian2 | 145.60 / 143.73 | 31.60 / 30.70 |
| Sugar, 150 Hz, AR / Brian2 | 154.77 / 156.10 | 37.47 / 37.93 |
| Sugar, 200 Hz, AR / Brian2 | 159.40 / 159.37 | 40.27 / 40.53 |
| Control (77 positions spread, less the gustatory class), 150 Hz, AR | 3.77 | 0.83 (measured in the verification run) |
| Control, 150 Hz, Brian2 (two independent runs) | 1.17, 1.50 | 0.0, 0.07 |
| Control without `GNG103` (body 162461), 150 Hz, Brian2 | 6.97 | 1.33 |

On the control, the AR rates differ from Brian2's by a median of 0.209 and a p90 of 0.215, with a
top-50 overlap of 34. Two Brian2 runs differ from each other by a median of 0.244 and a p90 of
0.250, with an overlap of 31. Under any 77-neuron input at 150 Hz, MaleCNS ignites widespread
activity: about 13k neurons above 10 Hz, with APL/DPM/MBONs and ExR6 at 200–380 Hz. Under the
control, this activity varies widely from trial to trial (0.57M ± 0.40M spikes per trial, against
1.10M ± 0.04M under sugar). The histamine and `unclear` cases of the sign rule were checked and
ruled out as the cause.

`maleCns100Hz`, `maleCns150Hz` and `maleCns200Hz` pass the encoded tolerance (MN9 within 5%,
median ≤ 3%, p90 ≤ 8%, top-50 overlap ≥ 48). The FlyWire 630 tests (`sugar100/150/200Hz`,
`nonGustatoryInputLeavesMn9Silent`) also pass. `docs/internals/neuron-level-connectome-simulation.md`
(section 7, "MaleCNS is not a sparse regime for this model") already records this limit as open
tracker work.

### Edge density of the two connectomes (computed for this plan from the converted CSRs)

| Edges kept | FlyWire 630: edges / synapses per neuron | MaleCNS: edges / synapses per neuron |
|---|---|---|
| ≥ 1 synapse (both as converted) | 115.3 / 414.4 | 152.8 / 743.6 |
| ≥ 2 | 57.9 / 357.1 | 91.4 / 682.1 |
| ≥ 3 | 37.4 / 316.1 | 62.9 / 625.2 |
| ≥ 5 | 20.5 / 258.9 | 37.3 / 538.6 |
| ≥ 10 | 8.1 / 179.0 | 16.5 / 403.7 |

The FlyWire 630 tables that the authors distribute with their model keep single-synapse edges (half of
its 14.7M edges carry one synapse), and our FlyWire conversion matches the authors' model at
`min_count` 1. The MaleCNS conversion at `min_count` 1 follows the same rule. Both datasets are
in the converted form under `/Users/Shared/models-derived/{flywire/csr-630,male-cns/csr}`.

### The code that is involved

- `ConnectomeNetworkDatasetTest` (studio/bioscience, test). It has four MaleCNS methods: `maleCns100Hz`,
  `maleCns150Hz` and `maleCns200Hz` go through `assertMatchesBrian2` → `assertRatesAgree`, and
  `maleCnsNonGustatoryInputLeavesMn9Silent` goes through `assertControlLeavesMn9Silent`. The
  helper is **shared** with the FlyWire control and asserts `0.0 ± 0.5 Hz` per MN9. The MaleCNS
  control reads the number of positions to spread (`stimulated_indices`) and its synapse weight
  (`synapse_mv`) from the 150 Hz reference manifest, spreads them evenly over the connectome and
  drops any that land on the gustatory class, so the control set can be smaller than that count
  and is logged as `controlNeurons=`. It does not read that reference's MN9 rates.
  All of these tests are `@TestDepth(2)`, `longRunning`, and excluded from the `pipeline` profile.
  CI never runs them, and they require the curated datasets (a missing dataset fails the test).
- `NeuronConnectomeChecks.maleCns()` resolves the CSR through `AR_MALE_CNS_CSR`, falling back to
  `/Users/Shared/models-derived/male-cns/csr`. `NeuronConnectomeDatasetTest.maleCnsTotals` and
  `maleCnsSpotChecks` and `ConnectomeThroughputBenchmarkTest` use the same directory. The totals
  are read from the conversion's own `connectome.json`, so they follow any reconversion.
- `studio/bioscience/scripts/connectome_csr.py --dataset male-cns [--min-count k]` (with
  `male_cns.py` for the tables and the sign rule). `--min-count` already exists, defaulting to 1.
- `studio/bioscience/scripts/brian2_reference.py experiment --repo <model repo> --connectome <csr dir>
  --name male-cns_<rate>Hz --stimulate-types LB3a,LB3b,LB3c,LB3d [--synapse-weight mV] --output <dir>`
  (`--repo`, `--connectome`, `--name` and `--output` are required). It runs the authors' `model.run_exp`
  unchanged and records `synapse_mv` in the manifest, which `assertMatchesBrian2` and the
  MaleCNS control both use. A MaleCNS-specific `w_syn` therefore needs no Java change.
- The references are at `/Users/worker/models-derived/male-cns/brian2-reference` (with the
  Brian2 control runs under `brian2-control` and `control-as-reference`), because the shared
  directory was not writable by the agent account. The gate plan's owner action, copying them to
  `/Users/Shared/models-derived/male-cns/brian2-reference`, **is still outstanding**: the shared
  `male-cns` directory holds only `csr` and `cell-type-matrix`. Until it is done, every MaleCNS
  comparison has to be run with `AR_MALE_CNS_BRIAN2_REFERENCE` pointed at the worker directory.

## What the original model's authors validated

Shiu et al. (Nature, 2024, *"A Drosophila computational brain model reveals sensorimotor
processing"*) built and parameterised their leaky integrate-and-fire model on the **FlyWire**
whole-brain connectome (snapshots 630 and 783). That connectome has no ventral nerve cord. The
model's claims were tested **experimentally**, not against a silence criterion: they predicted
which central neurons sugar- and water-sensing GRN activation recruits, that MN9 (proboscis
extension) is driven by sugar and water input and suppressed by bitter input, and similar
circuit-level outcomes for other sensory pathways. They then checked a set of those predictions
with optogenetics and calcium imaging. Their free parameters, above all the single-synapse weight
`w_syn` and the Poisson stimulation rate, were fixed on FlyWire. Points that bear on this decision:

- **The authors never ran the model on MaleCNS.** Every MaleCNS number in this plan comes from
  applying their unchanged model to a different, denser connectome. There is no published
  MaleCNS `w_syn` or edge threshold to adopt.
- **"MN9 is silent under arbitrary non-gustatory input" is this project's own control**, written
  for the gate. It is not a result the paper reports. What the paper establishes is that the
  model's sensorimotor predictions are *selective*: the right sensory input drives MN9, and
  other input does not drive it comparably. A selectivity criterion is the faithful translation
  of that to a new connectome. A silence criterion is stricter than anything the authors claimed.
- **The authors kept every edge, including single-synapse ones** (the FlyWire 630 tables they
  distribute contain them, as the table above shows), and they used one `w_syn` for every
  synapse. Re-adapting MaleCNS with a threshold or a weight departs from their published method.

These statements were confirmed against the paper (Shiu et al., Nature 2024, main text and
Methods) and are cited in the durable doc:

- **`w_syn` calibration.** `w_syn` is the model's only free parameter, calibrated on FlyWire:
  the authors chose it so that activating the sugar GRNs at 100 Hz drove MN9 to roughly 80% of its
  maximal firing. There is no density-matching or MaleCNS-specific derivation; the single
  FlyWire-calibrated weight applied unchanged to the denser MaleCNS connectome is why MaleCNS
  ignites activity across much of the network.
- **Controls.** The paper's control is *shuffled connectivity* — the connectivity weights shuffled
  at random while preserving the global weight distribution. MN9 was activated in 100% of
  real-connectome simulations and in only 1 of 100 shuffled ones. The paper reports **no** control
  that drives random non-gustatory neurons and requires MN9 to stay silent, so the silence criterion
  this project wrote for the gate has no counterpart in the paper, and the selectivity reading stands.
- **Validation.** Input selectivity was checked experimentally: 10 of 11 predicted MN9 activators
  were confirmed in a 106-cell-type optogenetic screen, and 91% of 164 testable predictions held.
  The authors caution that absolute firing-rate predictions are unlikely to be accurate, which is
  why a ratio-based selectivity bound, not an absolute-rate bound, is the appropriate criterion.

## Option 1: restate criterion 2 as selectivity

### Scientific justification

The model separates sugar input from control input on MaleCNS by a factor of about 20–130 on the left MN9
(156 Hz against 1.17–6.97 Hz in Brian2), in both simulators. As described above, selectivity is what
the authors validated. The failure is a property of the reference model on this connectome, and
it is reproduced by the reference simulator itself. The gate measures whether the platform runs
the published model correctly, and it does. Holding the platform to a criterion the reference
fails measures the model, not the platform.

### The criterion, stated before any rerun

For each MaleCNS MN9 *m*, with input over the same number of positions (77, less any that coincide
with the gustatory class — the helper logs the surviving `controlNeurons` count), at the same rate
(150 Hz), for the same trials:

> rate(*m* | control) ≤ 0.05 × rate(*m* | sugar), where rate(*m* | sugar) is read from the
> **Brian2 150 Hz reference** (`male-cns_150Hz/rates.safetensors`) that the test already loads.

- The denominator comes from the reference rather than from a second AR run. This keeps the test
  to one simulation, and a correct sugar rate is already guaranteed by `maleCns150Hz`.
- The criterion is applied to both MN9s. The right MN9 is driven far more weakly by sugar (37.9 Hz),
  so its bound is about 1.9 Hz against 7.8 Hz for the left.
- It is a one-sided bound. The model is not required to be silent, only to keep the
  sugar-specific readout an order of magnitude or more above control.

Measured against this criterion:

| | Left: control / bound | Right: control / bound |
|---|---|---|
| AR (the failing run, and the verification run) | 3.77 / 7.81 (2.4%) | 0.83 / 1.90 (2.2%) |
| Brian2, run 1 / run 2 | 1.17, 1.50 / 7.81 (0.7–1.0%) | 0.0, 0.07 / 1.90 |
| Brian2 without `GNG103` (not the test's set) | 6.97 / 7.81 (4.5%) | 1.33 / 1.90 (3.5%) |

The bounds are 5% of the Brian2 150 Hz sugar rates (156.10 Hz left, 37.93 Hz right). The
percentages in brackets are the ratio control / sugar rate, the quantity compared with 5%, not the
fraction of the bound used: AR's 2.4% uses about half the bound.

### Why 5%, and how close the measured rates are to it

The figure 5% was proposed after the control was seen, so it must not be presented as a
prediction. It is justified on grounds other than "the AR run passes":

- It is the same relative scale as the MN9 agreement tolerance already in `assertRatesAgree`.
- On the left MN9 it sits a factor of 5–7 above both Brian2 runs on the test's own input set
  (0.75% and 0.96% of the sugar rate), and much further above them on the right MN9.
- It still fails any model in which control input drives MN9 to even a twentieth of its sugar
  response, which is a meaningful loss of selectivity.

The margin is not large, and the owner should see this before deciding. Trial-to-trial variance of
the widespread activity is high (±70% of spikes per trial). AR's own run reached 2.4%, and a
different 77-neuron set (without `GNG103`) reached 4.5% in Brian2. A stricter bound (2%) would have
failed AR's measured run, which sits inside Brian2's spread, so it would test variance rather than
correctness. A looser one (10%) would add little that the comparison tests do not already cover.
**Recommended: 5%, as proposed in the task.** The owner may set a different figure. Whatever is
chosen is fixed before the verification run and not revised after it.

### What changes

- `ConnectomeNetworkDatasetTest.maleCnsNonGustatoryInputLeavesMn9Silent` changes from "0 ± 0.5 Hz" to the
  selectivity bound. The method name describes the old contract, so it is renamed to describe
  the new one (for example `maleCnsNonGustatoryInputIsSelectiveForMn9`), and its javadoc states
  the criterion and why MaleCNS differs from FlyWire. The rename and the new assertion are one
  change to one existing test.
- `assertControlLeavesMn9Silent` stays exactly as it is for FlyWire. The MaleCNS method calls
  a selectivity assertion that takes the reference's MN9 rates. Running the control network
  ("drive *count* evenly spread neurons outside an excluded set, at 150 Hz, and return mean
  rates") is shared by both assertions, so it is factored once rather than duplicated. Only the
  final assertion differs.
- `docs/internals/neuron-level-connectome-simulation.md`, sections 6 and 7: the "MaleCNS is not a
  sparse regime" item changes from "open tracker work" to the settled criterion, with its
  justification and the measured margins. The durable doc does not point at this plan.
- The gate plan is already `status: completed` (closed 2026-11-28), with the negative control
  handed to this task. If it still exists when this work lands, a short note recording the
  decision and the final run is appended to its Outcome; its header is left as it is. The durable
  record is the internals doc and the tracker task, not the gate plan (see "Open questions").

**Test contract change, which is an owner decision.** This loosens an assertion on an existing
test, from a ±0.5 Hz absolute band to a relative bound of up to 7.8 Hz. `test-integrity-check` exists
to catch this kind of edit (tolerance weakening, removal of a test method by rename), and an agent
must not make it on its own judgment or find a way past the detector. It needs the owner's
recorded decision on the tracker task. If the detector flags it, the owner approves it on the
pull request; the detector is not edited. The FlyWire control, the three MaleCNS comparisons and
`ConnectomeNetworkTest` (the CI guard) are unchanged.

### What has to be regenerated and rerun

- **Regenerated:** nothing. The connectome, the three Brian2 references and the control input set
  are all unchanged.
- **Rerun, on the macOS/Metal host with the data** (`AR_LONG_TESTS=enabled`,
  `AR_HARDWARE_MEMORY_SCALE=6`, `AR_MALE_CNS_BRIAN2_REFERENCE` set until the owner copy is done):
  the restated control, together with `maleCns100Hz`, `maleCns150Hz` and `maleCns200Hz`, as the
  task's "done when" requires. That is four tests at about 9 minutes each. Also rerun
  `nonGustatoryInputLeavesMn9Silent` (FlyWire), because the shared helper is refactored.
- **CI:** `ConnectomeNetworkTest` in the pipeline profile (unchanged, as a guard on the shared
  code), plus the build validator.

### Overfitting risk

Low, and it lies in the *threshold* rather than in the model. No model parameter, dataset or
reference changes, so nothing about the simulated biology is fitted. The remaining risk is that
5% was chosen with the data in view, which is why it is fixed before the rerun and justified by the
reasons above rather than by the AR measurement. A second risk is that the restated criterion is
too weak to catch a real platform regression on the control. The control was never the test that
catches such regressions. The three comparison tests, which hold every neuron above 10 Hz to a
median of 3% and a p90 of 8%, are, and they are unchanged.

## Option 2: re-adapt MaleCNS out of the widespread-activity regime

### Scientific justification

There is a real argument: MaleCNS reconstructs more synapses per neuron than FlyWire, so `w_syn` 0.275 mV
may be calibrated for a different count density. An adaptation that brings the per-neuron synaptic
drive down to FlyWire's could be argued to be the faithful transfer of the model. Excluding
single-synapse edges is also common practice in connectome analysis, because those edges are the
least reliable.

### Why there is no principled re-adaptation value

None of the three levers has a value given by the data or by the authors:

- **`--min-count`.** No threshold matches FlyWire on both measures at once (table above). With ≥ 10,
  MaleCNS synapses per neuron are close to FlyWire's (404 against 414), but edges per neuron drop to 16.5
  against 115. That is a different graph, and it also cuts edges the authors kept on FlyWire. Thresholds of
  2–5 leave the synapses per neuron 1.3–1.6× FlyWire's (539–682 against 414), so whether any of them leaves the
  widespread regime is unknown until tried. In practice the threshold would be picked by stepping it until the
  control goes quiet.
- **MaleCNS-specific `w_syn`.** Scaling by the synapse ratio gives 0.275 × 414.4 / 743.6 ≈ 0.153 mV.
  That is a derivation, but only one of several (per-edge, per-input-neuron or per-active-neuron
  normalisations give different numbers). The authors calibrated `w_syn` against a functional
  outcome on FlyWire, not against synapse density, so matching density is not their method either.
- **Restricted body set** (for example, excluding the mushroom-body APL/DPM/MBONs and ExR6 that dominate
  the widespread activity). This removes exactly the neurons that misbehave. It is the plainest
  form of fitting the connectome to the test, and it needs new filtering code in `male_cns.py`.

Each of these changes the model the gate reproduces. After the change, the gate shows that the
platform matches Brian2 on a model that *this project* adapted, not on the published model, and
whether the adapted model still makes the paper's predictions (sugar drives MN9; which central
neurons are recruited) would itself have to be re-established. Lowering the overall excitability
enough to stop the control ignition is also likely to change the sugar response, which today
ignites within 30–90 ms and is steady.

### What changes

- No Java change for `--min-count` or `w_syn`: both are existing script options, and the synapse weight
  reaches the tests through the manifest's `synapse_mv`. A restricted body set needs a new filter in
  `male_cns.py`/`connectome_csr.py` and its pytest coverage (`test_male_cns.py`, `test_connectome_csr.py`).
- The test contract does not change textually, but its meaning does. The "MaleCNS" that every MaleCNS test
  names becomes the adapted connectome. If the CSR is reconverted in place, `maleCnsTotals` and `maleCnsSpotChecks` and
  `ConnectomeThroughputBenchmarkTest` (whose published Metal/native step times are in the internals
  doc) silently change subject as well. A new CSR directory and a property for it would avoid
  that, at the cost of a second MaleCNS dataset that every MaleCNS consumer has to choose between.
- The cell-type rate work's assets under `male-cns/cell-type-matrix` and
  `cell-type-rate-reference` are built by `male_cns_cell_types.py` from the raw MaleCNS release, not
  from the neuron-level CSR, so a `--min-count` threshold or a `w_syn` change leaves them as they
  are. Only a restricted body set implemented in the shared `male_cns.py` reading code could reach
  them, and would then need a decision of its own.
- The internals doc's MaleCNS numbers (sections 6 and 7, the throughput figures) are rewritten.

### What has to be regenerated and rerun

On the macOS/Metal host that holds the data, written by the owner or by an account that can write
the shared directory:

1. Reconvert (only for the threshold or body-set levers): `connectome_csr.py --dataset male-cns
   --source <MaleCNS release dir> --output <new csr dir> --min-count <k>` (`--source` and `--output`
   are required), then `NeuronConnectomeDatasetTest.maleCnsTotals`/`maleCnsSpotChecks` against it.
2. Regenerate the three Brian2 references (`brian2_reference.py experiment --repo <model repo>
   --connectome <new csr dir> --name male-cns_<rate>Hz --stimulate-types LB3a,LB3b,LB3c,LB3d
   [--synapse-weight <mV>] --rate 100|150|200 --trials 30 --processes 15 --output <dir>`), about 6 minutes each.
3. Regenerate at least two Brian2 control runs on the test's input set, to show the reference now
   meets the silence criterion and to re-measure Brian2-vs-Brian2 spread.
4. Rerun all four MaleCNS tests (about 9 minutes each on Metal) and the throughput benchmark.
5. Probably repeat steps 1–4 for several candidate values, which is the search described below.

### Overfitting risk

High. Choosing *k*, `w_syn` or a body set by whether `maleCnsNonGustatoryInputLeavesMn9Silent` passes
is tuning a model parameter to a test, which the gate plan and the task both rule out ("scientific
choices that have to be made before the comparison is rerun, not tuned by the agent"). Avoiding that
would need an independent criterion fixed in advance: for example, a target per-neuron
drive, or the published FlyWire sugar-response profile reproduced on MaleCNS. That criterion would
itself need justification from the literature. It is a research project, not a gate condition.

## Recommendation

**Option 1, the selectivity criterion at 5%, for MaleCNS only**, because:

1. It is the only option where the platform is held to what the reference model can do. With
   option 2, the platform would not be failing the gate; the model's own regime would.
2. It matches what the authors validated, which was selectivity of sensorimotor predictions, not silence
   under arbitrary input.
3. It changes no model parameter, dataset or reference. The passing comparisons keep their meaning
   ("the unchanged published model on MaleCNS, matched against Brian2").
4. Its cost is one test's assertion and a documentation update, verified by four Metal runs. Option 2
   would regenerate every MaleCNS asset, probably more than once.
5. Its overfitting risk is limited to a threshold that is stated in advance and argued on
   independent grounds. Option 2's risk is in the model itself.

What option 1 gives up, and should be recorded: MaleCNS under the Shiu parameters is in a
widespread-activity regime that FlyWire is not. The platform's MaleCNS results are therefore valid as
"the published model on MaleCNS", not as a biologically calibrated MaleCNS model. The internals doc
already states this limit, and it should go on stating it.

**Follow-up, not gating:** file a research task, *"Calibrate the Shiu et al. model for MaleCNS
density: min-count / w_syn sensitivity with criteria fixed in advance"*. It would sweep `--min-count` ∈ {1, 2, 3, 5}
and `w_syn` scaled by synapse density. It judges each point by **pre-registered** criteria that
do not include the negative control: sugar still drives MN9, the number of active neurons is
comparable to FlyWire's (233–296 above 10 Hz in the gate's sugar runs, against about 13.8k on
MaleCNS), and onset is stable from trial to trial. It
reports the result without changing the gate. This keeps the scientific question open without
letting it decide whether a test passes.

## Implementation steps (option 1, after the owner records the decision)

1. **Confirm the citations** about the authors' calibration and controls (see "What the original
   model's authors validated") and show them to the owner, since they can change the
   recommendation; cite them in the internals doc.
2. **Record the decision** on tracker task `130005e1-0dad-45d6-ae16-2d050fcf4f99`, after step 1:
   the option, the fraction (5% unless the owner sets another), the denominator (the Brian2 150 Hz
   reference), and that FlyWire keeps its silence assertion. Store it as an ar-manager memory as well.
3. **Change the test** in `ConnectomeNetworkDatasetTest`:
   - Factor out the control run (select the evenly spread neurons outside the excluded set, run
     `ConnectomeNetwork.meanRates` at 150 Hz, destroy the network, return the rates). Keep
     `assertControlLeavesMn9Silent` for FlyWire on top of it, with its assertion unchanged.
   - Add the MaleCNS selectivity assertion. It reads the 150 Hz reference's `rates` through
     `StateDictionary`, keeps it open for as long as its values are used, and asserts, for each
     MN9 index, `control ≤ 0.05 × reference`. It logs both rates and the ratio as
     `mn9ControlRate=`, `mn9SugarReferenceRate=` and `mn9ControlRatio=`, with no decorated prefixes. The fraction is
     a named constant on the test class, with javadoc giving its justification.
   - Rename the MaleCNS method to describe selectivity and rewrite its javadoc. State the actual
     control-set size from the verification run's logged `controlNeurons=` value, not "77 neurons",
     since positions on the gustatory class are dropped. Keep `@Test(timeout = 2400000)`,
     `@TestDepth(2)` and `@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)`
     exactly as they are. No skip, no assumption guard, no environment gate. A missing dataset still fails.
4. **Update the durable doc** `docs/internals/neuron-level-connectome-simulation.md`: in section 6, list
   the negative controls and their criteria (FlyWire silent; MaleCNS selective at 5%, with the measured
   ratios and the actual control-set size from the logged `controlNeurons=` count). In section 7,
   restate the MaleCNS item as a settled limit of the model rather than open
   work. Do not cite source line numbers or this plan.
5. **Note the outcome in the gate plan, if it is still present.** It is already closed
   (`status: completed`, `closed: 2026-11-28`) and the plan sweep may have removed it; if it is
   there, append the decision and the verification results to its Outcome and leave its header
   alone. Nothing depends on this step: the internals doc (step 4) and the tracker task (step 1)
   carry the record.
6. **File the non-gating calibration follow-up** described above, after checking the tracker for
   an existing one.

## As built

Option 1 was implemented as planned. What each step delivered:

1. **Citations confirmed.** The `w_syn` calibration (FlyWire, 80%-of-maximal-MN9 rule), the
   shuffled-connectivity control (MN9 in 100% of real vs. 1 of 100 shuffled simulations), the
   experimental input-selectivity validation (10 of 11 activators, 91% of 164 predictions) and the
   authors' caution on absolute rates were confirmed against Shiu et al. (Nature 2024) and cited in
   the internals doc. The paper reports no random-input silence control.
2. **Decision recorded.** The owner confirmed option 1 at 5%, with the Brian2 150 Hz reference as
   the denominator and FlyWire keeping its silence assertion, on tracker task `130005e1`.
3. **Test changed** (commit `d4f7ee164`, `ConnectomeNetworkDatasetTest`). The control run was
   factored into `controlRates(...)`, shared by both controls. `maleCnsNonGustatoryInputLeavesMn9Silent`
   became `maleCnsNonGustatoryInputIsSelectiveForMn9`, asserting each MN9 at no more than
   `MALE_CNS_CONTROL_FRACTION` (0.05) of its Brian2 150 Hz sugar rate via
   `assertControlIsSelectiveForMn9`. The FlyWire `assertControlLeavesMn9Silent` keeps its 0 ± 0.5 Hz
   assertion. Annotations, timeout and profile exclusions are unchanged.
4. **Durable doc updated.** `docs/internals/neuron-level-connectome-simulation.md` states both
   control criteria in section 6 (with the citations above) and the settled MaleCNS limit in
   section 7; the `studio/bioscience` README matches.
5. **Gate plan noted.** The decision and verification were appended to the Outcome of
   `PLAN-20261124-malecns-shiu-gate.md`.
6. **Follow-up filed.** The non-gating calibration study is tracker task `064d0c80`, which also
   covers reproducing the paper's 80%-of-maximal rule on MaleCNS.

**Metal verification** (commit `d4f7ee164`, `AR_LONG_TESTS=enabled`, `AR_HARDWARE_MEMORY_SCALE=6`):
77 control neurons; left MN9 3.77 Hz (2.4% of 156.10 Hz), right MN9 0.83 Hz (2.2% of 37.93 Hz), both
inside the 5% bound. `maleCns100Hz`, `maleCns150Hz` and `maleCns200Hz` pass, and the FlyWire
`nonGustatoryInputLeavesMn9Silent` control still passes at 0.0 Hz after the shared-helper refactor.

## Verification

On the macOS/Metal host with the MaleCNS data, with `AR_LONG_TESTS=enabled`, `AR_HARDWARE_MEMORY_SCALE=6`, and
`AR_MALE_CNS_BRIAN2_REFERENCE=/Users/worker/models-derived/male-cns/brian2-reference` unless the
owner has copied the references to the shared default. Use the MCP test runner (a bounded
selection, under 40 minutes per invocation):

1. `ConnectomeNetworkDatasetTest`: the restated MaleCNS control, then `maleCns100Hz`, `maleCns150Hz` and
   `maleCns200Hz` (split across invocations to stay under the time cap). All four pass. Record the
   control's MN9 rates and ratios.
2. `ConnectomeNetworkDatasetTest.nonGustatoryInputLeavesMn9Silent` (FlyWire) passes at 0 ± 0.5 Hz,
   unchanged, which shows the refactor did not alter the FlyWire control.
3. `ConnectomeNetworkTest` passes in the pipeline profile (the CI guard).
4. Build validator (checkstyle, code_policy, test_timeouts, duplicate_code). Also run the inline-comment and
   temporary-identifier checks named in `CLAUDE.md` on the diff.
5. In the pull request description, state the contract change, the owner's recorded decision and
   the measured ratios, so that `test-integrity-check` findings on this method can be reviewed by
   the owner against that decision.

Done when the criterion is recorded on the tracker task and the four MaleCNS tests pass together on
Metal, as the task requires.

## If option 2 is chosen instead

1. The owner fixes, **before any run**, which lever and value to use and the reason for it,
   independent of the control's outcome (for example: "`w_syn` scaled to FlyWire's synapses per
   neuron, 0.153 mV").
2. Reconvert to a **new** CSR directory (for a threshold or body set), add the property and fallback
   for it beside `AR_MALE_CNS_CSR` in `NeuronConnectomeChecks`, and decide which MaleCNS consumers move to it.
3. Regenerate the three references and two control runs as listed under option 2. Confirm that Brian2 meets the
   silence criterion *before* running AR. If it does not, stop and report: do not try another value
   without a new owner decision.
4. Rerun the four MaleCNS tests, `maleCnsTotals`/`maleCnsSpotChecks` on the new directory, and the
   throughput benchmark. Update the internals doc's MaleCNS numbers.
5. Record in the internals doc that the MaleCNS results are for an adapted model, and how it was adapted.

## Open questions

- **The gate plan may be swept before this lands.** `PLAN-20261124-malecns-shiu-gate.md` is
  `completed` with `closed: 2026-11-28`, and `tools/ci/sweep-plans.py` removes plans closed more
  than 14 days ago. Its Outcome is the only written record of the measurements this plan quotes
  (the per-run MN9 rates, the Brian2-vs-Brian2 spread, the `GNG103` run). The tables in "Current
  state" carry the numbers the decision needs, but the owner may want the gate's Outcome moved
  into the internals doc (section 6) before the sweep, independently of which option is chosen.
- **The paper's calibration and controls are confirmed (closed).** The reading of Shiu et al. was
  checked against the paper (main text and Methods). `w_syn` is the only free parameter, calibrated
  on FlyWire by the 80%-of-maximal-MN9 rule; the paper's control is shuffled connectivity (MN9
  activated in 100% of real vs. 1 of 100 shuffled simulations), and it reports no random-input
  silence control. Selectivity is therefore the faithful translation, as the recommendation
  assumed. These facts are cited in the durable doc. The owner saw them and confirmed option 1 at
  5%, recorded on the tracker task.
- **The 5% margin is thin against variance.** One Brian2 run on a different control set (without
  `GNG103`) reached a ratio of 4.5% on the left MN9, about nine-tenths of the 5% bound. The test
  fixes both the control set (deterministic spreading) and the Poisson seed (`ConnectomeNetwork`
  is built with seed 0), so a rerun on the same host should not wander across the bound; but any
  change to the spreading rule, the gustatory class, the seed or the number of replicas puts the
  control on different input, which may land nearer it. The owner may prefer to record the
  per-MN9 ratios as a monitored value rather than treat 5% as a settled margin.
- **The references still live in the worker account's directory.** Until the owner copies them to
  `/Users/Shared/models-derived/male-cns/brian2-reference`, the verification depends on
  `AR_MALE_CNS_BRIAN2_REFERENCE`. Option 1's new assertion reads that reference's rates, so the
  dependency grows rather than shrinks.

## Estimated complexity

**Small** for option 1: one test method and a factored helper, a documentation update and four
long-running Metal runs. **Large** for option 2: asset regeneration, a choice of consumers,
probably several iterations, and a weaker scientific claim at the end.
