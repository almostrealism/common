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

import io.flowtree.jobs.BranchRefusal;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.jobs.ValidationRefusal;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Covers what {@link JobStatsStore} keeps of a failed job's work through
 * {@link JobOutcomeRecords}: the rescue location and validation refusal on the
 * job record, a rescue patch the controller serves itself, the workstream's
 * rescued jobs, and the refusal that stands on its branch until a job succeeds.
 */
public class JobOutcomeRecordsTest extends TestSuiteBase {

    /** A refusal of one test file by the test-hiding audit. */
    private static final ValidationRefusal REFUSAL = new ValidationRefusal(
            "test-hiding audit (detect-test-hiding.sh)", List.of("src/test/java/FooTest.java"),
            "- **src/test/java/FooTest.java**: tolerance weakened");

    /** The store under test. */
    private JobStatsStore store;

    /**
     * Opens a store on a fresh temporary database.
     *
     * @throws Exception if the directory cannot be created
     */
    @Before
    public void setUp() throws Exception {
        File dir = Files.createTempDirectory("outcome-records").toFile();
        dir.deleteOnExit();
        store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
    }

    /** Closes the store. */
    @After
    public void tearDown() {
        store.close();
    }

    /**
     * Records a terminal event for {@code jobId} completed at {@code at}.
     *
     * @param event the event
     * @param at    when it completed
     */
    private void complete(JobCompletionEvent event, Instant at) {
        event.setTimestamp(at);
        store.recordJobCompleted("ws-1", event);
    }

    /** The rescue ref and the refusal survive a reload of the job record. */
    @Test(timeout = 30000)
    public void rescueRefAndRefusalArePersistedInTheJobRecord() {
        complete(JobCompletionEvent.failed("job-1", "fix it", "refused", null)
                .withRescue("rescue/job-1", null).withValidationRefusal(REFUSAL),
                Instant.parse("2026-12-22T10:00:00Z"));

        JobCompletionEvent reloaded = store.getJob("job-1");
        assertEquals("rescue/job-1", reloaded.getRescueRef());
        assertEquals(REFUSAL, reloaded.getValidationRefusal());
    }

    /**
     * A patch delivered on the completion event is kept and served by the
     * controller, and the record's rescue ref names the controller's copy.
     */
    @Test(timeout = 30000)
    public void deliveredPatchIsKeptAndNamedByTheRescueRef() {
        byte[] patch = "diff --git a/x b/x\n+work\n".getBytes(StandardCharsets.UTF_8);
        complete(JobCompletionEvent.failed("job-2", "fix it", "push failed", null)
                .withRescue("/agent/host/flowtree-rescue/job-2.patch", null)
                .withRescuePatch(Base64.getEncoder().encodeToString(patch)),
                Instant.parse("2026-12-22T10:00:00Z"));

        assertArrayEquals(patch, store.getRescuePatch("job-2"));
        assertEquals(JobCompletionEvent.rescuePatchPath("job-2"), store.getJob("job-2").getRescueRef());
        assertNull(store.getRescuePatch("job-unknown"));
    }

    /**
     * A refusal stands on the branch, and a later refusal replaces it, until a
     * job succeeds there; a success before the refusal does not clear it.
     */
    @Test(timeout = 30000)
    public void refusalStandsUntilALaterSuccess() {
        assertNull(store.getStandingRefusal("ws-1"));
        complete(JobCompletionEvent.success("job-0", "earlier"), Instant.parse("2026-12-22T09:00:00Z"));
        complete(JobCompletionEvent.failed("job-1", "fix it", "refused", null)
                .withValidationRefusal(REFUSAL), Instant.parse("2026-12-22T10:00:00Z"));

        BranchRefusal standing = store.getStandingRefusal("ws-1");
        assertEquals("job-1", standing.jobId());
        assertEquals(REFUSAL, standing.refusal());
        assertNull("another workstream has no refusal", store.getStandingRefusal("ws-2"));

        complete(JobCompletionEvent.failed("job-2", "unrelated failure", "crashed", null),
                Instant.parse("2026-12-22T11:00:00Z"));
        assertTrue("a failure for another reason does not clear it",
                "job-1".equals(store.getStandingRefusal("ws-1").jobId()));

        complete(JobCompletionEvent.success("job-3", "fixed"), Instant.parse("2026-12-22T12:00:00Z"));
        assertNull(store.getStandingRefusal("ws-1"));
    }

    /** Rescued jobs are listed newest first, each saying whether a job succeeded after it. */
    @Test(timeout = 30000)
    public void rescuesAreListedWithWhetherALaterJobSucceeded() {
        complete(JobCompletionEvent.failed("job-1", "a", "failed", null).withRescue("rescue/job-1", null),
                Instant.parse("2026-12-22T10:00:00Z"));
        complete(JobCompletionEvent.success("job-2", "b"), Instant.parse("2026-12-22T11:00:00Z"));
        complete(JobCompletionEvent.failed("job-3", "c", "refused", null).withRescue("rescue/job-3", null)
                .withValidationRefusal(REFUSAL), Instant.parse("2026-12-22T12:00:00Z"));

        List<RescuedJob> rescues = store.getRescues("ws-1");
        assertEquals(2, rescues.size());
        assertEquals("job-3", rescues.get(0).jobId());
        assertFalse(rescues.get(0).laterSuccess());
        assertEquals(REFUSAL, rescues.get(0).refusal());
        assertEquals("job-1", rescues.get(1).jobId());
        assertTrue(rescues.get(1).laterSuccess());
        assertTrue(rescues.get(0).toJson().contains("\"rescueRef\":\"rescue/job-3\""));
    }
}
