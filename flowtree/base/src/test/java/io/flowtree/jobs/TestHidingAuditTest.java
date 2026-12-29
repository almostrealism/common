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

import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link TestHidingAudit#passes}, focused on how each of the
 * audit script's exit codes is interpreted, and on where the script comes
 * from when the working directory's repository — a consumer of the
 * framework — does not carry it.
 */
public class TestHidingAuditTest extends TestSuiteBase {

    /** Repository-relative path of the consumer test the real audit judges. */
    private static final String CONSUMER_TEST_PATH = "src/test/java/ExampleTest.java";

    /** The consumer test as it exists on the consumer's base branch: two assertions. */
    private static final String CONSUMER_TEST_BASE =
            "public class ExampleTest {\n"
            + "    @Test\n"
            + "    public void valuesMatch() {\n"
            + "        assertEquals(2, 1 + 1);\n"
            + "        assertEquals(4, 2 + 2);\n"
            + "    }\n"
            + "}\n";

    /** The consumer test with an assertion removed — a net assertion loss. */
    private static final String CONSUMER_TEST_WEAKENED = CONSUMER_TEST_BASE.replace(
            "        assertEquals(4, 2 + 2);\n", "");

    /** The consumer test with a new test method added and nothing else changed. */
    private static final String CONSUMER_TEST_EXTENDED = CONSUMER_TEST_BASE.replace(
            "    }\n}\n",
            "    }\n\n"
            + "    @Test\n"
            + "    public void productsMatch() {\n"
            + "        assertEquals(6, 2 * 3);\n"
            + "    }\n"
            + "}\n");

    /** Temp directories created during tests; cleaned up by {@link #cleanup}. */
    private final List<Path> tempDirs = new ArrayList<>();

    /**
     * Resets the tracked temp directory list before each test.
     */
    @Before
    public void resetTempDirs() {
        tempDirs.clear();
    }

    /**
     * Deletes all temp directories created during the test.
     */
    @After
    public void cleanup() {
        for (Path dir : tempDirs) {
            deleteRecursively(dir);
        }
    }

    /** Exit code 0 (clean audit) passes. */
    @Test(timeout = 10000)
    public void exitZeroPasses() throws IOException, InterruptedException {
        Path workingDir = installFakeScript("exit 0");
        assertTrue(TestHidingAudit.passes(workingDir.toString(), "master", noopLogger()));
    }

    /** Exit code 2 (violation detected) blocks. */
    @Test(timeout = 10000)
    public void exitTwoBlocks() throws IOException, InterruptedException {
        Path workingDir = installFakeScript("exit 2");
        assertFalse(TestHidingAudit.passes(workingDir.toString(), "master", noopLogger()));
    }

    /**
     * Exit code 1 (an infrastructure failure -- an unresolvable merge-base,
     * an undiffable branch, a modified test file the script could not
     * re-read at the merge-base) must block too, rather than being silently
     * treated the same as a clean exit-0 pass.
     */
    @Test(timeout = 10000)
    public void exitOneBlocks() throws IOException, InterruptedException {
        Path workingDir = installFakeScript("exit 1");
        assertFalse(TestHidingAudit.passes(workingDir.toString(), "master", noopLogger()));
    }

    /**
     * A violation is returned as a refusal naming the audit, each path the
     * report flags once, and the report itself.
     */
    @Test(timeout = 10000)
    public void violationIsReturnedAsARefusalOfTheFlaggedPaths() throws IOException, InterruptedException {
        Path workingDir = installFakeScript("echo '- **src/test/A.java**: tolerance — 0.001 to 0.1'\n"
                + "echo '- **src/test/A.java**: assertion loss — 2 to 1'\n"
                + "echo '- **src/test/B.java**: depth — 2 to 10'\nexit 2");
        ValidationRefusal refusal = new TestHidingAudit(workingDir.toString(), List.of(), "master")
                .audit(noopLogger());
        assertEquals(TestHidingAudit.RULE, refusal.rule());
        assertEquals(List.of("src/test/A.java", "src/test/B.java"), refusal.paths());
        assertTrue(refusal.message().contains("depth — 2 to 10"));
    }

    /** An infrastructure failure refuses the change as a whole and says the change was not checked. */
    @Test(timeout = 10000)
    public void infrastructureErrorRefusesTheWholeChange() throws IOException, InterruptedException {
        Path workingDir = installFakeScript("echo 'no merge-base'\nexit 1");
        ValidationRefusal refusal = new TestHidingAudit(workingDir.toString(), List.of(), "master")
                .audit(noopLogger());
        assertTrue(refusal.paths().isEmpty());
        assertTrue(refusal.message().contains("could not be checked"));
        assertTrue(refusal.describe().contains("(the change as a whole)"));
    }

    /**
     * An audit that could not run (any exit code other than 0 and 2; the
     * script uses 3 when a tool it depends on fails) stops the change under
     * {@link TestHidingAudit#FAILURE_RULE}, never under the rule that reports
     * hidden tests, and says that no test hiding was found.
     */
    @Test(timeout = 10000)
    public void auditFailureIsNotReportedAsTestHiding() throws IOException, InterruptedException {
        Path workingDir = installFakeScript("echo '- **src/test/A.java**: not a real finding'\n"
                + "echo 'AUDIT FAILED: grep -E failed with status 2' >&2\nexit 3");
        ValidationRefusal refusal = new TestHidingAudit(workingDir.toString(), List.of(), "master")
                .audit(noopLogger());
        assertEquals(TestHidingAudit.FAILURE_RULE, refusal.rule());
        assertTrue(refusal.paths().isEmpty());
        assertTrue(refusal.message().contains("audit itself failed"));
        assertTrue(refusal.message().contains("not a finding that tests were hidden"));
        assertTrue(refusal.message().contains("grep -E failed with status 2"));
        assertFalse(refusal.describe().startsWith("Refused by " + TestHidingAudit.RULE));
    }

    /** A finding (exit 2) is refused under the hiding rule, never the audit-failure rule. */
    @Test(timeout = 10000)
    public void findingIsNotReportedAsAuditFailure() throws IOException, InterruptedException {
        Path workingDir = installFakeScript("echo '- **src/test/A.java**: tolerance — 0.001 to 0.1'\nexit 2");
        ValidationRefusal refusal = new TestHidingAudit(workingDir.toString(), List.of(), "master")
                .audit(noopLogger());
        assertEquals(TestHidingAudit.RULE, refusal.rule());
        assertFalse(refusal.message().contains("audit itself failed"));
    }

    /** A clean audit returns no refusal. */
    @Test(timeout = 10000)
    public void cleanAuditReturnsNoRefusal() throws IOException, InterruptedException {
        Path workingDir = installFakeScript("exit 0");
        assertNull(new TestHidingAudit(workingDir.toString(), List.of(), "master").audit(noopLogger()));
    }

    /** A refusal survives its JSON forms, standalone and nested in an event body. */
    @Test(timeout = 10000)
    public void refusalRoundTripsThroughJson() {
        ValidationRefusal refusal = new ValidationRefusal(TestHidingAudit.RULE,
                List.of("src/test/A.java"), "report \"quoted\"\nsecond line");
        assertEquals(refusal, ValidationRefusal.fromJson(refusal.toJson()));
        assertEquals(refusal, ValidationRefusal.fromJson(
                "{\"jobId\":\"j\",\"" + ValidationRefusal.JSON_FIELD + "\":" + refusal.toJson() + "}"));
        assertNull(ValidationRefusal.fromJson("{\"jobId\":\"j\"}"));
        assertNull(ValidationRefusal.fromJson("not json"));
    }

    /** A script entirely absent from a minimal checkout does not block. */
    @Test(timeout = 10000)
    public void missingScriptPasses() throws IOException, InterruptedException {
        Path workingDir = Files.createTempDirectory("test-hiding-audit-test-missing");
        tempDirs.add(workingDir);
        assertTrue(TestHidingAudit.passes(workingDir.toString(), "master", noopLogger()));
    }

    /**
     * A consumer repository that does not carry the script is audited with the
     * copy in the framework checkout beside it, run against the consumer's own
     * working directory, and a violation that copy reports blocks the commit.
     */
    @Test(timeout = 30000)
    public void consumerRepositoryIsAuditedWithFrameworkCheckoutScript() throws Exception {
        Path workingDir = consumerWorkingDirectory();
        try (CheckoutFixture framework = CheckoutFixture.framework(
                TestHidingAudit.SCRIPT_NAME, fakeScript("touch audited-here\nexit 2"))) {
            assertFalse(new TestHidingAudit(workingDir.toString(), framework.asRepositories(), "master")
                    .passes(noopLogger()));
            assertTrue(Files.exists(workingDir.resolve("audited-here")));
        }
    }

    /** A clean audit by the framework checkout's copy passes. */
    @Test(timeout = 30000)
    public void consumerRepositoryPassesCleanFrameworkAudit() throws Exception {
        Path workingDir = consumerWorkingDirectory();
        try (CheckoutFixture framework = CheckoutFixture.framework(
                TestHidingAudit.SCRIPT_NAME, fakeScript("exit 0"))) {
            assertTrue(new TestHidingAudit(workingDir.toString(), framework.asRepositories(), "master")
                    .passes(noopLogger()));
        }
    }

    /**
     * The framework checkout's copy is taken from its merge-base: committing or
     * writing a weaker copy into the checkout, which sits on the job's own
     * branch, does not change what the audit runs.
     */
    @Test(timeout = 30000)
    public void frameworkScriptEditedOnTheJobBranchIsNotRun() throws Exception {
        Path workingDir = consumerWorkingDirectory();
        try (CheckoutFixture framework = CheckoutFixture.framework(
                TestHidingAudit.SCRIPT_NAME, fakeScript("exit 2"))) {
            framework.commitOnBranch(TestHidingAudit.SCRIPT_SUBPATH, fakeScript("exit 0"));
            framework.writeWorkingTree(TestHidingAudit.SCRIPT_SUBPATH, fakeScript("exit 0"));
            assertFalse(new TestHidingAudit(workingDir.toString(), framework.asRepositories(), "master")
                    .passes(noopLogger()));
        }
    }

    /**
     * The working directory is the repository the agent is changing, so its
     * own working-tree copy of the script is within the agent's control: a
     * consumer that writes a copy exiting {@code 0} must not thereby bypass
     * the audit. A copy from the framework checkout beside it, read at the
     * checkout's merge-base the branch cannot change, is trusted and takes
     * precedence, so the violation that copy reports still blocks the commit.
     */
    @Test(timeout = 30000)
    public void frameworkCheckoutTakesPrecedenceOverTheWorkingTreeCopy() throws Exception {
        Path workingDir = installFakeScript("exit 0");
        try (CheckoutFixture framework = CheckoutFixture.framework(
                TestHidingAudit.SCRIPT_NAME, fakeScript("touch audited-by-framework\nexit 2"))) {
            assertFalse(new TestHidingAudit(workingDir.toString(), framework.asRepositories(), "master")
                    .passes(noopLogger()));
            assertTrue(Files.exists(workingDir.resolve("audited-by-framework")));
        }
    }

    /** When no checkout beside the working directory carries the script, the audit is skipped as before. */
    @Test(timeout = 30000)
    public void skipsWhenNoCheckoutCarriesTheScript() throws Exception {
        Path workingDir = consumerWorkingDirectory();
        try (CheckoutFixture unrelated = CheckoutFixture.framework(
                "other-script.sh", fakeScript("exit 2"))) {
            assertTrue(new TestHidingAudit(workingDir.toString(), unrelated.asRepositories(), "master")
                    .passes(noopLogger()));
        }
    }

    /**
     * When checkouts are configured but none carries the script, a copy the
     * agent wrote into the working tree is not trusted: it is never run, and
     * the audit is skipped rather than judged by it.
     */
    @Test(timeout = 30000)
    public void workingTreeCopyIsNotRunWhenConfiguredCheckoutsLackTheScript() throws Exception {
        Path workingDir = installFakeScript("touch ran-working-tree-copy\nexit 2");
        try (CheckoutFixture unrelated = CheckoutFixture.framework(
                "other-script.sh", fakeScript("exit 2"))) {
            assertTrue(new TestHidingAudit(workingDir.toString(), unrelated.asRepositories(), "master")
                    .passes(noopLogger()));
            assertFalse(Files.exists(workingDir.resolve("ran-working-tree-copy")));
        }
    }

    /**
     * When configured checkouts lack the script but the working directory's
     * own repository carries it at its merge-base, that merge-base copy
     * judges the changes, not the weaker copy committed on the job's branch
     * or written into its working tree.
     */
    @Test(timeout = 30000)
    public void workingDirectoryMergeBaseCopyIsUsedWhenCheckoutsLackTheScript() throws Exception {
        try (CheckoutFixture own = CheckoutFixture.framework(
                     TestHidingAudit.SCRIPT_NAME, fakeScript("touch audited-at-merge-base\nexit 2"));
             CheckoutFixture unrelated = CheckoutFixture.framework(
                     "other-script.sh", fakeScript("exit 0"))) {
            own.commitOnBranch(TestHidingAudit.SCRIPT_SUBPATH, fakeScript("exit 0"));
            own.writeWorkingTree(TestHidingAudit.SCRIPT_SUBPATH, fakeScript("exit 0"));
            assertFalse(new TestHidingAudit(own.root(), unrelated.asRepositories(), "master")
                    .passes(noopLogger()));
            assertTrue(Files.exists(Path.of(own.root(), "audited-at-merge-base")));
        }
    }

    /**
     * When both the working directory's own repository and a checkout beside
     * it carry the script at their merge-base, the working directory's own
     * copy judges the changes. A framework-repository job is therefore audited
     * by its own merge-base script, not by whatever a repository checked out
     * beside it happens to carry — an older or unrelated checkout cannot
     * change which audit implementation the repository runs.
     */
    @Test(timeout = 30000)
    public void workingDirectoryMergeBaseCopyTakesPrecedenceOverCheckouts() throws Exception {
        try (CheckoutFixture own = CheckoutFixture.framework(
                     TestHidingAudit.SCRIPT_NAME, fakeScript("touch audited-by-own\nexit 2"));
             CheckoutFixture beside = CheckoutFixture.framework(
                     TestHidingAudit.SCRIPT_NAME, fakeScript("touch audited-by-checkout\nexit 0"))) {
            assertFalse(new TestHidingAudit(own.root(), beside.asRepositories(), "master")
                    .passes(noopLogger()));
            assertTrue(Files.exists(Path.of(own.root(), "audited-by-own")));
            assertFalse(Files.exists(Path.of(own.root(), "audited-by-checkout")));
        }
    }

    /**
     * The framework's real audit script, taken from the checkout beside a
     * consumer repository, judges the consumer's own tests: removing an
     * assertion from a test that exists on the consumer's base branch blocks
     * the commit, while adding a new test method to it passes.
     */
    @Test(timeout = 60000)
    public void realFrameworkAuditJudgesConsumerTests() throws Exception {
        try (CheckoutFixture framework = CheckoutFixture.framework(TestHidingAudit.SCRIPT_NAME, realAuditScript());
             CheckoutFixture consumer = CheckoutFixture.create(Map.of(CONSUMER_TEST_PATH, CONSUMER_TEST_BASE))) {
            TestHidingAudit audit = new TestHidingAudit(consumer.root(), framework.asRepositories(), "master");
            consumer.writeWorkingTree(CONSUMER_TEST_PATH, CONSUMER_TEST_WEAKENED);
            assertFalse(audit.passes(noopLogger()));

            consumer.writeWorkingTree(CONSUMER_TEST_PATH, CONSUMER_TEST_EXTENDED);
            assertTrue(audit.passes(noopLogger()));
        }
    }

    /**
     * A consumer test with a test depth, an integer dimension and a tolerance,
     * the three values the audit once extracted with {@code grep -oP}. It is
     * declared beside the only test that uses it.
     */
    private static final String TUNED_TEST_BASE =
            "public class ExampleTest {\n"
            + "    @Test\n"
            + "    @TestDepth(2)\n"
            + "    public void valuesMatch() {\n"
            + "        int size = 64;\n"
            + "        double tolerance = 0.001;\n"
            + "        assertEquals(2, 1 + 1, tolerance);\n"
            + "    }\n"
            + "}\n";

    /**
     * The real audit script detects each of the three patterns it once
     * extracted with {@code grep -oP} — a raised {@code @TestDepth}, a
     * shrunken {@code int} dimension and a loosened tolerance — through its
     * portable implementation, on whichever grep the host provides (BSD grep
     * on a macOS agent host, GNU grep on Linux), and passes a change that
     * strengthens the same test.
     */
    @Test(timeout = 120000)
    public void realAuditDetectsFormerlyPerlPatternsPortably() throws Exception {
        try (CheckoutFixture framework = CheckoutFixture.framework(TestHidingAudit.SCRIPT_NAME, realAuditScript());
             CheckoutFixture consumer = CheckoutFixture.create(Map.of(CONSUMER_TEST_PATH, TUNED_TEST_BASE))) {
            TestHidingAudit audit = new TestHidingAudit(consumer.root(), framework.asRepositories(), "master");
            assertFinding(audit, consumer, TUNED_TEST_BASE.replace("@TestDepth(2)", "@TestDepth(10)"),
                    "TEST_DEPTH_ESCALATED");
            assertFinding(audit, consumer, TUNED_TEST_BASE.replace("int size = 64;", "int size = 4;"),
                    "DIMENSIONS_REDUCED");
            assertFinding(audit, consumer, TUNED_TEST_BASE.replace("tolerance = 0.001;", "tolerance = 0.1;"),
                    "TOLERANCE_WEAKENED");

            consumer.writeWorkingTree(CONSUMER_TEST_PATH, TUNED_TEST_BASE
                    .replace("int size = 64;", "int size = 128;")
                    .replace("tolerance = 0.001;", "tolerance = 0.0005;"));
            assertNull(audit.audit(noopLogger()));
        }
    }

    /**
     * Writes {@code content} as the consumer test and asserts that the audit
     * refuses it as test hiding, reporting {@code pattern}.
     *
     * @param audit    the audit of the consumer repository
     * @param consumer the consumer repository
     * @param content  the modified consumer test
     * @param pattern  the violation name the report must carry
     * @throws Exception if the fixture cannot be written or the audit cannot run
     */
    private void assertFinding(TestHidingAudit audit, CheckoutFixture consumer,
                               String content, String pattern) throws Exception {
        consumer.writeWorkingTree(CONSUMER_TEST_PATH, content);
        ValidationRefusal refusal = audit.audit(noopLogger());
        assertTrue(pattern + " must be reported as a finding, got " + refusal,
                refusal != null && TestHidingAudit.RULE.equals(refusal.rule()));
        assertEquals(List.of(CONSUMER_TEST_PATH), refusal.paths());
        assertTrue(pattern + " missing from:\n" + refusal.message(), refusal.message().contains(pattern));
    }

    /**
     * Reads the framework's real {@code detect-test-hiding.sh}, searching
     * upward from the JVM working directory so the test does not depend on
     * whether Maven runs from the module or the repository root.
     *
     * @return the script's content
     * @throws IOException if the script is found but cannot be read
     */
    private static String realAuditScript() throws IOException {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            Path candidate = dir.resolve(TestHidingAudit.SCRIPT_SUBPATH);
            if (Files.isRegularFile(candidate)) {
                return Files.readString(candidate);
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("Could not locate " + TestHidingAudit.SCRIPT_SUBPATH);
    }

    /**
     * Creates a temp working directory with a fake
     * {@code detect-test-hiding.sh} at its expected repo-relative path,
     * whose body is exactly {@code body}.
     *
     * @param body the shell command(s) the fake script should run
     * @return the temp working directory
     * @throws IOException if the script cannot be written
     */
    private Path installFakeScript(String body) throws IOException {
        Path workingDir = Files.createTempDirectory("test-hiding-audit-test");
        tempDirs.add(workingDir);
        Path scriptDir = Files.createDirectories(workingDir.resolve("tools/ci/agent-protection"));
        Files.writeString(scriptDir.resolve("detect-test-hiding.sh"), fakeScript(body));
        return workingDir;
    }

    /**
     * Creates a temp working directory standing in for a consumer repository,
     * which carries no copy of the audit script.
     *
     * @return the temp working directory
     * @throws IOException if the directory cannot be created
     */
    private Path consumerWorkingDirectory() throws IOException {
        Path workingDir = Files.createTempDirectory("test-hiding-audit-consumer");
        tempDirs.add(workingDir);
        return workingDir;
    }

    /**
     * Returns the source of a fake audit script whose body is exactly
     * {@code body}.
     *
     * @param body the shell command(s) the fake script should run
     * @return the script source
     */
    private static String fakeScript(String body) {
        return "#!/usr/bin/env bash\n" + body + "\n";
    }

    /**
     * A {@link ConsoleFeatures} sink that discards every message, for tests
     * that do not assert on logging output.
     *
     * @return the discarding logger
     */
    private static ConsoleFeatures noopLogger() {
        return new ConsoleFeatures() { };
    }

    /**
     * Recursively deletes a directory tree; best-effort, swallows errors.
     *
     * @param root the directory (or file) to delete
     */
    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (Stream<Path> stream = Files.walk(root)) {
            stream.sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignore) {
                            // best-effort
                        }
                    });
        } catch (Exception ignore) {
            // best-effort
        }
    }
}
