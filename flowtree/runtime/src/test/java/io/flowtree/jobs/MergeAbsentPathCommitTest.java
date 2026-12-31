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

import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * End-to-end checks, against real git repositories and the production
 * {@link GitCommitHandler} and {@link RepositoryCommitter}, of how a base-branch
 * merge left in progress is committed when the base branch removed files.
 *
 * <p>In every case the target branch first changes {@value #SOURCE} and
 * {@value #TEST}, the base branch removes them, and both sides change
 * {@value #SHARED} incompatibly so the merge is left in progress for the agent.
 * The cases differ in what the target branch did with the removed files
 * afterwards, which decides where they still exist when the job commits:</p>
 * <ul>
 *   <li>removed them too: they exist nowhere, are already in their intended
 *       state, and must not fail the commit of the job's other work;</li>
 *   <li>kept them: the agent resolves the conflict by removing them, which is
 *       staged as a deletion;</li>
 *   <li>a changed file git refuses to stage still fails the commit.</li>
 * </ul>
 *
 * <p>Every assertion reads the committed tree, never the handler's own report
 * alone.</p>
 */
public class MergeAbsentPathCommitTest extends TestSuiteBase {

    /** A source file the base branch removes. */
    private static final String SOURCE = "src/main/java/Legacy.java";

    /** The test of {@link #SOURCE}, which the base branch removes as well. */
    private static final String TEST = "src/test/java/LegacyTest.java";

    /** A file both branches change incompatibly, so the merge conflicts. */
    private static final String SHARED = "shared.txt";

    /** New work the agent writes while resolving the merge. */
    private static final String WORK = "src/main/java/Work.java";

    /** The branch the job commits to. */
    private static final String TARGET = "feature/test";

    /** Temporary parent of every repository a test creates. */
    private Path root;

    /** Recreates {@link #root} for each test. */
    @Before
    public void setUp() throws IOException {
        root = Files.createTempDirectory("merge-absent-path");
    }

    /** Recursively deletes the temporary repositories after each test. */
    @After
    public void tearDown() throws IOException {
        if (root != null && Files.exists(root)) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder())
                        .forEach(p -> { try { Files.delete(p); } catch (IOException ignored) { } });
            }
        }
    }

    /**
     * The target branch changed the files and later removed them, and the base
     * branch removed them too. After the merge they are in none of the working
     * tree, the index, {@code HEAD} and {@code MERGE_HEAD}: already in their
     * intended state. The merge and the agent's other work are committed and
     * nothing is reported as skipped.
     */
    @Test(timeout = 60000)
    public void filesBothSidesRemovedDoNotFailTheCommit() throws Exception {
        Path repo = repository("primary", true);
        startConflictedMerge(repo);
        resolveAndAddWork(repo);
        assertAbsentEverywhere(repo, SOURCE);

        CodingAgentJob job = newJob(repo);
        assertFalse("a path that exists nowhere is not a staging candidate",
                job.previewStaging().getStagedFiles().contains(SOURCE));
        GitCommitHandler handler = new GitCommitHandler(job);
        handler.handle(true);

        assertMergeCommittedWithWork(repo);
        assertTrue("nothing was rejected: " + handler.getSkippedFiles(),
                handler.getSkippedFiles().isEmpty());
        assertFalse(handler.getStagedFiles().contains(SOURCE));
        assertFalse(handler.getStagedFiles().contains(TEST));
    }

    /**
     * The same history committed through a {@link RepositoryCommitter} for a
     * repository other than the job's working directory, which is how a
     * dependent repository's merge is committed.
     */
    @Test(timeout = 60000)
    public void filesBothSidesRemovedDoNotFailADependentCommit() throws Exception {
        Path primary = repository("primary", true);
        Path dependent = repository("dependent", true);
        String mergeParent = startConflictedMerge(dependent);
        resolveAndAddWork(dependent);

        CodingAgentJob job = newJob(primary);
        RepositoryCommitter committer = new RepositoryCommitter(job, dependent.toString(),
                FileStagingConfig.forJob(job, mergeParent), FlowtreeArtifacts.COMMIT_WHITELIST);
        committer.stageAndCommit();

        assertMergeCommittedWithWork(dependent);
        assertTrue("nothing was rejected: " + committer.getSkippedFiles(),
                committer.getSkippedFiles().isEmpty());
    }

    /**
     * The target branch kept its changed files, so the base branch's removal
     * conflicts. The agent resolves it by removing them: they are still in
     * {@code HEAD}, so the removal is staged as a deletion and committed.
     */
    @Test(timeout = 60000)
    public void removalResolvingAModifyDeleteConflictIsCommitted() throws Exception {
        Path repo = repository("primary", false);
        startConflictedMerge(repo);
        git(repo, "rm", "--quiet", "--", SOURCE, TEST);
        resolveAndAddWork(repo);

        GitCommitHandler handler = new GitCommitHandler(newJob(repo));
        handler.handle(true);

        assertMergeCommittedWithWork(repo);
        assertTrue("the deletion must be staged: " + handler.getStagedFiles(),
                handler.getStagedFiles().contains(SOURCE));
    }

    /**
     * A changed file git refuses to stage still fails the commit while the
     * base branch's removals are being merged. A pre-existing
     * {@code .git/index.lock} makes every index write fail while read-only
     * queries still succeed, so the file is found, approved and then cannot
     * be staged.
     */
    @Test(timeout = 60000)
    public void changedFileThatCannotBeStagedStillFailsTheCommit() throws Exception {
        Path repo = repository("primary", true);
        startConflictedMerge(repo);
        resolveAndAddWork(repo);
        String before = git(repo, "rev-parse", "HEAD").trim();
        Path lock = repo.resolve(".git").resolve("index.lock");
        Files.writeString(lock, "", StandardCharsets.UTF_8);

        try {
            new GitCommitHandler(newJob(repo)).handle(true);
            fail("an approved file that cannot be staged must fail the commit");
        } catch (RuntimeException expected) {
            assertTrue(expected.getMessage(),
                    expected.getMessage().contains("could not be added to the index")
                            && expected.getMessage().contains(WORK));
            assertFalse("the failure must not blame a path that exists nowhere: " + expected.getMessage(),
                    expected.getMessage().contains(SOURCE));
        } finally {
            Files.deleteIfExists(lock);
        }
        Assert.assertEquals("nothing may be committed", before, git(repo, "rev-parse", "HEAD").trim());
    }

    // -- Helpers --------------------------------------------------------------

    /**
     * Creates a repository whose {@code master} holds {@link #SOURCE},
     * {@link #TEST} and {@link #SHARED}, and whose {@link #TARGET} branch
     * changes the first two and {@link #SHARED}. When {@code branchRemoves}
     * holds, the target branch then removes the first two as well. {@code
     * master} then removes them and changes {@link #SHARED} incompatibly. The
     * repository is left on {@link #TARGET}.
     *
     * @param name          the repository's directory name under {@link #root}
     * @param branchRemoves whether the target branch removes the files too
     * @return the repository's working directory
     */
    private Path repository(String name, boolean branchRemoves) throws IOException, InterruptedException {
        Path repo = Files.createDirectory(root.resolve(name));
        git(repo, "init", "--quiet", "--initial-branch=master");
        git(repo, "config", "user.email", "merge-test@example.com");
        git(repo, "config", "user.name", "Merge Test");
        git(repo, "config", "commit.gpgsign", "false");
        write(repo, SOURCE, "class Legacy { }\n");
        write(repo, TEST, "class LegacyTest { }\n");
        write(repo, SHARED, "base\n");
        commitAll(repo, "initial");

        git(repo, "checkout", "--quiet", "-b", TARGET);
        write(repo, SOURCE, "class Legacy { int changed; }\n");
        write(repo, TEST, "class LegacyTest { int changed; }\n");
        commitAll(repo, "branch changes the legacy class");
        if (branchRemoves) {
            git(repo, "rm", "--quiet", "--", SOURCE, TEST);
            commitAll(repo, "branch removes the legacy class");
        }
        write(repo, SHARED, "branch\n");
        commitAll(repo, "branch shared change");

        git(repo, "checkout", "--quiet", "master");
        git(repo, "rm", "--quiet", "--", SOURCE, TEST);
        write(repo, SHARED, "master\n");
        commitAll(repo, "base removes the legacy class");
        git(repo, "checkout", "--quiet", TARGET);
        return repo;
    }

    /**
     * Brings {@link #TARGET} up to date with {@code master} by merging it,
     * leaving the conflict in progress for the agent as the harness does.
     *
     * @param repo the repository
     * @return the merged commit
     */
    private String startConflictedMerge(Path repo) throws IOException, InterruptedException {
        String mergeParent = git(repo, "rev-parse", "master").trim();
        runGit(repo, "merge", "--no-edit", "master");
        assertFalse("the merge must be left in progress",
                runGit(repo, "rev-parse", "--verify", "--quiet", "MERGE_HEAD").output.isBlank());
        return mergeParent;
    }

    /** Resolves the {@link #SHARED} conflict and writes {@link #WORK}, as an agent would. */
    private void resolveAndAddWork(Path repo) throws IOException, InterruptedException {
        write(repo, SHARED, "branch and master\n");
        git(repo, "add", SHARED);
        write(repo, WORK, "class Work { }\n");
    }

    /** Asserts that {@code path} is in none of the working tree, index, {@code HEAD} and {@code MERGE_HEAD}. */
    private void assertAbsentEverywhere(Path repo, String path) throws IOException, InterruptedException {
        assertFalse(Files.exists(repo.resolve(path)));
        assertTrue(runGit(repo, "ls-files", "--error-unmatch", "--", path).exit != 0);
        assertTrue(runGit(repo, "cat-file", "-e", "HEAD:" + path).exit != 0);
        assertTrue(runGit(repo, "cat-file", "-e", "MERGE_HEAD:" + path).exit != 0);
    }

    /**
     * Asserts that {@code HEAD} is a two-parent merge commit carrying the
     * resolution and {@link #WORK}, without the removed files, and that no
     * merge is left in progress.
     */
    private void assertMergeCommittedWithWork(Path repo) throws IOException, InterruptedException {
        Assert.assertEquals("the merge commit must have two parents",
                3, git(repo, "rev-list", "--parents", "-n", "1", "HEAD").trim().split(" ").length);
        Assert.assertEquals("branch and master\n", committed(repo, SHARED));
        Assert.assertEquals("class Work { }\n", committed(repo, WORK));
        assertNull(committed(repo, SOURCE));
        assertNull(committed(repo, TEST));
        assertTrue("no merge may be left in progress",
                runGit(repo, "rev-parse", "--verify", "--quiet", "MERGE_HEAD").exit != 0);
    }

    /** Builds a job bound to {@code repo}, with pushing disabled. */
    private CodingAgentJob newJob(Path repo) {
        CodingAgentJob job = new CodingAgentJob("merge-absent-path-test", "commit merged work");
        job.setWorkingDirectory(repo.toString());
        job.setTargetBranch(TARGET);
        job.setBaseBranch("master");
        job.setCreateBranchIfMissing(false);
        job.setPushToOrigin(false);
        job.setGitUserName("Merge Test");
        job.setGitUserEmail("merge-test@example.com");
        return job;
    }

    /** Returns {@code path}'s content in {@code HEAD}, or {@code null} if absent. */
    private String committed(Path repo, String path) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("git", "show", "HEAD:" + path)
                .directory(repo.toFile()).redirectErrorStream(false).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return p.waitFor() == 0 ? out : null;
    }

    /** Stages everything and commits it. */
    private void commitAll(Path repo, String message) throws IOException, InterruptedException {
        git(repo, "add", "-A");
        git(repo, "commit", "--quiet", "-m", message);
    }

    /** Writes {@code content} to {@code relativePath} under {@code repo}, creating parents. */
    private void write(Path repo, String relativePath, String content) throws IOException {
        Path p = repo.resolve(relativePath);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
    }

    /** Runs git in {@code repo}, failing the test if it exits non-zero, and returns its output. */
    private String git(Path repo, String... args) throws IOException, InterruptedException {
        ProcessResult result = runGit(repo, args);
        if (result.exit != 0) {
            throw new IOException("git " + String.join(" ", args) + " failed: " + result.output);
        }
        return result.output;
    }

    /** Runs git in {@code repo} and returns its exit code and combined output. */
    private ProcessResult runGit(Path repo, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new ProcessResult(p.waitFor(), out);
    }

    /** The exit code and output of one git invocation. */
    private record ProcessResult(int exit, String output) { }
}
