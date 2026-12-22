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

import io.flowtree.JsonFieldExtractor;
import io.flowtree.job.AbstractJobFactory;
import io.flowtree.job.Job;
import io.flowtree.job.JobFactory;
import io.flowtree.jobs.agent.AgentRunnerRegistry;
import io.flowtree.jobs.agent.Phase;
import io.flowtree.jobs.agent.PhaseConfig;
import io.flowtree.jobs.agent.PhaseConfigBundle;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.util.KeyUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Factory for producing {@link CodingAgentJob} instances from a list of prompts.
 *
 * <p>Each prompt becomes a separate job, allowing the Flowtree system to
 * distribute prompts across multiple nodes. When a node finishes a prompt,
 * it becomes idle and can pick up the next job.</p>
 *
 * <p>All configuration (target branch, git credentials, tool list, etc.) is
 * stored in the inherited {@link AbstractJobFactory} properties map so that
 * the factory survives wire serialization and deserialization unchanged.</p>
 *
 * <p>For backward source compatibility, {@link CodingAgentJob} publishes
 * {@code CodingAgentJob.Factory} as a thin subclass of this class.</p>
 *
 * @author Michael Murray
 * @see CodingAgentJob
 */
public class CodingAgentJobFactory extends AbstractJobFactory implements ConsoleFeatures {

    /** Cached decoded list of prompts; populated lazily from the serialized properties. */
    private List<String> prompts;

    /** Short human-readable description for jobs created by this factory. */
    private String description;

    /** Index of the next prompt to be dispatched as a job. */
    private int index;

    /** Comma-separated list of tools Claude Code is permitted to invoke. */
    private String allowedTools = CodingAgentJob.DEFAULT_TOOLS;

    /**
     * The turn and spend caps, wall-clock ceiling and silence budget given to
     * each job; see {@link JobResourceLimits}.
     */
    private final JobResourceLimits resourceLimits = new JobResourceLimits(this::set);

    /** HTTP base URL of the ar-manager service, or {@code null} if not configured. */
    private String arManagerUrl;

    /** Bearer token for authenticating against the ar-manager service. */
    private String arManagerToken;


    /**
     * JSON describing pushed MCP tools the controller is serving for this
     * job (always includes ar-secrets; may include additional operator
     * declarations). Format matches {@code FlowTreeController.getPushedToolsConfig()}.
     */
    private String pushedToolsConfig;

    /** JSON object of per-workstream env vars set on the agent subprocess; may be {@code null}. */
    private String agentEnvJson;

    /** Optional planning document text to inject into the Claude Code system prompt. */
    private String planningDocument;

    /**
     * Deduplication mode applied to jobs created by this factory.
     * Defaults to {@link CodingAgentJob#DEDUP_NONE} (disabled).
     * Opt in by passing {@link CodingAgentJob#DEDUP_LOCAL} or
     * {@link CodingAgentJob#DEDUP_SPAWN} when submitting a job.
     */
    private String deduplicationMode = CodingAgentJob.DEDUP_NONE;

    /**
     * Per-job cap on deduplication passes propagated to jobs created by this factory.
     * Defaults to {@link CodingAgentJob#DEFAULT_MAX_DEDUP_PASSES}.
     */
    private int maxDeduplicationPasses = CodingAgentJob.DEFAULT_MAX_DEDUP_PASSES;

    /**
     * When {@code true}, jobs created by this factory activate the Maven
     * dependency protection rule, blocking {@code <dependency>} changes in
     * {@code pom.xml} files.
     */
    private boolean enforceMavenDependencies;

    /**
     * When {@code true}, jobs created by this factory activate the organizational
     * placement rule, prompting the agent to verify that new files are placed at the
     * appropriate level of the module hierarchy.
     * Defaults to {@code false}; opt in via {@code enforceOrganizationalPlacement=true}
     * on the submit request, or by calling
     * {@link #setEnforceOrganizationalPlacement(boolean)} directly.
     */
    private boolean enforceOrganizationalPlacement = false;

    /**
     * When {@code true} (the default), jobs created by this factory activate the
     * {@link ObjectOrientedDesignRule} (only while review is also enabled). The
     * risk gate keeps the review cheap by spending a session only on changed
     * classes whose design the gate flags. Switch it off per job via
     * {@code objectOrientedReviewEnabled=false} on the submit request, or by
     * calling {@link #setObjectOrientedReviewEnabled(boolean)} directly.
     */
    private boolean objectOrientedReviewEnabled = true;

    /**
     * When {@code true}, jobs created by this factory launch the agent
     * subprocess inside a tmux session (a real controlling tty) instead of a
     * direct child process. Defaults to {@code false}; the runner additionally
     * honours the {@code AR_AGENT_USE_TMUX} environment variable, so either
     * source enabling tmux is sufficient.
     */
    private boolean useTmux = false;

    /**
     * When {@code true} (the default), jobs created by this factory activate the
     * {@link ReviewRule} (second-pass sanity check by a separate runner).
     */
    private boolean reviewEnabled = true;

    /**
     * When {@code true}, jobs created by this factory activate the retrospective
     * phase — a post-work session that analyzes the primary transcript for
     * tool-use and context-efficiency improvement opportunities. Defaults to
     * {@code false}; opt in per-job.
     */
    private boolean retrospectiveEnabled = false;

    /**
     * When {@code true}, jobs created by this factory activate the falsification
     * phase — a post-primary session that extracts load-bearing behavioural
     * claims and bounces the job back to primary when captured evidence refutes
     * one. Defaults to {@code false}; opt in per-job.
     */
    private boolean falsificationEnabled = false;

    /**
     * When {@code true}, jobs created by this factory work with a peer rather
     * than alone: the agent announces readiness, then waits for instructions on
     * the workstream's conversation and acts on them until told to stop.
     * Defaults to {@code false}; opt in per-job.
     */
    private boolean collaborative = false;

    /**
     * Controller-signed operator grants (the sensitive-file bypass and any
     * accepted merge resolutions) propagated to jobs created by this factory.
     * The same type backs {@link CodingAgentJob}; constructed with
     * {@link #set(String, String)} as its property sink so every mutation
     * travels to the worker.
     */
    private final OperatorGrants operatorGrants = new OperatorGrants(this::set);

    /**
     * Per-job cap on review passes propagated to jobs created by this factory.
     * Defaults to {@link CodingAgentJob#DEFAULT_MAX_REVIEW_PASSES}.
     */
    private int maxReviewPasses = CodingAgentJob.DEFAULT_MAX_REVIEW_PASSES;

    /**
     * Post-completion verification command propagated to jobs created by this
     * factory. The same type backs {@link CodingAgentJob}; constructed with
     * {@link #set(String, String)} as its property sink so every mutation
     * travels to the worker.
     */
    private final PostCompletionConfig postCompletion = new PostCompletionConfig(this::set);

    /**
     * Change requirement propagated to jobs created by this factory. The same
     * type backs {@link CodingAgentJob}; constructed with {@link #set(String, String)}
     * as its property sink so every mutation travels to the worker.
     */
    private final EnforceChangesConfig enforceChanges = new EnforceChangesConfig(this::set);

    /**
     * Runner and per-phase model configuration propagated to jobs created by
     * this factory. The same type backs {@link CodingAgentJob}, so a factory
     * and the jobs it creates agree on runner resolution by construction
     * rather than by two implementations staying in step.
     *
     * <p>Constructed with {@link #set(String, String)} as its property sink so
     * that every mutation is mirrored into the serialized property store and
     * travels to the worker.</p>
     */
    private final PhaseRunnerConfig phaseRunners = new PhaseRunnerConfig(this::set);

    /**
     * Default constructor for deserialization.
     */
    public CodingAgentJobFactory() {
        super(KeyUtils.generateKey());
        declareUnencodedKey("dedupMode");
        // Persist taskId in properties so it survives wire serialization.
        // AbstractJobFactory.encode() does NOT serialize the taskId field,
        // so without this the deserialized factory would get a new random ID.
        set("factoryTaskId", super.getTaskId());

        // Store default for pushToOrigin so isPushToOrigin() returns true
        // even before setPushToOrigin() is explicitly called.
        set("push", String.valueOf(true));
    }

    /**
     * Returns the stable task identifier for this factory. The ID is
     * persisted in the serialized properties map so that it survives
     * wire serialisation and deserialisation.
     *
     * @return the factory's task ID
     */
    @Override
    public String getTaskId() {
        String stored = get("factoryTaskId");
        return stored != null ? stored : super.getTaskId();
    }

    /**
     * Creates a factory with the specified prompts.
     *
     * @param prompts the prompts to process
     */
    public CodingAgentJobFactory(String... prompts) {
        this();
        if (prompts.length > 0) {
            setPrompts(prompts);
        }
    }

    /**
     * Creates a factory with the specified prompts list.
     * Use this when you have an existing list of prompts.
     *
     * @param prompts the list of prompts to process
     */
    public CodingAgentJobFactory(List<String> prompts) {
        this();
        setPrompts(prompts.toArray(new String[0]));
    }

    /**
     * Sets the list of prompts for this factory by encoding and persisting
     * them to the serialized properties map.
     *
     * @param prompts  the prompts to encode and store
     */
    public void setPrompts(String... prompts) {
        String code = String.join(CodingAgentJob.PROMPT_SEPARATOR, prompts);
        set("prompts", GitManagedJob.base64Encode(code));
    }

    /**
     * Returns the list of prompts configured for this factory, decoding
     * them from the serialized properties map on the first access.
     *
     * @return the list of prompts; never {@code null}
     */
    public List<String> getPrompts() {
        if (prompts == null) {
            String code = GitManagedJob.base64Decode(get("prompts"));
            prompts = code == null ? new ArrayList<>()
                    : new ArrayList<>(List.of(code.split(CodingAgentJob.PROMPT_SEPARATOR)));
        }
        return prompts;
    }

    /**
     * Returns the short description for jobs created by this factory.
     */
    public String getDescription() {
        if (description == null) {
            description = GitManagedJob.base64Decode(get("desc"));
        }
        return description;
    }

    /**
     * Sets a short human-readable description for jobs created by this factory.
     *
     * @param description a concise label (e.g., "Resolve test failures")
     */
    public void setDescription(String description) {
        this.description = description;
        set("desc", GitManagedJob.base64Encode(description));
    }

    /**
     * Returns the short label used for this factory's jobs in submission
     * notifications: the description when one is set, otherwise the prompt
     * itself when it is at most 80 characters, otherwise its character count.
     *
     * @return the display summary; never {@code null}
     */
    public String getDisplaySummary() {
        String desc = getDescription();
        if (desc != null && !desc.isEmpty()) return desc;
        if (getPrompts().isEmpty()) return "(no prompt)";
        String prompt = String.join("\n", getPrompts());
        return prompt.length() <= 80 ? prompt : String.format("%,d character prompt", prompt.length());
    }

    /**
     * Returns the comma-separated list of tools Claude Code is permitted to invoke.
     *
     * @return the allowed tools string
     */
    public String getAllowedTools() {
        return allowedTools;
    }

    /**
     * Sets the comma-separated list of tools Claude Code is permitted to invoke.
     *
     * @param allowedTools  the tool names, comma-separated
     */
    public void setAllowedTools(String allowedTools) {
        this.allowedTools = allowedTools;
        set("tools", allowedTools);
    }

    /**
     * Returns the working directory for jobs created by this factory.
     * Reads from the serialized properties map, using the same key
     * and encoding as {@link GitManagedJob}.
     */
    public String getWorkingDirectory() {
        return GitManagedJob.base64Decode(get("workDir"));
    }

    /**
     * Sets the working directory for jobs created by this factory.
     *
     * @param workingDirectory  absolute path to the working directory
     */
    public void setWorkingDirectory(String workingDirectory) {
        set("workDir", GitManagedJob.base64Encode(workingDirectory));
    }

    /**
     * Returns the git repository URL for automatic checkout.
     */
    public String getRepoUrl() {
        return GitManagedJob.base64Decode(get("repoUrl"));
    }

    /**
     * Sets the git repository URL. When set, the agent will clone
     * this repo if no working directory is specified.
     *
     * @param repoUrl the git clone URL
     */
    public void setRepoUrl(String repoUrl) {
        set("repoUrl", GitManagedJob.base64Encode(repoUrl));
    }

    /**
     * Returns the default workspace path for repo checkouts.
     */
    public String getDefaultWorkspacePath() {
        return GitManagedJob.base64Decode(get("defaultWsPath"));
    }

    /**
     * Sets the default workspace path for repo checkouts.
     *
     * @param defaultWorkspacePath the absolute path for repo checkouts
     */
    public void setDefaultWorkspacePath(String defaultWorkspacePath) {
        set("defaultWsPath", GitManagedJob.base64Encode(defaultWorkspacePath));
    }

    /**
     * Returns the maximum number of agentic turns Claude Code may take per job.
     *
     * @return the turn limit
     */
    public int getMaxTurns() {
        return resourceLimits.getMaxTurns();
    }

    /**
     * Sets the maximum number of agentic turns Claude Code may take per job.
     *
     * @param maxTurns  the turn limit
     */
    public void setMaxTurns(int maxTurns) {
        resourceLimits.setMaxTurns(maxTurns);
    }

    /**
     * Returns the maximum spend budget per job in US dollars.
     *
     * @return the budget cap in USD
     */
    public double getMaxBudgetUsd() {
        return resourceLimits.getMaxBudgetUsd();
    }

    /**
     * Sets the maximum spend budget per job in US dollars.
     *
     * @param maxBudgetUsd  the budget cap in USD; negative values disable the limit
     */
    public void setMaxBudgetUsd(double maxBudgetUsd) {
        resourceLimits.setMaxBudgetUsd(maxBudgetUsd);
    }

    /**
     * Returns the target branch for git operations.
     */
    public String getTargetBranch() {
        return GitManagedJob.base64Decode(get("branch"));
    }

    /**
     * Sets the target branch for git operations.
     * When set, each job will commit and push its changes to this branch.
     *
     * @param targetBranch the branch name (e.g., "feature/my-work")
     */
    public void setTargetBranch(String targetBranch) {
        set("branch", GitManagedJob.base64Encode(targetBranch));
    }

    /**
     * Returns the base branch for new branch creation.
     */
    public String getBaseBranch() {
        return GitManagedJob.base64Decode(get("baseBranch"));
    }

    /**
     * Sets the base branch used as the starting point when the target
     * branch does not yet exist. Defaults to {@code "master"}.
     *
     * @param baseBranch the branch name to base new branches on
     */
    public void setBaseBranch(String baseBranch) {
        set("baseBranch", GitManagedJob.base64Encode(baseBranch));
    }

    /**
     * Returns whether to push commits to origin. Defaults to {@code true}.
     */
    public boolean isPushToOrigin() {
        return Boolean.parseBoolean(get("push"));
    }

    /**
     * Sets whether jobs produced by this factory should push their commits
     * to the remote origin.
     *
     * @param pushToOrigin  {@code true} to push, {@code false} to commit locally only
     */
    public void setPushToOrigin(boolean pushToOrigin) {
        set("push", String.valueOf(pushToOrigin));
    }

    /**
     * Returns the git user name for commits.
     */
    public String getGitUserName() {
        return GitManagedJob.base64Decode(get("gitUserName"));
    }

    /**
     * Sets the git user name for commits made by jobs from this factory.
     *
     * @param gitUserName the name to use in git commits
     */
    public void setGitUserName(String gitUserName) {
        set("gitUserName", GitManagedJob.base64Encode(gitUserName));
    }

    /**
     * Returns the git user email for commits.
     */
    public String getGitUserEmail() {
        return GitManagedJob.base64Decode(get("gitUserEmail"));
    }

    /**
     * Sets the git user email for commits made by jobs from this factory.
     *
     * @param gitUserEmail the email to use in git commits
     */
    public void setGitUserEmail(String gitUserEmail) {
        set("gitUserEmail", GitManagedJob.base64Encode(gitUserEmail));
    }

    /**
     * Returns the workstream URL for jobs created by this factory.
     */
    public String getWorkstreamUrl() {
        return GitManagedJob.base64Decode(get("workstreamUrl"));
    }

    /**
     * Sets the workstream URL for jobs created by this factory.
     * This single URL is used for both status reporting and
     * messaging (by appending {@code /messages}).
     *
     * @param workstreamUrl the controller URL for the workstream
     */
    public void setWorkstreamUrl(String workstreamUrl) {
        set("workstreamUrl", GitManagedJob.base64Encode(workstreamUrl));
    }

    /**
     * Returns the ar-manager HTTP URL.
     */
    public String getArManagerUrl() {
        return arManagerUrl;
    }

    /**
     * Sets the ar-manager HTTP URL for agent jobs.
     *
     * @param arManagerUrl the ar-manager service URL
     */
    public void setArManagerUrl(String arManagerUrl) {
        this.arManagerUrl = arManagerUrl;
        set("arManagerUrl", GitManagedJob.base64Encode(arManagerUrl));
    }

    /**
     * Returns the ar-manager auth token.
     */
    public String getArManagerToken() {
        return arManagerToken;
    }

    /**
     * Sets the HMAC temporary auth token for ar-manager.
     *
     * @param arManagerToken the bearer token
     */
    public void setArManagerToken(String arManagerToken) {
        this.arManagerToken = arManagerToken;
        set("arManagerToken", GitManagedJob.base64Encode(arManagerToken));
    }

    /**
     * Sets the dispatch-capable flag. Sourced from the workstream's
     * {@link io.flowtree.workstream.Workstream#isDispatchCapable()} at
     * the call sites that build the factory. The flag is purely a
     * harness-CSV switch; the controller-side check is the real
     * backstop for either harness.
     *
     * <p>The value is stored in the inherited {@link AbstractJobFactory}
     * properties map (not a plain field) so that it survives the
     * {@link #encode()} / {@link #set(String, String)} wire round-trip
     * used to ship the factory to a remote agent node. A plain field
     * would be silently dropped on serialization, leaving the
     * reconstructed factory — and the job it builds — non-dispatch.</p>
     *
     * @param dispatchCapable {@code true} to grant the workstream's
     *                        dispatch tools to this agent
     */
    public void setDispatchCapable(boolean dispatchCapable) {
        set("dispatchCapable", String.valueOf(dispatchCapable));
    }

    /**
     * Returns whether this factory's workstream is dispatch-capable.
     * Reads from the inherited properties map so the value reflects a
     * wire-deserialized factory as well as one configured in-process.
     *
     * @return {@code true} when the dispatch tools should be granted
     * @see #setDispatchCapable(boolean)
     */
    public boolean isDispatchCapable() {
        return "true".equals(get("dispatchCapable"));
    }

    /**
     * Grants this factory's jobs the agent-runtime permission-prompt bypass,
     * so their sessions may write the files the runtime reserves for a human
     * to approve — its own configuration and hooks, environment files,
     * credentials.
     *
     * <p>Set by the controller at submission time from the workstream's own
     * policy ({@link io.flowtree.workstream.Workstream#permitsAgentPermissionBypass(String)}),
     * never by the agent. Stored in the inherited {@link AbstractJobFactory}
     * properties map for the same reason as {@code dispatchCapable}: a plain
     * field is dropped on the wire round-trip that ships a factory to a remote
     * agent node.</p>
     *
     * @param bypassAgentPermissionPrompts {@code true} to grant the bypass
     */
    public void setBypassAgentPermissionPrompts(boolean bypassAgentPermissionPrompts) {
        set("bypassAgentPermissionPrompts", String.valueOf(bypassAgentPermissionPrompts));
    }

    /**
     * Returns whether this factory's jobs carry the permission-prompt bypass.
     *
     * @return {@code true} when the bypass should be granted
     * @see #setBypassAgentPermissionPrompts(boolean)
     */
    public boolean isBypassAgentPermissionPrompts() {
        return "true".equals(get("bypassAgentPermissionPrompts"));
    }

    /**
     * Returns the pushed-tools configuration JSON. May be {@code null}.
     */
    public String getPushedToolsConfig() {
        return pushedToolsConfig;
    }

    /**
     * Sets the pushed-tools configuration JSON. The same string is later
     * forwarded to each created job so it can drive both
     * {@link ManagedToolsDownloader#ensurePushedTools(String)} and
     * {@link McpConfigBuilder#setPushedToolsConfig(String)}.
     *
     * @param pushedToolsConfig the JSON configuration; may be {@code null}
     */
    public void setPushedToolsConfig(String pushedToolsConfig) {
        this.pushedToolsConfig = pushedToolsConfig;
        set("pushedToolsConfig", GitManagedJob.base64Encode(pushedToolsConfig));
    }

    /**
     * Sets per-workstream environment variables to apply to the agent
     * subprocess of each created job. Serialized as a JSON object so it
     * survives wire encode/decode; propagated to the job at build time.
     *
     * @param agentEnv environment variable map; {@code null} or empty clears it
     */
    public void setAgentEnv(Map<String, String> agentEnv) {
        if (agentEnv == null || agentEnv.isEmpty()) {
            this.agentEnvJson = null;
            set("agentEnv", null);
            return;
        }
        this.agentEnvJson = JsonFieldExtractor.toJsonObject(agentEnv);
        set("agentEnv", GitManagedJob.base64Encode(this.agentEnvJson));
    }

    /**
     * Returns the planning document path for jobs.
     */
    public String getPlanningDocument() {
        return planningDocument;
    }

    /**
     * Sets the planning document path for jobs created by this factory.
     *
     * @param planningDocument path relative to the working directory
     */
    public void setPlanningDocument(String planningDocument) {
        this.planningDocument = planningDocument;
        set("planDoc", GitManagedJob.base64Encode(planningDocument));
    }

    /**
     * Returns whether test file protection is enabled for jobs.
     */
    public boolean isProtectTestFiles() {
        return "true".equals(get("protectTests"));
    }

    /**
     * Sets whether to protect test files that exist on the base branch.
     *
     * @param protectTestFiles true to block staging of existing test/CI files
     */
    public void setProtectTestFiles(boolean protectTestFiles) {
        set("protectTests", String.valueOf(protectTestFiles));
    }

    /**
     * Returns whether jobs created by this factory must produce a change.
     * A job that leaves none is re-run up to {@link #getMaxEnforceChangesRetries()}
     * times, and is reported DEGRADED if it still commits nothing.
     */
    public boolean isEnforceChanges() {
        return enforceChanges.isEnabled();
    }

    /**
     * Sets whether jobs created by this factory must produce a change.
     *
     * @param enforceChanges true to require a change for completion
     */
    public void setEnforceChanges(boolean enforceChanges) {
        this.enforceChanges.setEnabled(enforceChanges);
    }

    /**
     * Returns the whole-job cap on enforce-changes re-runs for jobs created by
     * this factory.
     *
     * @return the re-run cap; defaults to {@link CodingAgentJob#DEFAULT_MAX_RULE_RETRIES}
     */
    public int getMaxEnforceChangesRetries() {
        return enforceChanges.getMaxRetries();
    }

    /**
     * Sets the whole-job cap on enforce-changes re-runs for jobs created by this
     * factory. Once the cap is spent with nothing committed, the job ends DEGRADED.
     *
     * @param maxEnforceChangesRetries the cap; 0 means report an empty result
     *                                 without re-running
     * @throws IllegalArgumentException if the value is negative
     */
    public void setMaxEnforceChangesRetries(int maxEnforceChangesRetries) {
        enforceChanges.setMaxRetries(maxEnforceChangesRetries);
    }

    /** Returns what jobs created by this factory must deliver, or {@code null} when undeclared. */
    public JobDeliverable getDeliverable() { return enforceChanges.getDeliverable(); }

    /**
     * Sets what jobs created by this factory must deliver; a job that ends
     * without it is reported FAILED.
     *
     * @param deliverable the deliverable, or {@code null} to declare none
     */
    public void setDeliverable(JobDeliverable deliverable) { enforceChanges.setDeliverable(deliverable); }

    /**
     * Returns the deduplication mode applied to jobs created by this factory.
     * Defaults to {@link CodingAgentJob#DEDUP_NONE} (disabled).
     *
     * @return {@link CodingAgentJob#DEDUP_NONE} (default), {@link CodingAgentJob#DEDUP_LOCAL},
     *         or {@link CodingAgentJob#DEDUP_SPAWN}
     */
    public String getDeduplicationMode() {
        return deduplicationMode;
    }

    /**
     * Sets the deduplication mode for jobs created by this factory.
     *
     * @param deduplicationMode {@link CodingAgentJob#DEDUP_LOCAL},
     *                          {@link CodingAgentJob#DEDUP_SPAWN},
     *                          or {@link CodingAgentJob#DEDUP_NONE}
     * @throws IllegalArgumentException if the mode cannot travel unencoded; see
     *                                  {@link JobFactory#requireUnencodedEntry(String, String)}
     */
    public void setDeduplicationMode(String deduplicationMode) {
        set("dedupMode", deduplicationMode);
    }

    /**
     * Returns the maximum number of deduplication passes for jobs created by this factory.
     *
     * @return the pass cap; defaults to {@link CodingAgentJob#DEFAULT_MAX_DEDUP_PASSES}
     */
    public int getMaxDeduplicationPasses() {
        return maxDeduplicationPasses;
    }

    /**
     * Sets the maximum number of deduplication passes for jobs created by this factory.
     *
     * @param maxDeduplicationPasses cap on correction sessions per job; must be positive
     * @throws IllegalArgumentException if the value is not positive
     */
    public void setMaxDeduplicationPasses(int maxDeduplicationPasses) {
        if (maxDeduplicationPasses <= 0) {
            throw new IllegalArgumentException(
                    "maxDeduplicationPasses must be positive, got: " + maxDeduplicationPasses);
        }
        this.maxDeduplicationPasses = maxDeduplicationPasses;
        set("maxDedupPasses", String.valueOf(maxDeduplicationPasses));
    }

    /**
     * Returns whether jobs created by this factory activate the Maven dependency
     * protection rule.
     *
     * <p>When active, any {@code <dependency>} additions, removals, or modifications
     * in {@code pom.xml} files trigger a correction loop that instructs the agent
     * to revert those changes.</p>
     *
     * @return {@code true} if Maven dependency changes are blocked
     */
    public boolean isEnforceMavenDependencies() {
        return enforceMavenDependencies;
    }

    /**
     * Sets whether jobs created by this factory activate the Maven dependency
     * protection rule.
     *
     * @param enforceMavenDependencies {@code true} to block {@code <dependency>} changes
     */
    public void setEnforceMavenDependencies(boolean enforceMavenDependencies) {
        this.enforceMavenDependencies = enforceMavenDependencies;
        set("enforceMavenDeps", String.valueOf(enforceMavenDependencies));
    }

    /**
     * Returns whether jobs created by this factory activate the organizational
     * placement rule.
     *
     * @return {@code true} if placement enforcement is enabled; {@code false} by default
     */
    public boolean isEnforceOrganizationalPlacement() {
        return enforceOrganizationalPlacement;
    }

    /**
     * Sets whether jobs created by this factory activate the organizational
     * placement rule.
     *
     * @param enforceOrganizationalPlacement {@code true} to enable placement enforcement
     */
    public void setEnforceOrganizationalPlacement(boolean enforceOrganizationalPlacement) {
        this.enforceOrganizationalPlacement = enforceOrganizationalPlacement;
        set("enforceOrgPlacement", String.valueOf(enforceOrganizationalPlacement));
    }

    /**
     * Returns whether jobs created by this factory activate the
     * {@link ObjectOrientedDesignRule}.
     *
     * @return {@code true} if object-oriented design review is enabled; {@code false} by default
     */
    public boolean isObjectOrientedReviewEnabled() {
        return objectOrientedReviewEnabled;
    }

    /**
     * Sets whether jobs created by this factory activate the
     * {@link ObjectOrientedDesignRule}.
     *
     * @param objectOrientedReviewEnabled {@code true} to enable object-oriented design review
     */
    public void setObjectOrientedReviewEnabled(boolean objectOrientedReviewEnabled) {
        this.objectOrientedReviewEnabled = objectOrientedReviewEnabled;
        set("objectOrientedReviewEnabled", String.valueOf(objectOrientedReviewEnabled));
    }

    /**
     * Returns whether jobs created by this factory launch the agent subprocess
     * inside a tmux session.
     *
     * @return {@code true} when tmux-backed launch is enabled; {@code false} by default
     */
    public boolean isUseTmux() {
        return useTmux;
    }

    /**
     * Sets whether jobs created by this factory launch the agent subprocess
     * inside a tmux session (a real controlling tty).
     *
     * @param useTmux {@code true} to launch agents inside a tmux session
     */
    public void setUseTmux(boolean useTmux) {
        this.useTmux = useTmux;
        set("useTmux", String.valueOf(useTmux));
    }

    /**
     * Returns the job-wide wall-clock ceiling in hours.
     *
     * @return the ceiling in hours, {@code 0} when disabled, or {@code null}
     *         when the job inherits the default
     */
    public Integer getMaxWallClockHours() {
        return resourceLimits.getMaxWallClockHours();
    }

    /**
     * Sets the job-wide wall-clock ceiling in hours. Seeded from the workstream
     * default by {@link Workstream#newJobFactory(String, String)}; a per-job
     * value overrides it.
     *
     * @param maxWallClockHours the ceiling in hours, {@code 0} to disable the
     *                          ceiling, or {@code null} to inherit the default
     */
    public void setMaxWallClockHours(Integer maxWallClockHours) {
        resourceLimits.setMaxWallClockHours(maxWallClockHours);
    }

    /**
     * Returns the job's own silence budget in seconds.
     *
     * @return the budget, or {@code null} when the job uses its runner's
     */
    public Integer getInactivityTimeoutSeconds() {
        return resourceLimits.getInactivityTimeoutSeconds();
    }

    /**
     * Sets the job's own silence budget: how long an agent session may produce
     * no output before the inactivity watchdog destroys it. It can only shorten
     * the runner's budget; see {@link RestartGovernor#inactivityTimeoutMillis(long)}.
     *
     * @param inactivityTimeoutSeconds the budget in seconds, which must be
     *                                 positive, or {@code null} to use the runner's
     */
    public void setInactivityTimeoutSeconds(Integer inactivityTimeoutSeconds) {
        resourceLimits.setInactivityTimeoutSeconds(inactivityTimeoutSeconds);
    }

    /**
     * Returns whether the {@link ReviewRule} (second-pass sanity check) is active
     * for jobs created by this factory.
     *
     * @return {@code true} when review is enabled (the default)
     */
    public boolean isReviewEnabled() {
        return reviewEnabled;
    }

    /**
     * Sets whether the {@link ReviewRule} is active for jobs created by this factory.
     *
     * @param reviewEnabled {@code false} to disable the review phase
     */
    public void setReviewEnabled(boolean reviewEnabled) {
        this.reviewEnabled = reviewEnabled;
        set("reviewEnabled", String.valueOf(reviewEnabled));
    }

    /**
     * Returns whether jobs created by this factory collaborate with a peer.
     *
     * @return {@code true} when collaboration is enabled; {@code false} by default
     */
    public boolean isCollaborative() {
        return collaborative;
    }

    /**
     * Sets whether jobs created by this factory collaborate with a peer.
     *
     * @param collaborative {@code true} to have the agent announce readiness and
     *                      then work from messages on the workstream
     */
    public void setCollaborative(boolean collaborative) {
        this.collaborative = collaborative;
        set("collaborative", String.valueOf(collaborative));
    }

    /**
     * Returns whether the retrospective phase is active for jobs created by this factory.
     *
     * @return {@code true} when retrospective analysis is enabled; {@code false} by default
     */
    public boolean isRetrospectiveEnabled() {
        return retrospectiveEnabled;
    }

    /**
     * Sets whether the retrospective phase is active for jobs created by this factory.
     *
     * @param retrospectiveEnabled {@code true} to enable retrospective analysis after primary work
     */
    public void setRetrospectiveEnabled(boolean retrospectiveEnabled) {
        this.retrospectiveEnabled = retrospectiveEnabled;
        set("retrospectiveEnabled", String.valueOf(retrospectiveEnabled));
    }

    /**
     * Returns whether the falsification phase is active for jobs created by this factory.
     *
     * @return {@code true} when falsification is enabled; {@code false} by default
     */
    public boolean isFalsificationEnabled() {
        return falsificationEnabled;
    }

    /**
     * Sets whether the falsification phase is active for jobs created by this factory.
     *
     * @param falsificationEnabled {@code true} to enable claim falsification after primary work
     */
    public void setFalsificationEnabled(boolean falsificationEnabled) {
        this.falsificationEnabled = falsificationEnabled;
        set("falsificationEnabled", String.valueOf(falsificationEnabled));
    }

    /**
     * Returns whether the per-job sensitive-file protections are active for jobs
     * created by this factory.
     *
     * @return {@code true} when sensitive-file protections are active (the default)
     */
    public boolean isSensitiveFileProtectionEnabled() {
        return operatorGrants.isSensitiveFileProtectionEnabled();
    }

    /**
     * Sets whether the per-job sensitive-file protections are active for jobs
     * created by this factory. Operator-controlled at job submission time;
     * never settable by the agent itself.
     *
     * @param sensitiveFileProtectionEnabled {@code false} to authorize this
     *        job to modify test files / CI files that exist on the base branch
     */
    public void setSensitiveFileProtectionEnabled(boolean sensitiveFileProtectionEnabled) {
        operatorGrants.setSensitiveFileProtectionEnabled(sensitiveFileProtectionEnabled);
    }

    /**
     * Returns the controller-signed HMAC bypass signature for jobs created by
     * this factory, or {@code null} when no signature is available.
     *
     * @return the Base64-encoded HMAC signature, or {@code null}
     */
    public String getSensitiveFileBypassSignature() {
        return operatorGrants.getSensitiveFileBypassSignature();
    }

    /**
     * Sets the controller-signed HMAC bypass signature for jobs created by
     * this factory. Only the controller should call this — the agent never
     * has access to the signing secret.
     *
     * @param sensitiveFileBypassSignature Base64-encoded HMAC signature, or {@code null} to clear
     */
    public void setSensitiveFileBypassSignature(String sensitiveFileBypassSignature) {
        operatorGrants.setSensitiveFileBypassSignature(sensitiveFileBypassSignature);
    }

    /**
     * Signs the operator grants a submission requests for this factory's job
     * id; this is the only place they are signed. The caller extracts the
     * request-body keys (the sensitive-file protection flag is already set via
     * {@link #setSensitiveFileProtectionEnabled}); see
     * {@link OperatorGrants#applySubmission}.
     *
     * @param acceptedMergeResolutions the paths whose merge resolution the
     *                                 owner accepted, or {@code null}/empty for none
     * @param secret                   the controller's signing secret, or {@code null}
     */
    public void applyOperatorGrants(List<String> acceptedMergeResolutions, String secret) {
        operatorGrants.applySubmission(acceptedMergeResolutions, secret, getTaskId());
    }

    /**
     * Returns the controller-signed operator grants for jobs created by this
     * factory, which report what was granted. They are signed only through
     * {@link #applyOperatorGrants}.
     *
     * @return the grants; never {@code null}
     */
    public OperatorGrants operatorGrants() {
        return operatorGrants;
    }

    /**
     * Returns the maximum number of review passes for jobs created by this factory.
     *
     * @return the pass cap; defaults to {@link CodingAgentJob#DEFAULT_MAX_REVIEW_PASSES}
     */
    public int getMaxReviewPasses() {
        return maxReviewPasses;
    }

    /**
     * Sets the maximum number of review passes for jobs created by this factory.
     *
     * @param maxReviewPasses cap on review sessions per job; must be positive
     * @throws IllegalArgumentException if the value is not positive
     */
    public void setMaxReviewPasses(int maxReviewPasses) {
        if (maxReviewPasses <= 0) {
            throw new IllegalArgumentException(
                    "maxReviewPasses must be positive, got: " + maxReviewPasses);
        }
        this.maxReviewPasses = maxReviewPasses;
        set("maxReviewPasses", String.valueOf(maxReviewPasses));
    }

    /**
     * Returns the post-completion command for jobs created by this factory.
     *
     * <p>When non-empty, the command is run after the agent's primary work.
     * A non-zero exit triggers a correction session. See
     * {@link CodingAgentJob#getPostCompletionCommand()} for examples.</p>
     *
     * @return the command string, or {@code null}/empty if disabled
     */
    public String getPostCompletionCommand() { return postCompletion.getCommand(); }

    /**
     * Sets the post-completion command for jobs created by this factory.
     * Clearing it also clears the working directory and timeout, so a
     * round-trip cannot re-enable the check with stale dependent values.
     *
     * @param postCompletionCommand the shell command, or {@code null}/empty to disable
     */
    public void setPostCompletionCommand(String postCompletionCommand) {
        postCompletion.setCommand(postCompletionCommand);
    }

    /**
     * Returns the working directory for the post-completion command.
     *
     * @return the directory path, or {@code null} to use the job's working directory
     */
    public String getPostCompletionWorkingDir() { return postCompletion.getWorkingDir(); }

    /**
     * Sets the working directory for the post-completion command.
     *
     * @param postCompletionWorkingDir the path, or {@code null} for the job's working dir
     */
    public void setPostCompletionWorkingDir(String postCompletionWorkingDir) {
        postCompletion.setWorkingDir(postCompletionWorkingDir);
    }

    /**
     * Returns the timeout in seconds for the post-completion command.
     *
     * @return timeout seconds; defaults to {@link PostCompletionCommandRule#DEFAULT_TIMEOUT_SECONDS}
     */
    public int getPostCompletionTimeoutSeconds() { return postCompletion.getTimeoutSeconds(); }

    /**
     * Sets the timeout in seconds for the post-completion command.
     *
     * @param postCompletionTimeoutSeconds timeout in seconds (must be positive)
     */
    public void setPostCompletionTimeoutSeconds(int postCompletionTimeoutSeconds) {
        postCompletion.setTimeoutSeconds(postCompletionTimeoutSeconds);
    }

    /**
     * Returns the maximum number of post-completion correction sessions for jobs
     * created by this factory.
     *
     * @return the pass cap; defaults to {@link CodingAgentJob#DEFAULT_MAX_POST_COMPLETION_PASSES}
     */
    public int getMaxPostCompletionPasses() { return postCompletion.getMaxPasses(); }

    /**
     * Sets the maximum number of post-completion correction sessions for jobs created
     * by this factory. Protects against a flaky gate command burning the entire context
     * budget on repeated retries.
     *
     * @param maxPostCompletionPasses cap on correction sessions per job; must be positive
     * @throws IllegalArgumentException if the value is not positive
     */
    public void setMaxPostCompletionPasses(int maxPostCompletionPasses) {
        postCompletion.setMaxPasses(maxPostCompletionPasses);
    }

    /**
     * Returns the name of the agent runner used to dispatch sessions for jobs
     * created by this factory when no per-phase override applies.
     *
     * <p>Equivalent to {@link #getDefaultRunner()}; retained as a legacy alias.</p>
     *
     * @return the runner identifier; defaults to
     *         {@link AgentRunnerRegistry#CLAUDE}
     */
    public String getRunnerName() { return phaseRunners.getRunnerName(); }

    /**
     * Sets the agent runner name applied to jobs created by this factory when
     * no per-phase override applies.
     *
     * <p>Equivalent to {@link #setDefaultRunner(String)}; retained as a legacy
     * alias so pre-Phase-2 callers continue to work unchanged.</p>
     *
     * @param runnerName a registered runner identifier; {@code null}/empty
     *                   resets to the Claude runner
     * @throws IllegalArgumentException when the runner is not registered
     */
    public void setRunnerName(String runnerName) {
        phaseRunners.setRunnerName(runnerName);
    }

    /**
     * Returns the default runner applied to jobs created by this factory.
     *
     * @return the runner identifier; defaults to {@link AgentRunnerRegistry#CLAUDE}
     */
    public String getDefaultRunner() { return phaseRunners.getDefaultRunner(); }

    /**
     * Sets the default runner applied to jobs created by this factory.
     * Validated against {@link AgentRunnerRegistry#available()}.
     *
     * @param runnerName a registered runner identifier; {@code null}/empty
     *                   resets to the Claude runner
     * @throws IllegalArgumentException when the runner is not registered
     */
    public void setDefaultRunner(String runnerName) {
        phaseRunners.setDefaultRunner(runnerName);
    }

    /**
     * Returns the runner used for {@code phase} on jobs created by this
     * factory. Falls back to {@link #getDefaultRunner()} when no override is
     * set.
     *
     * @param phase the phase being dispatched; {@code null} yields the default
     * @return the runner identifier, never {@code null}
     */
    public String getRunnerForPhase(Phase phase) {
        return phaseRunners.getRunnerForPhase(phase);
    }

    /**
     * Sets the per-phase runner override for jobs created by this factory.
     * Passing {@code null}/empty clears the override.
     *
     * @param phase      the phase to configure; must not be {@code null}
     * @param runnerName a registered runner identifier or {@code null}/empty
     *                   to clear the override
     * @throws IllegalArgumentException when {@code phase} is {@code null} or
     *                                  {@code runnerName} is not registered
     */
    public void setRunnerForPhase(Phase phase, String runnerName) {
        phaseRunners.setRunnerForPhase(phase, runnerName);
    }

    /**
     * Returns an immutable snapshot of the per-phase runner overrides.
     *
     * @return the override map; empty when no overrides are set
     */
    public Map<Phase, String> getRunnerByPhase() {
        return phaseRunners.getRunnerByPhase();
    }

    /**
     * Returns the unified per-phase configuration bundle propagated to jobs
     * created by this factory.
     *
     * @return the bundle, never {@code null}
     */
    public PhaseConfigBundle getPhaseConfigBundle() {
        return phaseRunners.getPhaseConfigBundle();
    }

    /**
     * Replaces the per-phase configuration bundle. The legacy runner fields are
     * resynced to match and the wire properties are reissued, so model, effort,
     * and provider survive serialization rather than being re-defaulted on the
     * receiving side.
     *
     * @param bundle the new bundle; {@code null} resets to
     *               {@link PhaseConfigBundle#EMPTY}
     */
    public void setPhaseConfigBundle(PhaseConfigBundle bundle) {
        phaseRunners.setPhaseConfigBundle(bundle);
    }


    /**
     * Returns whether a pull request should be automatically created
     * upon successful job completion.
     */
    public boolean isAutoCreatePr() {
        return "true".equals(get("autoCreatePr"));
    }

    /**
     * Sets whether to automatically create a GitHub pull request when
     * the job completes successfully. The controller will create the PR
     * using the GitHub token associated with the workstream's organization.
     *
     * @param autoCreatePr true to auto-create a PR on success
     */
    public void setAutoCreatePr(boolean autoCreatePr) {
        set("autoCreatePr", String.valueOf(autoCreatePr));
    }

    /**
     * Returns whether an auto-created pull request should be opened as a draft.
     * A draft pull request means the branch carries only a plan awaiting the
     * owner's approval; marking it ready for review is what approves it. Has no
     * effect unless {@link #isAutoCreatePr()} is also set.
     */
    public boolean isCreatePrAsDraft() {
        return "true".equals(get("createPrAsDraft"));
    }

    /**
     * Sets whether an auto-created pull request is opened as a draft rather
     * than ready for review.
     *
     * @param createPrAsDraft true to open the auto-created PR as a draft
     */
    public void setCreatePrAsDraft(boolean createPrAsDraft) {
        set("createPrAsDraft", String.valueOf(createPrAsDraft));
    }

    /**
     * Returns the Python requirements for the managed venv.
     *
     * @return pip requirements.txt content, or null
     */
    public String getPythonRequirements() {
        return GitManagedJob.base64Decode(get("pyReqs"));
    }

    /**
     * Sets the Python package requirements (pip requirements.txt content)
     * that will be installed in a managed venv on the receiving node
     * before the job executes.
     *
     * @param requirements the requirements.txt content
     */
    public void setPythonRequirements(String requirements) {
        set("pyReqs", GitManagedJob.base64Encode(requirements));
    }

    /**
     * Returns the dependent repository URLs for jobs created by this factory.
     *
     * @return list of git clone URLs, or null if none configured
     */
    public List<String> getDependentRepos() {
        String encoded = get("dependentRepos");
        if (encoded == null || encoded.isEmpty()) {
            return null;
        }
        String decoded = GitManagedJob.base64Decode(encoded);
        if (decoded == null || decoded.isEmpty()) {
            return null;
        }
        List<String> repos = Arrays.stream(decoded.split(","))
                .map(String::trim).filter(repo -> !repo.isEmpty()).toList();
        return repos.isEmpty() ? null : repos;
    }

    /**
     * Sets the dependent repository URLs for jobs created by this factory.
     * Each URL is cloned as a sibling of the primary working directory and
     * checked out to the same target branch as the primary repo.
     *
     * @param dependentRepos list of git clone URLs
     */
    public void setDependentRepos(List<String> dependentRepos) {
        if (dependentRepos == null || dependentRepos.isEmpty()) {
            set("dependentRepos", null);
            return;
        }
        set("dependentRepos", GitManagedJob.base64Encode(String.join(",", dependentRepos)));
    }

    /**
     * Creates the next {@link CodingAgentJob} from the prompt list, applying
     * all configuration properties. Returns {@code null} when all prompts
     * have been dispatched.
     *
     * @return the next job, or {@code null} if the prompt list is exhausted
     */
    @Override
    public Job nextJob() {
        List<String> p = getPrompts();
        if (index >= p.size()) return null;

        CodingAgentJob job = new CodingAgentJob(getTaskId(), p.get(index++));
        configure(job);
        return job;
    }

    /**
     * Applies this factory's configuration to a freshly created {@code job}:
     * tools, budget, git coordinates, enforcement flags, post-completion
     * command, dependent repos, required labels, and the per-phase config
     * bundle, which is the single source of runner, model, effort, and provider.
     *
     * @param job the job to populate
     */
    private void configure(CodingAgentJob job) {
        job.setAllowedTools(allowedTools);
        job.setWorkingDirectory(getWorkingDirectory());
        resourceLimits.applyTo(job);
        if (getDescription() != null) job.setDescription(getDescription());

        if (getRepoUrl() != null) job.setRepoUrl(getRepoUrl());
        if (getDefaultWorkspacePath() != null) job.setDefaultWorkspacePath(getDefaultWorkspacePath());
        if (getTargetBranch() != null) {
            job.setTargetBranch(getTargetBranch());
            job.setPushToOrigin(isPushToOrigin());
        }
        if (getBaseBranch() != null) job.setBaseBranch(getBaseBranch());
        if (getGitUserName() != null) job.setGitUserName(getGitUserName());
        if (getGitUserEmail() != null) job.setGitUserEmail(getGitUserEmail());
        if (getWorkstreamUrl() != null) job.setWorkstreamUrl(getWorkstreamUrl());

        if (arManagerUrl != null) job.setArManagerUrl(arManagerUrl);
        if (arManagerToken != null) job.setArManagerToken(arManagerToken);
        job.setDispatchCapable(isDispatchCapable());
        job.setBypassAgentPermissionPrompts(isBypassAgentPermissionPrompts());
        if (pushedToolsConfig != null) {
            job.setPushedToolsConfig(pushedToolsConfig);
        } else {
            warn("no pushedToolsConfig to propagate to " + job.getTaskId());
        }
        if (agentEnvJson != null) job.setAgentEnv(JsonFieldExtractor.parseStringObject(agentEnvJson));
        if (planningDocument != null) job.setPlanningDocument(planningDocument);

        job.setProtectTestFiles(isProtectTestFiles());
        enforceChanges.applyTo(job.enforceChanges());
        job.setDeduplicationMode(deduplicationMode);
        job.setMaxDeduplicationPasses(maxDeduplicationPasses);
        job.setEnforceMavenDependencies(enforceMavenDependencies);
        job.setEnforceOrganizationalPlacement(enforceOrganizationalPlacement);
        job.setObjectOrientedReviewEnabled(objectOrientedReviewEnabled);
        job.setUseTmux(useTmux);
        job.setReviewEnabled(reviewEnabled);
        job.setMaxReviewPasses(maxReviewPasses);
        job.setRetrospectiveEnabled(retrospectiveEnabled);
        job.setFalsificationEnabled(falsificationEnabled);
        job.setCollaborative(collaborative);
        operatorGrants.applyTo(job.operatorGrants());
        postCompletion.applyTo(job.postCompletion());

        if (getPythonRequirements() != null) job.setPythonRequirements(getPythonRequirements());
        List<String> depRepos = getDependentRepos();
        if (depRepos != null) job.setDependentRepos(depRepos);
        getRequiredLabels().forEach(job::setRequiredLabel);

        if (!getPhaseConfigBundle().isEmpty()) job.setPhaseConfigBundle(getPhaseConfigBundle());
    }

    /**
     * Not used — jobs are created via {@link #nextJob()}.
     *
     * @param data ignored
     * @return always {@code null}
     */
    @Override
    public Job createJob(String data) {
        return null;
    }

    /**
     * Returns the fraction of prompts that have been dispatched as jobs,
     * in the range {@code [0.0, 1.0]}.
     *
     * @return completeness ratio; {@code 1.0} when the prompt list is empty
     */
    @Override
    public double getCompleteness() {
        List<String> p = getPrompts();
        return p.isEmpty() ? 1.0 : index / (double) p.size();
    }

    /**
     * Deserializes a property from the wire format.
     *
     * <p>Git-related properties (workDir, repoUrl, branch, etc.) are
     * stored directly in the {@link AbstractJobFactory} properties map
     * and decoded on read by the corresponding getter methods.  This
     * avoids duplicating the decode logic that also exists in
     * {@link GitManagedJob#set(String, String)}.</p>
     *
     * @param key   the property key
     * @param value the property value
     */
    @Override
    public void set(String key, String value) {
        super.set(key, value);
        if (resourceLimits.applySetting(key, value)) return;

        switch (key) {
            case "tools":
                this.allowedTools = value;
                break;
            case "arManagerUrl":
                this.arManagerUrl = GitManagedJob.base64Decode(value);
                break;
            case "arManagerToken":
                this.arManagerToken = GitManagedJob.base64Decode(value);
                break;
            case "pushedToolsConfig":
                this.pushedToolsConfig = GitManagedJob.base64Decode(value);
                break;
            case "agentEnv":
                this.agentEnvJson = GitManagedJob.base64Decode(value);
                break;
            case "planDoc":
                this.planningDocument = GitManagedJob.base64Decode(value);
                break;
            case "runner":
                phaseRunners.applyLegacyRunner(value);
                break;
            case PhaseRunnerConfig.DEFAULT_RUNNER_KEY:
                phaseRunners.applyDefaultRunner(value);
                break;
            case PhaseRunnerConfig.RUNNER_MAP_KEY:
                phaseRunners.applyRunnerMap(value, this::warn);
                break;
            case PhaseRunnerConfig.PHASE_CONFIG_BUNDLE_KEY:
                phaseRunners.applyPhaseConfigBundle(
                        PhaseConfigBundle.fromWire(value));
                break;
            default:
                setEnforcementFlag(key, value);
        }
    }

    /**
     * Handles enforcement-flag key/value pairs, updating the corresponding local fields
     * so that {@link #nextJob()} can propagate them to created jobs.
     *
     * <p>Called from {@link #set(String, String)} for keys not handled by the main switch.
     * Uses early return rather than break so the switch bodies here are textually distinct
     * from the equivalent cases in {@link CodingAgentJob#set(String, String)}.</p>
     *
     * @param key   the property key
     * @param value the property value
     */
    private void setEnforcementFlag(String key, String value) {
        switch (key) {
            case "dedupMode":
                this.deduplicationMode = value;
                return;
            case "maxDedupPasses":
                this.maxDeduplicationPasses = WireConfig.parsePositiveOrDefault(
                        value, CodingAgentJob.DEFAULT_MAX_DEDUP_PASSES);
                return;
            case "enforceMavenDeps":
                this.enforceMavenDependencies = Boolean.parseBoolean(value);
                return;
            case "enforceOrgPlacement":
                this.enforceOrganizationalPlacement = Boolean.parseBoolean(value);
                return;
            case "objectOrientedReviewEnabled":
                this.objectOrientedReviewEnabled = Boolean.parseBoolean(value);
                return;
            case "useTmux":
                this.useTmux = Boolean.parseBoolean(value);
                return;
            case "reviewEnabled":
                this.reviewEnabled = Boolean.parseBoolean(value);
                return;
            case "retrospectiveEnabled":
                this.retrospectiveEnabled = Boolean.parseBoolean(value);
                return;
            case "falsificationEnabled":
                this.falsificationEnabled = Boolean.parseBoolean(value);
                return;
            case "collaborative":
                this.collaborative = Boolean.parseBoolean(value);
                return;
            case "maxReviewPasses":
                this.maxReviewPasses = WireConfig.parsePositiveOrDefault(
                        value, CodingAgentJob.DEFAULT_MAX_REVIEW_PASSES);
                return;
            default:
                // Post-completion, change-requirement and operator-grant keys are
                // decoded by their owners; any other key is already stored in the
                // properties map by AbstractJobFactory.set().
                if (!enforceChanges.applySetting(key, value)
                        && !operatorGrants.applySetting(key, value)) {
                    postCompletion.applySetting(key, value);
                }
        }
    }

    /**
     * Returns a concise description of this factory for logging.
     *
     * @return a string including the prompt count, tools, branch, and completeness
     */
    @Override
    public String toString() {
        return "CodingAgentJobFactory[prompts=" + getPrompts().size() +
               ", tools=" + allowedTools +
               ", branch=" + getTargetBranch() +
               ", completeness=" + getCompleteness() + "]";
    }
}
