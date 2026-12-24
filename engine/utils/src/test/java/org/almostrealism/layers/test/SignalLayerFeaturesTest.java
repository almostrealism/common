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

package org.almostrealism.layers.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Random;

/**
 * Tests of the signal layers of {@link org.almostrealism.layers.SignalLayerFeatures}: the
 * pseudo-QMF multiband filter bank (its design, analysis and synthesis) and the frame-wise
 * filtering of filtered-noise synthesis. Every comparison is made on the device.
 */
public class SignalLayerFeaturesTest extends TestSuiteBase implements LayerFeatures, ModelTestFeatures {

	/**
	 * A designed bank has one row per band, a power-of-two width that is a multiple of twice the
	 * band count, and its taps centered within that width.
	 */
	@Test(timeout = 300000)
	public void designedBankHasTheDocumentedLayout() {
		PackedCollection bank = pseudoQmfBank(4, 63, 80);
		assertEquals(4, bank.getShape().length(0));
		assertEquals(64, bank.getShape().length(1));

		// 63 taps in a width of 64 leave the last column empty
		double edge = max(cp(bank).reshape(shape(4, 64)).subset(shape(4, 1), 0, 63).abs()).evaluate().toDouble(0);
		assertEquals(0.0, edge, 0.0);
		assertTrue("the bank is not empty", max(cp(bank).abs()).evaluate().toDouble(0) > 0.01);
	}

	/**
	 * Analysis followed by synthesis with a designed 16-band bank (the configuration of the RAVE
	 * autoencoder: 16 bands, 100 dB) reconstructs a random signal, delayed by the band count, to
	 * within the bank's design tolerance away from the ends of the signal.
	 */
	@Test(timeout = 900000)
	public void sixteenBandAnalysisAndSynthesisReconstruct() {
		assertReconstructs(16, 511, 100, 8192, 2.5e-3);
	}

	/**
	 * Analysis followed by synthesis reconstructs with a four-band bank as well.
	 */
	@Test(timeout = 600000)
	public void fourBandAnalysisAndSynthesisReconstruct() {
		assertReconstructs(4, 127, 80, 2048, 5e-3);
	}

	/**
	 * Analysis turns {@code [batch, 1, T]} into {@code [batch, bands, T / bands]} and synthesis
	 * turns it back.
	 */
	@Test(timeout = 300000)
	public void analysisAndSynthesisShapes() {
		PackedCollection bank = pseudoQmfBank(8, 127, 80);
		Block analysis = multibandAnalysis(shape(2, 1, 1024), bank);
		assertEquals(shape(2, 8, 128).toString(), analysis.getOutputShape().toString());

		Block synthesis = multibandSynthesis(analysis.getOutputShape(), bank);
		assertEquals(shape(2, 1, 1024).toString(), synthesis.getOutputShape().toString());
	}

	/**
	 * A flat spectrum (every bin magnitude 1) is a unit impulse at sample 0: the sum of every row
	 * of the basis over its bins is 1 for the first sample and 0 elsewhere.
	 */
	@Test(timeout = 120000)
	public void flatSpectrumIsAnImpulse() {
		PackedCollection basis = zeroPhaseImpulseResponseBasis(5, 64);
		assertEquals(shape(64, 5).toString(), basis.getShape().toString());

		PackedCollection response = cp(basis).traverse(1).sum().reshape(shape(64)).evaluate();
		assertEquals(0.0, largestDeviation(1.0, response.range(shape(1), 0)), 1e-6);
		assertEquals(0.0, largestDeviation(0.0, response.range(shape(63), 1)), 1e-6);
	}

	/**
	 * The impulse response of a single bin is symmetric about sample 0: sample {@code j} equals
	 * sample {@code length - j}, and samples outside the window's span are zero.
	 */
	@Test(timeout = 120000)
	public void singleBinResponseIsZeroPhase() {
		PackedCollection basis = zeroPhaseImpulseResponseBasis(5, 64);
		CollectionProducer column = cp(basis).reshape(shape(64, 5)).subset(shape(64, 1), 0, 2).reshape(shape(64));
		PackedCollection response = column.evaluate();

		PackedCollection ahead = cp(response).subset(shape(3), 1).evaluate();
		PackedCollection behind = c(shape(3), cp(response), integers(0, 3).multiply(c(-1.0)).add(c(63.0))).evaluate();
		assertEquals(0.0, largestDeviation(ahead, behind), 1e-6);
		assertEquals(0.0, largestDeviation(0.0, response.range(shape(52), 6)), 1e-6);
	}

	/**
	 * Frame-wise convolution with a unit impulse at sample {@code k} delays every frame by
	 * {@code k} samples within the frame, dropping what passes its end; frames do not mix.
	 */
	@Test(timeout = 120000)
	public void frameConvolutionWithAShiftedImpulseDelaysEachFrame() {
		int frames = 3;
		int length = 8;
		PackedCollection signal = new PackedCollection(shape(frames, length)).randFill(new Random(7));
		PackedCollection impulse = new PackedCollection(shape(frames, length));
		impulse.setMem(2, 1.0);
		impulse.setMem(length + 2, 1.0);
		impulse.setMem(2 * length + 2, 1.0);

		PackedCollection output = forward(frameConvolution(cp(impulse)).apply(shape(frames, length)), signal);

		PackedCollection expected = pad(shape(frames, length),
				cp(signal).subset(shape(frames, length - 2), 0, 0), 0, 2).evaluate();
		assertEquals(0.0, largestDeviation(expected, output), 1e-6);
	}

	/**
	 * Frame-wise convolution is commutative and matches a small worked example:
	 * {@code [1, 2, 3, 0]} with {@code [1, 1, 0, 0]} is {@code [1, 3, 5, 3]}.
	 */
	@Test(timeout = 120000)
	public void frameConvolutionMatchesAWorkedExampleBothWays() {
		PackedCollection a = PackedCollection.of(1, 2, 3, 0).reshape(shape(1, 4));
		PackedCollection b = PackedCollection.of(1, 1, 0, 0).reshape(shape(1, 4));
		PackedCollection expected = PackedCollection.of(1, 3, 5, 3).reshape(shape(1, 4));

		assertEquals(0.0, largestDeviation(expected, forward(frameConvolution(cp(b)).apply(shape(1, 4)), a)), 1e-6);
		assertEquals(0.0, largestDeviation(expected, forward(frameConvolution(cp(a)).apply(shape(1, 4)), b)), 1e-6);
	}

	/**
	 * Designs a bank, runs a random signal through analysis and synthesis, and asserts that the
	 * output, delayed by the band count, matches the input away from both ends.
	 *
	 * @param bands       the number of bands
	 * @param taps        the prototype length
	 * @param attenuation the stopband attenuation in dB
	 * @param length      the signal length
	 * @param tolerance   the largest permitted error, relative to the signal's peak
	 */
	private void assertReconstructs(int bands, int taps, double attenuation, int length, double tolerance) {
		PackedCollection bank = pseudoQmfBank(bands, taps, attenuation);
		int width = bank.getShape().length(1);

		PackedCollection signal = new PackedCollection(shape(1, 1, length)).randFill(new Random(11));
		signal = cp(signal).multiply(c(2.0)).add(c(-1.0)).evaluate();

		PackedCollection bandSignals = forward(multibandAnalysis(shape(1, 1, length), bank), signal);
		assertEquals(shape(1, bands, length / bands).toString(), bandSignals.getShape().toString());

		PackedCollection output = forward(multibandSynthesis(bandSignals.getShape(), bank), bandSignals);
		assertEquals(shape(1, 1, length).toString(), output.getShape().toString());

		int margin = width;
		int span = length - 2 * margin - bands;
		PackedCollection reconstructed = cp(output).reshape(shape(length)).subset(shape(span), margin + bands).evaluate();
		PackedCollection original = cp(signal).reshape(shape(length)).subset(shape(span), margin).evaluate();
		double error = largestDeviation(original, reconstructed);
		double rms = Math.sqrt(cp(original).multiply(cp(original)).sum().evaluate().toDouble(0) / span);
		log(bands + " bands, " + taps + " taps, " + attenuation + " dB: largest reconstruction error "
				+ error + " (signal rms " + rms + ")");
		assertAllFinite("reconstruction", output);
		assertTrue("reconstruction error " + error + " exceeds " + tolerance, error >= 0 && error < tolerance);
	}
}
