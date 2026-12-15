---
status: completed
created: 2026-12-09
closed: 2026-12-09
tracker: [21c28dac-2de8-42c0-afe5-3aac50a032c2]
---

# Time-stretch and pitch-shift primitives for audio

Plans tracker task **21c28dac-2de8-42c0-afe5-3aac50a032c2** — *"Time-stretch and
pitch-shift primitives for audio"* — in the release currently under development
(the `common` version in the root `pom.xml`). This is a planning task: it produces
this document only. No implementation lands on this branch.

## Outcome and decisions (read this first)

The goal is two general audio primitives that run in both preview and render paths:

- **Time-stretch** — change duration/tempo by a ratio `r` (output duration =
  `r ×` input) without changing pitch.
- **Pitch-shift** — change pitch by `s` semitones (fractional allowed) without
  changing duration.

The decisions this plan commits to:

1. **One method with transient handling, not two.** Implement a **phase vocoder
   with Laroche–Dolson identity phase locking**, plus a **transient-aware hop reset**
   so percussive onsets are not smeared. A single frequency-domain method with phase
   locking is close enough to a dedicated time-domain method (WSOLA) on drums once
   transients reset the phase, and it avoids the periodicity-estimation and
   cross-fade machinery WSOLA needs. The phase vocoder also composes naturally with
   the framework's existing batched STFT/FFT, so it is expressed as a computation
   graph rather than a hand-written sample loop. See
   [Method selection](#method-selection-and-why).

2. **Pitch-shift = time-stretch by `α` then resample back to the original length**,
   where `α = 2^(s/12)`. This reuses the time-stretch core and the linear resampling
   that `WaveData.resample` already does, so pitch-shift is almost entirely composition.
   `resample` keeps the duration and changes the rate, and it evaluates internally; the
   pitch-shift section explains how the step reuses it.
   A direct frequency-domain pitch-shift (spectral-bin remapping) is a documented
   open question with a recommended answer of *no* for v1. See
   [Pitch-shift](#pitch-shift-stretch-plus-resample).

3. **The reusable inverse STFT (phase-preserving, COLA-normalised overlap-add) is
   new shared code and must be built first, in `compute/time`.** It does not exist
   today. `FrequencyToAudioConverter` is a random-phase magnitude-only reconstruction
   tool whose overlap-add is private, uncorrected (no window-sum normalisation), and
   purpose-bound to autoencoder feature extraction. We do **not** fix it on this
   branch; we build the shared normalised OLA/ISTFT the phase vocoder needs, and file
   a follow-up to let the converter adopt it. See
   [The overlap-add question](#the-overlap-add-question-frequencytoaudioconverter).

4. **Placement splits by generality.** The domain-agnostic signal transforms
   (inverse STFT with normalised overlap-add, phase-vocoder spectral core) live in
   `compute/time` alongside the existing `stft`, `FourierTransform`,
   `WindowComputation` and `PhaseUnwrapComputation`. The audio-facing API — ratio,
   semitones, `WaveData` in / `WaveData` out — lives in `engine/audio`. See
   [Placement](#placement-and-computation-style).

5. **Avoid the files the open audio PRs touch.** #1256 modifies
   `engine/audio/.../data/WaveData.java` and `WavFile.java`; #1257 modifies
   `audio/synth/VoiceAllocator.java`; #1258 modifies the `audio/filter` envelope
   processors. The implementation introduces **new files only** and must not edit
   `WaveData.java`. The audio primitives operate on a `WaveData`'s `PackedCollection`
   through its existing public accessors and construct new `WaveData` instances;
   they add no methods to `WaveData` itself. See [Scope and non-goals](#scope-and-non-goals).

## Scope and non-goals

**In scope:** a reusable normalised inverse STFT in `compute/time`; a phase-vocoder
time-stretch core expressed as a computation graph; a `WaveData`-facing time-stretch
and pitch-shift API in `engine/audio`; tests for frequency, pitch, duration,
clipping/NaN, transient smearing and edge ratios; a measured real-time performance
figure; documentation of quality on percussive vs tonal material.

**Non-goals:**

- No formant preservation / formant-corrected pitch-shift (a later task).
- No high-quality anti-aliased (sinc/polyphase) resampler — v1 reuses the existing
  linear `WaveData.resample`. Anti-aliasing quality is a tracked open question.
- No streaming/real-time ring-buffer API in v1 (the core is written so a block-wise
  wrapper is a follow-up, not a rewrite — see [API](#api-design)).
- No change to `FrequencyToAudioConverter` behaviour.
- **No new Maven module** and **no `pom.xml` edits** (project rule).

## What already exists

Confirmed by reading the source; cite by stable identifiers, not line numbers.

| Capability | Where | Form | Notes |
|---|---|---|---|
| Forward STFT | `TemporalFeatures.stft(fftSize, hop, windowType, signal[, numFrames])` (`compute/time`) | `CollectionProducer`, one batched kernel | Output `[numFrames, fftSize, 2]` interleaved `(re, im)`; frame gather is one indexed read; `computeNumFrames` helper. |
| Forward / inverse FFT | `FourierTransform` (`org.almostrealism.time.computations`) | `CollectionProducer` | Radix-2 Cooley–Tukey; batch + stride; inverse normalises by `1/N`. |
| Window functions | `WindowComputation` + `TemporalFeatures.window(type, size)` | `CollectionProducer` | HANN, HANN_PERIODIC, HAMMING, BLACKMAN, BARTLETT, FLATTOP. |
| Phase unwrap | `PhaseUnwrapComputation` + `TemporalFeatures.unwrapPhase` | `CollectionProducer` | Principal-argument correction for phase continuity. |
| Complex helpers | `SpectralFeatures` (`fftAxis`, `fftn`, `ifft2d`, `toComplex`), `complexFromParts`, `magnitude`, `phase` | `CollectionProducer` | Complex grid is `[..., 2]` = `(re, im)`. |
| Fractional-position read | `Interpolate` (`org.almostrealism.time.computations`), via `TemporalFeatures.interpolate(...)` | `CollectionProducer` | Linear interpolation at fractional indices. |
| Prefix accumulation (scan) | `PrefixAccumulationComputation` + `CumulativeProductComputation`, exposed as `AggregationFeatures.cumulativeProduct(input, pad)` (`compute/algebra`) | `CollectionProducer`, one kernel | **Product only, and over the whole flattened collection** (`traverseEach`): there is no cumulative *sum*, no per-axis form, and each output element loops over every input element, so the cost is quadratic in the collection size. See [the scan gap](#the-phase-propagation-scan-is-not-there-yet). |
| Resample | `WaveData.resample(channel, sampleRate)` | host method that builds a gather/lerp graph and **evaluates it itself** | **Linear interpolation, no anti-aliasing**; one channel at a time; integer target rate; returns a new mono `WaveData` at the *target* rate (it is a rate conversion that keeps duration). `resampledFrameCount` helper. |
| Audio container | `WaveData` (`engine/audio/.../data`) | host class holding a `PackedCollection` | `getData`, `getSampleRate`, `getChannelCount`, `getFrameCount`, `getDuration`, `getChannelData`, `range`, `padTo`, `peakDbfs`. |
| Magnitude→audio (NOT a general ISTFT) | `FrequencyToAudioConverter` (`engine/audio/.../data`) | host loop + `CollectionProducer` ops | Random phase, private uncorrected overlap-add; see below. |

**There is no reusable inverse STFT and no reusable normalised overlap-add.** That
is the principal gap this task fills.

The phase-vocoder phase propagation is the only genuinely sequential step, and it is
a **cumulative sum of instantaneous frequency along the frame axis**. It can be written
as a framework scan instead of a Java loop, but that scan does not exist yet (see the
next subsection). Everything else (analysis,
magnitude/phase, principal-argument wrapping, peak detection for phase locking,
synthesis-spectrum reconstruction, batched inverse FFT, normalised OLA) is
element-wise or batched and compiles to kernels directly. This is what makes the
phase vocoder, not WSOLA, the natural fit for an orchestration-not-execution
codebase.

### The phase-propagation scan is not there yet

The framework's only scan is `PrefixAccumulationComputation`. Its single subclass is
`CumulativeProductComputation`, reached through `AggregationFeatures.cumulativeProduct`.
The phase vocoder cannot use it as it stands:

- **Wrong operation.** It multiplies. Phase propagation needs a sum, so a cumulative-sum
  subclass (`identity` 0, `combine` add) is new code.
- **No axis.** The scan runs over the whole flattened collection. The analysis frames
  are `[numFrames, bins]`, and every bin needs its own scan along the frame axis. A
  flattened scan would carry phase from the last frame of one bin into the first frame
  of the next. A per-axis form (stride `bins`, `numFrames` steps) is also new code.
- **Quadratic cost.** Each output element's kernel thread loops over every element of
  the collection, contributing the identity for positions outside its prefix. Restricted to one axis, the work is `numFrames² × bins`. With a 512-sample
  hop at 44.1 kHz (about 86 frames per second), 1 s of audio costs about 7.6 M steps,
  which is fine. A 3-minute track has about 15 500 frames and would cost about 2.5 × 10¹¹
  steps, which is not. Whole-buffer offline processing of song-length material therefore
  needs either a scan whose cost is not quadratic or block-wise processing that carries
  the accumulated phase between blocks.
- **Resets.** The transient hop reset sets the synthesis phase back to the analysis phase
  at onset frames. That makes the propagation a *segmented* scan, where each onset starts
  a new segment, rather than one plain cumulative sum. The scan has to support this, for
  example by having the term at an onset frame cancel the running total, or by keeping a
  per-frame reset mask.

The per-axis cumulative sum is a general aggregation, not a time-domain one. Its natural
home is `compute/algebra`, next to `cumulativeProduct` in `AggregationFeatures`, and not
`compute/time`. That puts one more file outside the placement split in
[decision 4](#outcome-and-decisions-read-this-first). Phase 2 of the
[commit breakdown](#commit-breakdown) includes it.

## Method selection and why

Three candidates, judged on tonal quality, percussive quality, cost, and how well
each maps onto the framework's computation style.

| Method | Tonal quality | Percussive quality | Cost | Fit to framework | Complexity |
|---|---|---|---|---|---|
| **Phase vocoder, plain** | Good, but "phasiness"/reverberant smear from per-bin phase drift | Poor — transients smear | 1× STFT + 1× ISTFT + per-bin phase math | Excellent — batched STFT/FFT already exist; phase prop is a frame-axis scan | Medium |
| **Phase vocoder + identity phase locking + transient hop reset** (recommended) | Very good — peak-locked phases remove most phasiness | Good — onset detection resets synthesis phase, bounding smear to ~one hop | +peak-pick, +onset detector on top of plain PV | Excellent — all additions are batched/element-wise | Medium-high |
| **WSOLA (time-domain)** | Good on quasi-periodic tones; can beat on polyphonic/inharmonic material | Very good — no spectral smear | Cross-correlation search per frame | Poor — the correlation-driven variable overlap search is an inherently sequential host loop, not a graph | Medium |

**Recommendation: phase vocoder with identity phase locking and a transient-aware
hop reset.** Rationale:

- **Quality.** Identity phase locking (Laroche & Dolson, 1999) locks each spectral
  region's phase to its peak bin, which removes the dominant phase-vocoder artefact
  (phasiness) on tonal material and brings it within listening distance of WSOLA.
- **Transients.** A spectral-flux onset detector that resets the synthesis phase to
  the analysis phase at detected onsets confines transient smearing to about one hop,
  closing most of the remaining percussive gap against WSOLA without WSOLA's
  machinery.
- **Framework fit.** The phase vocoder is built almost entirely from primitives that
  already exist and already compile to batched kernels; WSOLA's similarity search is a
  sequential host loop that fights the "Java is orchestration" rule. Choosing the
  phase vocoder keeps the computation in the graph.
- **One code path.** A single method with transient handling is simpler to test,
  tune and document than a material classifier that routes to two methods. If
  measurement later shows a residual percussive deficit that matters, a WSOLA path is
  a clean follow-up — the API does not change.

The quality claim is settled by the measurement criteria in
[Quality criteria and tests](#quality-criteria-and-tests), not by assertion:
a stretched sine must hold its frequency, and a click train must not smear beyond a
stated envelope-spread bound.

## Pitch-shift: stretch plus resample

**Recommended for v1:** pitch-shift is time-stretch followed by resample.

For a shift of `s` semitones, `α = 2^(s/12)`:

1. Time-stretch the signal by `α` (duration becomes `input × α`), pitch unchanged.
2. Resample the stretched signal back to the original length — decimate it by `α`,
   which both restores the original duration and multiplies every frequency by `α`.

For an upward shift (`s > 0`, `α > 1`) step 1 lengthens the signal and step 2 is a
downsampling that folds it back to the input length; for a downward shift (`s < 0`,
`α < 1`) step 1 shortens it and step 2 is an upsampling. In both directions the net
is a frequency multiply by `α` at the original duration — consistent with risk 2's
"shifting up means stretching then downsampling".

Net effect: duration preserved, every partial multiplied by `α` (`s` semitones).
This reuses the time-stretch core unchanged. The resample step's output frame count is
chosen so the final duration equals the input duration exactly (within one sample),
using `resampledFrameCount` as the reference for the arithmetic.

**How the resample step uses existing code.** `WaveData.resample(channel, sampleRate)`
converts the sample rate and keeps the duration. Pitch-shift needs the opposite: keep the
sample rate and change the duration. The step can still reuse it. Treat the stretched
signal as a `WaveData` at rate `sr`, call `resample(channel, round(sr / α))`, then wrap the
returned samples as a `WaveData` at the original `sr`. Rounding the target rate to an
integer moves the shift by well under 0.1 cent at 44.1 kHz, which is negligible. However:

- `resample` handles one channel and returns mono, so stereo means one call per channel
  and then re-interleaving the channels.
- `resample` calls `evaluate()` inside itself, so its output cannot be part of the same
  graph as the stretch. Building the
  stretch, resample and channel recombination as one graph (as
  [Placement](#placement-and-computation-style) intends) needs the producer-level
  linear read, `TemporalFeatures.interpolate(...)` or the same floor/fraction gather
  `resample` uses. Calling `resample` itself adds a second evaluation boundary per channel.

Either option is valid for v1. The implementer should pick one and state the choice.

**Direct spectral pitch-shift** (shifting/scaling bins in the STFT frames and
re-synthesising at the original hop) avoids the second resample and its aliasing, but
requires interpolating spectral peaks across bins and handling formant movement
explicitly; done naively it sounds worse than stretch+resample. It is recorded as an
open question with recommended answer **defer**: ship stretch+resample first, revisit
only if resample aliasing proves audible at the target ratios.

## The overlap-add question (FrequencyToAudioConverter)

The task asks whether the existing overlap-add issue in `FrequencyToAudioConverter`
is shared code to fix first. **It is not the same code, and it is not fixed here —
but the underlying gap it exposes is exactly what we build first.**

`FrequencyToAudioConverter.convert` reconstructs audio from a magnitude-only spectrum
using **random phase**, and its overlap-add:

- copies each inverse-transformed frame into a fixed segment buffer, windows it with a
  Hann window and accumulates it at the frame's start sample;
- applies **no window-sum (COLA) normalisation** — it does not divide the accumulator
  by the summed squared analysis·synthesis window, so for a hop that is not a
  COLA-exact divisor of the window length the reconstructed amplitude ripples across
  the overlap;
- hides that ripple by normalising the final signal to a 0.9 peak.

That is correct for its purpose (feature extraction from a drawing's magnitude
spectrum) and wrong for high-fidelity resynthesis. Two consequences for this plan:

1. **The real deliverable is the missing shared piece:** a phase-preserving inverse
   STFT with a **COLA-normalised overlap-add** — divide the overlap-add accumulator by
   the overlap-added squared synthesis window (guarded against divide-by-zero at the
   edges). This belongs in `compute/time` and is reused by the phase vocoder.

2. **We do not refactor `FrequencyToAudioConverter` on this branch.** Its OLA is
   private and coupled to its random-phase path, it is in `engine/audio/.../data`
   next to `WaveData.java` (which PR #1256 is editing), and its behaviour is depended
   on by the generation feature path. Rewriting it is a separate, reviewable change.
   **Follow-up:** once the shared normalised ISTFT exists, migrate
   `FrequencyToAudioConverter` onto it (keeping its random-phase spectrum construction)
   so its ripple is fixed centrally; file this as a tracker task referencing the new
   shared computation. This keeps the "generated code is a symptom — fix the shared
   expression" discipline: one normalised OLA, many consumers.

## API design

Two layers, mirroring the placement split.

### Signal-transform layer (`compute/time`, domain-agnostic)

- A reusable inverse STFT: given synthesis frames `[numFrames, fftSize, 2]`, a window
  type, and a synthesis hop, produce the time-domain signal with **COLA-normalised**
  overlap-add. Expressed as a `CollectionProducer` factory on `TemporalFeatures`
  (sibling to `stft`), so it composes with `stft`, `FourierTransform` and
  `WindowComputation`.
- A phase-vocoder spectral core: given analysis frames, an analysis hop and a
  synthesis hop (their ratio is the stretch factor), produce re-phased synthesis
  frames (instantaneous-frequency phase propagation via a frame-axis cumulative sum,
  identity phase locking to peak bins, transient hop reset). Also a
  `CollectionProducer`-based factory, kept audio-agnostic.

### Audio layer (`engine/audio`, the task's API)

The primitives the task calls for, operating on `WaveData` / `PackedCollection` and
expressed through the framework's computation style. Concrete names are a review
decision; the contract is:

- **Time-stretch by ratio.** `ratio > 0`; output duration = `ratio ×` input (so
  `ratio = 2.0` is twice as long / half tempo). Multi-channel input is stretched
  channel-by-channel with a **shared** analysis so stereo phase relationships are
  preserved.
- **Pitch-shift by semitones.** Fractional semitones allowed; implemented as
  stretch-by-`α` then resample back to the original length (`α = 2^(s/12)`),
  duration preserved.
- Convenience: pitch-shift also expressible as a frequency ratio (`α`) for callers
  who think in cents/ratios rather than semitones; semitones is the primary form the
  task names.
- Returns a new `WaveData` at the same sample rate; the caller owns the result's
  lifecycle (it escapes the method, so no try-with-resources on the returned value).
- STFT parameters (fftSize, overlap factor) have sensible audio defaults
  (e.g. `fftSize = 2048`, 4× overlap at 44.1 kHz) and are overridable.

### Offline vs streaming, and latency

- **v1 is offline / whole-buffer.** A `WaveData` in, a `WaveData` out. The analysis is
  one batched STFT over the whole signal; synthesis is one batched inverse FFT plus one
  normalised OLA. This is the preview-and-render use the task names and keeps every
  heavy step a single compiled kernel invocation.
- **Algorithmic latency** of the offline path is one analysis window (`fftSize`
  samples), inherent to STFT framing. The plan documents this; it is not a real-time
  constraint offline.
- **Streaming is a follow-up, not a rewrite.** The spectral core is written to accept a
  frame range so a later block-wise wrapper can feed it hops from a ring buffer and
  carry the phase-accumulator and window-sum state across blocks. v1 ships the offline
  path and the state-carrying shape; it does not ship the streaming wrapper. A
  real-time wrapper's latency would be `fftSize + one synthesis hop`; recorded as a
  note for the follow-up, not promised here.

## Placement and computation style

- **`compute/time`** gets the normalised inverse STFT and the phase-vocoder spectral
  core. They are signal transforms, not audio-specific processing, so they sit with
  `stft`/`FourierTransform`/`WindowComputation`/`PhaseUnwrapComputation`, matching
  `compute/`'s charter ("Time/frequency types define signal transforms, not
  audio-specific processing"). This is the highest rung on the generality ladder where
  they still make sense: the next consumer (a general resynthesis path, the converter
  migration) looks here, not in `engine/audio`.

  *Note:* `TemporalFeatures` is ~1490 lines and near the 1500-line soft limit. The new
  factories should land in a focused collaborator (e.g. a resynthesis/phase-vocoder
  features mixin) rather than growing `TemporalFeatures` past the recommendation; the
  exact split is a placement decision to make during implementation, consistent with
  the file-length guidance.

- **`engine/audio`** gets the ratio/semitone `WaveData` API. It is audio-domain
  (`WaveData`, sample rate, channels), so it belongs in the audio module, expressed as
  a features mixin consistent with `SamplingFeatures`/`EnvelopeFeatures`. It builds a
  `CollectionProducer` graph from the `compute/time` core and a producer-level linear
  read (see [Pitch-shift](#pitch-shift-stretch-plus-resample); `WaveData.resample`
  evaluates on its own and cannot be put inside the graph) and evaluates at the host boundary (the method is a pipeline boundary, so a single
  `evaluate()`/`Process.optimized` there is correct). It does **not** touch
  `WaveData.java` (PR #1256).

**Computation-style rules honoured:** no Java element-wise math, no per-sample
`toDouble`/`setMem` loops, no hand-written gradients. The one per-frame host loop
pattern that `FrequencyToAudioConverter` uses (fixed-position buffer, one compiled op
reused per frame) is available as a fallback if the frame-axis cumulative-sum scan is
awkward to express, but the **preferred** design keeps phase propagation in the graph
as a scan so the whole analysis→synthesis path is batched. Optimisation is left to
`Process.optimize`; the plan adds no manual `isolate()`.

## Quality criteria and tests

All tests extend `TestSuiteBase`, carry an explicit `timeout`, and assert on measured
signal properties (never weakened to pass). Both primitives tested on mono and stereo.

1. **Frequency accuracy of a stretched tone.** Stretch a pure sine (e.g. 440 Hz) by
   ratios `{0.5, 1.0, 1.5, 2.0}`. Estimate the output's fundamental (zero-crossing
   rate or peak-bin interpolation on an FFT of the output) and assert it stays within
   a small tolerance of 440 Hz (target: within ~1 Hz / a few cents). `ratio = 1.0`
   must be within rounding of identity.
2. **Pitch accuracy of a shifted tone (cents).** Shift a sine by
   `{-12, -7, -3, -1, +1, +3, +7, +12}` semitones and fractional cases
   (`+0.5`, `+3.5`). Assert the measured fundamental lands on
   `440 × 2^(s/12)` within a cents tolerance (target: **within ~10 cents**).
3. **Duration accuracy.** For time-stretch, assert output frame count equals
   `round(input × ratio)` within a one-frame tolerance. For pitch-shift, assert output
   duration equals input duration within one frame.
4. **No clipping or NaN.** For every case above and for a full-scale broadband input,
   assert the output contains no NaN/Inf and its peak stays within `[-1, 1]` (no hard
   clipping introduced). COLA normalisation — not a blanket peak rescale — is what must
   keep the level right; a test on a windowed tone checks the overlap region has no
   amplitude ripple beyond a small bound (this is the regression guard that the OLA is
   genuinely normalised, distinguishing it from the `FrequencyToAudioConverter` path).
5. **Transient smearing on a click train.** Stretch a click train (impulses at a
   known spacing) by 1.5× and 2×. Measure the energy spread around each click (e.g.
   the width of the output envelope at −20 dB around each impulse) and assert it stays
   below a stated bound; assert transients remain temporally resolvable (peak count
   preserved, inter-peak spacing scales by the ratio). This is the test that justifies
   the transient-hop-reset decision; without it the bound fails.
6. **Edge ratios / semitones.** Extreme but valid cases: ratio `0.25` and `4.0`,
   `±24` semitones; and guard behaviour for invalid input (ratio `≤ 0`, non-finite
   semitones) — assert a clear exception, not a silent wrong result. Very short inputs
   (fewer than one FFT frame) must be handled (pad or documented minimum), not crash.
7. **Quality documentation (drums vs tonal).** A test (or a documented measurement in
   the module docs) records the frequency/transient metrics on a tonal sample and on a
   drum loop at common ratios, so the "quality on percussive vs tonal material is
   documented" done-criterion is satisfied with numbers, not adjectives.

## Performance target

- **Offline target: comfortably faster than real time on CPU media.** Concretely,
  stretching/shifting **1 second of 44.1 kHz mono must take well under 1 second** of
  wall time once compiled — target **≥ 5× real time** (≤ 200 ms per second of audio) on
  the CPU-media lane, measured after warm-up (compilation excluded from the ratio,
  reported separately). Stereo ≈ 2× the mono cost.
- Measured with an `OperationProfile` so the figure is reproducible via
  `ar-profile-analyzer`, at ratios `{0.5, 1.0, 1.5, 2.0}` and shifts `{±7, ±12}`.
- **Scaling with input length.** A 1-second measurement cannot show cost that grows
  faster than linearly. The [phase-propagation scan](#the-phase-propagation-scan-is-not-there-yet)
  is quadratic in frame count if it is built directly on the existing scan. Also time a
  long input (for example 60 s of mono), and require the per-second cost to stay within
  about 2× of the 1-second figure.
- The number is a **floor to defend**, not a promise of a specific speed: it exists so
  a future regression (e.g. accidental per-frame recompilation like the one the batched
  STFT was written to avoid) is caught. If the first implementation misses it, the plan
  calls for diagnosis with `ar-profile-analyzer` (is the graph batched? is phase prop a
  scan or a loop? is it recompiling per frame?) before any structural change.

## Risks and open questions (each with a recommended answer)

1. **Phase propagation as a frame-axis scan may be awkward or slow to express.** The
   scan has to be built: there is no cumulative sum, no per-axis scan and no segmented
   reset, and the existing scan's cost is quadratic (see
   [the scan gap](#the-phase-propagation-scan-is-not-there-yet)).
   *Recommended answer:* add a per-axis cumulative sum next to `cumulativeProduct`
   and use it for the prefix-sum over instantaneous frequency
   along the frame axis first; if that does not compile well or does not scale with
   input length, fall back to the
   `FrequencyToAudioConverter` per-frame pattern (fixed buffers, one op reused per
   frame) with the phase accumulator carried in a fixed-position buffer. Either way the
   element-wise work stays in the graph; the risk is only to batching, and the
   performance target is the guard.

2. **Linear resampling aliases on upward pitch shifts.** Shifting up means
   stretching then downsampling, which folds content above Nyquist. A downward shift
   upsamples, which does not alias; it only applies the mild low-pass of linear
   interpolation.
   *Recommended answer:* accept linear resample for v1 (the task does not require a
   high-quality resampler), document the aliasing, and **file a follow-up** for an
   anti-aliased (windowed-sinc/polyphase) resampler. Reconsider only if test 2's cents
   tolerance or listening shows it matters at the target ratios.

3. **Identity phase locking tuning (how peaks/regions are chosen).**
   *Recommended answer:* start with the standard "locked to the nearest spectral peak"
   region assignment; expose fftSize/overlap but keep the locking strategy internal and
   covered by the phasiness/overlap-ripple tests, so it can be refined without an API
   change.

4. **Transient detector false positives/negatives on tonal material.**
   *Recommended answer:* use spectral flux with a conservative threshold so tonal
   material rarely triggers a reset (a spurious reset on a tone is audible); validate
   with both the sine-frequency test (must not be disturbed by the detector) and the
   click-train test (must trigger). Threshold is internal and test-pinned.

5. **COLA edge handling (division by a near-zero window sum at the signal ends).**
   *Recommended answer:* floor the window-sum denominator with a small epsilon (as the
   existing normalise path does for peak) and/or zero-pad analysis so every output
   sample is covered by a full window; assert no NaN at the boundaries (test 4).

6. **Collision with PR #1256 on `WaveData`.** If #1256 lands first and changes
   `WaveData`'s public surface, the audio layer must still only *consume* `WaveData`'s
   public accessors. *Recommended answer:* depend only on long-stable accessors
   (`getData`, `getSampleRate`, `getChannelCount`, `getFrameCount`, `getChannelData`,
   `resample`); add nothing to `WaveData`. This keeps the branches non-conflicting.

7. **Where exactly the `compute/time` factories live** given `TemporalFeatures` is near
   the file-length limit. *Recommended answer:* a new focused features mixin for
   resynthesis/phase-vocoder rather than growing `TemporalFeatures`; decide the precise
   split in the implementation commit, guided by the file-length advisory.

8. **Fractional pitch-shift resample ratio is irrational** (`2^(s/12)`), so exact
   integer frame counts are impossible. *Recommended answer:* choose the resample
   output length that makes final duration match input duration to within one sample,
   and assert the one-sample duration tolerance in test 3.

## Open questions from review

These came up when the plan was checked against the code. They are for the approver to
decide; the review did not change the plan's intent to settle them.

1. **The "no clipping" criterion in test 4 may not be achievable as written.** A phase
   vocoder changes the phase relationships between partials, which changes the crest
   factor. A full-scale input can therefore come out with peaks above 1.0 even when the
   COLA normalisation is exact. Bounding that would take the blanket peak rescale this
   plan rejects. *Suggestion:* drive the broadband case at a stated headroom (for example
   −6 dBFS), and assert that the output RMS stays within a tolerance of the input RMS
   instead of asserting a `[-1, 1]` peak on full-scale input.
2. **Scope grows by one shared primitive.** The phase-vocoder core depends on a per-axis,
   resettable, non-quadratic cumulative sum in `compute/algebra`, which the original
   decisions did not list. Approving the plan approves that primitive too. The
   alternative is the per-frame host-loop fallback in risk 1, which is simpler but
   abandons the "whole path batched" goal behind choosing the phase vocoder over WSOLA.
   If the approver expects the fallback, the WSOLA comparison should be revisited,
   because sequential host-side phase propagation weakens the framework-fit argument
   against WSOLA.
3. **"Shared analysis" for stereo is not defined.** The API section says stereo is
   stretched "with a **shared** analysis so stereo phase relationships are preserved".
   This could mean one onset/reset decision for both channels (cheap, and enough to keep
   transients aligned), or full phase locking of one channel to the other, as in
   mid/side or a reference-channel phase vocoder (more work). The implementer needs to
   know which. *Suggestion:* shared onset detection and shared peak regions in v1.

## Commit breakdown

The harness commits the whole working tree as one commit, so these are **logical
phases**, not separate commits. This planning task produces only phase 0.

- **Phase 0 (this branch): the plan.** This document. No code.

The phases below describe the implementation work a later branch performs:

- **Phase 1: shared normalised inverse STFT (`compute/time`).** The COLA-normalised
  overlap-add inverse STFT factory and its focused features mixin, with unit tests
  that round-trip `stft` → inverse and assert overlap regions have no amplitude ripple
  (the direct remedy for the `FrequencyToAudioConverter` OLA gap, built as reusable
  code).
- **Phase 2: phase-vocoder spectral core (`compute/time`).** First, a per-axis cumulative
  sum next to `cumulativeProduct` in `compute/algebra` that supports segment resets and
  does not cost quadratic time (see
  [the scan gap](#the-phase-propagation-scan-is-not-there-yet)), with its own unit tests.
  Then instantaneous-frequency
  phase propagation (frame-axis scan), identity phase locking, transient hop reset —
  all as `CollectionProducer` factories, with tests on synthetic spectra (a stretched
  sine keeps its frequency at the spectral level).
- **Phase 3: audio API (`engine/audio`).** The ratio/semitone time-stretch and
  pitch-shift primitives over `WaveData`, composing the Phase 1–2 core with the
  existing resampler; new files only, no `WaveData.java` edit. Full test suite from
  [Quality criteria and tests](#quality-criteria-and-tests).
- **Phase 4: performance + docs.** Profiled benchmark establishing the real-time floor;
  module-doc note recording drums-vs-tonal quality metrics and the known linear-resample
  aliasing limitation.
- **Follow-up tasks (filed, not done here):** (a) migrate
  `FrequencyToAudioConverter` onto the shared normalised inverse STFT; (b) anti-aliased
  resampler; (c) streaming/block-wise wrapper; (d) optional direct spectral pitch-shift
  and formant preservation.
