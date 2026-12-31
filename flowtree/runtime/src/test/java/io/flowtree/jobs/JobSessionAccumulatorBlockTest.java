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

package io.flowtree.jobs;

import io.flowtree.jobs.agent.AgentRunResult;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Covers what {@link JobSessionAccumulator} answers about a reported block:
 * whether any tool use was denied (which a guardrail claim is checked against)
 * and whether the agent reported the work already done (which publishes the
 * harness's base-branch merge).
 */
public class JobSessionAccumulatorBlockTest extends TestSuiteBase {

    /** A finished session whose run had {@code denied} tool uses refused. */
    private static AgentRunResult session(List<String> denied) {
        return new AgentRunResult(0, false, "", "sess", 1L, 1L, 1, 0.0,
                "success", false, denied, Collections.emptyMap());
    }

    /** A fresh accumulator, and one whose sessions saw no denial, report none. */
    @Test(timeout = 10000)
    public void noDenialsWithoutAny() {
        JobSessionAccumulator acc = new JobSessionAccumulator();
        assertFalse(acc.hasPermissionDenials());
        acc.absorb(session(Collections.emptyList()));
        assertFalse(acc.hasPermissionDenials());
    }

    /** A denied tool in any absorbed session is remembered across later clean sessions. */
    @Test(timeout = 10000)
    public void aDeniedToolIsADenial() {
        JobSessionAccumulator acc = new JobSessionAccumulator();
        acc.absorb(session(List.of("Bash")));
        assertTrue(acc.hasPermissionDenials());
        acc.absorb(session(Collections.emptyList()));
        assertTrue("an earlier denial still counts", acc.hasPermissionDenials());
    }

    /** Only an {@code already_done} report is the work already done; none, or another category, is not. */
    @Test(timeout = 10000)
    public void onlyAnAlreadyDoneReportIsAlreadyDone() {
        JobSessionAccumulator acc = new JobSessionAccumulator();
        assertFalse("no report", acc.isBlockedAlreadyDone());
        acc.setBlockReport(new BlockReport(BlockReport.AMBIGUOUS_TASK, "which branch?", false));
        assertFalse("another category", acc.isBlockedAlreadyDone());
        acc.setBlockReport(new BlockReport(BlockReport.ALREADY_DONE, "the work is on master", false));
        assertTrue(acc.isBlockedAlreadyDone());
        acc.setBlockReport(null);
        assertFalse("a cleared report", acc.isBlockedAlreadyDone());
    }
}
