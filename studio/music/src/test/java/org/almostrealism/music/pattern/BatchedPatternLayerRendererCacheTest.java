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

package org.almostrealism.music.pattern;

import org.almostrealism.audio.BatchedPatternRenderer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests how {@link BatchedPatternLayerRenderer#dispatchOn} coordinates with
 * {@link BatchedPatternLayerRenderer#clearCompiledRenderers()}: a dispatch only ever runs on
 * the renderer currently cached for its shape, and a release waits for a dispatch already
 * holding a renderer. None of these tests evaluates a kernel; they observe which renderer
 * instance a dispatch receives and when the release completes.
 */
public class BatchedPatternLayerRendererCacheTest extends TestSuiteBase {
	/** The note-count bucket of the shape under test. */
	private static final int BUCKET = 64;

	/** The per-note source length of the shape under test. */
	private static final int SOURCE_LENGTH = BatchedPatternLayerRenderer.SOURCE_BUCKET;

	/** The window width of the shape under test. */
	private static final int TARGET_LENGTH = 256;

	/** The sample rate of the layer renderer under test. */
	private static final int SAMPLE_RATE = 44100;

	/** The filter order of the layer renderer under test. */
	private static final int FILTER_ORDER = 40;

	/** Repeated dispatches of one shape run on the one cached renderer. */
	@Test(timeout = 60000)
	public void dispatchesOfOneShapeShareTheCachedRenderer() {
		BatchedPatternLayerRenderer layer = new BatchedPatternLayerRenderer(SAMPLE_RATE, FILTER_ORDER);
		BatchedPatternLayerRenderer.clearCompiledRenderers();

		try {
			List<BatchedPatternRenderer> used = new ArrayList<>();
			layer.dispatchOn(BUCKET, SOURCE_LENGTH, TARGET_LENGTH, used::add);
			layer.dispatchOn(BUCKET, SOURCE_LENGTH, TARGET_LENGTH, used::add);

			Assert.assertEquals("each dispatch runs exactly once", 2, used.size());
			Assert.assertSame("both dispatches use one renderer", used.get(0), used.get(1));
			Assert.assertSame("the renderer used is the cached one",
					layer.rendererFor(BUCKET, SOURCE_LENGTH, TARGET_LENGTH), used.get(0));
			Assert.assertEquals(1, BatchedPatternLayerRenderer.compiledRendererCount());
		} finally {
			BatchedPatternLayerRenderer.clearCompiledRenderers();
		}
	}

	/**
	 * A renderer looked up before a release is not used by a later dispatch: the dispatch runs
	 * once, on a newly cached renderer, so the evicted renderer is never rebuilt outside the
	 * cache where nothing would destroy it.
	 */
	@Test(timeout = 60000)
	public void dispatchSkipsRendererEvictedBeforeItRuns() {
		BatchedPatternLayerRenderer layer = new BatchedPatternLayerRenderer(SAMPLE_RATE, FILTER_ORDER);
		BatchedPatternLayerRenderer.clearCompiledRenderers();

		try {
			BatchedPatternRenderer stale = layer.rendererFor(BUCKET, SOURCE_LENGTH, TARGET_LENGTH);
			BatchedPatternLayerRenderer.clearCompiledRenderers();
			Assert.assertEquals(0, BatchedPatternLayerRenderer.compiledRendererCount());

			AtomicInteger runs = new AtomicInteger();
			AtomicReference<BatchedPatternRenderer> used = new AtomicReference<>();
			layer.dispatchOn(BUCKET, SOURCE_LENGTH, TARGET_LENGTH, r -> {
				runs.incrementAndGet();
				used.set(r);
			});

			Assert.assertEquals("the dispatch runs exactly once", 1, runs.get());
			Assert.assertNotSame("the evicted renderer must not be used", stale, used.get());
			Assert.assertSame("the dispatch uses the renderer now cached",
					layer.rendererFor(BUCKET, SOURCE_LENGTH, TARGET_LENGTH), used.get());
			Assert.assertEquals(1, BatchedPatternLayerRenderer.compiledRendererCount());
		} finally {
			BatchedPatternLayerRenderer.clearCompiledRenderers();
		}
	}

	/**
	 * A release that begins while a dispatch holds a renderer does not complete until that
	 * dispatch has finished, and afterwards the shape is no longer cached, so the next dispatch
	 * receives a different renderer.
	 *
	 * @throws InterruptedException if the test thread is interrupted while waiting
	 */
	@Test(timeout = 60000)
	public void releaseWaitsForDispatchInProgress() throws InterruptedException {
		BatchedPatternLayerRenderer layer = new BatchedPatternLayerRenderer(SAMPLE_RATE, FILTER_ORDER);
		BatchedPatternLayerRenderer.clearCompiledRenderers();

		CountDownLatch dispatching = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		AtomicReference<BatchedPatternRenderer> first = new AtomicReference<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();

		Thread dispatcher = new Thread(() -> {
			try {
				layer.dispatchOn(BUCKET, SOURCE_LENGTH, TARGET_LENGTH, r -> {
					first.set(r);
					dispatching.countDown();
					try {
						finish.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				});
			} catch (Throwable t) {
				failure.set(t);
			}
		});

		Thread releaser = new Thread(BatchedPatternLayerRenderer::clearCompiledRenderers);

		try {
			dispatcher.start();
			Assert.assertTrue("the dispatch must start", dispatching.await(30, TimeUnit.SECONDS));

			releaser.start();
			releaser.join(500);
			Assert.assertTrue("the release must wait for the dispatch in progress", releaser.isAlive());

			finish.countDown();
			dispatcher.join(30000);
			releaser.join(30000);
			Assert.assertFalse("the release must complete once the dispatch ends", releaser.isAlive());
			Assert.assertNull("the dispatch must not fail", failure.get());

			AtomicReference<BatchedPatternRenderer> next = new AtomicReference<>();
			layer.dispatchOn(BUCKET, SOURCE_LENGTH, TARGET_LENGTH, next::set);
			Assert.assertNotSame("a dispatch after the release uses a new renderer", first.get(), next.get());
		} finally {
			finish.countDown();
			dispatcher.join(30000);
			releaser.join(30000);
			BatchedPatternLayerRenderer.clearCompiledRenderers();
		}
	}
}
