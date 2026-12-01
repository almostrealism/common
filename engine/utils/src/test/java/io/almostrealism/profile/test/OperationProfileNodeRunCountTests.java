/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.almostrealism.profile.test;

import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.profile.OperationTimingListener;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;

/**
 * Tests for {@link OperationProfileNode#getRunCount()}, which counts the operation invocations
 * the runtime listener recorded across a profile subtree, excluding compilation entries.
 */
public class OperationProfileNodeRunCountTests extends TestSuiteBase {

	/**
	 * Runs recorded at a node and at its nested child are summed over the subtree, compilation
	 * entries are not counted, and the count survives a save and reload of the profile.
	 */
	@Test(timeout = 10000)
	public void countsRunsAcrossSubtree() throws IOException {
		OperationProfileNode root = new OperationProfileNode("root");
		OperationMetadata parent = new OperationMetadata("parent", "parent operation");
		OperationMetadata child = new OperationMetadata("child", "child operation");
		root.getProfileNode(parent).addChild(child);
		Assert.assertEquals(0, root.getRunCount());

		OperationTimingListener listener = root.getRuntimeListener();
		IntStream.range(0, 2).forEach(i -> listener.recordDuration(null, parent, 1000));
		IntStream.range(0, 3).forEach(i -> listener.recordDuration(parent, child, 1000));
		root.recordCompilation(child, null, "kernel source", 5000);

		Assert.assertEquals(5, root.getRunCount());
		Assert.assertEquals(5, root.getProfileNode(parent).getRunCount());
		Assert.assertEquals(3, root.getProfileNode(parent).getProfileNode(child).getRunCount());

		File file = new File(Files.createTempDirectory("profile-runs").toFile(), "profile.xml");
		root.save(file);
		Assert.assertEquals(5, OperationProfileNode.load(file).getRunCount());
	}

	/**
	 * Counting while another thread records runs neither fails nor loses a run: every reading is
	 * between zero and the final total, and the count once recording ends is exact.
	 */
	@Test(timeout = 30000)
	public void countsWhileRecordingConcurrently() throws InterruptedException {
		OperationProfileNode root = new OperationProfileNode("root");
		OperationMetadata operation = new OperationMetadata("operation", "recorded operation");
		root.getProfileNode(operation);
		OperationTimingListener listener = root.getRuntimeListener();
		int runs = 20000;

		Thread recorder = new Thread(() -> IntStream.range(0, runs)
				.forEach(i -> listener.recordDuration(null, operation, 1000)));
		recorder.start();
		while (recorder.isAlive()) {
			long count = root.getRunCount();
			Assert.assertTrue(count >= 0 && count <= runs);
		}

		recorder.join();
		Assert.assertEquals(runs, root.getRunCount());
	}

	/**
	 * Runs recorded by several threads at once, each for operations the profile has not seen
	 * before, are all counted. This is how kernels report on the native backend: independent
	 * dispatches complete on different coordinating threads, and the first run of each one
	 * creates its node. Every operation must end up with exactly its own runs.
	 */
	@Test(timeout = 60000)
	public void countsRunsOfNewOperationsRecordedConcurrently() throws InterruptedException {
		int threads = 8;
		int operationsPerThread = 200;
		int runsPerOperation = 5;

		for (int round = 0; round < 10; round++) {
			OperationProfileNode root = new OperationProfileNode("root");
			OperationTimingListener listener = root.getRuntimeListener();
			OperationMetadata[][] operations = new OperationMetadata[threads][operationsPerThread];
			IntStream.range(0, threads).forEach(t -> IntStream.range(0, operationsPerThread).forEach(o ->
					operations[t][o] = new OperationMetadata("op_" + t + "_" + o, "operation " + t + "/" + o)));

			CountDownLatch start = new CountDownLatch(1);
			List<Thread> recorders = new ArrayList<>();
			IntStream.range(0, threads).forEach(t -> {
				Thread recorder = new Thread(() -> {
					try {
						start.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return;
					}

					IntStream.range(0, runsPerOperation).forEach(r -> IntStream.range(0, operationsPerThread)
							.forEach(o -> listener.recordDuration(null, operations[t][o], 1000)));
				});
				recorders.add(recorder);
				recorder.start();
			});

			start.countDown();
			for (Thread recorder : recorders) recorder.join();

			Assert.assertEquals((long) threads * operationsPerThread * runsPerOperation, root.getRunCount());
			for (OperationMetadata[] row : operations) {
				for (OperationMetadata operation : row) {
					Assert.assertEquals(runsPerOperation, root.getProfileNode(operation).getRunCount());
				}
			}
		}
	}
}
