---
status: proposed
created: 2026-12-07
closed:
tracker: []
---

# Device memory reservations: ownership, roles and pools

This plan has two parts. The first sets out the long-term framework for device memory management
the platform needs. The second picks the minimal short-term changes for the open memory-release
pull request on `fix/tree-note-source-sort-contract`. Each short-term change has to be a first step
of the long-term framework, not a detour around it.

## 1. Where we are and how we got here

### The problem that started the branch

Generating clip after clip with `StableAudio3` grew device memory without bound: 6.9 GB after the
first generation, then 8.9, 9.0 and 10.3 GB. Allocation traces showed three sources, and all three
were memory with no owner. Nothing destroyed it, and only the garbage collector ever reclaimed it,
by finalizing its `NativeRef`. With a 4 GB Java heap the collector rarely runs.

1. **Sized argument destinations.** `ProcessDetailsFactory.construct` creates them for kernel
   arguments that are hoisted into their own dispatch, and registers them with
   `Heap.addCreatedMemory`. That call does nothing when no `Heap` stage is active, which is the
   normal case for a compiled model.
2. **Evaluate-ahead argument results.** An argument computed by a nested dispatch that is not a
   kernel is requested with *no destination*. The nested invocation then allocates its own output,
   which goes to the `Heap` as well, so again nothing owns it.
3. **Computed copy sources.** `MemoryDataCopy`, used for layer output recording, requests its
   source with no destination: one fresh output per layer per pass, read once by the copy and then
   dropped.

Separately, a compiled model held several GB of **layer activation buffers** that are only needed
while a pass runs. That is not a leak, but it is memory a client wants back while the model sits
idle.

### What the branch did, and why it was rejected

The first fixes all took the same form: attach a `Runnable` that releases memory to some event in
the future, then write such a `Runnable` for each leak. That covered `CompletionConsumer.adopt`,
`AcceleratedProcessDetails.addArgumentRelease`, `MemoryDataCopy.Delivery.adopt`, a
`java.lang.ref.Cleaner` in `MemorySharingRegime`, a kill switch for all of it, and a test helper
that polled `System.gc()`. Each of them is a finalizer under another name. Memory ended up released
by whoever happened to hold a callback, not by the object it belongs to. The tests went green, but
the system had no more structure than before, and none of it moves the platform toward deciding
when memory can be reclaimed. It was all removed.

The rule the purge established is the foundation of everything below:

> **Device memory is owned by an object.** That object's `destroy()` destroys the memory. When the
> owner's lifetime ends, it is destroyed by whatever owns *it*. No callback, cleaner or collector is
> part of that chain.

> **An object owns only the memory it creates.** There is never a method, public or otherwise
> general purpose, that hands an object existing memory to own ("add owned memory", "adopt",
> "you own this now"). Such a method lets any caller attach any reservation to any object, which
> severs the reservation from the object it actually belongs to, and every shortcut then routes
> its leaks through it. Ownership follows creation: an object that needs memory creates it, through
> a method named for exactly what it creates, and records it privately. A second version of this
> branch made exactly this mistake (`addOwnedMemory` on `AcceleratedProcessDetails` and on
> `DefaultCellularLayer`), and it was rejected for the same reason as the callbacks.

The rule is applied in these places today:

- `AcceleratedProcessDetails` is now `Destroyable`. It creates the temporary destinations of its
  invocation itself (`createTemporaryDestination`, `createTemporaryDestinationFor`), owns them, and
  is destroyed when that invocation's completion settles. `ProcessDetailsFactory.construct` creates
  the details before binding any argument, so that it never has memory to hand them.
- `MemoryDataCopy`'s compiled runner owns one reusable buffer for a computed source.
- `MemoryDataAdapter.evict()`/`restore()` and `MemorySharingRegime.evict()`/`restore()` let an owner
  give back the memory of a buffer whose contents do not have to survive. The `MemoryData` object
  and every kernel bound to it stay valid, because kernels resolve `getMem()` on each dispatch.
- `CompiledModel.releaseActivations()`, `StableAudio3.releaseWorkingMemory()` and
  `Clap2.releaseWorkingMemory()` use eviction to drop activations between passes.

The second and third of those were written as bespoke methods on each class. They are early
versions of the concepts below, and the short-term work should give them a common shape instead of
adding more such methods.

## 2. The long-term framework

### 2.1 A reservation has a role

Today, almost everywhere, a reservation is just `provider.allocate(size)`. The only thing a caller
can say about it is `MemoryData.isTransient()`. That flag is enough for `MemorySharingRegime` to put
buffers on shared blocks, but it is not enough to decide **when memory may be taken away and how it
comes back**.

Look at what an ML model holds. Each group of memory has its own answer to "may it be freed, and
what does it cost to get it back?":

| Role | Examples | May be freed when | How it comes back |
|---|---|---|---|
| **Parameter** | weights, embeddings | the model is idle and memory is needed elsewhere | **reloaded** from where it came from (a `StateDictionary` file, a protobuf store) |
| **Control** | token position, diffusion step, flags | never while the model exists (it is tiny) | — |
| **State** | KV cache, recurrent state, optimizer moments | only when the owner says the sequence or episode is over | not at all: it is lost, so freeing it is the owner's decision |
| **Working** | intermediate activations, layer records, shared transient blocks | between passes, while the model is deactivated | **recomputed**, because the next pass rewrites it before reading it |
| **Scratch** | per-invocation argument destinations, staging outputs | when the invocation's completion settles | never needed again |
| **Result** | an output handed to a caller | when the caller destroys it | the caller's business |
| **Cache** | a memoized value, such as a carried-over constant or a cached render | at any time, under pressure | **recomputed** on the next read |

The role is a fact about the *purpose* of a reservation, and only the code that makes the
reservation knows that purpose. The `isTransient()` flag already follows this principle: "only the
code that allocates memory can declare it." The framework generalizes it. A reservation states its
role when it is made, and the transient flag becomes one consequence of the role (`Working` and
`Scratch` are transient).

### 2.2 Pools sit between MemoryData and MemoryProvider

A `MemoryData` reserves through a **pool for its role** instead of calling a provider directly.
Each pool knows how its reservations may be reclaimed:

- **long-term pool** (Parameter, Control, State, Result): never reclaimed by the system. A
  Parameter reservation registers a *reload source*, so it may be **demoted**: the device copy is
  freed and the data falls back to its source.
- **working pool** (Working): reservations belong to a *working set*, the thing that gets activated
  and deactivated (§2.4). Deactivating the set evicts them all, and activating it restores them.
- **scratch pool** (Scratch): reservations belong to one invocation (`AcceleratedProcessDetails`)
  and die with it. This is also the natural place for size-bucketed reuse, so that per-invocation
  buffers are recycled instead of reallocated. `DestinationSlot` leasing already does a narrow
  version of this.
- **reclaimable pool** (Cache, best-effort): when an allocation in another pool would fail, the
  pool may evict reservations here in least-recently-used order. A reader restores the data before
  it reads it, and an evicted cache entry is recomputed.

A pool is an object, and it owns its reservations. Reclaiming memory means the pool calling
`evict()` on a `MemoryData` it holds. It never means invoking a callback someone registered.

### 2.3 Providers report whether their reservations compete

Evicting something only helps if it frees space in the memory the new allocation needs. Unified
memory on Apple silicon competes with host RAM. Discrete GPU memory competes only with itself. A
file-mapped protobuf store competes with nothing, since its clean pages are free to drop. Today
`CollectionDataMemoryProvider`'s file-mapped weights are reallocated into the device provider the
first time a kernel touches them (`HardwareOperator.reassignMemory`), and from then on they count
against device memory forever.

So a `MemoryProvider` should be able to answer:

- `competesWith(MemoryProvider other)`: does releasing a reservation here make room there?
- allocation accounting (`getAllocatedMemory()`, currently only on `HardwareMemoryProvider`, which
  is why tests use `instanceof` today) and a capacity or budget.

That is what turns "demote a parameter to its source" into a real decision rather than a guess.

### 2.4 Working memory is activated and deactivated

The user-facing contract is:

> Load a model, compile it, use it. Then deactivate it: its intermediate data is freed, and its
> weights are marked as available to reclaim if memory is needed for something else. Come back and
> use it again: it is reactivated, and weights are reloaded from disk if they were reclaimed,
> without the caller asking.

This is an interface, in essence:

```java
public interface WorkingMemory {
	void activate();    // reserve (restore) everything the next pass needs
	void deactivate();  // release working memory; mark parameters reclaimable
	boolean isActive();
}
```

It would be implemented by `MemorySharingRegime`, `CompiledModel`, and composite owners such as
`StableAudio3`, `Clap2` and a conditioner, which deactivate their parts. A forward pass on an
inactive compiled model activates it first, as `submitForward` already restores evicted records.
Deactivation releases **Working** memory and *permits* reclamation of **Parameter** memory. It never
touches **State**, which only its owner may reset.

### 2.5 Producers become reservation-aware

Some of this belongs on the producers that describe memory, not on the code that calls them:

- A **reload-aware provider producer** (the "smarter `CollectionProviderProducer`"): a provider for
  a collection whose contents can be reloaded from a source. Its evaluable restores the data from
  that source when the device copy has been reclaimed, so the kernels that read it never see an
  evicted buffer.
- A **recompute-aware destination producer** (the "smarter `MemoryDataDestinationProducer`"): a
  destination that says "store the result here, but if the memory is needed, throw it away and I
  will compute it again the next time it is read". It reserves through the reclaimable pool. On a
  read, an evicted destination re-runs the computation that fills it.

Both are *descriptions* in the computation graph. That fits the fundamental rule: the graph states
what each buffer is for, and the runtime chooses where it lives and when it goes.

### 2.6 Invariants for every step on the way

1. Every reservation has exactly one owning object: the object that created it. No method hands an
   object existing memory to own, and no callback releases memory. The one transfer is a result an
   evaluation returns to its caller, who then owns it as the caller of any constructor would.
2. An owner's lifetime is bounded by its own owner's lifetime. The chain ends at something the
   application holds (a model, a scene, a population) or at an invocation, whose lifetime is
   bounded by its completion.
3. The system may *reclaim* (evict) only reservations whose role allows it, and reclaiming never
   invalidates the `MemoryData` object. Only its owner *destroys* it.
4. No JVM-global state decides how one owner's memory is treated. (`MemorySharingRegime`'s static
   count of hidden-memory retainers violates this: one compiled model that is dropped switches
   sharing off for the whole JVM.)

## 3. Short term: what PR #1252 needs

The goal is to stop the leaks, not to build the framework. Each item below is ranked by whether the
release needs it, and each says which part of §2 it puts in place.

### 3.1 Required: every destination the factory allocates belongs to the invocation

**Need.** Temporary destinations are disposed of when `AcceleratedProcessDetails` is destroyed, and
no `AcceleratedProcessDetails` outlives its invocation.

**State.** Sources 1 and 3 from §1 are owned now. Source 2, the evaluate-ahead argument, is not. It
is the one remaining leak, and it is behind both failing `TransientAllocationReleaseTest` cases and
`ArrangementGenomeMemoryTest`. Master has the same gap. The `adopt` callback only hid it.

**Change.** In `ProcessDetailsFactory.construct`, give an evaluate-ahead argument a destination the
factory allocates and adds to the details' owned memory, then request `evaluable.into(destination)`.
The sized-destination pass already does exactly this. The work is to size the destination from the
*argument's own* evaluable rather than from the kernel size. The attempt recorded earlier on this
branch failed for `ReshapeProducer` arguments ("Range exceeds collection size" on the
`DestinationEvaluable` host path). The fix belongs in how a reshaping evaluable creates or accepts a
destination: it must create its destination in the shape of what it delivers. It must not become a
special case in the factory, which has to stay correct for every `Evaluable`. Where an evaluable
truly cannot evaluate into a destination (it declares `UnsupportedOperationException`), the factory
treats the result as the argument's own memory and the gap is documented. It does not guess.

**Lifetime audit.** Confirm that every path that builds details destroys them: normal completion
(`whenSettled(process::destroy)`), synchronous completion, and failure
(`releaseResourcesAfterFailure`). Also confirm that nothing retains details past that point,
including the factory's `PreparedArguments` snapshot, consumers' downstream lambdas, and streaming
evaluables that are reused. Any such retention is fixed at its holder.

**Long-term role.** `AcceleratedProcessDetails` becomes the owner of the **Scratch** role. Its
`ownedMemory` is the scratch pool in its simplest form. Later the reservations it owns come from a
real pool, and nothing about who destroys them changes.

**Small, same direction.** `destinationLeases` is still a `List<Runnable>` (`slot::release`, from
master). Make it a list of the typed lease, so the details release leases through an object they
hold, not through a callback. This is mechanical, and it removes the last callback-shaped release
from the invocation path.

### 3.2 Required: `MemoryDataCopy`'s source buffer has a clear owner

The runner now owns one source buffer, but two problems were raised against it. First, `get()`
exposes the runner only as a `Runnable`, so a one-shot copy has no handle to destroy it with.
Second, overlapping submissions share the buffer. The short-term rule is the one §2.6 states:
whoever compiles the copy owns the compiled runner and destroys it. Operation lists and compiled
models already destroy the operations they compile. The plan is to verify that, make the runner's
`Destroyable` type visible to the code that compiles it, and make submissions of one runner
explicitly sequential (each submission depends on the previous copy's completion), which the runner
can track itself. Per-submission buffers are a scratch-pool concern and are deferred.

### 3.3 Decided: remove the bespoke release methods; keep only destroy-time ownership

Decision (owner, 2026-12-07): this pull request does as little as possible beyond closing the
leaks. The activation-release machinery is removed: `releaseActivations`, `releaseWorkingMemory`,
`setRetainWorkingMemory`, the conditioner's default no-op, `MemoryDataAdapter.evict`/`restore`,
`MemorySharingRegime.evict`/`restore`, and the restore-before-pass in `CompiledModel`. Activations
are bounded, so without that machinery a model holds more memory while idle, but its memory does not
grow. `WorkingMemory` will be defined in `base/code`, next to `Memory` and `MemoryProvider`. It and
reservation roles (§2.1) come in a separate branch after this one lands.

**Destroy-time memory (found while implementing; not fixed here).** After the master merge that
added `MemorySharingRegime`, building, using and destroying a `StableAudio3` (and its weights)
leaves about 583 MB on Metal, not 6 GB:

- 149 MB is the JVM-wide `KernelSeriesCache`, which outlives any one model by design.
- About 245 MB is auxiliary input buffers that `LayerRoutingFeatures.compose` creates in the
  transformer and the decoder.
- The rest is spread across smaller sites, conditioner tables among them.

This is per instance, not per generation, and master behaves the same way. The auxiliary input is
created by `LayerRoutingFeatures.compose` and owned by nothing; the fix is for the composed layer to
create it itself, not for `compose` to hand it to the layer. Nothing destroys these `Model`s
either. The owners (`StableAudio3`, `DiffusionTransformer`) cannot simply call `Model.destroy()`:
`DefaultCellularLayer.destroy()` also destroys the weight collections it was constructed with, and
those belong to the caller's `StateDictionary`. Fixing this needs layers to stop destroying weights
they do not own. That is the **Parameter** role of §2.1, so it fits the roles branch.

**Typed leases (§3.1) were dropped from this pull request.** `AcceleratedProcessDetailsCleanupTest`,
which exists on master, verifies failure aggregation through throwing `Runnable` leases. The leases
are master's own code and not a leak, so the change moves to the roles branch.

The rationale originally recorded for introducing the interface now follows.

### 3.3a (superseded) one `WorkingMemory` contract instead of bespoke release methods

The branch already releases activations between generations, and that is what keeps StableAudio3 at
weights-plus-kernels between clips. But it does so through methods each class names differently:
`releaseActivations`, `releaseWorkingMemory`, `setRetainWorkingMemory`, and a default no-op on
`AudioAttentionConditioner`. Replacing them with the `WorkingMemory` interface from §2.4 means
`deactivate()` = today's eviction and `activate()` = today's restore-before-pass. It changes no
behavior. It does mean that every later step (parameter demotion, pressure-driven reclamation)
extends one contract instead of a set of unrelated methods. Not adding the interface would leave
public API on the branch that the framework would have to deprecate.

Removing the conditioner's default no-op belongs here too. An implementation should either take
part in working memory or explicitly not, and the interface's absence should not pass for a no-op.

This is not needed to stop a leak, as the owner noted: activations are bounded, not growing. The
argument for doing it now is only that the branch is about to publish these methods. If the
interface is deferred, the bespoke methods should come out of the public API rather than ship.

### 3.4 Deferred, with the seed noted

- **Best-effort destinations (§2.5).** `MemoryDataAdapter.evict()`/`restore()` is the primitive the
  reclaimable pool will use. No short-term work.
- **Parameter demotion and reload (§2.3, §2.5).** Needs provider competition and a reload source.
  No short-term work. The weights reallocated by `reassignMemory` are where it will start.
- **JVM-global hidden-memory count (§2.6, invariant 4).** After the purge, a `CompiledModel` dropped
  without `destroy()` keeps sharing off JVM-wide, which was the original CI ordering failure. The
  real fix is owners destroying what they compile (the tracked follow-up), followed by scoping the
  count to a pool rather than to the JVM.
- **Allocation accounting on `MemoryProvider` (§2.3).** It replaces the `instanceof
  HardwareMemoryProvider` in `AllocationTestFeatures`.

### 3.5 Scope note on the branch

The branch also carries unrelated work: WAV `smpl` chunk support, `PopulationOptimizer` interrupt
and `Error` handling, the renderer cache and per-genome source windows, and the `WaveDataProvider`
cache. Those changes are reviewed and green. This plan does not touch them, but they make the pull
request hard to review as a memory change. Splitting them out is the owner's call.

## 4. Order of work

1. §3.1 evaluate-ahead ownership. Verify with `TransientAllocationReleaseTest`,
   `ProcessDetailsFactoryRecoveryTest`, `AcceleratedProcessDetailsCleanupTest`,
   `DestinationReuseTest`, and a `ReshapeProducer`-argument case that the earlier attempt broke.
2. §3.1 typed leases. Same tests.
3. §3.2 copy runner ownership and sequential submission: `MemoryDataCopyChainingTest`, plus a new
   test for a one-shot copy.
4. §3.3 `WorkingMemory` (if accepted): `CompiledModelRepeatedForwardTest`, `LayerBufferReuseTest`,
   `MemoryDataEvictionTest`, `StableAudio3GenerationTest` and `Clap2MemoryTest` on a node with
   weights.
5. On Metal, rerun `ArrangementGenomeMemoryTest`, `ArrangementGenomePeakMemoryTest` and StableAudio3
   repeated generation to confirm no growth.

## 5. Open questions for the owner

1. §3.3: adopt `WorkingMemory` now, or pull the bespoke release methods from the public API and add
   the interface later?
2. Where does `WorkingMemory` live? `base/hardware` sits next to `MemoryData` and
   `MemorySharingRegime`. Higher (relation, lifecycle) would let non-hardware owners implement it.
3. Should role (§2.1) start as an enum on `MemoryDataAdapter`, replacing the boolean transient flag,
   in this pull request or the next one?
