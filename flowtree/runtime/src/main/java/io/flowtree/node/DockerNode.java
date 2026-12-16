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

import io.flowtree.job.Job;
import io.flowtree.jobs.CodingAgentJobWorker;

import java.util.Map;

/**
 * A {@link WorkerProcessNode} that runs each job it dequeues in a fresh, isolated
 * container rather than in-process. The launch, output, cancellation and silence-guard
 * mechanics are inherited; this Node contributes what describes the container: the image,
 * the resource limits, the container-local workspace root, the read-only SSH key mount
 * and the per-job writable transcript mount.
 *
 * <p>The container runs {@link CodingAgentJobWorker}, not a Server. One container is
 * started per job (ephemeral), so each job gets a private overlay filesystem, Maven
 * install space and transcript directory by construction, with no reset discipline to
 * get wrong between jobs.</p>
 *
 * <p>Isolation is a property of what each launch contains: a distinct container name
 * and a distinct per-job transcript directory, with no shared writable mount. Both
 * carry a per-launch nonce besides the task id, because a task id is not a per-job
 * identifier — a factory hands the same task id to every job it creates, and those
 * jobs may run concurrently on several Docker Nodes of the same host.</p>
 *
 * <p>The container runs the image's own entrypoint, which in the agent image is the
 * worker: it applies the image's startup checks (refusing any writable mount but the
 * transcript directory) and then runs one job. The forwarded values
 * ({@link #FORWARDED_ENV}) must be meaningful inside a container — in particular the
 * controller's address must be reachable from it. The host's SSH key directory
 * ({@code SSH_KEY_DIR}), when set, is mounted read-only.</p>
 *
 * @author  Michael Murray
 * @see ContainerLauncher
 * @see CodingAgentJobWorker
 * @see ColimaNode
 * @see <a href="../docs/node-relay.md">Node Relay and Job Routing</a>
 */
public class DockerNode extends WorkerProcessNode {

	/** The in-container mount point for the per-job transcript directory. */
	static final String TRANSCRIPT_MOUNT = "/agent-transcripts";

	/**
	 * Environment variable naming a host directory of SSH keys, mounted read-only into
	 * every container so a job can clone and push private repositories over SSH. The
	 * keys are not serialized with the job, so they are supplied as a read-only mount.
	 */
	static final String SSH_KEY_DIR_ENV = "SSH_KEY_DIR";

	/** Where the agent image's {@code agent} user reads its SSH keys. */
	static final String SSH_KEY_MOUNT = "/home/agent/.ssh";

	/**
	 * Environment variable naming the host transcript root the per-job dir sits under.
	 * This is the variable the agent deployment has always used to place transcripts,
	 * so a host Server launching containers reads the root the deployment already
	 * configures rather than one nothing sets.
	 */
	private static final String TRANSCRIPT_ROOT_ENV = "TRANSCRIPT_DIR_HOST";

	/**
	 * The host transcript root used when the environment names none: a user-writable
	 * location under the Server user's home directory. A normal non-root host process
	 * cannot create a directory directly under the filesystem root, so a bare
	 * {@code /agent-transcripts} default would make every Docker job fail before
	 * {@code docker run} unless the operator had pre-created that path. A deployment that
	 * wants a durable shared root sets {@link #TRANSCRIPT_ROOT_ENV}.
	 */
	private static final String DEFAULT_TRANSCRIPT_ROOT =
			System.getProperty("user.home", System.getProperty("java.io.tmpdir"))
					+ "/.flowtree/agent-transcripts";

	/** The container image the worker runs from; never {@code null} or empty. */
	private final String image;

	/** The CPU allotment passed to the runtime, or {@code null} to leave it unbounded. */
	private final String cpus;

	/** The memory allotment passed to the runtime, or {@code null} to leave it unbounded. */
	private final String memory;

	/** The container-local workspace root passed to the worker. */
	private final String containerRoot;

	/** The host transcript root the per-job transcript directory sits under. */
	private final String transcriptRoot;

	/** The host SSH key directory mounted read-only into every container, or {@code null}. */
	private final String sshKeyDir;

	/**
	 * Constructs a Docker Node that drives the real {@code docker} CLI. The node id is
	 * the configuration's {@link NodeConfig#index() index}; the CLI targets the
	 * {@link NodeConfig#context() configured} {@code docker} context, or the ambient
	 * context when none is configured.
	 *
	 * @param parent    the owning group; {@code null} starts no worker thread.
	 * @param maxJobs   maximum queued jobs before shedding to peers.
	 * @param maxPeers  maximum peer connections.
	 * @param config    the typed configuration supplying the id, image, resource limits
	 *                  and {@code docker} context.
	 */
	public DockerNode(NodeGroup parent, int maxJobs, int maxPeers, NodeConfig config) {
		this(parent, maxJobs, maxPeers, config,
				new DockerCliContainerLauncher(config.context()));
	}

	/**
	 * Constructs a Docker Node with an explicit {@link ContainerLauncher}, so a test can
	 * substitute a stub that records requests and returns canned output.
	 *
	 * @param parent    the owning group; {@code null} starts no worker thread.
	 * @param maxJobs   maximum queued jobs before shedding to peers.
	 * @param maxPeers  maximum peer connections.
	 * @param config    the typed configuration supplying the id, image and resource limits.
	 * @param launcher  the launcher that starts and cancels containers.
	 */
	DockerNode(NodeGroup parent, int maxJobs, int maxPeers, NodeConfig config,
			ContainerLauncher launcher) {
		this(parent, maxJobs, maxPeers, config, launcher, System.getenv());
	}

	/**
	 * Constructs a Docker Node with an explicit {@link ContainerLauncher} and host
	 * environment, so a test can control both the runtime and the values forwarded into
	 * each container.
	 *
	 * @param parent       the owning group; {@code null} starts no worker thread.
	 * @param maxJobs      maximum queued jobs before shedding to peers.
	 * @param maxPeers     maximum peer connections.
	 * @param config       the typed configuration supplying the id, image and resource limits.
	 * @param launcher     the launcher that starts and cancels containers.
	 * @param environment  the host environment the transcript root, the forwarded
	 *                     values and the SSH key directory are read from.
	 */
	DockerNode(NodeGroup parent, int maxJobs, int maxPeers, NodeConfig config,
			ContainerLauncher launcher, Map<String, String> environment) {
		super(parent, config.index(), maxJobs, maxPeers, launcher, environment);

		if (config.image() == null || config.image().isEmpty()) {
			throw new IllegalArgumentException("A docker node requires a nodes." + config.index()
					+ ".image; none was configured");
		}

		this.image = config.image();
		this.cpus = config.cpus();
		this.memory = config.memory();
		this.containerRoot = CodingAgentJobWorker.DEFAULT_CONTAINER_ROOT;
		this.transcriptRoot = resolveTranscriptRoot(environment);
		String keys = environment.get(SSH_KEY_DIR_ENV);
		this.sshKeyDir = keys == null || keys.isEmpty() ? null : keys;
	}

	/**
	 * Builds the request describing the container for one job: the image, resource
	 * limits, the container-local workspace root, the forwarded environment, the per-job
	 * transcript mount, and the encoded job fed to the container's standard input.
	 *
	 * @param j              the job to run.
	 * @param containerName  the unique container name.
	 * @param launchId       the per-launch identifier naming the transcript directory.
	 * @return  the container request.
	 */
	@Override
	protected ContainerRequest buildRequest(Job j, String containerName, String launchId) {
		ContainerRequest.Builder builder = new ContainerRequest.Builder(containerName, image)
				.cpus(cpus)
				.memory(memory)
				.env(CodingAgentJobWorker.CONTAINER_ROOT_ENV, containerRoot);
		forwardedEnv().forEach(builder::env);
		if (sshKeyDir != null) builder.readOnlyMount(sshKeyDir, SSH_KEY_MOUNT);
		return builder
				.transcript(transcriptRoot + "/" + launchId, TRANSCRIPT_MOUNT)
				.encodedJob(j.toWire())
				.build();
	}

	/**
	 * Resolves the host transcript root from the environment.
	 *
	 * @param environment  the host environment.
	 * @return  the configured root, or {@link #DEFAULT_TRANSCRIPT_ROOT}.
	 */
	private static String resolveTranscriptRoot(Map<String, String> environment) {
		String root = environment.get(TRANSCRIPT_ROOT_ENV);
		return root == null || root.isEmpty() ? DEFAULT_TRANSCRIPT_ROOT : root;
	}
}
