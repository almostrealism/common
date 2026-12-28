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
import io.flowtree.jobs.BranchPullRequests;
import io.flowtree.controller.CiPromptScript;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests the {@code /flowtree review} standard job end to end: the Slack command
 * renders CI's own review prompt and submits it through the endpoint's
 * {@code /api/submit} path, so the one-job-in-flight rule refuses it with a
 * reply saying why, while the per-PR remediation cap, which pauses auto-dispatch
 * pending a person, never refuses it and is reset by it.
 */
public class StandardJobSubmitTest extends FlowTreeApiSubmitTestBase {

    /** The workstream the command runs for. */
    private static final String WORKSTREAM_ID = "ws-standard-job";
    /** The pull request of the workstream's own repository. */
    private static final RemediationTarget PR = new RemediationTarget(WORKSTREAM_ID, null);

    /** The workstream's channel. */
    private static final String CHANNEL = "C_STANDARD";

    /** The workstream's branch. */
    private static final String BRANCH = "feature/standard-jobs";

    /** The workstream's repository, where the branch's pull request is looked up. */
    private static final String REPO_URL = "https://github.com/example/standard-jobs.git";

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

    /**
     * Runs standard-job submissions; the caller's thread, so a command's reply
     * has arrived when {@code handleSlashCommand} returns, unless a test
     * replaces it to observe the hand-off.
     */
    private Executor submitter = Runnable::run;

    /** Wires the stores, a capturing server and a listener bound to one workstream. */
    @Before
    public void wire() throws IOException {
        File dir = Files.createTempDirectory("standard-job").toFile();
        statsStore = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        statsStore.initialize();
        endpoint.setStatsStore(statsStore);
        notifier.setStatsStore(statsStore);
        remediationStore = new RemediationStateStore(new File(dir, "remediation").getAbsolutePath());
        remediationStore.initialize();
        endpoint.setRemediationStore(remediationStore);
        server = new QueueCapturingServer();
        endpoint.setServer(server);

        Workstream ws = new Workstream(WORKSTREAM_ID, CHANNEL, "#standard");
        ws.setDefaultBranch(BRANCH);
        ws.setBaseBranch("master");
        ws.setRepoUrl(REPO_URL);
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
        listener.setStandardJobs(StandardJobs.standard(CiPromptScript.defaultDirectory(), submitter));
        endpoint.setListener(listener);
        listener.setSubmissionPath(new StandardJob.SubmissionPath() {
            @Override
            public String submit(String requestJson) {
                return endpoint.submit(requestJson);
            }

            @Override
            public String pullRequestHead(String repoUrl, String branch) {
                return REPO_URL.equals(repoUrl) && BRANCH.equals(branch) ? HEAD : null;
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

    /**
     * Renders CI's review prompt for the test branch exactly as CI's builder
     * does, for the pull request's head commit.
     */
    private static String ciReviewPrompt() throws IOException {
        Map<String, String> env = new HashMap<>();
        env.put("BRANCH", BRANCH);
        env.put("BASE_BRANCH", "master");
        env.put("COMMIT_SHA", HEAD);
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
        assertTrue("the prompt names the pull request's head commit", prompt.contains("(commit " + HEAD + ")"));
        assertFalse("the prompt does not name a symbolic commit", prompt.contains("(commit HEAD)"));
        assertTrue(prompt, prompt.contains("companion pull requests in dependent repositories"));
        assertTrue("the review-feedback completion gate applies",
                BranchPullRequests.asksForReviewFeedback(prompt));
        assertFalse("no extra instructions were given", prompt.contains("Additional instructions"));

        CodingAgentJobFactory factory = (CodingAgentJobFactory) server.queued.get(0);
        assertEquals(StandardJobs.REVIEW_DESCRIPTION, factory.getDescription());
        assertEquals(BRANCH, factory.getTargetBranch());
        assertEquals("the review is recorded as a remediation pass",
                1, remediationStore.get(PR).getPassCount());
        Assert.assertEquals("the review is recorded against the pull request's head",
                HEAD, remediationStore.get(PR).getLastDispatchedCommit());

        assertTrue(reply, reply.contains(factory.getTaskId()));
        assertTrue(reply, reply.contains("<" + THREAD_LINK + "|job thread>"));
    }

    /**
     * A prompt rendered with no known commit names the branch's {@code HEAD},
     * and one rendered for a commit names that commit.
     */
    @Test(timeout = 60000)
    public void promptNamesTheCommitUnderReview() throws IOException {
        StandardJob review = StandardJobs.standard(CiPromptScript.defaultDirectory(), submitter)
                .get(StandardJobs.REVIEW);
        Workstream ws = new Workstream(WORKSTREAM_ID, CHANNEL, "#standard");
        ws.setDefaultBranch(BRANCH);

        String symbolic = review.prompt(ws, null, null);
        assertTrue(symbolic, symbolic.contains("(commit HEAD)"));
        String empty = review.prompt(ws, "", null);
        assertTrue(empty, empty.contains("(commit HEAD)"));
        String pinned = review.prompt(ws, HEAD, null);
        assertTrue(pinned, pinned.contains("(commit " + HEAD + ")"));
        assertFalse(pinned, pinned.contains("(commit HEAD)"));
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
     * head and auto-dispatch is paused, the review a person requests is still
     * submitted: it is the person the cap waits for. It resets the count and the
     * cap-reached flag, so CI's next pass dispatches again.
     */
    @Test(timeout = 60000)
    public void reviewAtTheCapIsSubmittedAndResetsTheCount() {
        int budget = RemediationBudgetGuard.budgetFromEnv();
        for (int i = 0; i < budget; i++) {
            String jobId = "pass-" + i;
            remediationStore.evaluateSubmission(PR, budget, HEAD);
            remediationStore.registerJob(jobId, PR);
            remediationStore.completeJob(jobId, WORKSTREAM_ID, BRANCH, HEAD, true);
        }
        assertTrue("the cap is reached on the head",
                remediationStore.get(PR).budgetExhausted(budget));
        assertTrue(remediationStore.markNotified(PR));

        String reply = run("review", CHANNEL);

        assertTrue(reply, reply.startsWith(":rocket: Submitted"));
        assertFalse(reply, reply.contains("remediation cap"));
        assertEquals("the review is queued at the cap", 1, server.queued.size());
        assertTrue(reply, reply.contains(((CodingAgentJobFactory) server.queued.get(0)).getTaskId()));
        assertEquals("the count restarts with the requested review",
                1, remediationStore.get(PR).getPassCount());
        assertFalse("the cap-reached flag clears", remediationStore.get(PR).isNotified());
        assertFalse("auto-dispatch can resume",
                remediationStore.get(PR).budgetExhausted(budget));
    }

    /**
     * A second review while the first is still waiting for a worker is refused
     * by the submission path's branch gate, naming the job.
     */
    @Test(timeout = 60000)
    public void reviewIsRefusedWhileAJobIsInFlight() {
        run("review", CHANNEL);
        String first = ((CodingAgentJobFactory) server.queued.get(0)).getTaskId();

        String reply = run("review", CHANNEL);

        assertTrue(reply, reply.contains("work is already in flight on it"));
        assertTrue(reply, reply.contains(first));
        assertEquals("only the first review is queued", 1, server.queued.size());
    }

    /** A running job blocks the review the same way a pending one does. */
    @Test(timeout = 60000)
    public void reviewIsRefusedWhileAJobIsRunning() {
        statsStore.recordJobSubmitted("job-running", WORKSTREAM_ID, "Earlier work", "test", null, Instant.now(), null, null);
        statsStore.recordJobStarted("job-running", WORKSTREAM_ID, "Earlier work", "node-1", Instant.now());

        String reply = run("review", CHANNEL);

        assertTrue(reply, reply.contains("job job-running on workstream " + WORKSTREAM_ID));
        assertTrue(server.queued.isEmpty());
    }

    /** When CI's builder cannot run, nothing is submitted and the reply says so. */
    @Test(timeout = 60000)
    public void missingBuilderSubmitsNothing() throws IOException {
        Path empty = Files.createTempDirectory("no-prompts");
        listener.setStandardJobs(StandardJobs.standard(empty, submitter));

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
        assertTrue("the help says the review works while auto-dispatch is paused: " + help,
                help.contains("Works even when the remediation cap has paused auto-dispatch"));
    }

    /**
     * A review whose branch has no open pull request is refused before
     * anything is rendered or submitted: a remediation pass with no head
     * commit would escape the per-PR cap.
     */
    @Test(timeout = 60000)
    public void reviewWithoutAPullRequestIsRefused() {
        Workstream other = new Workstream("ws-no-pr", "C_NO_PR", "#no-pr");
        other.setDefaultBranch("feature/no-pull-request");
        other.setBaseBranch("master");
        other.setRepoUrl(REPO_URL);
        listener.registerWorkstream(other);

        String reply = run("review", "C_NO_PR");

        assertTrue(reply, reply.contains("was not submitted"));
        assertTrue(reply, reply.contains("no open pull request was found for `feature/no-pull-request`"));
        assertTrue("nothing is queued without a pull request head", server.queued.isEmpty());
        assertEquals("no remediation pass is counted", 0,
                remediationStore.get(new RemediationTarget("ws-no-pr", null)).getPassCount());
    }

    /**
     * A review for a workstream with no repository URL, as one set up from a
     * local working directory has, is refused naming that cause rather than a
     * missing pull request, and the pull request is never looked up.
     */
    @Test(timeout = 60000)
    public void reviewWithoutARepositoryUrlIsRefused() {
        Workstream local = new Workstream("ws-local", "C_LOCAL", "#local");
        local.setDefaultBranch(BRANCH);
        local.setBaseBranch("master");
        listener.registerWorkstream(local);

        String reply = run("review", "C_LOCAL");

        assertTrue(reply, reply.contains("was not submitted"));
        assertTrue(reply, reply.contains("this workstream has no repository URL"));
        assertTrue(reply, reply.contains("`/flowtree setup <repo-url> " + BRANCH + "`"));
        assertFalse(reply, reply.contains("no open pull request"));
        assertTrue("nothing is queued without a repository", server.queued.isEmpty());
        assertEquals("no remediation pass is counted", 0,
                remediationStore.get(new RemediationTarget("ws-local", null)).getPassCount());
    }

    /**
     * The slash-command handler only hands the submission to the submitter
     * and returns, so the controller can acknowledge the command to Slack
     * before the prompt builder, the pull-request lookup and the submit run.
     */
    @Test(timeout = 60000)
    public void reviewIsSubmittedAfterTheHandlerReturns() {
        List<Runnable> handedOff = new ArrayList<>();
        submitter = handedOff::add;
        listener.setStandardJobs(StandardJobs.standard(CiPromptScript.defaultDirectory(), submitter));

        listener.handleSlashCommand("review", CHANNEL, "#channel", replies::add);

        assertTrue("no reply before the submission runs: " + replies, replies.isEmpty());
        assertTrue("nothing is queued before the submission runs", server.queued.isEmpty());
        assertEquals("one submission is handed off", 1, handedOff.size());

        handedOff.get(0).run();

        assertEquals(1, replies.size());
        assertTrue(replies.get(0), replies.get(0).startsWith(":rocket: Submitted"));
        assertEquals(1, server.queued.size());
    }

    /**
     * Two reviews requested at the same moment on the production submitter
     * queue exactly one job: the workstream's reservation or the submission
     * path's branch gate refuses the second.
     */
    @Test(timeout = 60000)
    public void concurrentReviewsQueueOneJob() throws InterruptedException {
        listener.setStandardJobs(StandardJobs.standard(CiPromptScript.defaultDirectory(),
                StandardJobs.daemonSubmitter()));
        List<String> concurrentReplies = new ArrayList<>();
        CountDownLatch answered = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> requesters = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Thread requester = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                listener.handleSlashCommand("review", CHANNEL, "#channel", text -> {
                    synchronized (concurrentReplies) {
                        concurrentReplies.add(text);
                    }
                    answered.countDown();
                });
            });
            requesters.add(requester);
            requester.start();
        }
        start.countDown();
        for (Thread requester : requesters) requester.join();

        assertTrue("both requests are answered", answered.await(50, TimeUnit.SECONDS));
        assertEquals("exactly one review is queued", 1, server.queued.size());
        String refusal = null;
        synchronized (concurrentReplies) {
            for (String reply : concurrentReplies) {
                if (reply.contains("work is already in flight on it")
                        || reply.contains("already being submitted")) {
                    refusal = reply;
                }
            }
        }
        assertNotNull("the second request is refused: " + concurrentReplies, refusal);
        assertTrue(refusal, refusal.contains("was not submitted"));
    }

    /**
     * While one request for a workstream waits on the submitter, further
     * requests for it are refused at once rather than queued behind it, so the
     * submitter never holds more than one request per workstream; once that
     * submission finishes the workstream accepts requests again.
     */
    @Test(timeout = 60000)
    public void requestsForAWaitingWorkstreamAreNotQueued() {
        List<Runnable> handedOff = new ArrayList<>();
        submitter = handedOff::add;
        listener.setStandardJobs(StandardJobs.standard(CiPromptScript.defaultDirectory(), submitter));

        listener.handleSlashCommand("review", CHANNEL, "#channel", replies::add);
        for (int i = 0; i < 5; i++) {
            String reply = run("review", CHANNEL);
            assertTrue(reply, reply.contains("was not submitted"));
            assertTrue(reply, reply.contains("already being submitted"));
        }
        assertEquals("only the first request is handed off", 1, handedOff.size());
        assertTrue("nothing is queued before the submission runs", server.queued.isEmpty());

        replies.clear();
        handedOff.get(0).run();
        assertEquals(1, replies.size());
        assertTrue(replies.get(0), replies.get(0).startsWith(":rocket: Submitted"));

        replies.clear();
        listener.handleSlashCommand("review", CHANNEL, "#channel", replies::add);
        assertTrue("the released workstream is not refused: " + replies, replies.isEmpty());
        assertEquals("the released workstream hands off again", 2, handedOff.size());
    }

    /**
     * A reservation is per workstream: a request waiting for one workstream
     * does not refuse a request for another.
     */
    @Test(timeout = 60000)
    public void aWaitingWorkstreamDoesNotBlockAnother() {
        List<Runnable> handedOff = new ArrayList<>();
        submitter = handedOff::add;
        listener.setStandardJobs(StandardJobs.standard(CiPromptScript.defaultDirectory(), submitter));
        Workstream other = new Workstream("ws-other", "C_OTHER", "#other");
        other.setDefaultBranch(BRANCH);
        other.setBaseBranch("master");
        other.setRepoUrl(REPO_URL);
        listener.registerWorkstream(other);

        listener.handleSlashCommand("review", CHANNEL, "#channel", replies::add);
        listener.handleSlashCommand("review", "C_OTHER", "#other", replies::add);

        assertTrue("neither request is refused: " + replies, replies.isEmpty());
        assertEquals("both requests are handed off", 2, handedOff.size());
    }

    /**
     * On the production submitter a submission that is stuck for one workstream
     * (here its pull-request lookup blocks) does not delay another workstream's:
     * the second is submitted and answered while the first is still waiting.
     */
    @Test(timeout = 60000)
    public void aSlowSubmissionDoesNotDelayAnotherWorkstream() throws InterruptedException {
        String otherRepo = "https://github.com/example/other.git";
        Workstream other = new Workstream("ws-other", "C_OTHER", "#other");
        other.setDefaultBranch(BRANCH);
        other.setBaseBranch("master");
        other.setRepoUrl(otherRepo);
        other.setGitUserName("Test User");
        other.setGitUserEmail("test@example.com");
        notifier.registerWorkstream(other);
        listener.registerWorkstream(other);

        CountDownLatch lookupStarted = new CountDownLatch(1);
        CountDownLatch releaseLookup = new CountDownLatch(1);
        listener.setSubmissionPath(new StandardJob.SubmissionPath() {
            @Override
            public String submit(String requestJson) {
                return endpoint.submit(requestJson);
            }

            @Override
            public String pullRequestHead(String repoUrl, String branch) {
                if (REPO_URL.equals(repoUrl)) {
                    lookupStarted.countDown();
                    try {
                        releaseLookup.await(50, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return HEAD;
            }
        });
        listener.setStandardJobs(StandardJobs.standard(CiPromptScript.defaultDirectory(),
                StandardJobs.daemonSubmitter()));

        List<String> slowReplies = new ArrayList<>();
        CountDownLatch slowAnswered = new CountDownLatch(1);
        listener.handleSlashCommand("review", CHANNEL, "#channel", text -> {
            synchronized (slowReplies) {
                slowReplies.add(text);
            }
            slowAnswered.countDown();
        });
        assertTrue("the slow lookup starts", lookupStarted.await(20, TimeUnit.SECONDS));

        List<String> otherReplies = new ArrayList<>();
        CountDownLatch otherAnswered = new CountDownLatch(1);
        listener.handleSlashCommand("review", "C_OTHER", "#other", text -> {
            synchronized (otherReplies) {
                otherReplies.add(text);
            }
            otherAnswered.countDown();
        });
        try {
            assertTrue("the other workstream is answered while the first is stuck",
                    otherAnswered.await(40, TimeUnit.SECONDS));
            synchronized (otherReplies) {
                assertTrue(otherReplies.toString(), otherReplies.get(0).startsWith(":rocket: Submitted"));
            }
            synchronized (slowReplies) {
                assertTrue("the stuck workstream has no reply yet: " + slowReplies, slowReplies.isEmpty());
            }
        } finally {
            releaseLookup.countDown();
        }

        assertTrue("the stuck workstream is answered once released", slowAnswered.await(40, TimeUnit.SECONDS));
        assertEquals("both reviews are queued", 2, server.queued.size());
    }

    /**
     * A request whose submission fails still releases its workstream, so the
     * failure does not leave the workstream refusing every later request.
     */
    @Test(timeout = 60000)
    public void aFailedSubmissionReleasesTheWorkstream() {
        listener.setSubmissionPath(new StandardJob.SubmissionPath() {
            @Override
            public String submit(String requestJson) {
                throw new IllegalStateException("submission exploded");
            }

            @Override
            public String pullRequestHead(String repoUrl, String branch) {
                return HEAD;
            }
        });

        String failed = run("review", CHANNEL);
        assertTrue(failed, failed.contains("failed: submission exploded"));

        String retried = run("review", CHANNEL);
        assertFalse(retried, retried.contains("already being submitted"));
        assertTrue(retried, retried.contains("failed: submission exploded"));
    }
}
