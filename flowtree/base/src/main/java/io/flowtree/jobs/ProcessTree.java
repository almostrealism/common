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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The process tree of a launched command: the root process and every
 * descendant it has been seen to start. This is the one place a process and
 * the processes it started are ended together and awaited; an agent session,
 * a prompt builder, a post-completion command and a shell job all end their
 * process trees through it.
 *
 * <p>A command has ended only when its whole tree has ended. The root process
 * is not enough: a command can leave a background process running (its output
 * redirected to a file, so it does not hold the command's stdout open), and
 * once the root exits that process is re-parented and no longer appears among
 * {@link ProcessHandle#descendants()}. The tree therefore remembers every
 * descendant it observes while the command runs ({@link #observe()}), and
 * {@link #end(String)} destroys whatever of it is still alive and waits for
 * it to go.</p>
 *
 * <p>Observation, not a process group, is what finds those processes: an
 * agent's shell tool starts each command in a session and process group of
 * its own, so a signal to the root's group would not reach them. A process
 * that is both started and re-parented between two observations is not
 * seen.</p>
 *
 * @author Michael Murray
 */
public final class ProcessTree implements ConsoleFeatures {

    /** The shortest interval between two {@link #observe()} scans. */
    private static final long OBSERVE_INTERVAL_MILLIS = 2_000L;

    /** How long {@link #end(String)} waits, in all, for the destroyed processes to exit. */
    private static final long TERMINATION_WAIT_MILLIS = 10_000L;

    /** The launched process, when the tree was created from one; otherwise {@code null}. */
    private final Process process;

    /** The root of the tree. */
    private final ProcessHandle root;

    /** Every descendant observed while the command ran, by process id. */
    private final Map<Long, ProcessHandle> observed = new LinkedHashMap<>();

    /** When the last {@link #observe()} scan ran, in milliseconds. */
    private long lastObservedAt;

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
     * Creates the tree rooted at {@code root}, a process this JVM did not
     * launch itself (such as the shell of a tmux pane), and records its
     * descendants as they are now.
     *
     * @param root the root process
     */
    public ProcessTree(ProcessHandle root) {
        this(null, root);
    }

    /**
     * Creates the tree and records the root's current descendants.
     *
     * @param process the launched process, or {@code null}
     * @param root    the root process
     */
    private ProcessTree(Process process, ProcessHandle root) {
        this.process = process;
        this.root = root;
        scan();
    }

    /**
     * Records the descendants the root has now, at most once per
     * {@link #OBSERVE_INTERVAL_MILLIS}. Called while the command runs (for an
     * agent session, after each output line), so a process started in the
     * background is remembered while it still descends from the root.
     */
    public synchronized void observe() {
        if (System.currentTimeMillis() - lastObservedAt < OBSERVE_INTERVAL_MILLIS) return;
        scan();
    }

    /** Records the root's current descendants. */
    private synchronized void scan() {
        lastObservedAt = System.currentTimeMillis();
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
        } catch (Exception e) {
            return !handle.isAlive();
        }
    }
}
