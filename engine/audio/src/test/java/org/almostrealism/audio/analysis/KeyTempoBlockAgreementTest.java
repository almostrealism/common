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

package org.almostrealism.audio.analysis;

import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.time.computations.WindowComputation;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Asserts that the block-wise analysis of {@link KeyEstimator} and {@link TempoEstimator} reaches the
 * same estimates as a single computation graph over the whole signal, built here the way the
 * estimators built it before they analysed in fixed-size blocks. The signals are those of
 * {@link KeyEstimatorTest} and {@link TempoEstimatorTest}, together with longer ones that span
 * several blocks, and the estimates are compared within the tolerances those tests use: the same
 * key, or none, with confidences within {@value #CONFIDENCE_TOLERANCE}; and the same tempo, or
 * none, within {@value #TEMPO_TOLERANCE} of the reference.
 */
public class KeyTempoBlockAgreementTest extends TestSuiteBase implements MusicalSignalFeatures, TestFeatures {

	/** The sample rate of the synthetic signals, in Hz. */
	private static final int SAMPLE_RATE = 22050;

	/** The confidence tolerance {@link KeyEstimatorTest} compares two estimates of one key with. */
	private static final double CONFIDENCE_TOLERANCE = 0.01;

	/** The accuracy-1 tolerance of {@link TempoEstimatorTest}, as a fraction of the reference tempo. */
	private static final double TEMPO_TOLERANCE = 0.02;

	/**
	 * Key estimates of tonal, atonal, silent and quiet signals, from three seconds (one block) to
	 * thirty seconds (six blocks), agree with the whole-signal graph.
	 */
	@Test(timeout = 1800000)
	public void keyEstimatesAgreeWithWholeSignalAnalysis() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		int length = 3 * SAMPLE_RATE;
		for (int pc = 0; pc < 12; pc++) {
			assertKeyAgrees(estimator, keySignal(pc, true, SAMPLE_RATE, length), length);
		}

		for (int pc : new int[] { 0, 3, 7, 9 }) {
			assertKeyAgrees(estimator, keySignal(pc, false, SAMPLE_RATE, length), length);
		}

		assertKeyAgrees(estimator, whiteNoise(1, length), length);
		assertKeyAgrees(estimator, cp(new PackedCollection(shape(length))), length);
		assertKeyAgrees(estimator, tones(SAMPLE_RATE, length, BASE_MIDI), length);
		assertKeyAgrees(estimator, keySignal(7, true, SAMPLE_RATE, length).multiply(c(0.001)), length);
		assertKeyAgrees(estimator, keySignal(0, false, SAMPLE_RATE, length)
				.add(tones(SAMPLE_RATE, length, BASE_MIDI + 6).multiply(c(0.6))), length);

		for (int seconds : new int[] { 10, 30 }) {
			int longer = seconds * SAMPLE_RATE;
			assertKeyAgrees(estimator, keySignal(5, true, SAMPLE_RATE, longer), longer);
			assertKeyAgrees(estimator, keySignal(9, false, SAMPLE_RATE, longer), longer);
		}
	}

	/**
	 * Tempo estimates of click tracks, a whole-bar loop, a one-shot, silence and noise, from half a
	 * second to twenty seconds (four blocks), agree with the whole-signal graph.
	 */
	@Test(timeout = 1800000)
	public void tempoEstimatesAgreeWithWholeSignalAnalysis() {
		TempoEstimator estimator = new TempoEstimator(SAMPLE_RATE);
		int six = 6 * SAMPLE_RATE;
		for (double bpm : new double[] { 90.0, 120.0, 150.0 }) {
			assertTempoAgrees(estimator, clickTrack(bpm, SAMPLE_RATE, six), six);
		}

		int loop = 4 * SAMPLE_RATE;
		assertTempoAgrees(estimator, clickTrack(120.0, SAMPLE_RATE, loop), loop);
		int oneShot = SAMPLE_RATE / 2;
		assertTempoAgrees(estimator, oneShot(SAMPLE_RATE, oneShot), oneShot);

		int three = 3 * SAMPLE_RATE;
		assertTempoAgrees(estimator, cp(new PackedCollection(shape(three))), three);
		assertTempoAgrees(estimator, whiteNoise(3, three), three);

		int twenty = 20 * SAMPLE_RATE + 1234;
		assertTempoAgrees(estimator, clickTrack(100.0, SAMPLE_RATE, twenty), twenty);
		assertTempoAgrees(estimator, clickTrack(140.0, SAMPLE_RATE, twenty)
				.add(keySignal(2, true, SAMPLE_RATE, twenty).multiply(c(0.3))), twenty);
	}

	/**
	 * Asserts that the estimator's key for a signal agrees with the key decided from the whole-signal
	 * scores.
	 */
	private void assertKeyAgrees(KeyEstimator estimator, CollectionProducer signal, int length) {
		PackedCollection audio = signal.reshape(shape(length)).evaluate();
		try (WaveData data = new WaveData(audio, SAMPLE_RATE)) {
			double[] reference = wholeSignalKeyScores(estimator, cp(audio), length);
			double[] blocks = estimator.scores(data);
			MusicalKey expected = estimator.decide(reference);
			MusicalKey actual = estimator.decide(blocks);
			log("length=" + length + " reference=" + expected + " blocks=" + actual
					+ " levelDifference=" + Math.abs(reference[0] - blocks[0]));

			if (expected == null) {
				assertTrue("expected no key, got " + actual, actual == null);
				return;
			}

			assertTrue("expected " + expected + ", got no key", actual != null);
			assertEquals((double) expected.tonicClass(), (double) actual.tonicClass());
			assertTrue("mode " + actual.scaleShape() + " should be " + expected.scaleShape(),
					expected.scaleShape().equals(actual.scaleShape()));
			assertEquals(expected.confidence(), actual.confidence(), CONFIDENCE_TOLERANCE);
		}
	}

	/**
	 * Asserts that the estimator's tempo for a signal agrees with the tempo decided from the
	 * whole-signal envelope.
	 */
	private void assertTempoAgrees(TempoEstimator estimator, CollectionProducer signal, int length) {
		PackedCollection audio = signal.reshape(shape(length)).evaluate();
		try (WaveData data = new WaveData(audio, SAMPLE_RATE)) {
			Tempo expected = wholeSignalTempo(estimator, cp(audio), length);
			Tempo actual = estimator.estimate(data);
			log("length=" + length + " reference=" + expected + " blocks=" + actual);

			if (expected == null) {
				assertTrue("expected no tempo, got " + actual, actual == null);
				return;
			}

			assertTrue("expected " + expected + ", got no tempo", actual != null);
			assertTrue("tempo " + actual.bpm() + " should be within 2% of " + expected.bpm(),
					Math.abs(actual.bpm() - expected.bpm()) <= TEMPO_TOLERANCE * expected.bpm());
		}
	}

	/**
	 * Computes the key scores of a signal shorter than the analysis cap as one graph over the whole
	 * signal.
	 */
	private double[] wholeSignalKeyScores(KeyEstimator estimator, CollectionProducer mono, int length) {
		int frames = TemporalFeatures.computeNumFrames(length, KeyEstimator.FFT_SIZE, KeyEstimator.HOP_SIZE);
		int freqBins = KeyEstimator.FFT_SIZE / 2 + 1;
		CollectionProducer spectrum = stft(KeyEstimator.FFT_SIZE, KeyEstimator.HOP_SIZE,
				WindowComputation.Type.HANN, mono, frames);
		CollectionProducer magnitude = sqrt(powerSpectrum(spectrum.subset(shape(frames, freqBins, 2), 0, 0, 0)))
				.reshape(shape(frames, freqBins));

		CollectionProducer bank = chromaFilterBank(KeyEstimator.FFT_SIZE, SAMPLE_RATE,
				KeyEstimator.F_MIN, KeyEstimator.F_MAX);
		CollectionProducer classWeight = bank.transpose().sum(1).reshape(shape(KeyProfile.PITCH_CLASSES));
		CollectionProducer chroma = matmul(magnitude, bank).reshape(shape(frames, KeyProfile.PITCH_CLASSES));
		CollectionProducer frameEnergy = magnitude.sum(1).reshape(shape(frames, 1));
		CollectionProducer weighted = matmul(chroma.transpose(), frameEnergy)
				.reshape(shape(KeyProfile.PITCH_CLASSES)).divide(classWeight);

		CollectionProducer level = mono.multiply(mono).mean();
		CollectionProducer centered = subtractMean(weighted);
		CollectionProducer normalized = centered.divide(magnitude(centered).add(c(1e-12)));
		CollectionProducer correlations = matmul(estimator.getProfile().template(), normalized)
				.reshape(shape(KeyProfile.KEYS));
		return concat(level.reshape(shape(1)), weighted, correlations).evaluate().doubleStream().toArray();
	}

	/**
	 * Decides the tempo of a signal shorter than the analysis cap from the onset envelope of one
	 * graph over the whole signal.
	 */
	private Tempo wholeSignalTempo(TempoEstimator estimator, CollectionProducer mono, int length) {
		if (length < TempoEstimator.MIN_BEATS * TempoEstimator.HOP_SIZE) {
			return null;
		}

		CollectionProducer flux = onsetStrength(TempoEstimator.FFT_SIZE, TempoEstimator.HOP_SIZE, SAMPLE_RATE,
				TempoEstimator.MEL_BANDS, 0.0, SAMPLE_RATE / 2.0, mono);
		CollectionProducer envelope = rectify(subtractMean(flux));
		double[] values = envelope.evaluate().doubleStream().toArray();
		CollectionProducer padded = concat(envelope.reshape(shape(values.length)),
				zeros(shape(TempoEstimator.AUTOCORRELATION_SIZE - values.length)));
		double[] raw = autocorrelation(padded).evaluate().doubleStream().toArray();
		return estimator.decide(values, raw, length / (double) SAMPLE_RATE);
	}
}
