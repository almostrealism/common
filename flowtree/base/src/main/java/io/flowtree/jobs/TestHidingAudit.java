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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code tools/ci/agent-protection/detect-test-hiding.sh} integrity gate
 * over one working directory's changes against a base branch, run before an
 * agent's changes are committed.
 *
 * <p>The script inspects the branch diff for the documented test-hiding
 * deception patterns (TestDepth escalation, tolerance weakening, dimension
 * reduction, net assertion loss, and so on). Its exit code has three
 * outcomes, and the audit keeps them apart:</p>
 * <ul>
 *   <li>{@code 0}: the change is clean and passes;</li>
 *   <li>{@code 2}: test hiding was found, and the change is refused under
 *       {@link #RULE}, naming the flagged files;</li>
 *   <li>any other code: the audit could not run (an unresolvable merge-base,
 *       an undiffable branch, a modified test file the script could not
 *       re-read at the merge-base, or a tool such as {@code grep} failing,
 *       which the script reports with exit code {@code 3}). A check that
 *       could not run is not evidence of a clean audit, so the change is
 *       still stopped, but under {@link #FAILURE_RULE}, with a message that
 *       says the audit itself failed and that no test hiding was found.</li>
 * </ul>
 * <p>The one exception is the script being entirely absent from a minimal
 * checkout, which is handled separately before the script is even
 * invoked.</p>
 *
 * <p>The script is the framework's. In the framework's own repository it is
 * part of the working tree and runs from there. A consumer repository that
 * builds on the framework does not carry it; for such a job the audit takes
 * the script from a repository checked out beside the working directory — the
 * framework clone a reusable QA round registers as the workstream's dependent
 * repository — read at a revision the job's branch cannot change (see
 * {@link AgentProtectionTooling}), and runs it against the working directory
 * exactly as it would run its own copy.</p>
 *
 * <p>An audit needs only a working directory, a base branch and the
 * repositories checked out beside it, so it lives in {@code flowtree/base}
 * alongside {@link GitOperations} (whose {@code augmentPath} it reuses) rather
 * than in any orchestrating module. The coding-agent orchestrator in
 * {@code flowtree/runtime} builds one from its own state and consults it as a
 * self-contained pre-completion gate, without needing to understand it
 * line-by-line.</p>
 *
 * @author Michael Murray
 */
public final class TestHidingAudit {

    /** File name of the audit script within {@link AgentProtectionTooling#DIRECTORY}. */
    public static final String SCRIPT_NAME = "detect-test-hiding.sh";

    /** Location of the audit script relative to the repository root. */
    public static final String SCRIPT_SUBPATH = AgentProtectionTooling.DIRECTORY + SCRIPT_NAME;

    /** The rule name a refusal by this audit carries; see {@link ValidationRefusal#rule()}. */
    public static final String RULE = "test-hiding audit (" + SCRIPT_NAME + ")";

    /**
     * The rule name a refusal carries when the audit could not run, so that it
     * is never read as a finding that tests were hidden.
     */
    public static final String FAILURE_RULE = "test-hiding audit failure (" + SCRIPT_NAME + ")";

    /** One violation line of the script's report: {@code - **path**: pattern — detail}. */
    private static final Pattern VIOLATION_LINE = Pattern.compile("(?m)^- \\*\\*(.+?)\\*\\*: ");

    /** Exit code the script uses to signal that a test-hiding violation was found. */
    private static final int VIOLATION_EXIT_CODE = 2;

    /**
     * The audited directory (the agent's repository root), or {@code null}
     * for the current process directory.
     */
    private final String workingDirectory;

    /** The base branch the changes are diffed against. */
    private final String baseBranch;

    /**
     * Where the script is read from at a merge-base with this audit's own
     * {@link #baseBranch}: the working directory's own repository first, then
     * the repositories checked out beside it. Empty when no tooling
     * repositories are configured, so the working-tree copy is used instead.
     */
    private final AgentProtectionTooling tooling;

    /**
     * Whether the working directory's working-tree copy of the script may be
     * run: only when no tooling repositories are configured, so that a job
     * with checkouts beside it is audited only by copies read at a merge-base.
     */
    private final boolean trustsWorkingTree;

    /**
     * Creates the audit of {@code workingDirectory}'s changes against
     * {@code baseBranch}.
     *
     * @param workingDirectory    the agent's working directory (repository
     *                            root), or {@code null} to resolve the script
     *                            relative to the current process directory
     * @param toolingRepositories repository roots checked out beside the
     *                            working directory that may carry the script
     *                            (for a job, its dependent checkouts), in the
     *                            order they are consulted; may be empty
     * @param baseBranch          the base branch to diff against; {@code null}
     *                            defaults to {@code "master"}
     */
    public TestHidingAudit(String workingDirectory, List<String> toolingRepositories, String baseBranch) {
        this.workingDirectory = workingDirectory;
        this.baseBranch = baseBranch != null ? baseBranch : "master";
        this.trustsWorkingTree = toolingRepositories == null || toolingRepositories.isEmpty();

        List<String> trusted = new ArrayList<>();
        if (!trustsWorkingTree) {
            if (workingDirectory != null) {
                trusted.add(workingDirectory);
            }
            trusted.addAll(toolingRepositories);
        }
        this.tooling = new AgentProtectionTooling(trusted, this.baseBranch);
    }

    /**
     * Runs the test-hiding audit script and reports whether the changes pass,
     * using only the working directory's own copy of the script — the audit
     * that {@link #TestHidingAudit(String, List, String)} with no tooling
     * repositories performs.
     *
     * @param workingDirectory the agent's working directory (repository root),
     *                         or {@code null} to resolve the script relative to
     *                         the current process directory
     * @param baseBranch       the base branch to diff against; {@code null}
     *                         defaults to {@code "master"}
     * @param logger           sink for {@code log}/{@code warn} diagnostics
     * @return {@code false} when the script reports a violation (exit code
     *         {@value #VIOLATION_EXIT_CODE}) or fails for an infrastructure
     *         reason (any other non-zero exit code); {@code true} only on a
     *         clean exit-{@code 0} pass, or when the script itself is absent
     *         from a minimal checkout
     * @throws IOException          if the audit process cannot be started
     * @throws InterruptedException if the current thread is interrupted while
     *                              waiting for the audit process to exit
     */
    public static boolean passes(String workingDirectory, String baseBranch,
                                 ConsoleFeatures logger)
            throws IOException, InterruptedException {
        return new TestHidingAudit(workingDirectory, Collections.emptyList(), baseBranch).passes(logger);
    }

    /**
     * Runs the test-hiding audit script and reports whether the changes pass.
     *
     * <p>A copy read at a merge-base, so the job's own branch cannot have
     * changed it (see {@link AgentProtectionTooling}), is preferred, and run
     * against the working directory from a temporary copy. The working
     * directory's own repository is consulted first, so a framework-repository
     * job is judged by its own merge-base copy rather than by whatever a
     * repository checked out beside it happens to carry; the checkouts are
     * consulted next, which is what supplies the script to a consumer
     * repository that does not carry it. Only the working-tree copy of the
     * working directory is within the agent's control — the merge-base copies
     * are not — so a consumer could otherwise write a copy that exits
     * {@code 0} and bypass the audit, which in a consumer repository is its
     * only test-hiding gate. The working-tree copy is therefore run only for
     * an audit with no checkouts configured at all — the framework's own
     * repository, which holds the script under the CI-file lock and
     * re-verifies it in CI. When checkouts are configured but no merge-base
     * copy exists (neither the working directory's own repository nor any
     * checkout carries the script at its merge-base) the audit is skipped with
     * a warning, and the working-tree copy is never run.</p>
     *
     * @param logger sink for {@code log}/{@code warn} diagnostics
     * @return {@code false} when the script reports a violation (exit code
     *         {@value #VIOLATION_EXIT_CODE}) or fails for an infrastructure
     *         reason (any other non-zero exit code); {@code true} only on a
     *         clean exit-{@code 0} pass, or when no trusted copy of the script
     *         exists
     * @throws IOException          if the audit process cannot be started or
     *                              the script cannot be read
     * @throws InterruptedException if the current thread is interrupted while
     *                              waiting for git or the audit process
     */
    public boolean passes(ConsoleFeatures logger) throws IOException, InterruptedException {
        return audit(logger) == null;
    }

    /**
     * Runs the test-hiding audit script, as {@link #passes(ConsoleFeatures)}
     * does, and returns why it refused the changes.
     *
     * <p>A violation names each test file the script flagged; an
     * infrastructure failure of the script refuses the change as a whole, with
     * no paths, since a check that could not run is not evidence of a clean
     * audit.</p>
     *
     * @param logger sink for {@code log}/{@code warn} diagnostics
     * @return the refusal, or {@code null} when the changes pass (or no
     *         trusted copy of the script exists)
     * @throws IOException          if the audit process cannot be started or
     *                              the script cannot be read
     * @throws InterruptedException if the current thread is interrupted while
     *                              waiting for git or the audit process
     */
    public ValidationRefusal audit(ConsoleFeatures logger) throws IOException, InterruptedException {
        String script = tooling.read(SCRIPT_NAME, logger);
        if (script != null) {
            Path extracted = Files.createTempFile("detect-test-hiding-", ".sh");
            try {
                Files.writeString(extracted, script, StandardCharsets.UTF_8);
                return run(extracted, logger);
            } finally {
                Files.deleteIfExists(extracted);
            }
        }

        if (!trustsWorkingTree) {
            logger.warn("No configured checkout carries " + SCRIPT_SUBPATH
                    + " at its merge-base; the working-tree copy is not trusted, skipping validation");
            return null;
        }

        Path auditScript = workingDirectory != null
                ? Path.of(workingDirectory, SCRIPT_SUBPATH)
                : Path.of(SCRIPT_SUBPATH);
        if (Files.exists(auditScript)) {
            return run(auditScript, logger);
        }

        logger.log("detect-test-hiding.sh not found, skipping validation");
        return null;
    }

    /**
     * Runs {@code auditScript} against this audit's working directory and
     * interprets its exit code.
     *
     * @param auditScript the audit script to run
     * @param logger      sink for {@code log}/{@code warn} diagnostics
     * @return {@code null} on a clean exit-{@code 0} pass, otherwise the refusal
     * @throws IOException          if the audit process cannot be started
     * @throws InterruptedException if the current thread is interrupted while
     *                              waiting for the audit process to exit
     */
    private ValidationRefusal run(Path auditScript, ConsoleFeatures logger)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder("bash", auditScript.toString(),
                "origin/" + baseBranch);
        if (workingDirectory != null) {
            pb.directory(new File(workingDirectory));
        }
        pb.redirectErrorStream(true);
        GitOperations.augmentPath(pb);
        Process p = pb.start();
        String auditOutput = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();

        if (code == VIOLATION_EXIT_CODE) {
            logger.warn("Test-hiding violations detected - aborting commit:\n" + auditOutput);
            return new ValidationRefusal(RULE, flaggedPaths(auditOutput), auditOutput);
        } else if (code != 0) {
            logger.warn("detect-test-hiding.sh exited with code " + code
                    + " (the audit could not run) - stopping the commit without a finding: " + auditOutput);
            return new ValidationRefusal(FAILURE_RULE, List.of(), "The test-hiding audit itself failed: "
                    + SCRIPT_NAME + " exited with code " + code + " (infrastructure error), so the change"
                    + " could not be checked. This is not a finding that tests were hidden; the audit"
                    + " must be repaired or rerun before the change can be committed. Its output:\n"
                    + auditOutput);
        }

        logger.log("Test integrity check passed");
        return null;
    }

    /**
     * Returns the test files a violation report flags, in report order and
     * without repeats. The script lists each violation as
     * {@code - **path**: pattern — detail}.
     *
     * @param report the script's output
     * @return the flagged paths; empty when the report names none
     */
    static List<String> flaggedPaths(String report) {
        Set<String> paths = new LinkedHashSet<>();
        Matcher matcher = VIOLATION_LINE.matcher(report);
        while (matcher.find()) {
            paths.add(matcher.group(1));
        }
        return new ArrayList<>(paths);
    }
}
