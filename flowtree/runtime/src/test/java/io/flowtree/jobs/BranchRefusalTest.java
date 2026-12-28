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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link BranchRefusal}: how the next job on a branch reads the
 * refusal standing there from the controller, and how its prompt carries it.
 */
public class BranchRefusalTest extends TestSuiteBase {

    /** A refusal of one test file. */
    private static final ValidationRefusal REFUSAL = new ValidationRefusal(
            TestHidingAudit.RULE, List.of("src/test/java/FooTest.java"), "tolerance weakened");

    /** The controller's answer survives the round trip the worker reads it through. */
    @Test(timeout = 10000)
    public void controllerAnswerRoundTrips() {
        BranchRefusal standing = new BranchRefusal("job-1", REFUSAL);
        assertEquals(standing, BranchRefusal.fromJson(standing.toJson()));
        assertNull(BranchRefusal.fromJson("{\"refused\":false}"));
        assertNull(BranchRefusal.fromJson(null));
        assertNull(BranchRefusal.fromJson("garbage"));
    }

    /** The refusal is read from the workstream's refusal route on the controller. */
    @Test(timeout = 10000)
    public void fetchReadsTheWorkstreamRefusalRoute() {
        List<String> requested = new ArrayList<>();
        BranchRefusal standing = BranchRefusal.fetch("http://host:7780/api/workstreams/ws-1", url -> {
            requested.add(url);
            return new BranchRefusal("job-1", REFUSAL).toJson();
        });
        assertEquals(List.of("http://host:7780/api/workstreams/ws-1/refusal"), requested);
        assertEquals("job-1", standing.jobId());
        assertEquals(REFUSAL, standing.refusal());
    }

    /** Without a workstream URL, or when the controller cannot answer, no refusal stands. */
    @Test(timeout = 10000)
    public void unreadableControllerMeansNoRefusal() {
        assertNull(BranchRefusal.fetch(null, url -> {
            throw new AssertionError("nothing should be requested without a workstream URL");
        }));
        assertNull(BranchRefusal.fetch("http://host:7780/api/workstreams/ws-1", url -> null));
    }

    /**
     * The next job's prompt names the refused job, rule and paths, and tells
     * the agent not to repeat or bypass the refused change.
     */
    @Test(timeout = 10000)
    public void promptCarriesTheStandingRefusal() {
        String prompt = new InstructionPromptBuilder()
                .setPrompt("Fix the flaky test")
                .setBranchRefusal(new BranchRefusal("job-1", REFUSAL).render())
                .build();
        assertTrue(prompt.contains("## Change Refused on This Branch"));
        assertTrue(prompt.contains("job job-1"));
        assertTrue(prompt.contains("src/test/java/FooTest.java"));
        assertTrue(prompt.contains(TestHidingAudit.RULE));
        assertTrue(prompt.contains("Do NOT make the refused change again"));

        String plain = new InstructionPromptBuilder().setPrompt("Fix the flaky test").build();
        assertFalse(plain.contains("Change Refused on This Branch"));
    }
}
