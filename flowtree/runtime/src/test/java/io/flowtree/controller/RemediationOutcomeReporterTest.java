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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.flowtree.PrivateReferenceDetector;
import io.flowtree.github.CommitStatus;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.CodingAgentJobEvent;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Proves that a remediation pass which ended blocked or failed without a commit
 * is recorded on its pull request — a failing {@code remediation-outcome}
 * status on the head commit, which the labeller reads as
 * {@code ci: needs attention}, and a comment carrying the agent's reason with
 * every private reference removed — and that nothing is recorded for a pass
 * that pushed, succeeded, or was overtaken by a newer head commit.
 *
 * <p>GitHub is a loopback stub; the reports run on the calling thread.</p>
 */
public class RemediationOutcomeReporterTest extends TestSuiteBase {

    /** The pull request of the workstream's own repository. */
    private static final RemediationTarget PR = new RemediationTarget("ws-1", null);

    /** The pull request's head commit the stub reports. */
    private static final String HEAD = "abc123";

    /** A private repository the write guard knows about (fictional). */
    private static final String PRIVATE_REPO = "secretco/vault";

    /** The stub GitHub API. */
    private HttpServer server;

    /** Every write the stub received, as {@code path + "\n" + body}. */
    private final List<String> writes = new ArrayList<>();

    /** Status writes whose body contains this text are refused with HTTP 422; {@code null} refuses none. */
    private volatile String refuseStatusesContaining;

    /** The id of the failed workflow run the stub reports on the head, or {@code null} for none. */
    private volatile String failedRun;

    /** Every status write the stub refused. */
    private final List<String> refused = new ArrayList<>();

    /** The reporter under test, pointed at the stub. */
    private RemediationOutcomeReporter reporter;

    /** Starts the stub and builds a reporter for the workstream {@code ws-1}. */
    @Before
    public void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        GitHubProxyHandler github = new GitHubProxyHandler(Map.of("acme", "tok"),
                "http://127.0.0.1:" + server.getAddress().getPort(),
                new PrivateReferenceDetector(List.of(), List.of(PRIVATE_REPO)));
        Workstream workstream = new Workstream("ws-1", "C1", "widgets");
        workstream.setRepoUrl("https://github.com/acme/widgets.git");
        workstream.setDefaultBranch("feature/x");
        reporter = new RemediationOutcomeReporter(github,
                id -> "ws-1".equals(id) ? workstream : null, Runnable::run);
    }

    /** Stops the stub. */
    @After
    public void stopStub() {
        server.stop(0);
    }

    /**
     * Answers the pull request listing with one open pull request whose head is
     * {@link #HEAD}, and accepts every status and comment write.
     */
    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String response;
        int code;
        if ("GET".equals(exchange.getRequestMethod()) && path.endsWith("/pulls")) {
            code = 200;
            response = "[{\"number\":5,\"state\":\"open\",\"head\":{\"ref\":\"feature/x\",\"sha\":\""
                    + HEAD + "\"}}]";
        } else if ("GET".equals(exchange.getRequestMethod()) && path.endsWith("/actions/runs")) {
            code = 200;
            response = failedRun == null ? "{\"workflow_runs\":[]}"
                    : "{\"workflow_runs\":[{\"id\":" + failedRun + "}]}";
        } else if (path.contains("/statuses/") && refuseStatusesContaining != null
                && body.contains(refuseStatusesContaining)) {
            synchronized (refused) {
                refused.add(path + "\n" + body);
            }
            code = 422;
            response = "{\"message\":\"refused\"}";
        } else {
            synchronized (writes) {
                writes.add(path + "\n" + body);
            }
            code = 201;
            response = "{}";
        }
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** Returns the writes made to paths containing {@code fragment}. */
    private List<String> writesTo(String fragment) {
        List<String> matched = new ArrayList<>();
        synchronized (writes) {
            for (String write : writes) {
                if (write.startsWith("/repos/acme/widgets/" + fragment)) matched.add(write);
            }
        }
        return matched;
    }

    /** A blocked event with the given detail. */
    private static JobCompletionEvent blocked(String detail) {
        return CodingAgentJobEvent.blocked("job-1", "Review the branch",
                new BlockReport(BlockReport.ALREADY_DONE, detail, false));
    }

    /** A blocked review marks the head commit and comments with the agent's reason. */
    @Test(timeout = 30000)
    public void blockedPassMarksTheHeadAndComments() {
        reporter.report(new RemediationPass("job-1", PR, HEAD),
                blocked("The branch is superseded by master."));

        List<String> statuses = writesTo("statuses/" + HEAD);
        Assert.assertEquals(1, statuses.size());
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("\"context\":\"remediation-outcome\""));
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("\"state\":\"failure\""));
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("BLOCKED (already_done)"));
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("superseded by master"));

        List<String> comments = writesTo("issues/5/comments");
        Assert.assertEquals(1, comments.size());
        Assert.assertTrue(comments.get(0), comments.get(0).contains("superseded by master"));
        Assert.assertTrue(comments.get(0), comments.get(0).contains("ci: needs attention"));
    }

    /** A stopped pass on a companion pull request marks that one, not the workstream's own. */
    @Test(timeout = 30000)
    public void aCompanionPassIsReportedOnTheCompanionPullRequest() {
        RemediationTarget companion = new RemediationTarget("ws-1", "https://github.com/acme/gadgets.git");
        reporter.report(new RemediationPass("job-1", companion, HEAD), blocked("nothing to do"));

        Assert.assertTrue("the workstream's own pull request is untouched", writesTo("").isEmpty());
        synchronized (writes) {
            Assert.assertEquals("a status and a comment", 2, writes.size());
            for (String write : writes) {
                Assert.assertTrue(write, write.startsWith("/repos/acme/gadgets/"));
            }
        }
    }

    /**
     * An owner-action verdict comments with the gate, the paths and what the
     * owner has to do, and ends the comment with the marker the labeller reads.
     */
    @Test(timeout = 30000)
    public void ownerActionVerdictCommentsWithTheGateAndMarker() {
        reporter.report(new RemediationPass("job-1", PR, HEAD),
                CodingAgentJobEvent.blocked("job-1", "Resolve quality gate failures",
                        new BlockReport(BlockReport.GUARDRAIL, "the gate needs an owner override", false,
                                true, "test-integrity", List.of("engine/ml/src/test/java/FooTest.java"))));
        List<String> comments = writesTo("issues/5/comments");
        Assert.assertEquals(1, comments.size());
        String comment = comments.get(0);
        Assert.assertTrue(comment, comment.contains("test-integrity"));
        Assert.assertTrue(comment, comment.contains("engine/ml/src/test/java/FooTest.java"));
        Assert.assertTrue(comment, comment.contains("ci: owner action"));
        Assert.assertTrue(comment, comment.contains(
                "<!-- remediation-outcome head=" + HEAD + " outcome=owner-action gate=test-integrity -->"));
        Assert.assertEquals("the status is still attempted", 1, writesTo("statuses/" + HEAD).size());
    }

    /** An ordinary stop carries the stopped marker for its head. */
    @Test(timeout = 30000)
    public void anOrdinaryStopCarriesTheStoppedMarker() {
        reporter.report(new RemediationPass("job-1", PR, HEAD),
                CodingAgentJobEvent.blocked("job-1", "Review the branch",
                        new BlockReport(BlockReport.OUT_OF_SCOPE, "not this branch's work", false)));
        String comment = writesTo("issues/5/comments").get(0);
        Assert.assertTrue(comment, comment.contains(
                "<!-- remediation-outcome head=" + HEAD + " outcome=stopped -->"));
    }

    /**
     * When the base branch already carries the fix and the head has a failed
     * run, the failed jobs are re-run instead of the pull request being marked
     * as stopped: no failing status, and a comment saying CI was re-run.
     */
    @Test(timeout = 30000)
    public void alreadyDoneReRunsTheFailedJobs() {
        failedRun = "77";
        reporter.report(new RemediationPass("job-1", PR, HEAD),
                blocked("master already carries the fix"));
        Assert.assertEquals(1, writesTo("actions/runs/77/rerun-failed-jobs").size());
        Assert.assertTrue("no failing status", writesTo("statuses/" + HEAD).isEmpty());
        String comment = writesTo("issues/5/comments").get(0);
        Assert.assertTrue(comment, comment.contains("outcome=rerun"));
        Assert.assertFalse(comment, comment.contains("ci: needs attention"));
    }

    /** With no failed run to re-run, an already-done verdict is reported as a stop. */
    @Test(timeout = 30000)
    public void alreadyDoneWithNoFailedRunIsReported() {
        reporter.report(new RemediationPass("job-1", PR, HEAD),
                blocked("master already carries the fix"));
        Assert.assertEquals(1, writesTo("statuses/" + HEAD).size());
        Assert.assertTrue(writesTo("issues/5/comments").get(0).contains("outcome=stopped"));
    }

    /** A failed fix is reported with its error message. */
    @Test(timeout = 30000)
    public void failedPassIsReported() {
        reporter.report(new RemediationPass("job-1", PR, HEAD),
                JobCompletionEvent.failed("job-1", "Resolve test failures", "the agent exited", null));
        Assert.assertEquals(1, writesTo("statuses/" + HEAD).size());
        Assert.assertTrue(writesTo("statuses/" + HEAD).get(0).contains("FAILED: the agent exited"));
    }

    /**
     * A review pass the completion gate held for unanswered review threads ends
     * DEGRADED without a commit. Nothing follows such a pass on its own, so it is
     * reported, and the pull request reads needs attention instead of keeping its
     * auto-review label.
     */
    @Test(timeout = 30000)
    public void degradedPassWithoutAChangeIsReported() {
        JobCompletionEvent degraded = JobCompletionEvent.degraded("job-1", "Review the branch",
                "Review feedback left unaddressed: 1 unresolved review thread(s) with no reply");
        Assert.assertTrue(degraded.isStoppedWithoutChange());
        reporter.report(new RemediationPass("job-1", PR, HEAD), degraded);
        Assert.assertEquals(1, writesTo("statuses/" + HEAD).size());
        Assert.assertTrue(writesTo("statuses/" + HEAD).get(0).contains("DEGRADED: Review feedback left unaddressed"));
        List<String> comments = writesTo("issues/5/comments");
        Assert.assertEquals(1, comments.size());
        Assert.assertTrue(comments.get(0), comments.get(0).contains("ci: needs attention"));
    }

    /**
     * The reason reaches a public repository with private repository links,
     * session ids and bare controller ids removed.
     */
    @Test(timeout = 30000)
    public void privateReferencesAreRemoved() {
        String session = "session_" + "01Abc9xyzQ";
        reporter.report(new RemediationPass("job-1", PR, HEAD), blocked(
                "See https://github.com/" + PRIVATE_REPO + "/pull/3 and " + session
                        + "; workstream 12345678-0000-0000-0000-000000000000 owns it."));

        List<String> all = new ArrayList<>(writesTo("statuses/"));
        all.addAll(writesTo("issues/5/comments"));
        Assert.assertEquals(2, all.size());
        for (String write : all) {
            Assert.assertFalse(write, write.contains(PRIVATE_REPO));
            Assert.assertFalse(write, write.contains(session));
            Assert.assertFalse(write, write.contains("12345678-0000"));
        }
    }

    /**
     * A status carrying the agent's reason that GitHub refuses is written again
     * with the outcome alone, so the head is still marked and the labeller does
     * not keep reporting an agent at work; the comment keeps the reason.
     */
    @Test(timeout = 30000)
    public void aRefusedStatusIsRetriedWithoutTheReason() {
        refuseStatusesContaining = "superseded by master";
        reporter.report(new RemediationPass("job-1", PR, HEAD),
                blocked("The branch is superseded by master."));

        Assert.assertEquals(1, refused.size());
        List<String> statuses = writesTo("statuses/" + HEAD);
        Assert.assertEquals(1, statuses.size());
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("\"context\":\"remediation-outcome\""));
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("\"state\":\"failure\""));
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("\"description\":\"BLOCKED (already_done)\""));
        Assert.assertFalse(statuses.get(0), statuses.get(0).contains("superseded"));

        List<String> comments = writesTo("issues/5/comments");
        Assert.assertEquals(1, comments.size());
        Assert.assertTrue(comments.get(0), comments.get(0).contains("superseded by master"));
    }

    /** An accepted status is written once, with no retry. */
    @Test(timeout = 30000)
    public void anAcceptedStatusIsNotRetried() {
        refuseStatusesContaining = "text the reason does not contain";
        reporter.report(new RemediationPass("job-1", PR, HEAD), blocked("nothing to do"));
        Assert.assertTrue(refused.isEmpty());
        Assert.assertEquals(1, writesTo("statuses/" + HEAD).size());
    }

    /** The status description is the outcome and the reason, whitespace collapsed; without a reason, the outcome. */
    @Test(timeout = 30000)
    public void theStatusDescribesTheOutcome() {
        JobCompletionEvent event = blocked("line one\n\n  line two");
        Assert.assertEquals("BLOCKED (already_done): line one line two",
                reporter.status(event, "line one\n\n  line two").description());
        Assert.assertEquals("BLOCKED (already_done)", reporter.status(event, null).description());
        Assert.assertEquals(RemediationOutcomeReporter.STATUS_CONTEXT, reporter.status(event, null).context());
    }

    /**
     * A pass registered without the head it was sent for (a conflict-resolution
     * pass submitted before it named one) is not reported on whatever the head
     * is now: a person may have pushed a newer commit since.
     */
    @Test(timeout = 30000)
    public void aPassWithNoRecordedHeadIsNotMarked() {
        reporter.report(new RemediationPass("job-1", PR, null), blocked("conflict left unresolved"));
        Assert.assertTrue(writesTo("").isEmpty());
    }

    /** A head that moved past the pass's commit is not marked. */
    @Test(timeout = 30000)
    public void aNewerHeadIsNotMarked() {
        reporter.report(new RemediationPass("job-1", PR, "def456"), blocked("stale"));
        Assert.assertTrue(writesTo("").isEmpty());
    }

    /** A pass that succeeded is not a stopped pass. */
    @Test(timeout = 30000)
    public void aSuccessfulPassIsNotReported() {
        reporter.report(new RemediationPass("job-1", PR, HEAD),
                JobCompletionEvent.success("job-1", "Review the branch"));
        Assert.assertTrue(writesTo("").isEmpty());
    }

    /**
     * A review pass that settled the loop without a change, but whose settled
     * test run the controller could not start, is reported: no agent is at work
     * and no test run follows, so the pull request goes to needs attention with
     * the reason the test run is missing.
     */
    @Test(timeout = 30000)
    public void aSettledPassWhoseTestRunWasRefusedIsReported() {
        JobCompletionEvent settled = JobCompletionEvent.success("job-1", "Review the branch")
                .withGitInfo("feature/x", null, List.of(), List.of(), false)
                .withSettledCiRefused(true);
        Assert.assertTrue(settled.isSettledCiRefused());
        Assert.assertFalse(settled.isStoppedWithoutChange());
        reporter.report(new RemediationPass("job-1", PR, HEAD), settled);

        List<String> statuses = writesTo("statuses/" + HEAD);
        Assert.assertEquals(1, statuses.size());
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("\"state\":\"failure\""));
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("the test run could not be started"));
        List<String> comments = writesTo("issues/5/comments");
        Assert.assertEquals(1, comments.size());
        Assert.assertTrue(comments.get(0), comments.get(0).contains("could not start the full test run"));
        Assert.assertTrue(comments.get(0), comments.get(0).contains("ci: needs attention"));
    }

    /**
     * A settled pass whose test run started is not reported, and neither is a
     * refused start recorded on a pass that did not settle the loop: that pass
     * pushed a change, so a new pipeline run follows it.
     */
    @Test(timeout = 30000)
    public void aRefusedStartIsReportedOnlyForASettledPass() {
        JobCompletionEvent started = JobCompletionEvent.success("job-1", "Review the branch")
                .withGitInfo("feature/x", null, List.of(), List.of(), false)
                .withSettledCiRefused(false);
        Assert.assertTrue(started.isSettledWithoutReview());
        Assert.assertFalse(started.isSettledCiRefused());
        reporter.report(new RemediationPass("job-1", PR, HEAD), started);

        JobCompletionEvent changed = JobCompletionEvent.success("job-1", "Review the branch")
                .withGitInfo("feature/x", "fff999", List.of("A.java"), List.of(), true)
                .withSettledCiRefused(true);
        Assert.assertFalse(changed.isSettledWithoutReview());
        Assert.assertFalse("the flag only counts on a settled pass", changed.isSettledCiRefused());
        reporter.report(new RemediationPass("job-1", PR, HEAD), changed);

        Assert.assertTrue(writesTo("").isEmpty());
    }

    /**
     * The outcome phrase and reason of a refused settled start describe the
     * missing test run, taking precedence over the job's own status and error.
     */
    @Test(timeout = 30000)
    public void aRefusedStartDescribesTheMissingTestRun() {
        JobCompletionEvent settled = JobCompletionEvent.success("job-1", "Review the branch")
                .withGitInfo("feature/x", null, List.of(), List.of(), false);
        Assert.assertEquals("SUCCESS", settled.outcomeLabel());
        Assert.assertEquals("no reason was given", settled.stopReason());

        settled.withSettledCiRefused(true);
        Assert.assertEquals("without a change, but the test run could not be started", settled.outcomeLabel());
        Assert.assertEquals("the controller could not start the full test run of the branch and its "
                + "companion pull requests", settled.stopReason());
    }

    /**
     * A failed pass that still committed or pushed changed its branch, so a new
     * pipeline run re-derives the label; nothing is reported for it.
     */
    @Test(timeout = 30000)
    public void aFailedPassThatCommittedIsNotReported() {
        JobCompletionEvent committed = JobCompletionEvent.failed("job-1", "Resolve test failures",
                "push rejected", null).withGitInfo("feature/x", "fff999", List.of(), List.of(), false);
        Assert.assertFalse(committed.isStoppedWithoutChange());
        reporter.report(new RemediationPass("job-1", PR, HEAD), committed);

        JobCompletionEvent pushed = JobCompletionEvent.failed("job-1", "Resolve test failures",
                "late failure", null).withGitInfo("feature/x", null, List.of("A.java"), List.of(), true);
        Assert.assertFalse(pushed.isStoppedWithoutChange());
        reporter.report(new RemediationPass("job-1", PR, HEAD), pushed);

        Assert.assertTrue(writesTo("").isEmpty());
    }

    /** A pass whose event carries no reason says so rather than writing an empty description. */
    @Test(timeout = 30000)
    public void aMissingReasonIsNamed() {
        reporter.report(new RemediationPass("job-1", PR, HEAD),
                JobCompletionEvent.failed("job-1", "Resolve test failures", "   ", null));
        List<String> statuses = writesTo("statuses/" + HEAD);
        Assert.assertEquals(1, statuses.size());
        Assert.assertTrue(statuses.get(0), statuses.get(0).contains("\"description\":\"FAILED: no reason was given\""));
    }

    /**
     * A pass is about the head it was sent for, compared without regard to case;
     * a different head is not, and a pass registered with no commit is about no
     * head, so its outcome is never pinned on a commit it may not have seen.
     */
    @Test(timeout = 30000)
    public void aPassIsAboutOnlyItsTriggerCommit() {
        Assert.assertTrue(new RemediationPass("j", PR, "ABC123").isAbout(HEAD));
        Assert.assertFalse(new RemediationPass("j", PR, "abc124").isAbout(HEAD));
        Assert.assertFalse(new RemediationPass("j", PR, HEAD).isAbout(null));
        Assert.assertFalse(new RemediationPass("j", PR, null).isAbout(HEAD));
        Assert.assertFalse(new RemediationPass("j", PR, "").isAbout(HEAD));
    }

    /**
     * A description longer than GitHub accepts is cut to the limit with an
     * ellipsis; one at the limit is sent whole; a missing one is sent empty.
     */
    @Test(timeout = 30000)
    public void aLongStatusDescriptionIsShortened() {
        String atLimit = "x".repeat(CommitStatus.MAX_DESCRIPTION);
        Assert.assertTrue(new CommitStatus("c", CommitStatus.FAILURE, atLimit).toJson()
                .contains("\"description\":\"" + atLimit + "\""));

        String json = new CommitStatus("c", CommitStatus.FAILURE, atLimit + "y").toJson();
        Assert.assertTrue(json, json.contains("\"description\":\""
                + "x".repeat(CommitStatus.MAX_DESCRIPTION - 1) + "…\""));

        Assert.assertEquals("{\"state\":\"failure\",\"context\":\"c\",\"description\":\"\"}",
                new CommitStatus("c", CommitStatus.FAILURE, null).toJson());
    }

    /**
     * Through the lifecycle recorder: a registered remediation pass that ends
     * blocked is reported; an unregistered job (a person's work) is not.
     */
    @Test(timeout = 30000)
    public void theRecorderReportsOnlyRegisteredPasses() throws Exception {
        File dir = Files.createTempDirectory("rem-outcome").toFile();
        dir.deleteOnExit();
        RemediationStateStore store = new RemediationStateStore(
                new File(dir, "remediation").getAbsolutePath());
        store.initialize();
        try {
            JobLifecycleRecorder recorder = new JobLifecycleRecorder(null, store, reporter);
            store.registerJob(new RemediationPass("job-1", PR, HEAD));
            Assert.assertEquals(HEAD, store.registeredPass("job-1").triggerCommit());

            recorder.recordTerminal("ws-1", CodingAgentJobEvent.blocked("job-2", "person",
                    new BlockReport(BlockReport.OUT_OF_SCOPE, "not mine", false)));
            Assert.assertTrue("an unregistered job is not reported", writesTo("").isEmpty());

            recorder.recordTerminal("ws-1", blocked("nothing left to do"));
            Assert.assertEquals(1, writesTo("statuses/" + HEAD).size());
            Assert.assertNull("the registration is finished with", store.registeredPass("job-1"));
        } finally {
            store.close();
        }
    }
}
