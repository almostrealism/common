# Almost Realism Graph Module (`ar-graph`)

The Graph Module provides the foundational architecture for building neural network layers and computation graphs in Almost Realism. It implements a cell-based design that enables flexible composition of forward and backward propagation paths, supporting both inference and training with automatic differentiation.

> **Backpropagation internals:** how `DefaultGradientPropagation` turns each layer's `OUT`-reduced
> `delta` into an input gradient and per-weight gradients, and how those feed `ModelOptimizer`, are
> documented in [Automatic Differentiation](../../docs/internals/automatic-differentiation.md).

## Purpose

This module exists to:

1. **Enable Neural Network Construction** - Provides abstractions for building trainable neural network layers
2. **Support Backpropagation** - Implements automatic gradient computation through computation graphs
3. **Enable Flexible Composition** - Allows layers and blocks to be chained and composed seamlessly
4. **Provide Temporal Operations** - Supports time-based signal processing (audio, sequences)
5. **Abstract Hardware Execution** - Integrates with hardware acceleration layer for GPU/CPU execution

## Core Architecture

### Cell-Receptor-Transmitter Pattern

The fundamental design uses three interfaces:

- **Cell<T>** - A processing unit that can receive input, perform computation, and send output
- **Receptor<T>** - An interface for receiving data and producing computation operations
- **Transmitter<T>** - An interface for transmitting data to downstream receptors

```java
// Create a simple cell that doubles its input
Cell<PackedCollection<?>> doubleCell = Cell.of(input -> input.multiply(2.0));

// Chain cells together
Cell<PackedCollection<?>> pipeline = doubleCell
    .andThen(Cell.of(x -> x.add(c(1.0))))    // Add 1
    .andThen(Cell.of(x -> x.sqrt()));        // Square root

// Execute
Producer<PackedCollection<?>> input = cp(data);
Supplier<Runnable> operation = pipeline.push(input);
operation.get().run();  // Execute the computation
```

### Layer Hierarchy

**Layer** - Base interface for trainable components with weights
**CellularLayer** - Layer implemented using cells
**DefaultCellularLayer** - Primary implementation connecting forward and backward cells

### Block Composition

**Block** - Composable neural network unit with forward/backward propagation
**SequentialBlock** - Container for multiple blocks in sequence
**ParallelBlock** - Abstract base that applies several blocks to the same input in parallel and combines their outputs; the parallel dual of `SequentialBlock`, extended by `AccumulationBlock` and `ConcatenationBlock`
**AccumulationBlock** - Applies several blocks to the same input and sums their outputs (built by `LayerRoutingFeatures.accumBlocks`); the backward pass reaches every child
**ConcatenationBlock** - Applies several blocks to the same input and concatenates their outputs (built by `LayerRoutingFeatures.concatBlocks`); the backward pass gives each child the slice of the output gradient for its segment and sums their input gradients
**Model** - Top-level neural network container

## What It Provides

### 1. Layer Building Blocks

```java
import org.almostrealism.layers.*;
import static org.almostrealism.layers.LayerFeatures.*;

// Create a dense (fully connected) layer
TraversalPolicy inputShape = shape(784);
TraversalPolicy outputShape = shape(128);
PackedCollection<?> weights = new PackedCollection<>(shape(128, 784));
PackedCollection<?> bias = new PackedCollection<>(shape(128));

Block denseLayer = dense(weights, bias);

// Chain layers
Block network = layer(inputShape)
    .andThenDense(weights1, bias1)  // Hidden layer 1
    .andThenDense(weights2, bias2)  // Hidden layer 2
    .andThenDense(weights3, bias3); // Output layer
```

### 2. Model Construction

```java
import org.almostrealism.model.*;

// Create a model
Model model = new Model(shape(784), 0.001);  // Input shape, learning rate

// Add layers
model.add(denseLayer);
model.add(activationLayer);
model.add(outputLayer);

// Compile for execution
CompiledModel compiled = model.compile();

// Forward pass
PackedCollection<?> input = loadData();
PackedCollection<?> output = compiled.forward(input);

// Training (with gradient)
PackedCollection<?> gradient = computeLoss(output, target);
PackedCollection<?> inputGradient = compiled.backward(gradient);
```

`forward` and `backward` wait for their pass to complete. A caller that runs passes in
sequence can issue each with `submitForward`/`submitBackward` instead, passing the previous
completion, and wait only where it reads a result on the host; each wait costs a device round
trip on a GPU backend. This is how `ModelOptimizer` runs a training step (see
[asynchronous submission](../../docs/internals/asynchronous-submission.md)):

```java
Semaphore pending = compiled.submitForward(previous, input);
pending.waitFor();                                     // the output is read on the host next
pending = compiled.submitBackward(pending, gradient);  // not waited for
pending = compiled.submitForward(pending, nextInput);  // ordered after the parameter updates
```

### 3. Custom Cells

```java
import org.almostrealism.graph.*;

// Stateful cell (maintains internal state)
public class CustomCell extends CachedStateCell<PackedCollection<?>> {
    @Override
    public Supplier<Runnable> setup() {
        // Initialize state
        return () -> () -> {
            getCached().setMem(0, initialValue);
        };
    }

    @Override
    public Supplier<Runnable> push(Producer<PackedCollection<?>> protein) {
        // Process input and update state
        return () -> () -> {
            double value = protein.get().evaluate().toDouble(0);
            getCached().setMem(0, transform(value));
        };
    }

    @Override
    public Supplier<Runnable> tick() {
        // Propagate state to output
        return () -> () -> {
            getOutput().setMem(0, getCached().toDouble(0));
        };
    }
}
```

### 4. Temporal Processing

```java
import org.almostrealism.graph.temporal.*;

// Audio wave cell for signal processing
WaveCell audioCell = new WaveCell(sampleData, sampleRate);
audioCell.setAmplitude(1.0);
audioCell.setRepeat(true);

// Time-based iteration
TimeCell clock = new TimeCell();
clock.tick();  // Advance time
```

### 5. Block Composition Patterns

```java
// Sequential composition
Block sequential = block1.andThen(block2).andThen(block3);

// Branching (parallel paths)
Block branched = block.branch();

// Residual connection
Block residual = identity.accum(transformBlock);

// Element-wise operations
Block combined = block1.product(block2);  // Element-wise multiply
```

## Key Classes

### Core Interfaces
- **Cell** - `org.almostrealism.graph.Cell`
- **Receptor** - `org.almostrealism.graph.Receptor`
- **Transmitter** - `org.almostrealism.graph.Transmitter`
- **CellularPropagation** - `org.almostrealism.graph.CellularPropagation`

### Layer Classes
- **Layer** - `org.almostrealism.layers.Layer`
- **CellularLayer** - `org.almostrealism.layers.CellularLayer`
- **DefaultCellularLayer** - `org.almostrealism.layers.DefaultCellularLayer`
- **LayerFeatures** - `org.almostrealism.layers.LayerFeatures`

### Model Classes
- **Block** - `org.almostrealism.model.Block`
- **SequentialBlock** - `org.almostrealism.model.SequentialBlock`
- **ParallelBlock** - `org.almostrealism.model.ParallelBlock`
- **AccumulationBlock** - `org.almostrealism.model.AccumulationBlock`
- **ConcatenationBlock** - `org.almostrealism.model.ConcatenationBlock`
- **Model** - `org.almostrealism.model.Model`
- **CompiledModel** - `org.almostrealism.model.CompiledModel`

### Specialized Cells
- **CachedStateCell** - `org.almostrealism.graph.CachedStateCell`
- **FilteredCell** - `org.almostrealism.graph.FilteredCell`
- **MultiCell** - `org.almostrealism.graph.MultiCell`
- **WaveCell** - `org.almostrealism.graph.temporal.WaveCell`
- **TimeCell** - `org.almostrealism.graph.TimeCell`

## PDSL Language Core

The PDSL language core lives in this module, in package `org.almostrealism.dsl`: the lexer, parser
and interpreter (`PdslLexer`, `PdslParser`, `PdslInterpreter`), the loader (`PdslLoader`) and the
domain-agnostic built-ins (`PdslBuiltins`). A module above this one adds primitives to every
interpreter by implementing `PdslExtension` and naming the implementation in
`META-INF/services/org.almostrealism.dsl.PdslExtension`. Model descriptions read their weights
through `org.almostrealism.model.WeightGroup`, a set of named tensors organized by a dotted naming
hierarchy, whatever the source of the weights. The language itself is documented in
[PDSL Language Reference](../../docs/internals/pdsl-language.md).

## Population Dynamics

Two classes in `org.almostrealism.graph` describe one time step of a neural population as
`CollectionProducer` math over device-resident state. Neither owns a loop: `SimulationRunner`
(`compute/time`) steps them.

- **`LeakyIntegrateAndFirePopulation`** — spiking LIF neurons with exact-exponential membrane and
  conductance, a refractory countdown, a spike ring buffer for synaptic delay, and an optional
  in-kernel Poisson drive. It exposes `step(Producer)` (the synaptic input is a producer
  argument) rather than implementing `Temporal`, so it is stepped through an adapter lambda.
- **`RatePopulation`** — firing-rate units coupled by a dense signed matrix, integrated by
  exponential Euler. It implements `Temporal` directly.

How to build, connect, drive, step and record a population is documented, with a tested worked
example, in [Simulating a Spiking Neural Population](../../docs/internals/neural-population-simulation.md).

## Integration with Other Modules

### Collect Module
- Uses **PackedCollection<?>** as primary data type
- **TraversalPolicy** for shape/layout information
- **Producer/Evaluable** for lazy computation

### ML Module
- Provides foundation for high-level models (Llama, Qwen, etc.)
- **AttentionFeatures** builds on graph layers
- **StateDictionary** loads weights into graph layers

### Hardware Module
- Cells compile to hardware-accelerated operations
- GPU kernel generation for forward/backward passes

## Shape Validation

Layers enforce strict shape validation at creation time. When a layer operator is created, the framework validates that it produces the expected output shape. If there's a mismatch, an `IllegalArgumentException` is thrown immediately rather than allowing silent errors at runtime.

**Key validation methods in LayerFeatures:**
- `validateFactorShape()` - Validates operator output shape at layer creation
- `isShapeCompatible()` - Checks if two shapes are compatible (same dimensions, ignoring traversal axis)
- `into()` - Copies data between producers; an equal-size copy between different layouts is reshaped into the destination layout, and only a total-size mismatch throws

**Layer Implementation Responsibility:** Each layer's operator must produce output matching its declared output shape. If internal computations (e.g., matmul) produce different shapes, the operator must include an explicit `.reshape(outputShape)` call.

## Environment Configuration

```bash
# Enable/disable various diagnostics (values are enabled/disabled; true/false is rejected)
export AR_GRAPH_CELL_WARNINGS=enabled          # Warn on receptor replacement (off by default)
export AR_GRAPH_IO_TRACKING=enabled            # Track layer inputs/outputs (on by default)
export AR_GRAPH_PROPAGATION_WARNINGS=enabled   # Warn on backprop issues (on by default)
export AR_GRAPH_SHAPE_WARNINGS=enabled         # Log shape information (on by default; validation always enabled)
```

## Usage Examples

### Simple Neural Network

```java
import org.almostrealism.model.*;
import org.almostrealism.layers.*;
import static org.almostrealism.layers.LayerFeatures.*;

// Input: 28x28 image = 784 pixels
TraversalPolicy inputShape = shape(784);

// Create model
Model mnist = new Model(inputShape, 0.01);  // Learning rate: 0.01

// Hidden layer: 784 -> 128 with ReLU
PackedCollection<?> w1 = initializeWeights(128, 784);
PackedCollection<?> b1 = zeros(128);
mnist.add(dense(w1, b1).andThen(relu()));

// Output layer: 128 -> 10 (digit classes)
PackedCollection<?> w2 = initializeWeights(10, 128);
PackedCollection<?> b2 = zeros(10);
mnist.add(dense(w2, b2));

// Compile
CompiledModel model = mnist.compile();

// Training loop
for (PackedCollection<?> batch : trainingData) {
    PackedCollection<?> predictions = model.forward(batch);
    PackedCollection<?> loss = computeLoss(predictions, labels);
    model.backward(loss);  // Updates weights automatically
}
```

### Custom Layer with Backpropagation

```java
public class CustomLayer implements CellularPropagation<PackedCollection<?>> {
    private final Cell<PackedCollection<?>> forward;
    private final Cell<PackedCollection<?>> backward;

    public CustomLayer(PackedCollection<?> weights) {
        // Forward: y = x * weights
        this.forward = Cell.of(input ->
            input.enumerate(1, 1).multiply(cp(weights)).sum(1)
        );

        // Backward: dx = gradient * weights^T
        this.backward = Cell.of(gradient ->
            gradient.enumerate(1, 1).multiply(cp(weights).transpose()).sum(1)
        );
    }

    @Override
    public Cell<PackedCollection<?>> getForward() { return forward; }

    @Override
    public Cell<PackedCollection<?>> getBackward() { return backward; }
}
```

## Normalization Layers

The `LayerFeatures` interface provides several normalization layer factory methods. Understanding the parameters is crucial for correct usage.

### Group Normalization

Group normalization divides channels into groups and normalizes within each group:

```java
// Basic group norm - size derived from shape
CellularLayer layer = norm(shape(channels, features), groups, trainable);

// With explicit weights and biases
PackedCollection weights = new PackedCollection(channels * features);
PackedCollection biases = new PackedCollection(channels * features);
CellularLayer layer = norm(groups, weights, biases);
```

### Key Parameter: `size`

The `size` parameter determines the **normalization window** - how many elements are normalized together as a group.

```java
// CORRECT: Let the framework compute size from shape
CellularLayer layer = norm(shape(c, v), groups, trainable);
// size = shape.getTotalSize() = c * v
// Each group normalizes over (c * v) / groups elements

// INCORRECT: Passing wrong size manually
CellularLayer layer = norm(shape(c, v), c, groups, trainable);  // ❌
// size = c, but shape has c * v elements
// This causes incorrect normalization windows!
```

**Rule of thumb**: Unless you have a specific reason to override, let the framework compute `size` from the shape by using the signature without an explicit `size` parameter.

### Method Signatures

| Signature | Use Case |
|-----------|----------|
| `norm(shape, groups, trainable)` | Standard - size derived from shape |
| `norm(shape, groups, weights, biases)` | With pre-allocated weight tensors |
| `norm(groups, weights, biases)` | Shape derived from weights |
| `norm(shape, size, groups, trainable)` | Explicit size (advanced) |

### RMS Normalization

RMS normalization (used in LLaMA, Qwen, etc.) normalizes by root-mean-square without centering.
The **last axis** of `weights` is the normalized vector length: each contiguous run of that many
features in the input is treated as one row and normalized by its own root-mean-square, so a
batch of multiple rows (e.g. a sequence of token positions) normalizes each row independently.
The full extent of `weights` (`getShape().getTotalSize()`) is the span over which the scale and
optional bias are then applied. With 1-D weights of `n` elements this is the usual RMSNorm of
each `n`-feature vector; with `[heads, headSize]` weights each head's `headSize` slice is
normalized separately while every head keeps its own scale — the per-head query/key normalization
of Qwen3-style attention. Any `biases` must have as many elements as the weights:

```java
// RMSNorm with weights
CellularLayer layer = rmsnorm(weights, ComputeRequirement.GPU);

// RMSNorm with explicit epsilon
CellularLayer layer = rmsnorm(shape, weights, eps);
```

### Selecting Normalization by Checkpoint Family

When a builder assembles blocks from checkpoint weights and the checkpoint may use either
family, pass a `NormalizationType` instead of calling `norm()`/`rmsnorm()` directly:

```java
import org.almostrealism.layers.NormalizationType;

// Routes to rmsnorm() or norm() depending on the checkpoint's normalization family
Function<TraversalPolicy, CellularLayer> factory =
        norm(NormalizationType.RMS, weights, biases, eps);
CellularLayer layer = factory.apply(shape);
```

`NormalizationType.LAYER` centers features on their mean before dividing by the standard
deviation; `NormalizationType.RMS` divides by the root mean square without centering. See
`NormalizationLayerFeatures#norm(NormalizationType, PackedCollection, PackedCollection, double, ComputeRequirement...)`.

### Common Pitfalls

1. **Wrong size parameter**: If you see normalized values that don't match expected validation, check that `size` equals the total elements being normalized together.

2. **Shape vs size mismatch**: When using `norm(shape, size, groups, ...)`, ensure `size` typically equals `shape.getTotalSize()` unless you intentionally want different grouping.

3. **Test validation**: The test `validate()` method expects groups of `(shape.length(0) / groups) * shape.length(1)` elements. Ensure your layer creation matches this expectation.

## LoRA (Low-Rank Adaptation)

The graph module provides built-in support for LoRA, enabling parameter-efficient fine-tuning of large models.

### Core Classes

| Class | Purpose |
|-------|---------|
| `LoRALinear` | Low-rank linear layer that wraps frozen base weights |
| `LoRAVariantLinear` | Linear layer that trains a DoRA, BoRA or LoRA-XS adapter of frozen base weights |
| `LowRankAdapter` | The factors of a trained adapter of any form, and the adapted weight they produce |
| `AdapterConfig` | Configuration for which layers to adapt and hyperparameters |
| `LowRankAdapterSupport` | Interface for models that support LoRA fine-tuning |
| `ProjectionFactory` | Factory abstraction for creating dense vs LoRA layers |
| `DenseProjectionFactory` | `ProjectionFactory` that creates standard dense layers |
| `LoRAProjectionFactory` | `ProjectionFactory` that wraps targeted projections with LoRA and delegates the rest to a fallback |
| `LoRAVariantProjectionFactory` | `ProjectionFactory` that wraps targeted projections with one of the `LoRAVariantLinear` forms |

### Basic Usage

```java
import org.almostrealism.layers.*;

// Create LoRA-wrapped layer
LoRALinear loraLayer = new LoRALinear(
    inputShape,
    baseWeights,    // Frozen base weights
    baseBias,       // Frozen bias (may be null)
    8,              // rank (typical: 4, 8, 16)
    16.0            // alpha (typical: 2 * rank)
);

// Only LoRA matrices are trainable
List<PackedCollection> trainable = loraLayer.getWeights();  // [loraA, loraB]

// After training, merge for deployment (no runtime overhead)
PackedCollection merged = loraLayer.mergeWeights().evaluate();
CellularLayer deploymentLayer = loraLayer.toMergedLayer();
```

### AdapterConfig Presets

```java
// For audio diffusion models (attention projections)
AdapterConfig config = AdapterConfig.forAudioDiffusion();

// Full LoRA (all layers)
AdapterConfig config = AdapterConfig.full();

// Minimal (self-attention only, rank=4)
AdapterConfig config = AdapterConfig.minimal();

// Custom configuration
AdapterConfig config = new AdapterConfig()
    .rank(16)
    .alpha(32.0)
    .targets(TargetLayer.SELF_ATTENTION_QKV, TargetLayer.CROSS_ATTENTION_Q);
```

### Using ProjectionFactory

`ProjectionFactory` allows attention methods to create either dense or LoRA layers. The
static factories return the named implementations `DenseProjectionFactory` and
`LoRAProjectionFactory`:

```java
// Standard dense layers (default)
ProjectionFactory factory = ProjectionFactory.dense();

// LoRA-enabled layers
List<LoRALinear> loraLayers = new ArrayList<>();
ProjectionFactory factory = ProjectionFactory.lora(config, loraLayers);

// Pass to attention methods
Block attention = sequenceAttention(shape, weights, factory);

// After model construction, loraLayers contains all created LoRA layers
List<PackedCollection> trainable = loraLayers.stream()
    .flatMap(l -> l.getWeights().stream())
    .toList();
```

### DoRA, BoRA and LoRA-XS

`LoRAVariantLinear` trains the forms of `LowRankAdapter.Type` other than plain LoRA, which rescale
or factor the adapted weight. `ProjectionFactory.loraVariant` wraps the targeted projections with one:

```java
List<LoRAVariantLinear> layers = new ArrayList<>();
ProjectionFactory factory = ProjectionFactory.loraVariant(config, LowRankAdapter.Type.DORA_ROWS, layers);
```

As with `LoRALinear`, `getWeights()` holds only the trained factors, and the base weight and bias stay
the caller's. The factors are initialized when the model holding the layer is compiled or reset, so
compiling it again discards what they have learned. To build another model over trained factors, pass
the trained `LowRankAdapter` to the constructor that takes one: that layer has no initialization, so
its factors are kept however often it is compiled. For deployment,
`layer.getAdapter().adapt(cp(layer.getBaseWeights()))` is a producer of the adapted weight.

The LoRA-XS forms train a small core between two fixed bases. Layers from the factory use random bases;
to use the leading singular vectors of the base weight, pass them to the `LoRAVariantLinear` constructor.

### Implementing LowRankAdapterSupport

For models that need LoRA support:

```java
public class MyModel implements LowRankAdapterSupport, AttentionFeatures {
    private final AdapterConfig config;
    private final List<LoRALinear> loraLayers = new ArrayList<>();

    @Override
    public AdapterConfig getAdapterConfig() { return config; }

    @Override
    public List<LoRALinear> getLoraLayers() { return loraLayers; }

    @Override
    public void addLoraLayer(LoRALinear layer) { loraLayers.add(layer); }

    private void buildModel() {
        // getProjectionFactory() automatically creates LoRA or dense based on config
        Block attention = sequenceAttention(shape, weights, getProjectionFactory());
        model.add(attention);
    }

    // Convenience methods from the interface:
    // - getTrainableParameters() - all LoRA weights
    // - getTrainableParameterCount() - total trainable params
    // - mergeAllLoraWeights() - merge for deployment
}
```

## Dependencies

- **ar-relation** - Producer/Evaluable abstraction
- **ar-collect** - PackedCollection data structures
- **ar-algebra** - Vector/Matrix types
- **ar-hardware** - GPU compilation and execution
- **ar-code** - Code generation utilities

## Maven Dependency

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-graph</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

## Further Reading

- [Simulating a Spiking Neural Population](../../docs/internals/neural-population-simulation.md)
- [PDSL Language Reference](../../docs/internals/pdsl-language.md)

- See **ar-ml** module for high-level model implementations
- See **ar-collect** module for PackedCollection fundamentals
- See **ar-hardware** module for acceleration setup
