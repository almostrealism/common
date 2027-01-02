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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests how {@link ProcessContainerLauncher#execute(List, String, Duration)} accounts for
 * the end of the host command it runs.
 */
public class ProcessContainerLauncherTest extends TestSuiteBase {

	/** A launcher whose commands are never used; only its host command runner is tested. */
	private final ProcessContainerLauncher launcher = new ProcessContainerLauncher() {
		@Override
		List<String> runCommand(ContainerRequest request) {
			return List.of("true");
		}

		@Override
		List<String> killCommand(String name) {
			return List.of("true");
		}
	};

	/** A command that finishes in time returns its output, having read its input. */
	@Test(timeout = 30000)
	public void finishedCommandReturnsItsOutput() throws IOException {
		assertEquals("given", launcher.execute(List.of("cat"), "given", Duration.ofSeconds(20)));
	}

	/** A command that fails is reported by its exit status and output. */
	@Test(timeout = 30000)
	public void failedCommandIsReportedByItsStatus() {
		IOException e = assertThrows(IOException.class,
				() -> launcher.execute(List.of("sh", "-c", "echo refused; exit 3"), "", Duration.ofSeconds(20)));
		assertEquals("sh exited with 3: refused", e.getMessage());
	}

	/**
	 * A command that outlives its time is ended with the child it started, and is
	 * reported as unfinished, with the output it had written, rather than as having
	 * exited with the status its kill gave it. It is run several times because the exit
	 * can be observed before the kill has finished waiting for it.
	 */
	@Test(timeout = 60000)
	public void overdueCommandIsReportedAsUnfinished() {
		for (int i = 0; i < 5; i++) {
			IOException e = assertThrows(IOException.class, () -> launcher.execute(
					List.of("sh", "-c", "sleep 60 & echo $!; wait"), "", Duration.ofSeconds(1)));
			String expected = "sh did not finish in 1 seconds: ";
			assertTrue(e.getMessage(), e.getMessage().startsWith(expected));
			long child = Long.parseLong(e.getMessage().substring(expected.length()));
			assertFalse("the command's child is ended with it",
					ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false));
		}
	}

	/**
	 * Every process an overdue command started has exited by the time it is reported,
	 * including those that do not hold its output open. Many are started, because the
	 * command itself can exit before the last of them.
	 */
	@Test(timeout = 60000)
	public void overdueCommandLeavesNothingRunning() {
		for (int i = 0; i < 5; i++) {
			IOException e = assertThrows(IOException.class, () -> launcher.execute(
					List.of("sh", "-c", "i=0; while [ $i -lt 60 ]; do sleep 60 >/dev/null 2>&1 & "
							+ "echo $!; i=$((i + 1)); done; wait"), "", Duration.ofSeconds(1)));
			String output = e.getMessage().substring(e.getMessage().indexOf(": ") + 2);
			for (String pid : output.split("\\s+")) {
				assertFalse("process " + pid + " is ended with the command",
						ProcessHandle.of(Long.parseLong(pid)).map(ProcessHandle::isAlive).orElse(false));
			}
		}
	}

	/**
	 * What a command left running on purpose is kept whenever the command is reported as
	 * having succeeded, even when its time runs out as it exits. The time allowed is moved
	 * across the moment the command exits, so that the two coincide, and is ample in the
	 * last run; the command runs for longer than the tree takes to observe the process it
	 * leaves behind.
	 */
	@Test(timeout = 60000)
	public void successfulCommandKeepsWhatItLeftRunning() throws Exception {
		int succeeded = 0;
		for (int step = 0; step <= 20; step++) {
			int millis = step < 20 ? 300 + 5 * step : 20000;
			Path pidFile = Files.createTempFile("launcher-", ".pid");
			try {
				boolean success = true;
				try {
					launcher.execute(List.of("sh", "-c",
							"sleep 60 >/dev/null 2>&1 & echo $! > \"$0\"; sleep 0.3",
							pidFile.toString()), "", Duration.ofMillis(millis));
				} catch (IOException e) {
					success = false;
				}

				String pid = Files.readString(pidFile).trim();
				if (pid.isEmpty()) continue; // Ended before it left anything running
				ProcessHandle left = ProcessHandle.of(Long.parseLong(pid)).orElse(null);
				if (success) {
					succeeded++;
					Thread.sleep(50L);
					assertTrue("kept after success with " + millis + "ms allowed",
							left != null && left.isAlive());
				}
				if (left != null) left.destroyForcibly();
			} finally {
				Files.deleteIfExists(pidFile);
			}
		}
		assertTrue("the command succeeds when allowed enough time", succeeded > 0);
	}

	/**
	 * A command that exits by itself has finished even when a process it left running holds
	 * its output open past the time allowed: the command's own status and output are reported,
	 * and that process is kept.
	 */
	@Test(timeout = 60000)
	public void leftoverProcessHoldingOutputOpenIsKept() throws Exception {
		for (int status : new int[] {0, 3}) {
			List<String> command = List.of("sh", "-c", "sleep 60 & echo $!; sleep 0.5; exit " + status);
			String output;
			if (status == 0) {
				output = launcher.execute(command, "", Duration.ofSeconds(4));
			} else {
				IOException e = assertThrows(IOException.class,
						() -> launcher.execute(command, "", Duration.ofSeconds(4)));
				String expected = "sh exited with 3: ";
				assertTrue(e.getMessage(), e.getMessage().startsWith(expected));
				output = e.getMessage().substring(expected.length());
			}

			ProcessHandle left = ProcessHandle.of(Long.parseLong(output.trim())).orElse(null);
			assertTrue("kept after status " + status, left != null && left.isAlive());
			left.destroyForcibly();
		}
	}

	/**
	 * A worker is stopped even when the thread that stops it is already interrupted, or is
	 * interrupted while the command that stops the worker runs, and the interrupt is preserved.
	 */
	@Test(timeout = 30000)
	public void interruptedCallerStillStopsTheWorker() throws Exception {
		for (boolean already : new boolean[] {true, false}) {
			Path started = Files.createTempFile("launcher-", ".started");
			Path done = Files.createTempFile("launcher-", ".done");
			try {
				ProcessContainerLauncher stopping = new ProcessContainerLauncher() {
					@Override
					List<String> runCommand(ContainerRequest request) {
						return List.of("true");
					}

					@Override
					List<String> killCommand(String name) {
						return List.of("sh", "-c", "echo $1 > \"$0\"; sleep 0.5; echo stopped $1 > \"$2\"",
								started.toString(), name, done.toString());
					}
				};
				AtomicBoolean interrupted = new AtomicBoolean();
				Thread caller = new Thread(() -> {
					if (already) Thread.currentThread().interrupt();
					stopping.kill("worker");
					interrupted.set(Thread.currentThread().isInterrupted());
				});
				caller.start();
				while (Files.size(started) == 0) Thread.sleep(20L);
				if (!already) caller.interrupt();
				caller.join();

				assertEquals("stopped worker", Files.readString(done).trim());
				assertTrue("the interrupt is preserved", interrupted.get());
			} finally {
				Files.deleteIfExists(started);
				Files.deleteIfExists(done);
			}
		}
	}

	/**
	 * A command whose wait is interrupted is ended at once, while it still holds its output
	 * open, rather than left running with nothing left to end it, and the interrupt is preserved.
	 */
	@Test(timeout = 30000)
	public void interruptedCommandIsEnded() throws Exception {
		Path pidFile = Files.createTempFile("launcher-", ".pid");
		try {
			AtomicReference<IOException> failure = new AtomicReference<>();
			AtomicBoolean interrupted = new AtomicBoolean();
			Thread caller = new Thread(() -> {
				try {
					launcher.execute(List.of("sh", "-c", "echo $$ > \"$0\"; sleep 60",
							pidFile.toString()), "", Duration.ofSeconds(60));
				} catch (IOException e) {
					failure.set(e);
				}
				interrupted.set(Thread.currentThread().isInterrupted());
			});
			caller.start();
			while (Files.size(pidFile) == 0) Thread.sleep(20L);
			long pid = Long.parseLong(Files.readString(pidFile).trim());
			caller.interrupt();
			caller.join(20000L);

			assertFalse("the caller returns once interrupted", caller.isAlive());
			assertEquals("Interrupted while waiting for sh", failure.get().getMessage());
			assertTrue("the interrupt is preserved", interrupted.get());
			assertFalse("the command is ended",
					ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
		} finally {
			Files.deleteIfExists(pidFile);
		}
	}

	/**
	 * A command that runs out of time and cannot be killed, as one running as another
	 * user, is reported as unfinished by the exception callers handle, which names the
	 * failure to end it, and does not hold the caller until the command exits.
	 */
	@Test(timeout = 60000)
	public void unkillableOverdueCommandIsReported() throws Exception {
		try (UnkillableLauncher unkillable = new UnkillableLauncher()) {
			IOException e = assertThrows(IOException.class,
					() -> unkillable.execute(List.of("sleep", "300"), "", Duration.ofSeconds(1)));
			assertEquals("sleep did not finish in 1 seconds and could not be ended", e.getMessage());
			assertTrue(e.getCause().getMessage(), e.getCause().getMessage().contains("could not be killed"));
		}
	}

	/**
	 * An interrupt is still what the caller is told of when the command cannot be killed,
	 * with the failure to end the command attached to it.
	 */
	@Test(timeout = 60000)
	public void unkillableInterruptedCommandIsReported() throws Exception {
		try (UnkillableLauncher unkillable = new UnkillableLauncher()) {
			Thread.currentThread().interrupt();
			IOException e = assertThrows(IOException.class, () -> unkillable.execute(
					List.of("sh", "-c", "exec sleep 300"), "", Duration.ofSeconds(30)));
			assertTrue("the interrupt is preserved", Thread.interrupted());
			assertEquals("Interrupted while waiting for sh", e.getMessage());
			assertEquals(1, e.getSuppressed().length);
			assertTrue(e.getSuppressed()[0].getMessage(),
					e.getSuppressed()[0].getMessage().contains("could not be killed"));
		}
	}

	/** A launcher whose host command cannot be killed until the launcher is closed. */
	private static final class UnkillableLauncher extends ProcessContainerLauncher implements AutoCloseable {

		/** The command last started. */
		private Process started;

		@Override
		List<String> runCommand(ContainerRequest request) {
			return List.of("true");
		}

		@Override
		List<String> killCommand(String name) {
			return List.of("true");
		}

		@Override
		Process start(List<String> command, Map<String, String> environment,
				ProcessBuilder.Redirect output) throws IOException {
			Process process = super.start(command, environment, output);
			started = process;
			ProcessHandle handle = (ProcessHandle) Proxy.newProxyInstance(getClass().getClassLoader(),
					new Class<?>[] {ProcessHandle.class}, (proxy, method, args) -> {
						if (method.getName().equals("destroyForcibly")) return false;
						if (method.getName().equals("equals")) return proxy == args[0];
						if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
						return method.invoke(process.toHandle(), args);
					});
			return new Process() {
				@Override public OutputStream getOutputStream() { return process.getOutputStream(); }
				@Override public InputStream getInputStream() { return process.getInputStream(); }
				@Override public InputStream getErrorStream() { return process.getErrorStream(); }
				@Override public int waitFor() throws InterruptedException { return process.waitFor(); }
				@Override public int exitValue() { return process.exitValue(); }
				@Override public void destroy() { }
				@Override public ProcessHandle toHandle() { return handle; }
			};
		}

		@Override
		public void close() {
			Thread.interrupted(); // A failed assertion may have left the interrupt set
			started.destroyForcibly().onExit().join();
		}
	}
}
