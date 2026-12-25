# Audio file formats

`ar-audio` reads WAV, AIFF/AIFF-C, FLAC and MP3 files into `WaveData`. This page
describes the decode boundary, the decoder chosen for each format, and the rules
every decoder follows so that nothing downstream can tell which format a file was.

## The boundary

`org.almostrealism.audio.format.AudioFileType` is the single list of supported
formats and extensions:

| Format | Extensions | Decoder |
|---|---|---|
| WAV | `.wav` | `WavFileDecoder` — the existing `WavFile` reader, unchanged |
| AIFF / AIFF-C | `.aif`, `.aiff`, `.aifc` | `AiffFileDecoder` — in-module chunk reader |
| FLAC | `.flac` | `FlacFileDecoder` — in-module decoder |
| MP3 | `.mp3` | `Mp3FileDecoder` — `MpegFrameScanner` plus `javamp3` (MPEG-1) or `Mpeg2Layer3Stream` (MPEG-2/2.5 layer III) |

Every consumer reads this one list:

- `FileWaveDataProviderNode.isSupported(String)` — the directory scan and the
  sample-pack import gate;
- `WaveData.load(File)` — dispatches to `AudioFileType.decode(File)`;
- `FileWaveDataProvider`'s sample-rate, frame-count, channel-count and duration
  getters — one cached `AudioFileType.readHeader(File)` probe, with the existing
  corrupt-file tracking;
- `SamplePackArchive`'s content check — probes the staged bytes with the decoder
  the archive entry's extension selects (`Archive.Extraction.isValidContent`
  receives the `ArchiveEntry`, because the staged file has a staging name).

Client applications that need the list (for example to keep a file's extension
when renaming it) read `AudioFileType.supportedExtensions()` or
`AudioFileType.supportedExtensionOf(String)` rather than repeating it.

## Rules every decoder follows

- **Two operations.** `readHeader(File)` returns rate, channels and frame count
  without decoding samples; `decode(File)` returns a `WaveData`. Both are pure
  host-side reads; decoded samples are staged through `PcmStaging` exactly as the
  WAV path always staged them (a native-buffer allocation, moved to a device only
  when a kernel needs it).
- **Native rate and channels.** Nothing is resampled or remixed at load;
  `WaveData.resample`/`conform`/`mono` stay the caller's choice.
- **Same normalisation as WAV.** Integer samples stored in `n` bytes (or with
  `n * 8` bits) are divided by `2^(8n - 1)`, the scaling `WavFile` applies to
  signed WAV, so a lossless file and a WAV of the same master decode to identical
  values.
- **Planar layout.** `[channels, frames]`, channel 0 first; left/right order is
  preserved.
- **The header frame count is authoritative.** For every format it equals the
  frame count of a decode of the same file.
- **Failures are `IOException`s.** A malformed, truncated or mis-named file fails
  with an `IOException`, which `FileWaveDataProvider` records as corrupt; no
  unchecked exception escapes a decoder.
- **Extension-only dispatch.** The extension selects the decoder. Content is not
  sniffed to pick another decoder: a FLAC stream named `.wav` fails in the WAV
  decoder. Each decoder checks its own magic (`RIFF`/`WAVE`, `FORM`/`AIFF`,
  `fLaC`, an MPEG frame sync), so a mismatch produces a clear error.

## Per-format notes

**AIFF / AIFF-C.** `COMM` gives the header; `SSND` the samples. AIFF-C is read for
the compression types that store plain samples: `NONE`/`twos` (big-endian),
`sowt` (little-endian), `fl32`/`fl64` (big-endian float). Any other compression
type is a codec and is reported as unreadable — the file is listed by the scan
and then recorded as unreadable, like a WAV with a non-PCM format code. The
platform's `javax.sound.sampled` AIFF reader is not used because it rejects
every AIFF-C file, including the uncompressed ones.

**FLAC.** The `STREAMINFO` block gives the header. The decoder supports every
subframe type (constant, verbatim, fixed, LPC), both residual coding methods with
escape partitions, wasted bits, the four channel assignments, and bit depths up to
32. A leading ID3v2 tag is skipped. CRCs and the stream MD5 are not verified;
truncation and malformed frames are still detected. A stream whose `STREAMINFO`
total is zero (streamed encodes) is counted by decoding it.

**MP3.** `MpegFrameScanner` skips a leading ID3v2 tag, takes a valid header right
after it (past any zero padding) as the first frame, and otherwise searches for
the first frame (a valid header followed by a consistent header, or by zero
padding, possibly none, that runs to the end of the data or to a tag), then
follows frame headers. A run of frames after an embedded tag must start the same
way, so a run of one frame followed by padding is read like a longer one. When
that search passes over a consistent frame that ends at most one frame before the
run it finds, that frame is the first one, so a damaged header after it is
reported rather than dropping the frames before the damage. The stream ends only
at the end of the file, at zero padding that runs to the end, or at a trailing tag
— ID3v1 (optionally preceded by an extended `TAG+` or a Lyrics3 block), an APE tag
that ends the file (or ends where ID3v1 starts), found either from its header's
declared size (which covers at least the 32-byte footer) or, for a tag written
without a header, from its footer's, or a complete ID3v2 tag appended after the
last frame — and a final frame cut short by truncation is dropped. A tag whose
declared size runs past the end of the file is damage. An ID3v2 tag in the middle
of the stream (concatenated files) is skipped by its declared size, along with
zero padding after it, and the walk resumes at the next frame consistent with the
first, so the audio after it is kept. Any other inconsistent position, such as a
damaged sync word or junk after an embedded tag, fails with `IOException("damaged
MPEG stream at offset ...")` rather than silently ending the audio there.
`validate` also decodes the payload and rejects a file whose frames stop decoding
early. The header is the scan: `frames × samples-per-frame`, which is exact and
needs no decoding — one pass over the file's bytes, the same order of work as
hashing them for content identity. Only the scanned frames are handed to a
decoder: MPEG-1 streams to `javamp3`, through its direct API, and MPEG-2 and
MPEG-2.5 streams to `Mpeg2Layer3Stream`.

- MPEG-1 streams (32, 44.1 and 48 kHz; layers I–III) are decoded by `javamp3`,
  which reads MPEG-1 only.
- MPEG-2 (16, 22.05 and 24 kHz) and MPEG-2.5 (8, 11.025 and 12 kHz) layer III
  streams, the "low sampling frequency" streams common for speech and low
  bitrates, are decoded by the module's own `Mpeg2Layer3Stream` (with
  `Layer3GranuleInfo`, `Layer3Spectrum`, `Layer3Synthesis` and
  `Layer3HuffmanTables`), a Java port of the layer III path of the public-domain
  (CC0) minimp3 decoder. Each frame holds 576 samples per channel. A frame whose
  main data begins before the first frame of the file decodes as silence, so the
  decoded length still equals the header.
- Layers I and II of MPEG-2/2.5 and free-format bitrates are reported as
  unreadable.
- Encoder delay and padding are not trimmed, and an encoder's Xing/Info frame
  decodes as one frame of silence, so an MP3 decodes a few milliseconds longer
  than its source. This does not affect analysis or similarity materially.
- If the decoder stops early on a damaged frame, the remaining frames are silence,
  so the decoded length still equals the header.

## Dependencies and packaging

The only new dependency is `fr.delthas:javamp3` (pure Java, MIT licence, no
transitive dependencies), version pinned in the root `pom.xml`
`dependencyManagement`. AIFF and FLAC need no dependency. No decoder is found
through `javax.sound.sampled` service-provider discovery, so a shaded or merged
classpath (where `META-INF/services` files from different jars can overwrite one
another) cannot lose a decoder: every decoder is a direct class reference.

## Content identity

`FileWaveDataProvider.getIdentifier()` is unchanged: the MD5 of the file's bytes,
independent of the decoder. Two byte-identical copies of an MP3 share an
identifier; a WAV and an MP3 of the same master do not.

## Tests and fixtures

`engine/audio/src/test/resources/audio-formats/` holds the fixtures (CC0
synthesised tones, regenerated by `generate_fixtures.py`, listed in
`manifest.csv`). The tests are `AudioFileDecodeTest` and `AudioFileProbeTest`
(`org.almostrealism.audio.format.test`), `FileWaveDataProviderNodeTest`,
`SamplePackFormatsTest` and `MixedFormatLibraryTest`.
