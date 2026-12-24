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

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The durable record of every branch's queue: the {@link QueuedJob} entries the
 * controller accepted to run after the work in flight on their branch.
 *
 * <p>The queue lives here, in the controller's data directory, and not in any
 * submitter, so an entry survives a controller restart and a worker restart:
 * no worker holds an entry before it starts, and the controller reads its
 * queue back from this database when it comes up. Every change of an entry's
 * state is written before the controller acts on it; an entry the controller
 * was starting when it stopped is therefore found in
 * {@link QueuedJob.State#STARTING} and is held rather than started twice.</p>
 *
 * <p>Finished entries ({@link QueuedJob.State#DONE}, {@link QueuedJob.State#WITHDRAWN})
 * are kept, with who changed them and why, so a withdrawal stays on record.
 * {@link #live()} reads only the entries that still matter to a branch.</p>
 */
public class BranchQueueStore extends ControllerDatabase {

    /** Name of the queue database file within the controller's data directory. */
    public static final String DATABASE_NAME = "branch-queue";

    /** DDL creating the queue table if absent. */
    private static final String CREATE_TABLE = ""
        + "CREATE TABLE IF NOT EXISTS branch_queue ("
        + "    queue_id            VARCHAR(64)   PRIMARY KEY,"
        + "    seq                 BIGINT        NOT NULL,"
        + "    workstream_id       VARCHAR(255),"
        + "    repo_url            VARCHAR(1024),"
        + "    branch              VARCHAR(1024) NOT NULL,"
        + "    description         VARCHAR(4000),"
        + "    submitted_by        VARCHAR(255),"
        + "    submit_body         LONGVARCHAR   NOT NULL,"
        + "    state               VARCHAR(16)   NOT NULL,"
        + "    asked_to_queue      BOOLEAN       NOT NULL,"
        + "    run_if_ahead_fails  BOOLEAN       NOT NULL,"
        + "    trigger_reason      VARCHAR(64),"
        + "    ahead_job_id        VARCHAR(255),"
        + "    held_reason         VARCHAR(4000),"
        + "    started_job_id      VARCHAR(255),"
        + "    queued_at           TIMESTAMP,"
        + "    changed_at          TIMESTAMP,"
        + "    changed_by          VARCHAR(512)"
        + ")";

    /** The columns of a row, in the order {@link #save} binds them. */
    private static final String COLUMNS = "queue_id, seq, workstream_id, repo_url, branch, description, "
        + "submitted_by, submit_body, state, asked_to_queue, run_if_ahead_fails, trigger_reason, ahead_job_id, "
        + "held_reason, started_job_id, queued_at, changed_at, changed_by";

    /**
     * Creates a queue store backed by an HSQLDB file database.
     *
     * @param dbPath path to the HSQLDB database file (without extension)
     */
    public BranchQueueStore(String dbPath) {
        super(dbPath);
    }

    @Override
    protected void prepare() throws SQLException {
        try (Statement stmt = connection().createStatement()) {
            stmt.execute(CREATE_TABLE);
        }
    }

    /**
     * Returns the next acceptance order number: one more than any recorded.
     *
     * @return the next sequence number, or {@code 1} when the queue is empty or unreadable
     */
    public synchronized long nextSeq() {
        if (!isOpen()) return 1;
        try (Statement stmt = connection().createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COALESCE(MAX(seq), 0) + 1 FROM branch_queue")) {
            return rs.next() ? rs.getLong(1) : 1;
        } catch (SQLException e) {
            warn("Failed to read the queue sequence: " + e.getMessage());
            return 1;
        }
    }

    /**
     * Writes an entry, replacing any earlier version of it.
     *
     * @param entry the entry
     * @return {@code true} when it was written; {@code false} when the store is
     *         closed or the write failed, in which case the caller must not act on it
     */
    public synchronized boolean save(QueuedJob entry) {
        if (!isOpen() || entry == null) return false;
        String sql = "MERGE INTO branch_queue USING (VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)) "
            + "AS v(" + COLUMNS + ") ON branch_queue.queue_id = v.queue_id "
            + "WHEN MATCHED THEN UPDATE SET workstream_id = v.workstream_id, state = v.state, "
            + "ahead_job_id = v.ahead_job_id, held_reason = v.held_reason, started_job_id = v.started_job_id, "
            + "changed_at = v.changed_at, changed_by = v.changed_by "
            + "WHEN NOT MATCHED THEN INSERT (" + COLUMNS + ") VALUES (v.queue_id, v.seq, v.workstream_id, "
            + "v.repo_url, v.branch, v.description, v.submitted_by, v.submit_body, v.state, v.asked_to_queue, "
            + "v.run_if_ahead_fails, v.trigger_reason, v.ahead_job_id, v.held_reason, v.started_job_id, v.queued_at, "
            + "v.changed_at, v.changed_by)";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, entry.queueId());
            ps.setLong(2, entry.seq());
            ps.setString(3, entry.workstreamId());
            ps.setString(4, entry.repoUrl());
            ps.setString(5, entry.branch());
            ps.setString(6, truncate(entry.description()));
            ps.setString(7, entry.submittedBy());
            ps.setString(8, entry.body());
            ps.setString(9, entry.state().name());
            ps.setBoolean(10, entry.askedToQueue());
            ps.setBoolean(11, entry.runIfAheadFails());
            ps.setString(12, entry.triggerReason());
            ps.setString(13, entry.aheadJobId());
            ps.setString(14, truncate(entry.heldReason()));
            ps.setString(15, entry.startedJobId());
            ps.setTimestamp(16, timestamp(entry.queuedAt()));
            ps.setTimestamp(17, timestamp(entry.changedAt()));
            ps.setString(18, entry.changedBy());
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            warn("Failed to save queue entry " + entry.queueId() + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Returns one entry, in whatever state it is.
     *
     * @param queueId the entry's identifier
     * @return the entry, or {@code null} when unknown or the store is unavailable
     */
    public synchronized QueuedJob find(String queueId) {
        if (!isOpen() || queueId == null) return null;
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT * FROM branch_queue WHERE queue_id = ?")) {
            ps.setString(1, queueId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? row(rs) : null;
            }
        } catch (SQLException e) {
            warn("Failed to read queue entry " + queueId + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Returns every entry that is still waiting or whose job is still running,
     * in acceptance order.
     *
     * @return the live entries, or an empty list when none or the store is unavailable
     */
    public synchronized List<QueuedJob> live() {
        if (!isOpen()) return Collections.emptyList();
        List<QueuedJob> entries = new ArrayList<>();
        try (Statement stmt = connection().createStatement();
             ResultSet rs = stmt.executeQuery("SELECT * FROM branch_queue WHERE state IN "
                     + "('QUEUED', 'HELD', 'STARTING', 'STARTED') ORDER BY seq")) {
            while (rs.next()) entries.add(row(rs));
        } catch (SQLException e) {
            warn("Failed to read the queue: " + e.getMessage());
        }
        return entries;
    }

    /** Builds an entry from the current row. */
    private static QueuedJob row(ResultSet rs) throws SQLException {
        return new QueuedJob(rs.getString("queue_id"), rs.getLong("seq"), rs.getString("workstream_id"),
                rs.getString("repo_url"), rs.getString("branch"), rs.getString("description"),
                rs.getString("submitted_by"), rs.getString("submit_body"),
                QueuedJob.State.valueOf(rs.getString("state")), rs.getBoolean("asked_to_queue"),
                rs.getBoolean("run_if_ahead_fails"), rs.getString("trigger_reason"), rs.getString("ahead_job_id"),
                rs.getString("held_reason"), rs.getString("started_job_id"), instant(rs.getTimestamp("queued_at")),
                instant(rs.getTimestamp("changed_at")), rs.getString("changed_by"));
    }

    /** Converts an instant to a SQL timestamp, keeping {@code null}. */
    private static Timestamp timestamp(Instant at) {
        return at == null ? null : Timestamp.from(at);
    }

    /** Converts a SQL timestamp to an instant, keeping {@code null}. */
    private static Instant instant(Timestamp at) {
        return at == null ? null : at.toInstant();
    }

    /** Bounds a free-text value to its column width. */
    private static String truncate(String value) {
        return value == null || value.length() <= 4000 ? value : value.substring(0, 4000);
    }
}
