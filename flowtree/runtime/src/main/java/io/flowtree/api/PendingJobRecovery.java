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

import io.flowtree.controller.ControllerDatabase;
import io.flowtree.job.JobFactory;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Durable record of the serialized {@link JobFactory} for every job the
 * controller has accepted but which has not yet reached a terminal state, so a
 * job the controller took responsibility for survives a restart.
 *
 * <p>The controller's dispatch queue ({@link DelayedJobQueue}) holds pending
 * dispatch futures only in memory, and the persisted {@code job_timing} row in
 * {@code JobStatsStore} records a job's <em>metadata</em> but not the full
 * factory (repo, branch, prompt, phase config) needed to re-dispatch it. This
 * store closes that gap: {@code JobStatsStore.recordJobSubmitted}, which every
 * path that dispatches a job calls, persists the factory's encoded blob here
 * with the job's row, keyed by job id; on startup the endpoint re-dispatches
 * the blob for every job the stats store still reports as {@code SUBMITTED}; and
 * at the terminal choke point the blob is cleared. Together with the item that
 * promotes a running job to {@code STARTED} on its first liveness signal, this
 * makes re-dispatch idempotent: a job that actually started is no longer
 * {@code SUBMITTED} and {@link #recover} never re-runs it.</p>
 *
 * <p>Beside the factory the store keeps the submission request that produced
 * it, when the job came through the submit endpoint, so the controller can
 * submit the same work again on the job's behalf: a job that reports itself
 * blocked for want of a resource another kind of Node has is re-run from its
 * {@link #submission(String) submission} (see {@link BlockedJobRerun}). The
 * request is the right thing to replay rather than the factory, because
 * replaying it passes every submit-time check again and mints a new job.</p>
 *
 * <p>Backed by its own HSQLDB file database under the controller's persistent
 * data directory (the same volume that survives container rebuilds as
 * {@code JobStatsStore}'s database), rather than a column on {@code job_timing},
 * so no change to that already-large store is needed and the blob — which can
 * be tens of kilobytes — lives apart from the timing/statistics rows.</p>
 *
 * @author Michael Murray
 * @see FlowTreeApiEndpoint
 * @see JobFactory#decode(String)
 */
public class PendingJobRecovery extends ControllerDatabase {

    /** Name of the recovery database file within the controller's data directory. */
    public static final String DATABASE_NAME = "job-recovery";

    /** DDL creating the recovery table if absent. */
    private static final String CREATE_TABLE = ""
        + "CREATE TABLE IF NOT EXISTS recoverable_job ("
        + "    job_id       VARCHAR(255) PRIMARY KEY,"
        + "    factory_blob LONGVARCHAR  NOT NULL,"
        + "    submit_body  LONGVARCHAR"
        + ")";

    /** Adds the submission column to a database created before it existed. */
    private static final String ADD_SUBMIT_BODY =
        "ALTER TABLE recoverable_job ADD COLUMN IF NOT EXISTS submit_body LONGVARCHAR";

    /**
     * Job ids this instance has already dispatched: those {@link #persist
     * persisted} through it (accepted and dispatched by the running controller,
     * not a previous process — the endpoint begins accepting submissions before
     * startup recovery runs) and those {@link #recover} has already handed out.
     * {@link #recover} never dispatches one of these again.
     */
    private final Set<String> dispatchedThisProcess = new HashSet<>();

    /**
     * Creates a recovery store backed by an HSQLDB file database.
     *
     * @param dbPath path to the HSQLDB database file (without extension),
     *               e.g. {@code ~/.flowtree/job-recovery}
     */
    public PendingJobRecovery(String dbPath) {
        super(dbPath);
    }

    /**
     * Creates the recovery table if it does not yet exist. A failure to open
     * the database leaves the store disabled (every method becomes a no-op)
     * rather than failing controller startup.
     */
    @Override
    protected void prepare() throws SQLException {
        try (Statement stmt = connection().createStatement()) {
            stmt.execute(CREATE_TABLE);
        }
        addColumns(ADD_SUBMIT_BODY);
    }

    /**
     * Persists the encoded factory for a submitted job, replacing any existing
     * blob for the same job id so a re-submission is idempotent. No submission
     * request is kept, so the job cannot be {@link #submission(String) submitted
     * again} on its behalf.
     *
     * @param jobId          the job identifier (the factory task id)
     * @param encodedFactory the factory's {@link JobFactory#encode() encoded}
     *                       wire form; ignored when {@code null} or empty
     */
    public void persist(String jobId, String encodedFactory) {
        persist(jobId, encodedFactory, null);
    }

    /**
     * Persists the encoded factory for a submitted job together with the
     * submission request that produced it, replacing anything stored for the
     * same job id so a re-submission is idempotent.
     *
     * @param jobId          the job identifier (the factory task id)
     * @param encodedFactory the factory's {@link JobFactory#encode() encoded}
     *                       wire form; nothing is stored when {@code null} or empty
     * @param submission     the JSON body the job was submitted with, or
     *                       {@code null} when it did not come from a request
     */
    public synchronized void persist(String jobId, String encodedFactory, String submission) {
        if (!isOpen() || jobId == null || jobId.isEmpty()) return;
        if (encodedFactory == null || encodedFactory.isEmpty()) return;

        String sql = "MERGE INTO recoverable_job USING (VALUES(?, ?, ?)) "
            + "AS vals(jid, blob, body) ON recoverable_job.job_id = vals.jid "
            + "WHEN MATCHED THEN UPDATE SET factory_blob = vals.blob, submit_body = vals.body "
            + "WHEN NOT MATCHED THEN INSERT (job_id, factory_blob, submit_body) "
            + "VALUES (vals.jid, vals.blob, vals.body)";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, jobId);
            ps.setString(2, encodedFactory);
            ps.setString(3, submission);
            ps.executeUpdate();
            dispatchedThisProcess.add(jobId);
        } catch (SQLException e) {
            warn("Failed to persist recoverable factory for job " + jobId + ": " + e.getMessage());
        }
    }

    /**
     * Returns the submission request a job that has not yet ended was accepted
     * with, so the controller can submit the same work again on its behalf.
     *
     * @param jobId the job identifier
     * @return the JSON body the job was submitted with, or {@code null} when the
     *         job has ended, is unknown, did not come from a submit request, or
     *         the store is unavailable
     */
    public synchronized String submission(String jobId) {
        if (!isOpen() || jobId == null || jobId.isEmpty()) return null;
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT submit_body FROM recoverable_job WHERE job_id = ?")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("submit_body") : null;
            }
        } catch (SQLException e) {
            warn("Failed to read the submission of job " + jobId + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Returns the ids of every job not yet ended whose persisted factory
     * {@link JobFactory#isSelfNotify() asks} for its own workstream to be woken
     * when it completes, whether it is still waiting to be dispatched or
     * already running. The setting is read from the factory itself, which the
     * controller persisted when it accepted the job, so it can be trusted where
     * a flag on a posted completion event cannot. A blob that fails to decode
     * is skipped.
     *
     * @return the job ids; empty when there are none or the store is unavailable
     */
    public synchronized Set<String> selfNotifyJobIds() {
        Set<String> ids = new HashSet<>();
        if (!isOpen()) return ids;
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT job_id, factory_blob FROM recoverable_job");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                JobFactory factory = JobFactory.decode(rs.getString("factory_blob"));
                if (factory != null && factory.isSelfNotify()) ids.add(rs.getString("job_id"));
            }
        } catch (SQLException e) {
            warn("Failed to read self-notify jobs: " + e.getMessage());
        }
        return ids;
    }

    /**
     * Removes the persisted factory for a job, called when it reaches a terminal
     * state so the store holds only jobs that could still need re-dispatch. A
     * no-op when no blob exists for the job.
     *
     * @param jobId the job identifier
     */
    public synchronized void clear(String jobId) {
        if (!isOpen() || jobId == null || jobId.isEmpty()) return;
        try (PreparedStatement ps = connection().prepareStatement(
                "DELETE FROM recoverable_job WHERE job_id = ?")) {
            ps.setString(1, jobId);
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to clear recoverable factory for job " + jobId + ": " + e.getMessage());
        }
    }

    /**
     * Re-dispatches the persisted factory for every job in {@code stillPending},
     * decoding each blob through {@link JobFactory#decode(String)} and handing
     * the reconstructed factory to {@code dispatch}.
     *
     * <p>Only jobs the caller still considers pending are re-dispatched: the
     * caller passes the set of job ids the stats store reports as
     * {@code SUBMITTED}, so a job that already started (and is therefore
     * {@code STARTED}, not {@code SUBMITTED}) or completed is never re-run even
     * though its blob may linger until {@link #clear} removes it. A job
     * {@link #persist persisted} through this instance is skipped too: it was
     * accepted and dispatched by the running controller (a submission that
     * landed between the endpoint starting and this sweep), so re-dispatching
     * it would run it twice. For the same reason a job an earlier call already
     * recovered is not recovered again. A blob that fails to decode is skipped
     * and logged rather than aborting the sweep.</p>
     *
     * @param stillPending the job ids the stats store still reports as
     *                     {@code SUBMITTED}; a blob whose id is absent is skipped
     * @param dispatch     receives each reconstructed factory for re-dispatch
     * @return the number of factories handed to {@code dispatch}
     */
    public synchronized int recover(Collection<String> stillPending,
                                    Consumer<JobFactory> dispatch) {
        if (!isOpen() || stillPending == null || stillPending.isEmpty()) return 0;

        int recovered = 0;
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT job_id, factory_blob FROM recoverable_job");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String jobId = rs.getString("job_id");
                if (!stillPending.contains(jobId)) continue;
                if (dispatchedThisProcess.contains(jobId)) continue;
                JobFactory factory = JobFactory.decode(rs.getString("factory_blob"));
                if (factory == null) {
                    warn("Could not decode persisted factory for job " + jobId + "; skipping");
                    continue;
                }
                dispatch.accept(factory);
                dispatchedThisProcess.add(jobId);
                recovered++;
            }
        } catch (SQLException e) {
            warn("Failed to read recoverable jobs: " + e.getMessage());
        }
        return recovered;
    }
}
