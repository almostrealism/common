# Hardware Module

The **hardware** module is the foundational layer for hardware-accelerated computation in Almost Realism. It provides abstractions for memory management, operation compilation, and multi-backend execution (CPU, GPU, OpenCL, Metal, and CUDA) with zero-code configuration.

## Table of Contents

- [Overview](#overview)
- [Quick Start](#quick-start)
- [Architecture](#architecture)
  - [Key Components](#key-components)
  - [Backend Packages](#backend-packages)
- [Core Concepts](#core-concepts)
- [Memory Management Patterns](#memory-management-patterns)
  - [Ingesting Data From Outside the Process](#ingesting-data-from-outside-the-process)
- [Environment Configuration](#environment-configuration)
- [Common Usage Patterns](#common-usage-patterns)
- [Performance Optimization](#performance-optimization)
- [Advanced Topics](#advanced-topics)
- [Troubleshooting](#troubleshooting)

## Overview

The hardware module enables:

- **Hardware Acceleration**: Execute computations on CPU, GPU, or specialized accelerators
- **Multi-Backend Support**: OpenCL, Metal, CUDA, and JNI backends with automatic selection
- **Memory Abstraction**: Unified memory interface across heap, off-heap, and device memory
- **Kernel Caching**: Multi-level caching to minimize compilation overhead
- **Zero-Code Configuration**: Control behavior via environment variables
- **Type-Safe Operations**: Strongly-typed producers and computations

## Quick Start

### 1. Environment Setup

Before using any Almost Realism functionality, set the **required** environment variable:

- `AR_HARDWARE_LIBS`: Directory for generated native libraries. **Auto-detected — do not set manually.** Setting this (especially to `/tmp/ar_libs/`) causes permission errors on shared or sandboxed systems.
- `AR_HARDWARE_DRIVER`: Execution backend (optional; best left unset to auto-detect the best available backend). A named token requests a backend that must initialize or the request fails: `native`, `cl`, `mtl`, and `cuda` each name a specific concrete backend, while `cpu` and `gpu` are abstract selectors that resolve to whichever concrete backend the platform provides (`cpu` → JNI on aarch64, OpenCL elsewhere; `gpu` → Metal on macOS, OpenCL elsewhere). `*` (the default when unset) instead performs best-effort auto-detection of the best available backend; outside macOS it tries CUDA first, which is used whenever the CUDA bridge loads and a device is present. The CUDA bridge is built per architecture as `libARCUDA-linux-<arch>.so` by `src/main/cpp/compile-cuda.sh`; only `libARCUDA-linux-aarch64.so` is currently bundled, so on Linux/x86_64 the bridge must be built before CUDA can load.

#### Native access (JDK 24 and later)

The hardware backends load native libraries: the JNI, CUDA and Metal bindings call `System.load`,
and the OpenCL backend (JOCL), ONNX Runtime and SentencePiece load their own. On JDK 24 and later
(JEP 472) a native load from code that was not granted native access prints a "restricted method"
warning, and a future JDK refuses it by default. Granting native access is the job of the
application launcher, not of a library, so an application that embeds this framework passes the
grant to `java` itself:

- **Classpath** (the usual case — the framework ships no `module-info`): pass
  `--enable-native-access=ALL-UNNAMED`.
- **Module path**: name the modules that load native code instead, e.g.
  `--enable-native-access=<module containing the hardware classes>,<JOCL's module>`.
- **`mvn exec:java`**: the program runs inside Maven's own JVM, so put the flag in `MAVEN_OPTS`.

The flag is accepted by every JDK since 17, so it can be added before moving to a newer JDK. The
build's own launchers already pass it: surefire forks (root `pom.xml`), the FlowTree agent and
controller launchers, and the scripts under `engine/ml/scripts` and `studio/compose/scripts`.

### 2. Basic Usage

```java
import org.almostrealism.hardware.HardwareFeatures;
import org.almostrealism.collect.PackedCollection;
import io.almostrealism.relation.Producer;

public class Example implements HardwareFeatures {
    public void run() {
        // Create data
        PackedCollection<?> a = new PackedCollection<>(1000);
        PackedCollection<?> b = new PackedCollection<>(1000);

        // Build computation
        Producer<?> result = multiply(p(a), p(b));

        // Execute (auto-compiles to hardware kernel)
        PackedCollection<?> output = result.get().evaluate();
    }
}
```

### 3. Test Execution

Always set the required environment variable when running tests:

```bash
mvn test
```

## Architecture

```
+---------------------------------------------------------------+
|                      Hardware Module                           |
+---------------------------------------------------------------+
|                                                                |
|  +-------------+        +--------------+                      |
|  |  Hardware   |------->|DefaultComputer|                     |
|  |  (Config)   |        |  (Caching)    |                     |
|  +-------------+        +--------------+                      |
|         |                       |                              |
|         |                       |                              |
|    +----v----------------------------v-----+                  |
|    |     DataContext (per backend)     |                      |
|    +------------------------------------+                     |
|    |  * CLDataContext (OpenCL)          |                     |
|    |  * MetalDataContext (Metal)        |                     |
|    |  * CudaDataContext (CUDA)          |                     |
|    |  * NativeDataContext (JNI)         |                     |
|    |                                    |                     |
|    |  Provides:                         |                     |
|    |  * MemoryProvider (allocation)     |                     |
|    |  * ComputeContext (compilation)    |                     |
|    +------------------------------------+                     |
|                                                                |
|  +------------------------------------------+                 |
|  |         Memory Abstraction                |                 |
|  +------------------------------------------+                 |
|  |  MemoryData <--- MemoryBank              |                 |
|  |      ^              (Collection)          |                 |
|  |      |                                    |                 |
|  |      +---- PackedCollection               |                 |
|  +------------------------------------------+                 |
|                                                                |
|  +------------------------------------------+                 |
|  |      Computation Framework                |                 |
|  +------------------------------------------+                 |
|  |  Producer --> Computation --> Evaluable   |                 |
|  |      |             |             |         |                 |
|  |      |             |             v         |                 |
|  |      |             |      Hardware Kernel  |                 |
|  |      |             |                       |                 |
|  |      +--> OperationList (composition)      |                 |
|  +------------------------------------------+                 |
|                                                                |
+---------------------------------------------------------------+
```

### Key Components

| Component | Purpose | Documentation |
|-----------|---------|---------------|
| **Hardware** | Configuration and initialization | [Hardware.java](src/main/java/org/almostrealism/hardware/Hardware.java) |
| **DefaultComputer** | Compilation and caching coordination | [DefaultComputer.java](src/main/java/org/almostrealism/hardware/DefaultComputer.java) |
| **HardwareFeatures** | Feature interface for building operations | [HardwareFeatures.java](src/main/java/org/almostrealism/hardware/HardwareFeatures.java) |
| **MemoryData** | Hardware-accessible data abstraction | [MemoryData.java](src/main/java/org/almostrealism/hardware/MemoryData.java) |
| **MemoryBank** | Collection of MemoryData in single allocation | [MemoryBank.java](src/main/java/org/almostrealism/hardware/MemoryBank.java) |
| **ByteBufferTransfer** | Precision-aware transfers between serialized buffers | [ByteBufferTransfer.java](src/main/java/org/almostrealism/hardware/mem/ByteBufferTransfer.java) |
| **OperationList** | Composable operation sequences | [OperationList.java](src/main/java/org/almostrealism/hardware/OperationList.java) |
| **PassThroughProducer** | Dynamic input placeholders | [PassThroughProducer.java](src/main/java/org/almostrealism/hardware/PassThroughProducer.java) |

### Backend Packages

The hardware module includes comprehensive implementations for multiple acceleration backends:

| Backend Package | Purpose | Key Classes |
|----------------|---------|-------------|
| **[cl](src/main/java/org/almostrealism/hardware/cl/)** | OpenCL GPU/CPU acceleration | CLDataContext, CLMemoryProvider, CLOperator |
| **[metal](src/main/java/org/almostrealism/hardware/metal/)** | Apple Metal GPU acceleration | MetalDataContext, MetalMemoryProvider, MTLDevice |
| **[cuda](src/main/java/org/almostrealism/hardware/cuda/)** | NVIDIA CUDA GPU acceleration (NVRTC-compiled kernels) | CudaDataContext, CudaMemoryProvider, CudaOperator |
| **[jni](src/main/java/org/almostrealism/hardware/jni/)** | Native C execution via JNI | NativeCompiler, NativeExecution, NativeDataContext |
| **[jvm](src/main/java/org/almostrealism/hardware/jvm/)** | Heap memory, and the pure-Java backend that interprets scopes with no native toolchain ([design](src/main/java/org/almostrealism/hardware/jvm/README.md)) | JVMMemoryProvider, JavaDataContext, JavaComputeContext, JavaExecution |
| **[external](src/main/java/org/almostrealism/hardware/external/)** | Running a compiled operation in a separate OS process, exchanging arguments through file-backed memory | ExternalComputeContext, ExternalInstructionSet, ExternalExecution, ExternalDataDirectory, LocalExternalMemoryProvider |
| **[mem](src/main/java/org/almostrealism/hardware/mem/)** | Memory management abstractions | MemoryProvider, Heap, RAM, Bytes |
| **[ctx](src/main/java/org/almostrealism/hardware/ctx/)** | Context management | AbstractDataContext, AbstractComputeContext |
| **[instructions](src/main/java/org/almostrealism/hardware/instructions/)** | Kernel compilation and caching | InstructionsManager, InstructionSetCompiler |

> **API Documentation:** Comprehensive JavaDoc is available for all 128+ classes in the hardware module. Generate it with `mvn javadoc:aggregate` and view at `target/site/apidocs/index.html`.

### Native Libraries: libMTL and Runtime-Compiled Operations

The Metal backend is backed by a prebuilt native library whose source lives **in this
repository** under [`src/main/cpp`](src/main/cpp):

| Library | Source | Backs |
|---------|--------|-------|
| **libMTL.dylib** | [`src/main/cpp/MTL.cpp`](src/main/cpp/MTL.cpp) | The `native` methods of [`org.almostrealism.hardware.metal.MTL`](src/main/java/org/almostrealism/hardware/metal/MTL.java) — device/queue/buffer/pipeline creation, command-buffer dispatch, autorelease-pool management |

Smaller JNI helpers are not prebuilt: they are `BaseNative` operations whose C source is in
the Java class, compiled at runtime by `NativeCompiler` with the toolchain the JNI backend
uses. The shared-memory and direct-buffer helpers of `org.almostrealism.nio` (`mmap`, buffer
addresses, `malloc`) are compiled this way, and so is `MTLSignaledValue`, which reads the
value an `MTLSharedEvent` has been signaled to (`MTLEvent.isSignaled`) by sending
`signaledValue` through the Objective-C runtime that `libMTL.dylib` has loaded, and
`MTLCompletedHandler`, which registers a Java `Runnable` as a command buffer's completed
handler (`MTLCommandBuffer.addCompletedHandler`) by sending `addCompletedHandler:` with a
clang block the same way. A host without that toolchain cannot read Metal event values, so
its Metal host waits do not poll for command-buffer signals (see
[Completion Wait Latency](#8-completion-wait-latency-metal)), and it registers no completed
handlers, so a finished buffer nobody waits for is drained by the runner's next drain.

`MTL.cpp` is Objective-C++ built against [metal-cpp](https://developer.apple.com/metal/cpp/).
The amalgamated metal-cpp single header is committed as
[`src/main/cpp/Metal.hpp`](src/main/cpp/Metal.hpp), so the build is **self-contained** —
no external metal-cpp installation is required. The library is rebuilt with
[`src/main/cpp/compile.sh`](src/main/cpp/compile.sh) (auto-discovers `JAVA_HOME`); the
resulting `.dylib` is written to `src/main/resources/` and packaged into the
`ar-hardware` jar, from which `MTL` loads it at runtime. At load time, `MTL`
extracts its bundled `libMTL.dylib` resource to a per-process file
(`libMTL-<pid>.dylib`) in the OS temp directory before loading it, so that concurrent
JVMs sharing that directory — such as parallel test forks on one CI machine — never
delete or overwrite the file another process is mid-load on.

**Command-buffer lifecycle (important).** metal-cpp factory methods such as
`MTL::CommandQueue::commandBuffer()` and `MTL::CommandBuffer::computeCommandEncoder()`
return **autoreleased** objects. On a long-lived JNI worker thread (the single-threaded
executor in `MetalCommandRunner`) there is no Objective-C autorelease pool in place, so
without intervention these per-dispatch command buffers and encoders are never reclaimed
and accumulate in the Metal driver until it stalls — fatal for sustained real-time
rendering (thousands of sequential dispatches). `MTL.cpp` therefore implements an
autorelease pool push and pop, which Java reaches only through the `MTLAutoreleasePool`
wrapper: `MTLAutoreleasePool.run(Runnable)` runs a task inside a fresh pool and drains the
pool when the task ends, on the same thread. `MetalCommandRunner` runs every task on its
confined thread through it, so the encoders a task creates drain when the task ends. A
command buffer outlives the task that opens it, so `MTL.commandBuffer(long)` retains it
explicitly and `MTLCommandBuffer.release()` drops that retain once the buffer has completed.
Run any new code path that issues Metal dispatches off this thread through
`MTLAutoreleasePool.run` as well.

## Core Concepts

### MemoryData: Hardware-Accessible Data

`MemoryData` is the fundamental interface for all data that can be transferred to/from hardware accelerators:

```java
PackedCollection<?> data = new PackedCollection<>(1000);
data.setMem(0, 3.14);  // Write to memory
double value = data.toDouble(0);  // Read from memory

// Transfer to GPU (automatic)
Producer<?> p = p(data);  // Wraps as Producer
p.get().evaluate();  // Data transferred to GPU, computation executed
```

**Key Features:**
- Unified interface for heap, off-heap, and device memory
- Zero-copy views via delegation
- Automatic hardware transfer
- Traversal policies for complex layouts

### Memory Copy Between MemoryData Regions

`MemoryData` provides two distinct write surfaces, deliberately named so the
call site tells them apart:

- **`setFrom(...)`** copies the contents of another `MemoryData` (a
  `PackedCollection`, a `Bytes` view, a device-backed tensor, …) into this one.
  Use it for region-to-region moves that never touch a host array.
- **`setMem(...)`** is exposed only on concrete `MemoryDataAdapter`
  implementations and is intentionally narrow: a single-value indexed write
  (`setMem(int, double)` / `setMem(int, float)`). The canonical whole-content
  literal write for a `PackedCollection` reference is
  `PackedCollection.set(int, double...)`. Serialized system-boundary ingest
  should use `read(ByteBuffer)`, which stages the values before the framework
  migrates that staging area to the compute device.

Staging is not the only way values from outside the process reach a device, and
it is not always the right one — see
[Ingesting Data From Outside the Process](#ingesting-data-from-outside-the-process).

```java
PackedCollection source = new PackedCollection(1000);
PackedCollection target = new PackedCollection(1000);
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

> **Why the split:** the recent `setmem-policy-phases` work removed the indexed
> bulk-array and indexed varargs overloads from `MemoryData`, kept only the
> single-value indexed write on `MemoryDataAdapter`, and removed the
> whole-content `setMem(double[])` / `setMem(float[])` overloads from the
> public surface entirely (they remain protected on `MemoryDataAdapter` for
> subclass-internal use, with `PackedCollection.set(int, double...)` as the
> public whole-content literal write). Serialized data enters through
> `MemoryData.read(ByteBuffer)`, and `setFrom` remains the explicit way to
> copy one `MemoryData` into another.

**Using `copy()` (an `Assignment`):**

For a copy that is an operation of its own (a member of an `OperationList`, ordered against the work
around it):

```java
import org.almostrealism.CodeFeatures;

public class MyProcessor implements CodeFeatures {
    public void copyData() {
        Supplier<Runnable> copyOp = copy("my copy", sourceProducer, targetProducer, length);
        copyOp.get().run();  // Execute the copy
    }
}
```

The copy is an `Assignment`, performed by the compute context when both sides are existing collections
and by a kernel otherwise. An `Assignment` writes its whole destination, so `length` must equal the
size of the target; a target producer with more elements is rejected. To write only the first part of
a longer target, copy into a `range(...)` of it. To copy the backing memory of a collection whatever
ordering it reads that memory through, copy between its `PackedCollection.delegate(offset, length)`
views, which read the memory in order.

**Using `into()` Pattern for Evaluated Results:**

```java
// Evaluate producer directly into existing collection (optimizes, like evaluate())
producer.into(destination).evaluate();

// Example: normalize into a separate destination. Every element of the result reads the
// whole input, so the destination must not be the memory of the input
normalize(cp(vector)).into(normalized).evaluate();
```

> **Performance Note:** `setFrom(MemoryData)` is significantly more efficient than element-by-element loops. Use bulk region copies whenever possible; reserve `setMem(int, double)` / `setMem(int, float)` for scalar indexed updates and `set(int, double...)` for whole-content literal writes.

### Assignment: The One Way to Copy or Evaluate Into a Destination

`Assignment` (`org.almostrealism.hardware.computations.Assignment`) is the single operation for
writing into existing memory, whether the value is a computation or other memory:

- **Evaluate a computation into a destination:** `a(destination, value)` (or
  `a(memLength, destination, value)`), which compiles the value with the write into one kernel.
- **Copy memory from one place to another:** `copy(name, source, target, length)` on
  `MemoryDataFeatures`, which creates an `Assignment` of the source to the target.

There is no second copy mechanism. An `Assignment` keeps two direct paths that compile nothing,
and these are what makes a copy as cheap as the memory transfer itself:

- Between two existing collections (both operands are providers), the assignment is a plain memory
  copy performed by the compute context that manages the destination (`Assignment.Runner`, through
  `ComputeContext.copy`), which batches with the surrounding work on a device that owns a command
  stream, and is a direct copy within one memory provider otherwise.
- A constant assigned to a destination in JVM heap memory is written directly on the host, since
  the data is on the host by definition (`AssignmentHeapDestinationTimingTest` measures the
  difference).

Every other assignment is a kernel that writes each element of the value through the destination's
mapping. A copy between `Supplier`s of memory is a kernel too, one shared by every copy of the same
length; prefer collections (or producers) so that the copy can take the direct path and remain
visible to optimization.

### OperationList: Composing Operations

`OperationList` combines multiple operations into a single executable unit:

```java
OperationList ops = new OperationList("Training Step");
ops.add(forwardPass);
ops.add(backwardPass);
ops.add(updateWeights);

// Can compile to single kernel if all ops are Computations
Runnable training = ops.get();
training.run();  // Executes entire sequence
```

**Dual Execution Strategy:**
- **Compiled**: All operations merged into single kernel (fast)
- **Sequential**: Operations executed one-by-one (flexible)

#### CRITICAL: Call optimize() Before get()

When using OperationList with computations that require isolation (like LoopedWeightedSumComputation), you **MUST** call `optimize()` before `get()`:

```java
// CORRECT: Call optimize() before get()
OperationList op = model.getForward().push(input);
op = (OperationList) op.optimize();  // Required for isolation!
Runnable compiled = op.get();
compiled.run();

// INCORRECT: May cause timeouts and massive expression trees!
OperationList op = model.getForward().push(input);
Runnable compiled = op.get();  // Missing optimize() call!
```

`OperationList.enableAutomaticOptimization` is `false` by default. Either:
1. Call `optimize()` explicitly
2. Set `OperationList.enableAutomaticOptimization = true`
3. Use `CompiledModel` which calls `optimize()` internally

See [relation/README.md](../relation/README.md) for Process optimization details.

### PassThroughProducer: Dynamic Inputs

`PassThroughProducer` creates placeholder inputs that allow kernel reuse:

```java
// Create filter with dynamic input
Producer<?> input = v(shape(1000), 0);  // Argument 0: dynamic
MultiOrderFilter filter = highPass(input, c(1000.0), 44100);

// Reuse filter with different data
filter.get().evaluate(data1);
filter.get().evaluate(data2);  // Same kernel, different data
```

`CodeFeatures` provides `x()`, `y()` and `z()` as shorthand for the first three
arguments. They are varargs, so the no-argument form is a call to `x(int... dims)`:

```java
x()             // equivalent to c(value(shape(-1, 1), 0))
y()             // argument 1
z()             // argument 2
x(1000)         // argument 0 with an explicit shape
```

This is the idiomatic way to write a computation over its own arguments, and it is
what makes a graph directly evaluable:

```java
CollectionProducer c = x().sq().add(x().mul(3)).add(1);
Evaluable<PackedCollection> dy = c.delta(x()).get();
dy.evaluate(input);
```

Prefer `x()`/`y()`/`z()` over `v(shape, index)` when the shape is inferred and the
argument is one of the first three; reach for `v(shape, index)` when the shape must
be stated or the index is higher.

**Benefits:**
- Kernel compiled once, reused many times
- No recompilation overhead
- Supports variable-size inputs

### Loop Compilation and Caching

The `Loop` class generates fixed-iteration for-loops in compiled code. Each `Loop.get()` call compiles to native code, and **compilation results are cached by the instruction caching system**.

```java
import org.almostrealism.hardware.computations.Loop;

// Create a loop that repeats 10 times
Computation<Void> update = updateWeights();
Loop loop = new Loop(update, 10);

// First call: compiles to native code (slow)
Runnable compiled = loop.get();

// Execute the compiled loop (fast)
compiled.run();
```

**Caching Behavior:**
- The same `Loop` instance reuses its compiled code on subsequent `get()` calls
- Different `Loop` instances with identical inner operations may share cached kernels via instruction caching
- Nested loops (Loop containing Loop) compile to nested for-loops in native code

**Generated Code Structure:**
```c
void loop_x10() {
    for (int loop_i = 1; loop_i < 10; loop_i += 1) {
        // Inner computation
        update();
    }
}
```

### Instruction Caching

Kernel reuse is automatic. Every compiled operation carries a structural signature
(derived from its type, shapes, and input structure - not data values), and operations
that share both signature and `ComputeContext` reuse the same compiled kernel with
their own argument bindings:

```java
// First evaluation: compiles the kernel
multiply(cp(data1), c(2.0)).get().evaluate();

// A structurally-identical computation in the same context
// reuses the compiled kernel (argument substitution only)
multiply(cp(data2), c(2.0)).get().evaluate();
```

**Performance Impact:**
- First call: ~100ms (compilation)
- Subsequent calls: ~0.01ms (substitution only)

See [docs/INSTRUCTION_CACHING.md](docs/INSTRUCTION_CACHING.md) for the caching architecture.

## Memory Management Patterns

The hardware module implements sophisticated memory management strategies to minimize allocation overhead, enable zero-copy operations, and automatically handle cross-provider transfers.

### Ingesting Data From Outside the Process

Values that enter the process from outside it — a checkpoint, a serialized
message, a reference dump, a capture callback — reach a device by one of two
routes. They are not interchangeable, and the choice belongs to the call site.

**Staging.** Allocate from a host provider, write through the allocation's own
buffer, and wrap the result:

```java
MemoryProvider<? extends RAM> provider =
        Hardware.getLocalHardware().getNativeBufferMemoryProvider();
RAM mem = provider.allocate(count);
ByteBuffer staging = ((DirectMemory) mem).asByteBuffer();
// ... fill staging, converting precision with ByteBufferTransfer if needed ...
new PackedCollection(shape, shape.getTraversalAxis(), Bytes.of(mem, count), 0);
```

`ByteBufferTransfer` converts between FP32 and FP64 on the way in, so this route
is the one to use when the source's element width differs from the provider's.
`NativeBufferIngestTest` is the worked example. Note that
`getNativeBufferMemoryProvider()` does **not** always return a host-side
provider: when `AR_HARDWARE_NATIVE_DIRECT_BUFFERS` is off it returns the data
context's own provider, and the staged values are then device-resident
immediately — which is the wrong answer if the consuming device is not yet known.

**Reference.** Implement `Memory` over the source and let the framework migrate
it when a kernel first requires it. Nothing is materialized on the host and
nothing reaches a device until something actually reads it. `CollectionDataMemory`
and `MappedCollectionDataMemory` (in `engine/ml`) are the worked example: they
serve read-only values still in the file they were written to straight out of a
`FileMapping`. Migration is generic rather than
special-cased: it keys off `MemoryData.isReadOnly()`, which reads through to the
provider, so any read-only provider participates.

The host-accessible RAM implementations themselves live in
[`org.almostrealism.nio`](src/main/java/org/almostrealism/nio/package-info.java) —
`NativeBuffer` (a direct `ByteBuffer`, in either private or shared-memory mode)
and `NativeMemory` (a JNI `malloc` pointer). `NativeMemoryProvider.registerAdapter`
adapts a foreign `Memory` into a `NativeBuffer` for cross-provider access.

Prefer reference over staging when the values are already in memory the process
owns and a copy would be pure overhead; prefer staging when a precision
conversion is required or when the source buffer cannot outlive the collection.

### Zero-Copy Delegation

`MemoryDataAdapter` enables zero-copy views into existing memory through delegation:

```java
// Original memory block
PackedCollection<?> original = new PackedCollection<>(10000);

// Zero-copy view of elements 100-200 (no data copied)
MemoryData view = new Bytes(100, original, 100);

// Modifications to view affect original
view.setMem(0, 42.0);  // Also modifies original at offset 100
```

**Use Cases:**
- Reshaping collections without copying
- Extracting subarrays for operations
- Implementing sliding windows over data streams

**Safety Constraints:**
- Delegation depth limited to 25 levels
- Circular references prevented automatically
- Bounds checking enforced

### Thread-Local Arena Allocation (Heap)

`Heap` provides thread-local arena allocation for temporary memory:

```java
// Create heap for temporary allocations
Heap heap = new Heap(10000);
heap.use(() -> {
    // Temporary allocations come from heap (fast)
    Bytes temp1 = Heap.getDefault().allocate(100);
    Bytes temp2 = Heap.getDefault().allocate(50);

    // Use temporaries...

    // Auto-destroyed when scope exits
});
```

**Benefits:**
- Single large allocation instead of many small ones
- Automatic cleanup via staged allocation
- Thread-local default heap for implicit usage

**Staged Allocation:**

```java
Heap.stage(() -> {
    // Allocations in stage 1
    Bytes temp1 = Heap.getDefault().allocate(100);

    Heap.stage(() -> {
        // Nested stage 2
        Bytes temp2 = Heap.getDefault().allocate(50);
        // temp2 destroyed on exit
    });

    // temp1 still valid here
});
// All stage allocations destroyed
```

### GC-Integrated Native Memory

`HardwareMemoryProvider` integrates native memory with Java's garbage collector:

```java
// When Java object is GC'd, native memory is automatically freed
RAM memory = provider.allocate(1000);
// NativeRef (phantom reference) created automatically

memory = null;  // Only reference lost
System.gc();    // Eventually: native memory freed automatically
```

**How It Works:**
1. Allocation creates `NativeRef` (phantom reference) tracking address/size
2. Reference registered with `ReferenceQueue`
3. Background threads monitor queue for GC'd objects
4. Native memory freed when reference appears in queue

For the full lifecycle — including the off-heap budget and its enforcement, the exact
use-after-free race `KernelMemoryGuard` closes (and the ones it does not), and how this
interacts with kernel dispatch — see
[docs/internals/native-runtime-lifecycle.md](../../docs/internals/native-runtime-lifecycle.md).

**Leak Detection:**

```java
// If memory not destroyed, allocation stack trace preserved
RAM leaked = findLeakedMemory();
for (StackTraceElement frame : leaked.getAllocationStackTrace()) {
    System.err.println("  at " + frame);
}
// Output shows exact allocation location
```

**Configuration:**

```bash
# Enable/disable allocation tracking
export AR_HARDWARE_ALLOCATION_TRACE_FRAMES=16  # Capture 16 frames (default)
export AR_HARDWARE_ALLOCATION_TRACE_FRAMES=0   # Disable (production)

# Enable/disable warnings
export AR_HARDWARE_MEMORY_WARNINGS=true
```

### Memory Versioning

`MemoryDataAdapter` caches memory versions for different providers:

```java
MemoryData data = new Bytes(1000);

// Allocate on CPU provider
data.reallocate(cpuProvider);  // Allocates + copies

// Switch to GPU provider
data.reallocate(gpuProvider);  // Allocates GPU, keeps CPU version

// Switch back to CPU
data.reallocate(cpuProvider);  // Reuses cached CPU version (fast!)
```

**Benefits:**
- Eliminates redundant transfers when switching providers
- Cached versions reused automatically
- Transparent to calling code

### Argument Aggregation

`MemoryDataArgumentMap` automatically aggregates small memory arguments:

```java
// Without aggregation: 3 separate kernel arguments
kernel.execute(cpuMem1, cpuMem2, cpuMem3);  // 3 CPU->GPU transfers

// With aggregation (automatic):
// All 3 arguments packed into single buffer
// kernel.execute(aggregatedBuffer);  // 1 CPU->GPU transfer
```

**Aggregation Rules:**
- Enabled by default (`AR_HARDWARE_ARGUMENT_AGGREGATION=true`)
- Folds only when the kernel needs it: a compute context that reports an argument limit (`ComputeContext.getArgumentLimit()`; Metal reports `MetalOperator.MAX_ARGUMENTS`, 29 — its 31-entry buffer table less the offsets and sizes bound after the last argument) folds nothing for a kernel whose structural argument bound fits it. The bound is the number of leaf positions of the operation's `Process` tree plus the output, plus the arguments each position obtains while its scope is prepared for a value that is not one of its inputs (`ScopeLifecycle.getScopeArgumentCount`: a derivative's target, the collections an ordering binds, `TraversalOrdering.getArgumentCount`, or the arguments of the components a node prepares along with itself — a switch's branches, dependent lifecycles, the producers an adapter wraps — as `ScopeLifecycle.getPreparedArgumentBound` counts them), counted before any de-duplication, so it is fixed by the structure the signature encodes and every operation sharing a compiled kernel reaches the same decision. The arguments the kernel structure resources (series cache, traversal operations) add while a fitting kernel is generated are not leaves, so they are kept within the room the bound leaves under the limit (`AcceleratedOperation.getArgumentAllowance`, applied by `CompiledKernelStructureContext.prepareResources`); an expression that does not fit is compiled without reordering. A kernel whose bound exceeds the limit folds every eligible argument, as does every kernel on a context with no known limit (the native backend). The decision is `ComputeContext.fitsArgumentLimit`, applied in `AcceleratedOperation.createArgumentMap`
- Only aggregates memory from non-kernel providers
- Respects a size threshold: a root of at most `maxAggregateLength` elements (default 1024) is eligible
- Root delegates grouped to minimize copies
- Each root occupies, and is copied by, its physical backing length (`getDelegatedLength()`), not its logical `getMemLength()` — the two differ for a root read through a compact, sparse or gather `TraversalOrdering`
- The copies around each dispatch are limited by what the compiled `Scope` itself reads and writes (`Scope.containsRead` / `Scope.containsAssignment`), never by anything the computation declares: only a slice the kernel may write is copied back (`getWrittenSlices`); a read-only slice the kernel does not write is copied in once; and a slice the kernel does not read (`getReadSlices`) is not copied in by a dispatch that does not copy it back. A slice that is copied back keeps its copy-in even when unread, because the copy-back moves the whole slice and the kernel is not known to write every element of it. A scope whose reads or writes cannot be enumerated copies every slice in both directions: a metric, or a call of anything but one of the scope's required scopes. Every kernel scope is built from structured content (statements, declarations, child scopes, loops and branches), so nothing else is opaque; a plain call of a required scope (`Method.isCallOf`) is read through like any other scope

**Configuration:**

```bash
# Enable/disable argument aggregation
export AR_HARDWARE_ARGUMENT_AGGREGATION=true   # Default

# Include off-heap memory in aggregation
export AR_HARDWARE_OFF_HEAP_AGGREGATION=false  # Default

# Max root size for aggregation (elements)
export AR_HARDWARE_AGGREGATE_MAX=1024          # Default
```

### Memory Replacement for Kernels

`MemoryReplacementManager` handles three-phase memory substitution:

```java
MemoryReplacementManager mgr = new MemoryReplacementManager(
    context,
    context.getDataContext().getKernelMemoryProvider(),
    (size, atomic) -> new Bytes(size, atomic)
);

// Process arguments: stages memory from other providers in temporaries on the kernel's provider
Object[] kernelArgs = mgr.processArguments(originalArgs);

// Phase 1: Prepare - copy into the temporaries, chained on the prior work
Semaphore prepared = Submittable.submit(mgr.getPrepareOperations(), dependsOn);

// Phase 2: Execute the kernel with the replaced arguments, chained on the copies
Semaphore done = kernel.execute(kernelArgs, prepared);

// Phase 3: Postprocess - copy results back, chained on the kernel
Submittable.submit(mgr.getPostprocessOperations(), done);
```

Every copy runs through the context's `copy`, so the context chooses how it is performed and
ordered. Read-only memory is copied in but never back out, and its copy is issued at once
(`Submittable.unordered()`): nothing writes it and its temporary belongs to this invocation alone,
so the copy cannot conflict with the work the kernel depends on, while its completion still covers
that work.

Memory the kernel only reads is not copied back either, whatever its provider allows. The
instructions compiled for a kernel record which of its arguments the compiled scope may write: the
`ScopeInstructionsManager` reads `Scope.getWrittenArguments()` off the scope it compiles, and every
operation dispatching those instructions, the one that compiled them or one reusing them, asks it
(`ComputableInstructionSetManager.isArgumentWritten`). The replacement manager registers a
copy-back only for a staged root that one of those arguments views — the rule the aggregate
follows for its slices. Copying back memory the kernel left alone would move nothing but a stale
copy, on the host for memory the kernel's context cannot reach, after the kernel and ahead of
everything ordered after the operation, and it would overwrite whatever was written to the source
meanwhile. A cell graph on Metal that reads decoded audio samples from native memory, for example,
stages the samples in for every dispatch but no longer copies them back out. Until the scope is
compiled, and for an operation with no compiled scope to consult, every argument counts as
written.

A kernel can both fold small arguments into an aggregate and stage an argument from another
provider, as a cell graph on Metal does when it reads audio samples decoded into native memory.
The two move disjoint memory (the aggregate is allocated on the kernel's provider, so it is never
staged), and `AcceleratedOperation.apply` orders each group of copies after only what it depends
on: both groups of copy-ins after the work the dispatch depends on, both groups of copy-outs after
the kernel, with the kernel and the operation's completion covering both. A host copy of native
memory chained on a queued Metal copy would commit the open command buffer to wait for it, and a
Metal copy chained on that host copy would then open another, so ordering one group behind the other
splits every such dispatch into several command buffers; ordered independently, the aggregate
copies and the kernel share one.

**Root Delegate Grouping:**

```java
MemoryData root = new Bytes(10000);
MemoryData view1 = root.range(0, 100);    // Offset 0
MemoryData view2 = root.range(500, 200);  // Offset 500

// Both views share root -> Single temp allocation
// Temp covers min offset (0) to max offset (700)
// Only 700 bytes allocated instead of 300
```

### Best Practices

**Use Delegation for Views:**
```java
// GOOD: Zero-copy view
MemoryData subset = original.range(start, length);

// AVOID: Copying data
MemoryData subset = new Bytes(length);
subset.setFrom(0, original, start, length);
```

**Use Heap for Temporaries:**
```java
// GOOD: Arena allocation
Heap.stage(() -> {
    Bytes temp = Heap.getDefault().allocate(100);
    // Use temp...
});

// AVOID: Individual allocations
Bytes temp = new Bytes(100);
// ... use temp ...
temp.destroy();
```

**Leverage Argument Aggregation:**
```java
// Aggregation happens automatically when:
// 1. Multiple small arguments (<1MB each)
// 2. From non-kernel provider (e.g., CPU -> GPU)
// 3. AR_HARDWARE_ARGUMENT_AGGREGATION=true

// No code changes needed - just configure environment
export AR_HARDWARE_ARGUMENT_AGGREGATION=true
```

**Explicit Cleanup for Long-Lived Objects:**
```java
// GC integration handles most cases, but for long-lived objects:
MemoryData data = new Bytes(largeSize);
try {
    // Use data...
} finally {
    data.destroy();  // Explicit cleanup
}
```

## Environment Configuration

### Required Variables

```bash
# AR_HARDWARE_LIBS is auto-detected — do not set manually
```

### Backend Selection

`AR_HARDWARE_DRIVER` is optional and best left unset to let the system auto-detect the best available backend for your system. Set it only if you need to force a specific backend:

```bash
# CPU Backends (optional overrides)
export AR_HARDWARE_DRIVER=native  # JNI (fast CPU execution)
export AR_HARDWARE_DRIVER=cpu     # Abstract CPU (auto-selects)
export AR_HARDWARE_DRIVER=java    # Pure-Java interpreter (no native toolchain; never a default)

# GPU Backends (optional overrides)
export AR_HARDWARE_DRIVER=cl      # OpenCL (cross-platform GPU)
export AR_HARDWARE_DRIVER=mtl     # Metal (Apple Silicon GPU)
export AR_HARDWARE_DRIVER=cuda    # CUDA (NVIDIA GPU, Linux)
export AR_HARDWARE_DRIVER=gpu     # Abstract GPU (auto-selects)

# Multi-Backend (optional override)
export AR_HARDWARE_DRIVER=cl,native  # OpenCL + JNI; both must initialize

# Explicit auto-select
export AR_HARDWARE_DRIVER=*
```

### Precision Configuration

```bash
# Use 32-bit floats (faster GPU execution)
export AR_HARDWARE_PRECISION=FP32

# Use 64-bit doubles (default, higher precision)
export AR_HARDWARE_PRECISION=FP64
```

### Memory Configuration

```bash
# Maximum memory allocation (precision.bytes() * 2^SCALE * 64MB)
# With FP32 (4 bytes): scale 4 = ~4GB, scale 6 = ~16GB, scale 7 = ~32GB
export AR_HARDWARE_MEMORY_SCALE=4   # ~4GB (default, FP32)
export AR_HARDWARE_MEMORY_SCALE=6   # ~16GB (FP32)
export AR_HARDWARE_MEMORY_SCALE=7   # ~32GB (FP32)

# Memory location (OpenCL only)
# Only `device` selects OpenCL device allocation in CLMemoryProvider.
# `host`, `heap`, and `delegate` are still recognized as inputs but all
# allocate on the device (a warning is logged); `heap` additionally keeps
# the OpenCL `volatile` kernel-argument qualifier enabled via
# Hardware.isMemoryVolatile(). See CLMemoryProvider Javadoc for the
# full statement.
export AR_HARDWARE_MEMORY_LOCATION=device   # OpenCL device memory (the only honored value)

# Shared memory between host kernels and an accelerator.
# Unset (the default): enabled when Metal is selected. Host kernels then allocate
# from Metal's memory, and every backend uses FP32. CUDA is not shared by default,
# even on a device integrated with the host whose managed memory host code can
# address; `enabled` shares it there. Set explicitly to override the decision.
export AR_HARDWARE_SHARED_MEMORY=disabled

# Enable the NIO shared-memory bridge (Apple Silicon unified memory)
export AR_HARDWARE_NIO_MEMORY=true

# Keep released CUDA buffers (64 KB or less, the per-evaluation results of short dispatches) for
# reuse instead of freeing them immediately. On by default; set AR_HARDWARE_ALLOCATION_CACHE to
# disabled to turn it off (like every enabled/disabled flag, it rejects true/false). Reuse avoids
# the cost of repeatedly allocating and freeing native memory
# (freeing synchronizes the device) that a workload such as a training loop otherwise pays on
# every step, at the cost of holding the cached memory against the reservation (freed when an
# allocation would exceed it). Larger released buffers are always freed at once and allocated
# fresh; when off, every released buffer is.
export AR_HARDWARE_ALLOCATION_CACHE=disabled   # CUDA released-buffer reuse (on by default)
```

### Development vs Production

**Development (Fast Compilation, Easy Debugging):**
```bash
# AR_HARDWARE_LIBS is auto-detected — do not set manually
export AR_HARDWARE_PRECISION=FP64
# AR_HARDWARE_DRIVER left unset to auto-detect the best available backend
```

**Production GPU (Maximum Performance):**
```bash
# AR_HARDWARE_LIBS is auto-detected — do not set manually
export AR_HARDWARE_DRIVER=gpu
export AR_HARDWARE_PRECISION=FP32
export AR_HARDWARE_MEMORY_SCALE=6
export AR_HARDWARE_MEMORY_LOCATION=device
```

## Common Usage Patterns

### Pattern 1: Feature Interface Mixin

```java
public class MyProcessor implements HardwareFeatures {
    public void process() {
        // All HardwareFeatures methods available
        Producer<?> a = cp(data1);
        Producer<?> b = cp(data2);
        Producer<?> result = multiply(a, b);

        result.get().evaluate();
    }
}
```

### Pattern 2: Cached Operations

```java
public class FilterBank implements HardwareFeatures {
    public Producer<?> lowpass(Producer<?> input) {
        // Structurally-identical filters share one compiled kernel
        // automatically (signature-based instruction caching)
        return lowPass(input, c(1000.0), 44100);
    }
}
```

### Pattern 3: Pre-Allocated Output

```java
// Avoid repeated allocation in loops
PackedCollection<?> output = new PackedCollection<>(1000);

for (int i = 0; i < iterations; i++) {
    computation.get()
        .into(output.traverseEach())
        .evaluate(input);

    // Process output...
}
```

### Pattern 4: GPU/CPU Switching

```java
OperationList gpuOps = new OperationList("GPU Phase");
gpuOps.setComputeRequirements(List.of(ComputeRequirement.GPU));
gpuOps.add(heavyComputation);

OperationList cpuOps = new OperationList("CPU Phase");
cpuOps.setComputeRequirements(List.of(ComputeRequirement.CPU));
cpuOps.add(lightComputation);

// Execute with proper backends
gpuOps.get().run();  // On GPU
cpuOps.get().run();  // On CPU
```

### Pattern 5: MemoryBank for Batch Operations

```java
// Single allocation for 1000 vectors
MemoryBank<Vector> vectors = Vector.bank(1000);

// Populate
for (int i = 0; i < 1000; i++) {
    vectors.get(i).setX(i);
}

// Transfer entire bank to GPU as single operation
Producer<?> p = cp(vectors);
computation.get().evaluate();
```

## Performance Optimization

### 1. Use Instruction Caching

```java
// BAD: Recompiles every time
for (int i = 0; i < 1000; i++) {
    multiply(v1, v2).get().evaluate();
}

// GOOD: Compile once, reuse 1000 times
Evaluable<?> cached = multiply(v1, v2).get();
for (int i = 0; i < 1000; i++) {
    cached.evaluate();
}
```

Even when an `Evaluable` is rebuilt, signature-based instruction caching avoids
recompiling structurally-identical operations - but holding onto the compiled
`Evaluable` also avoids the (cheaper) cache lookup and argument setup.

### 2. Use PassThroughProducer for Kernel Reuse

```java
// BAD: Bakes data into kernel
Producer<?> static = multiply(cp(data), c(2.0));
static.get().evaluate();  // Can't reuse with different data

// GOOD: Dynamic input allows reuse
Producer<?> dynamic = multiply(v(shape(1000), 0), c(2.0));
dynamic.get().evaluate(data1);
dynamic.get().evaluate(data2);  // Same kernel, different data
```

### 3. Minimize Memory Transfers

```java
// BAD: Multiple transfers
PackedCollection<?> a = new PackedCollection<>(1000);
operation1.get().into(a.traverseEach()).evaluate();
PackedCollection<?> b = new PackedCollection<>(1000);
operation2.get().into(b.traverseEach()).evaluate();

// GOOD: Compose on GPU
OperationList composed = new OperationList();
composed.add(operation1);
composed.add(operation2);
composed.get().run();  // Single transfer of final result
```

### 4. Choose Appropriate Backend

```java
// Sequential operations -> CPU
if (count == 1) {
    op.setComputeRequirements(List.of(ComputeRequirement.CPU));
}

// Parallel operations -> GPU
if (count > 1000) {
    op.setComputeRequirements(List.of(ComputeRequirement.GPU));
}
```

### 5. Use MemoryBank for Batch Data

```java
// BAD: Individual allocations
for (int i = 0; i < 1000; i++) {
    PackedCollection<?> v = new PackedCollection<>(3);
    // 1000 separate GPU buffers
}

// GOOD: Single bank allocation
MemoryBank<PackedCollection<?>> bank =
    new MemoryBankAdapter<>(1000, 3, ...);
// 1 GPU buffer, 1000 elements
```

### 6. Diagnose Command-Buffer Batching (Metal)

On Metal, dispatches batch into a shared command buffer until something on the host
waits for a result, which commits the buffer on demand. A sustained workload committing
every few dispatches (instead of every few hundred) has had its batching collapsed by
synchronous waits. `MetalCommandRunner` partitions its commit count by cause and records
every commit-forcing wait against the operation that was waited, so the collapse can be
measured and attributed directly.

See [docs/COMMIT_ATTRIBUTION.md](docs/COMMIT_ATTRIBUTION.md) for the measurement pattern
and how to interpret the results.

### 7. Dispatch Hand-Off Latency (Metal)

`MetalCommandRunner` encodes every dispatch on one confined thread (`ConfinedExecutor`),
while the dispatching thread waits for the encoding to finish. Encoding a small kernel takes
a few microseconds, which is less than the scheduler takes to wake a parked thread. A
workload of many small kernels would therefore spend a large share of its host time on
those wake-ups. To avoid that, both threads poll for each other for a short window (the
executor's `HandOffWindow`) before parking, so dispatches issued back to back pass between
them without either thread being descheduled. A longer pause still parks both threads.

```bash
# Hand-off polling window in microseconds (default 50). 0 parks at once.
export AR_HARDWARE_METAL_HANDOFF_SPIN=50
```

The window does not change which thread a task runs on, the order tasks run in, or how
failures and interrupts reach the caller. It only changes how soon each side notices the
other.

### 8. Completion Wait Latency (Metal)

A host wait for a Metal dispatch (`MetalSemaphore.waitFor()`, which is how every evaluation
whose result the host reads ends) has to learn that the GPU has finished the dispatch's command
buffer. The buffer's last command, the signal of the runner's timeline event, is visible to the
host as soon as the GPU executes it, while Metal reports the buffer's completion tens of
microseconds later (about 45 microseconds later, on average, for the small kernels of a
synchronous loop measured on an M1 Ultra). `MetalCommandRunner.complete` therefore polls the
timeline for that signal for a bounded window before it waits for the completion report, and
drains the buffer as soon as the signal arrives. For a workload that waits for each small kernel
in turn, that is a large share of every round trip: `MatrixMathTests#sumPowers`, 300,000
synchronous dispatches, ran in 71 seconds instead of 88 on that machine.

```bash
# Completion polling window in microseconds (default 1000). 0 waits for the completion report.
export AR_HARDWARE_COMPLETION_SPIN=1000
```

The window, and the decision to poll before blocking, belong to `SubmissionStream`
(`completionSpinMicros`, `pollForCompletion`), not to Metal: every accelerator API offers both a
non-blocking reading of finished work and a blocking wait (CUDA's `cuEventQuery` beside
`cuEventSynchronize`, which `CUEvent.isComplete()` and `CUEvent.synchronize()` already wrap;
OpenCL's `CL_EVENT_COMMAND_EXECUTION_STATUS` beside `clWaitForEvents`). A stream polls once it
overrides `canPollCompletion()` to say it can read its device's progress and `hasReached(ordinal)`
to read it; the Metal runner is the only one that does so far, and it alone decides when its
reading can be trusted, as below.

The signal settles a wait only when it cannot be confused with a failure: the buffer waited
for must be the one closed most recently, so no later buffer can have released the timeline
past it, it must not be reported as failed, and every buffer committed before it must have
completed without a failure. Otherwise the wait falls back to the completion report, as it
does when the GPU takes longer than the window, and a buffer still waiting for a host-signaled
bridge is not polled for at all. Either way, the buffer's completion callbacks have run on the
runner's thread when the wait returns. A waiting thread occupies its core while it polls, and a
GPU whose host polls rather than blocks may be held at a lower performance state. The gain is
therefore largest when each wait covers a single small kernel; a per-sample audio loop whose
waits each cover fifteen dispatches measured the same with polling as without it, and no
workload measured was slower. `MetalCommandRunner.getSignalCompletionCount()` reports how many
waits the signal settled.

Polling needs the timeline's current value, which the host reads with `MTLSignaledValue`, a
JNI operation compiled at runtime (see [Native Libraries](#native-libraries-libmtl-and-runtime-compiled-operations)).
A runner created on a host that cannot compile it, for want of the C toolchain the JNI backend
uses, logs why once and waits for every buffer's completion report, as with a window of 0.
Polling the command buffer's status is no substitute for the signal: on the machine above, a
buffer's status reported it completed later than a blocked `waitUntilCompleted` returned.

### 9. Lanes per Work Item (Metal)

A generated kernel assigns one thread to each work item, the right shape for a CPU, where a
thread reads its work item's data from one address to the next. On a GPU the threads of a SIMD
group execute together, so a reduction over a long run of contiguous elements, such as the dot
product of each row of a matrix-vector product, leaves every thread of the group reading a
different row: each load touches as many cache lines as there are threads, and only as many
threads exist as there are rows.

A compute context can instead assign several lanes to each work item:
`ComputeContext.getLaneCount()` is 1 by default, and the SIMD group width of the device (32 on
Apple GPUs) for Metal. A looped `WeightedSumComputation` whose group runs along a dimension that
is contiguous in both of its operands is then compiled, when it is a kernel of its own, so that
lane `l` of `L` sums members `l, l + L, l + 2L, ...` (adjacent lanes reading adjacent addresses)
and the SIMD group sum (`LaneSum`, rendered as `metal::simd_sum`) totals the lanes. The loop
takes only the steps in which every lane has a member, so its indices need no bounds wrapping;
the members after the last such step seed the accumulators of the lanes they fall to.

The kernel's root `Scope` declares its lanes (`Scope.getLaneCount()`), and a scope with lanes is
never absorbed into another kernel. The `MetalProgram` compiled from the kernel records its lanes
(`MetalProgram.getLaneCount()`) and refuses a pipeline whose SIMD groups have a different width.
`MetalOperator` dispatches that many threads for every work item of the program, in
one-dimensional threadgroups of `LANED_THREADGROUP_THREADS` threads, and the kernel opens by
declaring `global_id` and `global_count` as the work item and the count of work items, exactly as
every other kernel receives them, so none of its index arithmetic changes. The native, OpenCL and
CUDA contexts report one lane and compile the same computations as before.

For the dense step of a rate population over an 11,751-type connectome (`CellTypeRateModelTest`,
a 552 MB FP32 matrix), a step took 836 microseconds instead of 3,211 on an M1 Ultra, and the
10,000-step stability run 9.3 seconds instead of 32.7.

### 10. Waits Between Command Buffers (Metal)

`MetalCommandRunner` orders a dispatch after one in an earlier command buffer by encoding a GPU
wait for that dispatch's timeline value. It does so only while the earlier buffer may still be
running: once a host wait has seen the buffer complete and drained it, the dependency is
honored with no command at all. A wait for a value already reached does not hold the GPU back,
but encoded between two dispatches it splits the buffer's work. On an M1 Ultra, a buffer of 32
dependent single-thread kernels took about 350 microseconds to commit and complete, and about
815 with one such wait in its middle.

Every loop that waits once per step and chains its next step on the last completion
(`ModelOptimizer` is one) used to pay that in every step, for each dependency of the new step on
the one before it, including the earlier value a merged completion carries
(`MetalSemaphore.getPriorBufferValue()`). With the waits left out,
`SyntheticDenseTrainingTest#denseClassification`, 60,000 steps of about 46 dispatches each, ran in
46 seconds instead of 59 on that machine. `getOrderingWaitCount()` reports the waits a runner
still encodes and `getFinishedDependencyCount()` the dependencies it honored without one.

### 11. Issuing a Dispatch on the Thread That Applies It

`AcceleratedOperation.apply` registers the listener that issues a dispatch with the invocation's
`AcceleratedProcessDetails` (`whenReady`), and every caller then waits in `awaitReady()` until
that listener has run. When the arguments are already in hand as the listener is registered,
which is the usual case, the waiting thread runs the listener itself and nothing is handed to the
compute context's executor. Handing it over as well cost every dispatch a task that woke a pool
thread, and, whenever that thread took the listener first, parked the caller until the pool
thread had issued the dispatch and woken it again. The executor still runs the listeners when
the last argument is delivered later on another thread, since the caller may already be blocked,
for a caller that arrives interrupted, and for a listener registered after a caller has already
entered `awaitReady()`, which has no waiter left to run it. If the executor refuses any of these
hand-offs while no hand-off it accepted earlier is still queued to run them, the listeners are
settled as failed, so `awaitReady()` reports the refusal instead of
waiting forever and `whenReadyFailed` handlers release what the dispatch held. When the executor
fails to accept a hand-off for any other reason after a caller has entered `awaitReady()`, the
listeners are settled with that failure in the same way before it is rethrown.

On an M1 Ultra, `SyntheticDenseTrainingTest#denseClassification` (60,000 steps of about 46
dispatches each, many of them nested argument evaluations) ran in 40.0 seconds instead of 44.0
on Metal, and in 35.5 instead of 38.3 on the native backend.

## Advanced Topics

### Custom ComputeRequirements

```java
// Stack-based requirements
DefaultComputer computer = Hardware.getLocalHardware().getComputer();

computer.pushRequirements(List.of(ComputeRequirement.GPU));
try {
    // All operations in this block prefer GPU
    operation.get().run();
} finally {
    computer.popRequirements();
}
```

### Shared Memory (Apple Silicon)

```bash
# Enable unified memory between Metal and JNI
export AR_HARDWARE_DRIVER=*
export AR_HARDWARE_NIO_MEMORY=true

# JNI now shares memory with Metal GPU
# Zero-copy data sharing between CPU and GPU operations
```

`Hardware.getNativeBufferMemoryProvider()` returns the provider that backs
this bridge. When `AR_HARDWARE_NIO_MEMORY` is set, the provider is created
up front and is always a direct-buffer (named shared memory) provider. When
it is not set, the provider is created lazily on first use and honors
`AR_HARDWARE_NATIVE_DIRECT_BUFFERS` (the default is direct; set it to
`disabled` to use JNI malloc for staging allocations). The system warns at
startup if shared memory is requested but `AR_HARDWARE_NATIVE_DIRECT_BUFFERS`
is disabled, because named shared memory between backends requires direct
buffers and the disable will be ignored wherever the shared bridge provides
memory.

### Profiling

```java
OperationProfile profile = new DefaultProfile();
Hardware.getLocalHardware().assignProfile(profile);

// Run operations...
computation.get().run();

// Analyze timing
System.out.println("Total: " + profile.getTotalTime());
System.out.println("Compilation: " + profile.getCompilationTime());
System.out.println("Execution: " + profile.getExecutionTime());

Hardware.getLocalHardware().clearProfile();
```

### Depth Limits

```bash
# Control maximum OperationList nesting
export AR_HARDWARE_MAX_DEPTH=1000
```

Or programmatically:
```java
Hardware.getLocalHardware().setMaximumOperationDepth(1000);

// Deep lists can be flattened
OperationList deep = ...;
if (deep.getDepth() > 500) {
    deep = deep.flatten();
}
```

## Troubleshooting

### Error: NoClassDefFoundError

**Cause:** The auto-detected native library directory is not writable.

**Solution:** Ensure the default directory (see `SystemUtils.getExtensionsPath()`) is writable. Do not override `AR_HARDWARE_LIBS` manually unless absolutely necessary.

### Slow First Execution

**Cause:** Kernel compilation overhead on first run.

**Expected:** First execution takes 100-1000ms, subsequent executions take 1-10ms.

**Solution:** Reuse compiled `Evaluable`s; signature-based instruction caching amortizes compilation across structurally-identical operations automatically.

### OperationList Not Compiling

**Cause:** Mixed Computation and non-Computation operations.

**Check:**
```java
boolean canCompile = ops.isComputation();
System.out.println("Compilable: " + canCompile);
```

**Solution:** Separate compiled and non-compiled operations.

### GPU Out of Memory

**Cause:** Insufficient GPU memory allocation.

**Solution:**
```bash
# Increase memory scale
export AR_HARDWARE_MEMORY_SCALE=6  # ~16GB (FP32)
```

The only honored memory location value today is `device`. `host`, `heap`, and
`delegate` are still recognized as inputs but all behave as `device` (see
`CLMemoryProvider` Javadoc); they do not move buffers off the device.

Every `AR_HARDWARE_` setting is read as a **system property first**, and only then
from the environment. Exporting it works when the process inherits the environment,
but a test running in a forked JVM does not, so pass the setting to that JVM
instead:

```bash
mvn test -DargLine=-DAR_HARDWARE_MEMORY_SCALE=6
```

The MCP test runner takes the same thing through `jvm_args`:

```
mcp__ar-test-runner__start_test_run module:"<module>" jvm_args:["-DAR_HARDWARE_MEMORY_SCALE=6"]
```

The scale is exponential — raise it a step at a time. It cannot exceed the memory
the device actually has, so a value larger than the hardware will not resolve a
limit that the hardware itself imposes.

## Module Dependencies

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-hardware</artifactId>
    <version>${project.version}</version>
</dependency>
```

**Depends on:**
- `ar-code` - Computation and scope abstractions
- `ar-io` - Console and logging utilities
- `ar-relation` - Producer and evaluation framework

**Used by:**
- `ar-algebra` - PackedCollection implementations
- `ar-time` - Temporal operations
- `ar-graph` - Neural network layers
- `ar-ml` - Machine learning models

## Contributing

When adding new hardware-accelerated operations:

1. Implement `HardwareFeatures` for convenient access
2. Use `Computation` interface for GPU-compilable operations
3. Provide JavaDoc with usage examples
4. Add performance tests measuring compilation and execution overhead
5. Document any new environment variables

## License

Copyright 2025 Michael Murray

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
