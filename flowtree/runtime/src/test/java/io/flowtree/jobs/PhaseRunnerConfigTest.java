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

import io.flowtree.job.JobFactory;
import io.flowtree.jobs.agent.AgentRunnerRegistry;
import io.flowtree.jobs.agent.Phase;
import io.flowtree.jobs.agent.PhaseConfig;
import io.flowtree.jobs.agent.PhaseConfigBundle;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pins how {@link PhaseRunnerConfig} keeps its default runner, per-phase
 * runner overrides and {@link PhaseConfigBundle} in lockstep, what it
 * publishes to a property sink, and how it decodes wire values.
 */
public class PhaseRunnerConfigTest extends TestSuiteBase {

    /** A fresh configuration resolves every phase to the Claude runner and encodes nothing. */
    @Test(timeout = 10000)
    public void defaults() {
        PhaseRunnerConfig config = new PhaseRunnerConfig();
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getRunnerName());
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getDefaultRunner());
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getRunnerForPhase(Phase.REVIEW));
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getRunnerForPhase(null));
        assertTrue(config.getRunnerByPhase().isEmpty());
        assertSame(PhaseConfigBundle.EMPTY, config.getPhaseConfigBundle());

        StringBuilder sb = new StringBuilder();
        config.appendEncoded(sb);
        assertEquals("", sb.toString());
    }

    /**
     * Setting the default runner updates the alias, the bundle and the sink;
     * resetting it to empty restores Claude and removes the wire key.
     */
    @Test(timeout = 10000)
    public void defaultRunnerIsMirroredAndPublished() {
        Map<String, String> sink = new LinkedHashMap<>();
        PhaseRunnerConfig config = new PhaseRunnerConfig(sink::put);

        config.setDefaultRunner("  " + AgentRunnerRegistry.OPENCODE + " ");
        assertEquals(AgentRunnerRegistry.OPENCODE, config.getDefaultRunner());
        assertEquals(AgentRunnerRegistry.OPENCODE, config.getRunnerName());
        assertEquals(AgentRunnerRegistry.OPENCODE,
                config.getPhaseConfigBundle().defaultPhaseConfig().runner());
        assertEquals(AgentRunnerRegistry.OPENCODE, sink.get(PhaseRunnerConfig.DEFAULT_RUNNER_KEY));

        config.setRunnerName("");
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getDefaultRunner());
        assertNull(config.getPhaseConfigBundle().defaultPhaseConfig().runner());
        assertTrue(sink.containsKey(PhaseRunnerConfig.DEFAULT_RUNNER_KEY));
        assertNull(sink.get(PhaseRunnerConfig.DEFAULT_RUNNER_KEY));
    }

    /** An unregistered runner is rejected and leaves the configuration unchanged. */
    @Test(timeout = 10000)
    public void unknownRunnerIsRejected() {
        PhaseRunnerConfig config = new PhaseRunnerConfig();
        try {
            config.setRunnerName("no-such-runner");
            fail("an unregistered runner must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("no-such-runner"));
        }
        try {
            config.setRunnerForPhase(Phase.REVIEW, "no-such-runner");
            fail("an unregistered per-phase runner must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("no-such-runner"));
        }
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getDefaultRunner());
        assertTrue(config.getRunnerByPhase().isEmpty());
    }

    /** A null phase cannot be given an override. */
    @Test(timeout = 10000)
    public void nullPhaseOverrideIsRejected() {
        PhaseRunnerConfig config = new PhaseRunnerConfig();
        try {
            config.setRunnerForPhase(null, AgentRunnerRegistry.OPENCODE);
            fail("a null phase must be rejected");
        } catch (IllegalArgumentException expected) {
            assertEquals("phase must not be null", expected.getMessage());
        }
        assertTrue(config.getRunnerByPhase().isEmpty());
    }

    /**
     * A per-phase override applies to that phase only, appears in the bundle
     * and the encoded runner map, and clearing it removes all three.
     */
    @Test(timeout = 10000)
    public void perPhaseOverrideSetAndClear() {
        Map<String, String> sink = new LinkedHashMap<>();
        PhaseRunnerConfig config = new PhaseRunnerConfig(sink::put);

        config.setRunnerForPhase(Phase.REVIEW, AgentRunnerRegistry.OPENCODE);
        assertEquals(AgentRunnerRegistry.OPENCODE, config.getRunnerForPhase(Phase.REVIEW));
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getRunnerForPhase(Phase.PRIMARY));
        assertEquals(AgentRunnerRegistry.OPENCODE,
                config.getPhaseConfigBundle().forPhase(Phase.REVIEW).runner());
        assertEquals("review=" + AgentRunnerRegistry.OPENCODE, sink.get(PhaseRunnerConfig.RUNNER_MAP_KEY));

        config.setRunnerForPhase(Phase.REVIEW, null);
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getRunnerForPhase(Phase.REVIEW));
        assertTrue(config.getRunnerByPhase().isEmpty());
        assertFalse(config.getPhaseConfigBundle().phaseConfigs().containsKey(Phase.REVIEW));
        assertNull(sink.get(PhaseRunnerConfig.RUNNER_MAP_KEY));
    }

    /** Clearing an override for a phase that never had one is harmless. */
    @Test(timeout = 10000)
    public void clearingAnAbsentOverrideLeavesTheBundleAlone() {
        PhaseRunnerConfig config = new PhaseRunnerConfig();
        config.setRunnerForPhase(Phase.DEDUPLICATION, "");
        assertSame(PhaseConfigBundle.EMPTY, config.getPhaseConfigBundle());
    }

    /** The map returned for overrides is a copy that cannot change the configuration. */
    @Test(timeout = 10000)
    public void runnerByPhaseIsASnapshot() {
        PhaseRunnerConfig config = new PhaseRunnerConfig();
        config.setRunnerForPhase(Phase.REVIEW, AgentRunnerRegistry.OPENCODE);
        config.getRunnerByPhase().clear();
        assertEquals(AgentRunnerRegistry.OPENCODE, config.getRunnerForPhase(Phase.REVIEW));
    }

    /**
     * Replacing the bundle resyncs the default and per-phase runners from it
     * and publishes every wire key, removing the ones at their defaults.
     */
    @Test(timeout = 10000)
    public void setPhaseConfigBundleResyncsRunners() {
        Map<String, String> sink = new LinkedHashMap<>();
        PhaseRunnerConfig config = new PhaseRunnerConfig(sink::put);
        config.setRunnerForPhase(Phase.DEDUPLICATION, AgentRunnerRegistry.OPENCODE);

        PhaseConfigBundle bundle = PhaseConfigBundle.EMPTY
                .withDefaultRunner(AgentRunnerRegistry.OPENCODE)
                .withDefaultModel("opus")
                .withPhase(Phase.REVIEW, new PhaseConfig(AgentRunnerRegistry.CLAUDE, "sonnet", null))
                .withPhase(Phase.RETROSPECTIVE, new PhaseConfig(null, "haiku", null));
        config.setPhaseConfigBundle(bundle);

        assertEquals(AgentRunnerRegistry.OPENCODE, config.getDefaultRunner());
        assertEquals(AgentRunnerRegistry.OPENCODE, config.getRunnerName());
        assertEquals(Map.of(Phase.REVIEW, AgentRunnerRegistry.CLAUDE), config.getRunnerByPhase());
        assertEquals(AgentRunnerRegistry.OPENCODE, config.getRunnerForPhase(Phase.RETROSPECTIVE));
        assertEquals(AgentRunnerRegistry.OPENCODE, sink.get(PhaseRunnerConfig.DEFAULT_RUNNER_KEY));
        assertEquals("review=" + AgentRunnerRegistry.CLAUDE, sink.get(PhaseRunnerConfig.RUNNER_MAP_KEY));
        assertEquals(bundle.toWire(), sink.get(PhaseRunnerConfig.PHASE_CONFIG_BUNDLE_KEY));

        PhaseConfig review = config.resolveEffectivePhaseConfig(Phase.REVIEW);
        assertEquals(AgentRunnerRegistry.CLAUDE, review.runner());
        assertEquals("sonnet", review.model());
        PhaseConfig primary = config.resolveEffectivePhaseConfig(Phase.PRIMARY);
        assertEquals(AgentRunnerRegistry.OPENCODE, primary.runner());
        assertEquals("opus", primary.model());

        config.setPhaseConfigBundle(null);
        assertSame(PhaseConfigBundle.EMPTY, config.getPhaseConfigBundle());
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getDefaultRunner());
        assertTrue(config.getRunnerByPhase().isEmpty());
        assertNull(sink.get(PhaseRunnerConfig.DEFAULT_RUNNER_KEY));
        assertNull(sink.get(PhaseRunnerConfig.PHASE_CONFIG_BUNDLE_KEY));
    }

    /** The decode direction assigns without publishing anything. */
    @Test(timeout = 10000)
    public void applyMethodsDoNotPublish() {
        List<String> published = new ArrayList<>();
        PhaseRunnerConfig config = new PhaseRunnerConfig((k, v) -> published.add(k));

        config.applyPhaseConfigBundle(PhaseConfigBundle.EMPTY.withDefaultModel("opus"));
        config.applyDefaultRunner("wire-runner");
        config.applyRunnerMap("review=" + AgentRunnerRegistry.OPENCODE, published::add);

        assertTrue(published.isEmpty());
        assertEquals("wire-runner", config.getDefaultRunner());
    }

    /**
     * A decoded default runner is trusted without registry validation, and
     * an empty one resets to Claude.
     */
    @Test(timeout = 10000)
    public void applyDefaultRunnerSkipsValidation() {
        PhaseRunnerConfig config = new PhaseRunnerConfig();
        config.applyDefaultRunner("not-registered-here");
        assertEquals("not-registered-here", config.getDefaultRunner());
        assertEquals("not-registered-here", config.getRunnerName());

        config.applyDefaultRunner(null);
        assertEquals(AgentRunnerRegistry.CLAUDE, config.getDefaultRunner());
    }

    /** The legacy runner key yields to an explicit default, whichever arrives first. */
    @Test(timeout = 10000)
    public void legacyRunnerYieldsToExplicitDefault() {
        PhaseRunnerConfig legacyFirst = new PhaseRunnerConfig();
        legacyFirst.applyLegacyRunner("legacy");
        legacyFirst.applyDefaultRunner("explicit");
        assertEquals("explicit", legacyFirst.getDefaultRunner());

        PhaseRunnerConfig explicitFirst = new PhaseRunnerConfig();
        explicitFirst.applyDefaultRunner("explicit");
        explicitFirst.applyLegacyRunner("legacy");
        assertEquals("explicit", explicitFirst.getDefaultRunner());

        PhaseRunnerConfig legacyOnly = new PhaseRunnerConfig();
        legacyOnly.applyLegacyRunner("legacy");
        assertEquals("legacy", legacyOnly.getDefaultRunner());
    }

    /**
     * Decoding a runner map skips malformed and unknown entries with a
     * warning, keeps the valid ones, and syncs them into the bundle.
     */
    @Test(timeout = 10000)
    public void applyRunnerMapSkipsBadEntries() {
        List<String> warnings = new ArrayList<>();
        PhaseRunnerConfig config = new PhaseRunnerConfig();

        config.applyRunnerMap("review=opencode, ,=x,dangling=,no-equals,mystery-phase=claude,"
                + "deduplication=claude", warnings::add);

        Map<Phase, String> expected = new LinkedHashMap<>();
        expected.put(Phase.REVIEW, "opencode");
        expected.put(Phase.DEDUPLICATION, "claude");
        assertEquals(expected, config.getRunnerByPhase());
        assertEquals("opencode", config.getPhaseConfigBundle().forPhase(Phase.REVIEW).runner());
        assertEquals("claude", config.getPhaseConfigBundle().forPhase(Phase.DEDUPLICATION).runner());
        assertEquals(List.of(
                "Ignoring malformed runner entry: =x",
                "Ignoring malformed runner entry: dangling=",
                "Ignoring malformed runner entry: no-equals",
                "Ignoring unknown phase 'mystery-phase' in runners map"), warnings);
    }

    /**
     * A decoded runner map replaces the previous overrides: a phase whose
     * runner is no longer listed loses it from the bundle too, while its
     * other settings are kept. A {@code null} map clears every override.
     */
    @Test(timeout = 10000)
    public void applyRunnerMapReplacesPreviousOverrides() {
        PhaseRunnerConfig config = new PhaseRunnerConfig();
        config.applyPhaseConfigBundle(PhaseConfigBundle.EMPTY
                .withPhase(Phase.REVIEW, new PhaseConfig("opencode", "sonnet", null)));

        config.applyRunnerMap("deduplication=opencode", message -> fail(message));
        assertEquals(Map.of(Phase.DEDUPLICATION, "opencode"), config.getRunnerByPhase());
        PhaseConfig review = config.getPhaseConfigBundle().forPhase(Phase.REVIEW);
        assertNull(review.runner());
        assertEquals("sonnet", review.model());

        config.applyRunnerMap(null, message -> fail(message));
        assertTrue(config.getRunnerByPhase().isEmpty());
        assertNull(config.getPhaseConfigBundle().forPhase(Phase.DEDUPLICATION).runner());
    }

    /** The encoded form lists overrides in phase declaration order. */
    @Test(timeout = 10000)
    public void encodedRunnerMapFollowsPhaseOrder() {
        PhaseRunnerConfig config = new PhaseRunnerConfig();
        config.setRunnerForPhase(Phase.RETROSPECTIVE, AgentRunnerRegistry.OPENCODE);
        config.setRunnerForPhase(Phase.PRIMARY, AgentRunnerRegistry.CLAUDE);

        StringBuilder sb = new StringBuilder();
        config.appendEncoded(sb);
        String encoded = sb.toString();
        assertTrue(encoded, encoded.contains(PhaseRunnerConfig.RUNNER_MAP_KEY
                + JobFactory.KEY_VALUE_SEPARATOR
                + "primary=claude,retrospective=opencode"));
        assertFalse(encoded, encoded.contains(PhaseRunnerConfig.DEFAULT_RUNNER_KEY));
    }

    /** The resolved runner follows the per-phase override and otherwise the default. */
    @Test(timeout = 10000)
    public void resolveRunnerFollowsOverrides() {
        PhaseRunnerConfig config = new PhaseRunnerConfig();
        config.setRunnerForPhase(Phase.REVIEW, AgentRunnerRegistry.OPENCODE);
        assertEquals(AgentRunnerRegistry.OPENCODE, config.resolveRunner(Phase.REVIEW).getName());
        assertEquals(AgentRunnerRegistry.CLAUDE, config.resolveRunner(Phase.PRIMARY).getName());
        assertEquals(AgentRunnerRegistry.CLAUDE, config.resolveRunner(null).getName());
    }
}
