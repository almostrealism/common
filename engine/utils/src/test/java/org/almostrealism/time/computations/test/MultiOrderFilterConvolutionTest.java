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

package org.almostrealism.time.computations.test;

import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.computations.MultiOrderFilter;
import org.almostrealism.util.FirFilterTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.almostrealism.util.TestDepth;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests that {@link MultiOrderFilter} produces correct convolution results
 * when coefficients are provided via expression trees (e.g., from
 * {@code lowPassCoefficients}) rather than pre-computed constants.
 *
 * <p>These tests exercise the direct buffer reference path in
 * {@link MultiOrderFilter#getScope}, which forces the framework to
 * evaluate coefficient expressions into a buffer argument before
 * kernel dispatch, preventing sin/cos from being inlined into the
 * per-sample convolution loop.</p>
 */
public class MultiOrderFilterConvolutionTest extends TestSuiteBase implements FirFilterTestFeatures {

	/**
	 * Verifies that MultiOrderFilter with pre-computed constant
	 * coefficients produces correct convolution results.
	 */
	@Test(timeout = 15000)
	public void convolutionWithConstantCoefficients() {
		int signalSize = 256;
		int filterOrder = 10;

		PackedCollection signal = new PackedCollection(signalSize);
		sin(integers(0, signalSize).multiply(2.0 * Math.PI / 32.0))
				.into(signal.traverseEach()).evaluate();

		PackedCollection coefficients = lowPassCoefficients(c(5000.0), 44100, filterOrder)
				.get().evaluate().reshape(shape(filterOrder + 1));

		MultiOrderFilter filter = MultiOrderFilter.create(
				traverseEach(cp(signal)), p(coefficients));
		PackedCollection result = filter.get().evaluate();

		PackedCollection expected = referenceConvolve(signal, coefficients);
		assertEquals(expected, result);
	}

	/**
	 * Verifies that MultiOrderFilter produces correct results when
	 * coefficients come from the {@code lowPassCoefficients()} expression
	 * tree, which contains sin/cos computations. This exercises the
	 * direct buffer reference path that prevents coefficient expression
	 * inlining.
	 */
	@Test(timeout = 30000)
	public void convolutionWithExpressionCoefficients() {
		int signalSize = 256;
		int filterOrder = 20;
		double cutoff = 5000.0;
		int sampleRate = 44100;

		PackedCollection signal = new PackedCollection(signalSize);
		sin(integers(0, signalSize).multiply(2.0 * Math.PI / 16.0))
				.add(sin(integers(0, signalSize).multiply(2.0 * Math.PI / 4.0)).multiply(0.5))
				.into(signal.traverseEach()).evaluate();

		MultiOrderFilter filter = lowPass(
				traverseEach(cp(signal)), c(cutoff), sampleRate, filterOrder);
		PackedCollection result = filter.get().evaluate();

		PackedCollection coeffs = referenceLowPassCoefficients(cutoff, sampleRate, filterOrder);
		PackedCollection expected = referenceConvolve(signal, coeffs);
		assertEquals(expected, result);
	}

	/**
	 * Verifies that the filter produces correct results with a larger
	 * signal size matching realistic audio buffer sizes, and with the
	 * same filter order used in the real-time audio pipeline.
	 */
	@Test(timeout = 60000)
	@TestDepth(2)
	public void convolutionWithRealisticParameters() {
		int signalSize = 4096;
		int filterOrder = 40;
		double cutoff = 8000.0;
		int sampleRate = 44100;

		PackedCollection signal = new PackedCollection(signalSize);
		sin(integers(0, signalSize).multiply(2.0 * Math.PI * 440.0 / sampleRate))
				.add(sin(integers(0, signalSize).multiply(2.0 * Math.PI * 12000.0 / sampleRate)).multiply(0.3))
				.into(signal.traverseEach()).evaluate();

		MultiOrderFilter filter = lowPass(
				traverseEach(cp(signal)), c(cutoff), sampleRate, filterOrder);
		PackedCollection result = filter.get().evaluate();

		PackedCollection coeffs = referenceLowPassCoefficients(cutoff, sampleRate, filterOrder);
		PackedCollection expected = referenceConvolve(signal, coeffs);
		assertEquals(expected, result);
	}

	/**
	 * Verifies that a cutoff supplied per sample — a {@code [samples, taps]} coefficient
	 * bank with one row per sample — filters each output sample with its own row across
	 * the full window, rather than being read as a bank of one-sample channels.
	 */
	@Test(timeout = 30000)
	public void convolutionWithPerSampleCutoff() {
		int signalSize = 256;
		int filterOrder = 20;
		int sampleRate = 44100;

		PackedCollection signal = twoToneSignal(signalSize);
		PackedCollection cutoffs = rampCutoffs(signalSize);

		PackedCollection result = lowPass(
				traverseEach(cp(signal)), cp(cutoffs), sampleRate, filterOrder).get().evaluate();

		assertPerSampleLowPass(signal, cutoffs, result, sampleRate, filterOrder);
	}

	/**
	 * Verifies that a per-sample cutoff over a multi-row {@code [rows, samples]} series filters
	 * each row as an independent channel: every row equals the per-sample low-pass of that row
	 * alone, reading zeros beyond its own ends rather than the neighboring rows' samples.
	 */
	@Test(timeout = 30000)
	public void convolutionWithPerSampleCutoffPerRow() {
		int rows = 3;
		int rowLength = 96;
		int filterOrder = 20;
		int sampleRate = 44100;

		PackedCollection signal = twoToneSignal(rows * rowLength);
		PackedCollection cutoffs = rampCutoffs(rows * rowLength);

		PackedCollection result = lowPass(cp(signal.reshape(shape(rows, rowLength))),
				cp(cutoffs), sampleRate, filterOrder).get().evaluate();

		for (int r = 0; r < rows; r++) {
			assertPerSampleLowPass(signal.range(shape(rowLength), r * rowLength),
					cutoffs.range(shape(rowLength), r * rowLength),
					result.range(shape(rowLength), r * rowLength), sampleRate, filterOrder);
		}
	}

	/**
	 * Verifies that a materialized {@code [samples, taps]} coefficient bank, which carries
	 * the default traversal axis 0 rather than the axis an expression produces, is still
	 * read as one tap row per sample with the tap count taken from the trailing dimension.
	 */
	@Test(timeout = 30000)
	public void convolutionWithMaterializedPerSampleBank() {
		int signalSize = 256;
		int filterOrder = 20;
		int sampleRate = 44100;

		PackedCollection signal = twoToneSignal(signalSize);
		PackedCollection cutoffs = rampCutoffs(signalSize);

		PackedCollection bank = lowPassCoefficients(cp(cutoffs), sampleRate, filterOrder)
				.evaluate().reshape(shape(signalSize, filterOrder + 1));
		MultiOrderFilter filter = MultiOrderFilter.create(traverseEach(cp(signal)), cp(bank));
		PackedCollection result = filter.get().evaluate();

		assertPerSampleLowPass(signal, cutoffs, result, sampleRate, filterOrder);
	}

	/**
	 * Verifies that a {@code [channels, 1]} series — the one shape whose row count equals
	 * its total size, so a {@code [channels, taps]} bank would also match the per-sample
	 * form — is refused rather than filtered: {@code create} traverses the series to its
	 * trailing axis, leaving one-sample rows, and the filter rejects a series of size one.
	 */
	@Test(timeout = 30000, expected = UnsupportedOperationException.class)
	public void oneSampleChannelsAreRejected() {
		int channels = 6;
		int taps = 5;

		PackedCollection series = integers(0, channels).add(1.0).evaluate()
				.reshape(shape(channels, 1));
		PackedCollection bank = integers(0, channels * taps).multiply(0.1).add(0.3).evaluate()
				.reshape(shape(channels, taps));

		MultiOrderFilter.create(cp(series), cp(bank));
	}

	/**
	 * Verifies that a per-sample time-varying filter whose input series is an uncompiled
	 * <em>composite</em> producer (not a materialized buffer) has that input materialized once
	 * at a kernel boundary by the optimizer, so the convolution reads it once per output sample
	 * rather than re-evaluating the whole composite once per tap.
	 *
	 * <p>The single-channel time-varying convolution reads its input {@code filterOrder + 1} times
	 * per output sample by a runtime window index. Left inline, a composite input is re-evaluated
	 * on every one of those reads. {@link MultiOrderFilter#optimize(io.almostrealism.compute.ProcessContext, io.almostrealism.compute.Process)}
	 * requests isolation of that input so {@code Process.optimize} evaluates it once into a buffer.
	 * After optimization the input's underlying producer is therefore an isolated (non-traversable)
	 * process rather than the embedded composite.</p>
	 *
	 * <p>A filter with flat {@code [taps]} coefficients over the <em>same</em> composite input is
	 * the control: it is not per-sample time-varying, so the per-sample materialization does not
	 * apply and the generic optimizer leaves the input inline. This is what fails if the
	 * materialization request is removed — the per-sample input would then stay inline like the
	 * flat one.</p>
	 */
	@Test(timeout = 60000)
	public void perSampleInputMaterializedByOptimizer() {
		int signalSize = 256;
		int filterOrder = 20;
		int sampleRate = 44100;

		PackedCollection signal = twoToneSignal(signalSize);
		PackedCollection gain = integers(0, signalSize).multiply(1.0 / signalSize).add(0.25).evaluate();
		PackedCollection cutoffs = rampCutoffs(signalSize);

		MultiOrderFilter perSample = lowPass(
				compositeInput(signal, gain), cp(cutoffs), sampleRate, filterOrder);
		assertTrue("Per-sample composite input should be materialized after optimization",
				seriesInputMaterialized((Process<?, ?>) perSample.optimize()));

		MultiOrderFilter flat = lowPass(
				compositeInput(signal, gain), c(5000.0), sampleRate, filterOrder);
		assertFalse("Flat (non-time-varying) composite input should stay inline after optimization",
				seriesInputMaterialized((Process<?, ?>) flat.optimize()));

		PackedCollection effective = cp(signal).multiply(cp(gain)).evaluate();
		PackedCollection result = lowPass(
				compositeInput(signal, gain), cp(cutoffs), sampleRate, filterOrder).evaluate();
		assertPerSampleLowPass(effective, cutoffs, result, sampleRate, filterOrder);
	}

	/**
	 * Verifies that a single-row {@code [1, taps]} coefficient bank is <em>not</em> treated as
	 * per-sample time-varying: {@link MultiOrderFilter#create} classifies such a bank as a
	 * one-channel, non-time-varying filter (its leading dimension is not one row per output
	 * sample), so the per-sample input materialization must not apply and the composite input
	 * must stay inline after optimization, exactly like the flat {@code [taps]} control.
	 *
	 * <p>This pins the boundary of the {@code perSampleTimeVarying} detection: a multi-dimensional
	 * bank is only per-sample time-varying when its leading dimension equals the output size, as
	 * {@code create} requires — not merely because the bank has more than one dimension.</p>
	 */
	@Test(timeout = 60000)
	public void singleRowBankStaysInline() {
		int signalSize = 256;
		int filterOrder = 20;
		int sampleRate = 44100;

		PackedCollection signal = twoToneSignal(signalSize);
		PackedCollection gain = integers(0, signalSize).multiply(1.0 / signalSize).add(0.25).evaluate();

		CollectionProducer singleRowBank =
				lowPassCoefficients(c(5000.0), sampleRate, filterOrder).reshape(1, filterOrder + 1);

		MultiOrderFilter singleRow = MultiOrderFilter.create(
				compositeInput(signal, gain), singleRowBank);
		assertFalse("Single-row [1, taps] bank is not per-sample time-varying; input should stay inline",
				seriesInputMaterialized((Process<?, ?>) singleRow.optimize()));
	}

	/**
	 * A per-sample input series that is a genuine composite producer (signal times gain), not a
	 * materialized buffer, so the per-tap-inlining of an un-materialized input is observable.
	 *
	 * @param signal the base signal, shape {@code [signalSize]}
	 * @param gain   a per-sample gain, shape {@code [signalSize]}
	 * @return the composite input producer, traversed per element
	 */
	private CollectionProducer compositeInput(PackedCollection signal, PackedCollection gain) {
		return c(traverseEach(cp(signal))).multiply(cp(gain));
	}

	/**
	 * Reports whether the input series of an optimized filter has been materialized into a kernel
	 * boundary (its underlying producer is isolated, so not a {@link TraversableExpression} the
	 * convolution would inline) rather than left as an embedded composite.
	 *
	 * @param optimizedFilter the filter after {@code optimize()}
	 * @return {@code true} if the input series is materialized, {@code false} if still inline
	 */
	private boolean seriesInputMaterialized(Process<?, ?> optimizedFilter) {
		List<Process<?, ?>> filterChildren = new ArrayList<>(((ParallelProcess<?, ?>) optimizedFilter).getChildren());
		Process<?, ?> series = filterChildren.get(1);
		List<Process<?, ?>> seriesChildren = new ArrayList<>(((ParallelProcess<?, ?>) series).getChildren());
		Process<?, ?> inner = seriesChildren.isEmpty() ? series : seriesChildren.get(0);
		return !(inner instanceof TraversableExpression);
	}

	/**
	 * A test signal mixing a period-16 sine with a half-amplitude period-4 sine, so a
	 * low-pass with a moving cutoff visibly changes how much of the upper tone survives.
	 *
	 * @param signalSize number of samples
	 * @return the signal, shape {@code [signalSize]}
	 */
	private PackedCollection twoToneSignal(int signalSize) {
		PackedCollection signal = new PackedCollection(signalSize);
		sin(integers(0, signalSize).multiply(2.0 * Math.PI / 16.0))
				.add(sin(integers(0, signalSize).multiply(2.0 * Math.PI / 4.0)).multiply(0.5))
				.into(signal.traverseEach()).evaluate();
		return signal;
	}

	/**
	 * A per-sample cutoff curve rising linearly from 200 Hz by 40 Hz per sample.
	 *
	 * @param signalSize number of samples
	 * @return the cutoffs in Hz, shape {@code [signalSize]}
	 */
	private PackedCollection rampCutoffs(int signalSize) {
		return integers(0, signalSize).multiply(40.0).add(200.0).evaluate();
	}

	/**
	 * Asserts that every output sample equals the input convolved with the reference
	 * low-pass taps for that sample's own cutoff, reading zeros beyond the signal.
	 *
	 * @param signal      the filtered input
	 * @param cutoffs     the per-sample cutoff frequencies in Hz
	 * @param result      the filter output
	 * @param sampleRate  the sample rate in Hz
	 * @param filterOrder the filter order (number of taps minus one)
	 */
	private void assertPerSampleLowPass(PackedCollection signal, PackedCollection cutoffs,
										PackedCollection result, int sampleRate, int filterOrder) {
		int signalSize = signal.getMemLength();
		double[] in = signal.toArray();
		double[] cut = cutoffs.toArray();
		double[] out = result.toArray();
		for (int n = 0; n < signalSize; n++) {
			double[] taps = referenceLowPassTaps(cut[n], sampleRate, filterOrder);
			double expected = 0.0;
			for (int k = 0; k <= filterOrder; k++) {
				int idx = n + k - filterOrder / 2;
				if (idx >= 0 && idx < signalSize) expected += in[idx] * taps[k];
			}
			assertEquals(expected, out[n]);
		}
	}

	/**
	 * Verifies that the filter choice mechanism (selecting between
	 * low-pass and high-pass based on a runtime decision variable)
	 * produces correct results when coefficients are pre-computed
	 * into a buffer via the two-kernel approach used by
	 * {@link org.almostrealism.studio.arrange.EfxManager}.
	 *
	 * <p>The choice expression tree is evaluated into a buffer in a
	 * separate operation, then the buffer is passed to MultiOrderFilter
	 * via {@code p()} (plain buffer reference). This ensures the
	 * convolution kernel contains only multiply-accumulate operations.</p>
	 */
	@Test(timeout = 30000)
	public void convolutionWithChosenCoefficients() {
		int signalSize = 128;
		int filterOrder = 20;
		double cutoff = 5000.0;
		int sampleRate = 44100;

		PackedCollection signal = new PackedCollection(signalSize);
		sin(integers(0, signalSize).multiply(2.0 * Math.PI / 16.0))
				.into(signal.traverseEach()).evaluate();

		Producer<PackedCollection> decision = cp(pack(0.9));

		CollectionProducer lpCoefficients =
				lowPassCoefficients(c(cutoff), sampleRate, filterOrder)
						.reshape(1, filterOrder + 1);
		CollectionProducer hpCoefficients =
				highPassCoefficients(c(cutoff), sampleRate, filterOrder)
						.reshape(1, filterOrder + 1);

		Producer<PackedCollection> coefficients = choice(2,
				shape(filterOrder + 1), decision,
				concat(shape(2, filterOrder + 1), hpCoefficients, lpCoefficients));

		// Pre-compute chosen coefficients into a buffer (two-kernel approach)
		PackedCollection coeffBuffer = new PackedCollection(filterOrder + 1);
		a("coeffs", cp(coeffBuffer.each()), coefficients).get().run();

		// Convolution reads from the pre-computed buffer
		MultiOrderFilter filter = MultiOrderFilter.create(
				traverseEach(cp(signal)), p(coeffBuffer));
		PackedCollection result = filter.get().evaluate();

		PackedCollection coeffs = referenceLowPassCoefficients(cutoff, sampleRate, filterOrder);
		PackedCollection expected = referenceConvolve(signal, coeffs);
		assertEquals(expected, result);
	}
}
