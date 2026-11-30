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
import io.almostrealism.profile.OperationSource;
import io.almostrealism.profile.OperationTimingListener;
import io.almostrealism.profile.ScopeTimingListener;
import org.almostrealism.io.TimingMetric;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

/**
 * Tests that the readers of an {@link OperationProfileNode} (its operation sources, metadata
 * cache and merged metric) return consistent snapshots while other threads record into the
 * profile, and that those snapshots are detached from the node's own state.
 */
public class OperationProfileNodeConcurrentReadTests extends TestSuiteBase {

	/** Number of distinct operations each recording thread adds in the concurrent tests. */
	private static final int OPERATIONS = 3000;

	/**
	 * Before any compilation the sources and metadata are absent, and once recorded the maps
	 * returned are copies: changing them, or the source lists they hold, does not change the node.
	 */
	@Test(timeout = 10000)
	public void readersReturnDetachedSnapshots() {
		OperationProfileNode root = new OperationProfileNode("root");
		Assert.assertNull(root.getOperationSources());
		Assert.assertNull(root.getMetadata());
		Assert.assertEquals("", root.getMetadataDetail(null));
		Assert.assertEquals("unknown", root.getMetadataDetail("unknown"));

		OperationMetadata operation = new OperationMetadata("compiled", "compiled operation");
		root.recordCompilation(operation, null, "kernel source", 5000);

		Map<String, List<OperationSource>> sources = root.getOperationSources();
		Assert.assertEquals(1, sources.size());
		List<OperationSource> list = sources.values().iterator().next();
		Assert.assertEquals(1, list.size());
		Assert.assertEquals("kernel source", list.get(0).getSource());

		list.clear();
		sources.clear();
		Assert.assertEquals(1, root.getOperationSources().size());
		Assert.assertEquals(1, root.getOperationSources().values().iterator().next().size());

		Map<String, String> metadata = root.getMetadata();
		Assert.assertEquals(1, metadata.size());
		String key = metadata.keySet().iterator().next();
		String detail = metadata.get(key);
		Assert.assertEquals(detail, root.getMetadataDetail(key));

		metadata.clear();
		Assert.assertEquals(1, root.getMetadata().size());
		Assert.assertEquals(detail, root.getMetadataDetail(key));
	}

	/**
	 * A node with no metric and no children has no merged metric; once a child records runs,
	 * the merged metric of the parent is the merge of the child's entries.
	 */
	@Test(timeout = 10000)
	public void mergedMetricCombinesChildren() {
		OperationProfileNode root = new OperationProfileNode("root");
		Assert.assertNull(root.getMergedMetric());

		OperationMetadata first = new OperationMetadata("first", "first operation");
		OperationMetadata second = new OperationMetadata("second", "second operation");
		OperationTimingListener listener = root.getRuntimeListener();
		IntStream.range(0, 2).forEach(i -> listener.recordDuration(null, first, 1000));
		IntStream.range(0, 3).forEach(i -> listener.recordDuration(null, second, 1000));

		TimingMetric merged = root.getMergedMetric();
		Assert.assertNotNull(merged);
		double expected = root.getProfileNode(first).getMetric().getTotal()
				+ root.getProfileNode(second).getMetric().getTotal();
		Assert.assertTrue(expected > 0);
		Assert.assertEquals(expected, merged.getTotal(), 1e-12);
		Assert.assertEquals(2, merged.getEntries().size());
		Assert.assertFalse(root.summary().isEmpty());
	}

	/**
	 * A node without measured time reports a measured duration of zero; once a measured metric
	 * is set, the measured duration is that metric's total and it takes precedence as the
	 * merged metric over the children.
	 */
	@Test(timeout = 10000)
	public void measuredTimeTakesPrecedence() {
		OperationProfileNode root = new OperationProfileNode("root");
		Assert.assertEquals(0.0, root.getMeasuredDuration(), 0.0);
		root.getRuntimeListener().recordDuration(null, new OperationMetadata("child", "child operation"), 1000);

		TimingMetric measured = new TimingMetric();
		measured.addEntry("root", 2_000_000_000L);
		root.setMeasuredTime(measured);

		Assert.assertSame(measured, root.getMeasuredTime());
		Assert.assertTrue(measured.getTotal() > 0);
		Assert.assertEquals(measured.getTotal(), root.getMeasuredDuration(), 0.0);
		Assert.assertSame(measured, root.getMergedMetric());

		root.setMeasuredTime(null);
		Assert.assertEquals(0.0, root.getMeasuredDuration(), 0.0);
		Assert.assertNotSame(measured, root.getMergedMetric());
	}

	/**
	 * The setters copy their arguments: modifying the map passed to {@link
	 * OperationProfileNode#setMetadata} or {@link OperationProfileNode#setOperationSources},
	 * or a source list inside it, afterwards does not change the node, and {@code null}
	 * clears the state.
	 */
	@Test(timeout = 10000)
	public void settersCopyCallerOwnedState() {
		OperationProfileNode source = new OperationProfileNode("source");
		source.recordCompilation(new OperationMetadata("compiled", "compiled operation"),
				null, "kernel source", 5000);

		Map<String, List<OperationSource>> sources = source.getOperationSources();
		Map<String, String> metadata = new HashMap<>();
		metadata.put("key", "detail");

		OperationProfileNode root = new OperationProfileNode("root");
		root.setOperationSources(sources);
		root.setMetadata(metadata);

		sources.values().iterator().next().clear();
		sources.put("extra", new ArrayList<>());
		metadata.put("other", "other detail");
		metadata.put("key", "changed");

		Assert.assertEquals(1, root.getOperationSources().size());
		Assert.assertEquals("kernel source",
				root.getOperationSources().values().iterator().next().get(0).getSource());
		Assert.assertEquals(1, root.getMetadata().size());
		Assert.assertEquals("detail", root.getMetadataDetail("key"));
		Assert.assertEquals("other", root.getMetadataDetail("other"));

		root.setOperationSources(null);
		root.setMetadata(null);
		Assert.assertNull(root.getOperationSources());
		Assert.assertNull(root.getMetadata());
	}

	/**
	 * Non-exclusive stage times recorded by several threads at once all land in a single stage
	 * detail metric, and a metric installed with {@link OperationProfileNode#setStageDetailTime}
	 * is the one later stages are recorded into rather than being replaced.
	 */
	@Test(timeout = 60000)
	public void stageDetailRecordedConcurrently() throws InterruptedException {
		OperationProfileNode root = new OperationProfileNode("root");
		OperationMetadata operation = new OperationMetadata("staged", "staged operation");
		Assert.assertNull(root.getProfileNode(operation).getStageDetailTime());

		ScopeTimingListener listener = root.getScopeListener(false);
		int threads = 4;
		AtomicReference<Throwable> failure = new AtomicReference<>();
		List<Thread> workers = new ArrayList<>();
		for (int t = 0; t < threads; t++) {
			Thread worker = new Thread(() -> {
				try {
					IntStream.range(0, OPERATIONS).forEach(i ->
							listener.recordDuration(operation, operation, "optimize", 1000));
				} catch (Throwable e) {
					failure.set(e);
				}
			});
			workers.add(worker);
			worker.start();
		}

		for (Thread worker : workers) worker.join();
		Assert.assertNull(failure.get());

		OperationProfileNode node = root.getProfileNode(operation);
		TimingMetric stages = node.getStageDetailTime();
		Assert.assertNotNull(stages);
		Assert.assertEquals(threads * OPERATIONS, stages.getCounts().get("optimize").intValue());

		TimingMetric installed = new TimingMetric();
		node.setStageDetailTime(installed);
		listener.recordDuration(operation, operation, "compile", 1000);
		Assert.assertSame(installed, node.getStageDetailTime());
		Assert.assertEquals(1, installed.getCounts().get("compile").intValue());
		Assert.assertNull(installed.getCounts().get("optimize"));
	}

	/**
	 * Iterating the operation sources while another thread compiles new operations never fails,
	 * every snapshot is no larger than the final map, and the final map holds every operation.
	 */
	@Test(timeout = 60000)
	public void sourcesReadableWhileCompiling() throws InterruptedException, IOException {
		OperationProfileNode root = new OperationProfileNode("root");
		AtomicReference<Throwable> failure = new AtomicReference<>();

		Thread compiler = new Thread(() -> {
			try {
				IntStream.range(0, OPERATIONS).forEach(i -> root.recordCompilation(
						new OperationMetadata("kernel_" + i, "kernel " + i), null, "source " + i, 1000));
			} catch (Throwable t) {
				failure.set(t);
			}
		});
		compiler.start();

		while (compiler.isAlive()) {
			Map<String, List<OperationSource>> sources = root.getOperationSources();
			if (sources == null) continue;

			int total = 0;
			for (List<OperationSource> list : sources.values()) {
				for (OperationSource source : list) {
					Assert.assertTrue(source.getSource().startsWith("source "));
					total++;
				}
			}

			Assert.assertTrue(total <= OPERATIONS);
			Map<String, String> metadata = root.getMetadata();
			if (metadata != null) {
				metadata.values().forEach(Assert::assertNotNull);
			}
		}

		compiler.join();
		Assert.assertNull(failure.get());
		Assert.assertEquals(OPERATIONS, root.getOperationSources().size());
		Assert.assertEquals(OPERATIONS, root.getMetadata().size());

		File file = new File(Files.createTempDirectory("profile-sources").toFile(), "profile.xml");
		root.save(file);
		Assert.assertEquals(OPERATIONS, OperationProfileNode.load(file).getOperationSources().size());
	}
}
