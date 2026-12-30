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

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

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
