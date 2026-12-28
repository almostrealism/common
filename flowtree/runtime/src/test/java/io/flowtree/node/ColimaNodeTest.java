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
import java.util.concurrent.TimeUnit;

/**
 * Exercises {@link ColimaNode} with the same stub {@link ContainerLauncher} the
 * {@link DockerNodeTest} uses, parameterized over Colima's {@code docker} context.
 * Because a Colima Node shares the Stage&nbsp;2 launch seam, worker, streaming,
 * cancellation and isolation with {@link DockerNode} by inheritance, these tests prove
 * the shared contracts still hold for the Colima kind — the job is launched once, a
 * mismatched-label job is refused (so it relays rather than runs), a non-zero container
 * exit fails the job, and a cancellation kills the running container — and then prove
 * the one behaviour Colima adds: the {@code docker} invocation targets the configured
 * context deterministically, so a host that also runs Docker Desktop never sends a
 * Colima Node's container to the wrong daemon.
 *
 * @author  Michael Murray
 */
public class ColimaNodeTest extends TestSuiteBase {

	/** A configuration entry for a Colima Node with an image but no explicit context. */
	private static NodeConfig colimaConfig() {
		return new NodeConfig(0, NodeKind.COLIMA, Map.of("platform", "linux"),
				"flowtree/agent:test", "4", "4g", null);
	}

	/** A minimal container request the context tests inspect the resulting invocation of. */
	private static ContainerRequest contextRequest() {
		return new ContainerRequest.Builder("flowtree-job-ctx", "flowtree/agent:test")
				.encodedJob("payload")
				.build();
	}

	/** The Colima kind builds a {@link ColimaNode}, sharing the Docker Node's seam. */
	@Test(timeout = 10000)
	public void colimaKindBuildsAColimaNode() {
		Node node = NodeKind.COLIMA.create(null, 4, 4, colimaConfig());

		Assert.assertTrue("the colima kind builds a ColimaNode", node instanceof ColimaNode);
		Assert.assertTrue("a ColimaNode is a DockerNode, sharing its seam",
				node instanceof DockerNode);
		Assert.assertFalse("a container kind does not describe the host",
				NodeKind.COLIMA.describesHost());
	}

	/** The dequeued job is encoded once and handed to the launcher, as for a Docker Node. */
	@Test(timeout = 10000)
	public void encodesJobOnceIntoTheRequest() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(
				StubContainerSession.completing(0, null));
		ColimaNode node = new ColimaNode(null, 4, 4, colimaConfig(), launcher);
		StubContainerJob job = new StubContainerJob("task-encode");

		node.launch(job);

		Assert.assertEquals("the job is launched exactly once", 1, launcher.requests.size());
		ContainerRequest request = launcher.requests.get(0);
		Assert.assertEquals("the request carries the encoded job", job.toWire(),
				request.encodedJob());
		Assert.assertEquals("the worker image comes from the config", "flowtree/agent:test",
				request.image());
		List<String> run = new DockerCliContainerLauncher(ColimaNode.DEFAULT_CONTEXT)
				.runCommand(request);
		Assert.assertFalse("the container runs the image's own entrypoint, which is the worker",
				run.contains("--entrypoint"));
	}

	/**
	 * A job whose required labels the Node does not satisfy is refused, so the worker
	 * relays it rather than running it in the wrong environment.
	 */
	@Test(timeout = 10000)
	public void mismatchedLabelsAreRefused() {
		ColimaNode node = new ColimaNode(null, 4, 4, colimaConfig(),
				new StubContainerLauncher(StubContainerSession.completing(0, null)));
		colimaConfig().applyLabels(node, Map.of());

		Assert.assertTrue("a matching-platform job is accepted",
				node.satisfies(Map.of("platform", "linux")));
		Assert.assertFalse("a mismatched-platform job is refused so it relays",
				node.satisfies(Map.of("platform", "macos")));
	}

	/** A non-zero container exit is thrown, so the worker loop records the job as failed. */
	@Test(timeout = 10000)
	public void nonZeroContainerExitFailsTheJob() {
		StubContainerLauncher launcher = new StubContainerLauncher(
				StubContainerSession.completing(3, null));
		ColimaNode node = new ColimaNode(null, 4, 4, colimaConfig(), launcher);

		try {
			node.launch(new StubContainerJob("task-fail"));
			Assert.fail("a non-zero container exit must propagate as a failure");
		} catch (Exception expected) {
			Assert.assertTrue("the failure names the exit status",
					expected.getMessage().contains("3"));
		}
	}

	/** Cancelling a task kills the container that is still running it. */
	@Test(timeout = 10000)
	public void sendKillKillsTheRunningContainer() throws Exception {
		StubContainerSession session = StubContainerSession.blockingExit(0, null);
		StubContainerLauncher launcher = new StubContainerLauncher(session);
		ColimaNode node = new ColimaNode(null, 4, 4, colimaConfig(), launcher);

		Thread runner = new Thread(() -> {
			try {
				node.launch(new StubContainerJob("task-cancel"));
			} catch (Exception e) {
				// The launch completes normally once the exit gate is released.
			}
		});
		runner.start();

		Assert.assertTrue("the launch reaches the container wait",
				session.reachedExit.await(5, TimeUnit.SECONDS));

		node.sendKill("task-cancel", 0);

		Assert.assertTrue("the running task's container is killed",
				launcher.killed.contains(session.name()));

		session.exitGate.countDown();
		runner.join(5000);
	}

	/** With no configured context, a Colima Node targets Colima's own default context. */
	@Test(timeout = 10000)
	public void defaultsToColimaContext() {
		Assert.assertEquals("a Colima Node with no configured context targets colima",
				ColimaNode.DEFAULT_CONTEXT, NodeKind.COLIMA.dockerContext(colimaConfig()));
	}

	/**
	 * An empty configured context (a {@code nodes.<i>.context=} line with no value) is
	 * treated as unset, so the Node still names Colima's default rather than passing an
	 * empty {@code --context} or falling back to the ambient daemon.
	 */
	@Test(timeout = 10000)
	public void emptyConfiguredContextFallsBackToTheDefault() {
		NodeConfig config = new NodeConfig(0, NodeKind.COLIMA, Map.of("platform", "linux"),
				"flowtree/agent:test", null, null, "");

		Assert.assertEquals("an empty context resolves to colima", ColimaNode.DEFAULT_CONTEXT,
				NodeKind.COLIMA.dockerContext(config));
	}

	/** A configured context overrides Colima's default, for a non-standard profile name. */
	@Test(timeout = 10000)
	public void configuredContextOverridesTheDefault() {
		NodeConfig config = new NodeConfig(0, NodeKind.COLIMA, Map.of("platform", "linux"),
				"flowtree/agent:test", null, null, "colima-gpu");

		Assert.assertEquals("the configured context is used verbatim", "colima-gpu",
				NodeKind.COLIMA.dockerContext(config));
	}

	/**
	 * The launcher's {@code docker} invocation names the configured context as a global
	 * flag before the subcommand, so it targets a specific daemon rather than the ambient
	 * one. This is what keeps a Colima Node off a co-installed Docker Desktop daemon.
	 */
	@Test(timeout = 10000)
	public void launcherInvocationTargetsTheConfiguredContext() {
		List<String> run = new DockerCliContainerLauncher(ColimaNode.DEFAULT_CONTEXT)
				.runCommand(contextRequest());

		Assert.assertEquals("the invocation begins with the docker executable", "docker",
				run.get(0));
		Assert.assertEquals("the context flag precedes the subcommand", "--context",
				run.get(1));
		Assert.assertEquals("the configured context is named", ColimaNode.DEFAULT_CONTEXT,
				run.get(2));
		Assert.assertEquals("the subcommand follows the global context flag", "run",
				run.get(3));
	}

	/**
	 * The ambient context is left to {@code docker} when none is configured, so the
	 * default launcher behaves exactly as it did before contexts were configurable.
	 */
	@Test(timeout = 10000)
	public void noContextLeavesTheInvocationUnflagged() {
		List<String> run = new DockerCliContainerLauncher().runCommand(contextRequest());

		Assert.assertEquals("the invocation begins with the docker executable", "docker",
				run.get(0));
		Assert.assertEquals("no context flag is emitted for the ambient context", "run",
				run.get(1));
		Assert.assertFalse("the ambient invocation names no context",
				run.contains("--context"));
	}

	/**
	 * Cancellation names the configured context too, so a Colima Node's {@code docker rm}
	 * removes the container on Colima's daemon rather than the ambient one. Without this a
	 * cancelled job would leak a running container on a host that also runs Docker Desktop.
	 */
	@Test(timeout = 10000)
	public void killInvocationTargetsTheConfiguredContext() {
		List<String> kill = new DockerCliContainerLauncher(ColimaNode.DEFAULT_CONTEXT)
				.killCommand("flowtree-job-ctx");

		Assert.assertEquals("the invocation begins with the docker executable", "docker",
				kill.get(0));
		Assert.assertEquals("the context flag precedes the subcommand", "--context",
				kill.get(1));
		Assert.assertEquals("the configured context is named", ColimaNode.DEFAULT_CONTEXT,
				kill.get(2));
		Assert.assertEquals("the subcommand follows the global context flag", "rm",
				kill.get(3));
		Assert.assertEquals("the force flag removes a running container", "-f",
				kill.get(4));
		Assert.assertEquals("the named container is removed", "flowtree-job-ctx",
				kill.get(5));
	}

	/**
	 * The ambient context is left to {@code docker} on cancellation when none is
	 * configured, so the default launcher's {@code rm} behaves exactly as it did before
	 * contexts were configurable.
	 */
	@Test(timeout = 10000)
	public void killWithoutContextLeavesTheInvocationUnflagged() {
		List<String> kill = new DockerCliContainerLauncher().killCommand("flowtree-job-noctx");

		Assert.assertEquals("the invocation begins with the docker executable", "docker",
				kill.get(0));
		Assert.assertEquals("no context flag is emitted for the ambient context", "rm",
				kill.get(1));
		Assert.assertFalse("the ambient invocation names no context",
				kill.contains("--context"));
		Assert.assertEquals("the named container is removed", "flowtree-job-noctx",
				kill.get(3));
	}

	/**
	 * The production constructor — the path {@link NodeKind#COLIMA} takes — wires the
	 * resolved context into the launcher it builds, so a configured context reaches every
	 * {@code docker} invocation. The stub-launcher behaviour tests inject their own launcher
	 * and the command tests build the launcher directly, so without this the production
	 * constructor could drop the context to {@code null} and route containers to the ambient
	 * daemon while the whole suite stayed green.
	 */
	@Test(timeout = 10000)
	public void productionConstructorWiresConfiguredContextIntoTheLauncher() {
		NodeConfig config = new NodeConfig(0, NodeKind.COLIMA, Map.of("platform", "linux"),
				"flowtree/agent:test", null, null, "colima-gpu");
		ColimaNode node = new ColimaNode(null, 4, 4, config);

		Assert.assertTrue("the production constructor builds a docker CLI launcher",
				node.launcher() instanceof DockerCliContainerLauncher);

		List<String> run = ((DockerCliContainerLauncher) node.launcher())
				.runCommand(contextRequest());
		Assert.assertEquals("the context flag precedes the subcommand", "--context", run.get(1));
		Assert.assertEquals("the configured context reaches the launcher", "colima-gpu",
				run.get(2));
	}

	/**
	 * With no configured context the production constructor still names Colima's default
	 * context on the launcher it builds, so the common case targets Colima's daemon
	 * deterministically without any extra configuration.
	 */
	@Test(timeout = 10000)
	public void productionConstructorDefaultsTheLauncherToColimaContext() {
		ColimaNode node = new ColimaNode(null, 4, 4, colimaConfig());

		Assert.assertTrue("the production constructor builds a docker CLI launcher",
				node.launcher() instanceof DockerCliContainerLauncher);

		List<String> run = ((DockerCliContainerLauncher) node.launcher())
				.runCommand(contextRequest());
		Assert.assertEquals("the context flag precedes the subcommand", "--context", run.get(1));
		Assert.assertEquals("the default colima context reaches the launcher",
				ColimaNode.DEFAULT_CONTEXT, run.get(2));
	}

	/**
	 * A Colima Node's launcher is chosen as every container Node's is, by its configuration's
	 * {@link ContainerEngine}, which is docker and resolves Colima's context; a Docker Node
	 * with the same configuration keeps the ambient context.
	 */
	@Test(timeout = 10000)
	public void theEngineBuildsTheColimaLauncher() {
		NodeConfig colima = colimaConfig();
		Assert.assertEquals("a Colima Node drives the docker CLI", ContainerEngine.DOCKER, colima.engine());

		List<String> run = ((DockerCliContainerLauncher) colima.containerLauncher())
				.runCommand(contextRequest());
		Assert.assertEquals("the engine names Colima's context", List.of("docker", "--context",
				ColimaNode.DEFAULT_CONTEXT), run.subList(0, 3));

		NodeConfig docker = new NodeConfig(0, NodeKind.DOCKER, Map.of("platform", "linux"),
				"flowtree/agent:test", null, null, null);
		List<String> ambient = ((DockerCliContainerLauncher) docker.containerLauncher())
				.runCommand(contextRequest());
		Assert.assertFalse("a docker Node keeps the ambient context", ambient.contains("--context"));
	}
}
