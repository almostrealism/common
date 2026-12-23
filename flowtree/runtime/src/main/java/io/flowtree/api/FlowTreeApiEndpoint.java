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

package io.flowtree.api;

import fi.iki.elonen.NanoHTTPD;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.channel.MemoryIntegration;
import io.flowtree.channel.MemoryService;
import io.flowtree.Server;
import io.flowtree.job.AbstractJobFactory;
import io.flowtree.job.JobFactory;
import io.flowtree.jobs.BlockReportRegistry;
import io.flowtree.jobs.CodingAgentJob;
import io.flowtree.jobs.CodingAgentJobFactory;
import io.flowtree.jobs.JobDeliverable;
import io.flowtree.jobs.CompletionListenerFanout;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.jobs.McpConfigBuilder;
import io.flowtree.jobs.PostCompletionCommandValidator;
import io.flowtree.jobs.agent.PhaseConfigBundle;
import io.flowtree.msg.NodeProxy;
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.flowtree.controller.FlowTreeController;
import io.flowtree.controller.JobLifecycleRecorder;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.github.PullRequest;
import io.flowtree.github.RunnerMonitor;
import io.flowtree.tracker.TaskCloseOutReconciler;
import io.flowtree.tracker.TrackerService;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.RemediationBudgetGuard;
import io.flowtree.controller.RemediationEscalation;
import io.flowtree.controller.RemediationOutcomeReporter;
import io.flowtree.controller.RemediationStateStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.submission.ResourceLimitOverrides;
import io.flowtree.submission.SubmissionConfigResolver;
import io.flowtree.workstream.MailboxRegistry;
import io.flowtree.workstream.Workstream;
import io.flowtree.slack.SlackListener;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.StandardJob;
import org.almostrealism.io.AlertRecipients;
import org.almostrealism.util.SmsOptOutRegistry;
import io.flowtree.workstream.WorkspaceEntry;
import io.flowtree.workstream.WorkspaceSecretEntry;
import io.flowtree.submission.PhaseConfigResolver;

/**
 * HTTP API endpoint for FlowTree orchestration.
 *
 * <p>This server uses NanoHTTPD to expose a REST API for agent communication
 * and programmatic job submission. MCP tools running inside Claude Code sessions
 * call this endpoint to send messages back to channels, and external systems
 * (such as GitHub Actions) use it to submit new jobs.</p>
 *
 * <h2>URL Pattern</h2>
 * <table>
 *   <tr><th>Method</th><th>Path</th><th>Body</th><th>Description</th></tr>
 *   <tr><td>POST</td><td>/api/workstreams/{id}/messages</td><td>{@code {"text":"..."}}</td><td>Post a message to the workstream's channel</td></tr>
 *   <tr><td>POST</td><td>/api/workstreams/{id}/jobs/{jobId}/messages</td><td>{@code {"text":"..."}}</td><td>Post a message to the job's thread</td></tr>
 *   <tr><td>GET</td><td>/api/workstreams/{id}/mailbox?since=&amp;wait=&amp;exclude=&amp;limit=&amp;tail=</td><td>--</td><td>Read the workstream's conversation, blocking until a peer posts — see {@link MailboxEndpointHandler}</td></tr>
 *   <tr><td>GET/POST</td><td>/api/channels?workspaceId=, /api/channels/{ws}/{name}[/use]</td><td>{@code {"description","archived"}}</td><td>List, use and update FlowTree memory channels — see {@link ChannelEndpointHandler}</td></tr>
 *   <tr><td>POST</td><td>/api/workstreams/{id}/submit</td><td>{@code {"prompt":"..."}}</td><td>Submit a new job to connected agents</td></tr>
 *   <tr><td>POST</td><td>/api/workstreams/{id}/phase-config</td><td>{@code {"defaultPhaseConfig":{...}}} (optional)</td><td>Explain per-phase runner/model/effort/provider resolution and sources; dry-run validator — see {@link PhaseConfigQueryHandler}</td></tr>
 *   <tr><td>POST</td><td>/api/submit</td><td>{@code {"prompt":"...","targetBranch":"...","repoUrl":"...","createWorkstreamIfMissing":true}}</td><td>Submit a job, resolving the workstream from the request body and optionally creating it</td></tr>
 *   <tr><td>POST</td><td>/api/workstreams</td><td>{@code {"defaultBranch":"...","baseBranch":"...","planningDocument":"..."}}</td><td>Register a new workstream (auto-creates Slack channel)</td></tr>
 *   <tr><td>POST</td><td>/api/workstreams/{id}/update</td><td>{@code {"channelId":"...","channelName":"..."}}</td><td>Update an existing workstream</td></tr>
 *   <tr><td>POST</td><td>/api/workstreams/{id}/settled-ci</td><td>{@code {"branch":"..."}}</td><td>Start the workstream's settled CI for a branch without a job ending — see {@link SettledCiHandler}</td></tr>
 *   <tr><td>POST</td><td>/api/workstreams/{id}/archive|/unarchive|/delete</td><td>{@code {"archiveSlackChannel":true}} or {@code {"force":false}}</td><td>Archive, unarchive, or delete a workstream — see {@link WorkstreamLifecycleHandler}</td></tr>
 *   <tr><td>POST</td><td>/api/workstreams/{id}</td><td>{@code {"jobId":"...","status":"..."}}</td><td>Receive a status event for the workstream</td></tr>
 *   <tr><td>POST</td><td>/api/workstreams/{id}/jobs/{jobId}</td><td>{@code {"jobId":"...","status":"..."}}</td><td>Receive a job status event</td></tr>
 *   <tr><td>POST|GET</td><td>/api/workstreams/{id}/jobs/{jobId}/blocked</td><td>{@code {"category":"...","detail":"...","rerunRequiredLabels":{...}}} (POST; the labels are optional)</td><td>Record or read an agent's claim that the job is blocked, and its request to continue on other Node labels — see {@link BlockedEndpointHandler}</td></tr>
 *   <tr><td>GET</td><td>/api/github/proxy?url=...</td><td>--</td><td>Proxy a GET request to the GitHub API</td></tr>
 *   <tr><td>POST</td><td>/api/github/proxy?url=...</td><td><i>raw JSON payload</i></td><td>Proxy a POST request to the GitHub API</td></tr>
 *   <tr><td>PUT</td><td>/api/github/proxy?url=...</td><td><i>raw JSON payload</i></td><td>Proxy a PUT request to the GitHub API</td></tr>
 *   <tr><td>PATCH</td><td>/api/github/proxy?url=...</td><td><i>raw JSON payload</i></td><td>Proxy a PATCH request to the GitHub API</td></tr>
 *   <tr><td>GET</td><td>/api/runners/select?required=&amp;fleets=&amp;org=</td><td>--</td><td>Which {@code runs-on} a job should use — see {@link RunnerQueryHandler}</td></tr>
 *   <tr><td>GET</td><td>/api/runners?org=</td><td>--</td><td>List the organization's self-hosted runners (diagnostics)</td></tr>
 *   <tr><td>GET</td><td>/api/workstreams</td><td>--</td><td>List registered workstreams. Filters: {@code workspaceId},
 *       {@code repoUrl} (matched on repository identity, so SSH and HTTPS spellings of one repository are equivalent),
 *       {@code dispatchCapable} ({@code true}/{@code false}), {@code archived} ({@code true}/{@code false}; supersedes
 *       {@code includeArchived}, the older coarser parameter, which is still honoured when {@code archived} is absent),
 *       {@code lifecycle} (exact-match on the classification added by {@code includeLifecycle}, applied after
 *       enrichment). An empty query value counts as absent. Enrichments: {@code includeStatus} (adds
 *       {@code lastJobId}, {@code lastJobStatus}, {@code lastJobAt}, {@code lastJobStartedAt},
 *       {@code lastJobFinishedAt}), {@code includePullRequest} (adds {@code pullRequest}), {@code includePullRequestState}
 *       (adds {@code pullRequestState} and {@code prCount} from a GitHub lookup keyed by {@code defaultBranch}),
 *       {@code includeLifecycle} (adds {@code lifecycle} and {@code lifecycleReason}; honours {@code idleDays},
 *       default 14). All enrichments default to off; see {@link WorkstreamListing#toJson} for the full
 *       contract.</td></tr>
 *   <tr><td>GET</td><td>/api/workstreams/{id}/jobs</td><td>--</td><td>List recent jobs for a workstream; optional {@code limit} query param</td></tr>
 *   <tr><td>GET</td><td>/api/workstreams/{id}/jobs/active</td><td>--</td><td>List jobs still recorded as running for a workstream, newest first. Each entry is a JSON
 *       object carrying {@code jobId}, {@code workstreamId}, {@code startedAt}, {@code heartbeatAt} (ISO-8601 instants,
 *       omitted when absent), {@code ageSeconds} (elapsed since {@code STARTED}), {@code sinceHeartbeatSeconds} (elapsed
 *       since the last status event or heartbeat; falls back to {@code ageSeconds} for jobs that have not yet posted
 *       one), {@code node} (when known), {@code state} ({@code RUNNING} or {@code UNRESPONSIVE}) and {@code description}.
 *       An empty array is returned when nothing is running or the controller is configured without job stats.</td></tr>
 *   <tr><td>GET</td><td>/api/workstreams/{id}/jobs/pending</td><td>--</td><td>List jobs submitted but not yet started, each with a
 *       derived {@code state} of {@code SUBMITTED} or {@code LOST} — see {@link io.flowtree.controller.PendingJob}</td></tr>
 *   <tr><td>POST</td><td>/api/jobs/{jobId}/heartbeat</td><td>{@code {"node":"...","phase":"..."}}</td><td>Record a job's timed
 *       liveness heartbeat — see {@link StatsQueryHandler}</td></tr>
 *   <tr><td>GET</td><td>/api/tracker/claimable</td><td>--</td><td>Count the claimable tasks of a tracker release — see {@link TrackerQueryHandler}</td></tr>
 *   <tr><td>POST</td><td>/api/tracker/claim</td><td>{@code {"project","release","workstreamId"}}</td><td>Claim the next ready task of a release for a workstream</td></tr>
 *   <tr><td>GET/POST</td><td>/api/workstream-registrations[/audit|/override|/verdict]</td><td>see {@link RegistrationEndpoints}</td><td>The workstream registration record and the owner's controls over it</td></tr>
 *   <tr><td>GET</td><td>/api/jobs/{jobId}</td><td>--</td><td>Look up a specific job event by ID</td></tr>
 *   <tr><td>GET</td><td>/api/workstreams/{id}/rescues|/refusal, /api/jobs/{jobId}/rescue.patch</td><td>--</td><td>Failed work: rescued jobs, the standing validation refusal, a kept rescue patch — see {@link JobQueryHandler}</td></tr>
 *   <tr><td>GET</td><td>/api/config/accept-automated-jobs</td><td>--</td><td>Check whether automated job submissions are accepted</td></tr>
 *   <tr><td>POST</td><td>/api/config/accept-automated-jobs</td><td>{@code {"accept":true}}</td><td>Enable or disable automated job submissions</td></tr>
 *   <tr><td>GET</td><td>/api/health</td><td>--</td><td>Health check; response includes {@code server_time} (ISO-8601 UTC)</td></tr>
 *   <tr><td>GET</td><td>/api/agents</td><td>--</td><td>Enumerate available runners, phases, model names, the built-in default runner, and the connected nodes with the labels and busy state each reported</td></tr>
 *   <tr><td>GET</td><td>/api/stats</td><td>--</td><td>Weekly job statistics ({@code thisWeek}/{@code lastWeek}, computed in UTC) from the configured
 *       {@link io.flowtree.controller.JobStatsStore} — see {@link StatsQueryHandler}</td></tr>
 *   <tr><td>GET</td><td>/api/stats/daily</td><td>--</td><td>Agent wall-clock time per day across every workstream, for
 *       {@code from}..{@code to} in time zone {@code tz} — see {@link io.flowtree.controller.DailyAgentTime}</td></tr>
 *   <tr><td>GET</td><td>/api/throughput/window?preset=&amp;from=&amp;to=&amp;workstream=</td><td>--</td><td>Windowed throughput
 *       retrospective (jobs by outcome, spend, tokens, per-kind/runner/model breakdowns) from the configured
 *       {@link io.flowtree.controller.JobStatsStore}. Supply either {@code preset} ({@code 1h}/{@code 3h}/{@code 6h}/{@code 24h}/{@code 7d})
 *       or both {@code from} and {@code to} as ISO-8601 instants, never both forms; optional {@code workstream} filter — see {@link ThroughputQueryHandler}</td></tr>
 *   <tr><td>POST</td><td>/api/alerts</td><td>{@code {"text":"...","recipients":["..."],"severity":"INFO"}}</td><td>Deliver free-form text to named
 *       recipients, subject to a per-caller rate limit — see {@link AlertRequestHandler}</td></tr>
 * </table>
 *
 * @author Michael Murray
 * @see SlackNotifier
 * @see FlowTreeController
 */
// TODO(review): file is approaching the 1600-line checkstyle FileLength hard limit (currently ~1580); plan a split into focused collaborators before it crosses the limit.
public class FlowTreeApiEndpoint extends NanoHTTPD implements ConsoleFeatures, StandardJob.SubmissionPath {

    /** Default port for the API endpoint. */
    public static final int DEFAULT_PORT = 7780;
    /**
     * Matches {@code /api/workstreams/{wsId}} with optional {@code /jobs/{jobId}}
     * and optional action suffix ({@code /messages}, {@code /submit},
     * {@code /update}, {@code /archive}, {@code /unarchive}, {@code /delete},
     * {@code /blocked}, {@code /settled-ci}).
     */
    private static final Pattern WORKSTREAM_PATTERN = Pattern.compile(
        "/api/workstreams/([^/]+)(?:/jobs/([^/]+))?(/messages|/submit|/update|/archive|/unarchive|/delete|/blocked|/settled-ci)?"
    );

    /**
     * Aggregation over every configured per-workspace {@link SlackNotifier}.
     * Handlers resolve the owning notifier for a workstream (or the primary
     * notifier when there is no workspace context) by going through the
     * registry. In single-workspace mode the registry wraps a single primary
     * notifier; in multi-workspace mode it carries one notifier per Slack
     * team ID plus the primary for operations with no workspace context yet.
     */
    private final NotifierRegistry notifiers;

    /** Maps tool names to the local filesystem paths of their definition files. */
    private final Map<String, Path> toolFiles = new HashMap<>();
    /** Maps GitHub organisation names to their API access tokens. */
    private Map<String, String> githubOrgTokens = new HashMap<>();

    /** Maps GitHub org names to the workspace ID that owns them; used by registration routing. */
    private Map<String, String> orgToWorkspaceId = new HashMap<>();

    /** Resolves a Slack workspace ID to its entry for the workspace runner layer. */
    private Function<String, WorkspaceEntry> workspaceLookup = id -> null;
    /** Opens the primary and companion pull requests for jobs that asked for them. */
    private final AutoPullRequestPublisher autoPrPublisher;

    /**
     * Job IDs legitimately submitted with {@code selfNotify=true}, recorded at
     * submission time by {@link #shellCommandSubmissionHandler()}. A completion
     * event's self-notify flag is resolved by membership in this set rather than
     * trusted from the posted status body -- otherwise any caller able to POST a
     * completion event could set {@code selfNotify=true} on it and trigger a
     * self-wake even for a job that was never validated as an eligible shell job.
     */
    private final Set<String> selfNotifyJobs = ConcurrentHashMap.newKeySet();

    /** Handles all {@code /api/github/proxy} requests and GitHub PR creation. */
    private final GitHubProxyHandler githubProxyHandler;

    /** Starts a workstream's settled CI on job completion and on demand. */
    private final SettledCiHandler settledCiHandler;

    /** Answers {@code GET /api/runners/select} and {@code GET /api/runners} for CI. */
    private final RunnerQueryHandler runnerQueryHandler;

    /** Handles all {@code /api/secrets/*} endpoint requests and token generation. */
    private final SecretsRequestHandler secretsHandler;

    /** Serves the read-only job record endpoints. */
    private final JobQueryHandler jobQueryHandler;

    /** Reads request bodies for every route, including PATCH bodies NanoHTTPD discards. */
    private final RequestBodyReader bodyReader = new RequestBodyReader();

    /**
     * The SMS alerting surface: {@code POST /api/alerts} and the inbound
     * SignalWire webhook, with the recipient directory and opt-out state they
     * share. Starts with an empty directory so the alert route answers
     * coherently before {@link #setAlertRecipients(AlertRecipients)} is called.
     */
    private final AlertEndpoints alertEndpoints = new AlertEndpoints(bodyReader::read);

    /**
     * Handles {@code /api/stats}, the active-job listing, and heartbeat
     * recording.
     *
     * <p>Initialised to a store-less handler rather than left null: every
     * caller would otherwise need its own null check, and a controller
     * configured without job stats is a supported configuration, not an error.
     * The store-less handler answers each of those requests with its
     * documented "not configured" result.</p>
     */
    private StatsQueryHandler statsQueryHandler = new StatsQueryHandler(null);

    /**
     * Writes the controller-owned job-state transitions (submitted → started →
     * terminal) to the stats store, independent of any notifier. Initialised
     * store-less and replaced by {@link #setStatsStore(JobStatsStore)} so a
     * controller configured without job stats records nothing rather than
     * failing. This is the collaborator that keeps job-state persistence out of
     * {@link io.flowtree.slack.SlackNotifier}: a workspace with no Slack
     * notifier still gets a complete job row at submit, start, and terminal.
     */
    private JobLifecycleRecorder jobLifecycleRecorder = new JobLifecycleRecorder(null);

    /** Submit-time per-PR remediation gate; a no-op until {@link #setRemediationStore}. */
    private RemediationBudgetGuard remediationGuard = new RemediationBudgetGuard(null, 0, null);

    /** Handles {@code GET /api/agents} metadata requests. */
    private final AgentsQueryHandler agentsQueryHandler = new AgentsQueryHandler();

    /**
     * Handles {@code GET /api/throughput/*} retrospective queries. Reads the
     * stats store through the live {@link #statsQueryHandler} so a store swap is
     * picked up without reconstructing the handler.
     */
    private final ThroughputQueryHandler throughputQueryHandler =
            new ThroughputQueryHandler(() -> statsQueryHandler.store());

    /** The kill switch for automated submissions and its config endpoint. */
    private final AutomatedJobsSwitch automatedJobs = new AutomatedJobsSwitch();

    /** Receives GitHub webhook deliveries and announces them in workstream channels. */
    private final GitHubWebhookHandler githubWebhook;

    /** Local FlowTree server used to submit jobs received via the HTTP API. */
    private Server server;
    /** Slack listener that receives inbound messages and dispatches them to jobs. */
    private SlackListener listener;
    /**
     * Fan-out for completion-listener wake-up jobs. Wired by
     * {@link io.flowtree.controller.FlowTreeController} after the
     * controller, server, and stats store are all constructed.
     * {@code null} when not wired (e.g. in unit tests that exercise
     * only the registration / update handlers); the status-event
     * handler skips the fanout in that case so a misconfigured test
     * harness cannot crash the controller.
     */
    private CompletionListenerFanout completionListenerFanout;
    /**
     * Holds the per-workstream conversations that {@code /messages} appends to
     * and {@code /mailbox} reads from. Memory-only until
     * {@link #setDataDirectory(File)} roots it in the controller's data
     * directory.
     */
    private MailboxRegistry mailboxes = new MailboxRegistry();
    /** The controller's record of the blocks agents reported, keyed by job id. */
    private final BlockReportRegistry blockReports = new BlockReportRegistry();
    /** The ar-memory server, the memory channel registry and the workspace push. */
    private final MemoryIntegration memory;
    /** The workstream registration record, its gate, and the owner's controls over both. */
    private final RegistrationEndpoints registrations;

    /** Channel conversations; {@code null} until {@link #setDataDirectory} opens the registry. */
    private ChannelMessageHandler channelMessages;
    /** Base URL of the ar-manager HTTP server (e.g., "http://ar-manager:8010"). */
    private String arManagerUrl;

    /** The tracker service; {@code null} until configured. */
    private TrackerService tracker;
    /** Answers {@code GET /api/tracker/claimable} and {@code POST /api/tracker/claim}; {@code null} until configured. */
    private TrackerQueryHandler trackerQueryHandler;
    /** Closes out claimed tracker tasks whose branch finished; {@code null} until started. */
    private TaskCloseOutReconciler taskCloseOut;
    /** Pushed-tools configuration JSON forwarded to every submitted job. */
    private String pushedToolsConfig;
    /**
     * Dispatch path to {@link #server}, shared by every submission path;
     * {@code null} until {@link #setServer(Server)} is called.
     */
    private DelayedJobQueue delayedJobs;

    /**
     * Durable store of serialized factories for accepted-but-unfinished jobs,
     * so a {@code SUBMITTED} job survives a controller restart. {@code null}
     * until {@link #setDataDirectory(File)} roots it in the data directory.
     */
    private PendingJobRecovery pendingJobRecovery;

    /**
     * Re-runs a job that ended blocked on the Node labels its agent named; see {@link BlockedJobRerun}.
     * It submits through {@link #submitRequest}, not {@link #submit}: a re-run is the controller's own
     * decision, never a person's, so no exemption meant for a person's command may apply to it.
     */
    private final BlockedJobRerun blockedRerun;

    /**
     * Creates a new API endpoint on the specified port, using a single
     * primary notifier (legacy single-workspace mode).
     *
     * @param port     the port to listen on
     * @param notifier the notifier to delegate message operations to
     */
    public FlowTreeApiEndpoint(int port, SlackNotifier notifier) {
        this(port, notifier, null);
    }

    /**
     * Creates a new API endpoint on the specified port with explicit
     * per-workspace notifiers. Handlers resolve the owning workspace for
     * each workstream ID and route operations to the matching notifier;
     * list operations aggregate across every workspace.
     *
     * @param port                 the port to listen on
     * @param primaryNotifier      the notifier used when a workstream has no
     *                             known workspace (e.g. during registration
     *                             before a workspace has been chosen)
     * @param notifiersByWorkspace Slack team ID to notifier, or {@code null}
     *                             / empty for single-workspace mode
     */
    public FlowTreeApiEndpoint(int port, SlackNotifier primaryNotifier,
            Map<String, SlackNotifier> notifiersByWorkspace) {
        super(port);
        this.notifiers = new NotifierRegistry(primaryNotifier, notifiersByWorkspace);
        this.memory = new MemoryIntegration(notifiers);
        this.registrations = new RegistrationEndpoints(notifiers, () -> tracker, bodyReader::read);
        notifiers.addCompletionListener(memory);
        this.githubProxyHandler = new GitHubProxyHandler(githubOrgTokens);
        this.settledCiHandler = new SettledCiHandler(notifiers::workstreamFor, githubProxyHandler, bodyReader);
        this.runnerQueryHandler = new RunnerQueryHandler(new RunnerMonitor(githubProxyHandler));
        this.autoPrPublisher = new AutoPullRequestPublisher(githubProxyHandler);
        this.secretsHandler = new SecretsRequestHandler(notifiers);
        this.jobQueryHandler = new JobQueryHandler(this.notifiers, () -> statsQueryHandler);
        this.githubWebhook = new GitHubWebhookHandler(notifiers, bodyReader);
        this.blockedRerun = new BlockedJobRerun(
                jobId -> pendingJobRecovery == null ? null : pendingJobRecovery.submission(jobId),
                body -> submitRequest(body, false), automatedJobs::isAccepting,
                (jobId, reason) -> statsQueryHandler.recordTriggerReason(jobId, reason),
                notifiers::postWorkstreamNotice);
        notifiers.addCompletionListener(blockedRerun);
    }

    /** Sets the FlowTree server used for job submission, and the dispatch queue bound to it. */
    public void setServer(Server server) {
        this.server = server;
        this.delayedJobs = new DelayedJobQueue(server);
    }

    /** Returns whether the job with {@code taskId} is still held by its requested submission delay. */
    public boolean isDispatchDeferred(String taskId) {
        return delayedJobs != null && delayedJobs.isPending(taskId);
    }

    /**
     * Sets the SlackListener used for job creation, and gives it this
     * endpoint as the submission path for the standard jobs its slash
     * commands submit.
     *
     * @param listener the listener, or {@code null}
     */
    public void setListener(SlackListener listener) {
        this.listener = listener;
        if (listener != null) listener.setSubmissionPath(this);
    }

    /**
     * Sets the {@link CompletionListenerFanout} used to spawn wake-up
     * jobs when a workstream's terminal completion fires its
     * listeners. Wired by
     * {@link io.flowtree.controller.FlowTreeController} after the
     * server, stats store, and listener are all constructed so the
     * fanout has everything it needs (kill-switch supplier, server
     * for {@code addTask}, ar-manager URL, shared secret, etc.).
     *
     * @param fanout the fan-out to invoke from the status-event
     *               handler; {@code null} disables the feature
     *               (status events still record normally)
     */
    public void setCompletionListenerFanout(CompletionListenerFanout fanout) {
        this.completionListenerFanout = fanout;
    }

    /**
     * Sets per-organization GitHub tokens for the proxy endpoint.
     *
     * <p>When a proxy request includes an {@code org} query parameter,
     * the matching token from this map is used instead of the default
     * instance-level token.</p>
     *
     * @param githubOrgTokens map of organization name to token
     */
    public void setGithubOrgTokens(Map<String, String> githubOrgTokens) {
        this.githubOrgTokens = githubOrgTokens != null ? githubOrgTokens : new HashMap<>();
        githubProxyHandler.setGithubOrgTokens(this.githubOrgTokens);
    }

    /**
     * Sets the GitHub-org → workspace mapping used by
     * {@link WorkstreamRegistrationHandler#handleRegister} to derive the target workspace from
     * the submitted {@code repoUrl} when no explicit {@code workspaceId}
     * is provided.
     *
     * @param orgToWorkspaceId map of org name to workspace ID
     */
    public void setOrgToWorkspaceId(Map<String, String> orgToWorkspaceId) {
        this.orgToWorkspaceId = orgToWorkspaceId != null
                ? new HashMap<>(orgToWorkspaceId) : new HashMap<>();
    }

    /** Sets the workspace lookup feeding the workspace layer of {@link SubmissionConfigResolver}; {@code null} disables it. */
    public void setWorkspaceLookup(Function<String, WorkspaceEntry> lookup) {
        this.workspaceLookup = lookup != null ? lookup : id -> null;
    }

    /**
     * Returns the workspace lookup registered via
     * {@link #setWorkspaceLookup(Function)}, or {@code null} when none is
     * configured. The completion-listener fan-out uses this to resolve
     * the workspace for a listener workstream and propagate any
     * workspace-level routing defaults.
     */
    public WorkspaceEntry workspaceLookupOrNull(String workspaceId) {
        if (workspaceId == null || workspaceId.isEmpty()) return null;
        WorkspaceEntry entry = workspaceLookup.apply(workspaceId);
        return entry;
    }

    /** Rename hook for {@code newId} on workspace config; {@code null} disables. */
    private BiFunction<String, String, Boolean> workspaceRenameHook;
    /** Sets the workspace rename hook. */
    public void setWorkspaceRenameHook(BiFunction<String, String, Boolean> hook) { this.workspaceRenameHook = hook; }

    /**
     * Sets the base URL of the ar-memory HTTP server used for storing messages
     * as memories and receiving the workspace set; the token comes from the environment.
     *
     * @param url the memory server base URL (e.g., "http://localhost:8020")
     */
    public void setMemoryServerUrl(String url) {
        memory.setService(MemoryService.fromEnvironment(url));
    }

    /** Returns the ar-memory integration: server, channel registry and workspace push. */
    public MemoryIntegration getMemoryIntegration() { return memory; }

    /**
     * Sets the base URL of the ar-manager HTTP server used for
     * workstream management and token-based authentication.
     *
     * @param url the ar-manager base URL (e.g., "http://ar-manager:8010")
     */
    public void setArManagerUrl(String url) {
        this.arManagerUrl = url;
    }

    /**
     * Points {@code GET /api/tracker/claimable}, {@code POST /api/tracker/claim}
     * and the GitHub webhook's merge archive offers at the tracker service.
     *
     * @param url       the tracker base URL (e.g., "http://ar-tracker:8030")
     * @param authToken the tracker bearer token, or {@code null} when it has none
     */
    public void setTrackerService(String url, String authToken) {
        this.tracker = new TrackerService(url, authToken);
        this.trackerQueryHandler = new TrackerQueryHandler(tracker, notifiers);
        githubWebhook.setTracker(tracker);
    }

    /**
     * Starts closing out claimed tracker tasks when their branch's pull request
     * merges or is closed (see {@link TaskCloseOutReconciler}). Requires the
     * tracker service and the listener (its absence means no workstreams have
     * been registered); resolves each workstream by its persistent id through
     * {@link NotifierRegistry#workstreamFor(String)} rather than the listener's
     * channel-keyed map, which omits workstreams without a channel. Does nothing
     * without the tracker and listener or when already started. Stopped by
     * {@link #stop()}.
     */
    public synchronized void startTaskCloseOut() {
        if (taskCloseOut != null || tracker == null || listener == null) return;
        taskCloseOut = new TaskCloseOutReconciler(tracker,
                notifiers::workstreamFor,
                githubProxyHandler::listPullRequestsForBranch);
        taskCloseOut.start();
    }

    /** Stops serving requests and stops task close-out. */
    @Override
    public void stop() {
        synchronized (this) {
            if (taskCloseOut != null) {
                taskCloseOut.stop();
                taskCloseOut = null;
            }
            if (pendingJobRecovery != null) {
                pendingJobRecovery.close();
                pendingJobRecovery = null;
            }
        }
        super.stop();
    }

    /**
     * Sets the pushed-tools configuration JSON forwarded to every submitted
     * job. Format matches {@link FlowTreeController#getPushedToolsConfig()}.
     *
     * @param config the JSON configuration; may be {@code null}
     */
    public void setPushedToolsConfig(String config) {
        this.pushedToolsConfig = config;
    }

    /**
     * Registers a pushed tool file that can be served via
     * {@code GET /api/tools/{name}}.
     *
     * @param name     the tool server name as declared in {@code workstreams.yaml}
     * @param filePath the path to the Python source file on disk
     */
    public void registerToolFile(String name, Path filePath) {
        toolFiles.put(name, filePath);
    }

    /**
     * Roots the endpoint's durable state in the controller's data directory, so
     * it survives a restart: workstream conversations replace their memory-only
     * default, and the serialized factory of every accepted job is persisted for
     * {@link #recoverPendingJobs()}. A recovery store opened by an earlier call
     * is closed before it is replaced.
     *
     * @param dataDirectory the controller's data directory; conversations are
     *                      written to its
     *                      {@value MailboxRegistry#DIRECTORY_NAME} subdirectory
     *                      the workstream registration record to its
     *                      {@value io.flowtree.workstream.RegistrationLedger#FILE_NAME} file,
     *                      and recoverable factories to its
     *                      {@value PendingJobRecovery#DATABASE_NAME} database
     */
    public synchronized void setDataDirectory(File dataDirectory) {
        memory.openChannels(dataDirectory);
        registrations.open(dataDirectory);
        this.mailboxes = new MailboxRegistry(
                new File(dataDirectory, MailboxRegistry.DIRECTORY_NAME));
        this.channelMessages = new ChannelMessageHandler(memory.getChannels(), notifiers, mailboxes,
                memory, bodyReader::read, this::errorResponse);
        if (pendingJobRecovery != null) pendingJobRecovery.close();
        this.pendingJobRecovery = new PendingJobRecovery(
                new File(dataDirectory, PendingJobRecovery.DATABASE_NAME).getAbsolutePath());
        this.pendingJobRecovery.initialize();
    }

    /**
     * Re-dispatches every job the stats store still reports as {@code SUBMITTED}
     * for which a serialized factory was persisted, so work the controller
     * accepted but had not yet started survives a restart.
     *
     * <p>Called once at controller startup, after the endpoint and its dispatch
     * queue are wired. Each recovered factory is handed to the same dispatch
     * path a fresh submission uses. Re-dispatch is idempotent: only jobs still
     * {@code SUBMITTED} are re-run (a job that already started has been promoted
     * to {@code STARTED} and is skipped), a job this process already dispatched
     * (submitted after {@link #start} but before this sweep) is skipped, and
     * the existing {@code job_timing} row is reused rather than duplicated. A
     * no-op when no recovery store or dispatch queue is configured.</p>
     */
    public void recoverPendingJobs() {
        if (pendingJobRecovery == null || delayedJobs == null) return;
        JobStatsStore store = statsQueryHandler.store();
        if (store == null) return;

        Set<String> pendingIds = new HashSet<>();
        for (PendingJob job : store.getPendingJobs(null)) {
            pendingIds.add(job.jobId());
        }
        int recovered = pendingJobRecovery.recover(pendingIds,
                factory -> delayedJobs.submit(factory, 0));
        if (recovered > 0) {
            log("Re-dispatched " + recovered + " pending job(s) after restart");
        }
    }

    /**
     * Returns the registry holding each workstream's conversation.
     *
     * @return the mailbox registry; never {@code null}
     */
    public MailboxRegistry getMailboxRegistry() {
        return mailboxes;
    }

    /**
     * Sets the stats store for the {@code /api/stats} endpoint.
     *
     * @param statsStore the stats store, or null to disable stats queries
     */
    public void setStatsStore(JobStatsStore statsStore) {
        this.statsQueryHandler = new StatsQueryHandler(statsStore);
        this.jobLifecycleRecorder = new JobLifecycleRecorder(statsStore);
    }

    /**
     * Installs the per-PR remediation record store: wires the
     * submit-time budget gate and extends the lifecycle recorder to record each
     * pass. Call after {@link #setStatsStore}.
     *
     * @param store the remediation record store, or null to leave it disabled
     */
    public void setRemediationStore(RemediationStateStore store) {
        RemediationEscalation escalation =
                new RemediationEscalation(githubProxyHandler::escalationFor);
        this.remediationGuard = RemediationBudgetGuard.forChannel(store, notifiers, escalation);
        this.jobLifecycleRecorder = new JobLifecycleRecorder(statsQueryHandler.store(), store,
                new RemediationOutcomeReporter(githubProxyHandler, notifiers::workstreamFor));
    }

    /**
     * Sets the named recipients reachable through {@code POST /api/alerts}.
     *
     * @param recipients the recipient directory built from configuration
     */
    public void setAlertRecipients(AlertRecipients recipients) {
        alertEndpoints.setRecipients(recipients);
    }

    /**
     * Configures SMS compliance: the handle → number map used to recognise an
     * opted-out recipient, and the opt-out record shared by the alert handler
     * and the inbound {@code POST /api/sms/inbound} webhook.
     *
     * @param numbers handle → destination number, or {@code null} for none
     * @param optOut  the opt-out record, or {@code null} to disable opt-out
     */
    public void setSmsCompliance(Map<String, String> numbers, SmsOptOutRegistry optOut) {
        alertEndpoints.setCompliance(numbers, optOut);
    }

    /**
     * Sets the shared secret used to validate HMAC temporary tokens.
     *
     * <p>When set, the secrets retrieve endpoint validates inbound workstream HMAC
     * tokens. The secret also serves as the admin token for management endpoints.</p>
     *
     * @param sharedSecret the shared secret string
     */
    public void setSharedSecret(String sharedSecret) {
        secretsHandler.setSharedSecret(sharedSecret);
    }

    /**
     * Sets the in-memory secrets index used by the {@code /api/secrets/*} endpoints.
     *
     * @param cache workspace-ID → (secret-name → entry) map
     */
    public void setSecretsCache(
            Map<String, Map<String, WorkspaceSecretEntry>> cache) {
        secretsHandler.setSecretsCache(cache);
    }

    /**
     * Returns whether automated job submissions are currently accepted.
     *
     * @return {@code true} if automated jobs are accepted, {@code false} otherwise
     */
    public boolean isAcceptAutomatedJobs() {
        return automatedJobs.isAccepting();
    }

    /**
     * Sets whether automated job submissions are accepted.
     *
     * @param accept {@code true} to accept automated jobs, {@code false} to reject them
     */
    public void setAcceptAutomatedJobs(boolean accept) {
        automatedJobs.setAccepting(accept);
    }

    /**
     * Sets the secret GitHub signs webhook deliveries with. Until it is set,
     * {@value GitHubWebhookHandler#PATH} refuses every delivery.
     *
     * @param secret the webhook secret, or {@code null} to refuse deliveries
     */
    public void setGitHubWebhookSecret(String secret) {
        githubWebhook.setSecret(secret);
    }

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        Method method = session.getMethod();

        if (Method.GET.equals(method) && "/api/health".equals(uri)) {
            String serverTime = Instant.now().toString();
            return newFixedLengthResponse(Response.Status.OK,
                    "application/json",
                    "{\"status\":\"ok\",\"server_time\":\"" + serverTime + "\"}");
        }

        if (Method.GET.equals(method) && "/api/agents".equals(uri)) {
            return agentsQueryHandler.handle(server);
        }

        if (Method.POST.equals(method) && "/api/alerts".equals(uri)) {
            return alertEndpoints.handleAlert(session);
        }

        if (Method.POST.equals(method) && InboundSmsHandler.PATH.equals(uri)) {
            return alertEndpoints.handleInbound(session);
        }

        if (Method.GET.equals(method) && "/api/tracker/claimable".equals(uri)) {
            return trackerQueryHandler == null
                    ? errorResponse("tracker service not configured")
                    : trackerQueryHandler.handleClaimable(session, this::errorResponse);
        }

        if (Method.POST.equals(method) && "/api/tracker/claim".equals(uri)) {
            return trackerQueryHandler == null
                    ? newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, "application/json",
                            "{\"ok\":false,\"error\":\"tracker service not configured\"}")
                    : trackerQueryHandler.handleClaim(bodyReader.read(session), this::errorResponse);
        }

        if (Method.GET.equals(method) && uri.startsWith("/api/stats")) {
            return statsQueryHandler.handleQuery(session, this::errorResponse);
        }

        if (Method.GET.equals(method) && "/api/throughput/window".equals(uri)) {
            return throughputQueryHandler.handleWindow(session, this::errorResponse);
        }

        if (Method.GET.equals(method) && "/api/workstreams".equals(uri)) {
            return newFixedLengthResponse(Response.Status.OK, "application/json",
                    WorkstreamListing.toJson(session, notifiers.allWorkstreams(),
                            statsQueryHandler, githubProxyHandler));
        }

        if (Method.GET.equals(method) && uri.startsWith("/api/workstreams/")
                && uri.endsWith("/blocked")) {
            int jobsIdx = uri.indexOf("/jobs/");
            String jobId = jobsIdx < 0 ? null
                    : uri.substring(jobsIdx + "/jobs/".length(), uri.length() - "/blocked".length());
            return blockedEndpointHandler().handleGet(jobId);
        }

        if (Method.GET.equals(method) && uri.startsWith("/api/workstreams/")
                && uri.endsWith("/mailbox")) {
            String workstreamId = uri.substring("/api/workstreams/".length(),
                    uri.length() - "/mailbox".length());
            return mailboxEndpointHandler().handle(session, workstreamId);
        }

        Response registrationResp = registrations.handleIfMatches(method, uri, session);
        if (registrationResp != null) return registrationResp;
        Response jobResp = jobQueryHandler.handleIfMatches(method, uri, session);
        if (jobResp != null) return jobResp;

        if (AutomatedJobsSwitch.PATH.equals(uri)) {
            Response response = automatedJobs.handle(method,
                    Method.POST.equals(method) ? bodyReader.read(session) : null);
            if (response != null) return response;
        }

        if ("/api/github/proxy".equals(uri)
                && (Method.GET.equals(method) || Method.POST.equals(method)
                    || Method.PUT.equals(method) || Method.PATCH.equals(method))) {
            return githubProxyHandler.handle(session, method, bodyReader::read, this::errorResponse);
        }

        if (Method.GET.equals(method) && uri.startsWith("/api/runners")) {
            return runnerQueryHandler.handle(session, method, uri, this::errorResponse);
        }

        Response workspaceConfigResp = workspaceConfigHandler().handleIfMatches(uri, session);
        if (workspaceConfigResp != null) return workspaceConfigResp;
        Response channelResp = new ChannelEndpointHandler(memory.getChannels(), notifiers, channelMessages,
                bodyReader::read, this::errorResponse).handleIfMatches(uri, session);
        if (channelResp != null) return channelResp;
        if (Method.POST.equals(method)) {
            if ("/api/submit".equals(uri)) {
                return handleSubmit(bodyReader.read(session), null, false);
            }

            if (GitHubWebhookHandler.PATH.equals(uri)) {
                return githubWebhook.handle(session);
            }

            if ("/api/pr-events".equals(uri)) {
                return newFixedLengthResponse(Response.Status.OK, "application/json",
                        pullRequestEventHandler().handleJson(bodyReader.read(session)));
            }

            if (uri.startsWith("/api/jobs/") && uri.endsWith("/heartbeat")) {
                String jobId = uri.substring("/api/jobs/".length(),
                        uri.length() - "/heartbeat".length());
                return statsQueryHandler.handleHeartbeat(jobId, bodyReader.read(session));
            }

            if ("/api/workstreams".equals(uri)) {
                return workstreamRegistrationHandler().handleRegister(session);
            }
            if (uri.startsWith("/api/workstreams/") && uri.endsWith("/phase-config")) {
                String workstreamId = uri.substring("/api/workstreams/".length(),
                        uri.length() - "/phase-config".length());
                return phaseConfigQueryHandler().handle(workstreamId, bodyReader.read(session));
            }
            Matcher m = WORKSTREAM_PATTERN.matcher(uri);
            if (m.matches()) {
                String workstreamId = m.group(1);
                String jobId = m.group(2);       // null if no /jobs/{id}
                String suffix = m.group(3);      // /messages, /submit, or null

                if ("/messages".equals(suffix)) {
                    return messageEndpointHandler().handle(session, workstreamId, jobId);
                } else if ("/blocked".equals(suffix)) {
                    return blockedEndpointHandler().handlePost(session, jobId);
                } else if ("/submit".equals(suffix)) {
                    return handleSubmit(bodyReader.read(session), workstreamId, false);
                } else if ("/update".equals(suffix)) {
                    return workstreamRegistrationHandler().handleUpdate(session, workstreamId);
                } else if ("/settled-ci".equals(suffix)) {
                    return settledCiHandler.handleStart(session, workstreamId);
                } else if ("/archive".equals(suffix)) {
                    return lifecycleHandler().handleArchive(session, workstreamId);
                } else if ("/unarchive".equals(suffix)) {
                    return lifecycleHandler().handleUnarchive(session, workstreamId);
                } else if ("/delete".equals(suffix)) {
                    return lifecycleHandler().handleDelete(session, workstreamId);
                } else {
                    return statusEventHandler().handle(bodyReader.read(session), workstreamId);
                }
            }
        }

        if (Method.GET.equals(method) && uri.startsWith("/api/tools/")) {
            return new ToolDownloadHandler(toolFiles)
                    .handle(uri.substring("/api/tools/".length()));
        }

        if (uri.startsWith("/api/secrets") && (Method.GET.equals(method)
                || Method.PUT.equals(method) || Method.DELETE.equals(method))) {
            return secretsHandler.handle(session, method, uri, bodyReader::read, this::errorResponse);
        }

        return newFixedLengthResponse(Response.Status.NOT_FOUND,
                MIME_PLAINTEXT, "Not found");
    }

    /**
     * Handles {@code POST /api/workstreams/{id}/submit} for programmatic job submission.
     *
     * <p>Workstream resolution: explicit {@code workstreamId} in body takes priority, then
     * {@code targetBranch} match, then the URL path parameter. When nothing matches and the
     * body sets {@code createWorkstreamIfMissing} to {@code true}, a workstream is registered
     * for {@code targetBranch} and {@code repoUrl} (both required in that case) and the job
     * proceeds on it; the response then carries {@code workstreamCreated: true}. This lets an
     * automated caller such as a CI auto-resolve job work on any branch without a workstream
     * having been registered by hand first. Supports optional per-job
     * overrides for {@code model}, {@code effort}, {@code maxTurns}, {@code maxBudgetUsd},
     * {@code postCompletionCommand}, {@code postCompletionWorkingDir},
     * {@code postCompletionTimeoutSeconds}, {@code maxDeduplicationPasses}, {@code maxEnforceChangesRetries},
     * {@code maxPostCompletionPasses}, and {@code deliverable} (see {@link JobDeliverable}).</p>
     *
     * <p>{@code bypassAgentPermissionPrompts=true} grants this job alone the agent runtime's
     * permission-prompt bypass (see {@link CodingAgentJobFactory#setBypassAgentPermissionPrompts}),
     * in addition to any grant the workstream's branch policy makes. It is never written back to
     * the workstream, so the next job on the branch does not inherit it; that job still receives
     * the bypass independently when its target branch matches the workstream's
     * {@code agentPermissionBypassBranches} policy. The ar-manager submit tool refuses to forward
     * it from an in-flight agent.</p>
     *
     * <p>{@code selfNotify} is rejected unless {@code jobType=shell}: a shell command has no
     * agent intelligence to act on its own completion, so a wake-up is the only way that
     * completion becomes actionable, whereas a coding-agent job can already submit its own
     * follow-up as its last action. See {@link io.flowtree.jobs.CompletionListenerFanout#fanoutSelf}.</p>
     *
     * <p>When resolution matches a workstream only because it lists the submitted {@code repoUrl}
     * among its {@code dependentRepos} (see
     * {@link WorkstreamRegistrationHandler.Registration#matchedAsDependentRepo()}), the job is
     * <em>not</em> queued: that workstream's primary checkout is a different (downstream)
     * repository, so auto-review / auto-resolve would act on the wrong repo. The response carries
     * {@code skipped: true}, {@code matchedAsDependentRepo: true} and the owning workstream's id.
     * A remediation pass that sets {@code settleWithoutReview} and is refused (automated jobs off)
     * or skipped as a repeat has the branch's test run started instead, reported as
     * {@code settledCi} — see {@link SettledCiHandler}. The branch's work is coordinated on that
     * workstream and the companion-PR mechanism.</p>
     *
     * @param body             the request body, or {@code null} when it could not be read
     * @param pathWorkstreamId the workstream identifier from the URL path (fallback)
     * @param byPerson         whether a person's Slack command submitted the job in-process
     *                         ({@link #submit}); never set from the request body
     * @return JSON response with {@code ok}, {@code jobId}, and {@code workstreamId}
     */
    private Response handleSubmit(String body, String pathWorkstreamId, boolean byPerson) {
        if (body == null) {
            return errorResponse("Failed to read request body");
        }
        String legacyConfigErr = PhaseConfigResolver.rejectLegacyRequestFields(body);
        if (legacyConfigErr != null) return errorResponse(legacyConfigErr);

        // A shell-command job runs a single command against the repository
        // instead of a coding agent. It is selected by jobType="shell" or by
        // the mere presence of a "command" field, and requires no prompt.
        String jobType = JsonFieldExtractor.extractString(body, "jobType");
        String command = JsonFieldExtractor.extractString(body, "command");
        boolean shellJob = "shell".equals(jobType) || (command != null && !command.isEmpty());

        String prompt = JsonFieldExtractor.extractString(body, "prompt");
        if (shellJob) {
            if (command == null || command.isEmpty()) {
                return errorResponse("Missing required field: command for jobType=shell");
            }
        } else if (prompt == null || prompt.isEmpty()) {
            return errorResponse("Missing required field: prompt");
        }

        // See the javadoc above for why this is shell-job-only.
        boolean selfNotify = JsonFieldExtractor.extractBoolean(body, "selfNotify");
        if (selfNotify && !shellJob) {
            return errorResponse("selfNotify is only supported for shell-command jobs (jobType=shell)");
        }

        // Validate the request's own resource limits before the automated-job
        // gate, resolution, and the skip/accept paths below, so an invalid limit
        // is always a 400 rather than masked by an earlier path. See applyTo below.
        ResourceLimitOverrides limits = new ResourceLimitOverrides(body);
        String limitsError = limits.validationError();
        if (limitsError != null) return errorResponse(limitsError);

        // Labels and the deduplication mode travel unencoded in the job wire
        // format, so a value that would not decode as written is refused here.
        String deduplicationMode = JsonFieldExtractor.extractString(body, "deduplicationMode");
        try {
            JsonFieldExtractor.extractStringObject(body, "requiredLabels").forEach(AbstractJobFactory::requireEncodableLabel);
            JobFactory.requireUnencodedEntry("deduplicationMode", deduplicationMode);
        } catch (IllegalArgumentException e) {
            return errorResponse(e.getMessage());
        }

        // Reject automated jobs when the gate is closed
        boolean automated = JsonFieldExtractor.extractBoolean(body, "automated");
        if (automated && !automatedJobs.isAccepting()) {
            log("Rejected automated job submission (automated jobs are currently disabled)");
            return newFixedLengthResponse(Response.Status.OK, "application/json",
                    settledCiHandler.automatedRejection(body, pathWorkstreamId, workstreamRegistrationHandler()));
        }

        // Workstream resolution: explicit ID wins, then branch/repo, then path
        // ID, and finally — when the caller opted in with
        // createWorkstreamIfMissing — registering the workstream this job
        // needs. See WorkstreamRegistrationHandler#resolveOrRegister.
        String targetBranch = JsonFieldExtractor.extractString(body, "targetBranch");
        String bodyRepoUrl = JsonFieldExtractor.extractString(body, "repoUrl");
        WorkstreamRegistrationHandler.Registration resolution = workstreamRegistrationHandler()
                .resolveOrRegister(body, targetBranch, bodyRepoUrl, pathWorkstreamId,
                        JsonFieldExtractor.extractBoolean(body, "createWorkstreamIfMissing"));
        if (resolution.failure() != null) return resolution.failure();

        Workstream workstream = resolution.workstream();
        boolean workstreamCreated = !resolution.existing();
        String workstreamId = workstream.getWorkstreamId();

        // The effective labels may be workstream defaults loaded from configuration,
        // which nothing above has checked, so they are checked before any are applied.
        Map<String, String> requiredLabels = workstream.requiredLabelsWith(
                JsonFieldExtractor.extractStringObject(body, "requiredLabels"));
        try {
            requiredLabels.forEach(AbstractJobFactory::requireEncodableLabel);
        } catch (IllegalArgumentException e) {
            return errorResponse(e.getMessage());
        }

        // Resolved only as a dependent-repo match: decline rather than review
        // the wrong checkout (see method javadoc). Before the git-identity
        // check — a job that is never queued needs no identity.
        if (resolution.matchedAsDependentRepo()) {
            String reason = "Branch " + targetBranch + " of " + bodyRepoUrl
                + " is covered as a dependent repo of workstream " + workstreamId;
            log("Skipping job submission — " + reason);
            String json = "{\"ok\":true,\"skipped\":true,\"matchedAsDependentRepo\":true,"
                + "\"workstreamId\":\"" + JsonFieldExtractor.escapeJson(workstreamId) + "\","
                + "\"reason\":\"" + JsonFieldExtractor.escapeJson(reason) + "\"}";
            return newFixedLengthResponse(Response.Status.OK, "application/json", json);
        }

        // Validate git identity before submitting - commits will fail without it.
        // Shell-command jobs never commit, so git identity is not required.
        if (!shellJob) {
            String gitUserName = workstream.getGitUserName();
            String gitUserEmail = workstream.getGitUserEmail();
            if (gitUserName == null || gitUserName.isEmpty()
                    || gitUserEmail == null || gitUserEmail.isEmpty()) {
                return errorResponse("Git identity not configured for workstream "
                    + workstreamId + ". Set gitUserName and gitUserEmail "
                    + "in the workstream config or via /flowtree config.");
            }
        }

        workstreamRegistrationHandler().backfillChannel(workstream);

        // Timestamp guard: skip submission if a newer job already exists
        // on this workstream. This prevents stale auto-resolve jobs from
        // CI pipelines that ran hours ago from colliding with explicitly
        // submitted work.
        String startedAfterStr = JsonFieldExtractor.extractString(body, "startedAfter");
        if (startedAfterStr != null && !startedAfterStr.isEmpty()) {
            try {
                long startedAfter = Long.parseLong(startedAfterStr);
                if (notifiers.notifierFor(workstreamId).hasJobStartedAfter(workstreamId, startedAfter)) {
                    log("Skipping job submission — newer job exists on workstream "
                        + workstreamId + " (startedAfter=" + startedAfter + ")");
                    String json = "{\"ok\":true,\"skipped\":true,"
                        + "\"reason\":\"Newer job exists on this workstream\"}";
                    return newFixedLengthResponse(Response.Status.OK,
                            "application/json", json);
                }
            } catch (NumberFormatException e) {
                log("Invalid startedAfter value: " + startedAfterStr);
            }
        }
        if (server == null) {
            return errorResponse("No FlowTree server configured");
        }
        NodeProxy[] peers = server.getNodeGroup().getServers();
        if (peers.length == 0) {
            String json = "{\"ok\":false,\"error\":\"No agents connected\"}";
            return newFixedLengthResponse(Response.Status.OK,
                    "application/json", json);
        }

        // Remediation passes are gated per PR, after the no-server/no-agents
        // rejections above: the gate counts the pass and records it as dispatched,
        // so a pass recorded but never queued would make a retry look like a repeat.
        boolean remediationPass = JsonFieldExtractor.getBoolean(body, "remediationPass", false);
        String triggerCommit = JsonFieldExtractor.extractString(body, "triggerCommit");
        RemediationBudgetGuard.Admission admission = remediationGuard.admit(workstreamId, remediationPass,
                triggerCommit, JsonFieldExtractor.extractString(body, "description"), byPerson);
        RemediationBudgetGuard.Skip remediationSkip = admission.skip();
        if (remediationSkip != null) {
            return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"ok\":true,"
                + "\"skipped\":true,\"reason\":\"" + JsonFieldExtractor.escapeJson(remediationSkip.reason()) + "\""
                + settledCiHandler.onReviewWithheld(body, workstream, remediationSkip) + "}");
        }

        String repoUrl = bodyRepoUrl;
        String baseBranch = JsonFieldExtractor.extractString(body, "baseBranch");
        String jobDescription = JsonFieldExtractor.extractString(body, "description");
        boolean protectTestFiles = JsonFieldExtractor.extractBoolean(body, "protectTestFiles");
        boolean enforceChanges = JsonFieldExtractor.extractBoolean(body, "enforceChanges");
        int maxDeduplicationPasses = JsonFieldExtractor.extractInt(body, "maxDeduplicationPasses");
        boolean autoCreatePr = JsonFieldExtractor.extractBoolean(body, "autoCreatePr");
        boolean createPrAsDraft = JsonFieldExtractor.extractBoolean(body, "createPrAsDraft");
        String postCompletionCommand = JsonFieldExtractor.extractString(body, "postCompletionCommand");
        String postCompletionWorkingDir = JsonFieldExtractor.extractString(body, "postCompletionWorkingDir");
        int postCompletionTimeoutSeconds = JsonFieldExtractor.extractInt(body, "postCompletionTimeoutSeconds");
        int maxPostCompletionPasses = JsonFieldExtractor.extractInt(body, "maxPostCompletionPasses");
        int delaySeconds = JsonFieldExtractor.extractInt(body, "delaySeconds");

        // No bypass exists for any of these checks; see TestExecutionLimitsSubmissionValidator.
        Response testLimitsRejection = new TestExecutionLimitsSubmissionValidator(this::log, this::errorResponse)
                .validate(workstreamId, command, postCompletionCommand, prompt);
        if (testLimitsRejection != null) {
            return testLimitsRejection;
        }
        int clampedTimeoutSeconds =
                PostCompletionCommandValidator.clampTimeoutSeconds(postCompletionTimeoutSeconds);
        if (clampedTimeoutSeconds != postCompletionTimeoutSeconds) {
            log("Clamping postCompletionTimeoutSeconds from " + postCompletionTimeoutSeconds
                    + " to " + clampedTimeoutSeconds + " for workstream " + workstreamId);
            postCompletionTimeoutSeconds = clampedTimeoutSeconds;
        }

        if (shellJob) {
            return shellCommandSubmissionHandler().handle(workstream, command, targetBranch, repoUrl,
                    requiredLabels, delaySeconds, selfNotify);
        }

        // Start from the workstream's job defaults, then apply request overrides
        CodingAgentJob.Factory factory = workstream.newJobFactory(prompt, targetBranch);
        if (jobDescription != null && !jobDescription.isEmpty()) {
            factory.setDescription(jobDescription);
        }
        factory.setAgentEnv(workstream.agentEnvWith(
                JsonFieldExtractor.extractStringObject(body, "agentEnv")));
        limits.applyTo(workstream, factory);
        limits.getClamped().forEach((field, value) -> log("Clamped " + field + " to the workstream limit "
                + value + " for workstream " + workstreamId));
        if (baseBranch != null) factory.setBaseBranch(baseBranch);
        if (repoUrl != null) factory.setRepoUrl(repoUrl);

        // Default workspace path from listener (global config)
        if (listener != null && listener.getDefaultWorkspacePath() != null) {
            factory.setDefaultWorkspacePath(listener.getDefaultWorkspacePath());
        }

        // Test file protection
        if (protectTestFiles) factory.setProtectTestFiles(true);

        // Enforcement mode (require code changes or loop)
        if (enforceChanges) factory.setEnforceChanges(true);

        // Cap on enforce-changes re-runs; 0 is meaningful (report an empty
        // result DEGRADED without re-running), so presence decides, not value.
        if (JsonFieldExtractor.hasField(body, "maxEnforceChangesRetries")) {
            int maxEnforceChangesRetries = JsonFieldExtractor.extractInt(body, "maxEnforceChangesRetries");
            if (maxEnforceChangesRetries < 0) {
                return errorResponse("maxEnforceChangesRetries must not be negative");
            }
            factory.setMaxEnforceChangesRetries(maxEnforceChangesRetries);
        }

        String deliverable = JsonFieldExtractor.extractString(body, "deliverable");
        if (deliverable != null && !deliverable.isEmpty()) {
            try {
                factory.setDeliverable(JobDeliverable.parse(deliverable));
            } catch (IllegalArgumentException e) {
                return errorResponse(e.getMessage());
            }
        }

        // Deduplication mode (local inline session or spawn follow-up job)
        if (deduplicationMode != null && !deduplicationMode.isEmpty()) {
            factory.setDeduplicationMode(deduplicationMode);
        }
        if (maxDeduplicationPasses > 0) {
            factory.setMaxDeduplicationPasses(maxDeduplicationPasses);
        }
        // Organizational placement — disabled by default; opt in explicitly
        if (JsonFieldExtractor.hasField(body, "enforceOrganizationalPlacement"))
            factory.setEnforceOrganizationalPlacement(
                    JsonFieldExtractor.extractBoolean(body, "enforceOrganizationalPlacement"));
        // Object-oriented and HPC design reviews — enabled by default; false switches one off
        if (JsonFieldExtractor.hasField(body, "objectOrientedReviewEnabled"))
            factory.setObjectOrientedReviewEnabled(
                    JsonFieldExtractor.extractBoolean(body, "objectOrientedReviewEnabled"));
        if (JsonFieldExtractor.hasField(body, "hpcDesignReviewEnabled"))
            factory.setHpcDesignReviewEnabled(
                    JsonFieldExtractor.extractBoolean(body, "hpcDesignReviewEnabled"));
        // Retrospective phase — disabled by default; opt in explicitly
        if (JsonFieldExtractor.hasField(body, "retrospectiveEnabled"))
            factory.setRetrospectiveEnabled(
                    JsonFieldExtractor.extractBoolean(body, "retrospectiveEnabled"));
        // Falsification phase — disabled by default; opt in explicitly
        if (JsonFieldExtractor.hasField(body, "falsificationEnabled"))
            factory.setFalsificationEnabled(
                    JsonFieldExtractor.extractBoolean(body, "falsificationEnabled"));
        // Collaboration with a peer agent — disabled by default; opt in explicitly
        if (JsonFieldExtractor.hasField(body, "collaborative"))
            factory.setCollaborative(JsonFieldExtractor.extractBoolean(body, "collaborative"));
        // Per-job values override the workstream defaults already on the factory;
        // zero wall-clock hours is meaningful, so presence marks the override.
        if (JsonFieldExtractor.hasField(body, "useTmux"))
            factory.setUseTmux(JsonFieldExtractor.extractBoolean(body, "useTmux"));
        if (JsonFieldExtractor.hasField(body, "maxWallClockHours"))
            factory.setMaxWallClockHours(JsonFieldExtractor.extractInt(body, "maxWallClockHours"));
        // Operator grants: the controller reads them off the request body here
        // and signs each with a secret the agent never sees; see OperatorGrants.
        if (JsonFieldExtractor.hasField(body, "sensitiveFileProtectionEnabled"))
            factory.setSensitiveFileProtectionEnabled(
                    JsonFieldExtractor.extractBoolean(body, "sensitiveFileProtectionEnabled"));
        List<String> acceptedResolutions = List.of();
        if (JsonFieldExtractor.hasField(body, "acceptedMergeResolutions")) {
            try {
                acceptedResolutions =
                        JsonFieldExtractor.extractStrictStringArray(body, "acceptedMergeResolutions");
            } catch (IllegalArgumentException e) {
                log("acceptedMergeResolutions ignored, so no merge resolution"
                        + " will be accepted: " + e.getMessage());
            }
        }
        factory.applyOperatorGrants(acceptedResolutions, System.getenv("AR_AGENT_BYPASS_SECRET"));
        if (JsonFieldExtractor.hasField(body, "reviewEnabled"))
            factory.setReviewEnabled(JsonFieldExtractor.extractBoolean(body, "reviewEnabled"));
        int maxReviewPasses = JsonFieldExtractor.extractInt(body, "maxReviewPasses");
        if (maxReviewPasses > 0) factory.setMaxReviewPasses(maxReviewPasses);
        if (postCompletionCommand != null && !postCompletionCommand.isEmpty()) {
            factory.setPostCompletionCommand(postCompletionCommand);
            if (postCompletionWorkingDir != null && !postCompletionWorkingDir.isEmpty()) {
                factory.setPostCompletionWorkingDir(postCompletionWorkingDir);
            }
            if (postCompletionTimeoutSeconds > 0) {
                factory.setPostCompletionTimeoutSeconds(postCompletionTimeoutSeconds);
            }
            if (maxPostCompletionPasses > 0) {
                factory.setMaxPostCompletionPasses(maxPostCompletionPasses);
            }
        }

        // Required labels for Node routing (e.g., {"platform": "macos"}), resolved and checked above.
        for (Map.Entry<String, String> entry : requiredLabels.entrySet()) {
            factory.setRequiredLabel(entry.getKey(), entry.getValue());
        }

        // Resolve runner and Phase config layers (request / workstream /
        // workspace / controller default) through the shared submission
        // resolver. Same code path the Slack listener uses, so workspace-level
        // settings are honoured uniformly regardless of submission entrypoint.
        String wsId = workstream.getWorkspaceId();
        WorkspaceEntry wsEntry = (wsId != null && !wsId.isEmpty()) ? workspaceLookup.apply(wsId) : null;
        if (wsId != null && !wsId.isEmpty() && wsEntry == null) log("submitWorkspaceMissing workspaceId=" + wsId);
        PhaseConfigBundle requestBundle = PhaseConfigResolver.bundleFromRequest(body);
        PhaseConfigBundle fallbackBundle = PhaseConfigResolver.fallbackBundleFromRequest(body);
        SubmissionConfigResolver configResolver = SubmissionConfigResolver.resolve(
                requestBundle, fallbackBundle, workstream, wsEntry);
        if (configResolver.error() != null) return errorResponse(configResolver.error());
        configResolver.applyTo(factory);

        // Auto-create PR on successful completion
        if (autoCreatePr) {
            factory.setAutoCreatePr(true);
            factory.setCreatePrAsDraft(createPrAsDraft);
            autoPrPublisher.register(factory.getTaskId(),
                AutoPrContext.forJob(factory, workstream.getGithubOrg(), createPrAsDraft));
        }

        // Build workstream URL for status reporting
        String jobUrl = workstream.jobUrl(getListeningPort(), factory.getTaskId());
        if (jobUrl != null) factory.setWorkstreamUrl(jobUrl);

        // Generate temporary ar-manager auth token
        String sharedSecret = FlowTreeController.loadSharedSecret();
        if (sharedSecret != null && !sharedSecret.isEmpty() && arManagerUrl != null) {
            String arToken = SecretsRequestHandler.generateTemporaryToken(
                workstreamId, factory.getTaskId(), sharedSecret, 43200);
            if (arToken != null) {
                factory.setArManagerUrl(arManagerUrl);
                factory.setArManagerToken(arToken);
            }
        }
        workstream.applyCapabilities(factory, factory.getTargetBranch(),
                JsonFieldExtractor.extractBoolean(body, "bypassAgentPermissionPrompts"));
        if (pushedToolsConfig != null && !pushedToolsConfig.isEmpty()) {
            factory.setPushedToolsConfig(pushedToolsConfig);
        } else {
            warn("no pushedToolsConfig to forward to " + factory.getTaskId()
                + " (value: " + McpConfigBuilder.pushedToolsConfigPreview(pushedToolsConfig) + ")");
        }

        // Controller-owned SUBMITTED row; see JobLifecycleRecorder.
        jobLifecycleRecorder.recordSubmitted(factory.getTaskId(), workstreamId,
                factory.getDisplaySummary(),
                JsonFieldExtractor.extractString(body, "submittedBy"),
                requiredLabels, Instant.now());
        remediationGuard.dispatched(factory.getTaskId(), workstreamId, admission);
        // Persist for restart recovery; cleared at the terminal choke point.
        if (pendingJobRecovery != null) {
            pendingJobRecovery.persist(factory.getTaskId(), factory.toWire(), body);
        }

        // Notify that the job has been submitted (not yet executing)
        JobCompletionEvent startEvent = JobCompletionEvent.started(factory.getTaskId(), factory.getDisplaySummary());
        startEvent.withGitInfo(factory.getTargetBranch(), null, null, null, false);
        notifiers.completionListener(workstream.getWorkstreamId()).onJobSubmitted(workstream.getWorkstreamId(), startEvent);
        if (delayedJobs.submit(factory, delaySeconds)) {
            log("Delayed job via API: " + factory.getTaskId() + " (delaySeconds=" + delaySeconds + ")");
        } else {
            log("Submitted job via API: " + factory.getTaskId());
        }

        StringBuilder json = new StringBuilder();
        json.append("{\"ok\":true,\"jobId\":\"")
                .append(factory.getTaskId())
                .append("\",\"workstreamId\":\"")
                .append(workstreamId)
                .append("\"");
        // Echo back the fully-resolved phase configuration (job overrides
        // layered through workstream / workspace / controller defaults) under
        // the same field names the config input uses, so the caller sees the
        // config the job will actually run with.
        PhaseConfigResolver.appendBundleJson(json, configResolver.phaseConfigResolver().resolvedBundle());
        configResolver.phaseConfigResolver().appendFallbackResolutionJson(json);
        // Report which optional phases are active so callers can confirm
        // the effective job configuration without inspecting phase bundles.
        SubmissionConfigResolver.appendResolvedJobConfigJson(json, factory);
        limits.appendClampedJson(json);
        List<String> accepted = factory.operatorGrants().getAcceptedMergeResolutions();
        if (!accepted.isEmpty()) {
            json.append(",\"acceptedMergeResolutions\":").append(JsonFieldExtractor.toJsonArray(accepted));
        }
        // Report an auto-created workstream so a caller that submitted with
        // createWorkstreamIfMissing can tell a first run on a new branch from
        // a run on a workstream someone had already registered.
        if (workstreamCreated) {
            json.append(",\"workstreamCreated\":true");
        }
        json.append("}");
        return newFixedLengthResponse(Response.Status.OK,
                "application/json", json.toString());
    }

    /**
     * Submits a job a person requested by Slack command from a JSON request
     * body by exactly the path {@code POST /api/submit} takes, so it is held to
     * every submit-time guard — the test-execution limits, the git-identity and
     * no-agents checks, and the stale-submission guard — except the per-PR
     * remediation cap: being a person's act, it resets that count instead
     * ({@link RemediationBudgetGuard#admit(String, boolean, String, String, boolean)}).
     * Only this in-process path carries that exemption; a body that claims a
     * Slack {@code submittedBy} over HTTP gets none. A guard that skips the job
     * answers {@code skipped: true} with its {@code reason}.
     *
     * @param body the request body, with the same fields {@code POST /api/submit} accepts
     * @return the JSON body {@code POST /api/submit} would have returned
     */
    @Override
    public String submit(String body) {
        return submitRequest(body, true);
    }

    /**
     * Submits a job from a JSON request body exactly as {@code POST /api/submit}
     * would. Only {@link #submit} passes {@code byPerson}; the controller's own
     * submissions, such as the re-run of a blocked job ({@link BlockedJobRerun}),
     * pass {@code false} and get no exemption for who asked.
     *
     * @param body     the request body, with the same fields {@code POST /api/submit} accepts
     * @param byPerson whether a person asked for the job by Slack command
     * @return the JSON body {@code POST /api/submit} would have returned
     */
    private String submitRequest(String body, boolean byPerson) {
        try (InputStream data = handleSubmit(body, null, byPerson).getData()) {
            return new String(data.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "{\"ok\":false,\"error\":\"" + JsonFieldExtractor.escapeJson(e.getMessage()) + "\"}";
        }
    }

    /**
     * Returns the head commit of the open pull request on a branch, looked up
     * through the controller's GitHub proxy.
     *
     * @param repoUrl the repository URL
     * @param branch  the branch (the pull request head)
     * @return the commit, or {@code null} when there is no open pull request or
     *         it cannot be looked up
     */
    @Override
    public String pullRequestHead(String repoUrl, String branch) {
        if (repoUrl == null || branch == null || branch.isEmpty()) return null;
        String ownerRepo = GitHubProxyHandler.extractOwnerRepo(repoUrl);
        if (ownerRepo == null) return null;
        PullRequest pr = githubProxyHandler.findOpenPullRequest(ownerRepo, branch);
        return pr == null ? null : pr.headSha();
    }

    /**
     * Builds the shell-command submission handler bound to this endpoint.
     * See {@link ShellCommandSubmissionHandler}.
     *
     * @return a fresh handler reflecting the current notifier registry,
     *         listener, and dispatch queue
     */
    private ShellCommandSubmissionHandler shellCommandSubmissionHandler() {
        return new ShellCommandSubmissionHandler(notifiers, listener,
                delayedJobs, this::getListeningPort, selfNotifyJobs);
    }

    /**
     * Builds the status-event handler bound to this endpoint's current
     * collaborators. See {@link StatusEventHandler}.
     *
     * @return a fresh handler reflecting the current stats store and recorder
     */
    private StatusEventHandler statusEventHandler() {
        return new StatusEventHandler(this::errorResponse, selfNotifyJobs, autoPrPublisher,
                settledCiHandler, statsQueryHandler, jobLifecycleRecorder, notifiers, this::completeJob);
    }

    /**
     * Dispatches a terminal job event: notifies the workstream's workspace and
     * fans the completion out to every listener waiting on it.
     *
     * <p>Shared by the status-event endpoint and by
     * {@link io.flowtree.controller.StuckJobScanner}, which synthesizes a
     * terminal event for a job that stopped reporting. Both must travel the
     * same path — a synthesized completion that skipped the fan-out would
     * record the failure while leaving the dependent chain blocked, which is
     * the situation the scanner exists to resolve.</p>
     *
     * <p>Because this is the single terminal choke point every event travels,
     * it is also where controller-owned terminal persistence happens, through
     * {@link io.flowtree.controller.JobLifecycleRecorder#recordTerminal}, so a
     * scanner-failed job and an ordinary completion both update {@code
     * job_timing} with or without a Slack notifier configured.</p>
     *
     * <p>When the event's {@link JobCompletionEvent#isSelfNotify()} is set —
     * currently only possible for a {@link io.flowtree.jobs.ShellCommandJob}
     * — the fan-out also wakes the completing job's OWN workstream via
     * {@link CompletionListenerFanout#fanoutSelf}, subject to the same
     * ceilings as an ordinary listener.</p>
     *
     * <p>A job that ended blocked after asking to continue on other Node labels
     * is submitted again there by {@link BlockedJobRerun}, one of the completion
     * listeners, after the workspace's own notifier has been told how it ended.</p>
     *
     * @param workstreamId the workstream the job belongs to
     * @param event        the terminal event to dispatch
     */
    public void completeJob(String workstreamId, JobCompletionEvent event) {
        // Controller-owned terminal persistence; a late event for a cancelled job is dropped.
        if (!jobLifecycleRecorder.recordTerminal(workstreamId, event)) return;
        // A terminal job never needs re-dispatch.
        if (pendingJobRecovery != null && event != null) {
            pendingJobRecovery.clear(event.getJobId());
        }
        notifiers.completionListener(workstreamId).onJobCompleted(workstreamId, event);
        if (completionListenerFanout == null) return;
        // Clearing the debounce keeps a fast-completing wake-up from
        // extending the window, which would defeat the property that a
        // genuinely new event still wakes the orchestrator.
        completionListenerFanout.notifyListenerWakeUpCompleted(
                workstreamId, event.getDescription());
        try {
            completionListenerFanout.fanout(workstreamId, event);
            if (event.isSelfNotify()) {
                completionListenerFanout.fanoutSelf(workstreamId, event);
            }
        } catch (RuntimeException ex) {
            log("Completion-listener fanout failed for workstream "
                    + workstreamId + ": " + ex.getMessage());
        }
    }

    /**
     * Creates an error response with the specified message.
     */
    private Response errorResponse(String message) {
        String json = "{\"ok\":false,\"error\":\"" + JsonFieldExtractor.escapeJson(message) + "\"}";
        return newFixedLengthResponse(Response.Status.BAD_REQUEST,
                "application/json", json);
    }

    /**
     * Builds the {@code 500} response returned when an operation mutated
     * workstream config in memory but the YAML write failed. Centralised so
     * endpoints can report a non-durable write identically — never as success —
     * honouring the rule that an operation should not confirm completion
     * before the workstreams file is written.
     *
     * @param operation a short label for the attempted operation (e.g. {@code "Archive"})
     * @return an {@code ok:false} 500 response describing the failed persist
     */
    static Response persistFailureResponse(String operation) {
        return newFixedLengthResponse(Response.Status.INTERNAL_ERROR,
                "application/json",
                "{\"ok\":false,\"error\":" + escapeJsonValue(operation
                    + " applied in memory but the workstreams config could not be written to"
                    + " disk; the change is not durable and would be lost on restart. Retry.")
                + "}");
    }

    /**
     * Escapes a string as a JSON string value (with surrounding quotes).
     * Shared by every handler in this package so the JSON shape produced by
     * one endpoint is identical to the next; the escaping itself is
     * {@link JsonFieldExtractor#escapeJson(String)}.
     *
     * @param s the string to escape
     * @return the JSON-escaped quoted string
     */
    static String escapeJsonValue(String s) {
        return "\"" + JsonFieldExtractor.escapeJson(s) + "\"";
    }

    /**
     * Builds the archive/unarchive/delete handler bound to this endpoint's
     * notifiers and listener. See {@link WorkstreamLifecycleHandler}.
     */
    private WorkstreamLifecycleHandler lifecycleHandler() {
        return new WorkstreamLifecycleHandler(notifiers, listener, bodyReader::read,
                this::errorResponse, this::log);
    }

    /**
     * Builds the {@code POST /api/workstreams/{id}/phase-config} diagnostic
     * handler bound to this endpoint's workstream and workspace lookups.
     * See {@link PhaseConfigQueryHandler}.
     */
    private PhaseConfigQueryHandler phaseConfigQueryHandler() {
        return new PhaseConfigQueryHandler(notifiers::workstreamFor, workspaceLookup);
    }

    /** Builds the {@code /api/workspaces/{id}/config} handler bound to this endpoint. */
    private WorkspaceConfigHandler workspaceConfigHandler() {
        return new WorkspaceConfigHandler(workspaceLookup, workspaceRenameHook,
                listener, bodyReader::read, this::errorResponse, this::log, memory::workspaceChanged);
    }

    /**
     * Builds the workstream-message endpoint handler bound to this endpoint.
     * See {@link MessageEndpointHandler}.
     *
     * @return a fresh handler reflecting the current memory-server URL and
     *         notifier registry
     */
    private MessageEndpointHandler messageEndpointHandler() {
        return new MessageEndpointHandler(notifiers, mailboxes, memory.getService(),
                bodyReader::read, this::errorResponse, this::log, this::warn,
                statsQueryHandler::recordPhase);
    }

    /**
     * Builds the job "blocked" endpoint handler over the shared block-report
     * registry. See {@link BlockedEndpointHandler}.
     *
     * @return a fresh handler reading and recording through {@link #blockReports}
     */
    private BlockedEndpointHandler blockedEndpointHandler() {
        return new BlockedEndpointHandler(blockReports, blockedRerun, bodyReader::read,
                this::errorResponse, this::log);
    }

    /**
     * Builds the terminal-pull-request-event handler bound to this endpoint:
     * it resolves the event's head branch to a workstream through the notifier
     * registry and cancels that workstream's in-flight jobs through
     * {@link #completeJob}. See {@link PullRequestEventHandler}.
     *
     * @return a fresh handler reflecting the current registry and stats store
     */
    private PullRequestEventHandler pullRequestEventHandler() {
        return new PullRequestEventHandler(statsQueryHandler.store(),
                notifiers::resolveBranch, this::completeJob);
    }

    /**
     * Builds the mailbox endpoint handler bound to this endpoint.
     * See {@link MailboxEndpointHandler}.
     *
     * @return a fresh handler reflecting the current mailbox and notifier
     *         registries
     */
    private MailboxEndpointHandler mailboxEndpointHandler() {
        return new MailboxEndpointHandler(notifiers, mailboxes, this::errorResponse);
    }

    /**
     * Builds the workstream registration/update endpoint handler bound to this endpoint.
     * See {@link WorkstreamRegistrationHandler}.
     *
     * @return a fresh handler reflecting the current notifier registry,
     *         org-to-workspace map, and listener
     */
    private WorkstreamRegistrationHandler workstreamRegistrationHandler() {
        return new WorkstreamRegistrationHandler(notifiers, orgToWorkspaceId,
                listener, bodyReader::read, this::errorResponse, this::log, githubProxyHandler::listPullRequestsForBranch,
                memory.getChannels(), registrations.gate());
    }
}
