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
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.stream.Stream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pins where {@link WorkspaceLock} places its lock file, that it really holds
 * an exclusive OS lock until released, and that its failure and cleanup paths
 * leave the job unlocked rather than failing it.
 */
public class WorkspaceLockTest extends TestSuiteBase {

    /** Temporary parent of the simulated workspace. */
    private Path parent;

    /** The simulated repository root. */
    private Path workspace;

    /** Creates the workspace directory under a fresh temporary parent. */
    @Before
    public void setUp() throws IOException {
        parent = Files.createTempDirectory("workspace-lock");
        workspace = Files.createDirectories(parent.resolve("repo"));
    }

    /** Deletes the temporary tree. */
    @After
    public void tearDown() throws IOException {
        try (Stream<Path> walk = Files.walk(parent)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    /**
     * Acquiring creates the lock file beside, not inside, the working tree and
     * holds it exclusively until released.
     */
    @Test(timeout = 30000)
    public void acquireHoldsAnExclusiveLockOutsideTheTree() throws IOException {
        WorkspaceLock lock = new WorkspaceLock("lock-task");
        assertTrue(lock.acquire(workspace.toString()));

        Path lockFile = parent.resolve(".flowtree-locks").resolve("repo.lock");
        assertTrue(Files.exists(lockFile));
        try (Stream<Path> inside = Files.list(workspace)) {
            assertFalse(inside.findAny().isPresent());
        }
        assertFalse("the lock must be held while acquired", canLock(lockFile));

        lock.release();
        assertTrue("the lock must be free after release", canLock(lockFile));
    }

    /** Releasing twice, or without ever acquiring, is safe. */
    @Test(timeout = 30000)
    public void releaseIsIdempotent() throws IOException {
        new WorkspaceLock("never-acquired").release();

        WorkspaceLock lock = new WorkspaceLock("twice");
        assertTrue(lock.acquire(workspace.toString()));
        lock.release();
        lock.release();
        assertTrue(canLock(parent.resolve(".flowtree-locks").resolve("repo.lock")));
    }

    /** The same lock can be taken again by another job after it is released. */
    @Test(timeout = 30000)
    public void lockCanBeReacquiredAfterRelease() {
        WorkspaceLock first = new WorkspaceLock("first");
        assertTrue(first.acquire(workspace.toString()));
        first.release();

        WorkspaceLock second = new WorkspaceLock("second");
        assertTrue(second.acquire(workspace.toString()));
        second.release();
    }

    /** A path with no parent directory cannot be locked, and says so. */
    @Test(timeout = 30000)
    public void pathWithoutParentIsNotLocked() {
        WorkspaceLock lock = new WorkspaceLock("rootless");
        assertFalse(lock.acquire("repo-without-parent"));
        lock.release();
    }

    /**
     * When the lock directory cannot be created (a file is in its place), the
     * job proceeds unlocked and the failure is reported as {@code false}.
     */
    @Test(timeout = 30000)
    public void unwritableLockDirectoryIsReportedNotThrown() throws IOException {
        Files.writeString(parent.resolve(".flowtree-locks"), "not a directory");
        WorkspaceLock lock = new WorkspaceLock("blocked");
        assertFalse(lock.acquire(workspace.toString()));
        lock.release();
    }

    /**
     * Returns whether a fresh channel can take the lock on {@code lockFile}
     * right now. Within one JVM an overlapping lock is reported by
     * {@link OverlappingFileLockException}, and from another process by a
     * {@code null} lock; both are treated as "held".
     *
     * @param lockFile the lock file
     * @return {@code true} when the lock was free
     * @throws IOException if the file cannot be opened
     */
    private static boolean canLock(Path lockFile) throws IOException {
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE)) {
            FileLock lock = channel.tryLock();
            if (lock == null) return false;
            lock.release();
            return true;
        } catch (OverlappingFileLockException e) {
            return false;
        }
    }
}
