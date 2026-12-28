# AR-Algebra Module

**Core algebraic types, collection operations, and matrix computations built on PackedCollection for hardware-accelerated numerical computing.**

## Overview

The `ar-algebra` module provides fundamental mathematical types and operations for the Almost Realism framework. All types are built on `PackedCollection` for hardware acceleration and memory efficiency.

This module contains the core collection infrastructure that powers all numerical computations in the framework:

- **PackedCollection**: Hardware-accelerated multi-dimensional arrays with contiguous memory layout
- **CollectionProducer**: Lazy evaluation pattern for building computational graphs
- **CollectionFeatures**: Factory methods for creating computations
- **Parallel Processing**: GPU/CPU kernel compilation and execution

---

## Core Collection Classes

### PackedCollection - The Foundation

`PackedCollection<T>` is the fundamental data container providing efficient storage and access for multi-dimensional numerical data.

#### Key Features

- **Memory Efficiency**: Contiguous packed memory layout for cache-friendly access
- **Hardware Acceleration**: Direct GPU/CPU memory backing via `MemoryData`
- **Multi-dimensional Support**: Arbitrary rank tensors with `TraversalPolicy`
- **Zero-copy Views**: Memory delegation without data copying
- **Flexible Traversal**: Custom access patterns via `TraversalOrdering`

#### Memory Layout

Data is stored in row-major order (C-style) in a contiguous memory block:

```
Logical (3x4 matrix):    Memory layout:
[0  1  2  3]             [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11]
[4  5  6  7]
[8  9 10 11]
```

#### Construction Patterns

```java
// 1. Simple shape construction
PackedCollection tensor = new PackedCollection<>(3, 4, 5);  // 3x4x5 tensor

// 2. With traversal policy
TraversalPolicy shape = new TraversalPolicy(10, 20);
PackedCollection matrix = new PackedCollection<>(shape);

// 3. Copy constructor (deep copy)
PackedCollection copy = new PackedCollection<>(original);

// 4. Zero-copy view into existing memory
MemoryData largeBuffer = ...;
PackedCollection view = new PackedCollection<>(shape, 0, largeBuffer, 100);
```

#### Access Patterns

```java
PackedCollection data = new PackedCollection<>(10, 5);

// Indexed access
data.setMem(0, 1.5);
double value = data.toDouble(0);

// Array access
data.set(0, new double[]{1.0, 2.0, 3.0, 4.0, 5.0});
double[] row = data.get(0).toArray();

// Streaming
double sum = data.doubleStream().sum();
data.forEach(row -> process(row));

// Position-based access
double val = data.valueAt(2, 3);  // Get element at position [2][3]
data.setValueAt(5.0, 2, 3);       // Set element at position [2][3]
```

#### Initialization Methods

```java
PackedCollection data = new PackedCollection<>(100);

data.fill(0.0);                      // Fill with constant
data.randFill();                     // Fill with uniform random [0,1)
data.randnFill();                    // Fill with normal distribution
data.identityFill();                 // Fill as identity matrix (2D only)
integers(0, 100).into(data.each()).evaluate();  // Index-derived values, on the device
data.replace(x -> x * 2.0);          // Transform in-place
```

#### Zero-Copy Views and Delegation

PackedCollection can wrap existing memory without copying, enabling efficient memory reuse:

```java
// Create a large buffer
PackedCollection largeBuffer = new PackedCollection<>(1000000);

// Successive equal-sized regions are members: shape the buffer and index it,
// rather than computing each offset by hand (see "Members versus ranges" below)
PackedCollection blocks = largeBuffer.reshape(shape(100, 100, 100)).traverse(1);
PackedCollection view1 = blocks.get(0);   // First 10000 elements
PackedCollection view2 = blocks.get(1);   // Next 10000 elements

// Changes to views modify the underlying buffer
view1.setMem(0, 5.0);  // largeBuffer now has 5.0 at position 0

// Repeat creates a virtual view (memory-efficient)
PackedCollection repeated = data.repeat(4);  // Appears 4x larger, same memory

// Delegation chain
PackedCollection subset = largeBuffer
    .range(shape(500, 500), 0)     // View into buffer
    .range(shape(100, 100), 0);    // View into view
```

#### Members versus ranges

A collection knows how to hand back one of its members. Ask it:

```java
PackedCollection row = rows.traverse(1).get(i);
```

Do not compute the same view by hand. `rows.range(shape(size), i * size)` is that
collection's own membership restated as arithmetic, and it leaves every later reader
checking the multiplication to work out that a member was meant. Where the collection
is flat so `get` would not give the member, the shape is what is wrong — reshape, then
index.

Members are taken along the traversal axis, so a `[rows, columns]` collection needs
`traverse(1)` before `get` addresses its rows; without it the single member is the whole
collection and the index runs past the end of the data.

Never promote either form to a named accessor. A private `rowOf(int)` or `columnAt(int)`
creates a second vocabulary for membership, local to one class, describing something the
collection type already expresses.

`range` remains the right call for regions that are not members — a prefix or suffix of
one, a sliding window, a placement offset unrelated to member boundaries. The tell is the
offset: a multiple of the member size is membership, anything else is a range.

#### Memory Copy Between Collections

PackedCollection extends `MemoryData`. The interface exposes two distinct
write surfaces, deliberately named so the call site tells them apart:

- **`setFrom(...)`** copies another `MemoryData` (a `PackedCollection`, a
  `Bytes` view, a device-backed tensor) into this one — the sanctioned way to
  copy one collection's contents into another.
- **`setMem(...)`** is exposed only on concrete `MemoryDataAdapter`
  implementations and is intentionally narrow: a single-value indexed write
  (`setMem(int, double)` / `setMem(int, float)`). The canonical whole-content
  literal write for a `PackedCollection` reference is
  `PackedCollection.set(int, double...)`. Serialized system-boundary ingest
  goes through `MemoryData.read(ByteBuffer)`.

```java
// Copy entire collection to another (same size)
PackedCollection source = new PackedCollection(1000);
PackedCollection target = new PackedCollection(1000);
target.setFrom(0, source);  // Copy all of source to target at offset 0

// Copy with offsets and length
target.setFrom(targetOffset, source, srcOffset, length);

// Copy a range starting at target offset 0
target.setFrom(source, srcOffset, length);

// Single-value indexed write on a concrete implementation
target.setMem(0, 42.0);

// Whole-content literal write on a PackedCollection reference
target.set(0, 1.0, 2.0, 3.0, 4.0);
```

> These are significantly faster than element-by-element loops. Use bulk
> region copies whenever possible; reserve `setMem(int, double)` /
> `setMem(int, float)` for scalar indexed updates and `set(int, double...)`
> for whole-content literal writes.

**Using `CodeFeatures.copy()` (Producer Pattern):**

```java
import org.almostrealism.CodeFeatures;

public class MyProcessor implements CodeFeatures {
    public void copyData() {
        // Hardware-accelerated copy between producers
        Supplier<Runnable> copyOp = copy("my copy", sourceProducer, targetProducer, length);
        copyOp.get().run();
    }
}
```

**Using `into()` Pattern for Evaluated Results:**

```java
// Evaluate producer directly into existing collection
producer.get().into(destination).evaluate();

// Example: normalize and store in-place
normalize(cp(vector)).into(vector).evaluate();
```

> **Performance Note:** `setFrom(MemoryData)` is significantly more efficient than element-by-element loops. Always use bulk region copies when copying between collections; reserve `setMem(int, double)` / `setMem(int, float)` for scalar indexed updates and `set(int, double...)` for whole-content literal writes.

#### Shape and Traversal

```java
PackedCollection data = new PackedCollection<>(3, 4, 5);
TraversalPolicy shape = data.getShape();

shape.getDimensions();     // 3 (rank)
shape.length(0);           // 3 (first dimension size)
shape.length(1);           // 4 (second dimension size)
shape.length(2);           // 5 (third dimension size)
shape.getTotalSize();      // 60 (total elements)
shape.getTraversalAxis();  // 0 (default traversal axis)

// Reshape (same data, different interpretation)
PackedCollection reshaped = data.reshape(shape(12, 5));

// Change traversal axis
PackedCollection transposed = data.traverse(1);
```

#### I/O Operations

```java
// Save to file
data.save(new File("tensor.dat"));

// Load collections from file (returns Iterable for multiple collections)
for (PackedCollection loaded : PackedCollection.loadCollections(new File("tensor.dat"))) {
    // Process each loaded collection
}

// Print for debugging
data.print();  // Pretty-printed to console
```

---

### CollectionProducer - Lazy Evaluation

`CollectionProducer` is the core interface for building computational graphs through method chaining.

#### Design Principles

- **Immutable Operations**: All operations return new producers, never modifying the original
- **Deferred Execution**: Operations build a computational graph; computation happens on evaluation
- **Hardware Acceleration**: Computations compile to optimized kernels for CPU/GPU
- **Type Safety**: Shape information is tracked through the type system

#### Method Chaining Pattern

```java
// Build a computation graph through method chaining
CollectionProducer input = v(PackedCollection.class);
CollectionProducer result = input
    .reshape(shape(10, 3))      // Reshape to 10x3
    .subtract(input.mean(0))    // Subtract mean along axis 0
    .divide(input.variance(0))  // Divide by variance
    .pow(2.0)                   // Square all elements
    .sum();                     // Sum all elements

// Execute the graph
PackedCollection output = result.get().evaluate();
```

#### Shape Operations

```java
CollectionProducer x = ...; // shape (2, 3, 4)

x.reshape(shape(6, 4))           // Reshape to 6x4
x.traverse(1)                    // Traverse along axis 1
x.transpose()                    // Transpose matrix (2D only)
x.subset(shape(2, 2), 0, 1)      // Extract 2x2 subset starting at (0,1)
x.repeat(5)                      // Repeat data 5 times -> shape (10, 3, 4)
x.enumerate(10)                  // Extract 10 indexed elements
x.permute(2, 0, 1)               // Permute dimensions -> shape (4, 2, 3)
x.pad(1, 2, 3)                   // Add padding to each dimension
```

#### Arithmetic Operations

```java
CollectionProducer a = ...;
CollectionProducer b = ...;

a.add(b)           // Element-wise addition
a.add(5.0)         // Add scalar to all elements
a.subtract(b)      // Element-wise subtraction
a.multiply(b)      // Element-wise multiplication
a.divide(2.0)      // Divide all elements by 2
a.pow(2.0)         // Square all elements
a.sqrt()           // Square root
a.exp()            // e^x
a.log()            // ln(x)
a.abs()            // Absolute value
a.minus()          // Negation
```

#### Statistical Operations

```java
CollectionProducer data = ...; // shape (10, 5)

data.sum()         // Sum all elements -> shape (1)
data.sum(0)        // Sum along axis 0 -> shape (5)
data.mean()        // Mean of all elements
data.mean(1)       // Mean along axis 1 -> shape (10)
data.variance()    // Variance
data.max()         // Maximum value
data.min()         // Minimum value
data.magnitude()   // L2 norm
data.indexOfMax()  // Index of maximum element
```

#### Comparison Operations

```java
CollectionProducer x = ...;
CollectionProducer y = ...;

x.greaterThan(y)                        // 1.0 where x > y, 0.0 elsewhere
x.lessThan(y)                           // 1.0 where x < y, 0.0 elsewhere
x.greaterThanOrEqual(y)                 // 1.0 where x >= y, 0.0 elsewhere
x.lessThanOrEqual(y)                    // 1.0 where x <= y, 0.0 elsewhere
x.and(y)                                // 1.0 where both non-zero, 0.0 elsewhere

// Conditional selection
x.greaterThan(y, trueVal, falseVal)     // Select based on comparison
```

#### Automatic Differentiation

```java
CollectionProducer x = v(PackedCollection.class);
CollectionProducer y = x.pow(2).sum();

// Compute dy/dx
CollectionProducer gradient = y.delta(x);
// Result: 2x (derivative of x^2)

// Vector-Jacobian product for backpropagation: the gradient with respect to x
// of the upstream gradient times dy/dx, without forming the Jacobian
CollectionProducer combined = y.delta(x, ReduceAxis.OUT, upstreamGradient);
```

`delta(target, ReduceAxis, weight)` is the only public derivative method. For the full contract —
the three `ReduceAxis` values and their shapes, the computation extension points a new operator
overrides, the expression-level Jacobian, and how a gradient becomes a backward pass — see
[Automatic Differentiation](../../docs/internals/automatic-differentiation.md).

#### Finite Differences on Grids

`FieldCalculusFeatures` (package `org.almostrealism.calculus`) adds stencil operators over fields
on structured grids — `shift` with periodic, clamped or fixed-value boundaries (`GridBoundary`),
`gradient`, `divergence`, `laplacian` (5/7-point) and `ninePointLaplacian`,
`heightFieldCurvature`, and `jacobiStep` / `redBlackGaussSeidelStep` / `poissonResidualNorm` for
Poisson relaxation — each a `CollectionProducer` that compiles to one kernel:

```java
CollectionProducer kappa = heightFieldCurvature(cp(height), GridBoundary.periodic(), dx, dy);
CollectionProducer relaxed = jacobiStep(cp(p), cp(rhs), GridBoundary.fixed(0.0), 1.0, h);
```

See [Grid Field Calculus](../../docs/internals/grid-field-calculus.md) for layout conventions,
boundary and precision behaviour, and a worked Poisson solve driven by `SimulationRunner`.

---

### CollectionFeatures - Factory Methods

`CollectionFeatures` is a mixin interface providing 200+ factory methods for creating computations.

#### Usage Pattern

```java
public class MyComputation implements CollectionFeatures {
    public void example() {
        // All factory methods available directly
        CollectionProducer data = c(10.0);
        CollectionProducer result = add(data, c(5.0));
    }
}
```

#### Producer Creation

```java
// Variable producers (placeholders)
CollectionProducer input = v(PackedCollection.class);

// Constant scalars
CollectionProducer scalar = c(3.14);

// Constant collections
CollectionProducer vector = c(1.0, 2.0, 3.0);

// Wrap existing collection
CollectionProducer wrapped = p(myPackedCollection);
```

#### Shape Factory Methods

```java
// Create shapes
TraversalPolicy shape = shape(10, 20, 30);

// Extract shape from producer
TraversalPolicy prodShape = shape(myProducer);

// Traverse along axis
CollectionProducer traversed = traverse(1, myProducer);

// Reshape
CollectionProducer reshaped = reshape(shape(200, 30), myProducer);

// Expand one value per position along a non-batch axis to a whole batched shape,
// repeating it across every other axis so it combines element-wise with that shape
CollectionProducer expanded = broadcast(shape(batch, seqLen, dim), 1, perPositionValues);
```

#### Arithmetic Factory Methods

```java
add(a, b)              // a + b
subtract(a, b)         // a - b
multiply(a, b)         // a * b
divide(a, b)           // a / b
pow(a, b)              // a^b
sqrt(a)                // sqrt(a)
minus(a)               // -a
exp(a)                 // e^a
log(a)                 // ln(a)
abs(a)                 // |a|
sq(a)                  // a^2
sigmoid(a)             // 1 / (1 + e^-a)
mod(a, b)              // a mod b
```

#### Statistical Factory Methods

```java
sum(a)                 // Sum all elements
mean(a)                // Mean of all elements
variance(a)            // Variance
max(a)                 // Maximum value
min(a)                 // Minimum value
indexOfMax(a)          // Index of maximum
indexOfMin(a)          // Index of minimum
magnitude(a)           // L2 norm
subtractMean(a)        // a - mean(a)
```

#### Constant Generators

```java
zeros(shape(10, 10))   // 10x10 zero-filled collection
epsilon()              // Machine epsilon constant
rand(shape(100))       // 100 uniform random values [0,1)
randn(shape(100))      // 100 normal random values
integers(0, 100)       // Sequence 0, 1, 2, ..., 99
```

---

### CollectionProducerComputation - Hardware Acceleration

`CollectionProducerComputation<T>` is the interface for computations that compile to hardware-accelerated kernels.

#### Lifecycle

```java
// 1. Create computation (builds graph)
CollectionProducerComputation<?> comp = myProducer.pow(2).sum();

// 2. Get evaluable (compiles to native code / GPU kernel)
Evaluable<?> ev = comp.get();

// 3. Execute (runs on hardware)
PackedCollection result = ev.evaluate();

// Alternative: provide input
PackedCollection result = ev.evaluate(inputData);

// Reuse evaluable for multiple executions
for (PackedCollection input : inputs) {
    PackedCollection output = ev.evaluate(input);
}
```

#### Key Features

- **Automatic Compilation**: Computations are compiled to optimized kernels on first `get()` call
- **Kernel Caching**: Compiled kernels are cached for reuse
- **Memory Management**: Automatic allocation and deallocation of GPU memory
- **Shape Propagation**: Output shapes are computed from input shapes

---

### CollectionProducerParallelProcess - Parallel Execution

`CollectionProducerParallelProcess<T>` enables parallel execution on CPU/GPU.

#### Capabilities

- Multi-threaded CPU execution
- GPU kernel compilation and execution
- Operation fusion for optimization
- Memory-efficient batch processing

---

### DelegatedCollectionProducer - Zero-Copy Delegation

`DelegatedCollectionProducer` provides a lightweight wrapper pattern for producers.

#### Use Cases

- Adding metadata or tracking to existing producers
- Creating proxy patterns for collection operations
- Modifying specific behaviors while preserving functionality
- Process isolation for independent execution contexts

```java
// Wrap an existing producer
DelegatedCollectionProducer delegated = new DelegatedCollectionProducer<>(originalProducer);

// Shape is forwarded from wrapped producer
TraversalPolicy shape = delegated.getShape();

// Evaluation is delegated
PackedCollection result = delegated.get().evaluate();
```

---

### Process Isolation - Critical Concept

Some computations (like `LoopedWeightedSumComputation`) MUST be isolated into separate execution units during optimization. Without proper isolation, expression trees can grow exponentially large, causing:

- Compilation timeouts (60+ seconds for simple operations)
- OutOfMemoryError during kernel generation
- Massive stack traces with repeated expression classes

#### How Isolation Works

1. A computation signals it needs isolation by overriding `isIsolationTarget()`:
```java
@Override
public boolean isIsolationTarget(ProcessContext context) {
    return true;  // Request isolation
}
```

2. During `Process.optimize()`, the parent calls `child.isolate()` if `isIsolationTarget()` returns true

3. `isolate()` wraps the computation in `IsolatedProcess` (extends `DelegatedCollectionProducer`)

4. `IsolatedProcess` does NOT implement `TraversableExpression`, which naturally breaks expression embedding

#### Critical Rule

**Only `Process.optimize` decides kernel boundaries. Graph-building code never calls
`Process.isolated`, `isolate()` or a wrapper of them; a computation that needs its own kernel says
so through `isIsolationTarget`.** `IsolatedProcess` is the only thing that breaks expression
embedding, but it is produced by the optimizer calling `isolate()` during `Process.optimize()` —
not by application code.

```java
// WRONG: Never return null to force isolation
@Override
public Expression<Double> getValueAt(Expression index) {
    if (shouldIsolate) return null;  // NEVER DO THIS
    return ...;
}

// CORRECT: Override isIsolationTarget() and let Process.optimize() handle it
@Override
public boolean isIsolationTarget(ProcessContext context) {
    return iterationCount > 1000;  // Proper approach
}
```

#### Large Reductions Compile as Loops

Isolation decides whether a computation gets a kernel of its own; it does not decide what that
kernel looks like. By default a `CollectionProducerComputationAdapter` kernel assigns each output
element `getValueAt(index)` in one statement, so a reduction over N terms becomes one expression of
N terms, and the cost of building, simplifying and compiling it grows with N.

A reduction can instead opt into an accumulation loop by overriding `getAccumulationCount()` (the
number of iterations) and `getAccumulationTerm(index, iteration)` (what one iteration adds). The
kernel then clears each output element and adds one term per iteration of a `Repeated` loop, which
promotes the element to a register accumulator and hoists loop-invariant index arithmetic.
`getValueAt` is still used whenever the computation is embedded in another expression, so the two
must agree.

`WeightedSumComputation` uses this for any group of at least `WeightedSumComputation.loopThreshold`
(256) members. Each iteration of the loop sums one or more *steps*, where a step spans the trailing
group dimensions (at most `maxUnrolledMembers`, 16 members). A group that extends along a single
dimension — such as the dot product a matrix-vector product computes for each row — has one member
per step, so each iteration sums `MAX_ITERATION_MEMBERS` (32) consecutive steps, enough for a row of
single-precision members to fill a 128-byte cache line per iteration. A group whose steps already
span several members keeps one step per iteration: a convolution over 1024 channels with a kernel of
7 compiles to a loop of 1024 iterations of 7 products instead of a single sum of 7168 products.

A sum that no reduction declares, such as `add(operands)` of thousands of operands, is recognized
from its terms instead. When a value a kernel assigns contains a sum of more than
`ScopeSettings.maxSumTerms` terms, `Scope.simplify` has the assignment divide it
(`ExpressionAssignment.divideWideSum`): if the terms repeat a group whose integer constants advance
evenly (`RepeatingTerms`), a loop over the groups accumulates it, and otherwise several statements of
at most that many terms do. Either adds the terms in the order the sum lists them.

See [relation/README.md](../../base/relation/README.md) for comprehensive Process optimization documentation.

---

## Algebraic Types

### Vector (3D Vector)

```java
Vector v = new Vector(1.0, 2.0, 3.0);
double x = v.getX();
Vector sum = v1.add(v2);
double dot = v1.dotProduct(v2);
Vector cross = v1.crossProduct(v2);
```

### Pair (Two-Element Tuple)

```java
Pair p = new Pair(3.0, 4.0);
double x = p.getX();
double y = p.getY();
```

---

## Operations

All operations return `CollectionProducer` for GPU compilation:

```java
CollectionProducer normalized = normalize(v);
CollectionProducer dot = dotProduct(a, b);
CollectionProducer matrix = matmul(A, B);
```

---

## Hardware Acceleration Setup

`AR_HARDWARE_LIBS` is auto-detected — do not set it manually. `AR_HARDWARE_DRIVER` is optional and best left unset to auto-detect the best available backend. To force a specific backend, set it to `native`, `cl`, `mtl`, or another supported value.

See [CLAUDE.md](../CLAUDE.md) for detailed setup instructions.

---

## Thread Safety

`PackedCollection` is **not thread-safe**. External synchronization is required for concurrent access. For parallel operations, use the computation framework which handles synchronization internally.

---

## Best Practices

### Memory Efficiency

```java
// GOOD: Use zero-copy views
PackedCollection view = buffer.range(shape(100), offset);

// GOOD: Reuse evaluables
Evaluable<?> ev = computation.get();
for (int i = 0; i < 1000; i++) {
    ev.evaluate(inputs[i]);
}

// AVOID: Creating unnecessary copies
PackedCollection copy = new PackedCollection<>(original); // Copies all data
```

### Building Computations

```java
// GOOD: Chain operations (builds efficient graph)
CollectionProducer result = input
    .subtract(input.mean())
    .divide(input.variance().sqrt());

// AVOID: Intermediate evaluations (breaks optimization)
PackedCollection centered = input.subtract(input.mean()).get().evaluate();
PackedCollection result = p(centered).divide(variance).get().evaluate();
```

### Shape Management

```java
// GOOD: Use shape inference
TraversalPolicy inputShape = shape(input);
TraversalPolicy outputShape = inputShape.prependDimension(batchSize);

// GOOD: Validate shapes early
if (a.getShape().getTotalSize() != b.getShape().getTotalSize()) {
    throw new IllegalArgumentException("Shape mismatch");
}
```

---

## Dependencies

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-algebra</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

---

## Related Documentation

- [CLAUDE.md](../../CLAUDE.md) - Development guidelines and hardware setup
- [ML Module](../../engine/ml/claude.md) - Machine learning models and layers
- [Graph Module](../../domain/graph/README.md) - Computation graph and layers
