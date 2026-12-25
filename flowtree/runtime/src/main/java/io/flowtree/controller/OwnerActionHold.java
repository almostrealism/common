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

import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * An "owner action required" verdict standing on a pull request: an automated
 * remediation pass ended {@code BLOCKED} saying that only the repository owner
 * can clear one gate (a protected-file or test-integrity gate that needs an
 * owner override, a path the job harness will not stage, a build file agents
 * may not edit), and naming the paths the verdict concerns.
 *
 * <p>While a hold stands, {@link RemediationBudgetGuard} does not dispatch that
 * gate's remediation again on a new head of the pull request: a fresh agent
 * would only rediscover the same verdict. It is released when a later head
 * changes one of its {@link #paths()} ({@link #isTouchedBy}), or when the owner
 * acts. A hold is scoped to the kind of pass that reported it
 * ({@link #passKind()}) and to its {@link #gate()}, so remediation of other,
 * unrelated failures on the same pull request is still dispatched.</p>
 *
 * @param workstreamId  the key of the pull request the hold is on
 *                      ({@link RemediationTarget#key()})
 * @param passKind      the kind of pass that reported the verdict: its
 *                      description, which the constructor normalises to a kind
 *                      (see {@link #isFor})
 * @param gate          the CI gate the owner must clear
 * @param paths         the repository paths the verdict concerns; never empty
 * @param verdictCommit the head the reporting pass was sent for, or {@code null}
 *                      when it named none
 * @author Michael Murray
 * @see RemediationStateStore#recordHold
 */
public record OwnerActionHold(String workstreamId, String passKind, String gate,
                              List<String> paths, String verdictCommit) {

    /**
     * Creates a hold, normalising the pass kind ({@link #kindOf}) and each path
     * (no leading {@code ./}, no trailing {@code /}) and dropping blank paths.
     */
    public OwnerActionHold {
        passKind = kindOf(passKind);
        paths = paths == null ? List.of()
                : paths.stream().map(OwnerActionHold::normalisePath).filter(p -> !p.isEmpty()).toList();
        if (verdictCommit != null && verdictCommit.isBlank()) verdictCommit = null;
    }

    /**
     * Returns whether this hold applies to {@code submission}: whether the
     * submission is the same kind of pass as the one that reported the verdict.
     *
     * @param submission a remediation-pass submission
     * @return {@code true} when the submission's kind is this hold's
     */
    public boolean isFor(RemediationSubmission submission) {
        return passKind.equals(kindOf(submission.passLabel()));
    }

    /**
     * Returns the kind of a remediation pass from its description, the key a
     * hold is scoped by: lower-cased, trimmed, with each run of digits replaced
     * by {@code #}, so "Resolve 3 regression test failure(s)" and "Resolve 5
     * regression test failure(s)" are the same kind. Only the first
     * {@link RemediationPass#LABEL_LIMIT} characters count, the part of a label a
     * registered pass keeps. Normalising a kind again leaves it unchanged.
     *
     * @param description the submitter's description of the pass, or {@code null}
     * @return the pass kind; empty when the description is {@code null} or blank
     */
    private static String kindOf(String description) {
        if (description == null) return "";
        return RemediationPass.limitLabel(description).strip().toLowerCase(Locale.ROOT)
                .replaceAll("[0-9]+", "#");
    }

    /**
     * Returns whether any of {@code changedFiles} is one of this hold's paths or
     * lies under one. A path holding a glob character matches every file under
     * the directory before it, which can only release the hold more readily.
     *
     * @param changedFiles repository-relative files changed since the verdict
     * @return {@code true} when a changed file touches a path the verdict named
     */
    public boolean isTouchedBy(Collection<String> changedFiles) {
        for (String file : changedFiles) {
            String changed = normalisePath(file);
            for (String path : paths) {
                String prefix = literalPrefix(path);
                boolean glob = !prefix.equals(path);
                if (glob ? changed.startsWith(prefix)
                        : changed.equals(path) || changed.startsWith(path + "/")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns the part of {@code path} before its first glob character, or the
     * whole path when it has none.
     *
     * @param path a normalised path
     * @return the literal prefix
     */
    private static String literalPrefix(String path) {
        for (int i = 0; i < path.length(); i++) {
            if ("*?[{".indexOf(path.charAt(i)) >= 0) return path.substring(0, i);
        }
        return path;
    }

    /**
     * Returns {@code path} without surrounding blanks, a leading {@code ./} or
     * {@code /}, or a trailing {@code /}.
     *
     * @param path a repository-relative path, or {@code null}
     * @return the normalised path; empty for {@code null} or blank
     */
    static String normalisePath(String path) {
        if (path == null) return "";
        String p = path.strip();
        while (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }
}
