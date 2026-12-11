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

import io.almostrealism.compute.Process;
import io.almostrealism.concurrent.Delivery;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.audio.filter.MultiOrderFilterEnvelopeProcessor;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.AggregatedProducerComputation;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.time.TemporalFeatures;

import java.util.ArrayList;
import java.util.List;

/**
 * Batched pattern renderer implementing the four-kernel chain used by
 * the batched pattern rendering path:
 * <ol>
 *   <li><b>Resample</b> — per-row linear interpolation gather from
 *       {@code [N, sourceLength]} source using {@code [N]} pitch ratios →
 *       {@code [N, targetLength]}</li>
 *   <li><b>Filter envelope</b> — padded-row FIR low-pass with per-sample
 *       per-row cutoff → {@code [N, targetLength]}</li>
 *   <li><b>Volume envelope</b> — element-wise multiply by per-row gain
 *       curves → {@code [N, targetLength]}</li>
 *   <li><b>Accumulate-reduce</b> — sum across the note axis →
 *       {@code [targetLength]}</li>
 * </ol>
 *
 * <p>All four kernels are expressed as a single composed
 * {@link CollectionProducer} that the framework compiles to one native kernel.
 * No {@code evaluate()} calls occur inside any of the builder methods. A compiled
 * dispatch runs when its caller, at the pipeline boundary, requests it into the
 * window this renderer owns ({@link #requestSssWindow(int)},
 * {@link #requestPercWindow(int, boolean)}).</p>
 *
 * <p>The construction parameters ({@code n}, {@code sourceLength},
 * {@code targetLength}, {@code sampleRate}, {@code filterOrder}) are fixed at
 * construction time; the data inputs ({@code batchedSource}, {@code ratios},
 * etc.) are passed at chain-build time as {@link PackedCollection}s captured
 * via {@code cp()} so the compiled kernel can be reused across ticks with
 * different data via {@code setMem}.</p>
 *
 * <p>Resample algorithm is identical to
 * {@code PatternRenderingFloorBenchmark.buildResampleProducer} and
 * {@code buildBatchedResampleVolume}, lifted verbatim into production code.</p>
 *
 * @see org.almostrealism.audio.filter.AudioProcessingUtils
 */
public class BatchedPatternRenderer implements CollectionFeatures, TemporalFeatures, Destroyable {

	/** Number of notes processed per batch. */
	private final int n;

	/** Source samples per note (before resampling). */
	private final int sourceLength;

	/** Target samples per note (after resampling). */
	private final int targetLength;

	/** Audio sample rate in Hz. */
	private final int sampleRate;

	/** FIR filter order used by the filter envelope kernel. */
	private final int filterOrder;

	/** Half the filter order; used for per-row padding in the filter kernel. */
	private final int padHalf;

	/**
	 * Constructs a renderer for batches of {@code n} notes.
	 *
	 * @param n            notes per batch
	 * @param sourceLength source samples per note before resampling
	 * @param targetLength target samples per note after resampling
	 * @param sampleRate   audio sample rate in Hz
	 * @param filterOrder  FIR filter order for the per-row lowpass kernel
	 */
	public BatchedPatternRenderer(int n, int sourceLength, int targetLength,
								  int sampleRate, int filterOrder) {
		this.n = n;
		this.sourceLength = sourceLength;
		this.targetLength = targetLength;
		this.sampleRate = sampleRate;
		this.filterOrder = filterOrder;
		this.padHalf = filterOrder / 2;
	}

	/**
	 * Releases the bound input buffers of both dispatches and destroys the compiled dispatches
	 * that read them. The per-layer pitch-ratio, envelope and offset buffers are views of the
	 * two scalar stores, so releasing the stores and the per-layer source buffers releases
	 * every buffer this renderer allocated; destroying the dispatches, which this renderer
	 * compiled and alone refers to, releases the working memory each one holds between
	 * evaluations (its reused destination buffers and the constants it evaluated).
	 *
	 * <p>The buffers are released here rather than left to the garbage collector because the
	 * compiled-kernel caches keep the dispatches, and through them these buffers, reachable
	 * after the renderer is dropped. Synchronizing on this renderer, as every dispatch does,
	 * means a dispatch in progress finishes before its buffers are released, and a dispatch
	 * already requested into the window but not yet run is waited for first. Work a requester
	 * chained on the window is the requester's to finish: it must have read the window before
	 * this is called, just as before its next request. A dispatch that reaches a destroyed
	 * renderer, having looked it up before it was released, builds its buffers and compiled
	 * dispatches again, as on first use.</p>
	 *
	 * <p>The releases are independent, so they are run through {@link Destroyable#releaseAll} to
	 * attempt every one even when a native release fails: one buffer failing to release does not
	 * strand the rest. The dispatch references are cleared whether or not a release failed.</p>
	 */
	@Override
	public synchronized void destroy() {
		List<Runnable> releases = new ArrayList<>();
		releases.add(this::awaitWindowWritten);
		if (sssSources != null)
			for (PackedCollection source : sssSources) releases.add(() -> Destroyable.destroy(source));
		if (percSources != null)
			for (PackedCollection source : percSources) releases.add(() -> Destroyable.destroy(source));
		releases.add(() -> Destroyable.destroy(sssScalars));
		releases.add(() -> Destroyable.destroy(percScalars));
		releases.add(() -> Destroyable.destroy(window));
		releases.add(() -> Destroyable.destroy(sssDispatch));
		releases.add(() -> Destroyable.destroy(sssStages));
		releases.add(() -> Destroyable.destroy(sssPaddedAudio));
		releases.add(() -> Destroyable.destroy(sssPaddedCutoff));
		releases.add(() -> Destroyable.destroy(sssOutput));
		releases.add(() -> Destroyable.destroy(sssSourcesClear));
		releases.add(() -> Destroyable.destroy(percDispatchDry));
		releases.add(() -> Destroyable.destroy(percDispatchWet));
		releases.add(() -> Destroyable.destroy(percSourcesClear));

		try {
			Destroyable.releaseAll(releases);
		} finally {
			sssSources = null;
			sssScalars = null;
			percSources = null;
			percScalars = null;
			window = null;
			sssDispatch = null;
			sssStages = null;
			sssPaddedAudio = null;
			sssPaddedCutoff = null;
			sssOutput = null;
			sssSourcesClear = null;
			percDispatchDry = null;
			percDispatchWet = null;
			percSourcesClear = null;
		}
	}

	/**
	 * The {@code [targetLength]} buffer every dispatch of this renderer is requested into by
	 * {@link #requestWindow(Evaluable)}; built on first use, released by {@link #destroy()}.
	 */
	private PackedCollection window;

	/**
	 * The completion of the last dispatch {@link #requestWindow(Evaluable) requested} into
	 * {@link #window}, or {@code null} if it had finished when requested or has been waited for;
	 * {@link #destroy()} waits for it before releasing anything that dispatch reads or writes.
	 */
	private Semaphore windowWritten;

	/**
	 * Requests the {@link #sssDispatch(int) SSS dispatch} into the window this renderer owns,
	 * without waiting for it, and returns the window as it is delivered. Its contents are valid
	 * once the delivery's {@link Delivery#getCompletion() completion} has fired. Every dispatch of
	 * this renderer writes the same window, so whatever reads it must have completed before the
	 * next request is issued or this renderer is {@link #destroy() destroyed}.
	 *
	 * <p>The dispatch is resolved and requested under this renderer's monitor, as
	 * {@link #destroy()} is, so a concurrent destroy cannot release the dispatch in between.</p>
	 *
	 * @param layers the number of source layers (the SSS aggregation arity)
	 * @return the delivery of the {@code [targetLength]} window, already delivered
	 */
	public synchronized Delivery<PackedCollection> requestSssWindow(int layers) {
		return requestWindow(sssDispatch(layers));
	}

	/**
	 * Requests the {@link #percDispatch(int, boolean) percussion dispatch} of the given voicing into
	 * the window this renderer owns, without waiting for it, and returns the window as it is
	 * delivered. Its contents are valid once the delivery's {@link Delivery#getCompletion()
	 * completion} has fired. Every dispatch of this renderer writes the same window, so whatever
	 * reads it must have completed before the next request is issued or this renderer is
	 * {@link #destroy() destroyed}.
	 *
	 * <p>The dispatch is resolved and requested under this renderer's monitor, as
	 * {@link #destroy()} is, so a concurrent destroy cannot release the dispatch in between.</p>
	 *
	 * @param layers the number of source layers (the percussion aggregation arity)
	 * @param wet    whether to request the wet dispatch (with the volume envelope) or the dry dispatch
	 * @return the delivery of the {@code [targetLength]} window, already delivered
	 */
	public synchronized Delivery<PackedCollection> requestPercWindow(int layers, boolean wet) {
		return requestWindow(percDispatch(layers, wet));
	}

	/**
	 * Requests one of this renderer's compiled dispatches {@link Evaluable#into(Object) into} the
	 * window this renderer owns, so that the window is written to the same memory every tick rather
	 * than to a newly allocated result, and returns the delivery once the dispatch has been issued.
	 * Its contents are valid once the delivery's {@link Delivery#getCompletion() completion} has
	 * fired, and a reader chains on that completion rather than waiting for the dispatch.
	 *
	 * <p>One window serves the SSS and both percussion dispatches: they produce windows of the same
	 * width, and a renderer runs one dispatch at a time. The window must therefore be read (added
	 * into its destination) before the next request on this renderer is issued. The reading is
	 * the requester's: {@link #destroy()} waits for this dispatch, not for what reads its window.</p>
	 *
	 * @param dispatch the compiled dispatch, one of this renderer's own
	 * @return the delivery of the window, already delivered
	 */
	private synchronized Delivery<PackedCollection> requestWindow(Evaluable<PackedCollection> dispatch) {
		if (window == null) {
			window = new PackedCollection(targetLength);
		}

		Delivery<PackedCollection> delivery = Delivery.request(dispatch, window, null);
		windowWritten = delivery.getCompletion();
		return delivery;
	}

	/**
	 * Waits for the last dispatch requested into the window, if it may still be running, so that
	 * {@link #destroy()} never releases the window, or the bound buffers and dispatch working memory
	 * that dispatch reads, while it is in flight. A request returns once its dispatch has been
	 * issued, so a caller may destroy this renderer before the delivered window's completion has
	 * fired. This runs as the first of {@link #destroy()}'s releases, so a failure of that
	 * dispatch is rethrown by the destroy only after every buffer has still been released.
	 */
	private void awaitWindowWritten() {
		Semaphore written = windowWritten;
		windowWritten = null;
		if (written != null) written.waitForUninterruptibly();
	}

	/**
	 * Compile-once SSS dispatch, reused across ticks; built on first {@link #sssDispatch}. It runs
	 * {@link #sssStages} and yields {@link #sssOutput}.
	 */
	private Evaluable<PackedCollection> sssDispatch;

	/**
	 * Compile-once SSS stages: the materialize stage, which writes {@link #sssPaddedAudio} and
	 * {@link #sssPaddedCutoff}, followed by the filter-and-place stage, which reads them and writes
	 * {@link #sssOutput}.
	 */
	private Runnable sssStages;

	/** Renderer-owned merged, padded SSS audio read by the FIR stage, {@code [n * (targetLength + filterOrder)]}. */
	private PackedCollection sssPaddedAudio;

	/** Renderer-owned padded per-sample filter cutoff read by the FIR stage, same shape as {@link #sssPaddedAudio}. */
	private PackedCollection sssPaddedCutoff;

	/** Renderer-owned placed SSS window written by the filter-and-place stage, {@code [targetLength]}. */
	private PackedCollection sssOutput;

	/** Bound per-layer source buffers read by {@link #sssDispatch}, each {@code [n, sourceLength]}. */
	private PackedCollection[] sssSources;

	/** Bound per-layer pitch-ratio buffers, each {@code [n]}. */
	private PackedCollection[] sssRatios;

	/** Bound per-layer envelope-scalar buffers, {@code [layers][8]} each {@code [n]}. */
	private PackedCollection[][] sssLayerEnv;

	/** Bound filter-envelope scalar buffers, {@code [5]} each {@code [n]}. */
	private PackedCollection[] sssFilterAdsr;

	/** Bound volume-envelope scalar buffers, {@code [5]} each {@code [n]}. */
	private PackedCollection[] sssVolumeAdsr;

	/** Bound per-note destination offsets, {@code [n]}. */
	private PackedCollection sssDestOffsets;

	/** Bound per-note sampling offsets, {@code [n]}. */
	private PackedCollection sssSamplingOffsets;

	/** Bound per-layer per-note source-row start frames (see {@link #getSssSourceOffsets()}), each {@code [n]}. */
	private PackedCollection[] sssSourceOffsets;

	/**
	 * Backing store for every bound SSS scalar buffer, {@code [sssScalarColumns(layers), n]}.
	 * Each {@code getSss*} scalar accessor returns a row of this collection, so the whole
	 * per-tick scalar set is one contiguous region that a caller writes in a single pass
	 * rather than one upload per column.
	 */
	private PackedCollection sssScalars;

	/** Source-layer count the SSS buffers were built for; set when {@link #sssDispatch} is built. */
	private int sssLayers;

	/**
	 * Returns the number of scalar columns the SSS dispatch reads: one pitch ratio and eight
	 * envelope scalars per layer, then the five filter-envelope and five volume-envelope
	 * scalars, then the destination and sampling offsets, then one source-row start frame per
	 * layer.
	 *
	 * @return the column count of {@link #getSssScalars()}
	 */
	public int getSssScalarColumns() { return sssLayers * 10 + 12; }

	/**
	 * Returns how many leading {@link #getSssScalars()} columns come verbatim from a single
	 * note — every column except the destination and sampling offsets, which are properties
	 * of the window a note is placed into rather than of the note itself.
	 *
	 * <p>These columns are contiguous and ordered from column zero, so a caller holding one
	 * note's scalar set in this same order transfers it in one pass. A caller that relies on
	 * that should compare this count against the length of the set it holds: the two agree
	 * only while both describe the same layer count.</p>
	 *
	 * @return the count of leading note-supplied columns
	 */
	public int getSssNoteScalarColumns() { return sssLayers * 9 + 10; }

	/**
	 * Returns the {@link #getSssScalars()} column holding layer {@code l}'s pitch ratios.
	 *
	 * @param l the layer index
	 * @return the column index
	 */
	public int sssRatioColumn(int l) { return l * 9; }

	/**
	 * Returns the {@link #getSssScalars()} column holding envelope scalar {@code p} of layer {@code l}.
	 *
	 * @param l the layer index
	 * @param p the envelope scalar index, {@code [0, 8)}
	 * @return the column index
	 */
	public int sssLayerEnvColumn(int l, int p) { return l * 9 + 1 + p; }

	/**
	 * Returns the {@link #getSssScalars()} column holding filter-envelope scalar {@code p}.
	 *
	 * @param p the ADSR scalar index, {@code [0, 5)}
	 * @return the column index
	 */
	public int sssFilterAdsrColumn(int p) { return sssLayers * 9 + p; }

	/**
	 * Returns the {@link #getSssScalars()} column holding volume-envelope scalar {@code p}.
	 *
	 * @param p the ADSR scalar index, {@code [0, 5)}
	 * @return the column index
	 */
	public int sssVolumeAdsrColumn(int p) { return sssLayers * 9 + 5 + p; }

	/**
	 * Returns the {@link #getSssScalars()} column holding the per-note destination offsets.
	 *
	 * @return the column index
	 */
	public int sssDestOffsetColumn() { return sssLayers * 9 + 10; }

	/**
	 * Returns the {@link #getSssScalars()} column holding the per-note sampling offsets.
	 *
	 * @return the column index
	 */
	public int sssSamplingOffsetColumn() { return sssLayers * 9 + 11; }

	/**
	 * Returns the {@link #getSssScalars()} column holding layer {@code l}'s per-note source-row
	 * start frames (see {@link #getSssSourceOffsets()}).
	 *
	 * @param l the layer index
	 * @return the column index
	 */
	public int sssSourceOffsetColumn(int l) { return sssLayers * 9 + 12 + l; }

	/**
	 * Returns the backing store for every bound SSS scalar buffer, {@code [columns, n]},
	 * whose rows are addressed by the {@code sss*Column} accessors.
	 *
	 * @return the contiguous scalar store read by the SSS dispatch
	 */
	public PackedCollection getSssScalars() { return sssScalars; }

	/**
	 * Returns the compile-once SSS dispatch for this renderer's fixed shape, building and
	 * compiling it on first call and reusing it thereafter. The dispatch reads its inputs from
	 * this renderer's bound buffers (the {@code getSss*} accessors); a caller writes the per-tick
	 * data into those buffers with {@code setMem} and re-evaluates the returned
	 * {@link Evaluable}, so the native kernels are compiled once and reused every tick rather
	 * than rebuilt and recompiled per dispatch. Every evaluation writes and returns the same
	 * renderer-owned {@code [targetLength]} window, so a caller consumes the window before the
	 * next evaluation, as the synchronized dispatch callers do.
	 *
	 * <p>The dispatch is one compile-once {@link OperationList} of two stages:</p>
	 * <ol>
	 *   <li><b>Materialize</b> — the resampled, layer-enveloped sources are summed and padded by
	 *       {@code filterOrder / 2} zeros per note into {@link #getSssPaddedAudio()}, and the
	 *       filter-envelope cutoff curve is padded into {@link #getSssPaddedCutoff()}.</li>
	 *   <li><b>Filter and place</b> — the per-sample time-varying
	 *       {@link org.almostrealism.time.computations.MultiOrderFilter} reads those two buffers,
	 *       the volume envelope is applied, and the notes are scattered into the window.</li>
	 * </ol>
	 *
	 * <p>The per-sample FIR reads its series and its cutoff {@code filterOrder + 1} times per
	 * output sample. Fused into one kernel, every one of those reads re-evaluated the whole
	 * upstream chain (the fractional resample gathers and the layer and filter ADSR envelopes),
	 * so each output sample paid for that chain once per tap; reading materialized buffers, it
	 * pays for it once. The buffers are allocated once per renderer, reused every tick and
	 * released by {@link #destroy()}, so the extra memory is bounded at
	 * {@code 2 * n * (targetLength + filterOrder)} values.</p>
	 *
	 * <p>These kernel boundaries are a deliberate part of the design, so the list declares
	 * {@link OperationList#preserveStructure()}: {@code get()} compiles its stages as structured
	 * and never routes them through {@link Process#optimize}, even when the process-wide
	 * {@link OperationList#enableAutomaticOptimization} flag is enabled. Left to the optimizer, the fused graph
	 * (see {@link org.almostrealism.time.computations.MultiOrderFilter#optimize(io.almostrealism.compute.ProcessContext, Process)})
	 * isolates the large constant index tables the envelope and placement stages derive from
	 * {@code integers()} once for each consumer (on the order of a hundred constant buffers per
	 * renderer) and splits the deep envelope expressions into further kernels. Those isolated buffers
	 * belong to the optimizer, not to this renderer, so they are allocated afresh per evaluation
	 * rather than reused across ticks like the buffers here, and per-genome device memory peaked at
	 * several times that of the fused form (about 216 MB of constants on the first dispatch, measured
	 * on Metal, where a 64-note, 4096-frame dispatch also ran about five times as long as fused).</p>
	 *
	 * @param layers the number of source layers (the SSS aggregation arity)
	 * @return the compiled, reusable dispatch evaluable producing a {@code [targetLength]} window
	 */
	public Evaluable<PackedCollection> sssDispatch(int layers) {
		if (sssDispatch == null) {
			sssLayers = layers;
			sssScalars = new PackedCollection(getSssScalarColumns(), n);

			sssSources = new PackedCollection[layers];
			sssRatios = new PackedCollection[layers];
			sssSourceOffsets = new PackedCollection[layers];
			sssLayerEnv = new PackedCollection[layers][8];
			for (int l = 0; l < layers; l++) {
				sssSources[l] = new PackedCollection(n, sourceLength);
				sssRatios[l] = sssScalars.traverse(1).get(sssRatioColumn(l));
				sssSourceOffsets[l] = sssScalars.traverse(1).get(sssSourceOffsetColumn(l));
				for (int p = 0; p < 8; p++) {
					sssLayerEnv[l][p] = sssScalars.traverse(1).get(sssLayerEnvColumn(l, p));
				}
			}
			sssFilterAdsr = new PackedCollection[5];
			sssVolumeAdsr = new PackedCollection[5];
			for (int p = 0; p < 5; p++) {
				sssFilterAdsr[p] = sssScalars.traverse(1).get(sssFilterAdsrColumn(p));
				sssVolumeAdsr[p] = sssScalars.traverse(1).get(sssVolumeAdsrColumn(p));
			}
			sssDestOffsets = sssScalars.traverse(1).get(sssDestOffsetColumn());
			sssSamplingOffsets = sssScalars.traverse(1).get(sssSamplingOffsetColumn());

			int paddedTotal = n * (targetLength + 2 * padHalf);
			sssPaddedAudio = new PackedCollection(paddedTotal);
			sssPaddedCutoff = new PackedCollection(paddedTotal);
			PackedCollection output = new PackedCollection(targetLength);
			sssOutput = output;

			CollectionProducer merged2D = mergedSss(sssSources, sssRatios,
					layerEnvelopeCurves(sssLayerEnv, sssSamplingOffsets),
					sssSamplingOffsets, sssSourceOffsets);
			CollectionProducer voiced2D = filterVolumePadded(cp(sssPaddedAudio), cp(sssPaddedCutoff),
					volumeEnvelopeCurve(sssVolumeAdsr, sssSamplingOffsets));
			CollectionProducer placed = scatterAddFlat(voiced2D.reshape(shape(n * targetLength)),
					sssDestOffsets, n, targetLength, targetLength);

			OperationList stages = new OperationList("sssDispatch");
			stages.preserveStructure();
			stages.add(a(traverseEach(cp(sssPaddedAudio)), padFlat(merged2D)));
			stages.add(a(traverseEach(cp(sssPaddedCutoff)),
					padFlat(filterCutoffCurve(sssFilterAdsr, sssSamplingOffsets))));
			stages.add(a(traverseEach(cp(output)), placed));

			Runnable run = stages.get();
			sssStages = run;
			sssDispatch = args -> {
				run.run();
				return output;
			};
		}
		return sssDispatch;
	}

	/**
	 * Returns the renderer-owned buffer the SSS dispatch materializes its merged, padded audio
	 * into before filtering, {@code [n * (targetLength + filterOrder)]}: each note's row is the
	 * sum of its resampled, layer-enveloped sources with {@code filterOrder / 2} zeros on each
	 * side. {@code null} until {@link #sssDispatch} has been built.
	 *
	 * @return the materialized FIR input series
	 */
	public PackedCollection getSssPaddedAudio() { return sssPaddedAudio; }

	/**
	 * Returns the renderer-owned buffer the SSS dispatch materializes its padded per-sample
	 * filter cutoff (in Hz) into before filtering, laid out as {@link #getSssPaddedAudio()}.
	 * {@code null} until {@link #sssDispatch} has been built.
	 *
	 * @return the materialized FIR cutoff curve
	 */
	public PackedCollection getSssPaddedCutoff() { return sssPaddedCutoff; }

	/** Returns the bound per-layer source buffers for the SSS dispatch. */
	public PackedCollection[] getSssSources() { return sssSources; }

	/** Compile-once batched zero of all {@link #sssSources}, reused across ticks; built on first {@link #clearSssSources()}. */
	private Runnable sssSourcesClear;

	/**
	 * Zeroes all {@link #getSssSources() SSS source buffers} in one batched, compile-once pass so
	 * that padded and previously-used rows contribute nothing. This replaces per-buffer
	 * {@link PackedCollection#clear()} calls — each a synchronous host wait that forced its own Metal
	 * command-buffer commit — with a single assignment-based {@link OperationList} whose members batch
	 * into one command buffer and commit once. The buffers are fixed for a cached renderer, so the
	 * assignment compiles once and is re-run every tick.
	 */
	public void clearSssSources() {
		if (sssSources == null) return;

		if (sssSourcesClear == null) {
			OperationList clear = new OperationList("sssSourcesClear");
			for (PackedCollection source : sssSources) {
				clear.add(a(traverseEach(cp(source)), c(0.0)));
			}
			sssSourcesClear = clear.get();
		}

		sssSourcesClear.run();
	}

	/** Returns the bound per-layer pitch-ratio buffers for the SSS dispatch. */
	public PackedCollection[] getSssRatios() { return sssRatios; }

	/** Returns the bound per-layer envelope-scalar buffers for the SSS dispatch. */
	public PackedCollection[][] getSssLayerEnv() { return sssLayerEnv; }

	/** Returns the bound filter-envelope scalar buffers for the SSS dispatch. */
	public PackedCollection[] getSssFilterAdsr() { return sssFilterAdsr; }

	/** Returns the bound volume-envelope scalar buffers for the SSS dispatch. */
	public PackedCollection[] getSssVolumeAdsr() { return sssVolumeAdsr; }

	/** Returns the bound per-note destination-offset buffer for the SSS dispatch. */
	public PackedCollection getSssDestOffsets() { return sssDestOffsets; }

	/** Returns the bound per-note sampling-offset buffer for the SSS dispatch. */
	public PackedCollection getSssSamplingOffsets() { return sssSamplingOffsets; }

	/**
	 * Returns the bound per-layer source-row start frames for the SSS dispatch: position 0 of
	 * layer {@code l}'s row for a note holds that note's raw source frame
	 * {@code getSssSourceOffsets()[l]} rather than frame 0. A note continuing from an earlier
	 * window reads only the frames from about {@code samplingOffset * ratio} onward, so its row
	 * need hold only that window of its source, and the row length (and with it the renderer
	 * shape) does not grow with how far into the note the window lies.
	 *
	 * @return the per-layer start-frame buffers, each {@code [n]}
	 */
	public PackedCollection[] getSssSourceOffsets() { return sssSourceOffsets; }

	/** Returns the number of notes per batch (the bucket size). */
	public int getN() { return n; }

	/** Compile-once percussion dispatch for the dry (no volume envelope) voicing; built on first {@link #percDispatch}. */
	private Evaluable<PackedCollection> percDispatchDry;

	/** Compile-once percussion dispatch for the wet (volume envelope) voicing; built on first {@link #percDispatch}. */
	private Evaluable<PackedCollection> percDispatchWet;

	/** Bound per-layer source buffers read by the percussion dispatch, each {@code [n, sourceLength]}. */
	private PackedCollection[] percSources;

	/** Bound per-layer pitch-ratio buffers for the percussion dispatch, each {@code [n]}. */
	private PackedCollection[] percRatios;

	/** Bound volume-envelope scalar buffers for the wet percussion dispatch, {@code [5]} each {@code [n]}. */
	private PackedCollection[] percVolumeAdsr;

	/** Bound per-note destination offsets for the percussion dispatch, {@code [n]}. */
	private PackedCollection percDestOffsets;

	/** Bound per-note sampling offsets for the percussion dispatch, {@code [n]}. */
	private PackedCollection percSamplingOffsets;

	/** Bound per-layer per-note source-row start frames for the percussion dispatch, each {@code [n]}. */
	private PackedCollection[] percSourceOffsets;

	/**
	 * Backing store for every bound percussion scalar buffer,
	 * {@code [getPercScalarColumns(), n]}, on the same basis as {@link #sssScalars}.
	 */
	private PackedCollection percScalars;

	/** Source-layer count the percussion buffers were built for. */
	private int percLayers;

	/**
	 * Returns the number of scalar columns the percussion dispatch reads: one pitch ratio per
	 * layer, then the five volume-envelope scalars, then the destination and sampling offsets,
	 * then one source-row start frame per layer. Percussion carries no per-layer or filter
	 * envelope, so it is the strict subset of the SSS scalar set.
	 *
	 * @return the column count of {@link #getPercScalars()}
	 */
	public int getPercScalarColumns() { return percLayers * 2 + 7; }

	/**
	 * Returns the {@link #getPercScalars()} column holding layer {@code l}'s pitch ratios.
	 *
	 * @param l the layer index
	 * @return the column index
	 */
	public int percRatioColumn(int l) { return l; }

	/**
	 * Returns the {@link #getPercScalars()} column holding volume-envelope scalar {@code p}.
	 *
	 * @param p the ADSR scalar index, {@code [0, 5)}
	 * @return the column index
	 */
	public int percVolumeAdsrColumn(int p) { return percLayers + p; }

	/**
	 * Returns the {@link #getPercScalars()} column holding the per-note destination offsets.
	 *
	 * @return the column index
	 */
	public int percDestOffsetColumn() { return percLayers + 5; }

	/**
	 * Returns the {@link #getPercScalars()} column holding the per-note sampling offsets.
	 *
	 * @return the column index
	 */
	public int percSamplingOffsetColumn() { return percLayers + 6; }

	/**
	 * Returns the {@link #getPercScalars()} column holding layer {@code l}'s per-note source-row
	 * start frames (see {@link #getPercSourceOffsets()}).
	 *
	 * @param l the layer index
	 * @return the column index
	 */
	public int percSourceOffsetColumn(int l) { return percLayers + 7 + l; }

	/**
	 * Returns the backing store for every bound percussion scalar buffer, {@code [columns, n]},
	 * whose rows are addressed by the {@code perc*Column} accessors.
	 *
	 * @return the contiguous scalar store read by the percussion dispatch
	 */
	public PackedCollection getPercScalars() { return percScalars; }

	/**
	 * Allocates the percussion input buffers on first use, sized to this renderer's
	 * fixed shape. Shared by the dry and wet percussion dispatches: both read the
	 * same per-layer sources, pitch ratios, and offsets; only the wet dispatch
	 * additionally consumes {@link #percVolumeAdsr}.
	 *
	 * @param layers the number of source layers (the percussion aggregation arity)
	 */
	private void ensurePercBuffers(int layers) {
		if (percSources == null) {
			percLayers = layers;
			percScalars = new PackedCollection(getPercScalarColumns(), n);

			percSources = new PackedCollection[layers];
			percRatios = new PackedCollection[layers];
			percSourceOffsets = new PackedCollection[layers];
			for (int l = 0; l < layers; l++) {
				percSources[l] = new PackedCollection(n, sourceLength);
				percRatios[l] = percScalars.traverse(1).get(percRatioColumn(l));
				percSourceOffsets[l] = percScalars.traverse(1).get(percSourceOffsetColumn(l));
			}
			percVolumeAdsr = new PackedCollection[5];
			for (int p = 0; p < 5; p++) percVolumeAdsr[p] = percScalars.traverse(1).get(percVolumeAdsrColumn(p));
			percDestOffsets = percScalars.traverse(1).get(percDestOffsetColumn());
			percSamplingOffsets = percScalars.traverse(1).get(percSamplingOffsetColumn());
		}
	}

	/**
	 * Returns the compile-once percussion dispatch for this renderer's fixed shape,
	 * building and compiling it on first call (separately per voicing) and reusing it
	 * thereafter. The percussion chain is the strict subset of the melodic SSS chain:
	 * a three-source sum at unity pitch (sample-rate-only resample), with no per-layer
	 * envelope and no filter envelope, and a volume envelope applied only on the wet
	 * voicing. A caller writes the per-tick data into the bound buffers (the
	 * {@code getPerc*} accessors) with {@code setMem} and re-evaluates the returned
	 * {@link Evaluable}, so the native kernel is compiled once and reused every tick.
	 *
	 * @param layers the number of source layers (the percussion aggregation arity)
	 * @param wet    whether to return the wet dispatch (with the volume envelope) or the dry dispatch
	 * @return the compiled, reusable dispatch evaluable producing a {@code [targetLength]} window
	 */
	public Evaluable<PackedCollection> percDispatch(int layers, boolean wet) {
		ensurePercBuffers(layers);
		if (wet) {
			if (percDispatchWet == null) {
				percDispatchWet = buildBatchedPercussionChainPlaced(percSources, percRatios,
						percVolumeAdsr, percDestOffsets, percSamplingOffsets, percSourceOffsets, targetLength).get();
			}
			return percDispatchWet;
		}
		if (percDispatchDry == null) {
			percDispatchDry = buildBatchedPercussionChainPlaced(percSources, percRatios,
					null, percDestOffsets, percSamplingOffsets, percSourceOffsets, targetLength).get();
		}
		return percDispatchDry;
	}

	/** Returns the bound per-layer source buffers for the percussion dispatch. */
	public PackedCollection[] getPercSources() { return percSources; }

	/**
	 * Returns the bound per-layer source-row start frames for the percussion dispatch, on the
	 * same basis as {@link #getSssSourceOffsets()}.
	 *
	 * @return the per-layer start-frame buffers, each {@code [n]}
	 */
	public PackedCollection[] getPercSourceOffsets() { return percSourceOffsets; }

	/** Compile-once batched zero of all {@link #percSources}, reused across ticks; built on first {@link #clearPercSources()}. */
	private Runnable percSourcesClear;

	/**
	 * Zeroes all {@link #getPercSources() percussion source buffers} in one batched, compile-once
	 * pass so that padded and previously-used rows contribute nothing. As with
	 * {@link #clearSssSources()}, this replaces per-buffer {@link PackedCollection#clear()} calls with
	 * a single assignment-based {@link OperationList} that batches into one command-buffer commit.
	 */
	public void clearPercSources() {
		if (percSources == null) return;

		if (percSourcesClear == null) {
			OperationList clear = new OperationList("percSourcesClear");
			for (PackedCollection source : percSources) {
				clear.add(a(traverseEach(cp(source)), c(0.0)));
			}
			percSourcesClear = clear.get();
		}

		percSourcesClear.run();
	}

	/** Returns the bound per-layer pitch-ratio buffers for the percussion dispatch. */
	public PackedCollection[] getPercRatios() { return percRatios; }

	/** Returns the bound volume-envelope scalar buffers for the wet percussion dispatch. */
	public PackedCollection[] getPercVolumeAdsr() { return percVolumeAdsr; }

	/** Returns the bound per-note destination-offset buffer for the percussion dispatch. */
	public PackedCollection getPercDestOffsets() { return percDestOffsets; }

	/** Returns the bound per-note sampling-offset buffer for the percussion dispatch. */
	public PackedCollection getPercSamplingOffsets() { return percSamplingOffsets; }

	/**
	 * Builds the batched percussion chain with offset-aware placement — the strict
	 * subset of {@link #buildBatchedSssChainPlacedFromScalars} for percussion notes.
	 * Each of the {@code sources.length} layers is independently resampled by its own
	 * per-note ratio (unity pitch, sample-rate-only resample) and the layers are
	 * summed — the {@code SOURCE, SOURCE, SOURCE} aggregation. Unlike the melodic
	 * chain there is no per-layer envelope and no filter-envelope stage. When
	 * {@code volumeAdsr} is non-{@code null} (the wet voicing) the merged signal is
	 * multiplied by the per-note volume-envelope curve generated inside the kernel;
	 * when {@code null} (the dry voicing) no volume envelope is applied. The voiced
	 * per-note rows are then scattered into a {@code [windowWidth]} output at their
	 * per-note destination offsets and summed.
	 *
	 * <p>The returned producer is uncompiled; no {@code evaluate()} occurs here.</p>
	 *
	 * @param sources         per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios          per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param volumeAdsr      volume-envelope scalars {@code [5]} = (attack, decay, sustain, release, duration),
	 *                        each {@code [n]}, or {@code null} for the dry voicing (no volume envelope)
	 * @param destOffsets     per-note destination offsets in frames, shape {@code [n]}
	 * @param samplingOffsets per-note within-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @param windowWidth     width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [windowWidth]}
	 * @throws IllegalArgumentException if {@code sources} is empty
	 */
	public CollectionProducer buildBatchedPercussionChainPlaced(PackedCollection[] sources,
			PackedCollection[] ratios, PackedCollection[] volumeAdsr,
			PackedCollection destOffsets, PackedCollection samplingOffsets, int windowWidth) {
		return buildBatchedPercussionChainPlaced(sources, ratios, volumeAdsr,
				destOffsets, samplingOffsets, null, windowWidth);
	}

	/**
	 * Builds the batched percussion chain, as
	 * {@link #buildBatchedPercussionChainPlaced(PackedCollection[], PackedCollection[], PackedCollection[], PackedCollection, PackedCollection, int)}
	 * does, for source rows that each hold only a window of the note's raw source starting at
	 * the per-layer, per-note {@code sourceOffsets} (see {@link #getPercSourceOffsets()}).
	 *
	 * @param sources         per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios          per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param volumeAdsr      volume-envelope scalars {@code [5]}, each {@code [n]}, or {@code null}
	 *                        for the dry voicing
	 * @param destOffsets     per-note destination offsets in frames, shape {@code [n]}
	 * @param samplingOffsets per-note within-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @param sourceOffsets   per-layer per-note raw frame at the start of each source row, each
	 *                        shape {@code [n]}, or {@code null} when every row starts at frame 0
	 * @param windowWidth     width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [windowWidth]}
	 * @throws IllegalArgumentException if {@code sources} is empty
	 */
	public CollectionProducer buildBatchedPercussionChainPlaced(PackedCollection[] sources,
			PackedCollection[] ratios, PackedCollection[] volumeAdsr, PackedCollection destOffsets,
			PackedCollection samplingOffsets, PackedCollection[] sourceOffsets, int windowWidth) {
		if (sources.length == 0) throw new IllegalArgumentException("At least one source layer is required");
		int totalSamples = n * targetLength;
		CollectionProducer merged = null;
		for (int i = 0; i < sources.length; i++) {
			CollectionProducer layer = resampleFlat(sources[i], ratios[i], samplingOffsets,
					sourceOffsets == null ? null : sourceOffsets[i]);
			merged = (merged == null) ? layer : merged.add(layer);
		}
		CollectionProducer voiced = merged;
		if (volumeAdsr != null) {
			CollectionProducer volumeEnv2D = buildVolumeEnvelopeCurve(
					volumeAdsr[0], volumeAdsr[1], volumeAdsr[2], volumeAdsr[3], volumeAdsr[4], samplingOffsets);
			voiced = merged.multiply(volumeEnv2D.reshape(shape(totalSamples)));
		}
		return scatterAddFlat(voiced.reshape(shape(n * targetLength)), destOffsets, n, targetLength, windowWidth);
	}

	/**
	 * Builds a per-note linear-resample producer that maps a
	 * {@code [sourceLength]} source to {@code [targetLength]} via
	 * fractional-position lerp.
	 *
	 * <p>This is the single-note form used for per-note reference comparisons
	 * and as a building block. The algorithm is identical to
	 * {@code PatternRenderingFloorBenchmark.buildResampleProducer}.</p>
	 *
	 * @param source source audio buffer of length {@code sourceLength}
	 * @param ratio  resample ratio — reads source at {@code sample × ratio}
	 * @return an uncompiled {@link CollectionProducer} of shape
	 *         {@code [targetLength]}
	 */
	public CollectionProducer buildResampleProducer(PackedCollection source, double ratio) {
		return buildResampleProducer(source, c(ratio));
	}

	/**
	 * Resamples one note's source at the given ratio, the ratio supplied as a producer.
	 *
	 * <p>This is the form to reach for when the ratio is already held in a collection —
	 * one note's entry in a per-note ratio buffer, say. Reading it out as a {@code double}
	 * to call the other form only has it wrapped straight back up here.</p>
	 *
	 * @param source source audio buffer of length {@code sourceLength}
	 * @param ratio  resample ratio — reads source at {@code sample × ratio}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [targetLength]}
	 */
	public CollectionProducer buildResampleProducer(PackedCollection source,
												   Producer<PackedCollection> ratio) {
		CollectionProducer srcPos = integers(0, targetLength).multiply(ratio);
		CollectionProducer fPos = floor(srcPos);
		CollectionProducer frac = srcPos.subtract(fPos);
		CollectionProducer s0 = c(shape(targetLength), cp(source), fPos);
		CollectionProducer s1 = c(shape(targetLength), cp(source), fPos.add(c(1.0)));
		return s0.add(frac.multiply(s1.subtract(s0)));
	}

	/**
	 * Builds the full batched four-kernel chain for all {@code N} notes in a
	 * single {@link CollectionProducer}.
	 *
	 * <p>Chain layout:</p>
	 * <ol>
	 *   <li><b>Resample</b> — per-row linear interpolation gather from the
	 *       flattened {@code batchedSource} using {@code ratios[N]} →
	 *       intermediate {@code [N, targetLength]}</li>
	 *   <li><b>Filter envelope</b> — each row of the resampled audio is padded
	 *       by {@code filterOrder/2} zeros on each side, the batch is flattened,
	 *       a single {@code lowPass} call with the matching flattened
	 *       {@code filterCutoffs} is applied, and the pad zones are trimmed →
	 *       {@code [N, targetLength]}</li>
	 *   <li><b>Volume envelope</b> — element-wise multiply by the flattened
	 *       {@code volumeEnvelopes} → {@code [N, targetLength]}</li>
	 *   <li><b>Accumulate-reduce</b> — permute to {@code [targetLength, N]}
	 *       then {@code traverse(1).sum()} reduces to {@code [targetLength]}</li>
	 * </ol>
	 *
	 * <p>The returned producer is uncompiled; call {@code .get()} to compile
	 * and {@code .evaluate()} to run.</p>
	 *
	 * @param batchedSource   source audio packed row-by-row, shape
	 *                        {@code [N, sourceLength]}
	 * @param ratios          per-note pitch ratios, shape {@code [N]}
	 * @param filterCutoffs   per-note, per-sample cutoff envelopes, shape
	 *                        {@code [N, targetLength]}
	 * @param volumeEnvelopes per-note, per-sample volume gain envelopes, shape
	 *                        {@code [N, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of shape
	 *         {@code [targetLength]}
	 */
	public CollectionProducer buildBatchedChain(PackedCollection batchedSource,
												 PackedCollection ratios,
												 PackedCollection filterCutoffs,
												 PackedCollection volumeEnvelopes) {
		CollectionProducer resampled2D =
				resampleFlat(batchedSource, ratios, null, null).reshape(shape(n, targetLength));
		CollectionProducer voiced2D = filterVolume2D(resampled2D, cp(filterCutoffs), cp(volumeEnvelopes));
		return reduceAligned(voiced2D);
	}

	/**
	 * Builds the batched three-source-sum (SSS) chain — the production melodic
	 * note shape. Each of the
	 * {@code sources.length} layers is independently resampled by its own
	 * per-note ratio, multiplied by its per-layer envelope, and the layers are
	 * summed — the {@code SOURCE, SOURCE, SOURCE} aggregation, the only
	 * {@code NoteAudioSourceAggregator} strategy reachable in production. The
	 * merged signal then flows through the shared filter-envelope and
	 * volume-envelope stages and the aligned reduction.
	 *
	 * <p>{@code sources}, {@code ratios}, and {@code layerEnvelopes} are parallel
	 * arrays, one entry per layer. The returned producer is uncompiled; no
	 * {@code evaluate()} occurs here.</p>
	 *
	 * @param sources         per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios          per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param layerEnvelopes  per-layer per-note per-sample envelopes, each shape {@code [n, targetLength]}
	 * @param filterCutoffs   post-merge per-note cutoff envelopes, shape {@code [n, targetLength]}
	 * @param volumeEnvelopes post-merge per-note volume envelopes, shape {@code [n, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [targetLength]}
	 * @throws IllegalArgumentException if {@code sources} is empty
	 */
	public CollectionProducer buildBatchedSssChain(PackedCollection[] sources,
												   PackedCollection[] ratios,
												   PackedCollection[] layerEnvelopes,
												   PackedCollection filterCutoffs,
												   PackedCollection volumeEnvelopes) {
		return reduceAligned(voicedSss(sources, ratios, wrapCurves(layerEnvelopes),
				cp(filterCutoffs), cp(volumeEnvelopes), null, null));
	}

	/**
	 * Builds the batched three-source-sum (SSS) chain with offset-aware
	 * placement: identical to {@link #buildBatchedSssChain} through the
	 * volume-envelope stage, but the per-note {@code [targetLength]} voiced rows
	 * are scattered into a {@code [windowWidth]} output at their per-note
	 * destination offsets (the same mechanism as {@link #buildScatterAdd})
	 * instead of being summed in alignment. This is the full real-time pattern
	 * render form: one fused kernel from three source layers to a placed, summed
	 * output window. No intermediate buffer is materialized between the chain and
	 * the placement.
	 *
	 * @param sources         per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios          per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param layerEnvelopes  per-layer per-note per-sample envelopes, each shape {@code [n, targetLength]}
	 * @param filterCutoffs   post-merge per-note cutoff envelopes, shape {@code [n, targetLength]}
	 * @param volumeEnvelopes post-merge per-note volume envelopes, shape {@code [n, targetLength]}
	 * @param destOffsets     per-note destination offsets in frames, shape {@code [n]}
	 * @param windowWidth     width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [windowWidth]}
	 */
	public CollectionProducer buildBatchedSssChainPlaced(PackedCollection[] sources,
														 PackedCollection[] ratios,
														 PackedCollection[] layerEnvelopes,
														 PackedCollection filterCutoffs,
														 PackedCollection volumeEnvelopes,
														 PackedCollection destOffsets,
														 int windowWidth) {
		CollectionProducer voiced2D = voicedSss(sources, ratios, wrapCurves(layerEnvelopes),
				cp(filterCutoffs), cp(volumeEnvelopes), null, null);
		return scatterAddFlat(voiced2D.reshape(shape(n * targetLength)),
				destOffsets, n, targetLength, windowWidth);
	}

	/**
	 * Shared SSS front + envelope stages: resamples each source layer by its
	 * per-note ratio, multiplies by its per-layer envelope, sums the layers, and
	 * applies the filter and volume envelopes. Used by both
	 * {@link #buildBatchedSssChain} (aligned reduce) and
	 * {@link #buildBatchedSssChainPlaced} (scatter placement).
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
	private CollectionProducer voicedSss(PackedCollection[] sources,
										 PackedCollection[] ratios,
										 CollectionProducer[] layerEnvelopes,
										 CollectionProducer filterCutoffs,
										 CollectionProducer volumeEnvelopes,
										 PackedCollection samplingOffsets,
										 PackedCollection[] sourceOffsets) {
		return filterVolume2D(mergedSss(sources, ratios, layerEnvelopes, samplingOffsets, sourceOffsets),
				filterCutoffs, volumeEnvelopes);
	}

	/**
	 * SSS front stage: resamples each source layer by its per-note ratio, multiplies it by its
	 * per-layer envelope and sums the layers.
	 *
	 * @param sources         per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios          per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param layerEnvelopes  per-layer per-note per-sample envelopes, each shape {@code [n, targetLength]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @param sourceOffsets   per-layer per-note raw frame at the start of each source row, each
	 *                        shape {@code [n]}, or {@code null} when every row starts at frame 0
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 * @throws IllegalArgumentException if {@code sources} is empty
	 */
	private CollectionProducer mergedSss(PackedCollection[] sources,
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
			CollectionProducer layer = resampleFlat(sources[i], ratios[i], samplingOffsets,
					sourceOffsets == null ? null : sourceOffsets[i])
					.multiply(layerEnvelopes[i].reshape(shape(totalSamples)));
			merged = (merged == null) ? layer : merged.add(layer);
		}

		return merged.reshape(shape(n, targetLength));
	}

	/** Wraps each materialized envelope curve as a {@link CollectionProducer} via {@code cp}. */
	private CollectionProducer[] wrapCurves(PackedCollection[] curves) {
		CollectionProducer[] wrapped = new CollectionProducer[curves.length];
		for (int i = 0; i < curves.length; i++) {
			wrapped[i] = cp(curves[i]);
		}
		return wrapped;
	}

	/**
	 * Fully fused production form of {@link #buildBatchedSssChainPlaced}: generates
	 * the per-layer, filter-cutoff, and volume envelope curves <em>inside</em> the
	 * kernel from per-note ADSR scalar tensors (so no envelope curve is
	 * materialized per note), then runs the three-layer SSS chain and the
	 * offset-aware scatter placement as a single compiled dispatch. This is the
	 * entry point the production gather targets: it consumes only cheap per-note
	 * scalars, pitch ratios, source buffers, and offsets.
	 *
	 * <p>The filter-cutoff curve is the volume-envelope ADSR shape scaled to
	 * {@link MultiOrderFilterEnvelopeProcessor#filterPeak} Hz, matching the
	 * production filter envelope.</p>
	 *
	 * @param sources        per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios         per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param layerEnvParams per-layer ADSR scalars for {@link #buildLayerEnvelopeCurve},
	 *                       {@code [layer][8]} = (mainDuration, f0, f1, f2, v0, v1, v2, v3), each {@code [n]}
	 * @param filterAdsr     filter-envelope scalars {@code [5]} = (attack, decay, sustain, release, duration), each {@code [n]}
	 * @param volumeAdsr     volume-envelope scalars {@code [5]} = (attack, decay, sustain, release, duration), each {@code [n]}
	 * @param destOffsets    per-note destination offsets in frames, shape {@code [n]}
	 * @param windowWidth    width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [windowWidth]}
	 */
	public CollectionProducer buildBatchedSssChainPlacedFromScalars(PackedCollection[] sources,
																	PackedCollection[] ratios,
																	PackedCollection[][] layerEnvParams,
																	PackedCollection[] filterAdsr,
																	PackedCollection[] volumeAdsr,
																	PackedCollection destOffsets,
																	int windowWidth) {
		return buildBatchedSssChainPlacedFromScalars(sources, ratios, layerEnvParams,
				filterAdsr, volumeAdsr, destOffsets, null, windowWidth);
	}

	/**
	 * Offset-aware form of
	 * {@link #buildBatchedSssChainPlacedFromScalars(PackedCollection[], PackedCollection[], PackedCollection[][], PackedCollection[], PackedCollection[], PackedCollection, int)}:
	 * each note's source read and every generated envelope (per-layer, filter
	 * cutoff, volume) are advanced by the note's per-note {@code samplingOffsets}, so
	 * a note that began in an earlier window renders the slice belonging to this
	 * window — reading from its within-note position and continuing its envelopes
	 * from the correct point — before being placed at its {@code destOffsets}. With
	 * {@code samplingOffsets} {@code null} this is identical to the sample-0 form.
	 *
	 * @param sources         per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios          per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param layerEnvParams  per-layer ADSR scalars for {@link #buildLayerEnvelopeCurve}, {@code [layer][8]}
	 * @param filterAdsr      filter-envelope scalars {@code [5]}, each {@code [n]}
	 * @param volumeAdsr      volume-envelope scalars {@code [5]}, each {@code [n]}
	 * @param destOffsets     per-note destination offsets in frames, shape {@code [n]}
	 * @param samplingOffsets per-note within-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @param windowWidth     width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [windowWidth]}
	 */
	public CollectionProducer buildBatchedSssChainPlacedFromScalars(PackedCollection[] sources,
																	PackedCollection[] ratios,
																	PackedCollection[][] layerEnvParams,
																	PackedCollection[] filterAdsr,
																	PackedCollection[] volumeAdsr,
																	PackedCollection destOffsets,
																	PackedCollection samplingOffsets,
																	int windowWidth) {
		return buildBatchedSssChainPlacedFromScalars(sources, ratios, layerEnvParams, filterAdsr,
				volumeAdsr, destOffsets, samplingOffsets, null, windowWidth);
	}

	/**
	 * Offset-aware form, as
	 * {@link #buildBatchedSssChainPlacedFromScalars(PackedCollection[], PackedCollection[], PackedCollection[][], PackedCollection[], PackedCollection[], PackedCollection, PackedCollection, int)}
	 * builds it, for source rows that each hold only a window of the note's raw source: row
	 * position 0 of layer {@code l} holds raw frame {@code sourceOffsets[l][note]} (see
	 * {@link #getSssSourceOffsets()}). With {@code sourceOffsets} {@code null} every row starts
	 * at raw frame 0.
	 *
	 * @param sources         per-layer flattened sources, each shape {@code [n, sourceLength]}
	 * @param ratios          per-layer per-note pitch ratios, each shape {@code [n]}
	 * @param layerEnvParams  per-layer ADSR scalars for {@link #buildLayerEnvelopeCurve}, {@code [layer][8]}
	 * @param filterAdsr      filter-envelope scalars {@code [5]}, each {@code [n]}
	 * @param volumeAdsr      volume-envelope scalars {@code [5]}, each {@code [n]}
	 * @param destOffsets     per-note destination offsets in frames, shape {@code [n]}
	 * @param samplingOffsets per-note within-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @param sourceOffsets   per-layer per-note raw frame at the start of each source row, each
	 *                        shape {@code [n]}, or {@code null}
	 * @param windowWidth     width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [windowWidth]}
	 */
	public CollectionProducer buildBatchedSssChainPlacedFromScalars(PackedCollection[] sources,
																	PackedCollection[] ratios,
																	PackedCollection[][] layerEnvParams,
																	PackedCollection[] filterAdsr,
																	PackedCollection[] volumeAdsr,
																	PackedCollection destOffsets,
																	PackedCollection samplingOffsets,
																	PackedCollection[] sourceOffsets,
																	int windowWidth) {
		CollectionProducer voiced2D = voicedSss(sources, ratios,
				layerEnvelopeCurves(layerEnvParams, samplingOffsets),
				filterCutoffCurve(filterAdsr, samplingOffsets),
				volumeEnvelopeCurve(volumeAdsr, samplingOffsets), samplingOffsets, sourceOffsets);
		return scatterAddFlat(voiced2D.reshape(shape(n * targetLength)),
				destOffsets, n, targetLength, windowWidth);
	}

	/**
	 * Generates every layer's envelope curve from its per-note scalars with
	 * {@link #buildLayerEnvelopeCurve}.
	 *
	 * @param layerEnvParams  per-layer envelope scalars, {@code [layer][8]}, each {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @return one uncompiled {@code [n, targetLength]} curve per layer
	 */
	private CollectionProducer[] layerEnvelopeCurves(PackedCollection[][] layerEnvParams,
													 PackedCollection samplingOffsets) {
		CollectionProducer[] curves = new CollectionProducer[layerEnvParams.length];
		for (int i = 0; i < layerEnvParams.length; i++) {
			PackedCollection[] p = layerEnvParams[i];
			curves[i] = buildLayerEnvelopeCurve(p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], samplingOffsets);
		}
		return curves;
	}

	/**
	 * Generates the per-sample filter cutoff curve in Hz: the ADSR shape of
	 * {@link #buildVolumeEnvelopeCurve} scaled to {@link MultiOrderFilterEnvelopeProcessor#filterPeak}.
	 *
	 * @param filterAdsr      filter-envelope scalars {@code [5]}, each {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	private CollectionProducer filterCutoffCurve(PackedCollection[] filterAdsr, PackedCollection samplingOffsets) {
		return volumeEnvelopeCurve(filterAdsr, samplingOffsets)
				.multiply(c(MultiOrderFilterEnvelopeProcessor.filterPeak));
	}

	/**
	 * Generates an ADSR curve from its five per-note scalars with {@link #buildVolumeEnvelopeCurve}.
	 *
	 * @param adsr            ADSR scalars {@code [5]} = (attack, decay, sustain, release, duration), each {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	private CollectionProducer volumeEnvelopeCurve(PackedCollection[] adsr, PackedCollection samplingOffsets) {
		return buildVolumeEnvelopeCurve(adsr[0], adsr[1], adsr[2], adsr[3], adsr[4], samplingOffsets);
	}

	/**
	 * Generates the batched ADSR volume-envelope gain curves for all {@code n}
	 * notes from per-note scalar parameters, reproducing the shape of
	 * {@code EnvelopeFeatures.envelope(duration, attack, decay, sustain, release)}
	 * (used by {@code AudioProcessingUtils.getVolumeEnv}) so the curves are
	 * generated inside the batched kernel rather than materialized per note.
	 *
	 * <p>Attack is clamped to 75% and decay to 25% of the duration. For each note
	 * the gain at sample {@code i} (time {@code t = i / sampleRate}) is the
	 * piecewise-linear ADSR, selected with strict {@code >} comparisons to match
	 * {@code EnvelopeSection}:</p>
	 * <ul>
	 *   <li>{@code t <= a}: {@code min(t/a, 1)}</li>
	 *   <li>{@code a < t <= a+d}: {@code max(0, (1 - p) + sustain*p)}, {@code p = (t-a)/d}</li>
	 *   <li>{@code a+d < t <= duration}: {@code sustain}</li>
	 *   <li>{@code t > duration}: {@code max(0, sustain*(1 - (t-duration)/release))}</li>
	 * </ul>
	 *
	 * @param attack   per-note attack times in seconds, shape {@code [n]}
	 * @param decay    per-note decay times in seconds, shape {@code [n]}
	 * @param sustain  per-note sustain levels, shape {@code [n]}
	 * @param release  per-note release times in seconds, shape {@code [n]}
	 * @param duration per-note durations in seconds, shape {@code [n]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer buildVolumeEnvelopeCurve(PackedCollection attack,
													   PackedCollection decay,
													   PackedCollection sustain,
													   PackedCollection release,
													   PackedCollection duration) {
		return buildVolumeEnvelopeCurve(attack, decay, sustain, release, duration, null);
	}

	/**
	 * Offset-aware form of
	 * {@link #buildVolumeEnvelopeCurve(PackedCollection, PackedCollection, PackedCollection, PackedCollection, PackedCollection)}:
	 * evaluates each note's gain at note-elapsed time {@code (samplingOffset + i) / sampleRate}
	 * rather than {@code i / sampleRate}, so a note that began in an earlier window
	 * continues its ADSR from the correct point. With {@code samplingOffsets}
	 * {@code null} the behavior is identical to the sample-0 form.
	 *
	 * @param attack          per-note attack times in seconds, shape {@code [n]}
	 * @param decay           per-note decay times in seconds, shape {@code [n]}
	 * @param sustain         per-note sustain levels, shape {@code [n]}
	 * @param release         per-note release times in seconds, shape {@code [n]}
	 * @param duration        per-note durations in seconds, shape {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or {@code null}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer buildVolumeEnvelopeCurve(PackedCollection attack,
													   PackedCollection decay,
													   PackedCollection sustain,
													   PackedCollection release,
													   PackedCollection duration,
													   PackedCollection samplingOffsets) {
		int total = n * targetLength;

		CollectionProducer t = integers(0, total);
		CollectionProducer noteIdx = floor(t.divide(c((double) targetLength)));
		CollectionProducer sampleIdx = effectiveSampleIdx(
				t.subtract(noteIdx.multiply(c((double) targetLength))), noteIdx, samplingOffsets, total);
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
	 * {@code t>d1 ? seg2 : t>d0 ? seg1 : seg0}.
	 *
	 * @param mainDuration per-note base duration in seconds, shape {@code [n]}
	 * @param f0 per-note segment-0 end fraction of {@code mainDuration}, shape {@code [n]}
	 * @param f1 per-note segment-1 end fraction of {@code mainDuration}, shape {@code [n]}
	 * @param f2 per-note segment-2 end fraction of {@code mainDuration}, shape {@code [n]}
	 * @param v0 per-note level at time 0, shape {@code [n]}
	 * @param v1 per-note level at {@code d0}, shape {@code [n]}
	 * @param v2 per-note level at {@code d1}, shape {@code [n]}
	 * @param v3 per-note level at {@code d2}, shape {@code [n]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	public CollectionProducer buildLayerEnvelopeCurve(PackedCollection mainDuration,
													  PackedCollection f0, PackedCollection f1, PackedCollection f2,
													  PackedCollection v0, PackedCollection v1,
													  PackedCollection v2, PackedCollection v3) {
		return buildLayerEnvelopeCurve(mainDuration, f0, f1, f2, v0, v1, v2, v3, null);
	}

	/**
	 * Offset-aware form of
	 * {@link #buildLayerEnvelopeCurve(PackedCollection, PackedCollection, PackedCollection, PackedCollection, PackedCollection, PackedCollection, PackedCollection, PackedCollection)}:
	 * evaluates each note's layer envelope at note-elapsed time
	 * {@code (samplingOffset + i) / sampleRate} so a note continuing from an earlier
	 * window resumes at the correct point. With {@code samplingOffsets} {@code null}
	 * the behavior is identical to the sample-0 form.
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
	public CollectionProducer buildLayerEnvelopeCurve(PackedCollection mainDuration,
													  PackedCollection f0, PackedCollection f1, PackedCollection f2,
													  PackedCollection v0, PackedCollection v1,
													  PackedCollection v2, PackedCollection v3,
													  PackedCollection samplingOffsets) {
		int total = n * targetLength;

		CollectionProducer t = integers(0, total);
		CollectionProducer noteIdx = floor(t.divide(c((double) targetLength)));
		CollectionProducer sampleIdx = effectiveSampleIdx(
				t.subtract(noteIdx.multiply(c((double) targetLength))), noteIdx, samplingOffsets, total);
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
	private CollectionProducer effectiveSampleIdx(CollectionProducer sampleIdx, CollectionProducer noteIdx,
												  PackedCollection samplingOffsets, int total) {
		if (samplingOffsets == null) return sampleIdx;
		return sampleIdx.add(c(shape(total), cp(samplingOffsets), noteIdx));
	}

	/**
	 * Kernel 1 — batched linear resample for one source layer. Maps each flat
	 * output index to {@code (noteIdx, sampleIdx)} and gathers from the note's
	 * source row with linear interpolation, using the per-note {@code ratios}.
	 *
	 * @param source          flattened source audio, shape {@code [n, sourceLength]}
	 * @param ratios          per-note pitch ratios, shape {@code [n]}
	 * @param samplingOffsets per-note sampling offsets in frames, shape {@code [n]}, or
	 *                        {@code null} to read every note from sample 0
	 * @param sourceOffsets   per-note raw-source frame held at the start of each note's source
	 *                        row, shape {@code [n]}, or {@code null} when every row starts at the
	 *                        note's first raw frame (see {@link #getSssSourceOffsets()})
	 * @return an uncompiled {@link CollectionProducer} of flat shape {@code [n * targetLength]}
	 */
	private CollectionProducer resampleFlat(PackedCollection source, PackedCollection ratios,
											PackedCollection samplingOffsets, PackedCollection sourceOffsets) {
		int totalSamples = n * targetLength;

		CollectionProducer outIdx = integers(0, totalSamples);
		// noteIdx = floor(outIdx / targetLength)
		CollectionProducer noteIdx = floor(outIdx.multiply(c(1.0 / targetLength)));
		// sampleIdx = outIdx - noteIdx * targetLength, shifted by the note's sampling offset
		CollectionProducer sampleIdx = effectiveSampleIdx(
				outIdx.subtract(noteIdx.multiply(c((double) targetLength))), noteIdx, samplingOffsets, totalSamples);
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
	 * Kernels 2 + 3 — padded-row FIR filter envelope followed by element-wise
	 * volume envelope, applied to an already-merged {@code [n, targetLength]}
	 * audio signal. Each row is padded by {@code filterOrder/2} zeros on each
	 * side so FIR boundary reads at row transitions land in padding rather than
	 * adjacent-note audio; the pad zones are trimmed afterward.
	 *
	 * @param audio2D         merged per-note audio, shape {@code [n, targetLength]}
	 * @param filterCutoffs2D per-note per-sample cutoff envelopes (producer), shape {@code [n, targetLength]}
	 * @param volumeEnv2D     per-note per-sample volume gain envelopes (producer), shape {@code [n, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	private CollectionProducer filterVolume2D(CollectionProducer audio2D,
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
	 * @return an uncompiled {@link CollectionProducer} of flat shape {@code [n * (targetLength + filterOrder)]}
	 */
	private CollectionProducer padFlat(CollectionProducer rows2D) {
		return pad(rows2D, 0, padHalf).reshape(shape(n * (targetLength + 2 * padHalf)));
	}

	/**
	 * Kernels 2 + 3 over already padded, flattened inputs (see {@link #padFlat}): the per-sample
	 * FIR low-pass of {@code flatPaddedAudio} with the cutoff {@code flatPaddedCutoff}, trimmed
	 * of its pad zones, then multiplied by the volume envelope.
	 *
	 * @param flatPaddedAudio  padded merged audio, flat shape {@code [n * (targetLength + filterOrder)]}
	 * @param flatPaddedCutoff padded per-sample cutoff in Hz, same shape as {@code flatPaddedAudio}
	 * @param volumeEnv2D      per-note per-sample volume gain envelopes, shape {@code [n, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [n, targetLength]}
	 */
	private CollectionProducer filterVolumePadded(CollectionProducer flatPaddedAudio,
												  CollectionProducer flatPaddedCutoff,
												  CollectionProducer volumeEnv2D) {
		int totalSamples = n * targetLength;
		int paddedNoteSize = targetLength + 2 * padHalf;

		CollectionProducer filtered =
				c(lowPass(traverseEach(flatPaddedAudio), flatPaddedCutoff, sampleRate, filterOrder));
		CollectionProducer filtered2D = filtered.reshape(shape(n, paddedNoteSize));
		CollectionProducer trimmed = subset(shape(n, targetLength), filtered2D, 0, padHalf);

		CollectionProducer flatTrimmed = trimmed.reshape(shape(totalSamples));
		CollectionProducer flatVolumeEnv = volumeEnv2D.reshape(shape(totalSamples));
		CollectionProducer voiced = flatTrimmed.multiply(flatVolumeEnv);
		return voiced.reshape(shape(n, targetLength));
	}

	/**
	 * Kernel 4 — aligned accumulate-reduce: sum across the note axis,
	 * {@code [n, targetLength] → [targetLength]}, by permuting to
	 * {@code [targetLength, n]} and reducing the note axis. This is the
	 * placement-free reduction; {@link #buildScatterAdd} is its offset-aware
	 * generalization.
	 *
	 * @param voiced2D per-note voiced audio, shape {@code [n, targetLength]}
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [targetLength]}
	 */
	private CollectionProducer reduceAligned(CollectionProducer voiced2D) {
		return sumNoteAxis(permute(voiced2D, 1, 0), targetLength);
	}

	/**
	 * Sums the note axis of a permuted {@code [width, n]} producer without the
	 * aggregation gather-collapse probe. Batched pattern windows sum genuinely
	 * overlapping per-note rows — more than one note can contribute to any output
	 * frame — so the {@code uniqueNonZeroOffset} analysis triggered by
	 * {@link AggregatedProducerComputation#withReplaceLoop(boolean) replaceLoop}
	 * can never identify a unique contributor here. On these deep fused chains
	 * that always-failing analysis dominated first-compile wall time (14-29&nbsp;s
	 * per kernel shape), so it is disabled before compilation.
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

	/**
	 * Builds an offset-aware scatter-add that places each note's
	 * {@code [rowLength]} row into a {@code [windowWidth]} output buffer at the
	 * note's per-note destination offset, summing overlaps into one window.
	 *
	 * <p>This is the batched form of the per-note ranged accumulate performed
	 * today by {@code PatternFeatures.sumToDestination}
	 * ({@code dest.range(shape, destOffset) += audio.range(shape, sourceOffset)}).
	 * It <em>generalizes</em> the aligned reduction at the tail of
	 * {@link #buildBatchedChain}: when every destination offset is {@code 0} and
	 * {@code rowLength == windowWidth}, this produces the same result as
	 * {@code permute([N, W]) → traverse(1).sum()}.</p>
	 *
	 * <p>For output frame {@code f} and note {@code n}, the contribution is
	 * {@code rows[n, f - destOffsets[n]]} when
	 * {@code 0 <= f - destOffsets[n] < rowLength}, and {@code 0} otherwise. A row
	 * whose placement runs past {@code windowWidth} is truncated — that audio
	 * belongs to a later window and is supplied on the next tick via the note's
	 * advancing sampling offset.</p>
	 *
	 * <p>The returned producer is uncompiled; no {@code evaluate()} occurs here.
	 * The index split uses {@code divide} (not multiply-by-reciprocal) so the
	 * integer {@code floor} is exact for any {@code windowWidth}.</p>
	 *
	 * @param rows        per-note rows packed row-by-row, shape
	 *                    {@code [noteCount, rowLength]}
	 * @param destOffsets per-note destination offsets in frames, shape
	 *                    {@code [noteCount]}
	 * @param noteCount   number of notes (rows)
	 * @param rowLength   samples per note row
	 * @param windowWidth width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape
	 *         {@code [windowWidth]}
	 */
	public CollectionProducer buildScatterAdd(PackedCollection rows,
											  PackedCollection destOffsets,
											  int noteCount, int rowLength, int windowWidth) {
		return scatterAddFlat(cp(rows).reshape(shape(noteCount * rowLength)),
				destOffsets, noteCount, rowLength, windowWidth);
	}

	/**
	 * Core of {@link #buildScatterAdd} operating on an uncompiled {@code flatRows}
	 * producer (flat shape {@code [noteCount * rowLength]}) rather than a
	 * materialized buffer, so it can be fused directly onto an upstream chain
	 * (e.g. {@link #buildBatchedSssChainPlaced}) and compiled as a single kernel.
	 *
	 * @param flatRows    per-note rows, flat shape {@code [noteCount * rowLength]}
	 * @param destOffsets per-note destination offsets in frames, shape {@code [noteCount]}
	 * @param noteCount   number of notes (rows)
	 * @param rowLength   samples per note row
	 * @param windowWidth width of the output window in frames
	 * @return an uncompiled {@link CollectionProducer} of shape {@code [windowWidth]}
	 */
	private CollectionProducer scatterAddFlat(CollectionProducer flatRows,
											  PackedCollection destOffsets,
											  int noteCount, int rowLength, int windowWidth) {
		int total = noteCount * windowWidth;

		// Flat intermediate index t in [0, noteCount * windowWidth), laid out
		// [noteCount, windowWidth]; the final reduction sums the note axis.
		CollectionProducer t = integers(0, total);
		CollectionProducer noteIdx = floor(t.divide(c((double) windowWidth)));
		CollectionProducer f = t.subtract(noteIdx.multiply(c((double) windowWidth)));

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
}
