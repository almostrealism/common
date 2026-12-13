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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pins how {@link PrimaryPhaseOutcome} classifies the primary phase from the
 * session accumulator, and the completion reasons it writes for a
 * signal-killed primary.
 */
public class PrimaryPhaseOutcomeTest extends TestSuiteBase {

    /** Before capture the outcome is a clean, zero-length, non-failed run. */
    @Test(timeout = 10000)
    public void uncapturedOutcomeIsClean() {
        PrimaryPhaseOutcome outcome = new PrimaryPhaseOutcome();
        assertFalse(outcome.isHardFailure());
        assertFalse(outcome.killedBySignal());
        assertEquals(0L, outcome.durationMs());
    }

    /** A non-zero exit with no runtime did no work, so it is a hard failure. */
    @Test(timeout = 10000)
    public void instantCrashIsAHardFailure() {
        PrimaryPhaseOutcome outcome = capture(result(1, 0L, ""));
        assertTrue(outcome.isHardFailure());
        assertFalse(outcome.killedBySignal());
    }

    /** A clean exit is neither a hard failure nor a signal kill. */
    @Test(timeout = 10000)
    public void cleanExitIsNotAFailure() {
        PrimaryPhaseOutcome outcome = capture(result(0, 2_000L, "done"));
        assertFalse(outcome.isHardFailure());
        assertFalse(outcome.killedBySignal());
        assertEquals(2_000L, outcome.durationMs());
    }

    /**
     * A SIGTERM after real runtime is a signal kill, not a hard failure, and
     * both completion reasons name the cause and the measured duration.
     */
    @Test(timeout = 10000)
    public void signalKillAfterRuntimeIsDescribed() {
        PrimaryPhaseOutcome outcome = capture(result(143, 125_000L, "partial"));

        assertTrue(outcome.killedBySignal());
        assertFalse(outcome.isHardFailure());
        assertEquals(125_000L, outcome.durationMs());
        assertEquals("Primary session was killed by external SIGTERM (not harness-initiated) "
                        + "after running 2m 5s, but its work was verified and committed by the later phase(s)",
                outcome.describeSignalKill());
        assertEquals("Primary session was killed by external SIGTERM (not harness-initiated) "
                        + "after running 2m 5s, and nothing was committed",
                outcome.describeSignalKillWithoutDelivery());
    }

    /** Without a recorded cause the description falls back to "a signal". */
    @Test(timeout = 10000)
    public void missingCauseFallsBackToGenericSignal() {
        PrimaryPhaseOutcome outcome = new PrimaryPhaseOutcome();
        assertEquals("Primary session was killed by a signal after running 0s, and nothing was committed",
                outcome.describeSignalKillWithoutDelivery());
    }

    /** The hard-failure flag can be pinned directly and is then reported as set. */
    @Test(timeout = 10000)
    public void hardFailureCanBeSetDirectly() {
        PrimaryPhaseOutcome outcome = new PrimaryPhaseOutcome();
        outcome.setHardFailure(true);
        assertTrue(outcome.isHardFailure());
        outcome.setHardFailure(false);
        assertFalse(outcome.isHardFailure());
    }

    /**
     * Captures the outcome of a single absorbed run.
     *
     * @param result the run the primary phase ended with
     * @return the captured outcome
     */
    private static PrimaryPhaseOutcome capture(AgentRunResult result) {
        JobSessionAccumulator accumulator = new JobSessionAccumulator();
        accumulator.absorb(result);
        PrimaryPhaseOutcome outcome = new PrimaryPhaseOutcome();
        outcome.capture(accumulator);
        return outcome;
    }

    /**
     * Builds a run result with the given exit code, duration and raw output.
     *
     * @param exitCode   the process exit code
     * @param durationMs the measured duration
     * @param rawOutput  the captured output
     * @return the result
     */
    private static AgentRunResult result(int exitCode, long durationMs, String rawOutput) {
        return new AgentRunResult(exitCode, false, rawOutput, "sess",
                durationMs, 0L, 1, 0.0,
                exitCode == 0 ? "success" : "error", exitCode != 0,
                Collections.emptyList(), Collections.emptyMap());
    }
}
