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

package io.flowtree.workstream;

import java.util.Set;

/**
 * Where a {@link Workstream} stands in its life: its {@code kind}, which says
 * whether it is expected to end at all, and whether it has been archived.
 *
 * <p>This is a cohesive collaborator extracted from {@link Workstream}, which
 * holds one and delegates its {@code kind} and {@code archived} accessors to
 * it, so the public API is unchanged.</p>
 *
 * <p>The {@code kind} is one of:</p>
 * <ul>
 *   <li>{@code "feature"} (default) — a single-feature workstream tracking a
 *       development branch. Eligible for archival once the branch has merged
 *       and no jobs have run in the configured idle window.</li>
 *   <li>{@code "orchestrator"} — a workstream whose {@code defaultBranch}
 *       equals the trunk (typically {@code master}); it sits at the base
 *       rather than tracking a feature, so archiving it would be a regression
 *       rather than a cleanup.</li>
 *   <li>{@code "standing"} — a long-lived inbox driver whose branch name
 *       starts with {@code orchestration/} and which never closes.</li>
 * </ul>
 *
 * <p>The kind is stored verbatim in the workstream YAML. {@code null} or empty
 * defaults to {@code "feature"} on read; an explicit value on a registration
 * wins over the heuristic.</p>
 *
 * <p>An archived workstream remains in the config, so its historical job
 * records and memories stay queryable, but is hidden from default list
 * responses. The flag is persisted by
 * {@link WorkstreamConfig.WorkstreamEntry#toWorkstream()} and the inverse sync
 * path, so editing {@code archived: true} into a workstream's YAML entry
 * brings it back hidden on the next controller load. The archive / unarchive
 * MCP tools are the intended runtime entry points.</p>
 *
 * @author Michael Murray
 * @see Workstream#getArchivalExemption()
 */
final class WorkstreamLifecycle {

    /** The kind of a workstream with no explicit classification. */
    static final String FEATURE = "feature";

    /** Every recognised {@code kind}. */
    static final Set<String> KNOWN_KINDS = Set.of(FEATURE, "orchestrator", "standing");

    /** The workstream's classification; one of {@link #KNOWN_KINDS}. */
    private String kind = FEATURE;

    /** Whether the workstream is archived. */
    private boolean archived;

    /**
     * Returns the workstream's classification.
     *
     * @return one of {@link #KNOWN_KINDS}; never {@code null}
     */
    String getKind() {
        return kind;
    }

    /**
     * Sets the workstream's classification. {@code null} or empty restores the
     * {@code "feature"} default; any other value is validated against
     * {@link #KNOWN_KINDS} and rejected on a typo, so an operator does not
     * silently end up with a classification the lifecycle classifier cannot map.
     *
     * @param kind one of {@link #KNOWN_KINDS}; {@code null} or empty clears it
     * @throws IllegalArgumentException when the value is not a recognised kind
     */
    void setKind(String kind) {
        if (kind == null || kind.isEmpty()) {
            this.kind = FEATURE;
            return;
        }
        if (!KNOWN_KINDS.contains(kind)) {
            throw new IllegalArgumentException(
                "Unknown workstream kind: '" + kind
                + "'. Expected 'feature', 'orchestrator', or 'standing'.");
        }
        this.kind = kind;
    }

    /**
     * Returns whether the kind names a workstream that outlives any one pull
     * request: {@code standing} or {@code orchestrator}.
     *
     * @return {@code true} for every kind but {@code feature}
     */
    boolean isLongLived() {
        return !FEATURE.equals(kind);
    }

    /**
     * Names what exempts the workstream from archival: a long-lived
     * {@code kind} names itself, and a {@code feature} workstream holding the
     * planner tracker role is exempt as {@link TrackerRoles#PLANNER}. Archive
     * triage labels the workstream with this name and the merge archive offer
     * cites it, so the two cannot drift apart.
     *
     * @param planner whether the workstream holds the planner tracker role
     * @return the kind, {@link TrackerRoles#PLANNER}, or {@code null} when the
     *         workstream is not exempt
     */
    String archivalExemption(boolean planner) {
        if (isLongLived()) return kind;
        return planner ? TrackerRoles.PLANNER : null;
    }

    /**
     * Returns whether the workstream is archived.
     *
     * @return {@code true} when archived
     */
    boolean isArchived() {
        return archived;
    }

    /**
     * Sets whether the workstream is archived.
     *
     * @param archived {@code true} to mark archived, {@code false} to restore
     */
    void setArchived(boolean archived) {
        this.archived = archived;
    }
}
