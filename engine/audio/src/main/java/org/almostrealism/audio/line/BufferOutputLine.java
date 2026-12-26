/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio.line;

import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * An {@link OutputLine} implementation that captures audio output to a
 * {@link PackedCollection} buffer for later analysis and verification.
 * This is useful for:
 * <ul>
 *   <li>Testing audio processing correctness by examining actual output samples</li>
 *   <li>Verifying waveform characteristics (frequency, amplitude, phase)</li>
 *   <li>Recording synthesizer output for offline analysis</li>
 *   <li>A/B comparison testing between implementations</li>
 * </ul>
 * <p>
 * The buffer operates in circular mode by default, wrapping around when full.
 * Use {@link #setCircular(boolean)} to disable wrapping if you want writes
 * to stop when the buffer is full.
 * </p>
 * <p>
 * Like {@link MockOutputLine}, this class simulates read position advancement
 * based on elapsed time to support realistic testing with {@link BufferedOutputScheduler}.
 * </p>
 * <p>
 * Measurements of the captured audio are producers ({@link #nonZeroFrames()}, {@link #peak()},
 * {@link #rms()}, {@link #zeroCrossings()}, {@link #frequency()}): a caller composes them into
 * its own graph or realizes them at the top of its call stack, such as a test assertion. Each
 * contains a reduction over the whole buffer, so it should be evaluated through the
 * optimizing path ({@link io.almostrealism.relation.Producer#evaluate(Object...)}), where
 * the optimizer can isolate that reduction. Realizing it with {@code get()} instead inlines
 * the reduction, which does not compile in a reasonable time for a buffer of audio length.
 * </p>
 *
 * @see MockOutputLine for testing without data capture
 * @see BufferedOutputScheduler for scheduled output management
 */
public class BufferOutputLine extends SimulatedOutputLine implements CodeFeatures {
	/** The underlying audio storage buffer. */
	private final PackedCollection buffer;

	/** Current write position within the buffer in frames. */
	private int writePosition;

	/** Total number of frames written since the line became active. */
	private long totalFramesWritten;

	/** When true, the write position wraps around to the beginning instead of stopping at capacity. */
	private boolean circular;

	/**
	 * The number of frames that hold captured audio, as a one-element collection that the
	 * measurement producers read, so that a producer built once measures whatever has been
	 * captured when it is evaluated.
	 */
	private final PackedCollection capturedFrameCount;

	/**
	 * Creates a BufferOutputLine with the specified capacity.
	 *
	 * @param capacityFrames The maximum number of frames the buffer can hold
	 */
	public BufferOutputLine(int capacityFrames) {
		this(capacityFrames, OutputLine.sampleRate);
	}

	/**
	 * Creates a BufferOutputLine with the specified capacity and sample rate.
	 *
	 * @param capacityFrames The maximum number of frames the buffer can hold
	 * @param sampleRate The sample rate in Hz
	 */
	public BufferOutputLine(int capacityFrames, int sampleRate) {
		super(capacityFrames, sampleRate);
		this.buffer = new PackedCollection(capacityFrames);
		this.capturedFrameCount = new PackedCollection(1);
		this.writePosition = 0;
		this.totalFramesWritten = 0;
		this.circular = true;
		updateCapturedFrameCount();
	}

	@Override
	public void write(PackedCollection sample) {
		int frameCount = LineUtilities.frameCount(sample);
		int bufferSize = getBufferSize();

		int offset = 0;
		while (offset < frameCount) {
			if (writePosition >= bufferSize) {
				if (circular) {
					writePosition = 0;
				} else {
					break;
				}
			}

			int frames = Math.min(frameCount - offset, bufferSize - writePosition);
			buffer.setFrom(writePosition, sample, offset, frames);
			writePosition += frames;
			totalFramesWritten += frames;
			offset += frames;
		}

		updateCapturedFrameCount();
	}

	@Override
	public void reset() {
		super.reset();
		writePosition = 0;
		totalFramesWritten = 0;
		buffer.clear();
		updateCapturedFrameCount();
	}

	@Override
	public void destroy() {
		super.destroy();
		writePosition = 0;
		totalFramesWritten = 0;
		updateCapturedFrameCount();
	}

	/**
	 * Records the number of captured frames in {@link #capturedFrameCount}, where the
	 * measurement producers read it.
	 */
	private void updateCapturedFrameCount() {
		int frames = capturedFrames();
		capturedFrameCount.fill(frames);
	}

	/**
	 * Returns the captured audio buffer.
	 *
	 * @return The PackedCollection containing captured audio samples
	 */
	public PackedCollection getBuffer() {
		return buffer;
	}

	/**
	 * Returns a producer for the captured samples: the frames written so far, or the whole
	 * buffer once circular writing has wrapped. The number of frames is the capture at the
	 * time this method is called; the samples are read from the buffer when the producer is
	 * evaluated.
	 *
	 * <p>A collection holds at least one element, so there is no producer for a capture of
	 * no frames: before anything has been written, or after {@link #reset()} or
	 * {@link #destroy()}, this method throws. The measurement producers, such as
	 * {@link #peak()}, are defined for an empty capture and measure zero.</p>
	 *
	 * @return a producer with one element per captured frame
	 * @throws IllegalStateException if no frames have been captured
	 */
	public CollectionProducer getCapturedAudio() {
		int frames = capturedFrames();
		if (frames == 0) {
			throw new IllegalStateException("No audio has been captured");
		}

		return cp(buffer).subset(shape(frames), 0);
	}

	/**
	 * Returns the current write position in the buffer.
	 *
	 * @return The write position in frames
	 */
	public int getWritePosition() {
		return writePosition;
	}

	/**
	 * Returns the total number of frames written, which may exceed buffer size
	 * if circular mode is enabled.
	 *
	 * @return The total frames written
	 */
	public long getTotalFramesWritten() {
		return totalFramesWritten;
	}

	/**
	 * Returns the total duration of audio written in seconds.
	 *
	 * @return The duration in seconds
	 */
	public double getDurationWritten() {
		return totalFramesWritten / (double) getSampleRate();
	}

	/**
	 * Returns whether circular buffer mode is enabled.
	 *
	 * @return true if writes wrap around when buffer is full
	 */
	public boolean isCircular() {
		return circular;
	}

	/**
	 * Sets whether the buffer operates in circular mode.
	 * In circular mode, writes wrap around to the beginning when the buffer
	 * is full. In non-circular mode, writes stop when the buffer is full.
	 *
	 * @param circular true to enable circular mode
	 */
	public void setCircular(boolean circular) {
		this.circular = circular;
	}

	/**
	 * Returns the number of frames that hold captured audio: every frame written, or the
	 * whole buffer once circular writing has wrapped.
	 *
	 * @return the number of captured frames
	 */
	private int capturedFrames() {
		return (int) Math.min(totalFramesWritten, getBufferSize());
	}

	/**
	 * Selects, from one value per consecutive frame position starting at {@code first}, the
	 * values whose position lies within the capture, with zero in place of the others. A
	 * stale value beyond the capture is not selected, so it has no effect on the result even
	 * when it is not finite.
	 *
	 * <p>The captured length is read from {@link #capturedFrameCount} when the producer is
	 * evaluated, so the producer stays valid as more frames are written. The result is
	 * traversed as a single item, because {@code max} and {@code sum} reduce once per
	 * traversal item.</p>
	 *
	 * @param first  the frame position of the first value
	 * @param values one value per frame position
	 * @return a producer with one element per value
	 */
	private CollectionProducer captured(int first, CollectionProducer values) {
		int length = shape(values).getTotalSize();
		return greaterThan(cp(capturedFrameCount), integers(first, first + length), values, c(0.0))
				.reshape(shape(length));
	}

	/**
	 * Returns a producer for the number of captured frames whose sample is not zero, which is
	 * zero exactly when the captured audio is silent. A sample that is not a number is not
	 * equal to zero, so it is counted.
	 *
	 * @return a producer shaped {@code [1]}
	 */
	public CollectionProducer nonZeroFrames() {
		return captured(0, equals(cp(buffer), c(0.0), c(0.0), c(1.0))).sum();
	}

	/**
	 * Returns a producer for the peak absolute amplitude of the captured audio, which is
	 * zero when nothing has been captured.
	 *
	 * <p>The value for audio holding samples that are not numbers is whatever
	 * {@link #max(io.almostrealism.relation.Producer)} makes of them, which it does not
	 * define: a finite peak is not evidence that every sample is finite. Where the maximum
	 * skips such samples, a full buffer of nothing else measures the most negative finite
	 * value that seeds the maximum, not zero.</p>
	 *
	 * @return a producer shaped {@code [1]}
	 */
	public CollectionProducer peak() {
		return captured(0, cp(buffer)).abs().max();
	}

	/**
	 * Returns a producer for the RMS (root mean square) amplitude of the captured audio,
	 * which is zero when nothing has been captured.
	 *
	 * <p>The squares are added by {@link #sum(io.almostrealism.relation.Producer)}, which
	 * keeps one running total in the precision of the device. In single precision its
	 * rounding error grows with the length of the capture: one second of loud audio can
	 * measure almost one part in ten thousand away from the exact value.</p>
	 *
	 * @return a producer shaped {@code [1]}
	 */
	public CollectionProducer rms() {
		CollectionProducer count = cp(capturedFrameCount);
		return greaterThan(count, c(0.0),
				captured(0, cp(buffer)).magnitude().divide(count.sqrt()), c(0.0));
	}

	/**
	 * Returns a producer for the number of zero crossings in the captured audio: the
	 * consecutive captured frames of which one is negative and the other is zero or positive.
	 * A sample that is not a number is neither, so it takes part in no crossing.
	 *
	 * @return a producer shaped {@code [1]}
	 */
	public CollectionProducer zeroCrossings() {
		int pairs = getBufferSize() - 1;
		if (pairs < 1) return c(0.0);

		CollectionProducer previous = cp(buffer).subset(shape(pairs), 0);
		CollectionProducer next = cp(buffer).subset(shape(pairs), 1);
		CollectionProducer falling = greaterThanOrEqual(previous, c(0.0)).multiply(lessThan(next, c(0.0)));
		CollectionProducer rising = lessThan(previous, c(0.0)).multiply(greaterThanOrEqual(next, c(0.0)));
		return captured(1, falling.add(rising)).sum();
	}

	/**
	 * Returns a producer for the fundamental frequency of the captured audio, in Hz,
	 * estimated from the zero crossings: half a cycle per crossing over the captured
	 * duration. It is zero when fewer than two crossings were captured.
	 *
	 * @return a producer shaped {@code [1]}
	 */
	public CollectionProducer frequency() {
		CollectionProducer crossings = zeroCrossings();
		CollectionProducer cyclesPerSecond = crossings.multiply(c(getSampleRate()))
				.divide(cp(capturedFrameCount).multiply(c(2.0)));
		return greaterThan(crossings, c(1.5), cyclesPerSecond, c(0.0));
	}
}
