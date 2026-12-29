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

import io.flowtree.jobs.ProcessTree;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * One of CI's agent-prompt builder scripts in {@code tools/ci/prompts} (for
 * example {@code build-review-prompt.sh}), run by the controller to produce
 * the same prompt CI would submit.
 *
 * <p>The templates and the shell that assembles them are the single source of
 * truth for every CI prompt. A controller-side job that should carry the same
 * prompt runs the same builder rather than holding a copy of its text, so the
 * two can never drift apart. The controller image bundles the directory at
 * {@code /app/tools/ci/prompts} (see {@code flowtree/runtime/controller/Dockerfile});
 * {@link #defaultDirectory()} finds it there, or in the repository checkout a
 * controller run from source works in.</p>
 *
 * @author Michael Murray
 */
public final class CiPromptScript {

    /** Environment variable naming the prompt directory explicitly. */
    public static final String DIRECTORY_ENV = "FLOWTREE_CI_PROMPTS_DIR";

    /** The prompt directory relative to the repository root and to the application directory. */
    public static final String RELATIVE_DIRECTORY = "tools/ci/prompts";

    /** How long a builder may run before it is abandoned. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long {@link #GROUP_RUNNER} waits for the builder's process group to empty once it is killed. */
    private static final long TERMINATION_WAIT_SECONDS = 5;

    /**
     * The shell that runs a builder, given the builder as {@code $1} and the
     * output file as {@code $2}. Job control ({@code set -m}) starts the
     * builder as the leader of its own process group, whose id is its process
     * id. Once the builder exits, every process still in that group (a
     * background child the builder left behind, which the operating system
     * has reparented away from it, so {@link Process#descendants()} no longer
     * reaches it) is killed by that recorded group id, and the shell waits
     * up to {@link #TERMINATION_WAIT_SECONDS} for the group to empty before
     * exiting with the builder's status. Only the group of the builder this
     * shell started is signalled; no process is selected by name. The
     * {@code kill -0} probe uses POSIX semantics available in the bash shipped
     * by both Linux and macOS, which have no common {@code setsid} command.
     */
    private static final String GROUP_RUNNER =
            "set -m\n"
                    + "bash \"$1\" \"$2\" &\n"
                    + "builder=$!\n"
                    + "wait \"$builder\"\n"
                    + "status=$?\n"
                    + "kill -KILL -- \"-$builder\" 2>/dev/null\n"
                    + "tries=0\n"
                    + "while kill -0 -- \"-$builder\" 2>/dev/null && [ \"$tries\" -lt "
                    + (TERMINATION_WAIT_SECONDS * 20) + " ]; do\n"
                    + "  sleep 0.05\n"
                    + "  tries=$((tries + 1))\n"
                    + "done\n"
                    + "exit \"$status\"\n";

    /** The builder script. */
    private final Path script;

    /** The directory the builder's output and transcript files are created in. */
    private final Path temporaryDirectory;

    /**
     * Creates the builder named {@code scriptName} in {@code directory}, whose
     * temporary files go to the system temporary directory.
     *
     * @param directory  the prompt directory
     * @param scriptName the builder's file name, such as {@code build-review-prompt.sh}
     */
    public CiPromptScript(Path directory, String scriptName) {
        this(directory, scriptName, Paths.get(System.getProperty("java.io.tmpdir")));
    }

    /**
     * Creates the builder named {@code scriptName} in {@code directory}, whose
     * output and transcript files are created in {@code temporaryDirectory}.
     *
     * @param directory          the prompt directory
     * @param scriptName         the builder's file name, such as {@code build-review-prompt.sh}
     * @param temporaryDirectory an existing directory for the builder's temporary files
     */
    CiPromptScript(Path directory, String scriptName, Path temporaryDirectory) {
        this.script = directory.resolve(scriptName);
        this.temporaryDirectory = temporaryDirectory;
    }

    /**
     * Returns the builder script's path.
     *
     * @return the path, which may not exist
     */
    public Path getScript() {
        return script;
    }

    /**
     * Runs the builder and returns the prompt it writes. The builder's first
     * argument is the output file; {@code environment} supplies the variables
     * the builder requires (a review needs {@code BRANCH}, {@code BASE_BRANCH}
     * and {@code COMMIT_SHA}).
     *
     * @param environment the variables to set for the builder
     * @return the rendered prompt
     * @throws IOException when the script is missing, fails, or times out
     */
    public String render(Map<String, String> environment) throws IOException {
        if (!Files.isRegularFile(script)) {
            throw new IOException("Prompt builder not found: " + script);
        }
        Path output = Files.createTempFile(temporaryDirectory, "ci-prompt-", ".txt");
        Path transcript = Files.createTempFile(temporaryDirectory, "ci-prompt-log-", ".txt");
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("bash", "-c", GROUP_RUNNER,
                    "ci-prompt-builder", script.toString(), output.toString());
            builder.environment().putAll(environment);
            builder.redirectErrorStream(true);
            builder.redirectOutput(transcript.toFile());
            process = builder.start();
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IOException("Prompt builder timed out: " + script.getFileName());
            }
            if (process.exitValue() != 0) {
                throw new IOException("Prompt builder " + script.getFileName() + " exited with "
                        + process.exitValue() + ": "
                        + new String(Files.readAllBytes(transcript), StandardCharsets.UTF_8).trim());
            }
            return Files.readString(output, StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while running " + script.getFileName(), e);
        } finally {
            if (process != null) terminate(process);
            Files.deleteIfExists(output);
            Files.deleteIfExists(transcript);
        }
    }

    /**
     * Kills {@code process} and every process it started, if any is still
     * running, and waits for each of them to exit ({@link ProcessTree#end(String)}),
     * so that none can recreate a temporary file after the caller deletes it.
     * A process that has already exited needs nothing here: {@link #GROUP_RUNNER}
     * kills what its builder left running before it exits.
     *
     * @param process the builder process
     */
    private void terminate(Process process) {
        new ProcessTree(process).end("prompt builder " + script.getFileName() + " finished or was abandoned");
    }

    /**
     * Returns the prompt directory: {@link #DIRECTORY_ENV} when it is set;
     * otherwise {@link #RELATIVE_DIRECTORY} under the application directory
     * ({@code FLOWTREE_APP_DIR}, default {@code /app}) when the image bundles it;
     * otherwise the nearest {@link #RELATIVE_DIRECTORY} at or above the working
     * directory, for a controller run from a repository checkout. When none
     * exists, the application-directory location is returned, so the error a
     * render reports names where the image should have put it.
     *
     * @return the prompt directory
     */
    public static Path defaultDirectory() {
        String explicit = System.getenv(DIRECTORY_ENV);
        if (explicit != null && !explicit.isEmpty()) return Paths.get(explicit);

        String appDir = System.getenv("FLOWTREE_APP_DIR");
        Path bundled = Paths.get(appDir == null ? "/app" : appDir).resolve(RELATIVE_DIRECTORY);
        if (Files.isDirectory(bundled)) return bundled;

        for (Path dir = Paths.get("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve(RELATIVE_DIRECTORY);
            if (Files.isDirectory(candidate)) return candidate;
        }
        return bundled;
    }
}
