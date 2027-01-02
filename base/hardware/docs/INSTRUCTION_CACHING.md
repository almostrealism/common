# Instruction Set Caching

## Table of Contents

- [Overview](#overview)
- [Architecture](#architecture)
  - [Cache Hierarchy](#cache-hierarchy)
  - [Class Structure](#class-structure)
  - [Data Flow](#data-flow)
- [Signatures](#signatures)
  - [What a Signature Captures](#what-a-signature-captures)
  - [Signature Generation](#signature-generation)
  - [Signature Format](#signature-format)
- [Execution Keys](#execution-keys)
  - [ScopeSignatureExecutionKey](#scopesignatureexecutionkey)
  - [DefaultExecutionKey](#defaultexecutionkey)
  - [ProcessTreePositionKey](#processtreepositionkey)
- [Core Components](#core-components)
  - [InstructionSetManager](#instructionsetmanager)
  - [ScopeInstructionsManager](#scopeinstructionsmanager)
  - [ComputableInstructionSetManager](#computableinstructionsetmanager)
  - [ComputationInstructionsManager](#computationinstructionsmanager)
  - [FrequencyCache](#frequencycache)
- [Argument Substitution](#argument-substitution)
  - [ProcessArgumentMap](#processargumentmap)
  - [Substitution Flow](#substitution-flow)
- [Lifecycle](#lifecycle)
  - [Compilation and Caching](#compilation-and-caching)
  - [Reuse Path](#reuse-path)
  - [Eviction and Destruction](#eviction-and-destruction)
- [Configuration](#configuration)
- [Relationship to Heap](#relationship-to-heap)
- [Thread Safety](#thread-safety)
- [Common Pitfalls](#common-pitfalls)

---

## Overview

The instruction set caching system avoids redundant compilation of hardware kernels by caching compiled `InstructionSet` instances and reusing them across operations that share the same structural signature.

Compiling a computation to native code (JNI, OpenCL, Metal) is expensive: it involves scope generation, simplification, code generation, and compilation. Many operations in a computation graph have identical structure but different data arguments. The caching system exploits this by:

1. **Computing a signature** for each operation based on its type, shapes, and input structure (not data values)
2. **Caching the compiled kernel** in a `FrequencyCache` keyed by signature and compiling `ComputeContext`
3. **Substituting arguments** when the same kernel is reused by a different operation instance

### Key Insight

Two operations are "structurally identical" if they perform the same computation on inputs of the same shapes. For example, all `Add` operations on 3x2 matrices with the same precision produce the same kernel code. The only difference is which memory buffers they read from and write to. The caching system compiles the kernel once and substitutes the memory pointers for each use.

---

## Architecture

### Cache Structure

`DefaultComputer` maintains a single instruction cache:

```
+-----------------------------------------------------------+
|                    DefaultComputer                         |
|-----------------------------------------------------------|
|                                                           |
|  instructionsCache (FrequencyCache, 500 entries, 0.4 bias)|
|  +-- ScopeInstructionsManager instances                   |
|  +-- Keyed by signature + compiling ComputeContext        |
|  +-- Auto-destroys evicted managers                       |
|                                                           |
+-----------------------------------------------------------+
```

The `instructionsCache` maps `signature:contextId` keys to `ScopeInstructionsManager` instances, each of which lazily compiles and caches an `InstructionSet`. The `contextId` is a number `DefaultComputer` assigns to each `ComputeContext` the first time it compiles under it.

**The cache is keyed by signature _and_ the compiling `ComputeContext`,** so structurally identical computations reuse one compiled kernel only under the same context. A reused kernel therefore always encodes into — and is committed by — the command runner of the context it was compiled under, and dispatches through that context's memory provider.

> A compiled kernel is bound to the `ComputeContext` that compiled it: its operator dispatches through that context's command runner. This only matters when more than one context exists for a backend. Metal previously handed out a `MetalComputeContext` per thread (proliferated by `Evaluable.async`'s thread-per-dispatch issuance), so a kernel cached at the `DataContext` level and reused on another thread encoded into a command buffer the executing thread never committed — the kernel silently never ran (exactly-zero output). `MetalDataContext` now shares one context across threads (`OpenCL` remains per-thread; `Native` was already shared), which removed that multi-context case for Metal. The cache key now also includes the compiling context, so even where several contexts exist (for example a scoped context that is created and destroyed while others stay live) a kernel is never handed to an operation placed under a different context.

If the context an entry was compiled under — or that context's `DataContext` — has been destroyed, `getScopeInstructionsManager` evicts the entry and throws `IllegalStateException` rather than returning a manager: the operation was placed under that context deliberately, and its work is never moved to another.

### Class Structure

```
io.almostrealism.uml.Signature (interface)
    |
    +-- ProducerComputationBase.signature()    -- MD5 of name + input signatures
    +-- ComputationScopeCompiler.signature()   -- Appends &distinct=N and &sharedMemory=...;
    (individual computation types extend the base signature with the state that
     determines their generated code -- see "Class-specific extensions" below)

io.almostrealism.util.FrequencyCache<K, V>
    |
    +-- Used by DefaultComputer.instructionsCache

ExecutionKey (marker interface)
    |
    +-- ScopeSignatureExecutionKey    -- Key by signature string (primary)
    +-- DefaultExecutionKey           -- Key by function name + arg count (fallback)
    +-- ProcessTreePositionKey        -- Key by tree position (used by ProcessArgumentMap)

InstructionSetManager<K extends ExecutionKey> (interface)
    |
    +-- AbstractInstructionSetManager<K>     -- Holds ComputeContext
        |
        +-- ScopeInstructionsManager<K>      -- Standard: lazy compile + cache
            |
            +-- ComputableInstructionSetManager<K>  -- Output and kernel-structure tracking
            +-- ComputationInstructionsManager       -- Multi-function fallback

CompiledKernelStructureContext
    +-- Owned by ScopeInstructionsManager
    +-- Owns KernelSeriesCache and KernelTraversalOperationGenerator
    +-- Destroyed with the compiled InstructionSet

ProcessArgumentMap
    |
    +-- Maps Process tree positions to scope arguments
    +-- Enables argument substitution for kernel reuse
```

### Data Flow

The complete flow from computation to cached execution:

```
Producer.get()
    |
    v
AcceleratedComputationEvaluable (created)
    |
    v
AcceleratedComputationOperation.getInstructionSetManager()
    |
    +-- Compute signature via ComputationScopeCompiler.signature()
    |
    +-- ScopeSettings.enableInstructionSetReuse && signature != null ?
    |       |
    |       +-- YES: DefaultComputer.getScopeInstructionsManager(signature, ...)
    |       |       |
    |       |       +-- Context destroyed? evict + throw IllegalStateException
    |       |       |
    |       |       +-- instructionsCache.computeIfAbsent(signature:contextId, ...)
    |       |       |       |
    |       |       |       +-- CACHE HIT: Return existing ScopeInstructionsManager
    |       |       |       |
    |       |       |       +-- CACHE MISS: Create new ScopeInstructionsManager
    |       |       |                       (with lazy scope supplier)
    |       |       |
    |       |       +-- Return manager
    |       |
    |       +-- NO: Create ComputationInstructionsManager (no caching)
    |
    v
AcceleratedComputationOperation.load()
    |
    +-- Call manager.getOperator(key)
    |       |
    |       +-- First call: Compiles scope -> InstructionSet (expensive)
    |       +-- Subsequent: Returns cached operator (cheap)
    |
    +-- If arguments are null (reusing shared kernel):
    |       |
    |       +-- Setup arguments from manager's scope
    |       +-- Create ProcessArgumentMap with substitutions
    |       +-- Set evaluator to use substituted arguments
    |
    v
Execution operator (ready for kernel dispatch)
```

---

## Signatures

### What a Signature Captures

A computation signature encodes the **structural identity** of an operation -- everything that affects the generated kernel code:

| Included in Signature | Not Included |
|----------------------|--------------|
| Operation type name (e.g., "Add", "Multiply") | Actual data values |
| Input shapes and dimensions | Raw native pointers/addresses |
| Precision (FP32/FP64) | Runtime arguments |
| Compute requirements (GPU, CPU) | Object identity/hashCode |
| Input operation signatures (recursive) | Thread or timing info |
| Number of distinct children | |
| **Referenced buffer `offset` and `memLength` (provider leaves — see caveat below)** | |

Two operations with the same signature produce **identical kernel code**.

> **Implementation caveat — leaf (provider) signatures include buffer layout.**
> The recursive signature above bottoms out at *provider* leaves that reference a
> `PackedCollection` by reference (`cp(x)` expands to `c(p(x))`, producing a
> `CollectionProviderProducer`). That leaf's `signature()`
> (`CollectionProviderProducer.signature()`, `compute/algebra/.../computations/CollectionProviderProducer.java`)
> is **not** purely structural:
>
> - For a `MemoryData` value it returns `offset + ":" + memLength + "|" + shapeDetail` — it
>   **includes the referenced buffer's `getOffset()` and `getMemLength()`**. Two structurally
>   identical computations that reference *different* buffers therefore share a signature only
>   when those buffers have the same offset and length. References into buffers at different
>   offsets (for example, the freshly allocated buffers of two independent `Model`/scene
>   instances) get **different** signatures and do **not** reuse the compiled kernel.
> - For a buffer whose root delegate is an argument-aggregation target
>   (`MemoryDataArgumentMap.isAggregationTarget`) it appends
>   `&aggRoot=<root memLength>`, so the signature remains valid but reuse is scoped
>   to computations whose aggregate layouts are compatible. (Earlier revisions
>   returned `null` here, disabling caching for any computation reading an
>   aggregated buffer; that limitation no longer exists.)
>
> As a result, the "compile once, substitute the memory pointers" reuse described below is
> realized for operations whose referenced buffers share the same offset/length (and, when
> aggregated, the same aggregate root length), but it does **not** currently deduplicate
> compilation across independent `Model`/scene instances whose data buffers are separately
> allocated. Computations built over `Input.value(shape, argIndex)` placeholders instead of
> provider leaves avoid the buffer-layout dependence entirely, because the referenced
> collections are supplied as runtime arguments.

### Signature Generation

Signatures are generated in two stages:

**Stage 1: `ProducerComputationBase.signature()`**

```java
// Collects signatures from all inputs (skip first = destination)
List<String> signatures = getInputs().stream().skip(1)
        .map(Signature::of).collect(Collectors.toList());

// If any input lacks a signature, the whole signature is null
if (signatures.stream().anyMatch(Objects::isNull)) return null;

// Combine: name + requirements + input signatures
String requirements = getComputeRequirements()...;
return Signature.md5(getName() + "/" + requirements + "|" +
        String.join(":", signatures));
```

The result is an MD5 hash string like `a3f2b7c4e8d1...`.

**Stage 2: `ComputationScopeCompiler.signature()`**

```java
String signature = getMetadata().getSignature();
if (signature == null) return null;

if (computation instanceof Process<?,?>) {
    Process<?, ?> process = (Process<?, ?>) computation;
    int distinct = process.countDistinctNodes();
    return signature + "&distinct=" + distinct
            + MemoryDataArgumentMap.describeSharedMemory(process) + ";";
}

return signature;
```

Appends `&distinct=N;` to distinguish operations with different numbers of unique children (e.g., `add(A, A)` vs `add(A, B)`).

When the tree repeats a node (a leaf or a whole subtree), or two provided leaves of it are
views of the same memory, it also appends `&sharedMemory=` followed by one entry for every
position of a depth-first walk in child order that descends into each node only once
(`MemoryDataArgumentMap.describeSharedMemory`): `#n` for a later occurrence of the node first
reached at step `n`, the number of a provided leaf's memory, or `-` for any other node. A kernel
argument map resolves every view of one memory, and every occurrence of one node, to the same
arguments, so which positions repeat decides the argument each position of the kernel reads, how
many arguments it declares, and its aggregate positions. Without it, `(a + a) * b` and
`(a + b) * b`, or `(s + s) * t` and `(s + t) * t`, share a signature when their leaves have
the same layout, and reusing one kernel for the other computes the wrong values or is an
instruction cache collision.

**Class-specific extensions.** Computation types whose generated code depends on state the
two stages above cannot see extend the Stage 1 result with that state:

- `CollectionProducerComputationBase` appends the output shape detail, so every collection
  computation's signature reflects its result layout.
- `ArithmeticSequenceComputation` appends its `initial` and `rate` constants.
- `RepeatedProducerComputation` appends the concrete class name (`getClass().getName()`). Every
  repeated computation is abstract with its behaviour fixed by its subclass, so the class name
  identifies that behaviour: two repeated computations that share a name, shape, and inputs but
  are different classes — and therefore generate different loop bodies — never collide.
- `AggregatedProducerComputation` appends the iteration count and the loop-replacement setting.
  The initial and combining behaviour is fixed by the concrete subclass (the base is abstract),
  and that class is already appended by `RepeatedProducerComputation`, so aggregations that
  combine values differently never collide. Its `delta()` reduces the enumerated Jacobian groups
  with a named `CollectionSumComputation`, so gradient graphs containing reductions participate
  in instruction reuse through that class's own signature.
- `WeightedSumComputation` appends its position and group traversal policies, including
  per-axis rates (which the standard policy descriptions omit).
- `LoopedWeightedSumComputation` appends its inner count, operand shapes, and a structural
  rendering of its two index functions.
- `DelegatedProducer` (and so `IsolatedProcess`, the wrapper the optimizer places around an
  isolated kernel input) is identified by its count alone when it delegates to a computed
  value, because a kernel receives that value as an argument whatever computed it. A direct
  delegate of a provider is different: it returns the provider's evaluable unchanged, so the
  kernel binds the provided memory exactly as it binds the provider, possibly folding it into
  the aggregate argument. Its signature therefore appends `|provider=` and the provider's own
  signature (which encodes the provided memory's layout and whether it is aggregated). Without
  this, an isolated input read through a provider and the same input read through a
  `CollectionContainer` shared a signature while compiling to kernels with different argument
  layouts, and the second to load was refused as an instruction cache collision.

Because the metadata signature is recorded during superclass construction, before subclass
state is assigned, each of these classes calls `init()` again at the end of its own
constructor. Signature-bearing state is fixed at construction; where a different setting is
needed, a new computation is constructed (for example
`AggregatedProducerComputation.withReplaceLoop`) rather than mutating an existing one.

### Signature Format

The final signature format is:

```
<md5hash>&distinct=<N>[&sharedMemory=<entries>];
```

Examples:
- `a3f2b7c4e8d1...&distinct=2;` -- A binary operation with two distinct inputs
- `b5e9a1c3f7d0...&distinct=1;` -- A unary operation (or binary with same input)

If any input in the computation tree does not implement `Signature` or returns null, the entire chain returns null and instruction set reuse is disabled for that operation.

---

## Execution Keys

Execution keys identify specific operations within an `InstructionSetManager`. The key type determines the caching granularity.

### ScopeSignatureExecutionKey

The primary key type used when signature-based caching is enabled.

| Field | Type | Description |
|-------|------|-------------|
| `signature` | `String` | The scope signature string |

Created by `AcceleratedComputationOperation.getExecutionKey()` when `ScopeSettings.enableInstructionSetReuse` is true and a signature is available.

Two operations with the same signature share the same `ScopeInstructionsManager`, but each gets its own `ScopeSignatureExecutionKey` to track its output argument index and offset independently.

### DefaultExecutionKey

Fallback key type used when signature-based caching is disabled or unavailable.

| Field | Type | Description |
|-------|------|-------------|
| `functionName` | `String` | The compiled function name |
| `argsCount` | `int` | Number of arguments |

Used by `ComputationInstructionsManager` for multi-function scopes where operations are identified by name rather than signature.

### ProcessTreePositionKey

Identifies operations by their position in a Process tree hierarchy.

| Field | Type | Description |
|-------|------|-------------|
| `position` | `int[]` | Path from root (e.g., `[0, 1]` = second child of first child) |

Originally paired with the now-removed `ProcessTreeInstructionsManager`. Instruction caching keys off `ScopeSignatureExecutionKey` instead, but this key type remains the live position identifier that `ProcessArgumentMap` uses to map Process tree nodes to their scope arguments and substitutions during argument substitution.

---

## Core Components

### InstructionSetManager

**Package:** `org.almostrealism.hardware.instructions`

The core interface for managing compiled hardware operations.

```java
public interface InstructionSetManager<K extends ExecutionKey> extends Destroyable {
    Execution getOperator(K key);
}
```

Responsibilities:
- Compile scopes to native code on first access
- Cache compiled `InstructionSet` for reuse
- Release native resources when destroyed

### ScopeInstructionsManager

**Package:** `org.almostrealism.hardware.instructions`

The standard implementation that handles lazy compilation and caching.

| Field | Type | Purpose |
|-------|------|---------|
| `scope` | `Supplier<Scope<?>>` | Lazy scope supplier (invoked once) |
| `operators` | `InstructionSet` | Cached compiled instructions |
| `argumentMap` | `ProcessArgumentMap` | Maps Process positions to arguments |
| `scopeName` | `String` | Name of the compiled scope |
| `inputs` | `List<Supplier<Evaluable<?>>>` | Scope input suppliers |
| `arguments` | `List<Argument<?>>` | Scope arguments |
| `outputArgIndices` | `Map<K, Integer>` | Output arg index per key |
| `outputOffsets` | `Map<K, Integer>` | Output offset per key |
| `aggregatePositions` | `String` | Aggregate layout baked into the compiled kernel |
| `kernelStructureContext` | `CompiledKernelStructureContext` | Kernel-owned series/traversal resources |
| `accessListener` | `Consumer<ScopeInstructionsManager<K>>` | Notified on access |
| `destroyListeners` | `List<Runnable>` | Notified on destroy |

Key behaviors:
- `getOperator(K key)`: Synchronized; compiles scope via `ComputeContext.deliver()` on first call, returns cached operator on subsequent calls
- `getScope()`: Invokes the scope supplier and caches metadata (name, inputs, arguments); populates `ProcessArgumentMap` if a Process is associated
- `destroy()`: Destroys the `InstructionSet`, destroys the manager-owned
  `CompiledKernelStructureContext`, and notifies all destroy listeners

### ComputableInstructionSetManager

**Package:** `org.almostrealism.hardware.instructions`

Extended interface that adds output argument tracking and ownership of the kernel structure
context used by compiled instructions:

```java
public interface ComputableInstructionSetManager<K extends ExecutionKey>
        extends InstructionSetManager<K> {
    int getOutputArgumentIndex(K key);
    int getOutputOffset(K key);
    void setAggregateLayout(AggregateLayout layout);
    AggregateLayout getAggregateLayout();
    CompiledKernelStructureContext getKernelStructureContext(Computation<?> computation);
}
```

The output location is read from the manager once, when the operation's
`ProcessDetailsFactory` is created (lazily, on first use):
`AcceleratedComputationOperation.getOutputArgumentIndex`/`getOutputOffset` query the manager
by execution key, and `createDetailsFactory` stamps both values onto the factory, which is then
cached and reused for every subsequent dispatch. The captured location travels with each
dispatch's argument bindings: `ProcessDetailsFactory` passes it to the
`AcceleratedProcessDetails` it constructs, and `AcceleratedComputationEvaluable.evaluate`/`request`
read the result through `AcceleratedProcessDetails.getOutputArgument()` and `getOutputOffset()`.
Because the location is captured at factory creation rather than re-read on each dispatch, a
manager released or evicted afterwards cannot leave a dispatch without an output location.

`getKernelStructureContext` returns the manager-owned context that materializes kernel structure
resources during compilation. The context is created once for the manager's instruction set and
destroyed when that instruction set is destroyed. `setAggregateLayout` and
`getAggregateLayout` record the `AggregateLayout` of the compiled kernel: the aggregate positions
baked into generated code, and which aggregated slices the kernel may write and read. A reuse
whose argument map does not reproduce those positions fails as an instruction-cache collision
instead of silently recompiling or binding the wrong buffer; a reuse that does reproduce them
limits its copy-back and copy-in to the recorded slices. The reusing operation obtains its
positions by replaying scope preparation against its own argument map only when that map
performs aggregation (`MemoryDataArgumentMap.isAggregationEnabled()`). A map without
aggregation, which is the map of every kernel within its compute context's argument limit,
lays out no aggregate whatever is prepared against it, so the check is then that the
compiled kernel reads no aggregate either, and the reusing computation is never prepared.
Nothing the reused kernel reads depends on that preparation: each argument with a process
tree position is bound to the reusing computation's producer by substitution, and each
argument without one to the producer the shared scope was compiled with, exactly as when
the replay ran. Both collision checks (this one, and
`ProcessArgumentMap.verifySubstitutions` for a process tree that does not supply every argument
position) throw `InstructionCacheCollisionException`, a `HardwareException` whose `getKind()`
says which check failed.

How often reuse hits, collides or recompiles on generated workloads is measured by the
instruction-cache benchmark (`docs/internals/instruction-cache-benchmark.md`), which observes
compilation, reuse, dispatch and aggregate copies through `KernelBindingListener`.

### ComputationInstructionsManager

**Package:** `org.almostrealism.hardware.instructions`

Specialized `ScopeInstructionsManager` for multi-function scopes using `DefaultExecutionKey`.

```java
public class ComputationInstructionsManager
        extends ScopeInstructionsManager<DefaultExecutionKey> {

    @Override
    public synchronized Execution getOperator(DefaultExecutionKey key) {
        return getInstructionSet().get(key.getFunctionName(), key.getArgsCount());
    }
}
```

Used when `ScopeSettings.enableInstructionSetReuse` is false or when no signature is available. Each operation gets its own `ComputationInstructionsManager` (no cross-operation sharing).

### FrequencyCache

**Package:** `io.almostrealism.util`

A hybrid LFU/LRU cache used by `DefaultComputer` to hold compiled instruction managers.

| Parameter | Value | Description |
|-----------|-------|-------------|
| `capacity` | 500 | Maximum number of distinct cached values |
| `frequencyBias` | 0.4 | Weight for frequency in eviction scoring |

**Eviction score formula:**

```
score = 0.4 * (frequency / totalAccesses)
      + 0.6 * (1 - age)
```

where `age = (clock - lastAccessTime) / clock`. Entries with the lowest score are evicted first. With `frequencyBias=0.4`, recency (60% weight) matters more than frequency (40% weight), favoring recently-used kernels over historically popular but currently dormant ones.

**Value deduplication:** Multiple keys can map to the same `CacheEntry` via a reverse map. This means:
- Frequency tracking is unified across all keys pointing to the same value
- Eviction of a value removes all keys sharing it
- No metadata duplication

**Eviction listener:** `DefaultComputer` registers `(key, mgr) -> mgr.destroy()` to release native resources when a manager is evicted. The listener fires once per removed value, not once per aliasing key, so a manager shared by several cache keys is destroyed exactly once — whether it is removed by capacity enforcement, an explicit `evict(key)` (which also drops every alias key), or a key update that leaves it unreferenced.

**Access listener pattern:** `DefaultComputer` creates `ScopeInstructionsManager` instances with an access listener that calls `instructionsCache.computeIfAbsent(cacheKey, () -> mgr)` (where `cacheKey` is `signature:contextId`). This ensures that even if a manager was previously evicted, using it (via a lingering reference from an operation that still holds the manager) restores it to the cache.

---

## Argument Substitution

### ProcessArgumentMap

When a cached `ScopeInstructionsManager` is reused by a different operation instance, the kernel code is identical but the data arguments differ. `ProcessArgumentMap` solves this by maintaining bidirectional mappings between scope arguments and Process tree positions, enabling substitution.

**Core data structures:**

| Field | Type | Purpose |
|-------|------|---------|
| `arguments` | `List<ArrayVariable<?>>` | All scope arguments |
| `argumentsByPosition` | `Map<ProcessTreePositionKey, ArrayVariable<?>>` | Position -> argument |
| `positionsForArguments` | `Map<ArrayVariable<?>, ProcessTreePositionKey>` | Argument -> position |
| `substitutions` | `Map<ProcessTreePositionKey, Producer>` | Position -> replacement |

### Substitution Flow

When `AcceleratedComputationOperation.load()` detects that it is reusing a shared instruction manager (arguments are null after loading):

```java
// 1. Get the shared manager
ScopeInstructionsManager manager =
    (ScopeInstructionsManager) getInstructionSetManager();

// 2. Set up this operation's arguments from the shared scope
setupArguments(manager.getScopeInputs(), manager.getScopeArguments());

// 3. Create a copy of the argument map (fresh substitution map)
ProcessArgumentMap map = new ProcessArgumentMap(manager.getArgumentMap());

// 4. Walk this operation's Process tree and record each
//    Process node's Producer at the corresponding tree position
map.putSubstitutions((Process<?,?>) getComputation());

// 5. Use the substitution map as the evaluator
setEvaluator(map);
```

At execution time, when the kernel needs argument N at tree position P:
1. The `ProcessArgumentMap` looks up position P in the substitutions map
2. Returns the new operation's `Producer` instead of the original operation's
3. The kernel runs with the new data but the same compiled code

---

## Lifecycle

### Compilation and Caching

When a cached manager compiles a scope, the operation first establishes the manager's
`CompiledKernelStructureContext`. Scope preparation materializes the series and traversal
resources through that context. Replaying scope preparation during aggregate-rebinding
verification, which a reusing operation does only when its argument map performs
aggregation, reuses the same
context and cannot create a second set of kernel-owned resources.

```
[First operation with signature "abc123"]
    |
    +-- getInstructionSetManager()
    |       +-- signature = "abc123"
    |       +-- DefaultComputer.getScopeInstructionsManager("abc123", ...)
    |       |       +-- instructionsCache.computeIfAbsent("abc123:<contextId>", ...)
    |       |       +-- MISS: Create new ScopeInstructionsManager
    |       +-- Return manager
    |
    +-- load()
    |       +-- manager.getOperator(key)
    |       |       +-- operators == null: Compile scope -> InstructionSet
    |       |       +-- Return operator
    |       +-- Arguments available (first compile): Normal path
    |
    +-- evaluate() -> Runs compiled kernel
```

### Reuse Path

```
[Second operation with same signature "abc123" in the SAME ComputeContext]
    |
    +-- getInstructionSetManager()
    |       +-- signature = "abc123"
    |       +-- DefaultComputer.getScopeInstructionsManager("abc123", ...)
    |       |       +-- instructionsCache.computeIfAbsent("abc123:<contextId>", ...)
    |       |       +-- HIT: Return existing ScopeInstructionsManager
    |       |           (an operation from a DIFFERENT context misses here
    |       |            and compiles its own kernel)
    |       +-- Return manager (same instance)
    |
    +-- load()
    |       +-- manager.getOperator(key)
    |       |       +-- operators != null: Return cached operator (NO recompilation)
    |       +-- Arguments are null (reusing shared kernel)
    |       +-- Setup argument substitutions via ProcessArgumentMap
    |       +-- Verify the aggregate layout against the compiled one
    |               (scope preparation is replayed only if this operation's
    |                argument map performs aggregation; one without it has no layout)
    |
    +-- evaluate() -> Runs SAME kernel with DIFFERENT arguments
```

### Eviction and Destruction

When the `FrequencyCache` exceeds capacity 500:

1. Compute eviction scores for all entries
2. Evict the entry with the lowest score
3. Eviction listener calls `manager.destroy()`
4. `ScopeInstructionsManager.destroy()`:
   - Destroys the `InstructionSet` (releases native code / .so / .dylib)
   - Destroys the manager-owned `CompiledKernelStructureContext` and its series/traversal resources
   - Runs all destroy listeners
5. Operations holding a reference to the evicted manager:
   - Still function because the access listener restores the manager to the cache on next use
   - But the `InstructionSet` is destroyed, so `getOperator()` will recompile

---

## Configuration

| Environment Variable | Default | Description |
|---------------------|---------|-------------|
| `AR_INSTRUCTION_SET_REUSE` | `true` | Enable/disable signature-based instruction caching |
| `AR_REDUNDANT_COMPILATION` | `true` | Allow multiple evaluables with same signature to compile independently |
| `AR_HARDWARE_VERBOSE_COMPILE` | `false` | Log compilation events |

**In code:**

`ScopeSettings.enableInstructionSetReuse` is `final`: it is read from
`AR_INSTRUCTION_SET_REUSE` once and never changes while the JVM runs. To force a fresh
compilation in a test, clear the shared cache with `DefaultComputer.evictAllInstructions()`.

```java
// Disable redundant compilation (second evaluable with same
// signature skips compilation if instructions already exist)
AcceleratedComputationEvaluable.enableRedundantCompilation = false;
```

---

## Relationship to Heap

`Heap` and instruction caching are **independent** systems that operate at different levels:

| Aspect | Heap | Instruction Caching |
|--------|------|-------------------|
| What it caches | Memory allocations (Bytes) | Compiled kernels (InstructionSet) |
| Scope | Thread-local, per-stage | Global, per signature and compute context |
| Lifetime | Scope exit (push/pop) | Until eviction from FrequencyCache |
| Resource type | Memory buffers | Native compiled code |

**Important:** `Heap.stage()` destroys `OperationAdapter` wrappers (via `HeapDependencies`) but does **not** invalidate the instruction cache. A destroyed `OperationAdapter` will trigger recompilation only if the `InstructionSet` within its `ScopeInstructionsManager` has also been independently destroyed (e.g., by cache eviction).

---

## Thread Safety

| Component | Thread Safety | Mechanism |
|-----------|--------------|-----------|
| `ScopeInstructionsManager.getOperator()` | Thread-safe | `synchronized` method |
| `ScopeInstructionsManager.getInstructionSet()` | Thread-safe | `synchronized` method |
| `FrequencyCache.prepareCapacity()` | Thread-safe | `synchronized` method |
| `FrequencyCache.get()/put()` | NOT thread-safe | Requires external sync |
| `DefaultComputer.getScopeInstructionsManager()` | Depends on caller | No internal sync |
| `ProcessArgumentMap` | NOT thread-safe | Created per-operation |

The instruction cache in `DefaultComputer` is accessed from compilation paths that may run on different threads. Compilation is serialized by `ScopeInstructionsManager.getOperator()` being synchronized, but cache operations (`FrequencyCache.get`/`put`) are not internally synchronized.

---

## Common Pitfalls

### Null Signatures Disable Caching

If any input in a computation tree does not implement `Signature` or returns null from `signature()`, the entire chain returns null and instruction caching is disabled for that operation. This is by design -- without a complete signature, structural identity cannot be guaranteed.

**Symptom:** Every evaluation triggers a fresh compilation.
**Diagnosis:** Check whether `signature()` returns null for the computation.

**Common concrete causes.** Provider leaves no longer null the signature (aggregation-target
buffers now contribute an `&aggRoot=N` suffix instead — see the *Signatures* caveat). The
remaining sources of null signatures are computations that opt out because their generated code
depends on state a standard signature cannot see:

- `DefaultTraversableExpressionComputation` constructed without `generateSignature` (the
  common constructors default it to false), since its expression function is an arbitrary
  lambda. Factory methods that produce a fixed, name-identified expression pass true.
- An `Assignment` whose destination or value lacks a signature.

To diagnose, log `Signature.of(producer)` for each stage of the graph; the first stage that
reports `null` identifies the opted-out node, and everything enclosing it inherits the null.

### Buffer Offset Defeats Cross-Instance Reuse

Even when signatures are non-null, the provider leaf includes the referenced buffer's `offset`
and `memLength`. Two structurally identical computations built in *separate* `Model`/scene
instances reference freshly allocated buffers at different offsets, so they get different
signatures and recompile rather than share a kernel.

**Symptom:** Rebuilding the same computation graph in a new instance recompiles every kernel;
`NativeCompiler.getTotalInstructionSets()` grows by the full kernel count on each rebuild.
**Diagnosis:** Compare `signature()` strings across instances; differing `offset:memLength`
prefixes confirm the cause.

### Eviction Triggers Recompilation

When a `ScopeInstructionsManager` is evicted from the `FrequencyCache`, its `InstructionSet` is destroyed. If a lingering operation reference still points to the manager, the next `getOperator()` call will recompile from scratch.

**Symptom:** Periodic compilation spikes in long-running applications.
**Diagnosis:** Monitor `HardwareOperator.recordCompilation()` calls over time.

### Argument Substitution Requires Process

The argument substitution mechanism (`ProcessArgumentMap.putSubstitutions()`) requires the computation to implement `Process`. If the computation is not a `Process`, the reuse path falls back to full recompilation with a warning:

```
Unable to reuse instructions for <name> because <computation> is not a Process
```

### enableRedundantCompilation Interaction

When `enableRedundantCompilation` is true (default), `AcceleratedComputationEvaluable.confirmLoad()` will compile even if an instruction manager already exists. This is safe but wastes compilation effort. Setting it to false prevents redundant compilations but may cause issues if the instruction manager's `InstructionSet` has been destroyed.
