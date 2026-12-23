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

import io.flowtree.github.PullRequestEscalation;
import io.flowtree.github.ReviewActivity;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Covers the repeat skip of the per-PR remediation gate: a pass re-triggered on
 * the commit the last dispatched pass ran on, of the same kind, with no review
 * thread opened since, is skipped without being counted, while a new commit, a
 * new review thread or a different kind of pass still dispatches.
 */
public class RemediationRepeatPassTest extends TestSuiteBase {

    /** The label CI gives an auto-review pass. */
    private static final String REVIEW = "Review branch changes";

    /** The link of a review thread already open when the first pass ran. */
    private static final String OLD_THREAD = "https://github.com/o/r/pull/1#discussion_r1";

    /** The link of a review thread opened later. */
    private static final String NEW_THREAD = "https://github.com/o/r/pull/1#discussion_r2";

    /** Creates and initialises a store backed by a fresh temp HSQLDB. */
    private static RemediationStateStore newStore(File dir) {
        RemediationStateStore store = new RemediationStateStore(
                new File(dir, "remediation").getAbsolutePath());
        store.initialize();
        return store;
    }

    /** Returns the activity of a pass labelled {@code label} with {@code threads} unresolved. */
    private static ReviewActivity activity(String label, String... threads) {
        return new ReviewActivity(label, Set.of(threads));
    }

    /** Returns an open pull request whose unresolved threads have {@code threads} as links. */
    private static PullRequestEscalation pullRequest(String... threads) {
        List<PullRequestEscalation.Finding> findings = new ArrayList<>();
        for (String thread : threads) {
            findings.add(PullRequestEscalation.Finding.reviewComment("A.java", 3, thread, "fix this"));
        }
        return new PullRequestEscalation("https://github.com/o/r/pull/1", findings, List.of(), true);
    }

    /** The same pass on the same commit, with the same threads open, is skipped and not counted. */
    @Test(timeout = 30000)
    public void samePassOnTheSameCommitIsSkipped() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            store.evaluateSubmission("ws", 10, null, activity(REVIEW, OLD_THREAD));
            store.registerJob("job-1", "ws");
            store.completeJob("job-1", "ws", "b", "c1", true);

            assertSame("the loop's own commit dispatches", RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD)));
            assertEquals(2, store.get("ws").getPassCount());
            assertSame(RemediationStateStore.Decision.ALREADY_REVIEWED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD)));
            assertEquals("a skipped repeat is not counted", 2, store.get("ws").getPassCount());
        } finally {
            store.close();
        }
    }

    /** A new commit, a new review thread, or a different kind of pass each dispatch. */
    @Test(timeout = 30000)
    public void somethingNewDispatches() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD));
            assertSame("a new review thread", RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD, NEW_THREAD)));
            assertSame("a different kind of pass", RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity("Resolve build failure",
                            OLD_THREAD, NEW_THREAD)));
            assertSame("a new commit", RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c2", activity("Resolve build failure",
                            OLD_THREAD, NEW_THREAD)));
        } finally {
            store.close();
        }
    }

    /** A thread resolved since the last pass is not new activity, so the repeat is still skipped. */
    @Test(timeout = 30000)
    public void aResolvedThreadIsNotNewActivity() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD, NEW_THREAD));
            assertSame(RemediationStateStore.Decision.ALREADY_REVIEWED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, NEW_THREAD)));
        } finally {
            store.close();
        }
    }

    /** Without known review activity, or without a commit, a pass is never taken for a repeat. */
    @Test(timeout = 30000)
    public void unknownActivityNeverSkips() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            store.evaluateSubmission("ws", 10, "c1", activity(REVIEW));
            assertSame(RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", (ReviewActivity) null));
            assertSame(RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1"));
            store.evaluateSubmission("ws", 10, null, activity(REVIEW));
            assertSame(RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, null, activity(REVIEW)));
        } finally {
            store.close();
        }
    }

    /** The last pass's commit and activity survive a controller restart, including an empty thread set. */
    @Test(timeout = 30000)
    public void theLastPassSurvivesARestart() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        store.evaluateSubmission("ws", 10, "c1", activity(REVIEW));
        store.close();

        RemediationStateStore reopened = newStore(dir);
        try {
            RemediationState state = reopened.get("ws");
            assertEquals("c1", state.getLastDispatchedCommit());
            assertEquals(activity(REVIEW), state.getLastReviewed());
            assertSame(RemediationStateStore.Decision.ALREADY_REVIEWED,
                    reopened.evaluateSubmission("ws", 10, "c1", activity(REVIEW)));
        } finally {
            reopened.close();
        }
    }

    /** A database created before the columns existed gains them, and keeps its count. */
    @Test(timeout = 30000)
    public void anEarlierDatabaseIsMigrated() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        String path = new File(dir, "remediation").getAbsolutePath();
        try (Connection connection = DriverManager.getConnection(
                "jdbc:hsqldb:file:" + path + ";shutdown=true", "SA", "");
             Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE pr_remediation (workstream_id VARCHAR(255) PRIMARY KEY, "
                    + "repo_url VARCHAR(1000), branch VARCHAR(255), "
                    + "consecutive_no_progress INTEGER DEFAULT 0 NOT NULL, "
                    + "last_produced_commit VARCHAR(64), notified BOOLEAN DEFAULT FALSE NOT NULL, "
                    + "updated_at TIMESTAMP)");
            stmt.execute("INSERT INTO pr_remediation (workstream_id, consecutive_no_progress) "
                    + "VALUES ('ws', 3)");
            stmt.execute("SHUTDOWN");
        }

        RemediationStateStore store = newStore(dir);
        try {
            assertTrue(store.isOpen());
            assertEquals(3, store.get("ws").getPassCount());
            assertNull(store.get("ws").getLastReviewed());
            store.evaluateSubmission("ws", 10, "c1", activity(REVIEW));
            assertSame(RemediationStateStore.Decision.ALREADY_REVIEWED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW)));
        } finally {
            store.close();
        }
    }

    /** The guard skips a repeat it finds through the pull request lookup, and says why. */
    @Test(timeout = 30000)
    public void theGuardSkipsARepeatOfThePullRequest() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            List<PullRequestEscalation> current = new ArrayList<>(List.of(pullRequest(OLD_THREAD)));
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 10, (ws, msg) -> true,
                    ws -> null, ws -> current.get(0));

            assertNull(guard.skipReason("ws", true, "c1", REVIEW));
            String reason = guard.skipReason("ws", true, "c1", REVIEW);
            assertTrue(String.valueOf(reason), reason != null && reason.contains("c1"));

            current.set(0, pullRequest(OLD_THREAD, NEW_THREAD));
            assertNull("a new review thread dispatches", guard.skipReason("ws", true, "c1", REVIEW));
            assertNull("a new commit dispatches", guard.skipReason("ws", true, "c2", REVIEW));
        } finally {
            store.close();
        }
    }

    /**
     * A repeat of a pass that ended without a change to review — what a pull
     * request whose companion branch moved, but whose own head did not, submits —
     * is reported as settled, so the controller can treat it as a clean review
     * and start the test runs. A repeat of a pass still running is skipped but
     * not settled, and the cap is a skip of another kind: it stops the loop
     * pending a person.
     */
    @Test(timeout = 30000)
    public void theGuardSettlesOnlyARepeatOfASettledPass() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 3, (ws, msg) -> true,
                    ws -> null, ws -> pullRequest(OLD_THREAD));

            RemediationBudgetGuard.Admission first = guard.admit("ws", true, "c1", REVIEW);
            assertNull("the first pass on the head dispatches", first.skip());
            guard.dispatched("job-1", "ws", first);
            RemediationBudgetGuard.Skip running = guard.skip("ws", true, "c1", REVIEW);
            assertTrue("a repeat while the pass runs is skipped", running != null);
            assertFalse("a pass still running has not settled the loop", running.settled());
            assertTrue(running.reason().contains("has not settled"));

            store.completeJob("job-1", "ws", "b", null, true, true);
            RemediationBudgetGuard.Skip settled = guard.skip("ws", true, "c1", REVIEW);
            assertTrue("the same head with nothing new, after a clean pass, is settled",
                    settled != null && settled.settled());
            assertTrue(settled.reason().contains("already ran on commit c1"));

            store.registerJob("job-2", "ws");
            store.completeJob("job-2", "ws", "b", "c2", true);
            assertNull("the loop's own new head dispatches", guard.skip("ws", true, "c2", REVIEW));
            store.registerJob("job-3", "ws");
            store.completeJob("job-3", "ws", "b", "c3", true);
            assertNull(guard.skip("ws", true, "c3", REVIEW));
            store.registerJob("job-4", "ws");
            store.completeJob("job-4", "ws", "b", "c4", true);
            RemediationBudgetGuard.Skip cap = guard.skip("ws", true, "c4", REVIEW);
            assertTrue("the cap is reached", cap != null && cap.reason().contains("cap"));
            assertFalse("the cap is not a settled review", cap.settled());
            assertNull("a submission that is not a remediation pass is never skipped",
                    guard.skip("ws", false, "c4", REVIEW));
        } finally {
            store.close();
        }
    }

    /**
     * A pass a person requested is never skipped as a repeat: not of a pass still
     * unsettled, not of a settled one, and not while a thread waits. It is
     * counted and recorded as the last dispatch, so an automated repeat of it is
     * still skipped afterwards.
     */
    @Test(timeout = 30000)
    public void aPersonsRequestedPassIsNeverARepeat() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            assertSame(RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "d1"));
            assertSame("an automated repeat of an unsettled pass is skipped",
                    RemediationStateStore.Decision.ALREADY_REVIEWED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "dx"));
            assertSame("a person's repeat of an unsettled pass dispatches",
                    RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "d2", true));
            assertEquals("d2", store.get("ws").getLastDispatchId());

            store.registerJob(new RemediationPass("person-1", "ws", "c1", "d2"));
            assertTrue(store.completeJob("person-1", "ws", "b", null, true, true).isLastPassSettled());
            assertSame("an automated repeat of the person's settled pass is skipped as settled",
                    RemediationStateStore.Decision.ALREADY_SETTLED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD)));
            assertSame("a person's repeat of a settled pass dispatches",
                    RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "d3", true));
            assertFalse("the person's new pass has not ended", store.get("ws").isLastPassSettled());

            store.registerJob(new RemediationPass("person-2", "ws", "c1", "d3"));
            store.completeJob("person-2", "ws", "b", null, true, true);
            ReviewActivity waiting = new ReviewActivity(REVIEW, Set.of(OLD_THREAD), Set.of(OLD_THREAD));
            assertSame("an automated repeat while a thread waits is unanswered",
                    RemediationStateStore.Decision.UNANSWERED_THREADS,
                    store.evaluateSubmission("ws", 10, "c1", waiting));
            assertSame("a person's repeat while a thread waits dispatches",
                    RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", waiting, "d4", true));
            assertEquals("each person's pass restarts the count at one", 1, store.get("ws").getPassCount());
        } finally {
            store.close();
        }
    }

    /**
     * A pass that failed, or was cancelled, without committing does not settle
     * the loop: its repeat is skipped as {@code ALREADY_REVIEWED}, never as
     * {@code ALREADY_SETTLED}, so a failed review is not taken for a clean one.
     */
    @Test(timeout = 30000)
    public void aFailedOrCancelledPassDoesNotSettle() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            assertSame(RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD)));
            store.registerJob(new RemediationPass("failed", "ws", "c1"));
            assertNull("a failed pass records nothing", store.completeJob("failed", "ws", "b", null, true, false));
            assertFalse(store.get("ws").isLastPassSettled());
            assertSame(RemediationStateStore.Decision.ALREADY_REVIEWED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD)));

            store.registerJob(new RemediationPass("cancelled", "ws", "c1"));
            assertNull("a cancelled run is not a completed pass, even if it reports settled",
                    store.completeJob("cancelled", "ws", "b", null, false, true));
            assertFalse(store.get("ws").isLastPassSettled());
            assertSame(RemediationStateStore.Decision.ALREADY_REVIEWED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD)));
            assertEquals("skipped repeats are not counted", 1, store.get("ws").getPassCount());
        } finally {
            store.close();
        }
    }

    /**
     * Only the last dispatched pass settles the loop: an earlier pass, sent for
     * another commit, finishing late leaves the record unsettled, and so does a
     * pass registered without a trigger commit. A new dispatch clears a settled
     * record, since its pass has not ended yet.
     */
    @Test(timeout = 30000)
    public void onlyTheLastDispatchedPassSettles() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "d1");
            store.registerJob(new RemediationPass("old", "ws", "c0", "d0"));
            RemediationState late = store.completeJob("old", "ws", "b", null, true, true);
            assertFalse("a pass of an earlier dispatch does not settle the last one",
                    late != null && late.isLastPassSettled());
            store.registerJob(new RemediationPass("unnamed", "ws", "c1"));
            store.completeJob("unnamed", "ws", "b", null, true, true);
            assertFalse("a pass with no dispatch identity cannot be tied to the last dispatch",
                    store.get("ws").isLastPassSettled());

            store.registerJob(new RemediationPass("current", "ws", "c1", "d1"));
            RemediationState settled = store.completeJob("current", "ws", "b", null, true, true);
            assertTrue(settled.isLastPassSettled());
            assertEquals("settling does not count a pass", 1, settled.getPassCount());
            assertNull("settling records no produced commit", settled.getLastProducedCommit());
            assertSame(RemediationStateStore.Decision.ALREADY_SETTLED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD)));

            assertSame("a new review thread dispatches again", RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD, NEW_THREAD), "d2"));
            assertFalse("the new pass has not ended", store.get("ws").isLastPassSettled());
            assertSame(RemediationStateStore.Decision.ALREADY_REVIEWED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD, NEW_THREAD)));
        } finally {
            store.close();
        }
    }

    /**
     * A settled pass that committed only ignored paths records both its commit
     * and the settlement, and the settlement survives a controller restart.
     */
    @Test(timeout = 30000)
    public void theSettlementIsPersistedWithTheProducedCommit() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "d1");
            store.registerJob(new RemediationPass("job-1", "ws", "c1", "d1"));
            RemediationState next = store.completeJob("job-1", "ws", "b", "ignored-sha", true, true);
            assertEquals("ignored-sha", next.getLastProducedCommit());
            assertTrue(next.isLastPassSettled());
        } finally {
            store.close();
        }
        RemediationStateStore reopened = newStore(dir);
        try {
            RemediationState state = reopened.get("ws");
            assertTrue("the settlement survives a restart", state.isLastPassSettled());
            assertEquals("ignored-sha", state.getLastProducedCommit());
            assertEquals("c1", state.getLastDispatchedCommit());
        } finally {
            reopened.close();
        }
    }

    /**
     * Through the controller's terminal-event recorder: a remediation pass that
     * succeeds with nothing to commit settles the loop, one that fails does not.
     */
    @Test(timeout = 30000)
    public void theRecorderSettlesOnlyAPassThatEndedWithoutAChange() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            JobLifecycleRecorder recorder = new JobLifecycleRecorder(null, store);
            store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "d1");
            store.registerJob(new RemediationPass("failed", "ws", "c1", "d1"));
            recorder.recordTerminal("ws", JobCompletionEvent.failed("failed", REVIEW, "boom", null)
                    .withGitInfo("b", null, List.of(), List.of(), false));
            assertFalse("a failed pass does not settle", store.get("ws").isLastPassSettled());

            store.registerJob(new RemediationPass("clean", "ws", "c1", "d1"));
            recorder.recordTerminal("ws", JobCompletionEvent.success("clean", REVIEW)
                    .withGitInfo("b", null, List.of(), List.of(), false));
            assertTrue("a clean pass settles", store.get("ws").isLastPassSettled());
        } finally {
            store.close();
        }
    }

    /** When no pull request can be found the guard never skips a pass as a repeat. */
    @Test(timeout = 30000)
    public void noPullRequestNeverSkips() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 10, (ws, msg) -> true,
                    ws -> null, ws -> PullRequestEscalation.NONE);
            assertNull(guard.skipReason("ws", true, "c1", REVIEW));
            assertNull(guard.skipReason("ws", true, "c1", REVIEW));
            assertNull(store.get("ws").getLastReviewed());
        } finally {
            store.close();
        }
    }

    /** At the cap a repeat still surfaces the one-time ping rather than being silently skipped. */
    @Test(timeout = 30000)
    public void atTheCapARepeatStillPingsAPerson() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            store.evaluateSubmission("ws", 2, null, activity(REVIEW, OLD_THREAD));
            store.registerJob("job-1", "ws");
            store.completeJob("job-1", "ws", "b", "c1", true);
            assertSame(RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 2, "c1", activity(REVIEW, OLD_THREAD)));

            assertSame("the exhausted cap outranks the repeat skip, so a person is pinged once",
                    RemediationStateStore.Decision.BUDGET_SPENT_NOTIFY,
                    store.evaluateSubmission("ws", 2, "c1", activity(REVIEW, OLD_THREAD)));
            assertSame("after the one ping the repeating cap stays silent",
                    RemediationStateStore.Decision.BUDGET_SPENT_SILENT,
                    store.evaluateSubmission("ws", 2, "c1", activity(REVIEW, OLD_THREAD)));
        } finally {
            store.close();
        }
    }

    /** A thread listing that was truncated or could not be read is unknown activity, never a repeat. */
    @Test(timeout = 30000)
    public void anIncompleteThreadListingNeverSkips() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            PullRequestEscalation incomplete = new PullRequestEscalation(
                    "https://github.com/o/r/pull/1",
                    List.of(PullRequestEscalation.Finding.reviewComment("A.java", 3, OLD_THREAD, "x")),
                    List.of(), false);
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 10, (ws, msg) -> true,
                    ws -> null, ws -> incomplete);
            assertNull(guard.skipReason("ws", true, "c1", REVIEW));
            assertNull("an incomplete listing cannot establish a repeat",
                    guard.skipReason("ws", true, "c1", REVIEW));
            assertNull(store.get("ws").getLastReviewed());
        } finally {
            store.close();
        }
    }

    /** A thread without a stable link is unknown activity, so it never establishes a repeat. */
    @Test(timeout = 30000)
    public void aThreadWithoutALinkNeverSkips() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            PullRequestEscalation noLink = new PullRequestEscalation(
                    "https://github.com/o/r/pull/1",
                    List.of(PullRequestEscalation.Finding.reviewComment("A.java", 3, null, "x")),
                    List.of(), true);
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 10, (ws, msg) -> true,
                    ws -> null, ws -> noLink);
            assertNull(guard.skipReason("ws", true, "c1", REVIEW));
            assertNull("a thread with no link cannot establish a repeat",
                    guard.skipReason("ws", true, "c1", REVIEW));
        } finally {
            store.close();
        }
    }

    /** The stored form of the activity reads back as the same activity. */
    @Test(timeout = 30000)
    public void activityRoundTrips() {
        ReviewActivity original = activity(REVIEW, OLD_THREAD, NEW_THREAD);
        assertEquals(original, ReviewActivity.decode(original.encode()));
        assertEquals(activity(""), ReviewActivity.decode(activity(null).encode()));
        assertNull(ReviewActivity.decode(null));
        assertNull("no pull request, no activity", PullRequestEscalation.NONE.reviewActivity(REVIEW));
        assertNull("an incomplete thread listing is unknown activity",
                new PullRequestEscalation("https://github.com/o/r/pull/1", List.of(), List.of(), false)
                        .reviewActivity(REVIEW));
        assertNull("a thread with no link is unknown activity",
                new PullRequestEscalation("https://github.com/o/r/pull/1",
                        List.of(PullRequestEscalation.Finding.reviewComment("A.java", 3, null, "x")),
                        List.of(), true).reviewActivity(REVIEW));
        assertFalse(activity(REVIEW).hasNothingNewSince(null));
    }

    /**
     * Two passes sent for the same commit, the second because a review thread
     * opened: the first one ending cleanly while the second runs does not settle
     * the loop, so a repeat of the second is not taken for a clean review. Only
     * the second pass ending cleanly settles it.
     */
    @Test(timeout = 30000)
    public void anEarlierPassOnTheSameCommitDoesNotSettleALaterOne() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 10, (ws, msg) -> true,
                    ws -> null, ws -> pullRequest(OLD_THREAD, NEW_THREAD));
            assertSame(RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "d1"));
            store.registerJob(new RemediationPass("first", "ws", "c1", "d1"));
            assertEquals("d1", store.get("ws").getLastDispatchId());

            RemediationBudgetGuard.Admission second = guard.admit("ws", true, "c1", REVIEW);
            assertNull("a new review thread sends a second pass", second.skip());
            Assert.assertEquals("the new dispatch is recorded when it is decided",
                    second.dispatchId(), store.get("ws").getLastDispatchId());
            guard.dispatched("second", "ws", second);
            assertEquals(second.dispatchId(), store.registeredPass("second").dispatchId());

            RemediationState late = store.completeJob("first", "ws", "b", null, true, true);
            assertFalse("the earlier pass does not settle the later one",
                    late != null && late.isLastPassSettled());
            RemediationBudgetGuard.Skip running = guard.skip("ws", true, "c1", REVIEW);
            assertTrue(running != null);
            assertFalse("the second pass is still running", running.settled());

            assertTrue(store.completeJob("second", "ws", "b", null, true, true).isLastPassSettled());
            RemediationBudgetGuard.Skip settled = guard.skip("ws", true, "c1", REVIEW);
            assertTrue("the last pass ending cleanly settles the loop",
                    settled != null && settled.settled());
        } finally {
            store.close();
        }
    }

    /**
     * An earlier pass finishing between a new dispatch and the registration of
     * that dispatch's job settles nothing, since the new dispatch has no job yet.
     */
    @Test(timeout = 30000)
    public void aPassEndingBeforeTheNextJobIsRegisteredDoesNotSettle() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "d1");
            store.registerJob(new RemediationPass("first", "ws", "c1", "d1"));
            assertSame(RemediationStateStore.Decision.DISPATCH,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD, NEW_THREAD), "d2"));
            store.completeJob("first", "ws", "b", null, true, true);
            assertFalse(store.get("ws").isLastPassSettled());
            assertSame(RemediationStateStore.Decision.ALREADY_REVIEWED,
                    store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD, NEW_THREAD)));
        } finally {
            store.close();
        }
    }

    /**
     * The identity of the last dispatch and the identity each registered job
     * carries both survive a controller restart, so a pass that ends after one
     * still settles the loop when it is the last dispatch's, and only then.
     */
    @Test(timeout = 30000)
    public void theDispatchIdentityIsPersisted() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            store.evaluateSubmission("ws", 10, "c1", activity(REVIEW, OLD_THREAD), "d1");
            store.registerJob(new RemediationPass("earlier", "ws", "c1", "d0"));
            store.registerJob(new RemediationPass("job-1", "ws", "c1", "d1"));
            store.registerJob(new RemediationPass("blank", "ws", "c1", ""));
            store.registerJob("legacy", "ws");
            Assert.assertEquals("registering does not change the record", "d1", store.get("ws").getLastDispatchId());
            store.registerJob(new RemediationPass("no-record", "ws-without-dispatch", "c1", "d1"));
            assertNull("registering does not create a record",
                    store.get("ws-without-dispatch").getLastDispatchedCommit());
        } finally {
            store.close();
        }
        RemediationStateStore reopened = newStore(dir);
        try {
            assertEquals("d1", reopened.get("ws").getLastDispatchId());
            assertEquals(new RemediationPass("job-1", "ws", "c1", "d1"), reopened.registeredPass("job-1"));
            assertNull("an empty identity is stored as none", reopened.registeredPass("blank").dispatchId());
            assertNull(reopened.registeredPass("legacy").dispatchId());
            for (String job : List.of("earlier", "blank", "legacy")) {
                assertFalse(job + " is not the pass of the last dispatch",
                        reopened.completeJob(job, "ws", "b", null, true, true).isLastPassSettled());
            }
            assertFalse(reopened.get("ws").isLastPassSettled());
            assertTrue(reopened.completeJob("job-1", "ws", "b", null, true, true).isLastPassSettled());
        } finally {
            reopened.close();
        }
    }

    /**
     * Two passes admitted for the same commit whose jobs are registered in the
     * reverse order: the earlier pass is registered last, yet its clean end does
     * not settle the later pass still running, because the identity of the last
     * dispatch was fixed when it was decided, not when its job was registered.
     */
    @Test(timeout = 30000)
    public void aLateRegistrationOfAnEarlierPassDoesNotSettleTheLaterOne() throws Exception {
        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            List<PullRequestEscalation> current = new ArrayList<>(List.of(pullRequest(OLD_THREAD)));
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 10, (ws, msg) -> true,
                    ws -> null, ws -> current.get(0));
            RemediationBudgetGuard.Admission a = guard.admit("ws", true, "c1", REVIEW);
            current.set(0, pullRequest(OLD_THREAD, NEW_THREAD));
            RemediationBudgetGuard.Admission b = guard.admit("ws", true, "c1", REVIEW);
            assertNull(a.skip());
            assertNull(b.skip());
            assertFalse("each dispatch has its own identity", a.dispatchId().equals(b.dispatchId()));

            guard.dispatched("job-b", "ws", b);
            guard.dispatched("job-a", "ws", a);
            assertEquals(b.dispatchId(), store.get("ws").getLastDispatchId());

            RemediationState late = store.completeJob("job-a", "ws", "b", null, true, true);
            assertFalse("the earlier pass does not settle the later one",
                    late != null && late.isLastPassSettled());
            RemediationBudgetGuard.Skip running = guard.skip("ws", true, "c1", REVIEW);
            assertTrue(running != null);
            assertFalse("the later pass is still running", running.settled());

            assertTrue(store.completeJob("job-b", "ws", "b", null, true, true).isLastPassSettled());
            RemediationBudgetGuard.Skip settled = guard.skip("ws", true, "c1", REVIEW);
            assertTrue(settled != null && settled.settled());
        } finally {
            store.close();
        }
    }

    /**
     * A submission the guard does not gate — not a remediation pass, or a guard
     * with no store — is admitted with no dispatch identity and registers nothing
     * that could settle the loop; a skipped one carries its skip and no identity.
     */
    @Test(timeout = 30000)
    public void anUngatedOrSkippedAdmissionCarriesNoDispatchIdentity() throws Exception {
        RemediationBudgetGuard.Admission ungated = new RemediationBudgetGuard(null, 10, (ws, msg) -> true)
                .admit("ws", true, "c1", REVIEW);
        assertNull(ungated.skip());
        assertNull(ungated.dispatchId());
        assertTrue(ungated.remediationPass());
        assertEquals("c1", ungated.triggerCommit());

        File dir = Files.createTempDirectory("remediation-repeat").toFile();
        RemediationStateStore store = newStore(dir);
        try {
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 10, (ws, msg) -> true,
                    ws -> null, ws -> pullRequest(OLD_THREAD));
            RemediationBudgetGuard.Admission person = guard.admit("ws", false, "c1", REVIEW);
            assertNull(person.skip());
            assertNull(person.dispatchId());
            guard.dispatched("human-1", "ws", person);
            assertNull("a person's job is not registered", store.registeredPass("human-1"));
            assertNull(guard.admit("", true, "c1", REVIEW).dispatchId());

            RemediationBudgetGuard.Admission first = guard.admit("ws", true, "c1", REVIEW);
            RemediationBudgetGuard.Admission repeat = guard.admit("ws", true, "c1", REVIEW);
            assertTrue(repeat.skip() != null);
            assertNull("a skip records no dispatch", repeat.dispatchId());
            Assert.assertEquals("the skip leaves the last dispatch in place",
                    first.dispatchId(), store.get("ws").getLastDispatchId());
        } finally {
            store.close();
        }
    }

    /** The record settles only for the pass carrying the identity of its last dispatch. */
    @Test(timeout = 30000)
    public void theRecordSettlesOnlyForItsLastDispatch() {
        RemediationState dispatched = RemediationState.empty("ws").afterDispatch("c1", activity(REVIEW), "d1");
        assertEquals("d1", dispatched.getLastDispatchId());
        assertSame(dispatched, dispatched.afterPassSettled(new RemediationPass("j", "ws", "c1", "d0")));
        assertSame(dispatched, dispatched.afterPassSettled(new RemediationPass("j", "ws", "c1")));
        RemediationState settled = dispatched.afterPassSettled(new RemediationPass("j", "ws", "c1", "d1"));
        assertTrue(settled.isLastPassSettled());
        assertEquals("d1", settled.afterNotified().getLastDispatchId());
        assertEquals("d1", settled.afterForeignCommitReset().getLastDispatchId());
        assertEquals("d1", settled.withProducedCommit("p").getLastDispatchId());
        assertTrue(settled.afterNotified().isLastPassSettled());

        RemediationState next = settled.afterDispatch("c1", activity(REVIEW), "d2");
        assertEquals("d2", next.getLastDispatchId());
        assertFalse("a new dispatch has not settled", next.isLastPassSettled());
        assertSame(next, next.afterPassSettled(new RemediationPass("j", "ws", "c1", "d1")));

        RemediationState anonymous = settled.afterDispatch();
        assertNull("a dispatch without an identity", anonymous.getLastDispatchId());
        assertSame("nothing settles a dispatch without an identity", anonymous,
                anonymous.afterPassSettled(new RemediationPass("j", "ws", "c1")));
    }
}
