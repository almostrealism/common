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

import io.almostrealism.error.Try;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.OsProcessTree;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * A handle to a {@code tmux} session running a single user command.
 *
 * <p>This class lets a {@link GitManagedJob} subclass start a subprocess
 * inside a real terminal (a tmux pane), inject keystrokes into that pane,
 * stream the pane's output line-by-line, wait for completion, and forcibly
 * terminate the session. Compared with a raw {@link ProcessBuilder} the
 * tmux backing gives the child process a controlling tty -- which makes
 * subprocesses that probe {@code isatty()} behave the way they would in a
 * developer's shell, and provides a stable channel for sending text mid-run.</p>
 *
 * <h2>Lifecycle</h2>
 * <pre>{@code
 * try (TmuxSession session = TmuxSession.create()) {
 *     session.workingDirectory(new File("/tmp/work"))
 *            .environment("FOO", "bar")
 *            .start(List.of("my-command", "--flag"));
 *     try (BufferedReader r = session.captureOutput()) {
 *         String line;
 *         while ((line = r.readLine()) != null) {
 *             // do something with each line
 *         }
 *     }
 *     int exit = session.waitFor(-1);
 * }
 * }</pre>
 *
 * <h2>Output capture</h2>
 *
 * <p>Output is captured via {@code tmux pipe-pane} into a temporary log file.
 * {@link #captureOutput()} returns a {@link BufferedReader} that tails that
 * file: reads block until either more bytes are written by tmux or the
 * session terminates. The reader returns {@code -1}/{@code null} on EOF
 * once the session has ended and the trailing bytes have been drained.</p>
 *
 * <h2>Exit codes</h2>
 *
 * <p>The user-supplied command is wrapped in a small bash script that
 * captures {@code $?} into a temp file once the command returns; that file
 * is read by {@link #waitFor(long)}. A session that is killed (for example by
 * the inactivity monitor) yields the killed command's own status, such as 137,
 * when the script had time to record it, and {@code -1} otherwise.</p>
 *
 * <h2>Thread safety</h2>
 *
 * <p>{@link #start(List)} and {@link #close()} are synchronized.
 * {@link #captureOutput()} may be called concurrently with
 * {@link #sendText(String)} / {@link #sendLine(String)} / {@link #waitFor(long)}.</p>
 */
public final class TmuxSession implements AutoCloseable, ConsoleFeatures {

    /** Tmux executable name. Looked up on {@code PATH}. */
    private static final String TMUX = "tmux";

    /** Poll interval used by the tailing reader and {@link #waitFor(long)}. */
    private static final long POLL_INTERVAL_MS = 100L;

    /** How long {@link #start(List)} waits for the command's process to report its id. */
    private static final long COMMAND_REPORT_MS = 30_000L;

    /** Poll interval while waiting for the command's process to report its id. */
    private static final long COMMAND_POLL_MS = 10L;

    /** How long the wrapper is given to kill its own process group once the command's tree has ended. */
    private static final long PANE_EXIT_MS = 2_000L;

    /** Grace period after the session dies during which the tailing reader still drains buffered bytes. */
    private static final long DRAIN_GRACE_MS = 250L;

    /** The tmux executable this session runs: {@link #TMUX}, or a test's stand-in for it. */
    private final String tmux;

    /** Stable tmux session name; used as the {@code -t} target for every command. */
    private final String sessionName;

    /** Per-session temp directory holding the wrapper script, output log, and exit-code file. */
    private final Path tempDir;

    /** Pane output log populated by {@code tmux pipe-pane}. */
    private final Path outputLog;

    /** File the wrapper script writes {@code $?} to once the user command returns. */
    private final Path exitCodeFile;

    /** Generated bash wrapper that synchronizes with this JVM, runs the user command, and records its exit code. */
    private final Path wrapperScript;

    /** File the command's process writes its id to before it waits for the ready signal. */
    private final Path commandPidFile;

    /** Synchronization channel name passed to {@code tmux wait-for} so pipe-pane is wired before the command starts. */
    private final String readySignal;

    /** Optional working directory; applied via {@code tmux new-session -c}. */
    private File workingDirectory;

    /** Environment overrides; each entry becomes a {@code tmux new-session -e KEY=VALUE} argument. */
    private final Map<String, String> environment = new LinkedHashMap<>();

    /** True once {@link #start(List)} has completed. */
    private volatile boolean started;

    /** True once {@link #close()} has been called. */
    private volatile boolean closed;

    /**
     * True from when the session exists on the tmux server until
     * {@link #endSession(String)} has ended all of it. Unlike {@link #closed}, it
     * stays true after an ending that failed, so the next {@link #close()} repeats
     * the whole of it. Guarded by this session's lock.
     */
    private boolean unended;

    /** Cached pane pid (PID of the bash wrapper) once {@link #start(List)} returns. */
    private volatile long panePid = -1L;

    /**
     * The handle of the pane's process (the bash wrapper), taken when its pid is
     * read, or {@code null} before then. A handle carries the start time of its
     * process, so it is not alive once that pid has been reused by another.
     */
    private volatile ProcessHandle paneProcess;

    /**
     * The process tree rooted at the command, ended by {@link #close()};
     * {@code null} before {@link #start(List)}. It is not rooted at the pane's
     * process (the wrapper) because the tmux server resumes a pane's process,
     * with its whole process group, when it sees that process stop, which would
     * undo the suspension {@link OsProcessTree#end(String)} relies on.
     */
    private volatile OsProcessTree tree;

    /** Use {@link #create()} or {@link #create(String)}. */
    private TmuxSession(String sessionName, String tmux) throws IOException {
        this.tmux = tmux;
        this.sessionName = sessionName;
        this.tempDir = Files.createTempDirectory("tmux-session-");
        this.outputLog = tempDir.resolve("output.log");
        this.exitCodeFile = tempDir.resolve("exit-code");
        this.wrapperScript = tempDir.resolve("wrapper.sh");
        this.commandPidFile = tempDir.resolve("command-pid");
        Files.createFile(outputLog);
        this.readySignal = "tmux-ready-" + sessionName;

        // Best-effort cleanup of temp files when the JVM exits normally.
        tempDir.toFile().deleteOnExit();
        outputLog.toFile().deleteOnExit();
        exitCodeFile.toFile().deleteOnExit();
        wrapperScript.toFile().deleteOnExit();
        commandPidFile.toFile().deleteOnExit();
    }

    /**
     * Creates a session with an auto-generated name (prefix {@code ar-}).
     *
     * @return a fresh, unstarted session
     * @throws IOException if temp files cannot be created
     */
    public static TmuxSession create() throws IOException {
        return create("ar-" + UUID.randomUUID().toString().substring(0, 8));
    }

    /**
     * Creates a session with the given name. The name must be acceptable to tmux
     * as a session identifier (no whitespace, periods, or colons).
     *
     * @param sessionName the tmux session name
     * @return a fresh, unstarted session
     * @throws IOException if temp files cannot be created
     */
    public static TmuxSession create(String sessionName) throws IOException {
        return create(sessionName, TMUX);
    }

    /**
     * Creates a session, as {@link #create(String)} does, that runs {@code tmux}
     * as its tmux executable, so a test can make a tmux command fail.
     *
     * @param sessionName the tmux session name
     * @param tmux        the tmux executable
     * @return a fresh, unstarted session
     * @throws IOException if temp files cannot be created
     */
    static TmuxSession create(String sessionName, String tmux) throws IOException {
        Objects.requireNonNull(sessionName, "sessionName");
        if (sessionName.isEmpty() || sessionName.contains(" ")
                || sessionName.contains(".") || sessionName.contains(":")) {
            throw new IllegalArgumentException(
                    "tmux session name must not contain whitespace, '.' or ':': " + sessionName);
        }
        return new TmuxSession(sessionName, tmux);
    }

    /** Cached result of the one-shot {@code tmux -V} probe. {@code null} until first call. */
    private static volatile Boolean availableCache;

    /**
     * Returns true when {@code tmux} is on the {@code PATH} and responds to
     * {@code tmux -V}. The result is cached for the lifetime of the JVM, so
     * subsequent calls are free.
     *
     * <p>Callers that opt in to tmux-backed launches should check this and
     * gracefully fall back to direct subprocess launches when tmux is
     * unavailable (e.g. minimal CI containers or non-Linux hosts).</p>
     *
     * @return true when {@code tmux -V} exits 0
     */
    public static boolean isAvailable() {
        Boolean cached = availableCache;
        if (cached != null) return cached;
        boolean ok = probeTmux();
        availableCache = ok;
        return ok;
    }

    /** Runs {@code tmux -V} and returns true on exit 0. Any failure is treated as unavailable. */
    private static boolean probeTmux() {
        try {
            return runSilent(List.of(TMUX, "-V")) == 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** Returns the tmux session name. */
    public String getName() {
        return sessionName;
    }

    /**
     * Sets the working directory for the wrapped command. Must be called before {@link #start(List)}.
     *
     * @param dir working directory; may be {@code null} to inherit from tmux
     * @return this session for chaining
     */
    public TmuxSession workingDirectory(File dir) {
        ensureNotStarted();
        this.workingDirectory = dir;
        return this;
    }

    /**
     * Sets a single environment variable for the wrapped command. Must be called before {@link #start(List)}.
     *
     * @param key   variable name
     * @param value variable value
     * @return this session for chaining
     */
    public TmuxSession environment(String key, String value) {
        ensureNotStarted();
        environment.put(Objects.requireNonNull(key, "key"),
                        Objects.requireNonNull(value, "value"));
        return this;
    }

    /**
     * Merges the given environment map into this session's environment.
     * Must be called before {@link #start(List)}.
     *
     * @param env environment overrides; entries with null values are skipped
     * @return this session for chaining
     */
    public TmuxSession environment(Map<String, String> env) {
        ensureNotStarted();
        if (env != null) {
            for (Map.Entry<String, String> e : env.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    environment.put(e.getKey(), e.getValue());
                }
            }
        }
        return this;
    }

    /**
     * Starts the wrapped command inside a new detached tmux session.
     *
     * <p>The session is created with {@code pipe-pane} wired up before the
     * user command begins, so no output is lost. The process that will become
     * the command reports its id and then waits, so its tree is observed from
     * before the command begins. A session whose command cannot be identified is
     * killed and fails to start, because {@link #close()} could not end what it
     * runs.</p>
     *
     * @param command the command and its arguments
     * @throws IOException           if any tmux invocation fails
     * @throws IllegalStateException if {@link #start(List)} was already called
     */
    public synchronized void start(List<String> command) throws IOException {
        if (started) throw new IllegalStateException("session already started: " + sessionName);
        if (closed) throw new IllegalStateException("session already closed: " + sessionName);
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }

        writeWrapperScript(command);

        List<String> newSession = new ArrayList<>();
        newSession.add(tmux);
        newSession.add("new-session");
        newSession.add("-d");
        newSession.add("-P");
        newSession.add("-F");
        newSession.add("#{pane_pid}");
        newSession.add("-s");
        newSession.add(sessionName);
        for (Map.Entry<String, String> e : environment.entrySet()) {
            newSession.add("-e");
            newSession.add(e.getKey() + "=" + e.getValue());
        }
        if (workingDirectory != null) {
            newSession.add("-c");
            newSession.add(workingDirectory.getAbsolutePath());
        }
        newSession.add("bash");
        newSession.add(wrapperScript.toString());

        String pane = runOrFail(newSession).trim();

        // The session now exists on the tmux server. If any subsequent
        // step throws, kill it so we don't leak a detached session whose
        // wrapper script is blocked on the ready signal.
        unended = true;
        try {
            // Observed from before the ready signal, so every process the command starts is seen.
            panePid = processId(pane);
            paneProcess = ProcessHandle.of(panePid).orElseThrow(() ->
                    new IOException("The pane's process " + pane + " exited before its command was started"));
            tree = new OsProcessTree(awaitCommandProcess());

            runOrFail(List.of(tmux, "pipe-pane", "-t", target(),
                    "cat >> " + shellQuote(outputLog.toString())));

            runOrFail(List.of(tmux, "wait-for", "-S", readySignal));

            started = true;
        } catch (IOException | RuntimeException | Error e) {
            Try.runAfterFailure(e, () -> endSession("tmux session " + sessionName + " failed to start"));
            throw e;
        }
    }

    /**
     * Sends literal text to the session's pane without a trailing Enter.
     *
     * @param text text to inject
     * @throws IOException if the tmux command fails
     */
    public void sendText(String text) throws IOException {
        ensureStarted();
        Objects.requireNonNull(text, "text");
        runOrFail(List.of(tmux, "send-keys", "-t", target(), "-l", text));
    }

    /**
     * Sends literal text to the session's pane followed by the Enter key.
     *
     * @param text text to inject
     * @throws IOException if the tmux command fails
     */
    public void sendLine(String text) throws IOException {
        ensureStarted();
        Objects.requireNonNull(text, "text");
        runOrFail(List.of(tmux, "send-keys", "-t", target(), "-l", text));
        runOrFail(List.of(tmux, "send-keys", "-t", target(), "Enter"));
    }

    /**
     * Returns a reader that streams the pane's captured output line by line.
     * Reads block while the session is alive and there is no new data; the
     * reader reports EOF once the session has terminated and any buffered
     * bytes from {@code pipe-pane} have been drained.
     *
     * <p>Multiple readers can be created but they share the same underlying
     * log file; each starts from the beginning of captured output.</p>
     *
     * @return a tailing reader over the pane's output
     * @throws IOException if the output log cannot be opened
     */
    public BufferedReader captureOutput() throws IOException {
        ensureStarted();
        return new BufferedReader(new InputStreamReader(
                new TailingInputStream(outputLog, this::isAlive),
                StandardCharsets.UTF_8));
    }

    /**
     * Blocks until the wrapped command exits and returns its exit code. A
     * session that has been closed, by a watchdog on another thread for
     * example, has nothing left to wait for and returns at once.
     *
     * @param timeoutMillis maximum time to wait, or a negative value to wait indefinitely
     * @return the wrapped command's exit code, or {@code -1} if the session
     *         was killed before writing one, or if the wait timed out
     * @throws InterruptedException  if the calling thread is interrupted
     * @throws IllegalStateException if the session was never started
     */
    public int waitFor(long timeoutMillis) throws InterruptedException {
        if (!started) throw new IllegalStateException("session not started: " + sessionName);
        long deadline = (timeoutMillis < 0) ? Long.MAX_VALUE
                                            : System.currentTimeMillis() + timeoutMillis;
        while (isAlive()) {
            if (System.currentTimeMillis() >= deadline) return -1;
            Thread.sleep(POLL_INTERVAL_MS);
        }
        return readExitCode();
    }

    /** Returns true if the tmux session is still running. */
    public boolean isAlive() {
        if (!started || closed) return false;
        try {
            return runSilent(List.of(tmux, "has-session", "-t", target())) == 0;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Returns the PID of the bash wrapper that runs the user command,
     * or {@code -1} before the session has started.
     */
    public long getPid() {
        return panePid;
    }

    /**
     * Ends the command's whole process tree, returning only once none of it is
     * running, and kills the tmux session if it is still there. After a close that
     * failed, closing again repeats all of it, and fails again when that is still
     * not possible, so a failure on a watchdog's thread also reaches the owner.
     *
     * <p>{@code tmux kill-session} alone is not enough: it sends {@code SIGHUP}
     * to the pane's processes, but a process the command started in a session or
     * process group of its own does not receive it, and one that was re-parented
     * is no longer a descendant of the pane. The {@link OsProcessTree} rooted at
     * the command, observed since before it began, ends those, within the limit
     * that class states for what it can observe, and the pane's process group is
     * ended with them, so a process that stayed in it is ended even if it was
     * never observed. After
     * {@link #close()}, also one that failed, {@link #isAlive()} returns false and
     * {@link #captureOutput()} readers will drain remaining bytes and then report
     * EOF.</p>
     *
     * <p>The session is marked closed only once it has been ended (or ending it
     * failed), because {@link #waitFor(long)} on another thread returns as soon as
     * it sees the session closed and must not do so while the tree is still being
     * ended.</p>
     */
    @Override
    public synchronized void close() {
        try {
            if (unended) endSession("tmux session " + sessionName + " closed");
        } finally {
            closed = true;
        }
    }

    // ---- internals ----

    /**
     * Ends the command's process tree, when it has one, then the pane's process
     * group, and then kills the tmux session. The tree comes first because it is
     * read from the command's process: killing the session ends that process at
     * once, and whatever it had started since the tree was last observed would be
     * re-parented and never found. Each step is made even when one before it
     * failed, and the session remains {@link #unended} unless none of them did.
     *
     * @param reason why the session is being ended, for the log
     * @throws RuntimeException the first failure, with any later one suppressed
     */
    private void endSession(String reason) {
        Try.runAll(List.of(() -> {
            if (tree != null) tree.end(reason);
        }, this::endPaneGroup, this::killSession));
        unended = false;
    }

    /**
     * Ends the pane's process group, which the wrapper leads and to which the
     * command and whatever it started belong unless they left it, and waits for
     * it to empty. Once the command has ended the wrapper records its status and
     * kills that group itself, so it is given {@link #PANE_EXIT_MS} to do so.
     * Without this, the hangup {@code tmux kill-session} sends could end the
     * wrapper before it killed the group, leaving a process that ignores the
     * hangup, and was never observed by the command's tree, running after
     * {@link #close()}. A wrapper that was itself killed before its last act also
     * leaves the group behind, which is then killed from here.
     *
     * <p>A group that is still not seen to empty has been killed, so what can be
     * signalled in it runs no more of its program, and it is reported in a warning
     * and not as a failure, as {@link OsProcessTree#end(String)} treats the survivors
     * of a kill it delivered. There is no group when the pane's process was never
     * found, in which case {@link #start(List)} has failed.</p>
     */
    private void endPaneGroup() {
        if (paneProcess != null && !OsProcessTree.endGroup(paneProcess, PANE_EXIT_MS, TimeUnit.MILLISECONDS)) {
            warn("Process group " + panePid + " of tmux session " + sessionName + " was not seen to empty");
        }
    }

    /**
     * Kills the tmux session unless it has closed by itself, as it does once its
     * pane's process has exited.
     *
     * @throws IllegalStateException if the session is still there
     * @throws UncheckedIOException  if tmux cannot be run
     */
    private void killSession() {
        try {
            // has-session fails once there is no such session
            if (runSilent(List.of(tmux, "kill-session", "-t", target())) != 0
                    && runSilent(List.of(tmux, "has-session", "-t", target())) == 0) {
                throw new IllegalStateException("tmux session " + sessionName + " could not be killed");
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not kill tmux session " + sessionName, e);
        }
    }

    /**
     * Generates the bash wrapper that runs the command as its one child and
     * records its exit code. The child reports its process id, waits for the
     * ready signal (sent once pipe-pane is wired and the child is observed) and
     * then replaces itself with the command, which keeps that id.
     *
     * <p>The wrapper leads the pane's process group, to which the command and
     * whatever it starts belong unless they leave it. Its last act is to kill
     * that group, itself included, so a background process that ignores the
     * hangup and was re-parented before it was ever observed is ended too.</p>
     *
     * @param command the command and its arguments
     * @throws IOException if the script cannot be written
     */
    private void writeWrapperScript(List<String> command) throws IOException {
        String child = "echo $$ > " + shellQuote(commandPidFile.toString())
                + "; " + shellQuote(tmux) + " wait-for " + shellQuote(readySignal) + "; exec \"$@\"";
        StringBuilder sb = new StringBuilder();
        sb.append("#!/bin/bash\n");
        sb.append("bash -c ").append(shellQuote(child)).append(" tmux-session-command");
        for (String arg : command) sb.append(' ').append(shellQuote(arg));
        sb.append('\n');
        sb.append("status=$?\n");
        sb.append("echo \"$status\" > ").append(shellQuote(exitCodeFile.toString())).append('\n');
        sb.append("kill -KILL -- \"-$$\"\n");
        Files.writeString(wrapperScript, sb.toString());
        if (!wrapperScript.toFile().setExecutable(true, true)) {
            throw new IOException("Failed to mark wrapper script executable: " + wrapperScript);
        }
    }

    /** Reads the exit code written by the wrapper script, or {@code -1} if the file is missing or unparseable. */
    private int readExitCode() {
        try {
            if (!Files.exists(exitCodeFile)) return -1;
            String s = Files.readString(exitCodeFile, StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? -1 : Integer.parseInt(s);
        } catch (Exception e) {
            return -1;
        }
    }

    /** Throws {@link IllegalStateException} if the session has already been started. */
    private void ensureNotStarted() {
        if (started) throw new IllegalStateException("session already started: " + sessionName);
    }

    /** Throws {@link IllegalStateException} unless the session has been started and not yet closed. */
    private void ensureStarted() {
        if (!started) throw new IllegalStateException("session not started: " + sessionName);
        if (closed) throw new IllegalStateException("session closed: " + sessionName);
    }

    /**
     * Returns the tmux target spec for this session.
     *
     * <p>The bare session name is used (no {@code =} prefix) because tmux's
     * pane-targeted commands such as {@code pipe-pane} reject the exact-match
     * prefix form. Collisions are avoided by giving each session a UUID-derived
     * name in {@link #create()}.</p>
     */
    private String target() {
        return sessionName;
    }

    /**
     * Waits for the process that will become the command to report its id, and
     * returns that process, which goes on waiting for the ready signal.
     *
     * @return the command's process
     * @throws IOException if it does not report within {@link #COMMAND_REPORT_MS},
     *                     or is not running
     */
    private ProcessHandle awaitCommandProcess() throws IOException {
        long deadline = System.currentTimeMillis() + COMMAND_REPORT_MS;
        String reported = "";
        while (!reported.endsWith("\n")) { // The id is complete once its line is
            if (System.currentTimeMillis() >= deadline) {
                throw new IOException("The command of session " + sessionName + " did not report its process id");
            }
            try {
                Thread.sleep(COMMAND_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while starting session " + sessionName, e);
            }
            if (Files.exists(commandPidFile)) reported = Files.readString(commandPidFile, StandardCharsets.UTF_8);
        }
        long pid = processId(reported);
        return ProcessHandle.of(pid)
                .orElseThrow(() -> new IOException("The process " + pid + " exited before its command was started"));
    }

    /**
     * Parses the process id that tmux or the command's process reported.
     *
     * @param reported the reported text
     * @return the process id
     * @throws IOException if {@code reported} is not a process id
     */
    private static long processId(String reported) throws IOException {
        try {
            return Long.parseLong(reported.trim());
        } catch (NumberFormatException e) {
            throw new IOException("Not a process id: " + reported, e);
        }
    }

    /**
     * Runs a tmux client command, treating a non-zero exit code as an {@link IOException}.
     * Like {@link #runSilent(List)}, it is not cut short by an interrupt, so a
     * command that created the session is never taken for one that did not.
     *
     * @param args the command line
     * @return its merged stdout and stderr
     */
    private static String runOrFail(List<String> args) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.onExit().join().exitValue();
        if (rc != 0) {
            throw new IOException("Command failed (exit " + rc + "): " + args + " -- " + out.trim());
        }
        return out;
    }

    /**
     * Runs a tmux client command and returns its exit code, discarding its output.
     * The client only exchanges a message with the tmux server, so an interrupt does
     * not cut it short; the interrupt status is left as it is for the caller. Were
     * it cut short, a session that is running would look as though it had ended.
     */
    private static int runSilent(List<String> args) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        return pb.start().onExit().join().exitValue();
    }

    /** Wraps a string in single quotes, escaping any embedded single quotes the bash way. */
    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /**
     * An {@link InputStream} that reads from a growing file. When the
     * underlying file reaches EOF the stream blocks (polling) until either
     * new bytes are appended or the producer indicates it is no longer
     * running. After the producer dies the stream drains any final bytes
     * and then reports EOF.
     */
    private static final class TailingInputStream extends InputStream {

        /** Underlying file the producer keeps appending to. */
        private final RandomAccessFile raf;

        /** Reports whether the writer that fills {@link #raf} is still running. */
        private final BooleanSupplier producerAlive;

        /** Set true once {@link #close()} has been called; subsequent reads return EOF. */
        private volatile boolean closed;

        /** Opens the file for reading and starts at offset 0. */
        TailingInputStream(Path path, BooleanSupplier producerAlive) throws IOException {
            this.raf = new RandomAccessFile(path.toFile(), "r");
            this.producerAlive = producerAlive;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) return -1;
            if (len == 0) return 0;
            while (!closed) {
                int n = raf.read(b, off, len);
                if (n > 0) return n;
                if (!producerAlive.getAsBoolean()) {
                    return drainFinalBytes(b, off, len);
                }
                sleepQuietly(POLL_INTERVAL_MS);
            }
            return -1;
        }

        /** Reads any bytes that arrived just before the producer terminated, then reports EOF. */
        private int drainFinalBytes(byte[] b, int off, int len) throws IOException {
            long deadline = System.currentTimeMillis() + DRAIN_GRACE_MS;
            while (System.currentTimeMillis() < deadline) {
                int n = raf.read(b, off, len);
                if (n > 0) return n;
                sleepQuietly(25L);
            }
            int finalRead = raf.read(b, off, len);
            return finalRead > 0 ? finalRead : -1;
        }

        /** Sleeps for {@code ms} milliseconds, converting interrupts to {@link InterruptedIOException}. */
        private void sleepQuietly(long ms) throws InterruptedIOException {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }

        @Override
        public void close() throws IOException {
            closed = true;
            raf.close();
        }
    }
}
