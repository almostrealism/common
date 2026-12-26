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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The production {@link ContainerLauncher}: it drives the {@code docker} command-line
 * interface, as the compose and fleet scripts already do, rather than opening the
 * Docker Engine socket. This keeps the host Server free of a client-library
 * dependency and of raw root-equivalent socket access.
 *
 * <p>{@link #launch(ContainerRequest)} runs {@code docker run --rm -i --init}; the
 * {@link ProcessContainerLauncher} it extends feeds the encoded job to the container's
 * standard input on a separate thread and streams its combined output. The container runs the image's own entrypoint, which for the
 * agent image runs one {@code JobWorker} and exits, so the image's startup
 * checks (the writable-mount guard among them) run for every job. {@code --init} puts
 * an init process at PID 1, so the agent's orphaned helper processes are reaped
 * rather than accumulating as zombies under the worker JVM.</p>
 *
 * <p>Environment values are never written into the {@code docker} argument list, where
 * any account on the host could read them from the process table: each variable is
 * named with a bare {@code -e NAME}, and its value is placed in the environment of the
 * {@code docker} process, from which the CLI copies it into the container.</p>
 *
 * <p>When a {@linkplain #DockerCliContainerLauncher(String) context} is configured,
 * every invocation carries a {@code docker --context <name>} global flag, so the
 * command targets a specific daemon rather than whichever context happens to be
 * current. This is how a Colima Node reaches Colima's daemon on a host that also runs
 * Docker Desktop: the context is named on every {@code run} and {@code rm}, never
 * inferred from the ambient {@code DOCKER_CONTEXT} or the current-context setting. A
 * {@code null} or empty context leaves the flag off, so the launcher behaves exactly
 * as it did before contexts were configurable.</p>
 *
 * <p>What another engine with a compatible command line does differently is overridden by
 * its own launcher, as {@link PodmanCliContainerLauncher} does.</p>
 *
 * @author  Michael Murray
 * @see DockerNode
 * @see ColimaNode
 */
public class DockerCliContainerLauncher extends ProcessContainerLauncher {

	/** The {@code docker} executable name, resolved from the runtime's PATH. */
	private static final String DOCKER = "docker";

	/**
	 * The {@code docker} context every invocation targets, or {@code null} to leave it
	 * to the ambient context. When set it is passed as a {@code --context} global flag.
	 */
	private final String context;

	/**
	 * Constructs a launcher that drives the ambient {@code docker} context, as the
	 * compose and fleet scripts do today.
	 */
	public DockerCliContainerLauncher() {
		this(null);
	}

	/**
	 * Constructs a launcher that targets a specific {@code docker} context, so a host
	 * with more than one daemon sends this launcher's containers to the named one.
	 *
	 * @param context  the {@code docker} context to target, or {@code null}/empty to
	 *                 leave it to the ambient context.
	 */
	public DockerCliContainerLauncher(String context) {
		this.context = context;
	}

	/**
	 * Returns the {@code docker run} invocation for a request: the container and host
	 * names, resource limits, the names of the environment variables (whose values travel in
	 * the {@code docker} process's own environment), read-only mounts and the single
	 * writable transcript mount, then the image, whose own entrypoint the container runs.
	 * It is an instance method because the invocation is this launcher's translation
	 * of a runtime-neutral request into its own CLI.
	 *
	 * @param request  the container to start.
	 * @return  the full command line, starting with the {@code docker} executable.
	 */
	@Override
	List<String> runCommand(ContainerRequest request) {
		List<String> command = runOptions(request);
		command.add(request.image());
		return command;
	}

	/**
	 * Returns the {@code run} invocation for a request up to, and without, the image. What
	 * follows is the image and any arguments for its entrypoint.
	 *
	 * @param request  the container to start.
	 * @return  a mutable command line that further {@code run} options may be added to.
	 */
	List<String> runOptions(ContainerRequest request) {
		List<String> command = engineCommand();
		command.add("run");
		command.add("--rm");
		command.add("-i");
		command.add("--init");
		command.add("--name");
		command.add(request.name());
		if (request.hostname() != null) {
			command.add("--hostname");
			command.add(request.hostname());
		}
		appendEngineOptions(request, command);
		appendLimits(request, command);

		for (String name : request.env().keySet()) {
			command.add("-e");
			command.add(name);
		}
		for (Map.Entry<String, String> m : request.readOnlyMounts().entrySet()) {
			command.add("-v");
			command.add(m.getKey() + ":" + m.getValue() + ":" + readOnlyMountOptions());
		}
		for (String path : request.hostPaths()) {
			command.add("-v");
			command.add(path + ":" + path + ":ro");
		}
		for (String device : request.devices()) {
			command.add("--device");
			command.add(device);
		}
		if (request.transcriptHostDir() != null) {
			command.add("-v");
			String options = transcriptMountOptions();
			command.add(request.transcriptHostDir() + ":" + request.transcriptMountPath()
					+ (options.isEmpty() ? "" : ":" + options));
		}
		return command;
	}

	/**
	 * Appends the {@code run} options that only one engine needs. The {@code docker} CLI
	 * needs none.
	 *
	 * @param request  the container to start.
	 * @param command  the command line being built, which the options are added to.
	 */
	void appendEngineOptions(ContainerRequest request, List<String> command) {
	}

	/**
	 * Appends the request's CPU and memory limits, where it has them.
	 *
	 * @param request  the container to start.
	 * @param command  the command line being built, which the options are added to.
	 */
	void appendLimits(ContainerRequest request, List<String> command) {
		if (request.cpus() != null && !request.cpus().isEmpty()) {
			command.add("--cpus");
			command.add(request.cpus());
		}
		if (request.memory() != null && !request.memory().isEmpty()) {
			command.add("--memory");
			command.add(request.memory());
		}
	}

	/**
	 * Returns the volume options of a read-only mount that belongs to the deployment, such
	 * as the SSH keys.
	 *
	 * @return  the comma-separated options; never empty.
	 */
	String readOnlyMountOptions() {
		return "ro";
	}

	/**
	 * Returns the volume options of the writable transcript mount.
	 *
	 * @return  the comma-separated options, or an empty string for none.
	 */
	String transcriptMountOptions() {
		return "";
	}

	/**
	 * Begins a {@code docker} command line, carrying the configured {@code --context}
	 * global flag so both {@code run} and {@code rm} target the same daemon. The flag
	 * precedes the subcommand because {@code docker} parses global options before the
	 * subcommand name.
	 *
	 * @return  a mutable command line holding the {@code docker} executable and, when
	 *          one is configured, its {@code --context} flag.
	 */
	List<String> engineCommand() {
		List<String> command = new ArrayList<>();
		command.add(DOCKER);
		if (context != null && !context.isEmpty()) {
			command.add("--context");
			command.add(context);
		}
		return command;
	}

	/**
	 * Creates the per-launch transcript directory on the host before the container is
	 * started. Docker would otherwise create the missing bind-mount source itself, as
	 * {@code root}, leaving it unwritable by the image's non-root {@code agent} user and
	 * losing the transcript. Creating it here — as the host Server's own user, matching
	 * what the agent start scripts do — keeps it writable by the worker wherever the
	 * daemon maps the bind's ownership to the container user (Colima, Docker Desktop) or
	 * the host Server's uid equals the image's {@code agent} uid. On a native Linux daemon
	 * with a different uid the directory stays unwritable to the worker; the transcript
	 * writer then logs a warning and the job itself still runs and reports normally.
	 *
	 * @param request  the container to start.
	 * @throws IOException  if the directory cannot be created.
	 */
	void prepareTranscriptDirectory(ContainerRequest request) throws IOException {
		if (request.transcriptHostDir() != null) {
			Files.createDirectories(Path.of(request.transcriptHostDir()));
		}
	}

	/**
	 * Creates the request's transcript directory before {@code docker run} binds it.
	 *
	 * @param request  the container to start.
	 * @throws IOException  if the directory cannot be created.
	 * @see #prepareTranscriptDirectory(ContainerRequest)
	 */
	@Override
	void prepare(ContainerRequest request) throws IOException {
		prepareTranscriptDirectory(request);
	}

	/**
	 * Builds the {@code docker rm -f} command line that removes a container, carrying the
	 * configured {@code --context} global flag so cancellation targets the same daemon the
	 * launch did rather than the ambient one. Shares the {@link #engineCommand()} prefix
	 * with {@link #runCommand(ContainerRequest)} so {@code run} and {@code rm} can never
	 * disagree on the context.
	 *
	 * @param containerName  the container to remove.
	 * @return  the full command line, starting with the {@code docker} executable.
	 */
	@Override
	List<String> killCommand(String containerName) {
		List<String> command = engineCommand();
		command.add("rm");
		command.add("-f");
		command.add(containerName);
		return command;
	}
}
