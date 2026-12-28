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

import io.flowtree.job.Job;
import org.almostrealism.io.ConsoleFeatures;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import org.almostrealism.util.KeyUtils;

/**
 * Abstract base class for jobs that require a managed execution
 * environment on the receiving node.
 *
 * <p>Handles Python virtual environment setup: when
 * {@link #pythonRequirements} is set, this class ensures a venv
 * exists at a known location with the specified packages installed.
 * The venv is reused across jobs and only reinstalled when the
 * requirements change (detected via SHA-256 hash).</p>
 *
 * <p>Also gives every job with a task id its own
 * {@link MavenInstallSpace}, so the Maven artifacts the job installs are
 * isolated from other jobs on the node. Every process the job launches is
 * pointed at it by {@link #applyEnvironmentTo(Map)}, and the space is
 * released by {@link #releaseEnvironment()} when the job ends.</p>
 *
 * <p>The venv python path is exposed via {@link #getPythonCommand()}
 * so that subclasses and MCP tool configuration can use it instead
 * of bare {@code python3}. A job without requirements of its own (a job
 * in a repository that runs MCP servers shipped by a repository it depends
 * on, whose checkout has no {@code tools/mcp/requirements.txt}) still uses
 * the venv when it exists: the host installers provision it with every MCP
 * server's requirements ({@code tools/mcp/host_environment.py}), while the
 * {@code python3} on a native host's PATH has none of them.</p>
 *
 * <h2>Wire format</h2>
 * <p>Requirements are base64-encoded under the key {@code pyReqs}
 * and decoded on the receiving node.</p>
 *
 * @author Michael Murray
 * @see GitManagedJob
 */
public abstract class EnvironmentManagedJob implements Job, ConsoleFeatures {

    /**
     * System property for overriding the venv base directory.
     * Defaults to {@code ~/.flowtree/venv}.
     */
    public static final String VENV_DIR_PROPERTY = "flowtree.venvDirectory";

    /**
     * Candidate Python executables tried in order when creating a new venv.
     * Higher-version interpreters are preferred so that packages requiring
     * Python ≥3.10 (e.g. {@code mcp}) can always be installed.
     */
    private static final String[] PYTHON_CANDIDATES = {
        "python3.13", "python3.12", "python3.11", "python3.10", "python3"
    };

    /** Stamp file inside the venv that records which Python created it. */
    private static final String PYTHON_STAMP = ".python-exe";

    /** Requirements text (pip requirements.txt format). */
    private String pythonRequirements;

    /** Resolved path to the venv directory after {@link #prepareEnvironment()}. */
    private Path venvPath;

    /** This job's installed-artifact space, created by {@link #prepareEnvironment()}. */
    private MavenInstallSpace mavenInstallSpace;

    /**
     * Sets the Python package requirements (pip requirements.txt content).
     *
     * <p>When set, {@link #prepareEnvironment()} will create a virtual
     * environment and install these packages before the job's main
     * work begins.</p>
     *
     * @param requirements the requirements.txt content
     */
    public void setPythonRequirements(String requirements) {
        this.pythonRequirements = requirements;
    }

    /**
     * Returns the Python package requirements.
     *
     * @return the requirements.txt content, or null if not set
     */
    public String getPythonRequirements() {
        return pythonRequirements;
    }

    /**
     * Returns the path to the Python command in the managed venv.
     *
     * <p>After {@link #prepareEnvironment()}, this is the venv's interpreter
     * whenever the venv exists, whether or not this job carried requirements.
     * Falls back to {@code python3} when the environment has not been
     * prepared or no venv exists.</p>
     *
     * @return absolute path to the venv python, or {@code "python3"}
     */
    public String getPythonCommand() {
        if (venvPath != null) {
            Path python = venvPath.resolve("bin").resolve("python3");
            if (Files.exists(python)) {
                return python.toAbsolutePath().toString();
            }
        }
        return "python3";
    }

    /**
     * Applies what {@link #prepareEnvironment()} set up for this job alone to
     * the environment of a process the job is about to launch: the job's
     * {@link MavenInstallSpace}, so every Maven build the process runs installs
     * into, and resolves from, this job's space. Every process the job launches
     * that may run Maven must be started with an environment passed through
     * here. Leaves {@code env} unchanged before {@link #prepareEnvironment()}
     * and for a job without a task id.
     *
     * @param env the environment a process will be launched with
     */
    public void applyEnvironmentTo(Map<String, String> env) {
        if (mavenInstallSpace != null) {
            mavenInstallSpace.applyTo(env);
        }
    }

    /**
     * Releases what {@link #prepareEnvironment()} set up for this job alone —
     * the job's {@link MavenInstallSpace}. The shared Python venv is kept for
     * the next job. Called when the job ends, whether or not it succeeded.
     */
    protected void releaseEnvironment() {
        if (mavenInstallSpace != null) {
            mavenInstallSpace.release();
        }
    }

    /**
     * Prepares the execution environment on the receiving node.
     *
     * <p>First creates the job's {@link MavenInstallSpace} (when the job has a
     * task id). Then, when Python requirements are configured, this method:</p>
     * <ol>
     *   <li>Resolves the venv directory (system property, then default)</li>
     *   <li>Creates the venv if it does not exist</li>
     *   <li>Compares a SHA-256 hash of the requirements against the last
     *       installed set — skips pip install if unchanged</li>
     *   <li>Writes requirements to a temp file and runs pip install</li>
     *   <li>Records the hash for future comparisons</li>
     * </ol>
     *
     * @throws IOException if a process fails to execute
     * @throws InterruptedException if a process is interrupted
     */
    protected void prepareEnvironment() throws IOException, InterruptedException {
        String taskId = getTaskId();
        if (taskId != null && !taskId.isEmpty()) {
            mavenInstallSpace = MavenInstallSpace.forJob(taskId);
            mavenInstallSpace.prepare();
        }

        // Auto-discover requirements from the working directory if not
        // explicitly set on the job
        if ((pythonRequirements == null || pythonRequirements.isEmpty())
                && getEnvironmentWorkingDirectory() != null) {
            Path reqFile = Path.of(getEnvironmentWorkingDirectory(),
                    "tools", "mcp", "requirements.txt");
            if (Files.exists(reqFile)) {
                pythonRequirements = Files.readString(reqFile, StandardCharsets.UTF_8);
                log("Auto-discovered Python requirements from " + reqFile);
            }
        }

        venvPath = resolveVenvPath();
        if (pythonRequirements == null || pythonRequirements.isEmpty()) {
            if (!Files.exists(venvPath.resolve("bin").resolve("python3"))) {
                log("No managed Python environment at " + venvPath + "; MCP servers start with python3 from PATH");
            }
            return;
        }

        Path hashFile = venvPath.resolve(".requirements-hash");
        Path stampFile = venvPath.resolve(PYTHON_STAMP);
        String currentHash = KeyUtils.hash(pythonRequirements);
        String pythonExe = findPython();

        boolean venvExists = Files.exists(venvPath.resolve("bin").resolve("python3"));

        // Recreate the venv if it was built with a different Python executable
        // (e.g. system upgraded from 3.9 → 3.11, or a higher version is now available)
        if (venvExists) {
            if (!Files.exists(stampFile)
                    || !pythonExe.equals(Files.readString(stampFile, StandardCharsets.UTF_8).trim())) {
                log("Python executable changed to " + pythonExe + " — recreating venv");
                deleteDirectory(venvPath);
                venvExists = false;
            }
        }

        // Check if venv exists and requirements are unchanged
        if (venvExists) {
            if (Files.exists(hashFile)) {
                String installedHash = Files.readString(hashFile, StandardCharsets.UTF_8).trim();
                if (currentHash.equals(installedHash)) {
                    log("Python venv up to date at " + venvPath);
                    return;
                }
            }
            log("Python requirements changed — reinstalling");
        } else {
            log("Creating Python venv at " + venvPath + " using " + pythonExe);
            Files.createDirectories(venvPath.getParent());
            runProcess(pythonExe, "-m", "venv", venvPath.toAbsolutePath().toString());
            Files.writeString(stampFile, pythonExe, StandardCharsets.UTF_8);
        }

        // Write requirements to a temp file and install
        Path reqFile = Files.createTempFile("flowtree-reqs-", ".txt");
        try {
            Files.writeString(reqFile, pythonRequirements, StandardCharsets.UTF_8);

            String pip = venvPath.resolve("bin").resolve("pip3").toAbsolutePath().toString();
            runProcess(pip, "install", "--upgrade", "pip");
            runProcess(pip, "install", "--no-cache-dir", "-r", reqFile.toAbsolutePath().toString());

            // Record the hash so subsequent jobs skip reinstall
            Files.writeString(hashFile, currentHash, StandardCharsets.UTF_8);
            log("Python requirements installed successfully");
        } finally {
            Files.deleteIfExists(reqFile);
        }
    }

    /**
     * Returns the best Python executable available on the host.
     *
     * <p>Tries {@link #PYTHON_CANDIDATES} in order and returns the first
     * one that can be launched successfully.  Preferring higher versions
     * ensures packages with {@code Requires-Python >=3.10} (e.g. {@code mcp})
     * can always be installed.</p>
     *
     * @return a Python executable name or path
     */
    private String findPython() {
        for (String candidate : PYTHON_CANDIDATES) {
            try {
                Process p = new ProcessBuilder(candidate, "--version")
                        .redirectErrorStream(true)
                        .start();
                p.getInputStream().transferTo(OutputStream.nullOutputStream());
                if (p.waitFor() == 0) {
                    return candidate;
                }
            } catch (IOException | InterruptedException ignored) {
                // this candidate is not available — try the next one
            }
        }
        return "python3";
    }

    /**
     * Recursively deletes a directory tree this job's environment manages,
     * tolerating entries that vanish concurrently (see
     * {@link ManagedDirectory#delete()}).
     *
     * <p>Package-private so {@link EnvironmentManagedJobTest} can verify the
     * vanishing-entry tolerance directly rather than through reflection.</p>
     *
     * @param dir the root directory to delete
     * @throws IOException if the tree cannot be traversed
     */
    void deleteDirectory(Path dir) throws IOException {
        new ManagedDirectory(dir).delete();
    }

    /**
     * Resolves the venv directory path.
     *
     * <p>Priority:</p>
     * <ol>
     *   <li>System property {@value #VENV_DIR_PROPERTY}</li>
     *   <li>{@code ~/.flowtree/venv}</li>
     * </ol>
     *
     * @return the resolved venv directory path
     */
    private Path resolveVenvPath() {
        String override = System.getProperty(VENV_DIR_PROPERTY);
        if (override != null && !override.isEmpty()) {
            return Path.of(override);
        }
        return Path.of(System.getProperty("user.home"), ".flowtree", "venv");
    }

    /**
     * Runs an external process and logs its output.
     *
     * @param command the command and arguments
     * @throws IOException if the process fails to start
     * @throws InterruptedException if the process is interrupted
     */
    private void runProcess(String... command) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);

        Process process = pb.start();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                log(line);
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IOException("Command failed (exit " + exitCode + "): "
                    + String.join(" ", command));
        }
    }

    /**
     * Returns the working directory for environment discovery.
     *
     * <p>Subclasses should override to provide the resolved working
     * directory so that {@link #prepareEnvironment()} can auto-discover
     * requirements files.</p>
     *
     * @return the working directory path, or null if unknown
     */
    protected String getEnvironmentWorkingDirectory() {
        return null;
    }

    // ==================== Wire format helpers ====================

    /**
     * Encodes the Python requirements for wire transmission.
     *
     * @return encoded requirements fragment, or empty string
     */
    protected String encodeEnvironmentProperties() {
        if (pythonRequirements != null && !pythonRequirements.isEmpty()) {
            return "::pyReqs:=" + Base64.getEncoder()
                    .encodeToString(pythonRequirements.getBytes(StandardCharsets.UTF_8));
        }
        return "";
    }

    /**
     * Handles deserialization of environment-related properties.
     *
     * @param key the property key
     * @param value the property value
     * @return true if the key was handled
     */
    protected boolean setEnvironmentProperty(String key, String value) {
        if ("pyReqs".equals(key)) {
            this.pythonRequirements = new String(
                    Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
            return true;
        }
        return false;
    }
}
