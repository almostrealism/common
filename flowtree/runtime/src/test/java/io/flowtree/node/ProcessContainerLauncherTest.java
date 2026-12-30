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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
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
	 * A command whose wait is interrupted is ended rather than left running with nothing
	 * left to end it, and the interrupt is preserved.
	 */
	@Test(timeout = 30000)
	public void interruptedCommandIsEnded() throws Exception {
		Path pidFile = Files.createTempFile("launcher-", ".pid");
		try {
			AtomicReference<IOException> failure = new AtomicReference<>();
			AtomicBoolean interrupted = new AtomicBoolean();
			Thread caller = new Thread(() -> {
				try {
					launcher.execute(List.of("sh", "-c", "exec >/dev/null 2>&1; echo $$ > \"$0\"; sleep 60",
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
}
