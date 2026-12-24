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

package org.almostrealism.music.pattern;

import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.notes.NoteAudio;
import org.almostrealism.audio.notes.NoteAudioProvider;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.music.filter.ParameterizedFilterEnvelope;
import org.almostrealism.music.filter.ParameterizedLayerEnvelope;
import org.almostrealism.music.filter.ParameterizedVolumeEnvelope;
import org.almostrealism.music.notes.PatternNote;
import org.almostrealism.music.notes.PatternNoteAudio;
import org.almostrealism.music.notes.PatternNoteAudioChoice;
import org.almostrealism.music.notes.PatternNoteLayer;
import org.almostrealism.music.notes.SimplePatternNote;

import java.util.List;
import java.util.function.DoubleFunction;

/**
 * The flat per-note input record for the batched melodic-SSS renderer
 * ({@code BatchedPatternRenderer.buildBatchedSssChainPlacedFromScalars}),
 * extracted from a production {@link PatternNote} without evaluating the note's
 * producer graph.
 *
 * <p>The production melodic note is a three-level structure: an outer
 * delegate-mode {@link PatternNote} carrying a {@link ParameterizedVolumeEnvelope}
 * filter, whose delegate is a delegate-mode {@link PatternNote} carrying a
 * {@link ParameterizedFilterEnvelope} filter, whose delegate is a layer-mode
 * {@link PatternNote} with three {@link PatternNoteLayer}s (each a sample choice
 * plus a {@link ParameterizedLayerEnvelope} filter), summed by the
 * {@code SOURCE, SOURCE, SOURCE} aggregation (aggregation choice 0). This class
 * peels that structure and reads the per-note ADSR scalars (replicating the
 * automation adjustment and clamps the envelope filters apply at render time),
 * the per-layer raw source buffers, and the pitch ratios.</p>
 *
 * <p>{@link #from} returns {@code null} for any note that is not the melodic-SSS
 * shape, so callers fall back to per-note rendering for unsupported notes.</p>
 */
public class BatchedNoteInputs {

	/** Number of source layers in the melodic-SSS shape. */
	public static final int LAYERS = 3;

	/** Number of per-note scalars: nine per layer, then five filter and five volume ADSR values. */
	public static final int SCALARS = LAYERS * 9 + 10;

	/** Per-layer raw source buffers (full resampled length, or fitted when requested). */
	private final PackedCollection[] sources;

	/**
	 * The per-note scalar set, indexed by the {@code *Index} accessors.
	 *
	 * <p>The index order is the SSS column order of the batched renderer's bound scalar
	 * store, so a note's block maps onto that store's first {@link #SCALARS} columns
	 * position for position — the dispatch copies it in one pass instead of walking
	 * separate ratio, layer-envelope, filter and volume structures. Entries a note does
	 * not carry (the per-layer and filter envelopes of a percussion note, the volume
	 * envelope of a dry one) stay zero and are not read: {@link #isMelodic} and
	 * {@link #isWet} say which are meaningful.</p>
	 */
	private final double[] scalars;

	/**
	 * Whether this record is the full melodic-SSS shape (per-layer envelopes, filter
	 * envelope, pitched resample); {@code false} for the percussion subset (no per-layer
	 * envelope, no filter envelope, unity pitch), matching the {@code melodic} flag used
	 * throughout the pattern system.
	 */
	private final boolean melodic;

	/** Whether this note carries a volume envelope on the wet voicing (always {@code true} for melodic). */
	private final boolean wet;

	/**
	 * Creates an input record from the extracted per-note tensors.
	 *
	 * @param sources per-layer raw source buffers
	 * @param scalars the per-note scalar set, in the order the {@code *Index} accessors define
	 * @param melodic whether this is the full melodic-SSS shape (percussion otherwise)
	 * @param wet     whether this note carries a volume envelope (the wet voicing)
	 */
	private BatchedNoteInputs(PackedCollection[] sources, double[] scalars,
							  boolean melodic, boolean wet) {
		this.sources = sources;
		this.scalars = scalars;
		this.melodic = melodic;
		this.wet = wet;
	}

	/** Per-layer raw source buffers (full resampled length, or fitted when requested). */
	public PackedCollection[] getSources() { return sources; }

	/**
	 * Returns the scalar index of layer {@code l}'s pitch ratio (target frequency /
	 * sample-root frequency).
	 *
	 * @param l the layer index
	 * @return the index into the per-note scalar set
	 */
	public static int ratioIndex(int l) { return l * 9; }

	/**
	 * Returns the scalar index of envelope value {@code p} of layer {@code l}, where the
	 * eight values per layer are (mainDuration, f0, f1, f2, v0, v1, v2, v3).
	 *
	 * @param l the layer index
	 * @param p the envelope scalar index, {@code [0, 8)}
	 * @return the index into the per-note scalar set
	 */
	public static int layerEnvIndex(int l, int p) { return l * 9 + 1 + p; }

	/**
	 * Returns the scalar index of filter-envelope value {@code p}, where the five values
	 * are (attack, decay, sustain, release, duration). Meaningful only when melodic.
	 *
	 * @param p the ADSR scalar index, {@code [0, 5)}
	 * @return the index into the per-note scalar set
	 */
	public static int filterAdsrIndex(int p) { return LAYERS * 9 + p; }

	/**
	 * Returns the scalar index of volume-envelope value {@code p}, where the five values
	 * are (attack, decay, sustain, release, duration). Meaningful only when {@link #isWet}.
	 *
	 * @param p the ADSR scalar index, {@code [0, 5)}
	 * @return the index into the per-note scalar set
	 */
	public static int volumeAdsrIndex(int p) { return LAYERS * 9 + 5 + p; }

	/**
	 * Returns one value of the per-note scalar set.
	 *
	 * @param index the scalar index, from one of the {@code *Index} accessors
	 * @return the scalar value
	 */
	public double getScalar(int index) { return scalars[index]; }

	/**
	 * Returns the first raw frame of layer {@code l}'s source that a batched resample reads when
	 * it renders this note from within-note frame {@code samplingOffset}: the resample reads raw
	 * position {@code (samplingOffset + i) * ratio} for the window's frames {@code i >= 0}, so no
	 * frame before {@code floor(samplingOffset * ratio)} is read. One frame of slack is kept
	 * below that, so that the reads of a single-precision kernel, which may round the product
	 * down, never fall before the returned frame.
	 *
	 * @param l              the layer index
	 * @param samplingOffset the within-note frame the window begins at
	 * @return the first raw frame read, never negative
	 */
	public int sourceStart(int l, int samplingOffset) {
		return Math.max(0, (int) Math.floor(samplingOffset * getScalar(ratioIndex(l))) - 1);
	}

	/**
	 * Returns the raw frame just past the last one a batched resample reads from layer
	 * {@code l}'s source when it renders {@code targetLength} frames of this note from within-note
	 * frame {@code samplingOffset}: the highest read is
	 * {@code ceil((samplingOffset + targetLength) * ratio)} plus the linear-interpolation
	 * neighbor.
	 *
	 * @param l              the layer index
	 * @param samplingOffset the within-note frame the window begins at
	 * @param targetLength   the frames the window renders
	 * @return the exclusive end of the raw frames read
	 */
	public int sourceEnd(int l, int samplingOffset, int targetLength) {
		return (int) Math.ceil((samplingOffset + targetLength) * getScalar(ratioIndex(l))) + 2;
	}

	/**
	 * Returns the most raw-source frames a batched resample reads from any one layer when it
	 * renders {@code targetLength} frames of this note from within-note frame
	 * {@code samplingOffset}: the largest {@link #sourceEnd(int, int, int)} minus
	 * {@link #sourceStart(int, int)} over the layers. The length follows from the window width
	 * and each layer's ratio, not from how far into the note the window lies.
	 *
	 * @param samplingOffset the within-note frame the window begins at
	 * @param targetLength   the frames the window renders
	 * @return the most raw frames any layer reads, before any rounding
	 */
	public int sourceReadLength(int samplingOffset, int targetLength) {
		int length = 0;
		for (int l = 0; l < LAYERS; l++) {
			length = Math.max(length, sourceEnd(l, samplingOffset, targetLength) - sourceStart(l, samplingOffset));
		}
		return length;
	}

	/**
	 * Writes up to {@code length} raw frames of layer {@code l}'s source, beginning at raw frame
	 * {@code sourceStart}, into {@code destination} at {@code destinationOffset}: the window of the
	 * source a batched resample reads (see {@link #sourceStart(int, int)}). Frames past the end
	 * of the source are not written, so the destination keeps whatever it held there (a cleared
	 * row reads as silence).
	 *
	 * @param l                 the layer index
	 * @param sourceStart       the first raw frame to write
	 * @param destination       the bound source buffer of the batched dispatch
	 * @param destinationOffset the position in {@code destination} the window begins at
	 * @param length            the most frames to write
	 */
	public void writeSourceWindow(int l, int sourceStart, PackedCollection destination,
								  int destinationOffset, int length) {
		PackedCollection src = sources[l];
		int available = Math.min(src.getMemLength() - sourceStart, length);
		if (available <= 0) return;

		// Bulk collection-to-collection copy assembling a batch input row, not host computation.
		destination.setFrom(destinationOffset, src, sourceStart, available);
	}

	/**
	 * Returns whether this is the full melodic-SSS shape; {@code false} for the
	 * percussion subset (no per-layer envelope, no filter envelope, unity pitch).
	 */
	public boolean isMelodic() { return melodic; }

	/** Returns whether this note carries a volume envelope (the wet voicing). */
	public boolean isWet() { return wet; }

	/**
	 * Returns whether the given note is the production melodic three-layer SSS
	 * shape: outer delegate-mode wrapping a delegate-mode wrapping a layer-mode
	 * note with three layers and aggregation choice 0.
	 *
	 * @param outer the note to classify
	 * @return {@code true} if the note matches the melodic-SSS shape
	 */
	public static boolean isMelodicSssShape(PatternNote outer) {
		if (!(outer.getDelegate() instanceof PatternNote mid)) return false;
		if (!(mid.getDelegate() instanceof PatternNote inner)) return false;
		List<PatternNoteAudio> layers = inner.getLayers();
		return layers != null && layers.size() == LAYERS
				&& inner.getAggregationChoice() == 0.0
				&& layers.stream().allMatch(l -> l instanceof PatternNoteLayer);
	}

	/**
	 * Extracts the flat input record from a production melodic note, or returns
	 * {@code null} if the note is not the melodic-SSS shape (or a layer source
	 * cannot be resolved to a {@link NoteAudioProvider}).
	 *
	 * @param outer           the outer (volume-envelope) note
	 * @param target          the target key position for pitch shifting, or {@code null} for unity ratio
	 * @param channel         the audio channel index
	 * @param durationSec     the note duration in seconds
	 * @param automationLevel the automation level driving the envelope adjustment
	 * @param audioSelection  the function resolving a layer choice to concrete audio
	 * @return the extracted record, or {@code null} if unsupported
	 */
	public static BatchedNoteInputs from(PatternNote outer, KeyPosition<?> target, int channel,
										 double durationSec, double automationLevel,
										 DoubleFunction<PatternNoteAudio> audioSelection) {
		return from(outer, target, channel, durationSec, automationLevel, audioSelection, 0);
	}

	/**
	 * Extracts the flat input record from a production melodic note, fitting each
	 * layer's source to a fixed length, or returns {@code null} if the note is not
	 * the melodic-SSS shape. A {@code sourceLength} of {@code 0} (or less) keeps the
	 * full resampled source — the form the production dispatch uses, since the
	 * window it must render is not known at gather time.
	 *
	 * @param outer           the outer (volume-envelope) note
	 * @param target          the target key position for pitch shifting, or {@code null} for unity ratio
	 * @param channel         the audio channel index
	 * @param durationSec     the note duration in seconds
	 * @param automationLevel the automation level driving the envelope adjustment
	 * @param audioSelection  the function resolving a layer choice to concrete audio
	 * @param sourceLength    the per-layer source buffer length, or {@code 0} to keep the full source
	 * @return the extracted record, or {@code null} if unsupported
	 */
	public static BatchedNoteInputs from(PatternNote outer, KeyPosition<?> target, int channel,
										 double durationSec, double automationLevel,
										 DoubleFunction<PatternNoteAudio> audioSelection, int sourceLength) {
		if (!(outer.getFilter() instanceof ParameterizedVolumeEnvelope.Filter volF)) return null;
		if (!(outer.getDelegate() instanceof PatternNote mid)) return null;
		if (!(mid.getFilter() instanceof ParameterizedFilterEnvelope.Filter filtF)) return null;
		if (!(mid.getDelegate() instanceof PatternNote inner)) return null;

		List<PatternNoteAudio> layers = inner.getLayers();
		if (layers == null || layers.size() != LAYERS || inner.getAggregationChoice() != 0.0) {
			return null;
		}

		double[] scalars = new double[SCALARS];

		// Volume envelope scalars: getVolumeEnv adjusts and clamps sustain/release.
		double adjV = ParameterizedVolumeEnvelope.adjustmentBase
				+ ParameterizedVolumeEnvelope.adjustmentAutomation * automationLevel;
		scalars[volumeAdsrIndex(0)] = volF.getAttack(durationSec);
		scalars[volumeAdsrIndex(1)] = volF.getDecay();
		scalars[volumeAdsrIndex(2)] = clamp(volF.getSustain() * adjV, 0.25, 1.0);
		scalars[volumeAdsrIndex(3)] = Math.min(volF.getRelease(durationSec) * adjV, 0.7 * durationSec);
		scalars[volumeAdsrIndex(4)] = durationSec;

		// Filter envelope scalars: cutoff = ADSR shape; sustain/release scaled by adjustment, no clamp.
		double adjF = ParameterizedFilterEnvelope.adjustmentBase
				+ ParameterizedFilterEnvelope.adjustmentAutomation * automationLevel;
		scalars[filterAdsrIndex(0)] = filtF.getAttack();
		scalars[filterAdsrIndex(1)] = filtF.getDecay();
		scalars[filterAdsrIndex(2)] = filtF.getSustain() * adjF;
		scalars[filterAdsrIndex(3)] = filtF.getRelease() * adjF;
		scalars[filterAdsrIndex(4)] = durationSec;

		PackedCollection[] sources = new PackedCollection[LAYERS];
		for (int i = 0; i < LAYERS; i++) {
			if (!(layers.get(i) instanceof PatternNoteLayer layer)) return null;
			if (!(layer.getFilter() instanceof ParameterizedLayerEnvelope.Filter lf)) return null;
			if (!resolveSourceAndRatio(layer.getDelegate(), target, channel, sourceLength,
					audioSelection, sources, scalars, i)) {
				return null;
			}
			scalars[layerEnvIndex(i, 0)] = durationSec;
			scalars[layerEnvIndex(i, 1)] = lf.getAttack();
			scalars[layerEnvIndex(i, 2)] = lf.getSustain();
			scalars[layerEnvIndex(i, 3)] = lf.getRelease();
			scalars[layerEnvIndex(i, 4)] = lf.getVolume0();
			scalars[layerEnvIndex(i, 5)] = lf.getVolume1();
			scalars[layerEnvIndex(i, 6)] = lf.getVolume2();
			scalars[layerEnvIndex(i, 7)] = lf.getVolume3();
		}

		return new BatchedNoteInputs(sources, scalars, true, true);
	}

	/**
	 * Returns whether the given note is the production percussion three-layer SSS
	 * shape: a layer-mode note with three bare {@link PatternNoteAudioChoice} layers
	 * and aggregation choice 0, optionally wrapped in a single delegate-mode note
	 * carrying a {@link ParameterizedVolumeEnvelope.Filter} (the wet voicing). A
	 * percussion note is the strict subset of the melodic shape: no per-layer
	 * envelope and no filter envelope, so the (peeled) inner note must have a
	 * {@code null} filter.
	 *
	 * @param outer the note to classify
	 * @return {@code true} if the note matches the percussion-SSS shape
	 */
	public static boolean isPercussionSssShape(PatternNote outer) {
		PatternNote inner = outer;
		if (outer.getFilter() instanceof ParameterizedVolumeEnvelope.Filter) {
			if (!(outer.getDelegate() instanceof PatternNote mid)) return false;
			inner = mid;
		}
		if (inner.getFilter() != null) return false;
		List<PatternNoteAudio> layers = inner.getLayers();
		return layers != null && layers.size() == LAYERS
				&& inner.getAggregationChoice() == 0.0
				&& layers.stream().allMatch(l -> l instanceof PatternNoteAudioChoice);
	}

	/**
	 * Extracts the flat input record from a production percussion note, or returns
	 * {@code null} if the note is not the percussion-SSS shape (or a layer source
	 * cannot be resolved to a {@link NoteAudioProvider}). A percussion note is a
	 * strict subset of the melodic note: the same three-source SSS sum, but at unity
	 * pitch (sample-rate-only resample), with no per-layer envelope and no filter
	 * envelope, and a volume envelope only on the wet voicing — so {@code layerParams}
	 * and {@code filterAdsr} are {@code null}, and {@code volumeAdsr} is non-{@code null}
	 * only when the outer note carries a {@link ParameterizedVolumeEnvelope.Filter}.
	 *
	 * @param outer           the outer note (volume-enveloped for wet, or bare layer-mode for dry)
	 * @param channel         the audio channel index
	 * @param durationSec     the note duration in seconds
	 * @param automationLevel the automation level driving the volume-envelope adjustment
	 * @param audioSelection  the function resolving a layer choice to concrete audio
	 * @return the extracted record, or {@code null} if unsupported
	 */
	public static BatchedNoteInputs fromPercussion(PatternNote outer, int channel,
												   double durationSec, double automationLevel,
												   DoubleFunction<PatternNoteAudio> audioSelection) {
		boolean wet = outer.getFilter() instanceof ParameterizedVolumeEnvelope.Filter;
		PatternNote inner = wet ? (PatternNote) outer.getDelegate() : outer;

		List<PatternNoteAudio> layers = inner.getLayers();
		if (layers == null || layers.size() != LAYERS || inner.getAggregationChoice() != 0.0) {
			return null;
		}

		// Volume envelope is present only on the wet voicing; the dry (MAIN) voicing
		// has none. When wet, the scalars are adjusted and clamped exactly as the
		// melodic from() path (getVolumeEnv applies the same automation and clamps).
		double[] scalars = new double[SCALARS];
		if (wet) {
			ParameterizedVolumeEnvelope.Filter volF = (ParameterizedVolumeEnvelope.Filter) outer.getFilter();
			double adjV = ParameterizedVolumeEnvelope.adjustmentBase
					+ ParameterizedVolumeEnvelope.adjustmentAutomation * automationLevel;
			scalars[volumeAdsrIndex(0)] = volF.getAttack(durationSec);
			scalars[volumeAdsrIndex(1)] = volF.getDecay();
			scalars[volumeAdsrIndex(2)] = clamp(volF.getSustain() * adjV, 0.25, 1.0);
			scalars[volumeAdsrIndex(3)] = Math.min(volF.getRelease(durationSec) * adjV, 0.7 * durationSec);
			scalars[volumeAdsrIndex(4)] = durationSec;
		}

		PackedCollection[] sources = new PackedCollection[LAYERS];
		for (int i = 0; i < LAYERS; i++) {
			// Percussion layers are bare PatternNoteAudioChoice (no PatternNoteLayer
			// wrapper, no per-layer envelope). Resolve at unity pitch (target == null
			// => ratio 1.0, sample-rate-only fold), keeping the full raw source.
			if (!resolveSourceAndRatio(layers.get(i), null, channel, 0,
					audioSelection, sources, scalars, i)) {
				return null;
			}
		}

		return new BatchedNoteInputs(sources, scalars, false, wet);
	}

	/**
	 * Resolves one layer's raw source buffer and pitch ratio into {@code sources[i]}
	 * and {@code ratios[i]}, shared by the melodic and percussion extraction paths.
	 *
	 * <p>Fetches the RAW (un-resampled) channel — a cached lookup shared by every note
	 * using this sample — and lets the batched kernel do the resample from the per-note
	 * ratio. This avoids the per-note interpolation that {@code getChannelData(rate)}
	 * runs, which dominates cost when pre-resampling here. The effective ratio folds in
	 * any sample-rate conversion, matching the production
	 * {@code getChannelData(channel, rate, sampleRate)} path. (The kernel's linear
	 * resample matches production for ratio &gt;= 1 and diverges slightly for pitch-down;
	 * see ResampleEquivalenceTest.) With {@code target == null} the pitch ratio is unity,
	 * so only the sample-rate fold remains — the percussion case.</p>
	 *
	 * @param start          the layer's audio entry point (a {@link PatternNoteAudioChoice}
	 *                       directly, or a {@link PatternNoteLayer}'s delegate)
	 * @param target         the target key position for pitch shifting, or {@code null} for unity ratio
	 * @param channel        the audio channel index
	 * @param sourceLength   the per-layer source buffer length, or {@code 0} to keep the full source
	 * @param audioSelection the function resolving a layer choice to concrete audio
	 * @param sources        the per-layer source buffers to populate
	 * @param scalars        the per-note scalar set, whose layer ratio entry is populated
	 * @param i              the layer index being resolved
	 * @return {@code true} if the layer resolved to a {@link NoteAudioProvider}, {@code false} otherwise
	 */
	private static boolean resolveSourceAndRatio(PatternNoteAudio start, KeyPosition<?> target,
												 int channel, int sourceLength,
												 DoubleFunction<PatternNoteAudio> audioSelection,
												 PackedCollection[] sources, double[] scalars, int i) {
		PatternNoteAudio resolved = start;
		if (resolved instanceof PatternNoteAudioChoice choice) {
			resolved = choice.getDelegate(audioSelection);
		}
		if (!(resolved instanceof SimplePatternNote simple)) return false;
		NoteAudio na = simple.getNoteAudio();
		if (!(na instanceof NoteAudioProvider provider)) return false;

		WaveDataProvider wave = provider.getProvider();
		double effectiveRatio = provider.getPitchRatio(target);
		if (wave.getSampleRate() != OutputLine.sampleRate) {
			effectiveRatio = effectiveRatio * wave.getSampleRate() / (double) OutputLine.sampleRate;
		}
		PackedCollection raw = wave.getChannelData(channel, 1.0);
		sources[i] = sourceLength > 0 ? fit(raw, sourceLength) : raw;
		scalars[ratioIndex(i)] = effectiveRatio;
		return true;
	}

	/**
	 * Clamps {@code v} to the closed interval {@code [lo, hi]}.
	 *
	 * @param v  the value to clamp
	 * @param lo the lower bound
	 * @param hi the upper bound
	 * @return the clamped value
	 */
	private static double clamp(double v, double lo, double hi) {
		return v < lo ? lo : Math.min(v, hi);
	}

	/** Copies the first {@code length} samples of {@code raw} into a fresh buffer (zero-padded). */
	private static PackedCollection fit(PackedCollection raw, int length) {
		PackedCollection out = new PackedCollection(length);
		int copy = Math.min(raw.getMemLength(), length);
		out.setFrom(0, raw, 0, copy);
		return out;
	}
}
