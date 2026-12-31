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

package org.almostrealism.audio;

import io.almostrealism.concurrent.Delivery;
import org.almostrealism.audio.benchmark.PatternRenderingFloorBenchmark;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

/**
 * Verifies that {@link org.almostrealism.audio.BatchedPatternRenderer#buildBatchedChain} produces output
 * acoustically equivalent to sequential per-note resample {@literal ->} lowPass filter {@literal ->}
 * volume envelope {@literal ->} accumulate evaluation on the same workload.
 *
 * <p>Both paths use identical pre-materialized per-row filter cutoff envelopes and
 * volume envelopes, so any difference is due to floating-point addition-order
 * variation in the batched reduction. The RMS tolerance ({@code 1e-4}) is tight
 * enough to catch a real regression but tolerant of such precision differences.</p>
 *
 * @see org.almostrealism.audio.BatchedPatternRenderer
 */
public class BatchedPatternRendererTest extends TestSuiteBase implements TemporalFeatures {

	/** Number of notes in the synthetic workload. */
	private static final int N = 8;

	/** Source samples per note before resampling. */
	private static final int SOURCE_LENGTH = 2048;

	/** Target samples per note after resampling. */
	private static final int TARGET_LENGTH = 1024;

	/** Audio sample rate — uses the configured {@link OutputLine#sampleRate} so tests adapt to any future default change. */
	private static final int SAMPLE_RATE = OutputLine.sampleRate;

	/** FIR filter order matching production {@code EfxManager.filterOrder}. */
	private static final int FILTER_ORDER = 40;

	/** Per-note layer count matching production {@code BatchedNoteInputs.LAYERS}. */
	private static final int LAYERS = 3;

	/**
	 * Acoustic equivalence test: generates a synthetic workload of {@value #N} notes
	 * with distinct source buffers, pitch ratios (1.0 – 1.7), and per-row ADSR envelopes;
	 * runs both the sequential per-note pipeline and
	 * {@link BatchedPatternRenderer#buildBatchedChain} on the same inputs; and asserts the
	 * RMS difference is below {@code 1e-4}.
	 *
	 * <p>Per-note pipeline order: resample → lowPass(per-sample cutoff) →
	 * elementwise volume multiply → accumulate into output buffer.</p>
	 *
	 * <p>Batched pipeline: all four kernels in one compiled
	 * {@link CollectionProducer} via {@link BatchedPatternRenderer#buildBatchedChain}.</p>
	 */
	@Test(timeout = 120000)
	@TestDepth(2)
	public void testAcousticEquivalence() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				N, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);

		Random rng = new Random(42L);

		// Build N distinct random source buffers of shape [SOURCE_LENGTH].
		PackedCollection[] sources = new PackedCollection[N];
		for (int n = 0; n < N; n++) {
			sources[n] = rand(shape(SOURCE_LENGTH), rng).multiply(2.0).add(-1.0).evaluate();
		}

		// Per-note pitch ratios: 1.0, 1.1, ..., 1.7.
		// Max source index = floor(1023 × 1.7) + 1 = 1740 < SOURCE_LENGTH — in bounds.
		double[] ratioValues = new double[N];
		for (int n = 0; n < N; n++) {
			ratioValues[n] = 1.0 + n * 0.1;
		}
		PackedCollection ratios = integers(0, N).multiply(0.1).add(1.0).evaluate();

		// Per-row filter cutoff envelopes: shape [N, TARGET_LENGTH].
		// Each row is an ADSR-shaped Hz curve with distinct peak, sustain, and base values.
		PackedCollection filterCutoffs = new PackedCollection(shape(N, TARGET_LENGTH));
		for (int n = 0; n < N; n++) {
			double peak = 4000.0 + n * 600.0;
			double sustain = 800.0 + n * 200.0;
			double base = 150.0 + n * 50.0;
			filterCutoffs.setFrom(n * TARGET_LENGTH,
					PatternRenderingFloorBenchmark.adsrShape(TARGET_LENGTH,
							base, peak, sustain, base,
							0.05 + n * 0.005, 0.10 + n * 0.005, 0.15 + n * 0.005));
		}

		// Per-row volume envelopes: shape [N, TARGET_LENGTH].
		PackedCollection volumeEnvelopes = new PackedCollection(shape(N, TARGET_LENGTH));
		for (int n = 0; n < N; n++) {
			double sustain = 0.4 + n * 0.05;
			volumeEnvelopes.setFrom(n * TARGET_LENGTH,
					PatternRenderingFloorBenchmark.adsrShape(TARGET_LENGTH,
							0.0, 1.0, sustain, 0.0,
							0.05 + n * 0.005, 0.10 + n * 0.005, 0.15 + n * 0.005));
		}

		// ── Per-note sequential reference path ────────────────────────────────
		// For each note: resample → lowPass(cutoff) → × volume → accumulate.
		double[] reference = new double[TARGET_LENGTH];
		BatchedSignalChainFactory singleNote = new BatchedSignalChainFactory(
				1, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);
		for (int n = 0; n < N; n++) {
			// Resample source[n] to [TARGET_LENGTH] using note n's ratio.
			PackedCollection resampled =
					singleNote.resample(sources[n], c(ratioValues[n]), null, null)
							.get().evaluate();

			// Row n of filterCutoffs, as a view rather than a copy back through the host.
			PackedCollection cutoffN =
					filterCutoffs.range(shape(TARGET_LENGTH), n * TARGET_LENGTH);

			// Apply filter envelope: lowPass with per-sample Hz cutoff from cutoffN.
			PackedCollection filtered =
					c(lowPass(traverseEach(cp(resampled)), cp(cutoffN), SAMPLE_RATE, FILTER_ORDER))
							.reshape(shape(TARGET_LENGTH))
							.get().evaluate();

			// Row n of volumeEnvelopes, as a view rather than a copy back through the host.
			PackedCollection volN =
					volumeEnvelopes.range(shape(TARGET_LENGTH), n * TARGET_LENGTH);

			// Apply volume envelope: elementwise multiply.
			PackedCollection voiced = cp(filtered).multiply(cp(volN)).get().evaluate();

			// Accumulate into the reference output buffer.
			for (int i = 0; i < TARGET_LENGTH; i++) {
				reference[i] += voiced.toDouble(i);
			}
		}

		// ── Batched 4-kernel chain path ───────────────────────────────────────
		// Pack raw source buffers into batchedSource [N, SOURCE_LENGTH], then
		// evaluate the full resample → filter → volume → reduce chain in one shot.
		PackedCollection batchedSource = new PackedCollection(shape(N, SOURCE_LENGTH));
		for (int n = 0; n < N; n++) {
			batchedSource.setFrom(n * SOURCE_LENGTH, sources[n]);
		}

		PackedCollection batchedOutput =
				renderer.buildBatchedChain(batchedSource, ratios, filterCutoffs, volumeEnvelopes)
						.get().evaluate();

		// ── Acoustic equivalence assertion ────────────────────────────────────
		double sumSqDiff = 0.0;
		double sumSqRef = 0.0;
		for (int i = 0; i < TARGET_LENGTH; i++) {
			double diff = reference[i] - batchedOutput.toDouble(i);
			sumSqDiff += diff * diff;
			sumSqRef += reference[i] * reference[i];
		}
		double rms = Math.sqrt(sumSqDiff / TARGET_LENGTH);
		double refRms = Math.sqrt(sumSqRef / TARGET_LENGTH);

		log("BatchedPatternRenderer acoustic equivalence:");
		log(String.format("  Reference RMS: %.6f", refRms));
		log(String.format("  Difference RMS: %.6f", rms));
		if (refRms > 1e-10) {
			log(String.format("  Relative difference: %.2e", rms / refRms));
		}

		Assert.assertTrue(
				"Batched chain RMS difference from per-note reference exceeds 1e-4 (got " + rms + ")",
				rms < 1e-4);
	}

	/**
	 * Verifies that {@link BatchedPatternRenderer#clearSssSources()} and
	 * {@link BatchedPatternRenderer#clearPercSources()} zero every element of every bound source
	 * buffer. These batch the per-layer zeroing into one compile-once assignment, so this test fills
	 * the buffers with non-zero data first (a partial, missed, or incompletely-drained clear would
	 * leave a non-zero element behind) and clears twice to confirm the cached operation re-runs.
	 */
	@Test(timeout = 120000)
	@TestDepth(2)
	public void testBatchedClearZeroesBoundSources() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				N, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);

		renderer.sssDispatch(LAYERS);
		PackedCollection[] sssSources = renderer.getSssSources();

		fillNonZero(sssSources);
		renderer.clearSssSources();
		assertAllZero("sss", sssSources);

		// Refill and clear again: the clear is compiled once and re-run every tick.
		fillNonZero(sssSources);
		renderer.clearSssSources();
		assertAllZero("sss second run", sssSources);

		renderer.percDispatch(LAYERS, true);
		PackedCollection[] percSources = renderer.getPercSources();

		fillNonZero(percSources);
		renderer.clearPercSources();
		assertAllZero("perc", percSources);
	}

	/**
	 * {@link BatchedPatternRenderer#prepareSssSources(int)} and
	 * {@link BatchedPatternRenderer#preparePercSources(int)} are refused before their dispatch
	 * has built the bound buffers. Once built, they return exactly the bound buffers the
	 * dispatch reads, with every element zeroed. That includes rows an earlier, larger dispatch
	 * wrote, which a later preparation for fewer notes must still clear.
	 */
	@Test(timeout = 120000)
	public void prepareSourcesRequiresDispatchAndZeroesBoundSources() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				N, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);

		try {
			assertRefused(IllegalStateException.class, () -> renderer.prepareSssSources(1));
			assertRefused(IllegalStateException.class, () -> renderer.preparePercSources(1));

			renderer.sssDispatch(LAYERS);
			fillNonZero(renderer.getSssSources());
			PackedCollection[] sss = renderer.prepareSssSources(N);
			Assert.assertArrayEquals("prepared sss buffers must be the bound buffers",
					renderer.getSssSources(), sss);
			assertAllZero("sss first preparation", sss);

			fillNonZero(sss);
			assertAllZero("sss fewer notes", renderer.prepareSssSources(1));
			assertRefused(IllegalArgumentException.class, () -> renderer.prepareSssSources(N + 1));

			renderer.percDispatch(LAYERS, false);
			fillNonZero(renderer.getPercSources());
			PackedCollection[] perc = renderer.preparePercSources(N / 2);
			Assert.assertArrayEquals("prepared percussion buffers must be the bound buffers",
					renderer.getPercSources(), perc);
			assertAllZero("perc first preparation", perc);
		} finally {
			renderer.destroy();
		}
	}

	/**
	 * A dispatch requested into the renderer's window ({@link BatchedPatternRenderer#requestPercWindow})
	 * delivers the same window as evaluating it on its own. The window belongs to the renderer:
	 * every request writes the same {@code [targetLength]} buffer, destroying the renderer releases
	 * it, and the next request builds a new one, as the renderer's other buffers are rebuilt after
	 * a release.
	 */
	@Test(timeout = 120000)
	public void requestedWindowMatchesEvaluation() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				N, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);

		try {
			prepareDryPercussion(renderer);

			double[] evaluated = renderer.percDispatch(LAYERS, false).evaluate().toArray(0, TARGET_LENGTH);

			PackedCollection window = renderer.requestPercWindow(LAYERS, false).awaitCompletedValue();
			Assert.assertEquals(TARGET_LENGTH, window.getShape().getTotalSize());
			double[] written = window.toArray(0, TARGET_LENGTH);

			Assert.assertTrue("the window must not be silent",
					Arrays.stream(evaluated).anyMatch(v -> Math.abs(v) > 1e-6));
			for (int i = 0; i < TARGET_LENGTH; i++) {
				assertEquals("window frame " + i, evaluated[i], written[i]);
			}

			PackedCollection again = renderer.requestPercWindow(LAYERS, false).awaitCompletedValue();
			Assert.assertSame("the renderer must own one window buffer",
					window.getRootDelegate(), again.getRootDelegate());

			renderer.destroy();
			Assert.assertTrue("destroying the renderer must release the window buffer", window.isDestroyed());

			PackedCollection rebuilt = renderer.requestPercWindow(LAYERS, false).awaitCompletedValue();
			Assert.assertNotSame("a released window buffer must be rebuilt",
					window.getRootDelegate(), rebuilt.getRootDelegate());
			Assert.assertFalse("the rebuilt window buffer must be usable", rebuilt.isDestroyed());
		} finally {
			renderer.destroy();
		}
	}

	/**
	 * Destroying the renderer while a requested window has not been waited for releases the
	 * window only once that dispatch has settled: the destroy returns normally, the window is
	 * released, and the next request rebuilds a window that again matches the evaluated dispatch.
	 */
	@Test(timeout = 120000)
	public void destroyWithOutstandingWindowRequest() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				N, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);

		try {
			prepareDryPercussion(renderer);

			PackedCollection outstanding = renderer.requestPercWindow(LAYERS, false).awaitValue();
			renderer.destroy();
			Assert.assertTrue("destroying the renderer must release the outstanding window",
					outstanding.isDestroyed());

			prepareDryPercussion(renderer);

			double[] evaluated = renderer.percDispatch(LAYERS, false).evaluate().toArray(0, TARGET_LENGTH);
			double[] written = renderer.requestPercWindow(LAYERS, false)
					.awaitCompletedValue().toArray(0, TARGET_LENGTH);
			Assert.assertTrue("the window must not be silent",
					Arrays.stream(evaluated).anyMatch(v -> Math.abs(v) > 1e-6));
			for (int i = 0; i < TARGET_LENGTH; i++) {
				assertEquals("window frame " + i, evaluated[i], written[i]);
			}
		} finally {
			renderer.destroy();
		}
	}

	/**
	 * The SSS dispatch requested into the renderer's window ({@link BatchedPatternRenderer#requestSssWindow})
	 * delivers the same window as evaluating it on its own, and writes the one window buffer the
	 * percussion dispatches are also requested into.
	 */
	@Test(timeout = 120000)
	public void requestedSssWindowMatchesEvaluation() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				N, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);

		try {
			double[] evaluated = renderer.sssDispatch(LAYERS).evaluate().toArray(0, TARGET_LENGTH);

			PackedCollection window = renderer.requestSssWindow(LAYERS).awaitCompletedValue();
			Assert.assertEquals(TARGET_LENGTH, window.getShape().getTotalSize());
			double[] written = window.toArray(0, TARGET_LENGTH);
			for (int i = 0; i < TARGET_LENGTH; i++) {
				assertEquals("sss window frame " + i, evaluated[i], written[i]);
			}

			prepareDryPercussion(renderer);
			PackedCollection perc = renderer.requestPercWindow(LAYERS, false).awaitCompletedValue();
			Assert.assertSame("the sss and percussion dispatches must share one window buffer",
					window.getRootDelegate(), perc.getRootDelegate());
		} finally {
			renderer.destroy();
		}
	}

	/**
	 * Destroying the renderer while the SSS dispatch is still outstanding into a destination
	 * other than the renderer's window waits for that dispatch before releasing the inputs it
	 * reads: the destroy returns normally, the bound sources are released, and the destination
	 * holds the same samples as an evaluation made before the request.
	 */
	@Test(timeout = 120000)
	public void destroyWithOutstandingSssRequestIntoOtherDestination() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				N, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);

		try (PackedCollection destination = new PackedCollection(TARGET_LENGTH)) {
			renderer.sssDispatch(LAYERS);
			fillNonZero(renderer.getSssSources());
			double[] evaluated = renderer.sssDispatch(LAYERS).evaluate().toArray(0, TARGET_LENGTH);
			PackedCollection[] sources = renderer.getSssSources();

			Delivery<PackedCollection> delivery =
					Delivery.request(renderer.sssDispatch(LAYERS), destination, null);
			renderer.destroy();

			for (int l = 0; l < LAYERS; l++) {
				Assert.assertTrue("sss source " + l + " must be released", sources[l].isDestroyed());
			}

			PackedCollection written = delivery.awaitCompletedValue();
			Assert.assertSame("the request must deliver its own destination", destination, written);
			double[] values = written.toArray(0, TARGET_LENGTH);
			for (int i = 0; i < TARGET_LENGTH; i++) {
				assertEquals("destination frame " + i, evaluated[i], values[i]);
			}
		} finally {
			renderer.destroy();
		}
	}

	/**
	 * Builds the dry percussion dispatch and binds non-zero sources and unit pitch ratios to it,
	 * so that its window is deterministic and not silent.
	 *
	 * @param renderer the renderer whose dry percussion dispatch is prepared
	 */
	private void prepareDryPercussion(BatchedPatternRenderer renderer) {
		renderer.percDispatch(LAYERS, false);
		fillNonZero(renderer.getPercSources());
		for (PackedCollection ratio : renderer.getPercRatios()) {
			ratio.fill(1.0);
		}
	}

	/** Fills every element of each buffer with distinct non-zero values. */
	private void fillNonZero(PackedCollection[] buffers) {
		for (PackedCollection buffer : buffers) {
			integers(0, buffer.getMemLength()).mod(7.0).add(1.0)
					.into(buffer.traverseEach()).evaluate();
		}
	}

	/**
	 * Destroying a renderer releases the bound input buffers of both dispatches. The renderer
	 * cache shares renderers JVM-wide, and the compiled-kernel caches keep each dispatch and
	 * its buffers reachable after the renderer is dropped, so these buffers are released only
	 * if the renderer releases them.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesBoundBuffers() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				N, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);
		renderer.sssDispatch(LAYERS);
		renderer.percDispatch(LAYERS, true);

		PackedCollection[] sssSources = renderer.getSssSources();
		PackedCollection[] percSources = renderer.getPercSources();
		PackedCollection sssScalars = renderer.getSssScalars();
		PackedCollection percScalars = renderer.getPercScalars();

		renderer.destroy();

		for (int l = 0; l < LAYERS; l++) {
			Assert.assertTrue("sss source " + l + " must be released", sssSources[l].isDestroyed());
			Assert.assertTrue("perc source " + l + " must be released", percSources[l].isDestroyed());
		}
		Assert.assertTrue("the sss scalar store must be released", sssScalars.isDestroyed());
		Assert.assertTrue("the perc scalar store must be released", percScalars.isDestroyed());
	}

	/**
	 * A renderer released between dispatches, as a population releases the shared renderers
	 * when a genome's evaluation ends, is still usable by a dispatch that looked it up before the
	 * release: the next dispatch builds fresh bound buffers and compiled dispatches, and they
	 * evaluate to a window of the renderer's width.
	 */
	@Test(timeout = 120000)
	public void destroyedRendererRebuildsOnNextDispatch() {
		BatchedPatternRenderer renderer = new BatchedPatternRenderer(
				N, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE, FILTER_ORDER);

		try {
			renderer.sssDispatch(LAYERS).evaluate();
			renderer.percDispatch(LAYERS, true).evaluate();
			PackedCollection[] released = renderer.getSssSources();

			renderer.destroy();
			Assert.assertTrue("the first sss source must be released", released[0].isDestroyed());

			PackedCollection sss = renderer.sssDispatch(LAYERS).evaluate();
			PackedCollection perc = renderer.percDispatch(LAYERS, true).evaluate();

			for (int l = 0; l < LAYERS; l++) {
				Assert.assertFalse("sss source " + l + " must be rebuilt",
						renderer.getSssSources()[l].isDestroyed());
				Assert.assertFalse("perc source " + l + " must be rebuilt",
						renderer.getPercSources()[l].isDestroyed());
			}

			Assert.assertEquals(TARGET_LENGTH, sss.getShape().getTotalSize());
			Assert.assertEquals(TARGET_LENGTH, perc.getShape().getTotalSize());
		} finally {
			renderer.destroy();
		}
	}

	/**
	 * A renderer whose batch size, source length, target length or sample rate is zero or
	 * negative is refused on construction, since its kernels divide by the lengths and the
	 * reciprocal of a zero length would be an infinite kernel constant.
	 */
	@Test(timeout = 30000)
	public void nonPositiveDimensionsAreRefused() {
		int[][] invalid = {
				{ 0, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE },
				{ N, 0, TARGET_LENGTH, SAMPLE_RATE },
				{ N, SOURCE_LENGTH, 0, SAMPLE_RATE },
				{ N, SOURCE_LENGTH, TARGET_LENGTH, 0 },
				{ -1, SOURCE_LENGTH, TARGET_LENGTH, SAMPLE_RATE },
				{ N, SOURCE_LENGTH, -TARGET_LENGTH, SAMPLE_RATE }
		};

		for (int[] p : invalid) {
			assertRefused(IllegalArgumentException.class,
					() -> new BatchedPatternRenderer(p[0], p[1], p[2], p[3], FILTER_ORDER));
		}
	}

	/** Asserts that every element of every buffer is exactly zero. */
	private void assertAllZero(String label, PackedCollection[] buffers) {
		for (int b = 0; b < buffers.length; b++) {
			double[] data = buffers[b].toArray(0, buffers[b].getMemLength());
			for (int i = 0; i < data.length; i++) {
				Assert.assertEquals(label + " buffer " + b + " element " + i + " not zeroed",
						0.0, data[i], 0.0);
			}
		}
	}

	/**
	 * Asserts that running the given action throws an exception of the given type.
	 *
	 * @param expected the exception type the action must throw
	 * @param action   the action expected to be refused
	 */
	private void assertRefused(Class<? extends RuntimeException> expected, Runnable action) {
		try {
			action.run();
		} catch (RuntimeException e) {
			Assert.assertTrue("expected " + expected.getSimpleName() + " but got " + e,
					expected.isInstance(e));
			return;
		}

		Assert.fail("expected " + expected.getSimpleName() + " but nothing was thrown");
	}

}
