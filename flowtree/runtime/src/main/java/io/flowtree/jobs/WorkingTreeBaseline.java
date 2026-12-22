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

import io.flowtree.git.GitOperations;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The state of each of a {@link GitManagedJob}'s repositories — the primary
 * checkout and every dependent repository — at the moment the job's work
 * started, so the harness can later ask what <em>this</em> job's work changed.
 *
 * <p>A repository's state is the commit {@code HEAD} names together with the
 * fingerprint of its uncommitted changes
 * ({@link GitOperations#fingerprintUncommittedState}). Comparing that state
 * with the repository's state now answers "did the work change this tree?"
 * independently of what the branch already held when the job began. Comparing
 * with the base branch instead answers a different question: a branch that
 * already adds files differs from its base whether or not the job touched it.</p>
 *
 * <p>Every answer fails towards "changed". A repository that was not recorded,
 * or whose state could not be read at either end, reads as changed, because
 * callers use "unchanged" as permission to skip work on the tree.</p>
 *
 * @author Michael Murray
 * @see JobWorkOutcome#recordPreWorkState()
 */
class WorkingTreeBaseline {

    /** The job whose repositories were recorded. */
    private final GitManagedJob job;

    /** Each recorded repository path, mapped to its state, or to {@code null} when that could not be read. */
    private final Map<String, String> states = new LinkedHashMap<>();

    /** Each recorded repository path, mapped to the commit {@code HEAD} named, or to {@code null}. */
    private final Map<String, String> heads = new LinkedHashMap<>();

    /**
     * Creates an empty baseline for {@code job}; see {@link #record}.
     *
     * @param job the job whose repositories are recorded
     */
    private WorkingTreeBaseline(GitManagedJob job) {
        this.job = job;
    }

    /**
     * Records the current state of each repository in {@code repoPaths}.
     *
     * @param job       the job the repositories belong to
     * @param repoPaths the repository working directories; {@code null}
     *                  entries are ignored
     * @return the baseline; never {@code null}
     */
    static WorkingTreeBaseline record(GitManagedJob job, List<String> repoPaths) {
        WorkingTreeBaseline baseline = new WorkingTreeBaseline(job);
        for (String path : repoPaths) {
            if (path == null) continue;
            String head = baseline.currentHead(path);
            baseline.heads.put(path, head);
            baseline.states.put(path, baseline.currentState(path, head));
        }
        return baseline;
    }

    /**
     * Returns the commit {@code HEAD} named in {@code repoPath} when the
     * baseline was recorded.
     *
     * @param repoPath a recorded repository path
     * @return the commit hash, or {@code null} when it was not recorded or
     *         could not be read
     */
    String headOf(String repoPath) {
        return heads.get(repoPath);
    }

    /**
     * Returns whether the repository at {@code repoPath} differs from its
     * recorded state: a different {@code HEAD}, or different uncommitted
     * changes outside scratch space. A path that was not recorded, or whose
     * state could not be read then or now, reads as changed.
     *
     * @param repoPath a repository working directory
     * @return {@code true} unless the repository is provably as it was
     */
    boolean changed(String repoPath) {
        String before = states.get(repoPath);
        if (before == null) return true;
        return !before.equals(currentState(repoPath, currentHead(repoPath)));
    }

    /**
     * Returns every recorded repository that {@link #changed(String) changed}
     * since the baseline, in the order they were recorded.
     *
     * @return the changed repository paths; empty when none changed
     */
    List<String> changedRepositories() {
        List<String> changed = new ArrayList<>();
        for (String path : states.keySet()) {
            if (changed(path)) changed.add(path);
        }
        return Collections.unmodifiableList(changed);
    }

    /**
     * Returns the commit {@code HEAD} names now in {@code repoPath}, or
     * {@code null} when it cannot be read (an unborn branch, an unreadable
     * repository, an interrupted query).
     *
     * @param repoPath the repository working directory
     * @return the {@code HEAD} commit hash, or {@code null}
     */
    String currentHead(String repoPath) {
        try {
            GitOperations.Result head = job.gitOperations(repoPath)
                    .executeForResult("rev-parse", "--verify", "HEAD");
            return head.succeeded() ? head.output().trim() : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Returns the state of {@code repoPath} now: its {@code HEAD} and the
     * fingerprint of its uncommitted changes.
     *
     * @param repoPath the repository working directory
     * @param head     the commit {@code HEAD} names, or {@code null}
     * @return the state, or {@code null} when the working tree cannot be read
     */
    private String currentState(String repoPath, String head) {
        try {
            return (head == null ? "-" : head) + ":"
                    + GitOperations.fingerprintUncommittedState(repoPath);
        } catch (IOException e) {
            job.warn("Could not fingerprint " + repoPath + ": " + e.getMessage());
            return null;
        }
    }
}
