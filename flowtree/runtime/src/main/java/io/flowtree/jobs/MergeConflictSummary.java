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
 * An immutable summary of the base-branch merge conflicts a repository setup
 * left in progress for the agent to resolve: whether the primary repository
 * conflicted and which of its files, together with each dependent repository
 * whose synchronization conflicted.
 *
 * <p>This is the public, setup-independent value that
 * {@link GitRepositorySetup#mergeConflictSummary()} produces and
 * {@link InstructionPromptBuilder#setMergeConflicts(MergeConflictSummary)}
 * consumes, so the prompt builder describes what the setup recorded without
 * depending on the setup class itself.</p>
 *
 * @param primaryConflict      whether the primary repository's base-branch
 *                             synchronization conflicted
 * @param primaryConflictFiles the primary repository's conflicted files, in
 *                             status order (empty when none)
 * @param dependentConflicts   the dependent repositories whose synchronization
 *                             conflicted (empty when none)
 * @param dependentLeftovers   the dependent repositories whose branch carries an
 *                             earlier round's commits the base does not have
 *                             (empty when none)
 */
public record MergeConflictSummary(boolean primaryConflict, List<String> primaryConflictFiles,
                                   List<DependentMergeConflict> dependentConflicts,
                                   List<DependentLeftoverWork> dependentLeftovers) {
    /**
     * Makes the summary genuinely immutable by taking unmodifiable copies of the
     * caller-supplied lists, so a caller cannot mutate the recorded conflicts
     * through the accessors after construction. A {@code null} list is treated as
     * empty.
     *
     * @param primaryConflict      whether the primary repository's base-branch
     *                             synchronization conflicted
     * @param primaryConflictFiles the primary repository's conflicted files
     * @param dependentConflicts   the dependent repositories whose synchronization conflicted
     * @param dependentLeftovers   the dependent repositories carrying an earlier round's commits
     */
    public MergeConflictSummary {
        primaryConflictFiles = primaryConflictFiles == null
                ? List.of() : List.copyOf(primaryConflictFiles);
        dependentConflicts = dependentConflicts == null
                ? List.of() : List.copyOf(dependentConflicts);
        dependentLeftovers = dependentLeftovers == null
                ? List.of() : List.copyOf(dependentLeftovers);
    }

    /**
     * Creates a summary with no dependent leftover work.
     *
     * @param primaryConflict      whether the primary repository's synchronization conflicted
     * @param primaryConflictFiles the primary repository's conflicted files
     * @param dependentConflicts   the dependent repositories whose synchronization conflicted
     */
    public MergeConflictSummary(boolean primaryConflict, List<String> primaryConflictFiles,
                                List<DependentMergeConflict> dependentConflicts) {
        this(primaryConflict, primaryConflictFiles, dependentConflicts, null);
    }
}
