# Asynchronous Submission

How to run a sequence of operations without waiting between them, and where the work of ordering
them belongs. Read this before writing any loop that issues compiled operations, any code that
calls `Semaphore.waitFor()`, and any change to a `Submittable`, `Semaphore` or backend dispatch.
The backend mechanics are in [semaphore-coordination.md](semaphore-coordination.md).

## The contract

`Submittable.submit(Semaphore dependsOn)` issues an operation to run after the work `dependsOn`
stands for, and returns the operation's own completion. The caller does three things and nothing
else:

1. **Chain.** Pass each submission the completion of the one before it, and keep only the latest.
2. **Submit host work the same way.** Code that must run on the host takes part through
   `Submittable.of(runnable)`, which waits for its dependency, runs, and returns `null`. A host
   step is therefore exactly where the host waits, and nowhere else.
3. **Wait once, where host code needs the result.** Call `waitFor()` on the latest completion at a
   true host boundary: the end of a run, a read of device memory, a return to user code.

```java
Semaphore pending = null;
for (Submittable operation : operations) {
    pending = operation.submit(pending);   // never waits; the receiver orders it
}
if (pending != null) pending.waitFor();     // one wait, at the boundary
```

That is the whole of the caller's job, for one operation or for a million, for one backend or a mix
of native, Metal, OpenCL and host operations. `SimulationRunner.run` and
`OperationListRunner.submit` are written exactly this way.

The single wait is also where a failure arrives. Work that failed anywhere in the chain (a native
worker that threw, a Metal command buffer the GPU killed, host work that threw) is not settled as
if it had run: every completion ordered after it rethrows the failure, so the one `waitFor()` at
the end throws instead of returning a plausible but wrong result. The caller needs no check of its
own between submissions; the per-backend rules are invariant 7 in
[semaphore-coordination.md](semaphore-coordination.md).

## Ordering is the receiver's job

The implementation that receives `dependsOn` decides how to order after it: a Metal dispatch after
another Metal dispatch of the same runner is ordered by the command buffer, a native dispatch is
started when its dependency settles, a dispatch after a completion its backend cannot express
natively is bridged. The caller never needs to know which, and must not try to find out.

### What a caller must never do

- **Never inspect a completion to decide whether to wait.** No `instanceof` on a `Semaphore`, no
  method asking a semaphore whether it is "ordered on the device", no check of which backend
  produced it. Whether a dependency can be honoured without a host wait depends on the *receiver*,
  not on the semaphore, so a semaphore cannot answer the question, and a caller that asks it has
  taken over the receiver's job.
- **Never wait before submitting.** `dependsOn.waitFor(); op.submit(null);` serializes the host
  with the device. Pass `dependsOn` instead.
- **Never cap how far ahead it submits.** A "maximum steps in flight" or "wait every N submissions"
  setting in calling code compensates for a backend that cannot keep up. If the backend needs a
  bound, the backend applies it, at the resource that actually runs out (see below).
- **Never add a second submission method** (`chainOnDevice`, `submitOrdered`, ...) whose meaning
  depends on which backend is underneath. There is one: `submit`.

### When chaining does not work, the backend is broken

If chaining N submissions is slower than waiting after each, grows threads or memory with N,
produces wrong values, or hangs, the defect is in a receiver, and the fix goes there. Find it with
evidence before changing anything:

- a thread dump taken while a long chain is in flight shows what each pending submission holds
  (group the threads by stack; a group that grows with the chain is the defect);
- a long chain with one wait at the end, checked against the value the chain must produce, shows
  whether ordering holds (`ChainedSubmissionTest` does this for one backend and for alternating
  backends, and checks the thread count);
- backend warnings such as `commandBufferError=` in the log show work the device discarded.

Two receiver defects of this kind, both found by chaining plainly and both fixed in the receiver:

- **A thread per pending submission.** Every composition primitive on `Semaphore` (`then`,
  `onComplete`, `all`) and every native dispatch waited for its dependency on a parked thread, so a
  chain of N submissions held N threads. The fix was `Semaphore.onSettled`: completions that are
  told when their work settles (`LatchSemaphore`, `DeferredSemaphore`) register the callback
  instead, and the primitives and `NativeExecution` are built on it.
- **GPU work waiting for the host.** A Metal dispatch after a native one waits on an event the host
  signals. Committed ahead of that signal, hundreds of such command buffers sat on the GPU, and some
  outlived the GPU timeout and were killed, so their dispatches silently never ran. The fix was in
  `MetalCommandRunner`: a buffer is committed only once its bridges are signaled, and at most a
  bounded number of buffers (`MAX_HELD`) wait that way before any further dispatch that would open
  a new buffer, bridged or not, waits on its submitting thread.

- **A thread per pending callback on Metal.** `MetalSemaphore` kept the default `onSettled`, so
  every `onComplete` registered on Metal work parked a callback thread in `waitFor()` until the
  GPU finished, and a burst of N callbacks raised the thread count by N. The fix was in the
  receiver: `MetalSemaphore.onSettled` commits the buffer if it is open and is told by the
  buffer's completed handler when it has finished (`CommandBatch.whenFinished`), and
  `CALLBACK_EXECUTOR` became an `ElasticExecutor`, so a burst of settled callbacks shares a few
  threads instead of starting one each (`MetalSemaphoreSettlementTest`).

- **Memory per pending native dispatch.** A native dispatch with a dependency returns as soon as
  it is registered on that dependency, but the memory prepared for it (the temporary destinations
  of arguments evaluated ahead of dispatch, sized like the operation's output) is allocated when it
  is submitted. A simulation of 100 replicas of a 451-neuron network chained 10,000 steps ahead of
  the few it could run, each holding a 360 KB temporary, and exhausted direct memory within
  seconds; each `run()` of a few hundred steps had hidden it by ending in a wait. The fix is in
  `NativeExecution`: at most `maxPending` dependent dispatches (`AR_HARDWARE_NATIVE_PENDING`,
  64 by default) may be pending at once, and a further one waits on its submitting thread until one
  finishes. A thread that coordinates or runs a native dispatch never waits, since it may be the
  one that settles a pending dispatch's dependency (`ChainedSubmissionTest`).

The second fix shows what a legitimate bound looks like: it lives in the receiver, it is sized by
the resource that runs out (a command queue allows a bounded number of uncompleted command
buffers), and it costs nothing when nothing is waiting for the host. The bound is now part of the
`SubmissionStream` core every device runner is built on, so the CUDA runner applies the same kind
of bound to the submissions it holds behind a foreign dependency.

## Host work and listeners

A step that mixes host and device work is still one chain. Host work is a `Submittable.of`
submission, device work is a compiled operation, and both are submitted in program order:

```java
pending = Submittable.of(() -> listener.accept(step)).submit(pending);  // waits: host code runs
pending = input.submit(pending);                                         // device: no wait
pending = step.submit(pending);
```

Work that a listener would do on the device belongs in a compiled operation submitted next to it,
not inside the listener, so that only the code that truly runs on the host makes the host wait.

## Evaluations with arguments

`Submittable` is the contract for operations, which take no arguments. An evaluation that takes
arguments or writes into a destination it is given (an addition into a range of a buffer, a
compiled kernel re-run into a window it owns) is submitted through its `StreamingEvaluable` form
instead: `Delivery.request(evaluable, destination, dependsOn, args...)` requests the evaluation
bound to the destination, ordered after `dependsOn`, and returns once the dispatch has been
issued; the delivery's `getCompletion()` is what the next step chains on, exactly as a
`submit` result is. It requests `evaluable.into(destination)`, never `evaluable` itself, so the
compiled work is reused rather than built again for the request.

An evaluation that takes no arguments and is already bound to its destination is an operation,
and is submitted as one: `DestinationEvaluable` and `HardwareEvaluable` implement `Submittable`.
Their `submit` issues the bound evaluation after `dependsOn` and returns its completion; a host
evaluation (a short-circuit, or a kernel that cannot be submitted) waits for `dependsOn`,
evaluates and returns `null`, as `Submittable.of` does. `Assignment.get()` returns such a member
when it evaluates an isolated value straight into the assignment's destination, so an
`OperationListRunner` (a compiled model's forward or backward pass, for example) chains it like
any other member. While `HardwareEvaluable` was only `Runnable`, each of these members was wrapped
in a host step that waited for everything issued before it and then for its own result; on Metal,
removing those waits took each training step of `SyntheticDenseTrainingTest.denseClassification`
from five command-buffer commits to three.

Only a dispatch returns before its work has run. A request that can deliver only after its work has
finished (an evaluation that runs on the host, or one whose output is monitored and must be read)
is ordered after `dependsOn` on the host and delivered once that work is done. `Delivery.request`
then returns after the work, with no outstanding completion, and chaining on it adds no wait. If
`dependsOn` fails first, `Delivery.request` rethrows that failure. If the host evaluation itself
fails, the delivery's completion is a completion that has already failed, so the failure reaches
the one wait at the boundary like any other failure in the chain. The chained form is correct for
both kinds of request. Only the dispatch kind overlaps its work with the caller. A requester that
already holds the `StreamingEvaluable` to request uses `Delivery.from(source, dependsOn, args...)`,
which handles failures the same way.

```java
Evaluable<PackedCollection> add = add(v(shape(-1), 0), v(shape(-1), 1)).get();

Semaphore pending = null;
for (PackedCollection note : notes) {
    PackedCollection window = destination.range(note.getShape());
    pending = Delivery.request(add, window, pending, window, note).getCompletion();
}
if (pending != null) pending.waitFor();   // one wait, where the destination is read
```

`AudioSumProvider.sum(dest, in, dependsOn)` is this for audio additions, and the pattern renderer
uses it: the cached notes a render adds into its destination, and each batched window, are chained
and waited once, where they had been waited one addition at a time. On Metal every wait commits the
open command buffer and blocks until the GPU has run it, so this is one GPU round trip per render
instead of one per note. For the curated real-time scene (`GenerateAudioFileTest`, four minutes of
audio in 1024-frame buffers) it removed about 45 of the 99 waits per buffer, and on an M1 Ultra the
render took 405 seconds instead of 467.

## Operations with no data dependency

`Submittable.unordered()` returns an operation that is issued at once, with no dependency, and
whose completion covers both that operation and the `dependsOn` it was given. Anything chained on
that completion is still ordered after `dependsOn`; only the operation itself does not wait for it.
It is still submitted through `submit`, so it is not a second submission method, and its meaning
does not depend on the backend. It is for an operation that neither reads memory the prior work may
still be writing nor writes memory that work may still be reading — the copy of read-only kernel
arguments into per-invocation temporaries that `MemoryReplacementManager` makes is the example
(see the hardware module README). Never use it to make an operation that does depend on prior work
run sooner.

## Writing a receiver

A `Submittable` or backend dispatch that receives `dependsOn`:

- orders after it without blocking the submitting thread, and without holding a thread for as long
  as the dependency is pending; `dependsOn.onSettled(start)` is the primitive for starting work when
  a dependency it cannot express natively settles;
- returns its own completion, which must settle only once the work has finished (or failed), and
  must rethrow from `waitFor()` when the work failed or did not run because `dependsOn` failed;
- decides itself, wait by wait, what an interrupt of `waitFor()` does: a bounded step whose
  result the wait depends on (such as a drain that records a failure) waits through the interrupt,
  and an unbounded wait either does the same or throws. A completion whose `waitFor()` throws on an
  interrupt overrides `waitForUninterruptibly()` to wait instead. It never returns normally while
  the work is still pending, and a caller never checks the interrupt flag to make up for that.
  `MetalSemaphore` throws a `HardwareException` and logs one warning;
- applies any bound it needs itself, at the resource that runs out;
- when it executes its work in order on a device queue, extends `SubmissionStream`, which
  supplies the submission ordinal, same-stream ordering and merging, admission versus
  destruction, the hold bound, and the `FailureRecord` that fails every completion at or after a
  failed one (the shared model is described in
  [semaphore-coordination.md](semaphore-coordination.md#the-shared-runner-core));
- implements `onSettled` without parking a thread when its completion can be observed, and keeps
  the default (which waits, and so drives a completion that only progresses when waited for) when
  it cannot. `onSettled` callbacks always run on a background thread, never on the registering one.

## See also

- [semaphore-coordination.md](semaphore-coordination.md) — invariants and per-backend mechanics
- [simulation-loop-examples.md](simulation-loop-examples.md) — `SimulationRunner`, the canonical chained loop
