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

package io.flowtree.jobs;

import java.util.List;

/**
 * A dependent repository's base-branch synchronization that conflicted and was
 * left in progress for the agent to resolve: a value read from that
 * repository's {@link BranchSynchronization#getConflictFiles()} and
 * {@link BranchSynchronization#getMergeParent()} for the agent's prompt.
 *
 * <p>{@link GitRepositorySetup} records one of these when merging
 * {@code origin/<base>} into a dependent repository's target branch conflicts,
 * instead of aborting and failing the job. The agent is told which repository
 * and files conflict (through {@link InstructionPromptBuilder}), resolves the
 * markers in place, and {@link GitCommitHandler} produces the merge commit —
 * exactly as it does for a primary-repository conflict. The recorded
 * {@link #mergeParent()} is the commit {@code MERGE_HEAD} names, so the
 * staging guardrails can tell the merge is the harness's own.</p>
 *
 * @param repoPath      the dependent repository's working directory
 * @param remoteBase    the base merged in, such as {@code origin/main}, which need
 *                      not have the name of the job's own base branch
 * @param conflictFiles the files left with conflict markers, in status order
 * @param mergeParent   the base-branch commit merged in (the merge's second parent)
 */
public record DependentMergeConflict(String repoPath, String remoteBase, List<String> conflictFiles,
                                     String mergeParent) {
    /**
     * Makes the conflict record genuinely immutable by taking an unmodifiable
     * copy of the caller-supplied file list, so a caller cannot mutate it through
     * the accessor after construction. A {@code null} list is treated as empty.
     *
     * @param repoPath      the dependent repository's working directory
     * @param remoteBase    the base merged in
     * @param conflictFiles the files left with conflict markers
     * @param mergeParent   the base-branch commit merged in
     */
    public DependentMergeConflict {
        conflictFiles = conflictFiles == null ? List.of() : List.copyOf(conflictFiles);
    }
}
