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

import io.flowtree.controller.JobKind;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.WindowQuery;
import io.flowtree.controller.WindowStats;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;

/**
 * Verifies {@link StatsQueryHandler#recordTriggerReason}, the path by which the
 * controller stamps the trigger reason of a job it dispatched on its own behalf
 * (such as the re-run of a blocked job, see {@link BlockedJobRerun}).
 *
 * <p>The reason is observed through the per-kind window breakdown: a job that
 * reports a review phase is {@link JobKind#CODING} under the default
 * {@code manual} trigger, which is authoritative, but {@link JobKind#CI_REVIEW}
 * under an automated trigger such as {@code blocked_rerun}, so the kind tells
 * whether the reason reached the job's row.</p>
 */
public class StatsQueryHandlerTriggerReasonTest extends TestSuiteBase {

    /** The window start, a fixed instant for deterministic seeding. */
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    /** The window end and reference "now", six hours after {@link #T0}. */
    private static final Instant NOW = T0.plus(Duration.ofHours(6));

    /** Creates and initialises a store backed by a fresh temp HSQLDB. */
    private JobStatsStore newStore() throws Exception {
        File dir = Files.createTempDirectory("trigger-reason-handler").toFile();
        dir.deleteOnExit();
        JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        return store;
    }

    /**
     * Seeds a job that was submitted, optionally stamped with a trigger reason
     * through the handler, then started, reported a review phase and succeeded.
     *
     * @param store   the store to seed
     * @param handler the handler under test
     * @param jobId   the job identifier
     * @param reason  the trigger reason to record, or {@code null} to record none
     */
    private static void seedReviewJob(JobStatsStore store, StatsQueryHandler handler,
                                      String jobId, String reason) {
        store.recordJobSubmitted(jobId, "ws-1", jobId, "controller", null, T0.plus(Duration.ofHours(1)), null, null);
        if (reason != null) handler.recordTriggerReason(jobId, reason);
        store.recordJobStarted(jobId, "ws-1", jobId, "node-a", T0.plus(Duration.ofHours(2)));
        store.recordPhase(jobId, "review");
        store.recordJobCompleted(jobId, "ws-1", JobCompletionEvent.Status.SUCCESS.name(),
                T0.plus(Duration.ofHours(3)), jobId, 0L, 0L, 0.0, 1, "sess-" + jobId, 0,
                "success", false, 0, null, null, null, null);
    }

    /**
     * A reason recorded after the job's row exists replaces the default
     * {@code manual} trigger, while a job with no recorded reason keeps it.
     */
    @Test(timeout = 30000)
    public void recordedReasonReachesTheJobRow() throws Exception {
        JobStatsStore store = newStore();
        try {
            StatsQueryHandler handler = new StatsQueryHandler(store);
            seedReviewJob(store, handler, "job-rerun", BlockedJobRerun.TRIGGER_REASON);
            seedReviewJob(store, handler, "job-manual", null);

            WindowStats stats = store.getWindowStats(
                    new WindowQuery(T0, NOW, null, Duration.ofMinutes(15)), NOW, Duration.ofHours(3));
            Assert.assertEquals("the re-run is classified by its phase, so its reason was recorded",
                    Long.valueOf(1L), stats.countByKind.get(JobKind.CI_REVIEW.name()));
            Assert.assertEquals("the job with no recorded reason keeps the manual trigger",
                    Long.valueOf(1L), stats.countByKind.get(JobKind.CODING.name()));
        } finally {
            store.close();
        }
    }

    /** With no store configured, recording a reason is a no-op rather than a failure. */
    @Test(timeout = 30000)
    public void recordWithoutStoreIsNoOp() {
        StatsQueryHandler handler = new StatsQueryHandler(null);
        handler.recordTriggerReason("job-1", BlockedJobRerun.TRIGGER_REASON);
        handler.recordTriggerReason(null, null);
        Assert.assertEquals("the store-less handler still answers its routes with zero",
                "{\"active\":0,\"pending\":0,\"total\":0}", body(handler));
    }

    /**
     * Reads the in-flight listing of a handler as a string.
     *
     * @param handler the handler to query
     * @return the response body
     */
    private static String body(StatsQueryHandler handler) {
        try {
            return new String(handler.handleInFlight().getData().readAllBytes(),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
