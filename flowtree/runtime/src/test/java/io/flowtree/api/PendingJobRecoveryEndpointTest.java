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

import fi.iki.elonen.NanoHTTPD;
import io.flowtree.controller.CompletionListenerFanout;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.job.JobFactory;
import io.flowtree.jobs.CodingAgentJob;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.jobs.ShellCommandJob;
import io.flowtree.slack.SlackListener;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.Workstream;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * HTTP-level tests for the endpoint's half of controller-side job recovery:
 * {@code POST /api/submit} persists the accepted factory, the terminal choke
 * point {@link FlowTreeApiEndpoint#completeJob} clears it,
 * {@link FlowTreeApiEndpoint#recoverPendingJobs()} re-dispatches only jobs still
 * {@code SUBMITTED}, and {@code GET /api/jobs/in-flight} is reachable rather
 * than shadowed by the {@code /api/jobs/{id}} route.
 */
public class PendingJobRecoveryEndpointTest extends FlowTreeApiSubmitTestBase {

    /** Workstream every test submits to. */
    private static final String WORKSTREAM_ID = "ws-recover";

    /** Server that captures the factories the endpoint dispatches. */
    private QueueCapturingServer server;
    /** Controller data directory holding the recovery and stats databases. */
    private File dataDir;
    /** Stats store backing the endpoint's job lifecycle records. */
    private JobStatsStore stats;

    /** Wires a capturing server, a stats store and a data directory, and registers a workstream. */
    @Before
    public void attachRecovery() throws IOException {
        dataDir = Files.createTempDirectory("endpoint-recovery").toFile();
        dataDir.deleteOnExit();
        stats = new JobStatsStore(new File(dataDir, "stats").getAbsolutePath());
        stats.initialize();
        server = wire(endpoint, notifier);
    }

    /** Closes the stats store. */
    @After
    public void closeStats() {
        stats.close();
    }

    /**
     * A job submitted to the running endpoint before the startup sweep — the
     * endpoint accepts requests before the controller calls
     * {@link FlowTreeApiEndpoint#recoverPendingJobs()} — is still
     * {@code SUBMITTED} but was already dispatched by this process, so the sweep
     * must not dispatch it a second time.
     */
    @Test(timeout = 30000)
    public void jobSubmittedToRunningEndpointIsNotRedispatched() throws IOException {
        submit();

        endpoint.recoverPendingJobs();

        assertEquals("a job dispatched by this process is never dispatched twice",
                1, server.queued.size());
    }

    /** A job that has heartbeated (and so been promoted to STARTED) is not re-dispatched. */
    @Test(timeout = 30000)
    public void startedJobIsNotRedispatched() throws IOException {
        String jobId = submit();
        stats.recordHeartbeat(jobId, Instant.now(), "worker (10.0.0.4)");

        endpoint.recoverPendingJobs();

        assertEquals("a running job is never dispatched twice", 1, server.queued.size());
    }

    /**
     * The recovery blob survives the endpoint shutting down, and a fresh
     * endpoint rooted in the same data directory re-dispatches it — the
     * controller-restart path end to end.
     */
    @Test(timeout = 30000)
    public void submittedJobSurvivesEndpointRestart() throws IOException {
        String jobId = submit();
        assertEquals(jobId, redispatchedAfterRestart().getTaskId());
    }

    /**
     * A shell command still pending when the controller stops is dispatched
     * again by the restarted one: its {@code SUBMITTED} row outlives the
     * restart and would otherwise hold its branch for a job nothing can start.
     */
    @Test(timeout = 30000)
    public void submittedShellJobSurvivesEndpointRestart() throws IOException {
        HttpURLConnection conn = openPost("/api/submit",
                "{\"command\":\"echo recover\",\"workstreamId\":\"" + WORKSTREAM_ID + "\"}");
        assertEquals(200, conn.getResponseCode());

        JobFactory recovered = redispatchedAfterRestart();
        Assert.assertTrue(recovered instanceof ShellCommandJob.Factory);
        assertEquals("echo recover", ((ShellCommandJob.Factory) recovered).getCommand());
    }

    /**
     * A shell command submitted with {@code selfNotify} that is still pending at
     * a restart wakes its own workstream when it completes under the restarted
     * controller, whose in-memory self-notify registry began empty.
     */
    @Test(timeout = 30000)
    public void recoveredSelfNotifyShellJobWakesItsWorkstream() throws IOException {
        String jobId = submitShell(true);

        redispatchedAfterRestart();

        Assert.assertEquals("the recovered job wakes its own workstream",
                Collections.singletonList(jobId), completeAndRecordSelfWakes(jobId));
    }

    /**
     * A self-notify shell command already running at a restart is not
     * dispatched again, yet still wakes its workstream when it completes.
     */
    @Test(timeout = 30000)
    public void runningSelfNotifyShellJobWakesItsWorkstreamAfterRestart() throws IOException {
        String jobId = submitShell(true);
        stats.recordHeartbeat(jobId, Instant.now(), "worker (10.0.0.4)");
        endpoint.stop();

        endpoint = new FlowTreeApiEndpoint(0, new SlackNotifier(null));
        QueueCapturingServer restarted = wire(endpoint, new SlackNotifier(null));
        endpoint.recoverPendingJobs();
        assertEquals("a running job is not dispatched again", 0, restarted.queued.size());

        Assert.assertEquals("the running job still wakes its own workstream",
                Collections.singletonList(jobId), completeAndRecordSelfWakes(jobId));
    }

    /** A recovered shell command submitted without {@code selfNotify} wakes nothing. */
    @Test(timeout = 30000)
    public void recoveredShellJobWithoutSelfNotifyWakesNothing() throws IOException {
        String jobId = submitShell(false);

        redispatchedAfterRestart();

        Assert.assertTrue("a job without self-notify wakes nothing",
                completeAndRecordSelfWakes(jobId).isEmpty());
    }

    /** Submits a shell command to the test workstream and returns the dispatched job's id. */
    private String submitShell(boolean selfNotify) throws IOException {
        HttpURLConnection conn = openPost("/api/submit", "{\"command\":\"echo wake\",\"workstreamId\":\""
                + WORKSTREAM_ID + "\",\"selfNotify\":" + selfNotify + "}");
        assertEquals(200, conn.getResponseCode());
        assertEquals("the submission is dispatched once", 1, server.queued.size());
        return server.queued.get(0).getTaskId();
    }

    /**
     * Posts a successful completion for {@code jobId} to the current endpoint,
     * as the worker does, and returns the ids of the jobs whose completion woke
     * their own workstream.
     */
    private List<String> completeAndRecordSelfWakes(String jobId) throws IOException {
        List<String> woken = new ArrayList<>();
        endpoint.setCompletionListenerFanout(new CompletionListenerFanout(null, Collections::emptyMap,
                null, null, id -> null, null, null, null, null, null) {
            @Override
            public void fanout(String sourceWorkstreamId, JobCompletionEvent event) { }

            @Override
            public void fanoutSelf(String sourceWorkstreamId, JobCompletionEvent event) {
                woken.add(event.getJobId());
            }
        });
        HttpURLConnection conn = openPost("/api/workstreams/" + WORKSTREAM_ID + "/jobs/" + jobId,
                "{\"jobId\":\"" + jobId + "\",\"status\":\"SUCCESS\",\"description\":\"echo wake\"}");
        assertEquals(200, conn.getResponseCode());
        return woken;
    }

    /**
     * A job a Slack message submitted, which does not pass through the submit
     * endpoint, survives a restart as one submitted there does.
     */
    @Test(timeout = 30000)
    public void slackSubmittedJobSurvivesEndpointRestart() throws IOException {
        notifier.setStatsStore(stats);
        SlackDispatch slack = new SlackDispatch(notifier);
        slack.setServer(server);
        Assert.assertTrue("the Slack message dispatched a job",
                slack.dispatch(notifier.getWorkstreams().get(WORKSTREAM_ID), "from Slack"));

        CodingAgentJob recovered = (CodingAgentJob) redispatchedAfterRestart().nextJob();
        assertEquals("from Slack", recovered.getPrompt());
    }

    /** A Slack listener whose message submission the test drives directly. */
    private static final class SlackDispatch extends SlackListener {

        /** Creates the listener over {@code notifier}. */
        SlackDispatch(SlackNotifier notifier) {
            super(notifier);
        }

        /** Submits a job for {@code prompt} as a Slack message to the workstream's channel does. */
        boolean dispatch(Workstream workstream, String prompt) {
            return submitJob(workstream, prompt, null, null);
        }
    }

    /**
     * Restarts the controller while the one job dispatched so far is pending,
     * asserts that the job is dispatched again exactly once, and returns it.
     */
    private JobFactory redispatchedAfterRestart() throws IOException {
        assertEquals("one job was dispatched", 1, server.queued.size());
        endpoint.stop();

        endpoint = new FlowTreeApiEndpoint(0, new SlackNotifier(null));
        QueueCapturingServer restarted = wire(endpoint, new SlackNotifier(null));
        endpoint.recoverPendingJobs();

        assertEquals("the restarted endpoint re-dispatches the job", 1, restarted.queued.size());
        assertEquals(server.queued.get(0).getTaskId(), restarted.queued.get(0).getTaskId());
        return restarted.queued.get(0);
    }

    /**
     * Completing a job clears its recovery blob: once the endpoint has shut
     * down, the recovery store no longer holds a factory for the job even when
     * asked for it explicitly.
     */
    @Test(timeout = 30000)
    public void completedJobBlobIsCleared() throws IOException {
        String jobId = submit();
        endpoint.completeJob(WORKSTREAM_ID, JobCompletionEvent.success(jobId, "done"));
        endpoint.stop();

        PendingJobRecovery recovery = new PendingJobRecovery(
                new File(dataDir, PendingJobRecovery.DATABASE_NAME).getAbsolutePath());
        recovery.initialize();
        try {
            List<JobFactory> dispatched = new ArrayList<>();
            int count = recovery.recover(Collections.singleton(jobId), dispatched::add);
            assertEquals("a completed job's factory was cleared", 0, count);
        } finally {
            recovery.close();
        }
    }

    /**
     * A cancelled job's agent may still post its own completion later. The
     * terminal choke point drops that late event, so the job keeps its
     * {@code CANCELLED} record and cancellation reason.
     */
    @Test(timeout = 30000)
    public void lateCompletionAfterCancellationKeepsCancelledRecord() throws IOException {
        String jobId = submit();
        JobCompletionEvent cancel = JobCompletionEvent.cancelled(jobId, "done", "pull request #7 merged");
        Assert.assertTrue(stats.cancelIfInFlight(jobId, cancel.getTimestamp(), "pull request #7 merged"));
        endpoint.completeJob(WORKSTREAM_ID, cancel);

        endpoint.completeJob(WORKSTREAM_ID, JobCompletionEvent.success(jobId, "done"));

        JobCompletionEvent persisted = stats.getJob(jobId);
        Assert.assertEquals("the late completion did not overwrite the cancellation",
                JobCompletionEvent.Status.CANCELLED, persisted.getStatus());
        Assert.assertEquals("pull request #7 merged", persisted.getErrorMessage());
    }

    /** The in-flight route answers with the counts, not as a lookup of a job named "in-flight". */
    @Test(timeout = 30000)
    public void inFlightRouteCountsSubmittedJob() throws IOException {
        submit();

        HttpURLConnection conn = (HttpURLConnection) new URL(
                "http://localhost:" + port + "/api/jobs/in-flight").openConnection();
        assertEquals(200, conn.getResponseCode());
        String body = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals("{\"active\":0,\"pending\":1,\"total\":1}", body);
    }

    /**
     * Wires {@code target} to a fresh capturing server, the shared stats store
     * and the shared data directory, registers the test workstream on
     * {@code workstreams}, and starts it if it is not yet listening.
     */
    private QueueCapturingServer wire(FlowTreeApiEndpoint target, SlackNotifier workstreams)
            throws IOException {
        QueueCapturingServer capturing = new QueueCapturingServer();
        target.setServer(capturing);
        target.setStatsStore(stats);
        target.setDataDirectory(dataDir);
        Workstream ws = new Workstream(WORKSTREAM_ID, "C_recover", "#recover");
        ws.setDefaultBranch("project/task-recover");
        ws.setGitUserName("Test User");
        ws.setGitUserEmail("test@example.com");
        workstreams.registerWorkstream(ws);
        if (!target.isAlive()) {
            target.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
            port = target.getListeningPort();
        }
        return capturing;
    }

    /** Submits a job to the test workstream and returns the dispatched job's id. */
    private String submit() throws IOException {
        HttpURLConnection conn = openPost("/api/submit",
                "{\"prompt\":\"Recover me.\",\"workstreamId\":\"" + WORKSTREAM_ID + "\"}");
        assertEquals(200, conn.getResponseCode());
        assertEquals("the submission is dispatched once", 1, server.queued.size());
        return server.queued.get(0).getTaskId();
    }
}
