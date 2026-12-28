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

import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.RemediationBudgetGuard;
import io.flowtree.controller.RemediationStateStore;
import io.flowtree.controller.RemediationTarget;
import io.flowtree.jobs.CodingAgentJobFactory;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * HTTP-level tests for where {@link FlowTreeApiEndpoint#handleSubmit} runs the
 * per-PR remediation gate. The gate counts a pass and records it as dispatched,
 * so it must run only after the submission has cleared the pre-dispatch
 * rejections (no server configured, no agents connected): a pass recorded but
 * never queued would make a retry on the same commit look like an already-run
 * repeat and be skipped even though nothing ran. These tests pin that ordering
 * by submitting a remediation pass that is rejected before dispatch and
 * asserting the gate left no trace, and a complementary one that is dispatched
 * and asserting the gate counted it.
 *
 * <p>It also pins who the per-PR cap exempts: only a submission made through
 * the in-process path a person's Slack command takes
 * ({@link FlowTreeApiEndpoint#submit}). A CI pass at the cap is refused, and so
 * is an HTTP submission whose body merely claims a Slack {@code submittedBy}.</p>
 */
public class RemediationGateSubmitTest extends FlowTreeApiSubmitTestBase {

    /** Workstream every submission in this class targets. */
    private static final String WORKSTREAM_ID = "ws-remediation-gate";
    /** The pull request of the workstream's own repository. */
    private static final RemediationTarget PR = new RemediationTarget(WORKSTREAM_ID, null);

    /** The commit that triggered the remediation pass. */
    private static final String TRIGGER_COMMIT = "c1";

    /** The per-PR remediation record store wired into the endpoint. */
    private RemediationStateStore remediationStore;

    /** Wires the stats and remediation stores and registers the target workstream. */
    @Before
    public void wireStores() throws IOException {
        File dir = Files.createTempDirectory("remediation-gate").toFile();
        JobStatsStore statsStore = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        statsStore.initialize();
        endpoint.setStatsStore(statsStore);
        remediationStore = new RemediationStateStore(new File(dir, "remediation").getAbsolutePath());
        remediationStore.initialize();
        endpoint.setRemediationStore(remediationStore);

        Workstream ws = new Workstream(WORKSTREAM_ID, "C_remediation", "#remediation");
        ws.setDefaultBranch("fix/some-branch");
        ws.setGitUserName("Test User");
        ws.setGitUserEmail("test@example.com");
        notifier.registerWorkstream(ws);
    }

    /** Closes the remediation store after each test. */
    @After
    public void closeStore() {
        if (remediationStore != null) remediationStore.close();
    }

    /**
     * With no server configured, the submission is refused before dispatch, and
     * the gate must not have counted the pass or recorded it as dispatched —
     * otherwise a retry would be misread as an already-run repeat.
     */
    @Test(timeout = 15000)
    public void aRejectedPassIsNotRecordedAsDispatched() throws IOException {
        HttpURLConnection conn = postRemediationPass();
        assertEquals("no server is configured, so the submission is refused", 400, conn.getResponseCode());
        assertTrue(readErrorBody(conn).contains("No FlowTree server configured"));

        assertEquals("a pass that never dispatched is not counted",
                0, remediationStore.get(PR).getPassCount());
        assertNull("a pass that never dispatched records no last-dispatched commit",
                remediationStore.get(PR).getLastDispatchedCommit());
    }

    /**
     * Once a server with a connected peer is present, the same submission
     * dispatches and the gate counts it, recording the triggering commit — so the
     * move below the rejection checks did not disable gating on the happy path.
     */
    @Test(timeout = 15000)
    public void aDispatchedPassIsCountedAndRecorded() throws IOException {
        endpoint.setServer(new QueueCapturingServer());

        HttpURLConnection conn = postRemediationPass();
        assertEquals(200, conn.getResponseCode());

        assertEquals("a dispatched pass is counted once",
                1, remediationStore.get(PR).getPassCount());
        Assert.assertEquals("the dispatched pass records its triggering commit",
                TRIGGER_COMMIT, remediationStore.get(PR).getLastDispatchedCommit());
    }

    /**
     * A pass on a companion pull request runs on the workstream that owns the
     * branch but is counted against the companion's own record: the owner's
     * count and last-dispatched commit are untouched, and each pass is
     * registered on the pull request it works on.
     */
    @Test(timeout = 15000)
    public void aCompanionPassIsRecordedOnItsOwnPullRequest() throws IOException {
        endpoint.setServer(new QueueCapturingServer());
        String primary = "https://github.com/acme/widgets.git";
        String companion = "https://github.com/acme/gadgets.git";
        Workstream owner = new Workstream("ws-pair", "C_pair", "#pair");
        owner.setDefaultBranch("fix/pair");
        owner.setRepoUrl(primary);
        owner.setDependentRepos(List.of(companion));
        owner.setGitUserName("Test User");
        owner.setGitUserEmail("test@example.com");
        notifier.registerWorkstream(owner);

        postPairPass(primary, "p1");
        String companionJob = postPairPass("git@github.com:acme/gadgets.git", "d1");

        assertEquals("the owner's pull request counts its own pass only",
                1, remediationStore.get(RemediationTarget.of(owner, null)).getPassCount());
        Assert.assertEquals("p1", remediationStore.get(RemediationTarget.of(owner, null)).getLastDispatchedCommit());
        RemediationTarget target = RemediationTarget.of(owner, companion);
        assertEquals(1, remediationStore.get(target).getPassCount());
        Assert.assertEquals("d1", remediationStore.get(target).getLastDispatchedCommit());
        Assert.assertEquals(target, remediationStore.registeredPass(companionJob).target());
    }

    /**
     * Posts a remediation pass on the branch shared by a pair of repositories.
     *
     * @param repoUrl the repository whose pull request the pass is for
     * @param commit  the triggering commit
     * @return the dispatched job's id
     * @throws IOException if the request fails
     */
    private String postPairPass(String repoUrl, String commit) throws IOException {
        HttpURLConnection conn = openPost("/api/submit",
                "{\"prompt\":\"Fix the failing checks.\",\"targetBranch\":\"fix/pair\",\"repoUrl\":\"" + repoUrl
                + "\",\"remediationPass\":true,\"concurrentOnBranch\":true,\"triggerCommit\":\"" + commit + "\","
                + "\"description\":\"Resolve quality gate failures\"}");
        assertEquals(200, conn.getResponseCode());
        String response = readBody(conn);
        assertFalse(response, response.contains("\"skipped\":true"));
        return response.replaceAll("(?s).*\"jobId\":\"([^\"]+)\".*", "$1");
    }

    /**
     * A conflict-resolution pass names no trigger commit, so the per-PR gate
     * evaluates it without one, but it names the head it was dispatched for as
     * {@code reportedCommit}. The pass is registered on that head, so its outcome
     * is reported only while that commit is still the head; the commit does not
     * feed the gate, which records no last-dispatched commit for it.
     */
    @Test(timeout = 15000)
    public void aReportedCommitIsRegisteredWithoutFeedingTheGate() throws IOException {
        endpoint.setServer(new QueueCapturingServer());

        HttpURLConnection conn = openPost("/api/submit",
                "{\"prompt\":\"Resolve the merge conflict.\",\"workstreamId\":\"" + WORKSTREAM_ID + "\","
                + "\"remediationPass\":true,\"reportedCommit\":\"c9\","
                + "\"description\":\"Resolve merge conflict with master\"}");
        assertEquals(200, conn.getResponseCode());
        String response = readBody(conn);
        String jobId = response.replaceAll("(?s).*\"jobId\":\"([^\"]+)\".*", "$1");

        Assert.assertEquals("the pass is registered on the head it was dispatched for",
                "c9", remediationStore.registeredPass(jobId).triggerCommit());
        assertNull("the reported head is not a trigger commit for the gate",
                remediationStore.get(PR).getLastDispatchedCommit());
    }

    /**
     * A review pass names both its trigger commit and the head it reports on.
     * The trigger commit is the one the pass was sent for, so the pass is
     * registered on it and the gate records it; the reported commit is used only
     * when no trigger commit is named.
     */
    @Test(timeout = 15000)
    public void aTriggerCommitTakesPrecedenceOverTheReportedCommit() throws IOException {
        endpoint.setServer(new QueueCapturingServer());

        HttpURLConnection conn = openPost("/api/submit",
                "{\"prompt\":\"Review the branch.\",\"workstreamId\":\"" + WORKSTREAM_ID + "\","
                + "\"remediationPass\":true,\"triggerCommit\":\"" + TRIGGER_COMMIT + "\","
                + "\"reportedCommit\":\"c9\",\"description\":\"Review branch changes\"}");
        assertEquals(200, conn.getResponseCode());
        String jobId = readBody(conn).replaceAll("(?s).*\"jobId\":\"([^\"]+)\".*", "$1");

        Assert.assertEquals("the pass is registered on its trigger commit",
                TRIGGER_COMMIT, remediationStore.registeredPass(jobId).triggerCommit());
        Assert.assertEquals("the gate records the trigger commit, not the reported one",
                TRIGGER_COMMIT, remediationStore.get(PR).getLastDispatchedCommit());
    }

    /**
     * A skip says whether it settled the review loop, so a submitter that holds
     * the settlement back (until a slower gate has passed) can tell a settled
     * repeat from a skip that stops the loop, such as the cap.
     */
    @Test(timeout = 15000)
    public void aSkipSaysWhetherItSettled() throws IOException {
        endpoint.setServer(new QueueCapturingServer());
        fillTheCap();

        String response = readBody(postRemediationPass());
        assertTrue(response, response.contains("\"skipped\":true"));
        assertTrue(response, response.contains("\"settled\":false"));
    }

    /** At the cap, CI's pass over {@code POST /api/submit} is refused and nothing changes. */
    @Test(timeout = 15000)
    public void aCiPassAtTheCapIsRefused() throws IOException {
        QueueCapturingServer server = new QueueCapturingServer();
        endpoint.setServer(server);
        int budget = fillTheCap();

        HttpURLConnection conn = postRemediationPass();
        assertEquals(200, conn.getResponseCode());
        String response = readBody(conn);
        assertTrue(response, response.contains("\"skipped\":true"));
        assertTrue(response, response.contains("Per-PR remediation cap of " + budget));
        assertTrue("nothing is queued", server.queued.isEmpty());
        assertEquals("the count is untouched", budget, remediationStore.get(PR).getPassCount());
    }

    /**
     * An HTTP submission that claims to be a person's Slack command in its
     * {@code submittedBy} is still capped: the exemption belongs to the
     * in-process Slack path, never to anything a request body says.
     */
    @Test(timeout = 15000)
    public void aSlackClaimOverHttpIsNotExempt() throws IOException {
        QueueCapturingServer server = new QueueCapturingServer();
        endpoint.setServer(server);
        int budget = fillTheCap();

        HttpURLConnection conn = openPost("/api/submit", personReviewBody());
        assertEquals(200, conn.getResponseCode());
        String response = readBody(conn);
        assertTrue(response, response.contains("\"skipped\":true"));
        assertTrue(response, response.contains("Per-PR remediation cap of " + budget));
        assertTrue("nothing is queued", server.queued.isEmpty());
        assertEquals("the count is not reset", budget, remediationStore.get(PR).getPassCount());
    }

    /**
     * The same submission made through the in-process path a person's Slack
     * command takes is admitted at the cap, and it resets the count and the
     * cap-reached flag so auto-dispatch resumes after it.
     */
    @Test(timeout = 15000)
    public void aPersonsSlackSubmissionAtTheCapIsAdmittedAndResetsTheCount() throws IOException {
        QueueCapturingServer server = new QueueCapturingServer();
        endpoint.setServer(server);
        fillTheCap();
        assertTrue("the cap-reached ping is claimed", remediationStore.markNotified(PR));

        String response = endpoint.submit(personReviewBody());

        assertTrue(response, response.contains("\"ok\":true"));
        assertFalse(response, response.contains("\"skipped\":true"));
        assertEquals("the person's review is queued", 1, server.queued.size());
        assertEquals("the count restarts with the person's pass",
                1, remediationStore.get(PR).getPassCount());
        assertFalse("the cap-reached flag clears", remediationStore.get(PR).isNotified());

        String personJob = ((CodingAgentJobFactory) server.queued.get(0)).getTaskId();
        remediationStore.completeJob(personJob, WORKSTREAM_ID, "fix/some-branch", "c-person", true);
        endpoint.completeJob(WORKSTREAM_ID, JobCompletionEvent.success(personJob, "review"));
        HttpURLConnection next = postRemediationPassFor("c-person");
        assertEquals(200, next.getResponseCode());
        String nextResponse = readBody(next);
        assertFalse(nextResponse, nextResponse.contains("\"skipped\":true"));
        assertEquals("CI's next pass, on the person's pass's commit, dispatches", 2, server.queued.size());
        assertEquals("the loop's own commit continues the count the person restarted",
                2, remediationStore.get(PR).getPassCount());
    }

    /**
     * Records remediation passes on the workstream until the per-PR cap the
     * endpoint's guard uses is reached, each producing {@link #TRIGGER_COMMIT},
     * so a pass on that commit is the loop's own.
     *
     * @return the cap
     */
    private int fillTheCap() {
        int budget = RemediationBudgetGuard.budgetFromEnv();
        for (int i = 0; i < budget; i++) {
            String jobId = "pass-" + i;
            remediationStore.evaluateSubmission(PR, budget, TRIGGER_COMMIT);
            remediationStore.registerJob(jobId, PR);
            remediationStore.completeJob(jobId, WORKSTREAM_ID, "fix/some-branch", TRIGGER_COMMIT, true);
        }
        return budget;
    }

    /**
     * The body {@code /flowtree review} submits: a remediation pass on
     * {@link #TRIGGER_COMMIT} whose {@code submittedBy} names the Slack command.
     *
     * @return the request body
     */
    private static String personReviewBody() {
        return "{\"prompt\":\"Review branch changes.\",\"workstreamId\":\"" + WORKSTREAM_ID + "\","
                + "\"remediationPass\":true,\"triggerCommit\":\"" + TRIGGER_COMMIT + "\","
                + "\"description\":\"Review branch changes (/flowtree review)\","
                + "\"submittedBy\":\"slack:/flowtree review\"}";
    }

    /**
     * Posts a remediation-pass submission for the registered workstream.
     *
     * @return the open connection
     * @throws IOException if the request cannot be sent
     */
    private HttpURLConnection postRemediationPass() throws IOException {
        return postRemediationPassFor(TRIGGER_COMMIT);
    }

    /**
     * Posts a remediation-pass submission for the registered workstream on a commit.
     *
     * @param commit the triggering commit
     * @return the open connection
     * @throws IOException if the request cannot be sent
     */
    private HttpURLConnection postRemediationPassFor(String commit) throws IOException {
        return openPost("/api/submit",
                "{\"prompt\":\"Review branch changes.\",\"workstreamId\":\"" + WORKSTREAM_ID + "\","
                + "\"remediationPass\":true,\"triggerCommit\":\"" + commit + "\","
                + "\"description\":\"Review branch changes\"}");
    }
}
