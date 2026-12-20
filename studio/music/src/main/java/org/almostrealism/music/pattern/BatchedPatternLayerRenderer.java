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

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.audio.BatchedPatternRenderer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.music.arrange.AudioSceneContext;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.music.notes.NoteAudioContext;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Production dispatch site for the batched pattern rendering path.
 *
 * <p>This class is the batched dispatch boundary activated by the
 * {@code AR_PATTERN_BATCHED} feature flag (see
 * {@link PatternLayerManager#enableBatched}, on by default). For a single
 * {@code render} call it gathers the overlapping notes, classifies them, and
 * dispatches the batchable ones through {@link BatchedPatternRenderer}:</p>
 * <ul>
 *   <li><strong>Melodic SSS</strong> notes go through {@link #dispatchWindow}
 *       and {@link BatchedPatternRenderer#buildBatchedSssChainPlacedFromScalars}.</li>
 *   <li><strong>Percussion</strong> notes go through
 *       {@link #dispatchWindowPercussion} and
 *       {@link BatchedPatternRenderer#buildBatchedPercussionChainPlaced}.</li>
 * </ul>
 *
 * <p>Only non-batchable note shapes (notes without a {@link BatchedNoteInputs} record)
 * fall to the per-note path ({@link PatternFeatures#renderNotes}) by design. This class
 * implements {@link PatternFeatures} to access that path and the batched-output
 * accumulation boundary, per the standard {@code Features} mixin convention.</p>
 *
 * <h2>Continuing notes</h2>
 *
 * <p>Every batchable note overlapping the window is batched, including a note that
 * continues from an earlier window: the kernel places it at offset 0 and reads (and
 * envelopes) it from its within-note sampling offset. Continuations do grow the shared
 * per-dispatch source length, since every row pays the longest continuation's read, but
 * the per-note alternative is a full-note evaluation, a chain of separately waited
 * kernels, for every distinct note identity. The {@link NoteAudioCache} keys that
 * evaluation by the note's offset <em>and</em> its
 * {@link RenderedNoteAudio.Identity identity} (element, voicing details, stereo channel),
 * so chord tones, the MAIN and WET voicings, and the LEFT and RIGHT channels of one note
 * each pay their own evaluation, and per-note continuation is the more expensive
 * choice.</p>
 *
 * <h2>Transient note ownership</h2>
 *
 * <p>Percussion destinations are freshly gathered every tick and owned by the
 * {@link #render} call, so each note is {@link RenderedNoteAudio#destroy() destroyed}
 * after dispatch, releasing its offset-argument {@link PackedCollection} if anything
 * requested one (it is allocated on demand, and the batched dispatch never reads it)
 * rather than leaving it for GC.
 * Melodic destinations are memoized and owned by the {@link #gatherCache gather cache},
 * which releases them via {@link #clearGatherCache()}, so they are not destroyed per
 * tick.</p>
 *
 * <h2>Shared compiled kernel</h2>
 *
 * <p>The compiled batched kernel is fixed-shape at construction time. To share
 * one kernel across ticks, note counts are ceiling-rounded to one of
 * {@link #BUCKETS} = {@code {4, 16, 64, 128, 256, 512}} and per-dispatch source
 * lengths are rounded up by {@link #sourceBucketFor(int)}, so every tick reuses one
 * of a few compiled renderers (cached JVM-wide per resulting shape, so scenes and
 * genomes share renderers rather than each compiling and holding its own).
 * Variable-N within a bucket is handled by padding unused rows with silent
 * (zero) inputs so they contribute nothing to the accumulate-reduce kernel's
 * output.</p>
 *
 * <p>The rounding is kept close to what a dispatch needs, because every bound buffer is
 * read in full by every dispatch. A streaming render dispatches one buffer of about a
 * thousand frames at a time, usually for one or two notes, and each note's source row
 * then needs only a little more than the window. Rounding such a dispatch up to 64 rows
 * of 16384 frames bound about 700 times more source memory than it read; where host
 * kernels and the accelerator do not share memory, every dispatch copies its bound buffers
 * to the device, so that excess, not the kernel, set the cost of each dispatch.</p>
 *
 * <h2>Gather and envelopes</h2>
 *
 * <p>Melodic gathers are memoized ({@link #gatherCache}) because their note
 * sources are stable raw sample references. Percussion is not cached — it is
 * re-gathered fresh on every tick with a future-side window filter, and its
 * transient destinations are owned by the {@link #render} call (each note's
 * offset argument is released after dispatch). Both paths hold the library-owned
 * raw channel buffers directly (no per-gather copy), so neither owns sample data.
 * Per-row ADSR envelopes are generated in-kernel from {@code [N]} ADSR scalar
 * columns (filter and volume); there are no per-sample envelope inputs.</p>
 *
 * @see BatchedPatternRenderer
 * @see PatternLayerManager#enableBatched
 */
public final class BatchedPatternLayerRenderer implements PatternFeatures, Destroyable {

	/**
	 * Note-count buckets used to share compiled batched kernels across ticks
	 * with variable N. Each tick's note count is ceiling-rounded to the next
	 * bucket and the unused rows pad with silent (zero) inputs.
	 */
	public static final int[] BUCKETS = {4, 16, 64, 128, 256, 512};

	/**
	 * Granularity to which a per-dispatch source length above it is rounded up, so a
	 * small set of compiled kernels is shared across windows whose source requirements
	 * differ only slightly. A source length at or below it is rounded up to a power of
	 * two instead (see {@link #sourceBucketFor(int)}).
	 */
	public static final int SOURCE_BUCKET = 16384;

	/** Smallest per-dispatch source length, so that the shortest windows share one shape. */
	public static final int MIN_SOURCE_LENGTH = 1024;

	/**
	 * Maximum per-dispatch render window in frames. A render call wider than this is
	 * split into consecutive sub-windows so the compiled kernel (whose intermediate
	 * buffers scale with {@code bucketN * windowWidth}) stays bounded regardless of
	 * the caller's frame count. The production real-time path renders one audio
	 * buffer at a time (well under this), so the split is a robustness bound for
	 * large offline render spans; it also drives note continuation across windows.
	 */
	public static final int MAX_WINDOW = 8192;

	/**
	 * JVM-wide cache of compiled batched renderers keyed by {@code [bucketN, sourceLength,
	 * targetLength, sampleRate, filterOrder]}. The kernel is fixed-shape at construction,
	 * so a distinct renderer is compiled per note-count bucket, per source-length bucket,
	 * and per render-window width; each is shared across all ticks of the same shape.
	 *
	 * <p>The cache is static — shared across every pattern, scene, and genome — because a
	 * renderer's identity is purely its shape: its bound input buffers are fully
	 * re-marshalled on every dispatch (sources are zeroed and rewritten, scalars
	 * overwritten), so no scene state survives in them between dispatches. Sharing bounds
	 * total renderer memory at the distinct-shape set for the JVM's lifetime; a per-scene
	 * cache instead leaked every discarded scene's bound buffers (no destroy chain
	 * reaches them), which accumulated to an out-of-memory kill on scene-churn workloads
	 * such as a test class building a scene per method. Dispatches synchronize on the
	 * renderer instance, so two threads rendering the same shape marshal and dispatch in
	 * turn rather than interleaving writes to the shared buffers.</p>
	 */
	private static final ConcurrentMap<List<Integer>, BatchedPatternRenderer> rendererCache =
			new ConcurrentHashMap<>();

	/**
	 * Drops every compiled renderer from the JVM-wide {@link #rendererCache}.
	 *
	 * <p>The cache deliberately outlives any single renderer, scene, or genome (see
	 * {@link #rendererCache}) so that ticks of a shared shape reuse one compiled kernel.
	 * That sharing is only valuable while a scene is live, though: once no scene remains,
	 * nothing dispatches, so the cached kernels and their large bound input buffers sit
	 * unreferenced by any render yet pinned by this static map. In a long-lived process
	 * that builds and tears down many scenes of differing shapes — a reused test fork, a
	 * batch of offline renders — the union of every shape ever seen would otherwise stay
	 * resident for the whole process, a baseline that grows with the diversity of the
	 * work rather than with what is live.</p>
	 *
	 * <p>Each renderer removed is {@link BatchedPatternRenderer#destroy() destroyed}, releasing
	 * its bound input buffers. Dropping the map reference alone would leave them to the
	 * garbage collector, which never reclaims them: the compiled-kernel caches keep each
	 * renderer's dispatches, and through them its buffers, reachable. A shape rendered again
	 * afterward is recompiled lazily on first use. A renderer's destroy waits for a dispatch
	 * already in progress on it, since both synchronize on the renderer.</p>
	 *
	 * <p>Every renderer is removed from the cache first, then all are destroyed through
	 * {@link Try#runAll} so that one renderer failing to release its buffers does
	 * not leave the others — already dropped from the map — with their device buffers
	 * allocated and no longer reachable to release.</p>
	 *
	 * <p>Invoked when the last {@link org.almostrealism.studio.AudioScene} is destroyed,
	 * the point at which no render can be in progress, so no useful sharing is lost, and by a
	 * population that scores genomes on a reused runner when each genome's evaluation ends,
	 * because every genome brings render-window shapes of its own. A render under way elsewhere
	 * is not broken by a release: each renderer is destroyed between its dispatches, and a
	 * dispatch that looked up a renderer before it was released finds, once it holds the
	 * renderer's monitor, that it is no longer cached and compiles the shape afresh through the
	 * cache (see {@link #dispatchOn}), so no evicted renderer is ever rebuilt outside it.</p>
	 */
	public static void clearCompiledRenderers() {
		List<Runnable> releases = new ArrayList<>();
		for (List<Integer> shape : List.copyOf(rendererCache.keySet())) {
			BatchedPatternRenderer renderer = rendererCache.remove(shape);
			if (renderer != null) releases.add(renderer::destroy);
		}
		Try.runAll(releases);
	}

	/**
	 * Identifies one melodic element's gathered note destinations within a cache epoch.
	 * Melodic gathers depend only on element, repetition offset, voicing and stereo channel
	 * (scale/automation geometry is constant within an epoch), and their note sources are
	 * stable raw sample references (no per-gather copy), so they are safe to memoize across
	 * ticks. Percussion is excluded — it is re-gathered fresh each tick and its transient
	 * destinations are owned by the render call, so it is not keyed here.
	 *
	 * @param element the source pattern element (identity-compared)
	 * @param offset  the repetition measure offset
	 * @param voicing the target voicing
	 * @param channel the target stereo channel
	 */
	private record GatherKey(PatternElement element, double offset,
							 ChannelInfo.Voicing voicing, ChannelInfo.StereoChannel channel) {
	}

	/**
	 * Memoized melodic gathered note destinations, valid within {@link #gatherEpoch}. Removes the
	 * dominant per-buffer host cost of re-running {@code getNoteDestinations} for every melodic
	 * element on every buffer of the same repetition. Cleared when the cache epoch advances
	 * (genome/arrangement swap) — the same staleness contract as the note-audio cache. Holds only
	 * metadata plus stable raw-sample references, never per-tick-freeable buffers.
	 */
	private final ConcurrentMap<GatherKey, List<RenderedNoteAudio>> gatherCache =
			new ConcurrentHashMap<>();

	/** The {@link PatternLayerManager#currentCacheEpoch()} value {@link #gatherCache} reflects. */
	private volatile int gatherEpoch = PatternLayerManager.currentCacheEpoch();

	/** Count of batched-kernel dispatches; instrumentation for the realtime gate. */
	public static final AtomicLong batchedDispatchCount = new AtomicLong();

	/** Count of fallbacks to the per-note path; must be 0 at production density when batched. */
	public static final AtomicLong fallbackCount = new AtomicLong();

	/** Cumulative host-side input-marshalling time (ns): buffer clear + source/scalar writes. */
	public static final AtomicLong marshalNanos = new AtomicLong();

	/** Cumulative device-side time (ns): cached-kernel re-evaluation plus the accumulate sum. */
	public static final AtomicLong evalNanos = new AtomicLong();

	/** Cumulative note-generation + per-note gather time (ns): {@code getNoteDestinations}. */
	public static final AtomicLong gatherNanos = new AtomicLong();

	/**
	 * Cumulative source frames bound by the batched dispatches: for each dispatch, its
	 * bucket's rows times its compiled source length times the source layers. Every dispatch
	 * reads, and on a backend that does not share memory with the host also copies, this many
	 * source frames, whatever its notes need.
	 */
	public static final AtomicLong boundSourceFrames = new AtomicLong();

	/**
	 * Cumulative source frames the batched dispatches' notes need: for each dispatch, its
	 * notes times the longest source window any of them reads times the source layers. The
	 * ratio of {@link #boundSourceFrames} to this is how much a dispatch binds beyond its work.
	 */
	public static final AtomicLong requiredSourceFrames = new AtomicLong();

	/** Resets the dispatch instrumentation counters. */
	public static void resetCounters() {
		batchedDispatchCount.set(0);
		fallbackCount.set(0);
		marshalNanos.set(0);
		evalNanos.set(0);
		gatherNanos.set(0);
		boundSourceFrames.set(0);
		requiredSourceFrames.set(0);
	}

	/** Finite placeholder note duration (seconds) for silent padded batch rows. */
	private static final double PAD_DURATION = 0.01;

	/** Audio sample rate in Hz. */
	private final int sampleRate;

	/** FIR filter order matching the production per-channel filter. */
	private final int filterOrder;

	/**
	 * Constructs a batched layer renderer. The per-note source length and the
	 * per-note row (target) length are not fixed here — they are sized per dispatch
	 * to the render window and the notes present, and compiled kernels are cached
	 * per resulting shape.
	 *
	 * @param sampleRate  audio sample rate in Hz
	 * @param filterOrder FIR filter order for the per-row lowpass kernel
	 */
	public BatchedPatternLayerRenderer(int sampleRate, int filterOrder) {
		this.sampleRate = sampleRate;
		this.filterOrder = filterOrder;
	}

	/**
	 * Returns the smallest bucket N {@code >=} the given note count. A dispatch
	 * sizes its per-note rows by this bucket, so a count larger than
	 * {@link #maxBucket()} cannot be dispatched at once and is rejected; callers
	 * split such batches into chunks of at most {@link #maxBucket()} notes.
	 *
	 * @param n raw note count for the current dispatch
	 * @return the chosen bucket N
	 * @throws IllegalArgumentException if {@code n} exceeds {@link #maxBucket()}
	 */
	public static int bucketFor(int n) {
		for (int b : BUCKETS) {
			if (b >= n) return b;
		}
		throw new IllegalArgumentException("Note count exceeds the largest batch bucket");
	}

	/** Returns the largest note count a single batched dispatch can hold. */
	public static int maxBucket() {
		return BUCKETS[BUCKETS.length - 1];
	}

	/**
	 * Returns the per-note source length a dispatch whose notes read at most {@code required}
	 * raw frames is compiled for: the smallest power of two that holds them, but not less than
	 * {@link #MIN_SOURCE_LENGTH}, up to {@link #SOURCE_BUCKET}, and the next multiple of
	 * {@link #SOURCE_BUCKET} beyond it. Powers of two keep the number of distinct shapes
	 * logarithmic in the source length while never binding more than twice the frames read,
	 * and the multiples keep long sources from doubling.
	 *
	 * @param required the most raw frames any note of the dispatch reads
	 * @return the source length of the renderer shape
	 * @throws IllegalArgumentException if {@code required} is negative, or so large that
	 *                                  rounding it up exceeds the {@code int} range
	 */
	public static int sourceBucketFor(int required) {
		// Tracker follow-up: "Confirm finer batched renderer shapes do not raise per-genome compile time on CUDA/CL"
		if (required < 0) {
			throw new IllegalArgumentException("Source length must not be negative");
		}

		if (required > SOURCE_BUCKET) {
			long rounded = ((required + (long) SOURCE_BUCKET - 1) / SOURCE_BUCKET) * SOURCE_BUCKET;
			if (rounded > Integer.MAX_VALUE) {
				throw new IllegalArgumentException("Source length " + required
						+ " cannot be rounded to a multiple of " + SOURCE_BUCKET);
			}

			return (int) rounded;
		}

		int length = MIN_SOURCE_LENGTH;
		while (length < required) length <<= 1;
		return length;
	}

	/**
	 * Returns the cached {@link BatchedPatternRenderer} for the given shape, lazily
	 * compiling one if absent. Renderers are shared JVM-wide (see {@link #rendererCache});
	 * the construction parameters beyond the shape — sample rate and filter order — are
	 * part of the cache key so differently-configured dispatch sites never share.
	 *
	 * @param bucket       the bucket-N (one of {@link #BUCKETS})
	 * @param sourceLength per-note source buffer length (already source-bucketed)
	 * @param targetLength per-note row length (the render window width)
	 * @return the renderer compiled for that shape
	 */
	public BatchedPatternRenderer rendererFor(int bucket, int sourceLength, int targetLength) {
		return rendererCache.computeIfAbsent(shapeKey(bucket, sourceLength, targetLength), k ->
				new BatchedPatternRenderer(bucket, sourceLength, targetLength,
						sampleRate, filterOrder));
	}

	/** Returns the {@link #rendererCache} key for the given shape on this layer renderer. */
	private List<Integer> shapeKey(int bucket, int sourceLength, int targetLength) {
		return List.of(bucket, sourceLength, targetLength, sampleRate, filterOrder);
	}

	/**
	 * Runs {@code dispatch} on the cached renderer for the given shape while holding that
	 * renderer's monitor, and only while the renderer is still the one cached for the shape.
	 *
	 * <p>{@link #clearCompiledRenderers()} removes a renderer from the cache and then destroys it,
	 * and destroying synchronizes on the renderer. A dispatch that looked a renderer up just
	 * before it was removed would otherwise rebuild its buffers and kernels on an instance no
	 * longer in the cache, which nothing would ever destroy, while later callers compile a second
	 * renderer for the same shape. Checking membership after acquiring the monitor closes that
	 * window: a renderer still cached when the monitor is taken cannot be destroyed until the
	 * dispatch finishes, and an evicted one is skipped in favour of a fresh lookup.</p>
	 *
	 * @param bucket       the bucket-N (one of {@link #BUCKETS})
	 * @param sourceLength per-note source buffer length (already source-bucketed)
	 * @param targetLength per-note row length (the render window width)
	 * @param dispatch     the marshalling and dispatch to run on the renderer
	 */
	void dispatchOn(int bucket, int sourceLength, int targetLength,
					Consumer<BatchedPatternRenderer> dispatch) {
		List<Integer> key = shapeKey(bucket, sourceLength, targetLength);
		while (true) {
			BatchedPatternRenderer renderer = rendererFor(bucket, sourceLength, targetLength);
			synchronized (renderer) {
				if (rendererCache.get(key) == renderer) {
					dispatch.accept(renderer);
					return;
				}
			}
		}
	}

	/** Returns the configured audio sample rate in Hz. */
	public int getSampleRate() { return sampleRate; }

	/** Returns the configured FIR filter order. */
	public int getFilterOrder() { return filterOrder; }

	/**
	 * Renders a layer's pattern elements via the batched dispatch boundary.
	 *
	 * <p>Overrides {@link PatternFeatures#render} — for this class, rendering
	 * <em>is</em> the batched dispatch, so there is no flag check or delegation.
	 * The per-note fallback path and the batched-output accumulation boundary
	 * come from the inherited {@link PatternFeatures} default methods.</p>
	 *
	 * <p>Each render call gathers the destination notes via the standard
	 * {@link PatternElement#getNoteDestinations} flatMap, classifies the notes
	 * overlapping the window, and dispatches the batchable ones through the
	 * shared compiled kernel (melodic via
	 * {@link BatchedPatternRenderer#buildBatchedSssChainPlacedFromScalars},
	 * percussion via
	 * {@link BatchedPatternRenderer#buildBatchedPercussionChainPlaced}) — see
	 * the class javadoc. Every overlapping note carrying a batched-input record is
	 * batched, whether it starts in this window or continues from an earlier tick
	 * (read from its within-note sampling offset); only notes without such a record
	 * are rendered per-note.</p>
	 *
	 * <p>Melodic destinations are memoized by the gather cache and owned by it;
	 * percussion destinations are transient — re-gathered fresh each call rather than
	 * cached — skipping (future-side, provably safe) elements whose earliest note begins
	 * at or after the window — an element's earliest note is at measure
	 * {@code offset + getPosition()} and its repeats only move later, so skipping
	 * it cannot drop an overlapping note; the one-buffer margin absorbs frame
	 * rounding. The transient percussion notes are gathered within a protected
	 * scope and {@link RenderedNoteAudio#destroy() destroyed} in a {@code finally}
	 * even if a later element's gather fails, so a partial gather does not leak.</p>
	 *
	 * @param sceneContext scene context containing the destination buffer
	 * @param audioContext note audio context
	 * @param elements     elements to render
	 * @param melodic      whether to use melodic or percussive rendering
	 * @param offset       measure offset for pattern positioning
	 * @param startFrame   starting frame of the target range (absolute position)
	 * @param frameCount   number of frames in the target range
	 * @param cache        optional cache for evaluated note audio (may be null)
	 */
	@Override
	public void render(AudioSceneContext sceneContext, NoteAudioContext audioContext,
					   List<PatternElement> elements, boolean melodic, double offset,
					   int startFrame, int frameCount, NoteAudioCache cache) {
		PackedCollection destination = sceneContext.getDestination();
		if (destination == null) {
			throw new IllegalArgumentException("Destination buffer is null");
		}

		int endFrame = startFrame + frameCount;

		// Poll cooperative cancellation before the gather so a stopped render-ahead producer
		// does not begin a fresh tick's work; the batched dispatch loop polls again per window.
		PatternRenderCancellation.requireNotCancelled(startFrame);

		long genStart = System.nanoTime();
		// Percussion destinations are owned here; melodic ones by the gather cache.
		boolean transientDestinations = !melodic;
		List<RenderedNoteAudio> destinations = new ArrayList<>();

		List<RenderedNoteAudio> batchNow = new ArrayList<>();
		List<RenderedNoteAudio> perNote = new ArrayList<>();
		try {
			if (melodic) {
				destinations = gatherMelodic(elements, offset, sceneContext, audioContext);
			} else {
				long futureCutoff = (long) endFrame + frameCount;
				for (PatternElement element : elements) {
					if (sceneContext.frameForPosition(offset + element.getPosition()) < futureCutoff) {
						destinations.addAll(
								element.getNoteDestinations(false, offset, sceneContext, audioContext));
					}
				}
			}
			gatherNanos.addAndGet(System.nanoTime() - genStart);

			for (RenderedNoteAudio note : destinations) {
				int noteStart = note.getOffset();
				if (note.getExpectedFrameCount() > 0) {
					int noteEstimatedEnd = noteStart + note.getExpectedFrameCount();
					if (noteEstimatedEnd <= startFrame || noteStart >= endFrame) continue;
				} else if (noteStart >= endFrame) {
					continue;
				}
				// Continuing notes are batched too; see the class javadoc for why.
				if (note.getBatchedInputs() != null) {
					batchNow.add(note);
				} else {
					perNote.add(note);
				}
			}

			if (!batchNow.isEmpty()) {
				dispatchBatched(batchNow, startFrame, frameCount, destination);
			}
			if (!perNote.isEmpty()) {
				fallbackCount.incrementAndGet();
				renderNotes(sceneContext, perNote, startFrame, frameCount, cache);
			}
		} finally {
			if (transientDestinations) {
				destinations.forEach(RenderedNoteAudio::destroy);
			}
		}
	}

	/**
	 * Dispatches the batched melodic-SSS path for the given notes (all of which
	 * carry a {@link BatchedNoteInputs} record), splitting the render range into
	 * {@link #MAX_WINDOW}-bounded sub-windows so the compiled kernel size stays
	 * bounded regardless of {@code frameCount}. Each sub-window renders the notes
	 * overlapping it via {@link #dispatchWindow}; a note spanning a sub-window
	 * boundary is continued in the next sub-window from its advancing sampling
	 * offset.
	 *
	 * @param notes       the notes to render (size {@code >= 1})
	 * @param startFrame  the tick's absolute start frame
	 * @param frameCount  the tick's frame count (the full output window width)
	 * @param destination the per-tick destination buffer to accumulate into
	 */
	private void dispatchBatched(List<RenderedNoteAudio> notes, int startFrame,
								 int frameCount, PackedCollection destination) {
		for (int ws = 0; ws < frameCount; ws += MAX_WINDOW) {
			int subWidth = Math.min(MAX_WINDOW, frameCount - ws);
			int subStart = startFrame + ws;
			int subEnd = subStart + subWidth;

			List<RenderedNoteAudio> sub = new ArrayList<>();
			for (RenderedNoteAudio note : notes) {
				int noteStart = note.getOffset();
				if (note.getExpectedFrameCount() > 0) {
					int noteEnd = noteStart + note.getExpectedFrameCount();
					if (noteEnd <= subStart || noteStart >= subEnd) continue;
				} else if (noteStart >= subEnd) {
					continue;
				}
				sub.add(note);
			}
			// Each dispatch holds at most maxBucket() notes; a denser sub-window is
			// split into chunks whose outputs accumulate into the same slice.
			for (int from = 0; from < sub.size(); from += maxBucket()) {
				int to = Math.min(sub.size(), from + maxBucket());
				// Stop between dispatches when the render-ahead producer is stopped, so shutdown
				// is bounded by one fused kernel rather than the whole tick's batched render.
				PatternRenderCancellation.requireNotCancelled(subStart);
				dispatchWindow(sub.subList(from, to), subStart, subWidth, destination, ws);
			}
		}
	}

	/**
	 * Dispatches one bounded sub-window: builds the padded batch tensors for the
	 * notes overlapping {@code [windowStart, windowStart + windowWidth)}, runs the
	 * fused melodic-SSS kernel sized to this window, and accumulates the placed,
	 * summed output into {@code destination} starting at {@code destBaseOffset}.
	 *
	 * <p>Each invocation runs exactly one fused kernel and is therefore one
	 * batched dispatch, so {@link #batchedDispatchCount} is incremented here.
	 * A single {@link #dispatchBatched} call can drive several invocations — one
	 * per sub-window, and one per chunk when a sub-window exceeds
	 * {@link #maxBucket()} notes — and each is counted independently.</p>
	 *
	 * <p>A note beginning in this window is placed at its in-window offset and read from
	 * sample 0; a note continuing from an earlier window is placed at offset 0 and read (and
	 * enveloped) from its within-note position, so output frame k maps to absolute frame
	 * {@code startFrame + k} either way. The per-note source row is sized to hold the frames
	 * this window reads: {@code samplingOffset + targetLength}.</p>
	 *
	 * <p>Compilation happens once per shape: the renderer holds the compiled kernel and its
	 * bound input buffers, so each tick writes the gathered data into those buffers and re-runs
	 * the cached kernel ({@code cp()} rereads buffer memory) without rebuilding or recompiling
	 * it. The renderer is shared JVM-wide (see {@link #rendererCache}), so its bound input
	 * buffers and output are exclusive to one dispatch at a time: {@link #dispatchOn} holds the
	 * renderer's monitor from the first buffer write through output accumulation.</p>
	 *
	 * @param notes         the notes overlapping this sub-window (size {@code >= 1})
	 * @param windowStart   the sub-window's absolute start frame
	 * @param windowWidth   the sub-window's frame count (per-note row length)
	 * @param destination   the per-tick destination buffer to accumulate into
	 * @param destBaseOffset the frame offset into {@code destination} for this sub-window
	 */
	private void dispatchWindow(List<RenderedNoteAudio> notes, int windowStart,
								int windowWidth, PackedCollection destination, int destBaseOffset) {
		batchedDispatchCount.incrementAndGet();

		int count = notes.size();
		int bucketN = bucketFor(count);
		int layers = BatchedNoteInputs.LAYERS;
		int startFrame = windowStart;
		int targetLength = windowWidth;
		int required = requiredSourceLength(notes, count, layers, startFrame, targetLength);
		int sourceLength = sourceBucketFor(required);
		boundSourceFrames.addAndGet((long) bucketN * sourceLength * layers);
		requiredSourceFrames.addAndGet((long) count * required * layers);

		// A channel is homogeneous (all melodic OR all percussion), so the first note's
		// kind classifies the whole window; percussion takes the strict-subset path.
		if (!notes.get(0).getBatchedInputs().isMelodic()) {
			dispatchWindowPercussion(notes, windowStart, windowWidth, bucketN, sourceLength,
					destination, destBaseOffset);
			return;
		}

		dispatchOn(bucketN, sourceLength, targetLength, renderer -> {
			renderer.sssDispatch(layers);

			long marshalStart = System.nanoTime();

			// The renderer's scalar buffers are rows of one contiguous store, so the whole
			// per-tick scalar set is assembled in this single column-major staging array and
			// uploaded once rather than one upload per column.
			double[] scalars = new double[renderer.getSssScalarColumns() * bucketN];

			// Finite placeholder scalars for all rows; real rows overwrite below.
			double[] layerDefaults = { PAD_DURATION, 0.3, 0.6, 1.0, 0.5, 0.5, 0.5, 0.5 };
			double[] adsrDefaults = { 0.002, 0.002, 0.5, 0.003, PAD_DURATION };
			for (int row = 0; row < bucketN; row++) {
				for (int l = 0; l < layers; l++) {
					scalars[renderer.sssRatioColumn(l) * bucketN + row] = 1.0;
					for (int p = 0; p < 8; p++) {
						scalars[renderer.sssLayerEnvColumn(l, p) * bucketN + row] = layerDefaults[p];
					}
				}
				for (int p = 0; p < 5; p++) {
					scalars[renderer.sssFilterAdsrColumn(p) * bucketN + row] = adsrDefaults[p];
					scalars[renderer.sssVolumeAdsrColumn(p) * bucketN + row] = adsrDefaults[p];
				}
			}

			// Zero the rows earlier dispatches wrote and the rows this one writes, so padded
			// rows and unwritten tails read as silence; see BatchedSourceRows.prepare.
			PackedCollection[] boundSources = renderer.prepareSssSources(count);

			// A note's scalar set is stored in this store's column order, so the whole set
			// transfers in one pass rather than one walk per envelope structure. That holds
			// only while both sides describe the same layer count.
			if (renderer.getSssNoteScalarColumns() != BatchedNoteInputs.SCALARS) {
				throw new IllegalStateException("Renderer expects "
						+ renderer.getSssNoteScalarColumns()
						+ " note-supplied scalar columns, but a note carries "
						+ BatchedNoteInputs.SCALARS);
			}

			for (int row = 0; row < count; row++) {
				BatchedNoteInputs in = notes.get(row).getBatchedInputs();
				int noteStart = notes.get(row).getOffset();
				int samplingOffset = Math.max(0, startFrame - noteStart);

				for (int l = 0; l < layers; l++) {
					int sourceStart = in.sourceStart(l, samplingOffset);
					in.writeSourceWindow(l, sourceStart, boundSources[l], row * sourceLength, sourceLength);
					scalars[renderer.sssSourceOffsetColumn(l) * bucketN + row] = sourceStart;
				}

				for (int c = 0; c < BatchedNoteInputs.SCALARS; c++) {
					scalars[c * bucketN + row] = in.getScalar(c);
				}

				scalars[renderer.sssDestOffsetColumn() * bucketN + row] =
						Math.max(0, noteStart - startFrame);
				scalars[renderer.sssSamplingOffsetColumn() * bucketN + row] = samplingOffset;
			}

			// One upload covers every bound scalar buffer, each being a row of this store.
			renderer.getSssScalars().fill(scalars);

			marshalNanos.addAndGet(System.nanoTime() - marshalStart);

			// The compiled kernel rereads the bound buffers; the renderer re-runs it into its
			// window at the pipeline boundary and the window accumulates into the destination.
			long evalStart = System.nanoTime();
			accumulateBatchedOutput(renderer.requestSssWindow(layers),
					destination, destBaseOffset, targetLength);
			evalNanos.addAndGet(System.nanoTime() - evalStart);
		});
	}

	/**
	 * Dispatches one bounded sub-window of percussion notes — the strict subset of
	 * {@link #dispatchWindow}. Percussion notes carry no per-layer envelope and no
	 * filter envelope, and a volume envelope only on the wet voicing, so this path
	 * marshals only per-layer sources, pitch ratios, destination/sampling offsets,
	 * and (when wet) the volume ADSR scalars into the renderer's percussion buffers,
	 * then runs the fused percussion kernel sized to this window and accumulates the
	 * placed, summed output into {@code destination}.
	 *
	 * @param notes          the notes overlapping this sub-window (size {@code >= 1})
	 * @param windowStart    the sub-window's absolute start frame
	 * @param windowWidth    the sub-window's frame count (per-note row length)
	 * @param bucketN        the note-count bucket of the dispatch (see {@link #bucketFor(int)})
	 * @param sourceLength   the per-note source length of the dispatch (see {@link #sourceBucketFor(int)})
	 * @param destination    the per-tick destination buffer to accumulate into
	 * @param destBaseOffset the frame offset into {@code destination} for this sub-window
	 */
	private void dispatchWindowPercussion(List<RenderedNoteAudio> notes, int windowStart,
										  int windowWidth, int bucketN, int sourceLength,
										  PackedCollection destination, int destBaseOffset) {
		int count = notes.size();
		int layers = BatchedNoteInputs.LAYERS;
		int startFrame = windowStart;
		int targetLength = windowWidth;
		boolean wet = notes.get(0).getBatchedInputs().isWet();

		// The renderer is JVM-shared (see rendererCache), so its bound input buffers
		// and output are exclusive to one dispatch at a time: dispatchOn holds the
		// renderer's monitor from the first buffer write through output accumulation.
		dispatchOn(bucketN, sourceLength, targetLength, renderer -> {
			renderer.percDispatch(layers, wet);

			long marshalStart = System.nanoTime();

			// One column-major staging array for the whole scalar set, as in dispatchWindow.
			double[] scalars = new double[renderer.getPercScalarColumns() * bucketN];

			// Finite placeholder scalars for all rows; real rows overwrite below. The dry
			// voicing has no volume envelope, so its rows need no defaults.
			double[] adsrDefaults = { 0.002, 0.002, 0.5, 0.003, PAD_DURATION };
			for (int row = 0; row < bucketN; row++) {
				for (int l = 0; l < layers; l++) {
					scalars[renderer.percRatioColumn(l) * bucketN + row] = 1.0;
				}
				if (wet) {
					for (int p = 0; p < 5; p++) {
						scalars[renderer.percVolumeAdsrColumn(p) * bucketN + row] = adsrDefaults[p];
					}
				}
			}

			// Zero the rows earlier dispatches wrote and the rows this one writes, as for SSS.
			PackedCollection[] boundSources = renderer.preparePercSources(count);
			for (int row = 0; row < count; row++) {
				BatchedNoteInputs in = notes.get(row).getBatchedInputs();
				int noteStart = notes.get(row).getOffset();
				int samplingOffset = Math.max(0, startFrame - noteStart);

				for (int l = 0; l < layers; l++) {
					int sourceStart = in.sourceStart(l, samplingOffset);
					in.writeSourceWindow(l, sourceStart, boundSources[l], row * sourceLength, sourceLength);
					scalars[renderer.percSourceOffsetColumn(l) * bucketN + row] = sourceStart;
					scalars[renderer.percRatioColumn(l) * bucketN + row]
							= in.getScalar(BatchedNoteInputs.ratioIndex(l));
				}
				if (wet) {
					// Percussion carries no per-layer or filter envelope, so its bound store
					// is a different (shorter) column order than the note's own scalar set;
					// the two ranges it does share are mapped across explicitly.
					for (int p = 0; p < 5; p++) {
						scalars[renderer.percVolumeAdsrColumn(p) * bucketN + row]
								= in.getScalar(BatchedNoteInputs.volumeAdsrIndex(p));
					}
				}
				scalars[renderer.percDestOffsetColumn() * bucketN + row] =
						Math.max(0, noteStart - startFrame);
				scalars[renderer.percSamplingOffsetColumn() * bucketN + row] = samplingOffset;
			}

			// One upload covers every bound scalar buffer, each being a row of this store.
			renderer.getPercScalars().fill(scalars);

			marshalNanos.addAndGet(System.nanoTime() - marshalStart);

			long evalStart = System.nanoTime();
			accumulateBatchedOutput(renderer.requestPercWindow(layers, wet),
					destination, destBaseOffset, targetLength);
			evalNanos.addAndGet(System.nanoTime() - evalStart);
		});
	}

	/**
	 * Computes the per-note source-row length one dispatch needs: the most raw-source
	 * frames any note's resample reads this window. The kernel reads raw
	 * source position {@code (samplingOffset + sampleIdx) * ratio}, and each row holds the
	 * note's source only from {@link BatchedNoteInputs#sourceStart(int, int)} up to
	 * {@link BatchedNoteInputs#sourceEnd(int, int, int)}, so the length follows from the
	 * window width and the ratio, not from how far into the note the window lies. A row
	 * that held the source from frame 0 grew with every window of a long note, and each
	 * new length was another renderer shape with its own buffers and compiled kernels.
	 * Reads past a note's actual raw length land in the cleared (zero) tail of the row.
	 * The dispatch rounds the result up by {@link #sourceBucketFor(int)} so kernels are shared
	 * across similar windows.
	 *
	 * @param notes        the notes being dispatched
	 * @param count        the number of real (non-padded) notes
	 * @param layers       the source layers per note
	 * @param startFrame   the window's absolute start frame
	 * @param targetLength the per-note row length (window width)
	 * @return the most raw frames any note of the dispatch reads, before rounding
	 */
	private static int requiredSourceLength(List<RenderedNoteAudio> notes, int count, int layers,
											int startFrame, int targetLength) {
		int required = targetLength + 1;
		for (int row = 0; row < count; row++) {
			int samplingOffset = Math.max(0, startFrame - notes.get(row).getOffset());
			BatchedNoteInputs in = notes.get(row).getBatchedInputs();
			for (int l = 0; l < layers; l++) {
				int read = in.sourceEnd(l, samplingOffset, targetLength) - in.sourceStart(l, samplingOffset);
				required = Math.max(required, read);
			}
		}
		return required;
	}


	/**
	 * Gathers and memoizes the melodic destinations for the given elements.
	 *
	 * <p>Melodic note sources are stable raw sample references (the gather uses
	 * {@code wave.getChannelData} directly, with no per-gather copy), so the gathered
	 * destinations are safe to memoize across ticks within a cache epoch — removing
	 * the dominant per-buffer gather cost on the dense melodic channels. The cache is
	 * discarded when the cache epoch advances (genome/arrangement swap), the same
	 * staleness contract as the note-audio cache; {@link #clearGatherCache()} releases
	 * the per-note offset arguments it owns as it does so.</p>
	 *
	 * <p>Package-private so tests can populate the gather cache without a full render
	 * dispatch and then verify its teardown.</p>
	 *
	 * @param elements     the elements to gather
	 * @param offset       the repetition measure offset
	 * @param sceneContext the scene context
	 * @param audioContext the note audio context (supplies the voicing and channel)
	 * @return the flattened melodic destinations
	 */
	List<RenderedNoteAudio> gatherMelodic(List<PatternElement> elements, double offset,
										  AudioSceneContext sceneContext,
										  NoteAudioContext audioContext) {
		int epoch = PatternLayerManager.currentCacheEpoch();
		if (epoch != gatherEpoch) {
			clearGatherCache();
			gatherEpoch = epoch;
		}
		ChannelInfo.Voicing voicing = audioContext.getVoicing();
		ChannelInfo.StereoChannel channel = audioContext.getAudioChannel();
		return elements.stream()
				.map(e -> gatherCache.computeIfAbsent(
						new GatherKey(e, offset, voicing, channel),
						k -> e.getNoteDestinations(true, offset, sceneContext, audioContext)))
				.flatMap(List::stream)
				.toList();
	}

	/**
	 * Releases the memoized melodic gathers, destroying the per-note offset arguments
	 * they own before dropping the entries.
	 *
	 * <p>Each memoized {@link RenderedNoteAudio} owns a single-element offset-argument
	 * {@link PackedCollection}; nothing else references it, so without this release it
	 * would survive until the renderer is garbage collected, recreating across scene
	 * churn the retention the teardown path exists to prevent. The notes' batched
	 * sources are stable raw sample references the notes do not own and are left
	 * untouched (see {@link RenderedNoteAudio#destroy()}).</p>
	 *
	 * <p>Package-private so the owning {@link PatternLayerManager} can release the
	 * memoized gathers when it detaches its layer hierarchy (a {@code refresh()} or
	 * {@code setExplicitElements()}), which drops the {@link PatternElement} instances
	 * these entries are keyed by without advancing the cache epoch.</p>
	 */
	void clearGatherCache() {
		gatherCache.values().forEach(notes -> notes.forEach(RenderedNoteAudio::destroy));
		gatherCache.clear();
	}

	/**
	 * Returns the number of memoized melodic gather entries. Package-private so tests
	 * can verify that {@link #destroy()} and an epoch advance release them, without
	 * widening the public surface.
	 *
	 * @return the number of entries in the melodic gather cache
	 */
	int gatherCacheSize() {
		return gatherCache.size();
	}

	/**
	 * Returns the number of compiled renderers currently held in the JVM-wide
	 * {@link #rendererCache}. Package-private so tests can verify that
	 * {@link #clearCompiledRenderers()} releases them, without widening the public
	 * surface.
	 *
	 * @return the number of entries in the compiled-renderer cache
	 */
	static int compiledRendererCount() {
		return rendererCache.size();
	}

	/**
	 * Releases the native memory this renderer owns by clearing its melodic gather
	 * cache (see {@link #clearGatherCache()}). The JVM-wide compiled-renderer cache
	 * ({@link #rendererCache}) is deliberately not torn down here: it is shared across
	 * every pattern, scene, and genome and outlives any single renderer. Idempotent: a
	 * repeated call finds an empty cache.
	 */
	@Override
	public void destroy() {
		clearGatherCache();
	}
}
