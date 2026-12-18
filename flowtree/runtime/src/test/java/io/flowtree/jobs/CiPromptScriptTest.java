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
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link CiPromptScript#render} run against a fake builder script.
 */
public class CiPromptScriptTest extends TestSuiteBase {

    /** A directory holding the fake builder and the file it reports its process id in. */
    private Path directory;

    /** The process id the fake builder reported, once known. */
    private long builderPid = -1;

    /** Creates the scratch directory. */
    @Before
    public void setUp() throws IOException {
        directory = Files.createTempDirectory("ci-prompt-script-test-");
    }

    /** Kills the fake builder if a failure left it running, and removes the scratch directory. */
    @After
    public void tearDown() throws IOException {
        if (builderPid > 0) ProcessHandle.of(builderPid).ifPresent(ProcessHandle::destroyForcibly);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) Files.deleteIfExists(file);
        }
        Files.deleteIfExists(directory);
    }

    /**
     * Interrupting the thread that renders a prompt kills the builder process
     * before its temporary files are deleted, so the builder can neither keep
     * running nor recreate its output file afterwards.
     */
    @Test(timeout = 30000)
    public void interruptKillsTheBuilderAndLeavesNoTemporaryFile() throws Exception {
        Path pidFile = directory.resolve("builder.pid");
        Files.writeString(directory.resolve("slow-builder.sh"),
                "echo $$ > \"$PID_FILE\"\n"
                        + "while true; do echo partial > \"$1\"; sleep 0.1; done\n",
                StandardCharsets.UTF_8);
        CiPromptScript script = new CiPromptScript(directory, "slow-builder.sh");
        Set<Path> before = promptFiles();

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread renderer = new Thread(() -> {
            try {
                script.render(Map.of("PID_FILE", pidFile.toString()));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        renderer.start();
        while (builderPid < 0) {
            Thread.sleep(50);
            if (Files.isRegularFile(pidFile)) {
                String text = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) builderPid = Long.parseLong(text);
            }
        }
        renderer.interrupt();
        renderer.join(10_000L);
        assertFalse("render returns once interrupted", renderer.isAlive());
        assertTrue("render reports the interrupt: " + failure.get(), failure.get() instanceof IOException);

        Optional<ProcessHandle> builder = ProcessHandle.of(builderPid);
        assertFalse("the builder process is no longer running",
                builder.isPresent() && builder.get().isAlive());

        Thread.sleep(500);
        Set<Path> left = promptFiles();
        left.removeAll(before);
        assertTrue("no ci-prompt temporary file is left behind: " + left, left.isEmpty());
    }

    /**
     * Returns the {@code ci-prompt-*.txt} files in the temporary directory.
     *
     * @return the files currently present
     */
    private static Set<Path> promptFiles() throws IOException {
        Set<Path> found = new HashSet<>();
        // TODO(review): scanning the shared tmpdir can flake if another render runs concurrently; consider an injectable temp directory
        Path tmp = Paths.get(System.getProperty("java.io.tmpdir"));
        try (DirectoryStream<Path> files = Files.newDirectoryStream(tmp, "ci-prompt-*.txt")) {
            for (Path file : files) found.add(file);
        }
        return found;
    }
}
