/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.controller;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import io.flowtree.node.JobCustody;
import org.almostrealism.io.ConsoleFeatures;

/**
 * Surfaces jobs the controller accepted but no worker ever started, so such a
 * loss can no longer sit silent for hours, while leaving alone the jobs that are
 * only waiting their turn.
 *
 * <p>{@link StuckJobScanner} is this scanner's counterpart for jobs that <em>had</em>
 * started and then went silent. This one watches the other end of a job's life:
 * a {@code SUBMITTED} row that never became {@code STARTED}.</p>
 *
 * <h2>Lost or waiting</h2>
 *
 * <p>The age of a pending job does not say whether it is lost. A job queued behind
 * long-running work on the only workers that can run it waits for hours and then
 * runs; a job handed to a worker that restarts a minute later is gone at once.
 * Deciding by age alone escalates the first and, because the threshold had to be
 * set long enough to spare it, discovers the second hours late, if anyone is still
 * looking. So each scan asks the controller's group where every pending job is
 * ({@link JobCustody}) and decides from that:</p>
 *
 * <ul>
 *   <li>a job <b>no queue holds</b> ({@link JobCustody.Place#NOWHERE}) is lost, and is
 *       escalated as soon as two consecutive scans find it so, whatever its age. The
 *       second scan rides out a job that is merely between two queues — taken off one
 *       and not yet recorded by the next — when a scan happens to look;</li>
 *   <li>a job <b>held</b> on the controller or by a connected worker is escalated only
 *       once it has waited past {@link #lostThreshold()} <em>and</em> is not
 *       {@linkplain JobCustody#isWaitingItsTurn() waiting its turn} — that is, unless
 *       every worker that could run it reports that it is running other work. A held
 *       job with an idle eligible worker is not waiting its turn; it is not being
 *       dispatched, and is escalated as such;</li>
 *   <li>a job whose whereabouts the controller cannot establish (a worker that does
 *       not report the jobs it holds, or no view of the peers at all) is escalated
 *       past {@link #lostThreshold()}, as before.</li>
 * </ul>
 *
 * <h2>Why it escalates rather than re-dispatches</h2>
 *
 * <p>The tempting fix is to re-run a lost job automatically. That is only safe
 * when the controller can prove the job never left it, because starting a second
 * coding-agent session on the branch of a job a peer is already running is worse
 * than a job that merely runs late. The controller can make that proof at exactly
 * one moment: a restart, when nothing is in flight — and
 * {@code FlowTreeApiEndpoint.recoverPendingJobs()} already re-dispatches every
 * still-{@code SUBMITTED} job then. A job found nowhere in steady state may still
 * be in a worker the controller has lost sight of, so this scanner does not
 * re-dispatch either. It escalates each lost job exactly once — a workstream
 * message and an out-of-band alert, both naming the job, where it was last seen,
 * and the controller's view of the connected workers — and leaves the decision to
 * a human.</p>
 */
public class LostJobRecovery implements ConsoleFeatures {

	/**
	 * How often the scanner looks for lost jobs. Matches
	 * {@link StuckJobScanner#DEFAULT_SCAN_INTERVAL}: frequent enough that a lost
	 * job is surfaced minutes rather than hours after the threshold, rare enough
	 * that the query cost is irrelevant.
	 */
	public static final Duration DEFAULT_SCAN_INTERVAL = Duration.ofMinutes(5);

	/** The store queried for pending jobs; {@code null} disables scanning. */
	private final JobStatsStore statsStore;

	/**
	 * The wait a submitted job may accumulate before it counts as lost. Defaults
	 * to {@link PendingJob#DEFAULT_LOST_THRESHOLD}, the same {@code T_lost} the
	 * pending-view {@code LOST} label uses, so the listing and this escalation
	 * agree on when a job is lost.
	 */
	private Duration lostThreshold = PendingJob.DEFAULT_LOST_THRESHOLD;

	/**
	 * Receives the workstream notice (workstream id, message) for each lost job.
	 * {@code null} leaves the escalation as a log line only.
	 */
	private final BiConsumer<String, String> noticeSink;

	/**
	 * Receives the out-of-band alert text for each lost job. {@code null} leaves
	 * the escalation to the workstream notice and the log.
	 */
	private final Consumer<String> alertSink;

	/**
	 * Locates a pending job: where it sits and whether a worker able to run it is
	 * free. Never {@code null}; a scanner without a view of the controller's group
	 * locates every job as {@link JobCustody#unknown()}.
	 */
	private final Function<PendingJob, JobCustody> custody;

	/**
	 * Tells whether a job's dispatch is still deferred by the delay its submitter
	 * requested. Such a job is waiting by design, not lost, so it is never
	 * escalated. {@code null} treats every job as already dispatched.
	 */
	private final Predicate<String> dispatchDeferred;

	/** Job IDs the previous scan found held by no queue; see the class documentation. */
	private Set<String> foundNowhere = new HashSet<>();

	/**
	 * Job IDs already escalated, so each lost job raises exactly one notice and
	 * one alert rather than one per scan. Grows with the number of distinct lost
	 * jobs over the controller's life, which is small by construction.
	 */
	private final Set<String> escalated = new HashSet<>();

	/** The timer driving {@link #scanOnce}; {@code null} until started. */
	private ScheduledExecutorService executor;

	/**
	 * Creates a scanner that locates each pending job through {@code custody},
	 * typically {@link JobCustody#of} over the controller's group.
	 *
	 * @param statsStore       the store to query; {@code null} disables scanning
	 * @param noticeSink       receives the per-job workstream notice, or {@code null}
	 * @param alertSink        receives the per-job out-of-band alert, or {@code null}
	 * @param custody          locates a pending job; {@code null} locates every job
	 *                         as unknown
	 * @param dispatchDeferred tells whether a job is still held by its requested
	 *                         submission delay, or {@code null} when no job is
	 */
	public LostJobRecovery(JobStatsStore statsStore,
			BiConsumer<String, String> noticeSink,
			Consumer<String> alertSink,
			Function<PendingJob, JobCustody> custody,
			Predicate<String> dispatchDeferred) {
		this.statsStore = statsStore;
		this.noticeSink = noticeSink;
		this.alertSink = alertSink;
		this.custody = custody == null ? job -> JobCustody.unknown() : custody;
		this.dispatchDeferred = dispatchDeferred;
	}

	/**
	 * Returns the wait a submitted job may accumulate before it counts as lost.
	 *
	 * @return the lost threshold
	 */
	public Duration lostThreshold() {
		return lostThreshold;
	}

	/**
	 * Sets the wait a submitted job may accumulate before it counts as lost. A
	 * {@code null} or non-positive value restores
	 * {@link PendingJob#DEFAULT_LOST_THRESHOLD}.
	 *
	 * @param lostThreshold the operator's {@code T_lost}
	 */
	public void setLostThreshold(Duration lostThreshold) {
		this.lostThreshold = (lostThreshold != null && !lostThreshold.isNegative()
				&& !lostThreshold.isZero()) ? lostThreshold : PendingJob.DEFAULT_LOST_THRESHOLD;
	}

	/**
	 * Runs one scan: locates every pending job that has not already been escalated
	 * and is not merely waiting out a requested submission delay, and escalates the
	 * ones the class documentation calls lost. A job whose location or escalation
	 * fails is not recorded as escalated, so the next scan tries it again.
	 *
	 * <p>Separated from the timer so the escalation decision is testable without
	 * waiting on a schedule.</p>
	 *
	 * @param now the reference instant
	 * @return the job IDs escalated by this scan, in the order they were escalated
	 */
	public synchronized List<String> scanOnce(Instant now) {
		List<String> raised = new ArrayList<>();
		if (statsStore == null) return raised;

		Set<String> nowhere = new HashSet<>();
		for (PendingJob job : statsStore.getPendingJobs(null)) {
			String jobId = job.jobId();
			if (jobId == null || escalated.contains(jobId)) continue;
			if (dispatchDeferred != null && dispatchDeferred.test(jobId)) continue;

			try {
				JobCustody found = custody.apply(job);
				if (!isLost(job, found, now, nowhere)) continue;
				escalate(job, found, now);
			} catch (RuntimeException e) {
				warn("Lost-job escalation failed for jobId=" + jobId
						+ "; it will be retried on the next scan: " + e.getMessage());
				continue;
			}

			escalated.add(jobId);
			raised.add(jobId);
		}
		foundNowhere = nowhere;
		return raised;
	}

	/**
	 * Decides whether a pending job is lost; see the class documentation.
	 *
	 * @param job     the pending job
	 * @param found   where it is
	 * @param now     the reference instant
	 * @param nowhere receives the job's ID when no queue holds it, for the next scan
	 * @return {@code true} when the job should be escalated
	 */
	private boolean isLost(PendingJob job, JobCustody found, Instant now, Set<String> nowhere) {
		if (found.place() == JobCustody.Place.NOWHERE) {
			nowhere.add(job.jobId());
			return foundNowhere.contains(job.jobId());
		}
		return job.isLost(lostThreshold, now) && !found.isWaitingItsTurn();
	}

	/**
	 * Delivers the escalation for one lost job: a log warning, the workstream
	 * notice and the out-of-band alert.
	 *
	 * <p>The caller records the job as escalated only after this returns, so a
	 * sink that throws leaves the job to be escalated again on the next scan
	 * rather than silently suppressing it forever. A sink that succeeded before a
	 * later one threw may therefore deliver its message twice — the deliberate
	 * trade for a loss detector, where a repeated notice is harmless and a missing
	 * one is the failure being guarded against.</p>
	 *
	 * @param job   the lost job
	 * @param found where it is
	 * @param now   the reference instant for its age
	 */
	private void escalate(PendingJob job, JobCustody found, Instant now) {
		StringBuilder message = new StringBuilder("Lost job: accepted by the controller"
				+ " but no worker started it in " + job.age(now).toMinutes()
				+ " minutes (jobId=" + job.jobId() + " workstreamId=" + job.workstreamId());
		if (job.description() != null && !job.description().isEmpty()) {
			message.append(" description=").append(job.description());
		}
		message.append("). ").append(found.describe());

		warn(message.toString());
		if (noticeSink != null && job.workstreamId() != null) {
			noticeSink.accept(job.workstreamId(), message.toString());
		}
		if (alertSink != null) {
			alertSink.accept(message.toString());
		}
	}

	/**
	 * Starts the periodic scan. Does nothing when already started or when no
	 * store was supplied.
	 *
	 * <p>The scheduled task swallows any {@link RuntimeException} a scan throws,
	 * for the same reason {@link StuckJobScanner#start()} does:
	 * {@link ScheduledExecutorService#scheduleAtFixedRate} stops repeating after
	 * an uncaught exception, which would silently disable loss detection for the
	 * rest of the controller's life.</p>
	 */
	public synchronized void start() {
		if (executor != null || statsStore == null) return;
		executor = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "lost-job-recovery");
			t.setDaemon(true);
			return t;
		});
		long seconds = DEFAULT_SCAN_INTERVAL.getSeconds();
		executor.scheduleAtFixedRate(() -> {
			try {
				scanOnce(Instant.now());
			} catch (RuntimeException e) {
				warn("Lost-job scan failed: " + e.getMessage());
			}
		}, seconds, seconds, TimeUnit.SECONDS);
		log("Lost-job recovery started: scanning every " + seconds
				+ "s, escalating jobs pending for more than " + lostThreshold.toMinutes() + "m");
	}

	/** Stops the periodic scan. Safe to call when never started. */
	public synchronized void stop() {
		if (executor == null) return;
		executor.shutdownNow();
		executor = null;
	}
}
