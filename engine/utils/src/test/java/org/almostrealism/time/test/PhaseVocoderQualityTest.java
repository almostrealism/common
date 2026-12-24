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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.ResynthesisFeatures;
import org.almostrealism.time.StreamingPhaseVocoder;
import org.almostrealism.time.computations.WindowComputation;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Measures the quality refinements of the phase vocoder on signals whose correct result is known,
 * each against the same stretch without it.
 *
 * <ul>
 *   <li>The transient-aware hop reset ({@link ResynthesisFeatures#phaseVocoderSegments}): an impulse
 *   train is compared with the stretch whose phase restarts only at the signal's first frame, by the
 *   energy that arrives before each stretched onset (pre-echo) and by the energy-weighted width of
 *   each onset. Steady tonal signals (a sine, a sum of sines and a chirp) must not be reset once the
 *   signal's own start has left the detector's history.</li>
 *   <li>Identity phase locking ({@link ResynthesisFeatures#phaseVocoderLock}): sums of steady
 *   sinusoids are compared with the stretch that propagates every bin independently, by how much of
 *   the output the stretched partials do not explain.</li>
 * </ul>
 */
public class PhaseVocoderQualityTest extends TestSuiteBase implements ResynthesisFeatures, TestFeatures {

	/** The sample rate of the synthetic signals, in Hz. */
	private static final int SAMPLE_RATE = 44100;

	/** The analysis frame size. */
	private static final int FFT_SIZE = 2048;

	/** The analysis hop, a quarter of the frame. */
	private static final int ANALYSIS_HOP = 512;

	/** The spacing, in samples, of the impulse train. */
	private static final int SPACING = 8192;

	/** The number of impulses in the train. */
	private static final int CLICKS = 6;

	/** Samples just before a stretched onset that belong to the onset itself rather than to pre-echo. */
	private static final int ONSET_GUARD = 16;

	/** The largest pre-echo allowed, in decibels: at most a quarter of an onset's energy arrives early. */
	private static final double MAX_PRE_ECHO = -6.0;

	/** The length, in samples, of each segment the stretched partials are fitted over: a tenth of a second. */
	private static final int FIT_SEGMENT = SAMPLE_RATE / 10;

	/**
	 * The smallest improvement in signal-to-residual ratio, in decibels, phase locking must make,
	 * for the well separated and the close sum of sinusoids. The measured gains are 31 to 41 dB for
	 * the separated partials and 3.2 to 3.8 dB for the close ones (whose overlapping skirts leave
	 * fewer bins that agree with a peak); each bound sits about two thirds of the smallest measured
	 * gain, so it fails if locking stops working without failing on a rounding change.
	 */
	private static final double[] MIN_LOCK_GAIN = { 20.0, 2.0 };

	/**
	 * Stretching an impulse train with the onset resets moves less energy ahead of each onset and
	 * keeps each onset narrower than the plain phase vocoder does. The impulses sit on the
	 * analysis-hop grid at {@code t}, so each belongs at {@code ratio * t} in the output. For every
	 * impulse the pre-echo is the energy in the half spacing before that position (less a few
	 * samples of the onset itself) as a fraction of the energy within half a spacing either side,
	 * and the spread is the energy-weighted RMS distance from it. The worst impulse is reported.
	 *
	 * <p>Both must improve on the plain vocoder, and stay within stated bounds: the pre-echo below
	 * {@link #MAX_PRE_ECHO}, and the spread within half a synthesis hop, so each onset is placed to
	 * within the resolution the synthesis grid offers. The plain vocoder fails both (its pre-echo is
	 * near 0 dB and its spread one to two synthesis hops). What remains with the resets comes from the
	 * first frame that sees an impulse: restarting from its measured phase places its copy of the
	 * impulse {@code (ratio - 1)} times the impulse's offset from that frame's centre early.</p>
	 */
	@Test(timeout = 600000)
	public void onsetResetsConcentrateClickEnergy() {
		PackedCollection clicks = clickTrain();
		List<String> failures = new ArrayList<>();

		for (double ratio : new double[] { 1.5, 2.0 }) {
			int synthesisHop = (int) Math.round(ratio * ANALYSIS_HOP);
			double[] plain = onsetMeasures(stretch(clicks, synthesisHop, false), ratio);
			double[] reset = onsetMeasures(stretch(clicks, synthesisHop, true), ratio);
			log("ratio=" + ratio + " preEchoPlain=" + plain[0] + "dB preEchoReset=" + reset[0] +
					"dB spreadPlain=" + plain[1] + " spreadReset=" + reset[1] + " samples");

			if (reset[0] >= plain[0] || reset[0] > MAX_PRE_ECHO) {
				failures.add("ratio " + ratio + " pre-echo " + reset[0] + " dB");
			}
			if (reset[1] >= plain[1] || reset[1] > synthesisHop / 2.0) {
				failures.add("ratio " + ratio + " spread " + reset[1] + " samples");
			}
		}

		assertTrue(String.join(", ", failures), failures.isEmpty());
	}

	/**
	 * The onset detector resets every impulse of an impulse train and none of a steady sine, a sum
	 * of sines or a linear chirp. Only frames whose analysis window, and the window of every frame of
	 * the detector's history, lie wholly inside the signal are counted: the start of a signal is
	 * itself an onset from silence, and the frames whose history still holds it restart by design.
	 */
	@Test(timeout = 600000)
	public void tonalMaterialIsNotReset() {
		int length = 2 * SAMPLE_RATE;
		CollectionProducer sample = integers(0, length);
		double step = 2.0 * Math.PI / SAMPLE_RATE;

		PackedCollection sine = signal(length, sin(sample.multiply(step * 440.0)));
		PackedCollection chord = signal(length, sin(sample.multiply(step * 220.0)).multiply(0.5)
				.add(sin(sample.multiply(step * 1234.5)).multiply(0.3))
				.add(sin(sample.multiply(step * 5000.0)).multiply(0.2)));
		double sweep = (8000.0 - 100.0) / (2.0 * length);
		PackedCollection chirp = signal(length,
				sin(sample.multiply(step * 100.0).add(sample.multiply(sample).multiply(step * sweep))));

		List<String> failures = new ArrayList<>();
		String[] names = { "sine", "chord", "chirp" };
		PackedCollection[] tonal = { sine, chord, chirp };
		for (int i = 0; i < tonal.length; i++) {
			List<Integer> resets = interiorResets(tonal[i]);
			log(names[i] + " interiorResets=" + resets);
			if (!resets.isEmpty()) failures.add(names[i] + " reset at frames " + resets);
		}

		List<Integer> clickResets = interiorResets(clickTrain());
		int onsets = 0;
		for (int i = 0; i < clickResets.size(); i++) {
			if (i == 0 || clickResets.get(i) > clickResets.get(i - 1) + 1) onsets++;
		}
		log("clicks interiorResets=" + clickResets + " onsets=" + onsets);
		if (onsets != CLICKS) failures.add("click train reset " + onsets + " onsets, not " + CLICKS);

		assertTrue(String.join(", ", failures), failures.isEmpty());
	}

	/**
	 * Stretching sums of steady sinusoids with identity phase locking leaves less of the output
	 * unexplained by the stretched partials than propagating every bin independently does. The
	 * partials are whole multiples of 10 Hz, so over every {@link #FIT_SEGMENT} samples (a tenth of a
	 * second) they complete whole cycles and are exactly orthogonal; each segment of the output is
	 * projected onto them, which fits every partial's amplitude and phase in that segment, and the
	 * signal-to-residual ratio is the fitted energy over the energy left. A phase vocoder keeps a
	 * steady partial's frequency, so what is left is the smear and beating that independently
	 * propagated bins add ("phasiness"). One sum has well separated partials; the other has two
	 * partials 80 Hz (3.7 bins) apart, resolved but with overlapping skirts. The ratios are not
	 * whole numbers: at a whole-number ratio every bin's phase ambiguity scales to whole turns, so the
	 * plain vocoder already reproduces steady partials (about 100 dB at a ratio of 2).
	 *
	 * <p>Locking must improve the ratio by at least the signal's {@link #MIN_LOCK_GAIN} for every
	 * stretch.</p>
	 */
	@Test(timeout = 900000)
	public void phaseLockingReducesPhasiness() {
		int length = SAMPLE_RATE;
		double[][] frequencies = { { 440.0, 1230.0, 5000.0 }, { 440.0, 520.0, 1230.0 } };
		double[][] amplitudes = { { 0.5, 0.3, 0.2 }, { 0.4, 0.4, 0.2 } };
		String[] names = { "separated", "close" };
		List<String> failures = new ArrayList<>();

		for (int s = 0; s < frequencies.length; s++) {
			CollectionProducer sum = c(0.0);
			for (int p = 0; p < frequencies[s].length; p++) {
				sum = sum.add(sin(integers(0, length).multiply(2.0 * Math.PI * frequencies[s][p] / SAMPLE_RATE))
						.multiply(amplitudes[s][p]));
			}
			PackedCollection source = signal(length, sum);

			for (double ratio : new double[] { 1.25, 1.5, 1.75 }) {
				int synthesisHop = (int) Math.round(ratio * ANALYSIS_HOP);
				double plain = partialFit(streamed(source, synthesisHop, 0), frequencies[s]);
				double locked = partialFit(streamed(source, synthesisHop, PHASE_LOCK_RADIUS), frequencies[s]);
				log(names[s] + " ratio=" + ratio + " srrPlain=" + plain + "dB srrLocked=" + locked + "dB");
				if (locked < plain + MIN_LOCK_GAIN[s]) {
					failures.add(names[s] + " ratio " + ratio + ": " + plain + " -> " + locked + " dB");
				}
			}
		}

		assertTrue(String.join(", ", failures), failures.isEmpty());
	}

	/**
	 * Returns the signal-to-residual ratio, in decibels, of a stretched sum of sinusoids: each
	 * {@link #FIT_SEGMENT}-sample segment clear of the first and last two frames is projected onto
	 * the partials' sines and cosines, and the projection's energy is compared with what is left.
	 *
	 * @param output      the stretched signal
	 * @param frequencies the partials' frequencies, whole multiples of 10 Hz
	 * @return the signal-to-residual ratio, in decibels
	 */
	private static double partialFit(double[] output, double[] frequencies) {
		double fitted = 0.0;
		double residual = 0.0;
		for (int start = 2 * FFT_SIZE; start + FIT_SEGMENT <= output.length - 2 * FFT_SIZE; start += FIT_SEGMENT) {
			double[] fit = new double[FIT_SEGMENT];
			for (double frequency : frequencies) {
				double w = 2.0 * Math.PI * frequency / SAMPLE_RATE;
				double a = 0.0;
				double b = 0.0;
				for (int i = 0; i < FIT_SEGMENT; i++) {
					a += output[start + i] * Math.cos(w * (start + i));
					b += output[start + i] * Math.sin(w * (start + i));
				}
				for (int i = 0; i < FIT_SEGMENT; i++) {
					fit[i] += 2.0 / FIT_SEGMENT * (a * Math.cos(w * (start + i)) + b * Math.sin(w * (start + i)));
				}
			}
			for (int i = 0; i < FIT_SEGMENT; i++) {
				double error = output[start + i] - fit[i];
				fitted += fit[i] * fit[i];
				residual += error * error;
			}
		}
		return 10 * Math.log10(fitted / residual);
	}

	/**
	 * Returns an impulse train of {@link #CLICKS} unit impulses spaced {@link #SPACING} apart, the
	 * first at half a spacing, all on the analysis-hop grid.
	 *
	 * @return the impulse train
	 */
	private PackedCollection clickTrain() {
		int length = SPACING * CLICKS;
		return signal(length, greaterThan(c(0.5),
				mod(integers(0, length).subtract(c(SPACING / 2.0)).add(c((double) length)), c((double) SPACING)),
				c(1.0), c(0.0)));
	}

	/**
	 * Evaluates a signal into a new collection.
	 *
	 * @param length the number of samples
	 * @param value  the producer of the samples
	 * @return the evaluated signal
	 */
	private PackedCollection signal(int length, CollectionProducer value) {
		PackedCollection data = new PackedCollection(shape(length));
		value.into(data.traverseEach()).evaluate();
		return data;
	}

	/**
	 * Returns the number of analysis frames centred on the samples {@code k * ANALYSIS_HOP} that
	 * cover a signal.
	 *
	 * @param length the number of samples
	 * @return the number of frames
	 */
	private static int frameCount(int length) {
		return (length + ANALYSIS_HOP - 1) / ANALYSIS_HOP + 1;
	}

	/**
	 * Analyses a signal into centred frames in polar form, preceded by the silent context frames the
	 * whole-signal phase vocoder uses.
	 *
	 * @param signal the signal
	 * @return the context and analysis frames in polar form
	 */
	private CollectionProducer polarFrames(PackedCollection signal) {
		int numFrames = frameCount(signal.getMemLength());
		int analysisLength = (numFrames - 1) * ANALYSIS_HOP + FFT_SIZE;
		CollectionProducer padded = pad(shape(analysisLength), cp(signal), FFT_SIZE / 2);
		CollectionProducer frames = stft(FFT_SIZE, ANALYSIS_HOP, WindowComputation.Type.HANN, padded, numFrames);
		return pad(shape(PHASE_VOCODER_CONTEXT + numFrames, FFT_SIZE, 2), polar(frames),
				PHASE_VOCODER_CONTEXT, 0, 0);
	}

	/**
	 * Stretches a signal with the whole-signal phase vocoder, either with its onset resets or with
	 * the phase restarting only at the signal's first frame, and without phase locking, so that the
	 * reset is measured on its own, and returns the first {@code ratio * length} output samples.
	 *
	 * @param signal       the signal
	 * @param synthesisHop the synthesis hop
	 * @param onsetResets  whether the phase restarts at detected onsets
	 * @return the stretched signal
	 */
	private double[] stretch(PackedCollection signal, int synthesisHop, boolean onsetResets) {
		int length = signal.getMemLength();
		int numFrames = frameCount(length);
		CollectionProducer polar = polarFrames(signal);
		CollectionProducer segments = onsetResets ? phaseVocoderSegments(polar, c(0.0))
				: greaterThan(integers(0, numFrames + 1), c(0.5), c(1.0), c(0.0));
		CollectionProducer phase = phaseVocoderPhase(polar, segments, zeros(shape(FFT_SIZE)),
				ANALYSIS_HOP, synthesisHop);
		CollectionProducer spectra = phaseVocoderSpectra(polar, phase, c(0.0), c((double) numFrames));
		int outLength = (int) ((long) length * synthesisHop / ANALYSIS_HOP);
		try (PackedCollection output = istft(spectra, WindowComputation.Type.HANN, synthesisHop).evaluate()) {
			return output.toArray(FFT_SIZE / 2, outLength);
		}
	}

	/**
	 * Stretches a signal through a {@link StreamingPhaseVocoder} with the default block size, with or
	 * without phase locking, and returns the first {@code ratio * length} output samples.
	 *
	 * @param signal       the signal
	 * @param synthesisHop the synthesis hop
	 * @param lockRadius   the phase-locking radius, or zero to propagate every bin independently
	 * @return the stretched signal
	 */
	private double[] streamed(PackedCollection signal, int synthesisHop, int lockRadius) {
		int outLength = (int) ((long) signal.getMemLength() * synthesisHop / ANALYSIS_HOP);
		AtomicInteger written = new AtomicInteger();
		try (PackedCollection output = new PackedCollection(shape(outLength));
			 StreamingPhaseVocoder stream = new StreamingPhaseVocoder(FFT_SIZE, ANALYSIS_HOP, synthesisHop,
					 StreamingPhaseVocoder.DEFAULT_BLOCK_FRAMES, lockRadius,
					 block -> output.setFrom(written.getAndAdd(block.getMemLength()), block))) {
			stream.push(signal);
			stream.finish(outLength);
			return output.toArray(0, outLength);
		}
	}

	/**
	 * Measures the worst pre-echo, in decibels relative to the energy around the onset, and the
	 * worst energy-weighted RMS width, in samples, over the stretched impulses.
	 *
	 * @param output the stretched impulse train
	 * @param ratio  the stretch ratio
	 * @return the worst pre-echo and the worst spread
	 */
	private static double[] onsetMeasures(double[] output, double ratio) {
		int half = (int) Math.round(ratio * SPACING / 2);
		double worstPreEcho = Double.NEGATIVE_INFINITY;
		double worstSpread = 0.0;
		for (int j = 0; j < CLICKS; j++) {
			int onset = (int) Math.round(ratio * (SPACING / 2 + (long) j * SPACING));
			double total = 0.0;
			double before = 0.0;
			double moment = 0.0;
			for (int i = Math.max(0, onset - half); i < Math.min(output.length, onset + half); i++) {
				double energy = output[i] * output[i];
				total += energy;
				moment += energy * (i - onset) * (i - onset);
				if (i < onset - ONSET_GUARD) before += energy;
			}
			worstPreEcho = Math.max(worstPreEcho, 10 * Math.log10(before / total));
			worstSpread = Math.max(worstSpread, Math.sqrt(moment / total));
		}
		return new double[] { worstPreEcho, worstSpread };
	}

	/**
	 * Returns the frames, among those whose analysis window and detector history lie wholly inside
	 * the signal, at which the onset detector restarts the phase.
	 *
	 * @param signal the signal
	 * @return the indices of the restarting frames, ascending
	 */
	private List<Integer> interiorResets(PackedCollection signal) {
		int length = signal.getMemLength();
		int numFrames = frameCount(length);
		double[] segments = phaseVocoderSegments(polarFrames(signal), c(0.0)).evaluate()
				.toArray(0, numFrames + 1);
		int firstInterior = FFT_SIZE / (2 * ANALYSIS_HOP) + ONSET_HISTORY;
		int lastInterior = (length - FFT_SIZE / 2) / ANALYSIS_HOP;
		List<Integer> resets = new ArrayList<>();
		for (int frame = firstInterior; frame <= lastInterior; frame++) {
			if (segments[frame + 1] == frame + 1) resets.add(frame);
		}
		return resets;
	}
}
