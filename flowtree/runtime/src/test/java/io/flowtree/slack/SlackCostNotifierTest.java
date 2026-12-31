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

import fi.iki.elonen.NanoHTTPD;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.api.FlowTreeApiEndpoint;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.jobs.CodingAgentJobEvent;
import io.flowtree.jobs.DependentRepoPush;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Tests for {@link SlackNotifier} cost reporting, job completion formatting,
 * and Slack API message broadcasting behavior.
 *
 * <p>These tests verify:
 * <ul>
 *   <li>Cost breakdown blocks (per-model and per-runner) in completion messages</li>
 *   <li>Stats API endpoint responses (weekly aggregates, period filtering)</li>
 *   <li>Thread timestamp fallback to {@link JobStatsStore} after job completion</li>
 *   <li>reply_broadcast flag behavior on completion vs. status messages</li>
 * </ul>
 */
public class SlackCostNotifierTest extends TestSuiteBase {

    /**
     * Verifies that a job completion notification with cost data includes a cost block
     * containing per-model and per-runner breakdowns in the Slack message.
     */
    @Test(timeout = 10000)
    public void testSlackCompletionWithCostBlock() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json -> {
            int start = json.indexOf("\"text\":\"") + 8;
            int end = json.indexOf("\"", start);
            if (start > 7 && end > start) {
                messages.add(json.substring(start, end).replace("\\n", "\n"));
            }
        });

        Workstream workstream = new Workstream("C_COST_1", "#cost-test");
        notifier.registerWorkstream(workstream);

        CodingAgentJobEvent eventWithCosts = CodingAgentJobEvent.success("job-cost-1", "Costly task");
        Map<String, Double> costByModel = new HashMap<>();
        costByModel.put("claude-opus-4-7", 1.50);
        costByModel.put("openrouter:qwen3-coder:exacto", 0.25);
        eventWithCosts.withCostByModel(costByModel);
        Map<String, Double> costByRunner = new HashMap<>();
        costByRunner.put("claude", 1.20);
        costByRunner.put("opencode", 0.55);
        eventWithCosts.withCostByRunner(costByRunner);
        eventWithCosts.withTimingInfo(0, 0, 1.75, 0);
        notifier.onJobCompleted(workstream.getWorkstreamId(), eventWithCosts);

        // Summary to the channel, then the details as a reply to it
        assertEquals(2, messages.size());
        String msg = messages.get(0);
        String details = messages.get(1);
        assertTrue("Slack completion details should include moneybag cost block",
            details.contains(":moneybag:"));
        assertTrue("Slack completion should include dollar total",
            msg.contains(":dollar:") || msg.contains("$"));
        assertTrue("Slack completion details should include per-model cost breakdown",
            details.contains("claude-opus-4-7"));
        assertTrue("Slack completion should include runner breakdown",
            msg.contains("claude") && msg.contains("opencode"));
    }

    /**
     * Verifies that a job whose cost is incomplete (an agent session was killed
     * for inactivity before reporting cost) is rendered with a lower-bound "+"
     * marker and an explicit "incomplete" note, even when the recorded total is
     * $0.00. Without this, an inactivity-killed Claude session would silently
     * report no cost at all.
     */
    @Test(timeout = 10000)
    public void testSlackCompletionWithIncompleteCost() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json -> {
            int start = json.indexOf("\"text\":\"") + 8;
            int end = json.indexOf("\"", start);
            if (start > 7 && end > start) {
                messages.add(json.substring(start, end).replace("\\n", "\n"));
            }
        });

        Workstream workstream = new Workstream("C_COST_2", "#cost-test");
        notifier.registerWorkstream(workstream);

        CodingAgentJobEvent killedEvent = CodingAgentJobEvent.success("job-cost-2", "Killed task");
        killedEvent.withTimingInfo(0, 0, 0.0, 0);
        killedEvent.withCostIncomplete(true);
        notifier.onJobCompleted(workstream.getWorkstreamId(), killedEvent);

        assertTrue(messages.size() > 0);
        String msg = messages.get(0);
        assertTrue("Incomplete cost should still render a cost figure",
            msg.contains("$0.00+"));
        assertTrue("Incomplete cost should be flagged as incomplete",
            msg.contains("incomplete"));
    }

    /**
     * Verifies that the stats API endpoint returns aggregated weekly job stats
     * including per-workstream data, and that workstream filtering works correctly.
     */
    @Test(timeout = 10000)
    public void testApiStatsEndpoint() throws Exception {
        File tempDir = Files.createTempDirectory("stats-test").toFile();
        tempDir.deleteOnExit();
        String dbPath = new File(tempDir, "stats").getAbsolutePath();

        JobStatsStore store = new JobStatsStore(dbPath);
        store.initialize();

        try {
            LocalDate today = LocalDate.now(ZoneOffset.UTC);
            LocalDate monday = today.with(DayOfWeek.MONDAY);
            Instant jobTime = monday.atStartOfDay(ZoneOffset.UTC).toInstant()
                .plusSeconds(3600);

            store.recordJobStarted("j1", "ws-alpha", "Fix bug", jobTime);
            store.recordJobCompleted("j1", "ws-alpha", "SUCCESS",
                jobTime.plusMillis(60000), "Fix bug",
                55000, 30000, 0.50, 10, "sess-1", 0,
                "success", false, 0, null, null, null, null);

            store.recordJobStarted("j2", "ws-beta", "Add feature", jobTime);
            store.recordJobCompleted("j2", "ws-beta", "FAILED",
                jobTime.plusMillis(120000), "Add feature",
                100000, 80000, 1.20, 25, "sess-2", 1,
                "error_max_turns", true, 3, null, null, null, "max turns exceeded");

            SlackNotifier notifier = new SlackNotifier(null);
            FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
            endpoint.setStatsStore(store);
            endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

            try {
                int port = endpoint.getListeningPort();

                HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/stats").openConnection();
                conn.setRequestMethod("GET");
                assertEquals(200, conn.getResponseCode());

                String response = new String(conn.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
                assertTrue("Should contain thisWeek", response.contains("\"thisWeek\""));
                assertTrue("Should contain lastWeek", response.contains("\"lastWeek\""));
                assertTrue("Should contain ws-alpha", response.contains("ws-alpha"));
                assertTrue("Should contain ws-beta", response.contains("ws-beta"));
                assertTrue("Should contain jobCount", response.contains("\"jobCount\""));

                HttpURLConnection conn2 = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/stats?workstream=ws-alpha").openConnection();
                conn2.setRequestMethod("GET");
                assertEquals(200, conn2.getResponseCode());

                String filtered = new String(conn2.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
                assertTrue("Filtered should contain ws-alpha",
                    filtered.contains("ws-alpha"));
                assertFalse("Filtered should not contain ws-beta",
                    filtered.contains("ws-beta"));
            } finally {
                endpoint.stop();
            }
        } finally {
            store.close();
        }
    }

    /**
     * Verifies that the stats API endpoint returns a 400 error when an unsupported
     * period parameter (e.g., "monthly") is supplied.
     */
    @Test(timeout = 10000)
    public void testApiStatsUnsupportedPeriod() throws Exception {
        File tempDir = Files.createTempDirectory("stats-period-test").toFile();
        tempDir.deleteOnExit();
        String dbPath = new File(tempDir, "stats").getAbsolutePath();

        JobStatsStore store = new JobStatsStore(dbPath);
        store.initialize();

        try {
            SlackNotifier notifier = new SlackNotifier(null);
            FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
            endpoint.setStatsStore(store);
            endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

            try {
                int port = endpoint.getListeningPort();

                HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/stats?period=monthly").openConnection();
                conn.setRequestMethod("GET");
                assertEquals(400, conn.getResponseCode());

                String error = new String(conn.getErrorStream().readAllBytes(),
                    StandardCharsets.UTF_8);
                assertTrue("Should mention unsupported period",
                    error.contains("Unsupported period"));
            } finally {
                endpoint.stop();
            }
        } finally {
            store.close();
        }
    }

    /**
     * Verifies that the stats API endpoint returns a 200 response indicating stats are
     * not configured when no {@link JobStatsStore} has been set on the endpoint.
     */
    @Test(timeout = 10000)
    public void testApiStatsNotConfigured() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            HttpURLConnection conn = (HttpURLConnection) new URL(
                "http://localhost:" + port + "/api/stats").openConnection();
            conn.setRequestMethod("GET");
            assertEquals(200, conn.getResponseCode());

            String response = new String(conn.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
            assertTrue("Should indicate stats not configured",
                response.contains("Stats not configured"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * Verifies that a job completion is posted to the thread as a details message
     * followed by a summary, and that only the summary carries
     * {@code reply_broadcast=true} so only it appears in the channel as well.
     */
    @Test(timeout = 10000)
    public void testCompletionMessageBroadcastsToChannel() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json -> {
            messages.add(json);
        });

        Workstream workstream = new Workstream("C123", "#test");
        workstream.setDefaultBranch("feature/test");
        notifier.registerWorkstream(workstream);

        JobCompletionEvent startEvent = JobCompletionEvent.started("job-broadcast", "Test task");
        notifier.onJobSubmitted(workstream.getWorkstreamId(), startEvent);

        messages.clear();

        JobCompletionEvent completeEvent = JobCompletionEvent.success("job-broadcast", "Test task");
        completeEvent.withGitInfo("feature/test", "abc1234567890",
            List.of("test.py"), List.of(), true);
        completeEvent.withPullRequestUrl("https://github.com/test/repo/pull/123");
        notifier.onJobCompleted(workstream.getWorkstreamId(), completeEvent);

        assertEquals(2, messages.size());
        String details = messages.get(0);
        String message = messages.get(1);
        assertTrue("Message should have reply_broadcast=true",
            JsonFieldExtractor.extractBoolean(message, "reply_broadcast"));
        assertNotNull("Message should have thread_ts field",
            JsonFieldExtractor.extractString(message, "thread_ts"));
        assertTrue("Message should contain PR URL",
            message.contains("https://github.com/test/repo/pull/123"));
        assertFalse("Details should NOT have reply_broadcast=true",
            JsonFieldExtractor.extractBoolean(details, "reply_broadcast"));
        Assert.assertEquals("Details should be in the same thread as the summary",
            JsonFieldExtractor.extractString(message, "thread_ts"),
            JsonFieldExtractor.extractString(details, "thread_ts"));
    }

    /**
     * Verifies which lines of a job completion go to the broadcast summary and
     * which stay in the thread-only details: the summary carries the outcome,
     * branch, pull request, time and total cost, while the details carry the
     * commit, stop reason, turns, per-model cost and permission denials.
     */
    @Test(timeout = 10000)
    public void testCompletionSummaryAndDetailsSplit() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json ->
            messages.add(JsonFieldExtractor.extractString(json, "text")));

        Workstream workstream = new Workstream("C_SPLIT", "#split-test");
        notifier.registerWorkstream(workstream);
        notifier.onJobSubmitted(workstream.getWorkstreamId(),
            JobCompletionEvent.started("job-split", "Split task"));
        messages.clear();

        CodingAgentJobEvent event = CodingAgentJobEvent.success("job-split", "Split task");
        event.withGitInfo("feature/split", "8785769abcdef", List.of("a.java", "b.java"), List.of(), true);
        event.withPullRequestUrl("https://github.com/test/repo/pull/773");
        event.withTimingInfo(152000, 102000, 1.86, 34);
        event.withSessionDetails("success", false, 1, List.of("Bash"));
        Map<String, Double> costByModel = new HashMap<>();
        costByModel.put("opus", 1.86);
        event.withCostByModel(costByModel);
        Map<String, Double> costByRunner = new HashMap<>();
        costByRunner.put("claude", 1.86);
        event.withCostByRunner(costByRunner);
        notifier.onJobCompleted(workstream.getWorkstreamId(), event);

        assertEquals(2, messages.size());
        String details = messages.get(0);
        String summary = messages.get(1);

        assertTrue(summary.contains("Work complete"));
        assertTrue(summary.contains("pushed 2 file(s)"));
        assertFalse(summary.contains("feature/split"));
        assertTrue(summary.contains("PR: https://github.com/test/repo/pull/773"));
        assertTrue(summary.contains("   2m 32s (67% API) :dollar: $1.86 (100% claude)\n"));
        assertFalse(summary.contains("Time:"));
        assertFalse(summary.contains("total"));
        assertFalse(summary.contains("Commit:"));
        assertFalse(summary.contains("Stop reason:"));
        assertFalse(summary.contains("Turns:"));
        assertFalse(summary.contains(":moneybag:"));
        assertFalse(summary.contains("Permission denials"));

        assertTrue(details.contains("Commit: `8785769`"));
        assertTrue(details.contains("Stop reason: completed normally"));
        assertTrue(details.contains("Turns: 34"));
        assertTrue(details.contains(":moneybag: $1.86 - opus"));
        assertTrue(details.contains("Permission denials: 1 (`Bash`)"));
        assertFalse(details.contains("Work complete"));
        assertFalse(details.contains("Branch:"));
        assertFalse(details.contains("PR:"));
        assertTrue(details.contains("Time: 2m 32s (API: 1m 42s)"));
        assertTrue(details.contains(":dollar: $1.86 total [claude $1.86]"));
    }

    /**
     * Verifies that a completion posted without a prior submission thread names
     * the branch in its summary, since there is no submission message to carry
     * it (e.g. after a notifier restart or when another node handled the
     * submission). The branch stays out of the summary when a thread exists,
     * which {@link #testCompletionSummaryAndDetailsSplit()} covers.
     */
    @Test(timeout = 10000)
    public void testStandaloneCompletionSummaryNamesBranch() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json ->
            messages.add(JsonFieldExtractor.extractString(json, "text")));

        Workstream workstream = new Workstream("C_STANDALONE", "#standalone-test");
        notifier.registerWorkstream(workstream);

        CodingAgentJobEvent event = CodingAgentJobEvent.success("job-standalone", "Standalone task");
        event.withGitInfo("feature/standalone", "cafe123456789", List.of("a.java"), List.of(), true);
        event.withPullRequestUrl("https://github.com/test/repo/pull/775");
        notifier.onJobCompleted(workstream.getWorkstreamId(), event);

        assertEquals(2, messages.size());
        String summary = messages.get(0);
        String details = messages.get(1);

        assertTrue(summary.contains("Work complete"));
        assertTrue(summary.contains("Branch: `feature/standalone`"));
        assertTrue(summary.contains("PR: https://github.com/test/repo/pull/775"));
        assertFalse(details.contains("Branch:"));
    }

    /**
     * Verifies that a completion which pushed nothing is marked with its own
     * indicator, omits the job description, and still shows the pull request
     * link in the broadcast summary.
     */
    @Test(timeout = 10000)
    public void testNoChangesSummaryOmitsDescriptionAndIncludesPullRequest() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json ->
            messages.add(JsonFieldExtractor.extractString(json, "text")));

        Workstream workstream = new Workstream("C_NOCHANGE", "#no-change-test");
        notifier.registerWorkstream(workstream);
        notifier.onJobSubmitted(workstream.getWorkstreamId(),
            JobCompletionEvent.started("job-nochange", "Review the open PR"));
        messages.clear();

        CodingAgentJobEvent event = CodingAgentJobEvent.success("job-nochange", "Review the open PR");
        event.withPullRequestUrl("https://github.com/test/repo/pull/774");
        event.withTimingInfo(60000, 30000, 0.50, 5);
        notifier.onJobCompleted(workstream.getWorkstreamId(), event);

        assertEquals(2, messages.size());
        String details = messages.get(0);
        String summary = messages.get(1);

        assertTrue(summary.contains("no changes to push"));
        assertTrue(summary.startsWith(":small_red_triangle_down:"));
        assertFalse(summary.contains(":white_check_mark:"));
        assertFalse(summary.contains("Review the open PR"));
        assertTrue(summary.contains("PR: https://github.com/test/repo/pull/774"));
        assertFalse(details.contains("Review the open PR"));
        assertFalse(details.contains("PR:"));
        assertTrue(details.contains("Turns: 5"));
    }

    /**
     * A job whose only change landed in a dependent repository reports the push
     * as completed work naming that repository, never as "no changes to push".
     */
    @Test(timeout = 10000)
    public void testDependentOnlyPushReportsCompletedWork() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json ->
            messages.add(JsonFieldExtractor.extractString(json, "text")));

        Workstream workstream = new Workstream("C_DEPONLY", "#dep-only-test");
        notifier.registerWorkstream(workstream);

        CodingAgentJobEvent event = CodingAgentJobEvent.success("job-dep", "Fix in dependent");
        event.withGitInfo("feature/x", null, List.of(), List.of(), false);
        event.withDependentRepoPushes(List.of(
            new DependentRepoPush("https://github.com/almostrealism/common.git", "feature/x", "abc1234", false)));
        notifier.onJobCompleted(workstream.getWorkstreamId(), event);

        String summary = messages.stream().filter(m -> m.contains("Work complete"))
            .findFirst().orElse("");
        assertFalse("a dependent-only push is not 'no changes to push'",
            summary.contains("no changes to push"));
        assertTrue(summary.contains(":white_check_mark:"));
        assertTrue("the dependent repo is named in the push summary",
            summary.contains("common"));
    }

    /**
     * A dependent branch only brought up to date is reported as that, not as
     * work the job pushed or as an unreviewed commit.
     */
    @Test(timeout = 10000)
    public void testBaseOnlyDependentPushIsReportedAsUpToDate() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json ->
            messages.add(JsonFieldExtractor.extractString(json, "text")));

        Workstream workstream = new Workstream("C_DEPSYNC", "#dep-sync-test");
        notifier.registerWorkstream(workstream);

        CodingAgentJobEvent event = CodingAgentJobEvent.success("job-sync", "Review only");
        event.withGitInfo("feature/x", null, List.of(), List.of(), false);
        event.withDependentRepoPushes(List.of(new DependentRepoPush(
            "https://github.com/almostrealism/common.git", "feature/x", "abc1234", true)));
        notifier.onJobCompleted(workstream.getWorkstreamId(), event);

        String posted = String.join("\n", messages);
        assertTrue(posted, posted.contains("no changes to push"));
        assertTrue(posted, posted.contains("Brought up to date with its base:"));
        assertFalse(posted, posted.contains("Unreviewed"));
    }

    /**
     * Verifies that an intermediate job-started status message is posted without
     * {@code reply_broadcast}, so it stays only in the thread and not the channel.
     */
    @Test(timeout = 10000)
    public void testStatusMessageDoesNotBroadcast() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json -> {
            messages.add(json);
        });

        Workstream workstream = new Workstream("C123", "#test");
        workstream.setDefaultBranch("feature/test");
        notifier.registerWorkstream(workstream);

        JobCompletionEvent startEvent = JobCompletionEvent.started("job-status", "Test task");
        notifier.onJobSubmitted(workstream.getWorkstreamId(), startEvent);

        messages.clear();

        notifier.onJobStarted(workstream.getWorkstreamId(), startEvent);

        assertEquals(1, messages.size());
        String message = messages.get(0);
        assertFalse("Status message should NOT have reply_broadcast=true",
            JsonFieldExtractor.extractBoolean(message, "reply_broadcast"));
        assertNotNull("Status message should have thread_ts field",
            JsonFieldExtractor.extractString(message, "thread_ts"));
    }

    /**
     * Verifies that a job submission posts its description and branch to the
     * channel, and the job ID as a separate reply inside the job's thread.
     */
    @Test(timeout = 10000)
    public void testSubmissionPostsJobIdInThread() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(messages::add);

        Workstream workstream = new Workstream("C_SUBMIT", "#submit-test");
        workstream.setDefaultBranch("feature/submit");
        notifier.registerWorkstream(workstream);
        notifier.onJobSubmitted(workstream.getWorkstreamId(),
            JobCompletionEvent.started("job-submit-1", "Compact the notices"));

        assertEquals(2, messages.size());
        String submission = messages.get(0);
        String jobId = messages.get(1);
        String submissionText = JsonFieldExtractor.extractString(submission, "text");

        assertNull(JsonFieldExtractor.extractString(submission, "thread_ts"));
        assertTrue(submissionText.contains("Job submitted"));
        assertTrue(submissionText.contains("Compact the notices"));
        assertTrue(submissionText.contains("Branch: `feature/submit`"));
        assertFalse(submissionText.contains("job-submit-1"));

        Assert.assertEquals("The job ID must be posted in the submission's thread",
            notifier.getThreadTs("job-submit-1"),
            JsonFieldExtractor.extractString(jobId, "thread_ts"));
        assertFalse(JsonFieldExtractor.extractBoolean(jobId, "reply_broadcast"));
        assertTrue(JsonFieldExtractor.extractString(jobId, "text").contains("Job ID: `job-submit-1`"));
    }

    /**
     * Verifies that {@link SlackNotifier#postMessageInThread} does not set
     * {@code reply_broadcast} by default.
     */
    @Test(timeout = 10000)
    public void testPostMessageInThreadDefaultIsNoBroadcast() {
        List<String> messages = new ArrayList<>();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(json -> {
            messages.add(json);
        });

        notifier.postMessageInThread("C123", "test message", "thread123");

        assertEquals(1, messages.size());
        String message = messages.get(0);
        assertFalse("Default should NOT broadcast",
            JsonFieldExtractor.extractBoolean(message, "reply_broadcast"));
    }

    /**
     * Verifies that {@link SlackNotifier#getThreadTs} falls back to the durable
     * {@link JobStatsStore} when the in-memory map has no entry for the given job id.
     */
    @Test(timeout = 10000)
    public void testGetThreadTsFallsBackToStatsStoreAfterJobCompletion() throws Exception {
        File tempDir = Files.createTempDirectory("thread-ts-fallback").toFile();
        tempDir.deleteOnExit();
        String dbPath = new File(tempDir, "stats").getAbsolutePath();

        JobStatsStore store = new JobStatsStore(dbPath);
        store.initialize();
        try {
            store.recordJobStarted("job-A", "ws-A", "demo", Instant.now());
            store.updateJobSlackTs("job-A", "1700000000.000001");

            Assert.assertEquals("Persisted slack_message_ts must be readable",
                    "1700000000.000001", store.getJobSlackTs("job-A"));

            SlackNotifier notifier = new SlackNotifier(null);
            notifier.setStatsStore(store);
            Assert.assertEquals("getThreadTs must fall back to the durable store"
                    + " when the in-memory map has no entry for the jobId",
                    "1700000000.000001", notifier.getThreadTs("job-A"));

            assertNull("Unknown job IDs must remain null",
                    notifier.getThreadTs("job-Unknown"));
            assertNull("Null jobId must remain null", notifier.getThreadTs(null));
        } finally {
            store.close();
        }
    }

    /**
     * Verifies that {@link SlackNotifier#getThreadTs} returns null when no stats store
     * is configured and the job id has no in-memory entry.
     */
    @Test(timeout = 10000)
    public void testGetThreadTsReturnsNullWhenNoStoreAndNoInMemoryEntry() {
        SlackNotifier notifier = new SlackNotifier(null);
        assertNull(notifier.getThreadTs("job-Z"));
    }

    /**
     * Simulates a controller restart: one notifier submits a job and posts its
     * submission message, then a brand-new notifier built on the same
     * {@link JobStatsStore} — with an empty in-memory {@code jobThreadTs} map —
     * handles the running job's progress and completion. Both must thread under
     * the submission message created before the "restart" rather than posting to
     * the top of the channel, which requires the thread ts to have been
     * persisted at submission time and every job-event lookup to route through
     * {@link SlackNotifier#getThreadTs}.
     */
    @Test(timeout = 10000)
    public void testFreshNotifierThreadsProgressAndCompletionAfterRestart() throws Exception {
        File tempDir = Files.createTempDirectory("restart-thread").toFile();
        tempDir.deleteOnExit();
        String dbPath = new File(tempDir, "stats").getAbsolutePath();

        JobStatsStore store = new JobStatsStore(dbPath);
        store.initialize();
        try {
            Workstream workstream = new Workstream("C_RESTART", "#restart-test");
            workstream.setDefaultBranch("feature/restart");

            // The controller records the SUBMITTED row before the notifier posts
            // (FlowTreeApiEndpoint#handleSubmit), so the row exists when the
            // notifier persists the thread ts onto it.
            store.recordJobSubmitted("job-restart", workstream.getWorkstreamId(),
                "Survive a restart", null, null, Instant.now(), null, null);

            // Before the restart: a notifier submits the job, posts the
            // submission message and persists its thread ts.
            SlackNotifier before = new SlackNotifier(null);
            before.setMessageCallback(json -> { });
            before.setStatsStore(store);
            before.registerWorkstream(workstream);
            before.onJobSubmitted(workstream.getWorkstreamId(),
                JobCompletionEvent.started("job-restart", "Survive a restart"));

            String threadTs = before.getThreadTs("job-restart");
            assertNotNull("Submission must establish a thread", threadTs);
            Assert.assertEquals("Submission thread ts must be persisted immediately",
                threadTs, store.getJobSlackTs("job-restart"));

            // The restart: a brand-new notifier on the same store, whose
            // in-memory jobThreadTs map knows nothing about the running job.
            List<String> messages = new ArrayList<>();
            SlackNotifier after = new SlackNotifier(null);
            after.setMessageCallback(messages::add);
            after.setStatsStore(store);
            after.registerWorkstream(workstream);

            // Progress must land in the pre-restart thread.
            after.onJobStarted(workstream.getWorkstreamId(),
                JobCompletionEvent.started("job-restart", "Survive a restart"));
            assertEquals(1, messages.size());
            Assert.assertEquals("Progress must thread under the pre-restart submission",
                threadTs, JsonFieldExtractor.extractString(messages.get(0), "thread_ts"));

            // Completion must land in the pre-restart thread too.
            messages.clear();
            CodingAgentJobEvent completion =
                CodingAgentJobEvent.success("job-restart", "Survive a restart");
            completion.withGitInfo("feature/restart", "abc1234567890",
                List.of("f.java"), List.of(), true);
            after.onJobCompleted(workstream.getWorkstreamId(), completion);

            assertFalse("Completion must post at least a summary", messages.isEmpty());
            for (String message : messages) {
                Assert.assertEquals("Completion must thread under the pre-restart submission",
                    threadTs, JsonFieldExtractor.extractString(message, "thread_ts"));
            }
        } finally {
            store.close();
        }
    }
}
