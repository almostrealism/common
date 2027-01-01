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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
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
 *   <li><b>Filter envelope</b> ({@link #filter}) — per-row FIR low-pass with a per-sample
 *       cutoff; the volume envelope that follows it is an element-wise multiply</li>
 *   <li><b>Accumulate</b> ({@link #reduceAligned}, {@link #sumRowsAtOffsets}) — sum over the note
 *       axis, either aligned or placed at per-note destination offsets</li>
 * </ol>
 *
 * <p>The envelope curves the chain applies are stages of the same chain, so this factory is a
 * {@link BatchedEnvelopeCurveFactory} for its shape: the batch shape ({@code n},
 * {@code targetLength}, {@code sampleRate}) is held once, there, and the resample gather and
 * every envelope read the same note-local timeline. This factory adds only the source row
 * length and the FIR order. No {@code evaluate()} occurs in any method.</p>
 *
 * @see BatchedPatternRenderer
 * @see BatchedEnvelopeCurveFactory
 */
public class BatchedSignalChainFactory extends BatchedEnvelopeCurveFactory implements TemporalFeatures {

	/** Source samples per note (before resampling). */
	private final int sourceLength;

	/** FIR filter order used by the filter envelope stage. */
	private final int filterOrder;

	/**
	 * Constructs a stage factory for batches of {@code n} notes.
	 *
	 * @param n            notes per batch
	 * @param sourceLength source samples per note before resampling
	 * @param targetLength target samples per note after resampling
	 * @param sampleRate   audio sample rate in Hz
	 * @param filterOrder  FIR filter order for the per-row lowpass stage
	 * @throws IllegalArgumentException if the batch size, a length or the sample rate is not
	 *         positive, since the chain's kernels divide by the lengths
	 */
	public BatchedSignalChainFactory(int n, int sourceLength, int targetLength,
									 int sampleRate, int filterOrder) {
		super(n, targetLength, sampleRate);
		if (sourceLength <= 0) {
			throw new IllegalArgumentException("Source length must be positive, was " + sourceLength);
		}

		this.sourceLength = sourceLength;
		this.filterOrder = filterOrder;
	}

	/** Returns the source samples per note before resampling, the width of each source row. */
	public int getSourceLength() { return sourceLength; }

	/**
	 * Batched linear resample for one source layer. Maps each flat output index to
	 * {@code (noteIdx, sampleIdx)} and gathers from the note's source row with linear
	 * interpolation, using the per-note {@code ratios}. A single note of a batch is resampled by a
	 * factory for one note ({@code n == 1}).
	 *
	 * <p>The result for a row equals that of {@link org.almostrealism.time.computations.Interpolate},
	 * which resamples a note rendered on its own. That computation cannot stand in for this one:
	 * it reads one rate for all positions, and one series per position when it is given several,
	 * where every one of these rows needs its own of both. Addressing the rows as one long series
	 * instead would add the row's offset to the fractional position, which in single precision
	 * leaves too few bits for the fraction.</p>
	 *
	 * <p>Each source row must be long enough to hold the frame after the last position read; the
	 * reads are not bounded here, and one past the row's end returns the next row's audio.</p>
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
	public CollectionProducer resample(PackedCollection source, Producer<PackedCollection> ratios,
									   PackedCollection samplingOffsets, PackedCollection sourceOffsets) {
		int totalSamples = getN() * getTargetLength();

		CollectionProducer noteIdx = noteIndex();
		CollectionProducer sampleIdx = effectiveSampleIdx(frameIndex(), noteIdx, samplingOffsets, totalSamples);
		// Per-row ratio: ratios[noteIdx]
		CollectionProducer perNoteRatio = c(shape(totalSamples), ratios, noteIdx);
		CollectionProducer srcPos = sampleIdx.multiply(perNoteRatio);
		CollectionProducer fPos = floor(srcPos);
		CollectionProducer frac = srcPos.subtract(fPos);
		// Position within the note's source row, which may begin past raw frame 0
		CollectionProducer rowPos = sourceOffsets == null ? fPos
				: fPos.subtract(c(shape(totalSamples), cp(sourceOffsets), noteIdx));
		TraversalPolicy sourceShape = shape(getN(), sourceLength);
		CollectionProducer batchedS0 = c(shape(totalSamples), cp(source), sourceShape, noteIdx, rowPos);
		CollectionProducer batchedS1 =
				c(shape(totalSamples), cp(source), sourceShape, noteIdx, rowPos.add(c(1.0)));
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

		int totalSamples = getN() * getTargetLength();
		CollectionProducer merged = null;
		for (int i = 0; i < sources.length; i++) {
			CollectionProducer layer = resample(sources[i], cp(ratios[i]), samplingOffsets,
					sourceOffsets == null ? null : sourceOffsets[i]);
			if (layerEnvelopes != null) {
				layer = layer.multiply(layerEnvelopes[i].reshape(shape(totalSamples)));
			}
			merged = (merged == null) ? layer : merged.add(layer);
		}

		return merged.reshape(shape(getN(), getTargetLength()));
	}

	/**
	 * Layer merge followed by the filter and volume envelopes: {@link #merged}, then
	 * {@link #filter}, then the element-wise volume gain.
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
		return filter(merged(sources, ratios, layerEnvelopes, samplingOffsets, sourceOffsets), filterCutoffs)
				.multiply(volumeEnvelopes.reshape(shape(getN(), getTargetLength())));
	}

	/**
	 * Per-row FIR filter envelope applied to an already-merged {@code [n, targetLength]} audio
	 * signal. The per-sample low-pass filters each note's row as an independent channel, so its
	 * window never reads an adjacent note's audio. The cutoffs are flattened to one entry per
	 * sample of the series, which is the per-sample coefficient bank {@code lowPass} builds for a
	 * cutoff curve.
	 *
	 * @param audio2D         merged per-note audio, shape {@code [n, targetLength]}
	 * @param filterCutoffs2D per-note per-sample cutoff envelopes in Hz, shape {@code [n, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer filter(CollectionProducer audio2D, CollectionProducer filterCutoffs2D) {
		TraversalPolicy rows = shape(getN(), getTargetLength());
		return c(lowPass(audio2D.reshape(rows), filterCutoffs2D.reshape(shape(rows.getTotalSize())),
				getSampleRate(), filterOrder)).reshape(rows);
	}

	/**
	 * Aligned accumulate-reduce: sum across the note axis, {@code [rows, width] → [width]},
	 * by permuting to {@code [width, rows]} and reducing the note axis. This is the one note-axis
	 * reduction of the chain: it sums rows that are already aligned, and
	 * {@link #sumRowsAtOffsets} applies it to the rows it has placed at their offsets.
	 *
	 * @param voiced2D per-note audio, shape {@code [rows, width]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [width]}
	 */
	public CollectionProducer reduceAligned(CollectionProducer voiced2D) {
		int width = shape(voiced2D).length(1);
		return permute(voiced2D, 1, 0).sum(1).reshape(shape(width));
	}

	/**
	 * Offset-aware sum of dense rows: places each row of {@code rows2D} into a
	 * {@code [windowWidth]} output at the row's destination offset, summing overlaps. This is the
	 * batched form of the per-note ranged accumulate {@code PatternFeatures.sumToDestination}
	 * performs. The note count and row length are the two axes of {@code rows2D}.
	 *
	 * <p>It produces a new window from rows that are themselves computed, placed at offsets known
	 * only when it is evaluated. The accumulating
	 * {@link org.almostrealism.algebra.MatrixFeatures#scatterAdd} operation does neither: it adds
	 * into an existing destination, at targets listed by the ordering of a sparse matrix.</p>
	 *
	 * <p>For output frame {@code f} and note {@code n}, the contribution is
	 * {@code rows[n, f - destOffsets[n]]} when {@code 0 <= f - destOffsets[n] < rowLength}, and
	 * {@code 0} otherwise. A row whose placement runs past {@code windowWidth} is truncated.
	 * The note and frame of each intermediate element come from
	 * {@link #gridIndex(TraversalPolicy, int)} over the {@code [noteCount, windowWidth]} grid, so the
	 * split is exact for any {@code windowWidth}.</p>
	 *
	 * @param rows2D      per-note rows, shape {@code [noteCount, rowLength]}
	 * @param destOffsets per-note destination offsets in frames, shape {@code [noteCount]}
	 * @param windowWidth width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [windowWidth]}
	 */
	public CollectionProducer sumRowsAtOffsets(CollectionProducer rows2D,
											   PackedCollection destOffsets, int windowWidth) {
		TraversalPolicy rowShape = shape(rows2D);
		int noteCount = rowShape.length(0);
		int rowLength = rowShape.length(1);
		int total = noteCount * windowWidth;

		// Intermediate elements laid out [noteCount, windowWidth]; the final reduction sums the note axis.
		TraversalPolicy grid = shape(noteCount, windowWidth);
		CollectionProducer noteIdx = gridIndex(grid, 0).reshape(shape(total));
		CollectionProducer f = gridIndex(grid, 1).reshape(shape(total));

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

		CollectionProducer gathered =
				c(shape(total), rows2D, shape(noteCount, rowLength), noteIdx, clampedLocal);
		CollectionProducer contribution = gathered.multiply(mask);

		// The placed rows are aligned in the window, so the note axis is summed as any aligned rows are.
		return reduceAligned(contribution.reshape(shape(noteCount, windowWidth)));
	}
}
