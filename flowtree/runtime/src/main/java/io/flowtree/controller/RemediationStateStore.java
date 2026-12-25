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

import io.flowtree.github.ReviewActivity;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * HSQLDB-backed storage for the one per-PR {@link RemediationState} record,
 * beside the other controller databases in the data directory so it survives
 * container rebuilds.
 *
 * <p>It keeps a single row per pull request in the {@code pr_remediation} table.
 * The {@code workstreamId} its methods take is that pull request's
 * {@link RemediationTarget#key()}, which is the workstream's id unless the pull
 * request is a companion's. The submit path reads the row with
 * {@link #evaluateSubmission} to decide whether a remediation pass should be
 * dispatched: it counts every dispatched pass, resets the count when the
 * triggering commit is one no remediation pass produced, and stops dispatching
 * (pinging a person once) when the per-PR cap is reached. A remediation pass's
 * terminal event records the commit it produced via {@link #completeJob}, so
 * the next pass that commit triggers is recognised as the loop's own rather
 * than a person's.</p>
 *
 * <p>Only jobs registered as automated remediation passes ({@link #registerJob})
 * have their produced commit recorded; any other FlowTree job's commit is left
 * unrecorded, so a pass triggered by it is treated as triggered by a foreign
 * commit and resets the count.</p>
 *
 * <p>The {@code consecutive_no_progress} column name is retained from the
 * previous "consecutive no-progress passes" design to avoid a schema migration
 * on the deployed database; it now stores the dispatched-pass count.</p>
 *
 * @author Michael Murray
 * @see RemediationState
 * @see JobStatsStore
 */
public class RemediationStateStore extends ControllerDatabase {

    /** DDL creating the per-PR remediation table if it does not yet exist. */
    private static final String CREATE_TABLE =
        "CREATE TABLE IF NOT EXISTS pr_remediation ("
        + "workstream_id VARCHAR(255) PRIMARY KEY, "
        + "repo_url VARCHAR(1000), "
        + "branch VARCHAR(255), "
        + "consecutive_no_progress INTEGER DEFAULT 0 NOT NULL, "
        + "last_produced_commit VARCHAR(64), "
        + "notified BOOLEAN DEFAULT FALSE NOT NULL, "
        + "updated_at TIMESTAMP, "
        + "last_dispatched_commit VARCHAR(64), "
        + "last_review_state VARCHAR(16000), "
        + "last_pass_settled BOOLEAN DEFAULT FALSE NOT NULL, "
        + "last_dispatch_id VARCHAR(64))";

    /** Columns added after the table was first deployed, for databases created without them. */
    private static final String[] ADDED_COLUMNS = {
        "ALTER TABLE pr_remediation ADD COLUMN last_dispatched_commit VARCHAR(64)",
        "ALTER TABLE pr_remediation ADD COLUMN last_review_state VARCHAR(16000)",
        "ALTER TABLE pr_remediation_job ADD COLUMN trigger_commit VARCHAR(64)",
        "ALTER TABLE pr_remediation ADD COLUMN last_pass_settled BOOLEAN DEFAULT FALSE NOT NULL",
        "ALTER TABLE pr_remediation ADD COLUMN last_dispatch_id VARCHAR(64)",
        "ALTER TABLE pr_remediation_job ADD COLUMN dispatch_id VARCHAR(64)",
        "ALTER TABLE pr_remediation_job ADD COLUMN pass_label VARCHAR(" + RemediationPass.LABEL_LIMIT + ")"
    };

    /**
     * DDL creating the table of in-flight remediation jobs: the automated
     * submissions whose terminal event records a produced commit. Persisted so a
     * job that completes after a controller restart is still recognised.
     */
    private static final String CREATE_JOBS_TABLE =
        "CREATE TABLE IF NOT EXISTS pr_remediation_job ("
        + "job_id VARCHAR(255) PRIMARY KEY, "
        + "workstream_id VARCHAR(255) NOT NULL, "
        + "trigger_commit VARCHAR(64), "
        + "dispatch_id VARCHAR(64), "
        + "pass_label VARCHAR(" + RemediationPass.LABEL_LIMIT + "))";

    /**
     * DDL creating the table of owner-action holds: one row per pull request,
     * kind of pass and gate whose last pass ended with a verdict only the
     * repository owner can clear; see {@link OwnerActionHold}.
     */
    private static final String CREATE_HOLDS_TABLE =
        "CREATE TABLE IF NOT EXISTS pr_owner_action_hold ("
        + "workstream_id VARCHAR(255) NOT NULL, "
        + "pass_kind VARCHAR(" + RemediationPass.LABEL_LIMIT + ") NOT NULL, "
        + "gate VARCHAR(255) NOT NULL, "
        + "paths VARCHAR(16000) NOT NULL, "
        + "verdict_commit VARCHAR(64), "
        + "created_at TIMESTAMP, "
        + "PRIMARY KEY (workstream_id, pass_kind, gate))";

    /**
     * Creates a remediation store backed by an HSQLDB file database.
     *
     * @param dbPath path to the database file without extension, e.g.
     *               {@code ~/.flowtree/remediation}
     */
    public RemediationStateStore(String dbPath) {
        super(dbPath);
    }

    @Override
    protected void prepare() throws SQLException {
        try (Statement stmt = connection().createStatement()) {
            stmt.execute(CREATE_TABLE);
            stmt.execute(CREATE_JOBS_TABLE);
            stmt.execute(CREATE_HOLDS_TABLE);
        }
        addColumns(ADDED_COLUMNS);
    }

    /**
     * Registers a dispatched automated remediation job, so its terminal event's
     * produced commit is recorded by {@link #completeJob}. Jobs that were never
     * registered — a person's work, shell jobs, anything not submitted as a
     * remediation pass — never have a commit recorded as the loop's own.
     *
     * @param jobId        the dispatched job's id
     * @param workstreamId the workstream (branch / PR) the job remediates
     */
    public synchronized void registerJob(String jobId, String workstreamId) {
        registerJob(new RemediationPass(jobId, workstreamId, null));
    }

    /**
     * Registers a dispatched automated remediation pass together with the commit
     * that triggered it (the pull request head the pass was sent for), so the
     * job's terminal outcome can be reported on that commit, and with the
     * dispatch identity {@link #evaluateSubmission} admitted it under, so its end
     * can settle the loop only when it is still the last dispatch
     * ({@link RemediationState#afterPassSettled}). The same pass is returned by
     * {@link #registeredPass} until {@link #completeJob} forgets it.
     *
     * @param pass the dispatched pass; its trigger commit and dispatch identity
     *             may be {@code null} when the submitter named none
     */
    public synchronized void registerJob(RemediationPass pass) {
        // TODO(review): a registered job that never emits a terminal event leaves its row here forever; consider pruning by age.
        String jobId = pass.jobId();
        String workstreamId = pass.workstreamId();
        if (!isOpen() || jobId == null || jobId.isEmpty()
                || workstreamId == null || workstreamId.isEmpty()) {
            return;
        }
        String sql = "MERGE INTO pr_remediation_job USING (VALUES(?, ?, ?, ?, ?)) AS vals(jid, wid, tc, di, pl) "
            + "ON pr_remediation_job.job_id = vals.jid "
            + "WHEN MATCHED THEN UPDATE SET workstream_id = vals.wid, trigger_commit = vals.tc, "
            + "dispatch_id = vals.di, pass_label = vals.pl "
            + "WHEN NOT MATCHED THEN INSERT (job_id, workstream_id, trigger_commit, dispatch_id, pass_label) "
            + "VALUES (vals.jid, vals.wid, vals.tc, vals.di, vals.pl)";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, jobId);
            ps.setString(2, workstreamId);
            ps.setString(3, pass.triggerCommit());
            ps.setString(4, pass.dispatchId());
            ps.setString(5, pass.passLabel());
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to register remediation job " + jobId + ": " + e.getMessage());
        }
    }

    /**
     * Records a job's terminal event against the per-PR record.
     *
     * <p>A job registered with {@link #registerJob} is a remediation pass: when it
     * produced a commit, that commit is recorded as the workstream's last-produced
     * commit via {@link RemediationState#withProducedCommit} and the job is then
     * forgotten. The dispatched-pass count is not touched here — a pass is counted
     * when it is dispatched ({@link #evaluateSubmission}), not when it completes. A
     * job that was never registered (a person's work) records nothing: a pass
     * triggered by its commit is reset at submit time instead.</p>
     *
     * <p>Fails closed on a persistence failure. The job is forgotten only after the
     * produced commit is durably written; if the read or the write fails, the
     * registration is kept and the method returns {@code null} rather than
     * forgetting the job and reporting success. A forgotten commit that was never
     * recorded would make {@link #evaluateSubmission} treat the pass's own
     * next-triggering commit as foreign, reset the cap, and dispatch past it;
     * keeping the registration lets a later terminal event re-record it instead.</p>
     *
     * @param jobId          the completed job's id
     * @param workstreamId   the workstream the event belongs to; unused for an
     *                       unregistered job, kept for symmetry; may be {@code null}
     * @param branch         the branch, for the record; may be {@code null}
     * @param producedCommit the commit SHA the job produced, or {@code null}
     * @param countsAsPass   {@code false} for a terminal event that is not a
     *                       completed pass (a cancelled run), which records nothing
     * @return the updated record, or {@code null} when nothing was recorded
     */
    public synchronized RemediationState completeJob(String jobId, String workstreamId, String branch,
                                                     String producedCommit, boolean countsAsPass) {
        return completeJob(jobId, workstreamId, branch, producedCommit, countsAsPass, false);
    }

    /**
     * Records a job's terminal event against the per-PR record, as
     * {@link #completeJob(String, String, String, String, boolean)} does, and
     * also whether the pass settled the loop: it succeeded without a reviewable
     * change. A settled pass admitted by the last dispatch marks the record
     * ({@link RemediationState#afterPassSettled}), so a later repeat of it is
     * known to repeat a clean review rather than one still running or failed.
     *
     * @param jobId          the completed job's id
     * @param workstreamId   the workstream the event belongs to; unused for an
     *                       unregistered job, kept for symmetry; may be {@code null}
     * @param branch         the branch, for the record; may be {@code null}
     * @param producedCommit the commit SHA the job produced, or {@code null}
     * @param countsAsPass   {@code false} for a terminal event that is not a
     *                       completed pass (a cancelled run), which records nothing
     * @param settled        whether the pass ended without a reviewable change
     * @return the updated record, or {@code null} when nothing was recorded
     */
    public synchronized RemediationState completeJob(String jobId, String workstreamId, String branch,
                                                     String producedCommit, boolean countsAsPass,
                                                     boolean settled) {
        if (!isOpen() || jobId == null || jobId.isEmpty()) return null;
        RemediationPass pass = registeredPass(jobId);
        if (pass == null) return null;
        String registeredWorkstream = pass.workstreamId();
        boolean recordsCommit = countsAsPass && producedCommit != null && !producedCommit.isEmpty();
        boolean recordsSettled = countsAsPass && settled;
        if (!recordsCommit && !recordsSettled) {
            // Nothing to record; the registration is finished with.
            forgetJob(jobId);
            return null;
        }
        RemediationState current;
        try {
            current = read(registeredWorkstream);
        } catch (SQLException e) {
            warn("Failed to read remediation state for " + registeredWorkstream
                + "; keeping the job registered so the produced commit is not lost: "
                + e.getMessage());
            return null;
        }
        if (current == null) current = RemediationState.empty(registeredWorkstream);
        RemediationState next = recordsCommit ? current.withProducedCommit(producedCommit) : current;
        if (recordsSettled) next = next.afterPassSettled(pass);
        if (!write(next, null, branch)) {
            // Fail closed: keep the registration so the unrecorded commit is not lost.
            return null;
        }
        forgetJob(jobId);
        return next;
    }

    /**
     * Returns the registered remediation pass a job was dispatched as, without
     * removing its registration, or {@code null} when the job was never
     * registered (a person's work, a shell job) or the store cannot be read.
     * Read before {@link #completeJob}, which forgets the registration.
     *
     * @param jobId the job's id
     * @return the registered pass, or {@code null}
     */
    public synchronized RemediationPass registeredPass(String jobId) {
        if (!isOpen() || jobId == null || jobId.isEmpty()) return null;
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT workstream_id, trigger_commit, dispatch_id, pass_label FROM pr_remediation_job "
                    + "WHERE job_id = ?")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new RemediationPass(jobId, rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getString(4));
                }
            }
        } catch (SQLException e) {
            warn("Failed to read remediation job " + jobId + ": " + e.getMessage());
        }
        return null;
    }

    /**
     * Removes a job from the registered remediation jobs.
     *
     * @param jobId the job's id
     */
    private void forgetJob(String jobId) {
        try (PreparedStatement ps = connection().prepareStatement(
                "DELETE FROM pr_remediation_job WHERE job_id = ?")) {
            ps.setString(1, jobId);
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to forget remediation job " + jobId + ": " + e.getMessage());
        }
    }

    /**
     * Returns the current record for a workstream, or the empty record when the
     * store is closed, has no row for it yet, or could not be read. This lenient
     * reading suits only a caller whose outcome does not depend on the stored
     * count; the submit gate reads strictly ({@link #evaluateSubmission}) so a
     * read error fails closed rather than refunding a spent cap.
     *
     * @param workstreamId the workstream (branch / PR) key
     * @return the record; never {@code null}
     */
    public synchronized RemediationState get(String workstreamId) {
        if (!isOpen() || workstreamId == null || workstreamId.isEmpty()) {
            return RemediationState.empty(workstreamId);
        }
        try {
            RemediationState state = read(workstreamId);
            return state != null ? state : RemediationState.empty(workstreamId);
        } catch (SQLException e) {
            warn("Failed to read remediation state for " + workstreamId + ": " + e.getMessage());
            return RemediationState.empty(workstreamId);
        }
    }

    /**
     * Reads the stored record for a workstream, propagating a read failure so a
     * caller that must fail closed can tell a missing row from an unreadable
     * store.
     *
     * @param workstreamId the workstream (branch / PR) key
     * @return the record, or {@code null} when the table has no row for it
     * @throws SQLException when the read itself fails (a transient DB error)
     */
    private RemediationState read(String workstreamId) throws SQLException {
        String sql = "SELECT consecutive_no_progress, last_produced_commit, notified, "
            + "last_dispatched_commit, last_review_state, last_dispatch_id, last_pass_settled "
            + "FROM pr_remediation WHERE workstream_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, workstreamId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new RemediationState(workstreamId, rs.getInt(1),
                            rs.getString(2), rs.getBoolean(3), rs.getString(4),
                            ReviewActivity.decode(rs.getString(5)), rs.getString(6), rs.getBoolean(7));
                }
            }
        }
        return null;
    }

    /**
     * Records an owner-action hold, replacing an earlier hold for the same pull
     * request, kind of pass and gate with the new verdict.
     *
     * @param hold the hold to record
     * @return {@link HoldRecord#NEW} when no hold for that pull request, pass kind
     *         and gate stood before, so the verdict is new and the owner is to be
     *         alerted; {@link HoldRecord#REPEATED} when it repeats a standing hold;
     *         {@link HoldRecord#FAILED} when the store is closed, the hold is
     *         {@code null}, or the write failed, so nothing is held
     */
    public synchronized HoldRecord recordHold(OwnerActionHold hold) {
        if (!isOpen() || hold == null) return HoldRecord.FAILED;
        boolean existed = holds(hold.workstreamId()).stream()
                .anyMatch(h -> h.passKind().equals(hold.passKind()) && h.gate().equals(hold.gate()));
        String sql = "MERGE INTO pr_owner_action_hold USING (VALUES(?, ?, ?, ?, ?, ?)) "
            + "AS vals(wid, pk, gt, ps, vc, ca) "
            + "ON pr_owner_action_hold.workstream_id = vals.wid AND pr_owner_action_hold.pass_kind = vals.pk "
            + "AND pr_owner_action_hold.gate = vals.gt "
            + "WHEN MATCHED THEN UPDATE SET paths = vals.ps, verdict_commit = vals.vc "
            + "WHEN NOT MATCHED THEN INSERT (workstream_id, pass_kind, gate, paths, verdict_commit, created_at) "
            + "VALUES (vals.wid, vals.pk, vals.gt, vals.ps, vals.vc, vals.ca)";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, hold.workstreamId());
            ps.setString(2, hold.passKind());
            ps.setString(3, hold.gate());
            ps.setString(4, String.join("\n", hold.paths()));
            ps.setString(5, hold.verdictCommit());
            ps.setTimestamp(6, Timestamp.from(Instant.now()));
            ps.executeUpdate();
            return existed ? HoldRecord.REPEATED : HoldRecord.NEW;
        } catch (SQLException e) {
            warn("Failed to record the owner-action hold on " + hold.workstreamId() + ": " + e.getMessage());
            return HoldRecord.FAILED;
        }
    }

    /**
     * The outcome of {@link #recordHold}: whether the owner-action verdict is
     * new, repeats a standing hold, or could not be recorded at all.
     */
    public enum HoldRecord {
        /** No hold for that pull request, pass kind and gate stood before; it is held now. */
        NEW,
        /** A hold for that pull request, pass kind and gate already stood; it was refreshed. */
        REPEATED,
        /** Nothing was written, so no hold stands for this verdict. */
        FAILED
    }

    /**
     * Returns the owner-action holds standing on a workstream's pull request.
     * A store that cannot be read reports none, so remediation is dispatched.
     *
     * @param workstreamId the workstream (branch / PR) key
     * @return the standing holds; empty when there are none
     */
    public synchronized List<OwnerActionHold> holds(String workstreamId) {
        List<OwnerActionHold> holds = new ArrayList<>();
        if (!isOpen() || workstreamId == null || workstreamId.isEmpty()) return holds;
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT pass_kind, gate, paths, verdict_commit FROM pr_owner_action_hold "
                    + "WHERE workstream_id = ? ORDER BY created_at")) {
            ps.setString(1, workstreamId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    holds.add(new OwnerActionHold(workstreamId, rs.getString(1), rs.getString(2),
                            Arrays.asList(rs.getString(3).split("\n")), rs.getString(4)));
                }
            }
        } catch (SQLException e) {
            warn("Failed to read the owner-action holds of " + workstreamId + ": " + e.getMessage());
        }
        return holds;
    }

    /**
     * Releases one owner-action hold.
     *
     * @param hold the hold to release
     */
    public synchronized void releaseHold(OwnerActionHold hold) {
        if (!isOpen() || hold == null) return;
        try (PreparedStatement ps = connection().prepareStatement(
                "DELETE FROM pr_owner_action_hold WHERE workstream_id = ? AND pass_kind = ? AND gate = ?")) {
            ps.setString(1, hold.workstreamId());
            ps.setString(2, hold.passKind());
            ps.setString(3, hold.gate());
            ps.executeUpdate();
        } catch (SQLException e) {
            warn("Failed to release the owner-action hold on " + hold.workstreamId() + ": " + e.getMessage());
        }
    }

    /**
     * The outcome of {@link #evaluateSubmission}: whether an automated
     * remediation submission should be dispatched, and if not, why it is skipped.
     */
    public enum Decision {
        /** Dispatch the submission; nothing bars it. */
        DISPATCH,
        /** Skip: the cap is reached and this call claimed the one-time ping. */
        BUDGET_SPENT_NOTIFY,
        /** Skip: the cap is reached and the ping was already claimed. */
        BUDGET_SPENT_SILENT,
        /** Skip: the last dispatched pass was of the same kind on the same commit,
         *  and no review thread has opened since, but it has not settled — it is
         *  still running, or it failed or committed. Not counted. */
        ALREADY_REVIEWED,
        /** Skip: as {@link #ALREADY_REVIEWED}, and that pass ended without a
         *  reviewable change, so the loop has settled on this commit. Not counted. */
        ALREADY_SETTLED,
        /** Skip: as {@link #ALREADY_SETTLED}, but a review thread on the pull
         *  request or a companion pull request is still waiting for an answer, so
         *  the pass that ended without a change did not address it and the loop
         *  must not settle. A person has to look. Not counted. */
        UNANSWERED_THREADS,
        /** Skip: the record could not be read or the counted pass could not be
         *  persisted, so dispatch fails closed. */
        UNAVAILABLE
    }

    /**
     * Decides, atomically, whether an automated remediation submission should be
     * dispatched, counting the pass or claiming the one-time cap-reached ping in
     * the same locked step. Reading the record, resetting the count for a foreign
     * commit, testing the cap, counting the pass and claiming the notification
     * all happen under the store's lock, so concurrent submissions cannot
     * interleave to over-count, lose a reset, or ping twice.
     *
     * <p>A commit no remediation pass produced (the triggering commit is not the
     * last one a pass produced) resets the count first: a person's push or a
     * manually submitted job starts the per-PR cap over. Otherwise, when the cap
     * is not yet reached, the pass is counted and dispatched; when it is, the
     * submission is skipped and a person pinged once.</p>
     *
     * <p>Fails closed: when the record cannot be read, or the counted pass cannot
     * be persisted (a transient DB error), the decision is
     * {@link Decision#UNAVAILABLE}, so the caller refuses the automated submission
     * rather than dispatching an uncounted pass a later submission would not see.
     * A disabled (closed) store leaves the gate inactive, exactly as a caller with
     * no store does, so it dispatches.</p>
     *
     * <p>No review activity is supplied, so the submission is never skipped as a
     * repeat of the last pass, and no dispatch identity, so the pass it admits
     * never settles the loop.</p>
     *
     * @param workstreamId  the workstream (branch / PR) key
     * @param budget        the per-PR cap; non-positive disables it
     * @param triggerCommit the commit that triggered the submission, or {@code null}
     * @return the submit-time decision; never {@code null}
     */
    public synchronized Decision evaluateSubmission(String workstreamId, int budget,
                                                    String triggerCommit) {
        return evaluateSubmission(workstreamId, budget, triggerCommit, null, null);
    }

    /**
     * Decides, atomically, whether an automated remediation submission should be
     * dispatched, as {@link #evaluateSubmission(String, int, String)} does, and
     * also skips one that would repeat the last dispatched pass.
     *
     * <p>No dispatch identity is supplied, so the pass it admits never settles
     * the loop; see {@link #evaluateSubmission(String, int, String, ReviewActivity, String)}.</p>
     *
     * @param workstreamId  the workstream (branch / PR) key
     * @param budget        the per-PR cap; non-positive disables it
     * @param triggerCommit the commit that triggered the submission, or {@code null}
     * @param activity      the review activity the pass would run against, or
     *                      {@code null} when it is unknown
     * @return the submit-time decision; never {@code null}
     */
    public synchronized Decision evaluateSubmission(String workstreamId, int budget,
                                                    String triggerCommit, ReviewActivity activity) {
        return evaluateSubmission(workstreamId, budget, triggerCommit, activity, null);
    }

    /**
     * Decides, atomically, whether an automated remediation submission should be
     * dispatched, as {@link #evaluateSubmission(String, int, String, ReviewActivity)}
     * does, recording the dispatched pass under {@code dispatchId}.
     *
     * <p>A dispatched pass is recorded under {@code dispatchId}, which the caller
     * then registers its job with ({@link RemediationPass#dispatchId()}), so the
     * identity is fixed here, under the lock, rather than by the order in which
     * concurrent submissions later register their jobs. Only the pass carrying the
     * last recorded identity can settle the loop.</p>
     *
     * <p>A submission that would repeat the last dispatched pass — the same
     * triggering commit, the same kind of pass, and no review thread opened since
     * ({@link RemediationState#isRepeatOf}) — is skipped as
     * {@link Decision#ALREADY_SETTLED} when that pass ended without a reviewable
     * change, and as {@link Decision#ALREADY_REVIEWED} otherwise, without
     * counting or writing anything. A settled repeat while a review thread is
     * still waiting for an answer ({@link ReviewActivity#hasWaitingThreads()}) is
     * {@link Decision#UNANSWERED_THREADS} instead: the pass found nothing to change
     * yet left the thread unanswered, so the loop has not settled.
     * Without known review activity a submission is never skipped this way. The
     * cap takes precedence over the repeat skip: once the budget is exhausted a
     * repeat still surfaces the one-time cap-reached ping rather than being
     * silently skipped, so a loop stuck repeating the same no-op pass still pages
     * a person.</p>
     *
     * @param workstreamId  the workstream (branch / PR) key
     * @param budget        the per-PR cap; non-positive disables it
     * @param triggerCommit the commit that triggered the submission, or {@code null}
     * @param activity      the review activity the pass would run against, or
     *                      {@code null} when it is unknown
     * @param dispatchId    a fresh identity for this submission, recorded as the
     *                      last dispatch when it dispatches, or {@code null} for a
     *                      pass that is never to settle the loop
     * @return the submit-time decision; never {@code null}
     */
    public synchronized Decision evaluateSubmission(String workstreamId, int budget, String triggerCommit,
                                                    ReviewActivity activity, String dispatchId) {
        return evaluateSubmission(workstreamId, budget, triggerCommit, activity, dispatchId, false);
    }

    /**
     * Decides, atomically, whether a remediation submission should be dispatched,
     * as {@link #evaluateSubmission(String, int, String, ReviewActivity, String)}
     * does, treating a pass a person requested as a person's act.
     *
     * <p>A person's request resets the count exactly as a commit the loop did not
     * produce does, before the cap is tested, so it is never refused by the cap
     * and auto-dispatch can resume after it. Nor is it skipped as a repeat of the
     * last pass ({@link RemediationState#isRepeatOf}): that check stops an automated
     * re-trigger from re-running a pass nothing has changed for, while a person
     * asking again — after a pass that failed, or with new instructions — has
     * decided it should run. It is then counted and recorded as the last dispatch
     * like any other pass, so CI's repeat of it is still skipped, and the
     * fail-closed reading and writing still apply to it.</p>
     *
     * @param workstreamId      the workstream (branch / PR) key
     * @param budget            the per-PR cap; non-positive disables it
     * @param triggerCommit     the commit that triggered the submission, or {@code null}
     * @param activity          the review activity the pass would run against, or
     *                          {@code null} when it is unknown
     * @param dispatchId        a fresh identity for this submission, or {@code null}
     * @param requestedByPerson whether a person requested this pass
     * @return the submit-time decision; never {@code null}
     */
    public synchronized Decision evaluateSubmission(String workstreamId, int budget, String triggerCommit,
                                                    ReviewActivity activity, String dispatchId,
                                                    boolean requestedByPerson) {
        if (!isOpen() || workstreamId == null || workstreamId.isEmpty()) {
            return Decision.DISPATCH;
        }
        RemediationState state;
        try {
            state = read(workstreamId);
        } catch (SQLException e) {
            warn("Failed to read remediation state for " + workstreamId
                + "; refusing automated submission until it can be read: " + e.getMessage());
            return Decision.UNAVAILABLE;
        }
        if (state == null) state = RemediationState.empty(workstreamId);
        if (requestedByPerson || !state.wasProducedByRemediationPass(triggerCommit)) {
            state = state.afterForeignCommitReset();
        }
        if (state.budgetExhausted(budget)) {
            return claimNotification(state) ? Decision.BUDGET_SPENT_NOTIFY
                    : Decision.BUDGET_SPENT_SILENT;
        }
        if (!requestedByPerson && state.isRepeatOf(triggerCommit, activity)) {
            if (!state.isLastPassSettled()) return Decision.ALREADY_REVIEWED;
            return activity.hasWaitingThreads() ? Decision.UNANSWERED_THREADS : Decision.ALREADY_SETTLED;
        }
        if (!write(state.afterDispatch(triggerCommit, activity, dispatchId), null, null)) {
            // The counted pass could not be persisted. Fail closed rather than
            // dispatching an uncounted pass: a later submission would read the
            // old count and could dispatch past the cap.
            return Decision.UNAVAILABLE;
        }
        return Decision.DISPATCH;
    }

    /**
     * Marks a workstream's cap-reached notification as sent, so a person is
     * pinged once per exhaustion rather than on every refused submission.
     *
     * <p>The read and the write happen under the store's lock, so of several
     * concurrent callers exactly one observes the flag unset and is told it
     * claimed the notification; that caller sends the ping.</p>
     *
     * <p>A record that cannot be read claims nothing: writing the flag onto a
     * substitute empty record would overwrite the stored count with zero and
     * silently refund the spent cap.</p>
     *
     * @param workstreamId the workstream (branch / PR) key
     * @return {@code true} when this call flipped the flag from unset to set and
     *         persisted it, {@code false} when it was already set, the record
     *         could not be read, the set flag could not be persisted, or the
     *         store is closed
     */
    public synchronized boolean markNotified(String workstreamId) {
        if (!isOpen() || workstreamId == null || workstreamId.isEmpty()) {
            return false;
        }
        RemediationState current;
        try {
            current = read(workstreamId);
        } catch (SQLException e) {
            warn("Failed to read remediation state for " + workstreamId
                + "; not claiming the notification: " + e.getMessage());
            return false;
        }
        return claimNotification(current != null ? current : RemediationState.empty(workstreamId));
    }

    /**
     * Returns a claimed cap-reached notification that could not be delivered,
     * clearing the flag so the next refused submission claims the ping again.
     * Without this, a claim made while no channel or notifier is configured
     * would silence the escalation for good, even after one is configured.
     *
     * <p>A record that cannot be read, or whose flag is not set (a commit has
     * already reset it), is left unchanged.</p>
     *
     * @param workstreamId the workstream (branch / PR) key
     * @return {@code true} when the set flag was cleared and that was persisted
     */
    public synchronized boolean releaseNotification(String workstreamId) {
        if (!isOpen() || workstreamId == null || workstreamId.isEmpty()) {
            return false;
        }
        RemediationState current;
        try {
            current = read(workstreamId);
        } catch (SQLException e) {
            warn("Failed to read remediation state for " + workstreamId
                + "; not releasing the notification: " + e.getMessage());
            return false;
        }
        if (current == null || !current.isNotified()) return false;
        return write(current.afterNotificationUndelivered(), null, null);
    }

    /**
     * Sets the notification flag on a record the caller has just read under the
     * store's lock, so the claim acts on that record rather than on a second read.
     *
     * <p>The claim succeeds only when the flag is durably persisted. A write that
     * fails is not a claim: reporting one would send the one-time ping without
     * recording {@code notified=true}, so every later refused submission would
     * read the flag still unset and ping again. Returning {@code false} instead
     * keeps the ping suppressed while the store cannot persist the flag; once it
     * can, the next refused submission claims it and pings exactly once.</p>
     *
     * @param current the record as read
     * @return {@code true} when the flag was unset and the set flag was persisted
     */
    private boolean claimNotification(RemediationState current) {
        if (current.isNotified()) return false;
        return write(current.afterNotified(), null, null);
    }

    /**
     * Upserts the row holding {@code state}. {@code repoUrl}/{@code branch} are
     * recorded only when non-null, so a write that does not know them does not
     * erase values an earlier write set.
     *
     * @param state   the record to persist
     * @param repoUrl the repository URL to record, or {@code null} to keep the
     *                stored value
     * @param branch  the branch to record, or {@code null} to keep the stored value
     * @return {@code true} when the row was written, {@code false} when the write
     *         failed (a transient DB error, already logged)
     */
    private boolean write(RemediationState state, String repoUrl, String branch) {
        String sql = "MERGE INTO pr_remediation USING (VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)) "
            + "AS vals(wid, ru, br, cnp, lpc, nt, ua, ldc, lrs, lps, ldi) "
            + "ON pr_remediation.workstream_id = vals.wid "
            + "WHEN MATCHED THEN UPDATE SET consecutive_no_progress = vals.cnp, "
            + "last_produced_commit = vals.lpc, notified = vals.nt, updated_at = vals.ua, "
            + "last_dispatched_commit = vals.ldc, last_review_state = vals.lrs, "
            + "last_pass_settled = vals.lps, last_dispatch_id = vals.ldi, "
            + "repo_url = COALESCE(vals.ru, pr_remediation.repo_url), "
            + "branch = COALESCE(vals.br, pr_remediation.branch) "
            + "WHEN NOT MATCHED THEN INSERT (workstream_id, repo_url, branch, "
            + "consecutive_no_progress, last_produced_commit, notified, updated_at, "
            + "last_dispatched_commit, last_review_state, last_pass_settled, last_dispatch_id) "
            + "VALUES (vals.wid, vals.ru, vals.br, vals.cnp, vals.lpc, vals.nt, vals.ua, vals.ldc, vals.lrs, "
            + "vals.lps, vals.ldi)";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, state.getWorkstreamId());
            ps.setString(2, repoUrl);
            ps.setString(3, branch);
            ps.setInt(4, state.getPassCount());
            ps.setString(5, state.getLastProducedCommit());
            ps.setBoolean(6, state.isNotified());
            ps.setTimestamp(7, Timestamp.from(Instant.now()));
            ps.setString(8, state.getLastDispatchedCommit());
            ps.setString(9, state.getLastReviewed() == null ? null : state.getLastReviewed().encode());
            ps.setBoolean(10, state.isLastPassSettled());
            ps.setString(11, state.getLastDispatchId());
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            warn("Failed to write remediation state for " + state.getWorkstreamId()
                + ": " + e.getMessage());
            return false;
        }
    }
}
