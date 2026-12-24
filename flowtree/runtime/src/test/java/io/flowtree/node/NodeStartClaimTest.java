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

import fi.iki.elonen.NanoHTTPD;
import io.flowtree.job.Job;
import io.flowtree.job.StartVerdict;
import io.flowtree.jobs.StartClaim;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Exercises {@link Node#claimStart(Job)} against a stub controller, covering what the worker
 * does with each {@link StartVerdict}.
 *
 * <p>The case that matters most is {@link StartVerdict#RETRY}: the controller may already
 * have granted the claim when its answer was lost, and it grants a repeated claim only to the
 * worker it granted. A job put back in the queue while the worker waits to ask again could be
 * relayed to a peer, whose claim would be refused, leaving the job started with nothing running
 * it. These tests assert that the job stays off the queue while its claim is retried.</p>
 *
 * <p>Each node is built standalone ({@code parent == null}), so no worker thread competes for its
 * queue; the claim is driven directly on a test thread.</p>
 *
 * @author Michael Murray
 */
public class NodeStartClaimTest extends TestSuiteBase {

	/** The stub controller started by the current test, stopped after it. */
	private NanoHTTPD controller;

	/** Stops the stub controller, if one was started. */
	@After
	public void stopController() {
		if (controller != null) controller.stop();
	}

	/**
	 * A claim that cannot be made is asked again while the job stays with the worker: it is not
	 * in the queue, where the relay loop could hand it to a peer, and it starts once the
	 * controller grants it.
	 *
	 * @throws Exception if the stub controller cannot start or the claim thread is interrupted
	 */
	@Test(timeout = 60000)
	public void retriedClaimKeepsJobOffTheQueueUntilGranted() throws Exception {
		AtomicInteger requests = new AtomicInteger();
		CountDownLatch firstAsked = new CountDownLatch(1);
		startController(() -> {
			firstAsked.countDown();
			return requests.incrementAndGet() == 1
					? NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE : NanoHTTPD.Response.Status.OK;
		});

		Node node = new Node(null, 0, 4, 4);
		Job job = job("job-retry");
		AtomicBoolean result = new AtomicBoolean();
		Thread claimant = new Thread(() -> result.set(node.claimStart(job)));
		claimant.start();

		Assert.assertTrue("the controller was asked", firstAsked.await(10, TimeUnit.SECONDS));
		Thread.sleep(500);
		Assert.assertFalse("a job whose claim is being retried is not queued for relay",
				node.hasJob("job-retry"));

		claimant.join(Node.START_CLAIM_RETRY_MILLIS + 20000);
		Assert.assertFalse("the claim finished", claimant.isAlive());
		Assert.assertTrue("the job starts once the retried claim is granted", result.get());
		Assert.assertEquals("asked once, then once more after the retry interval", 2, requests.get());
		Assert.assertNull("the started job was never put back in the queue", node.nextJob());
	}

	/**
	 * A refused claim drops the job: it is neither started nor queued, and the controller is
	 * asked only once.
	 *
	 * @throws IOException if the stub controller cannot start
	 */
	@Test(timeout = 30000)
	public void refusedClaimDropsJob() throws IOException {
		AtomicInteger requests = new AtomicInteger();
		startController(() -> {
			requests.incrementAndGet();
			return NanoHTTPD.Response.Status.CONFLICT;
		});

		Node node = new Node(null, 0, 4, 4);
		Assert.assertFalse("a refused job does not start", node.claimStart(job("job-refused")));
		Assert.assertEquals(1, requests.get());
		Assert.assertNull("a refused job is not kept", node.nextJob());
	}

	/**
	 * A granted claim starts the job on the first answer, and a job with no controller starts
	 * without asking.
	 *
	 * @throws IOException if the stub controller cannot start
	 */
	@Test(timeout = 30000)
	public void grantedClaimStartsJob() throws IOException {
		AtomicInteger requests = new AtomicInteger();
		startController(() -> {
			requests.incrementAndGet();
			return NanoHTTPD.Response.Status.OK;
		});

		Node node = new Node(null, 0, 4, 4);
		Assert.assertTrue(node.claimStart(job("job-granted")));
		Assert.assertEquals(1, requests.get());
		Assert.assertTrue("a job without a controller starts", node.claimStart(new LabeledTestJob("local")));
		Assert.assertEquals("no claim is made for a job without a controller", 1, requests.get());
		Assert.assertNull(node.nextJob());
	}

	/**
	 * Interrupting a worker while it waits to claim again returns the job to the head of the
	 * queue rather than losing it, and the job does not start.
	 *
	 * @throws Exception if the stub controller cannot start or the test thread is interrupted
	 */
	@Test(timeout = 30000)
	public void interruptedRetryRequeuesJobAtHead() throws Exception {
		CountDownLatch asked = new CountDownLatch(1);
		startController(() -> {
			asked.countDown();
			return NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE;
		});

		Node node = new Node(null, 0, 4, 4);
		LabeledTestJob behind = new LabeledTestJob("behind");
		node.addJob(behind);
		Job job = job("job-interrupted");
		AtomicBoolean result = new AtomicBoolean(true);
		List<Boolean> interruptFlag = Collections.synchronizedList(new ArrayList<>());
		Thread claimant = new Thread(() -> {
			result.set(node.claimStart(job));
			interruptFlag.add(Thread.currentThread().isInterrupted());
		});
		claimant.start();

		Assert.assertTrue(asked.await(10, TimeUnit.SECONDS));
		Thread.sleep(500);
		claimant.interrupt();
		claimant.join(10000);

		Assert.assertFalse("the claim finished", claimant.isAlive());
		Assert.assertFalse("an interrupted claim does not start the job", result.get());
		Assert.assertEquals("the interrupt is preserved", List.of(Boolean.TRUE), interruptFlag);
		Assert.assertSame("the job is back at the head of the queue", job, node.nextJob());
		Assert.assertSame("the job queued behind it is untouched", behind, node.nextJob());
		Assert.assertNull(node.nextJob());
	}

	/**
	 * A worker whose claim is being retried is busy: it reports a load of one and its group no
	 * free slot, so neither the group nor the controller offers it a job that would wait behind
	 * the claim. Once the claim is granted the job runs, and afterwards the worker is free again.
	 *
	 * @throws Exception if the stub controller cannot start or the test thread is interrupted
	 */
	@Test(timeout = 60000)
	public void retryingClaimOccupiesWorkerSlot() throws Exception {
		AtomicInteger requests = new AtomicInteger();
		CountDownLatch firstAsked = new CountDownLatch(1);
		startController(() -> {
			firstAsked.countDown();
			return requests.incrementAndGet() == 1
					? NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE : NanoHTTPD.Response.Status.OK;
		});

		NodeGroup group = offlineGroup();
		try {
			Node worker = group.getNodes()[0];
			Assert.assertEquals("an idle worker is a free slot", 1, group.getFreeSlotCount());

			Job job = job("job-slot");
			worker.addJob(job);
			Assert.assertTrue("the controller was asked", firstAsked.await(10, TimeUnit.SECONDS));
			Thread.sleep(500);

			Assert.assertFalse("the job is held by the worker, not queued", worker.hasJob("job-slot"));
			Assert.assertTrue("a worker retrying a claim is working", worker.isWorking());
			Assert.assertEquals("the claimed job counts toward the worker's load", 1, worker.getLoad());
			Assert.assertEquals("a worker retrying a claim is not a free slot", 0, group.getFreeSlotCount());

			job.getCompletableFuture().get(Node.START_CLAIM_RETRY_MILLIS + 20000, TimeUnit.MILLISECONDS);
			Assert.assertEquals("asked once, then once more after the retry interval", 2, requests.get());
			awaitIdle(worker);
			Assert.assertEquals("a worker whose job finished holds nothing", 0, worker.getLoad());
			Assert.assertEquals("a worker whose job finished is a free slot again", 1, group.getFreeSlotCount());
		} finally {
			group.stop();
		}
	}

	/**
	 * A worker whose claim is refused drops the job without running it and is free again at
	 * once: the slot the claim held is released.
	 *
	 * @throws Exception if the stub controller cannot start or the test thread is interrupted
	 */
	@Test(timeout = 30000)
	public void refusedClaimReleasesWorkerSlot() throws Exception {
		CountDownLatch asked = new CountDownLatch(1);
		startController(() -> {
			asked.countDown();
			return NanoHTTPD.Response.Status.CONFLICT;
		});

		NodeGroup group = offlineGroup();
		try {
			Node worker = group.getNodes()[0];
			Job job = job("job-refused-slot");
			worker.addJob(job);

			Assert.assertTrue("the controller was asked", asked.await(10, TimeUnit.SECONDS));
			awaitIdle(worker);
			Assert.assertFalse("a refused job does not run", job.getCompletableFuture().isDone());
			Assert.assertFalse("a refused job is not kept", worker.hasJob("job-refused-slot"));
			Assert.assertEquals("a worker whose claim was refused holds nothing", 0, worker.getLoad());
			Assert.assertEquals("a worker whose claim was refused is a free slot", 1, group.getFreeSlotCount());
		} finally {
			group.stop();
		}
	}

	/**
	 * Waits until {@code worker} stops working, failing the test after ten seconds.
	 *
	 * @param worker  the node to wait for
	 * @throws InterruptedException if the wait is interrupted
	 */
	private static void awaitIdle(Node worker) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 10000;
		while (worker.isWorking() && System.currentTimeMillis() < deadline) Thread.sleep(50);
		Assert.assertFalse("the worker becomes idle", worker.isWorking());
	}

	/**
	 * Returns a group of one worker node with no servers, whose worker thread starts when a job
	 * is added to it. The caller stops the group when it is done with it.
	 *
	 * @return the group
	 */
	private static NodeGroup offlineGroup() {
		Properties p = new Properties();
		p.setProperty("server.port", "0");
		p.setProperty("group.thread.sleep", "10000");
		p.setProperty("nodes.initial", "1");
		p.setProperty("nodes.jobs.max", "4");
		p.setProperty("servers.total", "0");
		return new NodeGroup(p, null);
	}

	/**
	 * Starts a stub controller that answers every request with the status {@code answer} gives.
	 *
	 * @param answer  supplies the status of each answer, called once per request
	 * @throws IOException if the server cannot listen
	 */
	private void startController(Answer answer) throws IOException {
		controller = new NanoHTTPD(0) {
			@Override
			public Response serve(IHTTPSession session) {
				return newFixedLengthResponse(answer.next(), MIME_PLAINTEXT, "");
			}
		};
		controller.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
	}

	/**
	 * Returns a job whose status URL points at the stub controller.
	 *
	 * @param taskId  the job id
	 * @return the job
	 */
	private Job job(String taskId) {
		String url = "http://localhost:" + controller.getListeningPort()
				+ "/api/workstreams/ws/jobs/" + taskId;
		return new LabeledTestJob(taskId) {
			@Override
			public StartVerdict claimStart(String worker) {
				return new StartClaim(url, getTaskId(), worker).request();
			}
		};
	}

	/** Supplies the status of each answer the stub controller gives. */
	@FunctionalInterface
	private interface Answer {
		/**
		 * Returns the status of the next answer.
		 *
		 * @return the status
		 */
		NanoHTTPD.Response.Status next();
	}
}
