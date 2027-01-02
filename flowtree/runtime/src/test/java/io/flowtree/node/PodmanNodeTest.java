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
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Exercises a {@link DockerNode} driven by {@link ContainerEngine#PODMAN}: that the
 * engine is selected only by configuration, the exact command lines of each engine, the
 * refusal of a Node whose limits, input or devices do not work, and the identity its
 * containers report. A shell script stands in for {@code podman}, so nothing here says
 * how a real podman behaves.
 *
 * @author  Michael Murray
 */
public class PodmanNodeTest extends TestSuiteBase {

	/** The value of the option that maps the Server's account to the image's. */
	private static final String USER_MAPPING = "--userns=keep-id:uid=1000,gid=1000";

	/**
	 * Stands in for {@code podman}. It logs each command line, answers {@code ps} from a
	 * file, and answers {@code run} as a check container would: with its input, then
	 * whatever the {@code report} file holds. {@code run} fails when it is given limits
	 * and there is a {@code no-controllers} file, as crun does without delegation.
	 */
	private static final String FAKE_PODMAN = "#!/bin/sh\n"
			+ "dir=$(dirname \"$0\")\n"
			+ "echo \"$*\" >> \"$dir/calls\"\n"
			+ "case \"$3\" in\n"
			+ "ps) cat \"$dir/ps\" 2>/dev/null; exit 0 ;;\n"
			+ "run)\n"
			+ "  case \"$*\" in *--cpus*) if [ -f \"$dir/no-controllers\" ]; then\n"
			+ "    echo 'controller cpu is not available'; exit 126; fi ;; esac\n"
			+ "  [ -f \"$dir/deaf\" ] || cat\n"
			+ "  echo; cat \"$dir/report\" ;;\n"
			+ "esac\n";

	/** Holds the stand-in, its files and the podman service's socket. */
	@Rule
	public final TemporaryFolder folder = new TemporaryFolder();

	/** The stand-in for the {@code podman} executable. */
	private Path podman;

	/** The file standing in for the podman service's socket. */
	private Path socket;

	/** The host environment of a Server that is given keys and a transcript root. */
	private Map<String, String> environment;

	/** Installs the stand-in, reporting enforced limits. */
	@Before
	public void installPodman() throws IOException {
		podman = write("podman", FAKE_PODMAN);
		Assert.assertTrue(podman.toFile().setExecutable(true));
		Path runtime = folder.getRoot().toPath().resolve("run");
		socket = PodmanCliContainerLauncher.serviceSocket(runtime.toString());
		Files.createDirectories(socket.getParent());
		Files.writeString(socket, "");
		environment = Map.of("XDG_RUNTIME_DIR", runtime.toString(),
				DockerNode.SSH_KEY_DIR_ENV, "/keys", DockerNode.TRANSCRIPT_ROOT_ENV, transcripts().toString());
		write("report", "cpu.max=400000\nmemory.max=4294967296\n");
	}

	/** An entry that names no engine, or names docker, gets the docker launcher it always did. */
	@Test(timeout = 10000)
	public void dockerIsTheDefaultEngine() {
		for (String engine : new String[] { null, "docker" }) {
			NodeConfig config = engine == null ? config() : config("engine", engine);
			Assert.assertEquals(ContainerEngine.DOCKER, config.engine());

			ContainerLauncher launcher = new DockerNode(null, 4, 4, config).launcher();
			Assert.assertEquals(DockerCliContainerLauncher.class, launcher.getClass());
		}
	}

	/** Podman is selected by name, in any case, and an engine that does not exist is refused. */
	@Test(timeout = 10000)
	public void podmanIsSelectedByName() {
		Assert.assertEquals(ContainerEngine.PODMAN, config("engine", "Podman").engine());
		assertRejected("Unknown container engine", "engine", "containerd");
	}

	/** Settings a Node's engine or kind would ignore are refused rather than dropped. */
	@Test(timeout = 10000)
	public void settingsTheEngineWouldIgnoreAreRejected() {
		assertRejected("nodes.0.context", "engine", "podman", "context", "remote");
		assertRejected("nodes.0.devices", "devices", "/dev/kfd");
		assertRejected("nodes.0.mounts", "mounts", "/opt/rocm");
		assertRejected("nodes.0.limits", "limits", "optional");
		assertRejected("nodes.0.engine applies only", "kind", "colima", "engine", "podman");
		assertRejected("nodes.0.engine applies only", "kind", "native", "engine", "podman");
	}

	/** Values that are not a device, a path or a limits setting are refused. */
	@Test(timeout = 10000)
	public void malformedPodmanSettingsAreRejected() {
		for (String device : new String[] { "/etc/passwd", "/dev/../etc/passwd", "/dev/kfd:/dev/x:rwm",
				"all", "nvidia.com/gpu", "/dev/" }) {
			assertRejected("nodes.0.devices", "engine", "podman", "devices", device);
		}
		for (String mount : new String[] { "opt/rocm", "/opt/rocm:/x", "/opt/../etc", "/" }) {
			assertRejected("nodes.0.mounts", "engine", "podman", "mounts", mount);
		}
		assertRejected("nodes.0.limits", "engine", "podman", "limits", "none");
	}

	/** The whole docker command line for a request, which only the host name was added to. */
	@Test(timeout = 10000)
	public void dockerCommandLine() {
		NodeConfig config = config();
		Assert.assertEquals(List.of("docker", "run", "--rm", "-i", "--init",
						"--name", "job-1", "--hostname", config.workerHostname(),
						"--cpus", "4", "--memory", "4g", "-e", "TOKEN",
						"-v", "/keys:/home/agent/.ssh:ro",
						"-v", "/transcripts/1:/agent-transcripts", "localhost/agent:test"),
				new DockerCliContainerLauncher().runCommand(jobRequest(config)));
		Assert.assertEquals(List.of("docker", "rm", "-f", "job-1"),
				new DockerCliContainerLauncher().killCommand("job-1"));
	}

	/** The whole podman command line for the same request, without a device. */
	@Test(timeout = 10000)
	public void podmanCommandLine() {
		NodeConfig config = config("engine", "podman");
		List<String> run = launcher(config).runCommand(jobRequest(config));
		String server = run.get(run.lastIndexOf("--label") + 1);

		Assert.assertTrue(server, server.matches(
				"flowtree\\.server=" + ProcessHandle.current().pid() + "-\\d+"));
		Assert.assertEquals(List.of(podman.toString(), "--url", "unix://" + socket,
						"run", "--rm", "-i", "--init",
						"--name", "job-1", "--hostname", config.workerHostname(),
						"--pull=never", "--log-driver=k8s-file", "--passwd=false", USER_MAPPING,
						"--label", "flowtree.node=" + config.workerHostname(), "--label", server,
						"--cpus", "4", "--memory", "4g", "-e", "TOKEN",
						"-v", "/keys:/home/agent/.ssh:ro,z",
						"-v", "/transcripts/1:/agent-transcripts:Z", "localhost/agent:test"),
				run);
		Assert.assertEquals(List.of(podman.toString(), "--url", "unix://" + socket,
				"rm", "-f", "-t", "0", "job-1"), launcher(config).killCommand("job-1"));
	}

	/**
	 * Devices are passed exactly as listed, a device file with the account's groups kept,
	 * and driver paths are mounted read-only without being relabelled. Nothing about the
	 * container's isolation is turned off for them.
	 */
	@Test(timeout = 10000)
	public void devicesArePassedAsAnExplicitList() {
		NodeConfig amd = config("engine", "podman", "devices", "/dev/kfd, /dev/dri/renderD128",
				"mounts", "/opt/rocm");
		List<String> run = launcher(amd).runCommand(jobRequest(amd));
		Assert.assertEquals(List.of("/dev/kfd", "/dev/dri/renderD128"), following("--device", run));
		Assert.assertEquals(List.of("run.oci.keep_original_groups=1"), following("--annotation", run));
		Assert.assertTrue(following("-v", run).contains("/opt/rocm:/opt/rocm:ro"));

		NodeConfig nvidia = config("engine", "podman", "devices", "nvidia.com/gpu=0");
		List<String> cdi = launcher(nvidia).runCommand(jobRequest(nvidia));
		Assert.assertEquals(List.of("nvidia.com/gpu=0"), following("--device", cdi));
		Assert.assertEquals(List.of(), following("--annotation", cdi));

		for (List<String> command : List.of(run, cdi)) {
			Assert.assertTrue(command.stream().noneMatch(argument -> argument.contains("privileged")
					|| argument.contains("security-opt") || argument.contains("cap-add")));
		}
	}

	/**
	 * A Node whose limits are enforced is accepted, on the evidence of one container that
	 * was started with the Node's own options and none of a job's credentials.
	 */
	@Test(timeout = 30000)
	public void aNodeWithEnforcedLimitsIsReady() throws IOException {
		NodeConfig config = config("engine", "podman");
		launcher(config).requireReady();

		List<String> runs = calls("run");
		Assert.assertEquals(1, runs.size());
		Assert.assertTrue(runs.get(0), runs.get(0).contains(USER_MAPPING));
		Assert.assertTrue(runs.get(0), runs.get(0).contains("--cpus 4 --memory 4g"));
		Assert.assertTrue(runs.get(0), runs.get(0).contains(
				"--network none --entrypoint /bin/sh localhost/agent:test -c "));
		Assert.assertFalse(runs.get(0), runs.get(0).contains(" -e "));
	}

	/** A limit that a container does not find itself under is a refusal that says what to do. */
	@Test(timeout = 30000)
	public void aNodeWhoseLimitsAreNotEnforcedIsRefused() throws IOException {
		write("report", "cpu.max=max\nmemory.max=4294967296\n");
		assertRefused(config("engine", "podman"), "cpu.max", "Delegate=cpu", "nodes.0.limits=optional");

		write("report", "cpu.max=400000\nmemory.max=max\n");
		assertRefused(config("engine", "podman"), "memory.max", "Delegate=cpu", "nodes.0.limits=optional");

		write("report", "");
		assertRefused(config("engine", "podman"), "cpu.max", "cgroup v2");

		write("no-controllers", "");
		assertRefused(config("engine", "podman"), "controller cpu is not available", "Delegate=cpu");
	}

	/** A Node without both limits configured is refused before any container is started. */
	@Test(timeout = 30000)
	public void aNodeWithoutConfiguredLimitsIsRefused() throws IOException {
		assertRefused(config("engine", "podman", "cpus", null), "nodes.0.cpus", "nodes.0.limits=optional");
		assertRefused(config("engine", "podman", "memory", null), "nodes.0.memory", "nodes.0.limits=optional");
		Assert.assertEquals(List.of(), calls("run"));
	}

	/** An operator who accepts it gets a Node without limits, and only where they do not work. */
	@Test(timeout = 30000)
	public void limitsAreDroppedOnlyWhenTheOperatorAllowsIt() throws IOException {
		NodeConfig config = config("engine", "podman", "limits", "optional");
		PodmanCliContainerLauncher enforced = launcher(config);
		enforced.requireReady();
		Assert.assertEquals(List.of("4"), following("--cpus", enforced.runCommand(jobRequest(config))));

		write("no-controllers", "");
		PodmanCliContainerLauncher unlimited = launcher(config);
		unlimited.requireReady();
		List<String> run = unlimited.runCommand(jobRequest(config));
		Assert.assertFalse(run.contains("--cpus"));
		Assert.assertFalse(run.contains("--memory"));
	}

	/** Where only one limit takes effect, a Node that may run without limits keeps passing both. */
	@Test(timeout = 30000)
	public void aLimitThatWorksIsKeptWhenTheOtherDoesNot() throws IOException {
		write("report", "cpu.max=400000\nmemory.max=max\n");
		NodeConfig config = config("engine", "podman", "limits", "optional");
		PodmanCliContainerLauncher launcher = launcher(config);
		launcher.requireReady();

		List<String> run = launcher.runCommand(jobRequest(config));
		Assert.assertEquals(List.of("4"), following("--cpus", run));
		Assert.assertEquals(List.of("4g"), following("--memory", run));
	}

	/** A container that fails with and without limits is not reported as a limits problem. */
	@Test(timeout = 30000)
	public void aFailureThatIsNotAboutLimitsIsNotBlamedOnThem() throws IOException {
		write("podman", "#!/bin/sh\necho \"$*\" >> \"$(dirname \"$0\")/calls\"\n"
				+ "[ \"$3\" = run ] || exit 0\necho 'relabel failed'; exit 126\n");
		for (String limits : new String[] { "required", "optional" }) {
			IllegalStateException e = Assert.assertThrows(IllegalStateException.class,
					() -> launcher(config("engine", "podman", "limits", limits)).requireReady());
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("relabel failed"));
			Assert.assertFalse(e.getMessage(), e.getMessage().contains("Delegate="));
		}
	}

	/** The check has a job's mounts, so one podman refuses is found before a job is taken. */
	@Test(timeout = 30000)
	public void theCheckHasAJobsMounts() throws IOException {
		launcher(config("engine", "podman")).requireReady();

		String run = calls("run").get(0);
		Assert.assertTrue(run, run.contains("-v /keys:/home/agent/.ssh:ro,z "));
		Assert.assertTrue(run, run.contains("-v " + transcripts() + "/check-"));
		Assert.assertTrue(run, run.endsWith(" sh /agent-transcripts"));
		Assert.assertEquals("the check's transcript directory is removed", 0,
				transcripts().toFile().list().length);

		write("report", "cpu.max=400000\nmemory.max=4294967296\ninaccessible=/agent-transcripts\n");
		assertRefused(config("engine", "podman"), "cannot write its transcript directory");
	}

	/** An image whose account is not the one the Server's is mapped to is refused. */
	@Test(timeout = 30000)
	public void anImageWithAnotherAccountIsRefused() throws IOException {
		write("report", "user=1001:1001\ncpu.max=400000\nmemory.max=4294967296\n");
		assertRefused(config("engine", "podman"), "localhost/agent:test runs as 1001:1001");

		String id = String.valueOf(PodmanCliContainerLauncher.WORKER_ID);
		String dockerfile = Files.readString(Path.of("agent", "Dockerfile"));
		Assert.assertTrue(dockerfile.contains("groupadd -g " + id + " agent"));
		Assert.assertTrue(dockerfile.contains("useradd -m -u " + id + " -g " + id + " "));
	}

	/** A command that fails, such as one stopping a worker, says so and why. */
	@Test(timeout = 30000)
	public void aFailedCommandIsReportedWithItsOutput() throws IOException {
		PodmanCliContainerLauncher launcher = launcher(config("engine", "podman"));
		Assert.assertEquals("in\n", launcher.execute(List.of("sh", "-c", "cat; echo"), "in",
				ProcessContainerLauncher.COMMAND_TIMEOUT));

		IOException e = Assert.assertThrows(IOException.class,
				() -> launcher.execute(List.of("sh", "-c", "echo reason >&2; exit 3"), "",
						ProcessContainerLauncher.COMMAND_TIMEOUT));
		Assert.assertTrue(e.getMessage(), e.getMessage().contains("exited with 3: reason"));
	}

	/** A container that never sees its standard input could not receive a job. */
	@Test(timeout = 30000)
	public void aNodeWhoseContainersDoNotReceiveInputIsRefused() throws IOException {
		write("deaf", "");
		assertRefused(config("engine", "podman"), "did not receive its standard input");
	}

	/** A device the image's account cannot open is a refusal, even where limits are optional. */
	@Test(timeout = 30000)
	public void aNodeThatCannotOpenItsDeviceIsRefused() throws IOException {
		write("report", "cpu.max=400000\nmemory.max=4294967296\ninaccessible=/dev/kfd\n");
		assertRefused(config("engine", "podman", "devices", "/dev/kfd", "limits", "optional"),
				"cannot open /dev/kfd", "group");
		Assert.assertTrue("the check is given the device to open", calls("run").get(0).endsWith("/dev/kfd"));
	}

	/** Without a podman service there is nothing to run containers with. */
	@Test(timeout = 30000)
	public void aNodeWithoutAPodmanServiceIsRefused() throws IOException {
		NodeConfig config = config("engine", "podman");
		assertRefused(new PodmanCliContainerLauncher(config, podman.toString(), Map.of()), "XDG_RUNTIME_DIR");

		Files.delete(socket);
		assertRefused(config, "podman.socket", "lingering");
	}

	/** The service is found in the account's runtime directory. */
	@Test(timeout = 10000)
	public void theServiceSocketIsInTheRuntimeDirectory() {
		Assert.assertEquals(Path.of("/run/user/1001/podman/podman.sock"),
				PodmanCliContainerLauncher.serviceSocket("/run/user/1001"));
		Assert.assertNull(PodmanCliContainerLauncher.serviceSocket(null));
	}

	/** Containers of a Server that is gone are removed, and those of a running one are kept. */
	@Test(timeout = 30000)
	public void containersLeftByADeadServerAreRemoved() throws IOException {
		ProcessHandle self = ProcessHandle.current();
		long started = self.info().startInstant().orElseThrow().toEpochMilli();
		write("ps", "job-running map[flowtree.server:" + self.pid() + "-" + started + "]\n"
				+ "job-abandoned map[flowtree.server:" + self.pid() + "-1000]\n"
				+ "job-unlabelled map[]\n");
		NodeConfig config = config("engine", "podman");
		launcher(config).requireReady();

		Assert.assertTrue(calls("ps").get(0).contains(
				"--filter label=flowtree.node=" + config.workerHostname() + " "));
		List<String> removals = calls("rm");
		Assert.assertEquals(1, removals.size());
		Assert.assertTrue(removals.get(0), removals.get(0).endsWith("rm -f -t 0 job-abandoned"));
	}

	/** The Nodes of one host report names that differ and that each begin with the host's. */
	@Test(timeout = 10000)
	public void eachContainerNodeReportsItsHostAndItself() {
		Properties p = new Properties();
		for (int i = 0; i < 3; i++) {
			p.setProperty("nodes." + i + ".kind", i == 2 ? "colima" : "docker");
			p.setProperty("nodes." + i + ".image", "localhost/agent:test");
		}
		p.setProperty("nodes.1.engine", "podman");

		String detected = AutomaticLabel.HOSTNAME.detect();
		String host = detected == null ? "host" : detected;
		List<String> names = new ArrayList<>();
		for (NodeConfig config : NodeConfig.parse(p)) {
			String name = config.containerRequest("job", "0", Map.of()).build().hostname();
			Assert.assertTrue(name, name.matches("[A-Za-z0-9][A-Za-z0-9-]{0,62}"));
			Assert.assertTrue(name, name.endsWith("-node-" + config.index()));
			Assert.assertTrue(name, name.startsWith(host.substring(0, Math.min(host.length(), 40))));
			names.add(name);
		}
		Assert.assertEquals(3, names.stream().distinct().count());
	}

	/** A Node advertises its engine beside its kind, which is docker whichever engine it has. */
	@Test(timeout = 10000)
	public void containerNodesAreLabelledWithTheirEngine() {
		Node node = new Node(null, 0, 4, 4);
		config("engine", "podman").applyLabels(node, Map.of());
		Assert.assertEquals("docker", node.getLabels().get(NodeKind.LABEL));
		Assert.assertEquals("podman", node.getLabels().get(ContainerEngine.LABEL));

		Node nativeNode = new Node(null, 0, 4, 4);
		config("kind", "native").applyLabels(nativeNode, Map.of());
		Assert.assertFalse(nativeNode.getLabels().containsKey(ContainerEngine.LABEL));
	}

	/** A full launch through the stand-in delivers the job and returns the container's output. */
	@Test(timeout = 30000)
	public void aJobIsLaunchedThroughPodman() throws Exception {
		NodeConfig config = config("engine", "podman");
		ContainerRequest request = config.containerRequest("job-2", "2", environment)
				.encodedJob("the-job").build();
		ContainerSession session = launcher(config).launch(request);
		Assert.assertEquals("the-job", session.output().readLine());
		Assert.assertEquals(0, session.awaitExit());
	}

	/**
	 * The installer's check names exactly one node list: none, or more than one, is a usage
	 * error rather than a check that silently passes, and a missing file is reported.
	 */
	@Test(timeout = 10000)
	public void theInstallCheckNamesOneNodeList() {
		IllegalArgumentException none = Assert.assertThrows(IllegalArgumentException.class,
				() -> ContainerEngine.main(new String[0]));
		Assert.assertTrue(none.getMessage(), none.getMessage().contains("Usage"));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> ContainerEngine.main(new String[] { "a.properties", "b.properties" }));
		Assert.assertThrows(IOException.class, () -> ContainerEngine.main(new String[] {
				folder.getRoot().toPath().resolve("absent.properties").toString() }));
	}

	/**
	 * The installer's check passes a node list whose container Nodes run on docker, without
	 * touching a daemon, and fails one the Server would refuse to read.
	 */
	@Test(timeout = 10000)
	public void theInstallCheckReadsTheNodeListAsTheServerDoes() throws IOException {
		Path valid = write("valid.properties", "nodes.0.kind=native\n"
				+ "nodes.1.kind=docker\nnodes.1.image=localhost/agent:test\n");
		ContainerEngine.main(new String[] { valid.toString() });

		Path unknown = write("unknown.properties",
				"nodes.0.kind=docker\nnodes.0.image=localhost/agent:test\nnodes.0.engine=containerd\n");
		IllegalArgumentException e = Assert.assertThrows(IllegalArgumentException.class,
				() -> ContainerEngine.main(new String[] { unknown.toString() }));
		Assert.assertTrue(e.getMessage(), e.getMessage().contains("Unknown container engine"));
	}

	/**
	 * The installer's check refuses a docker Node without an image, as the Server does when
	 * it builds that Node, rather than passing a node list the Server will not start.
	 */
	@Test(timeout = 10000)
	public void theInstallCheckRefusesAContainerNodeWithoutAnImage() throws IOException {
		Path imageless = write("imageless.properties", "nodes.0.kind=docker\n");
		IllegalArgumentException e = Assert.assertThrows(IllegalArgumentException.class,
				() -> ContainerEngine.main(new String[] { imageless.toString() }));
		Assert.assertTrue(e.getMessage(), e.getMessage().contains("nodes.0.image"));
	}

	/** Returns a launcher that drives the stand-in. */
	private PodmanCliContainerLauncher launcher(NodeConfig config) {
		return new PodmanCliContainerLauncher(config, podman.toString(), environment);
	}

	/** Returns the transcript root of {@link #environment}. */
	private Path transcripts() {
		return folder.getRoot().toPath().resolve("transcripts");
	}

	/** Returns a request as a job's would be: a credential, the keys and a transcript directory. */
	private static ContainerRequest jobRequest(NodeConfig config) {
		return config.containerRequest("job-1", "1", Map.of(DockerNode.SSH_KEY_DIR_ENV, "/keys",
				DockerNode.TRANSCRIPT_ROOT_ENV, "/transcripts")).env("TOKEN", "secret").build();
	}

	/**
	 * Returns the entry for one docker Node with an image and both limits, changed by the
	 * given settings.
	 *
	 * @param settings  alternating attribute names and values; {@code null} removes one.
	 */
	private static NodeConfig config(String... settings) {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "docker");
		p.setProperty("nodes.0.image", "localhost/agent:test");
		p.setProperty("nodes.0.cpus", "4");
		p.setProperty("nodes.0.memory", "4g");
		for (int i = 0; i < settings.length; i += 2) {
			if (settings[i + 1] == null) {
				p.remove("nodes.0." + settings[i]);
			} else {
				p.setProperty("nodes.0." + settings[i], settings[i + 1]);
			}
		}
		return NodeConfig.parse(p).get(0);
	}

	/** Fails unless an entry with the given settings is rejected with the given message. */
	private static void assertRejected(String message, String... settings) {
		IllegalArgumentException e = Assert.assertThrows(String.join(" ", settings),
				IllegalArgumentException.class, () -> config(settings));
		Assert.assertTrue(e.getMessage(), e.getMessage().contains(message));
	}

	/** Fails unless the Node is refused with a message holding every one of the given parts. */
	private void assertRefused(NodeConfig config, String... parts) {
		assertRefused(launcher(config), parts);
	}

	/** Fails unless the launcher refuses with a message holding every one of the given parts. */
	private static void assertRefused(PodmanCliContainerLauncher launcher, String... parts) {
		IllegalStateException e = Assert.assertThrows(IllegalStateException.class, launcher::requireReady);
		for (String part : parts) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(part));
		}
	}

	/** Returns the arguments that follow each occurrence of an option. */
	private static List<String> following(String option, List<String> command) {
		List<String> values = new ArrayList<>();
		for (int i = 0; i < command.size() - 1; i++) {
			if (command.get(i).equals(option)) values.add(command.get(i + 1));
		}
		return values;
	}

	/** Returns the command lines the stand-in was given for a subcommand. */
	private List<String> calls(String subcommand) throws IOException {
		Path calls = folder.getRoot().toPath().resolve("calls");
		if (!Files.exists(calls)) return List.of();
		return Files.readAllLines(calls, StandardCharsets.UTF_8).stream()
				.filter(call -> call.contains(".sock " + subcommand + " ")).toList();
	}

	/** Writes a file beside the stand-in. */
	private Path write(String name, String content) throws IOException {
		return Files.writeString(folder.getRoot().toPath().resolve(name), content);
	}
}
