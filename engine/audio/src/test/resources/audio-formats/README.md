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

The `bursts-*` clips are tones with sharp noise bursts, so their MP3 frames use
short blocks, which steady tones never do. `generate_burst_masters.py` writes
their masters with the Python standard library alone, and its docstring gives
the `lame` commands that encode them (MPEG-2.5 at 8 kHz and joint-stereo MPEG-2
at 24 kHz) and decode each MP3 again with `lame`'s own decoder into a
`*-reference.wav`. `Mpeg2Mp3DecodeTest` checks the module's decoder against
those reference decodes sample for sample; the reference decoder drops the
first 529 samples, its decoder delay.

`manifest.csv` columns:

- `file` — the clip's filename in this directory.
- `format` — `wav`, `aiff`, `flac` or `mp3`.
- `rate` — the native sample rate a decode reports, in Hz.
- `channels` — the native channel count a decode reports.
- `frames` — the frames a decode produces; for MP3 this is a whole number of
  MPEG frames (1152 samples each for MPEG-1, 576 for the MPEG-2 and MPEG-2.5
  clips at 8 to 24 kHz), including encoder delay and padding.
- `license` — the clip's licence.
- `provenance` — how the clip was made.
