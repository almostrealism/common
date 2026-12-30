# Almost Realism Quick Reference

> Condensed API reference for coding agents. For details, see module documentation.

## Environment (REQUIRED)

```bash
# AR_HARDWARE_LIBS is auto-detected — do not set it manually
# AR_HARDWARE_DRIVER is best left unset to auto-detect the best available backend
# Override options: native|cl|mtl|cuda|cpu|gpu|*
```

On JDK 24+, launch any application that embeds the framework with
`java --enable-native-access=ALL-UNNAMED ...` (the hardware backends load native libraries).
Surefire forks already receive it from the root `pom.xml`. See the "Native access" section of
`base/hardware/README.md`.

---

## PackedCollection

### Creation
```java
// Shapes
new PackedCollection(shape(3))              // Vector [3]
new PackedCollection(shape(4, 4))           // Matrix [4x4]
new PackedCollection(shape(b, c, h, w))     // Tensor [batch, channels, height, width]

// From data
PackedCollection.of(1.0, 2.0, 3.0)            // From values
PackedCollection.factory().apply(shape, pos -> initValue)  // Factory
```

### Access
```java
collection.valueAt(0)                // Single value
collection.toDouble(0)               // As double
collection.traverse(1).get(i)        // Member i (use this, not range, for members)
collection.range(shape, offset)      // Sub-region that is NOT a member
collection.traverse(axis, visitor)   // Iterate axis
collection.toArray(double[].class)   // Export
collection.doubleStream()            // Stream
```

### Shape Operations
```java
collection.getShape()                // TraversalPolicy
collection.reshape(newShape)         // Reshape
collection.getMemLength()            // Total elements
shape.length(axis)                   // Axis size
shape.getTotalSize()                 // Total size
```

### Memory Copy Operations

PackedCollection extends `MemoryData`. The write surfaces are separated by purpose:

- **`setFrom(...)`** copies another `MemoryData` (a `PackedCollection`, a
  `Bytes` view, or a device-backed tensor) into this one.
- **`setMem(...)`** is exposed only on concrete `MemoryDataAdapter`
  implementations and is intentionally narrow: a single-value indexed write
  (`setMem(int, double)` / `setMem(int, float)`). `PackedCollection.set(int, double...)`
  is the public whole-content literal write for a `PackedCollection` reference.
  System-boundary ingest should use `MemoryData.read(ByteBuffer)` into a native
  staging allocation, and the framework migrates that staging area to the compute device.

```java
// Copy all of source into target at offset 0
target.setFrom(0, source);

// Copy with offsets and length
target.setFrom(targetOffset, source, srcOffset, length);

// Copy a range starting at target offset 0
target.setFrom(source, srcOffset, length);

// Single-value indexed write on a concrete implementation
target.setMem(0, 42.0);

// Whole-content literal write on a PackedCollection reference
target.set(0, 1.0, 2.0, 3.0, 4.0);
```

**Using CodeFeatures.copy()** (via interface - preferred for producer pattern):
```java
// Hardware-accelerated copy between producers
Supplier<Runnable> copyOp = copy("my copy", sourceProducer, targetProducer, length);
copyOp.get().run();  // Execute the copy
```

**Using into() pattern** (for evaluated results):
```java
// Evaluate producer directly into existing collection (optimizes, like evaluate())
producer.into(destination).evaluate();

// Example: normalize into a separate destination. Every element of the result reads the
// whole input, so the destination must not be the memory of the input
normalize(cp(vector)).into(normalized).evaluate();
```

> **Note**: `setFrom(MemoryData)` is more efficient than element-by-element
> loops. Both PackedCollection and other MemoryData implementations support
> these operations. Reserve `setMem(int, double)` / `setMem(int, float)` for
> scalar indexed updates and `set(int, double...)` for whole-content literal
> writes.

---

## Producer/Evaluable Pattern

```
Producer<T>  ──.get()──▶  Evaluable<T>  ──.evaluate()──▶  T
(describes)              (compiled)                    (result)
```

### Building Computations
```java
Producer<PackedCollection> a = p(inputA);
Producer<PackedCollection> b = p(inputB);
Producer<PackedCollection> sum = a.add(b);           // Deferred
Producer<PackedCollection> result = sum.multiply(c); // Chain
```

### Execution
```java
// One-shot
PackedCollection value = producer.evaluate();

// Reusable
Evaluable<PackedCollection> eval = producer.get();   // Compile once
PackedCollection r1 = eval.evaluate(args1);          // Run many
PackedCollection r2 = eval.evaluate(args2);
```

### Hardware Requirements
```java
import static org.almostrealism.hardware.ComputeRequirement.*;
producer.get(GPU);      // Force GPU
producer.get(CPU);      // Force CPU
```

---

## CollectionProducer Operations

### Arithmetic
| Op | Method | Notes |
|----|--------|-------|
| + | `a.add(b)` | Element-wise |
| - | `a.subtract(b)` | Element-wise |
| * | `a.multiply(b)` | Element-wise |
| / | `a.divide(b)` | Element-wise |
| - | `a.minus()` | Negate |
| \|x\| | `a.abs()` | Absolute value |
| ^ | `a.pow(n)` | Power |
| √ | `a.sqrt()` | Square root |
| exp | `a.exp()` | e^x |
| log | `a.log()` | Natural log |

### Reduction
| Op | Method | Notes |
|----|--------|-------|
| Σ | `a.sum()` | Sum all |
| Π | `a.product()` | Product all |
| max | `a.max()` | Maximum |
| min | `a.min()` | Minimum |
| argmax | `a.indexOfMax()` | Index of the maximum |
| argmin | `indexOfMin(a)` | Index of the minimum (feature method) |
| mean | `a.sum().divide(c(count))` | Average |

### Matrix
| Op | Method | Notes |
|----|--------|-------|
| A×B | `a.matmul(b)` | Matrix multiply |
| Aᵀ | `a.transpose()` | Transpose |
| A·B | `a.dotProduct(b)` | Dot product |

### Shape
| Op | Method | Notes |
|----|--------|-------|
| reshape | `a.reshape(shape)` | Change shape |
| repeat | `a.repeat(n)` | Repeat n times |
| enumerate | `a.enumerate(axis, len)` | Expand axis |
| get | `a.traverse(1).get(i)` | Member i — the way to address membership |
| range | `a.range(shape, offset)` | Sub-region that is not a member (prefix, window, placement) |
| traverse | `a.traverse(axis)` | Iterate |
| each | `a.each()` | Per-element |
| concat | `concat(a, b, c)` | Concatenate along axis 0 |
| concat | `concat(axis, a, b)` | Concatenate along specified axis |

### Comparison
| Op | Method | Notes |
|----|--------|-------|
| > | `a.greaterThan(b)` | 1.0 if true |
| ≥ | `a.greaterThanOrEqual(b)` | |
| < | `a.lessThan(b)` | |
| ≤ | `a.lessThanOrEqual(b)` | |
| = | `a.eq(b)` | Equality |

### Trigonometry (via GeometryFeatures)
| Op | Method | Notes |
|----|--------|-------|
| sin | `sin(a)` | Sine (requires `GeometryFeatures`) |
| cos | `cos(a)` | Cosine (requires `GeometryFeatures`) |
| tan | `tan(a)` | Tangent (requires `GeometryFeatures`) |
| tanh | `tanh(a)` | Hyperbolic tangent |
| sinw | `sinw(freq, phase, amp)` | Sinusoidal wave function |

> **Note**: Trigonometric functions are in `GeometryFeatures`, not `CollectionFeatures`.
> Import: `import org.almostrealism.geometry.GeometryFeatures;`

### Special
| Op | Method | Notes |
|----|--------|-------|
| softmax | `a.softmax()` | Softmax |
| relu | `a.max(c(0))` | ReLU |
| sigmoid | `c(1).divide(c(1).add(a.minus().exp()))` | Sigmoid |
| tanh | `a.tanh()` | Hyperbolic tan |

---

## Graph Module (Neural Networks)

### Cell-Receptor-Transmitter
```java
// Cell: computation unit
Cell<PackedCollection> cell = new DenseLayer(inSize, outSize);

// Receptor: input handler
cell.setReceptor(receptor);

// Transmitter: output source
Receptor<?> downstream = cell.getTransmitter();
```

### Layer Types
| Layer | Class | Purpose |
|-------|-------|---------|
| Dense | `DenseLayer` | Fully connected |
| Softmax | `SoftmaxLayer` | Probability output |
| Pool | `Pool2d` | Spatial pooling |
| Norm | `RMSNorm` | RMS normalization |

### Normalization Layers

```java
import static org.almostrealism.layers.LayerFeatures.*;

// Group normalization - size derived from shape (RECOMMENDED)
CellularLayer groupNorm = norm(shape(channels, features), groups, trainable);

// With weights and biases
PackedCollection weights = new PackedCollection(channels * features);
PackedCollection biases = new PackedCollection(channels * features);
CellularLayer normLayer = norm(groups, weights, biases);

// RMS normalization (LLaMA, Qwen style)
CellularLayer rmsNorm = rmsnorm(weights, ComputeRequirement.GPU);
```

**⚠️ Common Pitfall**: The `size` parameter determines normalization window size.
```java
// ✅ CORRECT: Let framework compute size from shape
norm(shape(c, v), groups, trainable);  // size = c * v

// ❌ WRONG: Passing wrong size explicitly
norm(shape(c, v), c, groups, trainable);  // size = c, but should be c * v
```

### Model Building
```java
Model model = new Model(shape(inputDim));
model.addLayer(dense(hiddenDim));
model.addLayer(activation(RELU));
model.addLayer(dense(outputDim));
model.addLayer(softmax());

CompiledModel compiled = model.compile();
PackedCollection output = compiled.forward(input);
```

### Block Composition
```java
Block block = new Block(shape(dim));
block.add(layer1);
block.add(layer2);
block.add(residual(innerBlock));  // Skip connection
```

---

## ML Module

### StateDictionary (Weight Loading)
```java
StateDictionary weights = new StateDictionary(weightsDir);
PackedCollection embed = weights.get("model.embed_tokens.weight");
PackedCollection wq = weights.get("model.layers.0.self_attn.q_proj.weight");
```

Weight tensors are located, not parsed, by default: each tensor's structure (key, shape,
value offset) is walked from the protobuf library, and its values stay in the file
until a kernel reads them through a `FileMapping`. A weight no kernel ever asks for
costs neither Java heap nor device memory. Set `StateDictionary.enableMaterializeWeights = true`
to read every tensor into a freshly allocated `PackedCollection` at load time
(useful for tests that need to inspect a tensor on the host first).

### Attention Pattern
```java
// In AttentionFeatures
attention(
    headCount, kvHeadCount,   // Query heads, KV heads (GQA when kvHeadCount < headCount)
    rmsAttWeight,             // Pre-attention RMSNorm weights
    wk, wv, wq, wo,           // Key/Value/Query/Output projection weights
    bk, bv, bq,               // Optional bias terms (null if unused)
    qkNormQ, qkNormK,         // Optional QK-Norm weights (null if unused)
    freqCis,                  // RoPE frequencies
    position,                 // Position producer
    requirements              // GPU/CPU
);
```

### Common Weight Keys
```
model.embed_tokens.weight           # Token embeddings
model.layers.{i}.self_attn.q_proj.weight
model.layers.{i}.self_attn.k_proj.weight
model.layers.{i}.self_attn.v_proj.weight
model.layers.{i}.self_attn.o_proj.weight
model.layers.{i}.mlp.gate_proj.weight
model.layers.{i}.mlp.up_proj.weight
model.layers.{i}.mlp.down_proj.weight
model.layers.{i}.input_layernorm.weight
model.norm.weight                   # Final norm
lm_head.weight                      # Output projection
```

---

## Time Module

### FFT/IFFT
```java
PackedCollection freqDomain = fft(timeDomain);
PackedCollection timeDomain = ifft(freqDomain);
```

### FIR Filtering
```java
PackedCollection coefficients = designLowPass(cutoff, sampleRate, taps);
PackedCollection filtered = fir(signal, coefficients);
```

### Temporal Scalar
```java
TemporalScalar ts = new TemporalScalar();
ts.setClock(clock);
ts.setFrequency(440.0);  // Hz
double value = ts.getValue(time);
```

---

## Automatic Differentiation

`CollectionProducer.delta(target, ReduceAxis, weight)` is the only public derivative method. The
`ReduceAxis` names which axis of the Jacobian the caller contracts:

```java
CollectionProducer y = x.pow(2).sum();

y.delta(x);                            // full Jacobian J (ReduceAxis.NONE), shape (out, in)
y.delta(x, ReduceAxis.OUT, g);         // vector-Jacobian product gᵀJ — shape of the target (reverse mode)
y.delta(x, ReduceAxis.IN, t);          // Jacobian-vector product J t — shape of y (forward mode)
```

A computation with a reduced rule produces the delta from its own structure, without forming the
full Jacobian; one with no reduced rule falls back to contracting the full Jacobian
(`GradientFeatures.jacobianContraction`). To add a differentiable computation, override
`deltaElement` (element-wise), set `isChainRuleSupported()` (chain rule), or override
`deltaDependent` / `deltaMatrix` — see
[Automatic Differentiation](internals/automatic-differentiation.md).

## Optimize Module

### Loss Functions
```java
Loss mse = Loss.mse();
Loss crossEntropy = Loss.crossEntropy();
Producer<?> loss = mse.apply(predicted, target);
```

### Optimizer
```java
Adam optimizer = new Adam(learningRate, beta1, beta2);
optimizer.step(parameters, gradients);
```

### Training Loop Pattern

**ModelOptimizer owns the training loop.** Never write `for (int epoch = 0; ...)` directly.

```java
// Configure the optimizer
ModelOptimizer optimizer = new ModelOptimizer(model, () -> dataset);
optimizer.setLossFunction(new MeanSquaredError(outputShape));

// Run training — ModelOptimizer manages the loop
optimizer.optimize(epochs);
```

See [training-loop-examples.md](internals/training-loop-examples.md) for detailed patterns.

---

## Hardware Module

### Backends
| Driver | Use Case |
|--------|----------|
| `native` | CPU with JNI acceleration |
| `cl` | GPU via OpenCL |
| `mtl` | Apple Silicon GPU via Metal |
| `cuda` | NVIDIA GPU via CUDA (Linux) |
| `gpu` | Abstract GPU (auto-selects MTL on macOS, CL elsewhere) |
| `cpu` | Abstract CPU requirement |
| `*` | Wildcard — whatever the platform supports |

### Hardware Context
```java
Hardware hw = Hardware.getLocalHardware();
hw.getComputeContext().getDataContext();  // Memory management
```

### Memory Management
```java
// Explicit memory control
MemoryData data = collection.getMemoryData();
data.reallocate(targetProvider);  // Move data to the target memory provider
data.destroy();                    // Release
```

### MemoryData Interface

PackedCollection implements `MemoryData`. Key operations:

```java
// Region-to-region copy (efficient, hardware-accelerated)
destination.setFrom(0, source);                          // Copy all
destination.setFrom(destOffset, source, srcOffset, len); // Copy range

// Read/write individual values on a concrete implementation
PackedCollection indexedData = new PackedCollection(3);
double val = indexedData.toDouble(index);
indexedData.setMem(index, value);  // single value at index
indexedData.set(0, 1.0, 2.0, 3.0); // whole-content literal write (PackedCollection)

// Bulk ingest from a ByteBuffer (the primary system-boundary ingest)
MemoryData data = indexedData;
data.read(byteBuffer);  // values land in a native staging allocation

// Read back to a host array
data.getMem(0, doubleArray, 0, length);                 // To double[] (sOffset, out, oOffset, length)
data.getMem(0, floatArray, 0, length);                  // To float[] (sOffset, out, oOffset, length)
```

> `MemoryData` exposes region-to-region copies via `setFrom(...)` and bulk
> ingest via `read(ByteBuffer)` (or `read(byte[])` / `read(InputStream)`).
> Whole-content bulk writes are not part of the public surface: indexed
> scalar writes live on concrete `MemoryDataAdapter` (`setMem(int, double)`
> / `setMem(int, float)`); the canonical whole-content literal write for a
> `PackedCollection` is `PackedCollection.set(int, double...)`.

### Assignment: Copies and Evaluating Into a Destination

`Assignment` is the one way to evaluate a computation into a destination or to copy memory from
one place to another:

```java
// Evaluate a computation into an existing collection
a(p(destination), cp(source).multiply(2.0)).get().run();

// Copy memory: an Assignment of the source to the target (MemoryDataFeatures)
copy("my copy", p(source), p(target), length).get().run();

// Copy into part of a longer target: copy into a range of it
copy("partial", p(source), p(target.range(shape(length), offset)), length).get().run();
```

A copy between two existing collections compiles nothing: the compute context that manages the
target performs it as a plain memory copy.

---

## Testing Pattern

```java
public class MyTest implements TestFeatures, ConsoleFeatures {
    @Test
    public void testOperation() {
        // Setup logging
        Console.root().addListener(OutputFeatures.fileOutput("results.txt"));

        // Test with hardware
        PackedCollection a = tensor(shape(3, 3), (i, j) -> i + j);
        PackedCollection b = tensor(shape(3, 3), (i, j) -> i * j);

        PackedCollection result = a.add(b).evaluate();

        // Assertions
        assertEquals(expectedValue, result.valueAt(0), 1e-6);
        log("Test passed: " + result);
    }
}
```

### Validate Code Quality Before Completing a Task

Use the MCP build validator to check style and policy — never wait for CI to catch these:

```
mcp__ar-build-validator__start_validation
```

Default checks: `checkstyle`, `code_policy`, `test_timeouts`, `duplicate_code`.

If the project is already compiled, skip the build step for speed:
```
mcp__ar-build-validator__start_validation skip_build:true
```

For checkstyle only (fastest — no build at all):
```
mcp__ar-build-validator__start_validation checks:["checkstyle"]
```

Poll status, then get structured violations:
```
mcp__ar-build-validator__get_validation_status run_id:<id>
mcp__ar-build-validator__get_validation_violations run_id:<id>
```

### Run Tests

Use the MCP test runner — never use `mvn test` directly:

```
mcp__ar-test-runner__start_test_run module:<module> test:<TestName>
```

---

## Profiling

### Enable/Disable
```java
import io.almostrealism.profile.OperationProfileNode;

// Enable profiling
OperationProfileNode profile = new OperationProfileNode("my_profile");
Hardware.getLocalHardware().getCompileScope().setProfile(profile);

// Run operations...
model.forward(input);

// Disable and save
Hardware.getLocalHardware().getCompileScope().setProfile(null);
profile.save("utils/results/my_profile.xml");
```

### CLI Analysis
```bash
# Find slowest operations
mvn -q exec:java -pl tools \
  -Dexec.mainClass=org.almostrealism.ui.ProfileAnalyzerCLI \
  -Dexec.args="slowest utils/results/my_profile.xml 10"

# Get compile vs run breakdown for node
mvn -q exec:java -pl tools \
  -Dexec.mainClass=org.almostrealism.ui.ProfileAnalyzerCLI \
  -Dexec.args="breakdown utils/results/my_profile.xml 1047"
```

### Timing Categories
| Entry Suffix | Meaning |
|--------------|---------|
| `" compile"` | Code generation + native compilation |
| `" run"` | Kernel execution on hardware |

### Duration Types
| Method | Description |
|--------|-------------|
| `getMeasuredDuration()` | Direct wall-clock time |
| `getSelfDuration()` | This node's metric only |
| `getTotalDuration()` | Self + children |

See [docs/internals/profiling.md](docs/internals/profiling.md) for full documentation.

---

## Common Errors

| Error | Cause | Fix |
|-------|-------|-----|
| `NoClassDefFoundError: PackedCollection` | Missing native libs | AR_HARDWARE_LIBS is auto-detected; check that the default directory is writable |
| `IllegalArgumentException` at layer creation | Layer output shape doesn't match declared shape | Ensure operator produces correct shape; add `.reshape(outputShape)` if needed |
| `Shape mismatch` | Incompatible dimensions | Check tensor shapes before operations |
| `OutOfMemoryError` | GPU memory exhausted | Reduce batch size, use CPU |
| `NullPointerException` in evaluate | Producer not compiled | Call `.get()` before `.evaluate()` |
| Norm layer output doesn't match validation | Wrong `size` parameter in `norm()` | Use `norm(shape, groups, trainable)` - let framework compute size from shape |

---

## Import Cheatsheet

```java
// Core
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.TraversalPolicy;
import static org.almostrealism.collect.Shape.shape;

// Producers
import io.almostrealism.relation.Producer;
import io.almostrealism.relation.Evaluable;

// Features (common interfaces to implement)
import org.almostrealism.CodeFeatures;              // copy(), c(), p(), shape()
import org.almostrealism.collect.CollectionFeatures; // concat(), add(), multiply()

// Operations
import org.almostrealism.algebra.Vector;
import org.almostrealism.algebra.Pair;
import org.almostrealism.algebra.PairFeatures;

// Trigonometry (sin, cos, tan, tanh)
import org.almostrealism.geometry.GeometryFeatures;

// Hardware
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;          // Base interface for memory
import org.almostrealism.hardware.computations.Assignment;  // Copies and writes into a destination
import static org.almostrealism.hardware.ComputeRequirement.*;

// Graph
import org.almostrealism.graph.Cell;
import org.almostrealism.layers.DenseLayer;
import org.almostrealism.model.Model;

// ML
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.AttentionFeatures;

// Testing
import org.almostrealism.util.TestFeatures;
import org.almostrealism.io.ConsoleFeatures;
```
