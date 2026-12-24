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

import java.util.Map;

/**
 * A {@link WorkerProcessNode} that runs each job as another account of the host the
 * Server runs on. Where a native {@link Node} runs its jobs inside the Server's process,
 * as the Server's own account, an account Node starts one {@code CodingAgentJobWorker}
 * per job as the configured {@code nodes.<i>.account}, through
 * {@link AccountProcessLauncher}. One Server can therefore spread its host capacity over
 * several accounts, each with its own home directory, workspace, credentials store and
 * tool configuration, so the jobs of one account cannot read or disturb another's files.
 *
 * <p>The job still runs on the host — with the host's platform, its GPU and its tools —
 * so {@link NodeKind#ACCOUNT} describes the host and takes the host's labels, as a native
 * Node does. The worker's workspace is the account's own: the account worker script
 * places it under the account's home directory, so no workspace root is passed from the
 * Server, whose own working directory the account cannot write.</p>
 *
 * <p>The account worker script is read from {@link #WORKER_SCRIPT_ENV}, which the host
 * launcher sets to the copy installed beside the Server's JARs. Both must be readable by
 * every configured account, and the Server's account must hold a sudoers grant to run the
 * script as each of them.</p>
 *
 * @author  Michael Murray
 * @see AccountProcessLauncher
 * @see NodeKind#ACCOUNT
 */
public class AccountNode extends WorkerProcessNode {

	/** The environment variable naming the installed account worker script. */
	static final String WORKER_SCRIPT_ENV = "FLOWTREE_ACCOUNT_WORKER";

	/** The account each job runs as; never {@code null} or empty. */
	private final String account;

	/**
	 * Constructs an account Node that runs its jobs through {@code sudo} with the
	 * account worker script the host environment names.
	 *
	 * @param parent    the owning group; {@code null} starts no worker thread.
	 * @param maxJobs   maximum queued jobs before shedding to peers.
	 * @param maxPeers  maximum peer connections.
	 * @param config    the typed configuration supplying the id and the account.
	 */
	public AccountNode(NodeGroup parent, int maxJobs, int maxPeers, NodeConfig config) {
		this(parent, maxJobs, maxPeers, config, System.getenv());
	}

	/**
	 * Constructs an account Node whose launcher is built from the given host environment.
	 *
	 * @param parent       the owning group; {@code null} starts no worker thread.
	 * @param maxJobs      maximum queued jobs before shedding to peers.
	 * @param maxPeers     maximum peer connections.
	 * @param config       the typed configuration supplying the id and the account.
	 * @param environment  the host environment naming the worker script and the
	 *                     forwarded values.
	 */
	AccountNode(NodeGroup parent, int maxJobs, int maxPeers, NodeConfig config,
			Map<String, String> environment) {
		this(parent, maxJobs, maxPeers, config,
				new AccountProcessLauncher(requireAccount(config), requireWorkerScript(environment)),
				environment);
	}

	/**
	 * Constructs an account Node with an explicit {@link ContainerLauncher}, so a test can
	 * substitute a stub that records requests and returns canned output.
	 *
	 * @param parent       the owning group; {@code null} starts no worker thread.
	 * @param maxJobs      maximum queued jobs before shedding to peers.
	 * @param maxPeers     maximum peer connections.
	 * @param config       the typed configuration supplying the id and the account.
	 * @param launcher     the launcher that starts and stops the workers.
	 * @param environment  the host environment the forwarded values are read from.
	 */
	AccountNode(NodeGroup parent, int maxJobs, int maxPeers, NodeConfig config,
			ContainerLauncher launcher, Map<String, String> environment) {
		super(parent, config.index(), maxJobs, maxPeers, launcher, environment);
		this.account = requireAccount(config);
	}

	/**
	 * Returns the account this Node runs its jobs as.
	 *
	 * @return  the account name; never {@code null}.
	 */
	public String account() {
		return account;
	}

	/**
	 * Builds the request for one job: the worker name, the forwarded environment and the
	 * encoded job. It names no image, mounts and transcript directory, because the worker
	 * runs directly on the host in the account's own home.
	 *
	 * @param j           the job to run.
	 * @param workerName  the unique worker name.
	 * @param launchId    the per-launch identifier; unused, the name already carries it.
	 * @return  the worker request.
	 */
	@Override
	protected ContainerRequest buildRequest(Job j, String workerName, String launchId) {
		ContainerRequest.Builder builder = new ContainerRequest.Builder(workerName, null);
		forwardedEnv().forEach(builder::env);
		return builder.encodedJob(j.toWire()).build();
	}

	/**
	 * Returns the account a configuration entry names.
	 *
	 * @param config  the typed configuration entry.
	 * @return  the configured account.
	 * @throws IllegalArgumentException  If the entry names no account.
	 */
	private static String requireAccount(NodeConfig config) {
		String account = config.account();
		if (account == null || account.isEmpty()) {
			throw new IllegalArgumentException("An account node requires a nodes."
					+ config.index() + ".account; none was configured");
		}
		return account;
	}

	/**
	 * Returns the account worker script the host environment names.
	 *
	 * @param environment  the host environment.
	 * @return  the script path.
	 * @throws IllegalArgumentException  If the environment names no script.
	 */
	private static String requireWorkerScript(Map<String, String> environment) {
		String script = environment.get(WORKER_SCRIPT_ENV);
		if (script == null || script.isEmpty()) {
			throw new IllegalArgumentException("An account node requires " + WORKER_SCRIPT_ENV
					+ " to name the installed account-worker.sh; the host launcher sets it");
		}
		return script;
	}
}
