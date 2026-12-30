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
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies that a {@link ProcessTree} ends a command together with every
 * process the command started, including one that was re-parented away from
 * it, and that a command launched through {@link ProcessTree#grouped(List)}
 * leaves nothing running when it exits by itself.
 */
public class ProcessTreeTest extends TestSuiteBase {

    /**
     * A grouped command that starts a background process and exits at once,
     * before any observation could see the process, does not leave it behind.
     */
    @Test(timeout = 30000)
    public void groupedCommandEndsWhatItLeftRunning() throws Exception {
        Path pidFile = Files.createTempFile("process-tree-", ".pid");
        try {
            Process process = new ProcessBuilder(ProcessTree.grouped(List.of("sh", "-c",
                    "sleep 60 >/dev/null 2>&1 & echo $! > \"$0\"", pidFile.toString()))).start();
            ProcessTree tree = new ProcessTree(process);
            assertTrue("the command exits", process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());

            long background = readPid(pidFile);
            assertFalse("the background process must not outlive the grouped command", isAlive(background));
            assertTrue("nothing is left for the tree to end", tree.end("test").isEmpty());
        } finally {
            Files.deleteIfExists(pidFile);
        }
    }

    /**
     * Running a command through {@link ProcessTree#grouped(List)} adds nothing
     * to what it writes and keeps its exit status.
     */
    @Test(timeout = 30000)
    public void groupedCommandIsTransparent() throws Exception {
        Process process = new ProcessBuilder(ProcessTree.grouped(List.of("sh", "-c",
                "echo out; echo err >&2; exit 3"))).start();
        ProcessTree tree = new ProcessTree(process);
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue("the command exits", process.waitFor(20, TimeUnit.SECONDS));
        tree.end("test");

        assertEquals("out\n", out);
        assertEquals("err\n", err);
        assertEquals(3, process.exitValue());
    }

    /**
     * A background process whose parent exited, so it no longer descends from
     * the root, is still ended with the tree, because the tree observed it
     * while it did. The command prints nothing, so only the tree's own
     * observation can have found it.
     */
    @Test(timeout = 30000)
    public void reparentedDescendantEndsWithTheTree() throws Exception {
        Path pidFile = Files.createTempFile("process-tree-", ".pid");
        try {
            Process process = new ProcessBuilder("sh", "-c",
                    "sh -c 'sleep 60 >/dev/null 2>&1 & echo $! > \"$0\"; sleep 1' \"$0\"; sleep 1",
                    pidFile.toString()).start();
            ProcessTree tree = new ProcessTree(process);
            assertTrue("the command exits", process.waitFor(20, TimeUnit.SECONDS));

            long background = readPid(pidFile);
            assertTrue("the background process outlives its parent until the tree ends", isAlive(background));
            List<Long> destroyed = tree.end("test");
            assertTrue("the re-parented process is destroyed", destroyed.contains(background));
            assertFalse("the re-parented process must not outlive the tree", isAlive(background));
        } finally {
            Files.deleteIfExists(pidFile);
        }
    }

    /**
     * Ending a tree whose command is still running destroys the command and
     * its children, and returns only once they have exited.
     */
    @Test(timeout = 30000)
    public void runningTreeIsDestroyed() throws Exception {
        Process process = new ProcessBuilder("sh", "-c", "sleep 60 & sleep 60").start();
        ProcessTree tree = new ProcessTree(process);
        awaitChildren(process.toHandle(), 2);
        List<ProcessHandle> children = process.descendants().collect(Collectors.toList());

        List<Long> destroyed = tree.end("test");

        assertTrue("the root is destroyed", destroyed.contains(process.pid()));
        assertFalse("the root has exited", process.isAlive());
        for (ProcessHandle child : children) {
            assertTrue("each child is destroyed", destroyed.contains(child.pid()));
            assertFalse("each child has exited", child.isAlive());
        }
    }

    /**
     * Ending a tree that already ended destroys nothing, however often it is
     * called.
     */
    @Test(timeout = 30000)
    public void endedTreeNeedsNothing() throws Exception {
        Process process = new ProcessBuilder("true").start();
        ProcessTree tree = new ProcessTree(process);
        assertTrue(process.waitFor(20, TimeUnit.SECONDS));

        assertTrue(tree.end("test").isEmpty());
        assertTrue(tree.end("test again").isEmpty());
    }

    /**
     * A pending interrupt does not cut the wait for the destroyed processes
     * short, and is still set when {@link ProcessTree#end(String)} returns.
     */
    @Test(timeout = 30000)
    public void interruptIsPreserved() throws Exception {
        Process process = new ProcessBuilder("sleep", "60").start();
        ProcessTree tree = new ProcessTree(process);

        Thread.currentThread().interrupt();
        try {
            tree.end("test");
            assertTrue("the interrupt is preserved", Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertFalse("the process has exited", process.isAlive());
    }

    /**
     * Waits until {@code root} has at least {@code count} descendants.
     *
     * @param root  the process whose descendants to count
     * @param count the number to wait for
     * @throws InterruptedException if the wait is interrupted
     */
    private static void awaitChildren(ProcessHandle root, int count) throws InterruptedException {
        while (root.descendants().count() < count) {
            Thread.sleep(50L);
        }
    }

    /**
     * Reads the process id a command wrote to {@code pidFile}, waiting for it
     * to be written.
     *
     * @param pidFile the file
     * @return the process id
     * @throws IOException          if the file cannot be read
     * @throws InterruptedException if the wait is interrupted
     */
    private static long readPid(Path pidFile) throws IOException, InterruptedException {
        String text = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
        while (text.isEmpty()) {
            Thread.sleep(50L);
            text = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
        }
        return Long.parseLong(text);
    }

    /**
     * Returns whether the process {@code pid} is still running.
     *
     * @param pid the process id
     * @return {@code true} when it is alive
     */
    private static boolean isAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }
}
