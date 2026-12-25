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
	}

	@Override
	public void write(PackedCollection sample) {
		int frameCount = LineUtilities.frameCount(sample);
		int bufferSize = getBufferSize();

		for (int i = 0; i < frameCount; i++) {
			if (writePosition >= bufferSize) {
				if (circular) {
					writePosition = 0;
				} else {
					break;
				}
			}

			buffer.setFrom(writePosition, sample, i, 1);
			writePosition++;
			totalFramesWritten++;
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
		double frames = capturedFrames();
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
	 * Returns a copy of the buffer containing only the written samples.
	 * If more frames have been written than the buffer size (due to circular
	 * wrapping), returns the full buffer.
	 *
	 * @return A PackedCollection containing the captured audio
	 */
	public PackedCollection getCapturedAudio() {
		int framesToCopy = (int) Math.min(totalFramesWritten, getBufferSize());
		PackedCollection result = new PackedCollection(framesToCopy);

		result.setFrom(0, buffer, 0, framesToCopy);

		return result;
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
	 * Returns the sample value at the specified frame index.
	 *
	 * @param frame The frame index
	 * @return The sample value at that frame
	 */
	public double getSample(int frame) {
		return buffer.toDouble(frame);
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
	 * Returns a producer for the buffer with every frame outside the capture set to zero,
	 * shaped (and traversed) as one collection of the buffer's length, so that a reduction
	 * of it reduces every frame.
	 *
	 * <p>The captured length is read from {@link #capturedFrameCount} when the producer is
	 * evaluated, so its shape, and the kernel compiled for it, do not depend on how many
	 * frames have been written.</p>
	 *
	 * @return a producer shaped like the buffer
	 */
	public CollectionProducer captured() {
		return cp(buffer).multiply(capturedMask(0, getBufferSize())).reshape(shape(getBufferSize()));
	}

	/**
	 * Returns a producer that is one at each of {@code length} consecutive frame positions,
	 * starting at {@code first}, that lies within the capture, and zero elsewhere.
	 *
	 * @param first  the frame position of the first element
	 * @param length the number of positions
	 * @return a producer shaped {@code [length]}
	 */
	private CollectionProducer capturedMask(int first, int length) {
		CollectionProducer count = repeat(length, cp(capturedFrameCount)).reshape(shape(length));
		return greaterThan(count, integers(first, first + length), c(1.0), c(0.0));
	}

	/**
	 * Returns a producer for the peak absolute amplitude of the captured audio, which is
	 * zero when nothing has been captured.
	 *
	 * @return a producer shaped {@code [1]}
	 */
	public CollectionProducer peak() {
		return captured().abs().max();
	}

	/**
	 * Returns a producer for the RMS (root mean square) amplitude of the captured audio,
	 * which is zero when nothing has been captured. The device accumulates in its own
	 * precision, so the result can differ from a double-precision host sum in the last bits.
	 *
	 * @return a producer shaped {@code [1]}
	 */
	public CollectionProducer rms() {
		CollectionProducer count = cp(capturedFrameCount);
		return greaterThan(count, c(0.0),
				captured().sq().sum().divide(count).sqrt(), c(0.0));
	}

	/**
	 * Returns a producer for the number of zero crossings in the captured audio: the
	 * consecutive captured frames of which one is negative and the other is not.
	 *
	 * @return a producer shaped {@code [1]}
	 */
	public CollectionProducer zeroCrossings() {
		int pairs = getBufferSize() - 1;
		if (pairs < 1) return c(0.0);

		CollectionProducer samples = cp(buffer);
		CollectionProducer previous = lessThan(samples.subset(shape(pairs), 0), c(0.0), c(0.0), c(1.0));
		CollectionProducer next = lessThan(samples.subset(shape(pairs), 1), c(0.0), c(0.0), c(1.0));
		return previous.subtract(next).abs().multiply(capturedMask(1, pairs)).reshape(shape(pairs)).sum();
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

	/**
	 * Returns the peak absolute amplitude in the captured audio, the realized value of
	 * {@link #peak()}.
	 *
	 * @return The peak amplitude (0.0 to 1.0+ range)
	 */
	public double getPeakAmplitude() {
		return measure(peak());
	}

	/**
	 * Returns the RMS (root mean square) amplitude of the captured audio, the realized
	 * value of {@link #rms()}.
	 *
	 * @return The RMS amplitude
	 */
	public double getRmsAmplitude() {
		return measure(rms());
	}

	/**
	 * Checks if the captured audio contains any non-zero samples, which is the case
	 * exactly when the {@link #peak()} is positive.
	 *
	 * @return true if any sample is non-zero
	 */
	public boolean hasAudio() {
		return getPeakAmplitude() > 0.0;
	}

	/**
	 * Counts zero crossings in the captured audio, which can be used
	 * to estimate frequency content. This is the realized value of {@link #zeroCrossings()}.
	 *
	 * @return The number of zero crossings
	 */
	public int countZeroCrossings() {
		return (int) Math.round(measure(zeroCrossings()));
	}

	/**
	 * Estimates the fundamental frequency of the captured audio using
	 * zero-crossing analysis, the realized value of {@link #frequency()}. This is a
	 * simple approximation suitable for testing periodic waveforms.
	 *
	 * @return The estimated frequency in Hz, or 0 if insufficient data
	 */
	public double estimateFrequency() {
		return measure(frequency());
	}

	/**
	 * Evaluates a one-element measurement and returns its value. This is where the
	 * measurement accessors, which tests and their assertion helpers call, realize the
	 * corresponding producer.
	 *
	 * @param measurement a producer shaped {@code [1]}
	 * @return the measured value
	 */
	private double measure(CollectionProducer measurement) {
		try (PackedCollection result = measurement.evaluate()) {
			return result.toDouble(0);
		}
	}
}
