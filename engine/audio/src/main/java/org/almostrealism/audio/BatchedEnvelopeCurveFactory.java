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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.audio.filter.MultiOrderFilterEnvelopeProcessor;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * Factory of batched ADSR envelope curves for the batched pattern rendering path.
 * Given per-note scalar parameters, each method composes a single
 * {@link CollectionProducer} that generates every note's {@code [targetLength]}
 * gain curve <em>inside</em> the kernel — so no envelope curve is materialized per
 * note — reproducing the shapes of {@code EnvelopeFeatures} as used by
 * {@code AudioProcessingUtils}.
 *
 * <p>Every curve is evaluated at the note-local time
 * {@code (samplingOffset + i) / sampleRate}: {@link #effectiveSampleIdx} maps each
 * flat output index to the within-note sample index, advanced by the note's
 * {@code samplingOffsets} so a note that began in an earlier window resumes from
 * the correct point. {@link BatchedPatternRenderer} shares that mapping with its
 * resample gather so the two stages read the same note-local timeline.</p>
 *
 * <p>The shape parameters ({@code n}, {@code targetLength}, {@code sampleRate}) are
 * fixed at construction time; no {@code evaluate()} occurs in any method.</p>
 *
 * @see BatchedPatternRenderer
 */
public class BatchedEnvelopeCurveFactory implements CollectionFeatures {

	/** Number of notes processed per batch. */
	private final int n;

	/** Target samples per note (after resampling). */
	private final int targetLength;

	/** Audio sample rate in Hz. */
	private final int sampleRate;

	/**
	 * Constructs an envelope-curve generator for batches of {@code n} notes.
	 *
	 * @param n            notes per batch
	 * @param targetLength target samples per note
	 * @param sampleRate   audio sample rate in Hz
	 * @throws IllegalArgumentException if the batch size, the target length or the sample rate is
	 *         not positive, since the curves divide by the sample rate and index by the lengths
	 */
	public BatchedEnvelopeCurveFactory(int n, int targetLength, int sampleRate) {
		if (n <= 0 || targetLength <= 0 || sampleRate <= 0) {
			throw new IllegalArgumentException("Batch size, target length and sample rate must be positive, were "
					+ n + ", " + targetLength + ", " + sampleRate);
		}

		this.n = n;
		this.targetLength = targetLength;
		this.sampleRate = sampleRate;
	}

	/** Returns the number of notes in each batch. */
	public int getN() { return n; }

	/** Returns the samples per note after resampling, the width of each note's row. */
	public int getTargetLength() { return targetLength; }

	/** Returns the audio sample rate in Hz. */
	public int getSampleRate() { return sampleRate; }

	/**
	 * Returns the note each flat output sample belongs to: element {@code i} of the
	 * {@code [n * targetLength]} result is the row of sample {@code i} in the
	 * {@code [n, targetLength]} batch (see {@link #gridIndex(TraversalPolicy, int)}).
	 *
	 * @return an uncompiled {@link CollectionProducer} of flat shape {@code [n * targetLength]}
	 */
	public CollectionProducer noteIndex() {
		return gridIndex(shape(n, targetLength), 0).reshape(shape(n * targetLength));
	}

	/**
	 * Returns the position of each flat output sample within its note's row, before any sampling
	 * offset (see {@link #effectiveSampleIdx}).
	 *
	 * @return an uncompiled {@link CollectionProducer} of flat shape {@code [n * targetLength]}
	 */
	public CollectionProducer frameIndex() {
		return gridIndex(shape(n, targetLength), 1).reshape(shape(n * targetLength));
	}

	/**
	 * Generates the batched ADSR volume-envelope gain curves for all {@code n}
	 * notes from per-note scalar parameters, reproducing the shape of
	 * {@code EnvelopeFeatures.envelope(duration, attack, decay, sustain, release)}
	 * (used by {@code AudioProcessingUtils.getVolumeEnv}) so the curves are
	 * generated inside the batched kernel rather than materialized per note.
	 *
	 * <p>Attack is clamped to 75% and decay to 25% of the duration. For each note
	 * the gain at sample {@code i} (note-local time {@code t}, see
	 * {@link #effectiveSampleIdx}) is the piecewise-linear ADSR, selected with
	 * strict {@code >} comparisons to match {@code EnvelopeSection}:</p>
	 * <ul>
	 *   <li>{@code t <= a}: {@code min(t/a, 1)}</li>
	 *   <li>{@code a < t <= a+d}: {@code max(0, (1 - p) + sustain*p)}, {@code p = (t-a)/d}</li>
	 *   <li>{@code a+d < t <= duration}: {@code sustain}</li>
	 *   <li>{@code t > duration}: {@code max(0, sustain*(1 - (t-duration)/release))}</li>
	 * </ul>
	 *
	 * @param attack          per-note attack times in seconds, shape {@code [n]}
	 * @param decay           per-note decay times in seconds, shape {@code [n]}
	 * @param sustain         per-note sustain levels, shape {@code [n]}
	 * @param release         per-note release times in seconds, shape {@code [n]}
	 * @param duration        per-note durations in seconds, shape {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer volume(PackedCollection attack,
									 PackedCollection decay,
									 PackedCollection sustain,
									 PackedCollection release,
									 PackedCollection duration,
									 PackedCollection samplingOffsets) {
		int total = n * targetLength;

		CollectionProducer noteIdx = noteIndex();
		CollectionProducer sampleIdx = effectiveSampleIdx(frameIndex(), noteIdx, samplingOffsets, total);
		CollectionProducer time = sampleIdx.divide(c((double) sampleRate));

		CollectionProducer att = c(shape(total), cp(attack), noteIdx);
		CollectionProducer dec = c(shape(total), cp(decay), noteIdx);
		CollectionProducer sus = c(shape(total), cp(sustain), noteIdx);
		CollectionProducer rel = c(shape(total), cp(release), noteIdx);
		CollectionProducer dur = c(shape(total), cp(duration), noteIdx);

		// Clamp attack to 75% and decay to 25% of the duration.
		CollectionProducer a = min(att, dur.multiply(c(0.75)));
		CollectionProducer d = min(dec, dur.multiply(c(0.25)));

		CollectionProducer attackGain = min(time.divide(a), c(1.0));
		CollectionProducer decayGain = linearSegment(time, a, d, c(1.0), sus);
		CollectionProducer releaseGain = linearSegment(time, dur, rel, sus, c(0.0));

		// Piecewise selection (strict >): t>dur ? release : t>a+d ? sustain : t>a ? decay : attack
		CollectionProducer afterAttack = time.greaterThan(a, decayGain, attackGain);
		CollectionProducer afterDecay = time.greaterThan(a.add(d), sus, afterAttack);
		CollectionProducer gain = time.greaterThan(dur, releaseGain, afterDecay);

		return gain.reshape(shape(n, targetLength));
	}

	/**
	 * Generates the batched per-layer envelope gain curves for all {@code n}
	 * notes, reproducing {@code AudioProcessingUtils.getLayerEnv} (used by
	 * {@code ParameterizedLayerEnvelope}). The curve is a three-segment
	 * piecewise-linear envelope through the points {@code (0, v0)},
	 * {@code (d0, v1)}, {@code (d1, v2)}, {@code (d2, v3)}, where
	 * {@code dk = mainDuration * fk}, selected with strict {@code >} comparisons:
	 * {@code t>d1 ? seg2 : t>d0 ? seg1 : seg0}. Each note is evaluated at its
	 * note-local time (see {@link #effectiveSampleIdx}) so a note continuing from
	 * an earlier window resumes at the correct point.
	 *
	 * @param mainDuration    per-note base duration in seconds, shape {@code [n]}
	 * @param f0 per-note segment-0 end fraction of {@code mainDuration}, shape {@code [n]}
	 * @param f1 per-note segment-1 end fraction of {@code mainDuration}, shape {@code [n]}
	 * @param f2 per-note segment-2 end fraction of {@code mainDuration}, shape {@code [n]}
	 * @param v0 per-note level at time 0, shape {@code [n]}
	 * @param v1 per-note level at {@code d0}, shape {@code [n]}
	 * @param v2 per-note level at {@code d1}, shape {@code [n]}
	 * @param v3 per-note level at {@code d2}, shape {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer layer(PackedCollection mainDuration,
									PackedCollection f0, PackedCollection f1, PackedCollection f2,
									PackedCollection v0, PackedCollection v1,
									PackedCollection v2, PackedCollection v3,
									PackedCollection samplingOffsets) {
		int total = n * targetLength;

		CollectionProducer noteIdx = noteIndex();
		CollectionProducer sampleIdx = effectiveSampleIdx(frameIndex(), noteIdx, samplingOffsets, total);
		CollectionProducer time = sampleIdx.divide(c((double) sampleRate));

		CollectionProducer dr = c(shape(total), cp(mainDuration), noteIdx);
		CollectionProducer fr0 = c(shape(total), cp(f0), noteIdx);
		CollectionProducer fr1 = c(shape(total), cp(f1), noteIdx);
		CollectionProducer fr2 = c(shape(total), cp(f2), noteIdx);
		CollectionProducer vol0 = c(shape(total), cp(v0), noteIdx);
		CollectionProducer vol1 = c(shape(total), cp(v1), noteIdx);
		CollectionProducer vol2 = c(shape(total), cp(v2), noteIdx);
		CollectionProducer vol3 = c(shape(total), cp(v3), noteIdx);

		CollectionProducer d0 = dr.multiply(fr0);
		CollectionProducer d1 = dr.multiply(fr1);
		CollectionProducer d2 = dr.multiply(fr2);

		CollectionProducer seg0 = linearSegment(time, c(0.0), d0, vol0, vol1);
		CollectionProducer seg1 = linearSegment(time, d0, d1.subtract(d0), vol1, vol2);
		CollectionProducer seg2 = linearSegment(time, d1, d2.subtract(d1), vol2, vol3);

		CollectionProducer afterFirst = time.greaterThan(d0, seg1, seg0);
		CollectionProducer gain = time.greaterThan(d1, seg2, afterFirst);

		return gain.reshape(shape(n, targetLength));
	}

	/**
	 * Generates every layer's envelope curve from its per-note scalars with {@link #layer}.
	 *
	 * @param layerEnvParams  per-layer envelope scalars, {@code [layer][8]}, each {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @return one uncompiled {@code [n, targetLength]} curve per layer
	 */
	public CollectionProducer[] layerEnvelopeCurves(PackedCollection[][] layerEnvParams,
													PackedCollection samplingOffsets) {
		CollectionProducer[] curves = new CollectionProducer[layerEnvParams.length];
		for (int i = 0; i < layerEnvParams.length; i++) {
			PackedCollection[] p = layerEnvParams[i];
			curves[i] = layer(p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], samplingOffsets);
		}
		return curves;
	}

	/**
	 * Generates the per-sample filter cutoff curve in Hz: the ADSR shape of {@link #volumeEnvelopeCurve}
	 * scaled to {@link MultiOrderFilterEnvelopeProcessor#filterPeak}.
	 *
	 * @param filterAdsr      filter-envelope scalars {@code [5]}, each {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer filterCutoffCurve(PackedCollection[] filterAdsr, PackedCollection samplingOffsets) {
		return volumeEnvelopeCurve(filterAdsr, samplingOffsets)
				.multiply(c(MultiOrderFilterEnvelopeProcessor.filterPeak));
	}

	/**
	 * Generates an ADSR curve from its five per-note scalars with {@link #volume}.
	 *
	 * @param adsr            ADSR scalars {@code [5]} = (attack, decay, sustain, release, duration), each {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer volumeEnvelopeCurve(PackedCollection[] adsr, PackedCollection samplingOffsets) {
		return volume(adsr[0], adsr[1], adsr[2], adsr[3], adsr[4], samplingOffsets);
	}

	/**
	 * Adds the per-note sampling offset to the within-row sample index so a note
	 * that began in an earlier window is read (and enveloped) from its current
	 * within-note position rather than from sample 0. With {@code samplingOffsets}
	 * {@code null} the index is returned unchanged (a sample-0 origin), preserving
	 * the single-window behavior of every existing caller.
	 *
	 * @param sampleIdx       within-row sample index, flat shape {@code [total]}
	 * @param noteIdx         per-sample note index, flat shape {@code [total]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @param total           flat length {@code n * targetLength}
	 * @return the effective within-note sample index, flat shape {@code [total]}
	 */
	public CollectionProducer effectiveSampleIdx(CollectionProducer sampleIdx, CollectionProducer noteIdx,
												 PackedCollection samplingOffsets, int total) {
		if (samplingOffsets == null) return sampleIdx;
		return sampleIdx.add(c(shape(total), cp(samplingOffsets), noteIdx));
	}

	/**
	 * One clamped linear envelope segment, matching
	 * {@code EnvelopeFeatures.linear(offset, duration, startVolume, endVolume)}:
	 * {@code max(0, (1 - p)*startVolume + p*endVolume)} with
	 * {@code p = (time - offset) / duration}. All inputs are flat producers of
	 * the same length (or scalars to broadcast).
	 *
	 * @param time     per-sample time in seconds
	 * @param offset   segment start time in seconds
	 * @param duration segment duration in seconds
	 * @param startV   level at the segment start
	 * @param endV     level at the segment end
	 * @return an uncompiled {@link CollectionProducer} of the segment level
	 */
	private CollectionProducer linearSegment(CollectionProducer time, CollectionProducer offset,
											 CollectionProducer duration, CollectionProducer startV,
											 CollectionProducer endV) {
		CollectionProducer pos = time.subtract(offset).divide(duration);
		CollectionProducer oneMinusPos = pos.multiply(c(-1.0)).add(c(1.0));
		return max(oneMinusPos.multiply(startV).add(pos.multiply(endV)), c(0.0));
	}
}
