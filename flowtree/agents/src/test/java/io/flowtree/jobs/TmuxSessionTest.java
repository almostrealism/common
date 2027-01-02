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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link TmuxSession}. Skipped when {@code tmux} is not on the PATH
 * so the suite still passes in minimal environments.
 */
public class TmuxSessionTest extends TestSuiteBase {

	/** Skips tests when tmux is not available on PATH. */
	@Before
	public void requireTmux() {
		Assume.assumeTrue("tmux not on PATH", tmuxAvailable());
	}

	/** startAndWaitFor returns the wrapped process exit code. */
	@Test(timeout = 30000)
	public void startAndWaitForCapturesExitCode() throws Exception {
		try (TmuxSession session = TmuxSession.create()) {
			session.start(Arrays.asList("bash", "-c", "exit 42"));
			int code = session.waitFor(10_000);
			assertEquals(42, code);
		}
	}

	/** captureOutput streams stdout lines from the wrapped process. */
	@Test(timeout = 30000)
	public void captureOutputStreamsStdoutLines() throws Exception {
		try (TmuxSession session = TmuxSession.create()) {
			session.start(Arrays.asList("bash", "-c",
					"echo hello-line-one; echo hello-line-two"));
			StringBuilder collected = new StringBuilder();
			try (BufferedReader reader = session.captureOutput()) {
				String line;
				while ((line = reader.readLine()) != null) {
					collected.append(line).append("\n");
				}
			}
			int code = session.waitFor(10_000);
			assertEquals(0, code);
			String out = collected.toString();
			assertTrue("expected first line in: " + out,
					out.contains("hello-line-one"));
			assertTrue("expected second line in: " + out,
					out.contains("hello-line-two"));
		}
	}

	/** sendLine delivers text to the wrapped process stdin. */
	@Test(timeout = 30000)
	public void sendLineDeliversTextToWrappedProcess() throws Exception {
		try (TmuxSession session = TmuxSession.create()) {
			session.start(Arrays.asList("bash", "-c",
					"read line; echo GOT-LINE:\"$line\""));
			// Give bash a moment to reach `read`.
			Thread.sleep(400);
			session.sendLine("hello-stdin");
			int code = session.waitFor(10_000);
			assertEquals(0, code);
			try (BufferedReader reader = session.captureOutput()) {
				StringBuilder all = new StringBuilder();
				String line;
				while ((line = reader.readLine()) != null) {
					all.append(line).append("\n");
				}
				assertTrue("expected echoed input in: " + all,
						all.toString().contains("GOT-LINE:hello-stdin"));
			}
		}
	}

	/** close kills a running tmux session. */
	@Test(timeout = 30000)
	public void closeKillsRunningSession() throws Exception {
		TmuxSession session = TmuxSession.create();
		try {
			session.start(Arrays.asList("bash", "-c", "sleep 30"));
			assertTrue("session should be alive", session.isAlive());
			session.close();
			Thread.sleep(300);
			assertFalse("session should be dead after close", session.isAlive());
		} finally {
			session.close();
		}
	}

	/**
	 * waitFor on a session another thread has closed returns at once with the
	 * killed command's status, or -1 when the wrapper had no time to record it,
	 * instead of throwing or waiting for a command that no longer runs.
	 */
	@Test(timeout = 30000)
	public void waitForReturnsOnceTheSessionIsClosed() throws Exception {
		try (TmuxSession session = TmuxSession.create()) {
			session.start(Arrays.asList("bash", "-c", "sleep 30"));
			ProcessHandle command = ProcessHandle.of(session.getPid())
					.flatMap(pane -> pane.children().findFirst())
					.orElseThrow(() -> new AssertionError("the command runs under the pane's process"));
			session.close();
			assertFalse("the command must not outlive the session", command.isAlive());

			long before = System.nanoTime();
			int exit = session.waitFor(-1);
			long waitedMillis = (System.nanoTime() - before) / 1_000_000L;
			assertTrue("waitFor returned " + exit + ", expected 137 or -1", exit == 137 || exit == -1);
			assertTrue("waitFor took " + waitedMillis + "ms on a closed session", waitedMillis < 1000L);
		}
	}

	/**
	 * close ends a process the command left in the pane's process group, even
	 * one that ignores the hangup tmux sends and was re-parented as soon as it
	 * started, so the command's tree may never have observed it.
	 */
	@Test(timeout = 60000)
	public void closeEndsAHangupIgnoringProcessLeftInThePaneGroup() throws Exception {
		Path pidFile = Files.createTempFile("tmux-pane-group-", ".pid");
		try {
			ProcessHandle escaped;
			try (TmuxSession session = TmuxSession.create()) {
				session.start(Arrays.asList("bash", "-c",
						"sh -c 'trap \"\" HUP; sleep 300 & echo $! > \"$1\"' escape "
								+ pidFile + "; sleep 300"));
				escaped = ProcessHandle.of(awaitPid(pidFile))
						.orElseThrow(() -> new AssertionError("the escaped process is not running"));
				assertTrue("the escaped process should run before close", escaped.isAlive());
				session.close();
				assertFalse("close must not return while the group is running", escaped.isAlive());
			}
			assertFalse("a process left in the pane's group must not outlive close", escaped.isAlive());
		} finally {
			Files.deleteIfExists(pidFile);
		}
	}

	/**
	 * A close whose tmux commands fail reports it, and the next close makes the
	 * whole ending again, kill-session included, instead of taking the session
	 * to be gone. A close after that has nothing left to do.
	 */
	@Test(timeout = 60000)
	public void closeRepeatsAnEndingThatFailed() throws Exception {
		Path directory = Files.createTempDirectory("tmux-stand-in-");
		Path broken = directory.resolve("broken");
		Path calls = directory.resolve("calls");
		Path tmux = directory.resolve("tmux");
		try {
			// Pretends the session is still there, and cannot be killed, while "broken" exists
			Files.writeString(tmux, "#!/bin/sh\n"
					+ "case \"$1\" in kill-session|has-session)\n"
					+ "  echo \"$1\" >> '" + calls + "'\n"
					+ "  if [ -e '" + broken + "' ]; then [ \"$1\" = has-session ]; exit; fi;;\n"
					+ "esac\n"
					+ "exec tmux \"$@\"\n");
			assertTrue(tmux.toFile().setExecutable(true));

			TmuxSession session = TmuxSession.create("ar-broken-close-" + System.nanoTime(), tmux.toString());
			try {
				session.start(Arrays.asList("sleep", "30"));
				Files.createFile(broken);
				assertThrows(IllegalStateException.class, session::close);
				assertFalse("a session whose close failed is closed to its readers", session.isAlive());

				Files.delete(broken);
				Files.delete(calls);
				session.close();
				assertEquals("kill-session", Files.readAllLines(calls).get(0));

				Files.delete(calls);
				session.close();
				assertFalse("a session that has ended is not ended again", Files.exists(calls));
			} finally {
				Files.deleteIfExists(broken);
				session.close();
			}
		} finally {
			for (Path file : Arrays.asList(broken, calls, tmux, directory)) Files.deleteIfExists(file);
		}
	}

	/**
	 * A start that fails reports why it failed even when the session it created
	 * cannot be ended either; that failure is attached to it, and closing the
	 * session makes the ending again.
	 */
	@Test(timeout = 60000)
	public void failedStartReportsItsOwnFailure() throws Exception {
		Path tmux = Files.createTempFile("tmux-stand-in-", "");
		try {
			Files.writeString(tmux, "#!/bin/sh\n"
					+ "case \"$1\" in pipe-pane|kill-session) exit 1;; has-session) exit 0;; esac\n"
					+ "exec tmux \"$@\"\n");
			assertTrue(tmux.toFile().setExecutable(true));

			TmuxSession session = TmuxSession.create("ar-broken-start-" + System.nanoTime(), tmux.toString());
			IOException failure = assertThrows(IOException.class,
					() -> session.start(Arrays.asList("sleep", "30")));
			assertTrue(failure.getMessage(), failure.getMessage().contains("pipe-pane"));
			assertEquals(1, failure.getSuppressed().length);
			assertTrue(failure.getSuppressed()[0].getMessage().contains("could not be killed"));
			assertFalse("the pane's process has ended",
					ProcessHandle.of(session.getPid()).map(ProcessHandle::isAlive).orElse(false));
			assertThrows(IllegalStateException.class, session::close);
		} finally {
			Files.deleteIfExists(tmux);
		}
	}

	/**
	 * A wrapper killed before it could end the pane's process group leaves that
	 * to close, which ends a process in the group that ignores the hangup.
	 */
	@Test(timeout = 60000)
	public void closeEndsTheGroupOfAKilledWrapper() throws Exception {
		Path pidFile = Files.createTempFile("tmux-pane-group-", ".pid");
		try (TmuxSession session = TmuxSession.create()) {
			session.start(Arrays.asList("bash", "-c",
					"sh -c 'trap \"\" HUP; sleep 300 & echo $! > \"$1\"' escape " + pidFile + "; sleep 300"));
			ProcessHandle escaped = ProcessHandle.of(awaitPid(pidFile))
					.orElseThrow(() -> new AssertionError("the escaped process is not running"));
			ProcessHandle wrapper = ProcessHandle.of(session.getPid())
					.orElseThrow(() -> new AssertionError("the pane's process is not running"));
			wrapper.destroyForcibly();
			wrapper.onExit().get(10, TimeUnit.SECONDS);
			assertTrue("the escaped process outlives the wrapper", escaped.isAlive());

			session.close();
			assertFalse("close must not return while the group is running", escaped.isAlive());
		} finally {
			Files.deleteIfExists(pidFile);
		}
	}

	/** A running session is alive to a thread that has a pending interrupt, which stays pending. */
	@Test(timeout = 30000)
	public void runningSessionIsAliveToAnInterruptedThread() throws Exception {
		try (TmuxSession session = TmuxSession.create()) {
			session.start(Arrays.asList("sleep", "30"));
			Thread.currentThread().interrupt();
			boolean alive;
			boolean interrupted;
			try {
				alive = session.isAlive();
			} finally {
				interrupted = Thread.interrupted();
			}
			assertTrue("the session is running", alive);
			assertTrue("the interrupt is preserved", interrupted);

			Thread.currentThread().interrupt();
			assertThrows("a wait for a running session reports the interrupt",
					InterruptedException.class, () -> session.waitFor(-1));
		}
	}

	/** A start that is interrupted fails, and leaves no session behind on the tmux server. */
	@Test(timeout = 30000)
	public void interruptedStartLeavesNoSession() throws Exception {
		try (TmuxSession session = TmuxSession.create()) {
			Thread.currentThread().interrupt();
			boolean interrupted;
			try {
				assertThrows(IOException.class, () -> session.start(Arrays.asList("sleep", "30")));
			} finally {
				interrupted = Thread.interrupted();
			}
			assertTrue("the interrupt is preserved", interrupted);
			assertTrue("the tmux session is gone", sessionIsGone(session));
		}
	}

	/** Returns whether the tmux server has no session of the name of {@code session}. */
	private static boolean sessionIsGone(TmuxSession session) throws Exception {
		return new ProcessBuilder("tmux", "has-session", "-t", session.getName())
				.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() > 0;
	}

	/** An interrupted thread still kills the session, and stays interrupted. */
	@Test(timeout = 30000)
	public void closeEndsTheSessionWhenInterrupted() throws Exception {
		try (TmuxSession session = TmuxSession.create()) {
			session.start(Arrays.asList("sleep", "30"));
			ProcessHandle pane = ProcessHandle.of(session.getPid())
					.orElseThrow(() -> new AssertionError("the pane's process is not running"));
			Thread.currentThread().interrupt();
			boolean interrupted;
			try {
				session.close();
			} finally {
				interrupted = Thread.interrupted();
			}
			assertTrue("the interrupt is preserved", interrupted);
			assertFalse("the pane's process has ended", pane.isAlive());
			assertTrue("the tmux session is gone", sessionIsGone(session));
		}
	}

	/** Waits for the escaped process to write its id to {@code pidFile}. */
	private static long awaitPid(Path pidFile) throws Exception {
		long deadline = System.currentTimeMillis() + 10_000L;
		while (System.currentTimeMillis() < deadline) {
			String text = Files.readString(pidFile).trim();
			if (!text.isEmpty()) return Long.parseLong(text);
			Thread.sleep(20);
		}
		throw new AssertionError("the escaped process did not report its id");
	}

	/** environment overrides are visible to the command via the set environment. */
	@Test(timeout = 30000)
	public void environmentOverridesAreVisibleToCommand() throws Exception {
		try (TmuxSession session = TmuxSession.create()) {
			session.environment("AR_TEST_VAR", "tmux-session-value");
			session.start(Arrays.asList("bash", "-c",
					"echo VAR=$AR_TEST_VAR"));
			StringBuilder collected = new StringBuilder();
			try (BufferedReader reader = session.captureOutput()) {
				String line;
				while ((line = reader.readLine()) != null) {
					collected.append(line).append("\n");
				}
			}
			session.waitFor(10_000);
			assertTrue("expected env var in: " + collected,
					collected.toString().contains("VAR=tmux-session-value"));
		}
	}

	/** Checks whether tmux is available on PATH. */
	private static boolean tmuxAvailable() {
		try {
			ProcessBuilder pb = new ProcessBuilder("tmux", "-V");
			pb.redirectErrorStream(true);
			pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
			return pb.start().waitFor() == 0;
		} catch (Exception e) {
			return false;
		}
	}
}
