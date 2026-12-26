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

package org.almostrealism.time;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.GeometryFeatures;

/**
 * Sample-rate harmonic oscillators driven by a frame-rate fundamental frequency, and the
 * excitation signal of neural source-filter waveform models built from them.
 *
 * <p>The fundamental frequency arrives once per frame of {@code hop} samples and is held
 * constant across the frame (nearest-neighbour upsampling). Harmonic {@code k} (for
 * {@code k = 1 .. harmonics}) then advances by {@code r = frac(k * f0 / sampleRate)} cycles per
 * sample, and its phase at sample {@code j} of frame {@code t} is the inclusive running sum
 * of those increments plus an initial phase:
 * <pre>
 *   phase[t, j, k] = sum_{u &lt; t} hop * r[u, k]  +  (j + 1) * r[t, k]  +  phase0[k]
 * </pre>
 * Because the increment is constant within a frame, the running sum over samples factors into
 * a running sum over frames — one {@link MatrixFeatures#cumulativeRowSum} of the per-frame
 * advances — and a ramp inside each frame. Only the fractional part of a phase affects a sine,
 * so each per-frame advance and each frame offset is reduced modulo one before it is combined,
 * which keeps the phase in single precision accurate over long signals. The whole computation
 * is a fixed graph over the frame values with no host loop.</p>
 */
public interface HarmonicSourceFeatures extends MatrixFeatures, GeometryFeatures {

	/**
	 * A bank of sine oscillators at the first {@code harmonics} multiples of a frame-rate
	 * fundamental frequency.
	 *
	 * @param f0           the fundamental frequency in Hz, {@code [batch, frames]}
	 * @param initialPhase the initial phase of each harmonic in cycles, {@code [batch, harmonics]}
	 * @param hop          samples per frame
	 * @param sampleRate   the output sample rate in Hz
	 * @param harmonics    the number of harmonics, the first being the fundamental
	 * @return {@code sin(2 pi phase)} for every harmonic, {@code [batch, harmonics, frames * hop]}
	 * @throws IllegalArgumentException if the shapes are inconsistent
	 */
	default CollectionProducer harmonicOscillators(Producer<PackedCollection> f0,
												   Producer<PackedCollection> initialPhase,
												   int hop, double sampleRate, int harmonics) {
		TraversalPolicy f0Shape = shape(f0);
		if (f0Shape.getDimensions() != 2 || shape(initialPhase).getTotalSize() != f0Shape.length(0) * harmonics) {
			throw new IllegalArgumentException("harmonicOscillators requires f0 [batch, frames] and initial phases"
					+ " [batch, " + harmonics + "], not " + f0Shape + " and " + shape(initialPhase));
		}

		int batch = f0Shape.length(0);
		int frames = f0Shape.length(1);
		int samples = frames * hop;

		CollectionProducer multiples = integers(1, harmonics + 1).traverse(0).repeat(batch * frames)
				.reshape(batch, frames, harmonics);
		CollectionProducer rate = c(f0).reshape(batch, frames).traverse(2).repeat(harmonics)
				.reshape(batch, frames, harmonics)
				.multiply(multiples).divide(c(sampleRate)).mod(1.0);

		CollectionProducer advance = rate.multiply(c((double) hop)).mod(1.0);
		CollectionProducer advanceByFrame = advance.permute(1, 0, 2).reshape(frames, batch * harmonics);
		CollectionProducer offset = cumulativeRowSum(advanceByFrame).subtract(advanceByFrame).mod(1.0)
				.reshape(frames, batch, harmonics).permute(1, 0, 2);

		CollectionProducer ramp = integers(1, hop + 1).traverse(1).repeat(harmonics)
				.traverse(0).repeat(batch * frames).reshape(batch, frames, hop, harmonics);
		CollectionProducer start = c(initialPhase).reshape(batch, harmonics).traverse(1).repeat(samples)
				.reshape(batch, frames, hop, harmonics);

		CollectionProducer phase = offset.traverse(2).repeat(hop)
				.add(rate.traverse(2).repeat(hop).multiply(ramp))
				.add(start)
				.mod(1.0);

		return sin(phase.multiply(c(2 * Math.PI)))
				.reshape(batch, samples, harmonics).permute(0, 2, 1);
	}

	/**
	 * The harmonic excitation of a neural source-filter model: the
	 * {@link #harmonicOscillators oscillator bank} scaled by {@code sineAmplitude} where the
	 * frame is voiced ({@code f0 > voicedThreshold}) and silent where it is not, plus Gaussian
	 * noise whose standard deviation is {@code noiseStd} where voiced and
	 * {@code sineAmplitude / 3} where unvoiced.
	 *
	 * @param f0              the fundamental frequency in Hz, {@code [batch, frames]}
	 * @param initialPhase    the initial phase of each harmonic in cycles, {@code [batch, harmonics]}
	 * @param noise           standard normal noise, {@code [batch, harmonics, frames * hop]}
	 * @param hop             samples per frame
	 * @param sampleRate      the output sample rate in Hz
	 * @param harmonics       the number of harmonics
	 * @param sineAmplitude   the amplitude of each voiced sine
	 * @param noiseStd        the standard deviation of the noise in voiced frames
	 * @param voicedThreshold the frequency above which a frame is voiced
	 * @return the excitation, {@code [batch, harmonics, frames * hop]}
	 */
	default CollectionProducer harmonicExcitation(Producer<PackedCollection> f0,
												  Producer<PackedCollection> initialPhase,
												  Producer<PackedCollection> noise,
												  int hop, double sampleRate, int harmonics,
												  double sineAmplitude, double noiseStd,
												  double voicedThreshold) {
		TraversalPolicy f0Shape = shape(f0);
		int batch = f0Shape.length(0);
		int frames = f0Shape.length(1);
		int samples = frames * hop;

		CollectionProducer voiced = greaterThan(c(f0), c(voicedThreshold), c(1.0), c(0.0))
				.reshape(batch, frames).traverse(2).repeat(hop)
				.reshape(batch, samples).traverse(1).repeat(harmonics)
				.reshape(batch, harmonics, samples);
		CollectionProducer noiseScale = voiced.multiply(c(noiseStd - sineAmplitude / 3))
				.add(c(sineAmplitude / 3));

		return harmonicOscillators(f0, initialPhase, hop, sampleRate, harmonics)
				.multiply(c(sineAmplitude)).multiply(voiced)
				.add(c(noise).reshape(batch, harmonics, samples).multiply(noiseScale));
	}
}
