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
import io.flowtree.github.ReviewThread;
import io.flowtree.github.ReviewThreadListing;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Covers how the per-PR remediation gate treats a branch whose pull request
 * owns a companion pull request in a dependent repository: the companion's head
 * and review threads are part of the activity a pass ran against, and a pass
 * that ended without a change while a review thread waited for an answer does
 * not settle the loop.
 */
public class RemediationCompanionActivityTest extends TestSuiteBase {

    /** The pull request of the workstream's own repository. */
    private static final RemediationTarget PR = new RemediationTarget("ws", null);

    /** The label CI gives an auto-review pass. */
    private static final String REVIEW = "Review branch changes";

    /** The owning pull request's page. */
    private static final String OWNING = "https://github.com/o/app/pull/1";

    /** The root comment of a review thread on the companion pull request. */
    private static final String COMPANION_THREAD = "https://github.com/o/lib/pull/7#discussion_r10";

    /** The owner's follow-up on that thread, with no agent reply after it. */
    private static final String COMPANION_FOLLOW_UP = "https://github.com/o/lib/pull/7#discussion_r11";

    /** An agent's reply on that thread. */
    private static final String AGENT_REPLY = "https://github.com/o/lib/pull/7#discussion_r12";

    /** Creates and initialises a store backed by a fresh temp HSQLDB. */
    private static RemediationStateStore newStore() throws Exception {
        File dir = Files.createTempDirectory("remediation-companion").toFile();
        RemediationStateStore store = new RemediationStateStore(
                new File(dir, "remediation").getAbsolutePath());
        store.initialize();
        return store;
    }

    /** Returns an unresolved companion thread whose latest comment is {@code latestUrl} with {@code latestBody}. */
    private static ReviewThread companionThread(int comments, String latestUrl, String latestBody) {
        return new ReviewThread(false, comments, "Lib.java", 4, COMPANION_THREAD, "owner",
                "Please handle the empty input.", latestUrl, latestBody, "OWNER");
    }

    /** Returns the owning pull request, with no threads, and one companion at {@code head}. */
    private static PullRequestEscalation withCompanion(String head, ReviewThread... threads) {
        PullRequestEscalation.Companion companion = new PullRequestEscalation.Companion("o/lib",
                "https://github.com/o/lib/pull/7", head, new ReviewThreadListing(List.of(threads), true));
        return new PullRequestEscalation(OWNING, List.of(), List.of(), true, Set.of(), List.of(companion));
    }

    /**
     * Only the companion moved: its head changed, the owning head did not. The
     * activity differs, so the pass is not a repeat and dispatches rather than
     * being settled against content the earlier pass never saw.
     */
    @Test(timeout = 30000)
    public void aCompanionOnlyPushIsNewActivity() throws Exception {
        RemediationStateStore store = newStore();
        try {
            List<PullRequestEscalation> current = new ArrayList<>(List.of(withCompanion("aaa111")));
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 10, (ws, msg) -> true,
                    ws -> null, ws -> current.get(0));
            RemediationBudgetGuard.Admission first = guard.admit(PR, true, "c1", REVIEW);
            assertNull(first.skip());
            guard.dispatched("job-1", PR, first);
            store.completeJob("job-1", "ws", "b", null, true, true);

            RemediationBudgetGuard.Skip unchanged = guard.skip(PR, true, "c1", REVIEW);
            assertNotNull("nothing moved anywhere: the settled pass is a repeat", unchanged);
            assertTrue(unchanged.settled());

            current.set(0, withCompanion("bbb222"));
            assertNull("the companion's head moved, so the pass dispatches",
                    guard.skip(PR, true, "c1", REVIEW));
        } finally {
            store.close();
        }
    }

    /** A new comment on a companion thread, with neither head moving, is new activity too. */
    @Test(timeout = 30000)
    public void aNewCommentOnACompanionThreadIsNewActivity() {
        ReviewActivity answered = withCompanion("aaa111",
                companionThread(2, AGENT_REPLY, "Done. " + ReviewThread.AGENT_REPLY_MARKER)).reviewActivity(REVIEW);
        ReviewActivity followedUp = withCompanion("aaa111",
                companionThread(3, COMPANION_FOLLOW_UP, "That is not what I meant.")).reviewActivity(REVIEW);
        assertNotNull(answered);
        assertNotNull(followedUp);
        assertFalse(answered.hasWaitingThreads());
        assertEquals(Set.of(COMPANION_FOLLOW_UP), followedUp.getWaitingThreads());
        assertFalse("the follow-up is new", followedUp.hasNothingNewSince(answered));
        assertTrue("an agent's answer is not", answered.hasNothingNewSince(followedUp));
    }

    /**
     * The auto-review pass ended without a change while the owner's comment on
     * the companion pull request waited for an answer. The repeat is not a clean
     * review: it is skipped without settling, and the reason names the thread,
     * so the pull request goes to needs attention instead of keeping its
     * auto-review label with no test run started.
     */
    @Test(timeout = 30000)
    public void aSettledPassWithAWaitingCompanionThreadDoesNotSettle() throws Exception {
        RemediationStateStore store = newStore();
        try {
            PullRequestEscalation pr = withCompanion("aaa111",
                    companionThread(1, COMPANION_THREAD, "Please handle the empty input."));
            RemediationBudgetGuard guard = new RemediationBudgetGuard(store, 10, (ws, msg) -> true,
                    ws -> null, ws -> pr);
            RemediationBudgetGuard.Admission first = guard.admit(PR, true, "c1", REVIEW);
            assertNull(first.skip());
            guard.dispatched("job-1", PR, first);
            store.completeJob("job-1", "ws", "b", null, true, true);

            RemediationBudgetGuard.Skip skip = guard.skip(PR, true, "c1", REVIEW);
            assertNotNull("the same content is not reviewed again", skip);
            assertFalse("an unanswered thread keeps the loop from settling", skip.settled());
            assertTrue(skip.reason(), skip.reason().contains(COMPANION_THREAD));
            assertTrue(skip.reason(), skip.reason().contains("waiting for an answer"));
        } finally {
            store.close();
        }
    }

    /** A companion whose threads could not all be read makes the activity unknown, so nothing is skipped on it. */
    @Test(timeout = 30000)
    public void anUnreadableCompanionMakesTheActivityUnknown() {
        PullRequestEscalation.Companion unread = new PullRequestEscalation.Companion("o/lib",
                "https://github.com/o/lib/pull/7", "aaa111", new ReviewThreadListing(List.of(), false));
        PullRequestEscalation pr = new PullRequestEscalation(OWNING, List.of(), List.of(), true,
                Set.of(), List.of(unread));
        assertNull(pr.reviewActivity(REVIEW));
    }

    /** The waiting threads survive the stored form, and the earlier two-line form still reads. */
    @Test(timeout = 30000)
    public void waitingThreadsSurviveEncoding() {
        ReviewActivity activity = new ReviewActivity(REVIEW, Set.of(COMPANION_THREAD, COMPANION_FOLLOW_UP),
                Set.of(COMPANION_FOLLOW_UP));
        assertEquals(activity, ReviewActivity.decode(activity.encode()));

        ReviewActivity legacy = ReviewActivity.decode(REVIEW + "\n" + COMPANION_THREAD);
        assertNotNull(legacy);
        assertEquals(Set.of(COMPANION_THREAD), legacy.getUnresolvedThreads());
        assertFalse(legacy.hasWaitingThreads());
    }
}
