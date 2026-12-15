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
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Tests {@link JobHistory}: the per-workstream bound, that readers receive
 * copies, and that reading while another thread records never fails.
 */
public class JobHistoryTest extends TestSuiteBase {

    /** Events are returned oldest first, and the oldest job is dropped past the capacity. */
    @Test(timeout = 30000)
    public void keepsTheNewestJobsUpToItsCapacity() {
        JobHistory history = new JobHistory(3);
        for (int i = 1; i <= 5; i++) history.record("ws", JobCompletionEvent.started("job-" + i, "work"));

        List<String> ids = new ArrayList<>();
        history.events("ws").forEach(e -> ids.add(e.getJobId()));
        assertEquals(List.of("job-3", "job-4", "job-5"), ids);
        assertNull(history.workstreamOf("job-1"));
        assertEquals("ws", history.workstreamOf("job-5"));
        assertEquals("job-1", history.latest("job-1").getJobId());
    }

    /** A later event of a job replaces its earlier one rather than adding a second entry. */
    @Test(timeout = 30000)
    public void laterEventOfAJobReplacesTheEarlierOne() {
        JobHistory history = new JobHistory(10);
        history.record("ws", JobCompletionEvent.started("job-a", "work"));
        JobCompletionEvent done = JobCompletionEvent.success("job-a", "work");
        history.record("ws", done);

        assertEquals(1, history.events("ws").size());
        assertSame(done, history.events("ws").get(0));
        assertSame(done, history.latest("job-a"));
        assertEquals(JobCompletionEvent.Status.SUCCESS, history.eventsByJob("ws").get("job-a").getStatus());
    }

    /** Workstreams are bounded independently, and an unknown one reads as empty. */
    @Test(timeout = 30000)
    public void workstreamsAreKeptApart() {
        JobHistory history = new JobHistory(2);
        history.record("ws-1", JobCompletionEvent.started("job-1", "work"));
        history.record("ws-2", JobCompletionEvent.started("job-2", "work"));
        history.record("ws-2", JobCompletionEvent.started("job-3", "work"));
        history.record("ws-2", JobCompletionEvent.started("job-4", "work"));

        assertEquals(1, history.events("ws-1").size());
        assertEquals(2, history.events("ws-2").size());
        assertEquals("ws-1", history.workstreamOf("job-1"));
        assertTrue(history.events("ws-unknown").isEmpty());
        assertTrue(history.eventsByJob("ws-unknown").isEmpty());
        assertNull(history.latest("job-unknown"));
    }

    /** An event without a job ID is not recorded. */
    @Test(timeout = 30000)
    public void eventWithoutJobIdIsIgnored() {
        JobHistory history = new JobHistory(10);
        history.record("ws", JobCompletionEvent.started(null, "work"));

        assertTrue(history.events("ws").isEmpty());
    }

    /** What a reader receives does not change when a later event is recorded. */
    @Test(timeout = 30000)
    public void readersReceiveCopies() {
        JobHistory history = new JobHistory(10);
        history.record("ws", JobCompletionEvent.started("job-1", "work"));
        List<JobCompletionEvent> events = history.events("ws");
        Map<String, JobCompletionEvent> byJob = history.eventsByJob("ws");

        history.record("ws", JobCompletionEvent.started("job-2", "work"));

        assertEquals(1, events.size());
        assertEquals(1, byJob.size());
        assertEquals(2, history.events("ws").size());
    }

    /**
     * Reading a workstream's events while another thread keeps recording to
     * the same workstream never fails; an unsynchronized copy of the
     * underlying map throws {@code ConcurrentModificationException} here.
     *
     * @throws Exception if the writer or reader fails
     */
    @Test(timeout = 60000)
    public void readingWhileRecordingNeverFails() throws Exception {
        JobHistory history = new JobHistory(100);
        AtomicBoolean done = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> writer = pool.submit(() -> {
                for (int i = 0; i < 200_000; i++) {
                    history.record("ws", JobCompletionEvent.started("job-" + i, "work"));
                }
                done.set(true);
            });
            Future<Integer> reader = pool.submit(() -> {
                int reads = 0;
                while (!done.get()) {
                    assertTrue(history.events("ws").size() <= 100);
                    history.eventsByJob("ws");
                    history.workstreamOf("job-0");
                    reads++;
                }
                return reads;
            });
            writer.get(50, TimeUnit.SECONDS);
            assertTrue(reader.get(50, TimeUnit.SECONDS) > 0);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(100, history.events("ws").size());
    }
}
