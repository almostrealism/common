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

package io.flowtree.controller;

import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.BranchRefusal;
import io.flowtree.jobs.CodingAgentJobEvent;
import io.flowtree.jobs.GitManagedJobFactory;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.io.Truncation;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import io.flowtree.api.FlowTreeApiEndpoint;
import io.flowtree.api.PendingJobRecovery;

/**
 * HSQLDB-backed storage for job timing data and statistics.
 *
 * <p>Records job start/completion events with timing metrics extracted
 * from Claude Code output. Provides weekly aggregation queries for
 * the {@code /flowtree stats} command and the {@code /api/stats} endpoint.</p>
 *
 * @author Michael Murray
 * @see SlackNotifier
 * @see FlowTreeApiEndpoint
 */
public class JobStatsStore extends ControllerDatabase {

    /**
     * Computes the weekly-statistics rollups. Recreated whenever the
     * connection is opened and discarded when it is closed, so it always
     * reads through the live connection. {@code null} until
     * {@link #initialize()} has run.
     */
    private WeeklyStatsAggregator weeklyStatsAggregator;
    /**
     * Computes the windowed throughput retrospective. Recreated whenever the
     * connection is opened and discarded when it is closed, so it always reads
     * through the live connection. {@code null} until {@link #initialize()} has
     * run.
     */
    private WindowStatsAggregator windowStatsAggregator;
    /**
     * Writes the per-job cost and token breakdown side tables. Recreated
     * whenever the connection is opened and discarded when it is closed.
     * {@code null} until {@link #initialize()} has run.
     */
    private JobBreakdownRecorder breakdownRecorder;
    /**
     * Records and reads terminal jobs' structured outcomes (block reports,
     * rescues, validation refusals). Recreated with the connection, as
     * {@link #breakdownRecorder} is.
     */
    private JobOutcomeRecords outcomeRecords;
    /**
     * Trigger reasons registered before the job_timing row exists, applied
     * on the next {@link #recordJobStarted} call. The completion-listener
     * fan-out calls {@link #setTriggerReason(String, String)} immediately
     * after submitting a wake-up factory; the agent's {@code STARTED} status
     * event can race ahead of that registration, so the pending reason is
     * applied at insert time when present.
     */
    private final ConcurrentHashMap<String, String> pendingTriggerReasons =
            new ConcurrentHashMap<>();
    /** Keeps the factory of each dispatched job for a restart; {@code null} keeps none. */
    private volatile PendingJobRecovery recovery;

    /**
     * Creates a new stats store backed by an HSQLDB file database.
     *
     * @param dbPath path to the HSQLDB database file (without extension),
     *               e.g. {@code ~/.flowtree/stats}
     */
    public JobStatsStore(String dbPath) {
        super(dbPath);
    }

    /**
     * Creates tables and indexes, applies the column migrations, and
     * cleans up orphaned STARTED rows older than 7 days.
     */
    @Override
    protected void prepare() throws SQLException {
        try (Statement stmt = connection().createStatement()) {
            stmt.execute(JobTimingSchema.CREATE_TABLE);
            stmt.execute(JobTimingSchema.CREATE_INDEX);
            stmt.execute(JobTimingSchema.CREATE_RUNNER_COST_TABLE);
            stmt.execute(JobTimingSchema.CREATE_MODEL_COST_TABLE);
            stmt.execute(JobTimingSchema.CREATE_TOKEN_TABLE);
            stmt.execute(JobTimingSchema.CREATE_RESCUE_PATCH_TABLE);
        }
        addColumns(JobTimingSchema.MIGRATIONS);

        // Clean orphaned STARTED rows older than 7 days
        Instant cutoff = Instant.now().minusSeconds(7 * 24 * 3600);
        try (PreparedStatement ps = connection().prepareStatement(JobTimingSchema.CLEAN_ORPHANS)) {
            ps.setTimestamp(1, Timestamp.from(cutoff));
            int cleaned = ps.executeUpdate();
            if (cleaned > 0) {
                log("Cleaned " + cleaned + " orphaned STARTED job(s)");
            }
        }

        weeklyStatsAggregator = new WeeklyStatsAggregator(connection());
        windowStatsAggregator = new WindowStatsAggregator(connection());
        breakdownRecorder = new JobBreakdownRecorder(connection());
        outcomeRecords = new JobOutcomeRecords(connection());
    }

    /**
     * Shuts down the HSQLDB database, closes the connection, and discards
     * the rollup aggregator that read through it.
     */
    @Override
    public synchronized void close() {
        super.close();
        weeklyStatsAggregator = null;
        windowStatsAggregator = null;
        breakdownRecorder = null;
        outcomeRecords = null;
    }

    /**
     * Sets where {@link #recordJobSubmitted(GitManagedJobFactory, String, String,
     * String, String, Instant)} keeps each job's factory for a restart.
     *
     * @param recovery the recovery store, or {@code null} to keep none
     */
    public void setRecovery(PendingJobRecovery recovery) {
        this.recovery = recovery;
    }

    /**
     * Records a job the controller is about to dispatch: its {@code SUBMITTED}
     * row, and its factory in the {@link #setRecovery recovery store}. Every
     * path that dispatches a job records it here, whatever it was submitted
     * through. The two belong together: a row without a factory cannot be
     * dispatched again after a restart, yet stays pending and so holds its
     * branch. The factory is kept first, since one without a row is never
     * dispatched. The row's repository, branch and node-routing labels are the
     * factory's own, which are the ones the job runs with.
     *
     * <p>A factory that could not be kept is logged by the recovery store and
     * the row is written all the same: the job is being dispatched now, so it
     * must be visible and hold its branch. If a restart then loses it,
     * {@link LostJobRecovery} reports it as held by no queue.</p>
     *
     * @param factory        the job's factory, fully configured
     * @param submission     the request body the job was submitted with, or
     *                       {@code null} when it did not come from one
     * @param workstreamId   the workstream this job belongs to
     * @param description    human-readable description, or {@code null}
     * @param submittedBy    the submitter identity, or {@code null}
     * @param submittedAt    the moment the controller accepted the job
     */
    public void recordJobSubmitted(GitManagedJobFactory factory, String submission, String workstreamId,
                                   String description, String submittedBy, Instant submittedAt) {
        PendingJobRecovery factories = recovery;
        if (factories != null) factories.persist(factory.getTaskId(), factory.toWire(), submission);
        recordJobSubmitted(factory.getTaskId(), workstreamId, description, submittedBy,
                factory.getRequiredLabels(), submittedAt, factory.getTargetBranch(), factory.getRepoUrl());
    }

    /**
     * Records that the controller has accepted a job for submission, before any
     * worker has started it.
     *
     * <p>This writes the row alone and keeps nothing to dispatch the job from
     * again. A path that dispatches a job records it through
     * {@link #recordJobSubmitted(GitManagedJobFactory, String, String, String,
     * String, Instant)}, of which this is one step.</p>
     *
     * <p>This is the durable record root cause #1 of the job-state-tracking
     * work closes: a job accepted by the controller gets a {@code SUBMITTED}
     * row the instant it is accepted, independent of any notifier. A job that
     * is then never started (the "lost" class) is representable as a
     * {@code SUBMITTED} row that never moved to {@code STARTED}, surfaced by
     * {@link #getPendingJobs(String)}. The row's {@code started_at} is seeded
     * to {@code submittedAt} as a non-null placeholder (the column is
     * {@code NOT NULL}); {@link #recordJobStarted(String, String, String,
     * String, Instant)} overwrites it with the real start time when the job
     * actually starts.</p>
     *
     * <p>A no-op when a row already exists for the job, so a re-submission or a
     * started event that races ahead of this call never clobbers later state.</p>
     *
     * @param jobId          the job identifier (the factory task ID)
     * @param workstreamId   the workstream this job belongs to
     * @param description    human-readable description, or {@code null}
     * @param submittedBy    the submitter identity, or {@code null} when none
     *                       is known (the column is nullable until a trusted
     *                       source exists)
     * @param requiredLabels the node-routing labels the job was submitted with;
     *                       serialized compactly, or {@code null}/empty
     * @param submittedAt    the moment the controller accepted the job
     * @param targetBranch   the branch the job commits to, or {@code null} when
     *                       not known; recorded from submission on so a job
     *                       still in flight can be matched by its own branch
     * @param repoUrl        the repository the job checks out, or {@code null}
     *                       when not known; recorded for the same reason
     */
    public synchronized void recordJobSubmitted(String jobId, String workstreamId,
                                                String description, String submittedBy,
                                                Map<String, String> requiredLabels,
                                                Instant submittedAt, String targetBranch,
                                                String repoUrl) {
        if (!isOpen() || jobId == null || jobId.isEmpty()) return;
        if (submittedAt == null) return;

        String pendingReason = pendingTriggerReasons.get(jobId);
        String triggerReason = (pendingReason != null && !pendingReason.isEmpty())
                ? pendingReason : "manual";

        String sql = "MERGE INTO job_timing USING (VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)) "
            + "AS vals(jid, wid, sts, sta, dsc, tr, sby, rl, tb, ru) ON job_timing.job_id = vals.jid "
            + "WHEN NOT MATCHED THEN INSERT (job_id, workstream_id, status, started_at, submitted_at, "
            + "description, trigger_reason, submitted_by, required_labels, target_branch, repo_url) "
            + "VALUES (vals.jid, vals.wid, vals.sts, vals.sta, vals.sta, vals.dsc, vals.tr, vals.sby, vals.rl, "
            + "vals.tb, vals.ru)";

        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, jobId);
            ps.setString(2, workstreamId != null ? workstreamId : "unknown");
            ps.setString(3, "SUBMITTED");
            ps.setTimestamp(4, Timestamp.from(submittedAt));
            ps.setString(5, truncate(description, 1000));
            ps.setString(6, triggerReason);
            ps.setString(7, truncate(submittedBy, 255));
            ps.setString(8, truncate(serializeLabels(requiredLabels), 2000));
            ps.setString(9, truncate(targetBranch, 255));
            ps.setString(10, truncate(repoUrl, 1000));
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to record job submitted: " + e.getMessage());
        }
    }

    /**
     * Serializes a required-label map to a compact {@code key=value;key=value}
     * string for the {@code required_labels} column. Returns {@code null} for a
     * {@code null} or empty map so the column stores SQL {@code NULL} rather
     * than an empty string.
     *
     * @param labels the labels to serialize, or {@code null}
     * @return the serialized form, or {@code null} when there is nothing to store
     */
    private static String serializeLabels(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : labels.entrySet()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /**
     * Records that a job has started.
     *
     * @param jobId         the job identifier
     * @param workstreamId  the workstream this job belongs to
     * @param description   human-readable description
     * @param startedAt     the start timestamp
     */
    public synchronized void recordJobStarted(String jobId, String workstreamId,
                                               String description, Instant startedAt) {
        recordJobStarted(jobId, workstreamId, description, null, startedAt);
    }

    /**
     * Records that a job has started, naming the worker that started it.
     *
     * <p>Moves an existing {@code SUBMITTED} row to {@code STARTED}, overwriting
     * the placeholder {@code started_at} with the real start time and recording
     * the {@code node} identity of the worker. A {@code null} {@code node} leaves
     * any identity a prior heartbeat recorded on the row intact rather than
     * clearing it, since a {@code STARTED} status event carries no node of its
     * own. When no row exists yet (a controller restart, or a started event that
     * arrives with no prior submission record) a fresh {@code STARTED} row is
     * inserted. A second {@code STARTED} for an already-started job is a no-op, so
     * a re-reported start never moves {@code started_at}.</p>
     *
     * <p>This remains the path that carries worker node identity for a job that
     * does post a {@code status=STARTED} event. It is no longer the only way a
     * row reaches {@code STARTED}: a heartbeat or phase update promotes a still-
     * {@code SUBMITTED} row through {@link #promoteToStarted}, so the transition
     * no longer hangs on that single event arriving. The two paths are mutually
     * idempotent — whichever fires first wins and the other is a no-op.</p>
     *
     * @param jobId         the job identifier
     * @param workstreamId  the workstream this job belongs to
     * @param description   human-readable description
     * @param node          the worker identity, or {@code null} when unknown
     * @param startedAt     the start timestamp
     */
    public synchronized void recordJobStarted(String jobId, String workstreamId,
                                               String description, String node,
                                               Instant startedAt) {
        if (!isOpen()) return;

        String pendingReason = pendingTriggerReasons.remove(jobId);
        String triggerReason = (pendingReason != null && !pendingReason.isEmpty())
                ? pendingReason : "manual";

        // COALESCE preserves a node a prior heartbeat recorded: a STARTED status
        // event carries no node, so vals.nd is null unless a caller supplies one.
        String sql = "MERGE INTO job_timing USING (VALUES(?, ?, ?, ?, ?, ?, ?)) "
            + "AS vals(jid, wid, sts, sta, dsc, tr, nd) ON job_timing.job_id = vals.jid "
            + "WHEN MATCHED AND job_timing.status = 'SUBMITTED' THEN "
            + "UPDATE SET status = vals.sts, started_at = vals.sta, "
            + "node = COALESCE(vals.nd, job_timing.node) "
            + "WHEN NOT MATCHED THEN INSERT (job_id, workstream_id, status, started_at, "
            + "description, trigger_reason, node) "
            + "VALUES (vals.jid, vals.wid, vals.sts, vals.sta, vals.dsc, vals.tr, vals.nd)";

        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, jobId);
            ps.setString(2, workstreamId);
            ps.setString(3, "STARTED");
            ps.setTimestamp(4, Timestamp.from(startedAt));
            ps.setString(5, truncate(description, 1000));
            ps.setString(6, triggerReason);
            ps.setString(7, truncate(node, 255));
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to record job started: " + e.getMessage());
        }
    }

    /**
     * Records (or updates) the {@code trigger_reason} for a job. Called by
     * the completion-listener fan-out immediately after submitting a
     * wake-up factory, before the agent has had a chance to fire the
     * {@code STARTED} event. If the row already exists, the column is
     * updated in place; if not, the reason is staged in an in-memory map
     * and applied on the next {@link #recordJobStarted} call. The
     * trigger_reason column lets operators filter wake-up jobs out of
     * the manual-job history.
     *
     * @param jobId          the job identifier (the factory task ID)
     * @param triggerReason  one of {@code "manual"}, {@code "auto_resolve"},
     *                        {@code "completion_listener"}, or
     *                        {@code "blocked_rerun"}; {@code null} or
     *                        empty clears any pending reason
     */
    public synchronized void setTriggerReason(String jobId, String triggerReason) {
        if (jobId == null || jobId.isEmpty() || !isOpen()) return;
        if (triggerReason == null || triggerReason.isEmpty()) {
            pendingTriggerReasons.remove(jobId);
            return;
        }
        String trimmed = triggerReason;
        if (trimmed.length() > 64) trimmed = trimmed.substring(0, 64);
        // Stage for the (common) race where STARTED hasn't been recorded yet;
        // recordJobStarted applies the pending value at insert time. The
        // immediate UPDATE also handles the case where STARTED has already
        // been recorded by the time the fan-out calls us.
        pendingTriggerReasons.put(jobId, trimmed);
        String updateSql = "UPDATE job_timing SET trigger_reason = ? WHERE job_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(updateSql)) {
            ps.setString(1, trimmed);
            ps.setString(2, jobId);
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to set trigger_reason: " + e.getMessage());
        }
    }

    /**
     * Records that a job has completed.
     *
     * <p>Updates the existing row if the job was previously recorded as started.
     * If no row exists (e.g., controller restarted), inserts a new row with
     * {@code started_at} set to the completion time and uses the provided
     * {@code workstreamId} to attribute the job correctly.</p>
     *
     * @param jobId             the job identifier
     * @param workstreamId      the workstream this job belongs to
     * @param status            the completion status (SUCCESS, FAILED, CANCELLED)
     * @param completedAt       the completion timestamp
     * @param description       the human-readable job label submitted with the
     *                          task, or null to fall back to the prompt
     * @param durationMs        duration reported by Claude Code
     * @param durationApiMs     API duration reported by Claude Code
     * @param costUsd           cost in USD
     * @param numTurns          number of agentic turns
     * @param sessionId         the Claude Code session ID
     * @param exitCode          the process exit code
     * @param subtype           session stop reason (e.g. "success", "error_max_turns")
     * @param sessionError      whether the session ended with an error
     * @param permissionDenials number of permission denials during the session
     * @param targetBranch      the git branch targeted by the job, or null
     * @param commitHash        the commit hash produced by the job, or null
     * @param pullRequestUrl    the PR URL if one was created, or null
     * @param errorMessage      the error message if the job failed, or null
     */
    public synchronized void recordJobCompleted(String jobId, String workstreamId,
                                                 String status,
                                                 Instant completedAt, String description,
                                                 long durationMs,
                                                 long durationApiMs, double costUsd,
                                                 int numTurns, String sessionId,
                                                 int exitCode, String subtype,
                                                 boolean sessionError,
                                                 int permissionDenials,
                                                 String targetBranch, String commitHash,
                                                 String pullRequestUrl, String errorMessage) {
        if (!isOpen()) return;

        // Compute wall_clock_ms in Java to avoid HSQLDB DATEDIFF compatibility issues
        long wallClockMs = 0;
        try (PreparedStatement psQuery = connection().prepareStatement(
                "SELECT started_at FROM job_timing WHERE job_id = ?")) {
            psQuery.setString(1, jobId);
            try (ResultSet rs = psQuery.executeQuery()) {
                if (rs.next()) {
                    Timestamp startedTs = rs.getTimestamp("started_at");
                    if (startedTs != null) {
                        wallClockMs = completedAt.toEpochMilli() - startedTs.toInstant().toEpochMilli();
                    }
                }
            }
        } catch (SQLException e) {
            warn("Failed to query started_at for wall_clock_ms: " + e.getMessage());
        }

        // Try UPDATE first (job was previously started). Description is updated
        // only when the caller supplied a non-null value — a null means "leave
        // the start-time value untouched". This preserves the operator's
        // short label when the agent posts one (the same value is forwarded
        // by the controller's status-event handler), without forcing every
        // caller to know about the column.
        StringBuilder updateSql = new StringBuilder(
            "UPDATE job_timing SET status = ?, completed_at = ?, "
            + "wall_clock_ms = ?, "
            + "duration_ms = ?, duration_api_ms = ?, cost_usd = ?, "
            + "num_turns = ?, session_id = ?, exit_code = ?, "
            + "subtype = ?, session_error = ?, permission_denials = ?, "
            + "target_branch = COALESCE(?, target_branch), commit_hash = ?, pull_request_url = ?, error_message = ?");
        if (description != null) {
            updateSql.append(", description = ?");
        }
        updateSql.append(" WHERE job_id = ?");

        try (PreparedStatement ps = connection().prepareStatement(updateSql.toString())) {
            ps.setString(1, status);
            ps.setTimestamp(2, Timestamp.from(completedAt));
            ps.setLong(3, wallClockMs);
            ps.setLong(4, durationMs);
            ps.setLong(5, durationApiMs);
            ps.setDouble(6, costUsd);
            ps.setInt(7, numTurns);
            ps.setString(8, sessionId);
            ps.setInt(9, exitCode);
            ps.setString(10, subtype);
            ps.setBoolean(11, sessionError);
            ps.setInt(12, permissionDenials);
            ps.setString(13, targetBranch);
            ps.setString(14, commitHash);
            ps.setString(15, pullRequestUrl);
            ps.setString(16, truncate(errorMessage, 2000));
            int idx = 17;
            if (description != null) {
                ps.setString(idx++, truncate(description, 1000));
            }
            ps.setString(idx, jobId);

            int updated = ps.executeUpdate();
            if (updated > 0) return;
        } catch (SQLException e) {
            warn("Failed to update job completed: " + e.getMessage());
            return;
        }

        // No row existed - insert with started_at = completedAt. description
        // is included in the column list regardless so a null insert is an
        // explicit NULL column, not a column-mismatch error.
        String wsId = workstreamId != null ? workstreamId : "unknown";
        String insertSql = "INSERT INTO job_timing (job_id, workstream_id, status, "
            + "started_at, completed_at, wall_clock_ms, duration_ms, duration_api_ms, "
            + "cost_usd, num_turns, session_id, exit_code, "
            + "subtype, session_error, permission_denials, "
            + "target_branch, commit_hash, pull_request_url, error_message, description) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        try (PreparedStatement ps = connection().prepareStatement(insertSql)) {
            ps.setString(1, jobId);
            ps.setString(2, wsId);
            ps.setString(3, status);
            ps.setTimestamp(4, Timestamp.from(completedAt));
            ps.setTimestamp(5, Timestamp.from(completedAt));
            ps.setLong(6, durationMs);
            ps.setLong(7, durationMs);
            ps.setLong(8, durationApiMs);
            ps.setDouble(9, costUsd);
            ps.setInt(10, numTurns);
            ps.setString(11, sessionId);
            ps.setInt(12, exitCode);
            ps.setString(13, subtype);
            ps.setBoolean(14, sessionError);
            ps.setInt(15, permissionDenials);
            ps.setString(16, targetBranch);
            ps.setString(17, commitHash);
            ps.setString(18, pullRequestUrl);
            ps.setString(19, truncate(errorMessage, 2000));
            ps.setString(20, truncate(description, 1000));
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to insert job completed: " + e.getMessage());
        }
    }

    /**
     * Convenience overload that records job completion from a {@link JobCompletionEvent}.
     *
     * <p>A start the job reported is recorded first through
     * {@link #recordJobStarted(String, String, String, Instant)}, so a job whose
     * row is still {@code SUBMITTED}, or that has no row at all, is recorded with
     * its own start rather than its submission or completion time. A row already
     * {@code STARTED} keeps its start. A reported start later than the finish is
     * not recorded.</p>
     *
     * @param workstreamId the workstream this job belongs to
     * @param event        the completion event
     */
    public synchronized void recordJobCompleted(String workstreamId, JobCompletionEvent event) {
        Instant finishedAt = event.getFinishedAt() != null ? event.getFinishedAt() : event.getTimestamp();
        Instant startedAt = event.getStartedAt();
        if (startedAt != null && !startedAt.isAfter(finishedAt)) {
            recordJobStarted(event.getJobId(), workstreamId, event.getDescription(), startedAt);
        } else if (startedAt != null) {
            warn("Job " + event.getJobId() + " reported a start " + startedAt
                    + " after its finish " + finishedAt + "; the start is not recorded");
        }
        recordJobCompleted(
            event.getJobId(), workstreamId, event.getStatus().name(), finishedAt,
            event.getDescription(),
            event.getDurationMs(), event.getDurationApiMs(),
            event.getCostUsd(), event.getNumTurns(), event.getSessionId(),
            event.getExitCode(), event.getSubtype(), event.isSessionError(),
            event.getPermissionDenials(),
            event.getTargetBranch(), event.getCommitHash(),
            event.getPullRequestUrl(), event.getErrorMessage());
        if (outcomeRecords != null) outcomeRecords.record(event);
        recordRunnerCosts(event.getJobId(), event.getCostByRunner());
        recordModelCosts(event.getJobId(), event.getCostByModel());
        recordTokens(event.getJobId(), event.getInputTokens(), event.getOutputTokens(),
                event.getCacheReadTokens(), event.getCacheWriteTokens());
    }

    /**
     * Returns the rescue patch the controller keeps for a job whose rescue
     * could not be pushed; see {@link JobOutcomeRecords}.
     *
     * @param jobId the job identifier
     * @return the patch bytes, or {@code null} when none is kept or the store is closed
     */
    public synchronized byte[] getRescuePatch(String jobId) {
        return outcomeRecords == null ? null : outcomeRecords.rescuePatch(jobId);
    }

    /**
     * Returns the change-validation refusal standing on a workstream's branch:
     * the latest refused job's, unless a job succeeded after it.
     *
     * @param workstreamId the workstream identifier
     * @return the standing refusal, or {@code null} when none stands or the store is closed
     */
    public synchronized BranchRefusal getStandingRefusal(String workstreamId) {
        return outcomeRecords == null ? null : outcomeRecords.standingRefusal(workstreamId);
    }

    /**
     * Returns a workstream's rescued jobs, newest first; see
     * {@link JobOutcomeRecords#rescues(String)}.
     *
     * @param workstreamId the workstream identifier
     * @return the rescues; empty when none or the store is closed
     */
    public synchronized List<RescuedJob> getRescues(String workstreamId) {
        return outcomeRecords == null ? List.of() : outcomeRecords.rescues(workstreamId);
    }

    /**
     * Records a terminal event unless it would overwrite a job that is already
     * {@code CANCELLED} with a non-cancellation outcome.
     *
     * <p>A cancelled job's agent keeps running, so the agent's own {@code SUCCESS}
     * or {@code FAILED} completion can arrive after a
     * {@link #cancelIfInFlight} transition. The read of the current status and
     * the write happen inside this one synchronized call — the same monitor
     * {@code cancelIfInFlight} holds — so no cancellation can land between the
     * check and the write, which a separate {@link #getJob} followed by
     * {@link #recordJobCompleted(String, JobCompletionEvent)} could not
     * guarantee. A {@code CANCELLED} event itself is always recorded, since the
     * cancelling path sets the row to {@code CANCELLED} before dispatching it.</p>
     *
     * @param workstreamId the workstream the job belongs to
     * @param event        the terminal event
     * @return {@code false} only when the event is a non-cancellation outcome
     *         for a job already recorded as {@code CANCELLED} — a superseded
     *         late completion the caller must not dispatch — or the event is
     *         {@code null}; {@code true} otherwise, <em>including</em> when the
     *         store is unavailable. An unavailable store holds no cancellation
     *         to protect, so returning {@code true} lets the caller dispatch
     *         exactly as it did before this guard existed rather than silently
     *         dropping an ordinary terminal event's fan-out
     */
    public synchronized boolean recordJobCompletedUnlessCancelled(String workstreamId,
                                                                  JobCompletionEvent event) {
        if (event == null) return false;
        // An unavailable store rejects nothing — there is no CANCELLED row for a
        // late completion to overwrite — so the caller proceeds as it always
        // did; the record is simply a no-op.
        if (!isOpen()) return true;
        if (event.getStatus() != JobCompletionEvent.Status.CANCELLED) {
            JobCompletionEvent recorded = getJob(event.getJobId());
            if (recorded != null && recorded.getStatus() == JobCompletionEvent.Status.CANCELLED) {
                return false;
            }
        }
        recordJobCompleted(workstreamId, event);
        return true;
    }

    /**
     * Records the per-runner cost breakdown for a job, replacing any existing
     * rows for that job so a re-reported completion event is idempotent.
     *
     * @param jobId        the job identifier
     * @param costByRunner map of runner name to cumulative USD cost; {@code null}
     *                     or empty clears any existing rows for the job
     */
    public synchronized void recordRunnerCosts(String jobId, Map<String, Double> costByRunner) {
        if (!isOpen()) return;
        breakdownRecorder.recordRunnerCosts(jobId, costByRunner);
    }

    /**
     * Records the per-model cost breakdown for a job, replacing any existing
     * rows for that job so a re-reported completion event is idempotent.
     *
     * @param jobId       the job identifier
     * @param costByModel map of provider/model identifier to cumulative USD cost;
     *                    {@code null} or empty clears any existing rows for the job
     */
    public synchronized void recordModelCosts(String jobId, Map<String, Double> costByModel) {
        if (!isOpen()) return;
        breakdownRecorder.recordModelCosts(jobId, costByModel);
    }

    /**
     * Records the token counts for a job, replacing any existing row so a
     * re-reported completion event is idempotent. Delegates to
     * {@link JobBreakdownRecorder}; a no-op when the store is closed.
     *
     * @param jobId      the job identifier
     * @param input      input tokens
     * @param output     output tokens
     * @param cacheRead  cache-read tokens
     * @param cacheWrite cache-write tokens
     */
    public synchronized void recordTokens(String jobId, long input, long output,
                                          long cacheRead, long cacheWrite) {
        if (!isOpen()) return;
        breakdownRecorder.recordTokens(jobId, input, output, cacheRead, cacheWrite);
    }

    /**
     * Promotes a row still in {@code SUBMITTED} to {@code STARTED} on the
     * strength of a liveness signal — a heartbeat or a phase update — that
     * proves the job is running.
     *
     * <p>The controller's {@code STARTED} row otherwise hangs on a single
     * {@code status=STARTED} event reaching the status-event handler; when that
     * event is lost or never arrives, a job that heartbeats and records phases
     * stays {@code SUBMITTED} and is indistinguishable from one that never
     * started. Making a running-proof signal perform the same transition as
     * {@link #recordJobStarted}'s {@code WHEN MATCHED AND status='SUBMITTED'}
     * branch makes {@code STARTED} derivable from evidence the job is alive.</p>
     *
     * <p>Idempotent: the {@code WHERE status='SUBMITTED' AND completed_at IS
     * NULL} guard means a row already {@code STARTED} or terminal is left
     * untouched, so a later genuine {@code STARTED} event (or a subsequent
     * heartbeat) is a no-op and a terminal row is never resurrected. The
     * placeholder {@code started_at} seeded at submission is overwritten with
     * the signal's instant, exactly as a real start would overwrite it. A
     * {@code null} {@code node} preserves any identity a prior heartbeat
     * recorded (a phase update names no node), matching {@code recordJobStarted}.</p>
     *
     * @param jobId the job identifier
     * @param at    the instant the liveness signal arrived, seeded as {@code started_at}
     * @param node  the worker identity when the signal carried one, else {@code null}
     */
    private void promoteToStarted(String jobId, Instant at, String node) {
        if (!isOpen() || jobId == null || jobId.isEmpty() || at == null) return;

        String sql = "UPDATE job_timing SET status = 'STARTED', started_at = ?, "
            + "node = COALESCE(?, node) "
            + "WHERE job_id = ? AND status = 'SUBMITTED' AND completed_at IS NULL";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(at));
            ps.setString(2, (node != null && !node.isEmpty()) ? truncate(node, 255) : null);
            ps.setString(3, jobId);
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to promote job to STARTED: " + e.getMessage());
        }
    }

    /**
     * Records a liveness heartbeat for a running job.
     *
     * <p>Distinct from the inactivity watchdog, which watches the agent
     * subprocess for stdout silence. A job can log steadily and still be
     * making no progress, and it can also die in a way that never posts a
     * terminal event at all. The heartbeat is what separates "running but
     * slow" from "gone": it is written on a timer by the job itself, so its
     * absence is evidence rather than inference.</p>
     *
     * <p>Written to the same durable store as the rest of the job row on
     * purpose. A heartbeat held only in controller memory disappears in the
     * one failure this is meant to catch — a controller or container restart
     * with jobs in flight — leaving the orphaned job invisible to the scanner
     * rather than terminated by it.</p>
     *
     * @param jobId       the job identifier
     * @param heartbeatAt the moment the job reported itself alive
     */
    public synchronized void recordHeartbeat(String jobId, Instant heartbeatAt) {
        recordHeartbeat(jobId, heartbeatAt, null);
    }

    /**
     * Records a liveness heartbeat for a running job, also recording the
     * worker {@code node} identity the heartbeat named.
     *
     * <p>A heartbeat posted by the job's own harness carries the worker's
     * identity, which the controller never otherwise learns (the job is
     * relayed until a worker accepts it). The {@code node} is recorded only
     * when non-null, so a bare heartbeat never erases a previously recorded
     * identity.</p>
     *
     * @param jobId       the job identifier
     * @param heartbeatAt the moment the job reported itself alive
     * @param node        the worker identity, or {@code null} to leave it
     *                    unchanged
     */
    public synchronized void recordHeartbeat(String jobId, Instant heartbeatAt, String node) {
        if (jobId == null || jobId.isEmpty() || !isOpen()) return;
        if (heartbeatAt == null) return;

        // A heartbeat proves liveness, so it promotes a SUBMITTED row first.
        promoteToStarted(jobId, heartbeatAt, node);

        boolean withNode = node != null && !node.isEmpty();
        String sql = withNode
            ? "UPDATE job_timing SET heartbeat_at = ?, node = ? WHERE job_id = ?"
            : "UPDATE job_timing SET heartbeat_at = ? WHERE job_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(heartbeatAt));
            if (withNode) {
                ps.setString(2, truncate(node, 255));
                ps.setString(3, jobId);
            } else {
                ps.setString(2, jobId);
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to record heartbeat: " + e.getMessage());
        }
    }

    /**
     * Records the lifecycle phase a running job has reached, as the job's own
     * harness reports it.
     *
     * <p>A phase update is itself proof the job is running, so — like a
     * heartbeat — it promotes a row still {@code SUBMITTED} to {@code STARTED}
     * before recording the phase (see {@link #promoteToStarted}). A row's
     * {@code status} therefore reaches {@code STARTED} on the first liveness
     * signal and stays there until the terminal event; without the promotion a
     * job that recorded phases but whose single {@code STARTED} event was lost
     * would remain {@code SUBMITTED} and be misreported as never-started. The
     * phase itself is the harness's word for where it is — a phase wire name on
     * entry, and the same name marked complete on exit — which is what lets a
     * poller tell a job still in its primary session from one whose review
     * phase is running.</p>
     *
     * @param jobId the job identifier
     * @param phase the phase description; {@code null} or empty is ignored
     */
    public synchronized void recordPhase(String jobId, String phase) {
        if (jobId == null || jobId.isEmpty() || !isOpen()) return;
        if (phase == null || phase.isEmpty()) return;

        // A phase update proves liveness; it names no node, promote on arrival.
        promoteToStarted(jobId, Instant.now(), null);

        String sql = "UPDATE job_timing SET phase = ? WHERE job_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, phase);
            ps.setString(2, jobId);
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to record phase: " + e.getMessage());
        }
    }

    /**
     * Returns the lifecycle phase most recently recorded for a job.
     *
     * @param jobId the job identifier
     * @return the phase description, or {@code null} when none was recorded
     *         or the store is unavailable
     */
    public synchronized String getJobPhase(String jobId) {
        if (jobId == null || jobId.isEmpty() || !isOpen()) return null;

        String sql = "SELECT phase FROM job_timing WHERE job_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("phase") : null;
            }
        } catch (SQLException e) {
            warn("Failed to read phase: " + e.getMessage());
            return null;
        }
    }

    /**
     * Returns every job still recorded as running, newest first: status
     * {@code STARTED} and no completion timestamp.
     *
     * @param workstreamId restrict to one workstream, or {@code null} for all
     * @return the active jobs, empty only when none is running
     * @throws JobStateUnavailableException when the store is not open or the
     *         query fails; a failed query is never reported as "no jobs"
     */
    public synchronized List<ActiveJob> getActiveJobs(String workstreamId) {
        return listInFlight("active", "SELECT job_id, workstream_id, started_at, heartbeat_at, description, node "
                + "FROM job_timing WHERE status = 'STARTED' AND completed_at IS NULL", "started_at",
                workstreamId, ActiveJob::fromRow);
    }

    /**
     * Returns every job, in every workstream, that started before {@code to}
     * and was still running at or after {@code from}. Jobs that were only
     * submitted are excluded; they have occupied no agent. The rows feed
     * {@link DailyAgentTime}, which does the per-day arithmetic.
     *
     * @param from the start of the range
     * @param to   the end of the range, exclusive
     * @return the jobs overlapping the range, or an empty list when none or
     *         the store is unavailable
     */
    public synchronized List<JobInterval> getJobIntervals(Instant from, Instant to) {
        if (!isOpen()) return Collections.emptyList();

        String sql = "SELECT job_id, workstream_id, status, started_at, completed_at, heartbeat_at, cost_usd "
            + "FROM job_timing WHERE status <> 'SUBMITTED' AND started_at < ? "
            + "AND (completed_at IS NULL OR completed_at >= ?)";

        List<JobInterval> result = new ArrayList<>();
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(to));
            ps.setTimestamp(2, Timestamp.from(from));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp completed = rs.getTimestamp("completed_at");
                    Timestamp beat = rs.getTimestamp("heartbeat_at");
                    result.add(new JobInterval(rs.getString("job_id"), rs.getString("workstream_id"),
                            rs.getString("status"), rs.getTimestamp("started_at").toInstant(),
                            completed == null ? null : completed.toInstant(),
                            beat == null ? null : beat.toInstant(), rs.getDouble("cost_usd")));
                }
            }
        } catch (SQLException e) {
            warn("Failed to query job intervals: " + e.getMessage());
        }
        return result;
    }

    /**
     * Returns every job the controller accepted but which has not yet started
     * on any worker, newest submission first: status {@code SUBMITTED} and no
     * completion timestamp. This is the query behind the pending/lost surface:
     * a {@link PendingJob} whose {@link PendingJob#isLost(Duration, Instant)}
     * holds is a job that was accepted and never picked up.
     *
     * @param workstreamId restrict to one workstream, or {@code null} for all
     * @return the pending jobs, empty only when none is waiting
     * @throws JobStateUnavailableException when the store is not open or the
     *         query fails; a failed query is never reported as "no jobs"
     */
    public synchronized List<PendingJob> getPendingJobs(String workstreamId) {
        return listInFlight("pending", "SELECT job_id, workstream_id, submitted_at, submitted_by, "
                + "required_labels, description "
                + "FROM job_timing WHERE status = 'SUBMITTED' AND completed_at IS NULL", "submitted_at",
                workstreamId, PendingJob::fromRow);
    }

    /**
     * Lists the jobs still in flight that {@code select} finds, newest first.
     * What is in flight decides whether another job may start and whether a
     * workstream may be archived, so a store that cannot be asked throws
     * rather than answering empty.
     *
     * @param which        which jobs are being listed, for the failure message
     * @param select       the query, without its workstream filter or ordering
     * @param newestColumn the timestamp column ordered on, newest first
     * @param workstreamId restrict to one workstream, or {@code null} for all
     * @param row          reads one job from the current row
     * @param <T>          the kind of job listed
     * @return the jobs, empty only when none is in flight
     * @throws JobStateUnavailableException when the store is not open or the query fails
     */
    private <T> List<T> listInFlight(String which, String select, String newestColumn,
                                     String workstreamId, RowReader<T> row) {
        if (!isOpen()) {
            throw new JobStateUnavailableException("the job store is not open, so its " + which
                    + " jobs cannot be listed", null);
        }
        String sql = select + (workstreamId == null ? "" : " AND workstream_id = ?")
                + " ORDER BY " + newestColumn + " DESC";
        List<T> result = new ArrayList<>();
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            if (workstreamId != null) ps.setString(1, workstreamId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(row.read(rs));
            }
        } catch (SQLException e) {
            throw new JobStateUnavailableException("the " + which + "-job query failed: " + e.getMessage(), e);
        }
        return result;
    }

    /**
     * Reads one value from the current row of a result set.
     *
     * @param <T> the value read
     */
    @FunctionalInterface
    private interface RowReader<T> {

        /**
         * Reads the value from the current row.
         *
         * @param rs the result set, positioned on a row
         * @return the value
         * @throws SQLException when a column cannot be read
         */
        T read(ResultSet rs) throws SQLException;
    }

    /**
     * Returns the moment the controller accepted a job, as recorded by
     * {@link #recordJobSubmitted}.
     *
     * <p>The submission time survives the job's move to {@code STARTED}, so
     * this answers "was the job accepted before instant X" for a running job
     * as well as a pending one.</p>
     *
     * @param jobId the job identifier
     * @return the submission time, or {@code null} when the job has no row or
     *         was never recorded as submitted (e.g. its row was created by a
     *         start event after a controller restart)
     */
    public synchronized Instant getSubmittedAt(String jobId) {
        if (!isOpen() || jobId == null) return null;
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT submitted_at FROM job_timing WHERE job_id = ?")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Timestamp submitted = rs.getTimestamp("submitted_at");
                return submitted == null ? null : submitted.toInstant();
            }
        } catch (SQLException e) {
            warn("Failed to read submitted_at: " + e.getMessage());
            return null;
        }
    }

    /**
     * Atomically moves a job that is still in flight ({@code SUBMITTED} or
     * {@code STARTED}, with no completion timestamp) to {@code CANCELLED}.
     *
     * <p>The check and the write are a single conditional {@code UPDATE}, so a
     * job whose own terminal event was recorded between a caller's snapshot of
     * the in-flight jobs and this call is left exactly as it completed: the
     * method returns {@code false} and the caller must not dispatch a
     * cancellation for it.</p>
     *
     * @param jobId       the job identifier
     * @param cancelledAt the cancellation instant, recorded as the completion
     *                    time
     * @param reason      why the job was cancelled, recorded as its error
     *                    message
     * @return {@code true} when this call moved the job to {@code CANCELLED};
     *         {@code false} when it had already reached a terminal state, has
     *         no row, or the store is unavailable
     */
    public synchronized boolean cancelIfInFlight(String jobId, Instant cancelledAt, String reason) {
        if (!isOpen() || jobId == null || cancelledAt == null) return false;
        String sql = "UPDATE job_timing SET status = 'CANCELLED', completed_at = ?, error_message = ? "
            + "WHERE job_id = ? AND completed_at IS NULL AND status IN ('SUBMITTED', 'STARTED')";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(cancelledAt));
            ps.setString(2, truncate(reason, 2000));
            ps.setString(3, jobId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            warn("Failed to cancel job: " + e.getMessage());
            return false;
        }
    }

    /**
     * Returns the most recent job events for a workstream, newest first.
     *
     * @param workstreamId the workstream identifier
     * @param limit        maximum number of events to return
     * @return list of events, or empty list if none found or store unavailable
     */
    public synchronized List<JobCompletionEvent> getRecentJobs(String workstreamId, int limit) {
        List<JobCompletionEvent> result = new ArrayList<>();
        for (JobRecord record : getRecentJobRecords(workstreamId, limit)) {
            result.add(record.event());
        }
        return result;
    }

    /**
     * Returns the most recent job records for a workstream, newest first, from
     * a single query: each record carries the job's event together with its
     * pending or active record, as {@link #getJobRecord} builds them.
     *
     * <p>A caller that needs both a workstream's recent events and the derived
     * state of the newest one (the workstream listing, for one) reads them here
     * once instead of following {@link #getRecentJobs} with a
     * {@link #getJobRecord} lookup per workstream.</p>
     *
     * @param workstreamId the workstream identifier
     * @param limit        maximum number of records to return
     * @return list of records, or empty list if none found or store unavailable
     */
    public synchronized List<JobRecord> getRecentJobRecords(String workstreamId, int limit) {
        if (!isOpen()) return Collections.emptyList();

        String sql = "SELECT * FROM job_timing WHERE workstream_id = ? "
            + "ORDER BY COALESCE(completed_at, started_at) DESC LIMIT ?";

        List<JobRecord> result = new ArrayList<>();
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, workstreamId);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(rowToJobRecord(rs));
                }
            }
        } catch (SQLException e) {
            warn("Failed to query recent jobs: " + e.getMessage());
        }
        return result;
    }

    /**
     * Returns the most recent event for a specific job, or {@code null} if not found.
     *
     * @param jobId the job identifier
     * @return the event, or null if the job is unknown or the store is unavailable
     */
    public synchronized JobCompletionEvent getJob(String jobId) {
        if (!isOpen()) return null;

        String sql = "SELECT * FROM job_timing WHERE job_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rowToEvent(rs);
                }
            }
        } catch (SQLException e) {
            warn("Failed to query job: " + e.getMessage());
        }
        return null;
    }

    /**
     * Returns one consistent snapshot of a job's record — its event, its pending
     * or active record, its submission time and its phase — from a single read,
     * or {@code null} when the job is unknown or the store is unavailable.
     *
     * <p>A single-job lookup derives the job's event, its lifecycle state, the
     * workstream that owns it, its submission time and its phase from this one
     * row, so a transition between reads cannot make the response combine fields
     * from different lifecycle states. The {@link JobRecord#pending()} record is
     * built only for a {@code SUBMITTED} row and {@link JobRecord#active()} only
     * for a {@code STARTED} one, matching {@link #getPendingJobs} and
     * {@link #getActiveJobs}.</p>
     *
     * <p>A read that cannot be made throws rather than answering {@code null}:
     * a caller deciding on the job's recorded branch must not mistake "the
     * store could not be asked" for "the job has no record".</p>
     *
     * @param jobId the job identifier
     * @return the snapshot, or {@code null} when the job is unknown or {@code jobId} is {@code null}
     * @throws JobStateUnavailableException when the store is not open or the query fails
     */
    public synchronized JobRecord getJobRecord(String jobId) {
        if (jobId == null) return null;
        if (!isOpen()) throw new JobStateUnavailableException("the job store is not open, so job " + jobId
                + " cannot be read", null);

        String sql = "SELECT * FROM job_timing WHERE job_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rowToJobRecord(rs) : null;
            }
        } catch (SQLException e) {
            throw new JobStateUnavailableException("the record of job " + jobId + " could not be read: "
                    + e.getMessage(), e);
        }
    }

    /**
     * Constructs a {@link JobRecord} from the current row of a result set: the
     * event, the pending record for a {@code SUBMITTED} row, the active record
     * for a {@code STARTED} one, the submission time and the phase.
     */
    private JobRecord rowToJobRecord(ResultSet rs) throws SQLException {
        JobCompletionEvent.Status status = parseStatus(rs.getString("status"));
        PendingJob pending = status == JobCompletionEvent.Status.SUBMITTED
                ? PendingJob.fromRow(rs) : null;
        ActiveJob active = status == JobCompletionEvent.Status.STARTED
                ? ActiveJob.fromRow(rs) : null;
        Timestamp submitted = rs.getTimestamp("submitted_at");
        Instant submittedAt = submitted == null ? null : submitted.toInstant();
        String phase = rs.getString("phase");
        return new JobRecord(rowToEvent(rs), pending, active, submittedAt, phase, rs.getString("repo_url"));
    }

    /**
     * Constructs a {@link JobCompletionEvent} from the current row of a ResultSet.
     * Returns a best-effort reconstruction; Claude-specific fields default to zero/null.
     * Cost fields are populated from the per-runner and per-model cost tables so that
     * {@code getJob} can return an event with a complete cost picture.
     *
     * <p>The event's {@code timestamp} / {@code eventTime} are overwritten with the
     * persisted {@code completed_at} (falling back to {@code started_at} when the row
     * has not been completed yet, e.g. a {@code STARTED} status). The plain
     * constructor stamps {@code Instant.now()}, which would make every read return the
     * read-time instant rather than when the job actually happened.</p>
     *
     * <p>The event's {@code startedAt} is left {@code null} for a job that never
     * started: that row's {@code started_at} column is only a {@code NOT NULL}
     * placeholder seeded to the submission time (see {@link #recordJobSubmitted})
     * until a real start overwrites it, so a {@code started_at} still equal to
     * {@code submitted_at} — on a {@code SUBMITTED} row, or on one cancelled before
     * it ever started — is that placeholder, and presenting it as a real start
     * would make a job that never ran look started.</p>
     *
     * <p>The persisted {@code error_message} is applied even to a status whose
     * reconstruction factory does not take one, such as {@link JobCompletionEvent.Status#SUCCESS}:
     * that column doubles as a diagnostic summary channel (enforcement-rule
     * retirement reasons folded in by {@link CodingAgentJobEvent#forJob}, for
     * one), and dropping it here would lose that summary every time the
     * controller reloads the job. Statuses whose factory already set the
     * message keep it.</p>
     */
    private JobCompletionEvent rowToEvent(ResultSet rs) throws SQLException {
        String jobId = rs.getString("job_id");
        String statusStr = rs.getString("status");
        String description = rs.getString("description");
        String targetBranch = rs.getString("target_branch");
        String commitHash = rs.getString("commit_hash");
        String pullRequestUrl = rs.getString("pull_request_url");
        String errorMessage = rs.getString("error_message");

        JobCompletionEvent.Status status = parseStatus(statusStr);

        JobCompletionEvent event;
        if (status == JobCompletionEvent.Status.FAILED) {
            event = JobCompletionEvent.failed(jobId, description, errorMessage, null);
        } else if (status == JobCompletionEvent.Status.SUCCESS) {
            event = JobCompletionEvent.success(jobId, description);
        } else if (status == JobCompletionEvent.Status.DEGRADED) {
            event = JobCompletionEvent.degraded(jobId, description, errorMessage);
        } else if (status == JobCompletionEvent.Status.CANCELLED) {
            event = JobCompletionEvent.cancelled(jobId, description, errorMessage);
        } else if (status == JobCompletionEvent.Status.BLOCKED
                && rs.getString("blocked_category") != null) {
            event = CodingAgentJobEvent.blocked(jobId, description, new BlockReport(
                    rs.getString("blocked_category"), rs.getString("blocked_detail"),
                    rs.getBoolean("blocked_verified")));
        } else {
            event = new JobCompletionEvent(jobId, status, description);
        }

        // Restore the persisted error_message when the factory above did not
        // set one (see javadoc); statuses that already carry it are untouched.
        if (errorMessage != null && event.getErrorMessage() == null) {
            event.setErrorMessage(errorMessage);
        }

        // Source the event time from the persisted row: completed_at when present,
        // started_at otherwise.
        Timestamp completedTs = rs.getTimestamp("completed_at");
        Timestamp startedTs = rs.getTimestamp("started_at");
        Timestamp submittedTs = rs.getTimestamp("submitted_at");
        Instant rowInstant = completedTs != null ? completedTs.toInstant()
                : (startedTs != null ? startedTs.toInstant() : null);
        if (rowInstant != null) {
            event.setTimestamp(rowInstant);
        }
        // started_at is seeded to submitted_at at submission and overwritten only
        // on a real start, so a started_at still equal to submitted_at is the
        // placeholder (a SUBMITTED row, or one cancelled before it started).
        if (startedTs != null && !startedTs.equals(submittedTs)) {
            event.setStartedAt(startedTs.toInstant());
        }
        if (completedTs != null) {
            event.setFinishedAt(completedTs.toInstant());
        }

        if (targetBranch != null || commitHash != null) {
            event.withGitInfo(targetBranch, commitHash,
                Collections.emptyList(), Collections.emptyList(), commitHash != null);
        }
        if (pullRequestUrl != null) {
            event.withPullRequestUrl(pullRequestUrl);
        }
        if (outcomeRecords != null) outcomeRecords.restore(rs, event);

        event.setTotalCostUsd(rs.getDouble("cost_usd"));
        event.setCostByRunner(queryCostForJob(jobId, "job_runner_cost", "runner"));
        event.setCostByModel(queryCostForJob(jobId, "job_model_cost", "model"));

        return event;
    }

    /**
     * Parses a stored status string, defaulting to {@code STARTED} for a value
     * that does not name a known status (a row left by an older schema or a
     * partial write).
     *
     * @param statusStr the persisted status column value
     * @return the parsed status, or {@code STARTED} when it is unrecognised
     */
    private static JobCompletionEvent.Status parseStatus(String statusStr) {
        try {
            return JobCompletionEvent.Status.valueOf(statusStr);
        } catch (IllegalArgumentException e) {
            return JobCompletionEvent.Status.STARTED;
        }
    }

    /**
     * Queries all cost rows for a specific job from a cost table.
     *
     * @param jobId      the job identifier
     * @param table      the cost table name ({@code job_runner_cost} or {@code job_model_cost})
     * @param keyColumn  the key column name ({@code runner} or {@code model})
     * @return map of cost key to USD amount, never {@code null}
     */
    private Map<String, Double> queryCostForJob(String jobId, String table, String keyColumn) {
        Map<String, Double> result = new LinkedHashMap<>();
        if (!isOpen()) return result;
        String sql = "SELECT " + keyColumn + ", cost_usd FROM " + table + " WHERE job_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString(keyColumn), rs.getDouble("cost_usd"));
                }
            }
        } catch (SQLException e) {
            warn("Failed to query cost for job " + jobId + " from " + table + ": " + e.getMessage());
        }
        return result;
    }

    /**
     * Returns aggregated statistics for all workstreams in the given week.
     *
     * @param weekStart the Monday starting the week
     * @return the aggregated stats
     */
    public WeeklyStats getWeeklyStats(LocalDate weekStart) {
        return getWeeklyStats(null, weekStart);
    }

    /**
     * Returns aggregated statistics for a specific workstream in the given week.
     *
     * @param workstreamId the workstream to filter by, or null for all
     * @param weekStart    the Monday starting the week
     * @return the aggregated stats
     */
    public synchronized WeeklyStats getWeeklyStats(String workstreamId, LocalDate weekStart) {
        if (!isOpen()) return new WeeklyStats();
        return weeklyStatsAggregator.forWeek(workstreamId, weekStart);
    }

    /**
     * Computes the windowed throughput retrospective for {@code query}:
     * outcomes, spend, tokens, turns and agent time over an arbitrary
     * window, with per-kind, per-workstream and per-node breakdowns.
     *
     * @param query         the window and optional workstream filter
     * @param now           the reference instant for running-job time and the
     *                      unresponsive label
     * @param lostThreshold the wait past which a still-submitted job counts as
     *                      {@link PendingJob#LOST}
     * @return the computed stats, empty when the store is closed
     */
    public synchronized WindowStats getWindowStats(WindowQuery query, Instant now,
                                                   Duration lostThreshold) {
        if (!isOpen()) return new WindowStats();
        return windowStatsAggregator.forWindow(query, now, lostThreshold);
    }

    /**
     * Formats a cost-by-key map compactly for inclusion in a stats line,
     * e.g. {@code " (claude $1.20, opencode $0.03)"}. Returns an empty string
     * when the map is empty so callers can append it unconditionally.
     *
     * @param costMap map of key (runner name, provider/model identifier, etc.) to USD cost
     * @return a compact parenthesised breakdown, or {@code ""} when empty
     */
    public static String formatCostBreakdown(Map<String, Double> costMap) {
        if (costMap == null || costMap.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(" (");
        boolean first = true;
        for (Map.Entry<String, Double> entry : costMap.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(entry.getKey()).append(" $")
                .append(String.format("%.2f", entry.getValue() != null ? entry.getValue() : 0.0));
        }
        return sb.append(')').toString();
    }

    /**
     * Formats a cost-by-model map as one line per model for Slack output,
     * stripping provider prefixes (e.g. "openrouter/") from model keys.
     * Zero-cost entries are omitted. Returns an empty string when the map
     * is empty so callers can append it unconditionally.
     *
     * <p>Sample output:
     * <pre>
     *    :moneybag: $0.13 - minimax/minimax-m2.7
     *    :moneybag: $0.48 - sonnet
     * </pre>
     *
     * @param costByModel map of provider/model identifier to USD cost
     * @return a multi-line model breakdown, or {@code ""} when empty
     */
    public static String formatModelCostLines(Map<String, Double> costByModel) {
        if (costByModel == null || costByModel.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Double> entry : costByModel.entrySet()) {
            if (entry.getValue() == null || entry.getValue() <= 0.0) continue;
            String model = entry.getKey();
            int slashIdx = model.indexOf('/');
            if (slashIdx >= 0) {
                model = model.substring(slashIdx + 1);
            }
            sb.append("   :moneybag: $").append(String.format("%.2f", entry.getValue()));
            sb.append(" - ").append(model).append("\n");
        }
        return sb.toString();
    }

    /**
     * Returns per-workstream statistics for the given week.
     *
     * @param weekStart the Monday starting the week
     * @return map of workstream ID to stats
     */
    public synchronized Map<String, WeeklyStats> getWeeklyStatsByWorkstream(LocalDate weekStart) {
        if (!isOpen()) return new LinkedHashMap<>();
        return weeklyStatsAggregator.byWorkstream(weekStart);
    }

    /**
     * Stores the Slack message timestamp for a job.
     *
     * <p>Called after the submission message is successfully posted to Slack so
     * that {@link #getActiveWorkstreams} can construct message links for recent jobs.</p>
     *
     * @param jobId         the job identifier
     * @param slackMessageTs the Slack message timestamp (e.g., {@code "1234567890.123456"})
     */
    public synchronized void updateJobSlackTs(String jobId, String slackMessageTs) {
        if (!isOpen() || jobId == null || slackMessageTs == null) return;

        String sql = "UPDATE job_timing SET slack_message_ts = ? WHERE job_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, slackMessageTs);
            ps.setString(2, jobId);
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to update slack_message_ts for job " + jobId + ": " + e.getMessage());
        }
    }

    /**
     * Returns the persisted Slack message timestamp for {@code jobId}, or
     * {@code null} when none has been recorded.
     *
     * <p>This is the durable counterpart to
     * {@link SlackNotifier#getThreadTs(String)}'s in-memory lookup. The
     * in-memory map is cleared by
     * {@link SlackNotifier#onJobCompleted(String, JobCompletionEvent)} once
     * the completion message has been posted; a late-arriving
     * {@code send_message} call (e.g. an enforcement-phase agent that
     * flushes its last tool call after the controller has already moved
     * on) would otherwise fall back to posting at the top of the channel
     * instead of inside the job's thread. Callers that want the message
     * to land in the original thread regardless of lifecycle ordering
     * should consult this method as a fallback.</p>
     *
     * @param jobId the job identifier (must not be {@code null})
     * @return the previously-recorded Slack message timestamp, or
     *         {@code null} when no row exists, no {@code slack_message_ts}
     *         has been recorded for it, or the store is unavailable
     */
    public synchronized String getJobSlackTs(String jobId) {
        if (!isOpen() || jobId == null) return null;
        String sql = "SELECT slack_message_ts FROM job_timing WHERE job_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String ts = rs.getString(1);
                    if (ts != null && !ts.isEmpty()) return ts;
                }
            }
        } catch (SQLException e) {
            warn("Failed to read slack_message_ts for job " + jobId + ": " + e.getMessage());
        }
        return null;
    }

    /**
     * Returns per-workstream job activity for jobs completed on or after {@code since}.
     *
     * <p>Only workstreams with at least one completed job in the window are returned.
     * A job is considered "in the window" when its {@code completed_at} timestamp falls
     * on or after {@code since}. For rows that lack a {@code completed_at} value (e.g.,
     * jobs inserted during a controller restart), {@code started_at} is used as the
     * fallback via {@code COALESCE(completed_at, started_at)}.</p>
     *
     * <p>Each entry includes job counts by status and a short list of recent jobs with
     * their Slack message timestamps (for constructing message links).</p>
     *
     * @param since the start of the activity window (inclusive), matched against completion time
     * @return map of workstream ID to activity summary, ordered by job count descending
     */
    public synchronized Map<String, WorkstreamActivity> getActiveWorkstreams(Instant since) {
        Map<String, WorkstreamActivity> result = new LinkedHashMap<>();
        if (!isOpen()) return result;

        String aggSql = "SELECT workstream_id, "
            + "COUNT(*) AS job_count, "
            + "COALESCE(SUM(CASE WHEN status = 'SUCCESS' THEN 1 ELSE 0 END), 0) AS success_count, "
            + "COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failed_count, "
            + "COALESCE(SUM(CASE WHEN status = 'CANCELLED' THEN 1 ELSE 0 END), 0) AS cancelled_count "
            + "FROM job_timing "
            + "WHERE COALESCE(completed_at, started_at) >= ? AND status NOT IN ('STARTED', 'SUBMITTED') "
            + "GROUP BY workstream_id "
            + "ORDER BY job_count DESC";

        try (PreparedStatement ps = connection().prepareStatement(aggSql)) {
            ps.setTimestamp(1, Timestamp.from(since));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    WorkstreamActivity activity = new WorkstreamActivity();
                    activity.workstreamId = rs.getString("workstream_id");
                    activity.jobCount = rs.getInt("job_count");
                    activity.successCount = rs.getInt("success_count");
                    activity.failedCount = rs.getInt("failed_count");
                    activity.cancelledCount = rs.getInt("cancelled_count");
                    result.put(activity.workstreamId, activity);
                }
            }
        } catch (SQLException e) {
            warn("Failed to query active workstreams: " + e.getMessage());
            return result;
        }

        // Fetch up to 5 recent jobs with Slack ts for each active workstream
        String jobsSql = "SELECT job_id, slack_message_ts FROM job_timing "
            + "WHERE workstream_id = ? AND COALESCE(completed_at, started_at) >= ? AND slack_message_ts IS NOT NULL "
            + "ORDER BY COALESCE(completed_at, started_at) DESC LIMIT 5";

        for (WorkstreamActivity activity : result.values()) {
            try (PreparedStatement ps = connection().prepareStatement(jobsSql)) {
                ps.setString(1, activity.workstreamId);
                ps.setTimestamp(2, Timestamp.from(since));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        activity.recentJobs.add(new String[]{
                            rs.getString("job_id"),
                            rs.getString("slack_message_ts")
                        });
                    }
                }
            } catch (SQLException e) {
                warn("Failed to query recent jobs for workstream "
                    + activity.workstreamId + ": " + e.getMessage());
            }
        }

        return result;
    }

    /**
     * Truncates a string to at most {@code maxLength} characters with
     * {@link Truncation#CUT}, keeping {@code null} as {@code null} so an absent
     * value is stored as SQL {@code NULL} rather than an empty string.
     *
     * @param s         the string to truncate, or {@code null}
     * @param maxLength maximum number of characters to retain
     * @return the original string if it is shorter than {@code maxLength},
     *         its first {@code maxLength} characters otherwise, or
     *         {@code null} if {@code s} is {@code null}
     */
    static String truncate(String s, int maxLength) {
        return s == null ? null : Truncation.CUT.apply(s, maxLength);
    }

    /**
     * Per-workstream activity summary for a rolling time window.
     */
    public static class WorkstreamActivity {
        /** The workstream identifier. */
        public String workstreamId;
        /** Total number of completed jobs in the window. */
        public int jobCount;
        /** Number of successful jobs in the window. */
        public int successCount;
        /** Number of failed jobs in the window. */
        public int failedCount;
        /** Number of cancelled jobs in the window. */
        public int cancelledCount;
        /**
         * Up to 5 recent jobs, each as {@code [jobId, slackMessageTs]}.
         * Only jobs with a stored Slack message timestamp are included.
         */
        public List<String[]> recentJobs = new ArrayList<>();
    }
}
