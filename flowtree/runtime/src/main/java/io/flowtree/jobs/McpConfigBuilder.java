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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds MCP configuration JSON and allowed-tools strings for the
 * Claude Code command line.
 *
 * <p>ar-manager is the single centralized MCP tool for all agent jobs.
 * It provides messaging, memory, GitHub, and workstream tools.  When
 * an ar-manager URL and auth token are configured, this builder emits
 * it as an HTTP entry in the MCP config.</p>
 *
 * <p>Project-local servers discovered from {@code .mcp.json} (e.g.,
 * ar-test-runner, ar-docs) are included alongside ar-manager. A server may
 * ship in one of the job's dependent repositories rather than in the working
 * directory: {@code .mcp.json} names its source through the environment
 * variable that carries that repository's checkout (see
 * {@link #setDependentCheckouts(List)}).</p>
 *
 * @author Michael Murray
 * @see CodingAgentJob
 * @see McpToolDiscovery
 */
public class McpConfigBuilder implements ConsoleFeatures {

    /**
     * ar-manager tool names (without the {@code mcp__ar-manager__} prefix)
     * that are always included for agent jobs.
     *
     * <p>Every agent gets the same tracker tools, and ar-manager decides on
     * the server what each call may do; this allowlist does not vary by
     * role. Reads ({@code tracker_get_task}, {@code tracker_list_tasks},
     * {@code tracker_search_tasks}, {@code tracker_project_summary},
     * {@code tracker_list_projects} and {@code tracker_list_releases}) are
     * isolated to the agent's own workspace. Writes are limited by the
     * calling workstream's role, which ar-manager reads from
     * {@link io.flowtree.workstream.Workstream#getTrackerCapabilities()}:</p>
     * <ul>
     *   <li>{@code tracker_create_task}: any agent may file a task into the
     *       backlog; a {@code planner} workstream may also set the full
     *       fields (release, status, stage, priority, dependencies).</li>
     *   <li>{@code tracker_update_task}: a {@code planner} workstream may edit
     *       any task in its workspace; any other workstream may edit only the
     *       tasks linked to itself.</li>
     *   <li>{@code tracker_create_release}: {@code planner} only.</li>
     *   <li>{@code tracker_add_artifact}: any agent may attach an artifact
     *       (a comment, reference or memory id) to any task in its workspace.
     *       An artifact is additive and does not edit the task, so adding one
     *       needs neither the {@code planner} role nor a workstream link —
     *       this is how a branch annotates a task another branch owns.
     *       {@code tracker_list_artifacts} reads them back.</li>
     * </ul>
     *
     * <p>Deleting anything (including artifacts), and updating projects or
     * releases, stays out of
     * reach of agents; see {@link #EXCLUDED_AR_MANAGER_TOOLS}. Agents never
     * claim tasks themselves: CI claims the next task through the
     * controller's {@code POST /api/tracker/claim} and hands it to the agent
     * in its prompt.</p>
     *
     * <p>{@code workstream_submit_task} is included so agents can
     * delegate work to other workstreams in the same workspace. The
     * server rejects self-submission (a job targeting the agent's own
     * workstream) with an explanatory error, since that would cause
     * two agents to commit to the same git branch concurrently.</p>
     *
     * <p>The {@code workspace_secret_list_names} and
     * {@code workspace_secret_render_file} tools also exist on the
     * ar-manager server but are deliberately excluded from this list —
     * see {@link #EXCLUDED_AR_MANAGER_TOOLS}. Agents stage workspace
     * credentials through the in-container {@code ar-secrets} MCP server
     * instead, which writes the rendered file in the agent's own
     * filesystem namespace.</p>
     *
     * <p>The set of ar-manager tools that exist on the server but are
     * deliberately NOT in this list is documented in
     * {@link #EXCLUDED_AR_MANAGER_TOOLS}. The
     * {@code allowlistCoversEveryArManagerTool} test in
     * {@code McpConfigBuilderTest} fails when a newly registered
     * server tool is in neither set, forcing a deliberate decision
     * before merging.</p>
     */
    static final Set<String> AR_MANAGER_TOOL_NAMES = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            "controller_health",
            "agent_options",
            "send_message",
            "await_message",
            "mailbox_peek",
            "job_report_blocked",
            "send_alert",
            "memory_recall",
            "memory_namespaces",
            "channel_list",
            "consult",
            "inference_health",
            "memory_store",
            "workstream_context",
            "throughput_window",
            "workstream_list",
            "workstream_get_status",
            "workstream_get_job",
            "phase_config_explain",
            "workstream_submit_task",
            "github_pr_find",
            "github_pr_review_comments",
            "github_pr_reviews",
            "github_pr_conversation",
            "github_pr_reply",
            "github_pr_comment",
            "github_list_open_prs",
            "github_create_pr",
            "github_update_pr",
            "github_set_pr_state",
            "github_start_test_run",
            "github_rerun_failed_jobs",
            "github_request_copilot_review",
            "github_read_file",
            "github_pr_check_status",
            "github_pr_labels",
            "github_list_workflow_runs",
            "github_workflow_run_status",
            "github_job_logs",
            "github_run_artifacts",
            "github_list_runners",
            "project_read_plan",
            "tracker_get_task",
            "tracker_list_tasks",
            "tracker_search_tasks",
            "tracker_project_summary",
            "tracker_list_projects",
            "tracker_list_releases",
            "tracker_create_task",
            "tracker_update_task",
            "tracker_create_release",
            "tracker_add_artifact",
            "tracker_list_artifacts"
        ))
    );

    /**
     * ar-manager tool names that are deliberately NOT exposed to coding
     * agents. Each tool listed here is either an admin/orchestration
     * operation (creating workstreams, dispatching workflows, mutating
     * controller config) or a shared-state mutation of the tracker that no
     * agent role is trusted with (creating, updating or deleting projects,
     * updating or deleting releases, deleting tasks or artifacts).
     *
     * <p>Tools in this set still exist on the ar-manager server but
     * cannot be invoked by agent jobs through the
     * {@code --allowedTools} list. Operators retain access via the
     * Slack MCP integration and the ar-manager HTTP API.</p>
     *
     * <p>Together with {@link #AR_MANAGER_TOOL_NAMES}, this set must
     * cover every {@code @mcp.tool()} function in
     * {@code tools/mcp/manager/server.py}. The
     * {@code allowlistCoversEveryArManagerTool} test fails if a tool
     * is missing from both sets.</p>
     *
     * <p>Some of these tools (currently {@code workstream_register} and
     * {@code workstream_update_config}) are deliberately opted in to on
     * a per-workstream basis through
     * {@link io.flowtree.workstream.Workstream#isDispatchCapable()}. The set is the BASE
     * default; the per-workstream override is applied at CSV-assembly
     * time in {@link #buildAllowedTools(String)} when the flag is set.
     * The two paths consult different sets: the exclusion set answers
     * "what does the default look like?", the conditional append
     * answers "what does the dispatch-capable override look like?" —
     * so a tool appearing in both is not a disjointness violation.</p>
     *
     * <p>{@code channel_update} and {@code job_syndicate} are excluded because
     * archiving or describing a FlowTree memory channel changes what every
     * workstream of the workspace reads, and syndication publishes a job's
     * summary into shared channels: both are orchestration decisions, not
     * agent work.</p>
     *
     * <p>{@code workstream_withdraw_queued_job} and {@code workstream_release_held_job}
     * decide whether a job waiting in a branch's queue runs, which is the owner's or an
     * orchestrator's decision, never a coding agent's; ar-manager also refuses them to a
     * job token whose workstream is not dispatch-capable.</p>
     */
    static final Set<String> EXCLUDED_AR_MANAGER_TOOLS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            // Controller admin
            "controller_update_config",
            // Workstream admin
            "workstream_register",
            "workstream_update_config",
            "workspace_update_config",
            // Read-only, but an operator/orchestrator concern like its writer.
            "workspace_get_config",
            "workstream_archive",
            "workstream_unarchive",
            // Batch variants of the two above: strictly more reach, same
            // admin classification.
            "workstream_archive_many",
            "workstream_unarchive_many",
            "workstream_delete",
            // Project orchestration / mutations
            "project_create_branch",
            "project_verify_branch",
            "project_commit_plan",
            // Tracker mutations no agent role may make
            "tracker_create_project",
            "tracker_update_project",
            "tracker_delete_project",
            "tracker_update_release",
            "tracker_delete_release",
            "tracker_delete_task",
            "tracker_delete_artifact",
            // Workspace secrets: still callable by admin/Slack flows on the
            // controller, but agents use the in-container ar-secrets MCP
            // server (tools/mcp/secrets/server.py) so the rendered file
            // lands in the agent's filesystem rather than ar-manager's.
            // Read-only, but its audience is operators diagnosing a denial,
            // not agents; an agent that hits one should report it rather than
            // investigate the harness layer itself.
            "workstream_introspect",
            "action_log_query",
            "workspace_secret_list_names",
            "workspace_secret_render_file",
            "channel_update",
            "job_syndicate",
            "workstream_withdraw_queued_job",
            "workstream_release_held_job"
        ))
    );

    /**
     * ar-manager tool names that are conditionally re-added to the agent
     * allowlist when a workstream has
     * {@link io.flowtree.workstream.Workstream#isDispatchCapable() dispatchCapable} set to
     * {@code true}. The names are a subset of
     * {@link #EXCLUDED_AR_MANAGER_TOOLS} — the base default excludes
     * them for every workstream; an orchestrator workstream that opts
     * in re-adds them at CSV-assembly time.
     *
     * <p>The set is intentionally narrow: only the tools an
     * orchestrator needs to wire up a delegation graph. Destructive /
     * admin tools ({@code workstream_delete}, {@code workstream_archive},
     * {@code workspace_update_config}, the secrets, etc.) stay excluded
     * regardless of the flag. An orchestrator can register a child
     * workstream ({@code workstream_register}) and update it
     * ({@code workstream_update_config}) so it can set
     * {@code completion_listeners} and the child's other config — but
     * it cannot delete or archive a child via this flag.</p>
     *
     * <p>The set must be a subset of {@link #EXCLUDED_AR_MANAGER_TOOLS}
     * by construction; the {@code McpConfigBuilderTest.allowlistCoversEveryArManagerTool}
     * and {@code allowlistAndExclusionsAreDisjoint} invariant tests are
     * unaffected by a tool appearing in both this set and the base
     * exclusion set, because the conditional append happens at
     * build-time, not at the classification step the tests inspect.</p>
     */
    static final Set<String> DISPATCH_AR_MANAGER_TOOLS = Collections.unmodifiableSet(
        new LinkedHashSet<>(Arrays.asList(
            "workstream_register",
            "workstream_update_config"
        ))
    );

    /**
     * Comma-separated {@code mcp__ar-manager__*} entries appended to the
     * {@code --allowedTools} flag when ar-manager is configured.
     */
    private static final String AR_MANAGER_TOOLS = buildArManagerToolsCsv();

    /**
     * Builds the comma-separated {@code mcp__ar-manager__*} entry list
     * from {@link #AR_MANAGER_TOOL_NAMES}.
     *
     * @return comma-separated allowed-tool entries for the agent allowlist
     */
    private static String buildArManagerToolsCsv() {
        StringBuilder sb = new StringBuilder();
        for (String name : AR_MANAGER_TOOL_NAMES) {
            if (sb.length() > 0) sb.append(',');
            sb.append("mcp__ar-manager__").append(name);
        }
        return sb.toString();
    }

    /**
     * Maximum characters of a {@code pushedToolsConfig} JSON to include in
     * diagnostic log lines. Strings longer than this are truncated with an
     * ellipsis so logs remain readable when the full config is large.
     */
    private static final int PUSHED_TOOLS_CONFIG_PREVIEW_LIMIT = 200;

    /**
     * Ceiling on a single MCP tool call inside an agent session, in
     * milliseconds: thirty minutes, which covers the 25-minute
     * {@code await_message} cap with margin while staying under the
     * inactivity watchdog's own grace for an in-flight MCP call.
     */
    static final long MCP_TOOL_TIMEOUT_MILLIS = 30L * 60L * 1000L;

    /**
     * Prefix of the environment variable that carries a dependent
     * repository's checkout path into an agent session; see
     * {@link #dependentCheckoutVariables()}.
     */
    static final String DEPENDENT_REPO_VARIABLE_PREFIX = "AR_DEPENDENT_REPO_";

    /** Shared Jackson mapper for serializing the MCP config JSON. */
    private static final ObjectMapper mapper = new ObjectMapper();

    /**
     * Renders a {@code pushedToolsConfig} JSON string in a form safe and useful
     * for log output. {@code null} becomes {@code "<null>"}, the empty string
     * becomes {@code "<empty>"}, and longer values are truncated to
     * {@link #PUSHED_TOOLS_CONFIG_PREVIEW_LIMIT} characters with an ellipsis.
     *
     * <p>Used across the pushed-tools pipeline ({@link CodingAgentJobFactory},
     * {@link CodingAgentJob}, {@link ManagedToolsDownloader}, and the
     * submission sites in the controller) so that every stage emits a
     * consistent, comparable preview of the value it observed.</p>
     *
     * @param config the pushed-tools configuration JSON; may be {@code null}
     * @return a log-safe preview string, never {@code null}
     */
    public static String pushedToolsConfigPreview(String config) {
        if (config == null) return "<null>";
        if (config.isEmpty()) return "<empty>";
        if (config.length() <= PUSHED_TOOLS_CONFIG_PREVIEW_LIMIT) return config;
        return config.substring(0, PUSHED_TOOLS_CONFIG_PREVIEW_LIMIT) + "...";
    }

    /** ar-manager service URL (e.g., {@code "http://ar-manager:8010"}). */
    private String arManagerUrl;

    /** Temporary HMAC bearer token for ar-manager authentication. */
    private String arManagerToken;

    /** Pushed-tools configuration JSON (see {@link #setPushedToolsConfig}). */
    private String pushedToolsConfig;

    /** Project working directory used to locate {@code .mcp.json}. */
    private Path workingDirectory;

    /**
     * The variable that carries each of the job's dependent checkouts, mapped
     * to the checkout's path (see {@link #setDependentCheckouts(List)}).
     */
    private Map<String, String> dependentCheckoutVariables = Map.of();

    /**
     * The variables the job adds to the agent session's environment beyond
     * what it inherits from this process (see
     * {@link #setSessionEnvironment(Map)}).
     */
    private Map<String, String> sessionEnvironment = Map.of();

    /** Python executable used to launch stdio MCP servers (default: {@code "python3"}). */
    private String pythonCommand = "python3";

    /**
     * When {@code true}, {@link #buildAllowedTools(String)} appends the
     * {@link #DISPATCH_AR_MANAGER_TOOLS} entries (currently
     * {@code workstream_register} and {@code workstream_update_config})
     * to the agent's allowlist. Default {@code false}, matching the
     * {@link io.flowtree.workstream.Workstream#isDispatchCapable()} default. The flag is set
     * by the call sites that build the agent allowlist (see
     * {@link io.flowtree.jobs.CodingAgentJob#configureMcpBuilder()}) from
     * the workstream the job is running on.
     */
    private boolean dispatchCapable;

    /**
     * Sets the ar-manager HTTP URL for centralized tool access.
     *
     * @param url the ar-manager service URL (e.g., "http://ar-manager:8010")
     */
    public void setArManagerUrl(String url) {
        this.arManagerUrl = url;
    }

    /**
     * Sets the HMAC temporary auth token for ar-manager.
     *
     * @param token the bearer token (e.g., "armt_tmp_...")
     */
    public void setArManagerToken(String token) {
        this.arManagerToken = token;
    }

    /**
     * Sets the pushed-tools configuration JSON. The expected schema is a
     * map keyed by server name with each value carrying {@code url},
     * {@code tools} (array of tool names), and an optional {@code env}
     * map. Servers in this config become stdio entries pointing at
     * {@code ~/.flowtree/tools/mcp/{name}/server.py} in the agent
     * container; the source file is provisioned separately by
     * {@link ManagedToolsDownloader#ensurePushedTools(String)}.
     *
     * @param config the JSON configuration; may be {@code null}
     */
    public void setPushedToolsConfig(String config) {
        this.pushedToolsConfig = config;
    }

    /**
     * Sets the working directory used for discovering project MCP servers.
     *
     * @param workingDirectory the project working directory
     */
    public void setWorkingDirectory(Path workingDirectory) {
        this.workingDirectory = workingDirectory;
    }

    /**
     * Sets the checkouts of the job's dependent repositories, which a job
     * clones beside its working directory.
     *
     * <p>Each checkout is exported to the agent session as the environment
     * variable named after its directory (see
     * {@link #dependentCheckoutVariables()} and
     * {@link #applyAgentEnvironment(Map, String)}), and a server source in the
     * working directory's {@code .mcp.json} may refer to that variable (see
     * {@link #discoverProjectMcpServers()}). That is how a repository built on
     * another one runs MCP servers that ship in the other repository's
     * checkout: its {@code .mcp.json} names the source as
     * {@code ${AR_DEPENDENT_REPO_OWNER_REPO:-../repo}/tools/mcp/name/server.py},
     * which is the job's checkout in a FlowTree session and {@code ../repo}
     * in a developer's own clone.</p>
     *
     * <p>Two different checkouts whose directory names differ only in case
     * or in characters other than letters and digits (for example
     * {@code owner-repo.name} and {@code owner-repo-name}) would be carried
     * by the same variable, so that variable cannot say which checkout it
     * means. It is not exported at all, and a warning names every checkout
     * that claimed it: a declaration that refers to it then falls back to
     * its default, or is left out, instead of reaching whichever checkout
     * happened to be listed last.</p>
     *
     * @param checkouts the path of each dependent repository's checkout;
     *                  {@code null} or empty for none
     */
    public void setDependentCheckouts(List<String> checkouts) {
        Map<String, Set<String>> claims = new LinkedHashMap<>();
        for (String checkout : checkouts == null ? List.<String>of() : checkouts) {
            String directory = Path.of(checkout).getFileName().toString();
            String variable = DEPENDENT_REPO_VARIABLE_PREFIX
                    + directory.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
            claims.computeIfAbsent(variable, name -> new LinkedHashSet<>()).add(checkout);
        }

        Map<String, String> variables = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> claim : claims.entrySet()) {
            if (claim.getValue().size() == 1) {
                variables.put(claim.getKey(), claim.getValue().iterator().next());
            } else {
                warn("Not exporting " + claim.getKey() + ": it would name each of the dependent checkouts "
                        + claim.getValue());
            }
        }
        this.dependentCheckoutVariables = Collections.unmodifiableMap(variables);
    }

    /**
     * Returns the environment variables that carry the job's dependent
     * checkouts into the agent session, one per checkout, each mapped to the
     * checkout's path.
     *
     * <p>A job checks each dependent repository out beside its working
     * directory, in the directory {@link WorkspaceResolver#extractRepoName(String)}
     * names after the clone URL. That name is FlowTree's, not the one a
     * developer's own clone of the repository usually has, so a repository's
     * configuration cannot name the checkout by a relative path that holds in
     * both places; the variable names it instead. The variable is
     * {@link #DEPENDENT_REPO_VARIABLE_PREFIX} followed by the checkout's
     * directory name in upper case, with every character other than a letter
     * or digit replaced by an underscore: the checkout of
     * {@code git@github.com:owner/repo-name.git}, in {@code owner-repo-name},
     * is carried by {@code AR_DEPENDENT_REPO_OWNER_REPO_NAME}. A variable
     * that two different checkouts would share is omitted (see
     * {@link #setDependentCheckouts(List)}).</p>
     *
     * @return the variables, unmodifiable; empty when the job has no
     *         dependent repositories
     */
    public Map<String, String> dependentCheckoutVariables() {
        return dependentCheckoutVariables;
    }

    /**
     * Sets the variables the job adds to the agent session's environment on
     * top of what the session inherits from this process, such as a
     * workstream's configured agent environment. A {@code .mcp.json} server
     * source is expanded against them (see {@link #expandVariables(String)}),
     * so a source that names one of them resolves to the value the agent CLI
     * will see when it starts that server.
     *
     * @param environment the job's session variables; {@code null} or empty
     *                    for none
     */
    public void setSessionEnvironment(Map<String, String> environment) {
        this.sessionEnvironment = environment == null
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(environment));
    }

    /**
     * Sets the Python command used to launch project MCP servers.
     *
     * <p>Defaults to {@code "python3"}. When a managed venv is active,
     * this should be set to the absolute path of the venv's python
     * binary (e.g., {@code ~/.flowtree/venv/bin/python3}).</p>
     *
     * @param pythonCommand the python executable path or name
     */
    public void setPythonCommand(String pythonCommand) {
        this.pythonCommand = pythonCommand;
    }

    /**
     * Sets the dispatch-capable flag. When {@code true}, the
     * {@link #DISPATCH_AR_MANAGER_TOOLS} entries are appended to the
     * agent allowlist at {@link #buildAllowedTools(String)} time —
     * opt-in workstreams (typically orchestrators) gain access to
     * {@code workstream_register} and {@code workstream_update_config}.
     * When {@code false} (the default), the CSV is unchanged from the
     * base allowlist and the dispatch tools remain excluded.
     *
     * <p>Set from {@link io.flowtree.workstream.Workstream#isDispatchCapable()} at the call
     * sites that build the allowlist for an agent job. A
     * {@code false} value does NOT shorten the CSV — the base
     * allowlist is authoritative when dispatch is off; this flag is
     * purely an additive opt-in.</p>
     *
     * @param dispatchCapable {@code true} to grant the dispatch tool
     *                        entries to this agent session,
     *                        {@code false} to use the base allowlist
     */
    public void setDispatchCapable(boolean dispatchCapable) {
        this.dispatchCapable = dispatchCapable;
    }

    /**
     * Returns whether ar-manager should be wired into the agent's MCP
     * configuration, enforcing that a configured ar-manager always carries a
     * token.
     *
     * <p>When {@link #arManagerUrl} is set the agent is expected to reach
     * ar-manager over HTTP, and ar-manager only serves authenticated requests
     * (it refuses tokenless calls). Building a config with a URL but no
     * {@link #arManagerToken} would produce an agent that silently cannot use
     * ar-manager at all — a misconfiguration, not a valid "no ar-manager"
     * state. Fail loudly in that case rather than dropping ar-manager. When no
     * URL is set, ar-manager is simply not deployed for this job and is
     * omitted without error.</p>
     *
     * @return {@code true} when ar-manager is configured (URL and token both
     *         present), {@code false} when no ar-manager URL is set
     * @throws IllegalStateException when an ar-manager URL is set but no token
     *         is available
     */
    boolean arManagerEnabled() {
        boolean hasUrl = arManagerUrl != null && !arManagerUrl.isEmpty();
        if (!hasUrl) {
            return false;
        }
        if (arManagerToken == null || arManagerToken.isEmpty()) {
            throw new IllegalStateException(
                "ar-manager is configured but no auth token was provided; "
                + "refusing to build an MCP configuration without a token.");
        }
        return true;
    }

    /**
     * The servers in the configuration this builder produces that an agent
     * session cannot do its job without.
     *
     * <p>ar-manager is the one: the instruction protocol — status messages,
     * memories, pull-request review tools, alerts — exists only through it.
     * A session it failed to connect to has every one of those instructions
     * silently voided, and the model, finding no {@code mcp__ar-manager__*}
     * tools, substitutes whatever else looks similar. The runner reports any
     * of these that did not connect (see
     * {@link io.flowtree.jobs.agent.AgentRunResult#unavailableRequiredMcpServers()})
     * and the job fails on it rather than keep the session's work. Pushed
     * tool servers (test runner, build validator, ...) are not required:
     * their absence degrades a session, it does not void its instructions.</p>
     *
     * <p>Enforcement is off by default, because the availability detection
     * it rests on does not yet report reliably: sessions whose ar-manager
     * tools were in fact present have been failed by it, which costs more
     * work than the failure mode it guards against. {@code
     * AR_REQUIRE_MCP_SERVERS=enabled} turns it on for an operator who wants
     * it (or a test that exercises it) without a code change; unset, or any
     * value other than {@code enabled}, leaves it off. Turn the default back
     * over once the detection is trustworthy — the machinery downstream of
     * this method is complete and stays under test either way.</p>
     *
     * <p>A configuration error is reported whether or not enforcement is on:
     * a URL without a token raises here exactly as it does in
     * {@link #buildMcpConfig()}, since that is a fact about the
     * configuration, not about this flag.</p>
     *
     * @return the required server names; empty when ar-manager is not
     *         configured or enforcement is off
     */
    public Set<String> requiredServerNames() {
        boolean configured = arManagerEnabled();
        if (!SystemUtils.isEnabled("AR_REQUIRE_MCP_SERVERS").orElse(false)) {
            return Collections.emptySet();
        }
        return configured ? Set.of("ar-manager") : Collections.emptySet();
    }

    /**
     * Builds the JSON MCP configuration string for the {@code --mcp-config} flag.
     *
     * <p>The output has the structure {@code {"mcpServers":{...}}} containing:</p>
     * <ul>
     *   <li><b>ar-manager:</b> HTTP entry with bearer token auth (when URL and token are set)</li>
     *   <li><b>Project servers:</b> discovered from {@code .mcp.json} (skipping
     *       ar-manager to avoid duplication)</li>
     * </ul>
     *
     * @return the MCP configuration JSON string
     * @throws IllegalStateException when an ar-manager URL is configured without a token
     */
    public String buildMcpConfig() {
        String rootHost = System.getenv("FLOWTREE_ROOT_HOST");

        ObjectNode root = mapper.createObjectNode();
        ObjectNode mcpServers = root.putObject("mcpServers");

        // ar-manager: centralized HTTP entry with auth
        if (arManagerEnabled()) {
            String url = arManagerUrl;
            if (rootHost != null && !rootHost.isEmpty()) {
                url = url.replace("0.0.0.0", rootHost);
            }

            ObjectNode managerNode = mcpServers.putObject("ar-manager");
            managerNode.put("type", "http");
            managerNode.put("url", url);

            ObjectNode headersNode = managerNode.putObject("headers");
            headersNode.put("Authorization", "Bearer " + arManagerToken);

            log("ar-manager HTTP entry: " + url);
        }

        // Pushed tools: provisioned to ~/.flowtree/tools/mcp/{name}/server.py
        // by ManagedToolsDownloader and registered here as stdio entries.
        Map<String, JsonNode> pushed = parsePushedConfig();
        String homeDir = System.getProperty("user.home");
        for (Map.Entry<String, JsonNode> entry : pushed.entrySet()) {
            String name = entry.getKey();
            ObjectNode serverNode = mcpServers.putObject(name);
            serverNode.put("command", pythonCommand);
            ArrayNode argsArray = serverNode.putArray("args");
            argsArray.add(homeDir + "/.flowtree/tools/mcp/" + name + "/server.py");
            JsonNode envNode = entry.getValue().get("env");
            if (envNode != null && envNode.isObject()) serverNode.set("env", envNode);
        }

        // Include project MCP servers discovered from .mcp.json (skip
        // anything already covered by a pushed entry above)
        Map<String, ProjectMcpServer> projectServers = discoverProjectMcpServers();
        for (Map.Entry<String, ProjectMcpServer> entry : projectServers.entrySet()) {
            if (pushed.containsKey(entry.getKey())) continue;
            ObjectNode serverNode = mcpServers.putObject(entry.getKey());
            serverNode.put("command", pythonCommand);
            ArrayNode argsArray = serverNode.putArray("args");
            argsArray.add(entry.getValue().source());
            if (!entry.getValue().environment().isEmpty()) {
                ObjectNode envNode = serverNode.putObject("env");
                entry.getValue().environment().forEach(envNode::put);
            }
        }

        try {
            return mapper.writeValueAsString(root);
        } catch (IOException e) {
            warn("Failed to serialize MCP config: " + e.getMessage());
            return "{\"mcpServers\":{}}";
        }
    }

    /**
     * Pattern that a pushed MCP server name must match.
     * Allows only lowercase ASCII letters, digits, and hyphens, with a
     * letter or digit as the first character. This prevents names that
     * contain path separators (e.g. {@code ../evil}) or characters that
     * alter the MCP config JSON or allowed-tools string.
     */
    static final Pattern SAFE_SERVER_NAME = Pattern.compile("^[a-z0-9][a-z0-9-]*$");

    /**
     * Pattern that a pushed MCP tool name must match.
     * Allows only lowercase ASCII letters, digits, and underscores, with a
     * letter or underscore as the first character. This prevents names that
     * contain commas or other characters that could inject entries into the
     * comma-separated {@code --allowedTools} string.
     */
    static final Pattern SAFE_TOOL_NAME = Pattern.compile("^[a-z_][a-z0-9_]*$");

    /**
     * An environment variable reference in a {@code .mcp.json} value:
     * {@code ${NAME}}, or {@code ${NAME:-default}}. Group 1 is the name and
     * group 2 the default, absent in the first form.
     */
    private static final Pattern VARIABLE_REFERENCE =
            Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^}]*))?}");

    /**
     * Returns {@code true} when {@code name} is a safe pushed MCP server name.
     *
     * @param name candidate server name from pushed-tools JSON
     * @return true if the name matches {@link #SAFE_SERVER_NAME}
     */
    static boolean isValidServerName(String name) {
        return name != null && SAFE_SERVER_NAME.matcher(name).matches();
    }

    /**
     * Returns {@code true} when {@code name} is a safe MCP tool name.
     *
     * @param name candidate tool name from pushed-tools JSON
     * @return true if the name matches {@link #SAFE_TOOL_NAME}
     */
    static boolean isValidToolName(String name) {
        return name != null && SAFE_TOOL_NAME.matcher(name).matches();
    }

    /**
     * Parses {@link #pushedToolsConfig} into a server-name → entry map.
     * Returns an empty map when the config is {@code null}, empty, or
     * malformed. Each entry value is the raw {@link JsonNode} for that
     * server (carrying {@code tools}, optional {@code env}, etc.).
     *
     * <p>Server names that do not match {@link #SAFE_SERVER_NAME} are
     * silently skipped to prevent path-traversal attacks when the name is
     * used as a filesystem path segment (see {@link #buildMcpConfig()}).</p>
     *
     * @return parsed pushed-tools map, never {@code null}
     */
    Map<String, JsonNode> parsePushedConfig() {
        Map<String, JsonNode> result = new LinkedHashMap<>();
        if (pushedToolsConfig == null || pushedToolsConfig.isEmpty()) return result;
        try {
            JsonNode root = mapper.readTree(pushedToolsConfig);
            if (!root.isObject()) return result;
            Iterator<String> names = root.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                if (!isValidServerName(name)) {
                    warn("Skipping pushed server with invalid name: " + name);
                    continue;
                }
                JsonNode node = root.get(name);
                if (node != null && node.isObject()) result.put(name, node);
            }
        } catch (IOException e) {
            warn("Failed to parse pushedToolsConfig: " + e.getMessage());
        }
        return result;
    }

    /**
     * Builds the comma-separated allowed tools list for the
     * {@code --allowedTools} flag.
     *
     * <p>Starting with the provided base tools string, this method appends:</p>
     * <ul>
     *   <li>ar-manager tools (when URL and token are configured)</li>
     *   <li>Dispatch / orchestration tools (when {@link #dispatchCapable}
     *       is {@code true} and ar-manager is configured). The dispatch
     *       tools are a small subset of the base exclusion set —
     *       currently {@code workstream_register} and
     *       {@code workstream_update_config} — re-added at CSV-assembly
     *       time so opt-in workstreams (typically orchestrators) can
     *       register and update child workstreams. The exclusion set is
     *       the BASE default; this conditional append is the opt-in
     *       override. Destructive admin tools remain excluded
     *       regardless of the flag.</li>
     *   <li>Tools from discovered project servers</li>
     * </ul>
     *
     * @param baseTools the base comma-separated tools string (e.g., "Read,Edit,Bash")
     * @return the complete comma-separated allowed tools string
     */
    public String buildAllowedTools(String baseTools) {
        StringBuilder sb = new StringBuilder(baseTools);

        // Add ar-manager tools when configured
        if (arManagerEnabled()) {
            sb.append(",").append(AR_MANAGER_TOOLS);
            log("Added ar-manager tools");

            // Dispatch / orchestration tools: re-added from the base
            // exclusion set when the workstream is dispatchCapable. This
            // is the per-workstream override; the base exclusion set
            // remains the default for every other workstream. The
            // disjointness invariants in McpConfigBuilderTest
            // (allowlistCoversEveryArManagerTool and
            // allowlistAndExclusionsAreDisjoint) classify tools into
            // one of two sets at compile time, and they continue to
            // pass because the conditional append happens at
            // buildAllowedTools time, not at the classification step.
            // The controller's dispatchCapable check is the backstop
            // for either harness.
            if (dispatchCapable) {
                for (String name : DISPATCH_AR_MANAGER_TOOLS) {
                    sb.append(",mcp__ar-manager__").append(name);
                }
                log("Added dispatch tools (dispatchCapable=true)");
            }
        }

        // Pushed-tool tools: tool names are listed verbatim in the JSON.
        // Both the server name and the tool name are validated before being
        // appended so a malformed pushed config cannot inject entries into
        // the --allowedTools string (server names are already validated in
        // parsePushedConfig; tool names are validated here).
        Map<String, JsonNode> pushed = parsePushedConfig();
        for (Map.Entry<String, JsonNode> entry : pushed.entrySet()) {
            JsonNode toolsNode = entry.getValue().get("tools");
            if (toolsNode == null || !toolsNode.isArray()) continue;
            int count = 0;
            for (JsonNode tn : toolsNode) {
                if (tn.isTextual()) {
                    String toolName = tn.asText();
                    if (!isValidToolName(toolName)) {
                        warn("Skipping pushed tool with invalid name: " + toolName);
                        continue;
                    }
                    sb.append(",mcp__").append(entry.getKey()).append("__").append(toolName);
                    count++;
                }
            }
            log("Added " + count + " tool(s) from pushed server " + entry.getKey());
        }

        // Discover and include tools from project MCP servers
        Path workDir = resolveWorkingDirectory();
        Map<String, ProjectMcpServer> projectServers = discoverProjectMcpServers();
        for (Map.Entry<String, ProjectMcpServer> entry : projectServers.entrySet()) {
            String serverName = entry.getKey();
            if (pushed.containsKey(serverName)) continue;
            Path serverFile = workDir.resolve(entry.getValue().source());
            List<String> tools = discoverToolNames(serverFile);
            for (String tool : tools) {
                sb.append(",mcp__").append(serverName).append("__").append(tool);
            }
            if (!tools.isEmpty()) {
                log("Discovered " + tools.size() + " tools from " + serverName);
            }
        }

        return sb.toString();
    }

    /**
     * Injects environment variables consumed by in-container MCP helpers
     * (notably {@code ar-secrets}) onto the agent {@link ProcessBuilder}'s
     * environment map. Sets {@code AR_WORKSTREAM_URL},
     * {@code AR_CONTROLLER_URL}, {@code AR_WORKSTREAM_ID}, and
     * {@code AR_MANAGER_TOKEN} when their source values are non-empty, and
     * {@code MCP_TOOL_TIMEOUT} unless the caller already set one.
     *
     * <p>{@code MCP_TOOL_TIMEOUT} is the Claude Code ceiling on a single tool
     * call, in milliseconds. The CLI's default is sized for an interactive
     * session and is shorter than the longest legitimate wait a job makes —
     * {@code await_message} may block for up to its own cap (25 minutes) so a
     * collaborating agent is not woken every few seconds. The value here is
     * {@link #MCP_TOOL_TIMEOUT_MILLIS}, which covers that cap with margin.</p>
     *
     * <p>Each of the job's dependent checkouts is set as its
     * {@link #dependentCheckoutVariables() variable}, replacing any value the
     * caller's map already holds, since only the harness knows where this
     * session's checkout is. These are the values a {@code .mcp.json} server
     * source is expanded with, so the agent CLI, which expands the same
     * references when it reads {@code .mcp.json} itself, resolves them to the
     * same checkout.</p>
     *
     * @param env    the mutable environment map (typically
     *               {@code pb.environment()})
     * @param wsUrl  the resolved workstream URL with placeholders replaced;
     *               may be {@code null} or empty
     */
    public void applyAgentEnvironment(Map<String, String> env, String wsUrl) {
        env.putIfAbsent("MCP_TOOL_TIMEOUT", String.valueOf(MCP_TOOL_TIMEOUT_MILLIS));
        env.putAll(dependentCheckoutVariables());
        if (wsUrl != null && !wsUrl.isEmpty()) {
            env.put("AR_WORKSTREAM_URL", wsUrl);
            String base = DeduplicationSpawner.extractControllerBaseUrl(wsUrl);
            if (base != null) env.put("AR_CONTROLLER_URL", base);
            String wid = DeduplicationSpawner.extractWorkstreamId(wsUrl);
            if (wid != null) env.put("AR_WORKSTREAM_ID", wid);
        }
        if (arManagerToken != null && !arManagerToken.isEmpty()) {
            env.put("AR_MANAGER_TOKEN", arManagerToken);
        }
    }

    /**
     * Discovers MCP servers defined in the project's {@code .mcp.json} file
     * and cross-references with {@code .claude/settings.json} to determine
     * which servers are enabled.
     *
     * <p>The {@code ar-manager} server is always excluded from discovery
     * since it is handled separately as a centralized HTTP service.</p>
     *
     * <p>A server's source may refer to environment variables in the two
     * forms {@code .mcp.json} supports, {@code ${NAME}} and
     * {@code ${NAME:-default}}, which {@link #expandVariables(String)}
     * expands. A source that names one of the job's
     * {@link #dependentCheckoutVariables() dependent checkout variables}
     * therefore resolves to the job's checkout of that repository, which is
     * how a repository runs servers shipped by a repository it depends on. A
     * source that refers to a variable that is neither set nor given a
     * default cannot be located, so its server is left out with a warning. A
     * source with no reference is used exactly as written.</p>
     *
     * <p>A server's {@code env} object is carried along with its variables
     * expanded the same way, so the environment the repository declares for
     * a server (the {@code PYTHONPATH} that puts a launch gate in front of
     * it, say) is the one the agent session starts it with. A server whose
     * environment refers to a variable that is neither set nor given a
     * default is left out with a warning, like one whose source does.</p>
     *
     * @return map of server name to its source and environment; the source is
     *         relative to the working directory as written, or absolute when
     *         the expansion of a variable made it so
     */
    Map<String, ProjectMcpServer> discoverProjectMcpServers() {
        Map<String, ProjectMcpServer> servers = new LinkedHashMap<>();
        Path workDir = resolveWorkingDirectory();

        Path mcpJson = workDir.resolve(".mcp.json");
        if (!Files.exists(mcpJson)) return servers;

        Map<String, JsonNode> allServers = parseMcpJson(mcpJson);
        if (allServers.isEmpty()) return servers;

        List<String> enabled = parseEnabledServers(workDir.resolve(".claude/settings.json"));

        for (Map.Entry<String, JsonNode> entry : allServers.entrySet()) {
            String name = entry.getKey();
            // ar-manager is centralized — skip it in project discovery
            if ("ar-manager".equals(name)) continue;
            if (enabled.isEmpty() || enabled.contains(name)) {
                String declared = entry.getValue().get("args").get(0).asText();
                String source = expandVariables(declared);
                if (source == null) {
                    warn("Skipping project MCP server " + name + ": its source " + declared
                            + " refers to an environment variable that is not set and has no default");
                    continue;
                }
                Map<String, String> environment = expandEnvironment(name, entry.getValue().get("env"));
                if (environment == null) continue;
                servers.put(name, new ProjectMcpServer(source, environment));
            }
        }

        return servers;
    }

    /**
     * Expands each value of a {@code .mcp.json} server's {@code env} object
     * with {@link #expandVariables(String)}.
     *
     * @param name the server name, for the warning
     * @param env  the server's {@code env} node; {@code null} or a non-object
     *             means no environment
     * @return the expanded environment, empty when none is declared, or
     *         {@code null} when a value refers to a variable that is unset
     *         and has no default
     */
    private Map<String, String> expandEnvironment(String name, JsonNode env) {
        Map<String, String> environment = new LinkedHashMap<>();
        if (env == null || !env.isObject()) return environment;
        Iterator<Map.Entry<String, JsonNode>> fields = env.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String value = expandVariables(field.getValue().asText());
            if (value == null) {
                warn("Skipping project MCP server " + name + ": its environment variable "
                        + field.getKey() + " refers to a variable that is not set and has no default");
                return null;
            }
            environment.put(field.getKey(), value);
        }
        return environment;
    }

    /**
     * A project MCP server as {@code .mcp.json} declares it, with its
     * variables expanded.
     *
     * @param source      the Python source file path
     * @param environment the environment variables to start it with
     */
    record ProjectMcpServer(String source, Map<String, String> environment) {
    }

    /**
     * Expands the environment variable references in a {@code .mcp.json}
     * value against the variables the agent session sees: this process's
     * environment, which the session inherits, overlaid with the job's
     * {@link #setSessionEnvironment(Map) session variables} and then with its
     * {@link #dependentCheckoutVariables() dependent checkout variables},
     * the same order in which the session's environment is assembled before
     * {@link #applyAgentEnvironment(Map, String)} sets the latter.
     *
     * <p>{@code ${NAME}} is replaced by the value of {@code NAME}, and
     * {@code ${NAME:-default}} by that value or, when {@code NAME} is unset
     * or empty, by {@code default}. Every other character is kept as
     * written, so a value with no reference is returned unchanged.</p>
     *
     * @param value the value as written in {@code .mcp.json}
     * @return the expanded value, or {@code null} when a reference without a
     *         default names a variable that is unset or empty
     */
    String expandVariables(String value) {
        Map<String, String> environment = new LinkedHashMap<>(System.getenv());
        environment.putAll(sessionEnvironment);
        environment.putAll(dependentCheckoutVariables());
        Matcher reference = VARIABLE_REFERENCE.matcher(value);
        StringBuilder expanded = new StringBuilder();
        while (reference.find()) {
            String resolved = environment.get(reference.group(1));
            if (resolved == null || resolved.isEmpty()) resolved = reference.group(2);
            if (resolved == null) return null;
            reference.appendReplacement(expanded, Matcher.quoteReplacement(resolved));
        }
        reference.appendTail(expanded);
        return expanded.toString();
    }

    /**
     * Delegates tool name discovery to {@link McpToolDiscovery#discoverToolNames(Path)}.
     *
     * @param serverFile path to the Python server source file
     * @return list of tool function names
     */
    List<String> discoverToolNames(Path serverFile) {
        return McpToolDiscovery.discoverToolNames(serverFile);
    }

    /**
     * Parses {@code .mcp.json} to extract the declaration of each server whose
     * first argument names its Python source file, using Jackson
     * {@link ObjectMapper}.
     *
     * @param mcpJsonPath path to the {@code .mcp.json} file
     * @return map of server name to its declaration node
     */
    private Map<String, JsonNode> parseMcpJson(Path mcpJsonPath) {
        Map<String, JsonNode> result = new LinkedHashMap<>();
        try {
            JsonNode root = mapper.readTree(Files.readString(mcpJsonPath, StandardCharsets.UTF_8));
            JsonNode mcpServers = root.get("mcpServers");
            if (mcpServers == null || !mcpServers.isObject()) return result;

            Iterator<String> fieldNames = mcpServers.fieldNames();
            while (fieldNames.hasNext()) {
                String serverName = fieldNames.next();
                JsonNode serverNode = mcpServers.get(serverName);
                if (serverNode == null || !serverNode.isObject()) continue;

                JsonNode argsNode = serverNode.get("args");
                if (argsNode == null || !argsNode.isArray() || argsNode.isEmpty()) continue;

                JsonNode firstArg = argsNode.get(0);
                if (firstArg != null && firstArg.isTextual()) {
                    result.put(serverName, serverNode);
                }
            }
        } catch (IOException e) {
            warn("Failed to read .mcp.json: " + e.getMessage());
        }
        return result;
    }

    /**
     * Parses {@code .claude/settings.json} to extract the list of
     * enabled MCP servers from the {@code enabledMcpjsonServers} field.
     *
     * @param settingsPath path to the {@code .claude/settings.json} file
     * @return list of enabled server names, or empty list if file doesn't exist
     */
    private List<String> parseEnabledServers(Path settingsPath) {
        List<String> enabled = new ArrayList<>();
        if (!Files.exists(settingsPath)) return enabled;

        try {
            JsonNode root = mapper.readTree(Files.readString(settingsPath, StandardCharsets.UTF_8));
            JsonNode enabledNode = root.get("enabledMcpjsonServers");
            if (enabledNode == null || !enabledNode.isArray()) return enabled;

            for (JsonNode entry : enabledNode) {
                if (entry.isTextual()) {
                    enabled.add(entry.asText());
                }
            }
        } catch (IOException e) {
            warn("Failed to read settings.json: " + e.getMessage());
        }
        return enabled;
    }

    /**
     * Resolves the working directory, falling back to the current directory
     * if none was explicitly set.
     *
     * @return the resolved working directory path
     */
    private Path resolveWorkingDirectory() {
        if (workingDirectory != null) {
            return workingDirectory;
        }
        return Path.of(System.getProperty("user.dir"));
    }
}
