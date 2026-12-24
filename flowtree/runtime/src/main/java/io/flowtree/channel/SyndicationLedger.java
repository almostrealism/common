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

package io.flowtree.channel;

import io.flowtree.controller.ControllerDatabase;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The controller's record of job syndication: one row per job and prompt
 * version, holding the outcome of summarising that job into its workstream's
 * channels.
 *
 * <p>The row is the idempotency key: a job whose row exists for the current
 * prompt version is never summarised again, so a replayed completion event
 * costs nothing. The rows of one workspace written today are also what the
 * per-workspace daily limit counts. The table is kept apart from the job
 * statistics' cost tables on purpose: those hold what a job's own agent runs
 * spent, and a summary's cost is spent on the job, not by it.</p>
 *
 * <p>Without an open database (no data directory, or a failure to open) the
 * ledger keeps its rows in memory, so syndication still runs once per job
 * for the life of the controller.</p>
 *
 * @author Michael Murray
 * @see SyndicationListener
 */
public class SyndicationLedger extends ControllerDatabase {

    /** File name of the database within the controller data directory. */
    public static final String DATABASE_NAME = "syndication";

    /** Outcome recorded when the call has been accepted for processing. */
    public static final String PENDING = "pending";

    /** Outcome recorded when the daily limit stopped the job being summarised. */
    public static final String SKIPPED_LIMIT = "skipped-limit";

    /**
     * Outcome recorded when the listener dropped the job before it was
     * summarised: its queue was full, or it had been closed. The recorded
     * reason says which.
     */
    public static final String DROPPED = "dropped";

    /** Schema of the one table: a row per job and prompt version. */
    private static final String CREATE_TABLE =
            "CREATE CACHED TABLE IF NOT EXISTS syndication ("
                    + "job_id VARCHAR(256) NOT NULL, "
                    + "prompt_version VARCHAR(32) NOT NULL, "
                    + "workspace_id VARCHAR(256), "
                    + "workstream_id VARCHAR(256), "
                    + "outcome VARCHAR(32) NOT NULL, "
                    + "reason VARCHAR(1024), "
                    + "cost_usd DOUBLE, "
                    + "recorded_at TIMESTAMP NOT NULL, "
                    + "PRIMARY KEY (job_id, prompt_version))";

    /** Rows held in memory when the database is not open, keyed by job and version. */
    private final Map<String, Row> memoryRows = new ConcurrentHashMap<>();

    /**
     * One recorded outcome.
     *
     * @param workspaceId  the job's workspace
     * @param workstreamId the job's workstream
     * @param outcome      {@code pending}, {@code stored}, {@code nothing},
     *                     {@code already-stored}, {@code skipped-limit}, {@code dropped} or {@code failed}
     * @param reason       the short reason recorded with the outcome, or {@code null}
     * @param costUsd      the synthesis cost, or {@code null} when unknown
     * @param recordedAt   when the job was claimed
     */
    private record Row(String workspaceId, String workstreamId, String outcome, String reason,
                       Double costUsd, Instant recordedAt) { }

    /**
     * Creates a ledger backed by the HSQLDB file at {@code dbPath}.
     *
     * @param dbPath path to the database file without extension, or
     *               {@code null} for a memory-only ledger
     */
    public SyndicationLedger(String dbPath) {
        super(dbPath);
    }

    @Override
    protected void prepare() throws SQLException {
        try (Statement stmt = connection().createStatement()) {
            stmt.execute("SET FILES WRITE DELAY FALSE");
            stmt.execute(CREATE_TABLE);
        }
    }

    /**
     * Claims a job for summarising: records it as {@link #PENDING} unless a
     * row for the same job and prompt version already exists.
     *
     * @param jobId         the finished job
     * @param promptVersion the syndication prompt version
     * @param workspaceId   the job's workspace
     * @param workstreamId  the job's workstream
     * @return {@code true} when this call claimed the job; {@code false} when
     *         it was already claimed or summarised
     */
    public boolean claim(String jobId, String promptVersion, String workspaceId, String workstreamId) {
        return claim(jobId, promptVersion, workspaceId, workstreamId, Instant.now());
    }

    /**
     * Claims a job for summarising at {@code claimedAt}, the time a window
     * report counts the job's syndication at (see {@link #window}).
     *
     * @param jobId         the finished job
     * @param promptVersion the syndication prompt version
     * @param workspaceId   the job's workspace
     * @param workstreamId  the job's workstream
     * @param claimedAt     when the job is claimed
     * @return {@code true} when this call claimed the job; {@code false} when
     *         it was already claimed or summarised
     */
    public synchronized boolean claim(String jobId, String promptVersion, String workspaceId,
                                      String workstreamId, Instant claimedAt) {
        if (!isOpen()) {
            return memoryRows.putIfAbsent(key(jobId, promptVersion),
                    new Row(workspaceId, workstreamId, PENDING, null, null, claimedAt)) == null;
        }
        try (PreparedStatement ps = connection().prepareStatement(
                "INSERT INTO syndication (job_id, prompt_version, workspace_id, workstream_id, "
                        + "outcome, recorded_at) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, jobId);
            ps.setString(2, promptVersion);
            ps.setString(3, workspaceId);
            ps.setString(4, workstreamId);
            ps.setString(5, PENDING);
            ps.setTimestamp(6, Timestamp.from(claimedAt));
            ps.executeUpdate();
            return true;
        } catch (SQLException duplicate) {
            return false;
        }
    }

    /**
     * Records the final outcome of a claimed job.
     *
     * @param jobId         the job
     * @param promptVersion the prompt version it was claimed under
     * @param outcome       the outcome
     * @param reason        a short reason, or {@code null}
     * @param costUsd       the synthesis cost, or {@code null} when unknown
     */
    public synchronized void record(String jobId, String promptVersion, String outcome,
                                    String reason, Double costUsd) {
        if (!isOpen()) {
            memoryRows.computeIfPresent(key(jobId, promptVersion),
                    (k, row) -> new Row(row.workspaceId(), row.workstreamId(), outcome,
                            reason == null ? null : truncate(reason), costUsd, row.recordedAt()));
            return;
        }
        try (PreparedStatement ps = connection().prepareStatement(
                "UPDATE syndication SET outcome = ?, reason = ?, cost_usd = ? "
                        + "WHERE job_id = ? AND prompt_version = ?")) {
            ps.setString(1, outcome);
            ps.setString(2, reason == null ? null : truncate(reason));
            if (costUsd == null) {
                ps.setNull(3, Types.DOUBLE);
            } else {
                ps.setDouble(3, costUsd);
            }
            ps.setString(4, jobId);
            ps.setString(5, promptVersion);
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to record syndication outcome for " + jobId + ": " + e.getMessage());
        }
    }

    /**
     * Counts the jobs of a workspace claimed today (UTC) that were neither
     * stopped by the limit nor dropped before they ran, which is what the
     * daily limit is compared with.
     *
     * @param workspaceId the workspace
     * @return the number of jobs summarised or being summarised today
     */
    public synchronized int countToday(String workspaceId) {
        Instant midnight = LocalDate.now(ZoneOffset.UTC).atStartOfDay().toInstant(ZoneOffset.UTC);
        if (!isOpen()) {
            return (int) memoryRows.values().stream()
                    .filter(r -> workspaceId.equals(r.workspaceId()))
                    .filter(r -> !SKIPPED_LIMIT.equals(r.outcome()) && !DROPPED.equals(r.outcome()))
                    .filter(r -> !r.recordedAt().isBefore(midnight))
                    .count();
        }
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT COUNT(*) FROM syndication WHERE workspace_id = ? "
                        + "AND outcome NOT IN (?, ?) AND recorded_at >= ?")) {
            ps.setString(1, workspaceId);
            ps.setString(2, SKIPPED_LIMIT);
            ps.setString(3, DROPPED);
            ps.setTimestamp(4, Timestamp.from(midnight));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            warn("Failed to count syndication for " + workspaceId + ": " + e.getMessage());
            return 0;
        }
    }

    /**
     * Tallies the jobs claimed in the half-open window {@code [from, to)}, by
     * outcome and cost, in total and per workspace. A row is counted by its
     * claim time, which {@link #record} never moves; see
     * {@link SyndicationWindow} for the counting and cost-coverage rules.
     *
     * @param from         inclusive window start
     * @param to           exclusive window end
     * @param workstreamId restricts the tally to one workstream, or {@code null}
     *                     for every workstream
     * @return the tally, or {@code null} when the ledger could not be read, so
     *         that an unreadable ledger is never reported as an empty window
     */
    public synchronized SyndicationWindow window(Instant from, Instant to, String workstreamId) {
        SyndicationWindow window = new SyndicationWindow();
        if (!isOpen()) {
            memoryRows.values().stream()
                    .filter(r -> !r.recordedAt().isBefore(from) && r.recordedAt().isBefore(to))
                    .filter(r -> workstreamId == null || workstreamId.equals(r.workstreamId()))
                    .forEach(r -> window.add(r.workspaceId(), r.outcome(), r.costUsd()));
            return window;
        }
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT workspace_id, outcome, cost_usd FROM syndication "
                        + "WHERE recorded_at >= ? AND recorded_at < ?"
                        + (workstreamId == null ? "" : " AND workstream_id = ?"))) {
            ps.setTimestamp(1, Timestamp.from(from));
            ps.setTimestamp(2, Timestamp.from(to));
            if (workstreamId != null) ps.setString(3, workstreamId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    double raw = rs.getDouble("cost_usd");
                    Double cost = rs.wasNull() ? null : raw;
                    window.add(rs.getString("workspace_id"), rs.getString("outcome"), cost);
                }
            }
            return window;
        } catch (SQLException e) {
            warn("Failed to read the syndication window: " + e.getMessage());
            return null;
        }
    }

    /**
     * Returns the recorded outcome of a job, for tests and diagnostics.
     *
     * @param jobId         the job
     * @param promptVersion the prompt version
     * @return the outcome, or {@code null} when the job has no row
     */
    public synchronized String outcome(String jobId, String promptVersion) {
        if (!isOpen()) {
            Row row = memoryRows.get(key(jobId, promptVersion));
            return row == null ? null : row.outcome();
        }
        return readColumn("outcome", jobId, promptVersion);
    }

    /**
     * Returns the reason recorded with a job's outcome, for tests and
     * diagnostics.
     *
     * @param jobId         the job
     * @param promptVersion the prompt version
     * @return the reason, or {@code null} when the job has no row or no reason
     */
    public synchronized String reason(String jobId, String promptVersion) {
        if (!isOpen()) {
            Row row = memoryRows.get(key(jobId, promptVersion));
            return row == null ? null : row.reason();
        }
        return readColumn("reason", jobId, promptVersion);
    }

    /**
     * Reads one column of a job's row from the database.
     *
     * @param column        {@code outcome} or {@code reason}
     * @param jobId         the job
     * @param promptVersion the prompt version
     * @return the value, or {@code null} when there is no row or the read fails
     */
    private String readColumn(String column, String jobId, String promptVersion) {
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT " + column + " FROM syndication WHERE job_id = ? AND prompt_version = ?")) {
            ps.setString(1, jobId);
            ps.setString(2, promptVersion);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            warn("Failed to read syndication " + column + " for " + jobId + ": " + e.getMessage());
            return null;
        }
    }

    /** The in-memory key of a job and prompt version. */
    private static String key(String jobId, String promptVersion) {
        return jobId + "\n" + promptVersion;
    }

    /** Bounds a reason to the column width. */
    private static String truncate(String reason) {
        return reason.length() <= 1024 ? reason : reason.substring(0, 1024);
    }
}
