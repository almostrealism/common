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
import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.BranchQueueStore;
import io.flowtree.controller.JobStateUnavailableException;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.controller.QueuedJob;
import io.flowtree.jobs.CodingAgentJobFactory;
import io.flowtree.jobs.JobCompletionEvent;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * End-to-end tests, over HTTP, of each branch's queue ({@link BranchQueue}):
 * jobs submitted with {@code queueOnBranch} run after the branch's in-flight
 * work, one at a time and in submission order, never beside another job; a
 * failure, block or loss ahead holds the queue unless the submission chose to
 * run anyway; the queue survives a controller restart; a queued job is not a
 * pending or lost job; and only an explicit withdrawal or release changes it.
 *
 * <p>Every test checks the central property after each step: at no moment are
 * two jobs of the branch in flight (pending or running) unless one was
 * submitted with {@code concurrentOnBranch}.</p>
 */
public class BranchQueueEndpointTest extends FlowTreeApiSubmitTestBase {

    /** The workstream every test submits to. */
    private static final String WORKSTREAM_ID = "ws-branch-queue";

    /** The repository the workstream tracks. */
    private static final String REPO = "https://github.com/example-org/example-repo.git";

    /** A repository the workstream lists as a dependent in the tests of shared dependent checkouts. */
    private static final String DEPENDENT_REPO = "https://github.com/example-org/dependent-repo.git";

    /** The branch the workstream commits to. */
    private static final String BRANCH = "project/branch-queue";

    /** Server that captures the factories the endpoint dispatches. */
    private QueueCapturingServer server;
    /** Stats store backing the endpoint's job records, which also captures the trigger reasons recorded. */
    private TriggerRecordingStore stats;
    /** The controller's data directory, kept across a simulated restart. */
    private File dataDir;

    /**
     * Wires a capturing server, a stats store and a data directory, and
     * registers the workstream.
     *
     * @throws IOException if the data directory cannot be created
     */
    @Before
    public void attach() throws IOException {
        dataDir = Files.createTempDirectory("branch-queue").toFile();
        dataDir.deleteOnExit();
        stats = new TriggerRecordingStore(new File(dataDir, "stats").getAbsolutePath());
        stats.initialize();
        server = new QueueCapturingServer();
        wire(endpoint, notifier);
    }

    /** Closes the stats store. */
    @After
    public void closeStats() {
        stats.close();
    }

    /**
     * Two jobs queued behind a running job start one after another, in the
     * order they were submitted, each only when the one ahead has ended, and the
     * second waits on the job the first became.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queuedJobsRunInOrderOneAtATime() throws IOException {
        String first = submit("first", "");
        String second = queueId(submit("second", queue()));
        String third = queueId(submit("third", queue()));
        Assert.assertEquals("only the first job runs", 1, server.queued.size());
        assertEntry(second, "QUEUED", 1);
        assertEntry(third, "QUEUED", 2);
        Assert.assertEquals(first, field(entry(second), "behindJobId"));

        String secondJob = finish(first, JobCompletionEvent.Status.SUCCESS);
        Assert.assertEquals(List.of("first", "second"), prompts());
        Assert.assertEquals(secondJob, field(entry(second), "startedJobId"));
        assertEntry(third, "QUEUED", 1);
        Assert.assertEquals("the third waits on the job the second became", secondJob,
                field(entry(third), "behindJobId"));

        finish(secondJob, JobCompletionEvent.Status.SUCCESS);
        Assert.assertEquals(List.of("first", "second", "third"), prompts());
    }

    /**
     * Twelve submissions racing to queue on an idle branch: exactly one starts
     * and the others are queued at distinct positions; then each queued job
     * starts only after the one before it ends, in the order the controller
     * accepted them, and never beside another.
     *
     * @throws Exception if a request or a racing thread fails
     */
    @Test(timeout = 120000)
    public void concurrentQueueSubmissionsNeverOverlap() throws Exception {
        int submitters = 12;
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(submitters);
        List<Future<String>> replies = new ArrayList<>();
        try {
            for (int i = 0; i < submitters; i++) {
                String prompt = "racer-" + i;
                Callable<String> racer = () -> {
                    go.await();
                    return submit(prompt, queue());
                };
                replies.add(pool.submit(racer));
            }
            go.countDown();
            List<Integer> positions = new ArrayList<>();
            for (Future<String> reply : replies) {
                String body = reply.get();
                if (body.contains("\"queued\":true")) {
                    positions.add(JsonFieldExtractor.extractInt(body, "position"));
                }
            }
            Assert.assertEquals("exactly one starts at once", 1, server.queued.size());
            positions.sort(Integer::compareTo);
            List<Integer> expected = new ArrayList<>();
            for (int i = 1; i < submitters; i++) expected.add(i);
            Assert.assertEquals("the others queue at distinct positions", expected, positions);
        } finally {
            pool.shutdownNow();
        }

        List<String> order = new ArrayList<>();
        String job = server.queued.get(0).getTaskId();
        for (int started = 1; started < submitters; started++) {
            List<String> waiting = waitingQueueIds();
            String next = waiting.get(0);
            job = finish(job, JobCompletionEvent.Status.SUCCESS);
            Assert.assertEquals("the head of the queue started", job, field(entry(next), "startedJobId"));
            order.add(next);
        }
        Assert.assertEquals("every submission ran exactly once", submitters, server.queued.size());
        Assert.assertEquals(submitters - 1, order.stream().distinct().count());
    }

    /**
     * A review CI dispatches to the branch while the queue is working through it
     * (one queued job running, another waiting) is ordered behind them rather
     * than run beside, and it is answered as queued and skipped-for-now so the
     * submitter knows no job started.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void ciReviewBetweenQueuedJobsIsOrdered() throws IOException {
        submit("first", queue());
        String second = queueId(submit("second", queue()));
        String review = submit("review", ",\"automated\":true");
        Assert.assertTrue(review, review.contains("\"queued\":true"));
        Assert.assertTrue(review, review.contains("\"skipped\":true"));
        Assert.assertEquals("the review does not start beside the running job", 1, server.queued.size());
        assertEntry(queueId(review), "QUEUED", 2);
        Assert.assertEquals(second, field(entry(queueId(review)), "behindQueueId"));

        String secondJob = finish(server.queued.get(0).getTaskId(), JobCompletionEvent.Status.SUCCESS);
        String another = submit("review-again", ",\"automated\":true");
        Assert.assertTrue("a review arriving while a queued job runs is still ordered",
                another.contains("\"queued\":true"));

        finish(secondJob, JobCompletionEvent.Status.SUCCESS);
        Assert.assertEquals(List.of("first", "second", "review"), prompts());
    }

    /**
     * When the job ahead fails, the queued job does not start on the broken
     * branch: it is held with the reason, and it starts only when released, and
     * then only once the branch is free.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void failureAheadHoldsUntilReleased() throws IOException {
        String first = submit("first", "");
        String second = queueId(submit("second", queue()));
        String third = queueId(submit("third", queue()));

        finish(first, JobCompletionEvent.Status.FAILED);
        Assert.assertEquals("nothing starts behind a failure", 1, server.queued.size());
        String held = entry(second);
        Assert.assertEquals("HELD", field(held, "state"));
        Assert.assertTrue(held, field(held, "reason").contains("ended FAILED"));
        assertEntry(third, "QUEUED", 2);

        String released = post("/api/queue/" + second + "/release",
                "{\"requestedBy\":\"owner\",\"reason\":\"the failure is unrelated\"}", 200);
        Assert.assertTrue(released, released.contains("\"ok\":true"));
        Assert.assertTrue("the release records who asked", released.contains("\"changedBy\":\"owner\""));
        Assert.assertTrue(released, released.contains("the failure is unrelated"));
        Assert.assertEquals(List.of("first", "second"), prompts());
    }

    /**
     * A submission that chose {@code onAheadFailure=run} starts after a job
     * ahead that ended blocked, without being held.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void runAnywayStartsAfterABlockedJob() throws IOException {
        String first = submit("first", "");
        submit("second", queue() + ",\"onAheadFailure\":\"run\"");

        finish(first, JobCompletionEvent.Status.BLOCKED);
        Assert.assertEquals(List.of("first", "second"), prompts());
    }

    /**
     * A queue-started job that ends blocked and asked to continue on other Nodes
     * is re-run at once in its own turn, not queued behind the entry that waited
     * for it; that entry is not held for the blocked ending but waits on the
     * re-run, and starts when the re-run succeeds.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void blockedJobReRunTakesItsTurnAheadOfTheQueue() throws IOException {
        submit("first", queue());
        String second = queueId(submit("second", queue()));
        String first = server.queued.get(0).getTaskId();
        HttpURLConnection report = openPost("/api/workstreams/" + WORKSTREAM_ID + "/jobs/" + first + "/blocked",
                "{\"category\":\"missing_resource\",\"detail\":\"no Metal device\","
                        + "\"rerunRequiredLabels\":{\"platform\":\"macos\"}}");
        Assert.assertEquals(200, report.getResponseCode());

        String rerun = finish(first, JobCompletionEvent.Status.BLOCKED);
        Assert.assertNotNull("the blocked job is re-run at once", rerun);
        Assert.assertEquals(List.of("first", "first"), prompts());
        Assert.assertEquals(Map.of("platform", "macos"),
                ((CodingAgentJobFactory) server.queued.get(1)).getRequiredLabels());
        assertEntry(second, "QUEUED", 1);
        Assert.assertEquals("the waiting entry now waits on the re-run", rerun, field(entry(second), "behindJobId"));

        String secondJob = finish(rerun, JobCompletionEvent.Status.SUCCESS);
        Assert.assertNotNull("the waiting entry starts after the re-run", secondJob);
        Assert.assertEquals(List.of("first", "first", "second"), prompts());
        Assert.assertEquals(secondJob, field(entry(second), "startedJobId"));
    }

    /**
     * A blocked job's re-run never starts beside work that started on the branch
     * while the blocked job was ending, here on a companion workstream, when no
     * entry waits: it is queued behind that work and starts when that work ends,
     * even though that work did not succeed, because the re-run does not
     * continue it.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void blockedJobReRunWaitsForWorkStartedBesideIt() throws IOException {
        submit("first", queue());
        String first = server.queued.get(0).getTaskId();
        Workstream owner = companionWithJobInFlight();
        requestRerun(first);

        Assert.assertNull("the re-run does not start beside the companion's job",
                finish(first, JobCompletionEvent.Status.BLOCKED));
        Assert.assertEquals(List.of("first"), prompts());
        List<String> waiting = waitingQueueIds();
        Assert.assertEquals("the re-run is queued", 1, waiting.size());
        assertEntry(waiting.get(0), "QUEUED", 1);
        Assert.assertEquals("owner-job", field(entry(waiting.get(0)), "behindJobId"));

        endpoint.completeJob(owner.getWorkstreamId(),
                new JobCompletionEvent("owner-job", JobCompletionEvent.Status.FAILED, "done"));
        Assert.assertEquals("the re-run starts when the companion's job ends", List.of("first", "first"), prompts());
        Assert.assertEquals(Map.of("platform", "macos"),
                ((CodingAgentJobFactory) server.queued.get(1)).getRequiredLabels());
        Assert.assertEquals("STARTED", field(entry(waiting.get(0)), "state"));
    }

    /**
     * When work started beside a blocked job and entries wait on the branch,
     * the blocked job's re-run is queued at the head, ahead of those entries,
     * and the next entry then waits on the job the re-run became.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queuedReRunTakesTheHeadOfTheQueue() throws IOException {
        submit("first", queue());
        String second = queueId(submit("second", queue()));
        String first = server.queued.get(0).getTaskId();
        Workstream owner = companionWithJobInFlight();
        requestRerun(first);

        finish(first, JobCompletionEvent.Status.BLOCKED);
        Assert.assertEquals(List.of("first"), prompts());
        List<String> waiting = waitingQueueIds();
        Assert.assertEquals("the re-run is ahead of the waiting entry", 2, waiting.size());
        Assert.assertEquals(second, waiting.get(1));
        assertEntry(waiting.get(0), "QUEUED", 1);
        assertEntry(second, "QUEUED", 2);

        endpoint.completeJob(owner.getWorkstreamId(),
                new JobCompletionEvent("owner-job", JobCompletionEvent.Status.SUCCESS, "done"));
        Assert.assertEquals(List.of("first", "first"), prompts());
        String rerun = server.queued.get(1).getTaskId();
        Assert.assertEquals("the waiting entry now waits on the re-run", rerun, field(entry(second), "behindJobId"));

        finish(rerun, JobCompletionEvent.Status.SUCCESS);
        Assert.assertEquals(List.of("first", "first", "second"), prompts());
    }

    /**
     * A blocked job's re-run that waits in the queue for other work is recorded
     * with the {@link BlockedJobRerun#TRIGGER_REASON blocked_rerun} trigger
     * reason when the queue later starts it, as a re-run that starts at once
     * is. The entry carries the reason while it waits, and the ordinary entry
     * queued behind it carries none, so the job it becomes keeps the default.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queuedReRunStartsAsABlockedRerun() throws IOException {
        submit("first", queue());
        String second = queueId(submit("second", queue()));
        String first = server.queued.get(0).getTaskId();
        Workstream owner = companionWithJobInFlight();
        requestRerun(first);

        finish(first, JobCompletionEvent.Status.BLOCKED);
        String continuation = waitingQueueIds().get(0);
        Assert.assertEquals(BlockedJobRerun.TRIGGER_REASON, field(entry(continuation), "triggerReason"));
        Assert.assertNull("an ordinary entry carries no trigger reason", field(entry(second), "triggerReason"));
        Assert.assertTrue("nothing is recorded while the re-run waits: " + stats.reasons,
                stats.reasons.isEmpty());

        endpoint.completeJob(owner.getWorkstreamId(),
                new JobCompletionEvent("owner-job", JobCompletionEvent.Status.SUCCESS, "done"));
        String rerun = server.queued.get(1).getTaskId();
        Assert.assertEquals(rerun, field(entry(continuation), "startedJobId"));
        Assert.assertEquals(Map.of(rerun, BlockedJobRerun.TRIGGER_REASON), stats.reasons);

        String secondJob = finish(rerun, JobCompletionEvent.Status.SUCCESS);
        Assert.assertNotNull("the waiting entry starts after the re-run", secondJob);
        Assert.assertFalse("the ordinary entry's job keeps the default trigger reason",
                stats.reasons.containsKey(secondJob));
    }

    /**
     * A blocked job's re-run that starts at once is recorded with the
     * {@link BlockedJobRerun#TRIGGER_REASON blocked_rerun} trigger reason
     * exactly once, by {@link BlockedJobRerun}; the entry that waited for the
     * blocked job, and later starts behind the re-run, is recorded with none.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void immediateReRunIsRecordedOnce() throws IOException {
        submit("first", queue());
        submit("second", queue());
        String first = server.queued.get(0).getTaskId();
        requestRerun(first);

        String rerun = finish(first, JobCompletionEvent.Status.BLOCKED);
        Assert.assertNotNull("the blocked job is re-run at once", rerun);
        Assert.assertEquals(Map.of(rerun, BlockedJobRerun.TRIGGER_REASON), stats.reasons);
        Assert.assertEquals(1, stats.recorded);

        String secondJob = finish(rerun, JobCompletionEvent.Status.SUCCESS);
        Assert.assertNotNull(secondJob);
        Assert.assertEquals("the entry behind the re-run records no reason", 1, stats.recorded);
    }

    /**
     * A branch another workstream also commits to holds one job at a time: while
     * that workstream's job runs, a submission that asks for nothing is skipped
     * naming the job, and one that asks to queue is queued behind it and starts
     * when it ends, rather than being dropped.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void sharedBranchSkipsUnqueuedWorkAndQueuesQueuedWork() throws IOException {
        Workstream owner = companionWithJobInFlight();

        String plain = submit("plain", "");
        Assert.assertTrue(plain, JsonFieldExtractor.extractBoolean(plain, "skipped"));
        Assert.assertEquals(plain, "collision", field(plain, "refusal"));
        Assert.assertTrue(plain, plain.contains("owner-job"));
        String queued = queueId(submit("queued", queue()));
        Assert.assertTrue("nothing starts beside the other workstream's job", server.queued.isEmpty());
        Assert.assertEquals("owner-job", field(entry(queued), "behindJobId"));

        endpoint.completeJob(owner.getWorkstreamId(),
                new JobCompletionEvent("owner-job", JobCompletionEvent.Status.SUCCESS, "done"));
        Assert.assertEquals(List.of("queued"), prompts());
    }

    /**
     * A lost job of another workstream still holds a shared branch, since it can
     * still start: a submission that asks for nothing is skipped naming it.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void lostJobHoldsASharedBranch() throws IOException {
        Workstream owner = companionWithJobInFlight();
        endpoint.completeJob(owner.getWorkstreamId(),
                new JobCompletionEvent("owner-job", JobCompletionEvent.Status.SUCCESS, "done"));
        Instant longAgo = Instant.now().minus(PendingJob.DEFAULT_LOST_THRESHOLD.plus(Duration.ofHours(1)));
        stats.recordJobSubmitted("lost-job", owner.getWorkstreamId(), "never started", "ci", Map.of(), longAgo, null, null);

        String plain = submit("plain", "");
        Assert.assertEquals(plain, "collision", field(plain, "refusal"));
        Assert.assertTrue(plain, plain.contains("lost-job"));
        Assert.assertTrue("nothing starts beside the lost job", server.queued.isEmpty());
    }

    /**
     * A queued entry waits for a job of a workstream that shares the branch only
     * through one of the job's dependent checkouts: when another job ends, the
     * entry stays queued behind that job, and it starts once that job ends.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queuedEntryWaitsForAPeerOfADependentCheckout() throws IOException {
        notifier.getWorkstreams().get(WORKSTREAM_ID).setDependentRepos(List.of(DEPENDENT_REPO));
        Workstream peer = workstream("ws-branch-queue-peer", DEPENDENT_REPO);
        notifier.registerWorkstream(peer);
        stats.recordJobSubmitted("peer-job", peer.getWorkstreamId(), "peer work", "ci", Map.of(), Instant.now(), null, null);
        String queued = queueId(submit("queued", queue()));

        endpoint.completeJob(WORKSTREAM_ID,
                new JobCompletionEvent("unrelated-job", JobCompletionEvent.Status.SUCCESS, "done"));
        Assert.assertTrue("nothing starts beside the peer's job", server.queued.isEmpty());
        assertEntry(queued, "QUEUED", 1);
        Assert.assertEquals("peer-job", field(entry(queued), "behindJobId"));

        endpoint.completeJob(peer.getWorkstreamId(),
                new JobCompletionEvent("peer-job", JobCompletionEvent.Status.SUCCESS, "done"));
        Assert.assertEquals(List.of("queued"), prompts());
    }

    /**
     * An archived workstream whose last job still runs holds the branch of a
     * repository the job checks out as a dependent, as it does that of the
     * job's primary checkout.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void archivedPeerOfADependentCheckoutHoldsTheQueue() throws IOException {
        notifier.getWorkstreams().get(WORKSTREAM_ID).setDependentRepos(List.of(DEPENDENT_REPO));
        Workstream peer = workstream("ws-branch-queue-archived", DEPENDENT_REPO);
        notifier.registerWorkstream(peer);
        stats.recordJobSubmitted("archived-job", peer.getWorkstreamId(), "last work", "ci", Map.of(), Instant.now(), null, null);
        peer.setArchived(true);

        String queued = queueId(submit("queued", queue()));
        Assert.assertTrue("nothing starts beside the archived workstream's job", server.queued.isEmpty());
        Assert.assertEquals("archived-job", field(entry(queued), "behindJobId"));
    }

    /**
     * A job whose row could not be written is known only to its notifier; it
     * holds the queue all the same, and the queued job starts once it ends.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void jobWithoutARowHoldsTheQueue() throws IOException {
        notifier.setStatsStore(stats);
        notifier.onJobSubmitted(WORKSTREAM_ID, JobCompletionEvent.started("rowless-job", "unrecorded work"));
        Assert.assertNull("the store has no record of the job", stats.getJob("rowless-job"));

        String queued = queueId(submit("queued", queue()));
        Assert.assertTrue("nothing starts beside the unrecorded job", server.queued.isEmpty());
        Assert.assertEquals("rowless-job", field(entry(queued), "behindJobId"));

        finish("rowless-job", JobCompletionEvent.Status.SUCCESS);
        Assert.assertEquals(List.of("queued"), prompts());
    }

    /**
     * A companion submission that was queued starts, when its turn comes, with
     * the checkouts it would have had at once: the companion repository as the
     * primary checkout and the owner's own repository as a dependent one.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queuedCompanionSubmissionKeepsItsCheckoutsWhenReleased() throws IOException {
        notifier.getWorkstreams().get(WORKSTREAM_ID).setDependentRepos(List.of(DEPENDENT_REPO));
        String first = submit("first", "");
        String companion = post("/api/submit", "{\"prompt\":\"companion\",\"targetBranch\":\"" + BRANCH
                + "\",\"repoUrl\":\"" + DEPENDENT_REPO + "\"" + queue() + "}", 200);
        assertEntry(queueId(companion), "QUEUED", 1);

        finish(first, JobCompletionEvent.Status.SUCCESS);
        Assert.assertEquals(List.of("first", "companion"), prompts());
        CodingAgentJobFactory released = (CodingAgentJobFactory) server.queued.get(1);
        Assert.assertEquals(DEPENDENT_REPO, released.getRepoUrl());
        Assert.assertEquals(List.of(REPO), released.getDependentRepos());
    }

    /**
     * A queued review of a clean companion commit whose owner's pull request
     * cannot be looked up when its turn comes (this controller has no GitHub
     * token) is held with the reason, not closed: nothing covered the review
     * and nothing would ask for it again. The repository becomes a dependent
     * one only after the review was queued, since the lookup would otherwise
     * have ended the submission before it reached the queue.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queuedCompanionReviewIsHeldWhenTheOwnersPullRequestIsUnknown() throws IOException {
        String first = submit("first", "");
        String review = queueId(post("/api/submit", "{\"prompt\":\"review\",\"workstreamId\":\"" + WORKSTREAM_ID
                + "\",\"targetBranch\":\"" + BRANCH + "\",\"repoUrl\":\"" + DEPENDENT_REPO
                + "\",\"remediationPass\":true,\"gatesPassed\":true" + queue() + "}", 200));
        notifier.getWorkstreams().get(WORKSTREAM_ID).setDependentRepos(List.of(DEPENDENT_REPO));

        finish(first, JobCompletionEvent.Status.SUCCESS);
        String held = entry(review);
        Assert.assertEquals(held, "HELD", field(held, "state"));
        Assert.assertTrue(held, field(held, "reason").contains("could not be determined"));
        Assert.assertEquals(List.of("first"), prompts());
    }

    /**
     * Registers a workstream that commits to the test branch and records a job
     * of it in flight, as work that started on the branch beside the queue.
     *
     * @return the companion workstream, whose job is {@code owner-job}
     */
    private Workstream companionWithJobInFlight() {
        Workstream owner = workstream("ws-branch-queue-owner", "https://github.com/example-org/owner.git");
        owner.setDependentRepos(List.of(REPO));
        notifier.registerWorkstream(owner);
        stats.recordJobSubmitted("owner-job", owner.getWorkstreamId(), "owner work", "ci", Map.of(), Instant.now(), null, null);
        return owner;
    }

    /**
     * Has a job ask to be re-run on {@code platform:macos} if it ends blocked.
     *
     * @param jobId the job
     * @throws IOException if the request fails
     */
    private void requestRerun(String jobId) throws IOException {
        HttpURLConnection report = openPost("/api/workstreams/" + WORKSTREAM_ID + "/jobs/" + jobId + "/blocked",
                "{\"category\":\"missing_resource\",\"detail\":\"no Metal device\","
                        + "\"rerunRequiredLabels\":{\"platform\":\"macos\"}}");
        Assert.assertEquals(200, report.getResponseCode());
    }

    /**
     * A submission cannot claim a blocked job's turn by naming the job it
     * continues: on a branch the queue manages it is queued like any other.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void namingARerunInTheRequestDoesNotSkipTheQueue() throws IOException {
        submit("first", queue());
        submit("second", queue());
        String claimed = submit("claims-a-rerun", ",\"rerunOf\":\"" + server.queued.get(0).getTaskId() + "\"");
        Assert.assertTrue(claimed, claimed.contains("\"queued\":true"));
        Assert.assertEquals(List.of("first"), prompts());
        assertEntry(queueId(claimed), "QUEUED", 2);
    }

    /**
     * A job ahead that is lost (pending past the lost threshold) holds the
     * queued job even when it chose to run anyway, because the lost job can
     * still start, and the hold names the lost job.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void lostJobAheadHoldsEvenWhenRunningAnyway() throws IOException {
        Instant longAgo = Instant.now().minus(PendingJob.DEFAULT_LOST_THRESHOLD.plus(Duration.ofHours(1)));
        stats.recordJobSubmitted("lost-job", WORKSTREAM_ID, "never started", "ci", Map.of(), longAgo, null, null);
        String queued = queueId(submit("after-lost", queue() + ",\"onAheadFailure\":\"run\""));
        Assert.assertEquals("lost-job", field(entry(queued), "behindJobId"));

        endpoint.completeJob(WORKSTREAM_ID, JobCompletionEvent.success("unrelated", "unrelated"));
        String held = entry(queued);
        Assert.assertEquals("HELD", field(held, "state"));
        Assert.assertTrue(held, field(held, "reason").contains("lost-job"));
        Assert.assertTrue("nothing started beside the lost job", server.queued.isEmpty());
    }

    /**
     * A job a Slack message dispatched, which does not pass through the submit
     * endpoint, records the controller-owned {@code SUBMITTED} row as an API
     * submission does, so the queue sees it in the job store: a submission that
     * asks to queue waits behind it instead of starting beside it.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void slackDispatchedJobHoldsTheQueue() throws IOException {
        notifier.setStatsStore(stats);
        SlackDispatch slack = new SlackDispatch();
        slack.setServer(server);
        Assert.assertTrue("the Slack message dispatched a job",
                slack.dispatch(notifier.getWorkstreams().get(WORKSTREAM_ID), "from Slack"));
        String slackJob = server.queued.get(0).getTaskId();
        Assert.assertEquals(List.of(slackJob),
                stats.getPendingJobs(WORKSTREAM_ID).stream().map(PendingJob::jobId).toList());

        String queued = queueId(submit("after-slack", queue()));
        Assert.assertEquals(slackJob, field(entry(queued), "behindJobId"));
        Assert.assertEquals("nothing started beside the Slack job", 1, server.queued.size());
    }

    /** A Slack listener on the test notifier whose message submission the test drives directly. */
    private final class SlackDispatch extends SlackListener {

        /** Creates the listener over the test notifier. */
        SlackDispatch() {
            super(notifier);
        }

        /**
         * Submits a job for {@code prompt} as a Slack message to the workstream's channel does.
         *
         * @param workstream the workstream the message was posted to
         * @param prompt     the message text
         * @return whether a job was dispatched
         */
        boolean dispatch(Workstream workstream, String prompt) {
            return submitJob(workstream, prompt, null, null);
        }
    }

    /**
     * Releasing an entry held behind a lost job holds it again while that job
     * is pending, so nothing starts beside it; the operator's way past a
     * dropped job, withdrawing the entry and submitting the work with
     * {@code concurrentOnBranch}, still starts it at once.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void concurrentSubmissionRunsPastALostJob() throws IOException {
        Instant longAgo = Instant.now().minus(PendingJob.DEFAULT_LOST_THRESHOLD.plus(Duration.ofHours(1)));
        stats.recordJobSubmitted("lost-job", WORKSTREAM_ID, "never started", "ci", Map.of(), longAgo, null, null);
        String queued = queueId(submit("after-lost", queue()));
        endpoint.completeJob(WORKSTREAM_ID, JobCompletionEvent.success("unrelated", "unrelated"));
        Assert.assertEquals("HELD", field(entry(queued), "state"));

        post("/api/queue/" + queued + "/release", "{\"requestedBy\":\"owner\",\"reason\":\"try again\"}", 200);
        String held = entry(queued);
        Assert.assertEquals("HELD", field(held, "state"));
        Assert.assertTrue(held, field(held, "reason").contains("concurrentOnBranch"));
        Assert.assertTrue("nothing started beside the lost job", server.queued.isEmpty());

        post("/api/queue/" + queued + "/withdraw", "{\"requestedBy\":\"owner\",\"reason\":\"run beside it\"}", 200);
        String beside = submit("after-lost", ",\"concurrentOnBranch\":true");
        Assert.assertFalse(beside, beside.contains("\"queued\""));
        Assert.assertEquals(List.of("after-lost"), prompts());
    }

    /**
     * A queued job is neither pending nor lost: it has no job row, so the
     * pending listing and the lost-job escalation never see it, while the queue
     * and a job lookup by its queue id report it as queued with its position and
     * what it waits on.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queuedJobIsVisibleButNotPendingOrLost() throws IOException {
        String first = submit("first", "");
        String queued = queueId(submit("second", queue()));

        List<String> pending = new ArrayList<>();
        stats.getPendingJobs(WORKSTREAM_ID).forEach(job -> pending.add(job.jobId()));
        Assert.assertEquals("only the dispatched job is pending", List.of(first), pending);
        Assert.assertFalse(get("/api/workstreams/" + WORKSTREAM_ID + "/jobs/pending").contains(queued));

        String asJob = get("/api/jobs/" + queued);
        Assert.assertEquals("QUEUED", field(asJob, "state"));
        Assert.assertEquals("1", String.valueOf(JsonFieldExtractor.extractInt(asJob, "position")));
        Assert.assertEquals(first, field(asJob, "behindJobId"));
        Assert.assertTrue(get("/api/workstreams/" + WORKSTREAM_ID + "/jobs/queued").contains(queued));
        Assert.assertTrue(get("/api/queue").contains(queued));
    }

    /**
     * The queue survives a controller restart: a job queued before it is
     * started by the restarted controller when the job ahead ends, and an entry
     * the controller was starting when it stopped is held rather than started a
     * second time.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queueSurvivesAControllerRestart() throws IOException {
        String first = submit("first", "");
        String second = queueId(submit("second", queue()));
        restart();

        assertEntry(second, "QUEUED", 1);
        finish(first, JobCompletionEvent.Status.SUCCESS);
        Assert.assertEquals("the restarted controller started the queued job", 1, server.queued.size());
        Assert.assertEquals("second", prompts().get(0));
    }

    /**
     * An entry the controller was starting when it stopped is held after the
     * restart, with a reason saying so, rather than started a second time.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void entryCaughtMidStartIsHeldAfterARestart() throws IOException {
        String first = submit("first", "");
        String second = queueId(submit("second", queue()));
        endpoint.stop();
        BranchQueueStore store = new BranchQueueStore(
                new File(dataDir, BranchQueueStore.DATABASE_NAME).getAbsolutePath());
        store.initialize();
        QueuedJob entry = store.find(second);
        store.save(entry.withState(QueuedJob.State.STARTING, null, QueuedJob.CONTROLLER, Instant.now()));
        store.close();
        restart();

        finish(first, JobCompletionEvent.Status.SUCCESS);
        String held = entry(second);
        Assert.assertEquals("HELD", field(held, "state"));
        Assert.assertTrue(held, field(held, "reason").contains("stopped while it was starting"));
        Assert.assertTrue("the entry is not started a second time", server.queued.isEmpty());
    }

    /**
     * Withdrawing a queued job records who asked and why, the job never runs,
     * and the next entry moves up; a job that already started cannot be
     * withdrawn from the queue.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void withdrawalIsRecordedAndSkipsTheEntry() throws IOException {
        String first = submit("first", "");
        String second = queueId(submit("second", queue()));
        String third = queueId(submit("third", queue()));

        post("/api/queue/" + second + "/withdraw",
                "{\"requestedBy\":\"orchestrator\",\"reason\":\"superseded\"}", 200);
        String withdrawn = entry(second);
        Assert.assertEquals("WITHDRAWN", field(withdrawn, "state"));
        Assert.assertEquals("orchestrator", field(withdrawn, "changedBy"));
        Assert.assertTrue(withdrawn, field(withdrawn, "reason").contains("superseded"));
        assertEntry(third, "QUEUED", 1);

        String thirdJob = finish(first, JobCompletionEvent.Status.SUCCESS);
        Assert.assertEquals(List.of("first", "third"), prompts());
        String refused = post("/api/queue/" + third + "/withdraw",
                "{\"requestedBy\":\"orchestrator\",\"reason\":\"too late\"}", 409);
        Assert.assertTrue(refused, refused.contains("STARTED"));
        Assert.assertEquals(thirdJob, field(entry(third), "startedJobId"));
    }

    /**
     * Work in flight on another workstream that commits to the same repository
     * branch (one listing this repository as a dependent) holds the queue too.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void workOnACompanionWorkstreamHoldsTheBranch() throws IOException {
        Workstream owner = workstream("ws-branch-queue-owner", "https://github.com/example-org/owner.git");
        owner.setDependentRepos(List.of(REPO));
        notifier.registerWorkstream(owner);
        stats.recordJobSubmitted("owner-job", owner.getWorkstreamId(), "owner work", "ci", Map.of(), Instant.now(), null, null);

        String queued = submit("after-owner", queue());
        Assert.assertTrue(queued, queued.contains("\"queued\":true"));
        Assert.assertEquals("owner-job", field(entry(queueId(queued)), "behindJobId"));
        Assert.assertTrue(server.queued.isEmpty());
    }

    /**
     * An explicit concurrent submission is never queued, and asking for both
     * queueing and concurrency, or queueing a shell command, is refused.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void explicitConcurrencyIsNeverQueued() throws IOException {
        submit("first", "");
        submit("second", queue());
        String beside = submit("beside", ",\"concurrentOnBranch\":true");
        Assert.assertFalse("a concurrent submission is not queued: " + beside, beside.contains("\"queued\""));
        Assert.assertEquals(List.of("first", "beside"), prompts());

        post("/api/submit", body("both", queue() + ",\"concurrentOnBranch\":true"), 400);
        post("/api/submit", "{\"jobType\":\"shell\",\"command\":\"ls\",\"workstreamId\":\"" + WORKSTREAM_ID
                + "\",\"queueOnBranch\":true}", 400);
    }

    /**
     * A job another workstream was submitted for with this branch named
     * explicitly (not that workstream's own branch) holds the queue, as it
     * holds the branch gate: a submission that asked to queue is queued behind
     * it rather than refused, and starts once that job ends.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void explicitBranchJobOfAnotherWorkstreamHoldsTheQueue() throws IOException {
        Workstream other = workstream("ws-branch-queue-other", REPO);
        other.setDefaultBranch("feature/other");
        notifier.registerWorkstream(other);
        stats.recordJobSubmitted("other-job", other.getWorkstreamId(), "explicit-branch work", "ci", Map.of(),
                Instant.now(), BRANCH, REPO);

        String queued = submit("after-other", queue());
        Assert.assertTrue(queued, queued.contains("\"queued\":true"));
        Assert.assertFalse(queued, queued.contains("\"refusal\""));
        String entry = queueId(queued);
        Assert.assertEquals("other-job", field(entry(entry), "behindJobId"));
        Assert.assertTrue("nothing starts beside the other workstream's job", server.queued.isEmpty());

        endpoint.completeJob(other.getWorkstreamId(),
                new JobCompletionEvent("other-job", JobCompletionEvent.Status.SUCCESS, "done"));
        Assert.assertEquals(List.of("after-other"), prompts());
        Assert.assertEquals("STARTED", field(entry(entry), "state"));
    }

    /**
     * A job of a workstream whose own branch is this one, but which was
     * submitted for another branch, does not hold the queue: the queue, like
     * the gate, judges each job by the branch recorded for it.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void jobRecordedForAnotherBranchDoesNotHoldTheQueue() throws IOException {
        Workstream sibling = workstream("ws-branch-queue-sibling", REPO);
        notifier.registerWorkstream(sibling);
        stats.recordJobSubmitted("sibling-job", sibling.getWorkstreamId(), "work elsewhere", "ci", Map.of(),
                Instant.now(), "feature/elsewhere", REPO);

        String started = submit("now", queue());
        Assert.assertFalse(started, started.contains("\"queued\""));
        Assert.assertEquals(List.of("now"), prompts());
    }

    /**
     * When which jobs are in flight cannot be read, a submission that asked to
     * queue is neither started nor queued behind nothing: unknown is not
     * "none", so the gate refuses it with its reason and no entry is recorded.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queueSubmissionIsRefusedWhileJobStateIsUnknown() throws IOException {
        stats.close();

        String reply = post("/api/submit", body("unknown", queue()), 200);
        Assert.assertNull(reply, JsonFieldExtractor.extractString(reply, "jobId"));
        Assert.assertNull(reply, JsonFieldExtractor.extractString(reply, "queueId"));
        Assert.assertTrue(reply, JsonFieldExtractor.extractBoolean(reply, "skipped"));
        Assert.assertEquals(reply, BranchSubmissionGate.JOB_STATE_UNKNOWN, field(reply, "refusal"));
        Assert.assertTrue(reply, field(reply, "reason").contains("cannot be determined"));
        Assert.assertTrue("nothing was dispatched", server.queued.isEmpty());
        Assert.assertTrue("nothing was queued", waitingQueueIds().isEmpty());
    }

    /**
     * A queue decision that could not read which jobs are in flight refuses the
     * submission on that failure, even when the store answers the very next
     * read: the submission is decided once, not by whichever of two reads
     * happens to succeed.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 60000)
    public void queueSubmissionIsRefusedWhenOnlyTheQueueReadFails() throws IOException {
        stats.failNextPendingRead = true;

        String reply = post("/api/submit", body("flaky", queue()), 200);
        Assert.assertFalse("the failed read was consumed", stats.failNextPendingRead);
        Assert.assertNull(reply, JsonFieldExtractor.extractString(reply, "jobId"));
        Assert.assertTrue(reply, JsonFieldExtractor.extractBoolean(reply, "skipped"));
        Assert.assertEquals(reply, BranchSubmissionGate.JOB_STATE_UNKNOWN, field(reply, "refusal"));
        Assert.assertTrue(reply, field(reply, "reason").contains("failed once"));
        Assert.assertTrue("nothing was dispatched", server.queued.isEmpty());
        Assert.assertTrue("nothing was queued", waitingQueueIds().isEmpty());
    }

    /** The request fields that ask to queue. */
    private static String queue() {
        return ",\"queueOnBranch\":true";
    }

    /**
     * Submits a job to the workstream and returns the response body.
     *
     * @param prompt the job's prompt
     * @param extra  further request fields, each preceded by a comma
     * @return the response body
     * @throws IOException if the request fails
     */
    private String submit(String prompt, String extra) throws IOException {
        String reply = post("/api/submit", body(prompt, extra), 200);
        String jobId = JsonFieldExtractor.extractBoolean(reply, "skipped") ? null
                : JsonFieldExtractor.extractString(reply, "jobId");
        assertAtMostOneInFlight(extra.contains("concurrentOnBranch"));
        return jobId != null ? jobId : reply;
    }

    /** Builds a submission body for the workstream. */
    private static String body(String prompt, String extra) {
        return "{\"prompt\":\"" + prompt + "\",\"workstreamId\":\"" + WORKSTREAM_ID + "\"" + extra + "}";
    }

    /**
     * Records a job as ended through the controller's terminal choke point and
     * returns the id of the job dispatched in response, if any.
     *
     * @param jobId  the job that ended
     * @param status how it ended
     * @return the id of the newly dispatched job, or {@code null} when none was
     */
    private String finish(String jobId, JobCompletionEvent.Status status) {
        int before = server.queued.size();
        endpoint.completeJob(WORKSTREAM_ID, new JobCompletionEvent(jobId, status, "done"));
        assertAtMostOneInFlight(false);
        return server.queued.size() > before ? server.queued.get(server.queued.size() - 1).getTaskId() : null;
    }

    /**
     * Asserts that the branch has at most one job pending or running.
     *
     * @param concurrent whether a concurrent submission was just made
     */
    private void assertAtMostOneInFlight(boolean concurrent) {
        int inFlight = stats.getPendingJobs(WORKSTREAM_ID).size() + stats.getActiveJobs(WORKSTREAM_ID).size();
        Assert.assertTrue("jobs in flight on the branch: " + inFlight, inFlight <= (concurrent ? 2 : 1));
    }

    /** Returns the prompts of the dispatched jobs, in dispatch order. */
    private List<String> prompts() {
        List<String> prompts = new ArrayList<>();
        server.queued.forEach(f -> prompts.add(((CodingAgentJobFactory) f).getPrompts().get(0)));
        return prompts;
    }

    /** Returns the queue ids of the waiting entries, in queue order. */
    private List<String> waitingQueueIds() throws IOException {
        String json = get("/api/workstreams/" + WORKSTREAM_ID + "/jobs/queued");
        List<String> ids = new ArrayList<>();
        for (String entry : JsonFieldExtractor.topLevelObjects(json.substring(1, json.length() - 1))) {
            if (entry.contains("\"queued\":true")) ids.add(field(entry, "queueId"));
        }
        return ids;
    }

    /** Asserts an entry's state and position. */
    private void assertEntry(String queueId, String state, int position) throws IOException {
        String json = entry(queueId);
        Assert.assertEquals(json, state, field(json, "state"));
        Assert.assertEquals(json, position, JsonFieldExtractor.extractInt(json, "position"));
    }

    /** Returns an entry as the queue reports it. */
    private String entry(String queueId) throws IOException {
        return get("/api/queue/" + queueId);
    }

    /** Returns a string field of a JSON object. */
    private static String field(String json, String name) {
        return JsonFieldExtractor.extractString(json, name);
    }

    /** Returns the queue id of a queued submission's response. */
    private static String queueId(String reply) {
        String id = JsonFieldExtractor.extractString(reply, "queueId");
        Assert.assertNotNull("the submission was queued: " + reply, id);
        return id;
    }

    /**
     * Posts a body and returns the response body, asserting the status.
     *
     * @throws IOException if the request fails
     */
    private String post(String path, String body, int expectedStatus) throws IOException {
        HttpURLConnection conn = openPost(path, body);
        Assert.assertEquals(expectedStatus, conn.getResponseCode());
        return expectedStatus < 400 ? readBody(conn) : readErrorBody(conn);
    }

    /**
     * Gets a path and returns the response body.
     *
     * @throws IOException if the request fails
     */
    private String get(String path) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://localhost:" + port + path).openConnection();
        Assert.assertEquals(200, conn.getResponseCode());
        return new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** Stops the endpoint and starts a new one over the same data directory and job store. */
    private void restart() throws IOException {
        endpoint.stop();
        notifier = new SlackNotifier(null);
        endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        port = endpoint.getListeningPort();
        server = new QueueCapturingServer();
        wire(endpoint, notifier);
    }

    /**
     * Wires an endpoint and its notifier to the server, store and data
     * directory, as the controller does (both read the one job store), and
     * registers the workstream.
     */
    private void wire(FlowTreeApiEndpoint target, SlackNotifier registry) {
        target.setServer(server);
        target.setStatsStore(stats);
        registry.setStatsStore(stats);
        target.setDataDirectory(dataDir);
        registry.registerWorkstream(workstream(WORKSTREAM_ID, REPO));
    }

    /** A job store that also captures every trigger reason recorded on it. */
    private static final class TriggerRecordingStore extends JobStatsStore {

        /** The last trigger reason recorded for each job. */
        private final Map<String, String> reasons = new ConcurrentHashMap<>();

        /** How many trigger reasons have been recorded. */
        private volatile int recorded;

        /** Whether the next pending-job listing fails, as a store that cannot be read does. */
        private volatile boolean failNextPendingRead;

        /**
         * Creates the store over an HSQLDB file database.
         *
         * @param dbPath path to the database file (without extension)
         */
        TriggerRecordingStore(String dbPath) {
            super(dbPath);
        }

        @Override
        public synchronized void setTriggerReason(String jobId, String triggerReason) {
            reasons.put(jobId, triggerReason);
            recorded++;
            super.setTriggerReason(jobId, triggerReason);
        }

        @Override
        public synchronized List<PendingJob> getPendingJobs(String workstreamId) {
            if (failNextPendingRead) {
                failNextPendingRead = false;
                throw new JobStateUnavailableException("the pending-job query failed once", null);
            }
            return super.getPendingJobs(workstreamId);
        }
    }

    /** A workstream on the test branch with a git identity. */
    private static Workstream workstream(String id, String repoUrl) {
        Workstream ws = new Workstream(id, "C_" + id, "#" + id);
        ws.setDefaultBranch(BRANCH);
        ws.setRepoUrl(repoUrl);
        ws.setGitUserName("Test User");
        ws.setGitUserEmail("test@example.com");
        return ws;
    }
}
