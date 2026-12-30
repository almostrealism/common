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

package io.flowtree.workstream;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies {@link WorkstreamLifecycle}, the {@code kind} and archived state a
 * {@link Workstream} delegates to, and the archival exemption
 * {@link Workstream#getArchivalExemption()} derives from it.
 */
public class WorkstreamLifecycleTest extends TestSuiteBase {

    /** A fresh lifecycle is a non-archived {@code feature}, which is not long-lived. */
    @Test(timeout = 5000)
    public void defaultsToUnarchivedFeature() {
        WorkstreamLifecycle lifecycle = new WorkstreamLifecycle();
        assertEquals(Workstream.KIND_FEATURE, lifecycle.getKind());
        assertFalse(lifecycle.isLongLived());
        assertFalse(lifecycle.isArchived());
    }

    /** Every recognised kind is exactly the three named constants. */
    @Test(timeout = 5000)
    public void knownKindsAreTheThreeConstants() {
        assertEquals(Set.of("feature", "orchestrator", "standing"), WorkstreamLifecycle.KNOWN_KINDS);
        assertEquals(WorkstreamLifecycle.KNOWN_KINDS, Workstream.getKnownKinds());
    }

    /** {@code standing} and {@code orchestrator} are long-lived; {@code feature} is not. */
    @Test(timeout = 5000)
    public void longLivedFollowsKind() {
        WorkstreamLifecycle lifecycle = new WorkstreamLifecycle();
        lifecycle.setKind(Workstream.KIND_STANDING);
        assertTrue(lifecycle.isLongLived());
        lifecycle.setKind(Workstream.KIND_ORCHESTRATOR);
        assertTrue(lifecycle.isLongLived());
        lifecycle.setKind(Workstream.KIND_FEATURE);
        assertFalse(lifecycle.isLongLived());
    }

    /** {@code null} and the empty string both restore the {@code feature} default. */
    @Test(timeout = 5000)
    public void nullOrEmptyRestoresFeature() {
        WorkstreamLifecycle lifecycle = new WorkstreamLifecycle();
        lifecycle.setKind(Workstream.KIND_STANDING);
        lifecycle.setKind(null);
        assertEquals(Workstream.KIND_FEATURE, lifecycle.getKind());

        lifecycle.setKind(Workstream.KIND_ORCHESTRATOR);
        lifecycle.setKind("");
        assertEquals(Workstream.KIND_FEATURE, lifecycle.getKind());
        assertFalse(lifecycle.isLongLived());
    }

    /**
     * An unrecognised kind, including a differently-cased spelling of a real
     * one, is rejected and leaves the previous kind in place.
     */
    @Test(timeout = 5000)
    public void unknownKindIsRejectedAndLeavesKindUnchanged() {
        WorkstreamLifecycle lifecycle = new WorkstreamLifecycle();
        lifecycle.setKind(Workstream.KIND_STANDING);
        for (String typo : List.of("planner", "Standing", "standing ", "features")) {
            try {
                lifecycle.setKind(typo);
                fail("expected IllegalArgumentException for kind '" + typo + "'");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("'" + typo + "'"));
            }
            assertEquals(Workstream.KIND_STANDING, lifecycle.getKind());
        }
    }

    /** The archived flag is independent of the kind and round-trips both ways. */
    @Test(timeout = 5000)
    public void archivedFlagRoundTrips() {
        WorkstreamLifecycle lifecycle = new WorkstreamLifecycle();
        lifecycle.setArchived(true);
        assertTrue(lifecycle.isArchived());
        assertEquals(Workstream.KIND_FEATURE, lifecycle.getKind());
        lifecycle.setArchived(false);
        assertFalse(lifecycle.isArchived());
    }

    /**
     * A long-lived kind names itself as the exemption even when the planner
     * role is also held; a planner {@code feature} workstream is exempt as
     * planner; a plain {@code feature} workstream is not exempt.
     */
    @Test(timeout = 5000)
    public void archivalExemptionPrefersKindOverPlannerRole() {
        Workstream standingPlanner = new Workstream("ws-1", "C1", "#test");
        standingPlanner.setKind(Workstream.KIND_STANDING);
        standingPlanner.setTrackerCapabilities(List.of(TrackerRoles.PLANNER));
        assertEquals(Workstream.KIND_STANDING, standingPlanner.getArchivalExemption());

        Workstream planner = new Workstream("ws-2", "C2", "#test");
        planner.setTrackerCapabilities(List.of(TrackerRoles.PLANNER));
        assertEquals(TrackerRoles.PLANNER, planner.getArchivalExemption());

        Workstream feature = new Workstream("ws-3", "C3", "#test");
        assertNull(feature.getArchivalExemption());
        feature.setArchived(true);
        assertNull("archiving is not an exemption", feature.getArchivalExemption());
    }
}
