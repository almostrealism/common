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

package io.flowtree.channel;

import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link SyndicationListener}: which completions it acts on, the
 * idempotency and daily limit kept in the {@link SyndicationLedger}, the single
 * retry, and the parsing of ar-manager's answer.
 */
public class SyndicationListenerTest extends TestSuiteBase {

    /** A workstream that syndicates to two channels in an enabled workspace. */
    private static final SyndicationListener.Target TARGET =
            new SyndicationListener.Target("T01", List.of("digest", "ops"), true, 2);

    /**
     * A listener whose ar-manager call is replaced by a script of results,
     * recording every call it is asked to make.
     */
    private static final class ScriptedListener extends SyndicationListener {

        /** The results to return, in order; {@code stored} once exhausted. */
        private final Deque<Result> script = new ArrayDeque<>();

        /** The job ids called, in order. */
        private final List<String> calls = new ArrayList<>();

        /** When set, every call waits for it, keeping the worker busy. */
        private volatile CountDownLatch gate;

        /**
         * Creates a listener for {@code target}, recording into {@code ledger}.
         *
         * @param target the target every workstream resolves to
         * @param ledger the ledger
         */
        ScriptedListener(SyndicationListener.Target target, SyndicationLedger ledger) {
            super(id -> "w1".equals(id) ? target : null, ledger, null, null, Duration.ofMillis(5));
        }

        @Override
        protected Result syndicate(String workstreamId, String jobId) throws InterruptedException {
            synchronized (calls) {
                calls.add(jobId);
            }
            CountDownLatch wait = gate;
            if (wait != null) wait.await();
            Result next = script.poll();
            return next == null ? new Result("stored", null) : next;
        }
    }

    /**
     * Completes {@code jobId} on {@code workstreamId} with {@code status}.
     *
     * @param listener     the listener
     * @param workstreamId the workstream
     * @param jobId        the job
     * @param status       the job's final status
     */
    private static void complete(SyndicationListener listener, String workstreamId, String jobId,
                                 JobCompletionEvent.Status status) {
        listener.onJobCompleted(workstreamId, new JobCompletionEvent(jobId, status, "work"));
    }

    /**
     * Terminal statuses are summarised once each; a replayed event, a
     * cancelled job and a workstream without a target are not.
     *
     * @throws InterruptedException if interrupted while draining
     */
    @Test(timeout = 20000)
    public void summarisesEachTerminalJobOnce() throws InterruptedException {
        SyndicationLedger ledger = new SyndicationLedger(null);
        ScriptedListener listener = new ScriptedListener(
                new SyndicationListener.Target("T01", List.of("digest"), true, 100), ledger);

        complete(listener, "w1", "j1", JobCompletionEvent.Status.SUCCESS);
        complete(listener, "w1", "j1", JobCompletionEvent.Status.SUCCESS);
        complete(listener, "w1", "j2", JobCompletionEvent.Status.BLOCKED);
        complete(listener, "w1", "j3", JobCompletionEvent.Status.CANCELLED);
        complete(listener, "w2", "j4", JobCompletionEvent.Status.SUCCESS);
        assertTrue(listener.drain(Duration.ofSeconds(10)));

        assertEquals(List.of("j1", "j2"), listener.calls);
        assertEquals("stored", ledger.outcome("j1", SyndicationListener.PROMPT_VERSION));
        assertEquals(null, ledger.outcome("j3", SyndicationListener.PROMPT_VERSION));
    }

    /**
     * A disabled workspace or a workstream with no channels is never called.
     *
     * @throws InterruptedException if interrupted while draining
     */
    @Test(timeout = 20000)
    public void disabledOrChannelLessTargetsAreSkipped() throws InterruptedException {
        ScriptedListener disabled = new ScriptedListener(
                new SyndicationListener.Target("T01", List.of("digest"), false, 100),
                new SyndicationLedger(null));
        ScriptedListener empty = new ScriptedListener(
                new SyndicationListener.Target("T01", List.of(), true, 100),
                new SyndicationLedger(null));
        complete(disabled, "w1", "j1", JobCompletionEvent.Status.SUCCESS);
        complete(empty, "w1", "j1", JobCompletionEvent.Status.SUCCESS);
        assertTrue(disabled.drain(Duration.ofSeconds(10)));
        assertTrue(empty.drain(Duration.ofSeconds(10)));
        assertTrue(disabled.calls.isEmpty());
        assertTrue(empty.calls.isEmpty());
    }

    /**
     * Beyond the daily limit a job is recorded as skipped and not called.
     *
     * @throws InterruptedException if interrupted while draining
     */
    @Test(timeout = 20000)
    public void dailyLimitStopsFurtherSummaries() throws InterruptedException {
        SyndicationLedger ledger = new SyndicationLedger(null);
        ScriptedListener listener = new ScriptedListener(TARGET, ledger);
        for (String job : List.of("j1", "j2", "j3")) {
            complete(listener, "w1", job, JobCompletionEvent.Status.SUCCESS);
        }
        assertTrue(listener.drain(Duration.ofSeconds(10)));
        assertEquals(List.of("j1", "j2"), listener.calls);
        assertEquals(SyndicationLedger.SKIPPED_LIMIT,
                ledger.outcome("j3", SyndicationListener.PROMPT_VERSION));
    }

    /**
     * A failed call is retried once; a second failure is recorded as failed.
     *
     * @throws InterruptedException if interrupted while draining
     */
    @Test(timeout = 20000)
    public void failedCallIsRetriedOnce() throws InterruptedException {
        SyndicationLedger ledger = new SyndicationLedger(null);
        ScriptedListener listener = new ScriptedListener(
                new SyndicationListener.Target("T01", List.of("digest"), true, 100), ledger);
        listener.script.add(new SyndicationListener.Result("failed", "down"));
        listener.script.add(new SyndicationListener.Result("nothing", null));
        listener.script.add(new SyndicationListener.Result("failed", "down"));
        listener.script.add(new SyndicationListener.Result("failed", "still down"));

        complete(listener, "w1", "j1", JobCompletionEvent.Status.FAILED);
        assertTrue(listener.drain(Duration.ofSeconds(10)));
        complete(listener, "w1", "j2", JobCompletionEvent.Status.SUCCESS);
        assertTrue(listener.drain(Duration.ofSeconds(10)));

        assertEquals(List.of("j1", "j1", "j2", "j2"), listener.calls);
        assertEquals("nothing", ledger.outcome("j1", SyndicationListener.PROMPT_VERSION));
        assertEquals("failed", ledger.outcome("j2", SyndicationListener.PROMPT_VERSION));
    }

    /**
     * A full queue drops its oldest job and records it as dropped, so its
     * claim never stays pending; a dropped job does not count against the
     * daily limit, and the jobs still queued are summarised.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test(timeout = 20000)
    public void droppedJobsAreRecorded() throws InterruptedException {
        SyndicationLedger ledger = new SyndicationLedger(null);
        ScriptedListener listener = new ScriptedListener(
                new SyndicationListener.Target("T01", List.of("digest"), true, 1000), ledger);
        listener.gate = new CountDownLatch(1);
        complete(listener, "w1", "running", JobCompletionEvent.Status.SUCCESS);
        for (int i = 0; i < 200 && listener.calls.isEmpty(); i++) Thread.sleep(10);
        assertEquals(List.of("running"), listener.calls);

        for (int i = 0; i <= SyndicationListener.QUEUE_CAPACITY; i++) {
            complete(listener, "w1", "queued-" + i, JobCompletionEvent.Status.SUCCESS);
        }
        assertEquals(SyndicationLedger.DROPPED, ledger.outcome("queued-0", SyndicationListener.PROMPT_VERSION));
        assertEquals(SyndicationListener.QUEUE_CAPACITY + 1, ledger.countToday("T01"));

        listener.gate.countDown();
        assertTrue(listener.drain(Duration.ofSeconds(10)));
        assertEquals("stored", ledger.outcome("queued-1", SyndicationListener.PROMPT_VERSION));
        assertEquals("stored", ledger.outcome("queued-" + SyndicationListener.QUEUE_CAPACITY,
                SyndicationListener.PROMPT_VERSION));
        assertEquals(SyndicationLedger.DROPPED, ledger.outcome("queued-0", SyndicationListener.PROMPT_VERSION));
    }

    /**
     * Closing the listener stops its worker: a waiting job is recorded as
     * dropped and the call in progress is interrupted and recorded as failed,
     * so no claim is left pending when the owner closes the ledger.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test(timeout = 20000)
    public void closeStopsWorkerAndRecordsEveryClaim() throws InterruptedException {
        SyndicationLedger ledger = new SyndicationLedger(null);
        ScriptedListener listener = new ScriptedListener(
                new SyndicationListener.Target("T01", List.of("digest"), true, 100), ledger);
        listener.gate = new CountDownLatch(1);
        complete(listener, "w1", "running", JobCompletionEvent.Status.SUCCESS);
        for (int i = 0; i < 200 && listener.calls.isEmpty(); i++) Thread.sleep(10);
        complete(listener, "w1", "waiting", JobCompletionEvent.Status.SUCCESS);

        listener.close();

        assertEquals(SyndicationLedger.DROPPED, ledger.outcome("waiting", SyndicationListener.PROMPT_VERSION));
        assertEquals("failed", ledger.outcome("running", SyndicationListener.PROMPT_VERSION));
        assertTrue(listener.drain(Duration.ofSeconds(1)));
    }

    /**
     * A job completed after the listener is closed is recorded as dropped
     * rather than parked in the stopped worker's queue, and is never called.
     *
     * @throws InterruptedException if interrupted while draining
     */
    @Test(timeout = 20000)
    public void completionAfterCloseIsRecordedAsDropped() throws InterruptedException {
        SyndicationLedger ledger = new SyndicationLedger(null);
        ScriptedListener listener = new ScriptedListener(
                new SyndicationListener.Target("T01", List.of("digest"), true, 100), ledger);
        listener.close();

        complete(listener, "w1", "late", JobCompletionEvent.Status.SUCCESS);

        assertEquals(SyndicationLedger.DROPPED, ledger.outcome("late", SyndicationListener.PROMPT_VERSION));
        assertTrue(listener.drain(Duration.ofSeconds(1)));
        assertTrue(listener.calls.isEmpty());
    }

    /**
     * A job dropped by a full queue is recorded with the queue-full reason,
     * and jobs dropped by closing the listener, whether waiting at close or
     * completed after it, with the closed reason.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test(timeout = 20000)
    public void dropReasonNamesTheCause() throws InterruptedException {
        SyndicationLedger ledger = new SyndicationLedger(null);
        assertDropReasons(ledger);
    }

    /**
     * The drop reasons are written to the database-backed ledger as well as
     * to the in-memory one.
     *
     * @throws Exception if the temporary database cannot be created
     */
    @Test(timeout = 30000)
    public void dropReasonIsPersisted() throws Exception {
        Path dir = Files.createTempDirectory("syndication-ledger");
        SyndicationLedger ledger = new SyndicationLedger(
                dir.resolve(SyndicationLedger.DATABASE_NAME).toString());
        try {
            assertTrue(ledger.initialize());
            assertDropReasons(ledger);
            assertEquals(null, ledger.reason("unknown", SyndicationListener.PROMPT_VERSION));
        } finally {
            ledger.close();
        }
    }

    /**
     * Overfills a busy listener's queue, closes it with a job waiting, completes
     * one more job, and checks the outcome and reason of each dropped job.
     *
     * @param ledger the ledger the listener records into
     * @throws InterruptedException if interrupted while waiting
     */
    private void assertDropReasons(SyndicationLedger ledger) throws InterruptedException {
        ScriptedListener listener = new ScriptedListener(
                new SyndicationListener.Target("T01", List.of("digest"), true, 1000), ledger);
        listener.gate = new CountDownLatch(1);
        complete(listener, "w1", "running", JobCompletionEvent.Status.SUCCESS);
        for (int i = 0; i < 200 && listener.calls.isEmpty(); i++) Thread.sleep(10);
        assertEquals(List.of("running"), listener.calls);
        for (int i = 0; i <= SyndicationListener.QUEUE_CAPACITY; i++) {
            complete(listener, "w1", "queued-" + i, JobCompletionEvent.Status.SUCCESS);
        }

        listener.close();
        complete(listener, "w1", "late", JobCompletionEvent.Status.SUCCESS);

        String version = SyndicationListener.PROMPT_VERSION;
        assertEquals(SyndicationLedger.DROPPED, ledger.outcome("queued-0", version));
        assertEquals(SyndicationListener.DROPPED_QUEUE_FULL, ledger.reason("queued-0", version));
        assertEquals(SyndicationLedger.DROPPED, ledger.outcome("queued-1", version));
        assertEquals(SyndicationListener.DROPPED_CLOSED, ledger.reason("queued-1", version));
        assertEquals(SyndicationListener.DROPPED_CLOSED,
                ledger.reason("queued-" + SyndicationListener.QUEUE_CAPACITY, version));
        assertEquals(SyndicationLedger.DROPPED, ledger.outcome("late", version));
        assertEquals(SyndicationListener.DROPPED_CLOSED, ledger.reason("late", version));
        assertEquals("failed", ledger.outcome("running", version));
        assertEquals("interrupted", ledger.reason("running", version));
    }

    /** The outcome is read from a plain or event-stream tool result. */
    @Test(timeout = 10000)
    public void outcomeIsParsedFromToolResults() {
        String structured = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"structuredContent\":"
                + "{\"ok\":true,\"outcome\":\"stored\"}}}";
        String escaped = "event: message\ndata: {\"result\":{\"content\":[{\"type\":\"text\","
                + "\"text\":\"{\\\"ok\\\": true, \\\"outcome\\\": \\\"nothing\\\"}\"}]}}\n";
        assertEquals("stored", SyndicationListener.Result.fromResponse(structured).outcome());
        assertEquals("nothing", SyndicationListener.Result.fromResponse(escaped).outcome());
        assertEquals("failed", SyndicationListener.Result.fromResponse("{}").outcome());
    }

    /**
     * The synthesis cost is read from a plain or escaped tool result; an
     * explicit {@code null} or a missing field is unknown, never zero.
     */
    @Test(timeout = 10000)
    public void costIsParsedFromToolResults() {
        String structured = "{\"result\":{\"structuredContent\":"
                + "{\"ok\":true,\"outcome\":\"stored\",\"cost_usd\":0.0042}}}";
        String escaped = "data: {\"result\":{\"content\":[{\"type\":\"text\",\"text\":"
                + "\"{\\\"outcome\\\": \\\"nothing\\\", \\\"cost_usd\\\": 1.5e-05}\"}]}}\n";
        String unknown = "{\"result\":{\"structuredContent\":{\"outcome\":\"stored\",\"cost_usd\":null}}}";
        String none = "{\"result\":{\"structuredContent\":{\"outcome\":\"stored\"}}}";
        assertEquals(0.0042, SyndicationListener.Result.fromResponse(structured).costUsd(), 0.0);
        assertEquals(1.5e-05, SyndicationListener.Result.fromResponse(escaped).costUsd(), 0.0);
        assertNull(SyndicationListener.Result.fromResponse(unknown).costUsd());
        assertNull(SyndicationListener.Result.fromResponse(none).costUsd());
    }

    /**
     * The cost recorded for a retried call is the sum of both attempts, and
     * unknown when either attempt's cost is unknown.
     *
     * @throws InterruptedException if interrupted while draining
     */
    @Test(timeout = 20000)
    public void retriedCallRecordsTheCostOfBothAttempts() throws InterruptedException {
        SyndicationLedger ledger = new SyndicationLedger(null);
        ScriptedListener listener = new ScriptedListener(
                new SyndicationListener.Target("T01", List.of("digest"), true, 100), ledger);
        listener.script.add(new SyndicationListener.Result("failed", "store down", 0.25));
        listener.script.add(new SyndicationListener.Result("stored", null, 0.5));
        listener.script.add(new SyndicationListener.Result("failed", "timeout"));
        listener.script.add(new SyndicationListener.Result("stored", null, 0.5));

        Instant before = Instant.now();
        complete(listener, "w1", "j1", JobCompletionEvent.Status.SUCCESS);
        assertTrue(listener.drain(Duration.ofSeconds(10)));
        SyndicationWindow first = ledger.window(before, Instant.now().plusSeconds(1), null);
        assertEquals(0.75, first.total().costUsd(), 1e-12);
        assertEquals("full", first.total().costCoverage());

        complete(listener, "w1", "j2", JobCompletionEvent.Status.SUCCESS);
        assertTrue(listener.drain(Duration.ofSeconds(10)));
        SyndicationWindow both = ledger.window(before, Instant.now().plusSeconds(1), null);
        assertEquals(0.75, both.total().costUsd(), 1e-12);
        assertEquals("partial:1/2", both.total().costCoverage());
    }
}
