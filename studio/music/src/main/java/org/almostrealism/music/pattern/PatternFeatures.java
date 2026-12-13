package org.almostrealism.music.pattern;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.concurrent.Delivery;
import io.almostrealism.relation.Producer;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.CodeFeatures;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.music.arrange.AudioSceneContext;
import org.almostrealism.audio.filter.AudioProcessingUtils;
import org.almostrealism.music.notes.NoteAudioContext;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperatorPoolExhaustedException;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.io.DistributionMetric;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

/**
 * Interface providing core pattern rendering functionality.
 *
 * <p>{@code PatternFeatures} defines the {@link #render} method that is the heart
 * of the pattern audio generation system. This method converts pattern elements
 * into audio and sums them to a destination buffer.</p>
 *
 * <h2>Render Path</h2>
 *
 * <p>Each {@link RenderedNoteAudio} carries a producer factory that creates
 * frame-count-specific producers via {@link RenderedNoteAudio#getProducer(int)}.
 * The caller sets the start frame offset in the note's {@code offsetArg} before
 * evaluation. This is the single render path for both offline and real-time modes.</p>
 *
 * <h2>Optimizations</h2>
 * <ul>
 *   <li><strong>Pre-filtering:</strong> Notes with a known {@code expectedFrameCount}
 *       are skipped before the expensive {@code evaluate()} call if they do not
 *       overlap with the target frame range.</li>
 *   <li><strong>Caching:</strong> When a {@link NoteAudioCache} is provided, evaluated
 *       note audio is cached and reused across consecutive buffer ticks. Notes that
 *       span multiple buffers are evaluated only once.</li>
 *   <li><strong>Signature independence:</strong> The computation signature is independent
 *       of the start frame position (the offset is a runtime data argument), so the
 *       compiled kernel is reused across different frame positions.</li>
 * </ul>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see PatternElement#getNoteDestinations
 * @see RenderedNoteAudio
 * @see PatternLayerManager#sum
 * @see AudioProcessingUtils#getSum()
 * @see NoteAudioCache
 *
 * @author Michael Murray
 */
public interface PatternFeatures extends CodeFeatures {
	/** Distribution metric tracking the sizes of rendered pattern audio segments. */
	DistributionMetric sizes = CellFeatures.console.distribution("patternSizes");

	/**
	 * Maximum number of consecutive note-evaluation failures tolerated by
	 * {@link #renderPerNote} before it aborts the render with an
	 * {@link IllegalStateException}. Beyond this threshold every additional
	 * attempt is wasted work and the warning stream drowns useful diagnostics.
	 */
	int MAX_CONSECUTIVE_NOTE_FAILURES = 5;

	/**
	 * Renders pattern elements to a destination buffer for a specific frame range.
	 *
	 * <p>Dispatches to one of two rendering paths based on the
	 * {@link PatternLayerManager#enableBatched} feature flag
	 * ({@code AR_PATTERN_BATCHED}):</p>
	 * <ul>
	 *   <li><strong>Batched path</strong> (flag on, default): the integration via
	 *       {@link BatchedPatternLayerRenderer#render}. Per-tick gathers notes
	 *       into bucket-N tensors and dispatches through
	 *       {@link org.almostrealism.audio.BatchedPatternRenderer}. Non-batchable
	 *       note shapes and continuing notes fall back to the per-note path by
	 *       design.</li>
	 *   <li><strong>Per-note path</strong> (flag off): the legacy
	 *       sequential per-note dispatch via {@link #renderPerNote}. One
	 *       {@code evaluate()} per note; the existing acoustic baseline.</li>
	 * </ul>
	 *
	 * <p>See {@link #renderPerNote} for the per-note rendering semantics.</p>
	 *
	 * @param sceneContext scene context containing destination buffer
	 * @param audioContext note audio context
	 * @param elements elements to render
	 * @param melodic whether to use melodic or percussive rendering
	 * @param offset measure offset for pattern positioning
	 * @param startFrame starting frame of the target range (absolute position)
	 * @param frameCount number of frames in the target range
	 * @param cache optional cache for evaluated note audio (may be null)
	 */
	default void render(AudioSceneContext sceneContext, NoteAudioContext audioContext,
						List<PatternElement> elements, boolean melodic, double offset,
						int startFrame, int frameCount, NoteAudioCache cache) {
		if (PatternLayerManager.enableBatched) {
			BatchedPatternLayerRenderer batchedRenderer = getBatchedLayerRenderer();
			if (batchedRenderer != null) {
				batchedRenderer.render(sceneContext, audioContext, elements,
						melodic, offset, startFrame, frameCount, cache);
				return;
			}
		}

		renderPerNote(sceneContext, audioContext, elements, melodic, offset,
				startFrame, frameCount, cache);
	}

	/**
	 * Returns the {@link BatchedPatternLayerRenderer} associated with this
	 * features instance, or {@code null} when no batched dispatch site is
	 * available.
	 *
	 * <p>Implementations that participate in the batched rendering path
	 * (currently {@link PatternLayerManager}) return their per-pattern bucket
	 * cache so the {@code AR_PATTERN_BATCHED} flag can route through it. The
	 * default implementation returns {@code null}, which keeps the
	 * per-note path active for arbitrary {@link PatternFeatures} usages outside
	 * the production pattern-layer pipeline.</p>
	 *
	 * @return the batched renderer for this features instance, or {@code null}
	 *         if the per-note path should be used
	 */
	default BatchedPatternLayerRenderer getBatchedLayerRenderer() {
		return null;
	}

	/**
	 * Evaluates a batched render output producer and accumulates it into the
	 * destination buffer. This is the pipeline boundary where the batched pattern
	 * dispatch built by {@link BatchedPatternLayerRenderer} is materialized — kept
	 * here so the batched path shares the per-note path's evaluate boundary.
	 *
	 * @param output      the placed, summed window producer of shape {@code [frameCount]}
	 * @param destination the per-tick destination buffer to accumulate into
	 * @param frameCount  the number of frames in the output window
	 */
	default void accumulateBatchedOutput(Producer<PackedCollection> output,
										 PackedCollection destination, int frameCount) {
		accumulateBatchedOutput(output, destination, 0, frameCount);
	}

	/**
	 * Evaluates a batched render output producer and accumulates it into the
	 * destination buffer starting at {@code destOffset}. Used by the dispatch when a
	 * large render window is split into bounded sub-windows that each accumulate into
	 * their slice of the destination.
	 *
	 * @param output      the placed, summed window producer of shape {@code [frameCount]}
	 * @param destination the per-tick destination buffer to accumulate into
	 * @param destOffset  the frame offset into {@code destination} to accumulate at
	 * @param frameCount  the number of frames in the output window
	 */
	default void accumulateBatchedOutput(Producer<PackedCollection> output,
										 PackedCollection destination, int destOffset, int frameCount) {
		accumulateBatchedOutput(output.get().evaluate(), destination, destOffset, frameCount);
	}

	/**
	 * Accumulates an already-evaluated batched render window into the destination
	 * buffer starting at {@code destOffset}. This is the boundary used by the
	 * compile-once dispatch, which re-evaluates its cached kernel to a
	 * {@link PackedCollection} and accumulates it directly (no per-tick producer
	 * compilation).
	 *
	 * @param output      the placed, summed window of shape {@code [frameCount]}
	 * @param destination the per-tick destination buffer to accumulate into
	 * @param destOffset  the frame offset into {@code destination} to accumulate at
	 * @param frameCount  the number of frames in the output window
	 */
	default void accumulateBatchedOutput(PackedCollection output,
										 PackedCollection destination, int destOffset, int frameCount) {
		AudioProcessingUtils.getSum().sum(
				destination.range(new TraversalPolicy(frameCount), destOffset), output);
	}

	/**
	 * Accumulates a batched window, as the renderer that dispatched it delivered it, into the
	 * destination at {@code destOffset}. The window is what a compile-once batched dispatch wrote
	 * into the buffer its renderer owns, requested at the pipeline boundary through
	 * {@link org.almostrealism.audio.BatchedPatternRenderer#requestSssWindow(int)} or
	 * {@link org.almostrealism.audio.BatchedPatternRenderer#requestPercWindow(int, boolean)}, so the
	 * compiled kernel is reused each tick without per-tick recompilation.
	 *
	 * <p>The accumulation is chained on the window's completion rather than issued after the
	 * dispatch has completed, and this method waits once, for the accumulation, before it returns:
	 * the destination holds the window when this method returns, and the renderer may write its
	 * window again with its next dispatch. Under a batching backend (Metal) a wait commits the open
	 * command buffer and blocks until the GPU has run it, so waiting for the dispatch and then for
	 * the accumulation cost two GPU round trips per window where one suffices.</p>
	 *
	 * @param window      the delivered {@code [frameCount]} window and the completion of its dispatch
	 * @param destination the per-tick destination buffer to accumulate into
	 * @param destOffset  the frame offset into {@code destination} to accumulate at
	 * @param frameCount  the number of frames in the output window
	 */
	default void accumulateBatchedOutput(Delivery<PackedCollection> window,
										 PackedCollection destination, int destOffset, int frameCount) {
		Semaphore accumulated = AudioProcessingUtils.getSum().sum(
				destination.range(new TraversalPolicy(frameCount), destOffset),
				window.awaitValue(), window.getCompletion());
		if (accumulated != null) accumulated.waitFor();
	}

	/**
	 * Renders pattern elements using the legacy per-note dispatch path.
	 *
	 * <p>This is the original rendering implementation shared by both offline and
	 * real-time modes. For each element, it:</p>
	 * <ol>
	 *   <li>Creates {@link RenderedNoteAudio} instances via
	 *       {@link PatternElement#getNoteDestinations}</li>
	 *   <li>Pre-filters notes by {@code expectedFrameCount} to skip notes that
	 *       cannot overlap the frame range (avoids expensive {@code evaluate()})</li>
	 *   <li>Checks the {@link NoteAudioCache} for previously evaluated audio</li>
	 *   <li>Evaluates the note via {@link RenderedNoteAudio#getProducer(int)} for
	 *       the overlap frame count</li>
	 *   <li>Computes the overlap region and sums audio to the destination buffer</li>
	 * </ol>
	 *
	 * <h3>Offset Calculations</h3>
	 * <ul>
	 *   <li><strong>noteStart</strong>: The absolute frame position where the note begins</li>
	 *   <li><strong>overlapStart</strong>: {@code max(noteStart, startFrame)}</li>
	 *   <li><strong>sourceOffset</strong>: {@code overlapStart - noteStart} (frames into note audio)</li>
	 *   <li><strong>destOffset</strong>: {@code overlapStart - startFrame} (position in destination)</li>
	 * </ul>
	 *
	 * <p>The gathered notes are freshly created on every tick (this path has no gather
	 * memoization), so each owns a single-element offset-argument {@link PackedCollection}
	 * that nothing else references once the dispatch returns. They are
	 * {@link RenderedNoteAudio#destroy() destroyed} in a {@code finally} after rendering so
	 * long-running per-note rendering does not accumulate native allocations until GC. The
	 * cached note audio is a separate copy owned by the {@link NoteAudioCache}, so releasing
	 * the notes does not disturb it.</p>
	 *
	 * @param sceneContext scene context containing destination buffer
	 * @param audioContext note audio context
	 * @param elements elements to render
	 * @param melodic whether to use melodic or percussive rendering
	 * @param offset measure offset for pattern positioning
	 * @param startFrame starting frame of the target range (absolute position)
	 * @param frameCount number of frames in the target range
	 * @param cache optional cache for evaluated note audio (may be null)
	 */
	default void renderPerNote(AudioSceneContext sceneContext, NoteAudioContext audioContext,
							   List<PatternElement> elements, boolean melodic, double offset,
							   int startFrame, int frameCount, NoteAudioCache cache) {
		List<RenderedNoteAudio> notes = new ArrayList<>();
		try {
			for (PatternElement element : elements) {
				notes.addAll(element.getNoteDestinations(melodic, offset, sceneContext, audioContext));
			}
			renderNotes(sceneContext, notes, startFrame, frameCount, cache);
		} finally {
			notes.forEach(RenderedNoteAudio::destroy);
		}
	}

	/**
	 * Renders a specific list of {@link RenderedNoteAudio} into the scene destination via the
	 * per-note dispatch path. Shared by {@link #renderPerNote} (which gathers every element's
	 * notes) and the batched dispatch site (which passes only the notes it cannot batch — those
	 * not of a batchable shape, or continuing from an earlier window), so those notes render
	 * per-note without falling the whole window back. The per-note body below is unchanged from
	 * the original {@code renderPerNote} loop.
	 *
	 * <p>A {@link PatternRenderCancellation} bound to the rendering thread cancels the render: no
	 * further note is evaluated once the cancellation is observed, and the request stays set so the
	 * canceller still observes it. Polling the signal (rather than letting an evaluation fail) is
	 * what reliably stops the loop &mdash; an evaluation does not reliably fail when cancelled, since
	 * a wait it abandons can return without the work having completed, so neither the per-note
	 * failure handling nor the consecutive-failure bound would stop the loop, and a cancelled render
	 * (a timed-out caller, a stopped render-ahead thread) would keep dispatching every remaining note
	 * against the work that follows it.</p>
	 *
	 * <p>When a cache is available, a note it does not yet hold is evaluated in full, so the following
	 * buffer ticks find it there. Every note is evaluated through {@code getProducer(-1)} (a frame
	 * count of zero or less signals a null offset to the factory), so all notes share one compilation
	 * signature regardless of their duration rather than each note's expected frame count becoming a
	 * structural parameter that compiles anew. The evaluated audio is copied into a fresh standalone
	 * {@link PackedCollection}, which neither allocates from the {@link Heap} arena nor registers with
	 * the active stage, so it survives the stage pop that frees the per-evaluation intermediates,
	 * including the evaluated result itself. The cache owns that copy and destroys it on eviction;
	 * copying rather than detaching the evaluated result avoids any chance of a double free between
	 * the cache and the stage.</p>
	 *
	 * <p>The additions into the destination are chained rather than waited for one at a time: each
	 * is ordered after the one before it, and the render waits once for the last, before it returns
	 * (or, when it is cancelled, before the cancellation propagates), so the destination holds every
	 * note when this method returns, exactly as it did when each addition was waited for. Under a
	 * batching backend (Metal) every wait commits the open command buffer and blocks until the GPU
	 * has run it, and a window typically overlaps several cached notes, so waiting for each addition
	 * made each one a GPU round trip. An addition whose source is released when a {@link Heap} stage
	 * ends (a note evaluated without a cache) still completes within that stage, since the arena
	 * memory it reads may be reused as soon as the stage is popped.</p>
	 *
	 * @param sceneContext scene context containing the destination buffer
	 * @param notes        the notes to render
	 * @param startFrame   starting frame of the target range (absolute position)
	 * @param frameCount   number of frames in the target range
	 * @param cache        optional cache for evaluated note audio (may be null)
	 * @throws CancellationException if the rendering thread's bound cancellation signal is cancelled
	 */
	default void renderNotes(AudioSceneContext sceneContext, List<RenderedNoteAudio> notes,
							 int startFrame, int frameCount, NoteAudioCache cache) {
		PackedCollection destination = sceneContext.getDestination();
		if (destination == null) {
			throw new IllegalArgumentException("Destination buffer is null");
		}

		int endFrame = startFrame + frameCount;
		int consecutiveFailures = 0;
		Semaphore[] pending = { null };

		try {
			for (RenderedNoteAudio note : notes) {
				int noteStart = note.getOffset();

				// The signal is only read, so the canceller still observes its request
				PatternRenderCancellation.requireNotCancelled(noteStart);

				// Pre-filter: skip notes that cannot overlap the frame range
				if (note.getExpectedFrameCount() > 0) {
					int noteEstimatedEnd = noteStart + note.getExpectedFrameCount();
					if (noteEstimatedEnd <= startFrame || noteStart >= endFrame) {
						continue;
					}
				} else if (noteStart >= endFrame) {
					continue;
				}

				// Check cache first (fastest path for real-time rendering)
				PackedCollection audio = (cache != null)
						? cache.get(noteStart, note.getCacheIdentity()) : null;

				if (audio != null) {
					pending[0] = sumToDestination(destination, audio, noteStart, startFrame,
							endFrame, frameCount, pending[0]);
					consecutiveFailures = 0;
					continue;
				}

				if (cache != null) {
					try {
						PackedCollection[] fullResult = {null};
						Heap.stage(() -> {
							Producer<PackedCollection> fullProducer = note.getProducer(-1);
							PackedCollection evaluated = traverse(1, fullProducer).get().evaluate();
							if (evaluated != null) {
								fullResult[0] = new PackedCollection(evaluated.getShape());
								fullResult[0].setFrom(0, evaluated);
								cache.put(noteStart, note.getCacheIdentity(), fullResult[0]);
							}
						});

						if (fullResult[0] != null) {
							pending[0] = sumToDestination(destination, fullResult[0], noteStart,
									startFrame, endFrame, frameCount, pending[0]);
						}

						consecutiveFailures = 0;
					} catch (Exception e) {
						consecutiveFailures++;
						handleNoteEvaluationFailure(noteStart, consecutiveFailures, e);
					}
				} else {
					if (note.getExpectedFrameCount() <= 0
							&& endFrame - noteStart <= 0) {
						continue;
					}

					try {
						Heap.stage(() -> {
							Producer<PackedCollection> producer = note.getProducer(-1);
							PackedCollection evalResult = traverse(1, producer).get().evaluate();
							if (evalResult != null) {
								// The stage releases evalResult when it ends, so its addition completes within it
								awaitSummation(sumToDestination(destination, evalResult, noteStart,
										startFrame, endFrame, frameCount, pending[0]));
								pending[0] = null;
							}
						});
						consecutiveFailures = 0;
					} catch (Exception e) {
						consecutiveFailures++;
						handleNoteEvaluationFailure(noteStart, consecutiveFailures, e);
					}
				}
			}
		} finally {
			awaitSummation(pending[0]);
		}
	}

	/**
	 * Waits for chained additions into a destination to complete. A failed addition is reported
	 * and does not abort the render, as each note's summation always has been.
	 *
	 * @param summation the completion of the last chained addition, or {@code null} if none is
	 *                  outstanding
	 */
	private void awaitSummation(Semaphore summation) {
		if (summation == null) return;

		try {
			summation.waitForUninterruptibly();
		} catch (RuntimeException e) {
			warn("Note summation failed: " + e.getMessage());
		}
	}

	/**
	 * Reacts to a single failed note evaluation. Logs the failure as a warning,
	 * and escalates to {@link IllegalStateException} when the failure is either
	 * (a) an exhaustion-class condition — any {@link OperatorPoolExhaustedException}
	 * in the cause chain — or (b) the
	 * {@value #MAX_CONSECUTIVE_NOTE_FAILURES}<sup>th</sup> consecutive failure
	 * since the most recent successful evaluation. Either condition indicates
	 * that further attempts are guaranteed to fail and the render must stop
	 * promptly with a single, diagnosable exception instead of thousands of
	 * warnings.
	 *
	 * @param noteStart           the frame offset of the note that failed
	 * @param consecutiveFailures running count of failures since the last success
	 * @param cause               the exception thrown by the evaluation
	 */
	private void handleNoteEvaluationFailure(int noteStart, int consecutiveFailures,
											 Exception cause) {
		warn("Note evaluation failed at frame " + noteStart + ": " + cause.getMessage());

		if (OperatorPoolExhaustedException.causeOf(cause).isPresent()) {
			throw new IllegalStateException(
					"Pattern rendering aborted at frame " + noteStart
							+ " — runtime native-lib template class pool exhausted"
							+ " (consecutiveFailures=" + consecutiveFailures
							+ ", causeClass=" + cause.getClass().getName() + ")",
					cause);
		}

		if (consecutiveFailures >= MAX_CONSECUTIVE_NOTE_FAILURES) {
			throw new IllegalStateException(
					"Pattern rendering aborted at frame " + noteStart
							+ " after " + consecutiveFailures
							+ " consecutive note-evaluation failures"
							+ " (causeClass=" + cause.getClass().getName() + ")",
					cause);
		}
	}

	/**
	 * Adds cached or fully-evaluated note audio to the destination buffer, over the overlap
	 * between the note and the target frame range, ordered after {@code dependsOn}. The addition
	 * is issued and not waited for: the caller waits for the returned completion, or chains the
	 * next addition into the destination on it.
	 *
	 * @param destination buffer to sum audio into
	 * @param audio the fully-evaluated note audio
	 * @param noteStart absolute frame position where the note begins
	 * @param startFrame starting frame of the target range
	 * @param endFrame ending frame of the target range (exclusive)
	 * @param frameCount length of the target range ({@code endFrame - startFrame})
	 * @param dependsOn completion of the earlier additions into the destination, or {@code null}
	 * @return the completion of every addition issued so far: that of this one, or
	 *         {@code dependsOn} when the note does not overlap the range or could not be added
	 */
	private Semaphore sumToDestination(PackedCollection destination, PackedCollection audio,
									   int noteStart, int startFrame, int endFrame, int frameCount,
									   Semaphore dependsOn) {
		int noteLength = audio.getShape().getCount();
		int noteAbsoluteEnd = noteStart + noteLength;

		if (noteAbsoluteEnd <= startFrame || noteStart >= endFrame) return dependsOn;

		int overlapStart = Math.max(noteStart, startFrame);
		int overlapEnd = Math.min(noteAbsoluteEnd, endFrame);
		int overlapLength = overlapEnd - overlapStart;

		if (overlapLength <= 0) return dependsOn;

		int sourceOffset = overlapStart - noteStart;
		int destOffset = overlapStart - startFrame;

		if (sourceOffset < 0 || sourceOffset + overlapLength > noteLength) return dependsOn;
		if (destOffset < 0 || destOffset + overlapLength > frameCount) return dependsOn;

		try {
			TraversalPolicy shape = shape(overlapLength);
			sizes.addEntry(overlapLength);
			return AudioProcessingUtils.getSum().sum(
					destination.range(shape, destOffset),
					audio.range(shape, sourceOffset), dependsOn);
		} catch (Exception e) {
			warn("Note summation failed at offset " + sourceOffset + ": " + e.getMessage());
			return dependsOn;
		}
	}
}
