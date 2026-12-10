/*
 * Copyright 2024 Michael Murray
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

import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.music.arrange.AudioSceneContext;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.music.midi.MidiNoteEvent;
import org.almostrealism.music.notes.NoteAudioContext;
import org.almostrealism.music.notes.PatternNote;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Defines how melodic pattern elements traverse the current musical scale.
 *
 * <p>{@code ScaleTraversalStrategy} determines how notes within a {@link PatternElement}
 * are mapped to pitches in the current scale. This is critical for melodic (pitched)
 * patterns as opposed to percussive (unpitched) patterns.</p>
 *
 * <h2>Strategies</h2>
 *
 * <ul>
 *   <li><strong>CHORD</strong>: All scale positions play simultaneously as a chord.
 *       Each scale position from {@link PatternElement#getScalePositions()} selects
 *       a different key from the current scale, and all notes trigger at the same time.</li>
 *   <li><strong>SEQUENCE</strong>: Scale positions are traversed sequentially across
 *       repetitions. For repeating elements, each repetition plays the next scale position
 *       in sequence, creating arpeggios or melodic runs.</li>
 * </ul>
 *
 * <h2>Note Destination Generation</h2>
 *
 * <p>The primary method {@link #getNoteDestinations} converts a pattern element into
 * renderable note audio by:</p>
 * <ol>
 *   <li>Iterating through each repetition of the element</li>
 *   <li>Looking up the scale at the current position via {@code context.getScaleForPosition()}</li>
 *   <li>Applying automation levels from the element's parameters</li>
 *   <li>Selecting keys based on scale positions and the traversal strategy</li>
 *   <li>Computing frame offsets via {@code context.frameForPosition()}</li>
 * </ol>
 *
 * <h2>Frame Position Computation</h2>
 *
 * <p><strong>Critical for real-time:</strong> This enum uses {@code context.frameForPosition()}
 * and {@code context.getFrameForPosition()} to compute absolute frame offsets. For real-time
 * rendering with buffer-relative positions, the context must translate measure positions
 * to offsets within the current buffer, not the full arrangement.</p>
 *
 * <h2>Non-Melodic Handling</h2>
 *
 * <p>For non-melodic (percussive) elements, only the first key from the scale is used.
 * Multiple scale positions on such an element are legitimate (a layer's scale traversal
 * depth applies to every element it generates, melodic or not), so the extra positions are
 * ignored and a warning is logged only the first time it happens in the process. A live
 * render traverses every element on every buffer, so warning each time would flood the
 * log.</p>
 *
 * @see PatternElement
 * @see RenderedNoteAudio
 * @see AudioSceneContext#frameForPosition(double)
 *
 * @author Michael Murray
 */
public enum ScaleTraversalStrategy implements CodeFeatures, ConsoleFeatures {
	/** All scale positions play simultaneously as a chord at each element position. */
	CHORD,
	/** Scale positions are traversed sequentially across element repetitions. */
	SEQUENCE;

	/**
	 * Whether the multiple-scale-position warning for non-melodic material has been logged.
	 * Shared by every strategy, so the warning appears once per process.
	 */
	private static final AtomicBoolean nonMelodicPositionsReported = new AtomicBoolean();

	/**
	 * Converts a pattern element into a list of renderable note audio destinations.
	 *
	 * @param element      the pattern element to render
	 * @param melodic      whether the pattern is melodic
	 * @param offset       the measure offset for this pattern repetition
	 * @param context      the audio scene context
	 * @param audioContext the note audio context
	 * @return list of rendered note audio destinations
	 */
	public List<RenderedNoteAudio> getNoteDestinations(PatternElement element,
													   boolean melodic, double offset,
													   AudioSceneContext context,
													   NoteAudioContext audioContext) {
		List<RenderedNoteAudio> destinations = new ArrayList<>();
		gatherNoteDestinations(element, melodic, offset, context, audioContext, destinations);
		return destinations;
	}

	/**
	 * Appends the renderable note audio destinations of a pattern element to
	 * {@code destinations}.
	 *
	 * <p>Each gathered note owns a native offset argument, so a gather that fails
	 * partway must not strand the notes it already created: they are unreachable
	 * by any caller once the exception propagates. On failure, every note this
	 * call appended (including one whose construction was interrupted) is
	 * {@link RenderedNoteAudio#destroy() destroyed} and removed before the
	 * exception is rethrown. Entries already in {@code destinations} before the
	 * call are left untouched.</p>
	 *
	 * @param element      the pattern element to render
	 * @param melodic      whether the pattern is melodic
	 * @param offset       the measure offset for this pattern repetition
	 * @param context      the audio scene context
	 * @param audioContext the note audio context
	 * @param destinations the list the gathered notes are appended to
	 */
	void gatherNoteDestinations(PatternElement element, boolean melodic, double offset,
								AudioSceneContext context, NoteAudioContext audioContext,
								List<RenderedNoteAudio> destinations) {
		int start = destinations.size();

		try {
			appendNoteDestinations(element, melodic, offset, context, audioContext, destinations);
		} catch (RuntimeException | Error e) {
			List<RenderedNoteAudio> gathered = destinations.subList(start, destinations.size());
			gathered.forEach(RenderedNoteAudio::destroy);
			gathered.clear();
			throw e;
		}
	}

	/**
	 * Traverses the repetitions of a pattern element and appends one
	 * {@link RenderedNoteAudio} per selected key to {@code destinations}, without
	 * any failure cleanup (see {@link #gatherNoteDestinations}).
	 */
	private void appendNoteDestinations(PatternElement element, boolean melodic, double offset,
										AudioSceneContext context, NoteAudioContext audioContext,
										List<RenderedNoteAudio> destinations) {
		for (int i = 0; i < element.getRepeatCount(); i++) {
			double relativePosition = element.getPosition() + i * element.getRepeatDuration();
			double actualPosition = offset + relativePosition;
			double actualTime = context.timeForPosition(actualPosition);

			List<KeyPosition<?>> keys = new ArrayList<>();
			context.getScaleForPosition().apply(actualPosition).forEach(keys::add);

			Factor<PackedCollection> automationLevel =
					context.getAutomationLevel().apply(element.getAutomationParameters());
			Factor<PackedCollection> relativeAutomationLevel =
					time -> automationLevel.getResultant(c(actualTime).add(time));

			if (!melodic) {
				warnIfMultipleScalePositions(element);

				if (keys.isEmpty()) continue;

				ElementVoicingDetails details =
						audioContext.createVoicingDetails(melodic,
								keys.get(0), relativePosition);
				addRenderedNote(destinations, element, details,
						relativeAutomationLevel, audioContext, context, actualPosition);
			} else if (this == CHORD) {
				p: for (double p : element.getScalePositions()) {
					if (keys.isEmpty()) break;
					int keyIndex = scaleKeyIndex(p, keys.size());

					ElementVoicingDetails details =
							audioContext.createVoicingDetails(melodic,
								keys.get(keyIndex), relativePosition);
					addRenderedNote(destinations, element, details,
							relativeAutomationLevel, audioContext, context, actualPosition);

					keys.remove(keyIndex);
				}
			} else if (this == SEQUENCE) {
				if (element.getScalePositions().isEmpty() || keys.isEmpty()) break;
				double p = element.getScalePositions().get(i % element.getScalePositions().size());

				int keyIndex = scaleKeyIndex(p, keys.size());
				ElementVoicingDetails details =
						audioContext.createVoicingDetails(melodic,
								keys.get(keyIndex), relativePosition);
				addRenderedNote(destinations, element, details,
						relativeAutomationLevel, audioContext, context, actualPosition);
			} else {
				throw new UnsupportedOperationException("Unknown ScaleTraversalStrategy (" + this + ")");
			}
		}
	}

	/**
	 * Converts a pattern element's note destinations to MIDI events.
	 *
	 * <p>This mirrors the traversal logic of {@link #getNoteDestinations} but
	 * produces {@link MidiNoteEvent} objects instead of {@link RenderedNoteAudio}.
	 * Pitch is resolved from {@link KeyPosition#position()} plus
	 * {@link MidiNoteEvent#PITCH_OFFSET}. Duration is computed from the element's
	 * duration strategy, with a fallback to the repeat duration when no audio
	 * sample is available for natural duration.</p>
	 *
	 * @param element  the pattern element to convert
	 * @param melodic  whether this is melodic (pitched) content
	 * @param offset   the pattern repetition offset in measures
	 * @param context  the audio scene context for timing and scale resolution
	 * @param instrument MIDI instrument number (0-127, or 128 for drums)
	 * @return list of MIDI note events
	 */
	public List<MidiNoteEvent> toMidiEvents(PatternElement element,
											 boolean melodic, double offset,
											 AudioSceneContext context,
											 int instrument) {
		List<MidiNoteEvent> events = new ArrayList<>();
		double sampleRate = OutputLine.sampleRate;

		for (int i = 0; i < element.getRepeatCount(); i++) {
			double relativePosition = element.getPosition() + i * element.getRepeatDuration();
			double actualPosition = offset + relativePosition;

			List<KeyPosition<?>> keys = new ArrayList<>();
			context.getScaleForPosition().apply(actualPosition).forEach(keys::add);

			int velocity = resolveVelocity(element);

			if (!melodic) {
				warnIfMultipleScalePositions(element);

				long onsetTicks = framesToTicks(context.frameForPosition(actualPosition), sampleRate);
				long durationTicks = computeDurationTicks(element, context);
				int pitch = keys.isEmpty() ? 0 : resolvePitch(keys.get(0));
				events.add(new MidiNoteEvent(pitch, onsetTicks, durationTicks, velocity, instrument));
			} else if (this == CHORD) {
				for (double p : element.getScalePositions()) {
					if (keys.isEmpty()) break;
					int keyIndex = scaleKeyIndex(p, keys.size());

					long onsetTicks = framesToTicks(context.frameForPosition(actualPosition), sampleRate);
					long durationTicks = computeDurationTicks(element, context);
					int pitch = resolvePitch(keys.get(keyIndex));
					events.add(new MidiNoteEvent(pitch, onsetTicks, durationTicks, velocity, instrument));

					keys.remove(keyIndex);
				}
			} else if (this == SEQUENCE) {
				if (element.getScalePositions().isEmpty() || keys.isEmpty()) break;
				double p = element.getScalePositions().get(i % element.getScalePositions().size());

				int keyIndex = scaleKeyIndex(p, keys.size());
				long onsetTicks = framesToTicks(context.frameForPosition(actualPosition), sampleRate);
				long durationTicks = computeDurationTicks(element, context);
				int pitch = resolvePitch(keys.get(keyIndex));
				events.add(new MidiNoteEvent(pitch, onsetTicks, durationTicks, velocity, instrument));
			}
		}

		return events;
	}

	/**
	 * Logs, once per process, that a non-melodic element carries more than one scale position.
	 * Only the first key is used for such an element, so the condition does not change the
	 * output; it is reported once because a live render traverses every element on every
	 * buffer.
	 *
	 * @param element the non-melodic element being traversed
	 */
	private void warnIfMultipleScalePositions(PatternElement element) {
		if (element.getScalePositions().size() > 1
				&& nonMelodicPositionsReported.compareAndSet(false, true)) {
			warn("Multiple scale positions for non-melodic material; only the first key is used"
					+ " (further occurrences are not reported)");
		}
	}

	/**
	 * Selects the scale key index for a scale position, clamped to the last
	 * available key.
	 *
	 * <p>Scale positions are drawn from {@code [0, 1]} (see
	 * {@link ParameterizedPositionFunction#applyPositive}), so
	 * {@code (int) (position * keyCount)} evaluates to {@code keyCount} — one
	 * past the last valid index — when {@code position} is exactly {@code 1.0}.
	 * Clamping to {@code keyCount - 1} maps that boundary position to the final
	 * key instead of producing an out-of-bounds index. Both the audio
	 * ({@link #getNoteDestinations}) and MIDI ({@link #toMidiEvents}) traversals
	 * share this so their key selection cannot diverge.</p>
	 *
	 * @param position the scale position, expected within {@code [0, 1]}
	 * @param keyCount the number of keys currently available for selection;
	 *                 must be positive
	 * @return the selected key index, within {@code [0, keyCount - 1]}
	 */
	private static int scaleKeyIndex(double position, int keyCount) {
		return Math.min((int) (position * keyCount), keyCount - 1);
	}

	/**
	 * Converts a {@link KeyPosition} to a MIDI pitch number (0-127).
	 *
	 * @param key the key position to convert
	 * @return MIDI pitch number, clamped to [0, 127]
	 */
	private static int resolvePitch(KeyPosition<?> key) {
		int midiPitch = key.position() + MidiNoteEvent.PITCH_OFFSET;
		return Math.max(0, Math.min(127, midiPitch));
	}

	/**
	 * Resolves MIDI velocity from the element's automation parameters.
	 *
	 * <p>If automation parameters are available, the first value is interpreted
	 * as a velocity scale factor (0.0-1.0) and mapped to the MIDI range.
	 * Otherwise, {@link MidiNoteEvent#DEFAULT_VELOCITY} is returned.</p>
	 */
	private static int resolveVelocity(PatternElement element) {
		PackedCollection automation = element.getAutomationParameters();
		if (automation != null && automation.getMemLength() > 0) {
			double level = automation.toDouble(0);
			if (level > 0.0 && level <= 1.0) {
				return Math.max(1, Math.min(127, (int) (level * 127)));
			}
		}
		return MidiNoteEvent.DEFAULT_VELOCITY;
	}

	/**
	 * Computes note duration in ticks based on the element's duration strategy.
	 *
	 * <p>For {@link NoteDurationStrategy#FIXED}, the fixed duration is converted
	 * to ticks via the context's time-for-duration function. For
	 * {@link NoteDurationStrategy#NO_OVERLAP}, the duration extends to the
	 * next repeat position. For {@link NoteDurationStrategy#NONE}, the repeat
	 * duration is used as a fallback.</p>
	 */
	private static long computeDurationTicks(PatternElement element,
											  AudioSceneContext context) {
		double durationMeasures;

		switch (element.getDurationStrategy()) {
			case FIXED:
				durationMeasures = element.getNoteDurationSelection();
				break;
			case NO_OVERLAP:
				durationMeasures = element.getRepeatDuration();
				break;
			default:
				durationMeasures = element.getRepeatDuration();
				break;
		}

		double durationSeconds = context.getTimeForDuration().applyAsDouble(durationMeasures);
		return Math.max(1, (long) (durationSeconds * MidiNoteEvent.TIME_RESOLUTION));
	}

	/**
	 * Converts an absolute frame position to MIDI ticks.
	 */
	private static long framesToTicks(int frames, double sampleRate) {
		double seconds = frames / sampleRate;
		return (long) (seconds * MidiNoteEvent.TIME_RESOLUTION);
	}

	/**
	 * Creates a single {@link RenderedNoteAudio} for the given element and voicing
	 * details and appends it to {@code destinations}.
	 *
	 * <p>The note's cache identity is {@link RenderedNoteAudio.Identity#of the
	 * identity} of the element and voicing details, which keeps a
	 * {@link NoteAudioCache} from conflating coincident notes or the LEFT and RIGHT
	 * renders of one note.</p>
	 *
	 * <p>The note owns an offset argument allocated on demand (see
	 * {@link RenderedNoteAudio#allocateOffsetArgOnDemand()}): only a producer requested
	 * with a positive frame count reads it, so the batched and full-note render paths
	 * gather notes without a per-note device allocation. The note is appended as soon
	 * as it owns that argument, before the batched inputs are gathered, so a failure in
	 * that gather leaves the note reachable by the cleanup in
	 * {@link #gatherNoteDestinations}.</p>
	 *
	 * @param destinations    the list the created note is appended to
	 * @param element         the pattern element
	 * @param details         the voicing details for this note
	 * @param automationLevel the automation level factor
	 * @param audioContext    the note audio context
	 * @param context         the audio scene context
	 * @param actualPosition  the actual measure position (offset + element position + repetition)
	 */
	private void addRenderedNote(List<RenderedNoteAudio> destinations,
								 PatternElement element,
								 ElementVoicingDetails details,
								 Factor<PackedCollection> automationLevel,
								 NoteAudioContext audioContext,
								 AudioSceneContext context,
								 double actualPosition) {
		int frameOffset = context.frameForPosition(actualPosition);
		double durationSec = element.getEffectiveDuration(
				details, audioContext.getAudioSelection(),
				context.getTimeForDuration());
		int expectedFrameCount = (int) (durationSec * OutputLine.sampleRate);
		RenderedNoteAudio note = new RenderedNoteAudio(frameOffset, expectedFrameCount);
		note.setCacheIdentity(RenderedNoteAudio.Identity.of(element, details));
		note.allocateOffsetArgOnDemand();
		destinations.add(note);

		// The offset argument is resolved from the note on each invocation rather
		// than captured, so a replacement via setOffsetArg (which releases the
		// previous allocation) is honored instead of leaving a destroyed reference.
		note.setProducerFactory((frameCount) ->
				element.getNoteAudio(details, automationLevel,
						audioContext.getAudioSelection(),
						context.getTimeForDuration(),
						frameCount > 0 ? note.getOffsetArg() : null, frameCount));

		if (PatternLayerManager.enableBatched) {
			note.setBatchedInputs(gatherBatchedInputs(element, details, durationSec, audioContext));
		}
	}

	/**
	 * Extracts the batched-kernel input record for the given note, or {@code null}
	 * if the note is not the melodic-SSS shape. Only invoked when batched
	 * rendering is enabled, so the per-note gather adds no cost on the default path.
	 *
	 * @param element      the pattern element
	 * @param details      the voicing details for this note
	 * @param durationSec  the note duration in seconds
	 * @param audioContext the note audio context
	 * @return the extracted batched inputs, or {@code null} if unsupported
	 */
	private BatchedNoteInputs gatherBatchedInputs(PatternElement element, ElementVoicingDetails details,
												  double durationSec, NoteAudioContext audioContext) {
		PatternNote note = element.getNote(details.getVoicing());
		if (note == null) return null;

		double automationLevel = 1.0;
		PackedCollection automation = element.getAutomationParameters();
		if (automation != null && automation.getMemLength() > 0) {
			automationLevel = automation.toDouble(0);
		}

		// Keep the full resampled source; the dispatch sizes the per-note row to the
		// render window once it is known (the gather does not know the window width).
		// A channel is homogeneous: melodic notes take the full SSS shape (per-layer
		// envelope + filter envelope + pitch); percussion notes take the strict subset
		// (unity pitch, no per-layer or filter envelope, volume only on the wet voicing).
		if (details.isMelodic()) {
			if (!BatchedNoteInputs.isMelodicSssShape(note)) return null;
			return BatchedNoteInputs.from(note, details.getTarget(),
					details.getStereoChannel().getIndex(), durationSec, automationLevel,
					audioContext.getAudioSelection());
		}

		if (!BatchedNoteInputs.isPercussionSssShape(note)) return null;
		return BatchedNoteInputs.fromPercussion(note,
				details.getStereoChannel().getIndex(), durationSec, automationLevel,
				audioContext.getAudioSelection());
	}


	@Override
	public Console console() {
		return CellFeatures.console;
	}
}
