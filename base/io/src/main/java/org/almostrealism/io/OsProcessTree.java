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

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The tree of operating system processes that belongs to a launched command:
 * the root process and every descendant it has been seen to start. This is
 * the one place a process and the processes it started are ended together and
 * awaited. It is unrelated to the tree of computation {@code Process}es that
 * the optimizer works on, which is never run by the operating system.
 *
 * <p>A command has ended only when its whole tree has ended. The root process
 * is not enough: a command can leave a background process running (its output
 * redirected to a file, so it does not hold the command's stdout open), and
 * once the root exits that process is re-parented and no longer appears among
 * {@link ProcessHandle#descendants()}. The tree therefore observes the root's
 * descendants every {@link #OBSERVE_INTERVAL_MILLIS} from its creation until
 * the root exits or the tree is ended, independently of anything the command
 * prints, and {@link #end(String)} suspends whatever it observed that is still
 * alive, so that it starts nothing more, destroys it and waits for it to go. A
 * caller creates the tree as soon as it starts the command, so the whole run is
 * observed.</p>
 *
 * <p>A command that is launched through {@link #startGrouped(ProcessBuilder)} is
 * also run as the leader of a process group of its own, and every process still in that
 * group when the leader exits is killed by the group id, so a background
 * process it leaves behind is ended however quickly it was re-parented. A
 * caller that runs a self-contained command, such as a shell command line or
 * an agent, launches it that way. {@link #end(String)} signals the group of
 * every process of the tree that leads one, so a command stopped while it is
 * running is ended as completely. Grouping does not help with a command that
 * itself starts processes in sessions or process groups of their own: a signal
 * to the root's group does not reach those, and only observation finds them. One
 * that is both started and re-parented between two observations, and is left
 * in a group no observed process leads, is not seen.</p>
 *
 * <p>The tree is {@link Destroyable}: a caller that ends it once the command is
 * over, however that happens, holds it in a try-with-resources statement, and
 * destroying it ends it as {@link #end(String)} does. A caller that only waits
 * for the command calls {@link #awaitEnd(long, TimeUnit)}, which ends the tree
 * itself and does not let an interrupt hide a tree that could not be ended. A
 * caller that must end it from another thread, or with a reason of its own,
 * calls {@link #end(String)}; a tree already ended is destroyed without effect.</p>
 *
 * @author Michael Murray
 */
public final class OsProcessTree implements ConsoleFeatures, Destroyable {

    /** The interval between two observations of the root's descendants. */
    private static final long OBSERVE_INTERVAL_MILLIS = 250L;

    /** Runs the observations of every tree, on one daemon thread. */
    private static final ScheduledExecutorService OBSERVER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "os-process-tree-observer");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * How long each step of {@link #end(String)} may take: suspending the tree,
     * killing its groups, and waiting for the destroyed processes to exit.
     */
    private static final long TERMINATION_WAIT_MILLIS = 10_000L;

    /** How long {@link #AWAIT_GROUPS} waits for groups to empty once they are killed. */
    private static final long GROUP_TERMINATION_WAIT_SECONDS = 5;

    /**
     * Defines the shell function {@code await_groups}, which waits up to
     * {@link #GROUP_TERMINATION_WAIT_SECONDS} for every process group led by one of
     * its arguments to empty, and fails when one has not. A group is empty only when
     * the system says there is no such process: a probe also fails for a group of
     * processes this user may not signal, and that one is still there. All groups are
     * probed by one {@code kill}, which reports on each of them, in the form that the
     * shells of Linux and macOS share.
     */
    private static final String AWAIT_GROUPS =
            "await_groups() {\n"
                    + "  for group; do set -- \"$@\" \"-$group\"; shift; done\n"
                    + "  tries=0\n"
                    + "  until [ \"$(LC_ALL=C; export LC_ALL; kill -s 0 -- \"$@\" 2>&1"
                    + " | grep -c 'No such process')\" -eq $# ]; do\n"
                    + "    if [ \"$tries\" -ge " + (GROUP_TERMINATION_WAIT_SECONDS * 20) + " ]; then return 1; fi\n"
                    + "    sleep 0.05\n"
                    + "    tries=$((tries + 1))\n"
                    + "  done\n"
                    + "}\n";

    /**
     * The shell that runs its arguments as a command (see {@link #startGrouped(ProcessBuilder)}).
     * Job control ({@code set -m}) starts the command as the leader of its own
     * process group, whose id is its process id; job control is then turned off
     * again, so the shell reports nothing of its own. The shell then gives up the
     * streams it shares with the command, so that the command closing its input or
     * output is seen by the caller when it happens. Once the command exits, every
     * process still in that group (a background child the command left behind,
     * which the operating system has re-parented away from it, so
     * {@link ProcessHandle#descendants()} no longer reaches it) is killed by
     * that recorded group id, and the shell waits for the group to empty
     * ({@link #AWAIT_GROUPS}) before exiting with the command's status. Only the
     * group of the command this shell started is signalled; no process is
     * selected by name. Job control is used because Linux and macOS have no
     * common {@code setsid} command.
     */
    private static final String GROUP_RUNNER =
            AWAIT_GROUPS
                    + "set -m\n"
                    + "\"$@\" &\n"
                    + "leader=$!\n"
                    + "set +m\n"
                    + "exec </dev/null >/dev/null 2>&1\n"
                    + "wait \"$leader\"\n"
                    + "status=$?\n"
                    + "kill -KILL -- \"-$leader\"\n"
                    + "await_groups \"$leader\"\n"
                    + "exit \"$status\"\n";

    /**
     * Suspends each process given as an argument and, when it leads a process
     * group, the whole group. {@code kill} fails, and the shell goes on, for a
     * process that leads no group or has exited.
     */
    private static final String SUSPEND =
            "for pid; do kill -s STOP -- \"-$pid\"; kill -s STOP \"$pid\"; done; exit 0";

    /** Kills the process group led by each process given as an argument, when it leads one. */
    private static final String KILL_GROUPS =
            "for pid; do kill -s KILL -- \"-$pid\"; done; exit 0";

    /** Waits for the process group led by each process given as an argument to empty. */
    private static final String GROUPS_ENDED = AWAIT_GROUPS + "await_groups \"$@\"\n";

    /** Where {@link ProcessBuilder#start()} looks for a program when this JVM has no {@code PATH}. */
    private static final String DEFAULT_PATH = ":/bin:/usr/bin";

    /** The root of the tree. */
    private final ProcessHandle root;

    /** The descendants observed while the command ran, less those a later scan found to have exited. */
    private final Set<ProcessHandle> observed = new LinkedHashSet<>();

    /** Whether the last observation could not read the process table. */
    private volatile boolean unreadable;

    /**
     * Held by {@link #end(String)} for the whole of an ending, so that two threads
     * ending the tree at once do not suspend and destroy the same processes together:
     * the second waits, and then finds only what the first left running. It is not
     * the tree's own lock, which a scan holds, so the shared observer thread is never
     * kept waiting while an ending waits for processes to exit.
     */
    private final Object ending = new Object();

    /** The scheduled observation; cancelled once the root exits or the tree is ended. */
    private volatile ScheduledFuture<?> observation;

    /**
     * Creates the tree of a process this JVM launched, which is the tree
     * rooted at its handle.
     *
     * @param process the launched process
     */
    public OsProcessTree(Process process) {
        this(process.toHandle());
    }

    /**
     * Creates the tree rooted at {@code root}, records its descendants as they
     * are now and goes on observing them every {@link #OBSERVE_INTERVAL_MILLIS}.
     * Ending the tree closes none of the streams the JVM holds to {@code root},
     * so a caller can still read what the command wrote before it was ended.
     *
     * @param root the root process
     */
    public OsProcessTree(ProcessHandle root) {
        this.root = root;
        observe();
        this.observation = OBSERVER.scheduleWithFixedDelay(this::observe,
                OBSERVE_INTERVAL_MILLIS, OBSERVE_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
    }

    /**
     * Returns the command line that runs {@code command} through
     * {@link #GROUP_RUNNER}.
     *
     * @param command the command and its arguments, starting with the executable
     * @return the command line to give a {@link ProcessBuilder}
     */
    private static List<String> grouped(List<String> command) {
        List<String> line = new ArrayList<>(List.of("bash", "-c", GROUP_RUNNER, "process-group-runner"));
        line.addAll(command);
        return line;
    }

    /**
     * Starts the command of {@code builder} as the leader of a process group of
     * its own; once it exits, every process still in that group is ended before
     * the returned process exits with the command's status. An
     * {@link OsProcessTree} created from the returned process as soon as it
     * starts ends the command with its whole tree: the group ends what the
     * command left running when it exits by itself, and {@link #end(String)}
     * ends the tree when the caller stops it.
     *
     * <p>The executable is found here, once, and the shell is given its absolute
     * path, so the shell looks nothing up and cannot find a different program.
     * When there is no such executable this fails as {@link ProcessBuilder#start()}
     * does; the shell is never started, so a missing executable cannot look like
     * a command that ran and failed. An executable that is found, but that the
     * system then refuses to run, such as a script whose interpreter is missing, is
     * refused by {@link ProcessBuilder#start()} and not here: it looks like a
     * command that exited with status 126 or 127. The builder holds the same command
     * afterwards.</p>
     *
     * @param builder the configured builder, holding the command itself
     * @return the started process, to create an {@link OsProcessTree} from
     * @throws IOException if the executable cannot be found or the process cannot be started
     */
    public static Process startGrouped(ProcessBuilder builder) throws IOException {
        List<String> command = builder.command();
        List<String> resolved = new ArrayList<>(command);
        resolved.set(0, executable(command.get(0), builder));
        try {
            return builder.command(grouped(resolved)).start();
        } finally {
            builder.command(command);
        }
    }

    /**
     * Ends the process group of a {@code leader} that was not launched through
     * {@link #startGrouped(ProcessBuilder)} but, like the shell used there, kills
     * its own group as its last act. The leader is given {@code grace} to do so, and
     * then whatever is left in its group is killed from here, as {@link #end(String)}
     * kills a group, also when the leader has exited without having killed it. An
     * {@link OsProcessTree} of the leader cannot do this: it has nothing to end once
     * its root has exited, and {@link #suspend()} states which processes cannot be
     * its root.
     *
     * <p>Returns only once no process is left in the group, or after
     * {@link #GROUP_TERMINATION_WAIT_SECONDS}: a kill is asynchronous, so the
     * leader's own exit does not show that the rest of its group has exited.</p>
     *
     * <p>A process id is not given to a new process while a group of that id exists,
     * so when another process holds the leader's id its group has ended, and nothing
     * is signalled. {@code leader} must be a handle taken while it was running, and
     * the group must be ended soon after the leader has exited: an id reused by
     * another group leader that has exited in its turn looks like the leader's own.
     * The calling thread's interrupt status is preserved but does not cut the ending
     * short.</p>
     *
     * @param leader the process that leads the group
     * @param grace  how long the leader may take to end the group itself
     * @param unit   the unit of {@code grace}
     * @return {@code true} when the group is empty; {@code false} when something
     *         was still in it when the wait ended: a process that was killed but has
     *         not been reaped, or one this user may not signal
     * @throws IllegalStateException if the group was not signalled in time
     * @throws UncheckedIOException  if the signalling shell cannot be started
     */
    public static boolean endGroup(ProcessHandle leader, long grace, TimeUnit unit) {
        awaitExit(leader, System.nanoTime() + unit.toNanos(grace));
        Optional<ProcessHandle> holder = ProcessHandle.of(leader.pid());
        if (holder.isPresent() && !holder.get().equals(leader)) return true;

        signal(KILL_GROUPS, List.of(leader), terminationDeadline());
        return succeeds(GROUPS_ENDED, List.of(leader), terminationDeadline());
    }

    /**
     * Returns the absolute path of the executable file that {@link ProcessBuilder#start()}
     * would run for {@code name}: a path, relative to the builder's working directory, or
     * a name in one of the directories of this JVM's {@code PATH}. The {@code PATH} of the
     * builder's environment is what the command itself sees; it does not decide which
     * program is run, here or in {@link ProcessBuilder#start()}.
     *
     * @param name    the executable, as the command names it
     * @param builder the builder whose working directory applies
     * @return the absolute path of the executable file
     * @throws IOException if there is no such executable file
     */
    private static String executable(String name, ProcessBuilder builder) throws IOException {
        Path directory = (builder.directory() == null ? Path.of("") : builder.directory().toPath()).toAbsolutePath();
        Optional<Path> found = name.contains("/")
                ? Optional.of(directory.resolve(name)).filter(SystemUtils::isExecutableFile)
                : SystemUtils.findOnPath(name, System.getenv().getOrDefault("PATH", DEFAULT_PATH),
                        directory, SystemUtils::isExecutableFile);
        return found.map(Path::toString).orElseThrow(() ->
                new IOException("Cannot run program \"" + name + "\": no such executable file"));
    }

    /**
     * Observes the tree once, so a process started in the background is
     * remembered while it still descends from the root, and stops observing
     * once the root has exited, since it then starts none.
     *
     * <p>Reading the process table can fail for a moment (when the JVM has no
     * file descriptor left to open it with, for example), which the JDK reports
     * as a {@link RuntimeException}. Such a failure costs this one observation:
     * the first of a run of them is logged, and the next observation is still
     * made, since an exception that escaped here would end every later
     * observation of the tree. A process that is both started and re-parented
     * while the table cannot be read is not seen, and {@link #end(String)} does
     * not report that; it reports only a table it cannot read itself. An
     * {@link Error} is not a failure to read the process table and is never
     * caught.</p>
     */
    private void observe() {
        try {
            if (root.isAlive()) {
                scan();
                unreadable = false;
            } else if (observation != null) {
                observation.cancel(false);
            }
        } catch (RuntimeException e) {
            if (!unreadable) {
                warn("Could not observe the process tree of pid " + root.pid() + "; retrying every "
                        + OBSERVE_INTERVAL_MILLIS + "ms", e);
            }
            unreadable = true;
        }
    }

    /**
     * Records the current descendants of the root and of every observed process
     * that is still alive, and forgets the processes that have exited. The
     * observed processes are read as well as the root because one that was
     * re-parented no longer leads the root to what it goes on to start.
     *
     * <p>{@link ProcessHandle#descendants()} reads the whole process table on
     * each call, so it is called for the root alone. The observed processes it
     * does not reach, those that were re-parented, are followed through one
     * further snapshot of the table, taken only when there are any: calling it
     * for each of them would make a scan of a tree that has started thousands
     * of processes read the table thousands of times.</p>
     */
    private synchronized void scan() {
        observed.removeIf(handle -> !handle.isAlive());
        Set<ProcessHandle> found = new LinkedHashSet<>();
        if (root.isAlive()) root.descendants().forEach(found::add);

        Deque<ProcessHandle> pending = new ArrayDeque<>();
        for (ProcessHandle handle : observed) {
            if (!found.contains(handle)) pending.add(handle);
        }
        if (!pending.isEmpty()) {
            Map<Long, List<ProcessHandle>> children = new HashMap<>();
            ProcessHandle.allProcesses().forEach(handle -> handle.parent().ifPresent(parent ->
                    children.computeIfAbsent(parent.pid(), pid -> new ArrayList<>()).add(handle)));
            while (!pending.isEmpty()) {
                ProcessHandle origin = pending.removeFirst();
                if (found.add(origin)) pending.addAll(children.getOrDefault(origin.pid(), List.of()));
            }
        }
        observed.addAll(found);
    }

    /**
     * Returns the processes of the tree that are running, as far as it has been
     * observed.
     *
     * @return the live processes, the root last
     */
    private synchronized List<ProcessHandle> alive() {
        List<ProcessHandle> alive = new ArrayList<>();
        for (ProcessHandle handle : observed) {
            if (handle.isAlive()) alive.add(handle);
        }
        if (root.isAlive()) alive.add(root);
        return alive;
    }

    /**
     * Ends the tree: suspends it so it can start nothing more, destroys the
     * root and every process of the tree that is still alive, and waits for each
     * of them to exit. Returns only once none of them is running, or once
     * {@link #TERMINATION_WAIT_MILLIS} has passed. A survivor the kill was
     * delivered to runs no more of its program (it is held in the kernel, or
     * has exited and not been reaped by its parent) and is named in a warning.
     * A survivor the kill could not be delivered to (one the operating system
     * does not let this JVM signal) is still running, and this method throws
     * rather than return as though the tree had ended. A process that was never
     * observed, but is in a group one of them leads, is killed with them, and this
     * waits for that group to empty. Its id is not returned, because only its group
     * is known, and a group that is not seen to empty is reported in a warning.
     *
     * <p>Safe to call on a tree that already ended, and from several threads:
     * endings are made one at a time, and a process that exited is skipped, so a
     * later call returns only once the tree has ended. The calling thread's interrupt status
     * is preserved but does not cut the wait short, because returning while
     * the tree still runs is the defect this method exists to prevent.</p>
     *
     * @param reason why the tree is being ended, for the log
     * @return the ids of the processes that had to be destroyed; empty when
     *         the whole tree had already ended
     * @throws RuntimeException if the tree could not be read or suspended, or its
     *         groups could not be signalled, so that it may have members this did
     *         not find (every process known to belong to it has been destroyed
     *         and awaited by then), or if a process of the tree could not be
     *         killed and is still running; when several of these happen, the
     *         later ones are attached to the first as suppressed
     */
    public List<Long> end(String reason) {
        synchronized (ending) {
            observation.cancel(false);
            try {
                suspend();
            } catch (RuntimeException | Error e) {
                Try.runAfterFailure(e, () -> killAlive(reason));
                throw e;
            }
            return killAlive(reason);
        }
    }

    /**
     * Waits at most {@code timeout} for the root to exit, and ends the tree before
     * returning, whether the root exited, ran out of time, or the wait was
     * interrupted. A failure to end the tree is always what this throws, also when
     * the wait was interrupted (the interrupt is then attached to it, and the
     * interrupt status set again): a caller that handles an interrupt as the end of
     * the command must not do so while the command may still be running.
     *
     * @param timeout how long the root may take
     * @param unit    the unit of {@code timeout}
     * @return {@code true} when the root exited by itself in time
     * @throws InterruptedException if the wait was interrupted, once the tree has ended
     * @throws RuntimeException as {@link #end(String)} does
     */
    public boolean awaitEnd(long timeout, TimeUnit unit) throws InterruptedException {
        boolean exited;
        try {
            root.onExit().get(timeout, unit);
            exited = true;
        } catch (TimeoutException | ExecutionException | CancellationException e) {
            exited = !root.isAlive();
        } catch (InterruptedException e) {
            try {
                end("waiting for pid " + root.pid() + " was interrupted");
            } catch (RuntimeException | Error failure) {
                failure.addSuppressed(e);
                Thread.currentThread().interrupt();
                throw failure;
            }
            throw e;
        }
        end("pid " + root.pid() + (exited ? " exited"
                : " did not exit within " + unit.toMillis(timeout) + "ms"));
        return exited;
    }

    /**
     * Ends the tree as {@link #end(String)} does, for a caller whose scope over
     * the command has closed: every process of the tree is ended and awaited
     * before this returns. Safe to call on a tree that already ended.
     *
     * @throws RuntimeException as {@link #end(String)} does
     */
    @Override
    public void destroy() {
        end("the scope that launched pid " + root.pid() + " closed");
        Destroyable.super.destroy();
    }

    /**
     * Suspends every process of the tree, and returns once a scan finds none
     * that is not suspended. A process that starts another between a scan and
     * its own destruction would leave a child that is re-parented at once and
     * found by nothing; a suspended process starts none, so what the last scan
     * found is the whole tree. That holds only while nothing resumes a process of
     * the tree, which is not checked, because the JVM cannot see whether a process
     * is stopped: a tree must not be rooted at a process whose parent resumes it, as
     * the tmux server does for the process of a pane.
     *
     * @throws IllegalStateException if new processes keep appearing for
     *         {@link #TERMINATION_WAIT_MILLIS}
     */
    private void suspend() {
        long deadline = terminationDeadline();
        Set<ProcessHandle> suspended = new HashSet<>();
        while (true) {
            scan();
            List<ProcessHandle> running = alive();
            running.removeAll(suspended);
            if (running.isEmpty()) return;
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("The process tree of pid " + root.pid()
                        + " was still starting processes after " + TERMINATION_WAIT_MILLIS + "ms");
            }
            signal(SUSPEND, running, deadline);
            suspended.addAll(running);
        }
    }

    /**
     * Signals {@code handles} by running {@code script}, which uses the shell's
     * own {@code kill} since the JVM can only terminate a process, and cannot
     * signal a group. One that has exited in the meantime is skipped by the
     * shell. One the operating system does not let this JVM signal is not
     * affected, but cannot be killed either, which
     * {@link #killAndAwait(List, String)} reports.
     *
     * @param script   {@link #SUSPEND} or {@link #KILL_GROUPS}
     * @param handles  the processes to signal
     * @param deadline the {@link System#nanoTime()} by which to stop waiting for the shell
     * @throws IllegalStateException if the shell did not get through every process
     */
    private static void signal(String script, List<ProcessHandle> handles, long deadline) {
        if (!succeeds(script, handles, deadline)) {
            throw new IllegalStateException("The processes of a tree could not all be signalled");
        }
    }

    /**
     * Runs a shell script that signals or probes processes, discarding its output.
     * An interrupt does not cut it short, and is preserved.
     *
     * @param script   the script
     * @param handles  the processes whose ids are its arguments
     * @param deadline the {@link System#nanoTime()} by which to stop waiting for it
     * @return {@code true} when it exited in time with status 0
     * @throws UncheckedIOException if it cannot be started
     */
    private static boolean succeeds(String script, List<ProcessHandle> handles, long deadline) {
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "process-tree-signal"));
        for (ProcessHandle handle : handles) command.add(String.valueOf(handle.pid()));
        try {
            Process process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            // Once it has exited, join only waits for the JVM to record the exit status
            return awaitExit(process.toHandle(), deadline) && process.onExit().join().exitValue() == 0;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not signal a process tree", e);
        }
    }

    /**
     * Destroys every process of the tree that is still alive and waits for each
     * of them to exit; see {@link #end(String)}. The groups they lead are killed
     * first, while the leaders still hold the group ids, and awaited last, because a
     * leader that was killed stays in its group until its parent, which may be
     * suspended, has been killed too. A failure to kill the groups is thrown only
     * once the processes themselves have been killed and awaited.
     *
     * @param reason why the tree is being ended, for the log
     * @return the ids of the processes that had to be destroyed
     */
    private List<Long> killAlive(String reason) {
        List<ProcessHandle> alive = alive();
        List<Long> destroyed = new ArrayList<>();
        if (alive.isEmpty()) return destroyed;

        for (ProcessHandle handle : alive) destroyed.add(handle.pid());
        warn("Process tree still running (" + reason + "); destroying pids " + destroyed);
        Try.runAll(List.of(() -> signal(KILL_GROUPS, alive, terminationDeadline()),
                () -> killAndAwait(alive, reason),
                () -> {
                    if (succeeds(GROUPS_ENDED, alive, terminationDeadline())) return;
                    warn("The process groups led by pids " + destroyed + " were not all seen to empty");
                }));
        return destroyed;
    }

    /**
     * Kills each of {@code handles} and waits for it to exit.
     *
     * @param handles the processes to kill
     * @param reason  why the tree is being ended, for the error message
     * @throws IllegalStateException if a process the kill could not be delivered
     *         to is still running when the wait ends
     */
    private void killAndAwait(List<ProcessHandle> handles, String reason) {
        long deadline = terminationDeadline();
        Set<ProcessHandle> refused = new HashSet<>();
        for (ProcessHandle handle : handles) {
            if (!handle.destroyForcibly()) refused.add(handle);
        }

        List<Long> survivors = new ArrayList<>();
        List<Long> running = new ArrayList<>();
        for (ProcessHandle handle : handles) {
            if (awaitExit(handle, deadline)) continue;
            (refused.contains(handle) ? running : survivors).add(handle.pid());
        }
        if (!survivors.isEmpty()) {
            warn("Processes " + survivors + " did not exit within "
                    + TERMINATION_WAIT_MILLIS + "ms of being killed");
        }
        if (!running.isEmpty()) {
            throw new IllegalStateException("Processes " + running + " of the process tree of pid "
                    + root.pid() + " could not be killed and are still running (" + reason + ")");
        }
    }

    /**
     * Returns when a step of an ending that starts now must be over.
     *
     * @return the {@link System#nanoTime()} {@link #TERMINATION_WAIT_MILLIS} from now
     */
    private static long terminationDeadline() {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TERMINATION_WAIT_MILLIS);
    }

    /**
     * Waits until {@code deadline} for {@code handle} to exit. An interrupt,
     * whether pending already or arriving during the wait, does not end the
     * wait; the interrupt status is set again before this returns.
     *
     * @param handle   the process to wait for
     * @param deadline the {@link System#nanoTime()} by which to stop waiting
     * @return {@code true} when it has exited
     */
    private static boolean awaitExit(ProcessHandle handle, long deadline) {
        boolean interrupted = false;
        try {
            while (true) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return !handle.isAlive();
                try {
                    handle.onExit().get(remaining, TimeUnit.NANOSECONDS);
                    return true;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (TimeoutException | ExecutionException | CancellationException e) {
                    return !handle.isAlive();
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
