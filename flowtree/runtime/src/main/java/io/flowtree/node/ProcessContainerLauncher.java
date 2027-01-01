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

import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.OsProcessTree;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
	 * How long a command run by {@link #execute(List, String)} may take. The first container
	 * of an image under a new user mapping can make the runtime copy the image's layers,
	 * which takes minutes for a large image.
	 */
	private static final long COMMAND_TIMEOUT_MINUTES = 15;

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

		ProcessBuilder builder = new ProcessBuilder(runCommand(request));
		builder.environment().putAll(request.env());
		builder.redirectErrorStream(true);
		Process process = builder.start();

		CompletableFuture<Void> delivered = feedInput(request, process.getOutputStream(),
				() -> kill(request.name()));
		return new ProcessContainerSession(request.name(), process, delivered);
	}

	@Override
	public void kill(String name) {
		try {
			execute(killCommand(name), "");
		} catch (IOException e) {
			warn("Could not stop worker " + name, e);
		}
	}

	/**
	 * Runs a host command that is not a job's worker to its end: one that stops a worker,
	 * or one that asks the runtime something. {@link #launch(ContainerRequest)} has no such
	 * end to wait for, since a job runs as long as it needs to.
	 *
	 * @param command  the command line, starting with the executable.
	 * @param input    what the command reads from standard input; short enough to fit in a
	 *                 pipe, since it is written before the output is read.
	 * @return  the command's combined output.
	 * @throws IOException  If the command cannot be started, exits with a failure, or does
	 *         not finish in {@link #COMMAND_TIMEOUT_MINUTES}; the message carries its output.
	 */
	String execute(List<String> command, String input) throws IOException {
		return execute(command, input, Duration.ofMinutes(COMMAND_TIMEOUT_MINUTES));
	}

	/**
	 * Runs a host command as {@link #execute(List, String)} does, allowing it the given
	 * time. A command that takes longer is ended with everything it started, and is
	 * reported as not having finished rather than by the exit status its kill gave it. One
	 * still running when its wait is interrupted, or its output cannot be read, is ended the
	 * same way. What a command that has exited by itself left running is kept, even when the
	 * wait or the read fails afterwards, since a command that starts a container machine
	 * leaves the machine behind on purpose, and a failure of this JVM to read what the
	 * command wrote is no reason to stop that machine.
	 *
	 * @param command  the command line, starting with the executable.
	 * @param input    what the command reads from standard input.
	 * @param timeout  how long the command may take.
	 * @return  the command's combined output.
	 * @throws IOException  If the command cannot be started, exits with a failure, or does
	 *         not finish in {@code timeout}; the message carries its output.
	 */
	String execute(List<String> command, String input, Duration timeout) throws IOException {
		String unfinished = command.get(0) + " did not finish in " + timeout.toSeconds() + " seconds";
		Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
		OsProcessTree tree = new OsProcessTree(process);
		// Set before the tree is ended, since the command's exit can be seen here before end returns
		AtomicBoolean timedOut = new AtomicBoolean();
		CompletableFuture<Void> deadline = CompletableFuture.runAsync(() -> {
			timedOut.set(true);
			tree.end(unfinished);
		}, CompletableFuture.delayedExecutor(timeout.toMillis(), TimeUnit.MILLISECONDS));

		try {
			IOException undelivered = null;
			try (OutputStream stdin = process.getOutputStream()) {
				stdin.write(input.getBytes(StandardCharsets.UTF_8));
			} catch (IOException e) {
				undelivered = e;
			}

			String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
			int exit = process.waitFor();
			if (timedOut.get()) {
				deadline.join(); // The command has exited, but what it started may not have yet
				throw new IOException(unfinished + ": " + output.trim());
			}
			if (exit != 0) {
				throw new IOException(command.get(0) + " exited with " + exit + ": "
						+ output.trim(), undelivered);
			}
			return output;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while waiting for " + command.get(0), e);
		} finally {
			deadline.cancel(false);
			if (process.isAlive()) tree.end("waiting for " + command.get(0) + " was abandoned");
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
