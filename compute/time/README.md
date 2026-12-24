# AR-Time Module

**Temporal/time-series processing framework with hardware-accelerated signal processing.**

## Overview

The `ar-time` module provides abstractions and accelerated computations for:
- **Temporal synchronization** - coordinating sequential operations with tick-based execution
- **Time-series data management** - storing, interpolating, querying time-indexed values
- **Signal processing** - FFT/IFFT, FIR filtering, frequency-domain operations
- **Time-based iteration** - running operations with timing control and lifecycle management
- **Hardware acceleration** - GPU/OpenCL/Metal execution for all computations

## Core Components

### Temporal Operations

#### Temporal Interface
Functional interface for sequential operations performed as timed steps:

```java
public interface Temporal {
    Supplier<Runnable> tick();
}
```

**Usage:**
```java
Temporal myOperation = () -> () -> System.out.println("Tick!");
Supplier<Runnable> looped = myOperation.iter(10);  // Run 10 times
```

#### TemporalFeatures
Mixin interface providing convenience methods:

```java
public class MyProcessor implements TemporalFeatures {
    public void process() {
        // Frequency
        Frequency freq = bpm(120);  // 120 beats per minute

        // Iteration
        Supplier<Runnable> repeated = loop(() -> doWork(), 100);

        // Signal processing
        FourierTransform fft = fft(512, inputSignal);
        MultiOrderFilter filtered = lowPass(signal, cutoffFreq, sampleRate, 40);
    }
}
```

#### TemporalRunner

Orchestrates setup and execution of temporal operations, managing initialization, iteration, optimization, and resource lifecycle.

**Key Methods:**
- `get()` - Returns a `Runnable` that executes setup + tick (first call compiles, subsequent calls reuse)
- `getContinue()` - Returns a `Runnable` that executes tick only (skips setup)
- `compile()` - Explicitly compiles setup and tick operations (called automatically by `get()`)
- `destroy()` - Releases all resources

**Two-Phase Execution Model:**
1. **Setup Phase** (runs once): Initialize state, allocate memory, compile kernels
2. **Tick Phase** (runs many times): Execute the main operation logic

```java
// Basic usage
TemporalRunner runner = myTemporal.buffer(frames);
runner.get().run();  // First call: setup + tick (compiles operations)
runner.getContinue().run();  // Subsequent calls: tick only (fast!)
runner.getContinue().run();
runner.destroy();  // Release resources
```

**Configuration Flags:**
```java
TemporalRunner.enableFlatten = true;       // Flatten nested OperationLists (default: true)
TemporalRunner.enableOptimization = false; // Apply hardware optimizations (default: false)
TemporalRunner.enableIsolation = false;    // Isolate operations (default: false)
```

**Creating from Temporal:**
```java
// From a Temporal that also implements Setup
Temporal temporal = ...;
TemporalRunner runner = new TemporalRunner(temporal, iterations);

// From explicit suppliers
Supplier<Runnable> setup = () -> () -> initializeState();
Supplier<Runnable> tick = () -> () -> processFrame();
TemporalRunner runner = new TemporalRunner(setup, tick, iterations);

// With optimization enabled
TemporalRunner runner = new TemporalRunner(setup, tick, iterations, true);
```

**`iter > 1` fuses ticks inside one kernel.** When the tick is a `Computation`, `iter > 1` (and
`Temporal.buffer(n)`) builds a hardware `Loop`, which repeats the tick inside a single kernel with
no barrier between iterations. That is correct only for element-local steps, where each element
reads only its own previous value. For a globally coupled step (a matmul over the state, a
population whose elements read each other) use `SimulationRunner`.

#### SimulationRunner

`SimulationRunner extends TemporalRunner` and **owns the simulation loop** for recurrent
dynamical systems, as `ModelOptimizer` owns training and `DiffusionSampler` owns sampling. It
always constructs its supertype with `iter = 1` and dispatches one compiled step per iteration of
a host loop, so a globally coupled step gets a global synchronization every step. The host does
not provide that synchronization by waiting: each step (and every due input, listener and
recording) is submitted chained on the completion of the work before it, the backend orders it,
and `run` waits once, after the last step (see
[asynchronous-submission.md](../../docs/internals/asynchronous-submission.md)).

**What it adds:**
- `run(long steps)` - the one simulation loop (no `.evaluate()` and no host read inside it)
- `getStep()` / `time()` - a device-resident step counter (and `step * dt`) that the system's graph
  can consume; reset and advanced by compiled operations, never written by the host
- `addInput(interval, operation)` - a compiled operation dispatched before every `interval`-th step
- `addBoundaryListener(interval, listener)` - the one host hook in the loop, for closed loops
- `record(producer, interval, capacity)` - a device-resident recording; overflow fails before the run
- `reset()` - back to the initial condition without recompiling

**The step contract:** every top-level operation of the system's flattened tick is dispatched on
its own, and each boundary between them is a global synchronization. A coupled update writes a
next-state collection and copies it back in a later operation of the same step.

```java
Temporal system = () -> {
    OperationList tick = new OperationList("Oscillators");
    tick.add(a(cp(next), matmul(cp(propagator), cp(state))));  // coupled: next-state buffer
    tick.add(a(cp(state), cp(next)));                           // copy back: later operation
    return tick;
};

SimulationRunner runner = new SimulationRunner(system, dt);
SimulationRunner.Recording positions = runner.record(cp(state), 100, 100);
runner.run(10000);
PackedCollection samples = positions.getBuffer();  // read after run returns
runner.destroy();
```

The inherited `get()`, `getContinue()` and `tick()` all run one step through `run(1)`, so the
counter, schedules and recordings stay consistent however the runner is driven. See
[docs/internals/simulation-loop-examples.md](../../docs/internals/simulation-loop-examples.md).

### Time-Series Data

#### TemporalScalar
Represents a time-value pair:

```java
TemporalScalar point = new TemporalScalar(0.5, 1.25);  // time=0.5, value=1.25
double time = point.getTime();
double value = point.getValue();
```

#### TimeSeries
Basic in-memory time-series with TreeSet-backed storage:

```java
TimeSeries series = new TimeSeries();
series.add(new TemporalScalar(0.0, 1.0));
series.add(new TemporalScalar(1.0, 2.0));

// Linear interpolation
double interpolated = series.valueAt(0.5);  // Returns 1.5

// Remove old data
series.purge(0.5);  // Removes all points before time 0.5
```

#### AcceleratedTimeSeries
GPU-accelerated time-series (up to 10MB by default):

```java
AcceleratedTimeSeries series = new AcceleratedTimeSeries(1024);

// Add values (GPU-accelerated)
Producer<TemporalScalar> addOp = series.add(scalarProducer);
addOp.get().run();

// Query with interpolation (GPU-accelerated)
Producer<PackedCollection<?>> valueOp = series.valueAt(cursorProducer);
double value = valueOp.get().evaluate().toDouble(0);

// Purge old data (GPU-accelerated)
Producer<PackedCollection<?>> purgeOp = series.purge(cursorProducer);
purgeOp.get().run();
```

### Signal Processing

#### Fourier Transform
Fast Fourier Transform for frequency analysis:

```java
Producer<PackedCollection<?>> signal = ...;

// Forward FFT
FourierTransform fft = features.fft(512, signal);
PackedCollection<?> spectrum = fft.get().evaluate();

// Inverse FFT
FourierTransform ifft = features.ifft(512, spectrum);
PackedCollection<?> reconstructed = ifft.get().evaluate();
```

**Output format:** Complex numbers as (real, imaginary) pairs

The kernel is an iterative (non-recursive) radix-2 FFT, so it compiles and runs on every
backend, Metal and OpenCL included. Bin counts must be powers of 2. A transform can also run
along a strided axis of a multidimensional collection (see `FourierTransform`'s five-argument
constructor).

For other lengths, `dft(size, real)` computes the discrete Fourier transform of every run of
`size` real values as two dense products with cosine and sine bases, giving `[runs, size, 2]`.
`stft` uses it for any frame size that is not a power of 2, such as Whisper's 400-sample windows.

#### Log-Mel Spectrogram
The FFT, the window functions, the STFT and the spectrogram family below are declared by
`SpectrogramFeatures`, which `TemporalFeatures` extends, so every `TemporalFeatures` implementor
has them. It provides the log-mel front end of audio-language models, matching `torchaudio`'s
conventions:

```java
// Centered, reflect-padded STFT with a periodic Hann window (WindowComputation.Type.HANN_PERIODIC),
// projected onto an HTK mel filterbank, then 10 * log10(max(energy, 1e-10))
CollectionProducer mel = logMelSpectrogram(fftSize, hopSize, sampleRate, numMelBands,
        fMin, fMax, signal);                                  // [frames, numMelBands]
```

`reflectPad` and `htkMelFilterbank` are available on their own, and `logMelFrames` computes the
frames of a signal the caller has already padded (for example with
`reflectPad(signal, padding, validLength)`, whose valid length is known only at run time).
`onsetStrength(fftSize, hopSize, sampleRate, numMelBands, fMin, fMax, signal)` builds a log-mel
spectral-flux onset-strength envelope on the same front end.

Whisper and the audio encoders modeled on it read different features, which
`whisperLogMelSpectrogram` computes as Whisper's feature extractor does:

```java
// Centered periodic-Hann STFT (last frame dropped), Slaney mel filterbank from 0 Hz to Nyquist,
// log10(max(energy, 1e-10)) raised to at least the clip's maximum minus 8, then (x + 4) / 4
CollectionProducer features = whisperLogMelSpectrogram(400, 160, 16000, 128, signal);
                                                          // [numMelBands, n / hopSize]
```

`slaneyMelFilterbank` (the `librosa` default: Slaney mel scale, area-normalized filters) is
available on its own, beside `htkMelFilterbank`.

#### Multidimensional FFT and Spectral Analysis (`SpectralFeatures`)
`SpectralFeatures`, which `TemporalFeatures` extends, works on fields sampled on regular periodic
grids:

```java
// 2D FFT of a real [rows, cols] field, and back
CollectionProducer spectrum = fft2d(toComplex(field));      // [rows, cols, 2], unnormalised
CollectionProducer restored = realPart(ifft2d(spectrum));   // inverse carries 1/(rows*cols)

// N-D: fftn(complex, inverse) transforms every grid axis; fftAxis transforms one
CollectionProducer volume = fftn(toComplex(field3d), false);

// Analysis, with grid spacing in axis order (dy, dx) so results are in physical units
CollectionProducer power = powerSpectrum(spectrum);                  // [rows, cols]
CollectionProducer radial = radialPowerSpectrum(power, dy, dx);      // shell averages
CollectionProducer lambda = dominantWavelength(field, dy, dx);       // single value

// Periodic Poisson solve: laplacian(p) = f, zero-mean solution
CollectionProducer p = poissonSolve(f, dy, dx);

// Constant [numFreqBins, 12] chroma filter bank, and a Wiener-Khinchin circular autocorrelation
CollectionProducer chroma = chromaFilterBank(fftSize, sampleRate, fMin, fMax);
CollectionProducer acf = autocorrelation(signal);
```

See [Spectral Analysis on Regular Grids](../../docs/internals/spectral-analysis.md) for the
conventions, the algorithms, precision on FP32 and FP64, and the tolerances the tests use.

#### Filtering
Multi-order low-pass and high-pass filters:

```java
Producer<PackedCollection<?>> signal = ...;
double cutoffFreq = 1000.0;  // Hz
double sampleRate = 44100.0; // Hz
int filterOrder = 40;

// Low-pass filter
MultiOrderFilter lowPass = features.lowPass(signal, cutoffFreq, sampleRate, filterOrder);

// High-pass filter
MultiOrderFilter highPass = features.highPass(signal, cutoffFreq, sampleRate, filterOrder);

PackedCollection<?> filtered = lowPass.get().evaluate();
```

**Uses Hamming window coefficients**

### Advanced Signal Processing

#### Custom FIR Filters
Create filters with arbitrary coefficients:

```java
// Gaussian smoothing kernel
double[] coeffs = {0.06136, 0.24477, 0.38774, 0.24477, 0.06136};
PackedCollection<?> kernel = new PackedCollection<>(coeffs.length);
for (int i = 0; i < coeffs.length; i++) {
    kernel.set(i, coeffs[i]);
}

MultiOrderFilter smoothing = MultiOrderFilter.create(signal, c(kernel));
PackedCollection<?> smoothed = smoothing.get().evaluate();
```

#### Timing Regularization
Maintain consistent timing in real-time systems:

```java
// Target 60 FPS = 16.67ms per frame
TimingRegularizer regularizer = new TimingRegularizer(16_666_667L);

while (rendering) {
    long frameStart = System.nanoTime();
    renderFrame();
    long frameTime = System.nanoTime() - frameStart;

    regularizer.addMeasuredDuration(frameTime);
    long adjustment = regularizer.getTimingDifference();

    if (adjustment > 0) {
        Thread.sleep(adjustment / 1_000_000);  // Sleep to maintain timing
    }
}
```

#### Interpolation
Linear interpolation on time-series data:

```java
Producer<PackedCollection<?>> series = ...;
Producer<PackedCollection<?>> position = ...;
double sampleRate = 44100.0;

Interpolate interp = features.interpolate(series, position, sampleRate);
PackedCollection<?> interpolated = interp.get().evaluate();
```

### Utilities

#### Frequency
Frequency conversions and utilities:

```java
// Create from BPM
Frequency tempo = Frequency.forBPM(120.0);

// Convert
double hz = tempo.asHertz();        // 2.0 Hz
double bpm = tempo.asBPM();         // 120.0 BPM
double wavelength = tempo.getWaveLength();  // 0.5 seconds per cycle
```

#### TemporalList
Collection of synchronized temporals:

```java
TemporalList group = new TemporalList();
group.add(temporal1);
group.add(temporal2);

// Tick all together
Supplier<Runnable> allTicks = group.tick();
allTicks.get().run();

// Reset all
group.reset();
```

## Resynthesis: Inverse STFT and Phase Vocoder

`ResynthesisFeatures` (a mixin extending `TemporalFeatures`) inverts and re-times a
Short-Time Fourier Transform, as domain-agnostic frequency-domain operations expressed as
`CollectionProducer` graphs:

- **`istft(frames, windowType, hopSize)`** — a phase-preserving inverse STFT whose overlap-add is
  normalised by its own window sum (the constant-overlap-add, or COLA, correction). It divides the
  overlap-added frames by the overlap-added squared synthesis window (floored by a small epsilon at
  the signal ends), so reconstruction is flat for any window and hop, not only for a COLA-exact
  pair. This is the reusable normalised overlap-add that general resynthesis needs; the
  magnitude-only `FrequencyToAudioConverter` in the audio module is a separate random-phase tool
  whose overlap-add is not window-sum normalised.
- **`phaseVocoder(frames, analysisHop, synthesisHop)`** — re-phases a spectrogram for a time-stretch
  by the hop ratio: it keeps the magnitudes, measures each bin's instantaneous-frequency phase
  advance, accumulates it along the frame axis with a per-bin cumulative sum
  (`MatrixFeatures.cumulativeRowSum`) and scales it by the hop ratio, so every partial keeps its
  frequency while the duration changes. A transient onset restarts the phase from the measured
  analysis phase.

### Block-wise and streaming phase vocoder

`phaseVocoder` is the whole-signal form of a computation made of per-block stages, which a
block-wise stretch runs over a fixed number of frames at a time:

| Stage | Produces |
|-------|----------|
| `polar(stft(...))` (`SpectralFeatures.polar`) | each bin's magnitude and phase |
| `phaseVocoderSegments(polarFrames, firstFrame)` | the most recent onset (segment start) of each frame |
| `phaseVocoderPhase(polarFrames, segments, carry, Ha, Hs)` | the synthesis phases, in turns wrapped to `[-0.5, 0.5)` |
| `phaseVocoderLock(polarFrames, phase, radius, tolerance)` | the phases with identity phase locking: each bin keeps its nearest agreeing peak's phase offset |
| `phaseVocoderSpectra(polarFrames, phase, firstFrame, frameCount)` | the synthesis spectra |
| `overlapAccumulate(previous, spectra, ...)` / `normalizedOverlap` | the COLA-normalised overlap-add, block by block |

A block holds `B` target frames preceded by `PHASE_VOCODER_CONTEXT` context frames, enough for the
local onset detector to see the same history it sees in the whole signal. Two pieces of state cross
from block to block on the device: the wrapped synthesis phase of the last frame, and the overlap-add
tail later frames still reach. Phases are kept in turns, so wrapping subtracts an exact integer
rather than a rounded `2*pi`, and the scan along the frame axis sums only integers (the whole turns
each deviation wrap removes); the advance since a segment start telescopes to one analysis-phase
difference plus `((Hs * J) mod Ha) / Ha` for an integer `J`, formed exactly with `multiplyMod`.
Nothing rounded accumulates, so a single-precision backend keeps its accuracy however long the
signal is: a 60 s 9 kHz tone at unity ratio measures 125 dB SNR in FP32 (121 dB over its final
second, both above 16-bit quantisation), and at ratio 1.5 its final second matches the FP64 run's
frequency and level to six digits. The cost per frame is proportional to `B` and independent of the
signal length.

Identity phase locking (Laroche and Dolson) gives each bin the phase its nearest spectral peak was
given plus the analysis phase offset between them, so the bins of one partial stay coherent instead
of beating against each other. A peak is a bin louder than two bins either side, searched up to
`PHASE_LOCK_RADIUS` bins away, and a bin locks to it only when their analysis phase advances agree
within `PHASE_LOCK_TOLERANCE` turns, so a neighbouring partial's bins are not captured. The search
is one maximum per bin over integer keys in a window of `2 * radius + 1` neighbours, a view of the
per-bin values rather than a gather, so it is linear in the radius. The phases carried to the next block stay unlocked, so locking never feeds back into
the scan. On a one-second sum of separated sinusoids (440, 1230 and 5000 Hz) the fitted
signal-to-residual ratio rises from 33-41 dB to 68-76 dB at ratios 1.25 to 1.75; on partials
3.7 bins apart it rises by 3.2-3.8 dB (`PhaseVocoderQualityTest`).

`StreamingPhaseVocoder` runs those stages as three computations per block, one per buffer that
outlives the block (the carried synthesis phase, the carried overlap-add accumulator and the
completed samples), with the analysis and onset segmentation inside the computations that read them,
consuming a signal in pieces of any size. The only host work is copying samples into
a fixed input window and handing completed output to a consumer. Fed a whole signal, it produces the
whole-signal `stft -> phaseVocoder -> istft` output up to rounding (`StreamingPhaseVocoderTest`
measures about `1e-15` in double precision, including at block boundaries).

### Band-limited resampling

`TemporalFeatures.bandLimitedResample(window, start, step, cutoff, outLength, taps)` reads a signal
at positions `start + i * step` through a Blackman-windowed sinc of `taps` taps with a given cutoff
(as a fraction of the input Nyquist frequency), entirely on the device. `BandLimitedResampler(fromRate,
toRate)` applies it to a whole signal in fixed blocks of 512 output samples with one computation per
tap count (32 zero crossings either side, widened by the step when it decimates, so the cutoff of
`0.9 / step` is met with the same transition width). With the rate ratio `P / Q` in lowest terms,
the host loop only positions each block: its input window at `floor(b * 512 * P / Q)` and its
fractional start `((b * 512 * P) mod Q) / Q`, both from exact integer arithmetic on the block index,
so positions stay exact however long the signal is. Since every output sample is formed from its own taps, block
boundaries are invisible in the output.

The audio-facing `WaveData` time-stretch and pitch-shift primitives in the audio module are built
on these; see [Audio Module](../../engine/audio/README.md).

## Common Patterns

### Audio Processing Pipeline

```java
public class AudioProcessor implements TemporalFeatures {
    private AcceleratedTimeSeries inputBuffer;
    private double sampleRate = 44100.0;

    public void process() {
        // Load audio
        inputBuffer = new AcceleratedTimeSeries(4096);

        // Apply low-pass filter
        MultiOrderFilter filtered = lowPass(
            inputBuffer.valueAt(cursor),
            5000.0,    // 5kHz cutoff
            sampleRate,
            40         // filter order
        );

        // Analyze spectrum
        FourierTransform fft = fft(2048, filtered);

        // Process
        PackedCollection<?> spectrum = fft.get().evaluate();
    }
}
```

### Real-Time Animation

```java
public class Animator implements Temporal {
    private int frame = 0;
    private Frequency frameRate = Frequency.forBPM(3600);  // 60 FPS

    @Override
    public Supplier<Runnable> tick() {
        return () -> () -> {
            frame++;
            updateAnimation(frame);
        };
    }

    public void run() {
        Supplier<Runnable> loop = iter(1000);  // 1000 frames
        loop.get().run();
    }
}
```

### Time-Series Monitoring

```java
TimeSeries metrics = new TimeSeries();

// Collect metrics
metrics.add(new TemporalScalar(getCurrentTime(), getCpuUsage()));

// Query recent average
double avgRecent = IntStream.range(0, 60)
    .mapToDouble(i -> metrics.valueAt(getCurrentTime() - i))
    .average()
    .orElse(0.0);

// Clean up old data
metrics.purge(getCurrentTime() - 300);  // Keep last 5 minutes
```

## Hardware Acceleration

All computations in the time module can execute on GPU/accelerator hardware for high performance.

### Setup/Tick Pattern

The module uses a two-phase execution model:
1. **Setup phase**: Compile kernels, allocate memory, prepare operations
2. **Tick phase**: Execute the compiled operation (many times, efficiently)

```java
Temporal processor = createProcessor();

// Phase 1: Setup (once)
TemporalRunner runner = processor.buffer(512);
runner.get();  // Triggers compilation and initialization

// Phase 2: Tick (many times, fast)
for (int i = 0; i < 10000; i++) {
    runner.getContinue().run();  // Execute without re-setup
}
```

### Performance Characteristics

| Operation | CPU Time | GPU Time | Speedup |
|-----------|----------|----------|---------|
| FFT (2048 bins) | 500µs | 25µs | 20× |
| Low-Pass Filter (order 40) | 300µs | 15µs | 20× |
| Time-Series Add (1000 points) | 10ms | 0.5ms | 20× |
| Interpolation (single query) | 50µs | 5µs | 10× |

### Optimization Flags

```java
// Enable operation graph flattening (reduces overhead)
TemporalRunner.enableFlatten = true;

// Enable operation optimization (may increase setup time)
TemporalRunner.enableOptimization = false;

// Enable operation isolation (safer but slower)
TemporalRunner.enableIsolation = false;
```

## Module Structure

### Core Interfaces
- `Temporal` - Tick-based execution interface
- `TemporalFeatures` - Convenience methods for creating operations (extends `SpectrogramFeatures`)
- `SpectrogramFeatures` - 1-D FFT/IFFT, DFT, STFT, mel filterbanks, log-mel spectrograms (HTK and Whisper), onset strength
- `SpectralFeatures` - N-D FFT, power and radial spectra, dominant wavelength, spectral Poisson solve, chroma filter bank, autocorrelation
- `ResynthesisFeatures` - Window-sum-normalised inverse STFT (`istft`) and phase vocoder (`phaseVocoder`), whole-signal and per block
- `StreamingPhaseVocoder` - Block-wise, streaming phase-vocoder time-stretch with fixed kernels and memory
- `Updatable` - Simple periodic update interface (legacy)

### Data Structures
- `TemporalScalar` - Time-value pair
- `TimeSeries` - CPU-based time-series with TreeSet storage
- `AcceleratedTimeSeries` - GPU-accelerated time-series (10M+ capacity)
- `TemporalList` - Synchronized collection of temporals
- `Frequency` - Hz/BPM conversions and wavelength calculations

### Execution
- `TemporalRunner` - Setup/tick orchestration with optimization
- `TimingRegularizer` - Real-time timing adjustment (3-sample rolling window)

### Computations (`org.almostrealism.time.computations`)
- `FourierTransform` - FFT/IFFT, iterative radix-2, strided lines (GPU-capable)
- `Interpolate` - Linear interpolation with custom time mapping
- `MultiOrderFilter` - FIR filtering with arbitrary coefficients
- `AcceleratedTimeSeriesAdd` - GPU-accelerated series append
- `AcceleratedTimeSeriesPurge` - GPU-accelerated old data removal
- `AcceleratedTimeSeriesValueAt` - GPU interpolation (deprecated, use `Interpolate`)

### Utilities
- `CursorPair` - Dual cursor tracking (deprecated)

## Integration with Other Modules

- **ar-geometry** (parent): Uses geometric operations and shapes
- **ar-hardware**: All computations compile to GPU kernels via code generation
- **ar-ml**: Time-series operations used in RNNs, LSTMs, and sequential models
- **ar-audio**: Real-time signal processing pipelines and synthesis
- **ar-io**: Console logging for test output and debugging

## Dependencies

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-time</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

## Key Classes Summary

### Temporal
Functional interface for tick-based sequential operations. Provides:
- `tick()` - Execute one time step
- `iter(int)` - Run multiple iterations
- `buffer(int)` - Create runner for frame buffering

### AcceleratedTimeSeries
High-capacity (10M+ entries) GPU-accelerated time-series. Features:
- O(1) add operations
- Linear interpolation with custom time mapping
- Efficient purging via cursor adjustment; once the end cursor reaches the last slot,
  purging also compacts the live entries to the front of storage and rebases the
  cursors, so a series purged as it is fed only needs capacity for the entries live
  at any one time
- Full Producer/Computation integration

### TemporalFeatures
Feature interface providing factory methods for:
- FFT, IFFT, STFT and spectrogram operations (inherited from `SpectrogramFeatures`, and through `SpectralFeatures`, N-D FFTs and spectral analysis)
- Low-pass and high-pass filters
- Interpolation with various configurations
- Coefficient generation (Hamming window)
- Iteration and looping utilities

### FourierTransform
Iterative radix-2 FFT, compiled without recursion so it runs on Metal, OpenCL and native. Supports:
- Powers of 2 bin counts (512, 1024, 2048, etc.)
- Strided lines, for transforms along any axis of an N-D collection
- Forward and inverse transforms
- Batch processing (multiple signals in parallel)
- Complex number interleaved format (real, imaginary)

### MultiOrderFilter
Configurable FIR filter. Capabilities:
- Arbitrary filter coefficients
- Low, high, and band-pass modes
- Order 3-101+ (higher = sharper cutoff)
- Zero-padding at signal boundaries

## Best Practices

1. **Use AcceleratedTimeSeries for large datasets**: Capacity up to 10M entries with GPU acceleration
2. **Prefer TimeSeries for small data**: Simpler API, thread-safe, easier debugging
3. **Batch operations when possible**: GPU excels at parallel processing
4. **Reuse TemporalRunner instances**: Setup cost is high, execution is fast
5. **Profile before optimizing**: Enable `TemporalRunner.enableOptimization` only if needed
6. **Use appropriate filter orders**: Balance between selectivity (high order) and performance (low order)
7. **Implement TemporalFeatures**: Gain access to all convenience methods
8. **Test with synthetic data first**: Verify algorithms before using real data

## Troubleshooting

### Common Issues

**Issue**: `RuntimeException: AcceleratedTimeSeries is full`
- **Solution**: Purge old data periodically. Once the end cursor reaches the last slot,
  `purge()` compacts live entries to the front of storage and reclaims the freed slots,
  so a series purged as it fills needs capacity only for the entries live at any one
  time; increasing capacity is an alternative when the live set itself is too large.

**Issue**: FFT produces unexpected results
- **Solution**: Ensure input is complex format (real, imaginary pairs) and bin count is power of 2

**Issue**: Filter has no effect on signal
- **Solution**: Check cutoff frequency is within Nyquist limit (< sampleRate/2)

**Issue**: Temporal operations run slowly
- **Solution**: Use `TemporalRunner` with setup/tick separation instead of calling `tick()` directly

**Issue**: Memory leaks when using TemporalRunner
- **Solution**: Call `destroy()` when done, or use try-with-resources if Destroyable

## Further Reading

- JavaDoc for all classes: See comprehensive documentation in source files
- Hardware acceleration setup: See `/workspace/project/common/CLAUDE.md`
- Examples: See `time/src/test/java/` for usage patterns
- Performance tuning: See `TemporalRunner` optimization flags

## License

Licensed under the Apache License, Version 2.0.
