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
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The framework's agent-protection tooling — the scripts in
 * {@value #DIRECTORY} and the other programs the harness runs to judge a
 * job's changes — as a job reaches them in the repositories checked out
 * beside the one it changes.
 *
 * <h2>Why the tooling can live in another repository</h2>
 * <p>Two harness checks that run under a job's per-job test lock execute
 * scripts the framework keeps in {@value #DIRECTORY}: {@link TestHidingAudit}
 * runs {@code detect-test-hiding.sh} before a commit, and the method-level
 * staging check runs {@code test-method-lines.awk}. The new-type audit, which
 * runs for every job, executes the framework's type-equivalence search,
 * {@code .claude/hooks/lib/type_equivalence.py}. In the framework's own
 * repository those programs are part of the tree being changed, and each check
 * reads them from there. A consumer repository that builds on the framework
 * does not carry them: without another source its test-hiding audit is
 * skipped, its staging check blocks every edited test file in full, and its
 * new-type audit examines nothing. Such a job usually has the framework cloned
 * beside its own checkout — every reusable QA round registers the framework as
 * its workstream's dependent repository — and the checks read the programs
 * from that checkout instead: {@link #read} for a script in
 * {@value #DIRECTORY}, {@link #readFile} for any other repository-relative
 * path. The checks consult this class only when the repository being changed
 * lacks a program, so a job in the framework's own repository behaves exactly
 * as it does without it.</p>
 *
 * <h2>A revision outside the branch's control</h2>
 * <p>A program is read from the merge-base of {@code origin/<baseBranch>} and
 * {@code HEAD} in the first repository whose merge-base carries it, never from
 * that repository's working tree or branch head. A dependent checkout sits on
 * the job's own branch, which the agent can edit and commit to; a check that
 * ran the checkout's current copy would let the agent rewrite the rule it is
 * judged by. The merge-base is a revision no commit on that branch can change
 * — the same rule the method-level staging check applies to the repository it
 * judges.</p>
 *
 * @author Michael Murray
 */
public final class AgentProtectionTooling {

    /** Directory, relative to a repository root, that holds the agent-protection scripts. */
    public static final String DIRECTORY = "tools/ci/agent-protection/";

    /** Validates that resolved merge-base output looks like a git object id. */
    private static final Pattern SHA_PATTERN = Pattern.compile("^[0-9a-fA-F]{7,40}$");

    /** Repository roots consulted in order: the checkouts beside the repository being changed. */
    private final List<String> repositories;

    /** The base branch whose merge-base with {@code HEAD} each repository is read at. */
    private final String baseBranch;

    /**
     * Creates the tooling found in {@code repositories}, each read at its
     * merge-base with {@code origin/<baseBranch>}.
     *
     * @param repositories the repository roots to consult, in order (for a
     *                     job, its dependent checkouts); {@code null} or empty
     *                     consults none, so {@link #read} and
     *                     {@link #readFile} always return {@code null}
     * @param baseBranch   the base branch the merge-base is taken against,
     *                     the job's own base branch
     */
    public AgentProtectionTooling(List<String> repositories, String baseBranch) {
        this.repositories = repositories != null ? List.copyOf(repositories) : Collections.emptyList();
        this.baseBranch = baseBranch;
    }

    /**
     * Returns the content of {@code script} in {@value #DIRECTORY}, read as
     * {@link #readFile} reads any repository-relative path.
     *
     * @param script the script's file name within {@value #DIRECTORY}, e.g.
     *               {@code "detect-test-hiding.sh"}
     * @param logger sink that records which repository supplied the script
     * @return the script's content, or {@code null} when no repository carries
     *         it at its merge-base
     * @throws IOException          if a git process cannot be started
     * @throws InterruptedException if interrupted while waiting for git
     */
    public String read(String script, ConsoleFeatures logger) throws IOException, InterruptedException {
        return readFile(DIRECTORY + script, logger);
    }

    /**
     * Returns the content of the file at {@code path}, relative to a
     * repository root, at the merge-base of each repository's base ref (see
     * {@link #resolveBaseRef}) and {@code HEAD}, from the first repository
     * whose merge-base carries it.
     *
     * <p>A repository that is not a directory on disk, whose merge-base cannot
     * be resolved (see {@link #resolveBaseRef}), or whose merge-base does not
     * carry the file, is passed over for the next one.</p>
     *
     * @param path   the file's path relative to a repository root, e.g.
     *               {@code ".claude/hooks/lib/type_equivalence.py"}
     * @param logger sink that records which repository supplied the file
     * @return the file's content, or {@code null} when no repository carries
     *         it at its merge-base
     * @throws IOException          if a git process cannot be started
     * @throws InterruptedException if interrupted while waiting for git
     */
    public String readFile(String path, ConsoleFeatures logger) throws IOException, InterruptedException {
        for (String repository : repositories) {
            if (!Files.isDirectory(Path.of(repository))) {
                continue;
            }

            GitOperations git = new GitOperations(repository, null);
            String baseRef = resolveBaseRef(git);
            if (baseRef == null) {
                continue;
            }

            GitOperations.Result mergeBase = git.executeForStdout("merge-base", baseRef, "HEAD");
            String commit = mergeBase.output().trim();
            if (!mergeBase.succeeded() || !SHA_PATTERN.matcher(commit).matches()) {
                continue;
            }

            GitOperations.Result content = git.executeForStdout("show", commit + ":" + path);
            if (content.succeeded()) {
                logger.log("Read " + path + " from " + repository + " at merge-base " + commit);
                return content.output();
            }
        }
        return null;
    }

    /**
     * Resolves the ref whose merge-base with {@code HEAD} a repository is read
     * at.
     *
     * <p>The judged repository's {@link #baseBranch} is preferred, so a
     * repository that shares its base-branch name (the framework's own
     * repository, or a consumer whose default branch matches the framework's)
     * is read exactly as before. When the repository does not carry that
     * branch — a framework checkout whose default branch differs from the
     * consumer's base branch, for example {@code master} beside a consumer on
     * {@code main} — its own default branch, named by
     * {@code refs/remotes/origin/HEAD}, is used instead. The lookup therefore
     * does not assume the judged repository and the checkout beside it share a
     * branch name; without that fallback a mismatch would silently skip the
     * audit and block every edited test file whole-file.</p>
     *
     * @param git git operations bound to the repository
     * @return the ref to take the merge-base against (e.g. {@code "origin/master"}),
     *         or {@code null} when neither the base branch nor a default branch
     *         can be resolved in this repository
     * @throws IOException          if a git process cannot be started
     * @throws InterruptedException if interrupted while waiting for git
     */
    private String resolveBaseRef(GitOperations git) throws IOException, InterruptedException {
        if (baseBranch != null && !baseBranch.isEmpty()) {
            GitOperations.Result preferred = git.executeForStdout(
                    "rev-parse", "--verify", "--quiet", "origin/" + baseBranch);
            if (preferred.succeeded() && SHA_PATTERN.matcher(preferred.output().trim()).matches()) {
                return "origin/" + baseBranch;
            }
        }

        GitOperations.Result head = git.executeForStdout(
                "symbolic-ref", "--short", "refs/remotes/origin/HEAD");
        String ref = head.output().trim();
        if (head.succeeded() && !ref.isEmpty()) {
            return ref;
        }
        return null;
    }
}
