/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.api;

import com.fasterxml.jackson.databind.node.ObjectNode;
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.ActiveJob;
import io.flowtree.controller.BranchQueueStore;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.controller.QueuedJob;
import io.flowtree.controller.QueuedJob.State;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.controller.JobCompletionListener;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.submission.SkippedSubmission;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Each repository branch's queue of submissions waiting to run after the work
 * already in flight on it, held by the controller.
 *
 * <p><b>Asking to queue.</b> A submission whose body sets
 * {@value #QUEUE_ON_BRANCH} is accepted even when its branch has work in flight.
 * When nothing is in flight and nothing is queued, it starts at once; otherwise
 * it is recorded as a {@link QueuedJob} behind that work and answered with
 * {@code queued: true}, its {@code queueId}, its position and what it waits on.
 * "In flight" is every running or pending job of every workstream that commits
 * to the same repository branch (the resolved workstream and
 * {@link io.flowtree.slack.NotifierRegistry#findAllCommittingToBranch}), which
 * includes every agent CI dispatched to the branch, since CI dispatches through
 * the same submit path, and every other workstream committing to the branch of
 * another of the job's checkouts ({@link NotifierRegistry#findPeersOnBranch}). Each
 * workstream's jobs are those the job store records running or pending, since
 * every path that dispatches a job records it there; a controller with no job
 * store has only its notifiers, and counts the jobs they report in flight
 * ({@link NotifierRegistry#getInFlightJobIds}). A submission that sets
 * {@value #CONCURRENT_ON_BRANCH} is the explicit choice to run beside in-flight
 * work and is never queued.</p>
 *
 * <p><b>A shared branch.</b> A branch more than one workstream commits to (see
 * {@link CompanionDispatch}) is held to one job at a time: a submission for it
 * that asked for neither queueing nor concurrency, on a branch the queue does not
 * manage, is skipped while work is in flight there, answered with
 * {@code skipped: true}, {@code inFlight: true} and the job ids, rather than
 * started beside it. Asking to queue, choosing concurrency, a queue release and a
 * blocked job's continuation are decided as on any other branch. This holds with
 * or without the controller's queue database, since it records nothing.</p>
 *
 * <p><b>A branch the queue manages.</b> While a branch has entries waiting, or a
 * job the queue started is still in flight, a submission that asked for neither
 * queueing nor concurrency is queued behind them too, answered with
 * {@code queued: true} and {@code skipped: true} (it did not start now), so a
 * review CI dispatches between two queued jobs is ordered rather than run beside
 * them. On a branch the queue does not manage, such a submission is unchanged.</p>
 *
 * <p><b>Continuing a blocked job.</b> A job that ended blocked and asked to
 * continue on other Nodes is re-submitted by the controller through
 * {@link #submitContinuation}. The re-run takes the blocked job's turn: it
 * starts at once rather than queueing behind the entries that waited for the
 * blocked job, and those entries then wait on the re-run, so the continuation
 * of the work is never ordered after the work meant to follow it. A
 * continuation that has to wait for other work is queued at the head of the
 * queue, and the job it starts as is recorded with
 * {@link BlockedJobRerun#TRIGGER_REASON}, as a re-run that starts at once is.</p>
 *
 * <p><b>Atomicity.</b> The decision and the job's own {@code SUBMITTED} row are
 * made under one lock: {@link #submit} wraps every submission, {@link #admit}
 * takes the lock at the decision and leaves it held until the submission
 * returns, after the controller recorded the job. Two submissions for one
 * branch therefore never both see it free. Entries are started under the same
 * lock, so starting an entry and a new submission are serialised too.</p>
 *
 * <p><b>Starting an entry.</b> When the branch has nothing in flight, the first
 * waiting entry's submission is replayed through the ordinary submit path, so
 * every submit-time guard applies to it as it would to a fresh submission. The
 * entry being started is known to {@link #admit} through this object's state,
 * never through a request field, so no request can claim to be a release. The
 * queue is advanced when any job ends and on a one-minute tick, which also picks
 * up anything left from before a restart.</p>
 *
 * <p><b>Holding.</b> When the job ahead of an entry ended in anything but
 * success, the entry is {@link State#HELD held} and the workstream is told why,
 * unless the submission set {@value #ON_AHEAD_FAILURE} to {@value #RUN_ANYWAY}.
 * When the job ahead is lost (pending past the lost threshold), the entry is held
 * even with {@value #RUN_ANYWAY}: a lost job can still start, so the entry cannot
 * start beside it. An entry that cannot be submitted when its turn comes, a
 * companion review whose owner's pull request could not be looked up then, and
 * an entry found mid-start after a restart, are held too. A held entry, and
 * everything behind it, waits until the owner or an orchestrator releases or
 * withdraws it; it is never started silently and never waits unreported.</p>
 */
final class BranchQueue implements JobCompletionListener, ConsoleFeatures {

    /** Request field asking to run after the branch's in-flight work. */
    static final String QUEUE_ON_BRANCH = "queueOnBranch";

    /** Request field naming what happens when the job ahead does not succeed. */
    static final String ON_AHEAD_FAILURE = "onAheadFailure";

    /** {@value #ON_AHEAD_FAILURE} value: start anyway when the job ahead ended without success. */
    static final String RUN_ANYWAY = "run";

    /** {@value #ON_AHEAD_FAILURE} value, and the default: hold and report. */
    static final String HOLD = "hold";

    /** Request field choosing to run beside in-flight work on the branch. */
    static final String CONCURRENT_ON_BRANCH = "concurrentOnBranch";

    /** Fields removed from a submission when it is replayed from the queue. */
    private static final List<String> RELEASE_REMOVED_FIELDS = List.of(QUEUE_ON_BRANCH, ON_AHEAD_FAILURE,
            CONCURRENT_ON_BRANCH, "createWorkstreamIfMissing", RegistrationGate.CALLER_FIELD);

    /** Seconds between scheduled passes over every branch's queue. */
    static final long TICK_SECONDS = 60;

    /** Held from a submission's queue decision until the submission returns, and while an entry starts. */
    private final ReentrantLock lock = new ReentrantLock();

    /** Whether the current thread is inside {@link #submit}; {@link #admit} is refused otherwise. */
    private final ThreadLocal<Boolean> submitting = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** Whether the current thread's submission continues a job that ended blocked; see {@link #submitContinuation}. */
    private final ThreadLocal<Boolean> continuing = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** The entry whose submission this lock holder is replaying, until {@link #admit} claims it. */
    private QueuedJob releasing;

    /** The entry the lock holder's submission starts, until {@link #started} records its job. */
    private QueuedJob starting;

    /** The durable queue; {@code null} until {@link #open}. */
    private volatile BranchQueueStore store;

    /** Supplies the job store that says what is running or pending; may supply {@code null}. */
    private final Supplier<JobStatsStore> jobs;

    /** The workstreams: which commit to a repository branch, and where a workstream's notices go. */
    private final NotifierRegistry notifiers;

    /** Submits a request body by the ordinary submit path and returns the response JSON. */
    private final Function<String, String> submitter;

    /** Whether any worker is connected; an entry is not started while none is. */
    private final BooleanSupplier canDispatch;

    /** Wait after which a pending job ahead counts as lost; see {@link PendingJob#isLost}. */
    private final Duration lostThreshold;

    /** Runs the scheduled pass; {@code null} until {@link #open}. */
    private ScheduledExecutorService ticker;

    /**
     * Creates the queue over the endpoint's collaborators.
     *
     * @param jobs           supplies the job store
     * @param notifiers      the workstreams, and their notice channels
     * @param submitter      submits a body by the ordinary path and returns the response JSON
     * @param canDispatch    whether a worker is connected
     * @param lostThreshold  the wait after which a pending job counts as lost
     */
    BranchQueue(Supplier<JobStatsStore> jobs, NotifierRegistry notifiers, Function<String, String> submitter,
                BooleanSupplier canDispatch, Duration lostThreshold) {
        this.jobs = jobs;
        this.notifiers = notifiers;
        this.submitter = submitter;
        this.canDispatch = canDispatch;
        this.lostThreshold = lostThreshold;
    }

    /**
     * Opens the queue's database in the controller's data directory and starts
     * the scheduled pass, which first runs shortly after opening so entries left
     * from before a restart are taken up. A queue opened before is closed first.
     *
     * @param dataDirectory the controller's data directory
     */
    synchronized void open(File dataDirectory) {
        close();
        BranchQueueStore opened = new BranchQueueStore(
                new File(dataDirectory, BranchQueueStore.DATABASE_NAME).getAbsolutePath());
        opened.initialize();
        this.store = opened;
        this.ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "branch-queue");
            thread.setDaemon(true);
            return thread;
        });
        ticker.scheduleWithFixedDelay(this::advanceAllSafely, 5, TICK_SECONDS, TimeUnit.SECONDS);
    }

    /** Stops the scheduled pass and closes the database. */
    synchronized void close() {
        if (ticker != null) {
            ticker.shutdownNow();
            ticker = null;
        }
        if (store != null) {
            store.close();
            store = null;
        }
    }

    /**
     * Runs a submission, releasing whatever hold {@link #admit} took on the
     * queue lock when it returns.
     *
     * @param body       the request body
     * @param submission the submit path
     * @return the submission's response
     */
    Response submit(String body, Function<String, Response> submission) {
        int held = lock.getHoldCount();
        boolean outer = !submitting.get();
        submitting.set(Boolean.TRUE);
        try {
            return submission.apply(body);
        } finally {
            if (lock.getHoldCount() > held) starting = null;
            while (lock.getHoldCount() > held) lock.unlock();
            if (outer) submitting.set(Boolean.FALSE);
        }
    }

    /**
     * Submits the controller's own continuation of a job that ended
     * {@link JobCompletionEvent.Status#BLOCKED} (a {@link BlockedJobRerun}
     * re-run). The blocked job already held its branch's turn, so its
     * continuation takes that turn rather than queueing behind the entries that
     * were waiting for the blocked job: {@link #admit} starts it at once, and
     * when entries are waiting it is recorded as started, so the next entry
     * waits on the re-run instead of being held for the blocked ending. The
     * mark lives on the calling thread for the duration of the call, never in
     * the request, so no submitter can claim it. The re-run goes through the
     * same ordinary submit path the queue replays its entries through.
     *
     * @param body the re-run's request body
     * @return the submission's response JSON
     */
    String submitContinuation(String body) {
        continuing.set(Boolean.TRUE);
        try {
            return submitter.apply(body);
        } finally {
            continuing.set(Boolean.FALSE);
        }
    }

    /**
     * Decides whether a coding-agent submission starts now or waits in its
     * branch's queue. Takes the queue lock and leaves it held until the
     * enclosing {@link #submit} returns, so the decision and the job's
     * {@code SUBMITTED} row are atomic.
     *
     * <p>A job that never commits (a shell command) cannot collide on the
     * branch, so it is never queued, and asking to queue it is refused.</p>
     *
     * @param body       the request body
     * @param commits    whether the job commits to its branch
     * @param resolution the successful resolution of the submission's workstream
     * @param repoUrl    the repository the job checks out
     * @param branch     the branch the job checks out and pushes
     * @return the response ending the submission (queued, skipped, or refused), or
     *         {@code null} when the job starts now
     */
    Response admit(String body, boolean commits, WorkstreamRegistrationHandler.Registration resolution,
                   String repoUrl, String branch) {
        if (!submitting.get()) throw new IllegalStateException("BranchQueue.admit outside BranchQueue.submit");
        if (!commits) {
            return JsonFieldExtractor.extractBoolean(body, QUEUE_ON_BRANCH) && releasing == null
                    ? BadRequestResponder.error(Response.Status.BAD_REQUEST,
                            "A shell-command job never commits, so it cannot collide on the branch and is not"
                            + " queued; submit it without " + QUEUE_ON_BRANCH) : null;
        }
        lock.lock();
        if (releasing != null) {
            starting = releasing;
            releasing = null;
            return null;
        }
        boolean asked = JsonFieldExtractor.extractBoolean(body, QUEUE_ON_BRANCH);
        boolean concurrent = JsonFieldExtractor.extractBoolean(body, CONCURRENT_ON_BRANCH);
        String onAheadFailure = JsonFieldExtractor.extractString(body, ON_AHEAD_FAILURE);
        if (asked && concurrent) {
            return BadRequestResponder.error(Response.Status.BAD_REQUEST,
                    QUEUE_ON_BRANCH + " runs the job after the branch's in-flight work and "
                    + CONCURRENT_ON_BRANCH + " runs it beside that work; choose one");
        }
        if (onAheadFailure != null && !HOLD.equals(onAheadFailure) && !RUN_ANYWAY.equals(onAheadFailure)) {
            return BadRequestResponder.error(Response.Status.BAD_REQUEST,
                    ON_AHEAD_FAILURE + " must be \"" + HOLD + "\" or \"" + RUN_ANYWAY + "\"");
        }
        if (concurrent || branch == null || branch.isEmpty()) return null;
        String workstreamId = resolution.workstream().getWorkstreamId();
        BranchQueueStore queue = store;
        JobStatsStore jobStore = jobs.get();
        if (queue == null || !queue.isOpen() || jobStore == null) {
            if (asked) {
                return BadRequestResponder.error(Response.Status.BAD_REQUEST,
                        QUEUE_ON_BRANCH + " needs the controller's queue and job store, and"
                        + " this controller has no data directory or no job store, so nothing can be queued");
            }
            return continuing.get() ? null : occupied(resolution, repoUrl, branch,
                    inFlight(jobStore, workstreamId, repoUrl, branch));
        }

        List<QueuedJob> onBranch = refreshed(queue, jobStore, repoUrl, branch);
        List<QueuedJob> waiting = onBranch.stream().filter(e -> e.state().isWaiting()).toList();
        boolean managed = !onBranch.isEmpty();
        List<InFlight> inFlight = inFlight(jobStore, workstreamId, repoUrl, branch);
        if (continuing.get()) return admitContinuation(queue, body, workstreamId, repoUrl, branch, asked, waiting, inFlight);
        if (waiting.isEmpty() && inFlight.isEmpty()) {
            if (asked) starting = newEntry(body, workstreamId, repoUrl, branch, true, null, queue.nextSeq(), false);
            return null;
        }
        if (!asked && !managed) return occupied(resolution, repoUrl, branch, inFlight);

        String ahead = waiting.isEmpty() ? inFlight.get(0).jobId() : null;
        QueuedJob entry = newEntry(body, workstreamId, repoUrl, branch, asked, ahead, queue.nextSeq(), false)
                .withState(State.QUEUED, null, QueuedJob.CONTROLLER, Instant.now());
        if (!queue.save(entry)) {
            return BadRequestResponder.error(Response.Status.BAD_REQUEST,
                    "The controller could not record the queue entry, so the job was not accepted");
        }
        log("Queued " + entry.queueId() + " on " + branch + " behind "
                + (ahead != null ? "job " + ahead : waiting.size() + " queued entr" + (waiting.size() == 1 ? "y" : "ies")));
        return queuedResponse(entry, waiting.size() + 1,
                waiting.isEmpty() ? null : waiting.get(waiting.size() - 1).queueId());
    }

    /**
     * Admits a {@link #submitContinuation continuation} of a blocked job, which
     * takes the blocked job's turn on its branch. With nothing else in flight it
     * starts at once, recorded as started when entries wait (or it asked to
     * queue) so the next entry waits on it. Work that started on the branch
     * after the blocked job ended, while it had no waiting entries to order that
     * work behind, or work submitted beside it with
     * {@value #CONCURRENT_ON_BRANCH}, is still in flight; the continuation never
     * starts beside it. It is queued instead at the head of the branch's queue,
     * ahead of every waiting entry, waiting on that work only to end: it starts
     * however that work ends, since it does not continue that work.
     *
     * @param queue        the durable queue
     * @param body         the request body
     * @param workstreamId the resolved workstream
     * @param repoUrl      the repository the job checks out
     * @param branch       the branch the job checks out and pushes
     * @param asked        whether the body asked to queue
     * @param waiting      the branch's waiting entries, in queue order
     * @param inFlight     the jobs in flight on the branch, newest first
     * @return the queued response, or {@code null} when the continuation starts now
     */
    private Response admitContinuation(BranchQueueStore queue, String body, String workstreamId, String repoUrl,
                                       String branch, boolean asked, List<QueuedJob> waiting, List<InFlight> inFlight) {
        if (inFlight.isEmpty()) {
            if (asked || !waiting.isEmpty()) {
                starting = newEntry(body, workstreamId, repoUrl, branch, asked, null, queue.nextSeq(), true);
            }
            return null;
        }
        long seq = waiting.isEmpty() ? queue.nextSeq() : waiting.get(0).seq() - 1;
        QueuedJob entry = newEntry(body, workstreamId, repoUrl, branch, asked, inFlight.get(0).jobId(), seq, true);
        if (!queue.save(entry)) {
            return BadRequestResponder.error(Response.Status.BAD_REQUEST,
                    "The controller could not record the queue entry, so the re-run was not accepted");
        }
        log("Queued continuation " + entry.queueId() + " on " + branch + " at the head of the queue, behind job "
                + entry.aheadJobId());
        return queuedResponse(entry, 1, null);
    }

    /**
     * Records that the lock holder's submission became a job: the entry it
     * started moves to {@link State#STARTED}, and the next entry on its branch
     * waits on that job. Does nothing for a submission the queue did not start.
     *
     * @param jobId the job the controller recorded
     */
    void started(String jobId) {
        if (!lock.isHeldByCurrentThread() || starting == null) return;
        QueuedJob entry = starting.startedAs(jobId, Instant.now());
        starting = null;
        BranchQueueStore queue = store;
        if (queue == null) return;
        queue.save(entry);
        for (QueuedJob next : queue.live()) {
            if (!next.state().isWaiting() || !next.isOnBranch(entry.repoUrl(), entry.branch())) continue;
            if (next.state() == State.QUEUED) queue.save(next.withAhead(jobId));
            break;
        }
    }

    /**
     * Advances every branch's queue when any job ends: the job store has
     * recorded the ending before the listeners run.
     *
     * @param workstreamId the workstream the job belonged to
     * @param event        the job's terminal event
     */
    @Override
    public void onJobCompleted(String workstreamId, JobCompletionEvent event) {
        advanceAllSafely();
    }

    /** {@link #advanceAll()}, logging rather than throwing, for the tick and the completion listener. */
    private void advanceAllSafely() {
        try {
            advanceAll();
        } catch (RuntimeException e) {
            warn("Advancing the branch queues failed", e);
        }
    }

    /** Advances the queue of every branch that has live entries. */
    void advanceAll() {
        BranchQueueStore queue = store;
        if (queue == null) return;
        List<QueuedJob> heads = new ArrayList<>();
        for (QueuedJob entry : queue.live()) {
            if (heads.stream().noneMatch(h -> h.isOnBranch(entry.repoUrl(), entry.branch()))) heads.add(entry);
        }
        for (QueuedJob head : heads) advance(head.repoUrl(), head.branch());
    }

    /**
     * Starts the first waiting entry of a branch when the branch is free and the
     * job ahead of it allows, or holds it with a notice when it does not; then
     * continues with the next entry if the first ended without starting a job.
     *
     * @param repoUrl the repository
     * @param branch  the branch
     */
    void advance(String repoUrl, String branch) {
        lock.lock();
        try {
            boolean more = true;
            while (more) more = advanceOnce(repoUrl, branch);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes one step on a branch's queue, under the lock.
     *
     * @return {@code true} when the step finished an entry without starting a
     *         job, so the next entry may go now
     */
    private boolean advanceOnce(String repoUrl, String branch) {
        BranchQueueStore queue = store;
        JobStatsStore jobStore = jobs.get();
        if (queue == null || jobStore == null) return false;
        List<QueuedJob> waiting = refreshed(queue, jobStore, repoUrl, branch).stream()
                .filter(e -> e.state().isWaiting()).toList();
        if (waiting.isEmpty()) return false;
        QueuedJob head = waiting.get(0);
        if (head.state() == State.HELD) return false;
        if (head.state() == State.STARTING) {
            hold(queue, head, "The controller stopped while it was starting this entry, so it cannot tell"
                    + " whether a job was created. Check the workstream's jobs, then release or withdraw it.");
            return false;
        }
        List<InFlight> inFlight = inFlight(jobStore, head.workstreamId(), repoUrl, branch);
        if (!inFlight.isEmpty()) {
            String newest = inFlight.get(0).jobId();
            if (!newest.equals(head.aheadJobId())) queue.save(head = head.withAhead(newest));
            for (InFlight job : inFlight) {
                if (!job.lost()) continue;
                hold(queue, head, "Job " + job.jobId() + " ahead of it on " + branch + " is lost: it was accepted "
                        + job.since() + " and has not started. A lost job can still start, so this entry does not"
                        + " start beside it, even with " + ON_AHEAD_FAILURE + "=" + RUN_ANYWAY + ", and releasing"
                        + " it holds it again while that job is pending. To run the work beside the lost job,"
                        + " withdraw this entry and submit the work again with " + CONCURRENT_ON_BRANCH + ".");
                return false;
            }
            return false;
        }
        if (!canDispatch.getAsBoolean()) return false;
        String aheadFailure = head.aheadJobId() == null ? null : head.aheadFailure(jobStore.getJob(head.aheadJobId()));
        if (aheadFailure != null && !head.runIfAheadFails()) {
            hold(queue, head, aheadFailure + ". The entry was submitted to hold in that case (" + ON_AHEAD_FAILURE
                    + "=" + HOLD + "); release it to run it anyway, or withdraw it.");
            return false;
        }
        return start(queue, head);
    }

    /**
     * Replays an entry's submission through the ordinary submit path. A skip
     * closes the entry; a failure holds it, so the work is not lost.
     *
     * @return {@code true} when the submission was skipped by a submit guard, so
     *         the entry is done and the next may go
     */
    private boolean start(BranchQueueStore queue, QueuedJob head) {
        QueuedJob entry = head.withState(State.STARTING, null, QueuedJob.CONTROLLER, Instant.now());
        if (!queue.save(entry)) return false;
        String response;
        releasing = entry;
        try {
            response = submitter.apply(entry.submission(RELEASE_REMOVED_FIELDS));
        } catch (RuntimeException e) {
            response = "{\"ok\":false,\"error\":\"" + JsonFieldExtractor.escapeJson(String.valueOf(e.getMessage())) + "\"}";
        } finally {
            releasing = null;
        }
        String jobId = JsonFieldExtractor.extractString(response, "jobId");
        if (jobId != null && !jobId.isEmpty()) {
            QueuedJob now = queue.find(entry.queueId());
            if (now != null && now.state() != State.STARTED) queue.save(now.startedAs(jobId, Instant.now()));
            JobStatsStore jobStore = jobs.get();
            if (entry.triggerReason() != null && jobStore != null) jobStore.setTriggerReason(jobId, entry.triggerReason());
            log("Started queue entry " + entry.queueId() + " on " + entry.branch() + " as job " + jobId);
            notifiers.postWorkstreamNotice(entry.workstreamId(), "Queued job " + entry.queueId() + " on " + entry.branch()
                    + " reached the front of the queue and started as job " + jobId + ".");
            return false;
        }
        String reason = JsonFieldExtractor.extractString(response, "reason");
        if (JsonFieldExtractor.extractBoolean(response, "skipped")) {
            queue.save(entry.withState(State.DONE, "Skipped when its turn came: " + reason,
                    QueuedJob.CONTROLLER, Instant.now()));
            notifiers.postWorkstreamNotice(entry.workstreamId(), "Queued job " + entry.queueId() + " on " + entry.branch()
                    + " reached the front of the queue, but the controller skipped it: " + reason);
            return true;
        }
        String error = JsonFieldExtractor.extractString(response, "error");
        hold(queue, entry, "It could not be submitted when its turn came: "
                + (error != null ? error : reason != null ? reason : response)
                + ". Release it to try again, or withdraw it.");
        return false;
    }

    /**
     * Withdraws an entry that has not started, recording who asked and why.
     *
     * @param queueId     the entry
     * @param requestedBy the owner or orchestrator asking
     * @param reason      why
     * @return the outcome
     */
    Outcome withdraw(String queueId, String requestedBy, String reason) {
        return change(queueId, State.WITHDRAWN, requestedBy, reason, "withdrawn");
    }

    /**
     * Releases a held entry back into its place in the queue, accepting
     * whatever held it: it starts when the branch is free, whatever the job
     * ahead of it did. A job that is still pending is not over, so an entry
     * held behind a lost job is held again while that job stays pending; the
     * way past a lost job is to withdraw the entry and submit the work with
     * {@value #CONCURRENT_ON_BRANCH}.
     *
     * @param queueId     the entry
     * @param requestedBy the owner or orchestrator asking
     * @param reason      why
     * @return the outcome
     */
    Outcome release(String queueId, String requestedBy, String reason) {
        return change(queueId, State.QUEUED, requestedBy, reason, "released");
    }

    /** Applies an owner's or orchestrator's change to an entry and advances its branch. */
    private Outcome change(String queueId, State to, String requestedBy, String reason, String verb) {
        BranchQueueStore queue = store;
        if (queue == null) return new Outcome(503, null, "The controller has no queue");
        if (requestedBy == null || requestedBy.isBlank()) return new Outcome(400, null, "requestedBy is required");
        QueuedJob changed;
        lock.lock();
        try {
            QueuedJob entry = queue.find(queueId);
            if (entry == null) return new Outcome(404, null, "No queue entry " + queueId);
            boolean allowed = to == State.WITHDRAWN ? entry.state() == State.QUEUED || entry.state() == State.HELD
                    : entry.state() == State.HELD;
            if (!allowed) {
                return new Outcome(409, entry, "Queue entry " + queueId + " is " + entry.state()
                        + " and cannot be " + verb);
            }
            String note = verb + " by " + requestedBy + (reason == null || reason.isBlank() ? "" : ": " + reason);
            changed = entry.withState(to, note, requestedBy, Instant.now());
            if (to == State.QUEUED) changed = changed.withAhead(null);
            if (!queue.save(changed)) return new Outcome(500, entry, "The change could not be recorded");
        } finally {
            lock.unlock();
        }
        log("Queue entry " + queueId + " " + changed.heldReason());
        notifiers.postWorkstreamNotice(changed.workstreamId(), "Queued job " + queueId + " on " + changed.branch() + " was "
                + changed.heldReason() + ".");
        advance(changed.repoUrl(), changed.branch());
        return new Outcome(200, changed, null);
    }

    /**
     * The result of a withdrawal or release.
     *
     * @param status the HTTP status that reports it
     * @param entry  the entry as the change left it, before the queue advanced; as it stands when
     *               refused; {@code null} when unknown
     * @param error  why it was refused, or {@code null}
     */
    record Outcome(int status, QueuedJob entry, String error) { }

    /**
     * Returns one entry as JSON with its place in its branch's queue.
     *
     * @param queueId the entry
     * @return the JSON object, or {@code null} when unknown
     */
    String entryJson(String queueId) {
        BranchQueueStore queue = store;
        QueuedJob entry = queue == null ? null : queue.find(queueId);
        if (entry == null) return null;
        List<String> rendered = render(e -> e.queueId().equals(queueId));
        return rendered.isEmpty() ? entry.toJson(0, null).toString() : rendered.get(0);
    }

    /**
     * Renders every live entry the filter selects, each with its position and
     * the entry directly ahead of it, in acceptance order.
     *
     * @param filter which entries to render
     * @return the rendered JSON objects
     */
    List<String> render(Predicate<QueuedJob> filter) {
        BranchQueueStore queue = store;
        List<String> rendered = new ArrayList<>();
        if (queue == null) return rendered;
        List<QueuedJob> live = queue.live();
        for (QueuedJob entry : live) {
            if (!filter.test(entry)) continue;
            int position = 0;
            String behind = null;
            if (entry.state().isWaiting()) {
                for (QueuedJob other : live) {
                    if (!other.state().isWaiting() || !other.isOnBranch(entry.repoUrl(), entry.branch())) continue;
                    position++;
                    if (other.queueId().equals(entry.queueId())) break;
                    behind = other.queueId();
                }
            }
            rendered.add(entry.toJson(position, behind).toString());
        }
        return rendered;
    }

    /**
     * Returns the branch's live entries, after finishing every started entry
     * whose job has ended.
     */
    private List<QueuedJob> refreshed(BranchQueueStore queue, JobStatsStore jobStore, String repoUrl, String branch) {
        List<QueuedJob> onBranch = new ArrayList<>();
        for (QueuedJob entry : queue.live()) {
            if (!entry.isOnBranch(repoUrl, branch)) continue;
            if (entry.state() == State.STARTED) {
                JobCompletionEvent job = jobStore.getJob(entry.startedJobId());
                JobCompletionEvent.Status status = job == null ? null : job.getStatus();
                if (status != JobCompletionEvent.Status.SUBMITTED && status != JobCompletionEvent.Status.STARTED) {
                    queue.save(entry.withState(State.DONE, "Job " + entry.startedJobId() + " ended "
                            + (status == null ? "with no record" : status), QueuedJob.CONTROLLER, Instant.now()));
                    continue;
                }
            }
            onBranch.add(entry);
        }
        return onBranch;
    }

    /**
     * Returns the skip for a submission on a shared branch while work is in
     * flight there, or {@code null} when the branch is not shared or is free.
     * A branch is shared when the submission reached its workstream only as a
     * companion branch, or when another live workstream commits to it.
     *
     * @param resolution the resolution of the submission's workstream
     * @param repoUrl    the repository the job checks out
     * @param branch     the branch
     * @param inFlight   the jobs in flight on the branch
     * @return the skipped response, or {@code null}
     */
    private Response occupied(WorkstreamRegistrationHandler.Registration resolution, String repoUrl,
                              String branch, List<InFlight> inFlight) {
        if (inFlight.isEmpty() || (!resolution.matchedAsDependentRepo()
                && notifiers.findPeersOnBranch(resolution.workstream(), branch, repoUrl).isEmpty())) return null;
        List<String> jobIds = inFlight.stream().map(InFlight::jobId).toList();
        SkippedSubmission skip = resolution.skipped("Work is in flight on branch " + branch + " (jobs "
                + String.join(", ", jobIds) + "); a second agent is not dispatched beside it")
                .with("inFlight", true).with("inFlightJobIds", jobIds);
        log("Skipping job submission — " + skip.reason());
        return skip.toResponse();
    }

    /**
     * Returns every running or pending job of every workstream committing to
     * the branch, newest first: the resolved workstream, every workstream
     * committing to the branch of {@code repoUrl}, and its peers through the job's
     * other checkouts ({@link NotifierRegistry#findPeersOnBranch}). The jobs are
     * those the job store records, which every dispatch path writes; without a
     * job store they are those the workstreams' notifiers report in flight, lost
     * by the same rule ({@link #notified}).
     *
     * @param jobStore     the job store, or {@code null} when the controller has none
     * @param workstreamId the resolved workstream, or {@code null}
     * @param repoUrl      the repository
     * @param branch       the branch
     * @return the jobs in flight, newest first
     */
    private List<InFlight> inFlight(JobStatsStore jobStore, String workstreamId, String repoUrl, String branch) {
        Set<String> workstreams = new LinkedHashSet<>();
        if (workstreamId != null) workstreams.add(workstreamId);
        for (Workstream committer : notifiers.findAllCommittingToBranch(branch, repoUrl)) {
            workstreams.add(committer.getWorkstreamId());
        }
        Workstream resolved = workstreamId == null ? null : notifiers.allWorkstreams().get(workstreamId);
        if (resolved != null) {
            for (Workstream peer : notifiers.findPeersOnBranch(resolved, branch, repoUrl)) {
                workstreams.add(peer.getWorkstreamId());
            }
        }
        Instant now = Instant.now();
        List<InFlight> inFlight = new ArrayList<>();
        for (String id : workstreams) {
            if (jobStore == null) {
                for (String jobId : notifiers.getInFlightJobIds(id)) {
                    inFlight.add(notified(id, jobId, now));
                }
                continue;
            }
            for (ActiveJob job : jobStore.getActiveJobs(id)) {
                inFlight.add(new InFlight(job.jobId(), job.startedAt(), false));
            }
            for (PendingJob job : jobStore.getPendingJobs(id)) {
                inFlight.add(new InFlight(job, lostThreshold, now));
            }
        }
        inFlight.sort(Comparator.comparing(InFlight::since, Comparator.nullsFirst(Comparator.naturalOrder())).reversed());
        return inFlight;
    }

    /**
     * Returns an in-flight job as its workstream's notifier knows it: in flight
     * since its latest event, and lost when that event is still its submission
     * and is older than the lost threshold ({@link PendingJob#isLost}).
     *
     * @param workstreamId the job's workstream
     * @param jobId        the job the notifier reports in flight
     * @param now          the reference instant
     * @return the job in flight
     */
    private InFlight notified(String workstreamId, String jobId, Instant now) {
        JobCompletionEvent event = notifiers.notifierFor(workstreamId).getJob(jobId);
        if (event == null) return new InFlight(jobId, null, false);
        if (event.getStatus() != JobCompletionEvent.Status.SUBMITTED) {
            return new InFlight(jobId, event.getEventTime(), false);
        }
        return new InFlight(new PendingJob(jobId, workstreamId, event.getEventTime(), null, null,
                event.getDescription()), lostThreshold, now);
    }

    /** Holds an entry and tells its workstream why. */
    private void hold(BranchQueueStore queue, QueuedJob entry, String reason) {
        queue.save(entry.withState(State.HELD, reason, QueuedJob.CONTROLLER, Instant.now()));
        warn("Held queue entry " + entry.queueId() + " on " + entry.branch() + ": " + reason);
        notifiers.postWorkstreamNotice(entry.workstreamId(), "Queued job " + entry.queueId() + " on " + entry.branch()
                + " is held and will not start until the owner or an orchestrator releases or withdraws it. "
                + reason);
    }

    /**
     * Builds a new entry for a submission.
     *
     * @param body         the request body
     * @param workstreamId the resolved workstream
     * @param repoUrl      the repository the job checks out
     * @param branch       the branch the job checks out and pushes
     * @param asked        whether the body asked to queue
     * @param ahead        the job the entry waits on, or {@code null}
     * @param seq          the entry's place in its branch's order
     * @param continuation whether the entry continues a blocked job, which starts however the job ahead
     *                     ends and becomes a job recorded with {@link BlockedJobRerun#TRIGGER_REASON};
     *                     otherwise the former is decided by the body's {@value #ON_AHEAD_FAILURE}
     * @return the entry, {@link State#QUEUED}
     */
    private QueuedJob newEntry(String body, String workstreamId, String repoUrl, String branch,
                               boolean asked, String ahead, long seq, boolean continuation) {
        Instant now = Instant.now();
        boolean runIfAheadFails = continuation
                || RUN_ANYWAY.equals(JsonFieldExtractor.extractString(body, ON_AHEAD_FAILURE));
        return new QueuedJob(UUID.randomUUID().toString(), seq, workstreamId, repoUrl, branch,
                JsonFieldExtractor.extractString(body, "description"), JsonFieldExtractor.extractString(body, "submittedBy"),
                body, State.QUEUED, asked, runIfAheadFails, continuation ? BlockedJobRerun.TRIGGER_REASON : null,
                ahead, null, null, now, now, QueuedJob.CONTROLLER);
    }

    /**
     * The response to a queued submission: the queue entry, and, when the
     * submission did not ask to queue, the {@link SkippedSubmission} saying that
     * no job was dispatched for it.
     *
     * @param entry         the queue entry
     * @param position      the entry's position on its branch
     * @param behindQueueId the entry directly ahead, or {@code null}
     * @return the response
     */
    private static Response queuedResponse(QueuedJob entry, int position, String behindQueueId) {
        ObjectNode json = entry.toJson(position, behindQueueId);
        if (!entry.askedToQueue()) {
            return new SkippedSubmission("Queued behind the work on branch " + entry.branch()
                    + ", which the controller's queue is ordering; it starts when the branch is free (queue entry "
                    + entry.queueId() + ")").withAll(json).toResponse();
        }
        json.put("ok", true);
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json", json.toString());
    }

    /**
     * A job running or waiting on the branch.
     *
     * @param jobId the job
     * @param since when it started, or when it was accepted if pending
     * @param lost  whether it is pending past the lost threshold
     */
    private record InFlight(String jobId, Instant since, boolean lost) {

        /**
         * A job accepted but not yet started: in flight since it was accepted,
         * and lost when it has waited past {@code lostThreshold}
         * ({@link PendingJob#isLost}).
         *
         * @param job           the pending job
         * @param lostThreshold the lost threshold
         * @param now           the reference instant
         */
        InFlight(PendingJob job, Duration lostThreshold, Instant now) {
            this(job.jobId(), job.submittedAt(), job.isLost(lostThreshold, now));
        }
    }
}
