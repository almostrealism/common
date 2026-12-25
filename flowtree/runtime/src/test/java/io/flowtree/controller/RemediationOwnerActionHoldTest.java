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
import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.CodingAgentJobEvent;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Covers the owner-action hold of the remediation submit gate: once a pass ends
 * BLOCKED with a verdict only the owner can clear, a new head whose changes do
 * not touch the paths the verdict named dispatches nothing for that gate, while
 * changed paths, a hand request, an owner grant and an unrelated failure each
 * still dispatch, and the owner is pinged once per verdict rather than once per
 * head.
 */
public class RemediationOwnerActionHoldTest extends TestSuiteBase {

    /** The pull request of the workstream's own repository. */
    private static final RemediationTarget PR = new RemediationTarget("ws", null);

    /** The label CI gives a quality-gate pass. */
    private static final String QUALITY = "Resolve quality gate failures";

    /** The gate the verdict concerns. */
    private static final String GATE = "test-integrity";

    /** The path the verdict names. */
    private static final String TEST_FILE = "engine/ml/src/test/java/org/almostrealism/ml/FooTest.java";

    /** The temporary store each test works on. */
    private RemediationStateStore store;

    /** The pings the guard sent, as (workstream, message) pairs. */
    private final List<String> pings = new ArrayList<>();

    /** The files the stub comparison reports changed between two commits, keyed "from..to". */
    private final Map<String, List<String>> changes = new HashMap<>();

    /**
     * Creates a guard over a fresh store whose comparison answers from
     * {@link #changes}, returning {@code null} for an unknown pair.
     */
    private RemediationBudgetGuard newGuard() throws Exception {
        File dir = Files.createTempDirectory("owner-action-hold").toFile();
        store = new RemediationStateStore(new File(dir, "remediation").getAbsolutePath());
        store.initialize();
        return new RemediationBudgetGuard(store, 10, (ws, msg) -> pings.add(ws + ": " + msg),
                ws -> RemediationBudgetGuard.capReachedMessage(10), ws -> PullRequestEscalation.NONE,
                (ws, from, to) -> changes.get(from + ".." + to));
    }

    /** An automated CI quality-gate pass on {@code head} for {@code gates}. */
    private static RemediationSubmission ci(String head, List<String> gates) {
        return new RemediationSubmission(true, head, QUALITY, false, gates, false);
    }

    /** The BLOCKED owner-action event a quality-gate pass ends with. */
    private static JobCompletionEvent ownerActionBlock(String jobId) {
        return CodingAgentJobEvent.blocked(jobId, QUALITY, new BlockReport(BlockReport.GUARDRAIL,
                "the test-integrity gate needs an owner override", false, true, GATE, List.of(TEST_FILE)));
    }

    /** Dispatches a quality pass on {@code c1} and ends it with the owner-action verdict. */
    private void holdOnC1(RemediationBudgetGuard guard) {
        RemediationBudgetGuard.Admission first = guard.admit(PR, ci("c1", List.of(GATE)));
        assertNull("the first pass dispatches", first.skip());
        guard.dispatched("job-1", PR, first);
        assertNotNull("the pass is registered", store.registeredPass("job-1"));
        assertFalse("a new verdict is reported", guard.recordVerdict(ownerActionBlock("job-1")));
    }

    /** A new head that touches none of the named paths dispatches nothing, and the owner is pinged once. */
    @Test(timeout = 30000)
    public void unchangedPathsOnANewHeadDispatchNothing() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            holdOnC1(guard);
            Assert.assertEquals("one ping for the verdict", 1, pings.size());
            assertTrue(pings.get(0), pings.get(0).contains(GATE) && pings.get(0).contains(TEST_FILE));

            changes.put("c1..c2", List.of("docs/README.md"));
            RemediationBudgetGuard.Skip skip = guard.admit(PR, ci("c2", List.of(GATE))).skip();
            assertNotNull("the held gate is not dispatched again", skip);
            assertNotNull(skip.hold());
            String answer = skip.toSubmission().toJson();
            assertTrue(answer, answer.contains("\"ownerAction\":true"));
            assertTrue(answer.contains("\"gate\":\"" + GATE + "\""));
            Assert.assertEquals("a held head is not counted", 1, store.get(PR).getPassCount());

            changes.put("c1..c3", List.of("docs/README.md", "engine/ml/src/main/java/Other.java"));
            assertNotNull("still held on the next head", guard.admit(PR, ci("c3", List.of(GATE))).skip());
            Assert.assertEquals("no ping per head", 1, pings.size());
        } finally {
            store.close();
        }
    }

    /** A new head that changed a named path dispatches, and releases the hold. */
    @Test(timeout = 30000)
    public void changedPathsDispatch() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            holdOnC1(guard);
            changes.put("c1..c2", List.of(TEST_FILE));
            assertNull(guard.admit(PR, ci("c2", List.of(GATE))).skip());
            assertTrue("the hold is released", store.holds(PR).isEmpty());
        } finally {
            store.close();
        }
    }

    /** When the comparison cannot tell what changed, the pass dispatches. */
    @Test(timeout = 30000)
    public void unknownChangesDispatch() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            holdOnC1(guard);
            assertNull("no comparison answer", guard.admit(PR, ci("c2", List.of(GATE))).skip());
            assertNull("no head", guard.admit(PR, ci(null, List.of(GATE))).skip());
            Assert.assertEquals("doubt does not release the hold", 1, store.holds(PR).size());
        } finally {
            store.close();
        }
    }

    /** A person's request by Slack command always runs, and is the owner acting, so it releases the hold. */
    @Test(timeout = 30000)
    public void aHandRequestDispatches() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            holdOnC1(guard);
            changes.put("c1..c2", List.of());
            RemediationSubmission hand = new RemediationSubmission(true, "c2", QUALITY, true, null, false);
            assertNull(guard.admit(PR, hand).skip());
            assertTrue(store.holds(PR).isEmpty());
        } finally {
            store.close();
        }
    }

    /**
     * A request body that merely claims a Slack {@code submittedBy} is not a
     * person's request: only the in-process submission path says that, so the
     * pass stays held and the hold stands.
     */
    @Test(timeout = 30000)
    public void aClaimedSlackSubmitterInTheBodyDoesNotRelease() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            holdOnC1(guard);
            changes.put("c1..c2", List.of());
            String body = "{\"remediationPass\":true,\"triggerCommit\":\"c2\",\"description\":\""
                    + QUALITY + "\",\"submittedBy\":\"slack:/flowtree review\"}";
            RemediationSubmission claimed = RemediationSubmission.from(body, false);
            assertFalse(claimed.requestedByPerson());
            assertFalse(claimed.isOwnerActing());
            assertNotNull("still held", guard.admit(PR, claimed).skip());
            Assert.assertEquals(1, store.holds(PR).size());

            RemediationSubmission person = RemediationSubmission.from(body, true);
            assertTrue(person.isOwnerActing());
            assertNull("the person's request dispatches", guard.admit(PR, person).skip());
            assertTrue(store.holds(PR).isEmpty());
        } finally {
            store.close();
        }
    }

    /** An owner grant on the submission is the owner acting on the gate. */
    @Test(timeout = 30000)
    public void anOwnerGrantDispatches() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            holdOnC1(guard);
            changes.put("c1..c2", List.of());
            assertNull(guard.admit(PR, new RemediationSubmission(true, "c2", QUALITY, false,
                    List.of(GATE), true)).skip());
            assertTrue(store.holds(PR).isEmpty());
        } finally {
            store.close();
        }
    }

    /** Another failing gate, or another kind of pass, on the same pull request still dispatches. */
    @Test(timeout = 30000)
    public void anUnrelatedFailureDispatches() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            holdOnC1(guard);
            changes.put("c1..c2", List.of("docs/README.md"));
            assertNull("an additional failing gate", guard.admit(PR,
                    ci("c2", List.of(GATE, "checkstyle"))).skip());
            assertNull("another kind of pass", guard.admit(PR,
                    new RemediationSubmission(true, "c2", "Resolve 3 regression test failures")).skip());
            Assert.assertEquals("neither releases the hold", 1, store.holds(PR).size());
        } finally {
            store.close();
        }
    }

    /** A held gate that no longer fails releases its hold. */
    @Test(timeout = 30000)
    public void aGateThatNoLongerFailsReleasesTheHold() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            holdOnC1(guard);
            changes.put("c1..c2", List.of());
            assertNull(guard.admit(PR, ci("c2", List.of("checkstyle"))).skip());
            assertTrue(store.holds(PR).isEmpty());
        } finally {
            store.close();
        }
    }

    /** The same verdict reached again is not reported or pinged a second time. */
    @Test(timeout = 30000)
    public void aRepeatedVerdictIsNotReportedAgain() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            holdOnC1(guard);
            store.registerJob(new RemediationPass("job-2", PR, "c1", null, QUALITY));
            assertTrue(guard.recordVerdict(ownerActionBlock("job-2")));
            Assert.assertEquals(1, pings.size());
        } finally {
            store.close();
        }
    }

    /**
     * A hold that cannot be written is not mistaken for a repeated verdict: the
     * verdict is still reported on the pull request, though nothing is held and
     * no ping is sent.
     */
    @Test(timeout = 30000)
    public void aHoldThatCannotBeWrittenIsStillReported() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            store.registerJob(new RemediationPass("job-1", PR, "c1", null, QUALITY));
            try (Statement stmt = store.connection().createStatement()) {
                stmt.execute("DROP TABLE pr_owner_action_hold");
            }
            assertFalse("a failed write is reported, not treated as a repeat",
                    guard.recordVerdict(ownerActionBlock("job-1")));
            assertTrue("no ping for a verdict that is not held", pings.isEmpty());
            assertTrue(store.holds(PR).isEmpty());
        } finally {
            store.close();
        }
    }

    /** The store tells a new verdict, a repeated one and a failed write apart. */
    @Test(timeout = 30000)
    public void recordHoldDistinguishesNewRepeatedAndFailed() throws Exception {
        newGuard();
        OwnerActionHold hold = new OwnerActionHold(PR, QUALITY, GATE, List.of(TEST_FILE), "c1");
        try {
            Assert.assertEquals(RemediationStateStore.HoldRecord.NEW, store.recordHold(hold));
            Assert.assertEquals(RemediationStateStore.HoldRecord.REPEATED, store.recordHold(hold));
            Assert.assertEquals("another gate is a new verdict", RemediationStateStore.HoldRecord.NEW,
                    store.recordHold(new OwnerActionHold(PR, QUALITY, "checkstyle", List.of(TEST_FILE), "c1")));
            Assert.assertEquals(RemediationStateStore.HoldRecord.FAILED, store.recordHold(null));
        } finally {
            store.close();
        }
        Assert.assertEquals("a closed store holds nothing", RemediationStateStore.HoldRecord.FAILED,
                store.recordHold(hold));
    }

    /** A block without an owner-action verdict establishes no hold. */
    @Test(timeout = 30000)
    public void anOrdinaryBlockHoldsNothing() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            store.registerJob(new RemediationPass("job-1", PR, "c1", null, QUALITY));
            JobCompletionEvent plain = CodingAgentJobEvent.blocked("job-1", QUALITY,
                    new BlockReport(BlockReport.OUT_OF_SCOPE, "not this branch's work", false));
            assertFalse(guard.recordVerdict(plain));
            assertTrue(store.holds(PR).isEmpty());
            assertTrue(pings.isEmpty());
        } finally {
            store.close();
        }
    }

    /**
     * Through the terminal-event recorder: the verdict is held, and the hold
     * survives a reopened store, so a controller restart does not forget it.
     */
    @Test(timeout = 30000)
    public void theRecorderHoldsTheVerdictDurably() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        try {
            store.registerJob(new RemediationPass("job-1", PR, "c1", null, QUALITY));
            new JobLifecycleRecorder(null, store, null, guard).recordTerminal("ws", ownerActionBlock("job-1"));
            List<OwnerActionHold> holds = store.holds(PR);
            Assert.assertEquals(1, holds.size());
            Assert.assertEquals(GATE, holds.get(0).gate());
            Assert.assertEquals(List.of(TEST_FILE), holds.get(0).paths());
            Assert.assertEquals("c1", holds.get(0).verdictCommit());
            assertTrue(holds.get(0).isFor(new RemediationSubmission(true, "c2", QUALITY)));
        } finally {
            store.close();
        }
    }

    /**
     * A pass whose description is longer than the store keeps is still
     * registered, its verdict is held, and a later pass with the same long
     * description is held by it, while one differing only past the stored
     * length is the same kind.
     */
    @Test(timeout = 30000)
    public void aLongDescriptionIsRegisteredAndHeld() throws Exception {
        RemediationBudgetGuard guard = newGuard();
        String label = "Resolve " + "x".repeat(3 * RemediationPass.LABEL_LIMIT);
        try {
            RemediationSubmission first = new RemediationSubmission(true, "c1", label, false, List.of(GATE), false);
            RemediationBudgetGuard.Admission admission = guard.admit(PR, first);
            assertNull(admission.skip());
            guard.dispatched("job-1", PR, admission);
            RemediationPass pass = store.registeredPass("job-1");
            assertNotNull("a long description does not lose the registration", pass);
            Assert.assertEquals(RemediationPass.LABEL_LIMIT, pass.passLabel().length());

            JobCompletionEvent block = CodingAgentJobEvent.blocked("job-1", label, new BlockReport(
                    BlockReport.GUARDRAIL, "needs an owner override", false, true, GATE, List.of(TEST_FILE)));
            assertFalse(guard.recordVerdict(block));
            Assert.assertEquals(1, store.holds(PR).size());
            Assert.assertEquals(1, pings.size());

            changes.put("c1..c2", List.of("docs/README.md"));
            assertNotNull("the same long kind is held",
                    guard.admit(PR, new RemediationSubmission(true, "c2", label, false, List.of(GATE), false))
                            .skip());
            assertNotNull("text past the stored length does not change the kind",
                    guard.admit(PR, new RemediationSubmission(true, "c2", label + " more", false,
                            List.of(GATE), false)).skip());
        } finally {
            store.close();
        }
    }

    /** Path matching: a file, a directory prefix and a glob, and nothing broader. */
    @Test(timeout = 30000)
    public void pathsMatchFilesDirectoriesAndGlobs() {
        OwnerActionHold hold = new OwnerActionHold(PR, "k", GATE,
                List.of("pom.xml", "tools/ci", "engine/**/FooTest.java"), "c1");
        assertTrue(hold.isTouchedBy(List.of("pom.xml")));
        assertTrue(hold.isTouchedBy(List.of("tools/ci/submit-agent-job.sh")));
        assertTrue(hold.isTouchedBy(List.of("engine/ml/src/test/java/FooTest.java")));
        assertFalse(hold.isTouchedBy(List.of("tools/cixyz.sh", "base/pom.xml.bak", "docs/a.md")));
        assertTrue("a pass's count does not change its kind",
                new OwnerActionHold(PR, "Resolve 3 regression test failures", GATE, List.of("pom.xml"), "c1")
                        .isFor(new RemediationSubmission(true, "c2", "Resolve 12 regression test failures")));
    }

    /**
     * The owner-action ping is posted to the channel of the workstream the pass
     * ran on, so a hold on a companion pull request names the companion's
     * repository, and a hold on the workstream's own pull request names none.
     */
    @Test(timeout = 10000)
    public void ownerActionPingNamesTheCompanionRepository() {
        String gadgets = "https://github.com/acme/gadgets.git";
        String companion = RemediationBudgetGuard.ownerActionMessage(new OwnerActionHold(
                new RemediationTarget("ws", gadgets), "review", GATE, List.of(TEST_FILE), "c1"));
        String own = RemediationBudgetGuard.ownerActionMessage(
                new OwnerActionHold(PR, "review", GATE, List.of(TEST_FILE), "c1"));
        assertTrue(companion, companion.contains(gadgets));
        assertFalse(own, own.contains(" in https://"));
        assertTrue(own, own.contains(GATE) && own.contains(TEST_FILE));
    }
}
