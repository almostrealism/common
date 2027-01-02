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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A {@link DockerCliContainerLauncher} that drives rootless {@code podman}. The two
 * command lines agree on almost everything; this class holds what differs.
 *
 * <ul>
 *   <li><b>Service.</b> Every invocation names the podman service of the Server's own
 *       account ({@code --url unix://$XDG_RUNTIME_DIR/podman/podman.sock}), which the
 *       account's systemd user manager starts on demand. A container started directly
 *       from the Server's unit could not set up its user namespace, because the unit
 *       forbids gaining privileges and podman's helpers are setuid, and would sit
 *       outside the control groups the account may limit.</li>
 *   <li><b>File ownership.</b> {@code --userns=keep-id} maps the Server's account to the
 *       image's worker account ({@link #WORKER_ID}), so a transcript written in the
 *       container belongs to the Server's account on the host.</li>
 *   <li><b>SELinux.</b> The transcript directory is relabelled for its one container
 *       ({@code Z}) and the SSH keys for every container ({@code z}). Host paths such as a
 *       driver installation keep the labels the host gave them.</li>
 *   <li><b>Image.</b> {@code --pull=never}: the image is built on the host, and podman
 *       would otherwise look a missing short name up in public registries.</li>
 *   <li><b>Devices.</b> A device file is usable only through the groups of the Server's
 *       account, which rootless podman drops unless the OCI runtime is told to keep them.
 *       The CLI's {@code keep-groups} is refused by a podman service, so the annotation it
 *       stands for is passed instead. Only {@code crun} reads it.</li>
 *   <li><b>Removal.</b> {@code rm -f} waits ten seconds for the container to stop unless
 *       it is given a shorter time.</li>
 * </ul>
 *
 * <p>Nothing here weakens a container's isolation: no container is privileged, and the
 * default seccomp profile, capability set and SELinux separation always apply.</p>
 *
 * <p>Unlike the docker daemon, which runs as root, rootless podman can apply CPU and
 * memory limits only where the host has delegated those controllers to the account.
 * {@link #requireReady()} therefore proves the limits before a Node exists, by reading
 * them from inside a container that has a job's options and mounts. The public constructor
 * makes that check, so a launcher a Node is given has always passed it.</p>
 *
 * @author  Michael Murray
 * @see ContainerEngine#PODMAN
 */
public class PodmanCliContainerLauncher extends DockerCliContainerLauncher {

	/** The {@code podman} executable name, resolved from the runtime's PATH. */
	private static final String PODMAN = "podman";

	/** The environment variable naming the account's runtime directory. */
	private static final String RUNTIME_DIR_ENV = "XDG_RUNTIME_DIR";

	/** The user and group id the image's worker account has. */
	static final int WORKER_ID = 1000;

	/** The container label naming the Node a container belongs to. */
	static final String NODE_LABEL = "flowtree.node";

	/** The container label naming the Server process that started a container. */
	static final String SERVER_LABEL = "flowtree.server";

	/** The value of {@link #SERVER_LABEL} in the labels podman prints. */
	private static final Pattern SERVER_ID =
			Pattern.compile(Pattern.quote(SERVER_LABEL) + "[:=](\\d+)-(\\d+)");

	/**
	 * How far apart two readings of one process's start time may be. Each reading is
	 * derived from the clock, which the host may adjust in between.
	 */
	private static final long START_TOLERANCE_MILLIS = 10_000;

	/**
	 * What a check container runs: it repeats its input, then prints the limits it is
	 * under, its user when that is not {@link #WORKER_ID}, and each path it was given,
	 * the transcript directory or a device, that it cannot both read and write.
	 */
	private static final String CHECK_SCRIPT = "cat; echo; "
			+ "for f in cpu.max memory.max; do "
			+ "read -r v _ < /sys/fs/cgroup/$f && echo \"$f=$v\"; done; "
			+ "u=$(id -u):$(id -g); "
			+ "[ \"$u\" = " + WORKER_ID + ":" + WORKER_ID + " ] || echo \"user=$u\"; "
			+ "for d in \"$@\"; do "
			+ "[ -r \"$d\" ] && [ -w \"$d\" ] || echo \"inaccessible=$d\"; done";

	/** What an operator does about limits that are not enforced. */
	private static final String LIMITS_HELP = "Rootless podman needs cgroup v2, and the cpu and "
			+ "memory controllers delegated to the account: set Delegate=cpu cpuset io memory pids "
			+ "for its user@<uid>.service and restart that service. To run this node without "
			+ "enforced limits, set ";

	/** The Node's configuration. */
	private final NodeConfig config;

	/** The {@code podman} executable. */
	private final String executable;

	/** The host environment naming the runtime directory and what every container mounts. */
	private final Map<String, String> environment;

	/** The socket of the account's podman service, or {@code null} when it is not known. */
	private final Path socket;

	/** Whether containers are started with their configured limits. */
	private boolean limited = true;

	/**
	 * Constructs a launcher that drives the podman service of this process's account, once
	 * a container has shown that the host can run the Node's containers as configured.
	 *
	 * @param config  the configuration of the Node the containers belong to.
	 * @throws IllegalStateException  If the host cannot; the message says what to configure.
	 */
	public PodmanCliContainerLauncher(NodeConfig config) {
		this(config, PODMAN, System.getenv());
		requireReady();
	}

	/**
	 * Constructs a launcher with an explicit executable and host environment, so a test can
	 * substitute a stand-in for podman. The host is not checked until
	 * {@link #requireReady()} is called.
	 *
	 * @param config       the configuration of the Node the containers belong to.
	 * @param executable   the {@code podman} executable.
	 * @param environment  the host environment.
	 */
	PodmanCliContainerLauncher(NodeConfig config, String executable, Map<String, String> environment) {
		this.config = config;
		this.executable = executable;
		this.environment = environment;
		this.socket = serviceSocket(environment.get(RUNTIME_DIR_ENV));
	}

	/**
	 * Returns the socket at which systemd offers an account's podman service.
	 *
	 * @param runtimeDirectory  the account's runtime directory, or {@code null}.
	 * @return  the socket, or {@code null} when there is no runtime directory.
	 */
	static Path serviceSocket(String runtimeDirectory) {
		return runtimeDirectory == null || runtimeDirectory.isEmpty() ? null
				: Path.of(runtimeDirectory, "podman", "podman.sock");
	}

	/**
	 * Begins a {@code podman} command line that addresses the account's own service.
	 *
	 * @return  a mutable command line holding the executable and its {@code --url} flag.
	 */
	@Override
	List<String> engineCommand() {
		List<String> command = new ArrayList<>();
		command.add(executable);
		command.add("--url");
		command.add("unix://" + socket);
		return command;
	}

	@Override
	void appendEngineOptions(ContainerRequest request, List<String> command) {
		command.add("--pull=never");
		command.add("--log-driver=k8s-file");
		command.add("--passwd=false");
		command.add("--userns=keep-id:uid=" + WORKER_ID + ",gid=" + WORKER_ID);
		command.add("--label");
		command.add(NODE_LABEL + "=" + config.workerHostname());
		command.add("--label");
		command.add(SERVER_LABEL + "=" + ProcessHandle.current().pid() + "-"
				+ startMillis(ProcessHandle.current()));

		if (!request.deviceFiles().isEmpty()) {
			command.add("--annotation");
			command.add("run.oci.keep_original_groups=1");
		}
	}

	@Override
	void appendLimits(ContainerRequest request, List<String> command) {
		if (limited) super.appendLimits(request, command);
	}

	@Override
	String readOnlyMountOptions() {
		return "ro,z";
	}

	@Override
	String transcriptMountOptions() {
		return "Z";
	}

	@Override
	List<String> killCommand(String containerName) {
		List<String> command = super.killCommand(containerName);
		command.addAll(command.size() - 1, List.of("-t", "0"));
		return command;
	}

	/**
	 * Establishes that this host can run the Node's containers as configured, and removes
	 * containers an earlier Server process left behind. A container started as a job's
	 * would be must receive its standard input, because the job arrives there; must open
	 * its devices and write its transcript directory, as the image's worker account; and
	 * must be under both limits.
	 *
	 * <p>A container that does not start with limits is tried without them, which tells a
	 * host that cannot apply limits from one that cannot run the container at all. With
	 * {@code limits=optional} the Node then runs without them and says so in the log. Limits
	 * a container does start with are always passed, even if only one takes effect.</p>
	 *
	 * @throws IllegalStateException  If any of this does not hold; the message says what
	 *         to configure.
	 */
	void requireReady() {
		config.requireImage();
		if (socket == null) {
			throw refusal(RUNTIME_DIR_ENV + " is not set, so the account's podman service "
					+ "cannot be found", null);
		}
		if (!Files.exists(socket)) {
			throw refusal("there is no podman service at " + socket + "; as the account, run "
					+ "systemctl --user enable --now podman.socket, and enable lingering for it", null);
		}
		if (config.limitsRequired() && !config.hasLimits()) {
			throw refusal("it has no " + config.key(NodeConfig.CPUS) + " or no "
					+ config.key(NodeConfig.MEMORY) + ". Set both, or accept a node without limits with "
					+ config.optionalLimitsSetting(), null);
		}

		try {
			removeAbandoned();
		} catch (IOException e) {
			throw refusal("its leftover containers could not be listed and removed", e);
		}

		String problem;
		try {
			problem = checkContainer();
		} catch (IOException e) {
			problem = "a container could not be started with limits (" + e.getMessage() + ")";
			limited = false;
			try {
				checkContainer();
			} catch (IOException unlimited) {
				throw refusal("a container could not be started", unlimited);
			}
		}

		if (problem == null) return;
		if (config.limitsRequired()) {
			throw refusal(problem + ". " + LIMITS_HELP + config.optionalLimitsSetting(), null);
		}
		warn("Limits are not enforced for " + config.workerHostname() + ": " + problem);
	}

	/**
	 * Runs one container with a job's options and mounts, but without network, a job's
	 * environment or the image's entrypoint, and reads what it reports.
	 *
	 * @return  which limit is configured but not enforced, or {@code null} when every
	 *          configured limit is, or when limits are off.
	 * @throws IOException  If the container does not start or does not receive its input.
	 * @throws IllegalStateException  If it runs as another user than {@link #WORKER_ID}, or
	 *         cannot open its transcript directory or one of its devices.
	 */
	private String checkContainer() throws IOException {
		String token = UUID.randomUUID().toString();
		ContainerRequest request = config.containerRequest(
				config.workerHostname() + "-check-" + token, "check-" + token, environment).build();
		List<String> command = runOptions(request);
		command.addAll(List.of("--network", "none", "--entrypoint", "/bin/sh", request.image(),
				"-c", CHECK_SCRIPT, "sh", request.transcriptMountPath()));
		command.addAll(request.deviceFiles());

		String output;
		prepare(request);
		try {
			output = execute(command, token, COMMAND_TIMEOUT);
		} catch (IOException e) {
			kill(request.name());
			throw e;
		} finally {
			Files.deleteIfExists(Path.of(request.transcriptHostDir()));
		}

		List<String> lines = output.lines().toList();
		if (!lines.contains(token)) {
			throw new IOException("A container did not receive its standard input: " + output);
		}

		for (String line : lines) {
			if (line.startsWith("user=")) {
				throw refusal("the image " + request.image() + " runs as " + line.substring("user=".length())
						+ ", not as " + WORKER_ID + ":" + WORKER_ID + " as the agent image does, so its "
						+ "files would not belong to the server's account", null);
			} else if (line.equals("inaccessible=" + request.transcriptMountPath())) {
				throw refusal("a container cannot write its transcript directory, "
						+ request.transcriptHostDir(), null);
			} else if (line.startsWith("inaccessible=")) {
				throw refusal("a container cannot open " + line.substring("inaccessible=".length())
						+ "; the account must be in the group that owns it, its user manager must have "
						+ "been restarted since it was added, and podman must use crun", null);
			}
		}

		if (!limited) return null;
		return Optional.ofNullable(unenforced("cpu.max", config.cpus(), lines))
				.orElseGet(() -> unenforced("memory.max", config.memory(), lines));
	}

	/**
	 * Returns a description of a limit that is configured but that a check container did
	 * not find itself under.
	 *
	 * @param file        the control group file holding the limit.
	 * @param configured  the configured limit, or {@code null}.
	 * @param lines       the check container's output.
	 * @return  the description, or {@code null} when the limit is enforced or absent.
	 */
	private static String unenforced(String file, String configured, List<String> lines) {
		if (configured == null || configured.isEmpty()) return null;
		return lines.stream().anyMatch(line -> line.matches(Pattern.quote(file) + "=\\d+")) ? null
				: "a container configured with " + configured + " has no limit in " + file;
	}

	/**
	 * Removes this Node's containers whose Server process no longer exists. A container
	 * outlives a Server that was killed, and would go on using resources beside the ones
	 * this Server starts. Containers of a running Server are left alone.
	 *
	 * @throws IOException  If the containers cannot be listed or removed.
	 */
	private void removeAbandoned() throws IOException {
		List<String> command = engineCommand();
		command.addAll(List.of("ps", "-a", "--filter", "label=" + NODE_LABEL + "=" + config.workerHostname(),
				"--format", "{{.Names}} {{.Labels}}"));

		for (String line : execute(command, "", COMMAND_TIMEOUT).lines().toList()) {
			Matcher server = SERVER_ID.matcher(line);
			if (server.find() && !isRunning(Long.parseLong(server.group(1)), Long.parseLong(server.group(2)))) {
				String name = line.substring(0, line.indexOf(' '));
				log("Removing " + name + ", left by a server that is no longer running");
				execute(killCommand(name), "", COMMAND_TIMEOUT);
			}
		}
	}

	/** Returns whether a process with the given id and start time is running. */
	private static boolean isRunning(long pid, long started) {
		return ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
				.map(process -> Math.abs(startMillis(process) - started) <= START_TOLERANCE_MILLIS)
				.orElse(false);
	}

	/** Returns when a process started, in epoch milliseconds, or zero when that is not known. */
	private static long startMillis(ProcessHandle process) {
		return process.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
	}

	/** Returns the refusal to start this Node for the given reason. */
	private IllegalStateException refusal(String reason, IOException cause) {
		return new IllegalStateException("The podman node " + config.workerHostname()
				+ " was not started: " + reason
				+ (cause == null ? "" : ": " + cause.getMessage()), cause);
	}
}
