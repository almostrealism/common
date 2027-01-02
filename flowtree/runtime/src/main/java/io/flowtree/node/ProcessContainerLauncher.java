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

package io.flowtree.node;

import io.almostrealism.error.Try;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.OsProcessTree;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * A {@link ContainerLauncher} that starts each worker by running one host command and
 * cancels it by running another. The subtype decides what those commands are — a
 * {@code docker run} for {@link DockerCliContainerLauncher}, a {@code sudo} into another
 * account for {@link AccountProcessLauncher} — and this class owns what is the same for
 * every one of them: starting the process with the request's environment, feeding the
 * encoded job to its standard input, and exposing its combined output and exit status as
 * a {@link ContainerSession}.
 *
 * <p>Environment values are never written into an argument list, where any account on
 * the host could read them from the process table: the request's environment is placed
 * in the started process's own environment, and a subtype's command names the variables
 * it passes on without their values.</p>
 *
 * @author  Michael Murray
 * @see WorkerProcessNode
 */
public abstract class ProcessContainerLauncher implements ContainerLauncher, ConsoleFeatures {

	/**
	 * How long a command that is not a job's worker may take. The first container of an
	 * image under a new user mapping can make the runtime copy the image's layers, which
	 * takes minutes for a large image.
	 */
	static final Duration COMMAND_TIMEOUT = Duration.ofMinutes(15);

	/**
	 * Returns the command line that starts the worker for a request. The worker must read
	 * the encoded job from standard input and write its output to standard output.
	 *
	 * @param request  the worker to start.
	 * @return  the full command line, starting with the executable.
	 */
	abstract List<String> runCommand(ContainerRequest request);

	/**
	 * Returns the command line that stops the worker with the given name. Running it for a
	 * worker that has already finished must be harmless.
	 *
	 * @param name  the worker to stop.
	 * @return  the full command line, starting with the executable.
	 */
	abstract List<String> killCommand(String name);

	/**
	 * Prepares the host for a request before its worker is started. The default does
	 * nothing.
	 *
	 * @param request  the worker about to be started.
	 * @throws IOException  if the host cannot be prepared.
	 */
	void prepare(ContainerRequest request) throws IOException {
	}

	@Override
	public ContainerSession launch(ContainerRequest request) throws IOException {
		prepare(request);

		Process process = start(runCommand(request), request.env(), ProcessBuilder.Redirect.PIPE);
		CompletableFuture<Void> delivered = feedInput(request, process.getOutputStream(),
				() -> kill(request.name()));
		return new ProcessContainerSession(request.name(), process, delivered);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The command that stops the worker runs on a thread of its own, which nothing
	 * interrupts, because a worker is often stopped by a thread that is itself being
	 * interrupted. This returns once the command has ended, with the caller's interrupt
	 * status preserved.</p>
	 */
	@Override
	public void kill(String name) {
		CompletableFuture.runAsync(() -> {
			try {
				execute(killCommand(name), "", COMMAND_TIMEOUT);
			} catch (IOException e) {
				warn("Could not stop worker " + name, e);
			}
		}).join();
	}

	/**
	 * Starts a host command: a job's worker, or one run by
	 * {@link #execute(List, String, Duration)}.
	 *
	 * @param command      the command line, starting with the executable.
	 * @param environment  the variables to add to the command's environment.
	 * @param output       where the command's output goes, with its error output merged into it.
	 * @return  the started process.
	 * @throws IOException  If the command cannot be started.
	 */
	Process start(List<String> command, Map<String, String> environment,
			ProcessBuilder.Redirect output) throws IOException {
		ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output);
		builder.environment().putAll(environment);
		return builder.start();
	}

	/**
	 * Runs a host command that is not a job's worker to its end: one that stops a worker,
	 * or one that asks the runtime something. {@link #launch(ContainerRequest)} has no such
	 * end to wait for, since a job runs as long as it needs to.
	 *
	 * <p>The command has finished when it exits. One that takes longer than {@code timeout}
	 * is ended with its whole {@link OsProcessTree}, and is reported as not having finished rather
	 * than by the exit status its kill gave it; one still running when the wait for it is
	 * interrupted is ended the same way. What a command that has exited by itself left
	 * running is kept, since a command that starts a container machine leaves the machine
	 * behind on purpose. For that reason the command is neither started with
	 * {@link OsProcessTree#startGrouped(ProcessBuilder)} nor awaited with
	 * {@link OsProcessTree#awaitEnd(long, TimeUnit)}, which both end what it left.</p>
	 *
	 * <p>The output goes to a temporary file rather than a pipe, so everything the command
	 * wrote is there when it exits even if something it left running holds the output open,
	 * and a command this JVM may not kill cannot hold the caller.</p>
	 *
	 * @param command  the command line, starting with the executable.
	 * @param input    what the command reads from standard input; short enough to fit in a
	 *                 pipe, since it is written before the command is waited for.
	 * @param timeout  how long the command may take.
	 * @return  the command's combined output.
	 * @throws IOException  If the command cannot be started, exits with a failure, or does
	 *         not finish in {@code timeout}; the message carries its output. A failure to
	 *         end the command is the cause of the exception that reports it as unfinished,
	 *         and is attached as suppressed to the one that reports an interrupt.
	 */
	String execute(List<String> command, String input, Duration timeout) throws IOException {
		String name = command.get(0);
		Path captured = Files.createTempFile("host-command-", ".log");

		try {
			Process process = start(command, Map.of(), ProcessBuilder.Redirect.to(captured.toFile()));
			OsProcessTree tree = new OsProcessTree(process);

			IOException undelivered = null;
			try (OutputStream stdin = process.getOutputStream()) {
				stdin.write(input.getBytes(StandardCharsets.UTF_8));
			} catch (IOException e) {
				undelivered = e;
			}

			boolean finished;
			try {
				finished = process.waitFor(timeout.toNanos(), TimeUnit.NANOSECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				IOException interrupted = new IOException("Interrupted while waiting for " + name, e);
				if (!process.isAlive()) throw interrupted;
				throw Try.runAfterFailure(interrupted, () -> tree.end("the wait for it was interrupted"));
			}

			String unfinished = name + " did not finish in " + timeout.toSeconds() + " seconds";
			RuntimeException unended = null;
			if (!finished) {
				try {
					tree.end(unfinished);
				} catch (RuntimeException e) {
					unfinished += " and could not be ended";
					unended = e;
				}
			}

			String output = new String(Files.readAllBytes(captured), StandardCharsets.UTF_8);
			if (!finished) {
				throw new IOException(output.isBlank() ? unfinished : unfinished + ": " + output.trim(), unended);
			}
			if (process.exitValue() != 0) {
				throw new IOException(name + " exited with " + process.exitValue() + ": "
						+ output.trim(), undelivered);
			}
			return output;
		} finally {
			Files.deleteIfExists(captured);
		}
	}

	/**
	 * Writes the encoded job to the worker's standard input on a thread of its own and
	 * then closes the stream, so {@link #launch(ContainerRequest)} returns at once and the
	 * caller's silence guard covers the input phase too. Writing synchronously would let a
	 * worker that never reads its input — or a payload larger than the pipe while the
	 * runtime is busy writing progress nobody is yet reading — block the launch before any
	 * guard is running.
	 *
	 * <p>A failure to deliver the whole payload means the worker cannot be running the job
	 * it was given, so the worker is stopped through {@code onFailure} and the returned
	 * future completes exceptionally; the session reports that from
	 * {@link ContainerSession#awaitExit()} rather than an exit status that could be
	 * zero.</p>
	 *
	 * @param request    the worker being started, whose encoded job is written.
	 * @param stdin      the worker process's standard input.
	 * @param onFailure  run when the payload could not be delivered, to stop the worker.
	 * @return  a future completed once the payload is written and the stream closed.
	 */
	CompletableFuture<Void> feedInput(ContainerRequest request, OutputStream stdin,
			Runnable onFailure) {
		CompletableFuture<Void> delivered = new CompletableFuture<>();
		byte[] payload = request.encodedJob().getBytes(StandardCharsets.UTF_8);

		Thread feeder = new Thread(() -> {
			try (OutputStream out = stdin) {
				out.write(payload);
			} catch (IOException e) {
				warn("Could not feed the encoded job to worker " + request.name(), e);
				onFailure.run();
				delivered.completeExceptionally(e);
				return;
			}
			delivered.complete(null);
		}, "Worker Input " + request.name());
		feeder.setDaemon(true);
		feeder.start();
		return delivered;
	}

	/**
	 * A {@link ContainerSession} backed by the {@link Process} that runs the worker.
	 */
	private static final class ProcessContainerSession implements ContainerSession {

		/** The worker name, for cancellation. */
		private final String name;

		/** The worker process. */
		private final Process process;

		/** The process's combined output, read line by line. */
		private final BufferedReader output;

		/** Completed once the encoded job has been written to the worker's input. */
		private final CompletableFuture<Void> delivered;

		/**
		 * @param name       the worker name, for cancellation.
		 * @param process    the running worker process.
		 * @param delivered  completed once the encoded job reached the worker's input.
		 */
		private ProcessContainerSession(String name, Process process,
				CompletableFuture<Void> delivered) {
			this.name = name;
			this.process = process;
			this.delivered = delivered;
			this.output = new BufferedReader(new InputStreamReader(
					process.getInputStream(), StandardCharsets.UTF_8));
		}

		@Override
		public BufferedReader output() {
			return output;
		}

		@Override
		public int awaitExit() throws InterruptedException, IOException {
			int exit = process.waitFor();
			try {
				delivered.get();
			} catch (ExecutionException e) {
				throw new IOException("The encoded job was not delivered to worker "
						+ name, e.getCause());
			}
			return exit;
		}

		@Override
		public String name() {
			return name;
		}
	}
}
