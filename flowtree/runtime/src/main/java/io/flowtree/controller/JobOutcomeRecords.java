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

import io.flowtree.jobs.BranchRefusal;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.jobs.ValidationRefusal;
import org.almostrealism.io.ConsoleFeatures;

import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * The structured outcome of a terminal job, beyond its status and error text:
 * the block report of a {@code BLOCKED} job, and, for a job that failed after
 * producing work, where that work was rescued and why change validation
 * refused it.
 *
 * <p>Writes refine the {@code job_timing} row that {@link JobStatsStore}
 * records first, and a rescue patch that arrived on the completion event is
 * kept in {@code job_rescue_patch} so the controller can serve it; the
 * job's {@code rescue_ref} then names the controller's copy, which needs no
 * access to the agent host. Reads restore those fields onto a reloaded event
 * and answer the two questions a branch's next actor asks: which rescues are
 * pending on it ({@link #rescues}), and which refusal still stands on it
 * ({@link #standingRefusal}).</p>
 *
 * <p>Extracted from {@link JobStatsStore}, which owns the connection lifecycle
 * and recreates this class whenever its connection changes, as
 * {@link JobBreakdownRecorder} is.</p>
 *
 * @author Michael Murray
 * @see JobStatsStore
 */
class JobOutcomeRecords implements ConsoleFeatures {

    /** How many of a workstream's rescued jobs {@link #rescues} reports at most. */
    static final int MAX_RESCUES = 20;

    /** The connection to the backing database, owned by {@link JobStatsStore}. */
    private final Connection connection;

    /**
     * Creates records that read and write through {@code connection}.
     *
     * @param connection the open connection to the job-timing database
     */
    JobOutcomeRecords(Connection connection) {
        this.connection = connection;
    }

    /**
     * Records the structured outcome a terminal event carries: its block
     * report, its rescue location and patch, and its validation refusal.
     * Does nothing for an event that carries none of them.
     *
     * @param event the terminal event, whose base row is already written
     */
    void record(JobCompletionEvent event) {
        if (event.getBlockedCategory() != null) {
            recordBlocked(event);
        }
        String rescueRef = event.getRescueRef();
        if (event.getRescuePatch() != null && storePatch(event.getJobId(), event.getRescuePatch())) {
            rescueRef = JobCompletionEvent.rescuePatchPath(event.getJobId());
        }
        ValidationRefusal refusal = event.getValidationRefusal();
        if (rescueRef == null && refusal == null) return;
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE job_timing SET rescue_ref = ?, validation_refusal = ? WHERE job_id = ?")) {
            ps.setString(1, JobStatsStore.truncate(rescueRef, 1000));
            ps.setString(2, refusal == null ? null : JobStatsStore.truncate(refusal.toJson(), 8000));
            ps.setString(3, event.getJobId());
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to record the rescue and refusal of " + event.getJobId() + ": " + e.getMessage());
        }
    }

    /**
     * Persists the structured block fields of a {@code BLOCKED} event so a
     * reloaded record can report its category and detail after the in-memory
     * event has aged out or the controller has restarted.
     *
     * @param event the blocked completion event
     */
    private void recordBlocked(JobCompletionEvent event) {
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE job_timing SET blocked_category = ?, blocked_detail = ?, "
                + "blocked_verified = ? WHERE job_id = ?")) {
            ps.setString(1, JobStatsStore.truncate(event.getBlockedCategory(), 32));
            ps.setString(2, JobStatsStore.truncate(event.getBlockedDetail(), 2000));
            ps.setBoolean(3, event.isBlockedVerified());
            ps.setString(4, event.getJobId());
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to record blocked fields: " + e.getMessage());
        }
    }

    /**
     * Keeps a job's rescue patch, replacing any earlier copy.
     *
     * @param jobId       the job identifier
     * @param base64Patch the patch, Base64-encoded as the event carried it
     * @return {@code true} when the patch was stored
     */
    private boolean storePatch(String jobId, String base64Patch) {
        try {
            Base64.getDecoder().decode(base64Patch);
        } catch (IllegalArgumentException e) {
            warn("Ignoring the rescue patch of " + jobId + ": it is not Base64");
            return false;
        }
        try (PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM job_rescue_patch WHERE job_id = ?");
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO job_rescue_patch (job_id, patch) VALUES (?, ?)")) {
            delete.setString(1, jobId);
            delete.executeUpdate();
            insert.setString(1, jobId);
            insert.setString(2, base64Patch);
            insert.executeUpdate();
            return true;
        } catch (SQLException e) {
            warn("Failed to store the rescue patch of " + jobId + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Returns the rescue patch kept for a job.
     *
     * @param jobId the job identifier
     * @return the patch bytes, or {@code null} when none is kept
     */
    byte[] rescuePatch(String jobId) {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT patch FROM job_rescue_patch WHERE job_id = ?")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Clob clob = rs.getClob("patch");
                String text = clob == null ? null : clob.getSubString(1, (int) clob.length());
                return text == null ? null : Base64.getDecoder().decode(text);
            }
        } catch (SQLException | IllegalArgumentException e) {
            warn("Failed to read the rescue patch of " + jobId + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Restores the rescue location and validation refusal of the current row
     * onto the event rebuilt from it.
     *
     * @param rs    a result set positioned on a {@code job_timing} row
     * @param event the event rebuilt from that row
     * @throws SQLException if the columns cannot be read
     */
    void restore(ResultSet rs, JobCompletionEvent event) throws SQLException {
        String rescueRef = rs.getString("rescue_ref");
        if (rescueRef != null) event.withRescue(rescueRef, null);
        event.withValidationRefusal(ValidationRefusal.fromJson(rs.getString("validation_refusal")));
    }

    /**
     * Returns the refusal that stands on a workstream's branch: the
     * validation refusal of the most recently completed job, unless a job
     * succeeded on the branch after it.
     *
     * @param workstreamId the workstream identifier
     * @return the standing refusal, or {@code null} when none stands
     */
    BranchRefusal standingRefusal(String workstreamId) {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT job_id, status, validation_refusal FROM job_timing WHERE workstream_id = ? "
                + "AND completed_at IS NOT NULL AND (status = 'SUCCESS' OR validation_refusal IS NOT NULL) "
                + "ORDER BY completed_at DESC LIMIT 1")) {
            ps.setString(1, workstreamId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || "SUCCESS".equals(rs.getString("status"))) return null;
                ValidationRefusal refusal = ValidationRefusal.fromJson(rs.getString("validation_refusal"));
                return refusal == null ? null : new BranchRefusal(rs.getString("job_id"), refusal);
            }
        } catch (SQLException e) {
            warn("Failed to read the standing refusal of " + workstreamId + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Returns the rescued jobs of a workstream, newest first, at most
     * {@link #MAX_RESCUES}.
     *
     * @param workstreamId the workstream identifier
     * @return the rescues; empty when none, or when they cannot be read
     */
    List<RescuedJob> rescues(String workstreamId) {
        List<RescuedJob> rescues = new ArrayList<>();
        Instant lastSuccess = lastSuccess(workstreamId);
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT job_id, completed_at, target_branch, rescue_ref, validation_refusal FROM job_timing "
                + "WHERE workstream_id = ? AND rescue_ref IS NOT NULL ORDER BY completed_at DESC LIMIT "
                + MAX_RESCUES)) {
            ps.setString(1, workstreamId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp completed = rs.getTimestamp("completed_at");
                    Instant failedAt = completed == null ? null : completed.toInstant();
                    rescues.add(new RescuedJob(rs.getString("job_id"), rs.getString("target_branch"),
                            rs.getString("rescue_ref"), failedAt,
                            ValidationRefusal.fromJson(rs.getString("validation_refusal")),
                            lastSuccess != null && failedAt != null && lastSuccess.isAfter(failedAt)));
                }
            }
        } catch (SQLException e) {
            warn("Failed to read the rescues of " + workstreamId + ": " + e.getMessage());
        }
        return rescues;
    }

    /**
     * Returns when a job on the workstream last completed successfully.
     *
     * @param workstreamId the workstream identifier
     * @return the completion time, or {@code null} when no job has succeeded
     */
    private Instant lastSuccess(String workstreamId) {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT MAX(completed_at) FROM job_timing WHERE workstream_id = ? AND status = 'SUCCESS'")) {
            ps.setString(1, workstreamId);
            try (ResultSet rs = ps.executeQuery()) {
                Timestamp last = rs.next() ? rs.getTimestamp(1) : null;
                return last == null ? null : last.toInstant();
            }
        } catch (SQLException e) {
            return null;
        }
    }
}
