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

import io.flowtree.git.GitOperations;
import io.flowtree.job.Job;
import io.flowtree.job.JobFactory;
import io.flowtree.jobs.agent.AgentRunRequest;
import io.flowtree.jobs.agent.AgentRunResult;
import io.flowtree.jobs.agent.AgentRunner;
import io.flowtree.jobs.agent.AgentRunnerRegistry;
import io.flowtree.jobs.agent.Phase;
import io.flowtree.jobs.agent.PhaseConfig;
import io.flowtree.jobs.agent.PhaseConfigBundle;
import org.almostrealism.util.KeyUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A {@link Job} implementation that executes a Claude Code prompt.
 *
 * <p>This job invokes Claude Code via the command line using the {@code -p} flag
 * for non-interactive (headless) execution. The job completes when Claude Code
 * finishes processing the prompt, making it suitable for distributed task queues
 * where idle detection is important.</p>
 *
 * <p>Extends {@link GitManagedJob} to optionally commit and push changes after
 * Claude Code completes its work. Set a target branch via {@link #setTargetBranch(String)}
 * to enable automatic git management.</p>
 *
 * @author Michael Murray
 * @see GitManagedJob
 * @see CodingAgentJobFactory
 */
public class CodingAgentJob extends GitManagedJob {
    /** Sentinel string used to delimit multiple prompts in the serialized wire format. */
    public static final String PROMPT_SEPARATOR = ";;PROMPT;;";
    /**
     * Default comma-separated list of tools permitted for Claude Code sessions.
     *
     * <p>The file and shell tools an agent needs to do the work, plus the two
     * that manage a background task it started: {@code TaskOutput} reads such a
     * task's output back, and {@code TaskStop} ends one. Without them an agent
     * that backgrounds a long build can neither read its result nor stop it,
     * and a tool absent from this list is refused by the harness before any
     * hook sees it.</p>
     *
     * <p>This is the only place the default is written down. A workstream that
     * has not configured its own list, and the CLI client, both read it from
     * here — a second copy would drift the moment one of them was updated.</p>
     */
    public static final String DEFAULT_TOOLS = "Read,Edit,Write,Bash,Glob,Grep,TaskOutput,TaskStop";

    /**
     * Deduplication mode that runs an inline Claude Code session before the
     * commit is finalised.  The session receives an aggressive prompt listing
     * all new method names and is instructed to remove any duplicates it finds.
     * This mode is safe to test incrementally because it executes within the
     * existing job lifecycle and cannot spawn additional jobs.
     */
    public static final String DEDUP_LOCAL = "local";

    /**
     * Deduplication mode that submits a separate {@link CodingAgentJob} to the
     * same workstream after the current job's commit has been pushed.
     * Requires a workstream URL to be configured on this job.
     */
    public static final String DEDUP_SPAWN = "spawn";

    /**
     * Deduplication mode that disables the method deduplication scan. This is
     * the default; opt in by passing {@link #DEDUP_LOCAL} or
     * {@link #DEDUP_SPAWN} explicitly. The new-type audit is not affected: it
     * runs for every job (see {@link DeduplicationRule}).
     */
    public static final String DEDUP_NONE = "none";

    /** Default per-job deduplication pass cap; override via {@link #setMaxDeduplicationPasses(int)}. */
    public static final int DEFAULT_MAX_DEDUP_PASSES = 2;

    /** Default per-job review pass cap; override via {@link #setMaxReviewPasses(int)}. */
    public static final int DEFAULT_MAX_REVIEW_PASSES = ReviewRule.DEFAULT_MAX_PASSES;
    /** Default per-job post-completion pass cap; override via {@link #setMaxPostCompletionPasses(int)}. */
    public static final int DEFAULT_MAX_POST_COMPLETION_PASSES = PostCompletionCommandRule.DEFAULT_MAX_PASSES;

    /** The prompt submitted to Claude Code for this job. */
    private String prompt;
    /** Short human-readable description of this job, used in status messages. */
    private String description;
    /** Comma-separated list of tool names that Claude Code is permitted to invoke. */
    private String allowedTools;
    /** Maximum number of agentic turns Claude Code may take before being stopped. */
    private int maxTurns;
    /** Maximum spend budget for this job in US dollars; negative disables the limit. */
    private double maxBudgetUsd;
    /** HTTP base URL of the ar-manager service, or {@code null} if not configured. */
    private String arManagerUrl;
    /** Bearer token for authenticating against the ar-manager service. */
    private String arManagerToken;
    /** Pushed-tools JSON; null when no controller is in the loop. */
    private String pushedToolsConfig;
    /** Whether the workstream is dispatch-capable; sourced from {@code Workstream.isDispatchCapable()}. */
    private boolean dispatchCapable;
    /** Per-workstream env vars set on the agent subprocess; null when none configured. */
    private Map<String, String> agentEnv;
    /** Optional planning document text injected into the Claude Code system prompt. */
    private String planningDocument;
    /** Whether the job must produce a change, and the whole-job cap on re-runs when it does not. */
    private final EnforceChangesConfig enforceChanges = new EnforceChangesConfig();
    /** Number of times enforcement has been re-attempted after an empty commit. */
    private int enforcementAttempt;
    /** Enforcement rule name for the current correction session; {@code null} during primary runs. */
    private String currentActivity;
    /** Description of a git-tampering rule violation detected during this job. */
    private String gitTamperingViolation;
    /** Comma-separated invalid ({@code .bin}) files detected during this job. */
    private String invalidFilesViolation;
    /**
     * Single authority over launching, relaunching, and stopping agent sessions
     * for this job: the global session cap, the job-wide dollar and turn
     * budgets, and the inactivity-restart relaunch loop all live here so no
     * restart path can run away. Consulted at the {@link #executeSingleRun()}
     * chokepoint and by {@link EnforcementRunner}.
     */
    private final RestartGovernor restartGovernor = new RestartGovernor(this);
    /** When {@code true}, launch the agent subprocess inside a tmux session (real tty); runner also honours {@code AR_AGENT_USE_TMUX}. */
    private boolean useTmux;
    /**
     * Controls post-work deduplication behaviour.
     * {@code null} (the default) disables deduplication — the factory sets
     * this to {@link #DEDUP_LOCAL} when creating jobs.
     * {@link #DEDUP_SPAWN} submits a follow-up job to the same workstream.
     * {@link #DEDUP_NONE} also disables deduplication explicitly.
     */
    private String deduplicationMode;

    /** Per-job cap on deduplication passes; passed to {@link DeduplicationRule}. */
    private int maxDeduplicationPasses = DEFAULT_MAX_DEDUP_PASSES;

    /** When {@code true}, pom.xml {@code <dependency>} changes trigger a correction loop. */
    private boolean enforceMavenDependencies;

    /**
     * When {@code true}, new files are reviewed for correct module placement.
     * Defaults to {@code false}; opt in via
     * {@link #setEnforceOrganizationalPlacement(boolean)}.
     */
    private boolean enforceOrganizationalPlacement = false;

    /** The review phase: the second-pass {@link ReviewRule}, its pass cap, and the design reviews on it. */
    private final ReviewConfig review = new ReviewConfig();
    /** Active {@link ReviewRule} instance set by {@link EnforcementRunner} while assembling rules; owns review telemetry. */
    private ReviewRule activeReviewRule;
    /** The audit of new types resembling existing ones; consulted by enforcement, review and staging. */
    private final NewTypeAudit newTypeAudit = new NewTypeAudit(this);

    /**
     * When {@code true}, a retrospective session runs after all other phases,
     * analyzing the primary phase transcript for tool-use and context-efficiency
     * improvement opportunities. Defaults to {@code false}; opt in per-job.
     */
    private boolean retrospectiveEnabled = false;
    /**
     * When {@code true}, this job works with a peer rather than alone: the
     * agent announces readiness, then waits for instructions on the
     * workstream's conversation and acts on them until told to stop. Defaults
     * to {@code false}; opt in per-job.
     */
    private boolean collaborative = false;
    /** Owns retrospective-phase state and execution. Reset at the top of each {@link #doWork()} call. */
    private final RetrospectivePhase retrospective = new RetrospectivePhase();

    /** When {@code true}, the falsification phase runs after primary and before enforcement. Default {@code false}; opt in per-job. */
    private boolean falsificationEnabled = false;
    /** Owns falsification-phase state and execution. Reset at the top of each {@link #doWork()} call. */
    private final FalsificationPhase falsification = new FalsificationPhase();
    /** Refutation findings prepended to the next primary context across a falsification bounce; read by {@link #buildInstructionPrompt()}. */
    private String falsificationFindings;

    /**
     * Controller-signed operator grants: the sensitive-file bypass and any
     * accepted merge resolutions. Never settable by the agent itself.
     */
    private final OperatorGrants operatorGrants = new OperatorGrants();

    /**
     * Whether this job's sessions may bypass the agent runtime's interactive
     * permission prompts; {@code false} unless the controller grants it from
     * the workstream's policy. See
     * {@link #isBypassAgentPermissionPrompts()}.
     */
    private boolean bypassAgentPermissionPrompts;

    /** Post-completion verification command, its working directory, timeout and pass cap. */
    private final PostCompletionConfig postCompletion = new PostCompletionConfig();

    /** {@code true} when the pass cap was exhausted without a zero exit. */
    private boolean postCompletionCapHit;

    /** How the primary phase ended; captured in {@link #doWork()} and read by the rollup to grade the job by delivery. */
    private final PrimaryPhaseOutcome primaryOutcome = new PrimaryPhaseOutcome();

    /** Additional enforcement rules from {@link #addEnforcementRule}; built-ins are created by {@link EnforcementRunner}. */
    private final List<EnforcementRule> customEnforcementRules = new ArrayList<>();

    /**
     * Per-phase agent-runner and model configuration. Owns the lockstep between
     * the legacy {@code defaultRunner}/{@code runnerByPhase} fields and the
     * {@link PhaseConfigBundle}; this job exposes the same public API by
     * delegating to it.
     */
    private final PhaseRunnerConfig phaseRunnerConfig = new PhaseRunnerConfig();

    /** Builder used to assemble the MCP tool configuration JSON for Claude Code. Package private so the same-package pushed-tools test can assert propagated state without reflection. */
    McpConfigBuilder mcpConfigBuilder = new McpConfigBuilder();
    /** Builds each agent session's {@link AgentRunRequest} from this job's configuration. */
    private AgentRunRequestFactory runRequestFactory = new AgentRunRequestFactory(this, mcpConfigBuilder);
    /** Resolves this job's commit message, including both fallbacks for an agent that wrote none. */
    private CommitMessageBuilder commitMessageBuilder = new CommitMessageBuilder();
    /** Per-runner and per-model USD cost accumulation across every phase invocation. */
    private final JobCostTracker costTracker = new JobCostTracker();
    /**
     * Accumulates session-level result state (exit code, session ID, timing, cost,
     * turn count, permission denials) across all phase runs within this job.
     * @see JobSessionAccumulator
     */
    private final JobSessionAccumulator accumulator = new JobSessionAccumulator();

    /** Wall-clock instant at which {@link #doWork()} began; used to filter abandoned-test-run scans. */
    private Instant sessionStartedAt;

    /** Publishes harness-level status messages; created lazily once the workstream URL is known. */
    private HarnessStatusReporter harnessStatus;

    /**
     * Default constructor for deserialization.
     */
    public CodingAgentJob() {
        this.allowedTools = DEFAULT_TOOLS;
        this.maxTurns = 50;
        this.maxBudgetUsd = 10.0;
    }

    /**
     * Creates a new CodingAgentJob with the specified prompt.
     *
     * @param taskId  the task ID for tracking
     * @param prompt  the prompt to send to Claude Code
     */
    public CodingAgentJob(String taskId, String prompt) {
        super(taskId);
        this.allowedTools = DEFAULT_TOOLS;
        this.maxTurns = 50;
        this.maxBudgetUsd = 10.0;
        this.prompt = prompt;
    }

    /**
     * Creates a new CodingAgentJob with the specified prompt and tools.
     *
     * @param taskId       the task ID for tracking
     * @param prompt       the prompt to send to Claude Code
     * @param allowedTools comma-separated list of allowed tools (e.g., "Read,Edit,Bash")
     */
    public CodingAgentJob(String taskId, String prompt, String allowedTools) {
        this(taskId, prompt);
        this.allowedTools = allowedTools;
    }

    @Override
    public String getTaskString() {
        if (description != null && !description.isEmpty()) {
            return description;
        }
        return prompt != null && prompt.length() > 50
            ? prompt.substring(0, 47) + "..."
            : prompt;
    }

    /**
     * Returns the prompt submitted to Claude Code for this job.
     *
     * @return the prompt string
     */
    public String getPrompt() {
        return prompt;
    }

    /**
     * Sets the prompt to submit to Claude Code for this job.
     *
     * @param prompt  the prompt text
     */
    public void setPrompt(String prompt) {
        this.prompt = prompt;
    }

    /**
     * Returns the short human-readable description for this job,
     * or {@code null} if none was set.
     */
    public String getDescription() {
        return description;
    }

    /**
     * Sets a short human-readable description for this job. When set, this
     * description is used in notifications instead of the prompt text.
     *
     * @param description a concise label (e.g., "Resolve test failures")
     */
    public void setDescription(String description) {
        this.description = description;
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
    }

    /**
     * Returns the maximum number of agentic turns Claude Code may take.
     *
     * @return the turn limit
     */
    public int getMaxTurns() {
        return maxTurns;
    }

    /**
     * Sets the maximum number of agentic turns Claude Code may take before being stopped.
     *
     * @param maxTurns  the turn limit
     */
    public void setMaxTurns(int maxTurns) {
        this.maxTurns = maxTurns;
    }

    /**
     * Returns the maximum spend budget for this job in US dollars.
     *
     * @return the budget cap in USD
     */
    public double getMaxBudgetUsd() {
        return maxBudgetUsd;
    }

    /**
     * Sets the maximum spend budget for this job in US dollars.
     *
     * @param maxBudgetUsd  the budget cap in USD; negative values disable the limit
     */
    public void setMaxBudgetUsd(double maxBudgetUsd) {
        this.maxBudgetUsd = maxBudgetUsd;
    }

    /** Returns the ar-manager HTTP URL. */
    public String getArManagerUrl() {
        return arManagerUrl;
    }

    /**
     * Sets the ar-manager HTTP URL for centralized tool access.
     *
     * @param arManagerUrl the ar-manager service URL
     */
    public void setArManagerUrl(String arManagerUrl) {
        this.arManagerUrl = arManagerUrl;
    }

    /** Returns the ar-manager auth token. */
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
    }
    /**
     * Sets whether agents on this workstream may use dispatch / orchestration tools.
     *
     * @param dispatchCapable {@code true} to grant access to {@code workstream_register}
     *                        and {@code workstream_update_config}; {@code false} (default)
     *                        to restrict the agent to its own workstream's tools
     * @see McpConfigBuilder#setDispatchCapable(boolean)
     */
    public void setDispatchCapable(boolean dispatchCapable) {
        this.dispatchCapable = dispatchCapable;
    }
    /**
     * Returns whether this job's workstream is dispatch-capable. When
     * {@code true}, {@link #configureMcpBuilder()} grants the agent the
     * {@code workstream_register} and {@code workstream_update_config}
     * tools. The value is carried across the wire by
     * {@link CodingAgentJobCodec} so a job dispatched to a remote agent
     * node retains the grant.
     *
     * @return {@code true} when the dispatch tools are granted to this agent
     * @see McpConfigBuilder#buildAllowedTools(String)
     */
    public boolean isDispatchCapable() {
        return dispatchCapable;
    }
    /** Returns the pushed-tools configuration JSON, or {@code null}. */
    public String getPushedToolsConfig() { return pushedToolsConfig; }

    /** Sets the pushed-tools configuration JSON (may be {@code null}). */
    public void setPushedToolsConfig(String pushedToolsConfig) {
        this.pushedToolsConfig = pushedToolsConfig;
    }

    /** Returns the per-workstream agent-subprocess env vars, or {@code null}. */
    public Map<String, String> getAgentEnv() { return agentEnv; }

    /** Sets per-workstream env vars applied to the agent subprocess (may be {@code null}). */
    public void setAgentEnv(Map<String, String> agentEnv) {
        this.agentEnv = agentEnv;
    }

    /**
     * Returns the planning document path for this job.
     * When set, the agent is instructed to read this file for the
     * broader goal of the current branch.
     */
    public String getPlanningDocument() {
        return planningDocument;
    }

    /**
     * Sets the planning document path for this job.
     *
     * @param planningDocument path relative to the working directory
     */
    public void setPlanningDocument(String planningDocument) {
        this.planningDocument = planningDocument;
    }

    /**
     * Returns whether this job must produce a change. When on, the instruction
     * prompt carries a strict "changes are required" section in place of the
     * permissive no-change sections, {@link EnforceChangesRule} re-runs a run that
     * left none (up to {@link #getMaxEnforceChangesRetries()}), and a job that still
     * commits nothing is reported {@link JobCompletionEvent.Status#DEGRADED}.
     */
    public boolean isEnforceChanges() { return enforceChanges.isEnabled(); }
    /** Sets whether this job must produce a change; {@code true} to require one. */
    public void setEnforceChanges(boolean enforceChanges) { this.enforceChanges.setEnabled(enforceChanges); }

    /** Returns the whole-job cap on enforce-changes re-runs; defaults to {@link #DEFAULT_MAX_RULE_RETRIES}. */
    public int getMaxEnforceChangesRetries() { return enforceChanges.getMaxRetries(); }
    /** Sets the whole-job cap on enforce-changes re-runs; 0 means report an empty result without re-running. */
    public void setMaxEnforceChangesRetries(int maxRetries) { enforceChanges.setMaxRetries(maxRetries); }

    /**
     * Returns this job's {@link EnforceChangesConfig}, populated by
     * {@link CodingAgentJobFactory} and read by {@link EnforcementRunner}.
     */
    EnforceChangesConfig enforceChanges() { return enforceChanges; }

    /**
     * Returns the current enforcement attempt counter.
     * Zero means this is the first attempt (no retries yet).
     */
    public int getEnforcementAttempt() {
        return enforcementAttempt;
    }

    /**
     * Sets the enforcement attempt counter.
     *
     * @param enforcementAttempt the number of prior failed attempts
     */
    public void setEnforcementAttempt(int enforcementAttempt) {
        this.enforcementAttempt = enforcementAttempt;
    }

    /**
     * Returns the deduplication mode for this job.
     *
     * @return {@link #DEDUP_LOCAL}, {@link #DEDUP_SPAWN}, or {@link #DEDUP_NONE}
     */
    public String getDeduplicationMode() {
        return deduplicationMode;
    }

    /**
     * Sets the deduplication mode for this job.
     *
     * <p>Deduplication is disabled by default ({@link #DEDUP_NONE}).
     * Pass {@link #DEDUP_LOCAL} to run an inline session before committing.
     * Use {@link #DEDUP_SPAWN} to submit a separate agent job after committing
     * (requires a workstream URL).</p>
     *
     * @param deduplicationMode {@link #DEDUP_LOCAL}, {@link #DEDUP_SPAWN},
     *                          or {@link #DEDUP_NONE}
     * @throws IllegalArgumentException if the mode cannot travel unencoded; see
     *                                  {@link JobFactory#requireUnencodedEntry(String, String)}
     */
    public void setDeduplicationMode(String deduplicationMode) {
        JobFactory.requireUnencodedEntry("dedupMode", deduplicationMode);
        this.deduplicationMode = deduplicationMode;
    }

    /** Returns the per-job deduplication pass cap; defaults to {@link #DEFAULT_MAX_DEDUP_PASSES}. */
    public int getMaxDeduplicationPasses() { return maxDeduplicationPasses; }
    /** Sets the per-job deduplication pass cap; must be positive (see {@link #DEFAULT_MAX_DEDUP_PASSES}). */
    public void setMaxDeduplicationPasses(int maxDeduplicationPasses) {
        if (maxDeduplicationPasses <= 0)
            throw new IllegalArgumentException("maxDeduplicationPasses must be positive, got: " + maxDeduplicationPasses);
        this.maxDeduplicationPasses = maxDeduplicationPasses;
    }

    /**
     * Returns whether the Maven dependency protection rule is active for this job.
     *
     * <p>When active, any {@code <dependency>} additions, removals, or modifications
     * in {@code pom.xml} files detected against the base branch trigger a correction
     * loop that instructs the agent to revert those changes. Changes to other parts
     * of {@code pom.xml} (plugin configuration, properties, etc.) are not affected.</p>
     *
     * @return {@code true} if Maven dependency changes are blocked
     */
    public boolean isEnforceMavenDependencies() {
        return enforceMavenDependencies;
    }

    /**
     * Sets whether the Maven dependency protection rule is active for this job.
     *
     * @param enforceMavenDependencies {@code true} to block {@code <dependency>} changes
     */
    public void setEnforceMavenDependencies(boolean enforceMavenDependencies) {
        this.enforceMavenDependencies = enforceMavenDependencies;
    }

    /** Returns whether the agent subprocess is launched inside a tmux session for this job. */
    public boolean isUseTmux() { return useTmux; }

    /** Sets whether the agent subprocess launches inside a tmux session; the runner also honours {@code AR_AGENT_USE_TMUX}. */
    public void setUseTmux(boolean useTmux) { this.useTmux = useTmux; }

    /**
     * Returns whether this job's sessions may bypass the agent runtime's
     * interactive permission prompts, and so may write the files that runtime
     * reserves for a human to approve — its own configuration and hooks,
     * environment files, credentials.
     *
     * <p>{@code false} unless granted, because the grant covers the guardrails
     * the session itself runs under. The controller decides per job, from the
     * workstream's own policy
     * (its {@code permitsAgentPermissionBypass} setting, received as this flag),
     * so no branch-naming convention is built into the platform.</p>
     *
     * @return {@code true} when the grant is in effect for this job
     * @see io.flowtree.jobs.agent.AgentRunRequest#isBypassPermissionPrompts()
     */
    public boolean isBypassAgentPermissionPrompts() { return bypassAgentPermissionPrompts; }

    /**
     * Sets whether this job's sessions may bypass the agent runtime's
     * permission prompts.
     *
     * @param bypassAgentPermissionPrompts {@code true} to grant the bypass
     */
    public void setBypassAgentPermissionPrompts(boolean bypassAgentPermissionPrompts) {
        this.bypassAgentPermissionPrompts = bypassAgentPermissionPrompts;
    }

    /**
     * Returns whether the organizational placement rule is active for this job.
     *
     * <p>When active, a correction session is run after the agent's primary work to
     * verify that new files are placed at the appropriate level of the module hierarchy.
     * If the agent moves no files after reviewing placement, the rule considers the
     * placement correct and exits.</p>
     *
     * @return {@code true} if organizational placement enforcement is enabled
     */
    public boolean isEnforceOrganizationalPlacement() {
        return enforceOrganizationalPlacement;
    }

    /**
     * Sets whether the organizational placement rule is active for this job.
     *
     * @param enforceOrganizationalPlacement {@code true} to enable placement enforcement
     */
    public void setEnforceOrganizationalPlacement(boolean enforceOrganizationalPlacement) {
        this.enforceOrganizationalPlacement = enforceOrganizationalPlacement;
    }

    /** Returns whether {@link ObjectOrientedDesignRule} runs (only while review is enabled); default {@code true}. */
    public boolean isObjectOrientedReviewEnabled() { return review.isObjectOrientedReviewEnabled(); }
    /** Sets whether {@link ObjectOrientedDesignRule} runs; it still requires review to be enabled. */
    public void setObjectOrientedReviewEnabled(boolean enabled) { review.setObjectOrientedReviewEnabled(enabled); }
    /** Returns whether {@link HpcDesignReviewRule} runs (only while review is enabled); default {@code true}. */
    public boolean isHpcDesignReviewEnabled() { return review.isHpcDesignReviewEnabled(); }
    /** Sets whether {@link HpcDesignReviewRule} runs; it still requires review to be enabled. */
    public void setHpcDesignReviewEnabled(boolean enabled) { review.setHpcDesignReviewEnabled(enabled); }
    /** Returns the review configuration, for {@link CodingAgentJobFactory} to populate. */
    ReviewConfig review() { return review; }

    /** Returns whether the {@link ReviewRule} (second-pass sanity check) is active; default {@code true}. */
    public boolean isReviewEnabled() { return review.isReviewEnabled(); }
    /** Sets whether the {@link ReviewRule} is active for this job; {@code false} to skip the review phase. */
    public void setReviewEnabled(boolean reviewEnabled) { review.setReviewEnabled(reviewEnabled); }
    /** Returns the per-job review pass cap; defaults to {@link #DEFAULT_MAX_REVIEW_PASSES}. */
    public int getMaxReviewPasses() { return review.getMaxReviewPasses(); }
    /** Sets the per-job review pass cap; must be positive. */
    public void setMaxReviewPasses(int maxReviewPasses) { review.setMaxReviewPasses(maxReviewPasses); }

    /** Returns whether this job collaborates with a peer over the workstream; default {@code false}. */
    public boolean isCollaborative() { return collaborative; }
    /** Sets whether this job collaborates with a peer; {@code true} to announce readiness and then work from messages. */
    public void setCollaborative(boolean collaborative) { this.collaborative = collaborative; }

    /** Returns whether the retrospective phase is active for this job; default {@code false}. */
    public boolean isRetrospectiveEnabled() { return retrospectiveEnabled; }
    /** Sets whether the retrospective phase is active for this job; {@code true} to enable retrospective analysis. */
    public void setRetrospectiveEnabled(boolean retrospectiveEnabled) { this.retrospectiveEnabled = retrospectiveEnabled; }

    /** Returns whether the falsification phase is active for this job; default {@code false}. */
    public boolean isFalsificationEnabled() { return falsificationEnabled; }
    /** Sets whether the falsification phase is active for this job; {@code true} to enable claim falsification after primary. */
    public void setFalsificationEnabled(boolean falsificationEnabled) { this.falsificationEnabled = falsificationEnabled; }
    /**
     * Sets the refutation findings block prepended to the next primary context
     * by the falsification bounce. Package-private; set and cleared by
     * {@link FalsificationPhase#bounceToPrimary(CodingAgentJob, String)}.
     *
     * @param findings the findings block, or {@code null} to clear it
     */
    void setFalsificationFindings(String findings) { this.falsificationFindings = findings; }

    /** Sets whether the per-job sensitive-file protections are active; operator-controlled, see {@link OperatorGrants}. */
    public void setSensitiveFileProtectionEnabled(boolean v) { operatorGrants.setSensitiveFileProtectionEnabled(v); }

    /** Returns the controller-signed HMAC bypass signature, or {@code null} if absent. */
    public String getSensitiveFileBypassSignature() { return operatorGrants.getSensitiveFileBypassSignature(); }

    /** Sets the controller-signed HMAC bypass signature; only the controller holds the signing secret. */
    public void setSensitiveFileBypassSignature(String signature) { operatorGrants.setSensitiveFileBypassSignature(signature); }

    /**
     * Returns this job's controller-signed operator grants, populated by
     * {@link CodingAgentJobFactory} and the wire codec.
     *
     * @return the grants; never {@code null}
     */
    @Override
    OperatorGrants operatorGrants() { return operatorGrants; }

    /** Returns the post-completion command; non-empty activates {@link PostCompletionCommandRule}. */
    public String getPostCompletionCommand() { return postCompletion.getCommand(); }

    /** Sets the post-completion command; non-empty activates {@link PostCompletionCommandRule}, clearing it resets the dependent values. */
    public void setPostCompletionCommand(String postCompletionCommand) { postCompletion.setCommand(postCompletionCommand); }

    /** Returns the per-job post-completion pass cap; defaults to {@link #DEFAULT_MAX_POST_COMPLETION_PASSES}. */
    public int getMaxPostCompletionPasses() { return postCompletion.getMaxPasses(); }

    /** Sets the per-job post-completion pass cap; must be positive (see {@link #DEFAULT_MAX_POST_COMPLETION_PASSES}). */
    public void setMaxPostCompletionPasses(int maxPostCompletionPasses) { postCompletion.setMaxPasses(maxPostCompletionPasses); }

    /** Returns the working directory for the post-completion command; {@code null} uses the job's working directory. */
    public String getPostCompletionWorkingDir() { return postCompletion.getWorkingDir(); }

    /** Sets the working directory for the post-completion command; {@code null} uses the job's working directory. */
    public void setPostCompletionWorkingDir(String postCompletionWorkingDir) { postCompletion.setWorkingDir(postCompletionWorkingDir); }

    /** Returns the post-completion command timeout in seconds; defaults to {@link PostCompletionCommandRule#DEFAULT_TIMEOUT_SECONDS}. */
    public int getPostCompletionTimeoutSeconds() { return postCompletion.getTimeoutSeconds(); }

    /** Sets the post-completion command timeout in seconds. */
    public void setPostCompletionTimeoutSeconds(int postCompletionTimeoutSeconds) { postCompletion.setTimeoutSeconds(postCompletionTimeoutSeconds); }

    /** Sets the current correction-session rule name; null for primary work. Package-private for tests. */
    void setCurrentActivity(String currentActivity) { this.currentActivity = currentActivity; }

    /** Returns the current correction-session rule name, or null for primary work. */
    String getCurrentActivity() { return currentActivity; }

    /** Sets the active review rule (or null); used by {@link EnforcementRunner} when assembling rules. */
    void setActiveReviewRule(ReviewRule activeReviewRule) { this.activeReviewRule = activeReviewRule; }

    /** Returns the active {@link ReviewRule} for the current review session, or {@code null}. */
    ReviewRule getActiveReviewRule() { return activeReviewRule; }

    /** Returns this job's audit of new types that resemble existing ones. */
    NewTypeAudit getNewTypeAudit() { return newTypeAudit; }

    /** Refuses the new types this job's {@link NewTypeAudit} has not settled. */
    @Override
    Map<String, String> getNewTypeRefusals() { return newTypeAudit.refusals(); }

    /** Marks that the post-completion command rule hit its retry cap. */
    void setPostCompletionCapHit(boolean postCompletionCapHit) { this.postCompletionCapHit = postCompletionCapHit; }

    /** Records the hard-failure flag directly, for tests that drive {@link #createEvent(Exception)} without a captured outcome. */
    void setPrimaryPhaseHardFailed(boolean primaryPhaseHardFailed) { primaryOutcome.setHardFailure(primaryPhaseHardFailed); }

    /** Returns whether the primary phase ended in a hard failure. */
    public boolean isPrimaryPhaseHardFailed() { return primaryOutcome.isHardFailure(); }

    /** Returns this job's primary-phase outcome; read by {@link CodingAgentJobEvent#statusFor} to grade by delivery. */
    PrimaryPhaseOutcome primaryOutcome() { return primaryOutcome; }

    /** Captures the primary phase's outcome from the accumulator before a later phase can overwrite it. */
    void capturePrimaryOutcome() { primaryOutcome.capture(accumulator); }

    /** Returns whether the post-completion command hit its retry cap. Package-private for event population. */
    boolean isPostCompletionCapHit() { return postCompletionCapHit; }
    /** Returns the instant at which {@link #doWork()} began. Package-private for event population. */
    Instant getSessionStartedAt() { return sessionStartedAt; }

    /**
     * Overrides the instant at which the job's agent work began.
     *
     * <p>Exists so a test can age a job past the wall-clock ceiling without
     * waiting for real time to pass; {@link #doWork()} stamps this itself in
     * normal operation.</p>
     *
     * @param sessionStartedAt the instant to treat as the start of the agent work
     */
    void setSessionStartedAt(Instant sessionStartedAt) {
        this.sessionStartedAt = sessionStartedAt;
    }
    /** Returns the retrospective phase collaborator, which owns its own telemetry. Package-private for event population. */
    RetrospectivePhase retrospectivePhase() { return retrospective; }
    /** Returns the falsification phase collaborator, which owns its own telemetry. Package-private for event population. */
    FalsificationPhase falsificationPhase() { return falsification; }

    /**
     * Records the inactivity-kill flag for the last session. Used by
     * {@link #isHardPrimaryFailure()} and normally set by
     * {@link #executeSingleRun()}; package-private so test spies that drive
     * {@link #executeSingleRun()} directly can mirror the production wiring.
     */
    void setWasKilledForInactivity(boolean killed) { restartGovernor.setWasKilledForInactivity(killed); }

    /** Returns the custom enforcement rules registered via {@link #addEnforcementRule}. */
    List<EnforcementRule> getCustomEnforcementRules() { return customEnforcementRules; }

    /**
     * Returns the legacy default-runner alias; equivalent to
     * {@link #getDefaultRunner()}. Delegates to {@link PhaseRunnerConfig}.
     *
     * @return the runner identifier
     */
    public String getRunnerName() { return phaseRunnerConfig.getRunnerName(); }

    /**
     * Sets the default runner (legacy alias for {@link #setDefaultRunner(String)}).
     * Delegates to {@link PhaseRunnerConfig}.
     *
     * @param runnerName a registered runner identifier; {@code null}/empty resets
     *                   to {@link AgentRunnerRegistry#CLAUDE}
     * @throws IllegalArgumentException when the runner is not registered
     */
    public void setRunnerName(String runnerName) { phaseRunnerConfig.setRunnerName(runnerName); }

    /**
     * Returns the default runner used when a phase has no override. Delegates to
     * {@link PhaseRunnerConfig}.
     *
     * @return the default runner identifier, never {@code null}
     */
    public String getDefaultRunner() { return phaseRunnerConfig.getDefaultRunner(); }

    /**
     * Sets the default runner. Delegates to {@link PhaseRunnerConfig}.
     *
     * @param runnerName a registered runner identifier; {@code null}/empty resets
     *                   to {@link AgentRunnerRegistry#CLAUDE}
     * @throws IllegalArgumentException when the runner is not registered
     */
    public void setDefaultRunner(String runnerName) { phaseRunnerConfig.setDefaultRunner(runnerName); }

    /**
     * Returns the runner to use for {@code phase}, falling back to the default.
     * Delegates to {@link PhaseRunnerConfig}.
     *
     * @param phase the lifecycle phase being dispatched
     * @return the runner identifier; never {@code null}
     */
    public String getRunnerForPhase(Phase phase) { return phaseRunnerConfig.getRunnerForPhase(phase); }

    /**
     * Sets the runner override for {@code phase}. Delegates to
     * {@link PhaseRunnerConfig}.
     *
     * @param phase      the phase to configure
     * @param runnerName a registered runner identifier, or {@code null}/empty to
     *                   clear the override
     * @throws IllegalArgumentException when {@code phase} is {@code null} or
     *                                  {@code runnerName} is not registered
     */
    public void setRunnerForPhase(Phase phase, String runnerName) {
        phaseRunnerConfig.setRunnerForPhase(phase, runnerName);
    }

    /**
     * Returns an immutable snapshot of the per-phase runner overrides. Delegates
     * to {@link PhaseRunnerConfig}.
     *
     * @return the override map; empty when no overrides are set
     */
    public Map<Phase, String> getRunnerByPhase() { return phaseRunnerConfig.getRunnerByPhase(); }

    /**
     * Returns the unified per-phase configuration bundle for this job. Delegates
     * to {@link PhaseRunnerConfig}.
     *
     * @return the bundle, never {@code null}
     */
    public PhaseConfigBundle getPhaseConfigBundle() { return phaseRunnerConfig.getPhaseConfigBundle(); }

    /**
     * Replaces the per-phase configuration bundle. Delegates to
     * {@link PhaseRunnerConfig}, which resyncs the legacy runner fields.
     *
     * @param bundle the new bundle; {@code null} resets to
     *               {@link PhaseConfigBundle#EMPTY}
     */
    public void setPhaseConfigBundle(PhaseConfigBundle bundle) { phaseRunnerConfig.setPhaseConfigBundle(bundle); }

    /**
     * Registers an additional enforcement rule to run after the agent completes
     * its primary work.
     *
     * <p>Custom rules are evaluated after all built-in rules (enforce-changes,
     * deduplication, maven-dependency-protection). Each rule is checked and
     * retried independently up to its configured {@link EnforcementRule#getMaxRetries()}
     * limit.</p>
     *
     * @param rule the rule to add; must not be {@code null}
     */
    public void addEnforcementRule(EnforcementRule rule) {
        if (rule == null) throw new IllegalArgumentException("rule must not be null");
        customEnforcementRules.add(rule);
    }

    /** Number of files modified during the most recent review session. */
    public int getReviewFilesModified() { return activeReviewRule != null ? activeReviewRule.getFilesModified() : 0; }
    /** Number of {@code memory_store} calls observed during the most recent review session. */
    public int getReviewMemoriesStored() { return activeReviewRule != null ? activeReviewRule.getMemoriesStored() : 0; }
    /** Whether the most recent review session exited with code 0. */
    public boolean isReviewExitedCleanly() { return activeReviewRule != null && activeReviewRule.isExitedCleanly(); }
    /** Whether at least one review session ran during this job. */
    public boolean isReviewRan() { return activeReviewRule != null && activeReviewRule.hasRun(); }

    /**
     * Returns the Claude Code session ID from the last execution.
     * Can be used to resume the session later.
     */
    public String getSessionId() {
        return accumulator.getSessionId();
    }

    /**
     * Returns the full output from the last execution.
     */
    public String getOutput() {
        return accumulator.getOutput();
    }

    /**
     * Returns the exit code from the last execution.
     */
    public int getExitCode() {
        return accumulator.getExitCode();
    }

    /**
     * Builds the full instruction prompt that wraps the user's request
     * with operational context for autonomous execution. When this job is
     * running an enforcement-rule correction session (non-null
     * {@link #currentActivity}), the outer {@code enforceChanges} preamble
     * and the enforcement-attempt retry preamble are suppressed so rule
     * correction prompts (which may accept "no changes" as resolution)
     * are not contradicted by the harness preamble.
     */
    String buildInstructionPrompt() {
        boolean inRuleCorrection = currentActivity != null && !currentActivity.isEmpty();
        return new InstructionPromptBuilder()
                .setPrompt(prompt)
                .setWorkstreamUrl(getWorkstreamUrl())
                .setProtectTestFiles(isProtectTestFiles())
                .setEnforceChanges(enforceChanges.isEnabled())
                .setEnforcementAttempt(enforcementAttempt)
                .setMaxEnforceChangesRetries(enforceChanges.getMaxRetries())
                .setCorrectionSession(inRuleCorrection)
                .setBaseBranch(getBaseBranch())
                .setTargetBranch(getTargetBranch())
                .setWorkingDirectory(getWorkingDirectory())
                .setMergeConflicts(getMergeConflicts())
                .setMaxBudgetUsd(maxBudgetUsd)
                .setMaxTurns(maxTurns)
                .setTaskId(getTaskId())
                .setPlanningDocument(planningDocument)
                .setDependentRepoPaths(getDependentRepoPaths())
                .setBranchPullRequests(BranchPullRequests.forJob(this))
                .setGitHubMcpEnabled(true)
                .setGitTamperingViolation(gitTamperingViolation)
                .setInvalidFilesViolation(invalidFilesViolation)
                .setInactivityRestartAttempt(restartGovernor.getInactivityRestartAttempt())
                .setFalsificationFindings(falsificationFindings)
                .setCollaborative(collaborative)
                .setConversationCatchUp(conversationCatchUp())
                .setBranchRefusal(BranchRefusal.renderStanding(resolveWorkstreamUrl()))
                .build();
    }

    /**
     * Renders the conversation a relaunched collaborative session missed, or
     * {@code null} when this is the job's first attempt or the job is not
     * collaborative. Every restart path — inactivity, enforcement retry,
     * guardrail violation — loses the conversation the same way, so the test
     * is simply whether an attempt has run before: either an earlier logical
     * session, or an earlier attempt within the current session's inactivity
     * retry loop (an inactivity relaunch does not increment
     * {@link RestartGovernor#getSessionsLaunched()}).
     *
     * @return the rendered catch-up block, or {@code null}
     */
    String conversationCatchUp() {
        if (!collaborative) return null;
        boolean firstAttemptOfFirstSession = restartGovernor.getSessionsLaunched() <= 1
                && restartGovernor.getInactivityRestartAttempt() == 0;
        if (firstAttemptOfFirstSession) return null;
        return new ConversationCatchUp(resolveWorkstreamUrl(), getTaskId()).render();
    }

    /**
     * Configures the MCP config builder with current job state. Package
     * private so the dispatch-capable plumbing (job flag to builder to
     * allowed-tools CSV) can be exercised end to end in a unit test.
     */
    void configureMcpBuilder() { runRequestFactory.configureMcpBuilder(); }

    /**
     * Composes the allowed-tools CSV handed to the launched agent.
     * {@link #configureMcpBuilder()} must run first so the builder reflects
     * current job state.
     *
     * @return the composed comma-separated allowed-tools list
     */
    String buildComposedAllowedTools() { return runRequestFactory.buildComposedAllowedTools(); }

    /**
     * Default maximum number of correction attempts per enforcement rule.
     * Used by all built-in rules and as the default for custom rules added via
     * {@link #addEnforcementRule(EnforcementRule)}.
     */
    public static final int DEFAULT_MAX_RULE_RETRIES = 5;

    /**
     * Hard cap on total correction attempts across all rules in
     * {@link #runEnforcementRules()}; bounds the otherwise-unbounded outer
     * loop so a chronically broken agent cannot spin forever.
     */
    public static final int DEFAULT_MAX_TOTAL_ENFORCEMENT_ATTEMPTS = 25;

    /**
     * Absolute ceiling on the number of times the outer enforcement loop will
     * re-enter any single rule within one job.  This is a safety net: per-rule
     * caps ({@link EnforcementRule#getMaxRetries()}) are the primary mechanism,
     * but a bug in the exhaustion-tracking logic could allow a rule to re-enter
     * indefinitely.  A value of 10 is far beyond any normal rule's per-pass
     * budget (e.g. commit-message has cap=2, deduplication has cap=3) so it will
     * not trip in ordinary operation but prevents runaway cost from any future
     * bug like the infinite loop described in the task.
     */
    public static final int DEFAULT_MAX_RULE_ENTRIES = 10;

    @Override
    protected void doWork() {
        if (sessionStartedAt == null) sessionStartedAt = Instant.now();
        executeSingleRun();

        // Capture the primary phase outcome before any enforce_changes retry
        // overwrites exitCode with a successful result.
        capturePrimaryOutcome();

        // Learn whether the agent reported itself blocked (job_report_blocked);
        // a reported block skips enforcement and ends the job BLOCKED.
        accumulator.setBlockReport(BlockReport.fetch(resolveWorkstreamUrl(), getTaskId(),
                accumulator.hasPermissionDenials()));

        // Falsification runs after primary and before enforcement so review/dedup
        // see the redone tree; skipped when primary hard-failed (nothing sound to falsify).
        falsification.reset();
        if (falsificationEnabled && !primaryOutcome.isHardFailure()) {
            runFalsificationPhase();
        }

        // Git integrity violations handled by onGitTampering in GitManagedJob.
        if (!hasAgentCommitted()) {
            runEnforcementRules();
        }
        // Retrospective phase runs after enforcement rules; produces memories, not code.
        retrospective.reset();
        if (retrospectiveEnabled) {
            runReflectionPhase();
        }
    }

    /**
     * Runs all active enforcement rules in sequence, delegating to
     * {@link EnforcementRunner}.
     *
     * <p>For each rule that detects a violation, a correction session is started
     * and the check is repeated until the violation is resolved or the rule's
     * maximum retry count is exhausted. Rules are independent: a failure in one
     * rule does not prevent subsequent rules from running.</p>
     *
     * <p>Exits early if the agent commits during a correction session — the
     * tampering-detection path in {@link GitManagedJob} handles that case.</p>
     */
    void runEnforcementRules() {
        new EnforcementRunner(this).run();
    }

    /**
     * Runs the retrospective phase — a single agent session that analyzes the
     * primary phase transcript for tool-use and context-efficiency improvement
     * opportunities.
     *
     * <p>The session runs after all enforcement rules have completed, regardless
     * of whether the agent produced a commit. It produces memories, not code
     * changes, so it cannot trigger re-entry into the enforcement loop even
     * when {@link #hasAgentCommitted()} returns {@code false}.</p>
     *
     * <p>Delegates to {@link RetrospectivePhase#run(CodingAgentJob)}; package-private
     * so test spies can override it to suppress real session dispatch.</p>
     */
    void runReflectionPhase() {
        retrospective.run(this);
    }

    /**
     * Runs the falsification phase after primary and before
     * {@link #runEnforcementRules()}; delegates to
     * {@link FalsificationPhase#run(CodingAgentJob)}. Package-private so test
     * spies can override it to suppress real session dispatch.
     */
    void runFalsificationPhase() {
        falsification.run(this);
    }

    /** Returns the cumulative cost for {@code modelKey}; used by {@link RetrospectivePhase} to isolate session cost. */
    double getCostForModel(String modelKey) {
        return costTracker.costForModel(modelKey);
    }

    /** Returns the cumulative cost across every model; used by {@link ObjectOrientedDesignRule} to cost its sessions. */
    double getTotalCost() { return costTracker.total(); }

    /** Returns whether a session's cost was lost to an inactivity kill, making {@link #getTotalCost()} a lower bound. */
    boolean isCostIncomplete() { return costTracker.isIncomplete(); }

    /**
     * Runs a correction session via {@link CorrectionSession}.
     * Overridable so test spies can suppress real dispatch.
     *
     * @param correctionPrompt prompt for this session
     * @param activity         the rule/phase name used as the activity tag
     */
    protected void runCorrectionSession(String correctionPrompt, String activity) {
        CorrectionSession.run(this, correctionPrompt, activity);
    }

    /**
     * Resolves a completion-time push reconciliation conflict by running a
     * focused conflict-resolution agent session.
     *
     * <p>Unlike {@link #onGitTampering()}, which restarts the full primary
     * session, this runs a narrow {@code "resolve these markers, nothing else"}
     * correction session via {@link #runCorrectionSession(String, String)} tagged
     * with {@link Phase#PUSH_CONFLICT_RESOLUTION}. After this returns,
     * {@link GitPushReconciler} verifies the markers are gone, stages the
     * resolved files, and makes the merge commit.</p>
     *
     * @param repoPath        repository containing the conflict (primary working
     *                        directory or a dependent repo sibling)
     * @param conflictedFiles paths, relative to {@code repoPath}, left unmerged
     * @return always {@code true}; the reconciler verifies the actual outcome
     */
    @Override
    protected boolean onPushConflict(String repoPath, List<String> conflictedFiles) {
        warn("Resolving push reconciliation conflict in " + repoPath
                + " (" + conflictedFiles.size() + " file(s))");
        harnessStatus().unusual("Push reconciliation conflict in " + repoPath
                + " — running focused conflict-resolution session");
        String correctionPrompt = PushConflictPromptBuilder.build(this, repoPath, conflictedFiles);
        runCorrectionSession(correctionPrompt, Phase.PUSH_CONFLICT_RESOLUTION.wireName());
        return true;
    }

    /** Publishes the harness's base-branch merge when the agent reported the work already done. */
    @Override
    protected boolean publishesBaseSync() { return accumulator.isBlockedAlreadyDone(); }

    @Override
    protected boolean onGitTampering() {
        String violation = getTamperingDescription();
        warn("Agent tampered with git: " + violation
            + " -- destroying all changes and restarting session");
        harnessStatus().unusual("Git tampering detected (" + violation
            + ") — destroying changes and restarting session");

        // The GIT_TAMPERING_RESTART phase lets the per-phase runner map route
        // this restart to a more conservative agent than the primary work.
        gitTamperingViolation = violation;
        restartAfterViolation(Phase.GIT_TAMPERING_RESTART, () -> gitTamperingViolation = null);
        return true;
    }

    @Override
    protected boolean onInvalidFilesDetected(List<String> invalidFiles) {
        String violation = String.join(", ", invalidFiles);
        warn("Agent left binary files in the working tree: " + violation
            + " -- restarting session to clean up");
        harnessStatus().unusual("Binary file litter detected (" + violation
            + ") — restarting session to remove it");

        invalidFilesViolation = violation;
        restartAfterViolation(null, () -> invalidFilesViolation = null);
        return true;
    }

    /**
     * Restarts the primary agent session after a {@link GitManagedJob} guardrail
     * tripped (git tampering, binary-file litter), restoring the prior activity
     * tag and clearing the violation afterward so its prompt warning does not
     * bleed into later retries. The caller sets the violation field whose
     * warning {@link #buildInstructionPrompt()} prepends before calling this.
     *
     * @param restartPhase   phase tag routing the restart to a runner, or
     *                       {@code null} to restart in the natural phase
     * @param clearViolation resets the violation field once the session returns
     */
    private void restartAfterViolation(Phase restartPhase, Runnable clearViolation) {
        String previousActivity = currentActivity;
        if (restartPhase != null) {
            currentActivity = restartPhase.wireName();
        }
        try {
            executeSingleRun();
        } finally {
            currentActivity = previousActivity;
            clearViolation.run();
        }
    }

    /**
     * Executes a single agent session via the configured {@link AgentRunner},
     * retrying on inactivity kills through {@link RestartGovernor}.
     *
     * <p>Refuses to launch — returning without running anything — when the
     * {@link RestartGovernor} reports a stop condition (global session cap,
     * dollar budget, or turn budget exhausted). This is the single chokepoint
     * through which every restart path passes, so no path can run away.
     * Package-private to allow test subclasses to override.</p>
     *
     * <p>A session that reports a required MCP server as unavailable ran
     * without the instruction protocol that server carries, so its output is
     * not trusted. What that costs depends on whether the phase touches the
     * working tree ({@link Phase#modifiesWorkingTree()}). One that does has
     * left untrusted content there, indistinguishable from the work around it,
     * so the {@link IllegalStateException} thrown here takes the job down the
     * error path and nothing is committed — that covers the primary session,
     * every correction phase, and the post-revert
     * {@link Phase#GIT_TAMPERING_RESTART}, whose tree has already been reset.
     * The retrospective touches nothing a commit can reach, so losing its
     * tools costs only that phase: the loss is recorded through
     * {@link RestartGovernor#stopLaunching(String)} — every further session
     * would configure the same server and find it missing again — and the work
     * the earlier phases produced still reaches the commit.</p>
     *
     * <p>While the session runs, the job's {@link JobRun} stage names its
     * {@link Phase}, the one record of which session is running; it returns to
     * the previous stage only when the session ends normally, so a failure
     * that ends the job here is recorded as having ended it in this session.</p>
     */
    void executeSingleRun() {
        if (!restartGovernor.beginSession()) {
            warn("Agent session not launched -- " + restartGovernor.blockReason());
            harnessStatus().unusual("Agent session not launched -- " + restartGovernor.blockReason());
            return;
        }

        CommitMessageBuilder.deleteStaleCommitTxt(this);

        File outputDir = new File(FlowtreeArtifacts.OUTPUT_CAPTURE_DIRECTORY);
        if (!outputDir.exists()) outputDir.mkdirs();
        String outputFile = FlowtreeArtifacts.OUTPUT_CAPTURE_DIRECTORY + "/" + KeyUtils.generateKey() + ".json";
        Path outputCapturePath = Path.of(outputFile);

        Phase currentPhase = resolveCurrentPhase();
        String previousStage = execution().enter("running the " + currentPhase.wireName() + " session");
        AgentRunner runner = resolveRunner(currentPhase);
        String placement = describePlacement();
        PhaseConfig effective = resolveEffectivePhaseConfig(currentPhase);
        harnessStatus().phaseEntry(currentPhase, runner.getName(), effective, placement);
        harnessStatus().recordPhaseEntry(currentPhase, runner.getName(), effective, placement);
        runRequestFactory.ensurePushedTools();
        configureMcpBuilder();
        String mcpConfigJson = mcpConfigBuilder.buildMcpConfig();
        String composedAllowedTools = buildComposedAllowedTools();

        if (getTargetBranch() != null) {
            log("Target branch: " + getTargetBranch());
        }
        if (enforcementAttempt > 0) {
            log("enforce_changes retry: restarting from PRIMARY (retry " + enforcementAttempt + ")");
        }

        String modelKey = effective.toModelKey();

        accumulator.setOutput("");
        AgentRunResult finalResult = restartGovernor.runWithInactivityRetries(runner.getName(), attempt -> {
            AgentRunRequest request = buildRunRequest(
                    composedAllowedTools, mcpConfigJson, outputCapturePath, attempt);
            AgentRunResult result = runner.run(request, this);
            accumulator.setOutput(result.rawOutput());
            if (result.killedForInactivity()) costTracker.markIncomplete();
            return result;
        });

        if (finalResult != null) {
            absorbResult(finalResult);
            costTracker.record(runner.getName(), modelKey, finalResult.costUsd());
            if (finalResult.lostCostBeforeReporting()) costTracker.markIncomplete();
        }
        harnessStatus().phaseExit(currentPhase, finalResult);
        log("Output saved to: " + outputFile);
        if (finalResult != null && finalResult.hasUnavailableRequiredMcpServer()) {
            if (currentPhase.modifiesWorkingTree()) {
                throw new IllegalStateException(finalResult.describeUnavailableRequiredMcpServers());
            }
            restartGovernor.stopLaunching(finalResult.describeUnavailableRequiredMcpServers());
            warn(currentPhase.wireName() + " phase: "
                    + finalResult.describeUnavailableRequiredMcpServers());
            harnessStatus().unusual(currentPhase.wireName() + " phase lost a required MCP server;"
                    + " no further phase will run and the primary session's work is kept");
            execution().enter(previousStage);
            return;
        }

        if (getOutputConsumer() != null) {
            getOutputConsumer().accept(new CodingAgentJobOutput(
                getTaskId(), prompt, accumulator.getOutput(), accumulator.getSessionId(), accumulator.getExitCode()));
        }
        execution().enter(previousStage);
    }

    /**
     * Resolves the {@link AgentRunner} to use for {@code phase}. Delegates to
     * {@link PhaseRunnerConfig#resolveRunner(Phase)}.
     *
     * @param phase the lifecycle phase being dispatched; may be {@code null}
     * @return the runner, never {@code null}
     */
    AgentRunner resolveRunner(Phase phase) { return phaseRunnerConfig.resolveRunner(phase); }

    /**
     * Identifies which {@link Phase} is currently being dispatched.
     *
     * <p>Reads {@link #currentActivity} (already populated by
     * {@link #runCorrectionSession(String, String)} or
     * {@link #onGitTampering()}). Returns {@link Phase#PRIMARY} for the
     * initial session and falls back to {@link Phase#PRIMARY} for any
     * activity tag that does not correspond to a known phase.</p>
     *
     * @return the resolved phase, never {@code null}
     */
    Phase resolveCurrentPhase() {
        return Phase.fromActivity(currentActivity);
    }

    /**
     * Builds the {@link AgentRunRequest} for the current session; delegates to
     * {@link AgentRunRequestFactory#buildRunRequest(String, String, Path, int)}.
     * Package-private for tests.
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
        return runRequestFactory.buildRunRequest(
                composedAllowedTools, mcpConfigJson, outputCapturePath, attempt);
    }

    /** Effective {@link PhaseConfig} for {@code phase}; delegates to {@link PhaseRunnerConfig}. */
    PhaseConfig resolveEffectivePhaseConfig(Phase phase) {
        return phaseRunnerConfig.resolveEffectivePhaseConfig(phase);
    }

    /** Returns the lazily-created harness status reporter (no-op when no workstream URL is set). */
    HarnessStatusReporter harnessStatus() {
        if (harnessStatus == null) {
            harnessStatus = new HarnessStatusReporter(resolveWorkstreamUrl(), this::postJson);
        }
        return harnessStatus;
    }

    /**
     * Returns this job's cost tracker (per-runner/per-model USD cost plus the
     * incomplete-cost flag), read by {@link CodingAgentJobEvent#forJob}.
     *
     * @return this job's cost tracker
     */
    JobCostTracker getCostTracker() {
        return costTracker;
    }

    /**
     * Returns this job's {@link RestartGovernor} — the single authority that
     * decides whether another agent session may be launched. Consulted by
     * {@link EnforcementRunner} and exposed for tests.
     *
     * @return this job's restart governor
     */
    RestartGovernor restartGovernor() {
        return restartGovernor;
    }

    /**
     * Returns this job's {@link PostCompletionConfig}, populated by
     * {@link CodingAgentJobFactory} from its own configuration.
     *
     * @return this job's post-completion configuration
     */
    PostCompletionConfig postCompletion() {
        return postCompletion;
    }

    /**
     * Returns this job's {@link JobSessionAccumulator}, whose cumulative cost
     * and turn totals the {@link RestartGovernor} reads to enforce the job-wide
     * dollar and turn budgets.
     *
     * @return this job's session accumulator
     */
    JobSessionAccumulator sessionAccumulator() {
        return accumulator;
    }

    /**
     * Returns whether the most recent {@link #executeSingleRun()} call produced
     * no usable work — the final attempt's
     * {@link io.flowtree.jobs.agent.AgentRunResult.EndState#COULD_NOT_START}
     * classification. A session that ran and was then killed by a signal is not
     * a hard failure; it is graded by what it delivered.
     */
    boolean isHardPrimaryFailure() {
        return accumulator.getLastEndState() == AgentRunResult.EndState.COULD_NOT_START;
    }

    /**
     * Absorbs {@code result} into the {@link JobSessionAccumulator}. Across
     * primary and correction sessions, duration / cost / turn metrics are
     * summed; identification fields (session id, stop reason) track only the
     * latest session.
     *
     * @param result the result returned by {@link AgentRunner#run}
     */
    void absorbResult(AgentRunResult result) {
        accumulator.absorb(result);
    }

    /** Delegates to {@link CommitMessageBuilder#isAuthored(CodingAgentJob)}. */
    @Override
    protected boolean hasAuthoredCommitMessage() {
        return commitMessageBuilder.isAuthored(this);
    }

    /**
     * Creates the completion event for this job, already carrying the job's
     * final execution state; see {@link CodingAgentJobEvent#forJob}.
     */
    @Override
    protected CodingAgentJobEvent createEvent(Exception error) {
        return CodingAgentJobEvent.forJob(this, error);
    }

    @Override
    protected boolean validateChanges() throws Exception {
        // Test-hiding audit gated on BOTH protectTestFiles AND the new
        // sensitiveFileProtectionEnabled flag.
        if (isProtectTestFiles() && isSensitiveFileProtectionEnabled()
                && workOutcome().refuse(new TestHidingAudit(getWorkingDirectory(),
                        getDependentRepoPaths(), getBaseBranch()).audit(this))) {
            return false;
        }

        // Deduplication SPAWN mode: fire-and-forget follow-up job after primary work.
        // DEDUP_LOCAL is handled inline by DeduplicationRule in runEnforcementRules().
        if (DEDUP_SPAWN.equals(deduplicationMode)) {
            DeduplicationSpawner.submitSpawnJob(extractNewMethodNames(),
                    getBaseBranch(),
                    resolveWorkstreamUrl(), this::postJson, this::log, this::warn);
        }

        return true;
    }

    /** Returns new Java method names introduced since the base branch. */
    List<String> extractNewMethodNames() {
        String base = getBaseBranch() != null ? getBaseBranch() : "master";
        return GitOperations.extractNewMethodNames(getWorkingDirectory(), base, this::warn);
    }

    /** Returns paths of files that are new on the branch since the base branch. */
    List<String> extractNewFilePaths() {
        String base = getBaseBranch() != null ? getBaseBranch() : "master";
        return GitOperations.extractNewFilePaths(getWorkingDirectory(), base, this::warn);
    }

    /**
     * Returns paths of files that differ between the working tree (including
     * uncommitted changes) and the base branch: new files first, then every
     * other changed path, excluding scratch space. A non-ASCII path is listed as itself, not quoted.
     *
     * @return the changed paths, without duplicates; never {@code null}
     */
    List<String> extractChangedFilePaths() {
        String base = getBaseBranch() != null ? getBaseBranch() : "master";
        Set<String> changed = new LinkedHashSet<>(extractNewFilePaths());
        try {
            for (String line : executeGitWithOutput("-c", "core.quotepath=off", "diff", "--name-only", "origin/" + base).split("\n")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty() && !GitOperations.isExcludedPath(trimmed)) changed.add(trimmed);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warn("Failed to list changed files: " + e.getMessage());
        } catch (IOException e) {
            warn("Failed to list changed files: " + e.getMessage());
        }
        return new ArrayList<>(changed);
    }

    /**
     * Returns how the commit message was produced ({@code "agent"}, {@code "prompt_fallback"},
     * or {@code "commit_rule_recovered"}). Populated on the first call to
     * {@link #getCommitMessage(String)} for the primary repository.
     *
     * @return the source tag, or {@code null} if no commit has been made yet
     */
    public String getCommitMessageSource() {
        return commitMessageBuilder.getSource();
    }

    @Override
    protected String getCommitMessage(String repoRoot) {
        return commitMessageBuilder.resolveForRepo(this, repoRoot);
    }

    /** Returns the builder that resolves this job's commit message and its fallbacks. */
    CommitMessageBuilder commitMessageBuilder() {
        return commitMessageBuilder;
    }

    /**
     * Replaces the builder this job resolves its commit message with. Call
     * before the job runs. A seam for tests that run the whole job against a
     * builder carrying a known defect; production code never calls it.
     *
     * @param builder the commit-message builder this job uses from now on
     */
    void setCommitMessageBuilder(CommitMessageBuilder builder) {
        commitMessageBuilder = builder;
    }

    /**
     * Replaces the builder this job assembles its MCP configuration with, and
     * the request factory that reads it. Call before the job runs. A seam
     * for tests that run the whole job against a builder carrying a known
     * defect; production code never calls it.
     *
     * @param builder the MCP configuration builder this job uses from now on
     */
    void setMcpConfigBuilder(McpConfigBuilder builder) {
        mcpConfigBuilder = builder;
        runRequestFactory = new AgentRunRequestFactory(this, builder);
    }

    /**
     * Resolves a path relative to the working directory.
     *
     * @param filename the path relative to the working directory
     * @return the resolved {@link Path}
     */
    Path resolveWorkingPath(String filename) {
        String workDir = getWorkingDirectory();
        if (workDir != null) {
            return Path.of(workDir, filename);
        }
        return Path.of(filename);
    }

    @Override
    public String encode() {
        StringBuilder sb = new StringBuilder(super.encode());
        CodingAgentJobCodec.appendEncoded(sb, this);
        restartGovernor.appendEncoded(sb);
        postCompletion.appendEncoded(sb);
        enforceChanges.appendEncoded(sb);
        review.appendEncoded(sb);
        operatorGrants.appendEncoded(sb);
        phaseRunnerConfig.appendEncoded(sb);
        return sb.toString();
    }

    @Override
    public void set(String key, String value) {
        if (!restartGovernor.applySetting(key, value)
                && !postCompletion.applySetting(key, value)
                && !enforceChanges.applySetting(key, value)
                && !review.applySetting(key, value)
                && !operatorGrants.applySetting(key, value)
                && !CodingAgentJobCodec.applySetting(this, key, value)) {
            super.set(key, value);
        }
    }

    /**
     * Replaces the per-phase runner overrides with the decoded contents of
     * {@code wireValue}. Called by {@link CodingAgentJobCodec} for the
     * {@code runners} wire key; delegates to {@link PhaseRunnerConfig}.
     *
     * @param wireValue the encoded runner map
     */
    void applyRunnerMap(String wireValue) {
        phaseRunnerConfig.applyRunnerMap(wireValue, this::warn);
    }

    /** Backward-compatible alias for {@link CodingAgentJobFactory}; new code should use that class directly. */
    public static class Factory extends CodingAgentJobFactory {
        /** Default constructor for deserialization. */
        public Factory() { super(); }
        /** Creates a factory with the specified prompts. */
        public Factory(String... prompts) { super(prompts); }
        /** Creates a factory with the specified prompts list. */
        public Factory(List<String> prompts) { super(prompts); }
    }
}
