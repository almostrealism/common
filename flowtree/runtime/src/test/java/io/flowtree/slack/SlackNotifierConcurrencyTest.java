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

package io.flowtree.slack;

import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Reports job events and changes the workstream registry of one
 * {@link SlackNotifier} from several threads at once, as the HTTP API (one
 * thread per request) and configuration reloads do, and checks that no job
 * thread, history entry or workstream is lost and that no reader fails.
 */
public class SlackNotifierConcurrencyTest extends TestSuiteBase {

    /** Number of threads reporting events at the same time. */
    private static final int THREADS = 8;

    /** Number of jobs each thread submits. */
    private static final int JOBS_PER_THREAD = 2000;

    /**
     * Submits jobs for several workstreams from parallel threads, completing
     * every other one, and checks that each job still open keeps its Slack
     * thread, each completed job has dropped it, and the history of each
     * workstream holds its most recent jobs.
     *
     * @throws Exception when a worker thread fails
     */
    @Test(timeout = 120000)
    public void parallelSubmissionsKeepEveryJobThread() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json -> { });
        for (int t = 0; t < THREADS; t++) {
            notifier.registerWorkstream(new Workstream("ws-" + t, "C" + t, "#ws-" + t));
        }

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                String workstreamId = "ws-" + t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int j = 0; j < JOBS_PER_THREAD; j++) {
                        String jobId = workstreamId + "-job-" + j;
                        notifier.onJobSubmitted(workstreamId, JobCompletionEvent.started(jobId, "task"));
                        if (j % 2 == 1) {
                            notifier.onJobCompleted(workstreamId, JobCompletionEvent.success(jobId, "task"));
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) future.get(100, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        for (int t = 0; t < THREADS; t++) {
            String workstreamId = "ws-" + t;
            for (int j = 0; j < JOBS_PER_THREAD; j++) {
                String jobId = workstreamId + "-job-" + j;
                if (j % 2 == 1) {
                    assertNull("Completed job kept its thread: " + jobId, notifier.getThreadTs(jobId));
                } else {
                    assertNotNull("Open job lost its thread: " + jobId, notifier.getThreadTs(jobId));
                }
                assertNotNull("Job missing from history: " + jobId, notifier.getJob(jobId));
            }
            String lastJob = workstreamId + "-job-" + (JOBS_PER_THREAD - 1);
            assertEquals(workstreamId, notifier.getWorkstreamIdForJob(lastJob));
        }
    }

    /**
     * Registers and removes workstreams on one thread while others copy and
     * search the registry, and checks that no reader fails and every
     * registration that was not removed is present at the end.
     *
     * @throws Exception when a worker thread fails
     */
    @Test(timeout = 120000)
    public void registryChangesDoNotDisturbReaders() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        int registrations = 20000;

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < registrations; i++) {
                    Workstream ws = new Workstream("reg-" + i, "C" + i, "#reg-" + i);
                    ws.setDefaultBranch("feature/" + i);
                    notifier.registerWorkstream(ws);
                    if (i % 3 == 0) notifier.removeWorkstream("reg-" + i);
                }
                return null;
            }));
            for (int t = 1; t < THREADS; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 400; i++) {
                        Map<String, Workstream> copy = new HashMap<>(notifier.getWorkstreams());
                        assertTrue(copy.size() <= registrations);
                        notifier.findWorkstreamsByBranch("feature/missing");
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) future.get(100, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        int expected = registrations - (registrations + 2) / 3;
        assertEquals(expected, notifier.getWorkstreams().size());
    }

    /**
     * The registry a caller receives is a snapshot: a workstream registered
     * after it was taken does not appear in it, so a caller iterating it
     * cannot be disturbed by a concurrent registration.
     */
    @Test(timeout = 10000)
    public void workstreamsAreReturnedAsSnapshot() {
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.registerWorkstream(new Workstream("first", "C1", "#first"));

        Map<String, Workstream> snapshot = notifier.getWorkstreams();
        notifier.registerWorkstream(new Workstream("second", "C2", "#second"));

        assertEquals(1, snapshot.size());
        assertFalse(snapshot.containsKey("second"));
        assertEquals(2, notifier.getWorkstreams().size());
    }

    /**
     * The concurrent registry cannot hold a null key, so a workstream with no
     * ID is ignored and lookups or removals by a null ID find nothing instead
     * of failing.
     */
    @Test(timeout = 10000)
    public void nullWorkstreamIdIsIgnored() {
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.registerWorkstream(new Workstream("kept", "C1", "#kept"));
        notifier.registerWorkstream(new Workstream(null, "C2", "#no-id"));

        assertEquals(1, notifier.getWorkstreams().size());
        assertNull(notifier.getWorkstream(null));
        assertNull(notifier.removeWorkstream(null));
        assertNotNull(notifier.getWorkstream("kept"));
        assertEquals(1, notifier.getWorkstreams().size());
    }

    /**
     * A job that completes on another thread while its submission message is
     * still being posted must not keep a Slack thread afterwards: the
     * completion found nothing to take, so a thread recorded after it would
     * never be removed.
     *
     * @throws Exception when the completing thread fails
     */
    @Test(timeout = 30000)
    public void completionDuringSubmissionPostLeavesNoThread() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.registerWorkstream(new Workstream("ws", "C1", "#ws"));
        AtomicBoolean completing = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        notifier.setMessageCallback(json -> {
            if (!completing.compareAndSet(false, true)) return;
            Thread completion = new Thread(() ->
                    notifier.onJobCompleted("ws", JobCompletionEvent.success("racing-job", "task")));
            completion.setUncaughtExceptionHandler((t, e) -> failure.set(e));
            completion.start();
            try {
                completion.join(10000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        notifier.onJobSubmitted("ws", JobCompletionEvent.started("racing-job", "task"));

        assertTrue("The completion ran during the submission post", completing.get());
        assertNull(failure.get());
        assertNull("Completed job kept its thread", notifier.getThreadTs("racing-job"));

        notifier.onJobSubmitted("ws", JobCompletionEvent.started("next-job", "task"));
        assertNotNull("A later job still records its thread", notifier.getThreadTs("next-job"));
    }

    /**
     * A completion of a job whose thread was never recorded (as after a
     * restart without a stats store) is still reported, and a completion
     * with no job ID does not fail.
     */
    @Test(timeout = 10000)
    public void completionWithoutRecordedThreadIsReported() {
        SlackNotifier notifier = new SlackNotifier(null);
        List<String> posted = new ArrayList<>();
        notifier.setMessageCallback(posted::add);
        notifier.registerWorkstream(new Workstream("ws", "C1", "#ws"));

        notifier.onJobCompleted("ws", JobCompletionEvent.success("unseen-job", "task"));
        notifier.onJobCompleted("ws", JobCompletionEvent.success(null, "task"));

        assertNull(notifier.getThreadTs("unseen-job"));
        assertFalse(posted.isEmpty());
    }

    /**
     * A second completion reported while the submission is still being posted
     * keeps the completion noted, so the thread recorded afterwards is still
     * forgotten rather than kept for a finished job.
     */
    @Test(timeout = 10000)
    public void repeatedCompletionDuringPostLeavesNoThread() {
        JobThreads threads = new JobThreads();
        threads.begin("job");
        assertNull(threads.take("job"));
        assertNull(threads.take("job"));
        assertFalse("A completed job must not record its thread", threads.record("job", "ts-1"));
        assertNull(threads.get("job"));
    }

    /**
     * A job resubmitted under an ID whose earlier thread is still recorded
     * starts a new announcement: a completion arriving during the new post is
     * noted rather than taking the old thread, so neither thread is kept for
     * the finished job.
     */
    @Test(timeout = 10000)
    public void resubmissionCompletedDuringPostLeavesNoThread() {
        JobThreads threads = new JobThreads();
        threads.begin("job");
        assertTrue(threads.record("job", "ts-old"));
        assertEquals("ts-old", threads.get("job"));

        threads.begin("job");
        assertNull("The new post is still in flight", threads.get("job"));
        assertNull("The old thread is not handed to the completion", threads.take("job"));
        assertFalse("A completed job must not record its thread", threads.record("job", "ts-new"));
        assertNull(threads.get("job"));
    }

    /**
     * A job resubmitted under an ID whose earlier thread is still recorded,
     * and not completed during the post, keeps the thread of the new
     * submission, which its completion then takes.
     */
    @Test(timeout = 10000)
    public void resubmissionRecordsNewThread() {
        JobThreads threads = new JobThreads();
        threads.begin("job");
        assertTrue(threads.record("job", "ts-old"));

        threads.begin("job");
        assertTrue(threads.record("job", "ts-new"));
        assertEquals("ts-new", threads.get("job"));
        assertEquals("ts-new", threads.take("job"));
        assertNull(threads.get("job"));
        assertNull(threads.take("job"));
    }
}
