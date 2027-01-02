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
import org.almostrealism.io.OsProcessTree;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies that {@link AgentProcessRunner} reports an agent session as over
 * only once the session's whole process tree has ended.
 *
 * <p>The job treats the runner's return as the end of a phase and moves on to
 * the next phase and, finally, to the commit. A runner that returns while the
 * agent, or a process the agent started, is still running lets that process
 * keep editing the working tree after the job has decided what it produced.
 * Each test makes the runner return by a different route and then asserts that
 * nothing the session started is still alive.</p>
 */
public class AgentSessionTreeTest extends TestSuiteBase {

    /**
     * A session that exits while a background command it started is still
     * running, with that command's output redirected so it does not keep the
     * session's stdout open, does not leave the command behind. The session
     * prints nothing after starting the command, so the command is found by
     * the tree's own observation, not by anything the output triggers.
     */
    @Test(timeout = 30000)
    public void backgroundCommandLeftByTheSessionEndsWithIt() {
        RecordingLogger logger = new RecordingLogger();
        ProcessBuilder pb = new ProcessBuilder("sh", "-c",
                "sleep 60 >/dev/null 2>&1 & echo background=$!; sleep 1");

        AgentProcessRunner.Result result = AgentProcessRunner.runAttempt(
                pb, 60_000L, "background-test", logger);

        assertEquals(0, result.exitCode());
        long background = logger.pid("background=");
        assertFalse("the background command must not outlive the session",
                isAlive(background));
    }

    /**
     * A tmux session that exits while a background command it started is
     * still running does not leave the command behind either: the tmux path
     * ends its pane's tree as the in-process path ends its process's tree.
     * The command ignores {@code SIGHUP}, as a {@code nohup} command does, so
     * the hangup tmux delivers when the pane closes does not end it. A host
     * without tmux cannot run this test, and fails it.
     */
    @Test(timeout = 60000)
    public void backgroundCommandLeftByATmuxSessionEndsWithIt() {
        assertTrue("tmux must be on the PATH to test the tmux session path", TmuxSession.isAvailable());
        RecordingLogger logger = new RecordingLogger();
        ProcessBuilder pb = new ProcessBuilder("sh", "-c",
                "(trap '' HUP; exec sleep 60) >/dev/null 2>&1 & echo background=$!; sleep 1");

        AgentProcessRunner.runAttempt(pb, true, 60_000L, "tmux-background-test", logger);

        long background = logger.pid("background=");
        assertFalse("the background command must not outlive the tmux session",
                isAlive(background));
    }

    /**
     * A session that starts a background command and exits at once, before any
     * observation could see the command, does not leave it behind.
     */
    @Test(timeout = 30000)
    public void unobservedBackgroundCommandEndsWithTheSession() {
        assertUnobservedCommandEnds(false);
    }

    /** The same holds for a tmux session, whose hangup the command ignores. */
    @Test(timeout = 60000)
    public void unobservedBackgroundCommandEndsWithATmuxSession() {
        assertTrue("tmux must be on the PATH to test the tmux session path", TmuxSession.isAvailable());
        assertUnobservedCommandEnds(true);
    }

    /**
     * Runs, several times, an agent that exits as soon as it has started a
     * background command that ignores {@code SIGHUP}, and verifies that the
     * command has ended and that the agent's own exit code is reported.
     *
     * @param useTmux whether to run the agent in a tmux session
     */
    private void assertUnobservedCommandEnds(boolean useTmux) {
        for (int run = 0; run < 5; run++) {
            RecordingLogger logger = new RecordingLogger();
            ProcessBuilder pb = new ProcessBuilder("sh", "-c",
                    "trap '' HUP; sleep 60 >/dev/null 2>&1 & echo background=$!; exit 3");

            AgentProcessRunner.Result result = AgentProcessRunner.runAttempt(
                    pb, useTmux, 60_000L, "unobserved-test-" + run, logger);

            assertEquals("the agent's exit code is reported", 3, result.exitCode());
            assertFalse("run " + run + ": the background command must not outlive the session",
                    isAlive(logger.pid("background=")));
        }
    }

    /**
     * Closing a tmux session that is still starting processes leaves none of
     * them running, including those started since the tree was last observed.
     * Each ignores {@code SIGHUP}, so the hangup tmux delivers ends only the
     * shell that started it, which would leave it re-parented and unseen if the
     * session were killed before its tree is read. It is run many times because a
     * process is missed only when it is started just as its parent is ended.
     */
    @Test(timeout = 60000)
    public void closingABusyTmuxSessionLeavesNothingRunning() throws Exception {
        assertClosingEndsStarts("i=0; while [ $i -lt 500 ]; do (trap '' HUP; exec sleep "
                + "MARK) >/dev/null 2>&1 & i=$((i + 1)); sleep 0.01; done; wait", 0L);
    }

    /**
     * The processes that are still starting others may themselves have been re-parented
     * away from the command. They stay in the pane's process group, so anything
     * that made the tmux server resume that group while the session is ended
     * would let them start more after the tree was last read.
     */
    @Test(timeout = 90000)
    public void closingATmuxSessionEndsAReparentedProcessStillStartingOthers() throws Exception {
        assertClosingEndsStarts("sh -c 'for j in 1 2 3 4 5 6 7 8; do (trap \"\" HUP; i=0; while [ $i -lt 300 ]; do "
                + "sleep MARK & i=$((i + 1)); sleep 0.01; done; wait) >/dev/null 2>&1 & done; sleep 0.6'; exec sleep 60", 700L);
    }

    /**
     * Closes, many times over, a tmux session whose command goes on starting
     * processes, and verifies that none of them is running afterwards.
     *
     * @param script the shell script to run, which starts {@code sleep MARK}
     *               processes; each run gives them an argument of its own
     * @param settleMillis how long to leave the command running before the close
     */
    private void assertClosingEndsStarts(String script, long settleMillis) throws Exception {
        assertTrue("tmux must be on the PATH to test the tmux session path", TmuxSession.isAvailable());
        for (int run = 0; run < 15; run++) {
            String mark = "30.0" + ProcessHandle.current().pid() + run;
            try (TmuxSession session = TmuxSession.create()) {
                session.start(List.of("sh", "-c", script.replace("MARK", mark)));
                while (sleeping(mark).size() < 20) Thread.sleep(20L);
                Thread.sleep(settleMillis);
            }
            Thread.sleep(100L); // Long enough for a child forked just before to have become sleep

            List<ProcessHandle> escaped = sleeping(mark);
            escaped.forEach(ProcessHandle::destroyForcibly);
            assertTrue("run " + run + " leaves nothing running: " + escaped, escaped.isEmpty());
        }
    }

    /**
     * Returns the running processes that were given {@code argument}.
     *
     * @param argument an argument no other process has
     * @return the processes
     */
    private static List<ProcessHandle> sleeping(String argument) {
        return ProcessHandle.allProcesses()
                .filter(handle -> List.of(handle.info().arguments().orElse(new String[0])).contains(argument))
                .collect(Collectors.toList());
    }

    /**
     * A session the inactivity watchdog kills is ended with its whole tree,
     * through the same {@link OsProcessTree} the runner ends every session with.
     */
    @Test(timeout = 60000)
    public void inactivityKillEndsTheWholeTree() {
        RecordingLogger logger = new RecordingLogger();
        ProcessBuilder pb = new ProcessBuilder("sh", "-c",
                "sleep 60 >/dev/null 2>&1 & echo background=$!; sleep 60");

        AgentProcessRunner.Result result = AgentProcessRunner.runAttempt(
                pb, 1_000L, "inactivity-test", logger);

        assertTrue("the watchdog killed the silent session", result.killedForInactivity());
        assertFalse("the background command must not outlive the killed session",
                isAlive(logger.pid("background=")));
    }

    /**
     * A tmux session the inactivity watchdog kills is reported as killed, as a
     * session run directly is, rather than failing because its session is closed
     * by the time the runner asks for the exit code; its tree is ended as well.
     */
    @Test(timeout = 60000)
    public void inactivityKillOfATmuxSessionIsReported() {
        assertTrue("tmux must be on the PATH to test the tmux session path", TmuxSession.isAvailable());
        RecordingLogger logger = new RecordingLogger();
        ProcessBuilder pb = new ProcessBuilder("sh", "-c",
                "(trap '' HUP; exec sleep 60) >/dev/null 2>&1 & echo background=$!; sleep 60");

        AgentProcessRunner.Result result = AgentProcessRunner.runAttempt(
                pb, true, 1_000L, "tmux-inactivity-test", logger);

        assertTrue("the watchdog killed the silent session", result.killedForInactivity());
        assertFalse("the background command must not outlive the killed session",
                isAlive(logger.pid("background=")));
    }

    /**
     * A runner whose output handling throws an exception does not leave the
     * agent running when the exception reaches the job.
     */
    @Test(timeout = 30000)
    public void runnerFailureEndsTheSession() {
        assertFailureEndsTheSession(new IllegalStateException("logging failed"));
    }

    /**
     * A runner whose output handling throws an {@link Error}, such as a class
     * that can no longer be loaded from a jar rebuilt while the job ran, does
     * not leave the agent running when the error reaches the job.
     */
    @Test(timeout = 30000)
    public void runnerErrorEndsTheSession() {
        assertFailureEndsTheSession(new NoClassDefFoundError("io/flowtree/jobs/Missing"));
    }

    /**
     * Runs an agent whose second output line makes the logger throw
     * {@code thrown}, and asserts that exactly that throwable reaches the
     * caller and that the agent has ended by then.
     *
     * @param thrown the exception or error the logger throws
     */
    private void assertFailureEndsTheSession(Throwable thrown) {
        RecordingLogger logger = new RecordingLogger();
        logger.failOn("boom", thrown);
        ProcessBuilder pb = new ProcessBuilder("sh", "-c", "echo agent=$$; echo boom; sleep 60");

        try {
            AgentProcessRunner.runAttempt(pb, 60_000L, "failure-test", logger);
            fail("the logger's failure should reach the caller");
        } catch (RuntimeException | Error e) {
            assertSame("the runner's own failure propagates unchanged", thrown, e);
        }

        assertFalse("the agent must not outlive a failed runner", isAlive(logger.pid("agent=")));
    }

    /**
     * A runner interrupted while waiting for an agent that closed its output
     * but kept running does not return with the agent still alive, and leaves
     * its thread's interrupt status set.
     */
    @Test(timeout = 30000)
    public void interruptedWaitEndsTheSession() throws InterruptedException {
        RecordingLogger logger = new RecordingLogger();
        ProcessBuilder pb = new ProcessBuilder("sh", "-c",
                "echo agent=$$; exec >/dev/null 2>&1; sleep 60");
        AtomicReference<Boolean> interruptedAfter = new AtomicReference<>();

        Thread runner = new Thread(() -> {
            AgentProcessRunner.runAttempt(pb, 60_000L, "interrupt-test", logger);
            interruptedAfter.set(Thread.currentThread().isInterrupted());
        });
        runner.start();
        logger.awaitLine("Process output stream closed");
        runner.interrupt();
        runner.join(20_000L);

        assertFalse("the runner must return once interrupted", runner.isAlive());
        assertTrue("the interrupt is preserved for the caller", interruptedAfter.get());
        assertFalse("the agent must not outlive an interrupted runner", isAlive(logger.pid("agent=")));
    }

    /**
     * When a session's wait is interrupted or its read fails, and closing the
     * session then fails to end its tree, the failed ending reaches the job
     * rather than being logged with the interrupt: the agent may still be running.
     */
    @Test(timeout = 30000)
    public void unendedTreeIsNotHiddenByAFailedRead() {
        for (Exception ended : List.of(new InterruptedException("stopped"), new IOException("read failed"))) {
            IllegalStateException unended = new IllegalStateException("still running");
            ended.addSuppressed(unended);
            try {
                AgentProcessRunner.accountFor(ended, true, new RecordingLogger());
                fail("the failure to end the session must reach the caller");
            } catch (IllegalStateException e) {
                assertSame(unended, e);
            } finally {
                assertEquals("only an interrupt is preserved",
                        ended instanceof InterruptedException, Thread.interrupted());
            }
        }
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

    /** A logger that records every line, and can be told to fail on one. */
    private static final class RecordingLogger implements ConsoleFeatures {

        /** Every line logged or warned. */
        private final List<String> lines = new CopyOnWriteArrayList<>();

        /** A line on which {@link #log(String)} throws, or {@code null}. */
        private volatile String failure;

        /** What {@link #log(String)} throws on {@link #failure}. */
        private volatile Throwable thrown;

        /**
         * Makes {@link #log(String)} throw {@code thrown} when it receives
         * {@code line}.
         *
         * @param line   the line to fail on
         * @param thrown an unchecked exception or an error
         */
        void failOn(String line, Throwable thrown) {
            this.thrown = thrown;
            failure = line;
        }

        @Override
        public void log(String message) {
            lines.add(message);
            if (!message.equals(failure)) return;
            if (thrown instanceof Error) throw (Error) thrown;
            throw (RuntimeException) thrown;
        }

        @Override
        public void warn(String message) {
            lines.add(message);
        }

        @Override
        public void warn(String message, Throwable ex) {
            lines.add(message);
        }

        /**
         * Returns the process id logged after {@code prefix}.
         *
         * @param prefix the text before the id
         * @return the id
         */
        long pid(String prefix) {
            for (String line : lines) {
                if (line.startsWith(prefix)) return Long.parseLong(line.substring(prefix.length()).trim());
            }
            fail("no line starting with " + prefix + " in " + lines);
            return -1;
        }

        /**
         * Waits until a line starting with {@code prefix} has been recorded.
         *
         * @param prefix the text to wait for
         * @throws InterruptedException if the wait is interrupted
         */
        void awaitLine(String prefix) throws InterruptedException {
            while (lines.stream().noneMatch(line -> line.startsWith(prefix))) {
                Thread.sleep(50L);
            }
        }
    }
}
