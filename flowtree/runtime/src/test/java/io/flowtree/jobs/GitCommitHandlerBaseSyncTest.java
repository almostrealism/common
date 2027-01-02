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
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Covers the cure of a remediation job whose agent found the work already done
 * on the base branch: the harness's own clean merge of the base branch, made
 * before the agent ran, is pushed when the agent committed nothing, so the pull
 * request gets a head that carries the fix and CI runs on it. Any other block,
 * or a head the agent moved, publishes nothing this way.
 */
public class GitCommitHandlerBaseSyncTest extends TestSuiteBase {

    /** The branch under remediation. */
    private static final String BRANCH = "feature/fix";

    /** Temporary parent directory of the repositories. */
    private Path root;

    /** The bare repository standing in for {@code origin}. */
    private Path bare;

    /** The job's working clone. */
    private Path working;

    /**
     * Builds an origin whose {@code master} gained a commit after
     * {@link #BRANCH} was cut from it, and a working clone.
     */
    @Before
    public void setUp() throws IOException, InterruptedException {
        root = Files.createTempDirectory("base-sync-publish");
        bare = root.resolve("origin.git");
        git(root, "init", "-q", "--bare", "--initial-branch=master", bare.toString());
        Path seed = Files.createDirectory(root.resolve("seed"));
        git(seed, "init", "-q", "--initial-branch=master");
        identity(seed);
        Files.writeString(seed.resolve("README.md"), "seed\n", StandardCharsets.UTF_8);
        git(seed, "add", "README.md");
        git(seed, "commit", "-q", "-m", "seed");
        git(seed, "checkout", "-q", "-b", BRANCH);
        Files.writeString(seed.resolve("feature.txt"), "feature\n", StandardCharsets.UTF_8);
        git(seed, "add", "feature.txt");
        git(seed, "commit", "-q", "-m", "feature");
        git(seed, "checkout", "-q", "master");
        Files.writeString(seed.resolve("fix.txt"), "the fix\n", StandardCharsets.UTF_8);
        git(seed, "add", "fix.txt");
        git(seed, "commit", "-q", "-m", "fix on master");
        git(seed, "remote", "add", "origin", bare.toString());
        git(seed, "push", "-q", "origin", "master", BRANCH);
        working = root.resolve("working");
        git(root, "clone", "-q", bare.toString(), working.toString());
        identity(working);
    }

    /** Deletes the temporary repositories. */
    @After
    public void tearDown() throws IOException {
        if (root != null && Files.exists(root)) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder())
                        .forEach(p -> { try { Files.delete(p); } catch (IOException ignored) { } });
            }
        }
    }

    /** An already-done block with nothing committed pushes the harness's base merge. */
    @Test(timeout = 60000)
    public void alreadyDonePushesTheBaseMerge() throws Exception {
        CodingAgentJob job = job(BlockReport.ALREADY_DONE);
        GitRepositorySetup setup = new GitRepositorySetup(job);
        setup.prepare();
        String merge = git(working, "rev-parse", "HEAD").trim();
        Assert.assertTrue("the harness merged master", setup.primarySynchronization().isUnchanged());

        GitCommitHandler handler = new GitCommitHandler(job);
        handler.handle(setup);

        Assert.assertEquals("the merge is reported as the job's commit", merge, handler.getCommitHash());
        Assert.assertEquals("the merge reached origin", merge,
                git(bare, "rev-parse", "refs/heads/" + BRANCH).trim());
        Assert.assertTrue(git(bare, "show", "refs/heads/" + BRANCH + ":fix.txt").contains("the fix"));
    }

    /** Any other block leaves the merge unpublished, as before. */
    @Test(timeout = 60000)
    public void anotherBlockPublishesNothing() throws Exception {
        String before = git(bare, "rev-parse", "refs/heads/" + BRANCH).trim();
        CodingAgentJob job = job(BlockReport.OUT_OF_SCOPE);
        GitRepositorySetup setup = new GitRepositorySetup(job);
        setup.prepare();

        GitCommitHandler handler = new GitCommitHandler(job);
        handler.handle(setup);

        Assert.assertNull(handler.getCommitHash());
        Assert.assertEquals(before, git(bare, "rev-parse", "refs/heads/" + BRANCH).trim());
    }

    /** A head the agent moved off the merge is not the harness's merge, so it is not published this way. */
    @Test(timeout = 60000)
    public void aMovedHeadIsNotTheBaseMerge() throws Exception {
        String before = git(bare, "rev-parse", "refs/heads/" + BRANCH).trim();
        CodingAgentJob job = job(BlockReport.ALREADY_DONE);
        GitRepositorySetup setup = new GitRepositorySetup(job);
        setup.prepare();
        git(working, "reset", "-q", "--hard", "HEAD~1");
        Assert.assertFalse(setup.primarySynchronization().isUnchanged());

        new GitCommitHandler(job).handle(setup);

        Assert.assertEquals(before, git(bare, "rev-parse", "refs/heads/" + BRANCH).trim());
    }

    /** A job on {@link #BRANCH} that pushes, reported blocked with {@code category}. */
    private CodingAgentJob job(String category) {
        CodingAgentJob job = new CodingAgentJob("ops", "Resolve quality gate failures");
        job.setWorkingDirectory(working.toString());
        job.setTargetBranch(BRANCH);
        job.setBaseBranch("master");
        job.setPushToOrigin(true);
        job.setGitUserName("Job Identity");
        job.setGitUserEmail("job-identity@example.com");
        job.sessionAccumulator().setBlockReport(new BlockReport(category, "the work is on master", false));
        return job;
    }

    /** Configures a committable identity in {@code dir}. */
    private static void identity(Path dir) throws IOException, InterruptedException {
        git(dir, "config", "user.name", "Job Identity");
        git(dir, "config", "user.email", "job-identity@example.com");
        git(dir, "config", "commit.gpgsign", "false");
    }

    /** Runs git in {@code dir}, failing the test on a non-zero exit, and returns its output. */
    private static String git(Path dir, String... args) throws IOException, InterruptedException {
        String[] cmd = new String[args.length + 1];
        cmd[0] = GitOperations.resolveGitCommand();
        System.arraycopy(args, 0, cmd, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        GitOperations.augmentPath(pb);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        Assert.assertEquals("git " + String.join(" ", List.of(args)) + ": " + output, 0, process.waitFor());
        return output;
    }
}
