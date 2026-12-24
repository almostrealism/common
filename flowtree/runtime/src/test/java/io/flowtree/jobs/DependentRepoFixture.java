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
import org.junit.Assert;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Real local repositories for a job with one dependent repository: a primary
 * clone that is the job's working directory, and for the dependent repository
 * a bare {@code origin}, the job's clone beside the primary one, and a second
 * clone that advances the base branch out of band. Closing it deletes them.
 */
final class DependentRepoFixture implements AutoCloseable {

    /** The branch the job targets in every repository. */
    static final String TARGET = "feature/dependent-change";

    /** Clone URL whose repository name ("dep") matches the dependent clone's directory. */
    static final String DEP_URL = "https://example.com/dep.git";

    /** Identity every commit is authored under. */
    private static final String IDENTITY = "Fixture Identity";

    /** Temporary directory holding every repository. */
    final Path root;

    /** The primary repository's clone: the job's working directory. */
    final Path working;

    /** The dependent repository's {@code origin}. */
    final Path depBare;

    /** The job's clone of the dependent repository. */
    final Path depClone;

    /** A second clone of the dependent repository that advances its base out of band. */
    final Path depPublisher;

    /**
     * Records the repositories' locations.
     *
     * @param root the directory holding them
     */
    private DependentRepoFixture(Path root) {
        this.root = root;
        this.working = root.resolve("working");
        this.depBare = root.resolve("dep.git");
        this.depClone = root.resolve("dep");
        this.depPublisher = root.resolve("dep-publisher");
    }

    /**
     * Creates the repositories, each origin seeded with one commit on
     * {@code master}.
     *
     * @param prefix the temporary directory's name prefix
     * @return the fixture
     */
    static DependentRepoFixture create(String prefix) throws IOException, InterruptedException {
        DependentRepoFixture fixture = new DependentRepoFixture(Files.createTempDirectory(prefix));
        fixture.seed("working");
        fixture.seed("dep");
        fixture.cloneOf(fixture.depBare, fixture.depPublisher);
        return fixture;
    }

    /**
     * Seeds {@code <name>.git} with a {@code README.md} commit on {@code master}
     * and clones it to {@code <name>}.
     */
    private void seed(String name) throws IOException, InterruptedException {
        Path bare = root.resolve(name + ".git");
        git(root, "init", "-q", "--bare", "--initial-branch=master", bare.toString());
        Path seed = root.resolve(name + "-seed");
        cloneOf(bare, seed);
        git(seed, "symbolic-ref", "HEAD", "refs/heads/master");
        commitFile(seed, "README.md", "seed\n", "seed");
        git(seed, "push", "-q", "origin", "master");
        cloneOf(bare, root.resolve(name));
    }

    /** Clones {@code origin} to {@code clone} and gives the clone a committable identity. */
    private void cloneOf(Path origin, Path clone) throws IOException, InterruptedException {
        git(root, "clone", "-q", origin.toString(), clone.toString());
        for (String[] setting : new String[][] {
                {"user.name", IDENTITY}, {"user.email", "fixture@example.com"},
                {"commit.gpgsign", "false"}}) {
            git(clone, "config", setting[0], setting[1]);
        }
    }

    /**
     * Returns a setup for the job, its dependent repository cloned, whose
     * dependent branch's pull request is reported as {@code state}.
     *
     * @param state the pull-request state to report
     * @return the setup, ready for {@link GitRepositorySetup#prepareDependentReposBranches()}
     */
    GitRepositorySetup preparedSetup(PullRequestDetector.BranchPullRequestState state)
            throws IOException, InterruptedException {
        GitRepositorySetup setup = new GitRepositorySetup(job());
        setup.setBranchStateResolver((url, branch) -> state);
        setup.prepareDependentRepos();
        Assert.assertEquals(List.of(depClone.toString()), setup.getDependentRepoPaths());
        return setup;
    }

    /**
     * Returns a job that works in {@link #working} on {@link #TARGET} with the
     * dependent repository, pushing to {@code origin}.
     *
     * @return the job
     */
    ScriptedAgentJob job() {
        ScriptedAgentJob job = new ScriptedAgentJob();
        job.setWorkingDirectory(working.toString());
        job.setTargetBranch(TARGET);
        job.setBaseBranch("master");
        job.setGitUserName(IDENTITY);
        job.setGitUserEmail("fixture@example.com");
        job.setPushToOrigin(true);
        job.setDependentRepos(List.of(DEP_URL));
        return job;
    }

    /** Writes {@code content} to {@code file} in {@code dir}. */
    void write(Path dir, String file, String content) throws IOException {
        Path path = dir.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    /** Writes {@code file} in {@code dir}, stages it and commits it with {@code message}. */
    void commitFile(Path dir, String file, String content, String message)
            throws IOException, InterruptedException {
        write(dir, file, content);
        git(dir, "add", file);
        git(dir, "commit", "-q", "-m", message);
    }

    /** Returns the full hash of {@code HEAD} in {@code dir}. */
    String head(Path dir) throws IOException, InterruptedException {
        return git(dir, "rev-parse", "HEAD").trim();
    }

    /** Returns whether {@code ancestor} is an ancestor of (or equal to) {@code descendant} in {@code dir}. */
    boolean isAncestor(Path dir, String ancestor, String descendant) throws IOException, InterruptedException {
        return run(dir, "merge-base", "--is-ancestor", ancestor, descendant).exitCode() == 0;
    }

    /** Runs git in {@code dir}, failing the test when it exits non-zero, and returns its output. */
    String git(Path dir, String... args) throws IOException, InterruptedException {
        GitOperations.Result result = run(dir, args);
        Assert.assertEquals("git " + String.join(" ", args) + ": " + result.output(),
                0, result.exitCode());
        return result.output();
    }

    /** Runs git in {@code dir} and returns its result whatever the exit code. */
    GitOperations.Result run(Path dir, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(GitOperations.resolveGitCommand());
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
        GitOperations.augmentPath(builder);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new GitOperations.Result(List.of(args), process.waitFor(), output);
    }

    /** Deletes every repository. */
    @Override
    public void close() throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    /**
     * A coding job whose push-conflict session is played by the test: it
     * counts the conflicts that reached the push and resolves each file to the
     * local side, without staging it, as the push-conflict prompt instructs.
     */
    static final class ScriptedAgentJob extends CodingAgentJob {

        /** Number of push reconciliations that conflicted. */
        int pushConflicts;

        /** Creates the job. */
        ScriptedAgentJob() {
            super("leftover-branch-job", "publish work on a reused workstream");
        }

        /**
         * Counts the conflict and resolves each file to the local side.
         *
         * @param repoPath        the conflicted repository
         * @param conflictedFiles its conflicted files
         * @return {@code true}: the markers are gone
         */
        @Override
        protected boolean onPushConflict(String repoPath, List<String> conflictedFiles) {
            pushConflicts++;
            try {
                for (String file : conflictedFiles) {
                    String ours = gitOperations(repoPath).executeWithOutput("show", ":2:" + file);
                    Files.writeString(Path.of(repoPath, file), ours, StandardCharsets.UTF_8);
                }
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return true;
        }
    }
}
