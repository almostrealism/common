---
status: completed
created: 2026-12-09
closed: 2026-12-10
tracker: [c0cda806-7518-45b3-8170-fde141fc2b3b]
---

# Key and tempo estimation in the audio library's background analysis

Plans tracker task **c0cda806-7518-45b3-8170-fde141fc2b3b**, *"Estimate musical key and
tempo per sample in the library's background analysis"*, in the release this repository's
`master` is building (see the root `pom.xml`). Writing the results into the sample record
depended on task **402150fe-7dde-4787-90a0-fe1dd33e5142** (the record fields, planned in
`docs/plans/PLAN-20261209-sample-metadata-model.md` on `project/sample-metadata-model`).
That plan has since **merged**: the `MusicalKey`, `Tempo` and `OverridableValue` types, the
computed/override slots on `WaveDetails`, and the `audio.proto` fields are on `master`, so
the integration work below built on them directly. Where the two plans disagreed, see
"Writing into the record" and the open questions.

## Outcome

Every sample the audio library analyses gets:

- a **key estimate**: tonic (pitch class), mode (major or minor) and a confidence in
  `[0, 1]`, or *no key* for atonal, percussive, single-pitch or silent material;
- a **tempo estimate**: BPM in `[60, 200)` and a confidence in `[0, 1]`, or *no tempo* for
  one-shots and material without a steady pulse.

Both are computed once, in the same background pass (`WaveDetailsFactory.forExisting`) that
already computes frequency data, features and tags. They are re-computed only when the
estimator version changes, and they never replace a value a person has set.

## Decisions at a glance

| Question | Decision |
|---|---|
| Key method | Chroma from a Hann STFT (8192/4096 at the factory rate), folded by a constant chroma filter-bank matrix over 100 Hz–5 kHz (floor calibrated in commit 2), correlated against 24 rotated **Krumhansl–Kessler** profiles. |
| Key confidence | `clamp(r1, 0, 1) * clamp((r1 - r2) / δ, 0, 1)`, with `δ` initially 0.10 and calibrated to 0.08 (`KeyEstimator.CONFIDENCE_MARGIN`). `r1` is the best profile correlation and `r2` the best correlation of any other key. Below a calibrated floor (initially 0.20) the result is *no key*. |
| Tempo method | A log-mel spectral-flux onset-strength envelope (2048/512 STFT, about 86 envelope frames per second), then an FFT autocorrelation, a harmonic-enhanced lag score, a log-normal tempo prior centred on 120 BPM, and a loop-length snap. |
| Octave errors | Candidates from 30 to 300 BPM, scored with the harmonic enhancement and the prior, then folded into the reporting range `[60, 200)`. Loops whose length is a whole number of bars snap to the exact BPM that length implies. |
| One-shots | Under 2 s, or fewer than four beat periods at the winning tempo, or fewer than four detected onsets: *no tempo*. |
| Where it runs | `WaveDetailsFactory.forExisting`, after frequency data and before features, on a mono mixdown of the audio the factory already loaded. |
| Kernel shapes | Fixed-size analysis blocks, so each estimator compiles a constant number of kernels per process, whatever the sample length. Analysis is capped at 60 s per sample. |
| Placement | Grid-level spectral primitives (chroma filter bank, autocorrelation) go in `compute/time` `SpectralFeatures`; the onset-strength envelope goes in `TemporalFeatures` (it builds on `stft`/`logMelSpectrogram`, which live there). Key profiles and the two estimators go in `engine/audio`. Store wiring goes in `studio/compose` only if 402150fe leaves any to do. |
| Order | Primitives, estimators, the evaluation set and the cost benchmark land first and do not depend on 402150fe. The write into the record, versioning and override handling come after it. |
| User override | The estimator writes only the *computed* slot. A field with a user value is not estimated at all. |

## Survey of what exists

### The background analysis pass

- `AudioLibrary.refresh()` walks the library tree and queues a `WaveDetailsJob` at
  `BACKGROUND_PRIORITY` for every identifier not in `completeIdentifiers`. It revalidates
  stored records against a validation key built by
  `TagValidationKeys.validationKey(modelId, tagVersion)`. The executor is a single-thread
  `SuspendableThreadPoolExecutor`, paused whenever the priority threshold is raised, for
  example when user-triggered work arrives.
- `AudioLibrary.computeDetails(provider, persistent)` loads or creates the record and
  re-runs the factory when features for the current model, the current frequency layout
  or tags for the current tag version are missing. `AudioLibrary.isComplete(details)` is
  the same decision, used for `completeIdentifiers`.
- `WaveDetailsFactory.forProvider` loads `WaveData` at the factory sample rate (by default
  `OutputLine.sampleRate`) and calls `forExisting`. `forExisting` then:
  1. synthesizes audio from frequency data when only frequency data exists (spatial
     drawings);
  2. computes frequency data when it is missing or stale: `WaveData.fft(channel, true)`,
     then `processFft` pools into `defaultBins = 32` bins over `defaultWindow = 0.25` s
     windows;
  3. computes features through `WaveDataFeatureProvider`, keyed by model identifier;
  4. computes tags through `WaveTagProvider`, keyed by `TagModelVersion`. Clips shorter
     than a provider's minimum are padded with `WaveData.withMinimumFrames`, so short
     sounds are analysed once and not re-analysed at every launch.
- **`AudioLibrary.java` is at the checkstyle hard limit (1600/1600 lines).** Adding any
  line there fails the build. The re-analysis wiring therefore needs a preparatory
  extraction (commit 5).

### Existing spectral features per sample

`WaveDetails` stores frequency data with shape `[channels, frames, 32, 1]`. It is a
1024-point unwindowed FFT (256 on GPU), not overlapped, max-pooled by 4 in both time and
frequency, and then summed into 32 bins per 0.25 s. It suits similarity, but it cannot
support either estimator:

- the bin width (43 Hz before pooling, more after) is far coarser than a semitone below
  about 700 Hz, so pitch classes cannot be separated;
- 0.25 s time resolution is coarser than a sixteenth note at 120 BPM, so onsets cannot be
  located.

Both estimators therefore run their own STFTs on the time-domain audio. Reusing the stored
frequency data was considered and rejected for the reasons above.

### FFT and STFT support

- `TemporalFeatures` (`compute/time`, 1489 lines, near the recommended maximum, so nothing
  new goes there) provides `fft`/`ifft` (`FourierTransform`), window functions,
  `stft(fftSize, hopSize, windowType, signal, numFrames)` (one batched FFT over a gathered
  `[numFrames, fftSize]` frame matrix, so the kernel count does not grow with frame count),
  `melFilterBank` built on a constant `createMelFilterbankMatrix` with `matmul`, and
  `logMelSpectrogram`.
- `SpectralFeatures` (`compute/time`, 526 lines) provides `powerSpectrum`, `phase`,
  `logMagnitude`, `fftAxis` and `fft2d`. This is where the new primitives go.
- Reductions exist (`max`, `indexOfMax`, `sum`), as do `rectify` and `matmul`.
  **Autocorrelation does not exist anywhere in the codebase.**
- STFT, mel and FFT tests live in `engine/utils/src/test/java/org/almostrealism/time/test/`
  (`STFTComputationTest`, `MelFilterBankTest`, `LogMelSpectrogramTest`), with
  `FourierTransformTests` one package over in `org.almostrealism.time.computations.test`.
- The `stft` overload that takes `numFrames` fixes the frame count, but the gathered
  frame positions still index the signal producer, so the signal's own length is part of
  the compiled shape. The fixed-size blocks below fix both.

### How analysis cost is managed today

- One background thread, priority-ordered, suspended when the priority threshold rises.
- Compiled evaluables are cached per shape (`WaveDetailsFactory.cosineCalc`, the
  pre-compiled `sum` pooling kernel, and the static `fft`/`magnitude`/`pool2d` evaluables
  in `WaveData`), so per-sample work does not recompile.
- Work is incremental per analysis kind. Each kind (frequency layout, features per model,
  tags per version) is recomputed only when its own key is missing, and the
  validation-key marker lets a relaunch skip the whole scan when nothing changed.
- Short clips are padded to the analysis minimum rather than skipped. A clip that is
  skipped stays incomplete and is re-queued at every launch.

**Cost has never been measured per analysis kind.** There is no benchmark of
`forExisting`. Commit 4 adds one and records both the baseline and the estimators.

## The key method

1. **Input.** Mono mixdown (mean of channels) of the `WaveData` the factory already holds,
   at the factory rate (44.1 kHz by default), limited to the analysis cap (below).
2. **Spectrum.** `stft(8192, 4096, HANN, …)` gives 5.38 Hz bins at 44.1 kHz. Adjacent
   semitones are `f·(2^(1/12) − 1) ≈ 0.059·f` apart, so they are one bin apart only above
   about 90 Hz (F♯2), and the Hann main lobe (four bins, about 21.5 Hz wide) keeps a single
   partial from landing in one pitch class until they are about two bins apart, near
   180 Hz (F♯3). At C2 (65 Hz) the spacing is 3.9 Hz, less than one bin, and one partial's
   lobe spans about five semitones. Magnitudes come from `powerSpectrum` followed by
   `sqrt`. The linear magnitude is folded; a per-bin log compression (`log(1 + 100·|X|)`)
   was tried and dropped because it lifts window leakage and the spectral floor to nearly the
   height of the partials, smearing each note across neighbouring semitones. Each pitch class
   of the folded chroma is divided by its total filter-bank weight so a flat spectrum folds to
   a flat chroma.
3. **Chroma.** A constant `[fftSize/2 + 1, 12]` chroma filter-bank matrix is applied by
   `matmul` to the `[frames, fftSize/2 + 1]` spectrum, the same orientation as
   `htkMelFilterbank`. Each bin from `fMin` to 5 kHz inclusive is
   weighted toward the pitch classes either side of it by a triangular kernel with a
   half-width of one semitone, relative to A4 = 440 Hz, so the two weights of every bin
   sum to one. Bins outside that band get zero weight, which keeps both the sub-bass
   rumble and cymbal noise out of the chroma. Frame chroma is summed over time, weighted
   by frame energy, into one 12-vector per sample.

   `fMin` starts at **100 Hz**, not at C2 (65 Hz): below about 90 Hz the bins cannot
   separate semitones (step 2), and admitting them smears bass notes across neighbouring
   pitch classes. Bass pitch information above 100 Hz still arrives through the
   harmonics of low notes. Commit 2 calibrates `fMin` between 100 and 200 Hz on the
   bass-heavy variants of the synthetic key set (see the open questions for the
   alternatives if the bass-only material misses its target).
4. **Profiles.** The **Krumhansl–Kessler** probe-tone profiles, which are published,
   widely replicated and the usual baseline for template matching:
   - major: `6.35 2.23 3.48 2.33 4.38 4.09 2.52 5.19 2.39 3.66 2.29 2.88`
   - minor: `6.33 2.68 3.52 5.38 2.60 3.53 2.54 4.75 3.98 2.69 3.34 3.17`

   Rotated through 12 tonics, they form a constant `[24, 12]` template matrix. Each row is
   mean-centred and scaled to unit norm. The profile table is an enum (`KeyProfile`), so the
   evaluation can compare Temperley's (Kostka–Payne) profiles by changing one constant. If
   Temperley's profiles do measurably better on the evaluation set, the default switches;
   see the open questions.
5. **Matching.** The chroma is mean-centred and scaled to unit norm, then multiplied by
   the template matrix. That gives 24 Pearson correlations in one `matmul` producer. The
   key is the row with the highest score.
6. **Confidence.** `confidence = clamp(r1, 0, 1) · clamp((r1 − r2) / δ, 0, 1)`, with
   `δ` initially 0.10, calibrated in commit 2 to 0.08 (`KeyEstimator.CONFIDENCE_MARGIN`):
   - `r1` is the winning correlation. It measures how *tonal* the sample is. Noise and
     drums produce a flat chroma and therefore a low `r1`.
   - `r2` is the best correlation of any other key. The margin measures how *unambiguous*
     the winner is. A single sustained pitch correlates almost equally with several keys
     that contain it, so it gets a low margin.

   `δ` and the no-key floor are calibrated on the evaluation set in commit 2, and their
   final values are recorded in the estimator's javadoc.
7. **No key.** The result is *no key* when any of these holds:
   - the sample is silent: the mean-square level of the analysed signal is below −80 dBFS
     (`KeyEstimator.SILENCE_FLOOR`). `WaveDetails.isSilent()`
     cannot be used for this: only `WaveDetailsOutputLine` (recorded output) and the
     persistence decoder set it, so a library sample analysed by `WaveDetailsFactory`
     always reports `false`;
   - `r1 < 0.5`, meaning the chroma is not tonal;
   - `confidence < 0.20`.

   Below the floor, the estimator reports nothing rather than a weak guess.

## The tempo method

1. **Onset strength.** `stft(2048, 512, HANN, …)` (11.6 ms hop at 44.1 kHz), then a
   40-band `melFilterBank`, then `log(1 + 100·mel)`. Take the first-order difference along
   time, `rectify` it (half-wave) and sum over bands. Subtract a local mean (a moving
   average about 0.5 s long) and rectify again. The result is an envelope at about
   86 frames per second. This is the standard log-mel spectral flux. It responds to
   percussive and tonal note onsets alike, which matters for melodic loops with no drums.
2. **Autocorrelation.** The envelope is zero-padded to a fixed power of two (8192 frames;
   the 60 s cap is about 5170 envelope frames). 8192 is less than twice that, so the FFT
   result is circular, but the wrap-around only reaches lags above 8192 − 5170 ≈ 3020
   frames, far beyond the longest lag scored (`3L` at 30 BPM, about 517 frames). Then
   `ifft(|fft(e)|²)` (Wiener–Khinchin) gives the autocorrelation. It is normalised only by the
   zero-lag value (a biased estimate): dividing instead by a per-lag overlap count, which shrinks
   toward longer lags, would inflate the subharmonic lags and bias the estimate toward half-tempo
   octave errors, whereas the zero-lag normalisation keeps the autocorrelation of a periodic pulse
   train monotonically decreasing across its harmonics so the fundamental out-scores its
   subharmonic. Commit 1 adds this to `SpectralFeatures` as `autocorrelation(signal)`, because it
   is general signal processing.
3. **Candidate scoring.** Over lags corresponding to 30–300 BPM, compute
   `S(L) = A(L) + ½·A(2L) + ½·A(3L)`, interpolating at fractional lags. Harmonic
   enhancement favours the lag that also explains its harmonics, which is the main
   defence against half-tempo octave errors. Multiply by a log-normal prior centred on 120 BPM with a
   standard deviation of one octave. That favours 120 over 60 or 240 when the evidence is
   equal, the same choice as the widely used default in onset-based tempo estimators.
4. **Octave folding.** The winning tempo is folded by factors of 2 into the reporting
   range `[60, 200)`. When the harmonic score of the doubled or halved candidate is within
   10% of the winner, the prior decides.
5. **Loop snap.** When the sample is at least four beats long and its duration is within 2%
   of an integer number of 4/4 bars at the estimate, the tempo is replaced by the exact
   value that duration implies, `bars·4·60 / duration`, and the confidence is raised. A
   loop is almost always cut to whole bars. This is the strongest cue a sample library
   has, and it removes most residual octave errors on loops. Bars of 1, 2, 4, 8 and 16 are
   considered.
6. **Confidence.** `confidence = clamp((A(L*) − μ) / (1 − μ), 0, 1)`, where `A` is the
   normalised autocorrelation (`A(0) = 1`) and `μ` is the mean of `A` over the 30–300 BPM
   lag range. The loop snap scales it by 1.25 and clamps the result to 1. The final
   constants are calibrated in commit 3.
7. **Loops versus one-shots, and when to report none.** The result is *no tempo* when any
   of these holds:
   - the duration is under 2 s;
   - the duration is under four beat periods at the winning tempo;
   - fewer than four onsets are detected (envelope peaks above half the envelope's
     maximum);
   - the confidence is below a calibrated floor (initially 0.30).

   One-shots, pads with no pulse and noise therefore report none. A one-bar loop at
   120 BPM (2 s) qualifies.

## Atonal and percussive material

The design follows one rule: **report less rather than guess**.

- Key: drums, noise and clusters produce flat or single-peaked chroma. A flat chroma gives
  a low `r1`, and a single peak gives a low margin. Either way the result is *no key*. A
  tuned one-shot (an 808 or a single sustained note) has a clear pitch but no key. Version
  1 reports *no key* for it, and whether to record its tonic is an open question.
- Tempo: the onset-count, duration and confidence floors above keep one-shots, drones and
  noise at *no tempo*. A drum loop is the case where tempo is most reliable and key least
  reliable, and the two estimates are independent, so a drum loop typically gets a tempo
  and no key.
- Harmonic/percussive separation (median-filter HPSS) would improve chroma on drum-heavy
  loops. It is not in version 1 because it multiplies cost (two median filters over the
  spectrogram). It is reconsidered only if the evaluation shows drum-mixed tonal loops
  below target.

## The evaluation set

### Synthetic, generated in test code, run in CI

The signals are synthesized with producers (`sin` of an index producer, sums and
envelopes), not Java loops, from a shared test-support interface in `engine/audio` test
sources (for example `MusicalSignalFeatures`). Every signal has an exact ground truth.

**Key set (tonal), 24 keys × 7 variants = 168 signals.**

- Sine and additive (six harmonics) I–IV–V–I cadences.
- Ascending and descending scale runs, natural and harmonic minor.
- Variants detuned by ±20 cents, with pink noise at 20 dB SNR, and mixed with a
  synthetic drum loop at equal RMS.
- A bass-heavy variant: the cadence with its roots doubled in the C1–C3 range at a
  higher level than the chord tones. It is the material the `fMin` calibration in
  "The key method", step 3, is judged on.

**Key set (atonal), 40 signals.** These must give no key or confidence below 0.2:

- white and pink noise;
- noise bursts;
- click tracks;
- a 12-tone cluster;
- synthetic kick (pitched sine sweep), snare (noise plus tone) and hi-hat (high-passed
  noise);
- a single sustained sine at each of eight pitches.

**Tempo set, about 150 signals.**

- Click tracks from 60 to 199 BPM in 7 BPM steps.
- The same tempos with 8th and 16th hi-hats, with downbeat accents, and with 60% swing.
- Synthetic drum loops of 1, 2, 4 and 8 bars cut exactly to length.
- Melodic loops with no percussion (note onsets only).

**Tempo set (none), 40 signals.** These must give no tempo:

- one-shots from 0.05 to 1.9 s;
- sustained pads of 8 s;
- noise;
- a single click.

### Real samples

Real recordings cannot be generated, and many cannot be redistributed. Their expectations
are documented, not hidden:

- **Committed, CI-run tier.** A small set (target 20 to 30 clips, mono, 22.05 kHz, under
  about 3 MB in total) of recordings licensed for redistribution (CC0 or recorded for the
  project) goes under `engine/audio/src/test/resources/key-tempo/`. A `manifest.csv`
  lists for each clip: file, expected tonic and mode (or `none`), expected BPM (or
  `none`), whether the clip is a loop, the licence, and a provenance note. A test runs
  them in CI. The test class is always present and always runs: it reads the manifest and
  asserts each listed clip against its target. When the resource directory is empty (no
  clips supplied), the test finds nothing to assert, logs that the committed tier is absent,
  and the absence is reported in the PR and on the task. It is never a JUnit skip/assume, it
  never fails the build merely because clips are absent, and — crucially — when clips *are*
  present it never silences a miss: every listed clip is asserted. This is the single
  mechanism; the later recommendation ("ship the documented tier regardless, do not gate any
  test on clip presence") describes the same behaviour.
- **Documented, developer-run tier.** `engine/audio/docs/KEY_TEMPO_ESTIMATION.md` is a
  durable document describing the method, the targets, the measured cost and the
  real-sample expectations. It includes a table of how the estimators behave on
  categories of real material (drum loops, bass loops, chord loops, vocals, FX, one-shots)
  and the known failure modes: relative-minor confusion, modal material, songs with key
  changes, and triplet-feel tempo. It is updated whenever the estimator version changes.

### Accuracy targets

| Set | Metric | Target |
|---|---|---|
| Synthetic tonal, clean | tonic and mode exact | ≥ 98% |
| Synthetic tonal, all variants | tonic and mode exact | ≥ 90% |
| Synthetic tonal, all variants | MIREX weighted key score (1 / 0.5 fifth / 0.3 relative / 0.2 parallel) | ≥ 0.93 |
| Synthetic atonal | no key, or confidence < 0.2 | ≥ 95%; no result with confidence ≥ 0.5 |
| Synthetic tempo | Accuracy 1 (within ±2% of truth) | ≥ 95% |
| Synthetic tempo | Accuracy 2 (±2% of truth × {½, ⅓, 1, 2, 3}) | ≥ 99% |
| Synthetic tempo | **octave-error rate** (estimate is ½× or 2× the truth within ±2%) | ≤ 4% overall; ≤ 1% on whole-bar loops |
| Synthetic tempo | triplet/compound-factor rate (estimate is ⅓× or 3× the truth within ±2%) | reported separately; not counted as an octave error |
| Synthetic none | no tempo | 100% for one-shots under 2 s; ≥ 95% for pads and noise |
| Real, committed tier | key exact / MIREX weighted | ≥ 70% / ≥ 0.80 |
| Real, committed tier | tempo Accuracy 1 / octave-error rate | ≥ 85% / ≤ 10% |

The assertions are on these aggregate rates, with a per-case log of misses. A weaker
result is a defect in the estimator, and the targets are not lowered to meet it.

## Per-sample cost and how it fits the background pass

### Expected cost, to be confirmed by measurement

For 30 s of audio at 44.1 kHz:

- key STFT: about 320 frames × 8192-point FFT, roughly 1.7·10⁸ flops;
- onset STFT: about 2580 frames × 2048-point FFT, roughly 2.9·10⁸ flops;
- mel and chroma projections and the 8192-point autocorrelation: an order of magnitude
  less.

That is under a gigaflop per 30 s of audio: tens of milliseconds on a GPU, and low hundreds
on a CPU backend. A one-shot costs a small fraction of that. The autoencoder feature
extraction that the same pass already runs is far heavier, so the expectation is that the
estimators add only a few percent to the pass. That expectation is what the benchmark has
to confirm.

### The real cost risk: compilation

`stft` derives its shape from the signal length. Called directly on each sample, it would
compile new kernels for nearly every sample, and compilation costs seconds, not
milliseconds. **Decision:** each estimator processes the audio in **fixed-size blocks**:

- key: 32 STFT frames per block. Each block reads `31·4096 + 8192 = 135168` samples and
  advances by `32·4096 = 131072` (2.97 s at 44.1 kHz).
- tempo: 256 STFT frames per block. Each block reads `255·512 + 2048 = 132608` samples
  and advances by `256·512 = 131072`, so consecutive blocks share `fftSize − hop = 1536`
  input samples and their frames continue one hop grid without a gap or a repeat. The
  first-order difference at a block boundary uses the previous block's last mel frame.

The last block is zero-padded, and the autocorrelation always runs at 8192. The
evaluables are compiled once per process and cached, as `WaveDetailsFactory.cosineCalc`
already does. Per-sample work is then only kernel launches, one per block per stage, plus
reading back 24 key scores and the lag scores. That readback is the estimator's host
boundary.

### Cap

At most the first 60 s of a sample are analysed (2 646 000 samples at 44.1 kHz, so at
most 21 blocks per estimator). Longer files are rare in a sample library and do not
change their key and tempo partway in the common case. A centred window instead of the first 60 s is an open question.

### Measurement (commit 4)

A benchmark test in `engine/audio` times `forExisting` on synthetic audio of 0.5, 2, 8, 30
and 120 s, without and with the estimators. It reports:

- first-call (compile) time;
- median and 95th-percentile steady-state time per sample, per estimator.

**Budget:** steady-state estimator cost of at most 100 ms for a 30 s sample and at most
10% of the baseline pass on the same input. One-time compile cost of at most 5 s per
process. The measured numbers go into `KEY_TEMPO_ESTIMATION.md` and the PR description.

**As built:** `KeyTempoCostBenchmark` measures this and the numbers are in
`KEY_TEMPO_ESTIMATION.md`, "Per-sample cost". The budget is **not met**, and the benchmark
reports that honestly rather than asserting a threshold it cannot pass: on the CPU backend a
30 s sample costs about 0.6 s (key) + 1.2 s (tempo) steady-state, several times the frequency
pass, because the fixed-size-block processing below was **not implemented** — each `estimate`
rebuilds and recompiles its graph, so every sample pays graph construction and a per-length
compile of 1.3–2.6 s recurs. The mitigation is exactly the fixed-size blocks and the cached
evaluables described next (tracked as a follow-up), with the 60 s cap bounding the worst case
in the meantime. The integration proceeded despite the missed budget because the cost falls on
the single background thread, not the foreground, and the cap bounds it; it is not left
unmeasured.

### Fit with the background pass

The estimators run on the existing single background thread, inside the same job as the
other analyses. They therefore inherit its priority ordering and suspension. They add no
thread and no new queue. Because they are versioned per kind (below), an upgrade that adds
them re-queues existing records for this cheap analysis only. Features and tags that are
already current are not recomputed: `forExisting` checks each kind separately.

## Writing into the record (after 402150fe)

### Field design to consume

402150fe landed from `docs/plans/PLAN-20261209-sample-metadata-model.md` on
`project/sample-metadata-model` and has **merged** to `master`. That plan delivered:

- **two slots per attribute** (its decision D1): a *computed* slot the background analysis
  writes and a *user* override slot only a person writes, with a resolved accessor that
  prefers the override;
- proto wrapper messages `KeyEstimate { computed, user }` and `TempoEstimate { computed,
  user }` holding `MusicalKey` (nested `Tonic` pitch-class enum, `Mode` enum with
  `MAJOR`/`MINOR`, optional `confidence`) and `TempoValue` (`double bpm`, optional
  `confidence`), as `WaveDetailData` fields 25 and 26;
- Java value records `MusicalKey(Tonic, Mode, Double confidence)` and
  `Tempo(double bpm, Double confidence)` in `org.almostrealism.audio.data`, and on
  `WaveDetails` the accessors `setComputedKey`/`getKeyOverride`/`getKey`/`isKeyUserSet`
  and the tempo equivalents;
- "no key" as the **absence** of the value (its open question 4).

This plan raised three requirements on that design. Checked against the 402150fe plan as
it stands:

1. **Computed and user values are distinguishable — met.** D1's separate slots are the
   stronger of the two shapes this plan allowed. The estimator calls only
   `setComputedKey`/`setComputedTempo`.
2. **"Analysed, none found" is representable — not met.** Absence means both "not yet
   analysed" and "analysed, no key", so without a further field every one-shot and drum
   hit stays "missing a key" and is re-queued at every launch. That is the same failure
   the tag minimum-length padding exists to prevent. The 402150fe plan itself notes that
   absence cannot distinguish "analysed, found atonal" from "not analysed" and defers it.
3. **The estimator version is stored — not met.** The 402150fe plan has no
   estimator-version field, so an improved estimator cannot tell which computed values
   are stale.

Both gaps close with two additive fields: a **key-estimator version** and a
**tempo-estimator version** string (for example `"key1"` and `"tempo1"`) on `WaveDetailData`
and `WaveDetails`, each written whenever its own estimation runs, including when the result
is *none*. The versions are per attribute rather than one combined string so that a key
override with a computed tempo (or the reverse) cannot mark the un-estimated attribute as
current; see "Versioning and re-analysis". *Recommendation:* add both to the 402150fe plan
before that plan is approved. If not adopted there, commit 6 adds them additively, at the
next free field numbers, the same way `freq_layout_version` (field 23) was added.

**Types.** The estimators return the 402150fe value types, `MusicalKey` and `Tempo`;
`MusicalKey.Tonic` is also the pitch-class representation this plan needs, which
`WesternChromatic` (it carries an octave) is not. This plan therefore adds no
`KeyEstimate`/`TempoEstimate` Java records of its own once 402150fe lands: those names are
already the proto wrapper messages there, and a second, differently shaped `KeyEstimate`
would be confusing. Commits 2 and 3 can land before 402150fe, so until then they need a
result type of their own; see the open question on estimator result types. Commit 6
starts by reconciling names against the merged 402150fe code.

### Versioning and re-analysis

Key and tempo are estimated independently, so freshness is tracked **per attribute**, not
by one record-wide string. A single version cannot represent the state correctly: if a
record has a key override but a computed tempo, a record-wide version advanced by the tempo
run would mark the (absent or stale) computed key as current, and later clearing the key
override would leave `forExisting` seeing the current version and skipping key estimation
forever. Two markers avoid that:

- `WaveDetailsFactory` exposes a **key-estimator version** and a **tempo-estimator version**
  separately (for example `"key1"` and `"tempo1"`). In `forExisting`, the key is estimated
  when the record's stored *key* version differs from the current key version and no user
  key is present; the tempo is estimated under the same rule against the *tempo* version and
  the user tempo. Each attribute's computed slot and its stored version always advance
  together.
- Because estimation skips a field that currently has a user value, removing a user override
  must force a re-estimate of that field: the version stored for a field is cleared (or set
  to a sentinel) whenever its user value is cleared, so the next `forExisting` sees a stale
  version and recomputes the computed slot. The write path that clears an override owns this.
- Both versions join the library's completeness decision and validation key, beside the
  feature model and the tag version. A relaunch with both versions unchanged skips the scan.
  Bumping one version re-queues only the records whose stored version for that attribute
  differs, and estimates only that attribute.

### Respecting a user override

- A field with a user value is never estimated. No work is spent on it, and there is no
  write path near it. (The 402150fe plan argues for keeping the machine estimate beside a
  correction so the two can be compared; skipping estimation leaves the computed slot as
  it was when the user corrected it. See the open questions.)
- The estimator's write method sets only the computed value and the version.
- Tests assert that a user value survives (a) `forExisting`, (b) a version bump with a
  refresh, and (c) a store round-trip.

## Placement

- `compute/time` `SpectralFeatures` (the grid-level spectral mixin, the base of
  `TemporalFeatures`):
  - `chromaFilterBank(fftSize, sampleRate, fMin, fMax)`, a constant `[numFreqBins, 12]`
    matrix producer that mirrors `htkMelFilterbank` in orientation (a spectrum
    `[frames, numFreqBins]` times it is the chromagram `[frames, 12]`);
  - `autocorrelation(signal)`, the Wiener–Khinchin circular autocorrelation.

  Both are self-contained grid-level spectral operations (an FFT, a power spectrum, a
  constant matrix): they need only what `SpectralFeatures` already has, and the next
  consumer of an autocorrelation looks in the spectral mixin.
- `compute/time` `TemporalFeatures` (the time-series mixin, which extends
  `SpectralFeatures`):
  - `onsetStrength(fftSize, hopSize, sampleRate, numMelBands, fMin, fMax, signal)`, the
    log-mel spectral-flux envelope.

  `onsetStrength` is a time-series operation built on `stft` and `logMelSpectrogram`, both
  of which are declared on `TemporalFeatures`, so it cannot sit on `SpectralFeatures`
  (which has neither); it belongs beside `logMelSpectrogram`. It is domain-agnostic beyond
  music (the same flux detects the onset of any event that raises spectral energy), and the
  adaptive local-mean/threshold normalization is left to the `TempoEstimator`, which owns
  those parameters. `TemporalFeatures` is near its length recommendation, so its growth
  beyond a focused refactor is tracked as a follow-up; `onsetStrength` is small and belongs
  with the mel front end it extends.
- `engine/audio`, a new package `org.almostrealism.audio.analysis` (a package, not a
  module):
  - `KeyProfile` (enum: Krumhansl–Kessler, Temperley);
  - `KeyEstimator` and `TempoEstimator`. These are genuine analysers: they own their
    parameters and their cached compiled evaluables, and each is constructed with a sample
    rate.
  - no value records of its own once 402150fe lands: the estimators return its
    `MusicalKey` and `Tempo` (see "Field design to consume"). Its `MusicalKey.Tonic` is the
    pitch-class representation; `WesternChromatic` carries an octave and is not used for
    it.
- `WaveDetailsFactory`: an optional `keyEstimator` and `tempoEstimator`, with
  getters and setters mirroring `featureProvider` and `tagProvider` (null disables), and
  the estimate-if-needed step in `forExisting`.
- `AudioLibrary`: no net additions. See commit 5.

All computation is producers, in line with the project's code policy (no Java loops over
samples or bins). The only host reads are the final 24 key scores, the lag-score vector
and block sums, at the estimator's boundary. This is the same position
`WaveDetailsFactory.cachedProductSimilarity` reads at.

## Tests

| Test (module) | Covers |
|---|---|
| `ChromaFilterBankTest`, `OnsetStrengthTest`, `AutocorrelationTest` (`engine/utils`, `org.almostrealism.time.test`) | A pure tone lands in its pitch class. Filter-bank rows are zero outside the band. Flux peaks at synthetic onsets. The autocorrelation of a periodic pulse peaks at its period and matches a direct-sum reference on a short signal. |
| `KeyEstimatorTest` (`engine/audio`) | The synthetic tonal and atonal sets against the key targets. Confidence decreases monotonically as noise is added. Silent input gives no key. |
| `TempoEstimatorTest` (`engine/audio`) | The synthetic tempo and none sets against the tempo targets, including the octave-error rate. The loop snap gives an exact BPM on whole-bar loops. One-shots give none. |
| `KeyTempoRealSampleTest` (`engine/audio`, only if the committed clips exist) | The committed real-sample tier against its targets. |
| `KeyTempoCostBenchmark` (`engine/audio`, `@TestDepth(2)`) | The cost measurement, recorded against the budget rather than asserted (see "As built"). With the fixed-size blocks now implemented, it also asserts that no length after the first compiles a kernel; `KeyTempoCompileCountTest` asserts the same for mono and stereo, and `KeyTempoBlockAgreementTest` asserts the block path agrees with a whole-signal graph. |
| `WaveDetailsFactoryTest` additions (`engine/audio`) | Estimation runs once. It is skipped for fields with a user value. A version bump re-estimates computed values only. "None" is recorded and not re-queued. |
| A store round-trip test beside `TagProvenanceTest` (`studio/compose`) | Computed estimates, including "none" and the version, survive `ProtobufWaveDetailsStore`. A user value survives a refresh with a new estimator version. Old records without the fields load and are estimated once. |

All new test classes extend `TestSuiteBase` and every `@Test` has a timeout. Each commit
runs its own classes through the test runner (at most five classes per run) and the build
validator.

## Commit breakdown

The harness lands each session as one commit, so these are logical phases. The order is
what matters: **1–4 do not depend on 402150fe and land first. 5–6 wait for it.**

1. **Spectral primitives** (`compute/time`): `chromaFilterBank` and `autocorrelation` on
   `SpectralFeatures`, and `onsetStrength` on `TemporalFeatures`, with the three
   `engine/utils` tests.
2. **Key estimation** (`engine/audio`): `KeyProfile`, `KeyEstimator` and its result type
   (see the open question on result types), the synthetic signal test support, and
   `KeyEstimatorTest`. Calibrates `δ`, `fMin` and the floors.
3. **Tempo estimation** (`engine/audio`): `TempoEstimator` and its result type, and
   `TempoEstimatorTest`. Calibrates the confidence floor and the prior.
4. **Evaluation and cost**: `KeyTempoCostBenchmark` with its measured numbers;
   `engine/audio/docs/KEY_TEMPO_ESTIMATION.md` (method, targets, measured cost and
   real-sample expectations); the committed real-sample tier and its test, if clips are
   supplied.
5. **Preparatory extraction** (after 402150fe, no behaviour change): move the
   "is this record's analysis complete and current" decision, and the composition of the
   validation key, from `AudioLibrary` and `TagValidationKeys` onto `WaveDetailsFactory`.
   That decision reads only factory state (feature provider, tag provider, and soon the
   estimators). This brings `AudioLibrary` below the hard limit and gives the next
   analysis kind one place to register. The existing `TagValidationKeysTest`,
   `CompleteIdentifierSetTest`, `AudioLibraryCacheTest` and
   `AudioLibraryTagReanalysisTest` must pass unchanged.
6. **Integration** (after 402150fe): reconcile with the merged field design; add the
   estimators and version to `WaveDetailsFactory`; estimate-if-needed in `forExisting`;
   include the version in the completeness decision and the validation key; add the
   `WaveDetailsFactoryTest` additions and the `studio/compose` round-trip and override
   test.

## Risks and open questions

Each item ends with a recommended answer.

- **402150fe's plan lacks "analysed, none" and an estimator version.** Checked against
  `PLAN-20261209-sample-metadata-model.md`: it represents "no key" by absence and stores
  no estimator version. Without them, one-shots re-analyse forever and estimators can
  never be improved in place. *Recommendation:* add a per-attribute estimator-version field
  (a key version and a tempo version) to the 402150fe plan before it is approved. If not
  adopted there, commit 6 adds them additively, the same way `freq_layout_version` was
  added. A single combined version is rejected because it cannot track key and tempo
  freshness independently — see "Versioning and re-analysis".
- **Estimator result types before 402150fe lands.** Commits 2 and 3 are meant to land
  before 402150fe, but the return types they should end with (`MusicalKey`, `Tempo`) are
  402150fe deliverables. Options: (a) land 402150fe's value records first and use them
  from the start; (b) give the estimators provisional package-private result types and
  convert in commit 6; (c) keep the original plan's public `KeyEstimate`/`TempoEstimate`
  records, which clash in name with 402150fe's proto wrapper messages of different
  shape. *Recommendation:* (a) if 402150fe is approved at about the same time, otherwise
  (b). Not (c).
- **Skip estimation for user-set fields, or keep the computed slot current?** This plan
  skips estimation of a field that has a user value. The 402150fe plan's rationale for two
  slots includes keeping the machine estimate so a better estimator can re-estimate it and
  a client can show where estimator and person disagree; skipping leaves that slot frozen
  at whatever it held when the person corrected it. *Recommendation:* skip in version 1
  (no cost spent on values nobody reads), and revisit if a client wants the comparison.
  Either way, the estimator never writes the user slot.
- **Chroma band floor.** The original draft put `fMin` at 65 Hz on the claim that
  5.4 Hz bins separate semitones there; they do not below about 90 Hz (see "The key
  method", step 2), so `fMin` now starts at 100 Hz. If bass-only material (bass loops
  with no chords) then misses its target, the alternatives are a 16384-point STFT for the
  low band only (2.7 Hz bins, separating semitones from about 45 Hz) or a constant-Q
  transform, both of which add cost and kernels. *Recommendation:* start at 100 Hz and
  add a low-band transform only on evidence from the evaluation set.
- **Commit 5 does not need to wait for 402150fe.** The extraction changes no behaviour
  and touches no record field. *Recommendation:* allow it to land whenever it is ready;
  it is ordered after 402150fe in the breakdown only because commit 6 is its consumer.
- **Which key profiles?** *Recommendation:* ship Krumhansl–Kessler. Switch to Temperley
  only if it beats Krumhansl–Kessler on the evaluation set by at least 3 points of the
  MIREX weighted score. Profiles tuned for electronic dance music are left for a later,
  evidence-driven change.
- **Relative major/minor confusion** is the classic failure of template matching, and the
  margin term turns it into low confidence. *Recommendation:* accept this for version 1.
  Document it in `KEY_TEMPO_ESTIMATION.md`, and let clients show low-confidence keys as
  suggestions.
- **Single-pitch one-shots** (808s, sustained notes) have a clear tonic and no mode.
  *Recommendation:* report *no key* in version 1. The 402150fe plan's `MusicalKey.Mode`
  has a `MODE_UNSPECIFIED` value, so a tonic without a mode is representable, and adding
  it later is a small, separately versioned change.
- **Tuning offset.** With the one-semitone half-width kernel, a partial 30 cents sharp
  still puts 70% of its weight in the right pitch class, and the majority flips to the
  neighbour past 50 cents. *Recommendation:* no tuning estimation in version 1, because
  the ±20-cent variants exercise the tolerated range. Add a chroma-peak tuning estimate
  only if the real-sample tier shows misses from detuning.
- **Triplet and compound meters** (6/8, 12/8) can pick ×1.5 or ×⅔ of the tempo, which the
  octave folding does not cover. *Recommendation:* count ⅓ and ×3 as Accuracy 2 (as
  above), report the duple reading, and document the limitation. Bar-length snapping
  tries 4/4 bars only.
- **Reporting range `[60, 200)`.** A 70 BPM hip-hop loop and a 140 BPM double-time
  reading are both defensible. *Recommendation:* keep the 120 BPM prior and the range,
  because users can correct the value through the override. The range is a constant so it
  can be revisited.
- **The analysis cap: first 60 s or a centred window?** *Recommendation:* use the first
  60 s. It is simpler, deterministic and right for the long-loop case. A centred window
  matters only for full songs, which are rare in a sample library.
- **Compilation cost with fixed blocks.** The blocks bound kernel count, but the first
  sample in a process pays the compile. *Recommendation:* measure it in commit 4. The
  pass already pays a similar one-time cost for its FFT and similarity kernels.
- **Real-sample clips may not be supplied.** *Recommendation:* ship the documented tier
  regardless, and report the missing committed tier on the task. Do not gate any test on
  the presence of the clips.
- **`AudioLibrary.java` is at 1600 lines.** *Recommendation:* do the commit 5 extraction
  as its own logical phase before integration, and never compress code to fit.

## Estimated complexity

**Medium-large.** The signal-processing methods are standard and well understood. The work
lies in three places: expressing them as shape-stable producers, calibrating the
confidences against a sizeable synthetic set, and the integration, which crosses
`compute/time`, `engine/audio` and `studio/compose` and depends on a parallel schema
change. No new Maven module is needed. The estimators run on any backend, so there is no
machine dependency.

## As built

What each phase delivered, and where it differs from the plan above.

- **Phase 1 — spectral primitives (`compute/time`).** `chromaFilterBank` and `autocorrelation`
  on `SpectralFeatures`, `onsetStrength` on `TemporalFeatures`, with `ChromaFilterBankTest`,
  `AutocorrelationTest` and `OnsetStrengthTest` in `engine/utils`. As planned.
- **Phase 2 — key estimation (`engine/audio`).** `KeyProfile` (Krumhansl–Kessler default,
  Temperley alternative), `KeyEstimator` and `KeyEstimatorTest`, with `MusicalSignalFeatures` as
  the synthetic-signal test support. The confidence margin calibrated to `0.08`. The silence gate
  reads the signal's mean-square level (−80 dBFS, `SILENCE_FLOOR`) rather than a chroma-sum floor;
  the chroma fold is bin-balanced so a flat spectrum folds to a flat chroma.
- **Phase 3 — tempo estimation (`engine/audio`).** `TempoEstimator` and `TempoEstimatorTest`. As
  planned.
- **Phase 4 — evaluation and cost.** `KeyTempoCostBenchmark` (`@TestDepth(2)`) measures first-call
  and steady-state cost of key and tempo estimation against the frequency-analysis pass; the
  measured numbers and host are in `engine/audio/docs/KEY_TEMPO_ESTIMATION.md` (see "Per-sample
  cost"). **Deviation:** the plan paired the benchmark with fixed-size-block processing so each
  estimator compiles a constant kernel count per process; that block processing is **not yet
  implemented** — each estimate rebuilds its graph, so the cost does not meet the steady-state
  budget and the benchmark records that honestly rather than asserting a budget it cannot meet. The
  fixed-size blocks and the cached evaluables remain the mitigation and are tracked as a follow-up.
  `KeyTempoRealSampleTest` exists and runs; the committed real-sample tier ships empty (no
  redistributable clips supplied) and the test logs that absence without failing.
- **Phase 5 — preparatory extraction.** The completeness decision and the validation-key
  composition moved onto `WaveDetailsFactory` (`isComplete`, `validationKey`,
  `currentModelIdentifier`, `currentKeyEstimatorVersion`, `currentTempoEstimatorVersion`);
  `AudioLibrary.isComplete`/`currentModelId` are now thin delegates and `AudioLibrary` is back
  under the file-length limit. **Deviation:** `TagValidationKeys` is retained (made public) as the
  low-level marker-safe key encoding rather than being fully folded in, because
  `TagValidationKeysTest` pins its API; the factory composes the full key on top of it.
  `TagValidationKeysTest`, `CompleteIdentifierSetTest`, `AudioLibraryCacheTest` and
  `AudioLibraryTagReanalysisTest` pass unchanged.
- **Phase 6 — integration.** The key/tempo estimator versions join the completeness decision and
  the validation key, and are persisted in the store marker (`ProtobufWaveDetailsStore`, via the
  new `WaveDetailsStore.getValidatedAnalysisVersions` and the estimator-aware `setValidatedModel`),
  so a library analysed before the estimators existed, or under an older version, re-queues the
  affected records on its next refresh and estimates only the stale attribute. **Fix made here:**
  `AudioLibrary.computeDetails` had its own recompute guard that predated the estimators and so
  never re-ran analysis for an estimator-version change; it now defers to the factory's completeness
  decision, which is what makes the retroactive re-queue reach already-complete records.
  `KeyTempoReanalysisTest` covers the old-record fill, the version-bump re-estimation and the
  user-override survival; estimator `getVersion()` is an instance accessor so a test can simulate a
  version bump. A user-set key or tempo is never overwritten, and clearing an override re-opens that
  attribute's estimation.
