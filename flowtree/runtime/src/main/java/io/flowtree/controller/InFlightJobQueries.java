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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/**
 * The {@code job_timing} queries that list the jobs still in flight: those
 * running on a worker ({@link ActiveJob}) and those accepted but not yet
 * started ({@link PendingJob}).
 *
 * <p>Owned by {@link JobStatsStore}, which builds it over its open connection
 * for each query and refuses, rather than answering empty, when the
 * connection is not open. A query that fails here throws: what is in flight
 * decides whether another job may start and whether a workstream may be
 * archived, so a failure must never be confused with an empty answer.</p>
 */
final class InFlightJobQueries {

    /** The store's connection, used for every query. */
    private final Connection connection;

    /**
     * Creates the queries over the store's open connection.
     *
     * @param connection the connection to read through
     */
    InFlightJobQueries(Connection connection) {
        this.connection = connection;
    }

    /**
     * Returns every job still recorded as running, newest first: status
     * {@code STARTED} and no completion timestamp. Both conditions are checked
     * rather than just the status so a row left inconsistent by a crash
     * mid-write is still reported.
     *
     * @param workstreamId restrict to one workstream, or {@code null} for all
     * @return the active jobs, empty when none is running
     * @throws SQLException when the query fails
     */
    List<ActiveJob> active(String workstreamId) throws SQLException {
        String sql = "SELECT job_id, workstream_id, started_at, heartbeat_at, description, node "
            + "FROM job_timing WHERE status = 'STARTED' AND completed_at IS NULL"
            + (workstreamId == null ? "" : " AND workstream_id = ?")
            + " ORDER BY started_at DESC";

        List<ActiveJob> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            if (workstreamId != null) ps.setString(1, workstreamId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(activeJob(rs));
                }
            }
        }
        return result;
    }

    /**
     * Returns every job accepted but not yet started on any worker, newest
     * submission first: status {@code SUBMITTED} and no completion timestamp.
     *
     * @param workstreamId restrict to one workstream, or {@code null} for all
     * @return the pending jobs, empty when none is waiting
     * @throws SQLException when the query fails
     */
    List<PendingJob> pending(String workstreamId) throws SQLException {
        String sql = "SELECT job_id, workstream_id, submitted_at, submitted_by, "
            + "required_labels, description "
            + "FROM job_timing WHERE status = 'SUBMITTED' AND completed_at IS NULL"
            + (workstreamId == null ? "" : " AND workstream_id = ?")
            + " ORDER BY submitted_at DESC";

        List<PendingJob> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            if (workstreamId != null) ps.setString(1, workstreamId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(pendingJob(rs));
                }
            }
        }
        return result;
    }

    /**
     * Constructs an {@link ActiveJob} from the current row of a {@code job_timing} result set.
     *
     * @param rs the result set, positioned on a row
     * @return the active job
     * @throws SQLException when a column cannot be read
     */
    static ActiveJob activeJob(ResultSet rs) throws SQLException {
        Timestamp started = rs.getTimestamp("started_at");
        Timestamp beat = rs.getTimestamp("heartbeat_at");
        return new ActiveJob(
                rs.getString("job_id"),
                rs.getString("workstream_id"),
                started == null ? null : started.toInstant(),
                beat == null ? null : beat.toInstant(),
                rs.getString("description"),
                rs.getString("node"));
    }

    /**
     * Constructs a {@link PendingJob} from the current row of a {@code job_timing} result set.
     *
     * @param rs the result set, positioned on a row
     * @return the pending job
     * @throws SQLException when a column cannot be read
     */
    static PendingJob pendingJob(ResultSet rs) throws SQLException {
        Timestamp submitted = rs.getTimestamp("submitted_at");
        return new PendingJob(
                rs.getString("job_id"),
                rs.getString("workstream_id"),
                submitted == null ? null : submitted.toInstant(),
                rs.getString("submitted_by"),
                rs.getString("required_labels"),
                rs.getString("description"));
    }
}
