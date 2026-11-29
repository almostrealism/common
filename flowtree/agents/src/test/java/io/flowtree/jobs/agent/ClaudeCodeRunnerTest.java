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

package io.flowtree.jobs.agent;

import io.flowtree.jobs.AgentActivity;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies that {@link ClaudeCodeRunner} composes the Claude Code command
 * line and parses its NDJSON output exactly as the orchestrator used to
 * before the pluggable-agents refactor.
 */
public class ClaudeCodeRunnerTest extends TestSuiteBase {

    /**
     * Builds a minimal {@link AgentRunRequest} populated with everything the
     * runner relies on for command construction.
     */
    private static AgentRunRequest minimalRequest() {
        return AgentRunRequest.builder()
                .prompt("do the thing")
                .workingDirectory(Path.of("/tmp"))
                .allowedTools("Read,Edit")
                .mcpConfigJson("{\"mcpServers\":{}}")
                .maxTurns(7)
                .maxBudgetUsd(2.5)
                .taskId("task-1")
                .inactivityTimeoutMillis(1_000L)
                .build();
    }

    /** Sanity-checks the registry pre-registration and the runner's identifier. */
    @Test(timeout = 5000)
    public void registryReturnsClaudeRunnerByName() {
        AgentRunner runner = AgentRunnerRegistry.get(AgentRunnerRegistry.CLAUDE);
        assertEquals(ClaudeCodeRunner.NAME, runner.getName());
        assertTrue(AgentRunnerRegistry.available().contains(AgentRunnerRegistry.CLAUDE));
    }

    /** The Claude runner's capability flags reflect what the CLI actually reports. */
    @Test(timeout = 5000)
    public void capabilitiesAdvertiseClaudeFeatures() {
        AgentCapabilities cap = new ClaudeCodeRunner().capabilities();
        assertTrue(cap.reportsCost());
        assertTrue(cap.reportsTurns());
        assertTrue(cap.supportsEffortLevel());
        assertTrue(cap.supportsMaxBudget());
        assertTrue(cap.supportsMcpHttpTransport());
        assertTrue(cap.supportsMcpStdioTransport());
        assertTrue(cap.supportsPermissionDenialReporting());
        assertTrue("Claude keeps stdin open for stream-json user turns", cap.supportsStreamingInput());
        assertTrue(cap.supportedModels().contains("claude-opus-4-7"));
    }

    /**
     * The current lineup is advertised to an operator choosing a model,
     * newest tier first, alongside the tier aliases.
     */
    @Test(timeout = 5000)
    public void capabilitiesAdvertiseTheCurrentModelLineupAndTheAliases() {
        AgentCapabilities cap = new ClaudeCodeRunner().capabilities();
        assertTrue(cap.supportedModels().contains("claude-opus-5-5"));
        assertTrue(cap.supportedModels().contains("claude-sonnet-5"));
        assertTrue(cap.supportedModels().contains("opus"));
        assertTrue(cap.supportedModels().contains("sonnet"));
    }

    /**
     * A tier alias is passed through untouched — never resolved to a
     * versioned identifier here. The CLI resolves it when the session
     * starts, so {@code opus} follows the installed CLI's current Opus and
     * an upgrade of that CLI is the only thing needed to move it.
     */
    @Test(timeout = 5000)
    public void aTierAliasReachesTheCliUnresolved() {
        for (String alias : ClaudeCodeRunner.MODEL_ALIASES) {
            ClaudeCodeRunner runner = new ClaudeCodeRunner();
            AgentRunRequest request = AgentRunRequest.builder()
                    .prompt("do the thing")
                    .workingDirectory(Path.of("/tmp"))
                    .model(alias)
                    .build();
            assertTrue(alias + " must be accepted", runner.isModelSupported(alias));
            assertFlagFollows(runner.buildCommandLine(request), "--model", alias);
        }
    }

    /** A current full identifier, Opus 5.5 among them, is accepted and passed through. */
    @Test(timeout = 5000)
    public void aFullModelIdentifierIsAcceptedAndPassedThrough() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        assertTrue(runner.isModelSupported("claude-opus-5-5"));
        assertTrue(runner.isModelSupported("claude-sonnet-5"));
        assertTrue(runner.isModelSupported("claude-haiku-4-5-20251001"));

        AgentRunRequest request = AgentRunRequest.builder()
                .prompt("do the thing")
                .workingDirectory(Path.of("/tmp"))
                .model("claude-opus-5-5")
                .build();
        assertFlagFollows(runner.buildCommandLine(request), "--model", "claude-opus-5-5");
    }

    /**
     * An identifier this code has never heard of is accepted as long as it
     * is an Anthropic one. Anthropic ships models between releases of this
     * code, and the CLI is upgraded separately; requiring a code change to
     * permit a name the installed CLI already runs is the failure this
     * avoids. Whether the model exists is the CLI's to report.
     */
    @Test(timeout = 5000)
    public void anUnknownAnthropicIdentifierIsStillAccepted() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        assertFalse("the test's premise is that this is not an advertised value",
                ClaudeCodeRunner.KNOWN_MODEL_IDS.contains("claude-opus-9-3"));
        assertTrue(runner.isModelSupported("claude-opus-9-3"));
        assertTrue(runner.isModelSupported("claude-something-entirely-new"));
    }

    /** The context-window suffix an alias may carry is part of the accepted form. */
    @Test(timeout = 5000)
    public void aContextWindowSuffixIsAccepted() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        assertTrue(runner.isModelSupported("opus[1m]"));
        assertTrue(runner.isModelSupported("sonnet[1m]"));
        assertTrue(runner.isModelSupported("claude-opus-5-5[1m]"));
    }

    /** No model means no {@code --model} flag: the CLI's own default applies. */
    @Test(timeout = 5000)
    public void noModelIsAcceptedAndOmitsTheFlag() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        assertTrue(runner.isModelSupported(null));
        assertTrue(runner.isModelSupported(""));
        assertFalse(runner.buildCommandLine(minimalRequest()).contains("--model"));
    }

    /**
     * A value from another vendor's universe, or a mangled alias, is still
     * rejected — the loosened rule keeps the check that catches a
     * configuration mistake, and only gives up the one that could not tell
     * a new model from a typo.
     */
    @Test(timeout = 5000)
    public void aModelFromAnotherUniverseIsRejected() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        assertFalse(runner.isModelSupported("gpt-4"));
        assertFalse(runner.isModelSupported("opus5"));
        assertFalse(runner.isModelSupported("claude opus"));
        assertFalse(runner.isModelSupported("anthropic.claude-opus-5-5"));

        AgentRunRequest request = AgentRunRequest.builder()
                .prompt("do the thing")
                .workingDirectory(Path.of("/tmp"))
                .model("gpt-4")
                .build();
        try {
            runner.validateRequest(request);
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("gpt-4"));
        }
    }

    /**
     * Verifies the command line includes the expected core flags and ordering.
     * Avoids asserting positional indices to keep the test resilient to
     * future flag additions; instead checks that each required flag and its
     * value are adjacent.
     */
    @Test(timeout = 5000)
    public void buildCommandLineIncludesCoreClaudeFlags() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        List<String> cmd = runner.buildCommandLine(minimalRequest());

        // Binary first.
        assertEquals("claude", cmd.get(0));
        assertFlagFollows(cmd, "-p", "do the thing");
        assertFlagFollows(cmd, "--output-format", "stream-json");
        assertTrue("stream-json in print mode requires --verbose", cmd.contains("--verbose"));
        assertFlagFollows(cmd, "--allowedTools", "Read,Edit");
        assertFlagFollows(cmd, "--max-turns", "7");
        assertFlagFollows(cmd, "--max-budget-usd", "2.50");
        assertFlagFollows(cmd, "--mcp-config", "{\"mcpServers\":{}}");
    }

    /**
     * The {@code --model} and {@code --effort} flags must only appear when
     * the request specifies them; omitting them matches the pre-refactor
     * behaviour where empty values were dropped before being added to the
     * command list.
     */
    @Test(timeout = 5000)
    public void buildCommandLineOmitsOptionalFlagsWhenAbsent() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        List<String> cmd = runner.buildCommandLine(minimalRequest());

        assertFalse("unexpected --model flag", cmd.contains("--model"));
        assertFalse("unexpected --effort flag", cmd.contains("--effort"));
    }

    /** When provided, the model and effort flags are emitted with their values. */
    @Test(timeout = 5000)
    public void buildCommandLineEmitsModelAndEffortWhenSet() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        AgentRunRequest req = AgentRunRequest.builder()
                .prompt("p")
                .workingDirectory(Path.of("/tmp"))
                .allowedTools("Read")
                .mcpConfigJson("{}")
                .maxTurns(1)
                .maxBudgetUsd(0)
                .model("opus")
                .effort("high")
                .build();

        List<String> cmd = runner.buildCommandLine(req);
        assertFlagFollows(cmd, "--model", "opus");
        assertFlagFollows(cmd, "--effort", "high");
        // Budget cap off → flag must be omitted.
        assertFalse(cmd.contains("--max-budget-usd"));
    }

    /**
     * When the request asks for mid-session mailbox delivery, the command line
     * gains {@code --input-format stream-json} so the CLI reads further user
     * turns from stdin while the session runs. The initial prompt is still
     * passed with {@code -p}, and {@code --output-format stream-json} is
     * unchanged.
     */
    @Test(timeout = 5000)
    public void buildCommandLineAddsInputFormatWhenDeliverMailboxSet() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        AgentRunRequest req = AgentRunRequest.builder()
                .prompt("do the thing")
                .workingDirectory(Path.of("/tmp"))
                .allowedTools("Read,Edit")
                .mcpConfigJson("{\"mcpServers\":{}}")
                .maxTurns(7)
                .deliverMailboxToSession(true)
                .build();

        List<String> cmd = runner.buildCommandLine(req);
        assertFlagFollows(cmd, "--input-format", "stream-json");
        assertFlagFollows(cmd, "--output-format", "stream-json");
        assertFlagFollows(cmd, "-p", "do the thing");
    }

    /**
     * Default-off guarantee: a request that does not ask for mailbox delivery
     * produces a command line with no {@code --input-format} flag, byte-identical
     * to how every session launches today.
     */
    @Test(timeout = 5000)
    public void buildCommandLineOmitsInputFormatByDefault() {
        List<String> cmd = new ClaudeCodeRunner().buildCommandLine(minimalRequest());
        assertFalse("an unflagged session must not request streaming stdin: " + cmd,
                cmd.contains("--input-format"));
    }

    /**
     * A granted session runs in {@code bypassPermissions}. Without it the CLI
     * holds back writes to {@code .claude/}, environment and credential files
     * for a human to approve per call, and a headless job has no human: the
     * call is refused as "a sensitive file" and a job told to edit a hook
     * reports the refusal instead of doing the work. {@code --allowedTools}
     * does not cover this, and neither does a {@code permissions.allow} rule.
     */
    @Test(timeout = 5000)
    public void grantedRequestRunsWithoutPermissionPrompts() {
        AgentRunRequest granted = AgentRunRequest.builder()
                .prompt("do the thing")
                .allowedTools("Read,Edit")
                .maxTurns(7)
                .bypassPermissionPrompts(true)
                .build();

        assertFlagFollows(new ClaudeCodeRunner().buildCommandLine(granted),
                "--permission-mode", "bypassPermissions");
        assertEquals("bypassPermissions", ClaudeCodeRunner.PERMISSION_MODE);
    }

    /**
     * Without the grant no permission flag is emitted at all, so the CLI keeps
     * its own default and the session cannot edit the guardrails it runs
     * under. The grant is a per-job decision (see
     * {@code Workstream#permitsAgentPermissionBypass}), never this layer's.
     */
    @Test(timeout = 5000)
    public void ungrantedRequestEmitsNoPermissionFlag() {
        List<String> cmd = new ClaudeCodeRunner().buildCommandLine(minimalRequest());
        assertFalse("an ungranted request must not weaken permissions: " + cmd,
                cmd.contains("--permission-mode"));
        assertFalse("an ungranted request must not skip permissions: " + cmd,
                cmd.contains("--dangerously-skip-permissions"));
    }

    /**
     * Every session loads only the repository's settings. A hook installed in
     * the node account's user settings for interactive use once deferred each
     * job's first tool call, which ends a headless session with exit code 0
     * and no work done.
     */
    @Test(timeout = 5000)
    public void sessionLoadsOnlyRepositorySettings() {
        List<String> cmd = new ClaudeCodeRunner().buildCommandLine(minimalRequest());
        assertFlagFollows(cmd, "--setting-sources", "project,local");
        assertFalse("user settings must not reach a job: " + cmd,
                ClaudeCodeRunner.SETTING_SOURCES.contains("user"));
    }

    /** Validation rejects unknown models. */
    @Test(timeout = 5000)
    public void validateRequestRejectsUnknownModel() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        AgentRunRequest bad = AgentRunRequest.builder()
                .prompt("x").model("nope").build();
        try {
            runner.validateRequest(bad);
            fail("expected IllegalArgumentException for unknown model");
        } catch (IllegalArgumentException expected) {
            // pass
        }
    }

    /** Validation rejects unknown effort levels. */
    @Test(timeout = 5000)
    public void validateRequestRejectsUnknownEffort() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        AgentRunRequest bad = AgentRunRequest.builder()
                .prompt("x").effort("ludicrous").build();
        try {
            runner.validateRequest(bad);
            fail("expected IllegalArgumentException for unknown effort");
        } catch (IllegalArgumentException expected) {
            // pass
        }
    }

    /**
     * The NDJSON parser must surface the fields the orchestrator used to
     * extract by hand: session id, subtype, duration, turns, cost, denials.
     */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonExtractsTopLevelMetrics() {
        String sample = "{\"type\":\"system\",\"session_id\":\"s-1\"}\n"
                + "{\"type\":\"result\",\"session_id\":\"s-1\",\"subtype\":\"success\","
                + "\"is_error\":false,\"duration_ms\":1234,\"duration_api_ms\":900,"
                + "\"num_turns\":3,\"total_cost_usd\":0.25,"
                + "\"permission_denials\":["
                + "{\"tool_name\":\"Bash\",\"tool_use_id\":\"tu-1\",\"tool_input\":{}},"
                + "{\"tool_name\":\"Edit\",\"tool_use_id\":\"tu-2\",\"tool_input\":{}}]}\n";

        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(sample, 0, false, SILENT);

        assertEquals(0, result.exitCode());
        assertFalse(result.killedForInactivity());
        assertEquals("s-1", result.sessionId());
        assertEquals("success", result.stopReason());
        assertFalse(result.sessionIsError());
        assertEquals(1234L, result.durationMs());
        assertEquals(900L, result.durationApiMs());
        assertEquals(3, result.numTurns());
        assertEquals(0.25, result.costUsd(), 0.0001);
        assertEquals(List.of("Bash", "Edit"), result.deniedToolNames());
    }

    /**
     * The parser must surface the token counts from the result's {@code usage}
     * block under the canonical {@link AgentRunResult} token accessors, mapping
     * Anthropic's {@code cache_creation}/{@code cache_read} naming to the
     * cache-write/cache-read measures the throughput retrospective records.
     */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonExtractsUsageTokens() {
        String sample = "{\"type\":\"result\",\"subtype\":\"success\",\"num_turns\":1,"
                + "\"total_cost_usd\":0.1,\"usage\":{\"input_tokens\":1200,"
                + "\"output_tokens\":340,\"cache_read_input_tokens\":5000,"
                + "\"cache_creation_input_tokens\":80}}";

        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(sample, 0, false, SILENT);

        assertEquals(1200L, result.inputTokens());
        assertEquals(340L, result.outputTokens());
        assertEquals(5000L, result.cacheReadTokens());
        assertEquals(80L, result.cacheWriteTokens());
    }

    /** With no {@code usage} block the token accessors all read zero. */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonNoUsageReadsZeroTokens() {
        String sample = "{\"type\":\"result\",\"subtype\":\"success\",\"num_turns\":1}";
        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(sample, 0, false, SILENT);
        assertEquals(0L, result.inputTokens());
        assertEquals(0L, result.outputTokens());
        assertEquals(0L, result.cacheReadTokens());
        assertEquals(0L, result.cacheWriteTokens());
    }

    /**
     * A denied MCP tool must reach {@code deniedToolNames} under the field
     * name Claude Code actually emits.
     *
     * <p>The parser previously read {@code tool} from each
     * {@code permission_denials} entry, a key the harness never writes, so
     * every denial was dropped. Because the job's denial COUNT is derived
     * from the size of this list, a session that was refused a tool
     * reported zero permission denials and the operator learned about the
     * refusal only if the agent happened to mention it in prose — which is
     * how a denied {@code mcp__ar-manager__consult} went unreported.</p>
     */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonReadsDeniedToolNameField() {
        String sample = "{\"type\":\"result\",\"subtype\":\"success\",\"num_turns\":1,"
                + "\"permission_denials\":[{\"tool_name\":\"mcp__ar-manager__consult\","
                + "\"tool_use_id\":\"tu-1\",\"tool_input\":{\"question\":\"why\"}}]}";

        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(sample, 0, false, SILENT);

        assertEquals(List.of("mcp__ar-manager__consult"), result.deniedToolNames());
    }

    /**
     * An empty output (e.g. process never produced anything) parses to a
     * result with default-zero metrics and a null session id; the caller can
     * still observe the exit code.
     */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonHandlesEmptyOutput() {
        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson("", 42, true, SILENT);
        assertEquals(42, result.exitCode());
        assertTrue(result.killedForInactivity());
        assertNull(result.sessionId());
        assertEquals(0L, result.durationMs());
        assertEquals(0, result.numTurns());
        assertEquals(0.0, result.costUsd(), 0.0001);
        assertTrue(result.deniedToolNames().isEmpty());
    }

    /** {@code cost_usd} (older Claude builds) populates {@code costUsd} when the new key is absent. */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonFallsBackToCostUsd() {
        String sample = "{\"type\":\"result\",\"cost_usd\":0.10,\"num_turns\":1,"
                + "\"duration_ms\":5}";
        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(sample, 0, false, SILENT);
        assertEquals(0.10, result.costUsd(), 0.0001);
        assertEquals(1, result.numTurns());
    }

    /**
     * A signal-killed session never emits the final result line that carries
     * {@code duration_ms}, so the parsed self-report is {@code 0}. The measured
     * wall-clock the runner observed must then stand in, so a session that ran
     * for 44 minutes and was killed reports that duration rather than {@code 0s}
     * — the bug this change fixes. The exit code (143) with real runtime also
     * classifies as a signal kill, not a could-not-start.
     */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonUsesMeasuredWallClockWhenDurationAbsent() {
        long measured = 44L * 60L * 1000L;
        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(
                "", 143, false, false, measured, SILENT, Collections.emptySet());
        assertEquals(measured, result.durationMs());
        assertTrue("a 143 after real runtime is a signal kill", result.isKilledBySignal());
        assertEquals(AgentRunResult.EndState.KILLED_SIGNAL, result.endState());
    }

    /**
     * On a clean exit the CLI's self-reported {@code duration_ms} is
     * authoritative and the measured wall-clock is NOT substituted, even when
     * the two differ.
     */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonKeepsSelfReportedDurationOverMeasured() {
        String sample = "{\"type\":\"result\",\"subtype\":\"success\",\"num_turns\":1,"
                + "\"duration_ms\":1234}";
        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(
                sample, 0, false, false, 999_999L, SILENT, Collections.emptySet());
        assertEquals(1234L, result.durationMs());
        assertEquals(AgentRunResult.EndState.CLEAN, result.endState());
    }

    /**
     * A clean exit (code 0) that genuinely reports {@code duration_ms: 0} keeps
     * that self-report: the measured wall-clock is NOT substituted for a clean
     * exit even when it is larger, because a clean exit always wrote its result
     * line and its self-reported duration is authoritative. The fallback is for
     * a killed session whose result line never arrived.
     */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonKeepsZeroDurationForACleanExit() {
        String sample = "{\"type\":\"result\",\"subtype\":\"success\",\"num_turns\":1,"
                + "\"duration_ms\":0}";
        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(
                sample, 0, false, false, 5_000L, SILENT, Collections.emptySet());
        assertEquals(0L, result.durationMs());
        assertEquals(AgentRunResult.EndState.CLEAN, result.endState());
    }

    /**
     * An ordinary non-zero exit (not signal-like) that never wrote a result
     * line is an instant crash: the measured wall-clock is NOT substituted, so
     * the duration stays {@code 0} and the session classifies as
     * {@link AgentRunResult.EndState#COULD_NOT_START} even though it printed an
     * error line and the process lived for a moment.
     */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonKeepsInstantCrashAsCouldNotStart() {
        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(
                "Error: invalid API key", 1, false, false, 350L, SILENT, Collections.emptySet());
        assertEquals(0L, result.durationMs());
        assertFalse(result.isKilledBySignal());
        assertEquals(AgentRunResult.EndState.COULD_NOT_START, result.endState());
    }

    /**
     * A signal-like exit with neither runtime nor output is a launch failure,
     * not a signal kill; with output but no runtime (a tmux-path kill) it is a
     * signal kill. Pins both sides of the signal-like branch.
     */
    @Test(timeout = 5000)
    public void signalLikeExitNeedsRuntimeOrOutputToCountAsKill() {
        assertEquals(AgentRunResult.EndState.COULD_NOT_START,
                AgentRunResult.launchFailed("no process").endState());
        AgentRunResult tmuxKill = new ClaudeCodeRunner().parseClaudeNdjson(
                "{\"type\":\"system\"}", -1, false, false, 0L, SILENT, Collections.emptySet());
        assertEquals(AgentRunResult.EndState.KILLED_SIGNAL, tmuxKill.endState());
        assertTrue(AgentRunResult.isSignalLikeExit(143));
        assertTrue(AgentRunResult.isSignalLikeExit(129));
        assertTrue(AgentRunResult.isSignalLikeExit(-1));
        assertFalse(AgentRunResult.isSignalLikeExit(128));
        assertFalse(AgentRunResult.isSignalLikeExit(1));
        assertFalse(AgentRunResult.isSignalLikeExit(0));
    }

    /**
     * A loop-detector kill is carried on the result as the
     * {@link AgentRunResult#STOP_LOOP_DETECTED} stop reason with the session
     * flagged as an error, matching {@code OpencodeOutputParser}, so the loop
     * flag the process runner reported is not dropped under Claude.
     */
    @Test(timeout = 5000)
    public void parseClaudeNdjsonMarksLoopKill() {
        AgentRunResult result = new ClaudeCodeRunner().parseClaudeNdjson(
                "partial output", 137, false, true, 60_000L, SILENT, Collections.emptySet());
        assertEquals(AgentRunResult.STOP_LOOP_DETECTED, result.stopReason());
        assertTrue(result.sessionIsError());
        assertTrue(result.wasKilledForLooping());
        assertEquals(AgentRunResult.EndState.KILLED_LOOP, result.endState());
    }

    /** A pre-built runner returned by the registry must be configured and usable. */
    @Test(timeout = 5000)
    public void registryFreshInstancePerCall() {
        AgentRunner a = AgentRunnerRegistry.get(AgentRunnerRegistry.CLAUDE);
        AgentRunner b = AgentRunnerRegistry.get(AgentRunnerRegistry.CLAUDE);
        assertNotNull(a);
        assertNotNull(b);
        // Each call yields a distinct instance — the supplier is invoked each time.
        assertTrue("registry should hand out fresh instances per call", a != b);
    }

    /** An {@code assistant} event opens one call per {@code tool_use} block, carrying id and name. */
    @Test(timeout = 5000)
    public void classifyActivityOpensCallsFromAssistantToolUseBlocks() {
        String line = "{\"type\":\"assistant\",\"message\":{\"role\":\"assistant\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"running\"},"
                + "{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"mcp__ar-test-runner__start_test_run\",\"input\":{}},"
                + "{\"type\":\"tool_use\",\"id\":\"toolu_2\",\"name\":\"Bash\",\"input\":{}}]}}";

        List<AgentActivity> found = new ClaudeCodeRunner().classifyActivity(line);

        assertEquals(2, found.size());
        assertTrue(found.get(0).started());
        assertEquals("toolu_1", found.get(0).toolUseId());
        assertTrue(found.get(0).isMcpTool());
        assertEquals("toolu_2", found.get(1).toolUseId());
        assertFalse(found.get(1).isMcpTool());
    }

    /** A {@code user} event closes the call named by each {@code tool_result} block. */
    @Test(timeout = 5000)
    public void classifyActivityClosesCallsFromUserToolResultBlocks() {
        String line = "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":["
                + "{\"tool_use_id\":\"toolu_1\",\"type\":\"tool_result\",\"content\":\"ok\"}]}}";

        List<AgentActivity> found = new ClaudeCodeRunner().classifyActivity(line);

        assertEquals(1, found.size());
        assertFalse(found.get(0).started());
        assertEquals("toolu_1", found.get(0).toolUseId());
    }

    /** Lines that are not tool boundaries — other events, prose, malformed JSON — yield nothing. */
    @Test(timeout = 5000)
    public void classifyActivityIgnoresLinesWithoutToolBoundaries() {
        ClaudeCodeRunner runner = new ClaudeCodeRunner();
        assertTrue(runner.classifyActivity("{\"type\":\"system\",\"subtype\":\"init\"}").isEmpty());
        assertTrue(runner.classifyActivity("{\"type\":\"result\",\"result\":\"tool_use\"}").isEmpty());
        assertTrue(runner.classifyActivity("not json \"tool_use\"").isEmpty());
        assertTrue(runner.classifyActivity("{\"type\":\"assistant\",\"tool_use\":").isEmpty());
        assertTrue(runner.classifyActivity(null).isEmpty());
    }

    /**
     * Asserts that {@code cmd} contains {@code flag} immediately followed by
     * {@code value}; raises an {@link AssertionError} on the first mismatch.
     */
    private static void assertFlagFollows(List<String> cmd, String flag, String value) {
        int idx = cmd.indexOf(flag);
        Assert.assertTrue("missing flag " + flag + " in " + cmd, idx >= 0);
        Assert.assertTrue("no value after " + flag, idx + 1 < cmd.size());
        Assert.assertEquals("expected " + flag + " " + value + " but got " + cmd.get(idx + 1),
                value, cmd.get(idx + 1));
    }
}
