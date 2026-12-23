# Decode fixtures for additional audio file formats

This directory holds a few tiny clips that the format tests
(`org.almostrealism.audio.format.test`, `SamplePackFormatsTest`,
`MixedFormatLibraryTest`) decode to check that AIFF, FLAC and MP3 read into the
same PCM representation as WAV, and (`Mpeg2Mp3DecodeTest`) that MP3s at the
lower sample rates of MPEG-2 and MPEG-2.5 read too. `manifest.csv` lists each clip with its format,
the stream properties a decode must report, its licence and its provenance.

Every clip is a short synthesised tone written by `generate_fixtures.py`, so the
whole set is CC0 and a few tens of KB in total. Each master exists as WAV and in
the other formats, so lossless formats can be compared sample for sample with the
WAV of the same master and the lossy MP3 can be checked for the same tones.

To regenerate, install `numpy` and `soundfile` (libsndfile with FLAC and MP3
support) and run `python3 generate_fixtures.py` here. The lossless clips are
written from integer samples so that every container holds bit-identical data.
Keep the set small: it is committed and runs on every build.

`manifest.csv` columns:

- `file` — the clip's filename in this directory.
- `format` — `wav`, `aiff`, `flac` or `mp3`.
- `rate` — the native sample rate a decode reports, in Hz.
- `channels` — the native channel count a decode reports.
- `frames` — the frames a decode produces; for MP3 this is a whole number of
  MPEG frames (1152 samples each for MPEG-1, 576 for the MPEG-2 and MPEG-2.5
  clips at 22.05 and 11.025 kHz), including encoder delay and padding.
- `license` — the clip's licence.
- `provenance` — how the clip was made.
