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

package io.flowtree.submission;

import io.flowtree.jobs.CodingAgentJob;
import io.flowtree.jobs.JobDeliverable;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests that the per-job behaviour switches a submission names override the
 * workstream's defaults on the job factory, and that invalid switches are
 * refused before anything is applied.
 */
public class JobOptionOverridesTest extends TestSuiteBase {

    /**
     * Builds a job factory seeded from a fresh workstream and applies a body to it.
     *
     * @param body the submission body
     * @return the configured factory
     */
    private static CodingAgentJob.Factory apply(String body) {
        CodingAgentJob.Factory factory = new Workstream("C1", "w-options").newJobFactory("prompt", "feature/options", null);
        JobOptionOverrides options = new JobOptionOverrides(body);
        assertNull(options.validationError());
        options.applyTo(factory);
        return factory;
    }

    /**
     * A body naming one phase switch changes only that switch: with every switch
     * turned on first, turning {@code useTmux} off leaves the other seven on.
     */
    @Test(timeout = 30000)
    public void namedPhaseSwitchChangesOnlyItself() {
        CodingAgentJob.Factory factory = apply("{\"enforceOrganizationalPlacement\":true,"
                + "\"objectOrientedReviewEnabled\":true,\"hpcDesignReviewEnabled\":true,"
                + "\"retrospectiveEnabled\":true,\"falsificationEnabled\":true,\"collaborative\":true,"
                + "\"useTmux\":true,\"reviewEnabled\":true}");
        new JobOptionOverrides("{\"useTmux\":false}").applyTo(factory);

        assertFalse(factory.isUseTmux());
        assertTrue(factory.isEnforceOrganizationalPlacement());
        assertTrue(factory.isObjectOrientedReviewEnabled());
        assertTrue(factory.isHpcDesignReviewEnabled());
        assertTrue(factory.isRetrospectiveEnabled());
        assertTrue(factory.isFalsificationEnabled());
        assertTrue(factory.isCollaborative());
        assertTrue(factory.isReviewEnabled());
    }

    /** Named switches reach the factory. */
    @Test(timeout = 30000)
    public void namedSwitchesAreApplied() {
        CodingAgentJob.Factory factory = apply("{\"protectTestFiles\":true,\"enforceChanges\":true,"
                + "\"maxEnforceChangesRetries\":0,\"maxDeduplicationPasses\":3,\"useTmux\":true,"
                + "\"reviewEnabled\":true,\"maxReviewPasses\":4}");

        assertTrue(factory.isProtectTestFiles());
        assertTrue(factory.isEnforceChanges());
        assertEquals(0, factory.getMaxEnforceChangesRetries());
        assertEquals(3, factory.getMaxDeduplicationPasses());
        assertTrue(factory.isUseTmux());
        assertTrue(factory.isReviewEnabled());
        assertEquals(4, factory.getMaxReviewPasses());
    }

    /**
     * Toggles whose {@code false} or zero value is meaningful are applied whenever
     * present, so an explicit {@code false} switches off a phase that is on by default.
     */
    @Test(timeout = 30000)
    public void presentTogglesOverrideEvenWhenFalseOrZero() {
        CodingAgentJob.Factory factory = apply("{\"enforceOrganizationalPlacement\":true,"
                + "\"objectOrientedReviewEnabled\":false,\"hpcDesignReviewEnabled\":false,"
                + "\"retrospectiveEnabled\":true,\"falsificationEnabled\":true,\"collaborative\":true,"
                + "\"maxWallClockHours\":0,\"sensitiveFileProtectionEnabled\":false,\"reviewEnabled\":false}");

        assertTrue(factory.isEnforceOrganizationalPlacement());
        assertFalse(factory.isObjectOrientedReviewEnabled());
        assertFalse(factory.isHpcDesignReviewEnabled());
        assertTrue(factory.isRetrospectiveEnabled());
        assertTrue(factory.isFalsificationEnabled());
        assertTrue(factory.isCollaborative());
        assertEquals(Integer.valueOf(0), factory.getMaxWallClockHours());
        assertFalse(factory.isSensitiveFileProtectionEnabled());
        assertFalse(factory.isReviewEnabled());
    }

    /** Pass counts only raise a default: a zero or negative count leaves it in place. */
    @Test(timeout = 30000)
    public void nonPositivePassCountsKeepTheDefaults() {
        CodingAgentJob.Factory defaults = new Workstream("C1", "w-options").newJobFactory("prompt", "feature/options", null);
        CodingAgentJob.Factory factory = apply("{\"maxDeduplicationPasses\":0,\"maxReviewPasses\":-2}");

        assertEquals(defaults.getMaxDeduplicationPasses(), factory.getMaxDeduplicationPasses());
        assertEquals(defaults.getMaxReviewPasses(), factory.getMaxReviewPasses());
    }

    /** A valid deliverable and a deduplication mode reach the factory as parsed values. */
    @Test(timeout = 30000)
    public void deliverableAndDeduplicationModeAreApplied() {
        CodingAgentJob.Factory factory = apply("{\"deliverable\":\"commit:docs/**\","
                + "\"deduplicationMode\":\"" + CodingAgentJob.DEDUP_LOCAL + "\"}");

        assertEquals(new JobDeliverable(JobDeliverable.Kind.COMMIT, "docs/**"), factory.getDeliverable());
        assertEquals(CodingAgentJob.DEDUP_LOCAL, factory.getDeduplicationMode());
    }

    /** A body that names no switch leaves the workstream's defaults in place. */
    @Test(timeout = 30000)
    public void absentSwitchesKeepTheDefaults() {
        CodingAgentJob.Factory defaults = new Workstream("C1", "w-options").newJobFactory("prompt", "feature/options", null);
        CodingAgentJob.Factory factory = apply("{\"prompt\":\"x\"}");

        assertFalse(factory.isProtectTestFiles());
        assertEquals(defaults.isEnforceChanges(), factory.isEnforceChanges());
        assertEquals(defaults.getMaxEnforceChangesRetries(), factory.getMaxEnforceChangesRetries());
        assertEquals(defaults.getMaxReviewPasses(), factory.getMaxReviewPasses());
        assertEquals(defaults.isUseTmux(), factory.isUseTmux());
    }

    /** A negative enforce-changes cap is refused. */
    @Test(timeout = 30000)
    public void negativeEnforceChangesCapIsRefused() {
        assertEquals("maxEnforceChangesRetries must not be negative",
                new JobOptionOverrides("{\"maxEnforceChangesRetries\":-1}").validationError());
    }

    /** A deliverable that does not parse is refused, and applying it anyway throws. */
    @Test(timeout = 30000)
    public void unparseableDeliverableIsRefused() {
        JobOptionOverrides options = new JobOptionOverrides("{\"deliverable\":\"no-such-kind\"}");
        assertNotNull(options.validationError());
        try {
            options.applyTo(new Workstream("C1", "w-options").newJobFactory("prompt", "feature/options", null));
            throw new AssertionError("applyTo must refuse switches that failed validation");
        } catch (IllegalStateException expected) {
            assertEquals(options.validationError(), expected.getMessage());
        }
    }
}
