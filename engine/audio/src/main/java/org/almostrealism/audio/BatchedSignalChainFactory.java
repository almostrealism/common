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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.AggregatedProducerComputation;
import org.almostrealism.time.TemporalFeatures;

/**
 * Factory of the per-note signal-chain stages of the batched pattern rendering path, for one
 * fixed batch shape. Each method composes an uncompiled {@link CollectionProducer} for one stage
 * of the chain that {@link BatchedPatternRenderer} assembles into its dispatches:
 * <ol>
 *   <li><b>Resample</b> ({@link #resample}) — per-row linear interpolation gather from
 *       {@code [n, sourceLength]} sources using per-note pitch ratios</li>
 *   <li><b>Layer merge</b> ({@link #merged}) — per-layer resample times per-layer envelope,
 *       summed over the layers</li>
 *   <li><b>Filter and volume envelope</b> ({@link #filterVolume}, {@link #filterVolumePadded})
 *       — padded-row FIR low-pass with a per-sample cutoff, then the per-sample volume gain</li>
 *   <li><b>Accumulate</b> ({@link #reduceAligned}, {@link #sumRowsAtOffsets}) — sum over the note
 *       axis, either aligned or placed at per-note destination offsets</li>
 * </ol>
 *
 * <p>The shape parameters ({@code n}, {@code sourceLength}, {@code targetLength},
 * {@code sampleRate}, {@code filterOrder}) are fixed at construction time, and the envelope
 * curves the chain applies come from the {@link BatchedEnvelopeCurveFactory} this factory builds
 * for the same shape, so the resample gather and every envelope read the same note-local
 * timeline. No {@code evaluate()} occurs in any method.</p>
 *
 * @see BatchedPatternRenderer
 * @see BatchedEnvelopeCurveFactory
 */
public class BatchedSignalChainFactory implements CollectionFeatures, TemporalFeatures {

	/** Number of notes processed per batch. */
	private final int n;

	/** Source samples per note (before resampling). */
	private final int sourceLength;

	/** Target samples per note (after resampling). */
	private final int targetLength;

	/** Audio sample rate in Hz. */
	private final int sampleRate;

	/** FIR filter order used by the filter envelope stage. */
	private final int filterOrder;

	/** Half the filter order; the per-row padding of the filter stage. */
	private final int padHalf;

	/** Generates the batched ADSR envelope curves for this factory's shape. */
	private final BatchedEnvelopeCurveFactory envelopeCurves;

	/**
	 * Constructs a stage factory for batches of {@code n} notes.
	 *
	 * @param n            notes per batch
	 * @param sourceLength source samples per note before resampling
	 * @param targetLength target samples per note after resampling
	 * @param sampleRate   audio sample rate in Hz
	 * @param filterOrder  FIR filter order for the per-row lowpass stage
	 */
	public BatchedSignalChainFactory(int n, int sourceLength, int targetLength,
									 int sampleRate, int filterOrder) {
		this.n = n;
		this.sourceLength = sourceLength;
		this.targetLength = targetLength;
		this.sampleRate = sampleRate;
		this.filterOrder = filterOrder;
		this.padHalf = filterOrder / 2;
		this.envelopeCurves = new BatchedEnvelopeCurveFactory(n, targetLength, sampleRate);
	}

	/**
	 * Returns the envelope-curve factory for this factory's shape, whose curves share the
	 * note-local timeline of {@link #resample}.
	 *
	 * @return the envelope-curve factory
	 */
	public BatchedEnvelopeCurveFactory getEnvelopeCurves() { return envelopeCurves; }

	/**
	 * Returns the length of one padded row read by the filter stage,
	 * {@code targetLength + filterOrder} (rounded down to an even pad).
	 *
	 * @return the padded row length in samples
	 */
	public int getPaddedRowLength() { return targetLength + 2 * padHalf; }

	/**
	 * Builds a single-note linear-resample producer that maps a {@code [sourceLength]} source
	 * to {@code [targetLength]} via fractional-position lerp.
	 *
	 * @param source source audio buffer of length {@code sourceLength}
	 * @param ratio  resample ratio — reads source at {@code sample × ratio}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [targetLength]}
	 */
	public CollectionProducer resample(PackedCollection source, Producer<PackedCollection> ratio) {
		CollectionProducer srcPos = integers(0, targetLength).multiply(ratio);
		CollectionProducer fPos = floor(srcPos);
		CollectionProducer frac = srcPos.subtract(fPos);
		CollectionProducer s0 = c(shape(targetLength), cp(source), fPos);
		CollectionProducer s1 = c(shape(targetLength), cp(source), fPos.add(c(1.0)));
		return s0.add(frac.multiply(s1.subtract(s0)));
	}

	/**
	 * Batched linear resample for one source layer. Maps each flat output index to
	 * {@code (noteIdx, sampleIdx)} and gathers from the note's source row with linear
	 * interpolation, using the per-note {@code ratios}.
	 *
	 * @param source          flattened source audio, shape {@code [n, sourceLength]}
	 * @param ratios          per-note pitch ratios, shape {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or
	 *                        {@code null} to read every note from sample 0
	 * @param sourceOffsets   per-note raw-source frame held at the start of each note's source
	 *                        row, shape {@code [n]}, or {@code null} when every row starts at the
	 *                        note's first raw frame
	 * @return an uncompiled {@link CollectionProducer} of flat shape {@code [n * targetLength]}
	 */
	public CollectionProducer resample(PackedCollection source, PackedCollection ratios,
									   PackedCollection samplingOffsets, PackedCollection sourceOffsets) {
		int totalSamples = n * targetLength;

		CollectionProducer noteIdx = envelopeCurves.noteIndex();
		CollectionProducer sampleIdx = envelopeCurves.effectiveSampleIdx(
				envelopeCurves.frameIndex(), noteIdx, samplingOffsets, totalSamples);
		// Per-row ratio: ratios[noteIdx]
		CollectionProducer perNoteRatio = c(shape(totalSamples), cp(ratios), noteIdx);
		CollectionProducer srcPos = sampleIdx.multiply(perNoteRatio);
		CollectionProducer fPos = floor(srcPos);
		CollectionProducer frac = srcPos.subtract(fPos);
		// Absolute indices within the flat [N * sourceLength] buffer; a row may begin past raw frame 0
		CollectionProducer sourceBaseIdx = noteIdx.multiply(c((double) sourceLength));
		if (sourceOffsets != null) {
			sourceBaseIdx = sourceBaseIdx.subtract(c(shape(totalSamples), cp(sourceOffsets), noteIdx));
		}
		CollectionProducer srcIdx0 = sourceBaseIdx.add(fPos);
		CollectionProducer srcIdx1 = sourceBaseIdx.add(fPos.add(c(1.0)));
		CollectionProducer flatSource = cp(source).reshape(shape(n * sourceLength));
		CollectionProducer batchedS0 = c(shape(totalSamples), flatSource, srcIdx0);
		CollectionProducer batchedS1 = c(shape(totalSamples), flatSource, srcIdx1);
		return batchedS0.add(frac.multiply(batchedS1.subtract(batchedS0)));
	}

	/**
	 * Layer merge: resamples each source layer by its per-note ratio, multiplies it by its
	 * per-layer envelope when one is given, and sums the layers. The percussion chain, which has
	 * no per-layer envelope, passes {@code null} envelopes.
	 *
	 * @param sources         per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios          per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param layerEnvelopes  per-layer per-note per-sample envelopes, each shape {@code [n, targetLength]},
	 *                        or {@code null} to sum the resampled layers without an envelope
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @param sourceOffsets   per-layer per-note raw frame at the start of each source row, each
	 *                        shape {@code [n]}, or {@code null} when every row starts at frame 0
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 * @throws IllegalArgumentException if {@code sources} is empty
	 */
	public CollectionProducer merged(PackedCollection[] sources,
									 PackedCollection[] ratios,
									 CollectionProducer[] layerEnvelopes,
									 PackedCollection samplingOffsets,
									 PackedCollection[] sourceOffsets) {
		if (sources.length == 0) {
			throw new IllegalArgumentException("At least one source layer is required");
		}

		int totalSamples = n * targetLength;
		CollectionProducer merged = null;
		for (int i = 0; i < sources.length; i++) {
			CollectionProducer layer = resample(sources[i], ratios[i], samplingOffsets,
					sourceOffsets == null ? null : sourceOffsets[i]);
			if (layerEnvelopes != null) {
				layer = layer.multiply(layerEnvelopes[i].reshape(shape(totalSamples)));
			}
			merged = (merged == null) ? layer : merged.add(layer);
		}

		return merged.reshape(shape(n, targetLength));
	}

	/**
	 * Layer merge followed by the filter and volume envelopes: {@link #merged} then
	 * {@link #filterVolume}.
	 *
	 * @param sources         per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios          per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param layerEnvelopes  per-layer per-note per-sample envelopes, each shape {@code [n, targetLength]}
	 * @param filterCutoffs   post-merge per-note cutoff envelopes, shape {@code [n, targetLength]}
	 * @param volumeEnvelopes post-merge per-note volume envelopes, shape {@code [n, targetLength]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @param sourceOffsets   per-layer per-note raw frame at the start of each source row, each
	 *                        shape {@code [n]}, or {@code null} when every row starts at frame 0
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 * @throws IllegalArgumentException if {@code sources} is empty
	 */
	public CollectionProducer voiced(PackedCollection[] sources,
									 PackedCollection[] ratios,
									 CollectionProducer[] layerEnvelopes,
									 CollectionProducer filterCutoffs,
									 CollectionProducer volumeEnvelopes,
									 PackedCollection samplingOffsets,
									 PackedCollection[] sourceOffsets) {
		return filterVolume(merged(sources, ratios, layerEnvelopes, samplingOffsets, sourceOffsets),
				filterCutoffs, volumeEnvelopes);
	}

	/**
	 * Padded-row FIR filter envelope followed by the element-wise volume envelope, applied to
	 * an already-merged {@code [n, targetLength]} audio signal. Each row is padded by
	 * {@code filterOrder/2} zeros on each side so FIR boundary reads at row transitions land in
	 * padding rather than adjacent-note audio; the pad zones are trimmed afterward.
	 *
	 * @param audio2D         merged per-note audio, shape {@code [n, targetLength]}
	 * @param filterCutoffs2D per-note per-sample cutoff envelopes, shape {@code [n, targetLength]}
	 * @param volumeEnv2D     per-note per-sample volume gain envelopes, shape {@code [n, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer filterVolume(CollectionProducer audio2D,
										   CollectionProducer filterCutoffs2D,
										   CollectionProducer volumeEnv2D) {
		return filterVolumePadded(padFlat(audio2D), padFlat(filterCutoffs2D), volumeEnv2D);
	}

	/**
	 * Pads each {@code [targetLength]} row of a {@code [n, targetLength]} producer by
	 * {@code filterOrder/2} zeros on each side and flattens the result, the layout the
	 * per-sample FIR of {@link #filterVolumePadded} reads.
	 *
	 * @param rows2D per-note rows, shape {@code [n, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of flat shape {@code [n * paddedRowLength]}
	 *         (see {@link #getPaddedRowLength()})
	 */
	public CollectionProducer padFlat(CollectionProducer rows2D) {
		return pad(rows2D, 0, padHalf).reshape(shape(n * getPaddedRowLength()));
	}

	/**
	 * Filter and volume envelope over already padded, flattened inputs (see {@link #padFlat}):
	 * the per-sample FIR low-pass of {@code flatPaddedAudio} with the cutoff
	 * {@code flatPaddedCutoff}, trimmed of its pad zones, then multiplied by the volume envelope.
	 *
	 * @param flatPaddedAudio  padded merged audio, flat shape {@code [n * paddedRowLength]}
	 *                         (see {@link #getPaddedRowLength()})
	 * @param flatPaddedCutoff padded per-sample cutoff in Hz, same shape as {@code flatPaddedAudio}
	 * @param volumeEnv2D      per-note per-sample volume gain envelopes, shape {@code [n, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer filterVolumePadded(CollectionProducer flatPaddedAudio,
												 CollectionProducer flatPaddedCutoff,
												 CollectionProducer volumeEnv2D) {
		int totalSamples = n * targetLength;

		CollectionProducer filtered =
				c(lowPass(traverseEach(flatPaddedAudio), flatPaddedCutoff, sampleRate, filterOrder));
		CollectionProducer filtered2D = filtered.reshape(shape(n, getPaddedRowLength()));
		CollectionProducer trimmed = subset(shape(n, targetLength), filtered2D, 0, padHalf);

		CollectionProducer flatTrimmed = trimmed.reshape(shape(totalSamples));
		CollectionProducer flatVolumeEnv = volumeEnv2D.reshape(shape(totalSamples));
		CollectionProducer voiced = flatTrimmed.multiply(flatVolumeEnv);
		return voiced.reshape(shape(n, targetLength));
	}

	/**
	 * Aligned accumulate-reduce: sum across the note axis, {@code [n, targetLength] → [targetLength]},
	 * by permuting to {@code [targetLength, n]} and reducing the note axis. This is the
	 * placement-free reduction; {@link #sumRowsAtOffsets} is its offset-aware generalization.
	 *
	 * @param voiced2D per-note voiced audio, shape {@code [n, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [targetLength]}
	 */
	public CollectionProducer reduceAligned(CollectionProducer voiced2D) {
		return sumNoteAxis(permute(voiced2D, 1, 0), targetLength);
	}

	/**
	 * Offset-aware sum of dense rows over an uncompiled {@code flatRows} producer (flat shape
	 * {@code [noteCount * rowLength]}): places each note's row into a {@code [windowWidth]}
	 * output at the note's destination offset, summing overlaps, so it can be fused directly
	 * onto an upstream chain and compiled as a single kernel. This is the batched form of the
	 * per-note ranged accumulate {@code PatternFeatures.sumToDestination} performs.
	 *
	 * <p>It is a gather-and-reduce producer, unlike the accumulating
	 * {@link org.almostrealism.algebra.MatrixFeatures#scatterAdd} operation, which adds the
	 * entries of a sparse matrix into a destination with atomic writes in its own kernel and so
	 * cannot be fused onto the chain that computes the rows.</p>
	 *
	 * <p>For output frame {@code f} and note {@code n}, the contribution is
	 * {@code rows[n, f - destOffsets[n]]} when {@code 0 <= f - destOffsets[n] < rowLength}, and
	 * {@code 0} otherwise. A row whose placement runs past {@code windowWidth} is truncated.
	 * The note and frame of each intermediate element come from
	 * {@link #indices(TraversalPolicy, int)} over the {@code [noteCount, windowWidth]} grid, so the
	 * split is exact for any {@code windowWidth}.</p>
	 *
	 * @param flatRows    per-note rows, flat shape {@code [noteCount * rowLength]}
	 * @param destOffsets per-note destination offsets in frames, shape {@code [noteCount]}
	 * @param noteCount   number of notes (rows)
	 * @param rowLength   samples per note row
	 * @param windowWidth width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [windowWidth]}
	 */
	public CollectionProducer sumRowsAtOffsets(CollectionProducer flatRows,
											   PackedCollection destOffsets,
											   int noteCount, int rowLength, int windowWidth) {
		int total = noteCount * windowWidth;

		// Intermediate elements laid out [noteCount, windowWidth]; the final reduction sums the note axis.
		TraversalPolicy grid = shape(noteCount, windowWidth);
		CollectionProducer noteIdx = indices(grid, 0).reshape(shape(total));
		CollectionProducer f = indices(grid, 1).reshape(shape(total));

		// Per-row destination offset, gathered by note index.
		CollectionProducer destOff = c(shape(total), cp(destOffsets), noteIdx);
		// Position within the note's row that maps to output frame f.
		CollectionProducer localIdx = f.subtract(destOff);

		// Validity mask: 1 where 0 <= localIdx < rowLength, else 0.
		CollectionProducer geLow = localIdx.greaterThan(c(0.0), c(1.0), c(0.0), true);
		CollectionProducer ltHigh = localIdx.lessThan(c((double) rowLength), c(1.0), c(0.0));
		CollectionProducer mask = geLow.multiply(ltHigh);

		// Clamp the row position into range so the gather index is always valid;
		// the mask zeroes any out-of-range contribution.
		CollectionProducer clampedLocal = bound(localIdx, 0.0, (double) (rowLength - 1));
		CollectionProducer flatRowIdx =
				noteIdx.multiply(c((double) rowLength)).add(clampedLocal);

		CollectionProducer gathered = c(shape(total), flatRows, flatRowIdx);
		CollectionProducer contribution = gathered.multiply(mask);

		// Sum the note axis: [noteCount, windowWidth] → [windowWidth, noteCount]
		// → reduce → [windowWidth].
		CollectionProducer rows2D = contribution.reshape(shape(noteCount, windowWidth));
		return sumNoteAxis(permute(rows2D, 1, 0), windowWidth);
	}

	/**
	 * Sums the note axis of a permuted {@code [width, n]} producer without the aggregation
	 * gather-collapse probe. Batched pattern windows sum genuinely overlapping per-note rows —
	 * more than one note can contribute to any output frame — so the {@code uniqueNonZeroOffset}
	 * analysis triggered by {@link AggregatedProducerComputation#withReplaceLoop(boolean) replaceLoop}
	 * can never identify a unique contributor here. On these deep fused chains that
	 * always-failing analysis dominated first-compile wall time (14-29&nbsp;s per kernel shape),
	 * so it is disabled before compilation.
	 *
	 * @param permuted the {@code [width, n]} producer whose second axis is summed
	 * @param width    the output width in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [width]}
	 */
	private CollectionProducer sumNoteAxis(CollectionProducer permuted, int width) {
		CollectionProducer summed = permuted.traverse(1).sum();
		if (summed instanceof AggregatedProducerComputation aggregation) {
			summed = aggregation.withReplaceLoop(false);
		}
		return summed.reshape(shape(width));
	}
}
