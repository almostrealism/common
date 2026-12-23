# Metal Commit-Cause Attribution

## Table of Contents

- [Overview](#overview)
- [What Gets Measured](#what-gets-measured)
  - [Per-Runner Cause Counters](#per-runner-cause-counters)
  - [The Requester Distribution](#the-requester-distribution)
- [Taking a Measurement](#taking-a-measurement)
- [Interpreting the Results](#interpreting-the-results)
  - [Healthy vs. Collapsed Batching](#healthy-vs-collapsed-batching)
  - [Reading Requester Names](#reading-requester-names)
  - [Common Fingerprints](#common-fingerprints)
- [Worked Examples](#worked-examples)
- [Pitfalls](#pitfalls)

---

## Overview

On Metal, dispatches are *encoded* into an open command buffer and only run once that
buffer is *committed*. `MetalCommandRunner` batches encoded dispatches until the open
buffer reaches its dispatch bound (`MAX_OPEN`), until something on the host waits for a
result (`MetalSemaphore.waitFor()`), which commits the buffer on demand, or until the buffer
holds at least `SubmissionStream.minIdleCommit` dispatches while the GPU has finished everything committed
before it, in which case it is committed early so the GPU runs that work while the host
encodes what follows (`AR_HARDWARE_IDLE_COMMIT`, zero disables). Sustained
throughput therefore depends on commits happening at the runner's own cadence (`MAX_OPEN`
while the GPU is busy, idle commits while it keeps up) rather than being forced by host
waits: a workload committing every few dispatches instead of every few dozen or hundred has
had its batching collapsed by synchronous waits.

The commit-cause attribution instrumentation answers the two questions that matter when
that happens:

1. **Why did each commit occur?** — partitioned by cause counters on the runner.
2. **Which operations forced the host-wait commits?** — recorded per requester in a
   `DistributionMetric`.

No configuration is required; the instrumentation is always on and has negligible cost.

## What Gets Measured

### Per-Runner Cause Counters

Each `MetalComputeContext` owns one `MetalCommandRunner` (obtained via
`MetalComputeContext.getCommandRunner()`), and each runner partitions its total commit
count by cause:

| Accessor | Meaning |
|---|---|
| `getCommitCount()` | Total command-buffer commits |
| `getHostCompleteCommitCount()` | Commits forced by a host-side wait (`complete()`, reached through `MetalSemaphore.waitFor()`) |
| `getMaxOpenCommitCount()` | Commits from the open buffer reaching its dispatch bound — the expected steady-state cadence while the GPU is busy |
| `getIdleCommitCount()` | Commits made early, once the open buffer holds `minIdleCommit` dispatches, because the GPU had finished everything committed before it — the steady-state cadence while the GPU keeps up (see below) |
| `getQuietCommitCount()` | Commits of an open buffer that no dispatch joined for `SubmissionStream.quietCommitMicros`, so work nobody waits for still runs and releases its memory (see below) |
| `getBridgeCommitCount()` | Commits forced so a dispatch that bridges a *foreign* dependency starts a fresh buffer (see below) |
| `getDestroyCommitCount()` | Commits performed while tearing the runner down |

The cause counters are counted when the runner *closes* a buffer, while `getCommitCount()`
is counted when a closed buffer is actually *committed*. A closed buffer is committed only
once every host-signaled bridge encoded into it (and into every buffer closed before it) has
been signaled, so while buffers are held waiting for a bridge the cause counters sum to more
than the total; once no buffer is held they sum to it exactly. All are written on the runner's
executor thread and safe to read from any thread.

**Idle commits.** A command buffer runs only once it is committed, so while the GPU has nothing
to do every dispatch waiting in the open buffer is work it could already be doing. When the
open buffer holds at least `SubmissionStream.minIdleCommit` dispatches and the most recently
committed buffer has finished on the GPU, the runner commits the open buffer at once, and the
GPU runs it while the host encodes the next one. A buffer that waits for a host-signaled
bridge, or that would be held behind one, is never committed early: it could not reach the GPU
until the bridge is signaled. Whether a buffer ends with an idle commit or at `MAX_OPEN`
depends on how fast the GPU finishes the work committed before it, so the same workload can
split its commits between `getIdleCommitCount()` and `getMaxOpenCommitCount()` differently
from run to run; compare their sum across runs, not either count alone.

The idle-commit policy itself is not Metal's: the threshold, the decision to close a batch
early (`SubmissionStream.closeEarlyIfIdle`) and the idle-commit count belong to
`SubmissionStream`, the coordination every backend runner shares. A runner supplies only what
is native to it, by overriding `canCommitToIdleDevice()` (whether its device has finished
everything committed) and `closeOpenBatch()` (how it closes its open batch). Any runner that
holds submissions back in a batch the device does not see until it is committed gets idle
commits by overriding both and calling `closeEarlyIfIdle` after each submission. A runner that launches every submission as it is
admitted, as the CUDA runner does, never holds work back from an idle device, so there is
nothing for it to commit early.

**Quiet commits.** An open buffer is otherwise committed only when it is full, when the GPU is
idle as a dispatch is encoded, or when a host wait needs it, so dispatches nobody waits for could
stay in it, never run, and keep the memory their arguments reserve. Once an open buffer holding
dispatches has gone `SubmissionStream.quietCommitMicros` (`AR_HARDWARE_QUIET_COMMIT`) without a
new dispatch, it is committed. The delay is measured from the last dispatch, so back-to-back
dispatches still share a buffer, and a buffer that waits for a host-signaled bridge, or would be
held behind one, is checked again later instead. Like the idle-commit policy, this one belongs to
`SubmissionStream` (`closeWhenQuiet()`, timed by `QuietCommitDeadline`). A batching runner supplies
only `runOnStreamThread`, `getOpenBatchSize` and `canCommitOpenBatch`. Once committed, a buffer
is drained when Metal reports it finished, through its completed handler, whether or not any
thread waits for it; `getCompletionDrainCount()` counts those drains, and
`getDrainedWaitCount()` counts the waits that found their buffer already drained.

**Bridge commits.** A dispatch whose `dependsOn` is a foreign `Semaphore` (produced by
another backend, another Metal context, or a composite latch) is ordered by encoding a
GPU wait on a fresh per-bridge `MTLSharedEvent`, signaled from the host when the foreign
work settles (`enableHostSignaledBridges`, default on). The submitting thread does not
block (unless `MAX_HELD` closed buffers already wait for bridges, see
[semaphore-coordination.md](../../../docs/internals/semaphore-coordination.md)), but if the
open buffer already contains work it is closed first — a composite
completion over this runner's own semaphores resolves by completing their whole buffer,
so a buffer containing both those dispatches and the bridge wait could never complete.
Each buffer closed this way increments `getBridgeCommitCount()`. A workload whose
bridge commits approach its bridged-dispatch count is fragmenting buffers around bridges;
grouping same-context members so bridges land at buffer starts restores batching.

A dependency on several completions of the runner's *own* dispatches is not a composite and
is never bridged: `Semaphore.all` first folds completions through `Semaphore.merge`, and
`MetalSemaphore.merge` represents two dispatches of one runner by the later of them (the
runner encodes and signals in order). Only composites that mix a Metal completion with a
foreign one are bridged, and each such composite costs the commits its member waits force
in addition to the bridge commit. A zero
bridge count on a workload with cross-context dependencies means those dependencies never
reach `submit` as dependencies at all — typically because non-submittable members in the
composite force per-member waits that chop the chain first (see the composite
fingerprint below).

To obtain the runner for the shared Metal context:

```java
MetalComputeContext metal = Hardware.getLocalHardware()
        .getComputeContexts(false, true, ComputeRequirement.MTL).stream()
        .filter(MetalComputeContext.class::isInstance)
        .map(MetalComputeContext.class::cast)
        .findFirst().orElse(null);

MetalCommandRunner runner = metal.getCommandRunner();
```

### The Requester Distribution

`MetalCommandRunner.hostCompleteRequesters` (metric name `mtlHostCompleteRequesters`) is
a `DistributionMetric` recording every **commit-forcing** host wait, keyed by the display
name of the operation whose completion was waited. Waits that force no commit (the
buffer was already committed, or already completed) are deliberately *not* recorded —
they cost nothing attributable, so the distribution contains exactly the events that
break batching.

The requester identity travels with the completion handle: `MetalCommandRunner.submit`
receives the dispatching operation's `OperationMetadata` and creates the dispatch's
`MetalSemaphore` carrying it, so `waitFor()` can attribute the wait no matter who
performs it or on which thread. Kernel dispatches are labelled with their compiled
kernel name (from `MetalOperator.getMetadata()`); copies queued by
`MetalComputeContext.copy` (dispatches of its copy kernel) are labelled `mtlCopy`.

The distribution is **static** — one histogram across all runners and the whole JVM —
so measurements over a window must snapshot and diff (see below).

## Taking a Measurement

The pattern is snapshot → run the workload → diff:

```java
// Warm up first so compilation and first-use setup are excluded
runWorkloadOnce();

long baseTotal = runner.getCommitCount();
long baseHost = runner.getHostCompleteCommitCount();
long baseMaxOpen = runner.getMaxOpenCommitCount();
long baseIdle = runner.getIdleCommitCount();
Map<String, Integer> baseCounts =
        new HashMap<>(MetalCommandRunner.hostCompleteRequesters.getCounts());

runWorkload();   // the window being measured

long commits = runner.getCommitCount() - baseTotal;
long host = runner.getHostCompleteCommitCount() - baseHost;
long maxOpen = runner.getMaxOpenCommitCount() - baseMaxOpen;
long idle = runner.getIdleCommitCount() - baseIdle;

MetalCommandRunner.hostCompleteRequesters.getCounts().entrySet().stream()
        .map(e -> Map.entry(e.getKey(),
                e.getValue() - baseCounts.getOrDefault(e.getKey(), 0)))
        .filter(e -> e.getValue() > 0)
        .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
        .forEach(e -> log("requesterWaits=" + e.getValue() +
                " requester=" + e.getKey()));
```

Normalize by the workload's natural unit (training step, audio tick, frame) —
`commits / steps` is the headline number, and the split between host and maxOpen + idle
tells you whether those commits are forced or the healthy cadence.

## Interpreting the Results

### Healthy vs. Collapsed Batching

- **Healthy sustained workload:** commits are dominated by `getMaxOpenCommitCount()` and
  `getIdleCommitCount()` (idle commits when the GPU keeps up with the host, `MAX_OPEN`
  commits when it does not), plus a small number of host-wait commits at genuine
  boundaries (the end of a `run()`/`evaluate()` at the top of the call stack).
- **Collapsed batching:** commits are dominated by `getHostCompleteCommitCount()`. The
  requester distribution then names the operations whose completions were being waited.

### Reading Requester Names

A wait is attributed to the operation whose semaphore was waited — the *waited*
dispatch, not the caller that performed the wait. Two consequences:

- Kernel names (e.g. `f_packedCollectionEnumerate_412`) identify the compiled operation
  whose completion someone required synchronously. Finding the *caller* is the follow-up
  step (a debugger breakpoint or stack capture in `MetalSemaphore.waitFor()` filtered by
  that requester).
- `mtlCopy` means the waited semaphore belonged to a copy dispatch. Because copy-out
  copies are chained *after* kernels, a boundary that waits "for the operation" often
  actually waits the trailing copy-out — so a large `mtlCopy` share can reflect
  either synchronous copy machinery or ordinary boundary waits whose chain tail is a
  copy. Distinguish them by whether the copy waits scale with the number of copies or
  with the number of boundaries.

### Common Fingerprints

- **Every commit host-forced, `maxOpenCommits + idleCommits == 0`:** no batching is
  surviving at all; every unit of work ends in a synchronous wait.
- **Each of N distinct kernels waited exactly once per step:** per-member boundary waits
  inside a composite operation — some layer of the composition is completing its members
  synchronously instead of chaining their semaphores.
- **One requester dominating:** a single synchronous consumer (often a cross-context
  read: another backend reading Metal-produced memory must wait for it, and the wait
  commits).

## Worked Examples

- `SemaphoreChainBatchingTest` (engine/utils) — unit-level: verifies chained dispatches
  share a command buffer, that a commit-forcing wait increments the host-complete count
  and records its requester, and that `CompletionConsumer` delivery issues a dispatch
  with no commit.
- `CommitCauseMeasurementTest` (engine/utils) — workload-level: runs a small dense model
  for 20 training steps (forward and backward, with layer inputs and outputs recorded by
  kernel assignments) and for 20 forward passes of the same model compiled for inference,
  which records no layer input and runs no backward pass, and logs the full breakdown and
  top requesters of each. The difference between the two is the commit cost of input
  recording and backpropagation. Use it
  as the template for measuring any other workload.

## Pitfalls

- **Warm up before snapshotting.** Compilation, first allocations, and instruction-set
  setup produce one-off commits that pollute a cold-start window.
- **The distribution is JVM-global.** Always diff against a snapshot; never read raw
  counts as a window measurement. Concurrent Metal work from other threads lands in the
  same histogram.
- **Counters are per runner.** A process with multiple Metal contexts (multiple data
  contexts) has multiple runners; measure the one your workload dispatches to, or sum
  across them.
- **Only commit-forcing waits are attributed.** The absence of a requester in the
  histogram does not mean it was never waited — only that its waits never forced a
  commit. `getCommitCount()` deltas remain the ground truth for batching behavior.
- **For what happens *inside* a kernel**, this tool is the wrong instrument — use the
  operation profile (`OperationProfile` written to `<module>/results/*.xml`) and its
  analysis tooling instead. Commit attribution tells you about dispatch and wait
  structure, not kernel content or timing.
