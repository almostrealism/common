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

package org.almostrealism.hardware.jni;

import io.almostrealism.code.Precision;
import org.almostrealism.hardware.HardwareException;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies that {@link NativeCompiler#runner(String)} ends the compiler
 * together with every process it started, whether the compilation is
 * interrupted or finishes by itself, so no child of a compiler driver keeps
 * running after the compilation is over.
 */
public class NativeCompilerRunnerTest {

	/**
	 * Interrupting the thread waiting for the compiler destroys the compiler
	 * and the child it started, and the runner reports the interruption.
	 */
	@Test(timeout = 60000)
	public void interruptedCompilationEndsItsChildren() throws Exception {
		Path pidFile = Files.createTempFile("native-compiler-", ".pid");
		try {
			Consumer<List<String>> runner = compiler().runner("interrupted");
			AtomicReference<Throwable> thrown = new AtomicReference<>();
			Thread compile = new Thread(() -> {
				try {
					runner.accept(List.of("sh", "-c",
							"sleep 60 >/dev/null 2>&1 & echo $! > \"$0\"; wait", pidFile.toString()));
				} catch (Throwable t) {
					thrown.set(t);
				}
			});
			compile.start();

			Optional<ProcessHandle> child = childNamedIn(pidFile);
			assertTrue("the compiler's child is running before the interrupt", child.isPresent());
			compile.interrupt();
			compile.join(30000);

			assertFalse("the runner returns once interrupted", compile.isAlive());
			assertNotNull("the interruption is reported", thrown.get());
			assertEquals(HardwareException.class, thrown.get().getClass());
			assertFalse("the compiler's child must not outlive the compilation", child.get().isAlive());
		} finally {
			Files.deleteIfExists(pidFile);
		}
	}

	/**
	 * A compiler that exits by itself while a child it started in the
	 * background is still running, re-parented away from it, does not leave
	 * that child behind.
	 */
	@Test(timeout = 60000)
	public void finishedCompilationEndsWhatItLeftRunning() throws Exception {
		Path pidFile = Files.createTempFile("native-compiler-", ".pid");
		try {
			compiler().runner("finished").accept(List.of("sh", "-c",
					"sleep 60 >/dev/null 2>&1 & echo $! > \"$0\"; sleep 1", pidFile.toString()));

			assertFalse("the compiler's child must not outlive the compilation",
					childNamedIn(pidFile).map(ProcessHandle::isAlive).orElse(false));
		} finally {
			Files.deleteIfExists(pidFile);
		}
	}

	/**
	 * Returns a compiler whose runner can be exercised without compiling
	 * anything.
	 *
	 * @return the compiler
	 * @throws IOException if its library directory cannot be created
	 */
	private static NativeCompiler compiler() throws IOException {
		Path libDir = Files.createTempDirectory("native-compiler-lib-");
		return new NativeCompiler(Precision.FP64, null, libDir.toString(),
				"lib" + NativeCompiler.LIB_NAME_REPLACE + ".so", null, false);
	}

	/**
	 * Returns the process whose id the compiler command wrote to
	 * {@code pidFile}, once the command has written it.
	 *
	 * @param pidFile the file the command writes its child's id to
	 * @return the child, or empty when it has already exited
	 * @throws IOException          if the file cannot be read
	 * @throws InterruptedException if the wait is interrupted
	 */
	private static Optional<ProcessHandle> childNamedIn(Path pidFile) throws IOException, InterruptedException {
		List<String> lines = Files.readAllLines(pidFile, StandardCharsets.UTF_8);
		while (lines.isEmpty() || lines.get(0).isBlank()) {
			Thread.sleep(50L);
			lines = Files.readAllLines(pidFile, StandardCharsets.UTF_8);
		}
		return ProcessHandle.of(Long.parseLong(lines.get(0).trim()));
	}
}
