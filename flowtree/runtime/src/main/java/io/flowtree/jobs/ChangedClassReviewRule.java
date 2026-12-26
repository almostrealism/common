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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * An enforcement rule that reviews the Java classes a branch changed, in agent sessions whose
 * verdicts are recorded per class and keyed by the git blob id of the content judged.
 *
 * <p>This is the machinery every such review shares, whatever question it asks of the classes:</p>
 * <ul>
 *   <li><b>Selecting classes.</b> The changed Java sources the job reports
 *       ({@link CodingAgentJob#extractChangedFilePaths()}), separated into production and test
 *       sources, and inspected through git: the blob id of the current content, whether the class
 *       exists on the base branch, the lines the branch added and the full current source.</li>
 *   <li><b>Remembering verdicts.</b> A per-branch {@link ObjectOrientedReviewLedger}, so a class
 *       whose exact content was already settled in an earlier job is not reviewed again.</li>
 *   <li><b>Reading verdicts.</b> A session records its verdicts in a scratch file
 *       ({@link #verdictPath()}), which is looked for at the repository root and at the root of each
 *       reviewed class's module, read, and discarded, so a verdict never outlives its session. A
 *       verdict line names its class by full path or, when unambiguous, by a looser form
 *       ({@link #resolve(Collection, String)}, over {@link ChangedClass} candidates).</li>
 *   <li><b>Metering.</b> The wall-clock time and USD cost of the review's sessions in the job.</li>
 * </ul>
 *
 * <p>A subclass decides which classes are worth a session (its risk gate), what the session is told,
 * and what its verdicts mean. {@link ObjectOrientedDesignRule} asks about object-oriented design;
 * {@link HpcDesignReviewRule} asks whether the change breaks the project's HPC design rules.</p>
 *
 * @see ObjectOrientedReviewLedger
 * @see EnforcementRunner
 */
abstract class ChangedClassReviewRule implements EnforcementRule {

    /** The source root of production Java classes. */
    private static final String MAIN_SOURCES = "src/main/java/";

    /** The source root of test Java classes. */
    private static final String TEST_SOURCES = "src/test/java/";

    /** The branch's verdict ledger, resolved once per job. */
    private ObjectOrientedReviewLedger ledger;

    /** When the current session's prompt was built, in epoch milliseconds. */
    private long sessionStartMillis;

    /** The job-wide cost when the current session's prompt was built. */
    private double sessionStartCost;

    /** Wall-clock time spent in this review's sessions this job, in milliseconds. */
    private long reviewMillis;

    /** USD cost of this review's sessions this job. */
    private double reviewCost;

    /**
     * Returns the review's name as it appears at the start of a sentence in logs and status notices,
     * for example {@code "Object-oriented design review"}.
     *
     * @return the review's title
     */
    protected abstract String reviewTitle();

    /**
     * Returns the repository-relative scratch file a session records its verdicts in. It lies under
     * {@code .flowtree/}, which is never committed.
     *
     * @return the verdict file's repository-relative path
     */
    protected abstract String verdictPath();

    /**
     * Returns the suffix that tells this review's ledger apart from the other ledgers of the same
     * branch.
     *
     * @return the ledger file name suffix
     */
    protected abstract String ledgerSuffix();

    /**
     * Returns the base branch the job's changes are measured against.
     *
     * @param job the job
     * @return the job's base branch, or {@code master} when it has none
     */
    static String baseBranch(CodingAgentJob job) {
        return job.getBaseBranch() != null ? job.getBaseBranch() : "master";
    }

    /**
     * Returns the existing production Java classes the branch added or modified.
     *
     * @param job the job whose working tree is inspected
     * @return repository-relative paths, in the order the job reports them
     */
    List<String> getChangedClasses(CodingAgentJob job) {
        return changedSources(job, ChangedClassReviewRule::isProductionClass);
    }

    /**
     * Returns the existing test Java classes the branch added or modified.
     *
     * @param job the job whose working tree is inspected
     * @return repository-relative paths, in the order the job reports them
     */
    List<String> getChangedTestClasses(CodingAgentJob job) {
        return changedSources(job, ChangedClassReviewRule::isTestClass);
    }

    /**
     * Returns the changed paths that pass {@code filter} and still exist on the working tree.
     *
     * @param job    the job whose working tree is inspected
     * @param filter which repository-relative paths to keep
     * @return repository-relative paths, without duplicates
     */
    private static List<String> changedSources(CodingAgentJob job, Predicate<String> filter) {
        File root = new File(job.getWorkingDirectory());
        return job.extractChangedFilePaths().stream()
                .filter(filter)
                .filter(path -> new File(root, path).isFile())
                .distinct()
                .collect(Collectors.toList());
    }

    /**
     * Returns whether a path is a production Java type: a {@code .java} file under a
     * {@code src/main/java} source root, other than package and module descriptors.
     *
     * @param path a repository-relative path
     * @return whether the path holds a production class
     */
    static boolean isProductionClass(String path) {
        return isJavaType(path, MAIN_SOURCES);
    }

    /**
     * Returns whether a path is a test Java type: a {@code .java} file under a
     * {@code src/test/java} source root, other than package and module descriptors.
     *
     * @param path a repository-relative path
     * @return whether the path holds a test class
     */
    static boolean isTestClass(String path) {
        return isJavaType(path, TEST_SOURCES);
    }

    /**
     * Returns whether a path is a Java type, other than a package or module descriptor, under the
     * given source root.
     *
     * @param path       a repository-relative path
     * @param sourceRoot the source root, such as {@code src/main/java/}
     * @return whether the path is a Java type under that source root
     */
    private static boolean isJavaType(String path, String sourceRoot) {
        return path.endsWith(".java")
                && (path.startsWith(sourceRoot) || path.contains("/" + sourceRoot))
                && !path.endsWith("package-info.java")
                && !path.endsWith("module-info.java");
    }

    /**
     * Returns the git blob id of a class's current content: on selection, the content to be
     * reviewed; after a session, the content the session left. Package-private and
     * non-{@code static} so a test can supply canned ids without a git working tree.
     *
     * @param job  the job whose working tree holds the class
     * @param path the repository-relative path of the class
     * @return the git blob id of the class's current content, or {@code null} on failure
     */
    String blobId(CodingAgentJob job, String path) {
        try {
            String out = job.executeGitWithOutput("hash-object", path).trim();
            return out.isEmpty() ? null : out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException e) {
            job.warn(reviewTitle() + ": failed to hash " + path + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Returns whether the class exists on the base branch.
     *
     * @param job  the job whose working tree holds the class
     * @param path the repository-relative path of the class
     * @param base the base branch
     * @return whether the class exists on {@code origin/base} (so is not new on this branch)
     */
    boolean existsAtBase(CodingAgentJob job, String path, String base) {
        try {
            return job.executeGit("cat-file", "-e", "origin/" + base + ":" + path) == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * Returns the unified diff of one class against the base branch.
     *
     * <p>The diff is taken the way the CI merge gate ({@code tools/ci/hpc_review_gate.py}) takes it,
     * so the two flag the same classes: renames off, no external diff driver or text conversion, no
     * colour. A class the agent created and never staged is untracked, and {@code git diff} against a
     * commit says nothing about it; its diff is taken from {@code /dev/null} instead, which shows every
     * line as added, as the committed file will be when the gate reads it.</p>
     *
     * @param job  the job whose working tree holds the class
     * @param path the repository-relative path of the class
     * @param base the base branch
     * @return the diff text, or empty when git cannot produce it
     */
    String diff(CodingAgentJob job, String path, String base) {
        try {
            if (job.executeGitWithOutput("ls-files", "--", path).isBlank()) {
                return job.executeGitWithOutput("diff", "--no-index", "--no-ext-diff", "--no-textconv",
                        "--no-color", "--", "/dev/null", path);
            }
            return job.executeGitWithOutput("diff", "--no-renames", "--no-ext-diff", "--no-textconv",
                    "--no-color", "origin/" + base, "--", path);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            job.warn(reviewTitle() + ": failed to diff " + path + ": " + e.getMessage());
        }
        return "";
    }

    /**
     * Returns the lines a unified diff adds, with the leading {@code +} removed.
     *
     * <p>Only lines inside a hunk count. A file's header ({@code diff --git}, {@code ---},
     * {@code +++} ...) precedes its first {@code @@} and is skipped by position, not by prefix: an
     * added source line that itself begins with {@code ++} ({@code ++i; x.evaluate();}) appears in the
     * diff as {@code +++i; ...} and is still an added line. Inside a hunk every line starts with a
     * space, {@code +}, {@code -} or {@code \}, so {@code diff } at the start of a line can only open
     * the next file's header. This is {@code diff_added_lines} of the CI merge gate
     * ({@code tools/ci/hpc_review_gate.py}); both read the shared cases in
     * {@code src/test/resources/io/flowtree/jobs/hpc-gate-parity}, so they must change together.</p>
     *
     * @param diff a unified diff
     * @return the added lines, in order
     */
    static List<String> addedLines(String diff) {
        List<String> added = new ArrayList<>();
        boolean inHunk = false;
        for (String line : diff.split("\n")) {
            if (line.startsWith("diff ")) {
                inHunk = false;
            } else if (line.startsWith("@@")) {
                inHunk = true;
            } else if (inHunk && line.startsWith("+")) {
                added.add(line.substring(1));
            }
        }
        return added;
    }

    /**
     * Returns the class's current source.
     *
     * @param job  the job whose working tree holds the class
     * @param path the repository-relative path of the class
     * @return the class's current source, or {@code null} when it cannot be read
     */
    String readContent(CodingAgentJob job, String path) {
        try {
            return Files.readString(Path.of(job.getWorkingDirectory(), path), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Returns an approximate count of the lines the working tree adds relative to the base branch:
     * the added lines {@code git diff --numstat} reports for tracked files plus the lines of every
     * untracked, non-ignored file. A rewritten line counts once and deletions are not counted.
     * Package-private and non-{@code static} so a test can supply canned counts without a git
     * working tree.
     *
     * @param job the job whose working tree is measured
     * @return the added-line count, or {@code 0} when git cannot be read
     */
    int changedLineCount(CodingAgentJob job) {
        int total = 0;
        try {
            for (String line : job.executeGitWithOutput("diff", "--numstat", "origin/" + baseBranch(job)).split("\n")) {
                String[] columns = line.trim().split("\t");
                if (columns.length >= 3 && columns[0].matches("\\d+")) {
                    total += Integer.parseInt(columns[0]);
                }
            }
            for (String path : job.executeGitWithOutput("ls-files", "--others", "--exclude-standard").split("\n")) {
                String trimmed = path.trim();
                if (trimmed.isEmpty() || GitOperations.isExcludedPath(trimmed)) continue;
                String content = readContent(job, trimmed);
                if (content != null) total += (int) content.lines().count();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            job.warn(reviewTitle() + ": failed to count changed lines: " + e.getMessage());
        }
        return total;
    }

    /**
     * Returns the branch's verdict ledger for this review, resolving it once per job. A job without a
     * working directory or target branch gets a ledger over no file, which never skips or records.
     * Package-private and non-{@code static} so a test can redirect it to a temporary file.
     *
     * @param job the job whose branch the ledger is for
     * @return the ledger
     */
    ObjectOrientedReviewLedger ledger(CodingAgentJob job) {
        if (ledger != null) return ledger;
        ledger = ObjectOrientedReviewLedger.forBranch(job, ledgerSuffix(), ObjectOrientedReviewLedger.REVIEW_VERDICTS);
        return ledger;
    }

    /**
     * Records a settled verdict for a class in the ledger, keyed by both the content it was reviewed
     * at and the content the session left behind, so a later job skips the class whichever of the
     * two it finds.
     *
     * @param job     the job after the session
     * @param changed the class the session reviewed, with the blob id it was reviewed at
     * @param verdict the settled verdict
     */
    void settle(CodingAgentJob job, ChangedClass changed, String verdict) {
        ledger(job).record(changed.path(), changed.blobId(), verdict);
        String after = blobId(job, changed.path());
        if (after != null && !after.equals(changed.blobId())) {
            ledger(job).record(changed.path(), after, verdict);
        }
    }

    /**
     * Returns the repository-relative verdict files a session may have written. A session is told to
     * write the repository-root {@link #verdictPath()}, but an agent that worked from a module
     * directory writes {@code <module>/<verdictPath>} instead; both are checked so a verdict is never
     * missed because of where it landed.
     *
     * @param classes the classes under review, whose module roots give the files to check
     * @return the repository-relative verdict files to read and, once read, discard
     */
    Set<String> verdictFiles(Collection<? extends ChangedClass> classes) {
        return scratchFiles(verdictPath(), classes);
    }

    /**
     * Returns the repository-relative copies of a scratch file a session may have written: the
     * repository-root file and the same path under each class's module root.
     *
     * @param relative the scratch file's repository-relative path
     * @param classes  the classes under review
     * @return the candidate locations of the scratch file
     */
    static Set<String> scratchFiles(String relative, Collection<? extends ChangedClass> classes) {
        Set<String> files = new LinkedHashSet<>();
        files.add(relative);
        for (ChangedClass changed : classes) {
            String module = changed.moduleRoot();
            if (!module.isEmpty()) files.add(module + "/" + relative);
        }
        return files;
    }

    /**
     * Reads every line in the given files, trimmed and unioned across them.
     *
     * @param job   the job whose working tree holds the files
     * @param files the repository-relative files to read
     * @return the trimmed lines found, in file order
     */
    List<String> readLines(CodingAgentJob job, Set<String> files) {
        List<String> lines = new ArrayList<>();
        for (String relative : files) {
            Path file = Path.of(job.getWorkingDirectory(), relative);
            if (!Files.isRegularFile(file)) continue;
            try {
                Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                        .map(String::trim).forEach(lines::add);
            } catch (IOException e) {
                job.warn(reviewTitle() + ": failed to read " + relative + ": " + e.getMessage());
            }
        }
        return lines;
    }

    /**
     * Deletes the given scratch files. They are git-ignored; a leftover line would otherwise be read
     * by a later session or job as if that session had written it.
     *
     * @param job   the job whose working tree holds the files
     * @param files the repository-relative files to delete
     */
    void discardFiles(CodingAgentJob job, Set<String> files) {
        for (String relative : files) {
            try {
                Files.deleteIfExists(Path.of(job.getWorkingDirectory(), relative));
            } catch (IOException e) {
                job.warn(reviewTitle() + ": failed to clear " + relative + ": " + e.getMessage());
            }
        }
    }

    /**
     * Records the start of a session, for {@link #endSession(CodingAgentJob)}.
     *
     * @param job the job about to run the session
     */
    void beginSession(CodingAgentJob job) {
        sessionStartMillis = System.currentTimeMillis();
        sessionStartCost = job.getTotalCost();
    }

    /**
     * Adds the session that just ended to the review's running time and cost, and returns the
     * running totals as text for a status notice.
     *
     * @param job the job after the session
     * @return the cumulative time and cost, marked as a lower bound when a session's cost was lost
     */
    String endSession(CodingAgentJob job) {
        reviewMillis += Math.max(0L, System.currentTimeMillis() - sessionStartMillis);
        reviewCost += Math.max(0.0, job.getTotalCost() - sessionStartCost);
        String bound = job.isCostIncomplete() ? " (lower bound: a session's cost was lost)" : "";
        return HarnessStatusReporter.formatDuration(reviewMillis)
                + String.format(Locale.ROOT, ", $%.2f", reviewCost) + bound;
    }

    /**
     * Finds the one class among {@code classes} that a verdict identifier names: the class whose full
     * path it equals, or failing that the single class it names by a looser form
     * ({@link ChangedClass#isNamedLooselyBy(String)}). A looser form that matches more than one class
     * is ambiguous and resolves to nothing, so a same-named class the session did not review is never
     * settled by another's verdict.
     *
     * @param <C>        the type of the classes under review
     * @param classes    the classes the session was asked to review
     * @param identifier the text before a verdict's colon, with decoration removed
     * @return the one class it identifies, or {@code null} when none or more than one match loosely
     */
    static <C extends ChangedClass> C resolve(Collection<C> classes, String identifier) {
        for (C changed : classes) {
            if (changed.isNamedBy(identifier)) return changed;
        }
        C loose = null;
        for (C changed : classes) {
            if (changed.isNamedLooselyBy(identifier)) {
                if (loose != null) return null;
                loose = changed;
            }
        }
        return loose;
    }

    /**
     * Removes markdown bullets, emphasis, backticks and surrounding whitespace that a session may
     * wrap a verdict line or identifier in, so the identifier and verdict can be read plainly. Both
     * ends are stripped: an emphasised identifier such as {@code **Window**} leaves decoration after
     * the name as well as before it.
     *
     * @param text a verdict line or the identifier portion of one
     * @return the text without leading or trailing markdown decoration
     */
    static String stripDecoration(String text) {
        return text.replace("`", "")
                .replaceAll("^[\\s\\-*>#.]+", "")
                .replaceAll("[\\s*>#]+$", "")
                .trim();
    }

    /**
     * Returns the verdict word a line carries after its identifier's colon.
     *
     * @param text the portion of a verdict line after the identifier's colon
     * @return its leading run of letters, upper-cased, or empty when it starts with no letter
     */
    static String leadingWord(String text) {
        int start = 0;
        while (start < text.length() && !Character.isLetter(text.charAt(start))) start++;
        int end = start;
        while (end < text.length() && Character.isLetter(text.charAt(end))) end++;
        return text.substring(start, end).toUpperCase(Locale.ROOT);
    }

    /**
     * One changed class a review considers, identified by its repository-relative path and the git
     * blob id of the content it was selected at. A review's own candidate type extends this with what
     * its risk gate found.
     */
    static class ChangedClass {

        /** The repository-relative path of the class. */
        private final String path;

        /** The git blob id of the class's content when it was selected. */
        private final String blobId;

        /**
         * Creates a changed class.
         *
         * @param path   the repository-relative path
         * @param blobId the git blob id of the content it was selected at
         */
        ChangedClass(String path, String blobId) {
            this.path = path;
            this.blobId = blobId;
        }

        /**
         * Returns the class's repository-relative path.
         *
         * @return the path
         */
        String path() { return path; }

        /**
         * Returns the git blob id of the content the class was selected at.
         *
         * @return the blob id
         */
        String blobId() { return blobId; }

        /**
         * Returns the class's simple name.
         *
         * @return the simple name, without package or {@code .java} extension
         */
        String simpleName() { return simpleName(path); }

        /**
         * Returns the simple name of the class at a path, for a class not yet selected.
         *
         * @param path a repository-relative class path
         * @return the simple name, without package or {@code .java} extension
         */
        static String simpleName(String path) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            return name.endsWith(".java") ? name.substring(0, name.length() - ".java".length()) : name;
        }

        /**
         * Returns the root of the module that holds the class.
         *
         * @return the part of the path before {@code /src/main/java/} or {@code /src/test/java/}, or
         *         empty for a root module
         */
        String moduleRoot() {
            for (String root : List.of("/" + MAIN_SOURCES, "/" + TEST_SOURCES)) {
                int src = path.indexOf(root);
                if (src > 0) return path.substring(0, src);
            }
            return "";
        }

        /**
         * Whether a verdict identifier is this class's full repository-relative path. Paths are
         * unique, so a path identifier names exactly this class.
         *
         * @param identifier the text before a verdict's colon, with decoration already removed
         * @return whether it is this class's path
         */
        boolean isNamedBy(String identifier) { return path.equals(identifier); }

        /**
         * Whether a verdict identifier names this class by a looser form than its full path: its bare
         * simple name, its simple name with the {@code .java} suffix, a path ending in that file name,
         * or a fully-qualified name ending in that simple name. A session writes the class name in
         * whatever form reads naturally, so these forms must be recognised or a verdict the rule
         * cannot read becomes a class it reviews again and again.
         *
         * @param identifier the text before a verdict's colon, with decoration already removed
         * @return whether the identifier names this class by a non-path form
         */
        boolean isNamedLooselyBy(String identifier) {
            String simple = simpleName();
            return identifier.equals(simple)
                    || identifier.equals(simple + ".java")
                    || identifier.endsWith("/" + simple + ".java")
                    || identifier.endsWith("." + simple);
        }
    }
}
