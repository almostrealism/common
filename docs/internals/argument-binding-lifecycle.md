# Argument Binding Lifecycle

How a compiled operation's arguments are bound to memory and prepared for each
invocation, and the invariants that keep long-lived `Evaluable`s correct. The code is in
`AcceleratedOperation`, `AcceleratedComputationOperation` and `ProcessDetailsFactory`
(base/hardware). Their javadoc is the reference; this page explains how the pieces fit
together and why they are built the way they are.

## The two levels of state

1. **Bindings** — the mapping from the compiled `Scope`'s arguments (including aggregated
   arguments that share one buffer, with per-argument offsets) to the operation's
   producers. They are derived from a specific compilation, held by the operation, and
   reused across invocations. `load()` establishes them lazily.
2. **Per-invocation preparation** — for one call with a given output and arguments,
   `ProcessDetailsFactory` decides how each argument is delivered: already-resolved
   memory, a constant (served from the constant cache when `enableConstantCache` is on),
   or a producer that must be evaluated first. It then starts those evaluations and
   collects their completions.

There is no separate "prepare arguments" pass any more. Preparation happens inside
`AcceleratedOperation.apply` via `getProcessDetails`.

## Invariants

### Build preparation state completely, then publish it

`ProcessDetailsFactory.prepare` builds an immutable `PreparedArguments` snapshot entirely
in local variables and assigns it only once it is complete. `construct(PreparedArguments,
Semaphore)` works only on locals. The snapshot owns none of the memory it refers to: the output
and the arguments belong to the caller, and the values of the constant arguments to the factory
(see "Constant values are owned by the factory and outlive every invocation reading them" below).

This matters because preparation can throw. One example is a kernel compile failure when
an aggregate kernel exceeds a device's buffer-argument limit: Metal's buffer table has 31
entries, so a kernel may declare at most 29 arguments (see `MetalOperator`).
An earlier design published partially built arrays before the failing step. Every later
call with the same output and arguments then took a fast path over the half-built state
and failed with a `NullPointerException`, permanently poisoning the shared compiled
operation and hiding the real error. Working on locals also removed a reentrancy hazard,
where a nested invocation overwrote the outer invocation's in-progress state. The
regression guard is `ProcessDetailsFactoryRecoveryTest`.

A compute context that knows its argument limit reports it through
`ComputeContext.getArgumentLimit()` (Metal: `MetalOperator.MAX_ARGUMENTS`, 29). An operation
folds its small arguments into the aggregate only when its structural argument bound — the
leaf positions of its `Process` tree plus the output, plus the arguments each position obtains
while its scope is prepared for a value that is not one of its inputs
(`ScopeLifecycle.getScopeArgumentCount`: a derivative's target, the collections an ordering
binds, `TraversalOrdering.getArgumentCount`, or every argument of the components a node prepares
along with itself — a switch's branches, a computation's dependent lifecycles, the producers an
adapter wraps — as `ScopeLifecycle.getPreparedArgumentBound` counts them), counted before any
de-duplication —
exceeds that limit (`ComputeContext.fitsArgumentLimit`); a kernel that provably fits
takes every argument directly. The kernel structure resources (the series cache and the
traversal operations) create arguments while such a kernel is generated, which are not leaves,
so `CompiledKernelStructureContext.prepareResources` keeps them within the room the bound
leaves under the limit (`AcceleratedOperation.getArgumentAllowance`). Folding therefore can no longer push a kernel past a known
limit. The limit checks only the arguments folding governs: a kernel whose ineligible
arguments (larger than `maxAggregateLength`) already exceed the limit still fails to compile,
and lowering `maxAggregateLength` still sends more raw arguments into the kernel signature.
Every kernel compiled under a known limit is checked against it after compilation
(`AcceleratedOperation.verifyArgumentLimit`), so such a kernel fails with a `HardwareException`
naming the cause — folding insufficient, folding unavailable, or an unreported scope argument —
rather than at the backend.
On a context with no known limit (the native backend) every eligible argument is folded, and
the failure, if any, still surfaces as a driver error.

### Argument evaluation is ordered after the dependency

When an operation is dispatched with a `dependsOn` completion, *every* part of its
execution must follow it, including the evaluation of producer arguments, not only the
kernel launch. The streaming protocol therefore carries the dependency:
`StreamingEvaluable.request(Object[] args, Semaphore dependsOn)` is implemented by
`EvaluableStreamingAdapter`, `DestinationEvaluable`, `HardwareEvaluable` and
`AcceleratedComputationEvaluable`. The kernel then runs on `Semaphore.all` of the argument
completions and `dependsOn`.

Without this, a hoisted argument evaluation could read a buffer before the dispatch that
writes it had finished. On Metal that can happen before the writing command buffer has even
committed. The CPU backend's near-synchronous execution hides the bug, so it shows up as
stale or zero data only on GPU backends. Chaining argument preparation also removed many
host-forced commits per step.

A separate hazard affects fused operation lists. When several members fuse into one
compiled operation, an isolated subtree of a later member is evaluated before the fused
kernel runs, so it can read memory an earlier member writes. No semaphore can order a
kernel after itself, so `OperationList.subdivide()` splits the list at write→read
boundaries instead.

### Destroying a compilation clears the bindings derived from it

The instruction cache can evict a shared instruction set while operations that used it
are still alive, for example a static map of refresh kernels held for the whole JVM. When
that happens, `AcceleratedComputationOperation.resetInstructions` clears the instructions
*and* calls `resetArguments()`. On next use, `load()` rebinds against the new compilation,
which may have a different argument or aggregate layout.

Before this was fixed, an evicted operation kept its old bindings and ran a freshly
compiled kernel through them. It raised no exception and no backend error; it simply wrote
nothing, or wrote to the wrong memory. The failure appeared only in JVMs with a long
compilation history, such as a full CI test group. The rebind is covered by
`InstructionEvictionRebindTest`, and instruction-cache signature collisions throw
`InstructionCacheCollisionException` (`InstructionCacheCollisionEnforcementTest`).

### Eviction waits for the dispatches reading the instructions

Eviction and `apply` run on different threads, so an eviction can land while another thread
is dispatching an operation bound to the evicted manager. Clearing the bindings (or freeing
the manager's native instruction set and kernel-structure resources) at that moment would
pull them out from under the running dispatch, including the kernel that runs asynchronously
after `apply` returns and reads memory those instructions own.

The coordination is at the manager, which owns the compiled instructions the whole dispatch
depends on. `AcceleratedOperation.apply` retains the manager it binds to
(`InstructionSetManager.retainForDispatch`) for the entire dispatch, releasing it only when
the dispatch's completion settles. `ScopeInstructionsManager.destroy` defers — it records the
request and returns — while any dispatch is retained, and performs the destroy (native
instructions, structure resources, and the binding-reset listeners together) only once the
last dispatch completes. The bindings are therefore never reset mid-dispatch, and because the
manager is not freed and recompiled underneath a running dispatch, the retained bindings stay
valid rather than going stale against a fresh compilation. The retain is a single
`synchronized` increment per dispatch on a manager whose `getOperator` already synchronizes,
so it adds no contention the dispatch did not already have. This is covered by
`InstructionEvictionRebindTest.evictionDeferredDuringConcurrentApply`.

### Constant values are owned by the factory and outlive every invocation reading them

A constant argument is evaluated once and its value is carried over to later snapshots,
including ones prepared for a different output. The value is owned by the factory, which
evaluates it into a destination of its own, so that a `Heap` stage active at the time does
not destroy it, and records it in its `SharedResources` (`io.almostrealism.lifecycle`), the
general holder of resources one owner keeps for concurrent readers. The value may be a view of that
destination, such as a repeat, and destroying a view does not in general destroy what it views,
so the destination is recorded with the value and destroyed with it. `reset()`, `setEvaluator`, `releaseMemoized()` (the factory is
`Memoizing`, and its operation forwards the release to it, called by `Producer.evaluate()` once its single evaluation
has produced the result, and by the `Heap` stage the operation was compiled in, if any, when
that stage exits) and `destroy()` retire the values. A retired value is destroyed as
soon as no invocation in flight has bound it, however many other invocations of the operation
overlap. While an invocation has begun but not yet bound its values, no retired value is
destroyed, since that invocation may still bind any of them.

An invocation begins reading (`SharedResources.begin`) before its constant values are bound, and it
is then owned by its `AcceleratedProcessDetails` (`readConstants`). The details end it when
their completion settles or when their dispatch is never issued; a construction that fails
ends it at once. Once it
has begun, the invocation checks that every value it is about to bind is still available
(`SharedResources.holdsAll`). A value may already have been destroyed, by a release. If so, the snapshot is prepared once more from its evaluables. Nothing that preparation
evaluates can be destroyed before the invocation ends.

A value the factory still holds whose memory can no longer be read, because other code destroyed
it or freed the block behind it, is reported with an `IllegalStateException` rather than evaluated
again. The test is `MemoryData.isAvailable()`, the same one that decides whether a snapshot can be
reused and whether a kernel accepts the argument.

`releaseMemoized()` also asks every argument evaluable to release what it memoized: those the
current snapshot holds, and those resolved when the operation was loaded. The second group matters
after a failed preparation, which leaves no snapshot referring to the evaluables it had run.

`KernelMemoryGuard` answers a different question: when a provider may release a native block
that has already been given up. It keeps only the native block, not the `MemoryData` handle a
destroy empties, and the arguments of a kernel are still prepared from that handle after they
are bound. That is why the owner of a constant needs this separate accounting to decide when
to destroy it. The compiled evaluables
are kept throughout, so a release causes the constants to be evaluated again, never a
recompilation.

## Practical consequences

- Holding a compiled `Evaluable` for reuse is safe and recommended, because eviction is
  handled by rebinding. Do not add code that caches bindings outside the operation.
- When a computation returns `0.0` or stale data only on a GPU backend or only in a long
  test run, suspect a dropped dependency or a stale binding. Inspect the kernel and its
  argument offsets with `ar-profile-analyzer` before adding logging.
- A producer that reports `isConstant()` must not read mutable memory, because constant
  arguments may be served from `ProcessDetailsFactory`'s constant cache.

## See also

- [semaphore-coordination.md](semaphore-coordination.md)
- [native-runtime-lifecycle.md](native-runtime-lifecycle.md)
- [backend-compilation-and-dispatch.md](backend-compilation-and-dispatch.md)
- `base/hardware/docs/INSTRUCTION_CACHING.md`
- [instruction-cache-benchmark.md](instruction-cache-benchmark.md)
