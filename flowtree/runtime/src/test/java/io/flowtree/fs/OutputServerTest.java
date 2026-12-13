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

import io.almostrealism.db.Query;
import io.flowtree.jobs.CodingAgentJobOutput;
import io.flowtree.msg.PeerObjectInputStream;
import io.flowtree.test.PeerStreamContent;
import org.almostrealism.io.JobOutput;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.Externalizable;
import java.io.IOException;
import java.io.InvalidClassException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tests for the parts of {@link OutputServer} reachable without binding a server
 * socket or starting an embedded database: the uninitialised no-argument
 * constructor, the JVM-wide current-server registration, and the reading of a
 * client request, limited to the {@link OutputServer#REQUEST_TYPES} through
 * {@link PeerObjectInputStream#readExternalizable}. The database- and
 * socket-backed behaviour (the {@link OutputServer#init} path, query handling,
 * and the accept loop) is integration territory and is not exercised here.
 *
 * <p>Registering a current server mutates the JVM-wide {@code current} singleton,
 * which other fs tests (for example {@code nextJob} with no server) read. It is
 * snapshotted before each test and restored afterwards via {@link OutputServerState}
 * so these tests neither depend on nor leak that shared state into other tests
 * running in the same JVM.
 */
public class OutputServerTest extends TestSuiteBase {

	/** Set by the static initializer of {@link InitializationSentinel}, and by nothing else. */
	private static final AtomicBoolean SENTINEL_INITIALIZED = new AtomicBoolean();

	/** The current-server singleton captured before each test. */
	private OutputServer savedCurrent;

	/**
	 * Captures the current-server singleton so it can be restored after the test,
	 * keeping the JVM-wide static state unchanged across test boundaries.
	 */
	@Before
	public void snapshotCurrentServer() {
		savedCurrent = OutputServer.getCurrentServer();
	}

	/**
	 * Restores the current-server singleton captured in
	 * {@link #snapshotCurrentServer()}.
	 */
	@After
	public void restoreCurrentServer() {
		OutputServerState.setCurrentServer(savedCurrent);
	}

	/**
	 * An {@link OutputServer} built with the no-argument constructor is not yet
	 * initialised, so it has no associated node server until
	 * {@link OutputServer#init} is called.
	 */
	@Test(timeout = 5000)
	public void uninitialisedServerHasNoNodeServer() {
		Assert.assertNull(new OutputServer().getNodeServer());
	}

	/**
	 * {@link OutputServer#setCurrentServer()} must publish the instance as the
	 * JVM-wide current server, and a later registration must replace it, so that
	 * {@link OutputServer#getCurrentServer()} always reflects the most recent
	 * registration.
	 */
	@Test(timeout = 5000)
	public void setCurrentServerPublishesMostRecentInstance() {
		OutputServer first = new OutputServer();
		first.setCurrentServer();
		Assert.assertSame(first, OutputServer.getCurrentServer());

		OutputServer second = new OutputServer();
		second.setCurrentServer();
		Assert.assertSame(second, OutputServer.getCurrentServer());
	}

	/**
	 * A query written the way a client writes one, its class name followed by
	 * its externalized form, is read back as a request.
	 *
	 * @throws Exception if the request cannot be written or read
	 */
	@Test(timeout = 5000)
	public void readRequestReadsQuery() throws Exception {
		Query sent = new Query("output", "taskId = 'a'");

		Externalizable request = readRequest(Query.class.getName(), sent::writeExternal);

		Assert.assertTrue(request instanceof Query);
		Assert.assertEquals("output", ((Query) request).getTable());
		Assert.assertEquals("taskId = 'a'", ((Query) request).getCondition());
	}

	/**
	 * A job output is read back as a request, including the {@code null} its
	 * externalized form writes where an object would go.
	 *
	 * @throws Exception if the request cannot be written or read
	 */
	@Test(timeout = 5000)
	public void readRequestReadsJobOutput() throws Exception {
		JobOutput sent = new JobOutput("task", "user", "", "result");

		Externalizable request = readRequest(JobOutput.class.getName(), sent::writeExternal);

		Assert.assertTrue(request instanceof JobOutput);
		Assert.assertEquals("task", ((JobOutput) request).getTaskId());
		Assert.assertEquals("result", ((JobOutput) request).getOutput());
	}

	/**
	 * A job output subtype that a job delivers, sent the way
	 * {@link io.flowtree.job.Output} sends it, is read back as that subtype with
	 * its own fields: a prompt longer than a modified UTF string can hold, and a
	 * {@code null} session ID.
	 *
	 * @throws Exception if the request cannot be written or read
	 */
	@Test(timeout = 5000)
	public void readRequestReadsCodingAgentJobOutput() throws Exception {
		String prompt = "p".repeat(70000);
		CodingAgentJobOutput sent = new CodingAgentJobOutput("task", prompt, "result", null, 3);

		Externalizable request = readRequest(CodingAgentJobOutput.class.getName(), sent::writeExternal);

		Assert.assertTrue(request instanceof CodingAgentJobOutput);
		CodingAgentJobOutput received = (CodingAgentJobOutput) request;
		Assert.assertEquals("task", received.getTaskId());
		Assert.assertEquals("result", received.getOutput());
		Assert.assertEquals(prompt, received.getPrompt());
		Assert.assertNull(received.getSessionId());
		Assert.assertEquals(3, received.getExitCode());
	}

	/**
	 * A coding agent job output whose prompt slot carries a serialized object
	 * instead of a string is refused at its class descriptor.
	 *
	 * @throws Exception if the request cannot be written
	 */
	@Test(timeout = 5000)
	public void readRequestRefusesObjectInCodingAgentJobOutputPrompt() throws Exception {
		JobOutput base = new JobOutput("task", "", "", "result");
		PeerStreamContent body = out -> {
			base.writeExternal(out);
			out.writeObject(new int[] { 1 });
			out.writeObject("session");
			out.writeInt(0);
		};

		try {
			readRequest(CodingAgentJobOutput.class.getName(), body);
			Assert.fail("expected the object to be refused");
		} catch (InvalidClassException expected) {
			// refused at its class descriptor
		}
	}

	/**
	 * A class name that names neither a query nor a job output is refused, and
	 * the named class is never initialized, let alone constructed.
	 *
	 * @throws Exception if the request cannot be written
	 */
	@Test(timeout = 5000)
	public void readRequestRefusesOtherClassesWithoutInitializingThem() throws Exception {
		try {
			readRequest(InitializationSentinel.class.getName(), PeerStreamContent.EMPTY);
			Assert.fail("expected the class to be refused");
		} catch (InvalidClassException expected) {
			Assert.assertFalse("the refused class must not be initialized", SENTINEL_INITIALIZED.get());
		}
	}

	/**
	 * A job output whose externalized form carries a serialized object where
	 * its {@code null} belongs is refused.
	 *
	 * @throws Exception if the request cannot be written
	 */
	@Test(timeout = 5000)
	public void readRequestRefusesSerializedObjectInsideRequest() throws Exception {
		PeerStreamContent body = out -> {
			out.writeUTF("task");
			out.writeUTF("user");
			out.writeUTF("");
			out.writeUTF("result");
			out.writeLong(0);
			out.writeObject(new int[] { 1 });
		};

		try {
			readRequest(JobOutput.class.getName(), body);
			Assert.fail("expected the object to be refused");
		} catch (InvalidClassException expected) {
			// refused at its class descriptor
		}
	}

	/**
	 * Writes a client request, the class name {@code type} followed by
	 * {@code body}, and reads it back the way the server does: through a
	 * {@link PeerObjectInputStream}, accepting only the
	 * {@link OutputServer#REQUEST_TYPES}.
	 *
	 * @param type the class name the client writes
	 * @param body what the client writes after the class name
	 * @return the request the server reads
	 * @throws IOException                  if the request cannot be written or read
	 * @throws ReflectiveOperationException if the named class cannot be found or constructed
	 */
	private static Externalizable readRequest(String type, PeerStreamContent body)
			throws IOException, ReflectiveOperationException {
		PeerStreamContent request = out -> {
			out.writeUTF(type);
			body.writeTo(out);
		};

		try (PeerObjectInputStream in = new PeerObjectInputStream(new ByteArrayInputStream(request.toBytes()))) {
			return in.readExternalizable(OutputServer.REQUEST_TYPES);
		}
	}

	/**
	 * A class that is neither a query nor a job output. Its static initializer
	 * sets {@link OutputServerTest#SENTINEL_INITIALIZED}, so a test can tell
	 * whether naming it in a request initialized it.
	 */
	public static class InitializationSentinel {
		static {
			SENTINEL_INITIALIZED.set(true);
		}
	}
}
