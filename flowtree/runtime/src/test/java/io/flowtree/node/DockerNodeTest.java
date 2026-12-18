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

import io.flowtree.jobs.CodingAgentJobOutput;
import io.flowtree.jobs.CodingAgentJobWorker;
import io.flowtree.jobs.ContainerWorkerResult;
import org.almostrealism.io.JobOutput;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Exercises {@link DockerNode} with a stub {@link ContainerLauncher}, so the Node's
 * contracts are proven without a real container runtime: the dequeued job is encoded
 * once and handed to the launcher, a per-job transcript directory keeps containers
 * isolated, a non-zero container exit is mapped onto the job's failure path, the
 * worker's output is forwarded to the job's own consumer, and a cancellation kills the
 * running task's container.
 *
 * @author  Michael Murray
 */
public class DockerNodeTest extends TestSuiteBase {

	/** A configuration entry for a Docker Node carrying an image and resource limits. */
	private static NodeConfig dockerConfig() {
		return new NodeConfig(0, NodeKind.DOCKER, Map.of("platform", "linux"),
				"flowtree/agent:test", "4", "4g", null);
	}

	/** The job encoded for the launcher matches the dequeued job, exactly once. */
	@Test(timeout = 10000)
	public void encodesJobOnceIntoTheRequest() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);
		StubContainerJob job = new StubContainerJob("task-encode");

		node.launch(job);

		Assert.assertEquals("the job is launched exactly once", 1, launcher.requests.size());
		ContainerRequest request = launcher.requests.get(0);
		Assert.assertEquals("the request carries the encoded job", job.toWire(),
				request.encodedJob());
		Assert.assertEquals("the worker image comes from the config", "flowtree/agent:test",
				request.image());
		List<String> run = new DockerCliContainerLauncher().runCommand(request);
		Assert.assertFalse("the container runs the image's own entrypoint, which is the worker",
				run.contains("--entrypoint"));
		Assert.assertEquals("the container-local root is passed to the worker",
				CodingAgentJobWorker.DEFAULT_CONTAINER_ROOT,
				request.env().get(CodingAgentJobWorker.CONTAINER_ROOT_ENV));
	}

	/** Each job gets a distinct container name and a distinct writable transcript dir. */
	@Test(timeout = 10000)
	public void eachJobGetsAnIsolatedTranscriptDirectory() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		node.launch(new StubContainerJob("task-a"));
		node.launch(new StubContainerJob("task-b"));

		ContainerRequest a = launcher.requests.get(0);
		ContainerRequest b = launcher.requests.get(1);

		Assert.assertNotEquals("distinct container names", a.name(), b.name());
		Assert.assertNotEquals("distinct transcript directories",
				a.transcriptHostDir(), b.transcriptHostDir());
		Assert.assertEquals("transcripts mount at the sanctioned path",
				DockerNode.TRANSCRIPT_MOUNT, a.transcriptMountPath());
		Assert.assertTrue("no shared writable mount beyond the transcript directory",
				a.readOnlyMounts().isEmpty());
	}

	/** A non-zero container exit is thrown, so the worker loop records the job as failed. */
	@Test(timeout = 10000)
	public void nonZeroContainerExitFailsTheJob() {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(3, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		try {
			node.launch(new StubContainerJob("task-fail"));
			Assert.fail("a non-zero container exit must propagate as a failure");
		} catch (Exception expected) {
			Assert.assertTrue("the failure names the exit status",
					expected.getMessage().contains("3"));
		}
	}

	/** A zero exit does not fail the job, and the worker output reaches the job's consumer. */
	@Test(timeout = 10000)
	public void forwardsWorkerOutputToTheJobConsumer() throws Exception {
		ContainerWorkerResult result = new ContainerWorkerResult(
				new CodingAgentJobOutput("task-ok", "", "the agent output", "session-1", 0));
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, result.encodeLine()));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		StubContainerJob job = new StubContainerJob("task-ok");
		AtomicReference<JobOutput> received = new AtomicReference<>();
		job.setOutputConsumer(received::set);

		node.launch(job);

		Assert.assertNotNull("the job's output consumer is fired", received.get());
		Assert.assertEquals("the forwarded output carries the agent text",
				"the agent output", received.get().getOutput());
		Assert.assertEquals("the forwarded output is tagged with the task id",
				"task-ok", received.get().getTaskId());
	}

	/** Cancelling a task kills the container that is still running it. */
	@Test(timeout = 10000)
	public void sendKillKillsTheRunningContainer() throws Exception {
		StubContainerSession session = StubContainerSession.blockingExit(0, null);
		StubContainerLauncher launcher = new StubContainerLauncher(session);
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);
		StubContainerJob job = new StubContainerJob("task-cancel");

		Thread runner = new Thread(() -> {
			try {
				node.launch(job);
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

	/** Two concurrent jobs sharing one task id get distinct containers and transcripts. */
	@Test(timeout = 10000)
	public void jobsSharingATaskIdGetDistinctContainers() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		node.launch(new StubContainerJob("task-shared"));
		node.launch(new StubContainerJob("task-shared"));

		ContainerRequest first = launcher.requests.get(0);
		ContainerRequest second = launcher.requests.get(1);
		Assert.assertNotEquals("a shared task id must not share a container name",
				first.name(), second.name());
		Assert.assertNotEquals("a shared task id must not share a transcript directory",
				first.transcriptHostDir(), second.transcriptHostDir());
	}

	/** Task ids that sanitize to the same text still get distinct containers. */
	@Test(timeout = 10000)
	public void sanitizationCollisionsGetDistinctContainers() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		node.launch(new StubContainerJob("a/b"));
		node.launch(new StubContainerJob("a?b"));

		ContainerRequest first = launcher.requests.get(0);
		ContainerRequest second = launcher.requests.get(1);
		Assert.assertNotEquals("distinct container names", first.name(), second.name());
		Assert.assertNotEquals("distinct transcript directories",
				first.transcriptHostDir(), second.transcriptHostDir());
	}

	/**
	 * A cancellation that arrives while the container is starting still kills it, and the
	 * launch returns normally rather than throwing — cancellation is terminal, not a
	 * retryable failure.
	 */
	@Test(timeout = 10000)
	public void sendKillDuringStartupKillsTheContainer() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);
		launcher.onLaunch = () -> node.sendKill("task-starting", 0);

		StubContainerJob job = new StubContainerJob("task-starting");
		node.launch(job);

		Assert.assertTrue("a cancelled launch completes its future rather than hanging",
				job.getCompletableFuture().isDone());

		String name = launcher.requests.get(0).name();
		Assert.assertTrue("the container is killed again once it has started",
				launcher.killed.stream().filter(name::equals).count() >= 2);
	}

	/**
	 * The container runs the image's own entrypoint, which is the per-job worker, so the
	 * image's startup checks run for every job; nothing overrides it, and an init process
	 * reaps the agent's orphaned helpers.
	 */
	@Test(timeout = 10000)
	public void containerRunsTheImageEntrypoint() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);
		node.launch(new StubContainerJob("task-entrypoint"));

		List<String> run = new DockerCliContainerLauncher().runCommand(launcher.requests.get(0));
		int image = run.indexOf("flowtree/agent:test");

		Assert.assertFalse("the image entrypoint is not overridden", run.contains("--entrypoint"));
		Assert.assertTrue("the image is named", image > 0);
		Assert.assertEquals("the image is the last argument, so its entrypoint runs unchanged",
				run.size() - 1, image);
		Assert.assertTrue("an init process reaps orphaned helpers",
				run.indexOf("--init") > 0 && run.indexOf("--init") < image);
		Assert.assertTrue("the container's input stays open for the encoded job",
				run.indexOf("-i") > 0 && run.indexOf("-i") < image);
	}

	/**
	 * Forwarded environment values reach the container by name only: the values travel
	 * in the docker process's environment, never in its argument list, where any account
	 * on the host could read a credential from the process table.
	 */
	@Test(timeout = 10000)
	public void forwardedValuesStayOutOfTheArgumentList() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		Map<String, String> environment = Map.of("CLAUDE_CODE_OAUTH_TOKEN", "secret-token",
				"GIT_USER_NAME", "Agent");
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher, environment);
		node.launch(new StubContainerJob("task-secret"));

		ContainerRequest request = launcher.requests.get(0);
		Assert.assertEquals("the agent credential is forwarded", "secret-token",
				request.env().get("CLAUDE_CODE_OAUTH_TOKEN"));
		Assert.assertEquals("the git identity is forwarded", "Agent",
				request.env().get("GIT_USER_NAME"));

		List<String> run = new DockerCliContainerLauncher().runCommand(request);
		Assert.assertTrue("the credential is named for the container",
				run.contains("CLAUDE_CODE_OAUTH_TOKEN"));
		Assert.assertTrue("no argument carries the credential's value",
				run.stream().noneMatch(arg -> arg.contains("secret-token")));
	}

	/**
	 * The host's SSH keys, which are not serialized with the job, reach the container as
	 * a read-only mount, so the transcript directory stays the only writable one.
	 */
	@Test(timeout = 10000)
	public void sshKeysAreMountedReadOnly() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher,
				Map.of(DockerNode.SSH_KEY_DIR_ENV, "/host/ssh"));
		node.launch(new StubContainerJob("task-ssh"));

		ContainerRequest request = launcher.requests.get(0);
		Assert.assertEquals("the key directory is mounted where the agent user reads it",
				DockerNode.SSH_KEY_MOUNT, request.readOnlyMounts().get("/host/ssh"));
		List<String> run = new DockerCliContainerLauncher().runCommand(request);
		Assert.assertTrue("the key mount is read-only",
				run.contains("/host/ssh:" + DockerNode.SSH_KEY_MOUNT + ":ro"));
	}

	/** The controller's address is forwarded from the host environment into the container. */
	@Test(timeout = 10000)
	public void forwardsTheControllerAddress() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		Map<String, String> environment = Map.of("FLOWTREE_ROOT_HOST", "controller.example",
				"FLOWTREE_ROOT_PORT", "7766", "UNRELATED_SECRET", "do-not-forward");
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher, environment);

		node.launch(new StubContainerJob("task-env"));

		Map<String, String> env = launcher.requests.get(0).env();
		Assert.assertEquals("controller.example", env.get("FLOWTREE_ROOT_HOST"));
		Assert.assertEquals("7766", env.get("FLOWTREE_ROOT_PORT"));
		Assert.assertFalse("only the controller address is forwarded",
				env.containsKey("UNRELATED_SECRET"));
	}

	/**
	 * The agent's JVM options reach the worker under the name the worker image reads,
	 * while the host's own Maven options never cross into the container.
	 */
	@Test(timeout = 10000)
	public void agentJvmOptionsBecomeTheWorkersJvmOptions() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		Map<String, String> environment = Map.of(DockerNode.JVM_OPTS_ENV, "-Xmx6g -XX:+UseG1GC",
				DockerNode.WORKER_JVM_OPTS_ENV, "-Xmx512m-host-maven");
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher, environment);

		node.launch(new StubContainerJob("task-jvm"));

		Map<String, String> env = launcher.requests.get(0).env();
		Assert.assertEquals("the agent JVM options size the worker", "-Xmx6g -XX:+UseG1GC",
				env.get(DockerNode.WORKER_JVM_OPTS_ENV));
		Assert.assertFalse("the host-side name itself is not forwarded",
				env.containsKey(DockerNode.JVM_OPTS_ENV));
	}

	/** Without agent JVM options, the worker keeps its image default and no value is forwarded. */
	@Test(timeout = 10000)
	public void absentOrEmptyAgentJvmOptionsForwardNothing() throws Exception {
		for (Map<String, String> environment : List.of(
				Map.<String, String>of(DockerNode.WORKER_JVM_OPTS_ENV, "-Xmx512m-host-maven"),
				Map.of(DockerNode.JVM_OPTS_ENV, ""))) {
			StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
			DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher, environment);

			node.launch(new StubContainerJob("task-jvm-default"));

			Assert.assertFalse("no JVM options are forwarded for " + environment,
					launcher.requests.get(0).env().containsKey(DockerNode.WORKER_JVM_OPTS_ENV));
		}
	}

	/** The forwarded output keeps the coding-agent metadata the worker captured. */
	@Test(timeout = 10000)
	public void forwardedOutputKeepsCodingAgentMetadata() throws Exception {
		ContainerWorkerResult result = new ContainerWorkerResult(
				new CodingAgentJobOutput("task-meta", "the prompt", "the agent output", "session-9", 2));
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, result.encodeLine()));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		StubContainerJob job = new StubContainerJob("task-meta");
		AtomicReference<JobOutput> received = new AtomicReference<>();
		job.setOutputConsumer(received::set);
		node.launch(job);

		Assert.assertTrue("the forwarded output is a coding-agent output",
				received.get() instanceof CodingAgentJobOutput);
		CodingAgentJobOutput output = (CodingAgentJobOutput) received.get();
		Assert.assertEquals("task-meta", output.getTaskId());
		Assert.assertEquals("the prompt", output.getPrompt());
		Assert.assertEquals("session-9", output.getSessionId());
		Assert.assertEquals(2, output.getExitCode());
		Assert.assertEquals("the agent output", output.getOutput());
	}

	/** A successful container run completes the host-side job's completion future. */
	@Test(timeout = 10000)
	public void completesTheJobFutureOnSuccess() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		StubContainerJob job = new StubContainerJob("task-future-ok");
		node.launch(job);

		Assert.assertTrue("the host-side job future is completed after a successful run",
				job.getCompletableFuture().isDone());
		Assert.assertFalse("the future completes normally, not exceptionally",
				job.getCompletableFuture().isCompletedExceptionally());
	}

	/** A failed container run still completes the host-side job's completion future. */
	@Test(timeout = 10000)
	public void completesTheJobFutureOnFailure() {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(5, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		StubContainerJob job = new StubContainerJob("task-future-fail");
		try {
			node.launch(job);
			Assert.fail("a non-zero container exit must propagate as a failure");
		} catch (Exception expected) {
			// The failure is signalled by the throw; the future is still completed below.
		}

		Assert.assertTrue("the host-side job future is completed even after a failed run",
				job.getCompletableFuture().isDone());
	}

	/** A job that cannot be encoded still completes its future and never reaches the launcher. */
	@Test(timeout = 10000)
	public void completesTheJobFutureWhenEncodingFails() {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		StubContainerJob job = new StubContainerJob("task-encode-fail")
				.failingToEncode(new IllegalStateException("cannot encode"));
		try {
			node.launch(job);
			Assert.fail("an encoding failure must propagate");
		} catch (Exception expected) {
			// The failure propagates; the future is still completed below.
		}

		Assert.assertTrue("the host-side job future is completed even when encoding fails",
				job.getCompletableFuture().isDone());
		Assert.assertTrue("no container is started when the job cannot be encoded",
				launcher.requests.isEmpty());
	}

	/**
	 * A launch registered after a kill for its task has been delivered is cancelled: it
	 * starts no container and returns normally, so the inherited worker loop does not
	 * retry it.
	 */
	@Test(timeout = 10000)
	public void aLaunchRegisteredAfterAKillIsCancelled() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		node.sendKill("task-late", 0);

		StubContainerJob job = new StubContainerJob("task-late");
		node.launch(job);

		Assert.assertTrue("the cancelled launch never starts a container",
				launcher.requests.isEmpty());
		Assert.assertTrue("a cancelled launch completes its future rather than hanging",
				job.getCompletableFuture().isDone());
		Assert.assertFalse("a cancelled launch completes normally, not exceptionally",
				job.getCompletableFuture().isCompletedExceptionally());
	}

	/** The container's output reader is closed once its output has been consumed. */
	@Test(timeout = 10000)
	public void closesTheContainerOutputReader() throws Exception {
		StubContainerSession session = StubContainerSession.completing(0, null);
		StubContainerLauncher launcher = new StubContainerLauncher(session);
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		node.launch(new StubContainerJob("task-reader"));

		Assert.assertTrue("the container output reader is closed after it is consumed",
				session.outputClosed.get());
	}

	/** The host transcript root is read from the deployment's transcript variable. */
	@Test(timeout = 10000)
	public void resolvesTranscriptRootFromDeploymentVariable() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		Map<String, String> environment = Map.of("TRANSCRIPT_DIR_HOST", "/host/transcripts");
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher, environment);

		node.launch(new StubContainerJob("task-transcript"));

		Assert.assertTrue("the per-job transcript dir sits under the configured root",
				launcher.requests.get(0).transcriptHostDir().startsWith("/host/transcripts/"));
	}

	/** The real launcher pre-creates the per-launch transcript directory before docker runs. */
	@Test(timeout = 10000)
	public void launcherCreatesTheTranscriptDirectory() throws Exception {
		Path root = Files.createTempDirectory("docker-node-transcript");
		Path transcript = root.resolve("task-launch-nonce");
		Assert.assertFalse("the transcript directory does not exist yet",
				Files.exists(transcript));

		ContainerRequest request = new ContainerRequest.Builder("flowtree-job-x", "flowtree/agent:test")
				.transcript(transcript.toString(), DockerNode.TRANSCRIPT_MOUNT)
				.encodedJob("payload")
				.build();

		new DockerCliContainerLauncher().prepareTranscriptDirectory(request);

		Assert.assertTrue("the launcher creates the transcript directory before mounting it",
				Files.isDirectory(transcript));
	}

	/**
	 * A cancelled task returns normally even though its killed container exits non-zero,
	 * so the inherited worker loop never routes it through {@code addFailedJob}. Were the
	 * cancellation thrown as a failure, failed-job retention would requeue the sticky-
	 * cancelled task and cancel it again on every retry, forever.
	 */
	@Test(timeout = 10000)
	public void cancellationIsTerminalRatherThanAFailure() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(137, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);
		launcher.onLaunch = () -> node.sendKill("task-terminal", 0);

		StubContainerJob job = new StubContainerJob("task-terminal");
		node.launch(job);

		Assert.assertTrue("a cancelled launch completes its future",
				job.getCompletableFuture().isDone());
		Assert.assertFalse("a cancelled launch completes normally, not exceptionally",
				job.getCompletableFuture().isCompletedExceptionally());
	}

	/** With no transcript variable set, the per-job dir sits under a user-writable root. */
	@Test(timeout = 10000)
	public void defaultsToAUserWritableTranscriptRoot() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher, Map.of());

		node.launch(new StubContainerJob("task-default-root"));

		String transcriptDir = launcher.requests.get(0).transcriptHostDir();
		Assert.assertTrue("the default transcript root is under the user's home",
				transcriptDir.startsWith(System.getProperty("user.home")));
		Assert.assertFalse("the default transcript root is not the unwritable filesystem root",
				transcriptDir.startsWith("/agent-transcripts"));
	}

	/** A missing image is reported at construction rather than failing opaquely later. */
	@Test(timeout = 10000)
	public void requiresAnImage() {
		NodeConfig noImage = new NodeConfig(0, NodeKind.DOCKER, Map.of(), null, null, null, null);
		try {
			new DockerNode(null, 4, 4, noImage, new StubContainerLauncher(StubContainerSession.completing(0, null)));
			Assert.fail("a docker node without an image must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue("the message names the missing image key",
					expected.getMessage().contains("image"));
		}
	}

	/**
	 * A container that exits zero although its encoded job was never delivered has not
	 * run the job, so the launch fails rather than reporting success.
	 */
	@Test(timeout = 10000)
	public void undeliveredJobFailsTheLaunchEvenOnAZeroExit() {
		StubContainerSession session = StubContainerSession.completing(0, null)
				.failingDelivery(new IOException("Broken pipe"));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), new StubContainerLauncher(session));
		StubContainerJob job = new StubContainerJob("task-undelivered");

		try {
			node.launch(job);
			Assert.fail("an undelivered job must not be reported as a successful run");
		} catch (Exception expected) {
			Assert.assertTrue("the failure is the delivery failure",
					expected.getMessage().contains("Broken pipe"));
		}
		Assert.assertTrue("the future is still completed", job.getCompletableFuture().isDone());
	}

	/**
	 * A delivery failure caused by a cancellation removing the container is terminal like
	 * every other cancelled launch, so it is not routed onto the retry path.
	 */
	@Test(timeout = 10000)
	public void undeliveredJobUnderCancellationIsTerminal() throws Exception {
		StubContainerSession session = StubContainerSession.completing(0, null)
				.failingDelivery(new IOException("Broken pipe"));
		StubContainerLauncher launcher = new StubContainerLauncher(session);
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);
		launcher.onLaunch = () -> node.sendKill("task-undelivered-cancel", 0);
		StubContainerJob job = new StubContainerJob("task-undelivered-cancel");

		node.launch(job);

		Assert.assertTrue("the cancelled container is killed",
				launcher.killed.contains(session.name()));
		Assert.assertFalse("the future completes normally",
				job.getCompletableFuture().isCompletedExceptionally());
	}

	/**
	 * An output read that fails while the container is still running stops the container
	 * before the failure propagates, so the Node never forgets a live worker.
	 */
	@Test(timeout = 10000)
	public void outputReadFailureKillsTheRunningContainer() {
		StubContainerSession session = StubContainerSession.blockingExit(0, null)
				.failingRead(new IOException("Stream closed"));
		StubContainerLauncher launcher = new StubContainerLauncher(session);
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);
		StubContainerJob job = new StubContainerJob("task-read-failure");

		try {
			node.launch(job);
			Assert.fail("an output read failure must propagate as a failure");
		} catch (Exception expected) {
			Assert.assertEquals("the failure is the read failure", "Stream closed",
					expected.getMessage());
		}
		Assert.assertEquals("the still-running container is killed exactly once",
				List.of(session.name()), launcher.killed);
		Assert.assertEquals("the exit is never awaited after the read failed",
				1, session.reachedExit.getCount());
		Assert.assertTrue("the future is still completed", job.getCompletableFuture().isDone());
	}

	/**
	 * An interrupted wait for the container's exit stops the container before the
	 * interruption propagates.
	 */
	@Test(timeout = 10000)
	public void interruptedExitWaitKillsTheRunningContainer() throws Exception {
		StubContainerSession session = StubContainerSession.blockingExit(0, null);
		StubContainerLauncher launcher = new StubContainerLauncher(session);
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);
		StubContainerJob job = new StubContainerJob("task-interrupted");
		AtomicReference<Exception> thrown = new AtomicReference<>();

		Thread runner = new Thread(() -> {
			try {
				node.launch(job);
			} catch (Exception e) {
				thrown.set(e);
			}
		});
		runner.start();
		Assert.assertTrue("the launch reaches the container wait",
				session.reachedExit.await(5, TimeUnit.SECONDS));

		runner.interrupt();
		runner.join(5000);

		Assert.assertTrue("the interruption propagates",
				thrown.get() instanceof InterruptedException);
		Assert.assertEquals("the container is killed exactly once",
				List.of(session.name()), launcher.killed);
		Assert.assertTrue("the future is still completed", job.getCompletableFuture().isDone());
	}

	/** A container that finishes normally is never killed. */
	@Test(timeout = 10000)
	public void completedContainerIsNotKilled() throws Exception {
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, null));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);

		node.launch(new StubContainerJob("task-clean"));

		Assert.assertTrue("a finished container is not killed", launcher.killed.isEmpty());
	}

	/**
	 * A failure of the host output sink after the container finished is not a container
	 * failure: the launch returns normally, so completed work is never retried.
	 */
	@Test(timeout = 10000)
	public void outputConsumerFailureDoesNotFailTheLaunch() throws Exception {
		ContainerWorkerResult result = new ContainerWorkerResult(
				new CodingAgentJobOutput("task-sink", "", "done", "session-2", 0));
		StubContainerLauncher launcher = new StubContainerLauncher(StubContainerSession.completing(0, result.encodeLine()));
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig(), launcher);
		StubContainerJob job = new StubContainerJob("task-sink");
		AtomicReference<JobOutput> received = new AtomicReference<>();
		job.setOutputConsumer(output -> {
			received.set(output);
			throw new IllegalStateException("sink unavailable");
		});

		node.launch(job);

		Assert.assertEquals("the consumer was offered the output", "done",
				received.get().getOutput());
		Assert.assertTrue("the future is completed", job.getCompletableFuture().isDone());
	}

	/** The launcher writes the encoded job verbatim to the container input and closes it. */
	@Test(timeout = 10000)
	public void launcherFeedsTheEncodedJobVerbatim() throws Exception {
		ContainerRequest request = feedRequest("job::id:=task \n");
		AtomicBoolean closed = new AtomicBoolean(false);
		ByteArrayOutputStream stdin = new ByteArrayOutputStream() {
			@Override
			public void close() throws IOException {
				closed.set(true);
				super.close();
			}
		};
		AtomicBoolean failed = new AtomicBoolean(false);

		new DockerCliContainerLauncher().feedInput(request, stdin, () -> failed.set(true))
				.get(5, TimeUnit.SECONDS);

		Assert.assertEquals("the payload is written byte for byte", "job::id:=task \n",
				stdin.toString(StandardCharsets.UTF_8));
		Assert.assertTrue("the input is closed so the worker sees end of input", closed.get());
		Assert.assertFalse("a delivered payload does not remove the container", failed.get());
	}

	/** A failed input write removes the container and fails the delivery future. */
	@Test(timeout = 10000)
	public void launcherRemovesTheContainerWhenTheInputCannotBeWritten() throws Exception {
		ContainerRequest request = feedRequest("payload");
		OutputStream broken = new OutputStream() {
			@Override
			public void write(int b) throws IOException {
				throw new IOException("Broken pipe");
			}
		};
		CountDownLatch removed = new CountDownLatch(1);

		CompletableFuture<Void> delivered = new DockerCliContainerLauncher()
				.feedInput(request, broken, removed::countDown);

		Assert.assertTrue("the container is removed", removed.await(5, TimeUnit.SECONDS));
		try {
			delivered.get(5, TimeUnit.SECONDS);
			Assert.fail("an undelivered payload must fail the delivery future");
		} catch (ExecutionException expected) {
			Assert.assertEquals("Broken pipe", expected.getCause().getMessage());
		}
	}

	/**
	 * The public {@link DockerNode#DockerNode(io.flowtree.node.NodeGroup, int, int, NodeConfig)}
	 * constructor — the path {@link NodeKind#DOCKER} takes — forwards the configured
	 * {@code nodes.<i>.context} into the launcher it builds, so an ordinary Docker Node on a
	 * host with more than one daemon still targets the daemon the configuration names. The
	 * stub-launcher behaviour tests inject their own launcher and the command tests build the
	 * launcher directly, so without this the production constructor could drop the context to
	 * {@code null} and route containers to the ambient daemon while the whole suite stayed green.
	 */
	@Test(timeout = 10000)
	public void productionConstructorForwardsTheConfiguredContextToTheLauncher() {
		NodeConfig config = new NodeConfig(0, NodeKind.DOCKER, Map.of("platform", "linux"),
				"flowtree/agent:test", "4", "4g", "remote-daemon");
		DockerNode node = new DockerNode(null, 4, 4, config);

		Assert.assertTrue("the production constructor builds a docker CLI launcher",
				node.launcher() instanceof DockerCliContainerLauncher);

		List<String> run = ((DockerCliContainerLauncher) node.launcher())
				.runCommand(feedRequest("payload"));
		Assert.assertEquals("the context flag precedes the subcommand", "--context", run.get(1));
		Assert.assertEquals("the configured context reaches the launcher", "remote-daemon",
				run.get(2));
	}

	/**
	 * With no configured context the public constructor leaves the launcher on the ambient
	 * context, so an ordinary Docker Node behaves exactly as it did before contexts were
	 * configurable.
	 */
	@Test(timeout = 10000)
	public void productionConstructorLeavesTheLauncherAmbientWhenNoContextIsConfigured() {
		DockerNode node = new DockerNode(null, 4, 4, dockerConfig());

		Assert.assertTrue("the production constructor builds a docker CLI launcher",
				node.launcher() instanceof DockerCliContainerLauncher);

		List<String> run = ((DockerCliContainerLauncher) node.launcher())
				.runCommand(feedRequest("payload"));
		Assert.assertEquals("no context flag is emitted for the ambient context", "run",
				run.get(1));
		Assert.assertFalse("the ambient invocation names no context", run.contains("--context"));
	}

	/**
	 * @param encodedJob  the payload to feed.
	 * @return  a request carrying the payload, for exercising the launcher's input feed.
	 */
	private static ContainerRequest feedRequest(String encodedJob) {
		return new ContainerRequest.Builder("flowtree-job-feed", "flowtree/agent:test")
				.encodedJob(encodedJob)
				.build();
	}
}
