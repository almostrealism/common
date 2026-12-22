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

import java.util.Locale;

/**
 * The kind of work a recorded job represents, for the throughput retrospective's
 * per-kind breakdown.
 *
 * <p>No kind is persisted on a job's row today, so {@link #classify} back-derives
 * it from the two durable signals that survive on {@code job_timing}: the
 * {@code trigger_reason} the controller stamped at submission
 * ({@code manual} / {@code auto_resolve} / {@code completion_listener} /
 * {@code blocked_rerun}) and the last lifecycle {@code phase} the job's
 * harness reported. A {@code blocked_rerun} is a job the controller submitted
 * again on other Node labels after it ended blocked for want of a resource, so
 * it is the same kind of work as the job it continues. A job for which
 * neither signal is present — an older row recorded before those columns
 * existed — is {@link #UNKNOWN} rather than silently bucketed as coding, so the
 * retrospective can report the uncertain fraction honestly instead of inflating
 * the coding count.</p>
 *
 * <p>The {@code phase} is the last lifecycle phase a job reached, not a marker
 * of what the job <em>is</em>. An ordinary coding job runs the default review,
 * deduplication, placement, retrospective and falsification phases over its own
 * changes (see {@code ReviewRule} and the {@code Phase} lifecycle), and the last
 * of those is what lands in the {@code phase} column. So a {@code review} or
 * {@code falsification} phase on a {@code manual} submission is that coding job
 * doing its normal lifecycle, not a CI review or QA job. {@link #classify}
 * therefore treats a {@code manual} trigger as authoritative — a manual job is
 * {@link #CODING} whatever phase it ended in — and consults the phase only for
 * the automated dispatches ({@code auto_resolve}, {@code completion_listener},
 * {@code blocked_rerun}), where the phase does name the dispatched job's purpose.</p>
 *
 * <p>There is deliberately no shell kind: a shell-command job carries the same
 * {@code manual} trigger as a coding job and reports no phase, so neither
 * signal on its row can tell the two apart and it classifies as
 * {@link #CODING}. Distinguishing it needs the submitted job type persisted on
 * the row, which is part of the first-class {@code kind} property below.</p>
 *
 * <p>The classification is a heuristic, not a contract: the durable fix is a
 * first-class {@code kind} property threaded through the job and its factory.
 * Until that lands, this is the best signal
 * available for history and for new rows alike.</p>
 *
 * @author Michael Murray
 * @see WindowStatsAggregator
 */
public enum JobKind {

    /** An interactive or scheduled coding job — the default for manually submitted work. */
    CODING,

    /** A CI review / enforcement job, recognised by auto-resolve or a review/enforcement phase. */
    CI_REVIEW,

    /** A plan-only job, recognised by a planning phase. */
    PLANNING,

    /** A retrospective / falsification / QA-enforcement job, recognised by its phase. */
    QA,

    /** A job with no durable signal to classify it (typically pre-dates the signal columns). */
    UNKNOWN;

    /**
     * Classifies a job from the two durable signals a {@code job_timing} row
     * carries.
     *
     * <p>A {@code manual} trigger is authoritative: an operator-submitted job is
     * ordinary coding work, and the review / enforcement / retrospective /
     * falsification phases it runs over its own changes are part of that work's
     * lifecycle, so they never pull it out of {@link #CODING}. The {@code phase}
     * is consulted only for the automated dispatches, where it names the
     * dispatched job's purpose rather than a sub-phase of a larger coding job;
     * there {@code triggerReason} supplies the fallback.</p>
     *
     * @param triggerReason the controller-stamped trigger reason
     *                      ({@code manual} / {@code auto_resolve} /
     *                      {@code completion_listener} / {@code blocked_rerun}),
     *                      or {@code null}
     * @param phase         the last lifecycle phase the job reported, or {@code null}
     * @return the derived kind; {@link #UNKNOWN} when neither signal classifies the row
     */
    public static JobKind classify(String triggerReason, String phase) {
        String t = triggerReason == null ? "" : triggerReason.toLowerCase(Locale.ROOT);

        if (t.equals("manual")) {
            return CODING;
        }

        String p = phase == null ? "" : phase.toLowerCase(Locale.ROOT);
        if (!p.isEmpty()) {
            if (p.contains("falsif") || p.contains("retrospective")
                    || p.contains("reflection") || p.contains("qa")) {
                return QA;
            }
            if (p.contains("plan")) {
                return PLANNING;
            }
            if (p.contains("review") || p.contains("enforcement")
                    || p.contains("settled") || p.contains("ci")) {
                return CI_REVIEW;
            }
        }

        if (t.equals("auto_resolve")) {
            return CI_REVIEW;
        }
        if (t.equals("completion_listener") || t.equals("blocked_rerun")) {
            return CODING;
        }

        return UNKNOWN;
    }
}
