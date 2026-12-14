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

import io.flowtree.PrivateReferenceDetector;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests that {@link CommitMessageBuilder} refuses a harness commit message that
 * names a private product or links a private repository, unless the repository
 * being committed is itself that private repository. Placeholder names only.
 */
public class CommitMessagePrivateReferenceTest extends TestSuiteBase {

    /** The private-repository configuration every test uses. */
    private static final PrivateReferenceDetector PRIVATE = new PrivateReferenceDetector(
            List.of("example-private-app"), List.of("acme/internal-tools"));

    /** The repository the job commits to, recreated for each test. */
    private Path repo;

    /** Creates a git repository to commit to. */
    @Before
    public void setUp() throws IOException, InterruptedException {
        repo = Files.createTempDirectory("commit-private-reference");
        git("init", "-q");
    }

    /** Deletes the repository. */
    @After
    public void tearDown() throws IOException {
        if (repo != null && Files.exists(repo)) {
            try (Stream<Path> walk = Files.walk(repo)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /** A message naming a private product is refused in a public repository. */
    @Test(timeout = 30000)
    public void privateProductNameIsRefused() throws Exception {
        git("remote", "add", "origin", "git@github.com:widgets/lib.git");
        assertRefused("Add tag support for example-private-app\n\nIt needs the API.");
    }

    /** A message linking a private repository is refused in a public repository. */
    @Test(timeout = 30000)
    public void privateRepositoryLinkIsRefused() throws Exception {
        git("remote", "add", "origin", "https://github.com/widgets/lib.git");
        assertRefused("Add tag support\n\nSee https://github.com/acme/internal-tools/pull/4.");
    }

    /** A private repository's own commits may name it. */
    @Test(timeout = 30000)
    public void privateRepositoryMayNameItself() throws Exception {
        git("remote", "add", "origin", "git@github.com:acme/example-private-app.git");
        writeCommitTxt("Add tag support for example-private-app");
        assertEquals("Add tag support for example-private-app",
                new CommitMessageBuilder(PRIVATE).resolve(job()));
    }

    /** A clean message is used as written. */
    @Test(timeout = 30000)
    public void cleanMessageIsAccepted() throws Exception {
        git("remote", "add", "origin", "git@github.com:widgets/lib.git");
        writeCommitTxt("Add tag support\n\nClients supply wave tags.");
        assertEquals("Add tag support\n\nClients supply wave tags.",
                new CommitMessageBuilder(PRIVATE).resolve(job()));
    }

    /** The harness's own fallback for a dependent repository is redacted rather than refused. */
    @Test(timeout = 30000)
    public void dependentFallbackNamingPrivateProductIsRedacted() throws Exception {
        Path dependent = Files.createDirectory(repo.resolve("example-private-app"));
        String message = new CommitMessageBuilder(PRIVATE).resolveForRepo(job(), dependent.toString());
        assertFalse(message, message.contains("example-private-app"));
        assertTrue(message, message.contains(PrivateReferenceDetector.REDACTION));
    }

    /**
     * Asserts that resolving {@code message} as the agent's {@code commit.txt}
     * fails with the private-reference block message.
     *
     * @param message the commit message
     */
    private void assertRefused(String message) throws IOException {
        writeCommitTxt(message);
        try {
            new CommitMessageBuilder(PRIVATE).resolve(job());
            fail("a commit message referencing a private product must be refused");
        } catch (IllegalStateException expected) {
            assertEquals(PrivateReferenceDetector.blockMessage(), expected.getMessage());
        }
    }

    /** Creates a job working in the test repository. */
    private CodingAgentJob job() {
        CodingAgentJob job = new CodingAgentJob("t1", "do the work");
        job.setWorkingDirectory(repo.toString());
        return job;
    }

    /** Writes the agent's {@code commit.txt}. */
    private void writeCommitTxt(String content) throws IOException {
        Files.writeString(repo.resolve("commit.txt"), content, StandardCharsets.UTF_8);
    }

    /** Runs git in the test repository and waits for it. */
    private void git(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertEquals("git " + String.join(" ", args), 0, process.waitFor());
    }
}
