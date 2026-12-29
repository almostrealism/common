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

import io.flowtree.git.GitOperations;
import io.flowtree.jobs.agent.AgentRunRequest;
import org.almostrealism.io.ConsoleFeatures;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Runs a single configured {@link ProcessBuilder} that invokes the Claude
 * subprocess, captures its stdout, and applies an inactivity monitor that
 * destroys the process and its descendants when stdout falls silent for
 * longer than a configured timeout.
 *
 * <p>This is the bulk of one Claude attempt extracted out of
 * {@link CodingAgentJob} so that command construction (which has its own
 * complexity around prompt, MCP, environment, etc.) stays in the job class
 * while process management lives here.</p>
 */
public final class AgentProcessRunner {

    /** Static-only utility; not instantiable. */
    private AgentProcessRunner() {}

    /**
     * Result of one attempt: exit code, captured stdout (possibly partial), and
     * the reason a watchdog killed the process, if any.
     *
     * <p>{@code wallClockMs} is the elapsed real time this runner observed
     * between launching the process and collecting its exit, measured here
     * because it is the one place that sees the true lifetime of a process
     * that was killed by a signal before it could report its own duration. A
     * runner uses it as the authoritative duration when the subprocess never
     * emitted a self-reported one (see
     * {@code ClaudeCodeRunner.parseClaudeNdjson}). It is {@code 0} when the
     * process never started — the timer is armed only after a successful
     * launch — so a launch failure (an {@code exitCode} of {@code -1} with no
     * runtime and no output) stays distinguishable from a session that ran and
     * was then killed, which {@code AgentRunResult.endState()} relies on.</p>
     *
     * @param exitCode             process exit code; {@code -1} on I/O failure
     * @param output               captured stdout (possibly partial after a kill)
     * @param killedForInactivity  {@code true} when the inactivity watchdog fired
     * @param killedForLooping      {@code true} when the loop detector fired on repeated actions
     * @param wallClockMs          elapsed real time from launch to exit, in
     *                             milliseconds; {@code 0} when the process never started
     */
    public record Result(int exitCode, String output,
                         boolean killedForInactivity, boolean killedForLooping,
                         long wallClockMs) {}

    /**
     * Starts the configured {@link ProcessBuilder} and reads its merged stdout
     * to completion, applying an inactivity monitor that destroys the
     * process tree when no output appears within {@code inactivityTimeoutMillis}.
     *
     * <p>Equivalent to calling {@link #runAttempt(ProcessBuilder, boolean, long, String, ConsoleFeatures)}
     * with {@code useTmux=false}.</p>
     *
     * @param pb                       fully configured process builder (command, env, dirs)
     * @param inactivityTimeoutMillis  stdout silence duration that triggers a kill
     * @param taskId                   task identifier used in the monitor thread name
     * @param logger                   target for {@code log}/{@code warn} messages
     * @return the captured result; {@link Result#exitCode} is {@code -1} on I/O failure
     */
    public static Result runAttempt(ProcessBuilder pb,
                             long inactivityTimeoutMillis,
                             String taskId,
                             ConsoleFeatures logger) {
        return runAttempt(pb, false, inactivityTimeoutMillis, taskId, logger);
    }

    /**
     * Starts the configured {@link ProcessBuilder} and reads its merged stdout
     * to completion, applying an inactivity monitor that kills the subprocess
     * (and its descendants) when no output appears within
     * {@code inactivityTimeoutMillis}.
     *
     * <p>When {@code useTmux} is {@code true}, the subprocess is launched
     * inside a {@link TmuxSession} so the child receives a real controlling
     * tty. The {@link ProcessBuilder} is treated as a parameter carrier in
     * that case: its command, working directory, and environment are pulled
     * off it and handed to the tmux session, but {@link ProcessBuilder#start()}
     * is never called. The stdin and stdout/stderr redirections configured
     * on the builder are ignored because tmux's pane provides its own.</p>
     *
     * @param pb                       fully configured process builder (command, env, dirs)
     * @param useTmux                  if true, launch via {@link TmuxSession} for a real tty
     * @param inactivityTimeoutMillis  stdout silence duration that triggers a kill
     * @param taskId                   task identifier used in the monitor thread name
     * @param logger                   target for {@code log}/{@code warn} messages
     * @return the captured result; {@link Result#exitCode} is {@code -1} on I/O failure
     */
    public static Result runAttempt(ProcessBuilder pb,
                             boolean useTmux,
                             long inactivityTimeoutMillis,
                             String taskId,
                             ConsoleFeatures logger) {
        return runAttempt(pb, useTmux, inactivityTimeoutMillis, taskId, null, logger);
    }

    /**
     * Starts the configured subprocess as {@link #runAttempt(ProcessBuilder, boolean, long, String, ConsoleFeatures)}
     * does, additionally applying a loop detector that kills the process tree
     * when the agent repeats the same action many times within a short window.
     *
     * <p>The {@code loopSignatureExtractor} maps a single line of subprocess
     * output to a normalized <em>action signature</em> (or {@code null} when the
     * line is not an action), letting each runner supply its own knowledge of
     * its output format. Pass {@code null} to disable loop detection entirely.</p>
     *
     * @param pb                       fully configured process builder (command, env, dirs)
     * @param useTmux                  if true, launch via {@link TmuxSession} for a real tty
     * @param inactivityTimeoutMillis  stdout silence duration that triggers a kill
     * @param taskId                   task identifier used in the monitor thread name
     * @param loopSignatureExtractor   maps an output line to an action signature, or null to disable
     * @param logger                   target for {@code log}/{@code warn} messages
     * @return the captured result; {@link Result#exitCode} is {@code -1} on I/O failure
     */
    public static Result runAttempt(ProcessBuilder pb,
                             boolean useTmux,
                             long inactivityTimeoutMillis,
                             String taskId,
                             Function<String, String> loopSignatureExtractor,
                             ConsoleFeatures logger) {
        return runAttempt(pb, useTmux, inactivityTimeoutMillis, taskId,
                loopSignatureExtractor, null, logger);
    }

    /**
     * Starts the configured subprocess as
     * {@link #runAttempt(ProcessBuilder, boolean, long, String, Function, ConsoleFeatures)}
     * does, additionally feeding every output line to an
     * {@link AgentActivityTracker} so the inactivity monitor can tell a wait
     * on an MCP-served tool from a hang.
     *
     * @param pb                       fully configured process builder (command, env, dirs)
     * @param useTmux                  if true, launch via {@link TmuxSession} for a real tty
     * @param inactivityTimeoutMillis  stdout silence duration that triggers a kill
     * @param taskId                   task identifier used in the monitor thread name
     * @param loopSignatureExtractor   maps an output line to an action signature, or null to disable
     * @param activityTracker          receives every output line, or null when the runner's
     *                                 output carries no tool-call boundaries
     * @param logger                   target for {@code log}/{@code warn} messages
     * @return the captured result; {@link Result#exitCode} is {@code -1} on I/O failure
     */
    public static Result runAttempt(ProcessBuilder pb,
                             boolean useTmux,
                             long inactivityTimeoutMillis,
                             String taskId,
                             Function<String, String> loopSignatureExtractor,
                             AgentActivityTracker activityTracker,
                             ConsoleFeatures logger) {
        return runAttempt(pb, useTmux, inactivityTimeoutMillis, taskId,
                loopSignatureExtractor, activityTracker, null, logger);
    }

    /**
     * Starts the configured subprocess as
     * {@link #runAttempt(ProcessBuilder, boolean, long, String, Function, AgentActivityTracker, ConsoleFeatures)}
     * does, additionally handing the process's stdin to {@code stdinConsumer}
     * once it has started, so a streaming-input runner can feed the session
     * further user turns while it runs.
     *
     * <p>The process must have been configured with a {@link ProcessBuilder.Redirect#PIPE}
     * stdin (see {@link #applyRequestToProcessBuilder(ProcessBuilder, AgentRunRequest, boolean)});
     * {@code stdinConsumer} receives {@link Process#getOutputStream()} and owns
     * writing to it and closing it (closing is what sends EOF and lets the
     * session end). It is invoked on the calling thread immediately after
     * launch and before the stdout read loop, so a consumer that does more than
     * hand the stream to its own writer thread must not block. A {@code null}
     * consumer leaves stdin untouched, which is correct for the {@code /dev/null}
     * case.</p>
     *
     * <p>Streaming input is unavailable under tmux, whose pane supplies its own
     * stdin and ignores the builder's redirections; when {@code useTmux} is
     * {@code true} a non-null {@code stdinConsumer} is declined with a warning
     * and the session runs without streaming delivery.</p>
     *
     * @param pb                       fully configured process builder (command, env, dirs)
     * @param useTmux                  if true, launch via {@link TmuxSession} for a real tty
     * @param inactivityTimeoutMillis  stdout silence duration that triggers a kill
     * @param taskId                   task identifier used in the monitor thread name
     * @param loopSignatureExtractor   maps an output line to an action signature, or null to disable
     * @param activityTracker          receives every output line, or null when none are tracked
     * @param stdinConsumer            receives the process's stdin once started, or null for none
     * @param logger                   target for {@code log}/{@code warn} messages
     * @return the captured result; {@link Result#exitCode} is {@code -1} on I/O failure
     */
    public static Result runAttempt(ProcessBuilder pb,
                             boolean useTmux,
                             long inactivityTimeoutMillis,
                             String taskId,
                             Function<String, String> loopSignatureExtractor,
                             AgentActivityTracker activityTracker,
                             Consumer<OutputStream> stdinConsumer,
                             ConsoleFeatures logger) {
        if (useTmux) {
            if (stdinConsumer != null) {
                logger.warn("Streaming stdin delivery was requested but is unavailable under"
                        + " tmux; the session runs without mid-session delivery.");
            }
            return runInTmux(pb, inactivityTimeoutMillis, taskId,
                    loopSignatureExtractor, activityTracker, logger);
        }
        return runInProcess(pb, inactivityTimeoutMillis, taskId,
                loopSignatureExtractor, activityTracker, stdinConsumer, logger);
    }

    /**
     * Runs the command directly as a child {@link Process}.
     *
     * <p>Returns, or throws, only once the session's whole process tree has
     * ended (see {@link ProcessTree}): a read loop that fails, a wait that
     * is interrupted, or an unexpected exception ends the tree first, and so
     * does a launched process that exits leaving a background descendant
     * running. The caller treats this method's return as the end of the phase,
     * so it must never return while the agent can still change the working
     * tree.</p>
     */
    private static Result runInProcess(ProcessBuilder pb,
                                       long inactivityTimeoutMillis,
                                       String taskId,
                                       Function<String, String> loopSignatureExtractor,
                                       AgentActivityTracker activityTracker,
                                       Consumer<OutputStream> stdinConsumer,
                                       ConsoleFeatures logger) {
        StringBuilder out = new StringBuilder();
        AtomicBoolean killed = new AtomicBoolean(false);
        AtomicBoolean loopKilled = new AtomicBoolean(false);
        int exitCode = -1;
        Thread monitor = null;
        long startNanos = 0L;
        boolean started = false;
        ProcessTree tree = null;
        String ending = "the session's output ended and it exited";
        try {
            Process process = pb.start();
            startNanos = System.nanoTime();
            started = true;
            ProcessTree session = new ProcessTree(process);
            tree = session;
            long pid = process.pid();
            logger.log("Process started (PID: " + pid + ")");

            Runnable killAction = () -> session.end("the runner stopped the session");

            if (stdinConsumer != null) {
                try {
                    stdinConsumer.accept(process.getOutputStream());
                } catch (RuntimeException e) {
                    killAction.run();
                    logger.warn("Streaming stdin setup failed; destroyed child process (PID "
                            + pid + "): " + e.getMessage());
                    return new Result(-1, out.toString(), killed.get(), loopKilled.get(),
                            (System.nanoTime() - startNanos) / 1_000_000L);
                }
            }

            AtomicLong lastOutputAt = new AtomicLong(System.currentTimeMillis());
            monitor = new AgentInactivityMonitor(
                    process::isAlive, killAction, lastOutputAt, inactivityTimeoutMillis, activityTracker,
                    idleMillis -> {
                        killed.set(true);
                        logger.warn("No Claude output for " + (idleMillis / 1000)
                                + "s -- killing process tree (PID " + pid + ")");
                    },
                    "claude-inactivity-monitor-" + taskId).start();

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                pumpOutput(reader, out, lastOutputAt, loopSignatureExtractor,
                        activityTracker, tree, killAction, loopKilled, logger);
            }

            logger.log("Process output stream closed, waiting for exit...");
            exitCode = process.waitFor();
            logger.log("Completed with exit code: " + exitCode);
        } catch (IOException | InterruptedException | RuntimeException | Error e) {
            ending = "the runner's read loop ended with " + e;
            accountFor(e, killed.get() || loopKilled.get(), logger);
        } finally {
            if (monitor != null) {
                monitor.interrupt();
            }
            // Whatever ended the read, the session is over only once its whole tree is.
            if (tree != null) tree.end(ending);
        }
        long wallClockMs = started ? (System.nanoTime() - startNanos) / 1_000_000L : 0L;
        return new Result(exitCode, out.toString(), killed.get(), loopKilled.get(), wallClockMs);
    }

    /**
     * Runs the command inside a {@link TmuxSession} so the child has a real tty.
     *
     * <p>Like {@link #runInProcess}, returns only once the session's whole
     * process tree has ended: the tree is rooted at the pane's process and
     * ended, after the tmux session is closed, by {@link ProcessTree#end(String)}.
     * When the pane's process id could not be determined there is no tree to
     * observe, and a warning says so.</p>
     */
    private static Result runInTmux(ProcessBuilder pb,
                                    long inactivityTimeoutMillis,
                                    String taskId,
                                    Function<String, String> loopSignatureExtractor,
                                    AgentActivityTracker activityTracker,
                                    ConsoleFeatures logger) {
        StringBuilder out = new StringBuilder();
        AtomicBoolean killed = new AtomicBoolean(false);
        AtomicBoolean loopKilled = new AtomicBoolean(false);
        int exitCode = -1;
        Thread monitor = null;
        String sessionName = "agent-" + sanitizeSessionName(taskId);
        long startNanos = 0L;
        boolean started = false;
        ProcessTree tree = null;
        String ending = "the session's output ended and it exited";
        try (TmuxSession session = TmuxSession.create(sessionName)) {
            Map<String, String> env = pb.environment();
            // Defensive defaults: the child sees a real tty under tmux. Many CLIs
            // respond by emitting ANSI escapes, spinners, and color codes that
            // would corrupt structured output. Set these only when the caller
            // hasn't already specified a value.
            env.putIfAbsent("TERM", "dumb");
            env.putIfAbsent("NO_COLOR", "1");
            session.workingDirectory(pb.directory()).environment(env);
            session.start(pb.command());
            startNanos = System.nanoTime();
            started = true;
            long pid = session.getPid();
            logger.log("Process started (PID: " + pid + ") in tmux session " + session.getName());
            tree = ProcessHandle.of(pid).map(ProcessTree::new).orElse(null);
            if (tree == null) {
                logger.warn("The pane process of tmux session " + session.getName()
                        + " is unknown; processes it leaves running are not ended with it");
            }

            Runnable killAction = session::close;

            AtomicLong lastOutputAt = new AtomicLong(System.currentTimeMillis());
            monitor = new AgentInactivityMonitor(
                    session::isAlive,
                    killAction,
                    lastOutputAt,
                    inactivityTimeoutMillis,
                    activityTracker,
                    idleMillis -> {
                        killed.set(true);
                        logger.warn("No Claude output for " + (idleMillis / 1000)
                                + "s -- killing tmux session " + session.getName()
                                + " (PID " + pid + ")");
                    },
                    "claude-inactivity-monitor-" + taskId).start();

            try (BufferedReader reader = session.captureOutput()) {
                pumpOutput(reader, out, lastOutputAt, loopSignatureExtractor,
                        activityTracker, tree, killAction, loopKilled, logger);
            }

            logger.log("Process output stream closed, waiting for exit...");
            exitCode = session.waitFor(-1);
            logger.log("Completed with exit code: " + exitCode);
        } catch (IOException | InterruptedException | RuntimeException | Error e) {
            ending = "the runner's read loop ended with " + e;
            accountFor(e, killed.get() || loopKilled.get(), logger);
        } finally {
            if (monitor != null) {
                monitor.interrupt();
            }
            // The tmux session is closed by now; anything its pane left running ends here.
            if (tree != null) tree.end(ending);
        }
        long wallClockMs = started ? (System.nanoTime() - startNanos) / 1_000_000L : 0L;
        return new Result(exitCode, out.toString(), killed.get(), loopKilled.get(), wallClockMs);
    }

    /**
     * Reads the merged output stream to completion, updating the inactivity
     * clock on every line, appending to {@code out}, mirroring each line to the
     * logger, and (when {@code loopSignatureExtractor} is non-null) feeding
     * action signatures to an {@link AgentProgressMonitor}. When the monitor
     * reports a loop, {@code killAction} is run, {@code loopKilled} is set, and
     * the method returns so the caller can collect the now-terminated process.
     *
     * @param reader                  the subprocess output reader
     * @param out                     accumulates the captured output
     * @param lastOutputAt            inactivity clock updated on every line
     * @param loopSignatureExtractor  maps a line to an action signature, or null to disable detection
     * @param activityTracker         receives every line, or null when no tool boundaries are tracked
     * @param tree                    observed after every line, so a background process the session
     *                                starts is remembered (see {@link ProcessTree#observe()});
     *                                null when the session's tree is not tracked
     * @param killAction              terminates the subprocess tree when a loop is detected
     * @param loopKilled              set to {@code true} when a loop kill is triggered
     * @param logger                  target for {@code log}/{@code warn} messages
     * @throws IOException if reading the stream fails
     */
    private static void pumpOutput(BufferedReader reader,
                                   StringBuilder out,
                                   AtomicLong lastOutputAt,
                                   Function<String, String> loopSignatureExtractor,
                                   AgentActivityTracker activityTracker,
                                   ProcessTree tree,
                                   Runnable killAction,
                                   AtomicBoolean loopKilled,
                                   ConsoleFeatures logger) throws IOException {
        AgentProgressMonitor progress =
                loopSignatureExtractor != null ? new AgentProgressMonitor() : null;
        String line;
        while ((line = reader.readLine()) != null) {
            lastOutputAt.set(System.currentTimeMillis());
            out.append(line).append("\n");
            logger.log(line);
            if (activityTracker != null) activityTracker.observe(line);
            if (tree != null) tree.observe();
            if (progress != null) {
                String signature;
                try {
                    signature = loopSignatureExtractor.apply(line);
                } catch (Exception e) {
                    signature = null;
                }
                if (progress.observe(signature)) {
                    loopKilled.set(true);
                    logger.warn("repeatedActionSignature=" + progress.getOffendingSignature()
                            + " -- killing process tree after repeated non-progressing agent actions");
                    killAction.run();
                    return;
                }
            }
        }
    }

    /**
     * Tmux session names cannot contain whitespace, periods, or colons.
     * Task ids may contain such characters; replace them with hyphens.
     * A null or empty task id falls back to a short random suffix so the
     * resulting session name is always unique and valid.
     */
    private static String sanitizeSessionName(String taskId) {
        if (taskId == null || taskId.isEmpty()) {
            return UUID.randomUUID().toString().substring(0, 8);
        }
        String sanitized = taskId.replaceAll("[\\s.:]+", "-");
        if (sanitized.isEmpty()) {
            return UUID.randomUUID().toString().substring(0, 8);
        }
        return sanitized;
    }

    /**
     * Applies the runner-agnostic portions of {@code request} to {@code pb}:
     * working directory, supplied environment overrides, the
     * {@code AR_AGENT_ACTIVITY} env var, the job marker
     * ({@link AgentRunRequest#ENV_FLOWTREE_JOB}), the augmented {@code PATH}, merged
     * stderr-into-stdout, and {@code /dev/null} stdin.
     *
     * <p>This boilerplate is identical for every subprocess-backed runner;
     * factoring it here prevents drift between {@code ClaudeCodeRunner} and
     * {@code OpencodeRunner} without inventing a CLI-agent base class.</p>
     *
     * <p>Stdin is wired to {@code /dev/null}: the agent reads EOF immediately,
     * which is correct for a session that receives one prompt and never reads
     * further input. A runner that keeps stdin open as a streaming-input
     * channel calls {@link #applyRequestToProcessBuilder(ProcessBuilder,
     * AgentRunRequest, boolean)} with {@code streamingStdin=true} instead.</p>
     *
     * @param pb      the configured process builder (already has its command)
     * @param request the run request
     */
    public static void applyRequestToProcessBuilder(ProcessBuilder pb, AgentRunRequest request) {
        applyRequestToProcessBuilder(pb, request, false);
    }

    /**
     * Applies the runner-agnostic portions of {@code request} to {@code pb} as
     * {@link #applyRequestToProcessBuilder(ProcessBuilder, AgentRunRequest)}
     * does, but choosing how stdin is wired.
     *
     * <p>When {@code streamingStdin} is {@code false}, stdin is redirected from
     * {@code /dev/null}, exactly as the two-argument form. When it is
     * {@code true}, stdin is left as a {@link ProcessBuilder.Redirect#PIPE} so
     * the launched process's {@link Process#getOutputStream()} is a writable
     * channel the runner feeds stream-json user turns onto; closing that end is
     * what delivers EOF and lets the session finish. The flag is passed by a
     * runner whose {@link io.flowtree.jobs.agent.AgentCapabilities#supportsStreamingInput()}
     * is {@code true} and whose request asks for mid-session delivery, so a
     * runner that cannot stream never opens the pipe.</p>
     *
     * @param pb             the configured process builder (already has its command)
     * @param request        the run request
     * @param streamingStdin {@code true} to leave stdin as a writable pipe,
     *                       {@code false} to redirect it from {@code /dev/null}
     */
    public static void applyRequestToProcessBuilder(ProcessBuilder pb, AgentRunRequest request,
                                                    boolean streamingStdin) {
        Path workDir = request.getWorkingDirectory();
        if (workDir != null) {
            pb.directory(workDir.toFile());
        }

        Map<String, String> env = request.getEnvironment();
        if (env != null && !env.isEmpty()) {
            for (Map.Entry<String, String> entry : env.entrySet()) {
                if (entry.getValue() == null) {
                    pb.environment().remove(entry.getKey());
                } else {
                    pb.environment().put(entry.getKey(), entry.getValue());
                }
            }
        }

        String activity = request.getActivityTag();
        if (activity != null && !activity.isEmpty()) {
            pb.environment().put("AR_AGENT_ACTIVITY", activity);
        } else {
            pb.environment().remove("AR_AGENT_ACTIVITY");
        }
        pb.environment().put(AgentRunRequest.ENV_FLOWTREE_JOB, "1");
        GitOperations.augmentPath(pb);

        pb.redirectErrorStream(true);
        if (streamingStdin) {
            pb.redirectInput(ProcessBuilder.Redirect.PIPE);
        } else {
            pb.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
        }
    }

    /**
     * Accounts for what ended a session's read loop. An unchecked exception or
     * an error is rethrown unchanged, for the caller's {@code finally} to end
     * the session's tree on the way out. An interrupt is preserved so upstream
     * callers can react. An I/O failure or interrupt is logged either as a
     * benign post-kill notice or as a real error, per {@code killed}.
     *
     * @param e      what ended the read loop
     * @param killed whether the session had been killed by a watchdog
     * @param logger target for the notice or error
     */
    private static void accountFor(Throwable e, boolean killed, ConsoleFeatures logger) {
        if (e instanceof RuntimeException) throw (RuntimeException) e;
        if (e instanceof Error) throw (Error) e;
        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        if (killed) {
            logger.log("Read loop ended after process termination: " + e.getMessage());
        } else {
            logger.warn("Error: " + e.getMessage(), e);
        }
    }
}
