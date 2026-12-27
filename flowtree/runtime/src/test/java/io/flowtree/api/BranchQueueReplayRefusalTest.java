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

import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What {@link BranchQueue} does when it replays a waiting entry's submission:
 * {@link BranchQueue#admit} refusing the replay beside work in flight
 * ({@code refusal: "collision"} or {@code "jobStateUnknown"}) means the entry has
 * not had its turn, so it stays queued and starts on a later pass; any other skip
 * finishes it. The replay passes {@link BranchQueue#admit} as it does in the
 * controller, and the answer of the rest of the submit path is stubbed.
 */
public class BranchQueueReplayRefusalTest extends TestSuiteBase {

    /** The workstream every entry belongs to. */
    private static final String WORKSTREAM_ID = "ws-replay-refusal";

    /** The repository the workstream tracks. */
    private static final String REPO = "https://github.com/example-org/replay-refusal.git";

    /** The branch the workstream commits to. */
    private static final String BRANCH = "project/replay-refusal";

    /** The controller's data directory. */
    private File dataDir;
    /** The job store saying what is in flight. */
    private JobStatsStore stats;
    /** The queue under test. */
    private BranchQueue queue;
    /** What the replayed submission answers. */
    private final AtomicReference<String> reply = new AtomicReference<>();
    /** The bodies replayed, in order. */
    private final List<String> replayed = new CopyOnWriteArrayList<>();
    /** Runs when a replay reaches the submit path, before the queue admits it; {@code null} for nothing. */
    private final AtomicReference<Runnable> beforeAdmit = new AtomicReference<>();
    /** The target of every entry. */
    private BranchSubmissionGate.Target target;

    /**
     * Opens a job store and a queue over a registered workstream.
     *
     * @throws IOException if the data directory cannot be created
     */
    @Before
    public void openQueue() throws IOException {
        dataDir = Files.createTempDirectory("replay-refusal").toFile();
        dataDir.deleteOnExit();
        stats = new JobStatsStore(new File(dataDir, "stats").getAbsolutePath());
        stats.initialize();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setStatsStore(stats);
        Workstream ws = new Workstream(WORKSTREAM_ID, "C_" + WORKSTREAM_ID, "#" + WORKSTREAM_ID);
        ws.setDefaultBranch(BRANCH);
        ws.setRepoUrl(REPO);
        notifier.registerWorkstream(ws);
        NotifierRegistry registry = new NotifierRegistry(notifier, Map.of());
        target = BranchSubmissionGate.Target.of(ws.getWorkstreamId(), ws, REPO, BRANCH);
        queue = new BranchQueue(() -> stats, registry, body -> {
            replayed.add(body);
            Runnable racer = beforeAdmit.get();
            if (racer != null) racer.run();
            Response admitted = queue.submit(body, b -> queue.admit(b, true, target));
            return admitted == null ? reply.get() : read(admitted);
        }, () -> true, Duration.ofHours(1));
        queue.open(dataDir);
    }

    /** Closes the queue and the job store. */
    @After
    public void closeQueue() {
        queue.close();
        stats.close();
    }

    /**
     * An entry whose replay is refused because a job started on the branch after
     * the queue found it free, by a path that does not take the queue lock, goes
     * back to {@code QUEUED} rather than being finished, and starts on the next
     * pass once that job has ended.
     *
     * @throws IOException if a response cannot be read
     */
    @Test(timeout = 60000)
    public void gateRefusalKeepsTheEntryQueued() throws IOException {
        String queueId = queueBehindAheadJob();
        reply.set("{\"ok\":true,\"jobId\":\"replayed-job\"}");
        beforeAdmit.set(() -> stats.recordJobSubmitted("racer", WORKSTREAM_ID, "racer", "slack", Map.of(),
                Instant.now(), BRANCH, REPO));
        queue.advance(REPO, BRANCH);
        Assert.assertFalse("the entry was replayed", replayed.isEmpty());
        String refused = queue.entryJson(queueId);
        Assert.assertEquals(refused, "QUEUED", JsonFieldExtractor.extractString(refused, "state"));
        Assert.assertEquals(refused, 1, JsonFieldExtractor.extractInt(refused, "position"));

        beforeAdmit.set(null);
        stats.recordJobCompleted(WORKSTREAM_ID, new JobCompletionEvent("racer", JobCompletionEvent.Status.SUCCESS, "done"));
        queue.advance(REPO, BRANCH);
        String started = queue.entryJson(queueId);
        Assert.assertEquals(started, "STARTED", JsonFieldExtractor.extractString(started, "state"));
        Assert.assertEquals(started, "replayed-job", JsonFieldExtractor.extractString(started, "startedJobId"));
    }

    /**
     * An entry whose replay is refused because the jobs in flight became
     * unreadable after the queue found the branch free
     * ({@code refusal: "jobStateUnknown"}) has not had its turn either: it goes
     * back to {@code QUEUED} at its place rather than being finished.
     *
     * @throws IOException if a response cannot be read
     */
    @Test(timeout = 60000)
    public void unknownJobStateRefusalKeepsTheEntryQueued() throws IOException {
        String queueId = queueBehindAheadJob();
        reply.set("{\"ok\":true,\"jobId\":\"replayed-job\"}");
        beforeAdmit.set(stats::close);
        queue.advance(REPO, BRANCH);
        Assert.assertFalse("the entry was replayed", replayed.isEmpty());
        String refused = queue.entryJson(queueId);
        Assert.assertEquals(refused, "QUEUED", JsonFieldExtractor.extractString(refused, "state"));
        Assert.assertEquals(refused, 1, JsonFieldExtractor.extractInt(refused, "position"));
    }

    /**
     * An entry whose replay another submit guard skips (not the gate) is
     * finished, with the guard's reason recorded.
     *
     * @throws IOException if a response cannot be read
     */
    @Test(timeout = 60000)
    public void otherSkipFinishesTheEntry() throws IOException {
        String queueId = queueBehindAheadJob();
        reply.set("{\"ok\":true,\"skipped\":true,\"reason\":\"Newer job exists on this workstream\"}");
        queue.advance(REPO, BRANCH);
        String skipped = queue.entryJson(queueId);
        Assert.assertEquals(skipped, "DONE", JsonFieldExtractor.extractString(skipped, "state"));
        Assert.assertTrue(skipped, JsonFieldExtractor.extractString(skipped, "reason")
                .contains("Newer job exists on this workstream"));
    }

    /**
     * An owner's withdrawal that is recorded while the job store cannot say
     * what is in flight is answered with its outcome, not an error, and the
     * entry behind it keeps its place rather than starting on an unknown branch.
     *
     * @throws IOException if a response cannot be read
     */
    @Test(timeout = 60000)
    public void changeWhileJobStateIsUnknownReturnsItsOutcome() throws IOException {
        stats.recordJobSubmitted("ahead", WORKSTREAM_ID, "ahead", "ci", Map.of(), Instant.now(), BRANCH, REPO);
        String first = enqueue();
        String second = enqueue();
        stats.close();
        BranchQueue.Outcome outcome = queue.withdraw(first, "owner", "not needed");
        Assert.assertEquals(String.valueOf(outcome.error()), 200, outcome.status());
        Assert.assertTrue("nothing was replayed while the branch was unknown", replayed.isEmpty());
        String waiting = queue.entryJson(second);
        Assert.assertEquals(waiting, "QUEUED", JsonFieldExtractor.extractString(waiting, "state"));
        Assert.assertEquals(waiting, 1, JsonFieldExtractor.extractInt(waiting, "position"));
    }

    /**
     * A started entry whose job record cannot be read is not finished: the
     * failed read is not "the job has no record", so the entry stays
     * {@code STARTED} with its job until the store answers again.
     *
     * @throws IOException if a response cannot be read
     */
    @Test(timeout = 60000)
    public void unreadableJobRecordKeepsTheStartedEntry() throws IOException {
        String queueId = queueBehindAheadJob();
        reply.set("{\"ok\":true,\"jobId\":\"replayed-job\"}");
        queue.advance(REPO, BRANCH);
        stats.recordJobSubmitted("replayed-job", WORKSTREAM_ID, "replayed", "ci", Map.of(), Instant.now(),
                BRANCH, REPO);
        String started = queue.entryJson(queueId);
        Assert.assertEquals(started, "STARTED", JsonFieldExtractor.extractString(started, "state"));

        stats.close();
        queue.advance(REPO, BRANCH);
        String unread = queue.entryJson(queueId);
        Assert.assertEquals(unread, "STARTED", JsonFieldExtractor.extractString(unread, "state"));
        Assert.assertEquals(unread, "replayed-job", JsonFieldExtractor.extractString(unread, "startedJobId"));
    }

    /**
     * Queues an entry behind a job in flight on the branch, then ends that job.
     *
     * @return the entry's queue id
     * @throws IOException if the response cannot be read
     */
    private String queueBehindAheadJob() throws IOException {
        stats.recordJobSubmitted("ahead", WORKSTREAM_ID, "ahead", "ci", Map.of(), Instant.now(), BRANCH, REPO);
        String queueId = enqueue();
        String entry = queue.entryJson(queueId);
        Assert.assertEquals(entry, "ahead", JsonFieldExtractor.extractString(entry, "behindJobId"));
        stats.recordJobCompleted(WORKSTREAM_ID, new JobCompletionEvent("ahead", JobCompletionEvent.Status.SUCCESS, "done"));
        return queueId;
    }

    /**
     * Submits a body that asks to queue while the job {@code ahead} is in flight.
     *
     * @return the entry's queue id
     * @throws IOException if the response cannot be read
     */
    private String enqueue() throws IOException {
        String body = "{\"prompt\":\"queued\",\"workstreamId\":\"" + WORKSTREAM_ID + "\",\"queueOnBranch\":true}";
        String json = read(queue.submit(body, b -> queue.admit(b, true, target)));
        String queueId = JsonFieldExtractor.extractString(json, "queueId");
        Assert.assertNotNull("the submission was queued: " + json, queueId);
        return queueId;
    }

    /**
     * Reads a response's body.
     *
     * @param response the response
     * @return its JSON
     */
    private static String read(Response response) {
        try {
            return new String(response.getData().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
