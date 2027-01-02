# Almost Realism Compose Module (ar-compose)

## Overview

The **ar-compose** module provides high-level audio scene composition, arrangement, and generation capabilities for the Almost Realism framework. It serves as the primary orchestrator for combining musical patterns, effects processing, mixdown operations, and real-time audio generation.

This module sits at the top of the audio processing hierarchy, integrating:
- Pattern-based music arrangement (via ar-music)
- Cell-based audio processing (via ar-audio)
- Machine learning audio generation (via ar-ml)
- Genetic algorithm optimization (via ar-heredity)

## Architecture

### Module Dependencies

```
ar-compose
    |
    +-- ar-music (patterns, notes, envelopes)
    |
    +-- ar-audio (cells, lines, buffers)
    |
    +-- ar-graph (Cell, Receptor, Layer)
    |
    +-- ar-time (Temporal, TemporalRunner)
    |
    +-- ar-ml (autoencoders, generators)
    |
    +-- ar-heredity (genetic algorithms)
```

### Core Classes

| Class | Package | Responsibility |
|-------|---------|----------------|
| `AudioScene` | `org.almostrealism.studio` | Central orchestrator for audio scenes |
| `MixdownManager` | `org.almostrealism.studio.arrange` | Effects routing, delays, reverb, per-channel stereo pan (`setPan(channel, value)` in `[-1, 1]`, read live by the PDSL mixdown and saved in the scene settings) |
| `AutomationManager` | `org.almostrealism.studio.arrange` | Parameter automation over time |
| `GlobalTimeManager` | `org.almostrealism.studio.arrange` | Time tracking and reset points |
| `EfxManager` | `org.almostrealism.studio.arrange` | Per-channel effects management |
| `RiseManager` | `org.almostrealism.studio.arrange` | Rise/swell effect processing |
| `SceneSectionManager` | `org.almostrealism.studio.arrange` | Musical section organization |
| `AudioComposer` | `org.almostrealism.studio.ml` | Latent-space blending of autoencoded audio sources |
| `SampleCaptions` | `org.almostrealism.studio.ml` | Prose captions of a sample library, written by a Qwen3-Omni captioner |
| `AudioLibraryPersistence` | `org.almostrealism.studio.persistence` | Save/load library to Protocol Buffer |
| `PatternElementPersistence` | `org.almostrealism.studio.persistence` | Lossless protobuf codec for `PatternLayer` / `PatternElement` / `PatternNote` |
| `LibraryDestination` | `org.almostrealism.studio.persistence` | Batched protobuf file management |
| `AudioLayerGroupLibrary` | `org.almostrealism.studio.persistence` | Persist `AudioLayerGroup`s as first-class library entries |
| `AudioLayerPitch` | `org.almostrealism.studio.persistence` | Single accessor for the captured pitch of an `AudioLayer` |
| `PrototypeDiscovery` | `org.almostrealism.studio.discovery` | Find representative samples via graph algorithms |

## AudioScene: The Central Orchestrator

`AudioScene` is the main entry point for constructing and rendering audio compositions. It manages:

1. **Tempo and Timing**: BPM, measure duration, sample rate
2. **Pattern System**: Via `PatternSystemManager` (from ar-music)
3. **Effects Chain**: Via `MixdownManager`, `EfxManager`
4. **Automation**: Via `AutomationManager`
5. **Section Structure**: Via `SceneSectionManager`

### Execution Flow

```
AudioScene.runnerRealTime(output, bufferSize)
    |
    +-- [1] setup phase (OperationList)
    |       +-- AutomationManager.setup()
    |       +-- RiseManager.setup()
    |       +-- MixdownManager.setup()
    |       +-- GlobalTimeManager.setup()
    |
    +-- [2] getPatternCells()
    |       +-- getPatternChannel() for each channel
    |           +-- PatternSystemManager.sum()  <-- INCREMENTAL PER BUFFER
    |           +-- ChannelSection.process()
    |       +-- MixdownManager.cells()  <-- Creates CellList
    |
    +-- [3] addRequirement(time::tick)
```

### The Setup vs Tick Distinction

A critical architectural concept is the separation between **setup** and **tick** phases:

- **Setup Phase**: Runs once before audio processing begins
  - Pattern render-stream initialization
  - Buffer initialization
  - Effects chain compilation

- **Tick Phase**: Runs repeatedly for each audio buffer
  - Render-ahead pattern generation at the arrangement position derived from `GlobalTimeManager.positionForFrame()`
  - PDSL effects and mixdown processing
  - Whole-buffer master and stem output pushes
  - Timeline advancement and reset handling

The PDSL real-time path renders patterns ahead one buffer at a time rather than materializing the entire arrangement during setup. Pattern position follows the arrangement reset schedule, and `capture(slot)` stages expose dry-channel, effects, and reverb buffers for stem delivery without changing the signal path.

## MixdownManager: Effects and Routing

`MixdownManager` creates the final audio processing chain that combines:

1. **Main Channel Processing**
   - Volume adjustment
   - High-pass filters (optional)

2. **Effects Processing**
   - Delay networks (configurable layers)
   - Transmission routing
   - Reverb (via `DelayNetwork`)

3. **Output Routing**
   - Master output
   - Measure outputs for monitoring
   - Stem outputs for multitrack

### Key Methods

```java
// Create the complete audio processing chain
CellList cells(CellList sources, CellList wetSources, CellList riser,
               MultiChannelAudioOutput output,
               ChannelInfo.StereoChannel audioChannel,
               IntUnaryOperator channelIndex)
```

## Arrangement Package

The `org.almostrealism.studio.arrange` package contains:

### GlobalTimeManager
Manages global playback position with support for:
- Reset points (breaks in the timeline)
- Measure-to-frame conversion
- Time tracking via `TimeCell`
- Pure absolute-frame-to-arrangement-position mapping via `positionForFrame()`, used by render-ahead producers to follow the same reset schedule as playback

### AutomationManager
Provides parameter automation with:
- Periodic modulation (short-term oscillation)
- Overall modulation (long-term evolution)
- Aggregated value computation

### SceneSectionManager
Organizes the musical structure:
- Section definitions (position, length in measures)
- Per-channel section assignment
- Wet/dry channel designation

### EfxManager
Per-channel effects including:
- Filter envelopes
- Compression
- Section-based processing

## Health and Optimization Package

The `org.almostrealism.studio.health` package provides audio quality metrics:

### StableDurationHealthComputation
Evaluates audio quality by measuring how long playback can continue before:
- Clipping occurs (signal exceeds max)
- Silence occurs (signal drops too low)

This is used for genetic algorithm fitness evaluation.

### Key Usage Pattern

```java
StableDurationHealthComputation health = new StableDurationHealthComputation(6);
int batchSize = health.getBatchSize();

// The realtime runner must be configured so each tick advances exactly batchSize frames
TemporalCellular target = audioScene.runnerRealTime(output, channels, batchSize);
health.setTarget(target);

// setTarget compiles target.setup() / target.tick() into runnables; computeHealth()
// runs setup() once and then tick() per batch until the duration or a clipping/silence
// condition is reached.
AudioHealthScore score = health.computeHealth();
```

## Generation Package

The `org.almostrealism.studio.generative` package provides:

### GenerationManager
Coordinates audio generation from various sources:
- Pattern-based generation
- ML model generation
- Hybrid approaches

### GenerationResourceManager
Manages generation resources including:
- Model weights
- Audio samples
- Cached computations

## ML Audio Package

The `org.almostrealism.studio.ml` package provides:

### AudioComposer
Generates audio using autoencoder-based latent space interpolation:
- Encodes audio features
- Interpolates in latent space
- Decodes to audio output

Each source carries a length-`dim` merge weight vector. `addSource(features)`
samples it from a Gaussian (L2-normalized when `normalizeWeights` is set);
`addSource(features, weights)` and `setWeights(index, weights)` supply it
explicitly, used verbatim (any shape with `dim` elements is accepted and
flattened; other lengths throw `IllegalArgumentException`). `getSource(index)`
and `getSourceCount()` expose the per-source `ComposableAudioFeatures`.

### ComposableAudioFeatures
Enables weighted feature composition for audio generation. Its weights are
either a per-cell `(T, B, L)` tensor or a single length-`L` vector broadcast to
every feature cell. `getResultant(value)` scales the features by the dot product
of each weight vector with `value`, clamped to be non-negative, and multiplied by
the source's blend contribution (`setContribution(double)`, default `1.0`).
Explicit weights plus contributions make the composed latent a deterministic
function of the sources.

By default the composed latent is the weighted sum of the scaled sources;
`AudioComposer.setNormalizedBlend(true)` makes it a weighted mean instead: each
source's share is a softmax of its score (`getScore`, the unclamped dot product)
over the blend temperature (`setBlendTemperature`, default `1.0`), multiplied by
its contribution, so a random position mixes every source in proportions that
vary continuously with the position. A contribution of zero or below excludes a
source; if every source is excluded the latent is their plain mean. See
[Latent Audio Composition](../../docs/internals/latent-audio-composition.md) for a
worked example of both modes and of decoding the composed latent.

### SampleCaptions

`SampleCaptions` keeps prose descriptions of a sample library in a JSON file that maps each
sample's path, relative to the library's root, to the caption a `Qwen3OmniCaptioner` (in
`ar-ml`) wrote for it. `captionLibrary` captions every audio file of a format `WaveData.load` reads (WAV, AIFF,
FLAC or MP3; see `AudioFileType`) that the file does not yet describe,
saving after each one, so a long run can be stopped and resumed. Each sample is mixed down to
mono at 16 kHz with `WaveData.mono(int, int)`, which low-passes before lowering the rate, and only
its first 30 seconds (by default) are converted and described, however long the file is. It runs from the command line:

```bash
java -DAR_HARDWARE_MEMORY_SCALE=10 -cp ... org.almostrealism.studio.ml.SampleCaptions \
    /path/to/Qwen3-Omni-30B-A3B-Captioner ~/Music/Samples captions.json --count 100
```

### SampleQuestion

`SampleQuestion` asks a `Qwen3OmniCaptioner` a text question about one or two audio files, which
it hears in order in the same user message, each mixed down and resampled as `SampleCaptions`
does and limited to the first `--seconds` seconds (30 by default), whether it is asked about alone
or beside another:

```bash
java -DAR_HARDWARE_MEMORY_SCALE=10 -cp ... org.almostrealism.studio.ml.SampleQuestion \
    /path/to/Qwen3-Omni-30B-A3B-Captioner "Which of the two is brighter?" a.wav b.wav
```

## Persistence Package

The `org.almostrealism.studio.persistence` package handles audio library storage.

### Key-Identifier Architecture

**CRITICAL**: Protobuf stores only the **identifier** (MD5 hash), NOT file paths.

To resolve an identifier to a file path, you need BOTH:
1. The protobuf data (contains identifiers and features)
2. A file tree (directory of audio files)

```java
// Create library with file tree
AudioLibrary library = new AudioLibrary(new File("/path/to/samples"), 44100);

// Load protobuf data
AudioLibraryPersistence.loadLibrary(library, "/path/to/library");

// Resolve identifier to file path
WaveDataProvider provider = library.find(identifier);
String filePath = provider.getKey();  // Actual file path!

// Or, ask the library for the file backing the identifier directly:
File file = library.fileFor(identifier);
```

### Why This Matters

| What You Have | Method | Returns |
|---------------|--------|---------|
| WaveDetails from protobuf | `details.getIdentifier()` | MD5 hash (e.g., `a1b2c3d4...`) |
| WaveDataProvider from library | `provider.getKey()` | File path (e.g., `/samples/kick.wav`) |
| Library file resolution | `library.fileFor(identifier)` | Backing `File` (or `null`), addressed by content |

**To convert identifier → file path**: `library.find(identifier).getKey()` — or,
when only the file is needed, `library.fileFor(identifier)`. The library searches
the file tree by content identifier, not by filename, so a sample can be renamed
for display without anything that references it having to know the name.

## Discovery Package

The `org.almostrealism.studio.discovery` package provides sample discovery tools.

### PrototypeDiscovery

Console app for finding representative samples using graph algorithms.

```bash
java --enable-native-access=ALL-UNNAMED -cp ... org.almostrealism.studio.discovery.PrototypeDiscovery \
  --data ~/.almostrealism/library --clusters 5
```

**Note**: To display file paths (not just identifiers), PrototypeDiscovery needs access to the original audio files directory. Use `AudioLibrary.find(identifier).getKey()` when you specifically need the provider's path string. `AudioLibrary.fileFor(identifier)` is a related convenience that returns the backing `File` directly (or `null` when the identifier is blank, unknown, or names a file that is no longer present) &mdash; pick whichever result type matches what your code does with the path next.

## Usage Examples

### Basic AudioScene Setup

```java
// Create an audio scene at 120 BPM, 44100 Hz
AudioScene<?> scene = new AudioScene<>(120.0, 6, 3, 44100);

// Load settings and patterns
scene.loadSettings(new File("scene.json"));
scene.loadPatterns("patterns.json");

// Set the audio library
scene.setLibraryRoot(new FileWaveDataProviderNode(new File("samples/")));
```

### Rendering Audio

```java
// Build the realtime runner. One tick advances exactly bufferSize frames.
int bufferSize = AudioScene.DEFAULT_REALTIME_BUFFER_SIZE;
TemporalCellular runner = scene.runnerRealTime(output, bufferSize);

runner.setup().get().run();
Runnable tick = runner.tick().get();
for (int i = 0; i < bufferCount; i++) {
    tick.run();
}
```

## Configuration

### Key Static Flags

```java
// MixdownManager
MixdownManager.enableMixdown = false;      // Enable mixdown processing
MixdownManager.enableReverb = true;        // Enable reverb effect
MixdownManager.enableTransmission = true;  // Enable delay transmission
```

## AudioScene and Runner Lifecycle

The `AudioScene` class is the central orchestration class for audio generation, managing patterns, effects, timing, and the audio cell pipeline.

### AudioScene.runnerRealTime() Method

The `runnerRealTime()` method creates a `TemporalCellular` whose `tick()` runnable advances the pipeline by exactly `bufferSize` frames per call. Pattern audio is rendered incrementally per buffer.

```java
import org.almostrealism.studio.AudioScene;
import org.almostrealism.heredity.TemporalCellular;

AudioScene<?> scene = new AudioScene<>(120.0, 6, 3, 44100);
scene.loadSettings(settingsFile);

int bufferSize = AudioScene.DEFAULT_REALTIME_BUFFER_SIZE;
TemporalCellular runner = scene.runnerRealTime(audioOutput, bufferSize);

// Setup: initializes patterns, effects, timing - runs ONCE
runner.setup().get().run();

// Tick: advances the audio pipeline by `bufferSize` frames
Runnable tick = runner.tick().get();
int bufferCount = (totalFrames + bufferSize - 1) / bufferSize;
for (int i = 0; i < bufferCount; i++) {
    tick.run();
}

// Reset: resets the temporal state for another run
runner.reset();
```

### Runner with Specific Channels

```java
// Run only specific channels (e.g., drums and bass)
List<Integer> channels = List.of(0, 1);
TemporalCellular runner = scene.runnerRealTime(audioOutput, channels, bufferSize);
```

### Live Control: RealtimeRunner and RealtimeRunnerOptions

`TemporalCellular.reset()` rewinds every cursor and clears mixdown state (reverb
tails, effects feedback), so it cannot move playback during a performance. Passing
`RealtimeRunnerOptions` returns a `RealtimeRunner`, which adds the operations a live
consumer drives between its own ticks:

```java
RealtimeRunnerOptions options = new RealtimeRunnerOptions()
        .startFrame(0)
        .loopFrames(loopLengthInFrames)   // may be fractional; non-positive = no wrap
        .renderAheadSlots(4);             // per-runner override; non-positive = global default
RealtimeRunner runner = scene.runnerRealTime(audioOutput, channels, bufferSize, options);

// Move the render position without resetting mixdown state (tails carry across)
runner.retarget(newStartFrame);

// Or change state the render-ahead producer reads (e.g. assign a genome) while it is stopped
runner.retarget(newStartFrame, () -> scene.assignGenome(genome));

// Non-blocking probes: will the next tick wait on a render?
boolean ready = runner.slotReady();
```

With options, the render position is mapped through a `RealtimePositionWindow`
(`(startFrame + cursorFrame) mod loopFrames`) and the automation clock follows it, so
automation wraps with the loop. `retarget` and `tick` must be called from the single
ticking thread. The render-ahead depth applies only to the PDSL mixdown path; the
CellList path renders inline and reports a depth of `1`. Building a runner retires any
earlier runner's render stream on the same scene, so two live runners need two scenes.

### Runner Lifecycle Flow

```
AudioScene.runnerRealTime(output, bufferSize)
    │
    ├── getCells(output, channels, bufferSize, frameSupplier, waveCellFrame) → Cells
    │       │
    │       ├── AudioScene.setup (OperationList)
    │       │       ├── AutomationManager.setup()
    │       │       ├── RiseManager.setup() (if enabled)
    │       │       ├── MixdownManager.setup()
    │       │       └── GlobalTimeManager.setup()
    │       │
    │       └── PatternCells (CellList)
    │               └── MixdownManager.cells()
    │
    └── Returns TemporalCellular
            │
            ├── setup() → cells.setup()
            │
            ├── tick() → prepareBatch + compiled per-frame loop + advance
            │
            └── reset() → frame=0; cells.reset()
```

### Memory Considerations

Pattern destination buffers (`PatternAudioBuffer`) are sized to `bufferSize` frames
each and are reused across ticks. Destroyed when `AudioScene.destroy()` is called.

## Audio Scene Optimization

The compose module provides evolutionary optimization for audio scenes, breeding and evaluating audio configurations to maximize fitness metrics.

### AudioSceneOptimizer

Evolutionary algorithm optimizer that breeds and evaluates audio scenes to maximize health fitness.

```java
import org.almostrealism.studio.optimize.AudioSceneOptimizer;

// Build optimizer from an AudioScene
AudioSceneOptimizer optimizer = AudioSceneOptimizer.build(scene, cycles);

// Configure feature level (what effects/filters are enabled)
optimizer.setFeatureLevel(2);  // 0=minimal, higher=more features

// Run optimization iterations
for (int gen = 0; gen < generations; gen++) {
    optimizer.iterate();
    System.out.println("Gen " + gen +
        " avg=" + optimizer.getAverageScore() +
        " max=" + optimizer.getMaxScore());
}
```

**Key Methods:**
- `build(scene, cycles)` - Factory to create optimizer with automatic genome breeding
- `setFeatureLevel(level)` - Configure which audio features are enabled
- `iterate()` - Run one generation of evolution

### AudioScenePopulation

Manages a population of audio scene genomes, coordinating evaluation and execution.

```java
import org.almostrealism.studio.optimize.AudioScenePopulation;

// AudioScenePopulation wraps an AudioScene and maintains genome list
AudioScenePopulation population = new AudioScenePopulation(scene);

// Initialize with template genome
population.init(templateGenome, audioOutput, enabledChannels);

// Enable a specific genome for evaluation
population.enableGenome(genomeIndex);

// Generate audio for all genomes
population.generate(
    durationFrames,
    sampleRate,
    () -> outputFilename,
    result -> handleResult(result)
);
```

**Key Methods:**
- `init(genome, output, channels)` - Initialize population with template genome
- `enableGenome(index)` - Activate a genome and reset temporal state
- `generate(frames, rate, nameSupplier, callback)` - Generate audio for all genomes

### StableDurationHealthComputation

Fitness evaluator that measures how long an audio scene plays before clipping or silence.

```java
import org.almostrealism.studio.health.StableDurationHealthComputation;

// Create health computation
StableDurationHealthComputation health = new StableDurationHealthComputation();

// Configure
health.setMaxDuration(30);  // Max 30 seconds before timeout

// Set the target to evaluate
health.setTarget(temporalCellular);

// Compute fitness score
AudioHealthScore score = health.computeHealth();
System.out.println("Stable duration: " + score.getScore());
```

The health computation:
1. Runs the temporal cellular by repeatedly calling `target.tick()` (each call advances `getBatchSize()` frames)
2. Monitors for audio clipping (values > 1.0)
3. Monitors for silence (sustained zero output)
4. Returns a score based on stable playback duration

**Key Methods:**
- `setTarget(temporal)` - Set the temporal entity to evaluate
- `setMaxDuration(seconds)` - Set timeout threshold
- `computeHealth()` - Run evaluation and return `AudioHealthScore`

### Optimization Flow

```
AudioSceneOptimizer
    │
    ├── AudioScenePopulation (genome management)
    │       │
    │       ├── Genome<PackedCollection> (genetic parameters)
    │       │
    │       └── TemporalCellular (audio execution)
    │
    └── StableDurationHealthComputation (fitness evaluation)
            │
            └── target.tick() loop (one call per batch)
                    │
                    └── AudioHealthScore (fitness result)
```

### Integration with PopulationOptimizer

`AudioSceneOptimizer` extends the general `PopulationOptimizer` framework:

```java
// The optimizer integrates with the genetic algorithm framework
optimizer.setHealthListener((signature, score) ->
    log("Genome " + signature + " scored " + score.getScore())
);

// Access best genome
Genome<PackedCollection> best = optimizer.getBestGenome();
```

## Real-Time Audio

`runnerRealTime(output, channels, bufferSize)` is the high-level audio rendering path
(the lower-level `getCells(output, channels, bufferSize, frameSupplier, waveCellFrame)`
builds the same batched cell graph for a caller that drives its own frame position). Each
tick of the returned `TemporalCellular` calls `PatternAudioBuffer.prepareBatch()` to
render the next `bufferSize` frames of pattern audio, then runs the compiled per-frame
effects loop, then advances the global frame position. There is no separate offline
path — health evaluation, optimizer rendering, and tests all drive the same realtime
runner, sized so that one tick equals one batch.

## Testing

Run tests using the MCP test runner:

```
mcp__ar-test-runner__start_test_run
  module: "compose"
  profile: "pipeline"
```

## Related Documentation

- [Detailed Compose Documentation](docs/COMPOSE_MODULE.md)
- [ar-music README](../music/README.md) - Pattern and note management
- [ar-audio README](../../engine/audio/README.md) - Cell infrastructure
- [Audio Library Documentation](../../engine/audio/docs/AUDIO_LIBRARY.md)
- [AR-Optimize Module](../../engine/optimize/README.md) - Generic optimization framework
- [AR-Time Module](../../compute/time/README.md) - Temporal operations
