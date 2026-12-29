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

package io.flowtree.git;

import org.almostrealism.io.ConsoleFeatures;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Encapsulates all git and general subprocess execution for jobs that
 * need to interact with a git repository.
 *
 * <p>This class extracts the process execution concerns from
 * {@link GitManagedJob}, providing a reusable interface for running
 * git commands, querying branch state, and cloning repositories.
 * Every {@link ProcessBuilder} created by this class is configured
 * with:</p>
 * <ul>
 *   <li>The working directory supplied at construction time</li>
 *   <li>A non-interactive SSH command
 *       ({@code ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes})</li>
 *   <li>Git identity environment variables ({@code GIT_AUTHOR_NAME},
 *       {@code GIT_COMMITTER_NAME}, {@code GIT_AUTHOR_EMAIL},
 *       {@code GIT_COMMITTER_EMAIL}) when a git identity is provided</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * GitOperations git = new GitOperations("/path/to/repo", "task-42");
 * git.setGitUserName("bot");
 * git.setGitUserEmail("bot@example.com");
 *
 * int exitCode = git.execute("status", "--porcelain");
 * String branch = git.getCurrentBranch();
 * boolean exists = git.branchExists("feature/foo");
 * }</pre>
 *
 * @author Michael Murray
 * @see GitManagedJob
 */
public class GitOperations implements ConsoleFeatures {

    /** SSH command used to prevent interactive prompts in headless environments. */
    private static final String SSH_COMMAND =
            "ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes";

    /**
     * Well-known paths where git may be installed on macOS and Linux.
     * Checked in order when the bare {@code "git"} command cannot be found
     * on the inherited {@code PATH}.
     */
    private static final String[] GIT_SEARCH_PATHS = {
            "/usr/local/bin/git",
            "/opt/homebrew/bin/git",
            "/usr/bin/git"
    };

    /** Resolved git command, cached after first lookup. */
    private static volatile String resolvedGitCommand;

    /**
     * Directories that should be present on {@code PATH} for subprocess
     * execution. On macOS, when the JVM is launched from a non-login
     * context (LaunchAgent, daemon, container entry point), the inherited
     * {@code PATH} may be minimal. This list covers the standard system
     * directories plus common installation targets for tools like
     * {@code git}, {@code claude}, {@code gh}, and {@code node}.
     *
     * <p>The user home {@code ~/.local/bin} entry is resolved at runtime
     * via {@link #EXTRA_PATH_HOME_LOCAL}.</p>
     */
    private static final String[] EXTRA_PATH_DIRS = {
            "/bin",
            "/usr/bin",
            "/usr/sbin",
            "/usr/local/bin",
            "/opt/homebrew/bin"
    };

    /** {@code ~/.local/bin} — resolved once from the {@code user.home} property. */
    private static final String EXTRA_PATH_HOME_LOCAL =
            System.getProperty("user.home") + File.separator + ".local" + File.separator + "bin";

    /** Directory in which git commands are executed; {@code null} uses the JVM cwd. */
    private final String workingDirectory;

    /** Identifier used in log message formatting. */
    private final String taskId;

    /** Git author and committer name applied via {@code GIT_AUTHOR_NAME} and {@code GIT_COMMITTER_NAME}. */
    private String gitUserName;

    /** Git author and committer email applied via {@code GIT_AUTHOR_EMAIL} and {@code GIT_COMMITTER_EMAIL}. */
    private String gitUserEmail;

    /**
     * Additional environment variables applied to every git process this
     * instance starts, such as {@code GIT_INDEX_FILE} for work against an
     * index other than the repository's own.
     */
    private final Map<String, String> environment = new LinkedHashMap<>();

    /**
     * The arguments, exit code and combined standard output and standard
     * error of one git invocation, for a caller that must report why a
     * command failed rather than only that it did.
     *
     * @param args     the git sub-command and its arguments
     * @param exitCode the process exit code (0 indicates success)
     * @param output   the combined standard output and standard error
     */
    public record Result(List<String> args, int exitCode, String output) {

        /**
         * Returns whether the command exited zero.
         *
         * @return {@code true} on success
         */
        public boolean succeeded() {
            return exitCode == 0;
        }

        /**
         * Describes the invocation and how it ended, in the form a person
         * reading an error needs: the command, its exit code and git's own
         * message.
         *
         * @return e.g. {@code "git add -- a.txt failed (exit 128): fatal: ..."}
         */
        public String describe() {
            return "git " + String.join(" ", args)
                    + (succeeded() ? " succeeded" : " failed (exit " + exitCode + ")")
                    + (output.isBlank() ? "" : ": " + output.trim());
        }

        /**
         * Returns this result if the command succeeded, and otherwise throws
         * with its {@link #describe() description}, for a caller that cannot
         * continue past a failed command.
         *
         * @return this result
         * @throws IOException if the command exited non-zero
         */
        public Result requireSuccess() throws IOException {
            if (!succeeded()) {
                throw new IOException(describe());
            }
            return this;
        }

        /**
         * Reads the result of a yes-or-no query, which exits 0 for yes and 1 for no.
         *
         * @return whether git answered yes
         * @throws IOException for any other exit code: git failed and answered nothing
         */
        public boolean isYes() throws IOException {
            return exitCode != 1 && requireSuccess().succeeded();
        }
    }

    /**
     * Creates a new {@code GitOperations} instance.
     *
     * @param workingDirectory the directory in which git commands will be
     *                         executed; may be {@code null} to use the JVM's
     *                         current working directory
     * @param taskId           an identifier used in log message formatting;
     *                         may be {@code null}
     */
    public GitOperations(String workingDirectory, String taskId) {
        this.workingDirectory = workingDirectory;
        this.taskId = taskId;
    }

    /**
     * Sets the git user name applied to all git process environments.
     *
     * @param gitUserName the name to set as {@code GIT_AUTHOR_NAME} and
     *                    {@code GIT_COMMITTER_NAME}
     */
    public void setGitUserName(String gitUserName) {
        this.gitUserName = gitUserName;
    }

    /**
     * Sets the git user email applied to all git process environments.
     *
     * @param gitUserEmail the email to set as {@code GIT_AUTHOR_EMAIL} and
     *                     {@code GIT_COMMITTER_EMAIL}
     */
    public void setGitUserEmail(String gitUserEmail) {
        this.gitUserEmail = gitUserEmail;
    }

    /**
     * Returns the git user name, or {@code null} if not set.
     *
     * @return the git user name
     */
    public String getGitUserName() {
        return gitUserName;
    }

    /**
     * Returns the git user email, or {@code null} if not set.
     *
     * @return the git user email
     */
    public String getGitUserEmail() {
        return gitUserEmail;
    }

    /**
     * Sets an environment variable for every git process this instance
     * starts. Used, for example, to point {@code GIT_INDEX_FILE} at a
     * temporary index so a commit can be assembled without touching the
     * repository's own index.
     *
     * @param name  the variable name
     * @param value the value, or {@code null} to stop setting it
     */
    public void setEnvironmentVariable(String name, String value) {
        if (value == null) {
            environment.remove(name);
        } else {
            environment.put(name, value);
        }
    }

    /**
     * Returns whether a merge is currently in progress in this instance's
     * working directory, detected by the presence of {@code .git/MERGE_HEAD}.
     *
     * <p>Use this before invoking {@code git merge --abort} to avoid the
     * expected non-zero exit (and associated warning log) when no merge is
     * active.</p>
     *
     * @return {@code true} if a merge is in progress, {@code false} otherwise
     */
    public boolean isMergeInProgress() {
        return isMergeInProgress(workingDirectory);
    }

    /**
     * Returns whether a merge is currently in progress in {@code workingDirectory},
     * detected by the presence of {@code .git/MERGE_HEAD}.
     *
     * @param workingDirectory the repository working directory; {@code null}
     *                         is treated as the JVM's current working directory
     * @return {@code true} if a merge is in progress, {@code false} otherwise
     */
    public static boolean isMergeInProgress(String workingDirectory) {
        File base = (workingDirectory == null || workingDirectory.isEmpty())
                ? new File(".") : new File(workingDirectory);
        return new File(base, ".git/MERGE_HEAD").exists();
    }

    /**
     * Returns whether {@code workingDirectory} has uncommitted changes to
     * files that are not in the standard exclusion set (see
     * {@link #isExcludedPath(String)}).
     *
     * <p>This is a static helper so it can be called for both the primary
     * repository and each dependent repository without constructing a full
     * {@link GitOperations} instance.</p>
     *
     * @param workingDirectory the repository root to inspect; {@code null}
     *                         means the JVM's current working directory
     * @return {@code true} if meaningful uncommitted changes exist,
     *         {@code false} on no changes or I/O error
     */
    public static boolean hasUncommittedChanges(String workingDirectory) {
        for (String file : getChangedFiles(workingDirectory)) {
            if (!isExcludedPath(file)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns every file reported as changed by
     * {@code git status --porcelain -z -uall} in {@code workingDirectory}:
     * modified, added, deleted, and untracked files. Untracked files are
     * listed individually ({@code -uall}) rather than collapsed to their
     * containing directory, so that each one can be evaluated on its own by
     * a staging guardrail. For a renamed file, only the post-rename path is
     * returned (see {@link #parseChangedFiles(String)}).
     *
     * <p>Returns every changed path verbatim, with no exclusions applied —
     * callers that only care whether <em>meaningful</em> work exists filter
     * the result themselves with {@link #isExcludedPath(String)}, as
     * {@link #hasUncommittedChanges(String)} does.</p>
     *
     * <p>Empty (never {@code null}) on any I/O error, since this is a
     * read-only status query used for previews and summaries where
     * under-reporting is harmless. A caller that is about to treat an empty
     * result as license to skip real work — as the commit path does — must
     * use {@link #requireChangedFiles(String)} instead, which distinguishes
     * a genuinely clean tree from a failed status query.</p>
     *
     * @param workingDirectory the repository root to inspect; {@code null}
     *                         means the JVM's current working directory
     * @return the changed file paths, in the order git reported them
     */
    public static List<String> getChangedFiles(String workingDirectory) {
        return StatusEntry.paths(queryChangedFiles(workingDirectory).entries());
    }

    /**
     * Returns every file reported as changed, exactly like
     * {@link #getChangedFiles(String)}, but throws rather than returning an
     * empty list when the underlying {@code git status} query itself fails.
     *
     * <p>Use this where an empty result is about to be read as "nothing to
     * commit" and short-circuit real work: a status query that failed (bad
     * working directory, git not on {@code PATH}, process interrupted) must
     * not be indistinguishable from a tree with no changes, or a real,
     * uncommitted fix can disappear silently while the job reports success.</p>
     *
     * @param workingDirectory the repository root to inspect; {@code null}
     *                         means the JVM's current working directory
     * @return the changed file paths, in the order git reported them
     * @throws IOException if the {@code git status} query could not be run
     *                      or exited with a non-zero code
     */
    public static List<String> requireChangedFiles(String workingDirectory) throws IOException {
        return StatusEntry.paths(requireStatusEntries(workingDirectory));
    }

    /**
     * Returns every changed file like {@link #requireChangedFiles(String)}, but
     * with {@code --ignore-submodules=dirty} so a submodule reported as changed
     * only because its own working tree is dirty — its recorded commit
     * unchanged, so the parent commit has nothing to record for it — is left
     * out. A submodule whose recorded commit changed is still reported.
     *
     * <p>Used to verify a commit captured what was staged: a submodule that is
     * merely dirty stays listed even after the parent gitlink is committed, and
     * must not read as a staged change the commit dropped.</p>
     *
     * @param workingDirectory the repository root to inspect; {@code null}
     *                         means the JVM's current working directory
     * @return the changed file paths, excluding dirty-only submodules
     * @throws IOException if the {@code git status} query could not be run
     *                      or exited with a non-zero code
     */
    public static List<String> requireChangedFilesIgnoringSubmoduleDirt(String workingDirectory)
            throws IOException {
        return StatusEntry.paths(queryChangedFiles(workingDirectory, true).require(workingDirectory));
    }

    /**
     * Returns which of {@code paths} are still reported as changed in
     * {@code workingDirectory}, ignoring a submodule that is only dirty in its
     * own working tree (see {@link #requireChangedFilesIgnoringSubmoduleDirt}).
     *
     * <p>Answers whether a set of paths that something expected to be clean —
     * for example files reported as staged, after the commit that was meant to
     * capture them — still show as uncommitted changes. A path whose change
     * truly landed is clean afterward whatever its name; one git handled under
     * a different name than its real one (the historical spaced-path drop, where
     * the non-{@code -z} porcelain quoted a real path into a name no file
     * carries) stages as a no-op and stays changed, so it appears here.</p>
     *
     * @param workingDirectory the repository root to inspect; {@code null}
     *                         means the JVM's current working directory
     * @param paths            the paths to test against the current changes
     * @return the members of {@code paths} still reported as changed, in the
     *         iteration order of {@code paths}
     * @throws IOException if the {@code git status} query could not be run
     *                      or exited with a non-zero code
     */
    public static List<String> pathsStillChanged(String workingDirectory, Collection<String> paths)
            throws IOException {
        if (paths.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> changed = new LinkedHashSet<>(
                requireChangedFilesIgnoringSubmoduleDirt(workingDirectory));
        List<String> stillChanged = new ArrayList<>();
        for (String path : paths) {
            if (changed.contains(path)) {
                stillChanged.add(path);
            }
        }
        return stillChanged;
    }

    /**
     * Returns every {@link StatusEntry} reported by
     * {@code git status --porcelain -z -uall} in {@code workingDirectory} —
     * the status code as well as the path — for callers that act on the kind
     * of change, such as a merge-conflict scan selecting
     * {@linkplain StatusEntry#isUnmerged() unmerged} entries.
     *
     * <p>Only git's standard output is parsed. A warning git writes to
     * standard error (for example an unreadable directory) is kept out of the
     * NUL-separated listing, where it would otherwise fuse with the first
     * field and corrupt or drop that entry. A query that cannot be run or
     * exits non-zero throws, exactly as {@link #requireChangedFiles(String)}
     * does.</p>
     *
     * @param workingDirectory the repository root to inspect; {@code null}
     *                         means the JVM's current working directory
     * @return the status entries, in the order git reported them
     * @throws IOException if the {@code git status} query could not be run
     *                      or exited with a non-zero code
     */
    public static List<StatusEntry> requireStatusEntries(String workingDirectory) throws IOException {
        return queryChangedFiles(workingDirectory).require(workingDirectory);
    }

    /**
     * Returns a digest of the working tree's uncommitted state: the path,
     * current content and executable bit (which git tracks, so a mode-only
     * change is a change) of every file {@code git status} reports as changed,
     * except the scratch paths {@link #isExcludedPath(String)} names (session
     * output, build output, harness artifacts), plus the given extra paths,
     * which are included whether git reports or ignores them. Two equal
     * fingerprints mean nothing uncommitted outside scratch space changed in
     * between; it says nothing about committed history.
     *
     * @param workingDirectory the repository root to inspect; {@code null}
     *                         means the JVM's current working directory
     * @param extraPaths       repository-relative paths to include whether or
     *                         not git reports them
     * @return a hex SHA-256 digest of the uncommitted state
     * @throws IOException if the {@code git status} query fails or a changed
     *                     file cannot be read
     */
    public static String fingerprintUncommittedState(String workingDirectory, String... extraPaths)
            throws IOException {
        Set<String> paths = new TreeSet<>();
        for (String path : requireChangedFiles(workingDirectory)) {
            if (!isExcludedPath(path)) paths.add(path);
        }
        paths.addAll(Arrays.asList(extraPaths));
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is unavailable", e);
        }
        File root = workingDirectory != null ? new File(workingDirectory) : new File(".");
        for (String path : paths) {
            digest.update(path.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            File file = new File(root, path);
            // A length prefix keeps one file's bytes from reading as the next
            // file's path; -1 marks a path with no regular file behind it.
            byte[] content = file.isFile() ? Files.readAllBytes(file.toPath()) : null;
            digest.update(ByteBuffer.allocate(Long.BYTES).putLong(content != null ? content.length : -1).array());
            if (content != null) digest.update(content);
            digest.update((byte) (file.canExecute() ? 1 : 0));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Runs {@code git status --porcelain -z -uall} in {@code workingDirectory}
     * and parses its output, recording whether the query itself succeeded
     * separately from whether any changed files were found.
     *
     * @param workingDirectory the repository root to inspect; {@code null}
     *                         means the JVM's current working directory
     * @return the parsed files and whether the underlying query succeeded
     */
    private static ChangedFilesResult queryChangedFiles(String workingDirectory) {
        return queryChangedFiles(workingDirectory, false);
    }

    /**
     * Runs {@code git status --porcelain -z -uall} in {@code workingDirectory}
     * and parses its output, optionally ignoring a submodule that is only dirty
     * in its own working tree.
     *
     * @param workingDirectory    the repository root to inspect; {@code null}
     *                            means the JVM's current working directory
     * @param ignoreSubmoduleDirt when {@code true}, add
     *                            {@code --ignore-submodules=dirty} so a submodule
     *                            whose recorded commit is unchanged but whose own
     *                            working tree has modified or untracked content is
     *                            not reported (the parent commit carries nothing
     *                            for it); a submodule with a changed recorded
     *                            commit is still reported
     * @return the parsed files and whether the underlying query succeeded
     */
    private static ChangedFilesResult queryChangedFiles(String workingDirectory,
                                                        boolean ignoreSubmoduleDirt) {
        try {
            List<String> command = new ArrayList<>(List.of(
                    resolveGitCommand(), "status", "--porcelain", "-z", "-uall"));
            if (ignoreSubmoduleDirt) {
                command.add("--ignore-submodules=dirty");
            }
            ProcessBuilder pb = new ProcessBuilder(command);
            if (workingDirectory != null) {
                pb.directory(new File(workingDirectory));
            }
            // Discard stderr so a git failure is never mis-parsed as a changed
            // file and a warning-heavy status cannot fill the stderr pipe and
            // block git; read raw bytes so -z's NUL separators survive intact.
            augmentPath(pb);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process process = pb.start();
            String statusOutput = new String(
                    process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                return new ChangedFilesResult(new ArrayList<>(), false);
            }

            return new ChangedFilesResult(StatusEntry.parseAll(statusOutput), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ChangedFilesResult(new ArrayList<>(), false);
        } catch (IOException e) {
            return new ChangedFilesResult(new ArrayList<>(), false);
        }
    }

    /**
     * Parses the output of {@code git status --porcelain -z} into the list of
     * changed file paths it reports. The {@code -z} form is required: the
     * default ({@code \n}-terminated) form C-quotes any path that contains a
     * space, a {@code "}, a control character, or (with {@code core.quotePath})
     * a non-ASCII byte — wrapping it in double quotes and escaping it — which
     * this parser would then carry through verbatim, so that a working-tree
     * edit to {@code dir/a b.txt} would be looked up (and staged) as the
     * non-existent path {@code "dir/a b.txt"}. The {@code -z} form never quotes:
     * each entry is a two-character status code, a space, and the raw path,
     * terminated by a NUL byte, and a rename or copy entry ({@code R}/{@code C})
     * is followed by its original path as its own NUL-terminated field, which is
     * discarded here so only the post-rename path is returned.
     *
     * <p>This is the shared porcelain-parsing step behind both
     * {@link #getChangedFiles(String)} (which runs the query itself) and
     * callers that have already captured {@code -z} status output through
     * another git invocation. It makes no assumption about the {@code -u} mode
     * used to produce the output: whether untracked files are listed
     * individually or collapsed is decided by the command that generated
     * {@code statusOutput}, not by this parser. A field too short to hold a
     * status code and a path (such as a trailing newline a line-buffered reader
     * appended after the final NUL) is ignored, and blank paths are dropped.</p>
     *
     * @param statusOutput the raw output of a
     *                     {@code git status --porcelain -z} invocation
     * @return the changed file paths, in the order git reported them
     */
    public static List<String> parseChangedFiles(String statusOutput) {
        return StatusEntry.paths(StatusEntry.parseAll(statusOutput));
    }

    /**
     * The outcome of a {@code git status --porcelain} query: the files it
     * found, and whether the query itself completed successfully. A failed
     * query always carries an empty file list, but an empty file list does
     * not by itself mean the query failed — the two are tracked separately
     * so callers can tell a clean tree from a query that never ran.
     *
     * @param entries        the status entries found; empty when the query failed
     * @param querySucceeded whether the underlying query ran and exited zero
     */
    private record ChangedFilesResult(List<StatusEntry> entries, boolean querySucceeded) {
        /** Returns the entries, or throws when the query of {@code workingDirectory} failed. */
        List<StatusEntry> require(String workingDirectory) throws IOException {
            if (querySucceeded) return entries;
            throw new IOException("git status query failed in "
                    + (workingDirectory != null ? workingDirectory : "."));
        }
    }

    /**
     * Executes a git command and returns the process exit code.
     *
     * <p>The command is constructed as {@code git <args>}. Standard error
     * is merged into standard output. If the process exits with a non-zero
     * code, the combined output is logged as a warning.</p>
     *
     * @param args the git sub-command and its arguments
     *             (e.g., {@code "status", "--porcelain"})
     * @return the process exit code (0 indicates success)
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     *                              while waiting for the process
     */
    public int execute(String... args) throws IOException, InterruptedException {
        Result result = executeForResult(args);
        if (!result.succeeded()) {
            warn(result.describe());
        }
        return result.exitCode();
    }

    /**
     * Records the working-tree state of {@code path} in the index: its
     * content when the path exists, and its removal when it does not.
     *
     * <p>A path absent from the working tree is staged with
     * {@code git rm --cached --ignore-unmatch} rather than {@code git add}.
     * The two agree for an ordinary deletion, but {@code git add} fails with
     * "pathspec did not match any files" when the path is also gone from the
     * index, which is the state {@code git rm} leaves, for example when a
     * modify/delete merge conflict is resolved by taking the deletion.</p>
     *
     * <p>A path that is in none of the working tree, the index, {@code HEAD},
     * and (during a merge) {@code MERGE_HEAD} is not a deletion of anything, so
     * staging it would record nothing while {@code --ignore-unmatch} reported
     * success — the silent no-op behind the spaced-path drop, where the
     * non-{@code -z} porcelain quoted a real path into a name no file carries.
     * Such a path fails here with a {@linkplain Result#succeeded() failed}
     * result naming it, rather than passing for a staged change that never
     * enters the commit.</p>
     *
     * @param path the path, relative to the working directory
     * @return the git invocation's result
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     */
    public Result stage(String path) throws IOException, InterruptedException {
        if (existsInWorkingTree(path)) {
            return executeForResult("add", "--", path);
        }
        if (!canStageRemovalOf(path)) {
            return new Result(List.of("rm", "--cached", "--", path), 128,
                    "fatal: pathspec '" + path + "' did not match any file in the working tree,"
                            + " the index, HEAD, or MERGE_HEAD, so there is nothing to stage for it");
        }
        return executeForResult("rm", "--cached", "--quiet", "--ignore-unmatch", "--", path);
    }

    /**
     * Returns whether git knows {@code path} as something it could stage a
     * removal of: a path tracked in the index, present in {@code HEAD}, or
     * present in an in-progress merge's {@code MERGE_HEAD}. On an unborn
     * {@code HEAD} the {@code HEAD} lookup simply fails, leaving the other
     * checks to decide; when no merge is in progress the {@code MERGE_HEAD}
     * lookup fails the same way.
     *
     * <p>The {@code MERGE_HEAD} case matters for a merge-resolution deletion:
     * when the merged branch added a file the agent resolves by removing it,
     * {@code git rm} has already taken it out of both the index and the working
     * tree and it was never in {@code HEAD}, so only {@code MERGE_HEAD} still
     * carries it. Without that check the already-staged deletion would be
     * mistaken for an unknown path and abort an otherwise committable merge.</p>
     *
     * @param path the path, relative to the working directory
     * @return {@code true} when the path is in the index, {@code HEAD}, or {@code MERGE_HEAD}
     * @throws IOException          if a process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     */
    private boolean canStageRemovalOf(String path) throws IOException, InterruptedException {
        return executeForResult("ls-files", "--error-unmatch", "--", path).succeeded()
                || executeForResult("cat-file", "-e", "HEAD:" + path).succeeded()
                || executeForResult("cat-file", "-e", "MERGE_HEAD:" + path).succeeded();
    }

    /**
     * Returns whether {@code path}'s state in both the index and the working
     * tree is exactly its state in {@code commit}: identical content, or
     * absent from all three. A comparison git cannot make reads as a
     * mismatch.
     *
     * @param path   the path, relative to the working directory
     * @param commit the commit to compare against
     * @return {@code true} when the index and working tree both match the commit
     * @throws IOException          if a process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     */
    public boolean matchesCommit(String path, String commit) throws IOException, InterruptedException {
        boolean inCommit = executeForResult("cat-file", "-e", commit + ":" + path).succeeded();
        return existsInWorkingTree(path) == inCommit
                && executeForResult("diff", "--quiet", commit, "--", path).succeeded()
                && executeForResult("diff", "--cached", "--quiet", commit, "--", path).succeeded();
    }

    /**
     * Returns whether {@code path} exists in the working tree, counting a
     * symbolic link as present whatever it points to.
     *
     * @param path the path, relative to the working directory
     * @return {@code true} when the path exists
     */
    private boolean existsInWorkingTree(String path) {
        File root = workingDirectory != null ? new File(workingDirectory) : new File(".");
        return Files.exists(new File(root, path).toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Executes a git command and returns both its exit code and its combined
     * standard output and standard error, without logging anything.
     *
     * <p>{@link #execute} reports only the exit code and
     * {@link #executeWithOutput} only the output; a caller that must say
     * <em>why</em> a command failed (to put git's own message in an error a
     * person will read) needs both from the same invocation.</p>
     *
     * @param args the git sub-command and its arguments
     * @return the exit code and output
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     *                              while waiting for the process
     */
    public Result executeForResult(String... args) throws IOException, InterruptedException {
        return runGit(false, args);
    }

    /**
     * Executes a git command and returns its exit code and <em>standard
     * output only</em>, with standard error discarded rather than merged.
     *
     * <p>{@link #executeForResult} and {@link #executeWithOutput} merge stderr
     * into the output, which is what a caller reporting <em>why</em> a command
     * failed wants but is wrong for a {@code -z} (NUL-delimited) listing: a
     * warning git prints to stderr would join onto the first NUL field and
     * corrupt that path. This reads stdout as raw bytes so the NUL separators
     * survive intact.</p>
     *
     * @param args the git sub-command and its arguments, typically a
     *             {@code -z} listing such as {@code "diff", "--name-only", "-z"}
     * @return the exit code and standard output
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     *                              while waiting for the process
     */
    public Result executeForStdout(String... args) throws IOException, InterruptedException {
        return runGit(true, args);
    }

    /**
     * Runs {@code git <args>} and returns its exit code and output.
     *
     * @param stdoutOnly when {@code true}, standard error is discarded and
     *                   standard output is read as raw bytes so {@code -z} NUL
     *                   separators survive; when {@code false}, standard error
     *                   is merged into the output a caller reads to report why
     *                   a command failed
     * @param args       the git sub-command and its arguments
     * @return the exit code and output
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     *                              while waiting for the process
     */
    private Result runGit(boolean stdoutOnly, String... args)
            throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(resolveGitCommand());
        command.addAll(Arrays.asList(args));

        ProcessBuilder pb = new ProcessBuilder(command);
        configureGitProcess(pb, stdoutOnly);

        Process process = pb.start();
        String output = stdoutOnly
                ? new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                : readProcessOutput(process);
        return new Result(List.of(args), process.waitFor(), output);
    }

    /**
     * A git operation that returns a process exit code, for use with
     * {@link #retryTransient(int, long, GitStep)}.
     */
    @FunctionalInterface
    public interface GitStep {
        /**
         * Runs the git operation once.
         *
         * @return the process exit code (0 indicates success)
         * @throws IOException          if the process cannot be started
         * @throws InterruptedException if the current thread is interrupted
         */
        int run() throws IOException, InterruptedException;
    }

    /**
     * Runs a git step that returns an exit code, retrying a non-zero result
     * with bounded backoff. A non-fast-forward sync, a lock held by a
     * concurrent process, or a brief network failure clears on its own far
     * more often than not, so the step is attempted up to {@code maxAttempts}
     * times, sleeping {@code baseBackoffMillis * attempt} between tries.
     *
     * <p>Returns {@code 0} as soon as any attempt succeeds, or the last
     * attempt's non-zero exit code when every attempt is spent. The caller
     * decides what an exhausted failure means — typically a
     * {@link TransientGitException} — so this method stays a pure policy with
     * no opinion about how the failure is reported.</p>
     *
     * @param maxAttempts      the most times to run the step (at least 1)
     * @param baseBackoffMillis the backoff unit; the wait before attempt
     *                          {@code n+1} is {@code baseBackoffMillis * n}
     *                          (pass 0 to disable the wait, as tests do)
     * @param step             the git operation to run
     * @return 0 on the first success, else the final non-zero exit code
     * @throws IOException          if the step cannot be started
     * @throws InterruptedException if the thread is interrupted while running
     *                              or waiting between attempts
     */
    public static int retryTransient(int maxAttempts, long baseBackoffMillis, GitStep step)
            throws IOException, InterruptedException {
        int attempts = Math.max(1, maxAttempts);
        int exitCode = 0;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            exitCode = step.run();
            if (exitCode == 0) {
                return 0;
            }
            if (attempt < attempts && baseBackoffMillis > 0) {
                Thread.sleep(baseBackoffMillis * attempt);
            }
        }
        return exitCode;
    }

    /**
     * Executes a git command and returns the standard output.
     *
     * <p>The command is constructed as {@code git <args>}. Standard error
     * is merged into standard output. The full output is returned
     * regardless of the exit code.</p>
     *
     * @param args the git sub-command and its arguments
     * @return the combined standard output and standard error
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     *                              while waiting for the process
     */
    public String executeWithOutput(String... args) throws IOException, InterruptedException {
        return executeForResult(args).output();
    }

    /**
     * Returns the name of the currently checked-out branch.
     *
     * @return the current branch name (e.g., {@code "master"})
     * @throws IOException          if the git process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     */
    public String getCurrentBranch() throws IOException, InterruptedException {
        return executeWithOutput("rev-parse", "--abbrev-ref", "HEAD").trim();
    }

    /**
     * Checks whether a branch exists locally or on the remote {@code origin}.
     *
     * <p>The check first looks for a local ref at
     * {@code refs/heads/<branch>}, then for a remote ref at
     * {@code refs/remotes/origin/<branch>}.</p>
     *
     * @param branch the branch name to look up
     * @return {@code true} if the branch exists locally or on origin
     * @throws IOException          if the git process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     */
    public boolean branchExists(String branch) throws IOException, InterruptedException {
        return refExists("refs/heads/" + branch) || refExists("refs/remotes/origin/" + branch);
    }

    /**
     * Returns whether a ref exists in this repository.
     *
     * @param ref the fully qualified ref, such as {@code refs/remotes/origin/master}
     * @return {@code true} when the ref exists
     * @throws IOException          if git cannot be run or fails
     * @throws InterruptedException if the current thread is interrupted
     */
    public boolean refExists(String ref) throws IOException, InterruptedException {
        return executeForResult("show-ref", "--verify", "--quiet", ref).isYes();
    }

    /**
     * Returns whether {@code ancestor} is an ancestor of, or the same commit as,
     * {@code descendant}. An unknown revision is a failure, not a {@code false}.
     *
     * @param ancestor   the possible ancestor
     * @param descendant the possible descendant
     * @return {@code true} when {@code descendant} contains {@code ancestor}
     * @throws IOException          if git cannot be run or fails
     * @throws InterruptedException if the current thread is interrupted
     */
    public boolean isAncestor(String ancestor, String descendant) throws IOException, InterruptedException {
        return executeForResult("merge-base", "--is-ancestor", ancestor, descendant).isYes();
    }

    /**
     * Returns the full hash a revision resolves to.
     *
     * @param name the revision, such as {@code HEAD} or {@code origin/master}
     * @return the hash, or an empty string when the revision does not exist
     * @throws IOException          if git cannot be run or fails
     * @throws InterruptedException if the current thread is interrupted
     */
    public String revision(String name) throws IOException, InterruptedException {
        Result result = executeForStdout("rev-parse", "--verify", "--quiet", name);
        return result.isYes() ? result.output().trim() : "";
    }

    /**
     * Checks whether an {@code origin} remote is configured for this repository.
     * A repository with none has no remote refs to fetch or compare against, so
     * a caller can skip remote-dependent steps rather than treating the absence
     * as a fetch failure.
     *
     * @return {@code true} if an {@code origin} remote is configured
     * @throws IOException          if the git process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     */
    public boolean hasOriginRemote() throws IOException, InterruptedException {
        return execute("remote", "get-url", "origin") == 0;
    }

    /**
     * Checks out {@code branch}, creating it from {@code startPoint} when it
     * exists neither locally nor on {@code origin} and {@code create} is
     * {@code true}.
     *
     * <p>A new branch is created with {@code --no-track}, so it does not
     * inherit the start point's upstream; the first push sets the upstream to
     * the branch's own remote counterpart explicitly. In a dry run the
     * checkout is only logged.</p>
     *
     * @param branch     the branch to be on
     * @param startPoint where to create it from when it does not exist
     * @param create     whether a missing branch may be created
     * @param dryRun     whether to log the checkout instead of performing it
     * @return {@code true} if the working tree is (or in a dry run would be) on the branch
     * @throws IOException          if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     */
    public boolean checkoutBranch(String branch, String startPoint, boolean create, boolean dryRun)
            throws IOException, InterruptedException {
        if (branch.equals(getCurrentBranch())) {
            log("Already on target branch: " + branch);
            return true;
        }

        boolean exists = branchExists(branch);
        if (!exists && !create) {
            warn("Target branch does not exist and createBranchIfMissing=false");
            return false;
        }

        if (dryRun) {
            log("DRY RUN: Would " + (exists ? "checkout" : "create and checkout") + " branch: " + branch);
            return true;
        }

        if (exists) {
            return execute("checkout", branch) == 0;
        }
        log("Creating new branch: " + branch + " from " + startPoint);
        return execute("checkout", "-b", branch, "--no-track", startPoint) == 0;
    }

    /**
     * Clones a git repository into the specified target path.
     *
     * <p>Parent directories are created as needed. The clone process
     * is configured with the non-interactive SSH command but does not
     * apply git identity variables (they are not relevant for clone).</p>
     *
     * @param repoUrl    the remote repository URL
     *                   (e.g., {@code "https://github.com/owner/repo.git"})
     * @param targetPath the local directory to clone into
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     * @throws IllegalArgumentException if {@code repoUrl} fails
     *         {@link RepositoryUrl#requireSafeRemote()}; no git process is started
     * @throws RuntimeException     if the clone exits with a non-zero code
     */
    public void cloneRepository(String repoUrl, String targetPath)
            throws IOException, InterruptedException {
        new RepositoryUrl(repoUrl).requireSafeRemote();
        File targetDir = new File(targetPath);
        File parentDir = targetDir.getParentFile();
        if (parentDir != null && !parentDir.exists()) {
            parentDir.mkdirs();
        }

        log("Cloning " + repoUrl + " into " + targetPath + "...");

        List<String> command = new ArrayList<>();
        command.add(resolveGitCommand());
        command.add("clone");
        command.add(repoUrl);
        command.add(targetPath);

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.environment().put("GIT_SSH_COMMAND", SSH_COMMAND);
        augmentPath(pb);

        Process process = pb.start();
        String output = readProcessOutput(process);

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException(
                    "Failed to clone " + repoUrl + " (exit " + exitCode + "): "
                            + output.trim());
        }

        log("Clone completed successfully");
    }

    /**
     * Executes an arbitrary (non-git) command and returns the exit code.
     *
     * <p>The working directory is set to the directory supplied at
     * construction time. Standard error is merged into standard output.
     * If the process exits with a non-zero code, the output is logged
     * as a warning.</p>
     *
     * @param command the command and its arguments
     *                (e.g., {@code "gh", "pr", "list"})
     * @return the process exit code
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     */
    public int executeCommand(String... command) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        configureProcess(pb);

        Process process = pb.start();
        String output = readProcessOutput(process);

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            warn(String.join(" ", command)
                    + " failed (exit " + exitCode + "): " + output.trim());
        }

        return exitCode;
    }

    /**
     * Executes an arbitrary (non-git) command and returns the standard output.
     *
     * <p>The working directory is set to the directory supplied at
     * construction time. Standard error is merged into standard output.</p>
     *
     * @param command the command and its arguments
     * @return the combined standard output and standard error
     * @throws IOException          if the process cannot be started
     * @throws InterruptedException if the current thread is interrupted
     */
    public String executeCommandWithOutput(String... command)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        configureProcess(pb);

        Process process = pb.start();
        String output = readProcessOutput(process);

        process.waitFor();
        return output;
    }

    /** {@inheritDoc} */
    @Override
    public String formatMessage(String msg) {
        if (taskId != null && !taskId.isEmpty()) {
            return "GitOperations [" + taskId + "]: " + msg;
        }
        return "GitOperations: " + msg;
    }

    /**
     * Resolves the absolute path to the {@code git} executable.
     *
     * <p>On macOS, when the JVM is launched from a non-login context
     * (LaunchAgent, daemon, or IDE), the inherited {@code PATH} may not
     * include directories like {@code /usr/local/bin} or
     * {@code /opt/homebrew/bin}. This method first attempts to use the
     * bare {@code "git"} command; if that fails, it probes
     * {@link #GIT_SEARCH_PATHS well-known installation paths}. The result
     * is cached for the lifetime of the JVM.</p>
     *
     * @return the path to a usable git executable (never {@code null})
     */
    public static String resolveGitCommand() {
        String cached = resolvedGitCommand;
        if (cached != null) {
            return cached;
        }

        // Try bare "git" first — works when PATH is correctly inherited
        try {
            Process probe = new ProcessBuilder("git", "--version")
                    .redirectErrorStream(true).start();
            probe.getInputStream().readAllBytes();
            if (probe.waitFor() == 0) {
                resolvedGitCommand = "git";
                return "git";
            }
        } catch (IOException | InterruptedException ignored) {
            // bare "git" not on PATH — fall through to search
        }

        for (String path : GIT_SEARCH_PATHS) {
            File candidate = new File(path);
            if (candidate.isFile() && candidate.canExecute()) {
                resolvedGitCommand = path;
                return path;
            }
        }

        // Last resort — return bare "git" and let the caller surface the error
        resolvedGitCommand = "git";
        return "git";
    }

    /**
     * Ensures that a {@link ProcessBuilder}'s {@code PATH} environment
     * variable includes all directories required for subprocess execution.
     *
     * <p>On macOS, JVM processes launched from non-login contexts inherit
     * a minimal {@code PATH} that may exclude directories like
     * {@code /usr/local/bin}, {@code /opt/homebrew/bin}, or
     * {@code ~/.local/bin}. This method inspects the current {@code PATH},
     * appends any missing directories from a well-known set, and writes
     * the result back into the process environment. Directories that do
     * not exist on disk are skipped.</p>
     *
     * <p>This method is idempotent — calling it multiple times on the
     * same {@link ProcessBuilder} has no additional effect.</p>
     *
     * @param pb the process builder whose environment will be augmented
     */
    public static void augmentPath(ProcessBuilder pb) {
        Map<String, String> env = pb.environment();
        String currentPath = env.getOrDefault("PATH", "");
        Set<String> present = new LinkedHashSet<>(Arrays.asList(currentPath.split(File.pathSeparator)));

        StringBuilder augmented = new StringBuilder(currentPath);
        String[] allDirs = new String[EXTRA_PATH_DIRS.length + 1];
        System.arraycopy(EXTRA_PATH_DIRS, 0, allDirs, 0, EXTRA_PATH_DIRS.length);
        allDirs[allDirs.length - 1] = EXTRA_PATH_HOME_LOCAL;

        for (String dir : allDirs) {
            if (!present.contains(dir) && new File(dir).isDirectory()) {
                augmented.append(File.pathSeparator).append(dir);
                present.add(dir);
            }
        }

        env.put("PATH", augmented.toString());
    }

    /**
     * Configures a {@link ProcessBuilder} for git command execution.
     *
     * <p>Sets the working directory, merges stderr into stdout, applies
     * the non-interactive SSH command, and injects git identity
     * environment variables when they have been provided.</p>
     *
     * @param pb the process builder to configure
     */
    private void configureGitProcess(ProcessBuilder pb, boolean stdoutOnly) {
        if (workingDirectory != null) {
            pb.directory(new File(workingDirectory));
        }
        if (stdoutOnly) {
            // Keep stderr off stdout so a git warning cannot fuse with the first
            // field of a -z (NUL-delimited) listing; the exit code still reports
            // failure and these callers read only the output.
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        } else {
            pb.redirectErrorStream(true);
        }
        augmentPath(pb);
        pb.environment().put("GIT_SSH_COMMAND", SSH_COMMAND);
        applyGitIdentity(pb);
        pb.environment().putAll(environment);
    }

    /**
     * Configures a {@link ProcessBuilder} for general command execution.
     *
     * <p>Sets the working directory, merges stderr into stdout, and
     * augments the {@code PATH} so that tools installed in common
     * locations are reachable.</p>
     *
     * @param pb the process builder to configure
     */
    private void configureProcess(ProcessBuilder pb) {
        if (workingDirectory != null) {
            pb.directory(new File(workingDirectory));
        }
        pb.redirectErrorStream(true);
        augmentPath(pb);
    }

    /**
     * Applies git identity environment variables to a {@link ProcessBuilder}.
     *
     * <p>Sets {@code GIT_AUTHOR_NAME}, {@code GIT_COMMITTER_NAME},
     * {@code GIT_AUTHOR_EMAIL}, and {@code GIT_COMMITTER_EMAIL} so the
     * identity is scoped to the process and never persisted in the
     * repository's local config.</p>
     *
     * @param pb the process builder to configure
     */
    private void applyGitIdentity(ProcessBuilder pb) {
        if (gitUserName != null && !gitUserName.isEmpty()) {
            pb.environment().put("GIT_AUTHOR_NAME", gitUserName);
            pb.environment().put("GIT_COMMITTER_NAME", gitUserName);
        }
        if (gitUserEmail != null && !gitUserEmail.isEmpty()) {
            pb.environment().put("GIT_AUTHOR_EMAIL", gitUserEmail);
            pb.environment().put("GIT_COMMITTER_EMAIL", gitUserEmail);
        }
    }

    /**
     * Reads all output from a process's input stream into a string.
     *
     * <p>Each line read from the process is appended followed by a {@code "\n"},
     * so the returned string always ends with a trailing newline when the
     * process produced any output, and is empty when it produced none. This is
     * the single reader for process output, shared by every command this
     * class runs; it uses no instance state and is therefore
     * {@code static}.</p>
     *
     * @param process the process to read from
     * @return the full output, with each line terminated by a newline
     * @throws IOException if reading fails
     */
    public static String readProcessOutput(Process process) throws IOException {
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append("\n");
            }
        }
        return output.toString();
    }

    /**
     * Pattern that matches new Java method declarations in a unified diff.
     * Matches lines beginning with {@code +} followed by an access modifier
     * and method name immediately before an opening parenthesis.
     */
    public static final Pattern NEW_METHOD_PATTERN = Pattern.compile(
            "^\\+[ \\t]+(?:public|private|protected)\\b.*\\b(\\w+)[ \\t]*\\(");

    /**
     * Returns {@code true} if {@code path} matches a scratch directory or file
     * that should be excluded from placement and change-set reviews.
     *
     * @param path the candidate file path (relative to the working directory)
     * @return {@code true} if the path should be excluded
     */
    public static boolean isExcludedPath(String path) {
        return path.isEmpty()
                || path.startsWith(".flowtree/")
                || path.contains("/.flowtree/")
                || path.startsWith("claude-output/")
                || path.startsWith(".claude/")
                || path.startsWith("target/")
                || path.equals("commit.txt")
                || path.equals(".flowtree.lock")
                || path.startsWith(".flowtree-locks/");
    }

    /**
     * Parses new-line entries ({@code +} prefix) from a unified diff and adds
     * any Java method names found to {@code sink}.
     *
     * @param diff the unified diff output
     * @param sink the set to add discovered method names to
     */
    public static void extractMethodNamesFromDiff(String diff, Set<String> sink) {
        for (String line : diff.split("\n")) {
            if (line.startsWith("+++") || line.startsWith("---")) continue;
            Matcher m = NEW_METHOD_PATTERN.matcher(line);
            if (m.find()) sink.add(m.group(1));
        }
    }

    /**
     * Reads a Java source file and adds all method names with a public/private/protected
     * access modifier to {@code sink}.
     *
     * @param relativePath path relative to the working directory (or absolute)
     * @param workDir      working directory, or {@code null}
     * @param sink         the set to add discovered method names to
     * @param warn         consumer for warning messages
     */
    public static void extractMethodNamesFromFile(String relativePath,
                                                   String workDir,
                                                   Set<String> sink,
                                                   Consumer<String> warn) {
        File file = workDir != null ? new File(workDir, relativePath) : new File(relativePath);
        if (!file.exists()) return;
        try {
            String source = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            for (String line : source.split("\n")) {
                Matcher m = NEW_METHOD_PATTERN.matcher("+ " + line);
                if (m.find()) sink.add(m.group(1));
            }
        } catch (IOException e) {
            warn.accept("Deduplication scan: cannot read " + relativePath + ": " + e.getMessage());
        }
    }

    /**
     * Scans the working tree for new Java method declarations introduced since
     * the base branch. Checks both tracked file diffs and untracked files.
     *
     * @param workDir    the working directory, or {@code null}
     * @param baseBranch the base branch name (e.g. {@code "master"})
     * @param warn       consumer for warning messages
     * @return deduplicated list of new method names, order-preserving
     */
    public static List<String> extractNewMethodNames(String workDir, String baseBranch,
                                                      Consumer<String> warn) {
        Set<String> seen = new LinkedHashSet<>();
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveGitCommand(), "diff", "origin/" + baseBranch, "--", "*.java");
            if (workDir != null) pb.directory(new File(workDir));
            pb.redirectErrorStream(true);
            augmentPath(pb);
            Process p = pb.start();
            String diff = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            extractMethodNamesFromDiff(diff, seen);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warn.accept("Deduplication scan: failed to diff tracked Java files: " + e.getMessage());
        } catch (IOException e) {
            warn.accept("Deduplication scan: failed to diff tracked Java files: " + e.getMessage());
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveGitCommand(), "ls-files", "--others", "--exclude-standard", "--", "*.java");
            if (workDir != null) pb.directory(new File(workDir));
            pb.redirectErrorStream(true);
            augmentPath(pb);
            Process p = pb.start();
            String listing = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            for (String rel : listing.split("\n")) {
                rel = rel.trim();
                if (!rel.isEmpty()) extractMethodNamesFromFile(rel, workDir, seen, warn);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warn.accept("Deduplication scan: failed to list untracked Java files: " + e.getMessage());
        } catch (IOException e) {
            warn.accept("Deduplication scan: failed to list untracked Java files: " + e.getMessage());
        }
        return new ArrayList<>(seen);
    }

    /**
     * Captures the unified diff of every change introduced on the branch
     * relative to {@code origin/<baseBranch>}, plus any uncommitted working
     * tree modifications. Used by reviewers that need to inspect the full
     * branch-vs-base delta in a single string.
     *
     * @param workDir    the working directory, or {@code null}
     * @param baseBranch the base branch name (e.g. {@code "master"})
     * @param warn       consumer for warning messages
     * @return the captured diff text; never {@code null}, possibly empty
     */
    public static String captureBranchDiff(String workDir, String baseBranch,
                                           Consumer<String> warn) {
        StringBuilder out = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveGitCommand(), "diff", "origin/" + baseBranch + "...HEAD");
            if (workDir != null) pb.directory(new File(workDir));
            pb.redirectErrorStream(true);
            augmentPath(pb);
            Process p = pb.start();
            out.append(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warn.accept("Review diff: failed to diff branch vs base: " + e.getMessage());
        } catch (IOException e) {
            warn.accept("Review diff: failed to diff branch vs base: " + e.getMessage());
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(resolveGitCommand(), "diff", "HEAD");
            if (workDir != null) pb.directory(new File(workDir));
            pb.redirectErrorStream(true);
            augmentPath(pb);
            Process p = pb.start();
            String workingDiff = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            p.waitFor();
            if (workingDiff != null && !workingDiff.isEmpty()) {
                if (out.length() > 0) out.append('\n');
                out.append("--- working tree (uncommitted) ---\n");
                out.append(workingDiff);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warn.accept("Review diff: failed to diff working tree: " + e.getMessage());
        } catch (IOException e) {
            warn.accept("Review diff: failed to diff working tree: " + e.getMessage());
        }
        return out.toString();
    }

    /**
     * Returns the paths of files that are new on the branch since the base branch,
     * combining tracked newly-added files with untracked files. Excludes scratch
     * paths ({@code claude-output/}, {@code .claude/}, {@code target/}, etc.). A non-ASCII path is
     * listed as itself ({@code core.quotepath=off}), not as git's quoted octal escape of it.
     *
     * @param workDir    the working directory, or {@code null}
     * @param baseBranch the base branch name (e.g. {@code "master"})
     * @param warn       consumer for warning messages
     * @return deduplicated list of new file paths, relative to the working directory
     */
    public static List<String> extractNewFilePaths(String workDir, String baseBranch,
                                                    Consumer<String> warn) {
        Set<String> seen = new LinkedHashSet<>();
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveGitCommand(), "-c", "core.quotepath=off", "diff", "--name-only", "--diff-filter=A",
                    "origin/" + baseBranch);
            if (workDir != null) pb.directory(new File(workDir));
            // Keep stderr separate so a git failure (not-a-repo, unknown base ref,
            // etc.) cannot be mis-parsed as a "new file" path.
            augmentPath(pb);
            Process p = pb.start();
            String listing = new String(
                    p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() == 0) {
                for (String path : listing.split("\n")) {
                    String trimmed = path.trim();
                    if (!trimmed.isEmpty() && !isExcludedPath(trimmed)) seen.add(trimmed);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warn.accept("Organizational placement scan: failed to diff tracked files: " + e.getMessage());
        } catch (IOException e) {
            warn.accept("Organizational placement scan: failed to diff tracked files: " + e.getMessage());
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveGitCommand(), "-c", "core.quotepath=off", "ls-files", "--others", "--exclude-standard");
            if (workDir != null) pb.directory(new File(workDir));
            augmentPath(pb);
            Process p = pb.start();
            String listing = new String(
                    p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() == 0) {
                for (String path : listing.split("\n")) {
                    String trimmed = path.trim();
                    if (!trimmed.isEmpty() && !isExcludedPath(trimmed)) seen.add(trimmed);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warn.accept("Organizational placement scan: failed to list untracked files: " + e.getMessage());
        } catch (IOException e) {
            warn.accept("Organizational placement scan: failed to list untracked files: " + e.getMessage());
        }
        return new ArrayList<>(seen);
    }

    /**
     * Returns the set of files tracked on the given ref, optionally restricted
     * to those whose path ends with {@code suffix}. Paths are returned exactly
     * as git reports them — relative to the repository root and always
     * forward-slash separated, regardless of platform.
     *
     * <p>Implemented with {@code git ls-tree -r --name-only <ref>}. The
     * extension filter is applied in Java rather than via a pathspec, because
     * {@code git ls-tree} pathspecs do not perform glob matching across
     * directories on all git versions.</p>
     *
     * <p>Fails safe by returning an empty set whenever the ref cannot be read
     * (unknown ref, not a repository, fetch not yet performed). Standard error
     * is kept separate from standard output so a git failure can never be
     * mis-parsed as a tracked path.</p>
     *
     * @param workDir the repository working directory, or {@code null}
     * @param ref     the ref to list (e.g. {@code "origin/master"})
     * @param suffix  a path suffix to filter by (e.g. {@code ".bin"}), or
     *                {@code null} to return every tracked file
     * @param warn    consumer for warning messages
     * @return the matching tracked paths on the ref; never {@code null}
     */
    public static Set<String> listFilesOnRef(String workDir, String ref,
                                             String suffix, Consumer<String> warn) {
        Set<String> files = new LinkedHashSet<>();
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    resolveGitCommand(), "ls-tree", "-r", "--name-only", ref);
            if (workDir != null) pb.directory(new File(workDir));
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            augmentPath(pb);
            Process p = pb.start();
            String listing = new String(
                    p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() == 0) {
                for (String path : listing.split("\n")) {
                    String trimmed = path.trim();
                    if (trimmed.isEmpty()) continue;
                    if (suffix == null || trimmed.endsWith(suffix)) files.add(trimmed);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warn.accept("Failed to list files on " + ref + ": " + e.getMessage());
        } catch (IOException e) {
            warn.accept("Failed to list files on " + ref + ": " + e.getMessage());
        }
        return files;
    }

    /**
     * Reduces a repository URL to its canonical {@code owner/repo} slug;
     * equivalent to {@link RepositoryUrl#getSlug()}.
     *
     * @param repoUrl the repository URL in SSH, HTTP(S), or {@code git://}
     *                form; may be {@code null}
     * @return the {@code owner/repo} slug with its original case, or
     *         {@code null} when {@code repoUrl} is {@code null}, blank, or not
     *         a recognised repository URL
     */
    public static String repositorySlug(String repoUrl) {
        return new RepositoryUrl(repoUrl).getSlug();
    }

    /**
     * Extracts the host of a repository URL; equivalent to
     * {@link RepositoryUrl#getHost()}.
     *
     * @param repoUrl the repository URL in SSH, HTTP(S), or {@code git://}
     *                form; may be {@code null}
     * @return the host with its original case, or {@code null} when
     *         {@code repoUrl} is {@code null}, blank, or not a recognised
     *         repository URL
     */
    public static String repositoryHost(String repoUrl) {
        return new RepositoryUrl(repoUrl).getHost();
    }

    /**
     * Determines whether two repository URLs name the same repository;
     * equivalent to {@link RepositoryUrl#isSameRepository(RepositoryUrl)}.
     *
     * @param repoUrl      the first repository URL; may be {@code null}
     * @param otherRepoUrl the second repository URL; may be {@code null}
     * @return {@code true} when both URLs name the same repository
     */
    public static boolean isSameRepository(String repoUrl, String otherRepoUrl) {
        return new RepositoryUrl(repoUrl).isSameRepository(new RepositoryUrl(otherRepoUrl));
    }
}
