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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A checked-out branch that is not an ancestor of its base, compared with that
 * base by content: the branch left over from an earlier round of work on a
 * reused workstream, which {@link GitRepositorySetup} must either continue from
 * the base or keep.
 *
 * <p>Ancestry alone cannot say whether such a branch holds anything the base
 * lacks. A pull request merged by squash, or a change cherry-picked onto the
 * base, puts the branch's work into the base under different commits. What can
 * be shown is this: the branch's whole change since its merge-base with the
 * base — one patch — applies <em>in reverse</em> to a tree exactly when that
 * tree already contains every line the branch added and lacks every line it
 * removed. When it applies in reverse to the base's head, or to a base commit
 * since the merge-base that touched the same paths (the commit where the work
 * landed, before later base commits edited those files again), the work is in
 * the base and nothing on the branch is missing from it. Anything else — a
 * change the base made differently, or never made — is a real difference.</p>
 *
 * <p>The checks run in a temporary index, so the repository's own index and
 * working tree are not touched.</p>
 */
class LeftoverBranch {

    /** Most base commits examined as the place the branch's work may have landed. */
    static final int MAX_LANDING_CANDIDATES = 200;

    /** Most of the branch's own commits named when describing it. */
    static final int MAX_LISTED_COMMITS = 20;

    /** Git operations bound to the repository whose {@code HEAD} is the branch. */
    private final GitOperations git;

    /** The repository's working directory, for the temporary-index operations. */
    private final String repoPath;

    /** The base the branch is compared with, such as {@code origin/master}. */
    private final String base;

    /**
     * Creates the comparison of the checked-out branch with {@code base}.
     *
     * @param git      git operations bound to the repository
     * @param repoPath the repository's working directory
     * @param base     the base revision
     */
    LeftoverBranch(GitOperations git, String repoPath, String base) {
        this.git = git;
        this.repoPath = repoPath;
        this.base = base;
    }

    /**
     * Returns whether every change the branch makes since its merge-base with
     * the base is already in the base; see the class documentation. A branch
     * with no merge-base, or whose patch cannot be produced, is not shown to be
     * contained, so it is kept.
     *
     * @return {@code true} only when containment is shown
     * @throws IOException if git cannot be run or a temporary file cannot be written
     * @throws InterruptedException if a git command is interrupted
     */
    boolean isContainedInBase() throws IOException, InterruptedException {
        GitOperations.Result mergeBase = git.executeForStdout("merge-base", "HEAD", base);
        if (!mergeBase.succeeded() || mergeBase.output().isBlank()) return false;
        String fork = mergeBase.output().trim();

        Path patch = Files.createTempFile("flowtree-leftover", ".patch");
        try {
            if (!git.executeForResult("diff", "--binary", "--no-renames",
                    "--output=" + patch.toAbsolutePath(), fork, "HEAD").succeeded()) {
                return false;
            }
            if (Files.size(patch) == 0) return true;
            for (String candidate : landingCandidates(fork)) {
                if (appliesInReverse(candidate, patch)) return true;
            }
            return false;
        } finally {
            Files.deleteIfExists(patch);
        }
    }

    /**
     * Returns whether the branch already continues from the base: {@code HEAD}
     * contains the base and has exactly the base's tree. Such a branch is
     * neither behind its base nor carrying anything the base lacks — the shape
     * a branch has right after {@link GitRepositorySetup} continued it from the
     * base, including when that continuation was never published because the
     * job changed nothing — so continuing it from the base again would only
     * stack another commit with the same content on top of it.
     *
     * @return {@code true} when {@code HEAD} contains the base and has its tree
     * @throws IOException if git cannot be run
     * @throws InterruptedException if a git command is interrupted
     */
    boolean continuesBase() throws IOException, InterruptedException {
        if (!git.executeForResult("merge-base", "--is-ancestor", base, "HEAD").succeeded()) return false;
        GitOperations.Result head = git.executeForStdout("rev-parse", "HEAD^{tree}");
        GitOperations.Result baseTree = git.executeForStdout("rev-parse", base + "^{tree}");
        return head.succeeded() && baseTree.succeeded()
                && head.output().trim().equals(baseTree.output().trim());
    }

    /**
     * Returns the branch's own commits that are not in the base, newest first,
     * each as its abbreviated hash and subject, at most
     * {@link #MAX_LISTED_COMMITS} of them.
     *
     * @return the commits, empty when git cannot list them
     * @throws IOException if git cannot be run
     * @throws InterruptedException if a git command is interrupted
     */
    List<String> commitsNotInBase() throws IOException, InterruptedException {
        GitOperations.Result log = git.executeForStdout("log", "--no-merges",
                "--max-count=" + MAX_LISTED_COMMITS, "--format=%h %s", base + "..HEAD");
        return log.succeeded() ? log.output().lines().filter(l -> !l.isBlank()).toList() : List.of();
    }

    /**
     * Returns the base revisions the branch's work may have landed in: the
     * base's head, then each base commit since {@code fork} that touched a path
     * the branch changed, newest first.
     *
     * @param fork the merge-base of the branch and the base
     * @return the candidate revisions
     * @throws IOException if git cannot be run
     * @throws InterruptedException if a git command is interrupted
     */
    private List<String> landingCandidates(String fork) throws IOException, InterruptedException {
        List<String> candidates = new ArrayList<>();
        candidates.add(base);
        GitOperations.Result paths = git.executeForStdout("diff", "--name-only", "--no-renames", "-z",
                fork, "HEAD");
        if (!paths.succeeded()) return candidates;
        List<String> args = new ArrayList<>(List.of("rev-list",
                "--max-count=" + MAX_LANDING_CANDIDATES, fork + ".." + base, "--"));
        for (String path : paths.output().split("\0")) {
            if (!path.isEmpty()) args.add(path);
        }
        GitOperations.Result commits = git.executeForStdout(args.toArray(new String[0]));
        if (commits.succeeded()) {
            commits.output().lines().filter(l -> !l.isBlank()).forEach(candidates::add);
        }
        return candidates;
    }

    /**
     * Returns whether {@code patch} applies in reverse, exactly, to the tree of
     * {@code revision}, checked in a temporary index.
     *
     * @param revision the revision whose tree is tested
     * @param patch    the branch's patch
     * @return {@code true} when the reverse application succeeds
     * @throws IOException if git cannot be run or the temporary index cannot be made
     * @throws InterruptedException if a git command is interrupted
     */
    private boolean appliesInReverse(String revision, Path patch) throws IOException, InterruptedException {
        Path index = Files.createTempFile("flowtree-leftover", ".index");
        Files.delete(index);
        try {
            GitOperations scratch = new GitOperations(repoPath, null);
            scratch.setEnvironmentVariable("GIT_INDEX_FILE", index.toAbsolutePath().toString());
            return scratch.executeForResult("read-tree", revision).succeeded()
                    && scratch.executeForResult("apply", "--cached", "--check", "-R",
                            patch.toAbsolutePath().toString()).succeeded();
        } finally {
            Files.deleteIfExists(index);
        }
    }
}
