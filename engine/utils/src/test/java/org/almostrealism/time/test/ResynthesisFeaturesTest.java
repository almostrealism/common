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

package org.almostrealism.time.test;

import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.ResynthesisFeatures;
import org.almostrealism.time.computations.WindowComputation;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;

/**
 * Tests for {@link ResynthesisFeatures#istft}, the COLA-normalised inverse STFT. Each test asserts
 * a measured signal property that would fail if the overlap-add were not window-sum normalised.
 */
public class ResynthesisFeaturesTest extends TestSuiteBase implements ResynthesisFeatures, TestFeatures {

	/**
	 * A sine passed through {@code stft -> istft} with matching Hann windows reconstructs within
	 * floating-point tolerance in the interior, where the analysis fully covers the signal.
	 */
	@Test(timeout = 120000)
	public void testRoundTripSine() {
		int fftSize = 256;
		int hopSize = 64;
		int numFrames = 21;
		int signalLength = (numFrames - 1) * hopSize + fftSize;

		PackedCollection signal = new PackedCollection(shape(signalLength));
		sin(integers(0, signalLength).multiply(2.0 * Math.PI * 5.0 / fftSize))
				.into(signal.traverseEach()).evaluate();

		CollectionProducer frames = stft(fftSize, hopSize, WindowComputation.Type.HANN, cp(signal));
		PackedCollection recon = istft(frames, WindowComputation.Type.HANN, hopSize).evaluate();

		assertEquals(signalLength, recon.getShape().getTotalSize());

		for (int i = fftSize; i < signalLength - fftSize; i++) {
			double value = recon.toDouble(i);
			assertTrue("NaN/Inf at " + i, Double.isFinite(value));
			assertSimilar("sample " + i, signal.toDouble(i), value, 1e-3);
		}
	}

	/**
	 * A constant (DC) signal reconstructs flat even when the hop is not a COLA-exact divisor of the
	 * window length. This is the regression guard that the overlap-add is genuinely normalised by
	 * its window sum: an un-normalised overlap-add would ripple across the overlaps here.
	 */
	@Test(timeout = 120000)
	public void testOverlapFlatnessNonColaHop() {
		int fftSize = 256;
		int hopSize = 100;
		int numFrames = 16;
		int signalLength = (numFrames - 1) * hopSize + fftSize;

		PackedCollection signal = new PackedCollection(shape(signalLength));
		signal.fill(1.0);

		CollectionProducer frames = stft(fftSize, hopSize, WindowComputation.Type.HANN, cp(signal));
		PackedCollection recon = istft(frames, WindowComputation.Type.HANN, hopSize).evaluate();

		double min = Double.POSITIVE_INFINITY;
		double max = Double.NEGATIVE_INFINITY;
		for (int i = fftSize; i < signalLength - fftSize; i++) {
			double value = recon.toDouble(i);
			assertTrue("NaN/Inf at " + i, Double.isFinite(value));
			min = Math.min(min, value);
			max = Math.max(max, value);
		}

		assertTrue("Reconstruction floor " + min, min > 0.999);
		assertTrue("Reconstruction ceiling " + max, max < 1.001);
	}

	/**
	 * A phase vocoder set to a unity hop ratio (analysis hop == synthesis hop) re-phases a
	 * spectrogram without changing the signal: the magnitudes are untouched and the propagated
	 * synthesis phase advances exactly as the analysis phase did, so {@code stft -> phaseVocoder ->
	 * istft} reconstructs the input in the interior just as the plain inverse STFT does.
	 *
	 * <p>The reconstruction is required to match within 2% of the sine's full-scale amplitude at
	 * every sample. The bound is absolute rather than relative to each sample, because the vocoder
	 * re-synthesises from an accumulated phase that grows by hundreds of radians per frame in the
	 * upper bins: on a single-precision backend that phase carries an absolute rounding error near
	 * {@code 1e-3}, which is a negligible fraction of full scale but an arbitrarily large fraction of
	 * a sample close to a zero crossing.</p>
	 */
	@Test(timeout = 120000)
	public void testPhaseVocoderUnityRatioIsIdentity() {
		int fftSize = 256;
		int hopSize = 64;
		int numFrames = 24;
		int signalLength = (numFrames - 1) * hopSize + fftSize;

		PackedCollection signal = new PackedCollection(shape(signalLength));
		sin(integers(0, signalLength).multiply(2.0 * Math.PI * 7.0 / fftSize))
				.into(signal.traverseEach()).evaluate();

		CollectionProducer frames = stft(fftSize, hopSize, WindowComputation.Type.HANN, cp(signal));
		CollectionProducer synth = phaseVocoder(frames, hopSize, hopSize);
		PackedCollection recon = istft(synth, WindowComputation.Type.HANN, hopSize).evaluate();

		for (int i = fftSize; i < signalLength - fftSize; i++) {
			double value = recon.toDouble(i);
			assertTrue("NaN/Inf at " + i, Double.isFinite(value));
			assertEquals("sample " + i, signal.toDouble(i), value, 2e-2);
		}
	}

	/**
	 * A high-frequency sine passed through a unity-ratio phase vocoder over many frames still
	 * reconstructs to its input. Each frame advances an upper bin's phase by hundreds of radians, so
	 * a synthesis phase accumulated from those raw advances grows linearly with the input length,
	 * and on a single-precision backend its absolute rounding error grows with it until the
	 * reconstruction is dominated by phase noise. The phase must stay bounded instead, so the
	 * signal-to-noise ratio of the reconstruction, measured in the interior, must not depend on how
	 * long the input is. Run with {@code AR_HARDWARE_PRECISION=FP32} to exercise the single-precision
	 * path on a CPU backend.
	 */
	@Test(timeout = 600000)
	public void testPhaseVocoderLongInputKeepsAccuracy() {
		int fftSize = 256;
		int hopSize = 64;
		int numFrames = 1500;
		int signalLength = (numFrames - 1) * hopSize + fftSize;

		PackedCollection signal = new PackedCollection(shape(signalLength));
		sin(integers(0, signalLength).multiply(2.0 * Math.PI * 100.3 / fftSize))
				.into(signal.traverseEach()).evaluate();

		CollectionProducer frames = stft(fftSize, hopSize, WindowComputation.Type.HANN, cp(signal));
		CollectionProducer synth = phaseVocoder(frames, hopSize, hopSize);
		PackedCollection recon = istft(synth, WindowComputation.Type.HANN, hopSize).evaluate();

		double[] input = signal.toArray(0, signalLength);
		double[] output = recon.toArray(0, signalLength);
		double signalEnergy = 0.0;
		double noiseEnergy = 0.0;
		double lateNoiseEnergy = 0.0;
		double lateSignalEnergy = 0.0;
		int lateStart = signalLength / 2;
		for (int i = fftSize; i < signalLength - fftSize; i++) {
			assertTrue("NaN/Inf at " + i, Double.isFinite(output[i]));
			double error = output[i] - input[i];
			signalEnergy += input[i] * input[i];
			noiseEnergy += error * error;
			if (i >= lateStart) {
				lateSignalEnergy += input[i] * input[i];
				lateNoiseEnergy += error * error;
			}
		}

		double snr = 10 * Math.log10(signalEnergy / noiseEnergy);
		double lateSnr = 10 * Math.log10(lateSignalEnergy / lateNoiseEnergy);
		log("precision=" + Hardware.getLocalHardware().getPrecision() + ", frames=" + numFrames +
				", snr=" + snr + " dB, second-half snr=" + lateSnr + " dB");
		assertTrue("SNR " + snr + " dB", snr > 40.0);
		assertTrue("second-half SNR " + lateSnr + " dB", lateSnr > 40.0);
	}

	/**
	 * Spectral bins that are exactly zero have a phase of {@code atan2(0, 0)}, which must be finite
	 * (zero) on every backend: a single non-finite phase is carried by the frame-axis cumulative sum
	 * into every frame of its bin and from there into the whole overlap-added output. A silent
	 * input, whose every bin is zero, must therefore stretch to finite silence, and a sine with a
	 * silent tail must stretch to a finite signal. The run is profiled to {@code results/} so the
	 * generated phase kernel can be inspected with ar-profile-analyzer.
	 *
	 * @throws IOException if the profile cannot be saved
	 */
	@Test(timeout = 180000)
	public void testZeroBinsStayFinite() throws IOException {
		int fftSize = 1024;
		int analysisHop = 256;
		int synthesisHop = 384;
		int numFrames = 12;
		int signalLength = (numFrames - 1) * analysisHop + fftSize;
		int toneLength = signalLength / 2;

		PackedCollection silence = new PackedCollection(shape(signalLength));
		PackedCollection toneThenSilence = new PackedCollection(shape(signalLength));
		sin(integers(0, toneLength).multiply(2.0 * Math.PI / 60.0))
				.into(toneThenSilence.range(shape(toneLength).traverseEach(), 0)).evaluate();

		OperationProfileNode profile = new OperationProfileNode("ResynthesisFeaturesTest.testZeroBinsStayFinite");
		Hardware.getLocalHardware().assignProfile(profile);

		try {
			for (PackedCollection signal : new PackedCollection[] { silence, toneThenSilence }) {
				CollectionProducer frames = stft(fftSize, analysisHop, WindowComputation.Type.HANN, cp(signal));
				PackedCollection recon = istft(phaseVocoder(frames, analysisHop, synthesisHop),
						WindowComputation.Type.HANN, synthesisHop).evaluate();

				int length = recon.getShape().getTotalSize();
				assertEquals((numFrames - 1) * synthesisHop + fftSize, length);
				for (int i = 0; i < length; i++) {
					assertTrue("NaN/Inf at " + i, Double.isFinite(recon.toDouble(i)));
				}

				if (signal == silence) {
					for (int i = 0; i < length; i++) {
						assertEquals(0.0, recon.toDouble(i), 1e-9);
					}
				}
			}
		} finally {
			profile.save("results/ResynthesisFeaturesTest.testZeroBinsStayFinite.xml");
		}
	}

	/**
	 * A pure sine stretched by the phase vocoder keeps its frequency. The output of {@code stft ->
	 * phaseVocoder -> istft} at a 1.5x hop ratio is measured by its dominant-bin frequency and must
	 * land on the input frequency, not the stretched one — this is the property that distinguishes a
	 * phase vocoder (pitch preserved, duration changed) from naive resampling.
	 */
	@Test(timeout = 180000)
	public void testStretchedSineHoldsFrequency() {
		int fftSize = 1024;
		int analysisHop = 256;
		int synthesisHop = 384;
		int numFrames = 40;
		int signalLength = (numFrames - 1) * analysisHop + fftSize;
		double binsPerCycle = 60.0;

		PackedCollection signal = new PackedCollection(shape(signalLength));
		sin(integers(0, signalLength).multiply(2.0 * Math.PI / binsPerCycle))
				.into(signal.traverseEach()).evaluate();

		CollectionProducer frames = stft(fftSize, analysisHop, WindowComputation.Type.HANN, cp(signal));
		CollectionProducer synth = phaseVocoder(frames, analysisHop, synthesisHop);
		PackedCollection recon = istft(synth, WindowComputation.Type.HANN, synthesisHop).evaluate();

		double inputFrequency = measureFrequency(signal, 0, signalLength);
		double outputFrequency = measureFrequency(recon, fftSize, recon.getShape().getTotalSize() - fftSize);

		assertSimilar("stretched frequency", inputFrequency, outputFrequency, 0.02 * inputFrequency);
	}

	/**
	 * Estimates the fundamental frequency, in cycles per sample, of a region of a signal from its
	 * zero-crossing rate. The region is taken to be a single sinusoid; the count of upward zero
	 * crossings over its length gives the frequency directly.
	 *
	 * @param signal the signal to measure
	 * @param start  the first sample of the region
	 * @param end    one past the last sample of the region
	 * @return the estimated frequency in cycles per sample
	 */
	private double measureFrequency(PackedCollection signal, int start, int end) {
		int crossings = 0;
		double previous = signal.toDouble(start);
		for (int i = start + 1; i < end; i++) {
			double value = signal.toDouble(i);
			if (previous < 0.0 && value >= 0.0) {
				crossings++;
			}
			previous = value;
		}
		return crossings / (double) (end - start);
	}

	/**
	 * Synthesis-only spectra, whose frames carry no analysis window, reconstruct exactly through the
	 * inverse STFT when it is told the analysis window was rectangular: the overlap-add is then
	 * normalised by the overlap-added synthesis window rather than its square. The hop is not
	 * COLA-exact for the periodic Hann synthesis window, so an un-normalised overlap-add, or one
	 * normalised by the squared window, ripples across each overlap. The squared-window path is
	 * measured and logged alongside for comparison.
	 */
	@Test(timeout = 120000)
	public void testSynthesisOnlyFramesReconstructFlat() {
		int fftSize = 512;
		int hopSize = 441;
		int numFrames = 12;
		int signalLength = (numFrames - 1) * hopSize + fftSize;

		PackedCollection signal = new PackedCollection(shape(signalLength));
		sin(integers(0, signalLength).multiply(2.0 * Math.PI * 0.0371))
				.into(signal.traverseEach()).evaluate();

		CollectionProducer frames = stft(fftSize, hopSize, WindowComputation.Type.RECTANGULAR, cp(signal));
		PackedCollection recon = istft(frames, WindowComputation.Type.RECTANGULAR,
				WindowComputation.Type.HANN_PERIODIC, hopSize).evaluate();
		PackedCollection matched = istft(frames, WindowComputation.Type.HANN_PERIODIC, hopSize).evaluate();

		assertEquals(signalLength, recon.getShape().getTotalSize());

		double maxError = 0.0;
		double matchedError = 0.0;
		for (int i = fftSize; i < signalLength - fftSize; i++) {
			double value = recon.toDouble(i);
			assertTrue("NaN/Inf at " + i, Double.isFinite(value));
			maxError = Math.max(maxError, Math.abs(value - signal.toDouble(i)));
			matchedError = Math.max(matchedError, Math.abs(matched.toDouble(i) - signal.toDouble(i)));
		}

		log("synthesisOnlyMaxError=" + maxError + " squaredWindowMaxError=" + matchedError);
		assertTrue("Synthesis-only reconstruction error " + maxError, maxError < 1e-3);
	}

	/**
	 * The reconstruction is free of NaN/Inf across the whole output, including the tapered ends
	 * where the window-sum denominator is floored by the COLA epsilon.
	 */
	@Test(timeout = 120000)
	public void testNoNaNAtEdges() {
		int fftSize = 128;
		int hopSize = 32;
		int numFrames = 10;
		int signalLength = (numFrames - 1) * hopSize + fftSize;

		PackedCollection signal = new PackedCollection(shape(signalLength));
		rand(shape(signalLength)).into(signal.traverseEach()).evaluate();

		CollectionProducer frames = stft(fftSize, hopSize, WindowComputation.Type.HANN, cp(signal));
		PackedCollection recon = istft(frames, hopSize).evaluate();

		for (int i = 0; i < signalLength; i++) {
			assertTrue("NaN/Inf at " + i, Double.isFinite(recon.toDouble(i)));
		}
	}
}
