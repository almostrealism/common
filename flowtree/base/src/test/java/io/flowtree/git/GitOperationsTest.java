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
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link GitOperations#hasUncommittedChanges(String)}.
 *
 * <p>These tests verify that the harness's "no code changes" detector correctly
 * inspects individual repository roots, including dependent repositories, so that
 * agents whose only changes land in a dependent repo are not falsely flagged as
 * having produced no output.</p>
 */
public class GitOperationsTest extends TestSuiteBase {

    /** Temp directories created during tests; cleaned up by {@link #cleanup}. */
    private final List<Path> tempDirs = new ArrayList<>();

    /**
     * Creates a temp directory tracked for cleanup.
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

    /**
     * Tests that a clean committed repository reports no uncommitted changes.
     */
    @Test(timeout = 10000)
    public void returnsFalseOnCleanRepo() throws Exception {
        Path repo = initRepo();
        Path file = repo.resolve("hello.txt");
        Files.writeString(file, "initial");
        gitRun(repo, "add", "hello.txt");
        gitRun(repo, "commit", "-m", "init");

        assertFalse("Clean committed repo must report no uncommitted changes",
                GitOperations.hasUncommittedChanges(repo.toString()));
    }

    /**
     * Tests that an untracked file is detected as an uncommitted change.
     */
    @Test(timeout = 10000)
    public void returnsTrueForUntrackedFile() throws Exception {
        Path repo = initRepo();
        // Commit something so the repo is valid, then add an untracked file.
        Path seed = repo.resolve("seed.txt");
        Files.writeString(seed, "seed");
        gitRun(repo, "add", "seed.txt");
        gitRun(repo, "commit", "-m", "seed");

        Path untracked = repo.resolve("Work.java");
        Files.writeString(untracked, "class Work {}");

        assertTrue("Untracked file must be detected as uncommitted change",
                GitOperations.hasUncommittedChanges(repo.toString()));
    }

    /**
     * Tests that a staged but uncommitted change is detected.
     */
    @Test(timeout = 10000)
    public void returnsTrueForStagedUncommittedFile() throws Exception {
        Path repo = initRepo();
        Path file = repo.resolve("staged.txt");
        Files.writeString(file, "v1");
        gitRun(repo, "add", "staged.txt");
        gitRun(repo, "commit", "-m", "v1");

        // Modify and stage but don't commit.
        Files.writeString(file, "v2");
        gitRun(repo, "add", "staged.txt");

        assertTrue("Staged but uncommitted change must be detected",
                GitOperations.hasUncommittedChanges(repo.toString()));
    }

    /**
     * Tests that a modified tracked file is detected as an uncommitted change.
     */
    @Test(timeout = 10000)
    public void returnsTrueForModifiedTrackedFile() throws Exception {
        Path repo = initRepo();
        Path file = repo.resolve("modified.txt");
        Files.writeString(file, "original");
        gitRun(repo, "add", "modified.txt");
        gitRun(repo, "commit", "-m", "original");

        Files.writeString(file, "modified");

        assertTrue("Modified tracked file must be detected as uncommitted change",
                GitOperations.hasUncommittedChanges(repo.toString()));
    }

    /**
     * Tests that files in excluded paths do not trigger uncommitted-changes detection.
     */
    @Test(timeout = 10000)
    public void ignoredExcludedPathsDoNotTrigger() throws Exception {
        Path repo = initRepo();
        // Commit an initial file to establish a valid HEAD.
        Path seed = repo.resolve("seed.txt");
        Files.writeString(seed, "seed");
        gitRun(repo, "add", "seed.txt");
        gitRun(repo, "commit", "-m", "seed");

        // Create files in paths that GitOperations.isExcludedPath() ignores.
        Files.createDirectories(repo.resolve("target"));
        Files.writeString(repo.resolve("target/Foo.class"), "bytecode");
        Files.createDirectories(repo.resolve(".claude"));
        Files.writeString(repo.resolve(".claude/settings.json"), "{}");

        assertFalse("Files in excluded paths must not trigger uncommitted-changes detection",
                GitOperations.hasUncommittedChanges(repo.toString()));
    }

    /**
     * {@link GitOperations#isExcludedPath} excludes FlowTree scratch directories wherever they
     * sit — the {@code .flowtree/} directory at the repository root and a {@code .flowtree/}
     * directory nested inside any module — while leaving ordinary source paths, including other
     * paths that merely contain {@code flowtree} in a name, untouched.
     */
    @Test(timeout = 10000)
    public void isExcludedPathExcludesModuleScratchDirectories() {
        assertTrue("root .flowtree/ is excluded",
                GitOperations.isExcludedPath(".flowtree/oop-review.md"));
        assertTrue("a module-level .flowtree/ is excluded",
                GitOperations.isExcludedPath("engine/ml/.flowtree/oop-review.md"));
        assertTrue("a deeply nested .flowtree/ is excluded",
                GitOperations.isExcludedPath("flowtree/runtime/.flowtree/notes.txt"));

        assertFalse("an ordinary source path is not excluded",
                GitOperations.isExcludedPath("engine/ml/src/main/java/org/example/Window.java"));
        assertFalse("a path merely named flowtree is not the scratch directory",
                GitOperations.isExcludedPath("flowtree/runtime/src/main/java/io/flowtree/jobs/Foo.java"));
    }

    /**
     * Tests that changes in dependent repositories are detected separately.
     */
    @Test(timeout = 10000)
    public void dependentRepoChangesDetectedSeparately() throws Exception {
        Path primaryRepo = initRepo();
        Path depRepo = initRepo();

        // Primary repo: clean committed state.
        Path primaryFile = primaryRepo.resolve("Primary.java");
        Files.writeString(primaryFile, "class Primary {}");
        gitRun(primaryRepo, "add", "Primary.java");
        gitRun(primaryRepo, "commit", "-m", "primary init");

        // Dependent repo: seed commit, then a new untracked file.
        Path depSeed = depRepo.resolve("seed.txt");
        Files.writeString(depSeed, "seed");
        gitRun(depRepo, "add", "seed.txt");
        gitRun(depRepo, "commit", "-m", "dep seed");
        Files.writeString(depRepo.resolve("New.java"), "class New {}");

        assertFalse("Primary repo must be clean",
                GitOperations.hasUncommittedChanges(primaryRepo.toString()));
        assertTrue("Dependent repo must report its own uncommitted change",
                GitOperations.hasUncommittedChanges(depRepo.toString()));
    }

    /**
     * Tests that {@link GitOperations#getChangedFiles} lists modified,
     * untracked, and excluded-path files alike, unfiltered — the raw
     * material {@code hasUncommittedChanges} and staging previews both
     * build on.
     */
    @Test(timeout = 10000)
    public void getChangedFilesListsEveryChangedPathUnfiltered() throws Exception {
        Path repo = initRepo();
        Path tracked = repo.resolve("tracked.txt");
        Files.writeString(tracked, "v1");
        gitRun(repo, "add", "tracked.txt");
        gitRun(repo, "commit", "-m", "seed");

        Files.writeString(tracked, "v2");
        Files.writeString(repo.resolve("Untracked.java"), "class Untracked {}");
        Files.createDirectories(repo.resolve("target"));
        Files.writeString(repo.resolve("target/Foo.class"), "bytecode");

        List<String> changed = GitOperations.getChangedFiles(repo.toString());
        assertTrue("Modified tracked file must be listed", changed.contains("tracked.txt"));
        assertTrue("Untracked file must be listed", changed.contains("Untracked.java"));
        assertTrue("Excluded-path file must still be listed (unfiltered)",
                changed.contains("target/Foo.class"));
    }

    /** A clean repository reports no changed files. */
    @Test(timeout = 10000)
    public void getChangedFilesEmptyOnCleanRepo() throws Exception {
        Path repo = initRepo();
        Files.writeString(repo.resolve("seed.txt"), "seed");
        gitRun(repo, "add", "seed.txt");
        gitRun(repo, "commit", "-m", "seed");

        assertTrue("Clean repo must report no changed files",
                GitOperations.getChangedFiles(repo.toString()).isEmpty());
    }

    /**
     * {@link GitOperations#fingerprintUncommittedState} changes exactly when
     * uncommitted work outside scratch space changes: content edits, mode
     * changes, new and deleted files all move it; rewriting excluded paths
     * does not, unless the caller names the path as an extra.
     */
    @Test(timeout = 10000)
    public void fingerprintTracksUncommittedWorkOutsideScratchSpace() throws Exception {
        Path repo = initRepo();
        Path tracked = repo.resolve("tracked.txt");
        Files.writeString(tracked, "v1");
        gitRun(repo, "add", "tracked.txt");
        gitRun(repo, "commit", "-m", "seed");
        String dir = repo.toString();

        String clean = GitOperations.fingerprintUncommittedState(dir);
        Assert.assertEquals("an unchanged tree must fingerprint identically",
                clean, GitOperations.fingerprintUncommittedState(dir));

        Files.writeString(tracked, "v2");
        String edited = GitOperations.fingerprintUncommittedState(dir);
        assertFalse("a content edit must change the fingerprint", clean.equals(edited));
        Files.writeString(tracked, "v3");
        assertFalse("a second edit to the same file must change it again",
                edited.equals(GitOperations.fingerprintUncommittedState(dir)));

        Files.writeString(tracked, "v1");
        Assert.assertEquals("restoring the committed content restores the fingerprint",
                clean, GitOperations.fingerprintUncommittedState(dir));

        Files.createDirectories(repo.resolve("target"));
        Files.writeString(repo.resolve("target/Out.class"), "bytes");
        Files.writeString(repo.resolve("commit.txt"), "message");
        Assert.assertEquals("scratch-space writes must not change the fingerprint",
                clean, GitOperations.fingerprintUncommittedState(dir));
        assertFalse("a named extra path counts even in scratch space",
                clean.equals(GitOperations.fingerprintUncommittedState(dir, "commit.txt")));

        assertTrue(tracked.toFile().setExecutable(true));
        assertFalse("a mode-only change must change the fingerprint",
                clean.equals(GitOperations.fingerprintUncommittedState(dir)));
        assertTrue(tracked.toFile().setExecutable(false));

        Files.delete(tracked);
        assertFalse("deleting a tracked file must change the fingerprint",
                clean.equals(GitOperations.fingerprintUncommittedState(dir)));
    }

    /** A directory that is not a git working tree cannot be fingerprinted. */
    @Test(timeout = 10000)
    public void fingerprintFailsOutsideAWorkingTree() throws Exception {
        Path dir = Files.createTempDirectory("git-ops-not-a-repo-");
        tempDirs.add(dir);
        try {
            GitOperations.fingerprintUncommittedState(dir.toString());
            Assert.fail("fingerprinting a directory outside a working tree must throw");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("git status"));
        }
    }

    /**
     * Tests that {@link GitOperations#listFilesOnRef} returns the files tracked
     * on a ref, filtered by suffix, and ignores untracked working-tree files.
     */
    @Test(timeout = 10000)
    public void listFilesOnRefFiltersBySuffix() throws Exception {
        Path repo = initRepo();
        Files.writeString(repo.resolve("model.bin"), "x");
        Files.createDirectories(repo.resolve("sub"));
        Files.writeString(repo.resolve("sub/weights.bin"), "y");
        Files.writeString(repo.resolve("README.md"), "docs");
        gitRun(repo, "add", "model.bin", "sub/weights.bin", "README.md");
        gitRun(repo, "commit", "-m", "seed");
        // Publish HEAD as the base-branch remote-tracking ref without a remote.
        gitRun(repo, "update-ref", "refs/remotes/origin/master", "HEAD");

        // An untracked .bin must NOT appear -- only what is tracked on the ref.
        Files.writeString(repo.resolve("untracked.bin"), "z");

        Set<String> binFiles = GitOperations.listFilesOnRef(
                repo.toString(), "origin/master", ".bin", warn());
        Assert.assertEquals("Expected exactly the two committed .bin files",
                Set.of("model.bin", "sub/weights.bin"), binFiles);

        Set<String> allFiles = GitOperations.listFilesOnRef(
                repo.toString(), "origin/master", null, warn());
        assertTrue("Null suffix returns every tracked file",
                allFiles.containsAll(Set.of("model.bin", "sub/weights.bin", "README.md")));
    }

    /**
     * Tests that {@link GitOperations#listFilesOnRef} fails safe with an empty
     * set when the ref cannot be resolved.
     */
    @Test(timeout = 10000)
    public void listFilesOnRefReturnsEmptyForUnknownRef() throws Exception {
        Path repo = initRepo();
        Files.writeString(repo.resolve("seed.txt"), "seed");
        gitRun(repo, "add", "seed.txt");
        gitRun(repo, "commit", "-m", "seed");

        Set<String> files = GitOperations.listFilesOnRef(
                repo.toString(), "origin/does-not-exist", ".bin", warn());
        assertTrue("Unknown ref must yield an empty set", files.isEmpty());
    }

    /**
     * Pins the contract of {@link GitOperations#readProcessOutput(Process)} that
     * every command this class runs depends on: each line
     * of the process's output is returned in order, each terminated by a
     * newline, so the reverse-chronological, multi-line output of
     * {@code git log --format=%s} round-trips as {@code two\none\n}.
     */
    @Test(timeout = 10000)
    public void readProcessOutputCapturesEveryLineWithTrailingNewline() throws Exception {
        Path repo = initRepo();
        Files.writeString(repo.resolve("a.txt"), "a");
        gitRun(repo, "add", "a.txt");
        gitRun(repo, "commit", "-m", "one");
        Files.writeString(repo.resolve("b.txt"), "b");
        gitRun(repo, "add", "b.txt");
        gitRun(repo, "commit", "-m", "two");

        ProcessBuilder pb = new ProcessBuilder(
                GitOperations.resolveGitCommand(), "log", "--format=%s");
        pb.directory(repo.toFile());
        pb.redirectErrorStream(true);
        GitOperations.augmentPath(pb);

        String output = GitOperations.readProcessOutput(pb.start());

        Assert.assertEquals("two\none\n", output);
    }

    /**
     * Pins that {@link GitOperations#readProcessOutput(Process)} returns an empty
     * string, not {@code null}, when the process produces no output. A
     * {@code git add -- .} on a repository with nothing to stage prints nothing
     * to stdout; this is the behaviour {@link GitOperations#execute(String...)}
     * relies on when it trims and logs a failing command's output.
     */
    @Test(timeout = 10000)
    public void readProcessOutputReturnsEmptyStringWhenNoOutput() throws Exception {
        Path repo = initRepo();

        ProcessBuilder pb = new ProcessBuilder(
                GitOperations.resolveGitCommand(), "add", "--", ".");
        pb.directory(repo.toFile());
        GitOperations.augmentPath(pb);

        String output = GitOperations.readProcessOutput(pb.start());
        Assert.assertEquals("", output);
    }

    /**
     * Pins the shared porcelain parse {@link GitOperations#parseChangedFiles(String)}
     * that both {@link GitOperations#getChangedFiles(String)} and
     * {@code GitRepositorySetup.getAllDirtyFiles()} now rely on, fed the
     * NUL-separated {@code git status --porcelain -z} form: the path begins at
     * the fourth column (after the two-character status code and its trailing
     * space) and is kept verbatim, so a path containing spaces survives
     * unquoted (the historical silent-drop bug); every status kind (modified,
     * added, deleted, untracked) is listed alike; a renamed entry carries its
     * original path as its own trailing NUL field, which is discarded so only
     * the post-rename path is returned; and git's reported order is preserved.
     */
    @Test(timeout = 10000)
    public void parseChangedFilesReadsPathsAndRenamesInOrder() {
        String statusOutput = String.join("\u0000",
                " M tracked.txt",
                "A  added.txt",
                " D deleted.txt",
                "?? Untracked.java",
                " M .run/My App Config.run.xml",
                "R  new/name.txt",
                "old/name.txt") + "\u0000";

        List<String> files = GitOperations.parseChangedFiles(statusOutput);

        Assert.assertEquals(
                List.of("tracked.txt", "added.txt", "deleted.txt",
                        "Untracked.java", ".run/My App Config.run.xml", "new/name.txt"),
                files);
    }

    /**
     * Pins the filtering edges of {@link GitOperations#parseChangedFiles(String)}:
     * fields too short to hold a path (an empty field, a bare status code, the
     * trailing newline a line-buffered reader appends after the final NUL) are
     * ignored rather than contributing an empty or whitespace entry.
     */
    @Test(timeout = 10000)
    public void parseChangedFilesIgnoresShortAndBlankLines() {
        String statusOutput = String.join("\u0000",
                "",
                "??",
                " M kept.txt",
                " M ",
                " M also/kept.txt") + "\u0000\n";

        List<String> files = GitOperations.parseChangedFiles(statusOutput);

        Assert.assertEquals(List.of("kept.txt", "also/kept.txt"), files);
    }

    /** Empty status output (a clean tree) parses to no files, never {@code null}. */
    @Test(timeout = 10000)
    public void parseChangedFilesEmptyOnNoOutput() {
        assertTrue("Empty porcelain output must yield no files",
                GitOperations.parseChangedFiles("").isEmpty());
    }

    /**
     * Pins {@link StatusEntry#parseAll(String)}: each entry keeps
     * its two-character status code alongside the verbatim path, a rename and a
     * copy (in either column) each consume their trailing source-path field, and
     * a path containing the text {@code " -> "} is not split.
     */
    @Test(timeout = 10000)
    public void statusEntriesKeepCodeAndConsumeRenameAndCopySources() {
        String statusOutput = String.join("\u0000",
                "UU conflicted file.txt",
                "C  copy dest.txt",
                "copy source.txt",
                " R worktree rename.txt",
                "worktree source.txt",
                "?? a -> b.txt") + "\u0000";

        List<StatusEntry> entries = StatusEntry.parseAll(statusOutput);

        Assert.assertEquals(List.of(
                new StatusEntry("UU", "conflicted file.txt"),
                new StatusEntry("C ", "copy dest.txt"),
                new StatusEntry(" R", "worktree rename.txt"),
                new StatusEntry("??", "a -> b.txt")), entries);
    }

    /**
     * Pins {@link StatusEntry#isUnmerged()} against every status
     * code {@code git status} documents: the seven unmerged codes are
     * recognised, and ordinary modified, added, deleted, renamed, copied,
     * untracked and ignored codes are not.
     */
    @Test(timeout = 10000)
    public void statusEntryRecognisesExactlyTheUnmergedCodes() {
        for (String code : List.of("DD", "AU", "UD", "UA", "DU", "AA", "UU")) {
            assertTrue(code + " must be unmerged",
                    new StatusEntry(code, "f").isUnmerged());
        }
        for (String code : List.of(" M", "M ", "MM", "A ", "AM", "AD", " D", "D ",
                "R ", "C ", " R", "??", "!!")) {
            assertFalse(code + " must not be unmerged",
                    new StatusEntry(code, "f").isUnmerged());
        }
        assertTrue(new StatusEntry("R ", "f").isRenameOrCopy());
        assertTrue(new StatusEntry("RM", "f").isRenameOrCopy());
        assertTrue(new StatusEntry(" C", "f").isRenameOrCopy());
        assertFalse(new StatusEntry("UU", "f").isRenameOrCopy());
        assertFalse(new StatusEntry("??", "f").isRenameOrCopy());
    }

    /**
     * A real merge conflict on a path containing a space is reported by
     * {@code git status --porcelain -z} as an unmerged entry whose path is the
     * raw, unquoted name, so the merge-conflict scan built on
     * {@link StatusEntry} names the file the agent must resolve
     * rather than a quoted string that does not exist.
     *
     * @throws IOException          if a git command or file write fails
     * @throws InterruptedException if a git command is interrupted
     */
    @Test(timeout = 60000)
    public void unmergedSpacedPathParsesUnquotedFromRealConflict()
            throws IOException, InterruptedException {
        Path repo = initRepo();
        GitOperations git = new GitOperations(repo.toString(), "status-entry-test");
        String spaced = "conf/My App.cfg";
        requireGit(git, "config", "commit.gpgsign", "false");
        Files.createDirectories(repo.resolve("conf"));
        Files.writeString(repo.resolve(spaced), "base\n", StandardCharsets.UTF_8);
        requireGit(git, "add", "-A");
        requireGit(git, "commit", "-q", "-m", "base");
        String base = requireGit(git, "rev-parse", "--abbrev-ref", "HEAD").trim();

        requireGit(git, "checkout", "-q", "-b", "other");
        Files.writeString(repo.resolve(spaced), "other side\n", StandardCharsets.UTF_8);
        requireGit(git, "commit", "-q", "-am", "other");
        requireGit(git, "checkout", "-q", base);
        Files.writeString(repo.resolve(spaced), "base side\n", StandardCharsets.UTF_8);
        requireGit(git, "commit", "-q", "-am", "base side");

        GitOperations.Result merge = git.executeForResult("merge", "other", "--no-edit");
        assertFalse("the merge must conflict: " + merge.describe(), merge.succeeded());

        List<String> unmerged = new ArrayList<>();
        for (StatusEntry entry : StatusEntry.parseAll(
                requireGit(git, "status", "--porcelain", "-z"))) {
            if (entry.isUnmerged()) unmerged.add(entry.path());
        }
        Assert.assertEquals(List.of(spaced), unmerged);
        Assert.assertEquals("the stdout-only query must report the same conflict",
                List.of(new StatusEntry("UU", spaced)),
                GitOperations.requireStatusEntries(repo.toString()));
    }

    /**
     * A warning git writes to standard error while listing status — here
     * "unable to access" for a {@code .git/info/exclude} that is a symbolic
     * link to itself, which git reports whatever user runs it (unlike an
     * unreadable directory, which root can still read) — must not cost
     * {@link GitOperations#requireStatusEntries(String)} an entry.
     * When stderr is merged into the {@code -z} listing (as
     * {@link GitOperations#executeWithOutput(String...)} does) the warning
     * fuses with the first NUL field and that entry is lost; the stdout-only
     * query keeps every entry, spaced paths included.
     *
     * @throws IOException          if a git command or file write fails
     * @throws InterruptedException if a git command is interrupted
     */
    @Test(timeout = 30000)
    public void requireStatusEntriesKeepsEveryEntryDespiteStderrWarning()
            throws IOException, InterruptedException {
        Path repo = initRepo();
        GitOperations git = new GitOperations(repo.toString(), "status-entry-test");
        Files.writeString(repo.resolve("a.txt"), "staged\n", StandardCharsets.UTF_8);
        requireGit(git, "add", "a.txt");
        Files.writeString(repo.resolve("a.txt"), "modified\n", StandardCharsets.UTF_8);
        Files.createDirectories(repo.resolve("dir with space"));
        Files.writeString(repo.resolve("dir with space/b.txt"), "new\n", StandardCharsets.UTF_8);
        Path exclude = repo.resolve(".git/info/exclude");
        Files.createDirectories(exclude.getParent());
        Files.deleteIfExists(exclude);
        Files.createSymbolicLink(exclude, exclude.getFileName());

        String merged = git.executeWithOutput("status", "--porcelain", "-z", "-uall");
        assertTrue("git must warn on stderr for this scenario to be meaningful: " + merged,
                merged.contains("unable to access"));
        assertFalse("merging stderr loses the first entry, which is the defect guarded here",
                GitOperations.parseChangedFiles(merged).contains("a.txt"));

        Assert.assertEquals(List.of(
                        new StatusEntry("AM", "a.txt"),
                        new StatusEntry("??", "dir with space/b.txt")),
                GitOperations.requireStatusEntries(repo.toString()));
        Assert.assertEquals(List.of("a.txt", "dir with space/b.txt"),
                GitOperations.requireChangedFiles(repo.toString()));
        Assert.assertEquals(List.of("a.txt", "dir with space/b.txt"),
                GitOperations.getChangedFiles(repo.toString()));
    }

    /**
     * {@link GitOperations#requireStatusEntries(String)} throws when the
     * status query fails rather than reporting a clean tree.
     *
     * @throws IOException if the temporary directory cannot be created
     */
    @Test(timeout = 10000)
    public void requireStatusEntriesThrowsOutsideARepository() throws IOException {
        Path notRepo = Files.createTempDirectory("git-ops-not-a-repo-");
        tempDirs.add(notRepo);
        try {
            GitOperations.requireStatusEntries(notRepo.toString());
            Assert.fail("a failed status query must throw");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(notRepo.toString()));
        }
        assertTrue("the lenient query reports nothing on failure",
                GitOperations.getChangedFiles(notRepo.toString()).isEmpty());
    }

    /**
     * Runs a git sub-command through {@code git}, failing the test if it exits
     * non-zero, and returns its output.
     */
    private static String requireGit(GitOperations git, String... args)
            throws IOException, InterruptedException {
        GitOperations.Result result = git.executeForResult(args);
        Assert.assertEquals(result.describe(), 0, result.exitCode());
        return result.output();
    }

    /**
     * A path already removed from both the index and the working tree, as
     * {@code git rm} leaves it, is still staged as a deletion: a bare
     * {@code git add} fails on it with "pathspec did not match any files".
     */
    @Test(timeout = 30000)
    public void stageRecordsARemovalAlreadyGoneFromTheIndex() throws Exception {
        Path dir = initRepo();
        Files.writeString(dir.resolve("gone.txt"), "content\n");
        gitRun(dir, "add", "gone.txt");
        gitRun(dir, "commit", "-q", "-m", "initial");
        gitRun(dir, "rm", "-q", "gone.txt");
        GitOperations git = new GitOperations(dir.toString(), "test");

        assertFalse("a bare git add must fail here", git.executeForResult("add", "gone.txt").succeeded());
        GitOperations.Result staged = git.stage("gone.txt");

        assertTrue(staged.describe(), staged.succeeded());
        assertFalse(git.matchesCommit("gone.txt", "HEAD"));
        assertTrue("the deletion must be staged",
                git.executeForResult("diff", "--cached", "--name-only").output().contains("gone.txt"));
    }

    /**
     * A path in none of the working tree, the index, and {@code HEAD} is not a
     * deletion of anything, so staging it fails rather than passing as the
     * no-op {@code git rm --cached --ignore-unmatch} would report. This is the
     * silent drop behind a spaced path the non-{@code -z} porcelain quoted into
     * a name no file carries.
     */
    @Test(timeout = 30000)
    public void stageRejectsAPathUnknownToGit() throws Exception {
        Path dir = initRepo();
        Files.writeString(dir.resolve("real.txt"), "content\n");
        gitRun(dir, "add", "real.txt");
        gitRun(dir, "commit", "-q", "-m", "initial");
        GitOperations git = new GitOperations(dir.toString(), "test");

        GitOperations.Result result = git.stage("\".run/My File.run.xml\"");

        assertFalse("a path git does not know must not stage as a no-op: " + result.describe(),
                result.succeeded());
        assertTrue(result.describe(), result.describe().contains(".run/My File.run.xml"));
    }

    /**
     * A merge-resolution deletion of a file the merged branch added is a real,
     * already-staged removal, so {@link GitOperations#stage(String)} accepts it
     * rather than rejecting it as an unknown path and aborting the merge. The
     * agent's {@code git rm} has taken the file out of both the index and the
     * working tree and it was never in {@code HEAD}, so only {@code MERGE_HEAD}
     * still carries it — exactly the state the unknown-path guard must not
     * mistake for the spaced-path phantom. The path here contains a space, the
     * drop this branch targets.
     */
    @Test(timeout = 60000)
    public void stageAcceptsAMergeResolutionDeletionCarriedOnlyByMergeHead() throws Exception {
        Path dir = initRepo();
        GitOperations git = new GitOperations(dir.toString(), "test");
        requireGit(git, "config", "commit.gpgsign", "false");
        Files.writeString(dir.resolve("seed.txt"), "seed\n", StandardCharsets.UTF_8);
        requireGit(git, "add", "-A");
        requireGit(git, "commit", "-q", "-m", "initial");
        String base = requireGit(git, "rev-parse", "--abbrev-ref", "HEAD").trim();

        // Merged branch adds a spaced path.
        String spaced = "new from base.txt";
        requireGit(git, "checkout", "-q", "-b", "incoming");
        Files.writeString(dir.resolve(spaced), "base content\n", StandardCharsets.UTF_8);
        requireGit(git, "add", "-A");
        requireGit(git, "commit", "-q", "-m", "add from base");

        // Target branch diverges, forcing a real (non-fast-forward) merge.
        requireGit(git, "checkout", "-q", base);
        Files.writeString(dir.resolve("seed.txt"), "seed changed\n", StandardCharsets.UTF_8);
        requireGit(git, "commit", "-q", "-am", "diverge");
        requireGit(git, "merge", "--no-commit", "--no-ff", "incoming");

        // -f clears the merge-staged addition from index and working tree.
        requireGit(git, "rm", "-q", "-f", spaced);
        assertFalse("the file must be gone from the working tree",
                Files.exists(dir.resolve(spaced)));
        assertFalse("the path must be absent from the index",
                git.executeForResult("ls-files", "--error-unmatch", "--", spaced).succeeded());
        assertFalse("the path must be absent from HEAD",
                git.executeForResult("cat-file", "-e", "HEAD:" + spaced).succeeded());
        assertTrue("the path must still be carried by MERGE_HEAD",
                git.executeForResult("cat-file", "-e", "MERGE_HEAD:" + spaced).succeeded());

        GitOperations.Result staged = git.stage(spaced);
        assertTrue("a MERGE_HEAD-only deletion must stage, not abort the merge: " + staged.describe(),
                staged.succeeded());
    }

    /**
     * {@link GitOperations#executeForStdout} returns standard output alone, so a
     * warning git writes to standard error cannot fuse with the first field of a
     * {@code -z} listing; {@link GitOperations#executeForResult} merges it in.
     */
    @Test(timeout = 30000)
    public void executeForStdoutKeepsStderrOutOfTheOutput() throws Exception {
        Path dir = initRepo();
        Files.writeString(dir.resolve("a.txt"), "x\n", StandardCharsets.UTF_8);
        Path exclude = dir.resolve(".git/info/exclude");
        Files.createDirectories(exclude.getParent());
        Files.deleteIfExists(exclude);
        Files.createSymbolicLink(exclude, exclude.getFileName());
        GitOperations git = new GitOperations(dir.toString(), "test");

        GitOperations.Result merged = git.executeForResult("status", "--porcelain", "-z", "-uall");
        GitOperations.Result stdoutOnly = git.executeForStdout("status", "--porcelain", "-z", "-uall");

        assertTrue("git must warn on stderr for this scenario to be meaningful: " + merged.output(),
                merged.output().contains("unable to access"));
        assertFalse("stdout-only output must not carry the stderr warning: " + stdoutOnly.output(),
                stdoutOnly.output().contains("unable to access"));
        assertTrue("stdout-only output must still carry the real entry: " + stdoutOnly.output(),
                stdoutOnly.output().contains("a.txt"));
    }

    /**
     * A submodule reported as changed only because its own working tree is dirty
     * — its recorded commit unchanged — is omitted by
     * {@link GitOperations#requireChangedFilesIgnoringSubmoduleDirt} while
     * {@link GitOperations#requireChangedFiles} still lists it. This is what
     * keeps the commit-capture check from flagging such a submodule as a dropped
     * change after the parent gitlink is committed.
     */
    @Test(timeout = 60000)
    public void requireChangedFilesIgnoringSubmoduleDirtOmitsADirtySubmodule() throws Exception {
        Path sub = initRepo();
        Files.writeString(sub.resolve("inner.txt"), "one\n", StandardCharsets.UTF_8);
        gitRun(sub, "add", "inner.txt");
        gitRun(sub, "commit", "-q", "-m", "seed submodule");

        Path dir = initRepo();
        Files.writeString(dir.resolve("top.txt"), "top\n", StandardCharsets.UTF_8);
        gitRun(dir, "add", "top.txt");
        gitRun(dir, "commit", "-q", "-m", "seed super");
        gitRun(dir, "-c", "protocol.file.allow=always", "submodule", "add", sub.toString(), "mysub");
        gitRun(dir, "commit", "-q", "-m", "add submodule");

        Files.writeString(dir.resolve("mysub/inner.txt"), "two\n", StandardCharsets.UTF_8);

        assertTrue("git status must report the dirty submodule",
                GitOperations.requireChangedFiles(dir.toString()).contains("mysub"));
        assertFalse("a dirty-only submodule must be omitted when submodule dirt is ignored",
                GitOperations.requireChangedFilesIgnoringSubmoduleDirt(dir.toString()).contains("mysub"));
    }

    /**
     * {@link GitOperations#matchesCommit} compares both the index and the
     * working tree with the commit, absence included.
     */
    @Test(timeout = 30000)
    public void matchesCommitComparesIndexAndWorkingTree() throws Exception {
        Path dir = initRepo();
        Files.writeString(dir.resolve("a.txt"), "one\n");
        gitRun(dir, "add", "a.txt");
        gitRun(dir, "commit", "-q", "-m", "initial");
        GitOperations git = new GitOperations(dir.toString(), "test");

        assertTrue(git.matchesCommit("a.txt", "HEAD"));
        assertTrue("a path absent everywhere matches", git.matchesCommit("never.txt", "HEAD"));
        Files.writeString(dir.resolve("a.txt"), "two\n");
        assertFalse("a working-tree edit does not match", git.matchesCommit("a.txt", "HEAD"));
        Files.writeString(dir.resolve("untracked.txt"), "new\n");
        assertFalse("an untracked file the commit lacks does not match",
                git.matchesCommit("untracked.txt", "HEAD"));
    }

    /** A failed command's description names the command, its exit code and git's message. */
    @Test(timeout = 30000)
    public void failedResultDescribesTheCommand() throws Exception {
        Path dir = initRepo();
        GitOperations.Result result = new GitOperations(dir.toString(), "test")
                .executeForResult("add", "--", "missing.txt");

        assertFalse(result.succeeded());
        assertTrue(result.describe(), result.describe().startsWith("git add -- missing.txt failed (exit "));
        assertTrue(result.describe(), result.describe().contains("missing.txt"));
    }

    /**
     * {@link GitOperations#hasOriginRemote()} reports {@code true} once an
     * {@code origin} remote is configured and {@code false} for a freshly
     * initialised repository that has none — the distinction the dependent-repo
     * fetch relies on to skip a fetch that has nothing to retrieve rather than
     * treating the absence as a transient failure.
     */
    @Test(timeout = 10000)
    public void hasOriginRemoteReflectsWhetherOriginIsConfigured() throws Exception {
        Path repo = initRepo();
        GitOperations git = new GitOperations(repo.toString(), "test");

        assertFalse("a repo with no origin remote must report none",
                git.hasOriginRemote());

        gitRun(repo, "remote", "add", "origin", repo.toString());
        assertTrue("a repo with an origin remote configured must report it",
                git.hasOriginRemote());
    }

    /**
     * The revision, ancestry and ref-existence queries answer from the
     * repository's refs, and report an unknown name as absent rather than failing.
     */
    @Test(timeout = 30000)
    public void revisionQueriesAnswerFromTheRepositorysRefs() throws Exception {
        Path repo = initRepo();
        GitOperations git = new GitOperations(repo.toString(), "test");
        gitRun(repo, "commit", "-q", "--allow-empty", "-m", "first");
        String first = requireGit(git, "rev-parse", "HEAD").trim();
        gitRun(repo, "branch", "older");
        gitRun(repo, "commit", "-q", "--allow-empty", "-m", "second");

        Assert.assertEquals(first, git.revision("older"));
        Assert.assertEquals("an unknown revision has no hash", "", git.revision("no-such-branch"));
        assertTrue(git.isAncestor("older", "HEAD"));
        assertTrue("a commit counts as its own ancestor", git.isAncestor("HEAD", "HEAD"));
        assertFalse(git.isAncestor("HEAD", "older"));
        assertTrue(git.refExists("refs/heads/older"));
        assertFalse("only the fully qualified ref counts", git.refExists("older"));
        assertFalse("an absent ref is an answer", git.refExists("refs/heads/no-such-branch"));
        assertTrue(git.branchExists("older"));
        assertFalse(git.branchExists("no-such-branch"));
    }

    /**
     * The remote's default branch is read from {@code origin/HEAD}, by its
     * remote-tracking name, and is absent when {@code origin/HEAD} is not set.
     */
    @Test(timeout = 30000)
    public void originDefaultBranchFollowsOriginHead() throws Exception {
        Path repo = initRepo();
        GitOperations git = new GitOperations(repo.toString(), "test");
        gitRun(repo, "commit", "-q", "--allow-empty", "-m", "first");
        Assert.assertNull("no origin/HEAD is set", git.originDefaultBranch());

        gitRun(repo, "update-ref", "refs/remotes/origin/trunk", "HEAD");
        gitRun(repo, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/trunk");
        Assert.assertEquals("origin/trunk", git.originDefaultBranch());
    }

    /**
     * A query git could not answer throws. Read as "no", it would let a caller
     * reset or publish a branch on the strength of a failure.
     */
    @Test(timeout = 30000)
    public void failedRevisionQueriesAreNotAnswers() throws Exception {
        GitOperations git = new GitOperations(initRepo().toString(), "test");
        Assert.assertThrows("an unknown revision", IOException.class,
                () -> git.isAncestor("no-such-branch", "HEAD"));

        Path plain = Files.createTempDirectory("not-a-repository");
        try {
            GitOperations outside = new GitOperations(plain.toString(), "test");
            Assert.assertThrows(IOException.class, () -> outside.revision("HEAD"));
            Assert.assertThrows(IOException.class, () -> outside.refExists("refs/heads/master"));
        } finally {
            Files.delete(plain);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * {@link GitOperations#cloneRepository(String, String)} refuses a
     * repository URL git would execute as a command or misread as an option,
     * before it reaches the git subprocess. A {@code <transport>::} remote
     * helper (git's built-in {@code ext::} runs its argument as a shell
     * command), an unrecognised {@code <scheme>://} that git would also hand to
     * an external helper, and a value beginning with {@code -} are all rejected, no
     * clone is attempted, and the would-be command never runs.
     *
     * @throws Exception if the temp directory cannot be created
     */
    @Test(timeout = 10000)
    public void cloneRepositoryRejectsUnsafeRemoteUrl() throws Exception {
        Path parent = Files.createTempDirectory("git-ops-clone-safety-");
        tempDirs.add(parent);
        GitOperations git = new GitOperations(parent.toString(), "clone-safety-test");
        Path target = parent.resolve("checkout");
        Path marker = parent.resolve("pwned");

        for (String unsafe : new String[] {
                "ext::sh -c 'touch " + marker + "'",
                "-upload-pack=touch " + marker,
                "foo://host/owner/repo" }) {
            try {
                git.cloneRepository(unsafe, target.toString());
                Assert.fail("cloneRepository must reject unsafe remote URL: " + unsafe);
            } catch (IllegalArgumentException expected) {
                // expected: the URL must not reach the git subprocess
            }
        }

        assertFalse("no checkout directory must be created for a rejected URL",
                Files.exists(target));
        assertFalse("the remote-helper command must never have executed",
                Files.exists(marker));
    }

    /** A warning consumer that discards messages, for tests that do not assert on them. */
    private static Consumer<String> warn() {
        return message -> { /* ignored in tests */ };
    }

    /**
     * Initialises a new git repository in a temp directory and returns the path.
     */
    private Path initRepo() throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("git-ops-test-");
        tempDirs.add(dir);
        gitRun(dir, "init");
        gitRun(dir, "config", "user.email", "test@test.com");
        gitRun(dir, "config", "user.name", "Test");
        return dir;
    }

    /**
     * Runs a git sub-command in {@code workDir} and waits for it to finish.
     */
    private static void gitRun(Path workDir, String... args) throws IOException, InterruptedException {
        String[] cmd = new String[args.length + 1];
        cmd[0] = GitOperations.resolveGitCommand();
        System.arraycopy(args, 0, cmd, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        GitOperations.augmentPath(pb);
        pb.start().waitFor();
    }

    /**
     * Recursively deletes a directory tree; best-effort, swallows errors.
     */
    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (Stream<Path> stream = Files.walk(root)) {
            stream.sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignore) { /* best-effort */ }
                    });
        } catch (Exception ignore) {
            // best-effort
        }
    }

    /**
     * The same repository written as an SSH remote, an HTTPS clone URL, and
     * the suffix-less browser URL a CI system reports must reduce to one
     * slug — this is what keeps a submission from creating a duplicate
     * workstream for a repository that already has one.
     */
    @Test(timeout = 10000)
    public void repositorySlugNormalizesUrlForms() {
        Assert.assertEquals("almostrealism/common",
                new RepositoryUrl("git@github.com:almostrealism/common.git").getSlug());
        Assert.assertEquals("almostrealism/common",
                new RepositoryUrl("https://github.com/almostrealism/common.git").getSlug());
        Assert.assertEquals("almostrealism/common",
                new RepositoryUrl("https://github.com/almostrealism/common").getSlug());
        Assert.assertEquals("almostrealism/common",
                new RepositoryUrl("ssh://git@github.com/almostrealism/common.git").getSlug());
        Assert.assertEquals("almostrealism/common",
                new RepositoryUrl("  https://github.com/almostrealism/common/  ").getSlug());
    }

    /** A URL that is not a repository URL has no slug. */
    @Test(timeout = 10000)
    public void repositorySlugRejectsUnrecognisedInput() {
        Assert.assertNull(new RepositoryUrl(null).getSlug());
        Assert.assertNull(new RepositoryUrl("").getSlug());
        Assert.assertNull(new RepositoryUrl("   ").getSlug());
        Assert.assertNull(new RepositoryUrl("not-a-url").getSlug());
        Assert.assertNull(new RepositoryUrl("https://github.com/almostrealism").getSlug());
    }

    /**
     * The host is reported for every repository URL form {@code repositorySlug}
     * recognises, so that a caller can reject a URL pointing at the wrong
     * service. Credentials and a trailing slash are tolerated, and the {@code @}
     * of an SSH remote does not leak into the host.
     */
    @Test(timeout = 10000)
    public void repositoryHostExtractsHostForRecognisedForms() {
        Assert.assertEquals("github.com",
                new RepositoryUrl("git@github.com:almostrealism/common.git").getHost());
        Assert.assertEquals("github.com",
                new RepositoryUrl("https://github.com/almostrealism/common.git").getHost());
        Assert.assertEquals("github.com",
                new RepositoryUrl("https://github.com/almostrealism/common").getHost());
        Assert.assertEquals("github.com",
                new RepositoryUrl("ssh://git@github.com/almostrealism/common.git").getHost());
        Assert.assertEquals("github.com",
                new RepositoryUrl("  https://github.com/almostrealism/common/  ").getHost());
        Assert.assertEquals("github.com",
                new RepositoryUrl("https://x-access-token:secret@github.com/almostrealism/common.git").getHost());
        Assert.assertEquals("gitlab.com",
                new RepositoryUrl("https://gitlab.com/acme/repo.git").getHost());
    }

    /**
     * An explicit port is excluded from the reported host, so a URL with a port
     * reduces to the same host as one without — a look-alike host such as
     * {@code github.com.evil.example} is reported verbatim and stays distinct.
     */
    @Test(timeout = 10000)
    public void repositoryHostExcludesPort() {
        Assert.assertEquals("github.com",
                new RepositoryUrl("https://github.com:443/almostrealism/common.git").getHost());
        Assert.assertEquals("github.com",
                new RepositoryUrl("ssh://git@github.com:22/almostrealism/common.git").getHost());
        Assert.assertEquals("github.com.evil.example",
                new RepositoryUrl("https://github.com.evil.example/almostrealism/common.git").getHost());
    }

    /**
     * A bracketed IPv6 authority is a repository URL form {@code repositorySlug}
     * accepts (its authority is {@code [^/]+}), so {@code repositoryHost} must
     * report a (non-{@code null}) host for it too rather than disagreeing with
     * the canonical parser; the whole bracketed literal is the host, and its
     * colons do not leak a port into the capture.
     */
    @Test(timeout = 10000)
    public void repositoryHostCapturesBracketedIpv6Authority() {
        Assert.assertEquals("[2001:db8::1]",
                new RepositoryUrl("https://[2001:db8::1]/owner/repo.git").getHost());
        Assert.assertEquals("[2001:db8::1]",
                new RepositoryUrl("https://[2001:db8::1]:443/owner/repo.git").getHost());

        // The host guard and the slug must not disagree about whether a URL is a repository.
        Assert.assertNotNull(new RepositoryUrl("https://[2001:db8::1]/owner/repo.git").getHost());
        Assert.assertNotNull(new RepositoryUrl("https://[2001:db8::1]/owner/repo.git").getSlug());
    }

    /** A URL that is not a repository URL has no host. */
    @Test(timeout = 10000)
    public void repositoryHostRejectsUnrecognisedInput() {
        Assert.assertNull(new RepositoryUrl(null).getHost());
        Assert.assertNull(new RepositoryUrl("").getHost());
        Assert.assertNull(new RepositoryUrl("   ").getHost());
        Assert.assertNull(new RepositoryUrl("not-a-url").getHost());
        Assert.assertNull(new RepositoryUrl("https://github.com/almostrealism").getHost());
    }

    /** Equivalent forms of one repository are the same repository. */
    @Test(timeout = 10000)
    public void sameRepositoryAcrossUrlForms() {
        assertTrue(new RepositoryUrl(
                "git@github.com:almostrealism/common.git").isSameRepository(
                new RepositoryUrl("https://github.com/almostrealism/common")));
        assertTrue(new RepositoryUrl(
                "https://github.com/AlmostRealism/Common.git").isSameRepository(
                new RepositoryUrl("git@github.com:almostrealism/common")));
    }

    /** Different repositories, absent URLs, and unparseable URLs do not match. */
    @Test(timeout = 10000)
    public void differentRepositoriesDoNotMatch() {
        assertFalse(new RepositoryUrl(
                "git@github.com:almostrealism/common.git").isSameRepository(
                new RepositoryUrl("git@github.com:almostrealism/other.git")));
        assertFalse(new RepositoryUrl(null).isSameRepository(
                new RepositoryUrl("git@github.com:almostrealism/common.git")));
        assertFalse(new RepositoryUrl("git@github.com:almostrealism/common.git").isSameRepository(
                new RepositoryUrl(null)));
        assertFalse(new RepositoryUrl("not-a-url").isSameRepository(new RepositoryUrl("also-not-a-url")));
        assertTrue("An unparseable URL still matches itself",
                new RepositoryUrl("not-a-url").isSameRepository(new RepositoryUrl("not-a-url")));
    }

    /** A step that succeeds on the first attempt runs exactly once and returns 0. */
    @Test(timeout = 10000)
    public void retryTransientReturnsZeroWithoutRetryingOnSuccess() throws Exception {
        int[] attempts = {0};
        int result = GitOperations.retryTransient(3, 0L, () -> {
            attempts[0]++;
            return 0;
        });
        Assert.assertEquals(0, result);
        Assert.assertEquals("a succeeding step must run once", 1, attempts[0]);
    }

    /** A step that fails then succeeds is retried until it clears, and returns 0. */
    @Test(timeout = 10000)
    public void retryTransientRetriesUntilTheStepClears() throws Exception {
        int[] attempts = {0};
        int result = GitOperations.retryTransient(5, 0L, () -> ++attempts[0] < 3 ? 1 : 0);
        Assert.assertEquals(0, result);
        Assert.assertEquals("must stop as soon as the step succeeds", 3, attempts[0]);
    }

    /** A step that never succeeds is attempted exactly maxAttempts times and returns its last non-zero code. */
    @Test(timeout = 10000)
    public void retryTransientExhaustsAttemptsAndReturnsLastExitCode() throws Exception {
        int[] attempts = {0};
        int result = GitOperations.retryTransient(3, 0L, () -> {
            attempts[0]++;
            return 42;
        });
        Assert.assertEquals("the final non-zero exit code is returned", 42, result);
        Assert.assertEquals("every attempt is spent", 3, attempts[0]);
    }

    /** A non-positive attempt count still runs the step once rather than never. */
    @Test(timeout = 10000)
    public void retryTransientRunsAtLeastOnce() throws Exception {
        int[] attempts = {0};
        int result = GitOperations.retryTransient(0, 0L, () -> {
            attempts[0]++;
            return 7;
        });
        Assert.assertEquals(7, result);
        Assert.assertEquals(1, attempts[0]);
    }
}
