# Key and Tempo Estimation

The audio library's background analysis estimates a musical **key** and a **tempo** for each
sample, alongside the frequency data, features and tags it already computes. Both are derived from
the sample's own audio by `org.almostrealism.audio.analysis.KeyEstimator` and
`org.almostrealism.audio.analysis.TempoEstimator`, and both follow one rule: **report less rather
than guess.** Atonal, percussive, single-pitch and silent material gets no key; one-shots and
material without a steady pulse get no tempo.

Both estimators express their spectral work — the STFT, chroma folding, template correlation, onset
envelope and autocorrelation — as computation graphs (producer compositions). `KeyEstimator` reads
back only a small score vector at the end (the signal level, the twelve-bin chroma and the
twenty-four key correlations), the same host boundary `WaveDetailsFactory` reads its similarity
scores at. `TempoEstimator` currently reads back more: the full onset envelope (to count onset peaks
and to gate on its length before autocorrelation) and the full autocorrelation array (scored against
the candidate lags on the host). On a long input those are the envelope's per-frame values and the
fixed `TempoEstimator.AUTOCORRELATION_SIZE` lag array rather than a small vector, so the tempo pass
transfers and scores more per sample than the key pass. Folding the onset count and the lag scoring
into the graph is part of the fixed-size-block follow-up.

## Key estimation

`KeyEstimator` estimates the key from the sample's chroma.

1. **Spectrum.** A Hann-windowed STFT (`KeyEstimator.FFT_SIZE` / `KeyEstimator.HOP_SIZE`) of the
   mono mixdown gives one spectrum per frame, and its linear magnitude is folded. A per-bin log
   compression such as `log(1 + 100 * |X|)` is deliberately not applied: it lifts the Hann
   window's leakage bins and the broadband floor to nearly the height of the partials, so each
   note smears across its neighbouring semitones and keys a semitone apart become hard to tell
   apart.
2. **Chroma.** `SpectralFeatures.chromaFilterBank` folds each frame's spectrum onto the twelve pitch
   classes over the band `KeyEstimator.F_MIN` – `KeyEstimator.F_MAX`. The band starts at 100 Hz
   rather than at the lowest piano notes: below about 90 Hz the STFT bins cannot separate adjacent
   semitones, and admitting them smears bass notes across neighbouring pitch classes; bass pitch
   still arrives through the harmonics of low notes. Each pitch class of the chroma is divided by its
   total weight in the bank: linearly spaced bins cover the logarithmic pitch classes unequally
   (roughly 110 to 200 bins each at 22.05 kHz), and without the balancing the broadband floor of the
   spectrum folds into a chroma slope that can outweigh the tonal peaks. Frame chromas are
   summed over time, each weighted by that frame's spectral energy, into one twelve-vector.
3. **Matching.** The twelve-vector is mean-centred and scaled to unit norm, then multiplied by the
   constant `[24, 12]` template matrix built from the `KeyProfile` probe-tone profiles (rotated
   through the twelve tonics in both modes, each row mean-centred and unit-norm). The product is
   twenty-four Pearson correlations in one step; the winning key is the largest.
4. **Confidence.** `confidence = clamp(r1, 0, 1) * clamp((r1 - r2) / δ, 0, 1)`, where `r1` is the
   winning correlation (how *tonal* the sample is), `r2` is the best correlation of any other key
   (so the margin measures how *unambiguous* the winner is), and `δ` is `KeyEstimator.CONFIDENCE_MARGIN`.

### When no key is reported

The result is *no key* when any of these holds:

- the mean-square level of the analysed signal is below `KeyEstimator.SILENCE_FLOOR`, −80 dBFS
  (silence). The gate reads the signal's own level rather than the chroma, whose scale depends on
  the FFT size, the number of frames and the square of the gain;
- the winning correlation is below `KeyEstimator.TONAL_FLOOR` — a flat chroma (noise, drums) or a
  single partial never reaches it;
- the confidence is below `KeyEstimator.CONFIDENCE_FLOOR`.

The winning-correlation floor is the primary defence against atonal material: noise and percussion
produce a flat chroma whose best correlation stays well under the floor regardless of the margin
term, and a single sustained pitch correlates almost equally with every key that contains it, so
its margin — and therefore its confidence — stays low.

### Profiles and calibration

`KeyProfile.KRUMHANSL_KESSLER` is the default; `KeyProfile.TEMPERLEY` (the Kostka–Payne corpus
variant) is offered so the two can be compared by changing one constant. The default is
Krumhansl–Kessler because it is the standard, widely replicated baseline for template-matching key
estimation.

The margin scale `δ` (`KeyEstimator.CONFIDENCE_MARGIN`) governs how quickly confidence rises with
the correlation gap. It is set so that a clean tonal signal clears the confidence floor while
ambiguous material does not: a bare major triad legitimately scores a modest confidence, because
its *parallel* minor shares the triad's root and fifth and differs only in the third, so the margin
between them is small and genuine.

## Tempo estimation

`TempoEstimator` estimates the tempo from the periodicity of the sample's onset-strength envelope.

1. **Onset strength.** `SpectrogramFeatures.onsetStrength` (`TempoEstimator.FFT_SIZE` /
   `TempoEstimator.HOP_SIZE`, `TempoEstimator.MEL_BANDS` bands) gives the log-mel spectral-flux
   envelope, which responds to percussive and tonal note onsets alike. The envelope's mean is
   subtracted and the result rectified, so the envelope's DC level does not bias the periodicity.
2. **Autocorrelation.** The envelope is zero-padded to `TempoEstimator.AUTOCORRELATION_SIZE` frames
   and its `SpectralFeatures.autocorrelation` (Wiener–Khinchin) is taken, normalised by the zero-lag
   value so `A(0) = 1`. The normalisation is *biased* (every lag divided by the same zero-lag value)
   rather than divided by a per-lag overlap count: the overlap count shrinks toward longer lags,
   which would inflate the subharmonic lags and bias the estimate toward half-tempo octave errors;
   dividing only by the zero-lag value keeps the autocorrelation of a periodic pulse train
   monotonically decreasing across its harmonics, which is what lets the fundamental out-score its
   subharmonic.
3. **Candidate scoring.** Over candidate tempos from `TempoEstimator.MIN_BPM` to
   `TempoEstimator.MAX_BPM`, the harmonic lag score `S(L) = A(L) + 0.5 A(2L) + 0.5 A(3L)` rewards a
   fundamental lag that also explains its harmonics, and a log-normal prior centred on
   `TempoEstimator.PRIOR_CENTER` (standard deviation one octave) favours the central reading. The
   best candidate is folded by factors of two into the reporting range `TempoEstimator.REPORT_MIN`
   (inclusive) – `TempoEstimator.REPORT_MAX` (exclusive).
4. **Loop snap.** When the sample is a whole number of 4/4 bars long (within
   `TempoEstimator.LOOP_TOLERANCE` of it) and at least `TempoEstimator.MIN_BEATS` beats long, the
   tempo snaps to the exact value that duration implies and the confidence is boosted by
   `TempoEstimator.LOOP_SNAP_BOOST`. A loop is almost always cut to whole bars, the strongest tempo
   cue a sample library offers, and this removes most residual octave errors on loops.
5. **Confidence.** `confidence = clamp((A(L*) - μ) / (1 - μ), 0, 1)`, where `A(L*)` is the
   normalised autocorrelation at the winning lag and `μ` is the mean of `A` over the candidate lag
   range.

### When no tempo is reported

The result is *no tempo* when any of these holds:

- the duration is under `TempoEstimator.MIN_DURATION_SECONDS`;
- the duration is under `TempoEstimator.MIN_BEATS` beat periods at the winning tempo;
- fewer than `TempoEstimator.MIN_ONSETS` onsets are detected (envelope peaks above half the
  envelope's maximum);
- the confidence is below `TempoEstimator.CONFIDENCE_FLOOR`.

One-shots, unpitched pads and noise therefore report none, while a one-bar loop qualifies.

## Behaviour on real material

The estimators behave as follows on categories of real recordings. These are documented
expectations; the committed real-sample test tier (below) asserts the measured figures where clips
are supplied.

| Material | Key | Tempo |
|---|---|---|
| Drum loops | usually *no key* (flat or single-peaked chroma) | reliable; the strongest tempo case |
| Bass loops | tonic often recoverable above 100 Hz through harmonics | reliable when the pulse is steady |
| Chord loops | reliable when the harmony is clear | reliable with onsets present |
| Vocals / melodic loops | depends on accompaniment; melodic onsets still drive the tempo | reliable from note onsets even with no drums |
| Sound effects | usually *no key* | usually *no tempo* |
| One-shots | *no key* unless clearly pitched (and single pitches report *no key* in this version) | *no tempo* |

### Known failure modes

- **Relative major/minor confusion** is the classic failure of template matching. The margin term
  turns it into low confidence rather than a wrong, high-confidence key; clients can present
  low-confidence keys as suggestions.
- **Modal material** and **songs with a key change** are not modelled; the estimate reflects the
  dominant tonal content of the analysed span.
- **Triplet and compound meters** (6/8, 12/8) can be read as ×1.5 or ×⅔ of the intended tempo; the
  duple reading is reported and the limitation documented. Bar-length snapping considers 4/4 bars
  only.
- **Single-pitch one-shots** (an 808, a sustained note) have a clear tonic but no mode, and report
  *no key* in this version.

## Evaluation

### Synthetic, run in CI

`MusicalSignalFeatures` synthesizes tonal and rhythmic signals from producers (sinusoids of an
index producer, with noise generated from a seeded source), each with an exact ground truth.
`KeyEstimatorTest` checks that major and minor key signals resolve to the right tonic and mode, that
noise, silence and single pitches resolve to no key, and that out-of-key content lowers the
confidence. `TempoEstimatorTest` checks that click tracks resolve to the right tempo within 2%, that
a whole-bar loop snaps to the exact tempo, and that one-shots, silence and noise resolve to no
tempo.

### Committed real-sample tier

`engine/audio/src/test/resources/key-tempo/` may hold a small set of redistributable recordings with
a `manifest.csv` listing, for each clip, the file, expected tonic and mode (or `none`), expected BPM
(or `none`), whether the clip is a loop, the licence and a provenance note. `KeyTempoRealSampleTest`
reads the manifest and asserts each listed clip against its target. The test is always present and
always runs: when the resource directory holds no clips it finds nothing to assert and logs that the
committed tier is absent; it never becomes a skip, never fails merely because clips are absent, and,
when clips are present, never silences a miss.

## Per-sample cost

`KeyTempoCostBenchmark` (`@TestDepth(2)`) times `KeyEstimator.estimate` and
`TempoEstimator.estimate` on synthetic audio of several lengths, reporting the first call (which
includes kernel compilation) separately from the steady-state median of subsequent calls, and
measures the frequency-analysis pass (`WaveDetailsFactory.forExisting` with no estimators) on the
same audio for comparison.

Measured on Linux aarch64, JVM 17, with the auto-selected CPU backend (no GPU), 2026-12-10:

| Length | Key first call | Key steady | Tempo first call | Tempo steady | Freq pass steady | Key+tempo vs freq pass |
|---|---|---|---|---|---|---|
| 0.5 s | 2034 ms | 174 ms | 1805 ms | 118 ms | 41 ms | ×7.1 |
| 2 s | 1374 ms | 131 ms | 1211 ms | 134 ms | 45 ms | ×5.9 |
| 8 s | 1321 ms | 232 ms | 1852 ms | 389 ms | 131 ms | ×4.7 |
| 30 s | 1663 ms | 629 ms | 1151 ms* | 1151 ms | 381 ms | ×4.7 |

(*The 30 s tempo first call was itself a steady value in this run; compilation had warmed.)

**The cost does not yet fit the plan's budget, and this is reported rather than hidden.** The plan
set a steady-state budget of at most 100 ms per estimator for a 30 s sample and at most 10% of the
frequency pass; the measured steady-state key+tempo cost for 30 s is about 1.8 s, several times the
frequency pass. Two things drive this:

1. **No fixed-size blocks yet.** Each `estimate` call rebuilds and compiles its producer graph from
   the signal length, so the "steady-state" figures still pay graph construction, and a one-time
   compile of 1.3–2.6 s recurs for every sample length not seen before. The plan's mitigation —
   processing the audio in fixed-size blocks (32 STFT frames for key, 256 for tempo) so each
   estimator compiles a constant number of kernels once per process and caches the evaluables, the
   way `WaveDetailsFactory.cosineCalc` already does — is **not implemented**; it is the change that
   brings the steady-state cost down to kernel launches and is tracked as a follow-up.
2. **CPU backend.** These numbers are from the CPU backend; the STFTs and matmuls are an order of
   magnitude cheaper on a GPU backend, which the production library normally uses.

Until the fixed-size blocks land, the **60 s analysis cap** (`KeyEstimator.MAX_ANALYSIS_SECONDS`,
`TempoEstimator.MAX_ANALYSIS_SECONDS`) is what bounds the worst case: a long file is analysed as if
it were 60 s, so its cost never exceeds the 60 s row's. The estimators still run on the single
background analysis thread, inside the same job as the other analyses, so they add no thread and no
queue; they make that per-sample job slower, not the foreground.

## Versioning

Each estimator carries a version string (`KeyEstimator.VERSION`, `TempoEstimator.VERSION`, read
through `getVersion()`) that is advanced whenever its method or calibration changes. The background
analysis stores the version it computed each attribute under, re-estimates an attribute only when
its stored version differs from the current one, and never replaces a value a person has set. The
two versions are tracked per attribute so that a key override with a computed tempo (or the reverse)
cannot mark the un-estimated attribute as current.

The estimator versions also join the library's completeness decision and validation key, beside the
feature model and the tag version. `WaveDetailsFactory.isComplete` treats a record whose stored key
or tempo version differs from the configured estimator's as incomplete, and `WaveDetailsFactory.validationKey`
folds both versions into the key the library validates its complete set under. So a library analysed
before the estimators existed, or under an older estimator version, re-queues exactly the affected
records on its next refresh and estimates only the stale attribute, without recomputing the features,
frequency data or tags it already holds. A store persists the validated estimator versions in its
marker (`ProtobufWaveDetailsStore` writes them on their own lines), so a relaunch whose feature
model, tag version and both estimator versions are unchanged still skips the per-record scan. Because
estimation is skipped for a user-set attribute, clearing a user override clears that attribute's
stored version, which re-opens its estimation on the next pass.

## Corrections

A person can correct the key, the tempo and the instrument type of a record. Each attribute is an
`OverridableValue`: the computed value and the person's correction. The correction slot holds a
`ValueOption`, so it is assigned directly: a value, or `ValueOption.none()` when the person says there
is no value ("no key", "no tempo", "no type"); a `null` slot is no correction. A correction to none
resolves to `null` and counts as user-set (so estimation stays skipped, exactly as for a value).
`WaveDetails.setKeyCorrection`, `setTempoCorrection` and `setInstrumentCorrection` assign it; the
`set...Override(value)` and `set...OverrideNone()` methods are shorthands. Assigning `null` removes
either kind of correction, which (as described under Versioning) clears the attribute's estimator
version so the next pass estimates it again.

In the protobuf schema the user slot carries the none choice itself. `TempoValue` codifies none
(`oneof measure { bpm, none }`), because some sounds have no tempo. A key and a classification have
no "none" of their own, so `KeyEstimate` and `InstrumentEstimate` hold the correction in a
`oneof correction` whose choices are the value, still named `user` and still field 2 (so earlier
records read unchanged and the generated `hasUser()`/`getUser()`/`setUser()` accessors are kept), or
`NoValue none`. An earlier draft kept a separate `user_none` flag (field 3) beside the slot; that
field is reserved, and a record that still carries it is read as a correction to none and written
back in the new shape (`AudioLibraryPersistence.correction`).

Corrections are made through `AudioLibrary.update(identifier, change)`, which reads the stored
record, applies the change and writes it back under a per-record lock (`RecordWrites`, striped by
identifier). A background analysis job holds a copy of the record for the whole of its work, so it
can be older than a correction made meanwhile. Before writing, the job takes the same lock, re-reads
the stored record and carries its person-owned fields onto its copy with
`WaveDetails.copyUserFieldsFrom`: the rank and the corrections (values and nones) of the
instrument, key and tempo. Every change to the key (or tempo) correction advances a per-attribute
correction revision, persisted with the record (`key_correction_revision`,
`tempo_correction_revision`); assigning the correction already present, or removing one that is
not there, changes nothing and does not advance it. When the revision differs between the job's
copy and the stored record, the stored estimator version travels with the correction, so a removed
correction is still re-estimated on the next pass, even when it was set and removed again while the
job ran. The estimator itself also reads the revision before it runs and writes its estimate only if
it is unchanged (`WaveDetails.setEstimatedKey`, `setEstimatedTempo`), which covers a library with no
store, where the job and the correction share one instance and there is no second copy to compare.
Revisions only order changes within one record history. `include` replaces a record wholesale with
one built elsewhere, whose revisions count changes to a different record, so it gives the
replacement a new history marker (`RecordWrites.replace`, persisted as `history`) and drops those
revisions: each continues from the revision of the record it replaces, read under the lock. When the
job's copy and the stored record have different markers, the job takes the stored revision and the
stored estimator version, keeping its own version only for an attribute it freshly estimated itself
while the stored revision is still the one its copy holds. Because the replacement continues the
replaced record's revisions, a correction removed from the replaced record after the job read it
still asks for a re-estimation once the replacement has arrived.
The stored record read for the merge is a store's disposable snapshot, released once its fields are
carried over; without a store it is the instance cached now, which `include` may have replaced
while the job ran, so the job merges into it rather than writing over it.

`RecordWrites` coordinates every change to a record under that lock: `update`, analysis writes,
`include`, `persist` and `remove`. An analysis job takes a ticket before it reads the record, and
its write is dropped when the record was removed after that, so a removal is never undone by a job
that started earlier (a pass that starts after the removal adds the record again normally). The
removal's tombstone is taken after the delete completes, still under the lock, so a job that took
its ticket during the delete is dropped too. A job ends its ticket when it finishes, and a tombstone
is retired as soon as no ticket older than it is outstanding, so tombstones do not accumulate. Each
write also keeps the library's complete and persistent sets in step, under the same lock, so a
correction that completes a record (a stated key where an estimate was owed) makes it visible at
once and a removal made right after a job's write is never published again by that job. Without a store the job and a
correction share one instance of the record; its instrument, key and tempo slots change under the
record's own lock, so neither write is lost. `WaveFeatureCleanup.remove` writes through
`AudioLibrary.updateIf`, which re-checks the record under its lock and writes (and counts) only a
record that still holds stale data; in a store-backed library it releases the tensors of the copy
the update decoded, whether or not it was written. `AudioLibraryUpdateTest` and `RecordWritesTest` cover the
interleavings.

Every write is reported to listeners added with `AudioLibrary.addRecordListener`, on the writing
thread while the record's lock is held, so one record's writes are always reported in the order
they were made and a caller can show values as they are found instead of waiting for the pass to
end. Listeners must return quickly. A listener may write only records guarded by the lock it is
hearing under (always including the record it heard about); a write or removal of a record under
another lock is refused with an `IllegalStateException`, since two threads each holding one record's
lock while taking the other's would deadlock. In a store-backed library a record a listener keeps may have
had its audio and feature tensors released; its other fields stay readable.

`AudioLibrary.staleAnalysisKinds()` names the analyses (`AnalysisKind`: features, tags, key, tempo)
whose configured version differs from the one the store was last validated under, so a caller can
say what the next pass does, for example that it only finds key and tempo.
