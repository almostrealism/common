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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * A git checkout whose working tree sits on a branch of its own, forked from
 * an {@code origin/master} that carries a given set of files — standing in
 * for a job's working directory, or for the framework cloned beside it as a
 * dependent repository. Edits made with {@link #commitOnBranch} and
 * {@link #writeWorkingTree} change that branch and working tree but never the
 * merge-base, which is what lets a test tell what was read from the
 * merge-base apart from what the agent could have changed.
 */
final class CheckoutFixture implements AutoCloseable {

    /** The repository's directory. */
    private final Path dir;

    /** Git operations bound to {@link #dir}. */
    private final GitOperations git;

    /**
     * Wraps a directory that is about to become the repository.
     *
     * @param dir the repository's directory
     */
    private CheckoutFixture(Path dir) {
        this.dir = dir;
        this.git = new GitOperations(dir.toString(), null);
    }

    /**
     * Creates a checkout whose {@code origin/master} carries {@code files},
     * with its working tree on a branch of its own that starts there.
     *
     * @param files repository-relative paths mapped to their content at the
     *              merge-base
     * @return the checkout
     * @throws IOException          if the directory cannot be created or git fails
     * @throws InterruptedException if git is interrupted
     */
    static CheckoutFixture create(Map<String, String> files) throws IOException, InterruptedException {
        CheckoutFixture checkout = new CheckoutFixture(Files.createTempDirectory("checkout-fixture"));
        checkout.run("init", "--quiet", "--initial-branch=master");
        checkout.run("config", "user.email", "checkout-fixture@example.com");
        checkout.run("config", "user.name", "Checkout Fixture");
        checkout.run("config", "commit.gpgsign", "false");
        for (Map.Entry<String, String> file : files.entrySet()) {
            checkout.writeWorkingTree(file.getKey(), file.getValue());
        }
        checkout.commit("Seed the base branch");
        checkout.run("update-ref", "refs/remotes/origin/master", "HEAD");
        checkout.run("checkout", "--quiet", "-b", "agent-branch");
        return checkout;
    }

    /**
     * Creates a checkout of the framework whose {@code origin/master}
     * carries one agent-protection {@code script}.
     *
     * @param script  the script's file name within
     *                {@link AgentProtectionTooling#DIRECTORY}
     * @param content the script's content at the merge-base
     * @return the checkout
     * @throws IOException          if the directory cannot be created or git fails
     * @throws InterruptedException if git is interrupted
     */
    static CheckoutFixture framework(String script, String content) throws IOException, InterruptedException {
        return create(Map.of(AgentProtectionTooling.DIRECTORY + script, content));
    }

    /**
     * Returns the repository's root, as a job lists its dependent checkouts.
     *
     * @return the repository root
     */
    String root() {
        return dir.toString();
    }

    /**
     * Returns the repository's root as the single-entry repository list a
     * job with one dependent checkout passes along.
     *
     * @return a list holding {@link #root()}
     */
    List<String> asRepositories() {
        return List.of(root());
    }

    /**
     * Points {@code refs/remotes/origin/HEAD} at {@code branch}, as a clone
     * records the remote's default branch, so a reader can resolve this
     * checkout's own default branch when it does not share the judged
     * repository's base-branch name.
     *
     * @param branch the default branch name (e.g. {@code "master"})
     * @throws IOException          if git fails
     * @throws InterruptedException if git is interrupted
     */
    void setDefaultBranch(String branch) throws IOException, InterruptedException {
        run("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/" + branch);
    }

    /**
     * Commits {@code content} for {@code path} on the working tree's branch,
     * after the merge-base.
     *
     * @param path    the repository-relative path
     * @param content the new content
     * @throws IOException          if the file cannot be written or git fails
     * @throws InterruptedException if git is interrupted
     */
    void commitOnBranch(String path, String content) throws IOException, InterruptedException {
        writeWorkingTree(path, content);
        commit("Change " + path);
    }

    /**
     * Writes {@code content} for {@code path} into the working tree without
     * committing it.
     *
     * @param path    the repository-relative path
     * @param content the new content
     * @throws IOException if the file cannot be written
     */
    void writeWorkingTree(String path, String content) throws IOException {
        Path file = dir.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /**
     * Stages everything and commits it.
     *
     * @param message the commit message
     * @throws IOException          if git fails
     * @throws InterruptedException if git is interrupted
     */
    private void commit(String message) throws IOException, InterruptedException {
        run("add", "-A");
        run("commit", "--quiet", "-m", message);
    }

    /**
     * Runs git in the repository and fails if it exits non-zero.
     *
     * @param args the git arguments
     * @throws IOException          if git fails or cannot be started
     * @throws InterruptedException if git is interrupted
     */
    private void run(String... args) throws IOException, InterruptedException {
        git.executeForResult(args).requireSuccess();
    }

    /** Deletes the repository's directory. */
    @Override
    public void close() throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
