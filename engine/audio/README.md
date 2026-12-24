# ar-audio Module

Tools for audio synthesis and the design and optimization of signal generators and filters.

## Overview

The `ar-audio` module provides comprehensive tools for:
- **Audio Synthesis**: Generate sine waves, noise, and complex waveforms
- **Signal Processing**: Apply filters, delays, and effects
- **Audio I/O**: Read WAV, AIFF, FLAC and MP3 files, write WAV files, and interface with audio hardware
- **Musical Tuning**: Western chromatic scale, keyboard tuning, and musical scales
- **Sample-Based Playback**: Note-based audio with caching and filtering

The module integrates deeply with the Almost Realism framework's computational graph system, enabling real-time audio processing with hardware acceleration.

## Architecture

```
ar-audio
+-- Root Package (org.almostrealism.audio)
|   +-- CellFeatures      - Factory methods for creating audio cells
|   +-- SamplingFeatures  - Sample rate and frame context management, PolyBLEP anti-aliasing (polyBlep)
|   +-- CellList          - Hierarchical cell container with lifecycle
|   +-- WavFile           - WAV file I/O (RIFF/PCM format)
|   +-- WaveOutput        - Audio output coordination
|   +-- BatchedPatternRenderer - Batched four-kernel pattern-render dispatch; owns the bound scalar column layout consumed by BatchedPatternLayerRenderer
|   +-- TimeStretchFeatures - Time-stretch and pitch-shift of WaveData
|   +-- AudioLibrary      - Sample library: loading, analysis, similarity
|   +-- SamplePackArchive - ZIP sample-pack import (returns a PackImportReport)
|
+-- analysis/             - Musical Analysis
|   +-- KeyEstimator      - Key estimation from chroma
|   +-- KeyProfile        - Probe-tone key profiles
|   +-- TempoEstimator    - Tempo estimation from onset periodicity
|
+-- sources/              - Signal Generators
|   +-- OscillatorCell    - Shared oscillator scaffold (parameters, envelope, setup, tick)
|   +-- SineWaveCell      - Sine wave oscillator
|   +-- SquareWaveCell    - Square/pulse wave oscillator with duty cycle
|   +-- SawtoothWaveCell  - Sawtooth wave oscillator
|   +-- TriangleWaveCell  - Triangle wave oscillator
|   +-- NoiseGenerator    - White noise generation
|   +-- SourceAggregator  - Mixing and combining sources
|
+-- synth/                - Synthesis Models
|   +-- AudioSynthesizer  - Main synthesis engine
|   +-- OvertoneSeries    - Harmonic overtone generation
|   +-- UniformFrequencySeries - Uniform frequency sets
|
+-- filter/               - Effects Processing
|   +-- AudioPassFilter   - High-pass and low-pass filters
|   +-- DelayNetwork      - Delay lines and reverb
|   +-- BasicDelayCell    - Simple delay effect
|   +-- EnvelopeProcessor - ADSR envelope processing
|   +-- AbstractEnvelopeProcessor - Shared ADSR parameter block and setters for envelope processors
|   +-- AudioSumProvider  - Adds one buffer into another (optionally chained after a Semaphore)
|
+-- data/                 - Audio Data Management
|   +-- WaveData          - Audio sample container with FFT
|   +-- WaveDataProvider  - Abstract data source
|   +-- FileWaveDataProvider - File-based audio loading
|   +-- WaveDetails       - Audio file metadata
|   +-- WaveDetailsFactory - Computes WaveDetails (frequency, features, tags, key, tempo)
|   +-- WaveDetailsJobQueue - Background analysis worker
|   +-- ContentIndex      - Identifier -> recorded paths; duplicate ContentGroups
|
+-- format/               - Audio File Formats (see docs/internals/audio-file-formats.md)
|   +-- AudioFileType     - Supported formats/extensions; dispatches to a decoder
|   +-- AudioFileDecoder  - Header probe + full decode into planar, normalised PCM
|   +-- WavFileDecoder, AiffFileDecoder, FlacFileDecoder, Mp3FileDecoder
|   +-- PcmStaging        - Stages decoded PCM into WaveData
|
+-- line/                 - Hardware Audio I/O
|   +-- AudioLine         - Full-duplex audio interface
|   +-- InputLine         - Audio capture
|   +-- OutputLine        - Audio playback
|   +-- SourceDataOutputLine - Java Sound API output
|
+-- notes/                - Sample-Based Playback
|   +-- NoteAudioProvider - Note management with caching
|   +-- NoteAudioFilter   - Note effect processing
|   +-- TremoloAudioFilter - Tremolo effect
|
+-- tone/                 - Musical Tuning
|   +-- KeyboardTuning    - Tuning system interface
|   +-- DefaultKeyboardTuning - Standard 12-TET tuning
|   +-- WesternChromatic  - 88-key chromatic scale enum
|   +-- Scale             - Musical scale abstraction
|   +-- WesternScales     - Major/minor scale factory
|   +-- PitchSystem       - Pitch system abstraction + registry
|   +-- WesternChromaticSystem - The 12-TET pitch system
|   +-- MusicalKey        - A key: system + tonic pitch class + scale shape
|   +-- ScaleShape        - A scale/mode as an interval pattern
|   +-- KeyNaming         - Pluggable display-name convention
|   +-- WesternKeyNaming  - Letter naming (sharps or flats)
|
+-- sequence/             - Timed Value Updates
    +-- ValueSequenceCell - Sequenced value playback
    +-- TempoAware        - Tempo-aware operations
```

## Dependencies on Other Modules

### Core Framework Dependencies

| Module | Usage |
|--------|-------|
| **graph** | Audio cells extend `CollectionTemporalCellAdapter`, `WaveCell`, and use the `Cell`/`Receptor` pattern |
| **time** | `Temporal` interface, `Frequency` class, `TemporalFeatures` for time-aware operations |
| **collect** | All audio data stored in `PackedCollection` for hardware acceleration |
| **hardware** | `OperationList` for compiled operations, `ComputeRequirement` for GPU hints |
| **heredity** | `Factor<PackedCollection>` for audio processing chains, `Gene` for parameter optimization |
| **io** | `Console` for logging, `OutputFeatures` for file output |

### Integration Patterns

#### Cell-Based Processing

Audio processing uses the graph module's cell system:

```java
// Create a sine wave cell
CellList cells = w(0, "Library/sample.wav")  // Load WAV file
    .d(i -> _250ms())                         // Add 250ms delay
    .f(i -> hp(scalar(500), scalar(0.1)))     // High-pass filter at 500Hz
    .o(i -> new File("output.wav"));          // Output to file

// Execute for 10 seconds
cells.sec(10).get().run();
```

#### Producer/Evaluable Pattern

Audio computations follow the framework's lazy evaluation model:

```java
// Create a filter (doesn't execute yet)
AudioPassFilter filter = new AudioPassFilter(sampleRate, c(1000), scalar(0.1), false);

// Get the computation producer
Producer<PackedCollection> result = filter.getResultant(inputSignal);

// Compile and execute
PackedCollection output = result.get().evaluate();
```

#### Temporal Processing

Audio cells implement `Temporal` for sample-by-sample processing:

```java
// Setup phase - initialize state
Runnable setup = cell.setup().get();
setup.run();

// Processing loop
Runnable tick = cell.tick().get();
for (int i = 0; i < sampleCount; i++) {
    tick.run();  // Advance one sample
}
```

## Key Concepts

### Sample Rate Management

The module uses `SamplingFeatures` for consistent sample rate handling:

```java
public class MyAudioProcessor implements SamplingFeatures {
    // Access current sample rate context
    int rate = OutputLine.sampleRate;  // Default: 44100 Hz

    // Create time-based values
    Producer<PackedCollection> quarterSecond = _250ms();
    Producer<PackedCollection> bpm128Beat = bpm(128).l(1);  // One beat at 128 BPM
}
```

### Anti-Aliasing

`SamplingFeatures.polyBlep(t, dt)` applies PolyBLEP (Polynomial Band-Limited Step)
correction at waveform discontinuities, used by `SquareWaveCell` and `SawtoothWaveCell`
to reduce aliasing without a separate oversampling pass.

### WaveData

The primary container for audio samples:

```java
// Load from file
WaveData data = WaveData.load(new File("audio.wav"));

// Access properties
int sampleRate = data.getSampleRate();
int channels = data.getChannelCount();
double duration = data.getDuration();

// Get sample data
PackedCollection samples = data.getCollection();

// Mix down to one channel at a model's rate, low-passed first when the rate is lower
WaveData mono = data.mono(16000);

// The same, converting only as much of the beginning as the first 480000 frames need
WaveData clip = data.mono(16000, 480000);

// Perform FFT analysis (1024 bins)
PackedCollection spectrum = data.getFrequencyDomain(position);

// Save to file
data.save(new File("output.wav"));
```

### Audio Filters

Filters implement `TemporalFactor<PackedCollection>`:

```java
// High-pass filter: cutoff=500Hz, resonance=0.1
AudioPassFilter highPass = new AudioPassFilter(
    sampleRate,
    c(500),           // Cutoff frequency producer
    scalar(0.1),      // Resonance producer
    true              // true=high-pass, false=low-pass
);

// Delay network for reverb
DelayNetwork reverb = new DelayNetwork(sampleRate, true);
reverb.setDecay(0.5);
reverb.setWet(0.3);
```

### Musical Tuning

The tone package provides music theory primitives:

```java
// Standard 12-TET tuning (A4 = 440Hz)
KeyboardTuning tuning = new DefaultKeyboardTuning();
double freq = tuning.getFrequency(WesternChromatic.A4);  // 440.0

// Create scales
Scale<WesternChromatic> cMajor = WesternScales.major(WesternChromatic.C4, 1);
Scale<WesternChromatic> aMinor = WesternScales.minor(WesternChromatic.A3, 1);

// Iterate scale notes
cMajor.forEach(note -> {
    double noteFreq = tuning.getFrequency(note);
    // Process note...
});
```

A musical key is represented generally as a `MusicalKey`: a `PitchSystem`, a
tonic **pitch class** within one period of that system (octave-free), and a
`ScaleShape` (its mode, an interval pattern). Frequency is never stored on the
key — the tonic resolves to a `KeyPosition` through the system and the system's
`KeyboardTuning` turns that into a frequency:

```java
// C major under the Western chromatic system (pitch class 0 = C)
MusicalKey key = new MusicalKey(WesternChromaticSystem.INSTANCE, 0,
        WesternScales.majorShape(), 0.9);
KeyPosition<?> tonic = key.tonicKeyPosition(4);        // C4
Scale<?> scale = key.scale(4);                         // C major, one octave

// Display name is a separate, pluggable layer — never stored on the key
String name = WesternChromaticSystem.INSTANCE.defaultNaming().name(key);  // "C major"
```

### Adding a pitch system or a naming convention

The key model is deliberately not Western-only. Identity (which pitch class,
which scale shape) is kept separate from realisation (what frequency) and from
display (what name), so each extends independently:

- **A new pitch system** — a microtonal, just-intonation, or non-12-tone scale
  MIDI cannot express — is a new `KeyPosition` implementation, a new
  `KeyboardTuning`, and a `PitchSystem` that ties them together, registered with
  `PitchSystem.register(...)` under a new `Audio.PitchSystem` proto number. The
  `MusicalKey` record, the proto, the persistence, and the display layer are all
  unchanged. Persistence stores only the system's proto number; it never bakes in
  a 12-tone assumption.
- **A new naming convention** — flats instead of sharps, or a non-letter system
  such as solfège — is a new `KeyNaming`, chosen at the display boundary and
  never stored. Enharmonic spelling (C♯ versus D♭) is a naming choice, not part
  of a key's identity.

### CellList Fluent API

The `CellFeatures` interface provides a fluent API for building audio processing chains:

```java
// Method reference guide:
// w()  - Create wave cell from file
// d()  - Add delay
// f()  - Add filter
// m()  - Apply mixer/scalar
// gr() - Create grid (parallel processing)
// o()  - Set output destination
// sec() - Get runner for N seconds

CellList chain = silence()                           // Start with silence
    .and(w(0, "drums.wav"))                          // Add drum track
    .and(w(0, c(bpm(120).l(0.5)), "hihat.wav"))     // Add hi-hat with timing
    .f(i -> lp(c(2000), scalar(0.2)))               // Low-pass at 2kHz
    .d(i -> _100ms())                                // 100ms delay
    .m(i -> new ScaleFactor(0.8))                   // 80% volume
    .o(i -> new File("mix.wav"));                   // Output file

chain.sec(30).get().run();  // Render 30 seconds
```

## Example Usage

### Basic Sine Wave Generation

```java
public class SineWaveExample implements CellFeatures {
    public void generateTone() {
        // Create a 440Hz sine wave
        SineWaveCell cell = new SineWaveCell();
        cell.setFrequency(c(440.0));
        cell.setAmplitude(c(0.5));

        // Collect output
        PackedCollection output = new PackedCollection(44100);
        cell.setReceptor(protein -> a(1, p(output), protein));

        // Generate 1 second
        OperationList ops = new OperationList();
        ops.add(cell.setup());
        ops.add(sec(cell, 1.0));
        ops.get().run();

        // Save to file
        new WaveData(output, 44100).save(new File("tone.wav"));
    }
}
```

### Loading and Filtering Audio

```java
public class FilterExample implements CellFeatures {
    public void processAudio() {
        // Load source audio
        WaveData source = WaveData.load(new File("input.wav"));

        // Create processing chain
        CellList cells = w(0, "input.wav")
            .f(i -> hp(c(200), scalar(0.1)))      // Remove frequencies below 200Hz
            .f(i -> lp(c(8000), scalar(0.1)))     // Remove frequencies above 8kHz
            .d(i -> _50ms())                       // Add subtle delay
            .o(i -> new File("filtered.wav"));

        // Process entire file
        cells.sec(source.getDuration()).get().run();
    }
}
```

### Creating a Simple Synthesizer

```java
public class SynthExample implements CellFeatures {
    public void playSynth() {
        KeyboardTuning tuning = new DefaultKeyboardTuning();
        Scale<WesternChromatic> scale = WesternScales.major(WesternChromatic.C4, 1);

        // Play each note in the scale
        scale.forEach(note -> {
            double freq = tuning.getFrequency(note);

            SineWaveCell osc = new SineWaveCell();
            osc.setFrequency(c(freq));

            // Add envelope (attack-decay-sustain-release)
            // ... envelope processing
        });
    }
}
```

## Configuration

### Sample Rate

The default sample rate is 44100 Hz, defined in `OutputLine.sampleRate`. This can be overridden per-context using `SamplingFeatures`.

### FFT Analysis

WaveData uses 1024-bin FFT for frequency analysis, defined in `WaveData.FFT_BINS`.

### Note Caching

`NoteAudioProvider` uses `CacheManager` with a default limit of 200 cached note computations.

## Testing

Run the audio module tests via the MCP test runner:

```
mcp__ar-test-runner__start_test_run module:"engine/audio" test_classes:["<TestClass>"]
```

Test audio files should be placed in `engine/audio/Library/` for integration tests.

### Test Data Utilities

Use `TestAudioData` for generating synthetic test audio:

```java
// Generate test signals
PackedCollection sine = TestAudioData.sineWave(440.0, 0.5, 44100);
PackedCollection noise = TestAudioData.whiteNoise(1.0, 44100);
PackedCollection impulse = TestAudioData.impulse(1000);
PackedCollection silence = TestAudioData.silence(44100);

// Measure signal properties
double rms = TestAudioData.rms(signal);
double peak = TestAudioData.peak(signal);
boolean isSilent = TestAudioData.isSilent(signal, 0.001);
```

## CellList Tick Ordering (CRITICAL)

Understanding tick ordering is essential for building correct audio pipelines. CellList uses a hierarchical parent-child model that determines execution order.

### Tick Order Determination

When `tick()` is called, temporals are collected and executed in this order:

1. **Parents' temporals** - Collected recursively, depth-first
2. **This list's cells** - Cells that implement `Temporal`
3. **Requirements** - Added via `addRequirement(Temporal)`

```
CellList Hierarchy:

    Parent CellList(s)  --  tick FIRST
          |
    Current CellList    --  tick SECOND
          |
    Requirements        --  tick LAST
```

### Controlling Tick Order

**To make A tick before B**: Make A's CellList a parent of B's CellList

```java
// CORRECT: Use parent hierarchy
CellList renderList = new CellList();
renderList.add(renderCell);  // Ticks first

CellList outputList = new CellList(renderList);  // renderList is parent
outputList.add(outputCell);  // Ticks after renderCell
```

**To make A tick after B**: Add A via `addRequirement()` to B's CellList

```java
CellList main = w(0, "input.wav").m(i -> scale(0.8));
main.addRequirement(postProcessor);  // Ticks after all cells
```

### Fluent API and Parents

Each fluent method creates a new CellList with the current list as parent:

```java
CellList pipeline = w(0, "input.wav")   // Creates base CellList
    .d(i -> _250ms())                    // Creates child with delay
    .f(i -> hp(c(500), scalar(0.1)))    // Creates child with filter
    .m(i -> scale(0.8));                 // Creates child with scale
```

This automatically creates the parent chain, ensuring tick order:
wave cell -> delay cell -> filter cell -> scale cell

## Real-Time Audio Streaming

CellList integrates with `BufferedOutputScheduler` for real-time audio output.

### Basic Real-Time Playback

```java
// Create processing pipeline
CellList pipeline = w(0, "music.wav")
    .f(i -> hp(c(80), scalar(0.1)))
    .m(i -> scale(0.8));

// Create scheduler for real-time output
BufferedOutputScheduler scheduler = pipeline.buffer("/dev/shm/audio");
scheduler.start();

// Play for 60 seconds
Thread.sleep(60000);

// Cleanup
scheduler.stop();
pipeline.destroy();
```

### BufferedOutputScheduler Features

- **Adaptive timing**: Automatically adjusts sleep durations to maintain real-time
- **Buffer safety**: Divides buffer into groups and pauses to prevent overruns
- **Degraded mode**: Detects when processing can't keep up and continues without pause
- **Suspend/Resume**: User-initiated pause/resume for playback control

### Monitoring Performance

```java
BufferedOutputScheduler.enableVerbose = true;  // Enable logging

scheduler.start();

// Monitor in separate thread
while (!stopped) {
    System.out.println("Gap: " + scheduler.getRenderingGap() + "ms");
    System.out.println("Buffer: " + scheduler.getBufferGapPercent() + "%");
    System.out.println("Degraded: " + scheduler.isDegradedMode());
    Thread.sleep(1000);
}
```

## AudioLibrary System

The `AudioLibrary` class provides centralized management for audio sample collections with asynchronous loading, analysis, and similarity computation.

### Key-Identifier Architecture

**CRITICAL**: The library uses a two-level identification scheme:

| Concept | Method | Returns | Purpose |
|---------|--------|---------|---------|
| **Key** | `WaveDataProvider.getKey()` | File path | Display, file access |
| **Identifier** | `WaveDataProvider.getIdentifier()` | MD5 hash | Content deduplication, storage |

**Why two identifiers?**
- Same audio content = same identifier, even at different file paths
- Protobuf persistence stores only identifiers (content-based)
- File paths are resolved at runtime via `library.find(identifier)`

### Resolving Identifiers to File Paths

When loading from protobuf, you need BOTH the data AND a file tree:

```java
// 1. Create library with file tree (directory of audio files)
AudioLibrary library = new AudioLibrary(new File("/path/to/samples"), 44100);

// 2. Load pre-computed data from protobuf
AudioLibraryPersistence.loadLibrary(library, "/path/to/library");

// 3. Resolve identifier to file path
library.allDetails().forEach(details -> {
    String identifier = details.getIdentifier();  // MD5 hash

    WaveDataProvider provider = library.find(identifier);
    if (provider != null) {
        String filePath = provider.getKey();  // Actual file path!
        System.out.println("File: " + filePath);
    }

    // Or, ask the library for the file backing the identifier directly.
    // fileFor(...) returns a nullable File: null when the identifier is blank,
    // unknown, or names a file that is no longer present.
    File file = library.fileFor(identifier);
    if (file != null) {
        System.out.println("Backing file: " + file.getAbsolutePath());
    }
});
```

### Finding Duplicate Files

The content index records every path the library found for each identifier, so the
library can report which files hold the same content:

```java
library.indexFiles();   // or refresh(); the groups are complete only after one of them

for (ContentGroup group : library.getContentGroups().duplicateGroups()) {
    System.out.println(group.identifier() + ": " + group.files());
}

// Every existing file recorded for one identifier
List<File> copies = library.getContentGroups().filesFor(identifier);
```

The query only reads: it never hashes a file and never deletes, moves or renames
anything. Before the first `indexFiles()`/`refresh()` it reports no groups. Members
are checked to exist when the groups are read, so a deleted copy disappears from its
group (and a group with one copy left is no longer reported) without a rebuild.

Groups contain byte-identical files only. Re-encoded, trimmed, normalised or
metadata-edited copies hash differently and are not reported; near-duplicate detection
is out of scope. More precisely, a group is the files that held the same bytes *when
they were hashed*: the identifier of a path is cached for the life of the process, so a
file overwritten in place stays in its old group until the process restarts. Paths are
recorded in canonical form, so a symbolic link and its target count as one path; two
hard links to one file are two paths and do form a group.

### Internal Data Structures

- `identifiers` map: key (file path) -> identifier (MD5 hash)
- `records` (`LibraryRecords`): the stored `WaveDetails` (the backing store, or a bounded `DetailsCache` keyed by identifier), the persistence index, and every write to them
- `completeIdentifiers`: a `CompleteIdentifierSet` (an `AbstractSet<String>`) that is the authoritative record of which identifiers have complete data for the current embedding model; it is thread-safe so the analysis worker can add entries while callers scan it
- `files` (`LibraryFiles`): the file tree the library is rooted in together with its `ContentIndex` (identifier → every recorded path for that content), populated by `indexFiles()`, the tree walk `refresh()` makes through `LibraryFiles.rescan` and `indexFile(File)`. The first existing path is what a lookup resolves to; the rest back the duplicate-group query. A generation counter, advanced only when what an identifier resolves to changes, lets derivations notice when the library has moved on
- `jobs` (`WaveDetailsJobQueue`): the single background worker that runs analysis jobs highest priority first, with the job counts behind `getProgress()`

For detailed documentation, see [Audio Library Documentation](docs/AUDIO_LIBRARY.md).


## Time-Stretch and Pitch-Shift

`TimeStretchFeatures` provides two general audio primitives that run in both the preview and
render paths, operating on `WaveData` and returning new `WaveData` at the same sample rate:

- **`timeStretch(source, ratio)`** changes duration (and so tempo) by `ratio` without changing
  pitch. `ratio = 2.0` doubles the length (half tempo); `0.5` halves it.
- **`pitchShift(source, semitones)`** changes pitch by a number of semitones (fractional allowed)
  without changing duration. Pitch-shift is implemented as a time-stretch by `2^(semitones/12)`
  followed by a resample back to the original length, so it reuses the stretch core and a
  band-limited resampler (`BandLimitedResampler` in the time module).

Both are built on the domain-agnostic phase-vocoder core in the time module
([`ResynthesisFeatures`](../../compute/time/README.md)): each channel is analysed with an STFT,
re-phased by `phaseVocoder` for the target hop ratio (propagating the instantaneous-frequency
phase so pitch is preserved), and resynthesised by a COLA-normalised inverse STFT (`istft`). Each
channel runs through a `StreamingPhaseVocoder`, which performs that pipeline block by block (32
frames at a time) with the phase and the overlap-add tail carried on the device, so a clip of any
length uses the same compiled kernels and a fixed amount of device memory. The
STFT frame size and overlap default to 2048 and 4x and are overridable. The synthesis hop
(`ratio × fftSize / overlap`) must be at most half the frame size, so every output sample is covered
by at least two synthesis windows; explicit settings that break this are rejected, and the default
overload doubles the overlap as needed for large ratios (8x at a ratio of 4). Pitch-shift returns
exactly the source's frame count: the frame-quantised intermediate stretch is resampled and then
cropped or zero-extended to the source length.

### Quality on tonal vs percussive material

The method is a phase vocoder with a transient-aware hop reset. On **tonal** material it preserves
frequency closely: a stretched sine holds its pitch to within a few cents across ratios from 0.25x
to 4x, and a pitch-shifted sine lands within ~30 cents of `440 · 2^(s/12)` over ±24 semitones (see
`TimeStretchFeaturesTest`). On **percussive** material a spectral-flux onset detector resets the
synthesis phase at each onset, so transients stay temporally resolvable and their energy stays
concentrated near each onset: a stretched click train keeps its impulse count, scales their spacing
by the ratio, and keeps most of its energy within one window of each onset rather than smeared
across the gap. The onset detector is local (it compares a frame with the lowest flux and power of
the four frames before it) and conservative, so steady tonal material is not disturbed by spurious
resets. Measured against the level before the onset, it keeps resetting while the analysis window
fills with a new sound, so the phases carried forward describe the whole sound rather than a window
it only partly fills. A steady unit sine keeps its RMS within 0.2% of `1/sqrt(2)` at ratios from
1.5 to 4. Identity phase locking keeps the bins around each spectral peak coherent, which reduces
tonal "phasiness": the fitted signal-to-residual ratio of a sum of separated sinusoids rises from
33-41 dB to 68-76 dB at ratios 1.25 to 1.75, and that of partials 3.7 bins apart by 3-4 dB (see
`PhaseVocoderQualityTest` in `engine/utils`).

### Performance

Stretching is block-wise. Each block of 32 frames runs three computations, one per buffer that
outlives the block: the phase scan (with the STFT in polar form and the onset segments inside it),
the phase-locked overlap-add into the carried accumulator, and the normalisation of the completed
samples, with the scans quadratic only in the block size. The computations depend only on the frame
size and hop pair, so every block of every clip runs the same compiled kernels, and the cost per second of audio and the device memory the
vocoder holds do not depend on the clip's length. `TimeStretchPerformanceTest` measures a warm run
of a one-second mono 1.5x stretch and saves an operation profile for `ar-profile-analyzer`. It
asserts only a generous floor that catches a gross regression such as per-frame recompilation.
With long tests enabled it also stretches tones of 1 s to 3 minutes and asserts that the warm cost
per second of the longest stays within twice that of the shortest. On a CPU (double precision) it
measured:

| Clip | Warm time | Per second of audio | Peak device memory |
|------|-----------|---------------------|--------------------|
| 1 s  | 91 ms     | 91 ms               | 18 MiB             |
| 5 s  | 380 ms    | 76 ms               | 5 MiB              |
| 20 s | 1.3 s     | 63 ms               | 43 MiB             |
| 60 s | 3.8 s     | 64 ms               | 69 MiB             |
| 180 s | 11.2 s   | 62 ms               | 118 MiB            |

The memory that grows with length is the result itself (about 95 MiB for three minutes stretched
by 1.5); the vocoder's own buffers are fixed. The best warm one-second stretch ran at 15 times
real time. The whole-signal scan this replaced cost 962 ms per
second at 1 s and 699 ms at 5 s, holding 811 MiB, and ran out of memory at 20 s. The table predates
identity phase locking, which adds a fourth stage to each block: with it the warm one-second stretch
measured 137 ms (7.3 times real time) on the same machine.

### Aliasing of pitch-shift

The resample step of pitch-shift is band-limited (`BandLimitedResampler` in the time module): each
output sample is a Blackman-windowed sinc of 32 zero crossings either side, its cutoff at 0.9 of the
lower of the two Nyquist frequencies, evaluated on the device in fixed blocks of 512 output samples
so one compiled kernel serves every clip length. `PitchShiftAliasingTest` measures it against the
linear interpolation of `WaveData.resample` that pitch-shift used before. Reading at two thirds of
the rate, an 18 kHz tone and 16-20 kHz noise (all above the new 14.7 kHz Nyquist frequency) are left
at -105 and -101 dB instead of -2.7 dB. A 15 kHz tone shifted up seven semitones leaves its folded
image at 21.6 kHz at -106 dB instead of -30 dB, and the whole clip at -55 dB instead of -3 dB. An
in-band tone at 1 or 5 kHz is reproduced with 119-135 dB SNR instead of 27-55 dB, and no worse next
to the block boundaries.
## See Also

- [Audio Library Documentation](docs/AUDIO_LIBRARY.md) - Detailed AudioLibrary system docs
- [Key and Tempo Estimation](docs/KEY_TEMPO_ESTIMATION.md) - KeyEstimator/TempoEstimator method and limits
- [Compose Module](../../studio/compose/README.md) - Protobuf persistence, PrototypeDiscovery
- [Graph Module](../../domain/graph/README.md) - Cell and temporal abstractions
- [Time Module](../../compute/time/README.md) - Temporal processing
- [Collect Module](../../base/collect/README.md) - PackedCollection operations
- [Hardware Module](../../base/hardware/README.md) - GPU acceleration
- [Internal Docs: CellList Architecture](../../docs/internals/celllist-architecture.md) - Detailed architecture
- [Internal Docs: CellList Tick Ordering](../../docs/internals/celllist-tick-ordering.md) - Tick order details
- [Internal Docs: CellList Fluent API](../../docs/internals/celllist-fluent-api.md) - Fluent API reference
- [Internal Docs: CellList Real-Time Streaming](../../docs/internals/celllist-realtime-streaming.md) - Streaming details
