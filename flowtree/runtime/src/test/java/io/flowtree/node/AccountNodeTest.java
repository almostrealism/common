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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * Tests for {@link AccountNode} and {@link AccountProcessLauncher}: the account kind
 * builds an account Node that describes the host, the job is handed to the launcher once
 * with the forwarded environment and no container description, a non-zero worker exit
 * fails the job, a cancellation stops the running worker, and the {@code sudo}
 * invocations run the account worker script as the configured account with the
 * environment named but never valued on the command line.
 *
 * @author  Michael Murray
 */
public class AccountNodeTest extends TestSuiteBase {

	/** The installed worker script path the tests configure. */
	private static final String SCRIPT = "/Users/worker/flowtree-agent/bin/account-worker.sh";

	/** A configuration entry for an account Node running as {@code agent1}. */
	private static NodeConfig accountConfig() {
		return new NodeConfig(0, NodeKind.ACCOUNT, Map.of("account", "agent1"),
				null, null, null, null, "agent1");
	}

	/** The account kind is parsed from a typed node list along with its account. */
	@Test(timeout = 10000)
	public void parsesTheAccountKind() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "account");
		p.setProperty("nodes.0.account", "agent2");
		p.setProperty("nodes.0.labels.account", "agent2");

		List<NodeConfig> configs = NodeConfig.parse(p);

		Assert.assertEquals(1, configs.size());
		Assert.assertEquals(NodeKind.ACCOUNT, configs.get(0).kind());
		Assert.assertEquals("agent2", configs.get(0).account());
		Assert.assertTrue("the account kind runs on the host, so it takes the host labels",
				NodeKind.ACCOUNT.describesHost());
	}

	/** An account attribute without a matching kind is reported rather than dropped. */
	@Test(timeout = 10000)
	public void accountWithoutKindIsRejected() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "native");
		p.setProperty("nodes.1.account", "agent1");

		try {
			NodeConfig.parse(p);
			Assert.fail("an account for an index with no kind must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("1"));
		}
	}

	/** An account Node needs an account to run as. */
	@Test(timeout = 10000)
	public void missingAccountIsRejected() {
		NodeConfig noAccount = new NodeConfig(0, NodeKind.ACCOUNT, Map.of(),
				null, null, null, null, null);
		try {
			new AccountNode(null, 4, 4, noAccount, Map.of(AccountNode.WORKER_SCRIPT_ENV, SCRIPT));
			Assert.fail("an account Node without an account must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("account"));
		}
	}

	/** An account Node needs the installed worker script the host launcher names. */
	@Test(timeout = 10000)
	public void missingWorkerScriptIsRejected() {
		try {
			new AccountNode(null, 4, 4, accountConfig(), Map.of());
			Assert.fail("an account Node without a worker script must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains(AccountNode.WORKER_SCRIPT_ENV));
		}
	}

	/** The production constructor wires a sudo launcher for the configured account. */
	@Test(timeout = 10000)
	public void productionConstructorDrivesSudo() {
		AccountNode node = new AccountNode(null, 4, 4, accountConfig(),
				Map.of(AccountNode.WORKER_SCRIPT_ENV, SCRIPT));

		Assert.assertEquals("agent1", node.account());
		Assert.assertTrue("the launcher runs the worker through sudo",
				node.launcher() instanceof AccountProcessLauncher);
	}

	/**
	 * The job is encoded once into a request carrying the forwarded environment and no
	 * container image, mounts or transcript directory.
	 */
	@Test(timeout = 10000)
	public void encodesJobOnceWithTheForwardedEnvironment() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(
				StubContainerSession.completing(0, null));
		AccountNode node = new AccountNode(null, 4, 4, accountConfig(), launcher,
				Map.of("CLAUDE_CODE_OAUTH_TOKEN", "secret", "FLOWTREE_WORKING_DIR", "/Users/worker/ws",
						WorkerProcessNode.JVM_OPTS_ENV, "-Xmx3g"));
		StubContainerJob job = new StubContainerJob("task-account");

		node.launch(job);

		Assert.assertEquals("the job is launched exactly once", 1, launcher.requests.size());
		ContainerRequest request = launcher.requests.get(0);
		Assert.assertEquals(job.toWire(), request.encodedJob());
		Assert.assertNull("an account worker runs no image", request.image());
		Assert.assertNull("an account worker has no transcript mount", request.transcriptHostDir());
		Assert.assertTrue(request.readOnlyMounts().isEmpty());
		Assert.assertEquals("secret", request.env().get("CLAUDE_CODE_OAUTH_TOKEN"));
		Assert.assertEquals("-Xmx3g", request.env().get(WorkerProcessNode.WORKER_JVM_OPTS_ENV));
		Assert.assertFalse("the Server's own workspace is not the account's",
				request.env().containsKey("FLOWTREE_WORKING_DIR"));
		Assert.assertTrue("the future is completed", job.getCompletableFuture().isDone());
	}

	/** A non-zero worker exit is thrown, so the worker loop records the job as failed. */
	@Test(timeout = 10000)
	public void nonZeroWorkerExitFailsTheJob() {
		StubContainerLauncher launcher = new StubContainerLauncher(
				StubContainerSession.completing(70, null));
		AccountNode node = new AccountNode(null, 4, 4, accountConfig(), launcher, Map.of());

		try {
			node.launch(new StubContainerJob("task-fail"));
			Assert.fail("a non-zero worker exit must propagate as a failure");
		} catch (Exception expected) {
			Assert.assertTrue(expected.getMessage().contains("70"));
		}
	}

	/** Cancelling a task stops the worker that is still running it. */
	@Test(timeout = 10000)
	public void sendKillStopsTheRunningWorker() throws Exception {
		StubContainerSession session = StubContainerSession.blockingExit(0, null);
		StubContainerLauncher launcher = new StubContainerLauncher(session);
		AccountNode node = new AccountNode(null, 4, 4, accountConfig(), launcher, Map.of());

		Thread runner = new Thread(() -> {
			try {
				node.launch(new StubContainerJob("task-cancel"));
			} catch (Exception e) {
				// The launch completes normally once the exit gate is released.
			}
		});
		runner.start();

		Assert.assertTrue("the launch reaches the worker wait",
				session.reachedExit.await(5, TimeUnit.SECONDS));
		node.sendKill("task-cancel", 0);
		session.exitGate.countDown();
		runner.join(5000);

		Assert.assertTrue("the running worker is stopped",
				launcher.killed.contains(launcher.requests.get(0).name()));
	}

	/**
	 * The run invocation is sudo into the account, keeping the forwarded variables by
	 * name only, then the worker script's run mode with the worker name.
	 */
	@Test(timeout = 10000)
	public void runCommandSudoesIntoTheAccount() {
		ContainerRequest request = new ContainerRequest.Builder("flowtree-job-x-1", null)
				.env("CLAUDE_CODE_OAUTH_TOKEN", "secret")
				.env("FLOWTREE_ROOT_HOST", "controller")
				.encodedJob("payload")
				.build();

		List<String> run = new AccountProcessLauncher("agent1", SCRIPT).runCommand(request);

		Assert.assertEquals(List.of("/usr/bin/sudo", "-n", "-H", "-u", "agent1",
				"--preserve-env=CLAUDE_CODE_OAUTH_TOKEN,FLOWTREE_ROOT_HOST", "--",
				SCRIPT, "run", "flowtree-job-x-1"), run);
		Assert.assertFalse("a credential value never appears on the command line",
				String.join(" ", run).contains("secret"));
	}

	/**
	 * With nothing to forward, the run invocation names no {@code --preserve-env} at all,
	 * rather than an empty list sudo would reject.
	 */
	@Test(timeout = 10000)
	public void runCommandWithoutForwardedEnvironmentPreservesNothing() {
		ContainerRequest request = new ContainerRequest.Builder("flowtree-job-z-3", null)
				.encodedJob("payload")
				.build();

		List<String> run = new AccountProcessLauncher("agent0", SCRIPT).runCommand(request);

		Assert.assertEquals(List.of("/usr/bin/sudo", "-n", "-H", "-u", "agent0", "--",
				SCRIPT, "run", "flowtree-job-z-3"), run);
	}

	/** The kill invocation runs the script's kill mode as the same account. */
	@Test(timeout = 10000)
	public void killCommandStopsAsTheAccount() {
		List<String> kill = new AccountProcessLauncher("agent2", SCRIPT)
				.killCommand("flowtree-job-y-2");

		Assert.assertEquals(List.of("/usr/bin/sudo", "-n", "-H", "-u", "agent2", "--",
				SCRIPT, "kill", "flowtree-job-y-2"), kill);
	}
}
