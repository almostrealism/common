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

package io.flowtree.fs;

import io.almostrealism.db.DatabaseConnection;
import io.almostrealism.db.Query;
import io.almostrealism.db.QueryHandler;
import org.almostrealism.io.JobOutput;
import org.almostrealism.io.OutputHandler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.Externalizable;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Tests for an {@link OutputServer} that has been fully initialised against a
 * private in-memory HSQLDB database (see {@link LocalOutputServer}): the
 * configuration it reads, the output and query handlers it installs, the job
 * output it stores, and the request/response protocol its accept loop serves
 * over a loopback socket bound to an ephemeral port.
 *
 * <p>Initialising a server registers it as the JVM-wide current server, so that
 * singleton is snapshotted before each test and restored afterwards.
 */
public class OutputServerDatabaseTest extends TestSuiteBase {

	/** The current-server singleton captured before each test. */
	private OutputServer savedCurrent;

	/** The servers started by the running test, closed after it. */
	private final List<OutputServer> servers = new ArrayList<>();

	/**
	 * An output and query handler that {@link OutputServer} instantiates by
	 * class name from the {@code db.handler} property. Because the server
	 * creates the instance, the most recently constructed one is published in
	 * {@link #last} so a test can inspect what it received.
	 */
	public static class RecordingHandler implements OutputHandler, QueryHandler {
		/** The most recently constructed handler. */
		static volatile RecordingHandler last;

		/** Task ids of the outputs this handler was asked to store, in order. */
		final List<String> stored = Collections.synchronizedList(new ArrayList<>());

		/** Publishes this instance as {@link #last}. */
		public RecordingHandler() {
			last = this;
		}

		@Override
		public void storeOutput(long time, int uid, JobOutput output) {
			stored.add(output.getTaskId());
		}

		@Override
		public Map executeQuery(Query q) {
			Map<String, String> result = new HashMap<>();
			result.put("handler", q.getTable());
			return result;
		}
	}

	/** Captures the current-server singleton so it can be restored afterwards. */
	@Before
	public void snapshotCurrentServer() {
		savedCurrent = OutputServer.getCurrentServer();
	}

	/**
	 * Closes every server the test started, so no accept thread or listening
	 * socket outlives it, and restores the current-server singleton captured
	 * before the test.
	 *
	 * @throws IOException if a server socket cannot be closed
	 */
	@After
	public void closeServersAndRestoreCurrent() throws IOException {
		try {
			for (OutputServer server : servers) {
				server.close();
				Assert.assertTrue(server.isClosed());
			}
		} finally {
			servers.clear();
			OutputServerState.setCurrentServer(savedCurrent);
		}
	}

	/**
	 * Records a server the test started so that it is closed after the test.
	 *
	 * @param server the started server
	 * @return the same server
	 */
	private OutputServer started(OutputServer server) {
		servers.add(server);
		return server;
	}

	/**
	 * Initialisation must register the server as the current server, use the
	 * default {@code output} table, and create that table, so a query against it
	 * succeeds and finds no rows. A server built without a node server reports
	 * none.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Test(timeout = 30000)
	public void initRegistersServerAndCreatesOutputTable() throws IOException {
		OutputServer server = started(LocalOutputServer.start());

		Assert.assertSame(server, OutputServer.getCurrentServer());
		Assert.assertEquals("output", server.getTable());
		Assert.assertEquals("output", OutputServer.getOutputTable());
		Assert.assertNull(server.getNodeServer());
		Assert.assertTrue(LocalOutputServer.select(server, DatabaseConnection.tidColumn,
				DatabaseConnection.dataColumn, null).isEmpty());
	}

	/**
	 * The {@code db.tables.output} property names the table the server stores
	 * into and queries.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Test(timeout = 30000)
	public void outputTablePropertyNamesTheTable() throws IOException {
		Properties p = LocalOutputServer.properties(LocalOutputServer.databaseUri());
		p.setProperty("db.tables.output", "chunks");

		OutputServer server = started(LocalOutputServer.start(p));
		server.accept(new JobOutput("in-chunks", "u", "p", "x"));

		Assert.assertEquals("chunks", server.getTable());
		Assert.assertEquals("chunks", OutputServer.getOutputTable());
		Assert.assertEquals(Collections.singleton("in-chunks"), LocalOutputServer.select(server,
				DatabaseConnection.tidColumn, DatabaseConnection.uidColumn, null).keySet());
	}

	/**
	 * {@link OutputServer#accept(JobOutput)} stores output without checking the
	 * submitting user, keeping its encoded form in the data column, and counts it
	 * toward the server's throughput and average job time.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Test(timeout = 30000)
	public void acceptStoresOutputWithoutAuthentication() throws IOException {
		OutputServer server = started(LocalOutputServer.start());

		JobOutput first = new JobOutput("task-1", "nobody", "wrong", "first result");
		first.setTime(40);
		JobOutput second = new JobOutput("task-2", "nobody", "wrong", "second result");
		second.setTime(60);
		server.accept(first);
		server.accept(second);

		Map rows = LocalOutputServer.select(server, DatabaseConnection.tidColumn,
				DatabaseConnection.dataColumn, null);
		Assert.assertEquals(2, rows.size());
		Assert.assertEquals("first result",
				JobOutput.decode(new String((byte[]) rows.get("task-1"))).getOutput());
		Assert.assertEquals("second result",
				JobOutput.decode(new String((byte[]) rows.get("task-2"))).getOutput());

		Assert.assertEquals(50.0, server.getTotalAverageJobTime(), 0.0);
		Assert.assertTrue(server.getThroughput() > 0);
		Assert.assertTrue(server.getTotalAverageThroughput() > 0);
	}

	/**
	 * The deprecated map-based store decodes each value as a job output and
	 * stores it with the time given by its key.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Test(timeout = 30000)
	public void storeOutputMapUsesKeyAsTime() throws IOException {
		OutputServer server = started(LocalOutputServer.start());

		Map<String, String> outputs = new HashMap<>();
		outputs.put("1234", new JobOutput("from-map", "u", "p", "mapped").encode());
		server.storeOutput(outputs);

		Map rows = LocalOutputServer.select(server, DatabaseConnection.tidColumn,
				DatabaseConnection.toaColumn, null);
		Assert.assertEquals("1234", rows.get("from-map"));
	}

	/**
	 * A handler named by the {@code db.handler} property is instantiated and
	 * installed as both an output handler and a query handler, alongside the
	 * defaults; removing it detaches it exactly once.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Test(timeout = 30000)
	public void configuredHandlerReceivesOutputAndAnswersQueries() throws IOException {
		Properties p = LocalOutputServer.properties(LocalOutputServer.databaseUri());
		p.setProperty("db.handler", RecordingHandler.class.getName());
		RecordingHandler.last = null;

		OutputServer server = started(LocalOutputServer.start(p));
		RecordingHandler handler = RecordingHandler.last;
		Assert.assertNotNull("the configured handler must be instantiated", handler);

		server.accept(new JobOutput("observed", "u", "p", "x"));
		Assert.assertEquals(Collections.singletonList("observed"), handler.stored);

		Map rows = LocalOutputServer.select(server, DatabaseConnection.tidColumn,
				DatabaseConnection.uidColumn, null);
		Assert.assertEquals("output", rows.get("handler"));
		Assert.assertTrue("the default query handler must still run", rows.containsKey("observed"));

		Assert.assertTrue(server.removeHandler((OutputHandler) handler));
		Assert.assertFalse(server.removeHandler((OutputHandler) handler));
		Assert.assertTrue(server.removeHandler((QueryHandler) handler));
		Assert.assertFalse(server.removeHandler((QueryHandler) handler));

		server.accept(new JobOutput("unobserved", "u", "p", "x"));
		Assert.assertEquals(Collections.singletonList("observed"), handler.stored);
		Assert.assertFalse(LocalOutputServer.select(server, DatabaseConnection.tidColumn,
				DatabaseConnection.uidColumn, null).containsKey("handler"));
	}

	/**
	 * A handler added through {@link OutputServer#addOutputHandler} is notified of
	 * stored output just like one configured by property.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Test(timeout = 30000)
	public void addedOutputHandlerIsNotified() throws IOException {
		OutputServer server = started(LocalOutputServer.start());
		RecordingHandler handler = new RecordingHandler();

		server.addOutputHandler(handler);
		server.accept(new JobOutput("added", "u", "p", "x"));

		Assert.assertEquals(Collections.singletonList("added"), handler.stored);
	}

	/**
	 * A {@code db.handler} class that cannot be found does not prevent the server
	 * from starting with its default handlers.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Test(timeout = 30000)
	public void missingHandlerClassIsIgnored() throws IOException {
		Properties p = LocalOutputServer.properties(LocalOutputServer.databaseUri());
		p.setProperty("db.handler", "io.flowtree.fs.NoSuchHandler");

		OutputServer server = started(LocalOutputServer.start(p));
		server.accept(new JobOutput("still-stored", "u", "p", "x"));

		Assert.assertTrue(LocalOutputServer.select(server, DatabaseConnection.tidColumn,
				DatabaseConnection.uidColumn, null).containsKey("still-stored"));
	}

	/**
	 * In test mode the server connects to the database but installs no default
	 * handlers, so output is not stored and queries return nothing even when the
	 * table holds rows.
	 *
	 * @throws Exception if the server cannot be started or the row inserted
	 */
	@Test(timeout = 30000)
	public void testModeInstallsNoDefaultHandlers() throws Exception {
		String uri = LocalOutputServer.databaseUri();
		Properties p = LocalOutputServer.properties(uri);
		p.setProperty("db.test", "true");

		OutputServer server = started(LocalOutputServer.start(p));
		server.accept(new JobOutput("dropped", "u", "p", "x"));
		LocalOutputServer.execute(uri, "INSERT INTO output (tid) VALUES ('direct')");

		Assert.assertTrue(LocalOutputServer.select(server, DatabaseConnection.tidColumn,
				DatabaseConnection.uidColumn, null).isEmpty());
	}

	/**
	 * A client that sends a query over the socket receives the matching rows as a
	 * map.
	 *
	 * @throws Exception if the server cannot be started or the exchange fails
	 */
	@Test(timeout = 30000)
	public void socketQueryReturnsMatchingRows() throws Exception {
		OutputServer server = started(LocalOutputServer.start());
		server.accept(new JobOutput("wanted", "u", "p", "x"));
		server.accept(new JobOutput("other", "u", "p", "x"));

		Map rows = query(server, new Query(server.getTable(), DatabaseConnection.tidColumn,
				DatabaseConnection.uidColumn, DatabaseConnection.tidColumn + " = 'wanted'"));

		Assert.assertEquals(Collections.singleton("wanted"), rows.keySet());
	}

	/**
	 * Job output sent over the socket is stored only when its user and password
	 * match a row of the {@code users} table, and is stored under that user's id.
	 * The server handles one connection at a time, so a query sent after the
	 * outputs observes their effect.
	 *
	 * @throws Exception if the server cannot be started or the exchange fails
	 */
	@Test(timeout = 30000)
	public void socketOutputIsStoredOnlyForAuthenticatedUser() throws Exception {
		String uri = LocalOutputServer.databaseUri();
		LocalOutputServer.execute(uri,
				"CREATE TABLE users (usr varchar(64), passwd varchar(64), uid numeric(8,0))",
				"INSERT INTO users VALUES ('alice', 'secret', 7)");
		OutputServer server = started(LocalOutputServer.start(LocalOutputServer.properties(uri)));

		send(server, new JobOutput("accepted", "alice", "secret", "good"));
		send(server, new JobOutput("wrong-password", "alice", "guess", "bad"));
		send(server, new JobOutput("unknown-user", "mallory", "secret", "bad"));

		Map rows = query(server, new Query(server.getTable(), DatabaseConnection.tidColumn,
				DatabaseConnection.uidColumn, DatabaseConnection.tidColumn + " IS NOT NULL"));

		Assert.assertEquals(Collections.singleton("accepted"), rows.keySet());
		Assert.assertEquals("7", rows.get("accepted"));
	}

	/**
	 * A connection that closes without sending a request does not stop the
	 * server from serving the next client.
	 *
	 * @throws Exception if the server cannot be started or the exchange fails
	 */
	@Test(timeout = 30000)
	public void serverSurvivesEmptyConnection() throws Exception {
		OutputServer server = started(LocalOutputServer.start());
		server.accept(new JobOutput("present", "u", "p", "x"));

		try (Socket s = connect(server)) {
			s.shutdownOutput();
		}

		Map rows = query(server, new Query(server.getTable(), DatabaseConnection.tidColumn,
				DatabaseConnection.uidColumn, DatabaseConnection.tidColumn + " IS NOT NULL"));
		Assert.assertEquals(Collections.singleton("present"), rows.keySet());
	}

	/**
	 * Requests the server cannot handle — a class that does not exist, a class
	 * that is not an accepted request type, and job output the server fails to
	 * authenticate because it has no {@code users} table — are each dropped
	 * without storing anything, and the server goes on to answer the next client.
	 *
	 * @throws Exception if the server cannot be started or the exchange fails
	 */
	@Test(timeout = 30000)
	public void serverKeepsServingAfterRejectedRequests() throws Exception {
		OutputServer server = started(LocalOutputServer.start());
		server.accept(new JobOutput("present", "u", "p", "x"));

		sendClassName(server, "io.flowtree.fs.NoSuchRequest");
		sendClassName(server, String.class.getName());
		send(server, new JobOutput("unauthenticated", "u", "p", "x"));

		Map rows = query(server, new Query(server.getTable(), DatabaseConnection.tidColumn,
				DatabaseConnection.uidColumn, DatabaseConnection.tidColumn + " IS NOT NULL"));
		Assert.assertEquals(Collections.singleton("present"), rows.keySet());
	}

	/**
	 * A {@code db.handler} class that exists but cannot be instantiated — because
	 * it is abstract, or because its constructor is private — is skipped, and the
	 * server starts with its default handlers.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Test(timeout = 30000)
	public void uninstantiableHandlerClassIsIgnored() throws IOException {
		for (String handler : new String[] { "java.io.InputStream", "java.lang.Math" }) {
			Properties p = LocalOutputServer.properties(LocalOutputServer.databaseUri());
			p.setProperty("db.handler", handler);

			OutputServer server = started(LocalOutputServer.start(p));
			server.accept(new JobOutput("with-" + handler, "u", "p", "x"));

			Assert.assertEquals(handler, Collections.singleton("with-" + handler), LocalOutputServer.select(server,
					DatabaseConnection.tidColumn, DatabaseConnection.uidColumn, null).keySet());
		}
	}

	/**
	 * Closing a server stops its accept thread and releases its port, so a client
	 * can no longer connect, while in-process storage keeps working. A second
	 * close has no effect, and a server that was never initialised reports itself
	 * open and can be closed without error.
	 *
	 * @throws Exception if the server cannot be started or closed
	 */
	@Test(timeout = 30000)
	public void closeStopsAcceptingConnections() throws Exception {
		Set<Thread> before = acceptThreads();
		OutputServer server = started(LocalOutputServer.start());
		int port = OutputServerState.localPort(server);
		Set<Thread> owned = acceptThreads();
		owned.removeAll(before);
		Assert.assertEquals(1, owned.size());
		Assert.assertFalse(server.isClosed());

		server.close();
		Assert.assertTrue(server.isClosed());
		server.close();
		Assert.assertTrue(server.isClosed());

		try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
			Assert.fail("a closed server must refuse connections, but accepted " + s);
		} catch (ConnectException expected) {
			Assert.assertNotNull(expected.getMessage());
		}

		long deadline = System.currentTimeMillis() + 10000;
		Thread acceptThread = owned.iterator().next();
		acceptThread.join(Math.max(1, deadline - System.currentTimeMillis()));
		Assert.assertFalse("the accept thread must exit once the socket is closed", acceptThread.isAlive());

		server.accept(new JobOutput("after-close", "u", "p", "x"));
		Assert.assertTrue(LocalOutputServer.select(server, DatabaseConnection.tidColumn,
				DatabaseConnection.uidColumn, null).containsKey("after-close"));

		OutputServer uninitialised = new OutputServer();
		Assert.assertFalse(uninitialised.isClosed());
		uninitialised.close();
		Assert.assertFalse(uninitialised.isClosed());
	}

	/**
	 * Returns the live threads currently running an {@link OutputServer} accept
	 * loop, identified by the name the server gives them. Comparing the set before
	 * and after a server starts isolates that server's own thread from any started
	 * elsewhere in the JVM.
	 *
	 * @return the live accept threads
	 */
	private static Set<Thread> acceptThreads() {
		return Thread.getAllStackTraces().keySet().stream()
				.filter(t -> t.isAlive() && "DB Server Thread".equals(t.getName()))
				.collect(Collectors.toCollection(HashSet::new));
	}

	/**
	 * Opens a loopback connection to the server's ephemeral port.
	 *
	 * @param server the started server
	 * @return the connected socket
	 * @throws IOException if the connection fails
	 */
	private static Socket connect(OutputServer server) throws IOException {
		return new Socket(InetAddress.getLoopbackAddress(), OutputServerState.localPort(server));
	}

	/**
	 * Writes a request the way a client does: the class name of the request
	 * followed by its externalized form.
	 *
	 * @param out     the client's object stream
	 * @param request the request to write
	 * @throws IOException if writing fails
	 */
	private static void writeRequest(ObjectOutputStream out, Externalizable request) throws IOException {
		out.writeUTF(request.getClass().getName());
		request.writeExternal(out);
		out.flush();
	}

	/**
	 * Sends a job output to the server and waits for the server to close the
	 * connection, which it does once the output has been handled.
	 *
	 * @param server the started server
	 * @param output the output to send
	 * @throws IOException if the exchange fails
	 */
	private static void send(OutputServer server, JobOutput output) throws IOException {
		try (Socket s = connect(server);
			 ObjectOutputStream out = new ObjectOutputStream(s.getOutputStream())) {
			writeRequest(out, output);
			finish(s);
		}
	}

	/**
	 * Sends only a class name, as the start of a request, and waits for the
	 * server to close the connection.
	 *
	 * @param server    the started server
	 * @param className the class name to send
	 * @throws IOException if the exchange fails
	 */
	private static void sendClassName(OutputServer server, String className) throws IOException {
		try (Socket s = connect(server);
			 ObjectOutputStream out = new ObjectOutputStream(s.getOutputStream())) {
			out.writeUTF(className);
			out.flush();
			finish(s);
		}
	}

	/**
	 * Ends the client's side of a one-way request and waits until the server has
	 * handled it and closed the connection.
	 *
	 * @param s the client socket
	 * @throws IOException if the exchange fails
	 */
	private static void finish(Socket s) throws IOException {
		s.shutdownOutput();
		s.getInputStream().readAllBytes();
	}

	/**
	 * Sends a query to the server and reads back the result map.
	 *
	 * @param server the started server
	 * @param query  the query to send
	 * @return the rows the server returned
	 * @throws Exception if the exchange fails
	 */
	private static Map query(OutputServer server, Query query) throws Exception {
		try (Socket s = connect(server);
			 ObjectOutputStream out = new ObjectOutputStream(s.getOutputStream())) {
			writeRequest(out, query);

			try (ObjectInputStream in = new ObjectInputStream(s.getInputStream())) {
				return (Map) in.readObject();
			}
		}
	}
}
