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

import io.flowtree.job.StartVerdict;
import io.flowtree.jobs.JobCompletionEvent.Status;
import io.flowtree.jobs.StartClaim;
import org.almostrealism.io.ConsoleFeatures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * The controller's decisions about a job that has not finished: whether a worker may start it,
 * and whether it may be cancelled. Each decision is one conditional write to the job's
 * {@code job_timing} row, made while {@link JobStatsStore} holds its lock, so two decisions about
 * one job cannot both succeed — two workers cannot both start it, and a job cannot be both
 * started and withdrawn. Because they live in the database, the decisions hold across a
 * controller restart.
 *
 * <p>Extracted from {@link JobStatsStore}, which owns the connection lifecycle and recreates
 * this class whenever its connection changes, as {@link JobOutcomeRecords} is.</p>
 *
 * @author Michael Murray
 * @see StartClaim
 */
class JobStartDecisions implements ConsoleFeatures {

	/** The statuses of a job that has been accepted and has not ended. */
	static final Set<Status> IN_FLIGHT = Collections.unmodifiableSet(EnumSet.of(Status.SUBMITTED, Status.STARTED));

	/** The status of a job that has been accepted and has not started. */
	static final Set<Status> PENDING = Collections.unmodifiableSet(EnumSet.of(Status.SUBMITTED));

	/** The connection to the backing database, owned by {@link JobStatsStore}. */
	private final Connection connection;

	/**
	 * Creates the decisions, reading and writing through {@code connection}.
	 *
	 * @param connection the open connection to the job-timing database
	 */
	JobStartDecisions(Connection connection) {
		this.connection = connection;
	}

	/**
	 * Moves a job whose status is in {@code statuses} and that has no completion timestamp to
	 * {@code CANCELLED}, in one conditional update.
	 *
	 * @param jobId     the job identifier
	 * @param at        the instant recorded as the completion time
	 * @param reason    recorded as the job's error message
	 * @param statuses  the statuses from which the job may be cancelled, such as {@link #IN_FLIGHT}
	 *                  or {@link #PENDING}
	 * @return {@code true} when the job was moved
	 */
	boolean cancelIf(String jobId, Instant at, String reason, Set<Status> statuses) {
		if (jobId == null || at == null || statuses.isEmpty()) return false;
		String sql = "UPDATE job_timing SET status = 'CANCELLED', completed_at = ?, error_message = ? "
			+ "WHERE job_id = ? AND completed_at IS NULL AND status IN ("
			+ String.join(", ", Collections.nCopies(statuses.size(), "?")) + ")";
		try (PreparedStatement ps = connection.prepareStatement(sql)) {
			ps.setTimestamp(1, Timestamp.from(at));
			ps.setString(2, JobStatsStore.truncate(reason, 2000));
			ps.setString(3, jobId);
			int index = 4;
			for (Status status : statuses) ps.setString(index++, status.name());
			return ps.executeUpdate() > 0;
		} catch (SQLException e) {
			warn("Failed to cancel job: " + e.getMessage());
			return false;
		}
	}

	/**
	 * Grants the first worker's claim to start a job and refuses every other worker's; see
	 * {@link JobStatsStore#claimStart}.
	 *
	 * <p>The claim is idempotent for the worker it was granted to. When the controller grants a
	 * claim but the answer never reaches the worker (a read timeout, a dropped connection), the
	 * worker keeps the job and claims again; that repeated claim names the same worker as the
	 * job's recorded node, and is granted again without moving the recorded start. Refusing it
	 * would make the worker drop a job the controller already records as started there, leaving
	 * it {@code STARTED} with nothing running it. A claim naming any other worker, or no worker,
	 * is still refused once the job has started.</p>
	 *
	 * <p>A job with no row is recorded as started in the workstream the claim names. A claim for
	 * such a job that names no workstream is refused: the controller could not record whose job
	 * it starts, and a worker's own claim always names one ({@link StartClaim}).</p>
	 *
	 * @param jobId         the job identifier
	 * @param workstreamId  the job's workstream, recorded when the job has no row
	 * @param worker        the claiming worker, recorded as the job's node
	 * @param claimedAt     the start time recorded for the job
	 * @param triggerReason the trigger reason recorded when the job has no row
	 * @return the verdict
	 */
	StartVerdict claimStart(String jobId, String workstreamId, String worker, Instant claimedAt,
							String triggerReason) {
		String sql = "MERGE INTO job_timing USING (VALUES(CAST(? AS VARCHAR(255)), CAST(? AS VARCHAR(255)), "
			+ "CAST(? AS TIMESTAMP), CAST(? AS VARCHAR(255)), CAST(? AS VARCHAR(64)))) "
			+ "AS vals(jid, wid, sta, nd, tr) "
			+ "ON job_timing.job_id = vals.jid "
			+ "WHEN MATCHED AND job_timing.completed_at IS NULL AND (job_timing.status = 'SUBMITTED' "
			+ "OR (job_timing.status = 'STARTED' AND job_timing.node = vals.nd)) "
			+ "THEN UPDATE SET started_at = CASE WHEN job_timing.status = 'SUBMITTED' "
			+ "THEN vals.sta ELSE job_timing.started_at END, status = 'STARTED', node = vals.nd "
			+ "WHEN NOT MATCHED AND vals.wid IS NOT NULL THEN INSERT (job_id, workstream_id, status, "
			+ "started_at, trigger_reason, node) VALUES (vals.jid, vals.wid, 'STARTED', vals.sta, vals.tr, vals.nd)";
		try (PreparedStatement ps = connection.prepareStatement(sql)) {
			ps.setString(1, jobId);
			ps.setString(2, JobStatsStore.truncate(workstreamId, 255));
			ps.setTimestamp(3, Timestamp.from(claimedAt));
			ps.setString(4, JobStatsStore.truncate(worker, 255));
			ps.setString(5, triggerReason);
			return ps.executeUpdate() > 0 ? StartVerdict.GRANTED : StartVerdict.REFUSED;
		} catch (SQLException e) {
			warn("Failed to claim the start of job " + jobId + ": " + e.getMessage());
			return StartVerdict.RETRY;
		}
	}
}
