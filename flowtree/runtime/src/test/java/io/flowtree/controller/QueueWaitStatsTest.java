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

package io.flowtree.controller;

import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link QueueWaitStats} as computed by {@link WindowStatsAggregator}
 * from persisted submission and start times: which jobs a window counts at
 * each boundary, how their waits are measured, still-waiting and lost jobs,
 * jobs cancelled before starting, unknown waits, the nearest-rank percentiles,
 * and the exact summing of in-window wait across adjacent windows.
 */
public class QueueWaitStatsTest extends TestSuiteBase {

    /** Window start. */
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    /** Window end, six hours after {@link #T0}. */
    private static final Instant TO = T0.plus(hours(6));

    /** The reference "now", two hours after the window end. */
    private static final Instant NOW = TO.plus(hours(2));

    /** Wait past which a still-waiting job counts as lost. */
    private static final Duration LOST = hours(3);

    /** Returns a duration of {@code n} hours. */
    private static Duration hours(long n) {
        return Duration.ofHours(n);
    }

    /** Creates and initialises a JobStatsStore backed by a fresh temp HSQLDB. */
    private static JobStatsStore newStore() throws Exception {
        File dir = Files.createTempDirectory("queue-wait-test").toFile();
        dir.deleteOnExit();
        JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        return store;
    }

    /** Records a submission of {@code jobId} on {@code ws} at {@code at}. */
    private static void submit(JobStatsStore store, String jobId, String ws, Instant at) {
        store.recordJobSubmitted(jobId, ws, jobId, "sub", null, at, null, null);
    }

    /** Records the completion of {@code jobId} with {@code status} at {@code at}. */
    private static void complete(JobStatsStore store, String jobId, JobCompletionEvent.Status status, Instant at) {
        store.recordJobCompleted(jobId, "ws-1", status.name(), at, jobId,
                0L, 0L, 0.0, 0, "sess-" + jobId, 0, "success", false, 0, null, null, null, null);
    }

    /**
     * Seeds one job for every boundary case of the window {@code [T0, TO)}, all
     * on {@code ws-1} except {@code z}:
     * <ul>
     *   <li>{@code a}: submitted 2h before the window, started 1h into it: wait 3h, 1h in the window</li>
     *   <li>{@code b}: wholly inside: wait 10m</li>
     *   <li>{@code c}: wait ended before the window: not counted</li>
     *   <li>{@code d}: started exactly at the window start; its wait does not overlap: not counted</li>
     *   <li>{@code e}: never started: still waiting, measured to the window end: 1h</li>
     *   <li>{@code f}: never started: still waiting 5h, past the lost threshold</li>
     *   <li>{@code g}: cancelled before starting, inside the window: 1h in the window</li>
     *   <li>{@code h}: submitted exactly at the window end: not counted</li>
     *   <li>{@code i}: started after the window end: still waiting at the window end, 2h</li>
     *   <li>{@code j}: started in the window with no recorded submission: unknown wait</li>
     *   <li>{@code k}: finished with no recorded start: unknown wait</li>
     *   <li>{@code m}: submitted before the window and still waiting: 7h, all 6h of the window, lost</li>
     *   <li>{@code z}: on {@code ws-2}, still waiting</li>
     * </ul>
     */
    private static void seedFixture(JobStatsStore store) {
        submit(store, "a", "ws-1", T0.minus(hours(2)));
        store.recordJobStarted("a", "ws-1", "a", T0.plus(hours(1)));
        submit(store, "b", "ws-1", T0.plus(hours(1)));
        store.recordJobStarted("b", "ws-1", "b", T0.plus(hours(1)).plus(Duration.ofMinutes(10)));
        submit(store, "c", "ws-1", T0.minus(hours(3)));
        store.recordJobStarted("c", "ws-1", "c", T0.minus(hours(1)));
        submit(store, "d", "ws-1", T0.minus(hours(1)));
        store.recordJobStarted("d", "ws-1", "d", T0);
        submit(store, "e", "ws-1", T0.plus(hours(5)));
        submit(store, "f", "ws-1", T0.plus(hours(1)));
        submit(store, "g", "ws-1", T0.plus(hours(2)));
        complete(store, "g", JobCompletionEvent.Status.CANCELLED, T0.plus(hours(3)));
        submit(store, "h", "ws-1", TO);
        submit(store, "i", "ws-1", T0.plus(hours(4)));
        store.recordJobStarted("i", "ws-1", "i", TO.plus(hours(1)));
        store.recordJobStarted("j", "ws-1", "j", T0.plus(hours(2)));
        submit(store, "k", "ws-1", T0.plus(hours(1)));
        complete(store, "k", JobCompletionEvent.Status.SUCCESS, T0.plus(hours(2)));
        submit(store, "m", "ws-1", T0.minus(hours(1)));
        submit(store, "z", "ws-2", T0.plus(hours(3)));
    }

    /** Returns the queue-wait tally of {@code [from, to)} for {@code ws}, or every workstream. */
    private static QueueWaitStats queueWait(JobStatsStore store, Instant from, Instant to, String ws) {
        WindowQuery query = new WindowQuery(from, to, ws, Duration.ofMinutes(15));
        return store.getWindowStats(query, NOW, LOST).queueWait;
    }

    /** Every boundary case is counted, measured and classified as documented. */
    @Test(timeout = 60000)
    public void countsAndMeasuresEveryBoundaryCase() throws Exception {
        JobStatsStore store = newStore();
        try {
            seedFixture(store);
            QueueWaitStats w = queueWait(store, T0, TO, "ws-1");
            assertTrue(w.isAvailable());
            assertEquals("a, b, e, f, i, m", 6, w.count());
            assertEquals("a, b", 2, w.started());
            assertEquals("e, f, i, m", 4, w.stillWaiting());
            assertEquals("f, m", 2, w.lost());
            assertEquals("g", 1, w.cancelledBeforeStart());
            assertEquals("j, k", 2, w.unknown());
            assertEquals("partial:6/8", w.coverage());

            // Sorted waits: 10m, 1h, 2h, 3h, 5h, 7h; nearest ranks 3 and 6.
            assertEquals(Long.valueOf(hours(2).toMillis()), w.medianMs());
            assertEquals(Long.valueOf(hours(7).toMillis()), w.p90Ms());
            assertEquals(Long.valueOf(hours(7).toMillis()), w.maxMs());
            // a 1h + b 10m + e 1h + f 5h + i 2h + m 6h + g 1h.
            assertEquals(hours(16).plus(Duration.ofMinutes(10)).toMillis(), w.inWindowMs());

            List<QueueWaitStats.Waiting> longest = w.longestWaiting();
            assertEquals(List.of("m", "f", "i", "e"), longest.stream().map(QueueWaitStats.Waiting::jobId).toList());
            assertEquals(hours(7).toMillis(), longest.get(0).waitMs());
            assertTrue(longest.get(0).lost());
            assertFalse(longest.get(2).lost());
        } finally {
            store.close();
        }
    }

    /**
     * In-window wait sums exactly across adjacent windows, and a job cancelled
     * exactly at a window end is still waiting in that window, not cancelled.
     */
    @Test(timeout = 60000)
    public void inWindowWaitSumsAcrossAdjacentWindows() throws Exception {
        JobStatsStore store = newStore();
        try {
            seedFixture(store);
            Instant mid = T0.plus(hours(3));
            QueueWaitStats whole = queueWait(store, T0, TO, null);
            QueueWaitStats first = queueWait(store, T0, mid, null);
            QueueWaitStats second = queueWait(store, mid, TO, null);
            assertEquals(whole.inWindowMs(), first.inWindowMs() + second.inWindowMs());
            assertEquals("g is cancelled at the first window's end", 0, first.cancelledBeforeStart());
            assertTrue(first.longestWaiting().stream().anyMatch(x -> "g".equals(x.jobId())));
            assertEquals("z is on the other workstream", 5, whole.stillWaiting());
        } finally {
            store.close();
        }
    }

    /**
     * A job starting exactly at a window boundary is counted in the window that
     * ends there and not in the one that starts there, whether its submission
     * is recorded (a still-waiting wait up to the end) or not (an unknown wait).
     */
    @Test(timeout = 60000)
    public void startAtBoundaryCountsInEndingWindowWithOrWithoutSubmission() throws Exception {
        JobStatsStore store = newStore();
        try {
            submit(store, "known", "ws-1", T0.minus(hours(1)));
            store.recordJobStarted("known", "ws-1", "known", T0);
            store.recordJobStarted("nosub", "ws-1", "nosub", T0);
            QueueWaitStats before = queueWait(store, T0.minus(hours(2)), T0, "ws-1");
            QueueWaitStats after = queueWait(store, T0, TO, "ws-1");

            assertEquals("known is still waiting at the end", 1, before.stillWaiting());
            assertEquals(Long.valueOf(hours(1).toMillis()), before.maxMs());
            assertEquals("nosub ends its wait at the end", 1, before.unknown());
            assertEquals("partial:1/2", before.coverage());

            assertEquals(0, after.count());
            assertEquals(0, after.unknown());
            assertEquals("full", after.coverage());
        } finally {
            store.close();
        }
    }

    /**
     * A job finishing after the window end with no recorded start is an unknown
     * wait in every window from its submission to its finish, and in none
     * after its finish; a job cancelled the same way is still waiting instead.
     */
    @Test(timeout = 60000)
    public void unstartedFinishAfterWindowEndIsUnknownInEveryOverlappedWindow() throws Exception {
        JobStatsStore store = newStore();
        try {
            submit(store, "done", "ws-1", T0.plus(hours(1)));
            complete(store, "done", JobCompletionEvent.Status.SUCCESS, TO.plus(hours(1)));
            submit(store, "atEnd", "ws-1", T0.plus(hours(2)));
            complete(store, "atEnd", JobCompletionEvent.Status.FAILED, TO);
            submit(store, "dropped", "ws-1", T0.plus(hours(3)));
            complete(store, "dropped", JobCompletionEvent.Status.CANCELLED, TO.plus(hours(1)));

            QueueWaitStats first = queueWait(store, T0, TO, "ws-1");
            assertEquals("done, atEnd", 2, first.unknown());
            assertEquals("dropped is still waiting at the end", 1, first.stillWaiting());
            assertEquals(0, first.cancelledBeforeStart());
            assertEquals(Long.valueOf(hours(3).toMillis()), first.maxMs());
            assertEquals("partial:1/3", first.coverage());

            QueueWaitStats second = queueWait(store, TO, TO.plus(hours(2)), "ws-1");
            assertEquals("done only; atEnd finished at the window start", 1, second.unknown());
            assertEquals(1, second.cancelledBeforeStart());
            assertEquals(0, second.count());

            QueueWaitStats third = queueWait(store, TO.plus(hours(2)), TO.plus(hours(4)), "ws-1");
            assertEquals(0, third.unknown());
            assertEquals(0, third.cancelledBeforeStart());
        } finally {
            store.close();
        }
    }

    /** A window ending in the future measures open waits up to now, not to the window end. */
    @Test(timeout = 60000)
    public void openWaitInFutureWindowIsMeasuredToNow() throws Exception {
        JobStatsStore store = newStore();
        try {
            submit(store, "late", "ws-1", NOW.minus(hours(1)));
            QueueWaitStats w = queueWait(store, NOW.minus(hours(3)), NOW.plus(hours(3)), "ws-1");
            assertEquals(1, w.stillWaiting());
            assertEquals(Long.valueOf(hours(1).toMillis()), w.maxMs());
            assertEquals(hours(1).toMillis(), w.inWindowMs());
        } finally {
            store.close();
        }
    }

    /** With no waits the distribution is unknown (null), not zero, and coverage is full. */
    @Test(timeout = 60000)
    public void emptyWindowReportsNoDistribution() throws Exception {
        JobStatsStore store = newStore();
        try {
            QueueWaitStats w = queueWait(store, T0, TO, null);
            assertEquals(0, w.count());
            assertNull(w.medianMs());
            assertNull(w.maxMs());
            assertEquals("full", w.coverage());
            assertTrue(w.toJson(), w.toJson().contains("\"medianMs\":null"));
        } finally {
            store.close();
        }
    }

    /** An unreadable table and a closed store are reported unavailable, never as zero waits. */
    @Test(timeout = 30000)
    public void unreadableWaitIsUnknown() {
        QueueWaitStats w = new QueueWaitStats(T0, TO, NOW, LOST);
        w.markUnavailable();
        String json = w.toJson();
        assertTrue(json, json.startsWith("{\"available\":false,\"coverage\":\"unknown\",\"count\":null,"));
        assertTrue(json, json.contains("\"inWindowMs\":null"));
        String closed = new WindowStats().toJson();
        assertTrue(closed, closed.contains("\"queueWait\":{\"available\":false,\"coverage\":\"unknown\"}"));
    }
}
