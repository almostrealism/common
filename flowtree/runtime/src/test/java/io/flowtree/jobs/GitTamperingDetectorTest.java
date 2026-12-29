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
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Drives {@link GitTamperingDetector} against a real working repository whose
 * {@code origin} is a real bare repository, and reads the outcome of each
 * detection and revert back from git.
 */
public class GitTamperingDetectorTest extends TestSuiteBase {

    /** The branch the simulated agent is required to stay on. */
    private static final String TARGET = "feature/work";

    /** Bare repository standing in for the remote. */
    private GitTestRepository remote;

    /** The working repository the job operates on. */
    private GitTestRepository work;

    /** The job whose git commands the detector issues. */
    private CodingAgentJob job;

    /** HEAD of {@link #TARGET} when each test starts; also pushed to origin. */
    private String baseHead;

    /**
     * Creates a working repository on {@link #TARGET} with one commit pushed to
     * a bare {@code origin}.
     */
    @Before
    public void setUp() throws IOException, InterruptedException {
        remote = GitTestRepository.create("tamper-remote", true);
        work = GitTestRepository.create("tamper-work", false);
        work.write("README.md", "seed\n");
        work.commitAll("seed");
        work.git("checkout", "-q", "-b", TARGET);
        work.git("remote", "add", "origin", remote.dir().toString());
        work.git("push", "-q", "origin", TARGET);
        baseHead = work.git("rev-parse", "HEAD").trim();

        job = new CodingAgentJob("tamper-task", "pin tampering detection");
        job.setWorkingDirectory(work.dir().toString());
    }

    /** Deletes both repositories. */
    @After
    public void tearDown() throws IOException {
        if (work != null) work.close();
        if (remote != null) remote.close();
    }

    /** Before a snapshot exists, nothing is detected and no commit is reported. */
    @Test(timeout = 60000)
    public void withoutSnapshotNothingIsDetected() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        work.git("commit", "-q", "--allow-empty", "-m", "unsnapshotted");

        assertFalse(detector.hasCommitted());
        detector.detect();
        assertFalse(detector.isDetected());
        assertNull(detector.getDescription());
    }

    /** A session that leaves the repository untouched is clean. */
    @Test(timeout = 60000)
    public void untouchedRepositoryIsClean() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();

        assertFalse(detector.hasCommitted());
        detector.detect();
        assertFalse(detector.isDetected());
        assertNull(detector.getDescription());
        assertFalse(detector.hasRevertedWork());
    }

    /**
     * A new local branch alone is not a violation, since it may be a harmless
     * leftover; it is only reported alongside another violation.
     */
    @Test(timeout = 60000)
    public void newBranchAloneIsNotAViolation() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.git("branch", "scratch");

        detector.detect();
        assertFalse(detector.isDetected());
    }

    /** A local commit that origin does not have is counted as unauthorized. */
    @Test(timeout = 60000)
    public void localCommitIsDetectedAndCounted() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.write("a.txt", "a\n");
        work.commitAll("agent commit one");
        work.write("b.txt", "b\n");
        work.commitAll("agent commit two");

        assertTrue(detector.hasCommitted());
        detector.detect();
        assertTrue(detector.isDetected());
        assertEquals("Agent created 2 unauthorized commit(s) on " + TARGET + ".",
                detector.getDescription());
    }

    /**
     * Resetting away a commit the harness prepared adds no commit, yet it is
     * detected, and reverting puts the prepared commit back.
     */
    @Test(timeout = 60000)
    public void discardedPreWorkCommitIsDetectedAndRestored() throws IOException, InterruptedException {
        work.write("synchronized.txt", "from the base\n");
        work.commitAll("synchronization the harness made");
        String prepared = work.git("rev-parse", "HEAD").trim();
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.git("reset", "-q", "--hard", "HEAD~1");

        detector.detect();
        assertTrue(detector.isDetected());
        assertEquals("HEAD no longer contains the pre-work commit " + prepared + ".",
                detector.getDescription());
        detector.revert();
        assertEquals(prepared, work.git("rev-parse", "HEAD").trim());
    }

    /**
     * Commits that already exist on {@code origin/<target>} are not the
     * agent's, so a fast-forward to the remote is not flagged.
     */
    @Test(timeout = 60000)
    public void commitsAlreadyOnOriginAreNotFlagged() throws IOException, InterruptedException {
        try (GitTestRepository other = GitTestRepository.create("tamper-other", false)) {
            other.git("remote", "add", "origin", remote.dir().toString());
            other.git("fetch", "-q", "origin");
            other.git("checkout", "-q", "-b", TARGET, "origin/" + TARGET);
            other.write("upstream.txt", "from another writer\n");
            other.commitAll("upstream work");
            other.git("push", "-q", "origin", TARGET);
        }

        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.git("pull", "-q", "--ff-only", "origin", TARGET);

        assertTrue(detector.hasCommitted());
        detector.detect();
        assertFalse(detector.getDescription(), detector.isDetected());
    }

    /**
     * Without a remote ref for the target branch, new commits are counted
     * from the pre-work HEAD alone.
     */
    @Test(timeout = 60000)
    public void missingRemoteRefCountsFromPreWorkHead() throws IOException, InterruptedException {
        work.git("checkout", "-q", "-b", "local-only");
        GitTamperingDetector detector = new GitTamperingDetector(job, "local-only");
        detector.recordPreWorkState();
        work.write("c.txt", "c\n");
        work.commitAll("agent commit");

        detector.detect();
        assertTrue(detector.isDetected());
        assertEquals("Agent created 1 unauthorized commit(s) on local-only.",
                detector.getDescription());
    }

    /**
     * Switching to a newly created branch is reported as a branch switch, and
     * the new branch is named because another violation is present.
     */
    @Test(timeout = 60000)
    public void branchSwitchReportsTheNewBranch() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.git("checkout", "-q", "-b", "rogue");

        detector.detect();
        assertTrue(detector.isDetected());
        String description = detector.getDescription();
        assertTrue(description, description.startsWith(
                "Branch switched from '" + TARGET + "' to 'rogue'."));
        assertTrue(description, description.endsWith("Unexpected local branches found: rogue."));
    }

    /**
     * Reverting restores the target branch at the pre-work commit, discards
     * uncommitted and untracked files, and records that work was reverted —
     * a record that survives {@link GitTamperingDetector#reset()}.
     */
    @Test(timeout = 60000)
    public void revertRestoresPreWorkStateAndRecordsIt() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.git("checkout", "-q", "-b", "rogue");
        work.write("rogue.txt", "rogue\n");
        work.commitAll("rogue commit");
        work.write("README.md", "dirty\n");
        work.write("untracked.txt", "untracked\n");

        detector.detect();
        assertTrue(detector.isDetected());
        detector.revert();

        assertEquals(TARGET, work.git("rev-parse", "--abbrev-ref", "HEAD").trim());
        assertEquals(baseHead, work.git("rev-parse", "HEAD").trim());
        assertEquals("", work.git("status", "--porcelain").trim());
        assertTrue(detector.hasRevertedWork());

        detector.reset();
        assertFalse(detector.isDetected());
        assertNull(detector.getDescription());
        assertTrue(detector.hasRevertedWork());

        detector.detect();
        assertFalse(detector.isDetected());
    }

    /** A clean session neither reverts anything nor offers a restart. */
    @Test(timeout = 60000)
    public void detectAndRevertLeavesACleanSessionAlone() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.write("README.md", "uncommitted agent edit\n");
        int[] restarts = {0};

        detector.detectAndRevert(() -> {
            restarts[0]++;
            return true;
        });

        assertEquals(0, restarts[0]);
        assertFalse(detector.isDetected());
        assertFalse(detector.hasRevertedWork());
        assertEquals("uncommitted agent edit", Files.readString(work.dir().resolve("README.md")).trim());
    }

    /**
     * Tampering is reverted before the restart runs, and a restarted session
     * that leaves no commit is then clean: its uncommitted work survives.
     */
    @Test(timeout = 60000)
    public void detectAndRevertKeepsACompliantRestart() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.write("a.txt", "a\n");
        work.commitAll("agent commit");

        detector.detectAndRevert(() -> {
            try {
                assertEquals(baseHead, work.git("rev-parse", "HEAD").trim());
                work.write("a.txt", "redone without committing\n");
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return true;
        });

        assertFalse(detector.isDetected());
        assertTrue(detector.hasRevertedWork());
        assertEquals(baseHead, work.git("rev-parse", "HEAD").trim());
        assertEquals("redone without committing", Files.readString(work.dir().resolve("a.txt")).trim());
    }

    /**
     * Tampering that persists after the restart is reverted again and stays
     * detected; a restart handler declining to restart leaves the first
     * revert in place without a second detection.
     */
    @Test(timeout = 60000)
    public void detectAndRevertRevertsPersistentTampering() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.write("a.txt", "a\n");
        work.commitAll("agent commit");
        int[] restarts = {0};

        detector.detectAndRevert(() -> {
            restarts[0]++;
            try {
                work.write("b.txt", "b\n");
                work.commitAll("agent commit again");
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return true;
        });

        assertEquals(1, restarts[0]);
        assertTrue(detector.isDetected());
        assertEquals("Agent created 1 unauthorized commit(s) on " + TARGET + ".", detector.getDescription());
        assertEquals(baseHead, work.git("rev-parse", "HEAD").trim());
        assertEquals("", work.git("status", "--porcelain").trim());

        GitTamperingDetector declined = new GitTamperingDetector(job, TARGET);
        declined.recordPreWorkState();
        work.write("c.txt", "c\n");
        work.commitAll("agent commit three");
        declined.detectAndRevert(() -> false);
        assertTrue(declined.isDetected());
        assertEquals(baseHead, work.git("rev-parse", "HEAD").trim());
    }

    /**
     * When the target branch no longer exists locally, the revert recreates
     * it at the pre-work commit.
     */
    @Test(timeout = 60000)
    public void revertRecreatesADeletedTargetBranch() throws IOException, InterruptedException {
        GitTamperingDetector detector = new GitTamperingDetector(job, TARGET);
        detector.recordPreWorkState();
        work.git("checkout", "-q", "-b", "rogue");
        work.git("branch", "-q", "-D", TARGET);
        work.git("remote", "remove", "origin");

        detector.revert();

        assertEquals(TARGET, work.git("rev-parse", "--abbrev-ref", "HEAD").trim());
        assertEquals(baseHead, work.git("rev-parse", "HEAD").trim());
    }

    /** Log lines carry the job's task id when one is set, and omit it otherwise. */
    @Test(timeout = 60000)
    public void formatMessageIncludesTaskIdWhenPresent() {
        assertEquals("GitTamperingDetector [tamper-task]: hello",
                new GitTamperingDetector(job, TARGET).formatMessage("hello"));

        CodingAgentJob anonymous = new CodingAgentJob();
        assertEquals("GitTamperingDetector: hello",
                new GitTamperingDetector(anonymous, TARGET).formatMessage("hello"));
    }
}
