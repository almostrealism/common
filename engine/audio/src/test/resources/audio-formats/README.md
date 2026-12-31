# Decode fixtures for additional audio file formats

The format tests (`org.almostrealism.audio.format.test`, `SamplePackFormatsTest`,
`MixedFormatLibraryTest`) decode a few tiny clips to check that AIFF, FLAC and MP3
read into the same PCM representation as WAV, and (`Mpeg2Mp3DecodeTest`) that MP3s
at the lower sample rates of MPEG-2 and MPEG-2.5 read too. `manifest.csv` lists
each clip with its format, the stream properties a decode must report, its licence
and its provenance.

No clip is stored here. `AudioFormatFixtures.file(name)` synthesises and encodes a
clip when a test first asks for it, in a temporary directory that is deleted when
the test process ends. All of it is Java test code: no external tool, library or
network access is needed, and the clips are the same on every run. To add a clip,
add it to `AudioFormatFixtures` and to `manifest.csv`; do not commit audio files.

- `PcmAudio` holds integer samples and writes them as WAV and AIFF.
- `FlacEncoder` writes the same samples as FLAC, so the lossless formats can be
  compared sample for sample.
- `Layer3Encoder` writes MPEG-1, MPEG-2 and MPEG-2.5 layer III. It takes the features
  of the bitstream in turn (scalefactor codings, gains, mid/side stereo) and uses
  short blocks and the bit reservoir around sharp attacks. The `bursts-*` clips are
  tones with noise bursts for that reason; steady tones never use short blocks.

## Where the reference for MP3 comes from

The `*-reference.wav` clips are what the `bursts-*` MP3s must decode to.
`Layer3Stream.reference()` computes them in double precision, by the formulas of the
standard, from the quantised values the stream was built from. It parses no bitstream
and uses no code of the module's decoder. `Layer3EncoderTest` holds the encoder and
the reference to `javamp3`, a third-party decoder, at every MPEG-1 sample rate and for
every pair of every Huffman table.

`javamp3` misreads two features, so the streams it is given leave them out: table B,
the second of the two Huffman tables for groups of four values, and mid/side stereo in
short blocks. The module's decoder has to decode streams with both, at every sample
rate.

`javamp3` reads MPEG-1 only, so no test holds what differs in MPEG-2 and MPEG-2.5 to
anything outside this repository: the scalefactor band tables, the scalefactor widths,
the layout of the side information and the intensity positions. The encoder and the
module's decoder each have their own copy of these. A manual comparison of the streams
in `Layer3EncoderTest` with mpg123 agreed with the reference to within a 16-bit step,
apart from three things: positions above 7 in MPEG-1 intensity stereo, which the
standard leaves undefined; intensity stereo in MPEG-2 and MPEG-2.5, where the two
differ and the reference follows the formula of the standard; and mixed blocks in
MPEG-2.5, which mpg123 divides into Huffman regions differently.

## Columns of `manifest.csv`

- `file` — the clip's file name.
- `format` — `wav`, `aiff`, `flac` or `mp3`.
- `rate` — the native sample rate a decode reports, in Hz.
- `channels` — the native channel count a decode reports.
- `frames` — the frames a decode produces; for MP3 this is a whole number of
  MPEG frames (1152 samples each for MPEG-1, 576 for the MPEG-2 and MPEG-2.5
  clips at 8 to 24 kHz), including encoder delay and padding.
- `license` — the clip's licence.
- `provenance` — how the clip is made.
