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

package io.flowtree.cli;

import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the static command-parsing and dispatch surface of
 * {@link FlowTreeCliServer}: {@link FlowTreeCliServer#parseCommand(String)},
 * the {@link FlowTreeCliServer#runCommand(String, PrintStream, LinkedHashMap)}
 * dispatcher, custom {@link FlowTreeCliServer.Command} registration, and the
 * singleton accessor {@link FlowTreeCliServer#getCurrentInstance()}.
 *
 * <p>These exercise only the branches that are reachable without a running
 * {@link io.flowtree.node.Client} or network server: argument validation,
 * reflective help, and the dispatch of commands whose handlers either return
 * early or operate against collaborators that are {@code null} in a unit-test
 * JVM. Branches that require a live client, the Jython interpreter, or
 * {@code System.exit} are intentionally not driven here.</p>
 */
public class FlowTreeCliServerTest extends TestSuiteBase {

	/**
	 * Servers constructed during a test, closed after it so the bound socket and
	 * the process-wide {@link FlowTreeCliServer#getCurrentInstance()} do not leak
	 * into subsequent tests in the same JVM.
	 */
	private final List<FlowTreeCliServer> servers = new ArrayList<>();

	/**
	 * Constructs a {@link FlowTreeCliServer} on an ephemeral port and records it
	 * for teardown. Port {@code 0} lets the OS assign a free port so the test
	 * never collides with a fixed port or a concurrent run.
	 *
	 * @return the newly constructed server, already published as the current instance
	 * @throws IOException if the server socket cannot be bound
	 */
	private FlowTreeCliServer newServer() throws IOException {
		FlowTreeCliServer server = new FlowTreeCliServer("http://localhost/", 4, 0);
		servers.add(server);
		return server;
	}

	/**
	 * Closes every server constructed by the finished test, releasing its socket
	 * and clearing the global current-instance pointer.
	 */
	@After
	public void closeServers() {
		for (FlowTreeCliServer server : servers) {
			server.close();
		}
		servers.clear();
	}

	/**
	 * {@link FlowTreeCliServer#parseCommand(String)} drops the leading verb and
	 * splits the remainder on single spaces.
	 */
	@Test(timeout = 30000)
	public void parseCommandSplitsArgumentsAfterVerb() {
		assertArrayEquals(new String[] {"0", "com.example.Foo"},
				FlowTreeCliServer.parseCommand("::sendtask 0 com.example.Foo"));
		assertArrayEquals(new String[] {"single"},
				FlowTreeCliServer.parseCommand("cmd single"));
	}

	/**
	 * With no space in the input, {@link FlowTreeCliServer#parseCommand(String)}
	 * returns the whole token as the single element (it never yields an empty
	 * array), so a handler guarded by {@code length <= 0} always proceeds.
	 */
	@Test(timeout = 30000)
	public void parseCommandWithoutSpaceReturnsWholeToken() {
		assertArrayEquals(new String[] {"::peers"},
				FlowTreeCliServer.parseCommand("::peers"));
	}

	/**
	 * {@code ::help sendtask} is dispatched to the help handler and returns the
	 * sendtask usage text.
	 */
	@Test(timeout = 30000)
	public void runCommandDispatchesHelp() {
		String out = FlowTreeCliServer.runCommand("::help sendtask", null);
		assertTrue(out, out.startsWith("sendtask <host index>"));
		assertTrue(out, out.contains("Using -1 for host index sends the task to localhost."));
	}

	/**
	 * {@code ::classhelp} reflectively instantiates the named class; a class that
	 * does not implement {@link org.almostrealism.util.Help} yields the
	 * no-help message rather than throwing.
	 */
	@Test(timeout = 30000)
	public void runCommandClassHelpForNonHelpClass() {
		assertEquals("java.lang.Object does not provide help.",
				FlowTreeCliServer.runCommand("::classhelp java.lang.Object", null));
	}

	/**
	 * {@code ::confighelp server.port} returns the documentation for that key, and
	 * an unknown key returns the explicit unknown-parameter message.
	 */
	@Test(timeout = 30000)
	public void runCommandConfigHelpPerKey() {
		String port = FlowTreeCliServer.runCommand("::confighelp server.port", null);
		assertTrue(port, port.contains("The port that the NodeGroup server accepts connections on."));
		assertTrue(port, port.contains("Default: 6767"));

		assertEquals("Unknown parameter.",
				FlowTreeCliServer.runCommand("::confighelp no.such.key", null));
	}

	/**
	 * {@code ::sendtask} with only a verb reports the missing class name, and with
	 * a peer and a class that is not a {@link io.flowtree.job.JobFactory} reports
	 * the type mismatch — both before any client is consulted.
	 */
	@Test(timeout = 30000)
	public void runCommandSendTaskArgumentValidation() {
		assertEquals("Please specify class name.",
				FlowTreeCliServer.runCommand("::sendtask", null));
		assertEquals("java.lang.Object is not a JobFactory.",
				FlowTreeCliServer.runCommand("::sendtask 0 java.lang.Object", null));
	}

	/**
	 * A registered custom {@link FlowTreeCliServer.Command} is matched by its
	 * leading token and invoked with the full command string, in preference to
	 * the Jython fallback.
	 */
	@Test(timeout = 30000)
	public void runCommandDispatchesRegisteredCustomCommand() {
		LinkedHashMap commands = new LinkedHashMap();
		String[] captured = new String[1];
		commands.put("mycmd", (FlowTreeCliServer.Command) (command, out) -> {
			captured[0] = command;
			return "custom-result";
		});

		assertEquals("custom-result",
				FlowTreeCliServer.runCommand("mycmd some args", null, commands));
		assertEquals("mycmd some args", captured[0]);
	}

	/**
	 * Constructing a {@link FlowTreeCliServer} publishes it as the current
	 * instance; a {@code ::render} command then uses that instance's
	 * configuration to start a render thread, and the instance-level
	 * {@link FlowTreeCliServer#runCommand(String)} routes through the same static
	 * dispatcher. An ephemeral port ({@code 0}) is used so the test never
	 * collides with a fixed port.
	 */
	@Test(timeout = 30000)
	public void currentInstanceDrivesDispatch() throws Exception {
		FlowTreeCliServer server = newServer();
		assertSame(server, FlowTreeCliServer.getCurrentInstance());

		String out = FlowTreeCliServer.runCommand("::render scene.xml", null);
		assertTrue(out, out.startsWith("Started render thread:"));

		assertEquals("No help info.", server.runCommand("::help"));

		assertFalse("received messages are left for other listeners",
				server.recievedMessage(null, 0));
	}

	/**
	 * A command registered through the public {@link FlowTreeCliServer#register}
	 * API is dispatched by the instance {@link FlowTreeCliServer#runCommand(String)},
	 * which must forward its own command registry rather than a {@code null} map.
	 * This exercises the instance-to-registry wiring end to end, so a regression
	 * that drops the registry on the instance dispatch path would fail here.
	 */
	@Test(timeout = 30000)
	public void registeredCommandDispatchedThroughInstance() throws Exception {
		FlowTreeCliServer server = newServer();

		String[] captured = new String[1];
		server.register("mycmd", (command, out) -> {
			captured[0] = command;
			return "instance-custom-result";
		});

		assertEquals("instance-custom-result", server.runCommand("mycmd some args"));
		assertEquals("mycmd some args", captured[0]);
	}

	/**
	 * The instance is published as the current singleton only once it is fully
	 * constructed: by the time {@link FlowTreeCliServer#getCurrentInstance()}
	 * returns it, its server socket is bound (so {@link FlowTreeCliServer#getPort()}
	 * reports the OS-assigned port) and its configuration drives dispatch. This
	 * guards against republishing the escape of {@code this} from the constructor,
	 * where a concurrent reader could have observed the instance before its socket
	 * and configuration were assigned.
	 */
	@Test(timeout = 30000)
	public void publishedCurrentInstanceIsFullyInitialized() throws Exception {
		FlowTreeCliServer server = newServer();

		FlowTreeCliServer published = FlowTreeCliServer.getCurrentInstance();
		assertSame(server, published);
		assertTrue("published instance must have a bound socket", published.getPort() > 0);

		String out = FlowTreeCliServer.runCommand("::render scene.xml", null);
		assertTrue(out, out.startsWith("Started render thread:"));
	}

	/**
	 * {@link FlowTreeCliServer#close()} clears the process-wide current instance
	 * when it is the server being closed, so a shared JVM does not retain a stale
	 * pointer to a server whose socket has been released.
	 */
	@Test(timeout = 30000)
	public void closeClearsCurrentInstance() throws Exception {
		FlowTreeCliServer server = newServer();
		assertSame(server, FlowTreeCliServer.getCurrentInstance());

		server.close();
		assertNull(FlowTreeCliServer.getCurrentInstance());
	}

	/**
	 * Closing a server that is no longer the current instance leaves the current
	 * pointer on the newer server, and closing an already-closed server is a
	 * harmless no-op that still does not disturb the current instance.
	 */
	@Test(timeout = 30000)
	public void closeOfSupersededServerKeepsCurrentInstance() throws Exception {
		FlowTreeCliServer older = newServer();
		FlowTreeCliServer newer = newServer();
		assertSame(newer, FlowTreeCliServer.getCurrentInstance());

		older.close();
		assertSame(newer, FlowTreeCliServer.getCurrentInstance());

		older.close();
		assertSame(newer, FlowTreeCliServer.getCurrentInstance());
	}

	/**
	 * {@link FlowTreeCliServer#close()} ends a terminal session that is in
	 * progress: with a client connected and the {@link FlowTreeCliServer#run()}
	 * thread blocked waiting for its next command, closing the server must close
	 * the active connection and let the run loop terminate promptly, rather than
	 * leaving the thread alive until the three-minute idle timeout.
	 */
	@Test(timeout = 30000)
	public void closeTerminatesActiveSession() throws Exception {
		FlowTreeCliServer server = newServer();
		Thread runner = new Thread(server, "cli-server-close-test");
		runner.setDaemon(true);
		runner.start();

		try (Socket client = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
			InputStream in = client.getInputStream();
			String prompt = "[----]> ";
			StringBuilder received = new StringBuilder();
			while (!received.toString().endsWith(prompt)) {
				int b = in.read();
				assertTrue("connection ended before the prompt: " + received, b >= 0);
				received.append((char) b);
			}
			assertEquals("Welcome to FlowTree.io\n" + prompt, received.toString());

			server.close();
			runner.join(10000);
			assertFalse("run loop should exit once the server is closed", runner.isAlive());
		}
	}

	/**
	 * When a numeric argument cannot be parsed, the dispatcher's
	 * {@link NumberFormatException} handler converts it to a stable error message
	 * rather than propagating the exception. This is reached before any client is
	 * consulted, since the parse happens first.
	 */
	@Test(timeout = 30000)
	public void runCommandReportsNumberParseFailure() {
		assertEquals("An error occurred while parsing a number.",
				FlowTreeCliServer.runCommand("::inputrate notanumber", null));
		assertEquals("An error occurred while parsing a number.",
				FlowTreeCliServer.runCommand("::parating notanumber", null));
	}

	/**
	 * {@code ::date} returns the current date rendered by {@link java.util.Date},
	 * which always ends in a four-digit year.
	 */
	@Test(timeout = 30000)
	public void runCommandDateEndsWithYear() {
		String out = FlowTreeCliServer.runCommand("::date", null);
		String year = out.substring(out.length() - 4);
		assertTrue(out, Integer.parseInt(year) >= 2024);
	}

	/**
	 * The dispatcher routes each resource command to its handler, which reports no
	 * running {@link io.flowtree.fs.ResourceDistributionTask} in a unit-test JVM.
	 * This exercises the {@code ::ls}/{@code ::mkdir}/{@code ::rmdir}/{@code ::rm}
	 * branches of the dispatcher itself, not just the handlers in isolation. The
	 * {@code ::rm} branch requires the trailing space to match, so the regression
	 * where {@code ::rm} is mistaken for another verb would surface here.
	 */
	@Test(timeout = 30000)
	public void runCommandRoutesResourceCommands() {
		assertEquals("No running ResourceDistributionTask.",
				FlowTreeCliServer.runCommand("::ls /", null));
		assertEquals("No running ResourceDistributionTask.",
				FlowTreeCliServer.runCommand("::mkdir /dir", null));
		assertEquals("No running ResourceDistributionTask.",
				FlowTreeCliServer.runCommand("::rmdir /dir", null));
		assertEquals("No running ResourceDistributionTask.",
				FlowTreeCliServer.runCommand("::rm /file", null));
	}

	/**
	 * The dispatcher routes each database command to its handler, which reports no
	 * running {@link io.flowtree.fs.OutputServer}, exercising the {@code ::dbs}/
	 * {@code ::dbnotify}/{@code ::dbupdate} dispatch branches.
	 */
	@Test(timeout = 30000)
	public void runCommandRoutesDatabaseCommands() {
		assertEquals("No DBS running.", FlowTreeCliServer.runCommand("::dbs create", null));
		assertEquals("No DBS running.", FlowTreeCliServer.runCommand("::dbnotify src", null));
		assertEquals("No DBS running.", FlowTreeCliServer.runCommand("::dbupdate", null));
	}

	/**
	 * The dispatcher routes the string-only {@code ::output} and {@code ::ccache}
	 * commands to their handlers, returning the handlers' classification results.
	 */
	@Test(timeout = 30000)
	public void runCommandRoutesOutputAndCcache() {
		assertEquals("not implemented", FlowTreeCliServer.runCommand("::output foo-image", null));
		assertEquals("Unknown resource type.", FlowTreeCliServer.runCommand("::output datafile", null));
		assertEquals("Unknown cache: other", FlowTreeCliServer.runCommand("::ccache other now", null));
	}

	/**
	 * The dispatcher routes {@code ::run} to the run handler: the {@code test}
	 * sub-command is reported not implemented and an unknown sub-command type is
	 * rejected, neither requiring a running client.
	 */
	@Test(timeout = 30000)
	public void runCommandRoutesRun() {
		assertEquals("not implemented", FlowTreeCliServer.runCommand("::run test now", null));
		assertEquals("Unknown task type \"frobnicate\"",
				FlowTreeCliServer.runCommand("::run frobnicate now", null));
	}

	/**
	 * A {@code ::kill} whose relay count is not a number is parsed before any
	 * client is consulted, so the dispatcher's {@link NumberFormatException}
	 * handler converts it to the stable number-parse error message.
	 */
	@Test(timeout = 30000)
	public void runCommandKillReportsNumberParseFailure() {
		assertEquals("An error occurred while parsing a number.",
				FlowTreeCliServer.runCommand("::kill task notanumber", null));
	}

	/**
	 * With a current server published, {@code ::plyrender} and {@code ::gtsrender}
	 * are routed to their handlers using that instance's job size, each reporting a
	 * started render thread.
	 */
	@Test(timeout = 30000)
	public void runCommandRoutesPlyAndGtsRender() throws Exception {
		newServer();

		String ply = FlowTreeCliServer.runCommand("::plyrender mesh.ply", null);
		assertTrue(ply, ply.startsWith("Started render thread:"));

		String gts = FlowTreeCliServer.runCommand("::gtsrender mesh.gts", null);
		assertTrue(gts, gts.startsWith("Started render thread:"));
	}

	/**
	 * The dispatcher routes {@code ::behave} and {@code ::sbehave} to their
	 * handlers, which reject a class that is not a
	 * {@link io.flowtree.behavior.ServerBehavior} before any server is consulted.
	 */
	@Test(timeout = 30000)
	public void runCommandRoutesBehaviorCommands() {
		assertEquals("java.lang.Object is not a ServerBehavior.",
				FlowTreeCliServer.runCommand("::behave java.lang.Object", null));
		assertEquals("java.lang.Object is not a ServerBehavior.",
				FlowTreeCliServer.runCommand("::sbehave java.lang.Object", null));
	}

	/**
	 * The dispatcher routes {@code ::store} to its handler, which reports the
	 * missing target URI when only one argument is supplied.
	 */
	@Test(timeout = 30000)
	public void runCommandRoutesStore() {
		assertEquals("Specify a URI.", FlowTreeCliServer.runCommand("::store myobject", null));
	}
}
