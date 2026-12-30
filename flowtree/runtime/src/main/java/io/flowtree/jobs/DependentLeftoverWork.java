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
 * A dependent repository whose same-named branch, left from an earlier round of
 * work whose pull request is no longer open, carries commits its base does not
 * have. {@link GitRepositorySetup} keeps such a branch rather than discarding
 * its work, merges the base into it, and records one of these so the agent is
 * told, before it starts, that those commits will be published with its own
 * work — and can bring a file the base has since changed differently into line
 * with the base. See {@link InstructionPromptBuilder#setMergeConflicts(MergeConflictSummary)}.
 *
 * @param repoPath         the dependent repository's working directory
 * @param remoteBase       the base the branch is kept up to date with, such as
 *                         {@code origin/main}, which need not have the name of
 *                         the job's own base branch
 * @param pullRequestState the state of the branch's pull request, such as {@code CLOSED}
 * @param commits          the branch's commits not in the base, newest first, each as
 *                         an abbreviated hash and subject
 */
public record DependentLeftoverWork(String repoPath, String remoteBase, String pullRequestState,
                                    List<String> commits) {
    /**
     * Takes an unmodifiable copy of {@code commits}; {@code null} is treated as empty.
     *
     * @param repoPath         the dependent repository's working directory
     * @param remoteBase       the base the branch is kept up to date with
     * @param pullRequestState the state of the branch's pull request
     * @param commits          the branch's commits not in the base
     */
    public DependentLeftoverWork {
        commits = commits == null ? List.of() : List.copyOf(commits);
    }
}
