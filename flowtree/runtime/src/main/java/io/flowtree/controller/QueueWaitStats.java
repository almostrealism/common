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

import io.flowtree.JsonFieldExtractor;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * How long jobs waited in one throughput window between being accepted
 * ({@code submitted_at}) and being started ({@code started_at}).
 *
 * <p><b>Which jobs are counted.</b> A job's wait is the interval from its
 * submission to its real start (or, for a job cancelled before it started, to
 * its cancellation; for a job that has not started, it is still open). The
 * job is counted in every window that interval overlaps — the same overlap
 * rule {@link WindowStatsAggregator} applies to a job's run for agent time —
 * using half-open intervals, so a job that started exactly at the window start,
 * or was submitted exactly at the window end, is not in the window.</p>
 *
 * <p><b>How a wait is measured.</b> Each counted job contributes its whole wait
 * to the distribution ({@link #medianMs}, {@link #p90Ms}, {@link #maxMs}), from
 * its submission (even one before the window start, so a long wait is never
 * understated) to its start. A job that had not started by the window end — or
 * by now, for a window that ends in the future — is marked as still waiting and
 * its wait is measured up to that point. {@link #inWindowMs()} is the other
 * reading: the part of every counted wait that falls inside the window, which
 * sums exactly across adjacent windows the way agent time does. A job
 * cancelled before it started contributes to {@link #inWindowMs()} and to
 * {@link #cancelledBeforeStart()} but not to the distribution, since it was never
 * started.</p>
 *
 * <p><b>Unknown waits.</b> A job that finished with no recorded start, and a
 * job that started with no recorded submission, have no measurable wait. Such
 * a wait ends at the finish or start, so it is counted when that instant falls
 * after the window start and no later than the window end: the same boundary a
 * known wait ending at its start obeys, which places a job starting exactly at
 * a boundary in the window that ends there. A job submitted before the window
 * end that finished after it, other than by cancellation, with no recorded
 * start is unknown as well: it may have waited through the whole window or
 * started inside it, so it is counted in every window between its submission
 * and its finish. Unknown waits are counted in {@link #unknown()} and excluded from every
 * figure, and {@link #coverage()} says how many waits are known; an unknown
 * wait is never counted as zero. When the job-timing table cannot be read at
 * all, {@link #isAvailable()} is {@code false} and every figure is unknown.</p>
 *
 * <p>Percentiles use the nearest-rank method on the exact millisecond waits:
 * the p-th percentile of n sorted waits is the one at rank ceil(p/100 * n), so
 * the median of an even count is the lower middle value.</p>
 *
 * @author Michael Murray
 * @see WindowStatsAggregator
 * @see WindowStats#queueWait
 */
public class QueueWaitStats {

    /** Most still-waiting jobs listed in {@link #longestWaiting}. */
    public static final int LONGEST_WAITING_LIMIT = 10;

    /**
     * A job still waiting at the window end.
     *
     * @param job    the pending job
     * @param waitMs its wait up to the window end (or now)
     * @param lost   whether that wait is past the lost threshold
     */
    public record Waiting(PendingJob job, long waitMs, boolean lost) {

        /** Returns the waiting job's identifier. */
        public String jobId() { return job.jobId(); }
    }

    /** Inclusive window start. */
    private final Instant from;

    /** Exclusive window end. */
    private final Instant to;

    /** The earlier of the window end and now: where an open wait is measured to. */
    private final Instant cap;

    /** Wait past which a job still waiting counts as {@link PendingJob#LOST}. */
    private final Duration lostThreshold;

    /** Every known wait in the distribution, in milliseconds. */
    private final List<Long> waits = new ArrayList<>();

    /** Every job still waiting at the window end. */
    private final List<Waiting> waiting = new ArrayList<>();

    /** Whether the job-timing table could be read; {@code false} makes every figure unknown. */
    private boolean available = true;

    /** Counted jobs that started, with a known wait. */
    private int started;

    /** Counted jobs cancelled before they started. */
    private int cancelledBeforeStart;

    /** Counted jobs whose wait is unknown. */
    private int unknown;

    /** The part of every counted wait inside the window, in milliseconds. */
    private long inWindowMs;

    /**
     * Creates an empty tally for one window.
     *
     * @param from          inclusive window start
     * @param to            exclusive window end
     * @param now           the reference instant; an open wait is measured to
     *                      the earlier of {@code to} and {@code now}
     * @param lostThreshold wait past which a still-waiting job is lost
     */
    public QueueWaitStats(Instant from, Instant to, Instant now, Duration lostThreshold) {
        this.from = from;
        this.to = to;
        this.cap = now.isBefore(to) ? now : to;
        this.lostThreshold = lostThreshold;
    }

    /**
     * Adds one job-timing row with a recorded submission, applying the
     * membership and measurement rules in the class description. A row whose
     * wait does not overlap the window is ignored.
     *
     * @param jobId        the job
     * @param workstreamId the job's workstream
     * @param status       the job's current status
     * @param submittedAt  when the job was accepted; never {@code null}
     * @param startedAt    its real start, or {@code null} when it has none
     * @param completedAt  when it finished, or {@code null}
     */
    public void add(String jobId, String workstreamId, String status, Instant submittedAt,
                    Instant startedAt, Instant completedAt) {
        if (startedAt != null && startedAt.isBefore(to)) {
            if (!startedAt.isAfter(from)) return;
            started++;
            waits.add(Duration.between(submittedAt, startedAt).toMillis());
            inWindowMs += overlapMs(submittedAt, startedAt);
            return;
        }
        if (startedAt == null && completedAt != null && completedAt.isBefore(to)) {
            if (!completedAt.isAfter(from)) return;
            if ("CANCELLED".equals(status)) {
                cancelledBeforeStart++;
                inWindowMs += overlapMs(submittedAt, completedAt);
            } else {
                unknown++;
            }
            return;
        }
        if (startedAt == null && completedAt != null && !"CANCELLED".equals(status)) {
            // Finished after the window end with no recorded start: whether it had started is unknown.
            unknown++;
            return;
        }
        if (!cap.isAfter(from) || !cap.isAfter(submittedAt)) return;
        long waitMs = Duration.between(submittedAt, cap).toMillis();
        PendingJob pending = new PendingJob(jobId, workstreamId, submittedAt, null, null, null);
        waiting.add(new Waiting(pending, waitMs, pending.isLost(lostThreshold, cap)));
        waits.add(waitMs);
        inWindowMs += overlapMs(submittedAt, cap);
    }

    /**
     * Adds jobs that started in the window with no recorded submission, whose
     * wait is therefore unknown.
     *
     * @param count the number of such jobs
     */
    public void addUnknown(int count) {
        unknown += count;
    }

    /**
     * Marks the job-timing table unreadable, so every figure is reported
     * unknown rather than as an empty window.
     */
    public void markUnavailable() {
        available = false;
    }

    /** Returns whether the job-timing table could be read. */
    public boolean isAvailable() { return available; }

    /** Returns the number of counted jobs that started, with a known wait. */
    public int started() { return started; }

    /** Returns the number of counted jobs cancelled before they started. */
    public int cancelledBeforeStart() { return cancelledBeforeStart; }

    /** Returns the number of counted jobs whose wait is unknown. */
    public int unknown() { return unknown; }

    /** Returns the part of every counted wait inside the window, in milliseconds. */
    public long inWindowMs() { return inWindowMs; }

    /** Returns the milliseconds of {@code [start, end)} inside the window. */
    private long overlapMs(Instant start, Instant end) {
        Instant lo = start.isAfter(from) ? start : from;
        Instant hi = end.isBefore(to) ? end : to;
        return hi.isAfter(lo) ? Duration.between(lo, hi).toMillis() : 0L;
    }

    /** Returns the number of waits in the distribution: started and still waiting. */
    public int count() {
        return waits.size();
    }

    /** Returns the number of jobs still waiting at the window end. */
    public int stillWaiting() {
        return waiting.size();
    }

    /** Returns how many of the still-waiting jobs are past the lost threshold. */
    public int lost() {
        return (int) waiting.stream().filter(Waiting::lost).count();
    }

    /**
     * Returns the nearest-rank percentile of the known waits.
     *
     * @param percentile the percentile, in {@code (0, 100]}
     * @return the wait in milliseconds, or {@code null} when there is no known
     *         wait or the table could not be read
     */
    public Long percentileMs(int percentile) {
        if (!available || waits.isEmpty()) return null;
        List<Long> sorted = new ArrayList<>(waits);
        Collections.sort(sorted);
        int rank = (int) Math.ceil(percentile / 100.0 * sorted.size());
        return sorted.get(Math.max(rank, 1) - 1);
    }

    /** Returns the median wait in milliseconds, or {@code null} when unknown. */
    public Long medianMs() { return percentileMs(50); }

    /** Returns the 90th-percentile wait in milliseconds, or {@code null} when unknown. */
    public Long p90Ms() { return percentileMs(90); }

    /** Returns the longest wait in milliseconds, or {@code null} when unknown. */
    public Long maxMs() { return percentileMs(100); }

    /**
     * Returns the still-waiting jobs, longest wait first, at most
     * {@link #LONGEST_WAITING_LIMIT} of them.
     *
     * @return the longest-waiting jobs
     */
    public List<Waiting> longestWaiting() {
        return waiting.stream()
                .sorted(Comparator.comparingLong(Waiting::waitMs).reversed()
                        .thenComparing(Waiting::jobId, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(LONGEST_WAITING_LIMIT)
                .toList();
    }

    /**
     * Returns how many counted jobs have a known wait: {@code "full"},
     * {@code "none"}, {@code "partial:<known>/<counted>"}, or {@code "unknown"}
     * when the table could not be read. Jobs cancelled before starting have
     * no wait to know and are not counted here.
     *
     * @return the coverage label
     */
    public String coverage() {
        if (!available) return "unknown";
        int known = count();
        if (unknown == 0) return "full";
        if (known == 0) return "none";
        return "partial:" + known + "/" + (known + unknown);
    }

    /**
     * Renders this tally as a JSON object.
     *
     * @return the JSON object string
     */
    public String toJson() {
        StringBuilder json = new StringBuilder("{");
        json.append("\"available\":").append(available);
        json.append(",\"coverage\":\"").append(coverage()).append("\"");
        appendCount(json, "count", count());
        appendCount(json, "started", started);
        appendCount(json, "stillWaiting", stillWaiting());
        appendCount(json, "lost", lost());
        appendCount(json, "cancelledBeforeStart", cancelledBeforeStart);
        appendCount(json, "unknown", unknown);
        appendNullable(json, "medianMs", medianMs());
        appendNullable(json, "p90Ms", p90Ms());
        appendNullable(json, "maxMs", maxMs());
        appendNullable(json, "inWindowMs", available ? inWindowMs : null);
        json.append(",\"longestWaiting\":[");
        boolean first = true;
        for (Waiting w : available ? longestWaiting() : List.<Waiting>of()) {
            if (!first) json.append(',');
            first = false;
            json.append("{\"jobId\":\"").append(JsonFieldExtractor.escapeJson(w.jobId())).append("\"");
            String workstreamId = w.job().workstreamId();
            json.append(",\"workstreamId\":")
                    .append(workstreamId == null ? "null" : "\"" + JsonFieldExtractor.escapeJson(workstreamId) + "\"");
            json.append(",\"submittedAt\":\"").append(w.job().submittedAt()).append("\"");
            json.append(",\"waitMs\":").append(w.waitMs());
            json.append(",\"lost\":").append(w.lost()).append('}');
        }
        return json.append("]}").toString();
    }

    /** Appends a count member, rendered {@code null} when the table could not be read. */
    private void appendCount(StringBuilder json, String name, int value) {
        appendNullable(json, name, available ? Long.valueOf(value) : null);
    }

    /** Appends a nullable numeric member. */
    private static void appendNullable(StringBuilder json, String name, Long value) {
        json.append(",\"").append(name).append("\":").append(value == null ? "null" : value.toString());
    }
}
