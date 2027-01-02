# Audio file formats

`ar-audio` reads WAV, AIFF/AIFF-C, FLAC and MP3 files into `WaveData`. This page
describes the decode boundary, the decoder chosen for each format, and the rules
every decoder follows so that nothing downstream can tell which format a file was.

## The boundary

`org.almostrealism.audio.format.AudioFileType` is the single list of supported
formats and extensions:

| Format | Extensions | Decoder |
|---|---|---|
| WAV | `.wav` | `WavFileDecoder` — the `WavFile` reader |
| AIFF / AIFF-C | `.aif`, `.aiff`, `.aifc` | `AiffFileDecoder` — in-module chunk reader |
| FLAC | `.flac` | `FlacFileDecoder` — in-module decoder |
| MP3 | `.mp3` | `Mp3FileDecoder` — `MpegFrameScanner` plus `Layer3InputStream` (layer III) or `javamp3` (MPEG-1 layers I and II) |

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
  `n * 8` bits) are divided by `2^(8n - 1)`, so a lossless file and a WAV of the
  same master decode to identical values. `PcmEncoding` defines this conversion
  once: the AIFF and MP3 decoders convert whole blocks with it, and `WavFile`
  converts each signed or float sample it reads with it.
- **Planar layout.** `[channels, frames]`, channel 0 first; left/right order is
  preserved.
- **The header frame count is authoritative.** For every format it equals the
  frame count of a decode of the same file.
- **Failures are `IOException`s.** A malformed, truncated or mis-named file fails
  with an `IOException`, which `FileWaveDataProvider` records as corrupt. The one
  unchecked exception that escapes is a `HardwareException`, from staging the
  decoded samples (for example at the memory limit): that is not a fault of the
  file, so the file is not recorded as corrupt.
- **Extension-only dispatch.** The extension selects the decoder. Content is not
  sniffed to pick another decoder: a FLAC stream named `.wav` fails in the WAV
  decoder. Each decoder checks its own magic (`RIFF`/`WAVE`, `FORM`/`AIFF`,
  `fLaC`, an MPEG frame sync), so a mismatch produces a clear error.

## Per-format notes

**WAV.** `WavFile` reads three `fmt ` format codes: integer PCM (1), IEEE float
(3; 32- and 64-bit samples), and `WAVE_FORMAT_EXTENSIBLE` (0xFFFE). An extensible
header's 22-byte extension supplies the valid bits per sample (zero leaves them
unspecified, and the whole container is taken as valid), the channel mask
(`WavFile.getChannelMask()`, metadata only: channels are decoded in file order) and a sub-format GUID, which must be the standard PCM
or IEEE-float `KSDATAFORMAT_SUBTYPE`; its bits-per-sample field is the container
width, so 24 valid bits in a 32-bit container read as 24-bit PCM does. Integer
samples are scaled by their container's range as above; float samples are stored
normalised and are read unscaled, so a float sample of `k / 2^15` decodes to the
same value as a 16-bit sample of `k`. Float samples are only available through the
normalised `readFrames` overloads; the integer ones refuse them, and return
integer samples as stored, so a sample narrower than its container keeps its
`WavFile.getPaddingBits()` zero low bits. Every other
format code or sub-format (ADPCM, µ-law, ...) is reported as unreadable. A format
chunk too short for what it declares, valid bits wider than the container, a
container wider than 64 bits, a float width other than 32 or 64 bits, a block align
that disagrees with the channels and container, or a data chunk longer than the
bytes left in the file fails with an `IOException` before any sample memory is
allocated.

**AIFF / AIFF-C.** `COMM` gives the header; `SSND` the samples. AIFF-C is read for
the compression types that store plain samples: `NONE`/`twos` (big-endian),
`sowt` (little-endian), `fl32`/`fl64` (big-endian float). Any other compression
type is a codec and is reported as unreadable — the file is listed by the scan
and then recorded as unreadable, like a WAV with an ADPCM format code. The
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
decoder: layer III streams to `Layer3InputStream`, and layer I and II streams to
`javamp3`, through its direct API.

- Layer III streams of every version — MPEG-1 (32, 44.1 and 48 kHz), MPEG-2 (16,
  22.05 and 24 kHz) and MPEG-2.5 (8, 11.025 and 12 kHz) — are decoded by the
  module's own `Layer3InputStream` (with `Layer3GranuleInfo`, `Layer3Spectrum`,
  `Layer3Synthesis` and `Layer3HuffmanTables`), a Java port of the layer III path of
  the public-domain (CC0) minimp3 decoder. A frame holds 1152 samples per channel in
  MPEG-1 and 576 in the others. The class documentation says where mixed blocks
  are handled differently from minimp3.
- A layer III frame whose main data begins before the first frame of the file, as in
  a file cut from a longer stream without re-encoding, cannot be decoded. The header
  still reads, but `validate` and `decode` fail with an `IOException`.
- MPEG-1 layers I and II, which `.mp3` files occasionally hold, are decoded by
  `javamp3`. It is not used for layer III because it misreads Huffman table B (the
  second table for groups of four small values) and the highest lines of short blocks
  in mid/side stereo, and overflows on the longest mono frames.
- Layers I and II of MPEG-2/2.5 and free-format bitrates are reported as
  unreadable.
- Encoder delay and padding are not trimmed, and an encoder's Xing/Info frame
  decodes as one frame of silence, so an MP3 decodes a few milliseconds longer
  than its source. This does not affect analysis or similarity materially.
- If the decoder stops early on a frame with invalid side information, the remaining frames are silence,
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

The clips the tests decode are not committed. `AudioFormatFixtures` synthesises and
encodes each one at test time, with encoders written in Java test code and no
external tool. `engine/audio/src/test/resources/audio-formats/` holds the
`manifest.csv` that lists them and a `README.md` that says how they are made and
where the reference for an MP3 decode comes from.

The tests in `org.almostrealism.audio.format.test` are `AudioFileDecodeTest`,
`AudioFileProbeTest`, `Mpeg2Mp3DecodeTest`, `Mp3StreamContinuityTest`,
`WavFormatVariantsTest` and `Layer3EncoderTest`, which checks the MP3 encoder and
its reference against `javamp3`. `FileWaveDataProviderNodeTest`,
`SamplePackFormatsTest` and `MixedFormatLibraryTest` use the same clips.
