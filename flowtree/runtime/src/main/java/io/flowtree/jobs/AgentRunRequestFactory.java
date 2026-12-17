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

import io.flowtree.jobs.agent.AgentRunRequest;
import io.flowtree.jobs.agent.AgentRunner;
import io.flowtree.jobs.agent.Phase;
import io.flowtree.jobs.agent.PhaseConfig;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds the {@link AgentRunRequest} each agent session is launched with,
 * together with what goes into it: the MCP server configuration, the composed
 * tool allowlist and the subprocess environment. The request carries all of
 * it to an {@link AgentRunner}.
 *
 * <p>This is the boundary between a job's durable configuration and a single
 * session's launch. {@link CodingAgentJob} holds the former — what the
 * workload is, which survives serialization to another machine — and this
 * class turns it into the latter each time a phase dispatches, reading the
 * job's state through the same package-private accessors the job's other
 * collaborators use ({@code PhaseRunnerConfig}, {@code RestartGovernor},
 * {@code EnforcementRunner}).</p>
 *
 * <p>Nothing here is per-job state: an instance is a view onto its job, so a
 * value that must survive a dispatch belongs on {@link CodingAgentJob} and
 * its codec, never on this class.</p>
 *
 * @author Michael Murray
 */
class AgentRunRequestFactory {

    /** The job whose configuration each launch is assembled from. */
    private final CodingAgentJob job;

    /** Builder for the MCP configuration JSON and the composed tool allowlist. */
    private final McpConfigBuilder mcpConfigBuilder;

    /** Downloads pushed MCP tool sources before a launch that needs them. */
    private final ManagedToolsDownloader toolsDownloader;

    /**
     * Creates a request factory bound to {@code job}.
     *
     * @param job              the job to read configuration from
     * @param mcpConfigBuilder the builder the job exposes to its MCP plumbing
     */
    AgentRunRequestFactory(CodingAgentJob job, McpConfigBuilder mcpConfigBuilder) {
        this.job = job;
        this.mcpConfigBuilder = mcpConfigBuilder;
        this.toolsDownloader = new ManagedToolsDownloader(mcpConfigBuilder);
    }

    /**
     * Downloads the pushed MCP tool sources named by the job's
     * {@link CodingAgentJob#getPushedToolsConfig() pushed-tools configuration},
     * so the stdio servers the configuration refers to exist before a session
     * tries to start them.
     */
    void ensurePushedTools() {
        toolsDownloader.ensurePushedTools(job.getPushedToolsConfig());
    }

    /**
     * Pushes the job's current state into the MCP config builder.
     *
     * <p>Called before every launch rather than once, because a job's working
     * directory and pushed-tools configuration can both change between
     * phases. The dependent repositories' checkouts are passed too, so a
     * server the working directory's {@code .mcp.json} declares in one of
     * those checkouts is found there (see
     * {@link McpConfigBuilder#setDependentCheckouts}), and so is the
     * {@link #sessionEnvironment() environment the session is launched
     * with}, so a {@code .mcp.json} source is expanded against the same
     * variables the agent CLI will see.</p>
     */
    void configureMcpBuilder() {
        mcpConfigBuilder.setArManagerUrl(job.getArManagerUrl());
        mcpConfigBuilder.setArManagerToken(job.getArManagerToken());
        mcpConfigBuilder.setPushedToolsConfig(job.getPushedToolsConfig());
        mcpConfigBuilder.setPythonCommand(job.getPythonCommand());
        mcpConfigBuilder.setDispatchCapable(job.isDispatchCapable());
        Path workDir = job.getWorkingDirectory() != null
                ? Path.of(job.getWorkingDirectory())
                : Path.of(System.getProperty("user.dir"));
        mcpConfigBuilder.setWorkingDirectory(workDir);
        mcpConfigBuilder.setDependentCheckouts(job.getDependentRepoPaths());
        mcpConfigBuilder.setSessionEnvironment(sessionEnvironment());
    }

    /**
     * Returns the variables the job itself adds to the agent session's
     * environment, before {@link McpConfigBuilder#applyAgentEnvironment}
     * layers the harness's own variables over them: the per-workstream
     * {@link CodingAgentJob#getAgentEnv() agentEnv}, then the job's
     * {@link CodingAgentJob#applyEnvironmentTo(Map) Maven install space}.
     *
     * @return a new mutable map; empty when the job adds nothing
     */
    Map<String, String> sessionEnvironment() {
        Map<String, String> env = new LinkedHashMap<>();
        Map<String, String> agentEnv = job.getAgentEnv();
        if (agentEnv != null && !agentEnv.isEmpty()) {
            env.putAll(agentEnv);
        }
        job.applyEnvironmentTo(env);
        return env;
    }

    /**
     * Composes the allowed-tools CSV handed to the launched agent, layering
     * ar-manager, dispatch (only when {@link CodingAgentJob#isDispatchCapable()}),
     * pushed, and project-server entries onto the job's base tools.
     * {@link #configureMcpBuilder()} must run first so the builder reflects
     * current job state; this is the real artifact that grants the dispatch
     * tools to an orchestrator.
     *
     * @return the composed comma-separated allowed-tools list
     */
    String buildComposedAllowedTools() {
        return mcpConfigBuilder.buildAllowedTools(job.getAllowedTools());
    }

    /**
     * Builds the {@link AgentRunRequest} for the current session, snapshotting
     * the instruction prompt and the orchestrator-owned MCP and tool policy.
     *
     * <p>Reads per-phase model and effort via
     * {@link CodingAgentJob#resolveEffectivePhaseConfig(Phase)} so that
     * mixed-phase jobs dispatch each phase with its own resolved
     * {@code (model, effort)} pair. Runner selection still goes through
     * {@link CodingAgentJob#resolveRunner(Phase)}.</p>
     *
     * @param composedAllowedTools allowed-tools CSV including ar-manager and
     *                             pushed-tool entries from {@link McpConfigBuilder}
     * @param mcpConfigJson        MCP config JSON in the canonical
     *                             {@code {"mcpServers":{...}}} shape
     * @param outputCapturePath    file path where the runner should dump its
     *                             raw output
     * @param attempt              current inactivity-restart attempt index
     * @return the request handed to {@link AgentRunner#run}
     */
    AgentRunRequest buildRunRequest(String composedAllowedTools,
                                    String mcpConfigJson,
                                    Path outputCapturePath,
                                    int attempt) {
        // The job's own variables first, so framework-critical vars set by
        // applyAgentEnvironment (ar-manager URL/token, workstream URL) win on
        // any key collision.
        Map<String, String> env = sessionEnvironment();
        String wsUrl = job.resolveWorkstreamUrl();
        if (wsUrl != null && !wsUrl.isEmpty()) {
            job.log("AR_WORKSTREAM_URL: " + wsUrl);
        }
        mcpConfigBuilder.applyAgentEnvironment(env, wsUrl);

        Path workDir = job.getWorkingDirectory() != null
                ? Path.of(job.getWorkingDirectory()) : null;
        Phase phase = job.resolveCurrentPhase();
        PhaseConfig effective = job.resolveEffectivePhaseConfig(phase);
        return AgentRunRequest.builder()
                .prompt(job.buildInstructionPrompt())
                .workingDirectory(workDir)
                .allowedTools(composedAllowedTools)
                .mcpConfigJson(mcpConfigJson)
                .requiredMcpServers(mcpConfigBuilder.requiredServerNames())
                .environment(env)
                .model(effective.model())
                .effort(effective.effort())
                .provider(effective.provider())
                .maxTurns(job.getMaxTurns())
                .maxBudgetUsd(job.getMaxBudgetUsd())
                .inactivityTimeoutMillis(job.restartGovernor().inactivityTimeoutMillis(
                        job.resolveRunner(phase).defaultInactivityTimeoutMillis()))
                .inactivityRestartAttempt(attempt)
                .maxInactivityRestarts(job.restartGovernor().getMaxInactivityRestarts())
                .taskId(job.getTaskId())
                .activityTag(job.getCurrentActivity())
                .outputCapturePath(outputCapturePath)
                .useTmux(job.isUseTmux())
                .bypassPermissionPrompts(job.isBypassAgentPermissionPrompts())
                .build();
    }
}
