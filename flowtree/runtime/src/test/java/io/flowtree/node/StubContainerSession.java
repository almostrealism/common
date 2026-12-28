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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A {@link ContainerSession} over a canned output string and a configured exit code,
 * optionally blocking the exit so a cancellation can reach it mid-run. Shared by
 * {@link DockerNodeTest} and {@link ColimaNodeTest}.
 *
 * @author  Michael Murray
 */
final class StubContainerSession implements ContainerSession {

	/** The canned combined output the container "emitted". */
	private final String output;

	/** The exit status returned by {@link #awaitExit()}. */
	private final int exitCode;

	/** Released to let {@link #awaitExit()} return; pre-released unless blocking. */
	final CountDownLatch exitGate;

	/** Counted down when {@link #awaitExit()} is entered, so a test can synchronize. */
	final CountDownLatch reachedExit = new CountDownLatch(1);

	/** The container name, assigned when the launcher starts this session. */
	private String name = "unnamed";

	/** Set once the reader {@link #output()} handed out has been closed. */
	final AtomicBoolean outputClosed = new AtomicBoolean(false);

	/** Thrown from {@link #awaitExit()} when set, as an undelivered encoded job. */
	private IOException deliveryFailure;

	/** Thrown from the output reader's first read when set, as a broken output pipe. */
	private IOException readFailure;

	/**
	 * @param output    the canned output, or {@code null} for none.
	 * @param exitCode  the exit status to report.
	 * @param exitGate  the gate controlling when {@link #awaitExit()} returns.
	 */
	private StubContainerSession(String output, int exitCode, CountDownLatch exitGate) {
		this.output = output == null ? "" : output;
		this.exitCode = exitCode;
		this.exitGate = exitGate;
	}

	/**
	 * Returns a session whose exit returns immediately.
	 *
	 * @param exitCode  the exit status to report.
	 * @param output    the canned output line, or {@code null} for none.
	 * @return  a session whose exit returns immediately.
	 */
	static StubContainerSession completing(int exitCode, String output) {
		CountDownLatch open = new CountDownLatch(0);
		return new StubContainerSession(output, exitCode, open);
	}

	/**
	 * Returns a session whose exit blocks until its gate is counted down.
	 *
	 * @param exitCode  the exit status to report once released.
	 * @param output    the canned output line, or {@code null} for none.
	 * @return  a session whose exit blocks until its gate is counted down.
	 */
	static StubContainerSession blockingExit(int exitCode, String output) {
		return new StubContainerSession(output, exitCode, new CountDownLatch(1));
	}

	/**
	 * Assigns the container name the launcher started this session with.
	 *
	 * @param name  the container name assigned by the launcher.
	 * @return  this session.
	 */
	StubContainerSession named(String name) {
		this.name = name;
		return this;
	}

	/**
	 * Makes the reader {@link #output()} hands out fail on its first read, as a broken
	 * output pipe does while the worker process is still running.
	 *
	 * @param failure  the read failure to throw.
	 * @return  this session.
	 */
	StubContainerSession failingRead(IOException failure) {
		this.readFailure = failure;
		return this;
	}

	@Override
	public BufferedReader output() {
		IOException failure = readFailure;
		return new BufferedReader(new StringReader(output)) {
			@Override
			public String readLine() throws IOException {
				if (failure != null) throw failure;
				return super.readLine();
			}

			@Override
			public void close() throws IOException {
				outputClosed.set(true);
				super.close();
			}
		};
	}

	/**
	 * Makes {@link #awaitExit()} report that the encoded job never reached the
	 * container, as the real launcher does when its input write fails.
	 *
	 * @param failure  the delivery failure to throw.
	 * @return  this session.
	 */
	StubContainerSession failingDelivery(IOException failure) {
		this.deliveryFailure = failure;
		return this;
	}

	@Override
	public int awaitExit() throws InterruptedException, IOException {
		reachedExit.countDown();
		exitGate.await();
		if (deliveryFailure != null) throw deliveryFailure;
		return exitCode;
	}

	@Override
	public String name() {
		return name;
	}
}
