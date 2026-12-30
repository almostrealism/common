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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The process tree of a launched command: the root process and every
 * descendant it has been seen to start. This is the one place a process and
 * the processes it started are ended together and awaited; a native compiler
 * invocation, an agent session, a prompt builder, a post-completion command
 * and a shell job all end their process trees through it.
 *
 * <p>A command has ended only when its whole tree has ended. The root process
 * is not enough: a command can leave a background process running (its output
 * redirected to a file, so it does not hold the command's stdout open), and
 * once the root exits that process is re-parented and no longer appears among
 * {@link ProcessHandle#descendants()}. The tree therefore observes the root's
 * descendants every {@link #OBSERVE_INTERVAL_MILLIS} from its creation until
 * the root exits or the tree is ended, independently of anything the command
 * prints, and {@link #end(String)} destroys whatever it observed that is
 * still alive and waits for it to go. A caller creates the tree as soon as it
 * starts the command, so the whole run is observed.</p>
 *
 * <p>A command that is launched through {@link #grouped(List)} is also run as
 * the leader of a process group of its own, and every process still in that
 * group when the leader exits is killed by the group id, so a background
 * process it leaves behind is ended however quickly it was re-parented. That
 * is the only way a shell command, a post-completion command or a prompt
 * builder is launched. An agent session is not launched that way: its shell
 * tool starts each command in a session and process group of its own, so a
 * signal to the root's group would not reach them, and observation is what
 * finds those processes. A process an agent session both starts and
 * re-parents between two observations is not seen.</p>
 *
 * @author Michael Murray
 */
// TODO(review): name collides with the computation "process tree" (ProcessTreePositionKey); javadoc names flowtree consumers from base/io.
public final class ProcessTree implements ConsoleFeatures {

    /** The interval between two observations of the root's descendants. */
    private static final long OBSERVE_INTERVAL_MILLIS = 250L;

    /** Runs the observations of every tree, on one daemon thread. */
    private static final ScheduledExecutorService OBSERVER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "process-tree-observer");
        thread.setDaemon(true);
        return thread;
    });

    /** How long {@link #end(String)} waits, in all, for the destroyed processes to exit. */
    private static final long TERMINATION_WAIT_MILLIS = 10_000L;

    /** How long {@link #GROUP_RUNNER} waits for the group to empty once it is killed. */
    private static final long GROUP_TERMINATION_WAIT_SECONDS = 5;

    /**
     * The shell that runs its arguments as a command (see {@link #grouped(List)}).
     * Job control ({@code set -m}) starts the command as the leader of its own
     * process group, whose id is its process id; job control is then turned off
     * again, so the shell reports nothing of its own. Once the command exits, every
     * process still in that group (a background child the command left behind,
     * which the operating system has re-parented away from it, so
     * {@link ProcessHandle#descendants()} no longer reaches it) is killed by
     * that recorded group id, and the shell waits up to
     * {@link #GROUP_TERMINATION_WAIT_SECONDS} for the group to empty before
     * exiting with the command's status. Only the group of the command this
     * shell started is signalled; no process is selected by name. The
     * {@code kill -0} probe uses POSIX semantics available in the bash shipped
     * by both Linux and macOS, which have no common {@code setsid} command.
     */
    private static final String GROUP_RUNNER =
            "set -m\n"
                    + "\"$@\" &\n"
                    + "leader=$!\n"
                    + "set +m\n"
                    + "wait \"$leader\"\n"
                    + "status=$?\n"
                    + "kill -KILL -- \"-$leader\" 2>/dev/null\n"
                    + "tries=0\n"
                    + "while kill -0 -- \"-$leader\" 2>/dev/null && [ \"$tries\" -lt "
                    + (GROUP_TERMINATION_WAIT_SECONDS * 20) + " ]; do\n"
                    + "  sleep 0.05\n"
                    + "  tries=$((tries + 1))\n"
                    + "done\n"
                    + "exit \"$status\"\n";

    /** The launched process, when the tree was created from one; otherwise {@code null}. */
    private final Process process;

    /** The root of the tree. */
    private final ProcessHandle root;

    /** Every descendant observed while the command ran, by process id. */
    private final Map<Long, ProcessHandle> observed = new LinkedHashMap<>();

    /** The scheduled observation; cancelled once the root exits or the tree is ended. */
    private final ScheduledFuture<?> observation;

    /**
     * Creates the tree of a process this JVM launched and records its
     * descendants as they are now. Ending the tree destroys {@code process}
     * itself through {@link Process#destroyForcibly()}, which also closes the
     * streams the JVM holds to it.
     *
     * @param process the launched process
     */
    public ProcessTree(Process process) {
        this(process, process.toHandle());
    }

    /**
     * Creates the tree rooted at {@code root} and records its descendants as
     * they are now. Ending the tree destroys {@code root} through its handle
     * and leaves every stream to it open. This is the tree of a root that
     * has no {@link Process} in this JVM (such as the shell of a tmux pane),
     * and of a launched process whose output its caller goes on reading after
     * the tree is ended.
     *
     * @param root the root process
     */
    public ProcessTree(ProcessHandle root) {
        this(null, root);
    }

    /**
     * Returns the command line that runs {@code command} as the leader of a
     * process group of its own and, once it exits, ends every process still
     * in that group before exiting with its status. A process launched from
     * this command line is ended with its whole tree by a {@link ProcessTree}
     * created from it as soon as it starts: the group ends what the command
     * left running when it exits by itself, and {@link #end(String)} ends the
     * tree when the caller stops it.
     *
     * @param command the command and its arguments, starting with the executable
     * @return the command line to give a {@link ProcessBuilder}
     */
    public static List<String> grouped(List<String> command) {
        List<String> line = new ArrayList<>(List.of("bash", "-c", GROUP_RUNNER, "process-group-runner"));
        line.addAll(command);
        return line;
    }

    /**
     * Creates the tree, records the root's current descendants and starts
     * observing them every {@link #OBSERVE_INTERVAL_MILLIS}.
     *
     * @param process the launched process, or {@code null}
     * @param root    the root process
     */
    private ProcessTree(Process process, ProcessHandle root) {
        this.process = process;
        this.root = root;
        scan();
        this.observation = OBSERVER.scheduleWithFixedDelay(this::observe,
                OBSERVE_INTERVAL_MILLIS, OBSERVE_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
    }

    /**
     * Records the root's current descendants, so a process started in the
     * background is remembered while it still descends from the root, and
     * stops observing once the root has exited, since it then has none.
     */
    private void observe() {
        if (root.isAlive()) {
            scan();
        } else {
            observation.cancel(false);
        }
    }

    /** Records the root's current descendants. */
    private synchronized void scan() {
        root.descendants().forEach(handle -> observed.put(handle.pid(), handle));
    }

    /**
     * Ends the tree: records the descendants the root has now, destroys the
     * root and every observed process that is still alive, and waits for each
     * of them to exit. Returns only once none of them is running, or once
     * {@link #TERMINATION_WAIT_MILLIS} has passed, in which case the survivors
     * are named in a warning.
     *
     * <p>Safe to call on a tree that already ended, and from several threads:
     * a process that exited is skipped. The calling thread's interrupt status
     * is preserved but does not cut the wait short, because returning while
     * the tree still runs is the defect this method exists to prevent.</p>
     *
     * @param reason why the tree is being ended, for the log
     * @return the ids of the processes that had to be destroyed; empty when
     *         the whole tree had already ended
     */
    public List<Long> end(String reason) {
        observation.cancel(false);
        List<ProcessHandle> alive = new ArrayList<>();
        synchronized (this) {
            if (root.isAlive()) scan();
            for (ProcessHandle handle : observed.values()) {
                if (handle.isAlive()) alive.add(handle);
            }
        }
        if (root.isAlive()) alive.add(root);
        List<Long> destroyed = new ArrayList<>();
        if (alive.isEmpty()) return destroyed;

        for (ProcessHandle handle : alive) destroyed.add(handle.pid());
        warn("Process tree still running (" + reason + "); destroying pids " + destroyed);
        for (ProcessHandle handle : alive) {
            if (process != null && handle.equals(root)) {
                process.destroyForcibly();
            } else {
                handle.destroyForcibly();
            }
        }

        boolean interrupted = Thread.interrupted();
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TERMINATION_WAIT_MILLIS);
            List<Long> survivors = new ArrayList<>();
            for (ProcessHandle handle : alive) {
                if (!awaitExit(handle, deadline)) survivors.add(handle.pid());
            }
            if (!survivors.isEmpty()) {
                warn("Processes " + survivors + " did not exit within "
                        + TERMINATION_WAIT_MILLIS + "ms of being destroyed");
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        return destroyed;
    }

    /**
     * Waits until {@code deadline} for {@code handle} to exit.
     *
     * @param handle   the process to wait for
     * @param deadline the {@link System#nanoTime()} by which to stop waiting
     * @return {@code true} when it has exited
     */
    private static boolean awaitExit(ProcessHandle handle, long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) return !handle.isAlive();
        try {
            handle.onExit().get(remaining, TimeUnit.NANOSECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return !handle.isAlive();
        } catch (TimeoutException | ExecutionException | CancellationException e) {
            return !handle.isAlive();
        }
    }
}
