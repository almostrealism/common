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

/**
 * A {@link DockerNode} whose containers run under <a href="https://github.com/abiosoft/colima">Colima</a>,
 * the container runtime that exposes its own daemon through a named {@code docker}
 * context. Colima speaks the same {@code docker} CLI as Docker Desktop, so the only
 * thing that distinguishes a Colima Node from a Docker Node is <em>which daemon</em>
 * the CLI talks to: everything else — the launch seam, the
 * {@link io.flowtree.node.JobWorker worker}, output streaming, cancellation,
 * resource limits and per-job isolation — is
 * inherited from {@link DockerNode} unchanged, so Colima is one more Node kind behind
 * the {@link ContainerLauncher} seam rather than a parallel implementation.
 *
 * <p>Context selection is explicit and deterministic. The Node drives the
 * {@link NodeConfig#context() configured} context, or {@link #DEFAULT_CONTEXT Colima's
 * own default context} when none is configured, and that context is passed on every
 * {@code docker --context <name>} invocation (see {@link DockerCliContainerLauncher}).
 * Because a Colima Node always names its context — never relying on the ambient
 * {@code DOCKER_CONTEXT} or the current-context setting — a host that runs Colima
 * alongside Docker Desktop never sends a Colima Node's container to the wrong
 * daemon.</p>
 *
 * @author  Michael Murray
 * @see DockerNode
 * @see NodeKind#COLIMA
 * @see <a href="../docs/node-relay.md">Node Relay and Job Routing</a>
 */
public class ColimaNode extends DockerNode {

	/**
	 * The {@code docker} context Colima creates by default and that selects its daemon.
	 * A Colima Node with no {@link NodeConfig#context() configured context} targets this
	 * one, so the common case needs no extra configuration yet is still deterministic.
	 */
	static final String DEFAULT_CONTEXT = "colima";

	/**
	 * Constructs a Colima Node that drives the real {@code docker} CLI against Colima's
	 * context. The node id, image and resource limits come from the configuration; the
	 * context is the configured one or {@link #DEFAULT_CONTEXT} when none is set. The
	 * launcher is built as every container Node's is, by {@link NodeConfig#containerLauncher()},
	 * with the context {@link NodeKind#COLIMA} resolves.
	 *
	 * @param parent    the owning group; {@code null} starts no worker thread.
	 * @param maxJobs   maximum queued jobs before shedding to peers.
	 * @param maxPeers  maximum peer connections.
	 * @param config    the typed configuration supplying the id, image, limits and context.
	 */
	public ColimaNode(NodeGroup parent, int maxJobs, int maxPeers, NodeConfig config) {
		super(parent, maxJobs, maxPeers, config);
	}

	/**
	 * Constructs a Colima Node with an explicit {@link ContainerLauncher}, so a test can
	 * substitute a stub that records requests and returns canned output, exactly as a
	 * {@link DockerNode} does.
	 *
	 * @param parent    the owning group; {@code null} starts no worker thread.
	 * @param maxJobs   maximum queued jobs before shedding to peers.
	 * @param maxPeers  maximum peer connections.
	 * @param config    the typed configuration supplying the id, image and resource limits.
	 * @param launcher  the launcher that starts and cancels containers.
	 */
	ColimaNode(NodeGroup parent, int maxJobs, int maxPeers, NodeConfig config,
			ContainerLauncher launcher) {
		super(parent, maxJobs, maxPeers, config, launcher);
	}

	/**
	 * Resolves the {@code docker} context a Colima Node drives: the
	 * {@link NodeConfig#context() configured} context when one is set, otherwise
	 * {@link #DEFAULT_CONTEXT}. The result is never {@code null} or empty, so the Node
	 * always names its context rather than leaving it to the ambient one.
	 *
	 * @param config  the Node's configuration.
	 * @return  the context to target; never {@code null} or empty.
	 */
	static String context(NodeConfig config) {
		String configured = config.context();
		return configured == null || configured.isEmpty() ? DEFAULT_CONTEXT : configured;
	}
}
