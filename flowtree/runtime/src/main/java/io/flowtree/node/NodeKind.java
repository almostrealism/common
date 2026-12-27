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
 * The kind of a {@link Node}: what runtime executes the jobs routed to it, and
 * therefore which {@link Node} subtype a {@link NodeGroup} constructs for a typed
 * {@code nodes.<i>.kind} configuration entry.
 *
 * <p>A node kind is the single point that decides a Node's execution strategy: which
 * {@link Node} subtype runs its jobs. Each constant knows how to
 * {@link #create(NodeGroup, int, int, NodeConfig)} the Node it names, so a runtime that
 * needs a Node of its own is a constant here (returning a {@code Node} subtype that
 * overrides the launch seam) rather than a type switch threaded through
 * {@link NodeGroup}. A container engine that runs the same {@link DockerNode} through a
 * docker-compatible command line is not a kind: it is the {@link ContainerEngine} that
 * builds the Node's {@link ContainerLauncher}. Every container kind has one: a colima
 * Node's is always {@link ContainerEngine#DOCKER}, with the context the kind resolves.</p>
 *
 * <p>The native kind runs jobs in-process on the host the Server runs on, and the
 * account kind runs them as another account of that host, so the host's
 * {@link AutomaticLabel} values (platform, hostname, gpu) describe both. A container
 * kind runs jobs in an image whose platform is a property of that image rather than
 * of the host, so {@link #describesHost()} returns {@code false} for it and the
 * host's automatic labels are not copied onto it.</p>
 *
 * @author  Michael Murray
 * @see NodeConfig
 * @see <a href="../docs/node-relay.md">Node Relay and Job Routing</a>
 */
public enum NodeKind implements KeyedConstant {
	/**
	 * A Node that runs its jobs in-process on the host, using the inherited
	 * {@link Node#launch(io.flowtree.job.Job)} body. This is today's {@code Node}
	 * and the only kind a legacy {@code nodes.initial} configuration produces.
	 */
	NATIVE("native") {
		@Override
		Node create(NodeGroup group, int maxJobs, int maxPeers, NodeConfig config) {
			return new Node(group, config.index(), maxJobs, maxPeers);
		}
	},

	/**
	 * A Node that runs each job in a fresh container of the configured
	 * {@link ContainerEngine} (docker by default), overriding
	 * {@link Node#launch(io.flowtree.job.Job)} to hand the job to a
	 * {@link DockerNode} worker. Its platform is a property of the configured
	 * {@code nodes.<i>.image}, not of the host, so {@link #describesHost()} is
	 * {@code false} and the host's automatic labels are not copied onto it.
	 */
	DOCKER("docker") {
		@Override
		boolean describesHost() {
			return false;
		}

		@Override
		Node create(NodeGroup group, int maxJobs, int maxPeers, NodeConfig config) {
			return new DockerNode(group, maxJobs, maxPeers, config);
		}
	},

	/**
	 * A Node that runs each job in a fresh Colima container, a {@link DockerNode}
	 * specialization that targets Colima's own {@code docker} context so a host that
	 * also runs Docker Desktop reaches the right daemon. Like {@link #DOCKER} its
	 * platform is a property of the configured {@code nodes.<i>.image}, not of the
	 * host, so {@link #describesHost()} is {@code false} and the host's automatic
	 * labels are not copied onto it. Its {@link #dockerContext(NodeConfig) context} is the
	 * configured one or, when none is set, {@link ColimaNode#DEFAULT_CONTEXT}, so a Colima
	 * Node always names its context rather than leaving it to the ambient one.
	 */
	COLIMA("colima") {
		@Override
		boolean describesHost() {
			return false;
		}

		@Override
		String dockerContext(NodeConfig config) {
			String configured = config.context();
			return configured == null || configured.isEmpty() ? ColimaNode.DEFAULT_CONTEXT : configured;
		}

		@Override
		Node create(NodeGroup group, int maxJobs, int maxPeers, NodeConfig config) {
			return new ColimaNode(group, maxJobs, maxPeers, config);
		}
	},

	/**
	 * A Node that runs each job as another account of the host, through an
	 * {@link AccountNode}. The job runs on the host itself, with its platform and GPU,
	 * so this kind describes the host and takes the host's labels as {@link #NATIVE}
	 * does.
	 */
	ACCOUNT("account") {
		@Override
		Node create(NodeGroup group, int maxJobs, int maxPeers, NodeConfig config) {
			return new AccountNode(group, maxJobs, maxPeers, config);
		}
	};

	/**
	 * The label key under which every typed Node advertises its kind, so a job can
	 * require one runtime ({@code node-kind:docker}) where several share a platform.
	 * It is not {@code kind}, which an existing configuration may already use as an
	 * ordinary {@code nodes.<i>.labels.kind} label with a meaning of its own.
	 */
	public static final String LABEL = "node-kind";

	/** The {@code nodes.<i>.kind} value that selects this constant. */
	private final String key;

	/**
	 * @param key  The configuration value that selects this kind.
	 */
	NodeKind(String key) {
		this.key = key;
	}

	/**
	 * Returns the {@code nodes.<i>.kind} value that selects this constant.
	 *
	 * @return  The configuration key; never {@code null}.
	 */
	@Override
	public String key() {
		return key;
	}

	/**
	 * Whether a Node of this kind runs its jobs on the host the Server runs on.
	 * When {@code true}, the host's {@link AutomaticLabel} values describe the Node
	 * and are applied to it unless a configured label already supplies the key.
	 *
	 * @return  {@code true} for host-resident kinds; {@code false} for kinds whose
	 *          jobs run in a separate runtime whose platform is not the host's.
	 */
	boolean describesHost() {
		return true;
	}

	/**
	 * Returns the {@code docker} context the containers of a Node of this kind are run in
	 * when its {@link ContainerEngine} is {@link ContainerEngine#DOCKER}: the
	 * {@link NodeConfig#context() configured} one, or {@code null} for the ambient context.
	 * A kind whose runtime has a context of its own resolves an unconfigured one to it.
	 *
	 * @param config  The typed configuration entry of the Node.
	 * @return  The context, or {@code null} to leave it to the ambient context.
	 */
	String dockerContext(NodeConfig config) {
		return config.context();
	}

	/**
	 * Constructs the {@link Node} this kind names, as a child of the given group.
	 * The Node's id is the {@link NodeConfig#index() index} of the configuration
	 * entry it is built from, so it is read from {@code config} rather than passed
	 * separately.
	 *
	 * @param group     The owning {@link NodeGroup}.
	 * @param maxJobs    Maximum queued jobs before the Node sheds to peers.
	 * @param maxPeers   Maximum peer connections.
	 * @param config     The typed configuration entry this Node is built from.
	 * @return  The constructed Node; never {@code null}.
	 */
	abstract Node create(NodeGroup group, int maxJobs, int maxPeers, NodeConfig config);
}
