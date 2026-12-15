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
import io.flowtree.jobs.BranchPullRequests;
import io.flowtree.jobs.CiPromptScript;
import io.flowtree.jobs.CodingAgentJobFactory;
import io.flowtree.slack.SlackListener;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.slack.StandardJob;
import io.flowtree.slack.StandardJobs;
import io.flowtree.workstream.Workstream;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests the {@code /flowtree review} standard job end to end: the Slack command
 * renders CI's own review prompt and submits it through the endpoint's
 * {@code /api/submit} path, so the per-PR remediation cap and the
 * one-job-in-flight rule refuse it with a reply saying why.
 */
public class StandardJobSubmitTest extends FlowTreeApiSubmitTestBase {

    /** The workstream the command runs for. */
    private static final String WORKSTREAM_ID = "ws-standard-job";

    /** The workstream's channel. */
    private static final String CHANNEL = "C_STANDARD";

    /** The workstream's branch. */
    private static final String BRANCH = "feature/standard-jobs";

    /** The head commit of the branch's open pull request, as the test lookup reports it. */
    private static final String HEAD = "0123456789abcdef0123456789abcdef01234567";

    /** The link the test notifier gives every job thread. */
    private static final String THREAD_LINK = "https://slack.example/archives/" + CHANNEL + "/p1";

    /** Captures the factories the endpoint queues. */
    private QueueCapturingServer server;

    /** The listener whose slash commands are under test. */
    private SlackListener listener;

    /** Job statistics shared by the endpoint and the listener. */
    private JobStatsStore statsStore;

    /** The per-PR remediation records. */
    private RemediationStateStore remediationStore;

    /** Replies sent by the most recent command. */
    private final List<String> replies = new ArrayList<>();

    /** Wires the stores, a capturing server and a listener bound to one workstream. */
    @Before
    public void wire() throws IOException {
        File dir = Files.createTempDirectory("standard-job").toFile();
        statsStore = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        statsStore.initialize();
        endpoint.setStatsStore(statsStore);
        remediationStore = new RemediationStateStore(new File(dir, "remediation").getAbsolutePath());
        remediationStore.initialize();
        endpoint.setRemediationStore(remediationStore);
        server = new QueueCapturingServer();
        endpoint.setServer(server);

        Workstream ws = new Workstream(WORKSTREAM_ID, CHANNEL, "#standard");
        ws.setDefaultBranch(BRANCH);
        ws.setBaseBranch("master");
        ws.setGitUserName("Test User");
        ws.setGitUserEmail("test@example.com");
        notifier.registerWorkstream(ws);

        SlackNotifier listenerNotifier = new SlackNotifier(null) {
            @Override
            public String getJobThreadPermalink(String channelId, String jobId) {
                return THREAD_LINK;
            }
        };
        listenerNotifier.setStatsStore(statsStore);
        listenerNotifier.registerWorkstream(ws);
        listener = new SlackListener(listenerNotifier);
        listener.registerWorkstream(ws);
        listener.setStandardJobs(StandardJobs.standard(CiPromptScript.defaultDirectory()));
        endpoint.setListener(listener);
        listener.setSubmissionPath(new StandardJob.SubmissionPath() {
            @Override
            public String submit(String requestJson) {
                return endpoint.submit(requestJson);
            }

            @Override
            public String pullRequestHead(String repoUrl, String branch) {
                return BRANCH.equals(branch) ? HEAD : null;
            }
        });
    }

    /** Closes the stores. */
    @After
    public void closeStores() {
        if (remediationStore != null) remediationStore.close();
        if (statsStore != null) statsStore.close();
    }

    /**
     * Runs a {@code /flowtree} command and returns its single reply.
     *
     * @param command   the text after {@code /flowtree}
     * @param channelId the invoking channel
     * @return the reply
     */
    private String run(String command, String channelId) {
        replies.clear();
        listener.handleSlashCommand(command, channelId, "#channel", replies::add);
        assertEquals("one reply to " + command, 1, replies.size());
        return replies.get(0);
    }

    /** Returns the prompt of the only queued job. */
    private String queuedPrompt() {
        assertEquals("one job is queued", 1, server.queued.size());
        List<String> prompts = ((CodingAgentJobFactory) server.queued.get(0)).getPrompts();
        assertEquals(1, prompts.size());
        return prompts.get(0);
    }

    /** Renders CI's review prompt for the test branch exactly as CI's builder does. */
    private static String ciReviewPrompt() throws IOException {
        Map<String, String> env = new HashMap<>();
        env.put("BRANCH", BRANCH);
        env.put("BASE_BRANCH", "master");
        env.put("COMMIT_SHA", "HEAD");
        return new CiPromptScript(CiPromptScript.defaultDirectory(), "build-review-prompt.sh").render(env);
    }

    /**
     * {@code /flowtree review} queues one review job whose prompt is CI's own
     * review prompt, extended to every review thread, counted as a remediation
     * pass, and the reply names the job and links its thread.
     */
    @Test(timeout = 60000)
    public void reviewQueuesTheCiReviewPrompt() throws IOException {
        String reply = run("review", CHANNEL);

        String prompt = queuedPrompt();
        assertTrue("the prompt carries CI's review prompt verbatim", prompt.contains(ciReviewPrompt().trim()));
        assertTrue(prompt, prompt.contains("companion pull requests in dependent repositories"));
        assertTrue("the review-feedback completion gate applies",
                BranchPullRequests.asksForReviewFeedback(prompt));
        assertFalse("no extra instructions were given", prompt.contains("Additional instructions"));

        CodingAgentJobFactory factory = (CodingAgentJobFactory) server.queued.get(0);
        assertEquals(StandardJobs.REVIEW_DESCRIPTION, factory.getDescription());
        assertEquals(BRANCH, factory.getTargetBranch());
        assertEquals("the review counts against the per-PR cap",
                1, remediationStore.get(WORKSTREAM_ID).getPassCount());
        Assert.assertEquals("the review is recorded against the pull request's head",
                HEAD, remediationStore.get(WORKSTREAM_ID).getLastDispatchedCommit());

        assertTrue(reply, reply.contains(factory.getTaskId()));
        assertTrue(reply, reply.contains("<" + THREAD_LINK + "|job thread>"));
    }

    /** Text after {@code review} is appended to the standard prompt, after CI's own. */
    @Test(timeout = 60000)
    public void extraInstructionsAreAppended() throws IOException {
        run("review Focus on the retry logic in the uploader.", CHANNEL);

        String prompt = queuedPrompt();
        int ci = prompt.indexOf(ciReviewPrompt().trim());
        int extra = prompt.indexOf("Focus on the retry logic in the uploader.");
        assertTrue("CI's prompt is present", ci >= 0);
        assertTrue("the instructions follow CI's prompt", extra > ci);
        assertTrue(prompt, prompt.contains("Additional instructions from the person who requested this job"));
    }

    /**
     * Once remediation passes have spent the per-PR cap on the pull request's
     * head, the review is refused, the reply says why, and nothing is queued.
     */
    @Test(timeout = 60000)
    public void capRefusalIsReported() {
        int budget = RemediationBudgetGuard.budgetFromEnv();
        for (int i = 0; i < budget; i++) {
            String jobId = "pass-" + i;
            remediationStore.evaluateSubmission(WORKSTREAM_ID, budget, HEAD);
            remediationStore.registerJob(jobId, WORKSTREAM_ID);
            remediationStore.completeJob(jobId, WORKSTREAM_ID, BRANCH, HEAD, true);
        }

        String reply = run("review", CHANNEL);

        assertTrue(reply, reply.contains("was not submitted"));
        assertTrue(reply, reply.contains("Per-PR remediation cap of " + budget));
        assertTrue("nothing is queued once the cap refuses", server.queued.isEmpty());
    }

    /** A second review while the first is still waiting for a worker is refused, naming the job. */
    @Test(timeout = 60000)
    public void reviewIsRefusedWhileAJobIsInFlight() {
        run("review", CHANNEL);
        String first = ((CodingAgentJobFactory) server.queued.get(0)).getTaskId();

        String reply = run("review", CHANNEL);

        assertTrue(reply, reply.contains("already has a job in flight"));
        assertTrue(reply, reply.contains(first));
        assertEquals("only the first review is queued", 1, server.queued.size());
    }

    /** A running job blocks the review the same way a pending one does. */
    @Test(timeout = 60000)
    public void reviewIsRefusedWhileAJobIsRunning() {
        statsStore.recordJobSubmitted("job-running", WORKSTREAM_ID, "Earlier work", "test", null, Instant.now());
        statsStore.recordJobStarted("job-running", WORKSTREAM_ID, "Earlier work", "node-1", Instant.now());

        String reply = run("review", CHANNEL);

        assertTrue(reply, reply.contains("`job-running` running"));
        assertTrue(server.queued.isEmpty());
    }

    /** When CI's builder cannot run, nothing is submitted and the reply says so. */
    @Test(timeout = 60000)
    public void missingBuilderSubmitsNothing() throws IOException {
        Path empty = Files.createTempDirectory("no-prompts");
        listener.setStandardJobs(StandardJobs.standard(empty));

        String reply = run("review", CHANNEL);

        assertTrue(reply, reply.contains("prompt could not be built"));
        assertTrue(server.queued.isEmpty());
    }

    /** In a channel with no workstream the review says it needs one, and the help lists it. */
    @Test(timeout = 60000)
    public void reviewNeedsAWorkstreamAndIsInTheHelp() {
        String reply = run("review", "C_NONE");
        assertTrue(reply, reply.contains("No workstream configured"));
        assertTrue(server.queued.isEmpty());

        String help = run("help", "C_NONE");
        assertTrue(help, help.contains("`/flowtree review [instructions]`"));
    }
}
