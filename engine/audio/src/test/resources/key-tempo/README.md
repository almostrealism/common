# Committed real-sample tier for key and tempo estimation

This directory holds a small set of redistributable audio clips that
`KeyTempoRealSampleTest` runs the key and tempo estimators against in CI, with
their expected results listed in `manifest.csv`.

Only clips licensed for redistribution belong here (CC0, or recorded for the
project). Keep the set small (target 20–30 mono clips, 22.05 kHz, a few MB in
total): it is committed to the repository and runs on every build.

`manifest.csv` has one header row and one row per clip, with these columns:

- `file` — the clip's filename in this directory.
- `tonic` — the expected tonic pitch class (`C`, `C_SHARP`, … `B`), or `none`
  for atonal, percussive or single-pitch material.
- `mode` — `major`, `minor`, or `none`.
- `bpm` — the expected tempo in beats per minute, or `none` for a one-shot or
  material without a steady pulse.
- `loop` — `true` if the clip is a loop cut to whole bars, `false` otherwise.
- `license` — the clip's licence (e.g. `CC0`).
- `provenance` — a short note on where the clip came from.

When this directory holds no clips (only the header row), the test asserts
nothing, logs that the committed tier is absent, and passes. It never becomes a
skip, never fails merely because clips are absent, and, when clips are present,
asserts every listed clip against its target.
