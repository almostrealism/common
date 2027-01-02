# Backend Compilation and Dispatch

## Overview

This document explains how optimized process trees compile to native code and execute
on hardware backends (JNI/C, OpenCL, Metal, and CUDA). This is the final stage of the compilation
pipeline — it takes a `Scope` (the computation AST) and produces an executable kernel.

For how process trees are constructed, see
[computation-graph-to-process-tree.md](computation-graph-to-process-tree.md).
For how trees are optimized before reaching this stage, see
[process-optimization-pipeline.md](process-optimization-pipeline.md).

## Compilation Flow

```
Scope (computation AST)
  │
  ├── ComputationScopeCompiler
  │     Prepares scope: arguments, simplification, metadata
  │
  ├── CompiledKernelStructureContext
  │     Manager-owned series/traversal resources referenced by the kernel
  │
  ├── ScopeInstructionsManager
  │     Owns compiled instructions and their structure context
  │
  ├── ComputeContext.deliver(scope)
  │     Backend-specific compilation
  │     ├── NativeComputeContext  →  C source → clang → .so → JNI
  │     ├── CLComputeContext      →  OpenCL source → cl_program → cl_kernel
  │     ├── MetalComputeContext   →  Metal source → MTLLibrary → MTLFunction
  │     └── CudaComputeContext    →  CUDA C++ source → NVRTC → CUModule → CUFunction
  │
  └── InstructionSet → Execution
        Cached compiled kernel, ready to dispatch
```

## ComputationScopeCompiler — Scope Preparation

`ComputationScopeCompiler` (`base/hardware/src/.../instructions/ComputationScopeCompiler.java`)
prepares a `Computation` for compilation by generating and enriching its `Scope`.

### Compilation requires an instruction set manager

Compilation must be established through the operation's `InstructionSetManager`. The manager owns the compiled instruction set and its `CompiledKernelStructureContext`; calling `compile()` without first creating or obtaining that manager is an error. There is no supported manual-compilation path outside manager ownership.

### Compilation Lifecycle

```java
// 1. Create compiler from a Computation
ComputationScopeCompiler<T> compiler = new ComputationScopeCompiler<>(computation);

// 2. Establish the manager that owns the compiled instructions
ComputableInstructionSetManager<?> manager = operation.getInstructionSetManager();
KernelStructureContext structureContext = manager.getKernelStructureContext(computation);

// 3. Prepare scope inputs (argument wiring happens here)
compiler.prepareScope(argumentProvider, structureContext);

// 4. Compile — generates the Scope AST
Scope<T> scope = compiler.compile();

// 5. Post-compile enrichment — shape validation, metadata
compiler.postCompile();

// 6. Check status
if (compiler.isCompiled()) {
    // Scope is ready for backend compilation
}
```

### What Compile Does

1. **Scope generation** — Calls `Computation.getScope(KernelStructureContext)` to produce
   the raw AST
2. **Argument binding** — Sets up the `ArgumentProvider` (e.g. `MemoryDataArgumentMap`) connecting producer inputs to scope variables
3. **Simplification** — Optimizes the expression tree (constant folding, identity elimination —
   see [expression-evaluation.md](expression-evaluation.md))
4. **Metadata enrichment** — Adds shape information, operation signature, traversal policy
5. **Kernel structure support** — Compiles with the manager-owned
   `CompiledKernelStructureContext`, which materializes `KernelSeriesCache` and
   `KernelTraversalOperationGenerator` when the computation supports those optimizations.
   The compiler does not own or destroy these resources; the instruction set manager does.

### Operation Signatures

Each compiled operation gets a unique **signature** that identifies it for caching:

```
"Add_f64_3_2&distinct=2;"
  │    │   │ │          │
  │    │   │ │          └── Metadata suffix
  │    │   │ └── Shape dimensions
  │    │   └── Precision (f64 = double, f32 = float)
  │    └── Operation type
  └── Full signature used as cache key
```

Signatures ensure that identical operations compile once and reuse the cached kernel.

The signature of an input describes the layout of its memory, not which memory it is. What two
operations read through the same argument must therefore be told apart by its *place*:

- When a `Process` repeats a node or its provided leaves view the same memory,
  `ComputationScopeCompiler.signature()` appends the positions that do (`&sharedMemory=`), found
  with `MemoryDataArgumentMap.describeSharedMemory`.
- The target of a derivative is read through the argument of the input it matches, but it is not a
  child of the process, so that digest cannot include it. `TraversableDeltaComputation` and
  `ConstantRepeatedDeltaComputation` add the places of the target to their own signature
  (`CollectionProducerComputationBase.getTargetSignature`). Without them, the derivatives of one
  expression with respect to two inputs of the same shape would share a kernel.

A computation that obtains an argument for any other producer that is not one of its children has to
do the same.

## InstructionSetManager — Compilation Caching

The `InstructionSetManager` hierarchy manages compiled kernels with lazy compilation and caching.
The manager is also the owner of resources referenced by compiled instructions. In the standard
path, `ScopeInstructionsManager` creates one `CompiledKernelStructureContext` for a compiled
instruction set; that context owns the kernel series cache and traversal operation generator and
is destroyed with the instruction set. Consequently, an eager caller must obtain its manager
before calling `AcceleratedComputationOperation.compile()`.

### Class Hierarchy

```
InstructionSetManager<K extends ExecutionKey>
└── AbstractInstructionSetManager<K>
    └── ScopeInstructionsManager<K>
        (implements ComputableInstructionSetManager<K>)
```

### ExecutionKey — Cache Identity

`ExecutionKey` (`base/hardware/src/.../instructions/ExecutionKey.java`) is a marker
interface for cache keys. Implementations must provide proper `equals()` and `hashCode()`.

Two standard implementations:

| Key Type | Identifies By | Use Case |
|----------|--------------|----------|
| `DefaultExecutionKey` | Function name + arg count | Multi-function scopes |
| `ScopeSignatureExecutionKey` | Full operation signature | Standard single-function scopes |

### ScopeInstructionsManager — Lazy Compilation

`ScopeInstructionsManager` (`base/hardware/src/.../instructions/ScopeInstructionsManager.java`)
is the standard implementation. It defers compilation until the first execution request:

```java
// Constructor — no compilation yet
ScopeInstructionsManager<K> manager = new ScopeInstructionsManager<>(
    computeContext,
    () -> compiler.compile(),   // Lazy scope supplier
    null                         // Optional access listener
);

// First getOperator() call triggers compilation
synchronized Execution getOperator(K key) {
    if (operators == null || operators.isDestroyed()) {
        // An interrupted thread never starts a compilation (see below)
        CompilationInterruptedException.throwIfInterrupted(name);
        // Compilation happens HERE — scope → native code
        operators = getComputeContext().deliver(getScope());
        HardwareOperator.recordCompilation(!getComputeContext().isCPU());
    }
    return operators.get(scopeName, arguments.size());
}
```

**Thread safety:** The `getOperator()` method is `synchronized`, ensuring that
concurrent callers share the same compiled kernel rather than compiling redundantly.

### ComputableInstructionSetManager — Output Tracking

`ComputableInstructionSetManager` extends `InstructionSetManager` with output metadata,
tracking where each operation writes its result:

```java
int getOutputArgumentIndex(K key);   // Which argument receives output
int getOutputOffset(K key);          // Byte offset within that argument
```

This is essential for process tree wiring — the output of one operation becomes the
input of the next.

## Hardware — Backend Selection

`Hardware` (`base/hardware/src/.../hardware/Hardware.java`) is the singleton entry point
for the hardware acceleration system. It manages backend detection, initialization, and
selection.

### Backend Auto-Selection

The `AR_HARDWARE_DRIVER` environment variable controls which backends are loaded:

| Value | Effect |
|-------|--------|
| `native` | JNI only (C compilation via clang) |
| `cl` | OpenCL only |
| `mtl` | Metal only (macOS) |
| `cuda` | CUDA only (NVIDIA GPU, Linux) |
| `cpu` | CPU-optimized backend |
| `gpu` | GPU-optimized backend |
| `*` or unset | Auto-detect best available |

**Backends LOADED by platform under `*`/unset** (this is the set of providers made
available — **NOT** a per-operation priority order; see "Per-operation provider selection"
below for how a backend is actually chosen for each operation):
- **ARM64 (Apple Silicon):** JNI, Metal, OpenCL
- **Linux (x86/x64 and ARM64):** CUDA, OpenCL, JNI — CUDA is attempted only when the
  CUDA bridge loads and a device is present (`CudaDataContext.isDeviceAvailable()`); otherwise
  it is skipped
- **Windows (x86/x64 and ARM64):** OpenCL, JNI — the CUDA bridge ships only as a Linux
  `libARCUDA-linux-<arch>.so`, so CUDA is never loaded on Windows even though the wildcard lists
  it; `isDeviceAvailable()` reports it absent and it is skipped
- **x86/x64 (macOS):** OpenCL (no JNI)

### Backend Coverage in CI

The CI pipeline (`.github/workflows/analysis.yaml`) exercises **more than one
backend** — do not assume CI is Linux/JNI-only:

- **Ubuntu jobs** (`runs-on: ubuntu-latest` / `[self-hosted, linux, ar-ci]`) run
  the bulk of the matrix with `-DAR_HARDWARE_DRIVER=native`, i.e. the JNI/native
  backend. Metal and OpenCL are not available there.
- **Self-hosted macOS jobs** (`runs-on: [self-hosted, macos, ar-ci]` — the
  `test-mac` and `test-media-mac` jobs) run on Apple Silicon hardware with
  `-DAR_HARDWARE_DRIVER=*`, so JNI, **Metal**, and OpenCL are all loaded and
  auto-selected. These jobs cover `base/hardware`, `engine/utils`, `engine/ml`,
  `engine/render`, and the audio/music/studio suites.

Consequence: Metal-specific code **is** reachable in CI, but only on the macOS
runners, and only for operations the selector actually routes to Metal. To guarantee a
kernel runs on Metal in a test, force it with `-DAR_HARDWARE_DRIVER=mtl`.

### Per-operation provider selection (the actual mechanism)

> ⚠️ There is **no fixed backend priority order** and **no "try one, fall back to the next".**
> The whole point of this framework is to make an *intelligent, per-operation* decision about
> where each computation runs. Loading JNI+Metal+OpenCL under `*` only makes those providers
> *available*; the choice for each operation is made by `DefaultComputer.getContext(Computation)`.

For every computation, `DefaultComputer.getContext` decides the target provider from:

1. **The active `ComputeRequirement`s** — the thread-local requirement stack
   (`DefaultComputer.getActiveRequirements()`), populated by `pushRequirements`
   (`AcceleratedOperation.run`/`submit`, `OperationList.Runner.run`) from an operation's
   `getComputeRequirements()` and from `OperationList.setComputeRequirements(...)`. These
   **filter the candidate contexts** via `Hardware.getComputeContexts(... , requirements)`. A
   computation whose requirement differs from its parent context becomes an **isolation target**
   (`ComputableParallelProcess.isIsolationTarget`) and is executed on the required hardware.
2. **The computation's parallelism** — `count = Countable.countLong(c)` and
   `fixed = Countable.isFixedCount(c)`. Among the candidate contexts:
   - a **parallel** computation (`!fixed || count > 1`) prefers a **non-CPU (GPU)** context;
   - a **scalar/sequential** computation (`fixed && count == 1`) prefers a **CPU** context.

So whether an operation runs on Metal vs JNI is a function of *that operation's* requirements and
shape — it is decided when the operation/evaluable is created (`getContext` is called from
`compileRunnable`/`compileProducer`), and there is **no cross-backend retry** afterward (see
"Fallback Behavior"). Because of that, an operation whose generated code a provider cannot express
**must** carry a `ComputeRequirement` that keeps it on a compatible provider, since a bad choice is
never recovered from. The usual way this is handled, though, is to generate code that *every*
provider can express, so no pin is needed: `FourierTransform`, for instance, used to emit a
**recursive** radix-2 kernel that Metal forbids (Metal has no recursion), so it had to be pinned to
a **CPU** requirement. It is now an **iterative** in-kernel radix-2 FFT — log2(N) unrolled butterfly
stages with no function calls and no recursion — so the same program compiles for every backend,
including Metal and OpenCL, and it runs wherever the parallelism rule above places it.

To observe the decision for every computation, set `-DAR_LOG_COMPUTE_TARGETING=enabled`; each
selection logs `computeTarget <op> count=.. fixed=.. requirements=[..] available=[..] -> <context>`
via `DefaultComputer.getContext`.

### Key Environment Variables

| Variable | Purpose | Default |
|----------|---------|---------|
| `AR_HARDWARE_LIBS` | Directory for compiled native libraries | Auto-detected (do not set manually) |
| `AR_HARDWARE_PRECISION` | `FP32` (float) or `FP64` (double) | `FP64` |
| `AR_HARDWARE_MEMORY_SCALE` | Max memory: precision.bytes() × 2^scale × 64MB | 4 (~4GB FP32) |
| `AR_HARDWARE_MEMORY_LOCATION` | OpenCL memory strategy; only `device` is honored, `host`/`heap`/`delegate` are accepted but allocated as `device` (see Hardware.java Javadoc) | `device` |
| `AR_HARDWARE_NATIVE_COMPILER` | Path to C compiler | clang |

## ComputeContext — The Compilation Bridge

`ComputeContext` (`base/code/src/.../code/ComputeContext.java`) is the interface between
the framework and a specific hardware backend. Each backend provides its own implementation.

### Core Contract

```java
public interface ComputeContext {
    InstructionSet deliver(Scope scope);     // Compile scope to native code
    void runLater(Runnable runnable);         // Deferred execution on backend
    boolean isExecutorThread();              // Thread identification
    boolean isCPU();                          // Hardware type detection
}
```

The `deliver()` method is where compilation happens — it takes a `Scope` and returns
an `InstructionSet` containing the compiled kernel.

**Interrupted threads do not start compilations.** `ScopeInstructionsManager` checks the
calling thread's interrupt status before it calls `getScope()` and `deliver()`, so on every
backend (OpenCL, Metal, CUDA, native/JNI, external) an interrupted thread that needs a new
kernel fails with `CompilationInterruptedException` (a `HardwareException`) instead of
compiling it. The interrupt status is only read, never cleared, and nothing is cached for the
cancelled attempt, so a later call on an uninterrupted thread compiles normally. Reusing an
already compiled kernel is not affected; an interrupt there is reported at dispatch by
`AcceleratedOperation.awaitCompletion`. OpenCL repeats the check in `CLOperatorMap.init`
(before a `cl_program` is created) and in `CLProgram.compile()` (before the build thread
starts). A build that has already started is never abandoned: `CLProgram.compile()` waits for
it uninterruptibly and restores the interrupt afterwards, so a loop that compiles a kernel per
iteration stops at the next compilation after the interrupt. What happens to a compilation
already running when the interrupt arrives otherwise still depends on the backend (the native
compiler's `Process.waitFor()`, for example, is interruptible).

### AbstractComputeContext — Thread Pool Management

`AbstractComputeContext` (`base/hardware/src/.../ctx/AbstractComputeContext.java`) provides
the base implementation with:

- **Thread pool** — Fixed-size executor for async compilation and execution
  - Size: `KernelPreferences.getEvaluationParallelism()` (defaults to CPU core count)
  - All threads in "ComputeContext" ThreadGroup
  - Identified via `isExecutorThread()` for backend-specific behavior; a thread started by one of
    them joins the group but is not part of the pool, and may block

- **Compilation timing** — Optional recording via `CompilationTimingListener`:
  ```java
  AbstractComputeContext.compilationTimingListener = (scope, source, nanos) -> {
      System.out.println("Compiled " + scope + " in " + (nanos / 1_000_000) + "ms");
  };
  ```

### HardwareDataContext — Memory Management

`HardwareDataContext` (`base/hardware/src/.../ctx/HardwareDataContext.java`) manages
per-backend memory allocation:

- **Thread-local memory providers** — Different threads can use different allocation
  strategies (GPU memory, host memory, heap memory)
- **Shared memory scopes** — Cross-backend memory sharing for transfers
- **Default provider** — GPU device memory with fallback to host/heap

## Backend-Specific Compilation

### JNI/C Backend (NativeCompiler)

`NativeCompiler` (`base/hardware/src/.../hardware/jni/NativeCompiler.java`) compiles
scopes to native C code, then to shared libraries loaded via JNI:

```
Scope
  │
  ├── 1. Generate C source with JNI headers
  │      → /tmp/ar_libs/libName.c
  │
  ├── 2. Invoke clang
  │      clang -shared -o libName.so libName.c
  │
  ├── 3. Wait for compilation
  │      Process.waitFor()
  │
  ├── 4. Load shared library
  │      System.load(libName.so)
  │
  └── 5. Native method available via JNI
```

**Configuration:**
- `AR_HARDWARE_LIBS` — Output directory for compiled libraries (auto-detected; do not set manually)
- `AR_HARDWARE_NATIVE_COMPILER` — Compiler path (default: clang)
- `AR_HARDWARE_NATIVE_LINKER` — Linker path (Clang only)
- `AR_HARDWARE_NATIVE_BRACKET_DEPTH` — Value for clang's `-fbracket-depth` (clang only;
  never passed to GCC, which rejects the flag). Unset by default, in which case no flag is
  passed and clang's own nesting limit applies. This is an escape hatch, not a tuning knob:
  generated source nested deeply enough to hit the limit is a symptom of a defect in how an
  expression tree was built (for example, nested products that were never merged into one
  product), and raising the limit hides that defect. When clang reports
  `bracket nesting level exceeded maximum`, find out why the expression is that deep.

### OpenCL Backend (CLOperator)

`CLOperator` (`base/hardware/src/.../hardware/cl/CLOperator.java`) wraps OpenCL
kernels:

```
Scope
  │
  ├── 1. Generate OpenCL source
  │      __kernel void operation(args...) { ... }
  │
  ├── 2. Create cl_program
  │      clCreateProgramWithSource()
  │
  ├── 3. Build program
  │      clBuildProgram()
  │
  ├── 4. Create cl_kernel
  │      clCreateKernel()
  │
  └── 5. Ready for enqueueing
```

**Kernel argument layout:** Each argument is a triple:
- `cl_mem` pointer — The memory buffer
- `int` offset — Byte offset into the buffer
- `int` size — Number of elements

**Queue selection:** Small work sizes use the main command queue; large work sizes
use a dedicated kernel queue for better GPU utilization.

**Argument caching:** `CLOperator` caches kernel argument bindings to avoid redundant
`clSetKernelArg` calls when the same buffers are used across invocations.

### Metal Backend (MetalOperator)

`MetalOperator` (`base/hardware/src/.../hardware/metal/MetalOperator.java`) wraps Metal
compute pipelines:

```
Scope
  │
  ├── 1. Generate Metal Shading Language source
  │      kernel void operation(args...) { ... }
  │
  ├── 2. Create MTLLibrary
  │      device.makeLibrary(source:)
  │
  ├── 3. Create MTLComputePipelineState
  │      device.makeComputePipelineState(function:)
  │
  └── 4. Ready for dispatch
```

**Threadgroup sizing:** Automatic calculation based on pipeline's
`maxTotalThreadsPerThreadgroup`. SIMD-width-aware workgroup dimension selection.

**Dispatch modes:**
- `dispatchThreads` — Grid of the global work size in threads (the default)
- `dispatchThreadgroups` — Grid of whole threadgroups (when `enableDispatchThreadgroups` is set)

**Work range:** A Metal grid always starts at the first work item, so `MetalOperator` refuses
a non-zero global work offset when it is set, and refuses a grid of more than
`Integer.MAX_VALUE` threads when it is dispatched, before anything is encoded.

**Argument binding:** Each argument's buffer is bound at its own index, followed by the
arguments' offsets and sizes, bound inline at the next two indices. Metal's buffer argument
table has 31 entries, so a kernel takes at most 29 arguments; the Metal compiler refuses one
that declares more.

### Java Backend (JavaComputeContext)

`JavaComputeContext.deliver(Scope)` renders nothing: `JavaScopeCompiler` walks the scope tree
and its required scopes into closures, and `JavaExpressionCompiler` gives each `Expression` node
its meaning directly, so the backend needs no native toolchain and shares no rendering code
with the generating backends. It is a reference implementation for differential testing as well
as a way to run tests without a toolchain, and it is selected only by name
(`AR_HARDWARE_DRIVER=java`, or `Hardware.dataContext(exec, ComputeRequirement.JAVA)`).

**Dispatch:** `JavaExecution` and `NativeExecution` both extend `HostKernelExecution`, which
divides a dispatch across host workers; worker `w` of `p` runs the work items `w, w + p, ...`.

**Argument binding:** Arguments live in `JVMMemoryProvider` heap memory; each is bound as its
storage, its offset and its size, which are the offset and size the JNI backend passes.

The design, its arithmetic and precision semantics, and what it does not execute are in the
[Java backend README](../../base/hardware/src/main/java/org/almostrealism/hardware/jvm/README.md).

## InstructionSet and Execution — The Runtime Interface

### InstructionSet

`InstructionSet` (`base/code/src/.../code/InstructionSet.java`) represents a compiled
kernel or set of kernels:

```java
public interface InstructionSet extends Destroyable {
    Execution get();                                // Default function
    Execution get(String function);                 // Named function
    Execution get(String function, int argCount);   // With arg count
    boolean isDestroyed();
}
```

### Execution

`Execution` (`base/code/src/.../code/Execution.java`) is the lowest-level runtime
interface — it dispatches a compiled kernel with arguments:

```java
@FunctionalInterface
public interface Execution extends KernelWork {
    default Semaphore accept(Object[] args);                 // accept(args, null)
    Semaphore accept(Object[] args, Semaphore dependsOn);    // With dependency
    default boolean isDestroyed();
}
```

Every `Execution` is also a `KernelWork` (`io.almostrealism.kernel`), so whatever dispatches
one sets its work range (`setGlobalWorkSize`, `setGlobalWorkOffset`) without knowing which
backend compiled it. `KernelWork`'s defaults describe a single work item at offset 0 and refuse
any other range, so an implementation that can dispatch over a wider range overrides them (an
external process, for example, keeps the defaults because it performs one work item).

**Dependency chaining:** The `Semaphore dependsOn` parameter enables pipelining —
a kernel can be enqueued before its dependency completes, with the backend handling
synchronization.

## Instruction Reuse and Caching

The framework avoids redundant compilation through multiple caching layers:

1. **Operation signatures** — Identical operations (same type, precision, shape) share
   the same compiled kernel via `ScopeSignatureExecutionKey`

2. **ScopeInstructionsManager** — Lazy compilation with thread-safe caching. Once a
   scope is compiled, the `InstructionSet` is reused for all subsequent calls

3. **ScopeSettings.enableInstructionSetReuse** — Global setting for instruction set
   reuse across identical operations, read once from `AR_INSTRUCTION_SET_REUSE` and
   fixed for the lifetime of the JVM

4. **InstructionSet lifecycle** — Compiled kernels persist until explicitly destroyed
   or the process exits. The `Destroyable` interface ensures cleanup

**CRITICAL INSIGHT:** Instruction caching means that the first invocation of a new
operation type is slow (compilation), but subsequent invocations are fast (cached
dispatch). This is why warm-up runs matter for benchmarking.

## Fallback Behavior

> ⚠️ "Fallback" here is about which providers are **loaded/available**, not about per-operation
> selection. Per-operation selection is the intelligent decision described in "Per-operation
> provider selection" above — it does **not** try one backend and fall back to another.

### What `AR_HARDWARE_DRIVER` actually means

The driver string is parsed by `DriverSelection`
(`base/hardware/src/main/java/org/almostrealism/hardware/DriverSelection.java`) into two separate sets:

- **Named backends** — tokens the caller wrote explicitly (`cl`, `mtl`, `cuda`,
  `native`, `cpu`, `gpu`). A named backend that fails to initialize is a failure of the
  request: `Hardware` throws a `HardwareException` carrying the offending
  throwable (a `LinkageError` for an unloadable native library, for instance,
  with the library path appearing only in the cause).
- **Wildcard backends** — what `*` expanded to on the current platform. A
  wildcard-contributed backend that fails to initialize is logged and skipped;
  the next attempt in the preference order is taken.

Combining them — `cl,mtl` on Apple Silicon, or `cl,*` anywhere — is the
intended way to express "*cl is mandatory; try the rest in order*". The named
backend must initialize; the wildcard additions are best-effort.

### Load vs route

1. Which backends are **loaded** depends on `AR_HARDWARE_DRIVER` and the platform
   (e.g. on x86 macOS there is no JNI, so only OpenCL is loaded). A named backend
   that fails to load fails initialization; a wildcard-contributed backend that
   fails is tolerated.
2. Once loaded, each operation is routed by `DefaultComputer.getContext` (requirements +
   parallelism). There is **no automatic retry on a different backend**: if an operation is routed
   to a provider and compilation fails there, the error propagates. Routing an operation to a
   provider that cannot express it is therefore a **bug in the operation's `ComputeRequirement`s or
   in how they are preserved**, not something the runtime silently recovers from.
3. `ComputeContext.isCPU()` lets code adapt behavior based on the chosen provider.

## Debugging Compilation

### Compilation Logging

```bash
export AR_HARDWARE_COMPILER_LOGGING=true
```

Enables verbose logging of the C/OpenCL/Metal compilation process. (The CUDA/NVRTC
path does not read this variable; its generated kernel source is logged under
`AR_HARDWARE_KERNEL_LOG` instead.)

### Compilation Timing

```java
AbstractComputeContext.compilationTimingListener = (scope, source, nanos) -> {
    log("Compiled " + scope + " in " + (nanos / 1_000_000) + "ms");
};
```

### Run Logging

```bash
export AR_HARDWARE_RUN_LOGGING=true
```

Logs each kernel dispatch with timing information.

### Common Issues

**`NoClassDefFoundError: PackedCollection`** — The auto-detected native library directory
is not writable. `AR_HARDWARE_LIBS` is auto-detected; do not set it manually.

**Compilation timeout** — The C compiler (clang) is invoked as a subprocess. On systems
with slow I/O, compilation can take longer than expected. Check that the auto-detected
library directory is on a fast filesystem.

**`HardwareException: Memory Max Reached`** — The operation exceeds the configured
memory limit. Increase `AR_HARDWARE_MEMORY_SCALE` or optimize the process tree to
reduce memory usage.

## Related Files

- `ComputationScopeCompiler.java` (`base/hardware/src/.../instructions/`) — Scope preparation
- `CompiledKernelStructureContext.java` (`base/hardware/src/.../kernel/`) — Manager-owned kernel structure resources
- `ScopeInstructionsManager.java` (`base/hardware/src/.../instructions/`) — Compilation caching and resource lifecycle
- `ComputableInstructionSetManager.java` (`base/hardware/src/.../instructions/`) — Output and structure-context ownership
- `InstructionSetManager.java` (`base/hardware/src/.../instructions/`) — Cache interface
- `ExecutionKey.java` (`base/hardware/src/.../instructions/`) — Cache key marker
- `Hardware.java` (`base/hardware/src/.../hardware/`) — Backend initialization
- `AbstractComputeContext.java` (`base/hardware/src/.../ctx/`) — Thread pool, timing
- `HardwareDataContext.java` (`base/hardware/src/.../ctx/`) — Memory management
- `CLOperator.java` (`base/hardware/src/.../hardware/cl/`) — OpenCL dispatch
- `MetalOperator.java` (`base/hardware/src/.../hardware/metal/`) — Metal dispatch
- `CudaProgram.java` (`base/hardware/src/.../hardware/cuda/`) — CUDA C++/NVRTC compilation
- `NativeCompiler.java` (`base/hardware/src/.../hardware/jni/`) — C/JNI compilation

## See Also

- [native-runtime-lifecycle.md](native-runtime-lifecycle.md) — What happens to the compiled artifact and the memory it reads after dispatch: library lifetime, off-heap budget enforcement, GC-driven release, reentrancy, crash triage
- [computation-graph-to-process-tree.md](computation-graph-to-process-tree.md) — How process trees are built
- [process-optimization-pipeline.md](process-optimization-pipeline.md) — How trees are optimized before compilation
- [expression-evaluation.md](expression-evaluation.md) — How expression trees work within scopes
- [packed-collection-examples.md](packed-collection-examples.md) — GPU memory handling patterns
- [operationlist-optimization-flags.md](operationlist-optimization-flags.md) — Compilation flags
