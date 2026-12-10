# Key and Tempo Estimation

The audio library's background analysis estimates a musical **key** and a **tempo** for each
sample, alongside the frequency data, features and tags it already computes. Both are derived from
the sample's own audio by `org.almostrealism.audio.analysis.KeyEstimator` and
`org.almostrealism.audio.analysis.TempoEstimator`, and both follow one rule: **report less rather
than guess.** Atonal, percussive, single-pitch and silent material gets no key; one-shots and
material without a steady pulse get no tempo.

Both estimators express all of their spectral work as computation graphs (producer compositions);
the only values read back to the host are the small score vectors at the end — the twenty-four key
correlations and the autocorrelation lag scores — from which the final decisions are made. This is
the same host boundary `WaveDetailsFactory` reads its similarity scores at.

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

1. **Onset strength.** `TemporalFeatures.onsetStrength` (`TempoEstimator.FFT_SIZE` /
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

## Versioning

Each estimator carries a version string (`KeyEstimator.VERSION`, `TempoEstimator.VERSION`) that is
advanced whenever its method or calibration changes. The background analysis stores the version it
computed each attribute under, re-estimates an attribute only when its stored version differs from
the current one, and never replaces a value a person has set. The two versions are tracked per
attribute so that a key override with a computed tempo (or the reverse) cannot mark the un-estimated
attribute as current.
