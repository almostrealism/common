/*
 * Copyright 2025 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.hardware.metal;

import io.almostrealism.concurrent.ConfinedExecutor;
import io.almostrealism.concurrent.HandOffWindow;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.profile.OperationMetadata;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.ctx.FailureRecord;
import org.almostrealism.hardware.ctx.SubmissionStream;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.DistributionMetric;
import org.almostrealism.io.SystemUtils;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Owns the Metal command-buffer lifecycle for a {@link MetalComputeContext}.
 *
 * <p>Dispatches are <em>encoded</em> into an open command buffer (not committed per dispatch) on a
 * single-threaded executor, so independent dispatches accumulate into one command buffer. Each
 * dispatch returns a {@link MetalSemaphore} — the operation's single completion handle — carrying
 * the next value of a {@link MTLEvent} timeline. Ordering between dependent dispatches is expressed
 * at the GPU level: when a dispatch is submitted with a {@link MetalSemaphore} dependency of this
 * runner, nothing is committed. A dependency in the still-open buffer is ordered by in-buffer hazard
 * tracking and costs no wait (only a merged completion's
 * {@link MetalSemaphore#getPriorBufferValue() prior buffer value}, if any, is waited for); a
 * dependency in an earlier, committed buffer is honored by encoding a wait for its event value, so
 * the GPU serializes the dependent after the dependency across buffers without a host stall, unless
 * a host wait has already drained that buffer, which leaves nothing to wait for. Only a foreign
 * dependency closes the open buffer first (see {@link #submit}).</p>
 *
 * <h2>Closed and committed buffers</h2>
 *
 * <p>A buffer stops accepting dispatches when it is <em>closed</em> (a host wait, the
 * {@link #MAX_OPEN} bound, the GPU running out of work once the buffer holds
 * {@link SubmissionStream#minIdleCommit} dispatches, the buffer going {@link SubmissionStream#quietCommitMicros quiet}, or a bridged
 * dispatch that must start a fresh buffer), and is
 * <em>committed</em> to the GPU only once every host-signaled bridge encoded into it has been
 * signaled, in the order the buffers were closed. The GPU therefore never holds a buffer that waits
 * for the host: a caller may submit dispatches ahead of the foreign work they depend on, and the
 * buffers wait on the host side, where no watchdog applies, rather than on the GPU, where a buffer
 * that waits longer than the GPU timeout is killed and its dispatches never run. Up to
 * {@link #MAX_HELD} buffers wait in this way; beyond that, a dispatch that would open another
 * waits on its submitting thread for the foreign work (see {@link #encode}), so foreign work that
 * the same thread would only start later must be started before that bound is reached.</p>
 *
 * <h2>Timeline signals</h2>
 *
 * <p>A command buffer signals the timeline once, encoded when it is closed: the signal carries the value
 * of the last dispatch encoded into it and fires when all of the buffer's work has completed (see
 * {@link #closeOpenBatch()}). The timeline is waited on by the GPU only from a later command buffer,
 * for a dispatch in a buffer that has already been committed, so that one signal releases every
 * such wait — later than a signal after the dispatch itself would, by the rest of that buffer's
 * work. Signaling after every dispatch instead would end each dispatch with a command-buffer-level
 * signal command, which costs the GPU tens of microseconds per dispatch and, for a kernel as small as
 * most kernels of a model's forward pass, costs far more than the kernel itself.</p>
 *
 * <p>{@link MetalSemaphore#waitFor()} is the only thing that blocks the host: it commits the
 * dispatch's buffer if still open and waits for it (and every buffer committed before it, since the
 * queue is serial) to finish on the GPU. The host sees the GPU finish a buffer in two ways: the
 * buffer's signal, which is visible on the timeline as soon as the GPU executes it, and the buffer's
 * completion, which Metal reports tens of microseconds later. A wait first polls the timeline for
 * the buffer's signal, for up to {@link SubmissionStream#completionSpinMicros} (the polling policy
 * every submission stream shares, see {@link SubmissionStream#pollForCompletion}), and falls back to
 * waiting for the completion when the signal does not arrive in that window or cannot be told apart
 * from a failure (see {@link #complete}).</p>
 *
 * <h2>Failures</h2>
 *
 * <p>A command buffer that Metal reports as failed (a GPU fault, or the watchdog killing a
 * stalled buffer) ran none of its dispatches, wrote none of their destinations and never
 * signaled its timeline value. The failure is recorded in the {@link FailureRecord} of the
 * runner's {@link SubmissionStream} (the model every backend shares), keyed by the timeline
 * value of the first dispatch in the failed buffer, and every wait for a dispatch at or after
 * that value throws it as a {@link HardwareException} &mdash; a waiter that drained the buffer, a
 * concurrent one, and one that arrives after the buffer was drained alike. The record is sticky:
 * a later buffer that encoded a GPU wait for one of the failed values can still complete without
 * an error of its own (the shared timeline is released by any higher value an independent
 * buffer signals), so its own status cannot be trusted and only the record can report it. A
 * failure of the foreign work a bridged dispatch waits for is recorded the same way, for the
 * bridged dispatch's value (see {@link #submit}). A recorded failure is never cleared (see the
 * bound and reset policy of {@link FailureRecord}): the runner, and the context that owns it, is
 * poisoned for the rest of its life.</p>
 *
 * <h2>Memory lifetime</h2>
 *
 * <p>Memory referenced by an encoded kernel must stay alive until the GPU has finished its command
 * buffer. Callers pass an {@code onComplete} callback to {@link #submit} that releases that memory;
 * the runner runs it only after the buffer the dispatch was encoded into has finished: its
 * completion has been reported, or a wait has observed its timeline signal, which the GPU executes
 * after all of the buffer's work (see {@link #complete}).</p>
 *
 * <p>These callbacks run when the GPU finishes the buffer, whether or not any thread ever waits for
 * it, so a caller that submits work and then fails before its wait still has that work run and its
 * memory released:</p>
 * <ul>
 *   <li><b>Completion is pushed.</b> Every buffer is committed with a Metal completed handler (see
 *       {@link CommandBatch#commit(Runnable)}). The handler runs on a Metal thread and only hands a
 *       drain of the finished buffers to {@link #executor} ({@link ConfinedExecutor#runLater}),
 *       which drains them oldest first, each task in its own autorelease pool. A buffer a waiting
 *       thread is registered on is left to that thread's wait, which drains it as before; a buffer
 *       already drained is not drained again, and a wait that arrives afterwards returns at once.
 *       A buffer that failed is recorded in the {@link FailureRecord} by that drain, as by any
 *       other. Once the runner is destroyed the hand-off is refused and the handler does nothing:
 *       {@link #destroy()} has drained every buffer itself. The handler is registered by a JNI
 *       operation compiled at runtime (see {@link MTLCommandBuffer#addCompletedHandler}); a host
 *       that cannot compile it has a finished buffer drained by the runner's next drain instead.</li>
 *   <li><b>A quiet open batch is committed.</b> An open batch holding dispatches is committed once
 *       no dispatch has been encoded into it for {@link SubmissionStream#quietCommitMicros}, the
 *       quiet-commit policy every batching stream shares (see
 *       {@link SubmissionStream#closeWhenQuiet()}), measured from the last dispatch, so
 *       back-to-back dispatches still share a buffer. The runner supplies only what is native to
 *       Metal: the check runs on {@link #executor} ({@link #runOnStreamThread}), and a buffer that
 *       waits for a host-signaled bridge is not yet committable ({@link #canCommitOpenBatch()}).</li>
 * </ul>
 *
 * <p>Objective-C memory: every executor task runs inside its own autorelease pool (see
 * {@link MTLAutoreleasePool#run}) so transient autoreleased Metal objects (encoders, the command
 * buffer's own autorelease reference) are drained per task and do not accumulate in the driver. The
 * open command buffer outlives its creating task, so it is retained explicitly when created
 * ({@link MTL#commandBuffer(long)}) and released ({@link MTLCommandBuffer#release()}) once it has
 * been drained, which Metal allows before it reports the buffer's completion: it keeps a committed
 * buffer, and the resources the buffer references, until the buffer completes.</p>
 */
public class MetalCommandRunner extends SubmissionStream<MetalSemaphore> implements ConsoleFeatures {
	/**
	 * Maximum dispatches encoded into one open command buffer before it is committed. This is a
	 * memory bound (it caps how much encoded-but-uncompleted work and how large an autorelease pool
	 * accumulate), not a behavioural switch — correctness does not depend on its value.
	 */
	public static final int MAX_OPEN = 256;

	/**
	 * Maximum closed buffers that may wait for host-signaled bridges before a further dispatch
	 * that would open a new buffer waits, on its submitting thread, for the oldest of them to be
	 * committed. A command queue allows a bounded number of command buffers that have not
	 * completed (64 by default), and opening one beyond it blocks; this keeps the buffers waiting
	 * for the host well within that bound, so the executor can always open the buffer a dispatch
	 * needs. Like {@link #MAX_OPEN}, a resource bound, not a behavioural switch.
	 */
	public static final int MAX_HELD = 16;

	/** Total dispatches encoded across all runners since the last reset. */
	public static final AtomicLong totalDispatchCount = new AtomicLong();
	/** Total command-buffer commits across all runners since the last reset. */
	public static final AtomicLong totalCommitCount = new AtomicLong();

	/**
	 * Returns the mean number of dispatches per committed command buffer (the effective GPU batch
	 * size) since the last {@link #resetBatchSizeCounters()}, or {@code 0} when nothing has committed.
	 *
	 * @return mean dispatches per commit
	 */
	public static double meanBatchSize() {
		long commits = totalCommitCount.get();
		return commits == 0 ? 0 : totalDispatchCount.get() / (double) commits;
	}

	/** Resets the batch-size counters; behaviour-neutral. */
	public static void resetBatchSizeCounters() {
		totalDispatchCount.set(0);
		totalCommitCount.set(0);
	}

	/**
	 * Distribution of commit-forcing host waits across the operations that requested them, keyed by
	 * the requester's {@link OperationMetadata#getDisplayName() display name}. Only waits that
	 * actually forced a commit are recorded (a wait for an already-committed buffer costs nothing
	 * attributable), so this distribution identifies which operations are responsible for breaking
	 * command-buffer batching.
	 */
	public static DistributionMetric hostCompleteRequesters =
			Hardware.console.distribution("mtlHostCompleteRequesters");

	/**
	 * Bridges a foreign dependency (a {@link Semaphore} not produced by this runner) by encoding
	 * a GPU wait on a fresh {@link MTLEvent} that is signaled from the host when the foreign work
	 * completes, so {@link #submit} never blocks on foreign completions. When disabled, a foreign
	 * dependency is bridged the old way: a blocking wait before the dispatch is encoded.
	 */
	public static boolean enableHostSignaledBridges = true;

	/**
	 * How long, in microseconds, the runner's thread and a thread waiting on it poll for each other
	 * before parking (the {@link HandOffWindow} of {@link #executor}). Every dispatch is encoded on
	 * the runner's thread while the dispatching thread waits, and a workload of small kernels issues
	 * dispatches back to back, each encoded in a few microseconds &mdash; less than the scheduler
	 * takes to wake a parked thread. Polling across that gap lets consecutive dispatches pass between
	 * the threads without either being descheduled; a longer pause still parks both. Zero disables
	 * polling. Read when a runner is created. Controlled by {@code AR_HARDWARE_METAL_HANDOFF_SPIN}.
	 */
	public static int handOffSpinMicros = SystemUtils.getInt("AR_HARDWARE_METAL_HANDOFF_SPIN").orElse(50);

	/**
	 * Confines all command-buffer operations to one thread, running each inside its own
	 * autorelease pool ({@link MTLAutoreleasePool#run}), so transient autoreleased Metal objects
	 * (compute command encoders, and the command buffer's own autorelease reference) are drained
	 * when the task ends rather than accumulating in the driver until it stalls. The open command
	 * buffer survives across tasks because it is retained explicitly when created (see
	 * {@link MTL#commandBuffer(long)}) and released by {@link #drainOldestCommitted} once it has
	 * completed. A pool scoped to each task (rather than one spanning a buffer's whole open
	 * lifetime across several tasks) is required: spanning a pool across the executor's task
	 * boundaries wedged command-buffer completion.
	 */
	private final ConfinedExecutor executor = new ConfinedExecutor(MTLAutoreleasePool::run,
			new HandOffWindow(handOffSpinMicros, TimeUnit.MICROSECONDS));

	/**
	 * Whether the host can read the timeline's value without waiting, which a host wait polls for
	 * its buffer's signal (see {@link #canPollCompletion()}). The value is read with a JNI
	 * operation compiled at runtime (see {@link MTLEvent#isSignalReadable()}); a runner created on
	 * a host that cannot compile it waits for each buffer's completion instead. Also false when
	 * polling is disabled ({@link SubmissionStream#completionSpinMicros} is zero), so that the
	 * operation is not compiled for nothing.
	 */
	private final boolean signalReadable;

	/** The command queue used to submit encoded Metal compute commands. */
	private final MTLCommandQueue queue;

	/** Timeline event used to order dependent dispatches across command buffers on the GPU. */
	private final MTLEvent event;

	/**
	 * The open batch, whose command buffer accepts dispatches, or {@code null} when none is open.
	 * Being a single field, it enforces the one-open-buffer-per-{@link MetalComputeContext}
	 * invariant: a single context never has a second command buffer accepting dispatches
	 * (cross-buffer coordination is only meaningful <em>between</em> contexts, and a Computation
	 * tree compiles against a single Metal context). Executor-thread only.
	 */
	private CommandBatch openBatch;
	/** Total command-buffer commits. Written on the executor thread; volatile for diagnostic reads. */
	private volatile long commitCount;
	/** Commits forced by a host-side wait ({@link #complete}). Executor-thread written; volatile reads. */
	private volatile long hostCompleteCommits;
	/** Commits forced by the open buffer reaching {@link #MAX_OPEN} dispatches. Executor-thread written. */
	private volatile long maxOpenCommits;
	/** Commits performed while destroying the runner. Executor-thread written; volatile reads. */
	private volatile long destroyCommits;
	/** Buffers drained after their completed handler fired, with no wait. Executor-thread written. */
	private volatile long completionDrains;
	/** Commits forced so a bridged dispatch starts a fresh buffer. Executor-thread written. */
	private volatile long bridgeCommits;
	/** GPU waits encoded to order a dispatch after an earlier one of this runner. Executor-thread written. */
	private volatile long orderingWaits;
	/** Dependencies on an earlier dispatch that had finished when encoded (see {@link #hasFinished}). */
	private volatile long finishedDependencies;

	/**
	 * Host waits that ended on their buffer's timeline signal rather than its completion (see
	 * {@link #complete}). Written by waiting threads.
	 */
	private final AtomicLong signalCompletions = new AtomicLong();

	/**
	 * Host waits that found their dispatch's buffer already drained, by its completed handler or an
	 * earlier wait, and so waited for nothing (see {@link #complete}). Written by waiting threads.
	 */
	private final AtomicLong drainedWaits = new AtomicLong();

	/**
	 * The batch closed most recently, or {@code null} before the first. Written on the executor
	 * thread before the batch is committed, so a waiting thread that has observed a timeline
	 * signal and reads this afterwards sees any batch that could have produced the signal. Keeping
	 * a batch here after it has been drained keeps nothing else reachable: a drained batch has
	 * dropped its released-memory callbacks, and the kernel arguments they hold (see
	 * {@link CommandBatch#drain()}).
	 */
	private volatile CommandBatch lastClosed;

	/**
	 * Foreign-completion signals that arrived after their bridge event was already
	 * released (the bridged buffer finished by an error or teardown path first).
	 * Written from completion-callback threads.
	 */
	private final AtomicLong lateBridgeSignals = new AtomicLong();

	/**
	 * Committed buffers that finished with the Metal error status, meaning their
	 * dispatches never executed and their destinations were never written.
	 * Written on the executor thread; read from diagnostic threads.
	 */
	private final AtomicLong errorCompletions = new AtomicLong();

	/**
	 * Closed batches not yet drained, in the order they were closed, which is also the order they
	 * are committed in: every batch already committed comes before every batch still waiting for
	 * its bridges. Executor-thread only.
	 */
	private final List<CommandBatch> committed = new ArrayList<>();

	/**
	 * The closed batches not yet committed because they, or a batch closed before them, still
	 * wait for a host-signaled bridge, oldest first: the tail of {@link #committed}. No batch is
	 * opened while {@link #MAX_HELD} of them wait (see {@link #encode}), so there are at most one
	 * more than that: the batch that was open when the bound was reached, once it is closed.
	 * Every batch added here is counted as held in this stream's hold bound, and released from it
	 * when it is committed. Executor-thread only.
	 */
	private final ArrayDeque<CommandBatch> held = new ArrayDeque<>();

	/**
	 * Run by the Metal thread that reports a committed buffer finished: hands a drain of the
	 * finished buffers to the executor, and does nothing once the runner has been destroyed.
	 */
	private final Runnable onBufferFinished = () -> executor.runLater(this::drainFinished);

	/**
	 * Creates a Metal command runner.
	 *
	 * <p>The runner is the {@link SubmissionStream} of its queue: the timeline values of its
	 * dispatches are the stream's ordinals, the stream's {@link FailureRecord} holds the runner's
	 * failure, the stream's admission lock is held while a dispatch is encoded and by
	 * {@link #destroy()} while it decides the runner is idle and stops the executor (so no
	 * dispatch can be encoded between those two steps), and the stream's hold bound is
	 * {@link #MAX_HELD} closed buffers.</p>
	 *
	 * @param queue The {@link MTLCommandQueue} for submitting commands
	 */
	public MetalCommandRunner(MTLCommandQueue queue) {
		super("Metal command runner", MetalSemaphore.class, MAX_HELD, ConfinedExecutor.CONFINED_THREAD_WAIT);
		this.queue = queue;
		this.event = queue.getDevice().newSharedEvent();
		this.signalReadable = completionSpinMicros > 0 && event.isSignalReadable();
	}

	/**
	 * Returns whether a host wait can poll the timeline for its buffer's signal, which the GPU
	 * executes as soon as the buffer's work is done, tens of microseconds before Metal reports the
	 * buffer's completion (see {@link #complete}).
	 *
	 * @return true if the timeline's value can be read on this host
	 */
	@Override
	protected boolean canPollCompletion() { return signalReadable; }

	/**
	 * Returns whether the timeline has been signaled to at least the given ordinal, which is the
	 * timeline value of the dispatch with that ordinal (see {@link MetalSemaphore#getValue()}).
	 * A buffer's signal carries the value of its last dispatch, so this shows that the dispatch's
	 * buffer, or a buffer closed after it, has executed its signal; {@link #isSettledBySignal}
	 * decides whether that settles a wait.
	 *
	 * @param ordinal the ordinal, and timeline value, of the dispatch a host wait waits for
	 * @return true if the timeline has reached {@code ordinal}
	 */
	@Override
	protected boolean hasReached(long ordinal) { return event.isSignaled(ordinal); }

	/**
	 * Encodes a dispatch into the open command buffer and returns its completion semaphore.
	 *
	 * <p>When {@code dependsOn} is a {@link MetalSemaphore} from this runner, ordering costs
	 * nothing or almost nothing: a dependency still in the open command buffer is already
	 * ordered ahead of this dispatch by Metal's hazard tracking (every buffer is allocated
	 * with default tracking; see {@code MTL.cpp}), so it is simply dropped; a dependency in
	 * an earlier, committed buffer is honored by encoding a GPU wait for its event value.
	 * A dependency that {@link MetalSemaphore#merge(Semaphore) merges} several dispatches is
	 * honored the same way for the latest of them, plus a GPU wait for its
	 * {@link MetalSemaphore#getPriorBufferValue() prior buffer value} when the latest is still
	 * in the open buffer. Neither case blocks the host or forces a commit, so chaining
	 * completion semaphores through a sequence of dispatches preserves batching. No wait is
	 * encoded for a dependency in a buffer that a host wait has already drained (see
	 * {@link #hasFinished}), so a loop that waits at the end of each step chains its next step on
	 * the last one without stalling the GPU.</p>
	 *
	 * <p>A foreign dependency (any other {@link Semaphore}) is bridged without blocking when
	 * {@link #enableHostSignaledBridges} is set: the dispatch's buffer encodes a GPU wait on a
	 * fresh per-bridge {@link MTLEvent}, and the event is signaled from the host when the
	 * foreign work settles, via {@link Semaphore#onSettled(Runnable)}. The dispatch is
	 * therefore ordered after the foreign work with no host wait. The buffer holding it is not
	 * committed until the signal has been given (see the class documentation), so the GPU never
	 * waits for the host, however far ahead of the foreign work dispatches are submitted. Once
	 * {@link #MAX_HELD} closed buffers wait in this way, a dispatch that would open another
	 * waits, on the calling thread, for the oldest of them to be committed. If the
	 * foreign work never settles, the buffer is never committed, and a wait for it waits for the
	 * foreign work &mdash; the same exposure a blocking bridge has. With bridges disabled, the
	 * foreign dependency is waited on the calling thread before the dispatch is encoded.</p>
	 *
	 * <p>Neither that wait nor the wait for the dispatch to be encoded is ended by an interrupt
	 * of the calling thread, whose interrupt status is restored before this method returns: a
	 * dispatch encoded before its dependency completed would read stale memory, and a call that
	 * returned before encoding would have no completion to return.</p>
	 *
	 * <p><b>Ordering contract:</b> a dispatch is ordered after exactly what {@code dependsOn}
	 * names, and is encoded before this method returns, so a dispatch submitted after another
	 * {@code submit} has returned is encoded after it. Concurrent calls (neither having
	 * returned before the other began) are not ordered with respect to each other: they are
	 * encoded in whatever order they are admitted, and a call waiting for an unbridged foreign
	 * dependency admits others meanwhile. A dispatch that must follow another names that
	 * one's completion as its {@code dependsOn}.</p>
	 *
	 * <p><b>Bridge event lifecycle:</b> the per-bridge event is released with its buffer's
	 * completion callbacks. On the success path the buffer's encoded wait guarantees the host
	 * signal already ran before the buffer could complete. A buffer that finishes by another
	 * path — a GPU error or watchdog kill, or a teardown completion — releases the event while
	 * the foreign completion callback is still pending, so the callback signals through
	 * {@link MTLEvent#signal(long)}, which skips a released event instead of touching freed
	 * native state; such skipped signals are counted by {@link #getLateBridgeSignalCount()}.
	 * A skipped signal has no observer to lose: the event's only encoded wait was in the
	 * buffer whose completion released it.</p>
	 *
	 * <p><b>Foreign failure:</b> the bridge is signaled when the foreign work settles, whether
	 * it completed or failed, so a failed dependency never leaves the GPU waiting for a watchdog
	 * kill. The bridged dispatch then runs on inputs that were never produced, so the foreign
	 * failure is first recorded on this runner for the bridged dispatch's value (see the class
	 * documentation): a wait for that dispatch, or any later one, throws it.</p>
	 *
	 * @param requester  metadata of the operation the dispatch belongs to, or {@code null}; carried by
	 *                   the returned semaphore so a later commit-forcing wait can be attributed to it
	 * @param command   encodes the kernel into the supplied command buffer
	 * @param dependsOn  the completion this dispatch depends on (a {@link MetalSemaphore} of this
	 *                   runner, or any foreign {@link Semaphore}), or {@code null}
	 * @param onComplete released-memory callback to run after this dispatch's buffer has finished, or null
	 * @return this dispatch's completion semaphore
	 */
	public MetalSemaphore submit(OperationMetadata requester, MetalCommand command,
								 Semaphore dependsOn, Runnable onComplete) {
		requireOffStreamThread();

		// An unbridged foreign dependency is waited here, on the caller's thread, never on the
		// executor's: settling it may need this runner (a composite over this runner's own
		// semaphores completes each of them through complete(), which runs on the executor).
		// An interrupt must not end the wait early, or the dispatch would be encoded before
		// the work it is ordered after has completed
		Semaphore order = dependsOn;
		if (order != null && !enableHostSignaledBridges && !ordersAfter(order)) {
			order.waitForUninterruptibly();
			order = null;
		}

		Semaphore ordered = order;

		while (true) {
			MetalSemaphore encoded = admit(() -> encode(requester, command, ordered, onComplete),
					refusal -> { throw refusal; });

			if (encoded != null) return encoded;
			awaitHoldCapacityUninterruptibly();
		}
	}

	/**
	 * Returns whether the calling thread is the executor's confined thread, which encodes and
	 * commits every command buffer and so cannot wait for a dispatch of this runner.
	 *
	 * @return true when called from the executor's thread
	 */
	@Override
	protected boolean isStreamThread() {
		return executor.isConfinedThread();
	}

	/**
	 * Encodes one dispatch on the executor's thread for {@link #submit} and returns its completion
	 * semaphore, unless the dispatch would open a new command buffer while
	 * {@link #MAX_HELD} closed buffers already wait for a host-signaled bridge. A dispatch opens a
	 * buffer when it is bridged (it closes the open buffer and starts another) or when no buffer
	 * is open (the last one was closed at {@link #MAX_OPEN} or by a host wait). Every buffer closed
	 * behind one that waits for its bridge waits as well, whatever closed it, and a command queue
	 * allows only a bounded number of command buffers that have not completed: opening one beyond
	 * that blocks the executor's thread until one completes, and a buffer waiting for its bridges
	 * never completes while the executor that would commit it is blocked. The dispatch is then not
	 * encoded, and the caller waits, on its own thread, for room in this stream's hold bound
	 * (which the commit of the oldest waiting buffer makes) before trying again. A dispatch that
	 * joins the still-open buffer is never held back, so work the foreign dependency itself
	 * encodes there can always proceed.
	 *
	 * @param requester  metadata of the operation the dispatch belongs to, or {@code null}
	 * @param command    encodes the kernel into the supplied command buffer
	 * @param dependsOn  a prior {@link Semaphore} this dispatch depends on, or {@code null}
	 * @param onComplete released-memory callback to run after this dispatch's buffer has finished, or null
	 * @return the dispatch's completion semaphore, or {@code null} if the dispatch was not encoded
	 *         because the hold bound was reached
	 */
	private MetalSemaphore encode(OperationMetadata requester, MetalCommand command,
								  Semaphore dependsOn, Runnable onComplete) {
		AtomicReference<MetalSemaphore> encoded = new AtomicReference<>();

		// Uninterruptible: submit returns the completion this task produces
		executor.runUninterruptibly(() -> {
			MetalSemaphore dependency = own(dependsOn);
			Semaphore foreign = dependsOn != null && dependency == null ? dependsOn : null;

			// A bridged dispatch always opens a fresh buffer (see below); any other opens one
			// when the previous buffer was closed
			boolean opensBuffer = foreign != null || openBatch == null;
			if (opensBuffer && !hasHoldCapacity()) return;

			// The timeline value to wait for, or 0; see the submit javadoc for the open-buffer case
			long waitValue = 0;
			if (dependency != null) {
				waitValue = isOpen(dependency.getCommandBuffer()) ?
						dependency.getPriorBufferValue() : dependency.getValue();
			}

			// A bridged dispatch must start a fresh buffer: the foreign completion may itself
			// require waiting for dispatches already encoded here (a composite completion over
			// this runner's own semaphores resolves by completing their whole buffer), and a
			// buffer that contains both those dispatches and the bridge wait can never complete.
			// The GPU watchdog then kills the stalled buffer and the gated work silently never
			// runs. Closing first makes the cycle impossible.
			if (foreign != null && openBatch != null && openBatch.getDispatchCount() > 0 && closeOpenBatch()) {
				bridgeCommits++;
			}

			ensureOpenBatch();
			CommandBatch batch = openBatch;

			if (waitValue > 0 && hasFinished(waitValue)) {
				finishedDependencies++;
			} else if (waitValue > 0) {
				batch.encodeWait(waitValue);
				orderingWaits++;
			}

			if (foreign != null) {
				// Each bridge uses its own event; sharing one would let an out-of-order
				// foreign completion release another bridge's wait (see the bridging
				// lifecycle in this method's javadoc).
				MTLEvent bridge = queue.getDevice().newSharedEvent();
				batch.encodeBridge(bridge);

				// The value this dispatch takes below
				long bridgedValue = lastOrdinal() + 1;
				foreign.onSettled(() -> {
					// Recorded before the signal, so no waiter of the bridged dispatch can
					// observe its completion without the failure
					recordForeignFailure(foreign, bridgedValue);

					if (!bridge.signal(1)) {
						lateBridgeSignals.incrementAndGet();
					}

					executor.runOrElseUninterruptibly(() -> {
						batch.bridgeSignaled();
						commitReadyOnExecutor();
					}, () -> { });
				});
			}

			batch.encode(command);

			// The buffer signals this value when it is committed (see closeOpenBatch)
			long value = nextOrdinal();
			totalDispatchCount.incrementAndGet();
			if (onComplete != null) batch.whenComplete(onComplete);

			encoded.set(new MetalSemaphore(requester, this, batch.getBuffer(), event, value));

			int dispatches = batch.getDispatchCount();
			if (dispatches >= MAX_OPEN && closeOpenBatch()) {
				maxOpenCommits++;
			} else if (!closeEarlyIfIdle(dispatches)) {
				closeWhenQuiet();
			}
		});

		return encoded.get();
	}

	/**
	 * Commits (if still open) the buffer the given dispatch was encoded into and blocks until it,
	 * and every buffer committed before it, has finished on the GPU. When the wait forces a commit,
	 * the commit is attributed to the dispatch's {@link MetalSemaphore#getRequester() requester} in
	 * {@link #hostCompleteRequesters} so batching-breaking waits can be traced to the operations
	 * responsible for them. Invoked by {@link MetalSemaphore#waitFor()}.
	 *
	 * <p><b>Signal or completion.</b> The wait first polls the timeline, for up to
	 * {@link SubmissionStream#completionSpinMicros}, for the signal of the dispatch's buffer, which
	 * the GPU executes once all of the buffer's work is done, tens of microseconds before Metal
	 * reports the buffer's completion (see {@link #awaitSignal}). When the signal settles the wait, the
	 * buffers are drained (their released-memory callbacks run on the executor's thread, as after
	 * any wait) without waiting for that report. Otherwise the caller waits for the completion of
	 * each buffer in queue order and then drains them, as described below. Either way, every
	 * released-memory callback of the buffers waited for has run when this method returns.</p>
	 *
	 * <p>The wait for the GPU happens on the calling thread, never on the executor's thread. A
	 * committed buffer can be held on the GPU by a host-signaled bridge (see {@link #submit}),
	 * and the host work that signals the bridge may itself need this runner — to wait for one of
	 * this runner's own dispatches, as a composite completion over them does, or to encode more
	 * work. If the single executor thread were blocked waiting for that buffer, every such task
	 * would queue behind it, the bridge would never be signaled, and the buffer would stall until
	 * the GPU watchdog killed it. Only committing (before the wait) and draining an
	 * already-finished buffer (after it) run on the executor's thread, so it is never occupied
	 * while the GPU is still working.</p>
	 *
	 * <p><b>Interrupts.</b> An interrupted wait never returns as though the work had finished.
	 * The bounded steps are uninterruptible: the wait for the GPU and every drain and withdrawal
	 * after it, a drain being what records a failure. When {@code interruptible}, an interrupt
	 * ends the two unbounded waits, for the executor to register the waiter and for a buffer held
	 * for a host-signaled bridge to be committed; the waiter is then withdrawn (queued behind a
	 * registration still pending, or on the calling thread once the executor has terminated), a
	 * recorded failure is thrown in preference, and otherwise one warning is logged and a
	 * {@link HardwareException} thrown, with the interrupt status left set.</p>
	 *
	 * <p>{@link #destroy()} may run while a caller is still waiting here. Its final task drains
	 * every committed buffer, including the one being waited for, but leaves it retained for the
	 * waiter; the executor is then gone, so the waiter withdraws itself on its own thread (see
	 * {@link ConfinedExecutor#runOrElse}) and the buffer is released there. The caller returns
	 * normally.</p>
	 *
	 * <p><b>Failure.</b> A wait for a dispatch at or after the value of a recorded failure (see
	 * the class documentation) throws it, before waiting when it is already recorded, and
	 * otherwise once the buffers have been drained, which is what records one. The caller waits
	 * for every committed buffer up to its own in queue order and stops at the first that
	 * failed: a buffer that encoded a GPU wait for a failed buffer's value would otherwise stall
	 * until the watchdog killed it too, and only then would the earlier failure be seen.</p>
	 *
	 * @param dispatch      the completion of a dispatch this runner encoded (see {@link #submit})
	 * @param interruptible whether an interrupt ends the unbounded waits by throwing; otherwise
	 *                      they are waited out and the interrupt status restored afterwards
	 * @throws HardwareException if the dispatch, or one it may depend on, did not execute, or if
	 *                           an interrupt ended the wait before the work was known to be done
	 */
	public void complete(MetalSemaphore dispatch, boolean interruptible) {
		long value = dispatch.getValue();
		OperationMetadata requester = dispatch.getRequester();
		getFailures().require(value);

		AtomicReference<CommandBatchWaiter> registered = new AtomicReference<>();
		Runnable registration = () -> registered.set(commitForWait(dispatch.getCommandBuffer(), requester));
		boolean finished;

		try {
			if (interruptible) {
				executor.runInterruptibly(registration);
			} else {
				executor.runUninterruptibly(registration);
			}

			CommandBatchWaiter pending = registered.get();
			if (pending == null) drainedWaits.incrementAndGet();
			finished = pending == null || awaitSignal(pending, value, requester, interruptible)
					|| awaitInOrder(pending, requester, interruptible);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			executor.runLaterOrElse(withdrawal(registered::get), withdrawal(registered::get));
			finished = false;
		}

		getFailures().require(value);

		if (!finished) {
			warn("Interrupted while waiting for Metal dispatch value=" + value
					+ " before its work was known to be done");
			throw new HardwareException("Interrupted while waiting for Metal dispatch value=" + value);
		}
	}

	/**
	 * Ends the wait on the timeline signal of the buffer the given waiter waits for, if
	 * {@link #isSettledBySignal} finds that the signal shows every one of the waiter's buffers has
	 * executed. Part of {@link #complete}.
	 *
	 * <p>When the signal settles the wait, the buffers are drained on the executor's thread
	 * exactly as after a completed wait, except that the dispatch's buffer is not waited for
	 * there: its signal has shown that its work is done, and every buffer before it has completed,
	 * so the executor never waits for the GPU. Metal keeps a committed buffer until it completes,
	 * so releasing the runner's reference to it before then is safe. When the signal does not
	 * settle the wait, nothing has changed and the caller waits for the buffers' completion. If
	 * inspecting the buffers fails, the waiter is withdrawn before the failure is rethrown, as it
	 * is when a wait for the buffers' completion ends.</p>
	 *
	 * <p>The dispatch's buffer is first waited for until it has been committed, without
	 * occupying a core. A buffer held for a host-signaled bridge is committed only once the
	 * callback of the bridge's foreign work reaches the executor, which may be before or after
	 * the wait registers; waiting for the commit settles the wait the same way in both cases. A
	 * commit wait ended by an interrupt leaves the interrupt for {@link #awaitInOrder} to act
	 * on. Before a held buffer's commit is waited for, every buffer ahead of it is waited for
	 * (see {@link CommandBatchWaiter#awaitAheadOfTarget}), so a failure among them is reported without
	 * waiting for the bridge's foreign work, which may never settle.</p>
	 *
	 * @param waiter        the caller's registration on the oldest committed buffers, up to the
	 *                      buffer of the dispatch being waited for
	 * @param value         the timeline value of the dispatch being waited for
	 * @param requester     metadata of the operation waiting for completion, or {@code null}
	 * @param interruptible whether an interrupt ends the wait for the buffer to be committed
	 * @return true if the signal ended the wait and the buffers have been drained, false if the
	 *         caller must wait for the buffers' completion instead
	 */
	private boolean awaitSignal(CommandBatchWaiter waiter, long value, OperationMetadata requester,
								boolean interruptible) {
		CommandBatch target = waiter.getTarget();
		if (!target.isCommitted() && !waiter.awaitAheadOfTarget(interruptible, b -> errorOf(b) != null)) {
			return false;
		}

		if (interruptible) {
			if (!target.awaitCommit()) return false;
		} else {
			target.awaitCommitUninterruptibly();
		}

		boolean settled;

		try {
			settled = isSettledBySignal(waiter, value);
		} catch (RuntimeException | Error e) {
			withdrawOnExecutor(waiter);
			throw e;
		}

		if (!settled) return false;

		executor.runOrElseUninterruptibly(() -> drainThrough(waiter.getTarget(), requester, waiter, true),
				waiter::withdraw);
		signalCompletions.incrementAndGet();
		return true;
	}

	/**
	 * Polls the timeline, for up to {@link SubmissionStream#completionSpinMicros}, for the signal of
	 * the buffer the given waiter waits for, and returns whether the signal shows that every one of the
	 * waiter's buffers has executed. Part of {@link #complete}.
	 *
	 * <p>A buffer's signal is the last command in it and carries the value of its last dispatch,
	 * so seeing the timeline at {@code value} means that the dispatch's buffer, or a buffer closed
	 * after it, has executed all of its work. The signal settles the wait only when it cannot have
	 * come from anything else and nothing ahead of it failed:</p>
	 * <ul>
	 *   <li>the dispatch's buffer is still the buffer closed most recently, so no later buffer can
	 *       have released the timeline past a buffer that failed &mdash; a failed buffer runs none
	 *       of its commands, its signal included, while the queue goes on to run the buffers
	 *       after it;</li>
	 *   <li>{@link #errorOf} reports no failure for the dispatch's buffer; and</li>
	 *   <li>every buffer committed before it has completed without a failure, since an earlier
	 *       buffer's failure is reported only by its completion, which can arrive after a later
	 *       buffer's signal.</li>
	 * </ul>
	 *
	 * <p>A buffer that has not been committed yet, because it or a buffer closed before it waits
	 * for a host-signaled bridge, cannot signal, so it is not polled for: {@link #awaitSignal}
	 * waits for it to be committed first, without occupying its core. The waiter is registered on
	 * every one of the buffers, so none of them is released while it is inspected here.</p>
	 *
	 * @param waiter the caller's registration on the oldest committed buffers, up to the buffer of
	 *               the dispatch being waited for
	 * @param value  the timeline value of the dispatch being waited for
	 * @return true if the buffers have executed as the signal shows, false if the caller must wait
	 *         for their completion instead
	 */
	private boolean isSettledBySignal(CommandBatchWaiter waiter, long value) {
		CommandBatch target = waiter.getTarget();
		if (!target.isCommitted()) return false;

		if (!pollForCompletion(value) || target != lastClosed) {
			return false;
		}

		for (CommandBatch c : waiter.getBatches()) {
			if (errorOf(c.getBuffer()) != null) return false;
			if (c != target && !c.isFinished()) return false;
		}

		return true;
	}

	/**
	 * Waits, on the calling thread, for each of the given waiter's committed buffers in queue
	 * order, stopping after the first that failed, then drains every buffer up to the last one
	 * waited for and withdraws the waiter. Part of {@link #complete}.
	 *
	 * @param waiter    the caller's registration on the oldest committed buffers, up to the
	 *                  buffer being waited for
	 * @param requester     metadata of the operation waiting for completion, or {@code null}
	 * @param interruptible whether an interrupt ends the wait for a buffer to be committed
	 * @return true if the wait ended normally, false if it was abandoned by an interrupt
	 */
	private boolean awaitInOrder(CommandBatchWaiter waiter, OperationMetadata requester, boolean interruptible) {
		CommandBatch completed = null;
		boolean interrupted = false;

		try {
			for (CommandBatch c : waiter.getBatches()) {
				if (!interruptible) {
					c.awaitCompletionUninterruptibly();
				} else if (!c.awaitCompletion()) {
					interrupted = true;
					break;
				}

				completed = c;
				if (errorOf(c.getBuffer()) != null) break;
			}
		} finally {
			CommandBatch through = completed;
			if (through == null) {
				withdrawOnExecutor(waiter);
			} else {
				executor.runOrElseUninterruptibly(() -> drainThrough(through, requester, waiter, false),
						waiter::withdraw);
			}
		}

		return !interrupted;
	}

	/**
	 * Records the failure of the foreign work a bridged dispatch waits for, if it failed, for the
	 * bridged dispatch's value. Called once the foreign work has settled, so its
	 * {@link Semaphore#waitFor()} returns or throws at once.
	 *
	 * @param foreign      the settled foreign completion
	 * @param bridgedValue the timeline value of the dispatch bridged on it
	 */
	private void recordForeignFailure(Semaphore foreign, long bridgedValue) {
		try {
			foreign.waitFor();
		} catch (RuntimeException | Error e) {
			warn("bridgedDependencyFailed value=" + bridgedValue, e);
			getFailures().record(bridgedValue, new HardwareException(
					"The foreign dependency of a bridged Metal dispatch failed: " + e.getMessage(), e));
		}
	}

	/**
	 * Returns the error a completed command buffer finished with, or {@code null} if it
	 * executed. A failed buffer ran none of its dispatches (see the class documentation). This
	 * is the single point at which the runner reads whether a buffer failed, so a subclass can
	 * report a failure the GPU did not produce and exercise the failure path deterministically.
	 *
	 * <p>Also called for a committed buffer that has not completed yet, whose timeline signal a
	 * wait has observed (see {@link #isSettledBySignal} and {@link #drainOldestCommitted}): such a
	 * buffer reports no failure unless Metal has already reported one.</p>
	 *
	 * @param buffer a committed command buffer that has completed, or whose signal was observed
	 * @return the Metal error description, or {@code null} if no failure has been reported
	 */
	protected String errorOf(MTLCommandBuffer buffer) {
		return buffer.isError() ? buffer.getError() : null;
	}

	/**
	 * Registers a callback to run once the given dispatch's command buffer has finished,
	 * without committing the buffer or waiting for it. The callback joins the buffer's
	 * released-memory callbacks — the same list a dispatch's own {@code onComplete}
	 * argument joins (see {@link #submit}) — so it runs when the buffer is drained, after it
	 * has been committed on its own schedule ({@link #MAX_OPEN} cadence, an early commit to an
	 * idle GPU, see {@link SubmissionStream#minIdleCommit}, the {@link SubmissionStream#quietCommitMicros quiet
	 * delay}, or a genuine host wait) and has finished, without any wait for it. A buffer that
	 * has already been drained runs the callback immediately. Invoked by
	 * {@link MetalSemaphore#whenComplete(Runnable)}.
	 *
	 * @param dispatch the completion of a dispatch this runner encoded (see {@link #submit})
	 * @param callback the callback to run after the dispatch's buffer completes
	 */
	public void whenComplete(MetalSemaphore dispatch, Runnable callback) {
		executor.run(() -> addBatchCallback(dispatch.getCommandBuffer(), callback));
	}

	/**
	 * Registers a callback to run promptly, on {@link Semaphore#CALLBACK_EXECUTOR}, once the given
	 * dispatch's command buffer has finished, whether it executed or failed, without any thread
	 * waiting for it meanwhile. Invoked by {@link MetalSemaphore#onSettled(Runnable)}.
	 *
	 * <p>The buffer is committed now if it is still open, exactly as a {@link #complete wait} for
	 * the dispatch would commit it (and attributed to the dispatch's requester in the same way),
	 * since a callback registered here must run without anyone waiting. The callback is then
	 * handed to the callback pool as soon as the buffer's completed handler reports it finished
	 * (see {@link CommandBatch#whenFinished}), so it holds a thread only while it runs. That is
	 * before the buffer is drained, which a thread registered to wait for it may be doing only
	 * once work this callback starts has completed (the native dispatch of an alternating chain,
	 * waited for once at its end). The callback learns of a failure from {@link Semaphore#waitFor()},
	 * which drains the finished buffer and so records it. It is never run on the executor's thread,
	 * because a callback may wait for this runner. A buffer that has already finished or been
	 * drained, or a runner that has been destroyed (whose final task drained every buffer), hands
	 * the callback over at once.</p>
	 *
	 * <p>Registering is a bounded step on the executor's thread, so an interrupt never abandons
	 * it (see {@link #complete}): the caller returns only once the callback is registered, and a
	 * failure to register it is rethrown rather than lost.</p>
	 *
	 * <p>This requires a host that can register completed handlers
	 * ({@link MTLCompletedHandler#isAvailable()}); without one a finished buffer is drained only
	 * when something waits, so {@link MetalSemaphore#onSettled(Runnable)} does not come here.</p>
	 *
	 * @param dispatch the completion of a dispatch this runner encoded (see {@link #submit})
	 * @param callback the callback to run once the dispatch's buffer has settled
	 */
	public void onSettled(MetalSemaphore dispatch, Runnable callback) {
		Runnable deliver = () -> Semaphore.CALLBACK_EXECUTOR.execute(callback);
		Runnable register = () -> {
			commitIfOpen(dispatch.getCommandBuffer(), dispatch.getRequester());
			CommandBatch batch = batchOf(dispatch.getCommandBuffer());
			if (batch == null) {
				deliver.run();
			} else {
				batch.whenFinished(deliver);
			}
		};

		if (isStreamThread()) {
			register.run();
		} else {
			executor.runOrElseUninterruptibly(register, deliver);
		}
	}

	/**
	 * Adds a callback to the released-memory callbacks of the batch encoded into the given
	 * command buffer, or runs it at once when that batch has already been drained. Must run on
	 * the executor thread.
	 *
	 * @param commandBuffer the command buffer a dispatch was encoded into
	 * @param callback      the callback to run when the buffer is drained
	 */
	private void addBatchCallback(MTLCommandBuffer commandBuffer, Runnable callback) {
		CommandBatch batch = batchOf(commandBuffer);
		if (batch == null) {
			callback.run();
		} else {
			batch.whenComplete(callback);
		}
	}

	/**
	 * Returns the open or committed batch encoded into the given command buffer, or {@code null}
	 * once that batch has been drained. Must run on the executor thread.
	 *
	 * @param commandBuffer the command buffer a dispatch was encoded into
	 * @return the batch, or {@code null} if it has been drained
	 */
	private CommandBatch batchOf(MTLCommandBuffer commandBuffer) {
		if (isOpen(commandBuffer)) return openBatch;

		for (CommandBatch c : committed) {
			if (c.isFor(commandBuffer)) return c;
		}

		return null;
	}

	/**
	 * Returns whether the dispatch with the given timeline value has finished: its buffer has been
	 * drained, which happens only once a host wait or the buffer's completed handler has seen the
	 * buffer complete. Buffers are drained
	 * in the order they were closed, so a dispatch whose value is below the first value of the
	 * oldest buffer still {@link #committed} (or, when none is, of the open buffer) is in a drained
	 * buffer. A dependent of a finished dispatch needs no GPU wait. If the dispatch executed, the
	 * GPU would find the wait satisfied already; if its buffer failed, the failure is recorded for
	 * every later dispatch (see {@link FailureRecord}), so every wait for the dependent reports it.
	 * Encoding the wait anyway is not free: a wait between two dispatches of a buffer splits the
	 * buffer's work on the GPU, which costs it far more than a small kernel does.
	 *
	 * <p>The timeline itself is not read here, although it can show a committed buffer finished
	 * before any host wait drains it: reading it for every dependent made a forward pass whose
	 * dispatches depend on buffers committed early to an idle GPU slower, not faster. Must run
	 * on the executor thread.</p>
	 *
	 * @param value the timeline value of a dispatch this runner encoded
	 * @return true if the dispatch has finished
	 */
	private boolean hasFinished(long value) {
		long undrained = !committed.isEmpty() ? committed.get(0).getFirstValue()
				: openBatch != null ? openBatch.getFirstValue() : Long.MAX_VALUE;
		return value < undrained;
	}

	/**
	 * Opens a batch in a fresh command buffer if none is currently open. Must run on the executor
	 * thread.
	 */
	private void ensureOpenBatch() {
		if (openBatch == null) {
			openBatch = new CommandBatch(queue.commandBuffer(), event, lastOrdinal() + 1);
		}
	}

	/**
	 * Returns whether the given command buffer is the open batch's: whether a dispatch encoded
	 * into it shares its buffer with the dispatches encoded next. Must run on the executor thread.
	 *
	 * @param commandBuffer the command buffer a dispatch was encoded into
	 * @return true if {@code commandBuffer} is the open batch's command buffer
	 */
	private boolean isOpen(MTLCommandBuffer commandBuffer) {
		return openBatch != null && openBatch.isFor(commandBuffer);
	}

	/**
	 * Returns the number of command buffers this runner has committed. Batching diagnostics:
	 * a group of dispatches that was expected to share one command buffer can be checked by
	 * comparing this count before and after the group is issued.
	 *
	 * @return the total number of command-buffer commits so far
	 */
	public long getCommitCount() { return commitCount; }

	/**
	 * Returns the number of commits forced by a host-side completion wait ({@link #complete}).
	 * Together with {@link #getMaxOpenCommitCount()}, {@link #getIdleCommitCount()},
	 * {@link #getQuietCommitCount()}, {@link #getBridgeCommitCount()} and
	 * {@link #getDestroyCommitCount()} this partitions
	 * {@link #getCommitCount()} by cause: host waits are the commits that break batching on
	 * demand, while {@link #MAX_OPEN} commits are the expected steady-state cadence while the GPU
	 * is busy, and idle commits the cadence while it keeps up. The causes are counted when a buffer is
	 * closed, and {@link #getCommitCount()} when a closed buffer is committed, so while closed
	 * buffers are held for a host-signaled bridge the causes sum to more than the total.
	 *
	 * @return the number of commits caused by host completion waits
	 */
	public long getHostCompleteCommitCount() { return hostCompleteCommits; }

	/**
	 * Returns the number of commits forced by the open buffer reaching {@link #MAX_OPEN} dispatches.
	 *
	 * @return the number of commits caused by the open-buffer dispatch bound
	 */
	public long getMaxOpenCommitCount() { return maxOpenCommits; }

	/**
	 * Returns the number of commits performed while destroying the runner.
	 *
	 * @return the number of commits caused by {@link #destroy()}
	 */
	public long getDestroyCommitCount() { return destroyCommits; }

	/**
	 * Returns the number of commits forced so that a dispatch bridging a foreign dependency
	 * could start a fresh command buffer (see {@link #enableHostSignaledBridges}).
	 *
	 * @return the number of commits caused by foreign-dependency bridges
	 */
	public long getBridgeCommitCount() { return bridgeCommits; }

	/**
	 * Returns the number of GPU waits encoded to order a dispatch after an earlier dispatch of this
	 * runner that had not yet finished (see {@link #submit}).
	 *
	 * @return the number of encoded ordering waits
	 */
	public long getOrderingWaitCount() { return orderingWaits; }

	/**
	 * Returns the number of dependencies on an earlier dispatch of this runner that had already
	 * finished when their dependent was encoded, and so were honored without encoding a wait.
	 *
	 * @return the number of dependencies on finished dispatches
	 */
	public long getFinishedDependencyCount() { return finishedDependencies; }

	/**
	 * Returns the number of host waits that ended on the timeline signal of their command buffer
	 * rather than on its completion (see {@link SubmissionStream#completionSpinMicros}). A
	 * synchronous workload whose waits are mostly settled by the signal is spared most of Metal's completion
	 * latency; one whose count stays at zero is waiting for buffers that outlast the polling
	 * window, or that are shared with other threads' buffers closed after them.
	 *
	 * @return the number of waits settled by a timeline signal
	 */
	public long getSignalCompletionCount() { return signalCompletions.get(); }

	/**
	 * Returns the number of host waits that found their dispatch's buffer already drained when
	 * they began, by the buffer's completed handler or by an earlier wait, and so neither polled
	 * the timeline nor waited for the buffer's completion.
	 *
	 * @return the number of waits for an already-drained buffer
	 */
	public long getDrainedWaitCount() { return drainedWaits.get(); }

	/**
	 * Returns the number of foreign-completion signals that arrived after their bridge
	 * event had already been released — the bridged buffer finished by an error or
	 * teardown path before the foreign work completed. Each is skipped safely by
	 * {@link MTLEvent#signal(long)}; a persistently non-zero count indicates bridged
	 * dispatches whose gated work never ran.
	 *
	 * @return the number of skipped late bridge signals
	 */
	public long getLateBridgeSignalCount() { return lateBridgeSignals.get(); }

	/**
	 * Returns whether committing the open buffer now would hand the GPU work while it has none:
	 * the open buffer waits for no host-signaled bridge, no closed buffer is held back for one
	 * (so the open buffer would be committed at once, see {@link #commitReadyOnExecutor()}), and
	 * every committed buffer has finished on the GPU. The queue is serial, so the most recently
	 * committed buffer finishing means every one before it has. This is the Metal-native half of
	 * the stream's idle-commit policy ({@link SubmissionStream#closeEarlyIfIdle(int)}): the stream
	 * decides when an idle device warrants closing the open batch, and this reports whether the
	 * device is idle.
	 *
	 * <p>A buffer that finished with an error is not an idle GPU: it never signaled its timeline
	 * value, so an open buffer that waits for one of its dispatches would stall on the GPU until
	 * the watchdog killed it. Neither is a runner with a recorded failure (see the class
	 * documentation). In both cases the open buffer is left to the ordinary commit causes, and the
	 * host wait that commits it reports the failure.</p>
	 *
	 * <p>Only the last committed buffer needs to be inspected. It signals the highest timeline
	 * value of any committed dispatch, and the timeline is shared, so once it has finished without
	 * an error every value the open buffer can wait for has been reached, including that of an
	 * earlier buffer that failed. The open buffer is then not stalled; a dispatch of it that
	 * depends on the failed buffer runs on unwritten inputs exactly as it would after any other
	 * commit, and the failure record, not this check, reports that when the failed buffer is
	 * drained. Must run on the executor thread.</p>
	 *
	 * @return true if the GPU is idle and the open buffer could be committed to it immediately
	 */
	@Override
	protected boolean canCommitToIdleDevice() {
		if (openBatch != null && !openBatch.isReady()) return false;
		if (!held.isEmpty() || getFailures().isFailed()) return false;
		if (committed.isEmpty()) return true;

		CommandBatch last = committed.get(committed.size() - 1);
		return last.isFinished() && errorOf(last.getBuffer()) == null;
	}

	/**
	 * Closes the open buffer (if any), moves it to the committed list, and commits it at once
	 * unless it, or a buffer closed before it, still waits for a host-signaled bridge (see
	 * {@link #commitReadyOnExecutor()}). Does not wait for completion. Must run on the executor
	 * thread.
	 *
	 * <p>On closing, the buffer is made to signal the timeline to the value of the last dispatch
	 * encoded so far. That signal fires once every command before it in the buffer has completed,
	 * which is what releases a later buffer's wait for any of this buffer's dispatches (see the
	 * class documentation). The value never decreases from one buffer to the next, and a buffer
	 * closed without a dispatch of its own signals the previous buffer's value again.</p>
	 *
	 * <p>This is how the runner closes its batch for every cause, including an early commit to an
	 * idle GPU ({@link SubmissionStream#closeEarlyIfIdle(int)}).</p>
	 *
	 * @return true if a buffer was closed, false if no buffer was open
	 */
	@Override
	protected boolean closeOpenBatch() {
		if (openBatch == null) return false;

		CommandBatch closed = openBatch;
		closed.close(lastOrdinal());
		lastClosed = closed;
		committed.add(closed);
		held.addLast(closed);
		hold();
		openBatch = null;

		commitReadyOnExecutor();
		return true;
	}

	/**
	 * Queues {@code task} on the executor without waiting, unless the runner has been destroyed
	 * ({@link ConfinedExecutor#runLater}), so the quiet-commit check of
	 * {@link SubmissionStream#closeWhenQuiet()} runs where every command-buffer operation does.
	 *
	 * @param task the work to run on the executor thread
	 * @return true if the task was queued, false once the runner has been destroyed
	 */
	@Override
	protected boolean runOnStreamThread(Runnable task) {
		return executor.runLater(task);
	}

	/**
	 * Returns the number of dispatches encoded into the open buffer, or zero when none is open.
	 * Must run on the executor thread.
	 *
	 * @return the open buffer's dispatch count
	 */
	@Override
	protected int getOpenBatchSize() {
		return openBatch == null ? 0 : openBatch.getDispatchCount();
	}

	/**
	 * Returns whether the open buffer would be committed at once if it were closed now: every
	 * host-signaled bridge encoded into it has been signaled, and no buffer closed before it is
	 * still held for one (see {@link #commitReadyOnExecutor()}). Must run on the executor thread.
	 *
	 * @return true if closing the open buffer now would commit it to the GPU
	 */
	@Override
	protected boolean canCommitOpenBatch() {
		return openBatch != null && openBatch.isReady() && held.isEmpty();
	}

	/**
	 * Commits, in the order they were closed, every closed buffer whose host-signaled bridges have
	 * all been signaled, stopping at the first that still waits for one: a buffer committed ahead
	 * of one closed before it would run ahead of it on the queue. Must run on the executor thread.
	 */
	private void commitReadyOnExecutor() {
		while (!held.isEmpty() && held.peekFirst().isReady()) {
			commitOldestHeld();
			totalCommitCount.incrementAndGet();
			commitCount++;
		}
	}

	/**
	 * Commits the oldest held batch and releases its place in this stream's hold bound,
	 * waking a submitter waiting for room. Must run on the executor thread.
	 */
	private void commitOldestHeld() {
		try {
			held.removeFirst().commit(onBufferFinished);
		} finally {
			release();
		}
	}

	/**
	 * Commits the target buffer if it is still open and registers a waiter on it and on every
	 * buffer committed before it, so that none of them is released while the caller waits for
	 * them, in queue order, off the executor thread. Must run on the executor thread.
	 *
	 * @param target    the buffer to wait for
	 * @param requester metadata of the operation waiting for completion, or {@code null}
	 * @return the waiter registered on the oldest committed buffers up to and including the
	 *         target, or {@code null} if the target has already completed and been drained by an
	 *         earlier wait
	 */
	private CommandBatchWaiter commitForWait(MTLCommandBuffer target, OperationMetadata requester) {
		commitIfOpen(target, requester);

		for (int i = 0; i < committed.size(); i++) {
			if (committed.get(i).isFor(target)) {
				return new CommandBatchWaiter(committed.subList(0, i + 1));
			}
		}

		return null;
	}

	/**
	 * Closes the target buffer if it is still open, so that it is committed as soon as its
	 * bridges allow, and attributes that host-forced commit to the requester in
	 * {@link #hostCompleteRequesters}. Must run on the executor thread.
	 *
	 * @param target    the buffer whose completion the host requires
	 * @param requester metadata of the operation requiring it, or {@code null}
	 */
	private void commitIfOpen(MTLCommandBuffer target, OperationMetadata requester) {
		if (isOpen(target) && closeOpenBatch()) {
			hostCompleteCommits++;
			hostCompleteRequesters.addEntry(
					requester == null ? "unknown" : requester.getDisplayName(), 1);
		}
	}

	/**
	 * Drains every committed buffer up to and including {@code through}, which has completed or,
	 * when {@code signaled}, has executed as its timeline signal shows, running their callbacks in
	 * order, and then withdraws the waiter registered for the wait. Must run on the executor
	 * thread.
	 *
	 * <p>The command queue is serial, so every buffer committed before a completed buffer has
	 * completed too and none of these drains waits for the GPU. A wait settled by a signal has
	 * checked that the buffers before {@code through} have completed, and {@code through} itself
	 * is drained without waiting for its completion (see {@link #awaitSignal}). A buffer another
	 * waiter already drained is not drained again. Every buffer is drained through
	 * {@link Destroyable#releaseAll} so a drain that throws (an aggregated callback failure from
	 * one buffer) does not skip the callbacks and buffer release of the later ones; the first
	 * failure is rethrown once all have drained, with any later ones attached as suppressed.</p>
	 *
	 * @param through   the buffer the caller has finished waiting for
	 * @param requester metadata of the operation that waited, or {@code null}
	 * @param waiter    the waiter registered for the wait
	 * @param signaled  whether {@code through} is known to have executed from its timeline signal
	 *                  rather than from its completion
	 */
	private void drainThrough(CommandBatch through, OperationMetadata requester, CommandBatchWaiter waiter,
							  boolean signaled) {
		int count = committed.indexOf(through) + 1;
		List<Runnable> drains = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			boolean executed = signaled && i == count - 1;
			drains.add(() -> drainOldestCommitted(requester, executed));
		}

		try {
			Destroyable.releaseAll(drains, waiter::withdraw);
		} finally {
			drainFinished();
		}
	}

	/**
	 * Withdraws a waiter that ends its wait without draining, waiting (uninterruptibly, see
	 * {@link #complete}) for {@link #withdrawal} to run on the executor's thread, or on the calling
	 * thread once the executor is gone.
	 *
	 * @param waiter the waiter to withdraw
	 */
	private void withdrawOnExecutor(CommandBatchWaiter waiter) {
		executor.runOrElseUninterruptibly(withdrawal(() -> waiter), waiter::withdraw);
	}

	/**
	 * Returns a task that withdraws a waiter and, on the executor's thread, then drains whatever
	 * the withdrawal leaves finished and unwaited (see {@link #drainFinished()}). The waiter is
	 * obtained only when the task runs, so a task queued behind a registration that is still
	 * queued (an interrupted {@link #complete}) withdraws the waiter that registration makes; on
	 * the refused path the executor has terminated, so every queued registration has run. A
	 * {@code null} waiter means the registration found the buffer already drained.
	 *
	 * @param waiter supplies the waiter to withdraw, or {@code null} when there is none
	 * @return the withdrawal task
	 */
	private Runnable withdrawal(Supplier<CommandBatchWaiter> waiter) {
		return () -> {
			try {
				CommandBatchWaiter w = waiter.get();
				if (w != null) w.withdraw();
			} finally {
				if (executor.isConfinedThread()) drainFinished();
			}
		};
	}

	/**
	 * Drains, oldest first, every committed buffer that has finished on the GPU and that no thread
	 * is waiting for, stopping at the first that has not finished, has not been committed yet, or
	 * has a waiter, whose wait drains it (see {@link #complete}). This is the drain the completed
	 * handler of every committed buffer hands to the executor (see the class documentation), so
	 * memory is released when the GPU finishes, whether or not anything waits; waits and
	 * withdrawals run it as well, for buffers finished behind the one they handled. Buffers are
	 * drained in queue order, so a buffer drained here has been removed from {@link #committed}
	 * and no later drain sees it again. Every finished buffer's {@link CommandBatch#whenFinished
	 * finish listeners} are notified first, including those of a buffer a waiter keeps from being
	 * drained here. A failure of a buffer's finish listeners or released-memory callbacks has no
	 * waiter to reach, so it is logged and the later buffers are still notified and drained. Must
	 * run on the executor thread.
	 */
	private void drainFinished() {
		for (CommandBatch c : committed) {
			try {
				if (!c.notifyIfFinished()) break;
			} catch (RuntimeException | Error e) {
				warn("finishNotificationFailed firstValue=" + c.getFirstValue(), e);
			}
		}

		while (!committed.isEmpty()) {
			CommandBatch oldest = committed.get(0);
			if (!oldest.isCommitted() || !oldest.isFinished() || oldest.hasWaiters()) return;

			try {
				completionDrains++;
				drainOldestCommitted(null, false);
			} catch (RuntimeException | Error e) {
				warn("completionDrainFailed firstValue=" + oldest.getFirstValue(), e);
			}
		}
	}

	/**
	 * Waits for the oldest committed buffer, unless its timeline signal has already shown that it
	 * executed, verifies it actually executed, runs its callbacks, and releases it. Must run on
	 * the executor thread.
	 *
	 * <p>A buffer whose timeline signal a wait has observed (see {@link #awaitSignal}) is known to
	 * have executed: a buffer that fails runs none of its commands, its signal included. Its
	 * completion is therefore not waited for, since Metal reports it only some time after the
	 * signal; the buffer is drained and released at once, which Metal allows for a committed
	 * buffer, keeping it until it completes. Its status is still inspected here, as every drained
	 * buffer's is, so a failure Metal has reported by the time of the drain, after the wait
	 * observed the signal, is recorded like any other.</p>
	 *
	 * <p>{@link MTLCommandBuffer#waitUntilCompleted()} returns identically for a buffer
	 * that executed and for one killed by a GPU fault or watchdog — in the killed case
	 * every dispatch in the buffer silently never ran, its destinations were never
	 * written, and its timeline-event signals never fired, which permanently stalls any
	 * later dispatch that encoded a wait on those values. Detecting the error status
	 * here is what turns that silent-wrong-data state into a visible failure: it is
	 * recorded on the runner for the buffer's first timeline value, so that every wait
	 * for that dispatch or a later one throws it (see {@link #complete}). Only the
	 * record is made here; the buffer is drained exactly as one that executed, so its
	 * memory and bridge events are still released.</p>
	 *
	 * @param requester metadata of the operation whose wait forced this drain, or null
	 * @param executed  whether the buffer is known to have executed from its timeline signal, so
	 *                  that its completion need not be waited for
	 */
	private void drainOldestCommitted(OperationMetadata requester, boolean executed) {
		CommandBatch c = committed.remove(0);
		MTLCommandBuffer buffer = c.getBuffer();
		if (!executed) c.awaitCompletionUninterruptibly();

		// TODO(review): a failure Metal reports only after this drain, for a buffer whose signal was
		// observed, is not recorded; a watchdog-killed buffer was observed never to signal, other failure
		// modes are unverified
		String error = errorOf(buffer);
		if (error != null) {
			errorCompletions.incrementAndGet();
			String name = requester == null ? "unknown" : requester.getDisplayName();
			warn("commandBufferError=\"" + error + "\" requester=" + name +
					" commitCount=" + commitCount +
					" errorCompletions=" + errorCompletions.get());
			getFailures().record(c.getFirstValue(), new HardwareException("Metal command buffer failed and " +
					"none of its dispatches executed: " + error + " (requester " + name + ")"));
		}

		c.drain();
	}

	/**
	 * Returns the number of committed buffers drained after their completed handler reported them
	 * finished, with no wait for them (see {@link #drainFinished()}).
	 *
	 * @return the number of buffers drained on completion
	 */
	public long getCompletionDrainCount() { return completionDrains; }

	/**
	 * Returns the number of committed buffers that finished with the Metal error status.
	 *
	 * @return the error-completion count
	 */
	public long getErrorCompletionCount() { return errorCompletions.get(); }

	/**
	 * Destroys this command runner and releases all resources.
	 *
	 * <p>Destruction is separated the same way {@link #complete} is: the open buffer is committed
	 * on the executor's thread, the wait for the GPU happens on the calling thread, and only the
	 * drain of already-completed buffers runs on the executor's thread. A committed buffer can be
	 * held on the GPU by a host-signaled bridge whose foreign work itself needs this runner — to
	 * wait for one of its earlier dispatches, as a composite completion does. Waiting for that
	 * buffer on the executor's single thread, or after the executor has stopped accepting work,
	 * would leave the foreign work unable to finish, so the bridge would never be signaled and
	 * the buffer would stall until the GPU watchdog killed it. The executor therefore keeps
	 * accepting work until every buffer committed has completed.</p>
	 *
	 * <p>Work submitted while that wait is in progress may commit newer buffers, so destruction
	 * repeats the commit-and-wait until a round finds nothing committed. Only then, atomically
	 * with that finding (see {@link #awaitLastCommittedOrDestroy}), does the executor stop
	 * accepting work; its final task releases the timeline event and has no buffer left to wait
	 * for. If a drain fails, the executor is destroyed anyway: the final task commits and drains
	 * whatever remains through {@link Destroyable#releaseAll}, so a drain that throws cannot leak
	 * the remaining buffers or the shared event, and the thread is shut down whether or not that
	 * task succeeds.</p>
	 *
	 * <p>Destruction is not abandoned when the caller is interrupted, unlike {@link #complete}:
	 * neither the wait for the GPU nor any of the commit, drain and withdrawal tasks it
	 * coordinates with the executor (see {@link ConfinedExecutor#runOrElseUninterruptibly}),
	 * nor the executor's final drain, whose failure is rethrown rather than lost.
	 * Proceeding before such a task had run would let a round see no committed buffer that is
	 * really there, stop the executor, and leave the final task to wait on the executor's thread,
	 * which is exactly the stall described above. An interrupt pending on entry, or arriving at
	 * any point during destruction, is restored afterwards. Destroying a runner that is already
	 * destroyed does nothing.</p>
	 *
	 * @throws IllegalStateException if called from a task running on the runner's own thread,
	 *                               such as a completion callback
	 */
	public void destroy() {
		requireOffStreamThread();

		boolean interrupted = Thread.interrupted();
		AtomicReference<CommandBatchWaiter> last = new AtomicReference<>();
		Runnable withdrawal = () -> {
			CommandBatchWaiter registered = last.get();
			if (registered != null) registered.withdraw();
		};

		try {
			while (awaitLastCommittedOrDestroy(last)) {
				CommandBatchWaiter pending = last.get();
				executor.runOrElseUninterruptibly(() -> drainThrough(pending.getTarget(), null,
						pending, false), pending::withdraw);
			}
		} finally {
			try {
				destroyExecutor();
			} finally {
				// The executor is gone by now, so this runs on the calling thread once every
				// queued task has run, including a registration whose wait was abandoned
				executor.runOrElseUninterruptibly(withdrawal, withdrawal);
				if (interrupted) Thread.currentThread().interrupt();
			}
		}
	}

	/**
	 * One round of {@link #destroy()}: commits the open buffer and, if any committed buffer
	 * remains, waits for the last of them on the calling thread while the executor still accepts
	 * work; otherwise stops accepting work and destroys the executor.
	 *
	 * <p>The check for remaining buffers and the destruction happen while holding
	 * this stream's admission lock (see {@link SubmissionStream#closeIf}), which {@link #submit}
	 * also holds, so no dispatch can be encoded between the runner being found idle and the
	 * stream and executor refusing further work. The wait itself happens
	 * without holding it, so work that the waited buffer's bridge depends on can still be
	 * submitted.</p>
	 *
	 * @param last receives the waiter registered on the last committed buffer, or {@code null}
	 * @return true if a buffer was waited for and must now be drained, false once the executor
	 *         has been destroyed
	 */
	private boolean awaitLastCommittedOrDestroy(AtomicReference<CommandBatchWaiter> last) {
		boolean closed = closeIf(() -> {
			last.set(null);
			executor.runOrElseUninterruptibly(() -> {
				if (closeOpenBatch()) destroyCommits++;
				if (!committed.isEmpty()) {
					last.set(new CommandBatchWaiter(List.of(committed.get(committed.size() - 1))));
				}
			}, () -> { });

			if (last.get() != null) return false;

			destroyExecutor();
			return true;
		});

		if (closed) return false;

		last.get().getTarget().awaitCompletionUninterruptibly();
		return true;
	}

	/**
	 * Destroys the executor with a final task that cancels the quiet deadline, commits anything
	 * still open, drains every committed buffer running its callbacks, and releases the timeline
	 * event. Destroying an
	 * executor that is already destroyed does nothing.
	 *
	 * <p>A closed buffer whose bridge was never signaled is committed by the final task as well:
	 * left uncommitted, draining it would wait forever, while committed it completes (by error,
	 * once the GPU gives up on the wait) like any other.</p>
	 */
	private void destroyExecutor() {
		executor.destroy(() -> {
			cancelQuietCommit();
			if (closeOpenBatch()) destroyCommits++;

			while (!held.isEmpty()) commitOldestHeld();

			List<Runnable> drains = new ArrayList<>(committed.size());
			for (int i = committed.size(); i > 0; i--) {
				drains.add(() -> drainOldestCommitted(null, false));
			}
			Destroyable.releaseAll(drains, event::release);
		});
	}

	/** Returns the console for logging. */
	@Override
	public Console console() { return Hardware.console; }
}
