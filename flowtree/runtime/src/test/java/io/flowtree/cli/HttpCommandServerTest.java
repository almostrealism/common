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

import io.flowtree.msg.Message;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Integration tests for {@link HttpCommandServer#run()} driven over a real
 * loopback connection on an OS-assigned ephemeral port (never a fixed port, so
 * the test cannot collide with a concurrent run). Each test starts the accept
 * loop on a daemon thread, connects a client, sends one HTTP/1.0 GET request,
 * and asserts on the bytes the server writes back — exercising the request
 * parsing, command dispatch, and HTTP response framing that the class performs.
 */
public class HttpCommandServerTest extends TestSuiteBase {

	/** The server socket under test, closed after each test to stop the server. */
	private ServerSocket serverSocket;

	/** The accept-loop thread a test started, joined after each test. */
	private Thread serverThread;

	/**
	 * Closes the server socket a test opened, which is the server's shutdown
	 * mechanism: {@link HttpCommandServer#run()} sees the closed socket and exits
	 * its accept loop rather than spinning. The thread is then joined to confirm
	 * it terminated and does not outlive the test.
	 */
	@After
	public void stopServer() throws Exception {
		if (serverSocket != null && !serverSocket.isClosed()) {
			serverSocket.close();
		}
		if (serverThread != null) {
			serverThread.join(20000);
			assertFalse("server thread did not stop after the socket was closed",
					serverThread.isAlive());
		}
		serverSocket = null;
		serverThread = null;
	}

	/**
	 * Binds a server socket on an ephemeral port, starts the {@link HttpCommandServer}
	 * accept loop on a daemon thread, and returns the bound port.
	 *
	 * @return the OS-assigned local port the server is listening on
	 * @throws Exception if the socket cannot be bound
	 */
	private int startServer() throws Exception {
		serverSocket = new ServerSocket(0);
		HttpCommandServer server = new HttpCommandServer(serverSocket);
		serverThread = new Thread(server, "http-command-server-test");
		serverThread.setDaemon(true);
		serverThread.start();
		return serverSocket.getLocalPort();
	}

	/**
	 * Opens a connection, sends {@code request}, and reads the full response the
	 * server writes before it closes the connection.
	 *
	 * @param port    the server port to connect to
	 * @param request the raw HTTP request bytes to send
	 * @return the complete response decoded as US-ASCII
	 * @throws Exception if the exchange fails
	 */
	private String exchange(int port, String request) throws Exception {
		try (Socket client = new Socket(InetAddress.getLoopbackAddress(), port)) {
			client.setSoTimeout(20000);
			OutputStream out = client.getOutputStream();
			out.write(request.getBytes(StandardCharsets.US_ASCII));
			out.flush();

			InputStream in = client.getInputStream();
			ByteArrayOutputStream received = new ByteArrayOutputStream();
			int b;
			while ((b = in.read()) >= 0) {
				received.write(b);
			}
			return received.toString(StandardCharsets.US_ASCII.name());
		}
	}

	/**
	 * A well-formed {@code GET} request with a query string is decoded (with
	 * {@code %20} turned back into a space), dispatched through
	 * {@link FlowTreeCliServer#runCommand(String, java.io.PrintStream)}, and the
	 * result is returned inside a complete HTTP/1.0 response. The {@code ::help}
	 * command is used because its output is deterministic and needs no running
	 * client. Message tracing is enabled for this request so the verbose branches
	 * execute, and is restored afterward.
	 */
	@Test(timeout = 30000)
	public void getRequestDispatchesCommandAndReturnsResponse() throws Exception {
		boolean verbose = Message.verbose;
		Message.verbose = true;
		try {
			int port = startServer();
			String response = exchange(port,
					"GET /?::help%20wat HTTP/1.0\r\n\r\n");

			assertTrue(response, response.startsWith("HTTP/1.0 200 OK"));
			assertTrue(response, response.contains("Content-Type: text/html"));
			assertTrue(response, response.contains("Connection: Close"));
			assertTrue(response, response.contains("Date: "));
			assertTrue(response, response.contains("No help info."));
		} finally {
			Message.verbose = verbose;
		}
	}

	/**
	 * A request that carries a recognised command dispatches it: {@code ::confighelp}
	 * for a known key returns that key's documentation, confirming the server passes
	 * the fully decoded command (not just the verb) to the dispatcher.
	 */
	@Test(timeout = 30000)
	public void getRequestForwardsFullDecodedCommand() throws Exception {
		int port = startServer();
		String response = exchange(port,
				"GET /?::confighelp%20server.port HTTP/1.0\r\n\r\n");

		assertTrue(response, response.startsWith("HTTP/1.0 200 OK"));
		assertTrue(response, response.contains("Default: 6767"));
		assertTrue(response, response.contains("The port that the NodeGroup server accepts connections on."));
	}

	/**
	 * A request whose header block contains no {@code GET /} line leaves the
	 * command unset, so the server writes no response body and closes the
	 * connection. The client therefore reads an empty response rather than an
	 * HTTP status line.
	 */
	@Test(timeout = 30000)
	public void requestWithoutGetLineProducesNoResponse() throws Exception {
		int port = startServer();
		String response = exchange(port, "\r\n");

		assertTrue("expected an empty response for a null command, got: " + response,
				response.isEmpty());
		assertFalse(response, response.contains("HTTP/1.0 200 OK"));
	}
}
