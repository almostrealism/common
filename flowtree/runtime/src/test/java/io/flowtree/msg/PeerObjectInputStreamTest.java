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

package io.flowtree.msg;

import io.almostrealism.db.Query;
import io.flowtree.test.HeaderOnlySocket;
import io.flowtree.test.PeerStreamContent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.Externalizable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InvalidClassException;
import java.io.ObjectInput;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutput;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Verifies that {@link PeerObjectInputStream} reads everything the FlowTree peer
 * protocol carries and refuses every serialized class, and that a
 * {@link NodeProxy} disconnects a peer that sends one instead of delivering its
 * message.
 *
 * @author Michael Murray
 */
public class PeerObjectInputStreamTest extends TestSuiteBase {

	/** Set when a {@link ReadSentinel} is deserialized; a peer stream must never let that happen. */
	private static final AtomicBoolean SENTINEL_READ = new AtomicBoolean();

	/** Set by the static initializer of {@link UnacceptedExternalizable}, and by nothing else. */
	private static final AtomicBoolean UNACCEPTED_INITIALIZED = new AtomicBoolean();

	/** Clears {@link #SENTINEL_READ} so each test observes only its own reads. */
	@Before
	public void clearSentinel() {
		SENTINEL_READ.set(false);
	}

	/**
	 * A header, primitives, a string, {@code null} and a back reference to the
	 * string, which is everything the protocol carries, read back as written.
	 *
	 * @throws IOException            if the stream cannot be written or read
	 * @throws ClassNotFoundException never, since nothing read names a class
	 */
	@Test(timeout = 10000)
	public void readsProtocolVocabulary() throws IOException, ClassNotFoundException {
		String text = "job payload";
		PeerStreamContent content = out -> {
			out.writeUTF(NodeProxy.msgHeader);
			out.writeInt(3);
			out.writeObject(text);
			out.writeObject(null);
			out.writeObject(text);
		};

		try (PeerObjectInputStream in = new PeerObjectInputStream(new ByteArrayInputStream(content.toBytes()))) {
			Assert.assertEquals(NodeProxy.msgHeader, in.readUTF());
			Assert.assertEquals(3, in.readInt());
			Object first = in.readObject();
			Assert.assertEquals(text, first);
			Assert.assertNull(in.readObject());
			Assert.assertSame("a back reference resolves to the string read before", first, in.readObject());
		}
	}

	/**
	 * A {@link Message} written the way a peer writes one is read back intact.
	 *
	 * @throws IOException            if the stream cannot be written or read
	 * @throws ClassNotFoundException never, since a message names no class
	 */
	@Test(timeout = 10000)
	public void messageRoundTrips() throws IOException, ClassNotFoundException {
		Message sent = new Message(Message.StringMessage, 4);
		sent.setReceiver(9);
		sent.setString("hello");
		PeerStreamContent content = sent::writeExternal;

		Message received = new Message((NodeProxy) null);
		try (PeerObjectInputStream in = new PeerObjectInputStream(new ByteArrayInputStream(content.toBytes()))) {
			received.readExternal(in);
		}

		Assert.assertEquals(4, received.getSender());
		Assert.assertEquals(9, received.getReceiver());
		Assert.assertEquals(Message.StringMessage, received.getType());
		Assert.assertEquals("hello", received.getData());
	}

	/**
	 * A serializable object is refused at its class descriptor, so it is never
	 * constructed and its {@code readObject} never runs.
	 *
	 * @throws IOException if the stream cannot be written
	 */
	@Test(timeout = 10000)
	public void refusesSerializableObject() throws IOException {
		assertRefused(new ReadSentinel());
		Assert.assertFalse("the refused object must never be read", SENTINEL_READ.get());
	}

	/**
	 * Arrays, enum constants and class literals each carry a class descriptor,
	 * so each is refused.
	 *
	 * @throws IOException if the stream cannot be written
	 */
	@Test(timeout = 10000)
	public void refusesArraysEnumsAndClassLiterals() throws IOException {
		assertRefused(new int[] { 1, 2 });
		assertRefused(new String[] { "a" });
		assertRefused(Thread.State.NEW);
		assertRefused(String.class);
	}

	/**
	 * A message whose data is an object rather than a string fails to read, and
	 * the object is never read.
	 *
	 * @throws IOException            if the stream cannot be written
	 * @throws ClassNotFoundException never, since the class is refused before it is looked up for reading
	 */
	@Test(timeout = 10000)
	public void refusesObjectAsMessageData() throws IOException, ClassNotFoundException {
		PeerStreamContent content = out -> writeMessageFields(out, new ReadSentinel());

		try (PeerObjectInputStream in = new PeerObjectInputStream(new ByteArrayInputStream(content.toBytes()))) {
			new Message((NodeProxy) null).readExternal(in);
			Assert.fail("expected the message data to be refused");
		} catch (InvalidClassException expected) {
			Assert.assertFalse("the refused object must never be read", SENTINEL_READ.get());
		}
	}

	/**
	 * An object sent as its class name and externalized form is read back when
	 * its class is a subtype of an accepted type.
	 *
	 * @throws Exception if the stream cannot be written or read
	 */
	@Test(timeout = 10000)
	public void readExternalizableAcceptsSubtypeOfAcceptedType() throws Exception {
		PeerStreamContent content = out -> {
			out.writeUTF(DerivedQuery.class.getName());
			new Query("jobs", "taskId = 'a'").writeExternal(out);
		};

		try (PeerObjectInputStream in = new PeerObjectInputStream(new ByteArrayInputStream(content.toBytes()))) {
			Externalizable read = in.readExternalizable(Set.of(Query.class));
			Assert.assertTrue(read instanceof DerivedQuery);
			Assert.assertEquals("jobs", ((Query) read).getTable());
			Assert.assertEquals("taskId = 'a'", ((Query) read).getCondition());
		}
	}

	/**
	 * An externalizable class that is not one of the accepted types is refused,
	 * and it is never initialized, let alone constructed.
	 *
	 * @throws IOException if the stream cannot be written
	 */
	@Test(timeout = 10000)
	public void readExternalizableRefusesUnacceptedExternalizable() throws IOException {
		PeerStreamContent content = out -> out.writeUTF(UnacceptedExternalizable.class.getName());

		try (PeerObjectInputStream in = new PeerObjectInputStream(new ByteArrayInputStream(content.toBytes()))) {
			in.readExternalizable(Set.of(Query.class));
			Assert.fail("expected the class to be refused");
		} catch (InvalidClassException expected) {
			Assert.assertFalse("the refused class must not be initialized", UNACCEPTED_INITIALIZED.get());
		} catch (ReflectiveOperationException e) {
			throw new AssertionError("the class must be refused before it is constructed", e);
		}
	}

	/**
	 * The filter is installed when the stream is constructed and cannot be
	 * replaced by a more permissive one afterwards.
	 *
	 * @throws IOException if the stream cannot be written or read
	 */
	@Test(timeout = 10000)
	public void filterCannotBeReplaced() throws IOException {
		byte[] bytes = PeerStreamContent.EMPTY.toBytes();

		try (PeerObjectInputStream in = new PeerObjectInputStream(new ByteArrayInputStream(bytes))) {
			in.setObjectInputFilter(info -> ObjectInputFilter.Status.ALLOWED);
			Assert.fail("the filter must not be replaceable");
		} catch (IllegalStateException expected) {
			// the stream keeps the filter it was constructed with
		}
	}

	/**
	 * A {@link NodeProxy} whose peer sends a message carrying a serialized object
	 * disconnects that peer: no listener receives a message, every listener is
	 * told of the disconnect, and the object is never read.
	 *
	 * @throws Exception if the proxy cannot be constructed
	 */
	@Test(timeout = 30000)
	public void proxyDisconnectsPeerThatSendsObject() throws Exception {
		ScriptedPeerSocket socket = new ScriptedPeerSocket(out -> {
			out.writeUTF(NodeProxy.msgHeader);
			writeMessageFields(out, new ReadSentinel());
		});
		RecordingListener listener = new RecordingListener();
		NodeProxy proxy = new NodeProxy(socket);

		try {
			proxy.addEventListener(listener);
			socket.release();

			Assert.assertTrue("the peer must be disconnected",
					listener.disconnected.await(20, TimeUnit.SECONDS));
			Assert.assertFalse("the proxy recorded the disconnect", proxy.isConnected());
			Assert.assertTrue("no message may be delivered", listener.received.isEmpty());
			Assert.assertFalse("the refused object must never be read", SENTINEL_READ.get());
		} finally {
			proxy.close();
		}
	}

	/**
	 * A {@link NodeProxy} still delivers an ordinary string message from its
	 * peer, so the filter leaves the protocol itself working.
	 *
	 * @throws Exception if the proxy cannot be constructed
	 */
	@Test(timeout = 30000)
	public void proxyDeliversStringMessage() throws Exception {
		Message sent = new Message(Message.StringMessage, 4);
		sent.setReceiver(9);
		sent.setString("hello");
		ScriptedPeerSocket socket = new ScriptedPeerSocket(out -> {
			out.writeUTF(NodeProxy.msgHeader);
			sent.writeExternal(out);
		});
		RecordingListener listener = new RecordingListener();
		NodeProxy proxy = new NodeProxy(socket);

		try {
			proxy.addEventListener(listener);
			socket.release();

			Assert.assertTrue("the message must be delivered",
					listener.delivered.await(20, TimeUnit.SECONDS));
			Message received = listener.received.get(0);
			Assert.assertEquals(Message.StringMessage, received.getType());
			Assert.assertEquals(9, received.getReceiver());
			Assert.assertEquals("hello", received.getData());
			Assert.assertTrue("the peer stays connected", proxy.isConnected());
		} finally {
			proxy.close();
		}
	}

	/**
	 * Writes the externalized fields of a {@link Message} (sender, receiver and
	 * type) followed by {@code data} in place of the message's string.
	 *
	 * @param out  the peer's object stream
	 * @param data the object written where the message's data belongs
	 * @throws IOException if writing fails
	 */
	private static void writeMessageFields(ObjectOutputStream out, Object data) throws IOException {
		out.writeInt(1);
		out.writeInt(2);
		out.writeInt(Message.StringMessage);
		out.writeObject(data);
	}

	/**
	 * Asserts that reading {@code value} back through a {@link PeerObjectInputStream}
	 * fails at its class descriptor.
	 *
	 * @param value the value a peer sends
	 * @throws IOException if the stream cannot be written
	 */
	private static void assertRefused(Object value) throws IOException {
		PeerStreamContent content = out -> out.writeObject(value);

		try (PeerObjectInputStream in = new PeerObjectInputStream(new ByteArrayInputStream(content.toBytes()))) {
			Object read = in.readObject();
			Assert.fail("expected " + value.getClass().getName() + " to be refused, but read " + read);
		} catch (InvalidClassException expected) {
			// the class descriptor was refused
		} catch (ClassNotFoundException e) {
			throw new AssertionError("the class must be refused rather than looked up", e);
		}
	}

	/**
	 * A serializable class whose deserialization is observable: reading an
	 * instance back sets {@link PeerObjectInputStreamTest#SENTINEL_READ}.
	 */
	private static final class ReadSentinel implements Serializable {
		/** Serialization version. */
		private static final long serialVersionUID = 1L;

		/**
		 * Records that an instance was deserialized.
		 *
		 * @param in the stream the instance is read from
		 * @throws IOException            if reading fails
		 * @throws ClassNotFoundException if a field's class cannot be found
		 */
		private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
			in.defaultReadObject();
			SENTINEL_READ.set(true);
		}
	}

	/** A {@link Query} subtype, which a reader that accepts queries accepts as well. */
	public static class DerivedQuery extends Query {
		/** Public no-argument constructor, through which the stream constructs it. */
		public DerivedQuery() { }
	}

	/**
	 * An externalizable class that no reader in these tests accepts. Its static
	 * initializer sets {@link PeerObjectInputStreamTest#UNACCEPTED_INITIALIZED},
	 * so a test can tell whether naming it to a reader initialized it.
	 */
	public static class UnacceptedExternalizable implements Externalizable {
		static {
			UNACCEPTED_INITIALIZED.set(true);
		}

		/** Public no-argument constructor, so that only the type check can refuse it. */
		public UnacceptedExternalizable() { }

		/** {@inheritDoc} Writes nothing. */
		@Override
		public void writeExternal(ObjectOutput out) { }

		/** {@inheritDoc} Reads nothing. */
		@Override
		public void readExternal(ObjectInput in) { }
	}

	/**
	 * A {@link HeaderOnlySocket} whose input holds the object stream header and,
	 * once {@link #release()} is called, the content a peer sent after it. Until
	 * then the proxy's reader thread finds nothing available, so a test can
	 * register its listener before anything is read.
	 */
	private static final class ScriptedPeerSocket extends HeaderOnlySocket {
		/** The whole stream: the header, then the peer's content. */
		private final byte[] stream;

		/** The length of the object stream header at the start of {@link #stream}. */
		private final int headerLength;

		/** Whether the peer's content is readable yet. */
		private volatile boolean released;

		/**
		 * Builds a socket whose peer sends {@code content} once released.
		 *
		 * @param content what the peer sends after the header
		 * @throws IOException if the content cannot be written
		 */
		ScriptedPeerSocket(PeerStreamContent content) throws IOException {
			this.stream = content.toBytes();
			this.headerLength = PeerStreamContent.EMPTY.toBytes().length;
		}

		/** Makes the peer's content readable. */
		void release() {
			released = true;
		}

		/**
		 * Returns a stream holding the header, and the peer's content once
		 * {@link #release() released}.
		 *
		 * @return the peer's input stream
		 */
		@Override
		public InputStream getInputStream() {
			return new InputStream() {
				/** The index of the next byte to read. */
				private int position;

				/** @return the number of bytes readable so far */
				private int limit() {
					return released ? stream.length : headerLength;
				}

				@Override
				public int available() {
					return Math.max(0, limit() - position);
				}

				@Override
				public int read() {
					return position < limit() ? stream[position++] & 0xFF : -1;
				}
			};
		}
	}

	/** Records what a {@link NodeProxy} reports to its listeners. */
	private static final class RecordingListener implements NodeProxy.EventListener {
		/** The messages delivered, in arrival order. */
		private final List<Message> received = new CopyOnWriteArrayList<>();

		/** Counted down when a message is delivered. */
		private final CountDownLatch delivered = new CountDownLatch(1);

		/** Counted down when the proxy reports a disconnect. */
		private final CountDownLatch disconnected = new CountDownLatch(1);

		/** {@inheritDoc} Nothing to record. */
		@Override
		public void connect(NodeProxy p) { }

		/** {@inheritDoc} Records the disconnect. */
		@Override
		public int disconnect(NodeProxy p) {
			disconnected.countDown();
			return 0;
		}

		/** {@inheritDoc} Records the message and claims it. */
		@Override
		public boolean recievedMessage(Message m, int reciever) {
			received.add(m);
			delivered.countDown();
			return true;
		}
	}
}
