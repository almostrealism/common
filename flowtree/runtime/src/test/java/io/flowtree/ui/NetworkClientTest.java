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

package io.flowtree.ui;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import io.flowtree.msg.Message;
import io.flowtree.msg.NodeProxy;
import io.flowtree.msg.PeerObjectInputStream;
import io.flowtree.test.TestJobFactory;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Exercises {@link NetworkClient}, the thin programmatic client that opens a socket to a FlowTree
 * server so jobs can be submitted without a GUI.
 *
 * <p>The constructor's documented contract is that it throws {@link IOException} when a connection
 * cannot be established. One test pins that failure path deterministically: it reserves a loopback
 * port, releases it, and then connects to it with nothing listening, which must be refused.</p>
 *
 * <p>The connected path is driven against a loopback peer on an ephemeral port that performs the
 * object-stream handshake and speaks the node protocol directly. A fresh {@link NodeProxy} queues
 * its outbound writes until it first receives a message, so the peer sends one message after the
 * job has been submitted; the job is then flushed and must arrive intact. The ordering is driven
 * by the protocol itself, never by sleeps or timing.</p>
 *
 * @author Michael Murray
 */
public class NetworkClientTest extends TestSuiteBase {

	/**
	 * Reserves and then immediately releases a loopback port, so a subsequent connection to it is
	 * very likely to find nothing listening.
	 *
	 * @return a port number that was free at the moment of release
	 * @throws IOException if a free port cannot be reserved
	 */
	private static int reserveThenReleasePort() throws IOException {
		try (ServerSocket probe = new ServerSocket(0)) {
			return probe.getLocalPort();
		}
	}

	/**
	 * Connecting to a loopback port with no server listening must surface as an {@link IOException}
	 * from the constructor, per its documented contract.
	 */
	@Test(timeout = 20000)
	public void constructorThrowsIOExceptionWhenConnectionRefused() throws Exception {
		int closedPort = reserveThenReleasePort();

		boolean threw = false;
		try {
			new NetworkClient("127.0.0.1", closedPort);
		} catch (IOException e) {
			threw = true;
		}

		Assert.assertTrue("connecting to a port with no listener must throw IOException", threw);
	}

	/**
	 * A job submitted through a connected client reaches the peer as a single {@link Message} of
	 * type {@link Message#Job}, sent from the client's local node, whose payload is the job's wire
	 * form. Because the client's proxy queues outbound writes until it first hears from its peer,
	 * the peer speaks once after the submission, and the queued job must then be flushed to it.
	 *
	 * @throws Exception if the loopback exchange fails
	 */
	@Test(timeout = 20000)
	public void sendJobDeliversJobMessageToPeer() throws Exception {
		TestJobFactory.TestJob job = new TestJobFactory.TestJob(3, 0, "ui-network-client");

		try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			CompletableFuture<Socket> accepted = CompletableFuture.supplyAsync(() -> {
				try {
					Socket peer = listener.accept();
					peer.setSoTimeout(10000);
					return peer;
				} catch (IOException e) {
					throw new IllegalStateException("loopback accept failed", e);
				}
			});

			CompletableFuture<NetworkClient> connecting = CompletableFuture.supplyAsync(() -> {
				try {
					return new NetworkClient(InetAddress.getLoopbackAddress().getHostAddress(),
							listener.getLocalPort());
				} catch (Exception e) {
					throw new IllegalStateException("client construction failed", e);
				}
			});

			try (Socket peer = accepted.get(10, TimeUnit.SECONDS)) {
				ObjectOutputStream toClient = new ObjectOutputStream(peer.getOutputStream());
				toClient.flush();

				NetworkClient client = connecting.get(10, TimeUnit.SECONDS);
				ObjectInputStream fromClient = new PeerObjectInputStream(peer.getInputStream());

				client.sendJob(job);

				Message greeting = new Message(Message.StringMessage, 99, null);
				greeting.setString("hello");
				toClient.writeUTF(NodeProxy.msgHeader);
				greeting.writeExternal(toClient);
				toClient.flush();

				Message received = readFirstJobMessage(fromClient);

				Assert.assertEquals("the job travels as a Job message", Message.Job, received.getType());
				Assert.assertEquals("the message is sent from the client's local node (id 0)",
						0, received.getSender());
				Assert.assertEquals("the message is addressed to the connection's remote id (-1)",
						-1, received.getReceiver());
				Assert.assertEquals("the payload is the job's wire form", job.toWire(), received.getData());
			}
		}
	}

	/**
	 * Reads node-protocol messages from the peer's side of the connection until one of type
	 * {@link Message#Job} arrives, skipping any other message the client's proxy may send first.
	 * Each read is bounded by the socket timeout, so a job that never arrives fails the test
	 * instead of hanging it.
	 *
	 * @param in the peer's object input stream
	 * @return the first job message received
	 * @throws Exception if the stream fails, times out, or carries an unexpected header
	 */
	private static Message readFirstJobMessage(ObjectInputStream in) throws Exception {
		for (int i = 0; i < 10; i++) {
			String header = in.readUTF();
			Assert.assertEquals("the client writes only message frames", NodeProxy.msgHeader, header);

			Message m = new Message((NodeProxy) null);
			m.readExternal(in);
			if (m.getType() == Message.Job) return m;
		}

		throw new AssertionError("no Job message arrived within the first 10 frames");
	}
}
