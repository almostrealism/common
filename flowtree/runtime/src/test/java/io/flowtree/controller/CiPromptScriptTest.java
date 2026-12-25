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

package io.flowtree.controller;

import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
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
        Path temporary = directory.resolve("tmp");
        if (Files.isDirectory(temporary)) {
            for (Path file : filesIn(temporary)) Files.deleteIfExists(file);
        }
        for (Path file : filesIn(directory)) Files.deleteIfExists(file);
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
        Path temporary = Files.createDirectory(directory.resolve("tmp"));
        CiPromptScript script = new CiPromptScript(directory, "slow-builder.sh", temporary);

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
        Set<Path> left = filesIn(temporary);
        assertTrue("no temporary file is left behind: " + left, left.isEmpty());
    }

    /**
     * A background child the builder started is killed and has exited by the
     * time an interrupted render returns, not merely signalled, so it cannot
     * recreate the output file after the temporary files are deleted.
     */
    @Test(timeout = 30000)
    public void interruptWaitsForTheBuildersChildrenToExit() throws Exception {
        Path pidFile = directory.resolve("child.pid");
        Files.writeString(directory.resolve("forking-builder.sh"),
                "( while true; do echo partial > \"$1\"; sleep 0.05; done ) &\n"
                        + "echo $! > \"$PID_FILE\"\n"
                        + "wait\n",
                StandardCharsets.UTF_8);
        Path temporary = Files.createDirectory(directory.resolve("tmp"));
        CiPromptScript script = new CiPromptScript(directory, "forking-builder.sh", temporary);

        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread renderer = new Thread(() -> {
            try {
                script.render(Map.of("PID_FILE", pidFile.toString()));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        renderer.start();
        long childPid = -1;
        while (childPid < 0) {
            Thread.sleep(50);
            if (Files.isRegularFile(pidFile)) {
                String text = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) childPid = Long.parseLong(text);
            }
        }
        builderPid = childPid;
        renderer.interrupt();
        renderer.join(10_000L);
        assertFalse("render returns once interrupted", renderer.isAlive());
        assertTrue("render reports the interrupt: " + failure.get(), failure.get() instanceof IOException);

        Optional<ProcessHandle> child = ProcessHandle.of(childPid);
        assertFalse("the builder's child has exited when render returns",
                child.isPresent() && child.get().isAlive());

        Thread.sleep(300);
        Set<Path> left = filesIn(temporary);
        assertTrue("no temporary file is left behind: " + left, left.isEmpty());
    }

    /**
     * A builder that starts a background writer and exits 0 has that writer
     * killed by the time render returns: the orphaned child is no longer
     * reachable as a descendant once the builder has exited, so it is found
     * through the builder's process group. No child survives and no
     * temporary file is recreated after render deletes them.
     */
    @Test(timeout = 30000)
    public void exitedBuilderLeavesNoRunningChildOrTemporaryFile() throws Exception {
        Path pidFile = directory.resolve("orphan.pid");
        Files.writeString(directory.resolve("orphaning-builder.sh"),
                "( while true; do echo partial > \"$1\"; sleep 0.05; done ) &\n"
                        + "echo $! > \"$PID_FILE\"\n"
                        + "printf 'prompt' > \"$1\"\n"
                        + "exit 0\n",
                StandardCharsets.UTF_8);
        Path temporary = Files.createDirectory(directory.resolve("tmp"));
        CiPromptScript script = new CiPromptScript(directory, "orphaning-builder.sh", temporary);

        script.render(Map.of("PID_FILE", pidFile.toString()));

        long childPid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).trim());
        builderPid = childPid;
        Optional<ProcessHandle> child = ProcessHandle.of(childPid);
        assertFalse("the builder's background child has exited when render returns",
                child.isPresent() && child.get().isAlive());

        Thread.sleep(300);
        Set<Path> left = filesIn(temporary);
        assertTrue("no temporary file is left behind: " + left, left.isEmpty());
    }

    /**
     * A builder that succeeds has its prompt returned, and its output and
     * transcript files are created in the temporary directory the script was
     * given and removed from it afterwards.
     */
    @Test(timeout = 30000)
    public void renderReturnsThePromptAndRemovesItsFiles() throws Exception {
        Files.writeString(directory.resolve("builder.sh"),
                "ls \"$(dirname \"$1\")\" > \"$SEEN_FILE\"\n"
                        + "printf 'prompt for %s' \"$BRANCH\" > \"$1\"\n",
                StandardCharsets.UTF_8);
        Path temporary = Files.createDirectory(directory.resolve("tmp"));
        Path seen = directory.resolve("seen.txt");
        CiPromptScript script = new CiPromptScript(directory, "builder.sh", temporary);

        String prompt = script.render(Map.of("BRANCH", "feature/x", "SEEN_FILE", seen.toString()));

        assertEquals("prompt for feature/x", prompt);
        String listed = Files.readString(seen, StandardCharsets.UTF_8);
        assertTrue("the output file was in the given directory: " + listed, listed.contains("ci-prompt-"));
        assertTrue("the transcript was in the given directory: " + listed, listed.contains("ci-prompt-log-"));
        assertTrue("nothing is left behind", filesIn(temporary).isEmpty());
    }

    /**
     * Returns the files in {@code dir}.
     *
     * @param dir the directory to list
     * @return the files currently present
     */
    private static Set<Path> filesIn(Path dir) throws IOException {
        Set<Path> found = new HashSet<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
            for (Path file : files) found.add(file);
        }
        return found;
    }
}
