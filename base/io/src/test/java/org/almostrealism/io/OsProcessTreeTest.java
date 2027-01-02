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

package org.almostrealism.io;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies that an {@link OsProcessTree} ends a command together with every
 * process the command started, including one that was re-parented away from
 * it, and that a command launched through
 * {@link OsProcessTree#startGrouped(ProcessBuilder)} leaves nothing running when it exits by itself.
 */
public class OsProcessTreeTest {

    /**
     * A grouped command that starts a background process and exits at once,
     * before any observation could see the process, does not leave it behind.
     */
    @Test(timeout = 30000)
    public void groupedCommandEndsWhatItLeftRunning() throws Exception {
        Path pidFile = Files.createTempFile("process-tree-", ".pid");
        try {
            Process process = OsProcessTree.startGrouped(new ProcessBuilder("sh", "-c",
                    "sleep 60 >/dev/null 2>&1 & echo $! > \"$0\"", pidFile.toString()));
            OsProcessTree tree = new OsProcessTree(process);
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
     * Running a command through {@link OsProcessTree#startGrouped(ProcessBuilder)}
     * adds nothing to what it writes and keeps its exit status.
     */
    @Test(timeout = 30000)
    public void groupedCommandIsTransparent() throws Exception {
        Process process = OsProcessTree.startGrouped(new ProcessBuilder("sh", "-c",
                "echo out; echo err >&2; exit 3"));
        OsProcessTree tree = new OsProcessTree(process);
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue("the command exits", process.waitFor(20, TimeUnit.SECONDS));
        tree.end("test");

        assertEquals("out\n", out);
        assertEquals("err\n", err);
        assertEquals(3, process.exitValue());
    }

    /**
     * A grouped command that closes its output is seen to have closed it while it
     * goes on running, because the shell that runs it keeps none of its streams.
     */
    @Test(timeout = 30000)
    public void groupedCommandClosesItsOwnOutput() throws Exception {
        Process process = OsProcessTree.startGrouped(new ProcessBuilder("sh", "-c",
                "echo out; exec >/dev/null 2>&1; sleep 60").redirectErrorStream(true));
        OsProcessTree tree = new OsProcessTree(process);
        try {
            assertEquals("out\n", new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            assertTrue("the command is still running", process.isAlive());
        } finally {
            tree.end("test");
        }
        assertFalse("the command has ended", process.isAlive());
    }

    /**
     * Ending a grouped command that is still running also ends a process that was
     * re-parented before any observation could see it. The tree is created only
     * once that has happened, so it never observes the process.
     */
    @Test(timeout = 30000)
    public void endingAGroupedCommandEndsWhatWasNeverObserved() throws Exception {
        Path pidFile = Files.createTempFile("process-tree-", ".pid");
        try {
            Process process = OsProcessTree.startGrouped(new ProcessBuilder("sh", "-c",
                    "sh -c 'sleep 60 >/dev/null 2>&1 & echo $! > \"$0\"' \"$0\"; sleep 60",
                    pidFile.toString()));
            ProcessHandle background = ProcessHandle.of(readPid(pidFile)).orElseThrow();
            while (process.descendants().anyMatch(background::equals)) Thread.sleep(10L);
            assertTrue("the process outlives its parent", background.isAlive());

            List<Long> destroyed = new OsProcessTree(process).end("test");
            assertFalse("the process was never observed", destroyed.contains(background.pid()));
            background.onExit().get(10, TimeUnit.SECONDS);
            assertFalse("the command has ended", process.isAlive());
        } finally {
            Files.deleteIfExists(pidFile);
        }
    }

    /**
     * Ending the group of a leader that kills it as its own last act, and of one
     * that goes on running, returns only once the whole group has exited, however
     * many processes are in it, and does not let an interrupt cut that short.
     */
    @Test(timeout = 60000)
    public void endedGroupIsEmpty() throws Exception {
        for (String last : List.of("kill -KILL -- \"-$$\"", "sleep 60")) {
            Path pidFile = Files.createTempFile("process-tree-", ".pid");
            // The outer shell's job control makes the inner one the leader of a group
            Process launcher = new ProcessBuilder("bash", "-c", "set -m; bash -c '"
                    + "i=0; while [ $i -lt 50 ]; do sleep 60 & i=$((i + 1)); done; echo $$ > \"$0\"; sleep 1; "
                    + last + "; exit' \"$0\"; exit", pidFile.toString()).start();
            try {
                ProcessHandle leader = ProcessHandle.of(readPid(pidFile)).orElseThrow();
                List<ProcessHandle> group = leader.children().collect(Collectors.toList());
                assertTrue("the group is running", group.size() >= 50);

                Thread.currentThread().interrupt();
                boolean empty;
                boolean interrupted;
                try {
                    empty = OsProcessTree.endGroup(leader, 3, TimeUnit.SECONDS);
                } finally {
                    interrupted = Thread.interrupted();
                }
                assertTrue("the group is empty", empty);
                assertTrue("the interrupt is preserved", interrupted);
                assertFalse("the leader has exited", leader.isAlive());
                assertEquals("every member has exited", List.of(),
                        group.stream().filter(ProcessHandle::isAlive).collect(Collectors.toList()));
            } finally {
                launcher.destroyForcibly();
                Files.deleteIfExists(pidFile);
            }
        }
    }

    /**
     * Ending a running command returns only once the members of the groups it kills
     * have exited, including those no observation saw, however many there are.
     */
    @Test(timeout = 60000)
    public void endingWaitsForTheGroupsItKills() throws Exception {
        for (int run = 0; run < 5; run++) {
            Path pidFile = Files.createTempFile("process-tree-", ".pid");
            try {
                Process process = OsProcessTree.startGrouped(new ProcessBuilder("sh", "-c",
                        "sh -c 'i=0; while [ $i -lt 50 ]; do sleep 60 >/dev/null 2>&1 & echo $! >> \"$0\"; "
                                + "i=$((i + 1)); done; echo done >> \"$0\"' \"$0\"; sleep 60",
                        pidFile.toString()));
                while (!Files.readString(pidFile).endsWith("done\n")) Thread.sleep(10L);
                List<ProcessHandle> members = Files.readAllLines(pidFile).stream().limit(50)
                        .map(pid -> ProcessHandle.of(Long.parseLong(pid)).orElseThrow())
                        .collect(Collectors.toList());
                while (process.descendants().anyMatch(members::contains)) Thread.sleep(10L);

                List<Long> destroyed = new OsProcessTree(process).end("test");
                List<ProcessHandle> survivors = members.stream()
                        .filter(ProcessHandle::isAlive).collect(Collectors.toList());
                assertEquals("every member has exited when end returns", List.of(), survivors);
                assertTrue("none of them was observed",
                        members.stream().map(ProcessHandle::pid).noneMatch(destroyed::contains));
            } finally {
                Files.deleteIfExists(pidFile);
            }
        }
    }

    /**
     * When another process holds the id of a leader that has exited, the leader's
     * group has ended, and the group of the process that holds the id now is left alone.
     */
    @Test(timeout = 30000)
    public void groupOfAReusedIdIsLeftAlone() throws Exception {
        Path pidFile = Files.createTempFile("process-tree-", ".pid");
        // The shell's job control makes the command the leader of a group
        Process launcher = new ProcessBuilder("bash", "-c",
                "set -m; sleep 60 & echo $! > \"$0\"; wait", pidFile.toString()).start();
        try {
            ProcessHandle holder = ProcessHandle.of(readPid(pidFile)).orElseThrow();
            ProcessHandle exited = (ProcessHandle) Proxy.newProxyInstance(OsProcessTreeTest.class.getClassLoader(),
                    new Class<?>[] {ProcessHandle.class}, (proxy, method, args) -> {
                        if (method.getName().equals("isAlive")) return false;
                        if (method.getName().equals("onExit")) return CompletableFuture.completedFuture(proxy);
                        return method.invoke(holder, args);
                    });
            assertTrue("the leader's own group has ended", OsProcessTree.endGroup(exited, 1, TimeUnit.SECONDS));
            assertTrue("the process that holds the id now is not signalled", holder.isAlive());
            assertTrue("its group can be ended by its own handle", OsProcessTree.endGroup(holder, 0, TimeUnit.SECONDS));
            assertFalse("and it has then exited", holder.isAlive());
        } finally {
            launcher.destroyForcibly();
            Files.deleteIfExists(pidFile);
        }
    }

    /**
     * What a leader that exits without ending its group leaves in it is ended, since
     * the group keeps the leader's id from being given to another process.
     */
    @Test(timeout = 30000)
    public void groupItsLeaderLeftRunningIsEnded() throws Exception {
        Path pidFile = Files.createTempFile("process-tree-", ".pid");
        ProcessHandle member = null;
        try {
            new ProcessBuilder("bash", "-c", "set -m; bash -c 'sleep 60 >/dev/null 2>&1 & echo $$ $! > \"$0\"; "
                    + "sleep 1; exit' \"$0\"; exit", pidFile.toString()).start();
            String text = "";
            while (!text.endsWith("\n")) {
                Thread.sleep(20L);
                text = Files.readString(pidFile, StandardCharsets.UTF_8);
            }
            String[] pids = text.trim().split(" ");
            ProcessHandle leader = ProcessHandle.of(Long.parseLong(pids[0])).orElseThrow();
            member = ProcessHandle.of(Long.parseLong(pids[1])).orElseThrow();

            leader.onExit().get(10, TimeUnit.SECONDS);
            assertTrue("the member outlives the leader", member.isAlive());
            assertTrue("the group is empty", OsProcessTree.endGroup(leader, 5, TimeUnit.SECONDS));
            assertFalse("its member has exited", member.isAlive());
        } finally {
            if (member != null) member.destroyForcibly();
            Files.deleteIfExists(pidFile);
        }
    }

    /**
     * Starting a grouped command fails when its executable does not exist, whether
     * it is given as a path or as a name, and leaves the builder's command alone.
     */
    @Test(timeout = 30000)
    public void startGroupedFailsWithoutAnExecutable() {
        for (String missing : List.of("/nonexistent/program", "no-such-program-on-the-path", "./sh", "/bin")) {
            ProcessBuilder builder = new ProcessBuilder(missing);
            try {
                OsProcessTree.startGrouped(builder);
                fail(missing + " must not start");
            } catch (IOException e) {
                assertTrue(e.getMessage(), e.getMessage().contains(missing));
            }
            assertEquals(List.of(missing), builder.command());
        }
    }

    /**
     * Starting a grouped command finds its executable by name, by absolute path and
     * by a path relative to the working directory, and passes on its exit status.
     */
    @Test(timeout = 30000)
    public void startGroupedFindsTheExecutable() throws Exception {
        for (String present : List.of("sh", "/bin/sh", "./sh")) {
            List<String> command = List.of(present, "-c", "exit 4");
            ProcessBuilder builder = new ProcessBuilder(command).directory(new File("/bin"));
            Process process = OsProcessTree.startGrouped(builder);
            OsProcessTree tree = new OsProcessTree(process);
            assertTrue("the command exits", process.waitFor(20, TimeUnit.SECONDS));
            tree.end("test");
            assertEquals(4, process.exitValue());
            assertEquals("the builder keeps its command", command, builder.command());
        }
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
            OsProcessTree tree = new OsProcessTree(process);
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
     * A tree held in a try-with-resources statement is ended when the statement
     * closes it, with the re-parented process it observed, and destroying it
     * again has nothing left to end.
     */
    @Test(timeout = 30000)
    public void closingTheTreeEndsIt() throws Exception {
        Path pidFile = Files.createTempFile("process-tree-", ".pid");
        try {
            Process process = new ProcessBuilder("sh", "-c",
                    "sh -c 'sleep 60 >/dev/null 2>&1 & echo $! > \"$0\"; sleep 1' \"$0\"; sleep 1",
                    pidFile.toString()).start();
            OsProcessTree closed;
            long background;
            try (OsProcessTree tree = new OsProcessTree(process)) {
                closed = tree;
                assertTrue("the command exits", process.waitFor(20, TimeUnit.SECONDS));
                background = readPid(pidFile);
                assertTrue("the background process outlives its parent until the tree ends", isAlive(background));
            }
            assertFalse("the re-parented process must not outlive the closed tree", isAlive(background));
            assertTrue("a closed tree has nothing left to end", closed.end("test").isEmpty());
        } finally {
            Files.deleteIfExists(pidFile);
        }
    }

    /**
     * A grouped command is given the executable it names by its absolute path,
     * so the shell that runs it looks nothing up; a name is found on this
     * JVM's {@code PATH}, whether or not the builder has one.
     */
    @Test(timeout = 30000)
    public void startGroupedRunsTheExecutableItFound() throws Exception {
        for (boolean withPath : List.of(true, false)) {
            ProcessBuilder builder = new ProcessBuilder("sh", "-c", "echo \"$0\"").redirectErrorStream(true);
            if (!withPath) builder.environment().remove("PATH");
            Process process = OsProcessTree.startGrouped(builder);
            try (OsProcessTree tree = new OsProcessTree(process)) {
                String shell = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                assertTrue("the command exits", process.waitFor(20, TimeUnit.SECONDS));
                assertTrue(shell + " is an absolute path", new File(shell).isAbsolute());
                assertTrue(shell + " is the executable", new File(shell).canExecute());
            }
        }
    }

    /**
     * A grouped command runs the program {@link ProcessBuilder#start()} runs: a
     * {@code PATH} given to the builder is for the command to see, and a program
     * that is only there is found by neither.
     */
    @Test(timeout = 30000)
    public void startGroupedFindsWhatStartFinds() throws Exception {
        Path directory = Files.createTempDirectory("process-tree-");
        Path program = directory.resolve("only-on-the-builders-path");
        try {
            Files.writeString(program, "#!/bin/sh\nexit 0\n");
            assertTrue(program.toFile().setExecutable(true));
            ProcessBuilder builder = new ProcessBuilder(program.getFileName().toString());
            builder.environment().merge("PATH", directory.toString(), (path, added) -> added + ":" + path);

            assertThrows(IOException.class, builder::start);
            assertThrows(IOException.class, () -> OsProcessTree.startGrouped(builder));
        } finally {
            Files.deleteIfExists(program);
            Files.deleteIfExists(directory);
        }
    }

    /**
     * The directories of a {@code PATH} are searched in order; an empty entry is
     * the working directory, and a relative one is relative to it.
     */
    @Test(timeout = 30000)
    public void pathIsSearchedInOrder() {
        Path working = Path.of("/work");
        List<Path> programs = List.of(Path.of("/work/tool"), Path.of("/work/bin/tool"), Path.of("/opt/tool"));
        assertEquals(programs.get(2), SystemUtils.findOnPath("tool", "/usr/bin:/opt:", working, programs::contains).get());
        assertEquals(programs.get(0), SystemUtils.findOnPath("tool", "/usr/bin::/opt", working, programs::contains).get());
        assertEquals(programs.get(1), SystemUtils.findOnPath("tool", "bin:/opt", working, programs::contains).get());
        assertTrue(SystemUtils.findOnPath("tool", "/usr/bin", working, programs::contains).isEmpty());
    }

    /**
     * Ending a tree whose command is still running destroys the command and
     * its children, and returns only once they have exited.
     */
    @Test(timeout = 30000)
    public void runningTreeIsDestroyed() throws Exception {
        Process process = new ProcessBuilder("sh", "-c", "sleep 60 & sleep 60").start();
        OsProcessTree tree = new OsProcessTree(process);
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
        OsProcessTree tree = new OsProcessTree(process);
        assertTrue(process.waitFor(20, TimeUnit.SECONDS));

        assertTrue(tree.end("test").isEmpty());
        assertTrue(tree.end("test again").isEmpty());
    }

    /**
     * A pending interrupt does not cut the wait for the destroyed processes
     * short, and is still set when {@link OsProcessTree#end(String)} returns.
     */
    @Test(timeout = 30000)
    public void interruptIsPreserved() throws Exception {
        Process process = new ProcessBuilder("sleep", "60").start();
        OsProcessTree tree = new OsProcessTree(process);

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
     * Interrupts that keep arriving while the destroyed processes are being
     * awaited do not make {@link OsProcessTree#end(String)} return early:
     * every process of the tree has exited when it does.
     */
    @Test(timeout = 60000)
    public void interruptsDuringTheWaitDoNotCutItShort() throws Exception {
        int count = 100;
        Process process = new ProcessBuilder("sh", "-c",
                "i=0; while [ $i -lt " + count + " ]; do sleep 60 & i=$((i + 1)); done; wait").start();
        OsProcessTree tree = new OsProcessTree(process);
        awaitChildren(process.toHandle(), count);
        List<ProcessHandle> children = process.descendants().collect(Collectors.toList());

        Thread ending = Thread.currentThread();
        AtomicBoolean ended = new AtomicBoolean();
        Thread interrupter = new Thread(() -> {
            do {
                ending.interrupt();
                Thread.onSpinWait();
            } while (!ended.get());
        });
        interrupter.start();

        List<ProcessHandle> survivors;
        boolean interrupted;
        try {
            tree.end("test");
            survivors = children.stream().filter(ProcessHandle::isAlive).collect(Collectors.toList());
        } finally {
            ended.set(true);
            while (interrupter.isAlive()) Thread.onSpinWait();
            interrupted = Thread.interrupted();
        }

        assertEquals("every child has exited when end returns", List.of(), survivors);
        assertFalse("the root has exited", process.isAlive());
        assertTrue("the interrupt is preserved", interrupted);
    }

    /**
     * A tree that is still starting processes while it is ended leaves none of
     * them behind. Several shells go on forking, as a parallel build does, so a
     * process started between the last scan of the tree and the kill of its
     * parent would be re-parented and missed.
     */
    @Test(timeout = 60000)
    public void processesStartedWhileEndingAreEnded() throws Exception {
        for (int run = 0; run < 15; run++) {
            String mark = "5.0" + ProcessHandle.current().pid() + run;
            Process process = new ProcessBuilder("sh", "-c", "j=0; while [ $j -lt 4 ]; do "
                    + "(i=0; while [ $i -lt 300 ]; do sleep " + mark
                    + " & i=$((i + 1)); sleep 0.01; done) & j=$((j + 1)); done; wait").start();
            OsProcessTree tree = new OsProcessTree(process);
            awaitChildren(process.toHandle(), 60);
            tree.end("test");
            Thread.sleep(100L); // Long enough for a child forked just before to have become sleep

            List<ProcessHandle> escaped = ProcessHandle.allProcesses()
                    .filter(handle -> List.of(handle.info().arguments().orElse(new String[0])).contains(mark))
                    .collect(Collectors.toList());
            escaped.forEach(ProcessHandle::destroyForcibly);
            assertEquals("run " + run + " leaves nothing running", List.of(), escaped);
        }
    }

    /**
     * What a re-parented process starts after it has left the root's descendants
     * belongs to the tree as well, and is ended with it.
     */
    @Test(timeout = 30000)
    public void childOfReparentedProcessEndsWithTheTree() throws Exception {
        Path pidFile = Files.createTempFile("process-tree-", ".pid");
        try {
            Process process = new ProcessBuilder("sh", "-c",
                    "sh -c '(sleep 2; sleep 60 & echo $! > \"$0\"; wait) >/dev/null 2>&1 & sleep 1' \"$0\"; sleep 60",
                    pidFile.toString()).start();
            OsProcessTree tree = new OsProcessTree(process);
            long started = readPid(pidFile);
            List<Long> destroyed = tree.end("test");
            assertTrue("the process it started is destroyed", destroyed.contains(started));
            assertFalse("the process it started must not outlive the tree", isAlive(started));
        } finally {
            Files.deleteIfExists(pidFile);
        }
    }

    /**
     * A failure to read the process table costs one observation, not all the
     * later ones: a process started afterwards, whose parent then exits, is
     * still observed and ended. The failures are reported once, in a warning.
     */
    @Test(timeout = 30000)
    public void observationContinuesAfterAFailedScan() throws Exception {
        Path pidFile = Files.createTempFile("process-tree-", ".pid");
        List<String> logged = new CopyOnWriteArrayList<>();
        Consumer<String> listener = logged::add;
        Console.root().addListener(listener);
        try {
            Process process = new ProcessBuilder("sh", "-c",
                    "sleep 1.5; sh -c 'sleep 60 >/dev/null 2>&1 & echo $! > \"$0\"; sleep 1' \"$0\"; sleep 1",
                    pidFile.toString()).start();
            AtomicInteger scans = new AtomicInteger();
            OsProcessTree tree = new OsProcessTree(unreadable(process.toHandle(), () -> scans.incrementAndGet() <= 3));
            assertTrue("the command exits", process.waitFor(20, TimeUnit.SECONDS));

            long background = readPid(pidFile);
            assertTrue("the re-parented process is destroyed", tree.end("test").contains(background));
            assertFalse("the re-parented process must not outlive the tree", isAlive(background));
            assertEquals("the lost observations are reported once: " + logged, 1, logged.stream()
                    .filter(line -> line.contains("Could not observe the process tree of pid " + process.pid())).count());
        } finally {
            Console.root().removeListener(listener);
            Files.deleteIfExists(pidFile);
        }
    }

    /**
     * A tree that cannot be read when it is ended has its known processes
     * destroyed, and the failure reaches the caller, which must not take the
     * tree to have ended.
     */
    @Test(timeout = 30000)
    public void unreadableTreeIsDestroyedAndReported() throws Exception {
        Process process = new ProcessBuilder("sleep", "60").start();
        OsProcessTree tree = new OsProcessTree(unreadable(process.toHandle(), () -> true));
        try {
            tree.end("test");
            fail("a tree that could not be read must not be reported as ended");
        } catch (IllegalStateException e) {
            assertEquals("Unable to open /proc", e.getMessage());
        }
        assertFalse("the root is destroyed all the same", process.isAlive());
    }

    /**
     * A process of the tree that the kill cannot be delivered to is still
     * running when the wait for it ends, and the caller is told so rather than
     * being given a tree that looks ended.
     */
    @Test(timeout = 30000)
    public void unkillableProcessIsReported() throws Exception {
        Process process = new ProcessBuilder("sleep", "60").start();
        try {
            assertReportedAsRunning(new OsProcessTree(unkillable(process.toHandle())), process);
        } finally {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
    }

    /**
     * The same holds for a root this JVM launched: a kill that could not be
     * delivered to it, as when it runs as another user, reaches the caller.
     */
    @Test(timeout = 30000)
    public void unkillableLaunchedRootIsReported() throws Exception {
        Process process = new ProcessBuilder("sleep", "60").start();
        try {
            ProcessHandle unkillable = unkillable(process.toHandle());
            Process launched = new Process() {
                @Override public OutputStream getOutputStream() { return process.getOutputStream(); }
                @Override public InputStream getInputStream() { return process.getInputStream(); }
                @Override public InputStream getErrorStream() { return process.getErrorStream(); }
                @Override public int waitFor() throws InterruptedException { return process.waitFor(); }
                @Override public int exitValue() { return process.exitValue(); }
                @Override public void destroy() { }
                @Override public Process destroyForcibly() { return this; }
                @Override public ProcessHandle toHandle() { return unkillable; }
            };
            assertReportedAsRunning(new OsProcessTree(launched), process);
        } finally {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
    }

    /**
     * Waiting for a command ends what it left running, and tells a command that
     * exited in time from one that had to be ended.
     */
    @Test(timeout = 30000)
    public void awaitedCommandEndsWithItsTree() throws Exception {
        Process exiting = new ProcessBuilder("sh", "-c", "sleep 60 & sleep 1; exit 3").start();
        OsProcessTree tree = new OsProcessTree(exiting);
        awaitChildren(exiting.toHandle(), 2);
        List<ProcessHandle> children = exiting.descendants().collect(Collectors.toList());
        assertTrue("the command exits in time", tree.awaitEnd(20, TimeUnit.SECONDS));
        assertEquals(3, exiting.waitFor());
        for (ProcessHandle child : children) assertFalse("its children have exited", child.isAlive());

        Process running = new ProcessBuilder("sleep", "60").start();
        assertFalse("the command runs out of time", new OsProcessTree(running).awaitEnd(200, TimeUnit.MILLISECONDS));
        assertFalse("and is ended", running.isAlive());
    }

    /** An interrupted wait ends the tree before the interrupt reaches the caller. */
    @Test(timeout = 30000)
    public void interruptedAwaitEndsTheTree() throws Exception {
        Process process = new ProcessBuilder("sleep", "60").start();
        OsProcessTree tree = new OsProcessTree(process);
        Thread.currentThread().interrupt();
        try {
            tree.awaitEnd(20, TimeUnit.SECONDS);
            fail("the interrupt must reach the caller");
        } catch (InterruptedException e) {
            assertFalse("the command has ended", process.isAlive());
        } finally {
            Thread.interrupted();
        }
    }

    /**
     * When an interrupted wait leaves the command running because it could not be
     * killed, the caller is told that, not only that it was interrupted.
     */
    @Test(timeout = 30000)
    public void interruptDoesNotHideAnUnkillableProcess() throws Exception {
        Process process = new ProcessBuilder("sleep", "60").start();
        OsProcessTree tree = new OsProcessTree(unkillable(process.toHandle()));
        Thread.currentThread().interrupt();
        try {
            tree.awaitEnd(20, TimeUnit.SECONDS);
            fail("a command that is still running must be reported");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("could not be killed"));
            assertTrue("the interrupt is attached", e.getSuppressed()[0] instanceof InterruptedException);
            assertTrue("the interrupt is preserved", Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        }
    }

    /**
     * Ending a tree whose launched root has already exited leaves the root's
     * output readable, even when something it left running had to be ended.
     */
    @Test(timeout = 30000)
    public void outputOfAnExitedRootRemainsReadable() throws Exception {
        Process process = new ProcessBuilder("sh", "-c", "sleep 60 & echo done; sleep 1").start();
        OsProcessTree tree = new OsProcessTree(process);
        assertTrue("the command exits", process.waitFor(20, TimeUnit.SECONDS));

        assertEquals("the background process is destroyed", 1, tree.end("test").size());
        assertEquals("done\n", new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    /**
     * What a running root had written before the tree was ended can still be read
     * afterwards: ending the tree closes none of the caller's streams.
     */
    @Test(timeout = 30000)
    public void outputOfAKilledRootRemainsReadable() throws Exception {
        Process process = new ProcessBuilder("sh", "-c", "echo done; sleep 60").start();
        OsProcessTree tree = new OsProcessTree(process);
        awaitChildren(process.toHandle(), 1); // The sleep starts only after the output is written

        assertTrue("the root is destroyed", tree.end("test").contains(process.pid()));
        assertEquals("done\n", new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    /**
     * When the shell that signals the tree cannot be started, the processes are
     * still killed and awaited before the failure reaches the caller, and one that
     * could not be killed is still reported. Run in a JVM whose {@code PATH} has
     * no shell; see {@link WithoutAShell}.
     */
    @Test(timeout = 60000)
    public void treeIsAwaitedWhenItCannotBeSignalled() throws Exception {
        ProcessBuilder builder = new ProcessBuilder(
                ProcessHandle.current().info().command().orElseThrow(),
                "-cp", System.getProperty("java.class.path"), WithoutAShell.class.getName());
        builder.environment().put("PATH", "/nonexistent");
        Process process = builder.redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(output, 0, process.waitFor());
    }

    /**
     * Ends two trees in a JVM that cannot start the signalling shell, and exits
     * with a failure unless each ending reports that, the first with every process
     * of its tree gone and the second with the process it could not kill named.
     */
    public static final class WithoutAShell {
        /**
         * Runs the check.
         *
         * @param args unused
         * @throws Exception if the check could not be made
         */
        public static void main(String[] args) throws Exception {
            int count = 50;
            Process process = new ProcessBuilder("/bin/sh", "-c",
                    "i=0; while [ $i -lt " + count + " ]; do /bin/sleep 60 & i=$((i + 1)); done; wait").start();
            OsProcessTree tree = new OsProcessTree(process);
            awaitChildren(process.toHandle(), count);
            List<ProcessHandle> processes = process.descendants().collect(Collectors.toList());
            processes.add(process.toHandle());
            try {
                tree.end("test");
                fail("a tree that could not be signalled must not be reported as ended");
            } catch (UncheckedIOException e) {
                assertEquals("every process has exited when end throws", List.of(),
                        processes.stream().filter(ProcessHandle::isAlive).collect(Collectors.toList()));
            }

            Process survivor = new ProcessBuilder("/bin/sleep", "60").start();
            try {
                new OsProcessTree(unkillable(survivor.toHandle())).end("test");
                fail("a process that could not be killed must be reported");
            } catch (UncheckedIOException e) {
                StringWriter trace = new StringWriter();
                e.printStackTrace(new PrintWriter(trace, true));
                assertTrue(trace.toString(), trace.toString().contains("could not be killed and are still running"));
            } finally {
                survivor.destroyForcibly().waitFor();
            }
        }
    }

    /**
     * Ends {@code tree} and verifies that the caller is told {@code process} is
     * still running.
     *
     * @param tree    the tree, rooted at a view of {@code process} that cannot be killed
     * @param process the process
     */
    private static void assertReportedAsRunning(OsProcessTree tree, Process process) {
        try {
            tree.end("test");
            fail("a tree with a process that could not be killed must not be reported as ended");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(String.valueOf(process.pid())));
        }
        assertTrue("the process the kill was not delivered to is still running", process.isAlive());
    }

    /**
     * Returns a view of {@code handle} that the operating system does not let
     * this JVM kill.
     *
     * @param handle the process
     * @return the view
     */
    private static ProcessHandle unkillable(ProcessHandle handle) {
        return (ProcessHandle) Proxy.newProxyInstance(OsProcessTreeTest.class.getClassLoader(),
                new Class<?>[] {ProcessHandle.class}, (proxy, method, args) -> {
                    if (method.getName().equals("destroyForcibly")) return false;
                    if (method.getName().equals("equals")) return proxy == args[0];
                    if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                    return method.invoke(handle, args);
                });
    }

    /**
     * Returns a view of {@code handle} whose descendants cannot be read while
     * {@code failing} says so, as when the JVM has no file descriptor left to
     * read the process table with.
     *
     * @param handle  the process
     * @param failing asked before each read
     * @return the view
     */
    private static ProcessHandle unreadable(ProcessHandle handle, BooleanSupplier failing) {
        return (ProcessHandle) Proxy.newProxyInstance(OsProcessTreeTest.class.getClassLoader(),
                new Class<?>[] {ProcessHandle.class}, (proxy, method, args) -> {
                    if (method.getName().equals("descendants") && failing.getAsBoolean()) {
                        throw new IllegalStateException("Unable to open /proc");
                    }
                    if (method.getName().equals("equals")) return proxy == args[0];
                    return method.invoke(handle, args);
                });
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
