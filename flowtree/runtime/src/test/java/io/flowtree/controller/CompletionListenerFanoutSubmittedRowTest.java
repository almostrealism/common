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

import io.flowtree.Server;
import io.flowtree.api.PendingJobRecovery;
import io.flowtree.job.JobFactory;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;

/**
 * Asserts that a wake-up job dispatched by {@link CompletionListenerFanout},
 * which does not pass through the submit endpoint, records the
 * controller-owned {@code SUBMITTED} row every dispatched job has, so the job
 * store (and every reader of the work in flight on a branch) sees it before a
 * worker starts it, together with the factory a restarted controller needs to
 * dispatch it again.
 */
public class CompletionListenerFanoutSubmittedRowTest extends TestSuiteBase {

    /** The listener woken by the source's completion. */
    private static final String LISTENER_ID = "ws-row-listener";
    /** The source whose completion wakes the listener. */
    private static final String SOURCE_ID = "ws-row-source";

    /**
     * The wake-up's {@code SUBMITTED} row names the dispatched job and the
     * listener workstream, and a recovery store opened after a restart hands
     * that job back.
     *
     * @throws IOException if the store directory or the server cannot be created
     */
    @Test(timeout = 10000)
    public void wakeUpRecordsTheSubmittedRow() throws IOException {
        Workstream listener = new Workstream(LISTENER_ID, "C_ROW_LISTENER", "#row-listener");
        listener.setDefaultBranch("orchestration/row");
        Workstream source = new Workstream(SOURCE_ID, "C_ROW_SOURCE", "#row-source");
        source.setDefaultBranch("feature/row");
        source.setCompletionListeners(List.of(LISTENER_ID));
        Map<String, Workstream> workstreams = new HashMap<>();
        workstreams.put(LISTENER_ID, listener);
        workstreams.put(SOURCE_ID, source);

        File dir = Files.createTempDirectory("wake-up-row").toFile();
        JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        String recoveryPath = new File(dir, PendingJobRecovery.DATABASE_NAME).getAbsolutePath();
        PendingJobRecovery recovery = new PendingJobRecovery(recoveryPath);
        recovery.initialize();
        store.setRecovery(recovery);
        PendingJobRecovery restarted = new PendingJobRecovery(recoveryPath);
        try {
            RecordingServer server = new RecordingServer();
            CompletionListenerFanout fanout = new CompletionListenerFanout(() -> true, () -> workstreams,
                    server, store, wsId -> "http://test/api/workstreams/" + wsId,
                    null, null, null, id -> null, null, null, new AtomicLong(0L)::get);

            fanout.fanout(SOURCE_ID, JobCompletionEvent.success("j-row-source", "child finished"));

            assertEquals("fanout submits exactly one wake-up", 1, server.added.size());
            List<PendingJob> pending = store.getPendingJobs(LISTENER_ID);
            assertEquals(1, pending.size());
            assertEquals(server.added.get(0).getTaskId(), pending.get(0).jobId());

            recovery.close();
            restarted.initialize();
            List<JobFactory> recovered = new ArrayList<>();
            restarted.recover(List.of(pending.get(0).jobId()), recovered::add);
            assertEquals(List.of(pending.get(0).jobId()),
                    recovered.stream().map(JobFactory::getTaskId).toList());
        } finally {
            recovery.close();
            restarted.close();
            store.close();
        }
    }

    /** A {@link Server} that records every {@link Server#addTask(JobFactory)} without binding a socket. */
    private static class RecordingServer extends Server {

        /** All factories submitted via {@link #addTask}. */
        final List<JobFactory> added = new ArrayList<>();

        /** Constructs the server with port 0, so it binds no listening socket. */
        RecordingServer() throws IOException {
            super(ephemeralProperties());
        }

        @Override
        public boolean addTask(JobFactory task) {
            added.add(task);
            return true;
        }

        /** Returns server properties with port 0. */
        private static Properties ephemeralProperties() {
            Properties p = new Properties();
            p.setProperty("server.port", "0");
            return p;
        }
    }
}
