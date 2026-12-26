/*
 * Copyright 2022 Michael Murray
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

package org.almostrealism.audio.line;

import org.almostrealism.collect.PackedCollection;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;

/**
 * An {@link OutputLine} implementation that wraps a Java Sound API {@link SourceDataLine}
 * for real-time audio playback through system audio devices (speakers, headphones).
 * <p>
 * This class bridges the Rings audio framework with the Java Sound API, converting
 * {@link PackedCollection} audio data to byte arrays in the appropriate format
 * and writing them to the hardware audio line.
 * <p>
 * Usage example:
 * <pre>
 * OutputLine line = LineUtilities.getLine(); // Creates a SourceDataOutputLine
 * PackedCollection&lt;?&gt; audioData = ... // Your audio data
 * line.write(audioData);
 * </pre>
 *
 * @see LineUtilities#getLine() for creating instances with default format
 */
public class SourceDataOutputLine implements OutputLine {
	/** The underlying Java Sound API line that sends audio to the hardware. */
	private SourceDataLine line;

	/** Buffer size in bytes used for batching audio data before writing to the line. */
	private final int bufferSize;

	/** Audio format describing sample rate, bit depth, and channel configuration. */
	private final AudioFormat format;

	/** The device the line is on, or {@code null} for the system default device. */
	private final Mixer.Info device;

	/** When true, the line is in the process of being reset to recover from an error. */
	private volatile boolean resetting;

	/**
	 * Creates a new SourceDataOutputLine wrapping the specified Java Sound API line.
	 * The line should already be opened and started before being passed to this constructor.
	 *
	 * @param line The underlying SourceDataLine for audio playback
	 */
	public SourceDataOutputLine(SourceDataLine line) {
		this(line, 1024);
	}

	/**
	 * Creates a new SourceDataOutputLine wrapping the specified Java Sound API line
	 * with a specified buffer size.
	 *
	 * @param line The underlying SourceDataLine for audio playback
	 * @param bufferSize The buffer size in frames
	 */
	public SourceDataOutputLine(SourceDataLine line, int bufferSize) {
		this(line, bufferSize, null);
	}

	/**
	 * Creates a new SourceDataOutputLine wrapping a line opened on a particular
	 * device, which {@link #reset()} opens the line on again.
	 *
	 * @param line       The underlying SourceDataLine for audio playback
	 * @param bufferSize The buffer size in frames
	 * @param device     The device the line is on, or {@code null} for the system default device
	 */
	public SourceDataOutputLine(SourceDataLine line, int bufferSize, Mixer.Info device) {
		this.line = line;
		this.bufferSize = bufferSize;
		this.device = device;
		this.format = line.getFormat();
	}

	/**
	 * Returns the underlying Java Sound API SourceDataLine.
	 *
	 * @return The wrapped SourceDataLine
	 */
	public SourceDataLine getDataLine() {
		return line;
	}

	/**
	 * Writes audio samples from a {@link PackedCollection} to the hardware line.
	 * The collection is converted to the appropriate byte format using
	 * {@link LineUtilities#toFrame(PackedCollection, AudioFormat)} and written
	 * directly to the underlying SourceDataLine.
	 * <p>
	 * This method is designed to work with {@link BufferedOutputScheduler} which
	 * provides the Producer&lt;PackedCollection&lt;?&gt;&gt; source for buffered,
	 * scheduled audio playback.
	 *
	 * @param sample The audio sample as a PackedCollection (interleaved channels)
	 */
	@Override
	public void write(PackedCollection sample) {
		if (resetting || line == null) {
			return;
		}

		byte[] bytes = LineUtilities.toFrame(sample, line.getFormat());
		line.write(bytes, 0, bytes.length);
	}

	/**
	 * Returns the current playback position by querying the hardware line.
	 * This is used by {@link BufferedOutputScheduler} to track playback progress
	 * and prevent buffer underruns.
	 *
	 * @return The read position in frames, modulo the buffer size
	 */
	@Override
	public int getReadPosition() {
		if (line == null) return 0;
		// Get the frame position from the hardware line and wrap to buffer size
		long framePosition = line.getLongFramePosition();
		return (int) (framePosition % bufferSize);
	}

	/**
	 * Returns the configured buffer size in frames.
	 *
	 * @return The buffer size in frames
	 */
	@Override
	public int getBufferSize() {
		return bufferSize;
	}

	/**
	 * Cleans up resources by draining any remaining audio, stopping and closing the line.
	 * This method should be called when the output line is no longer needed to prevent
	 * resource leaks.
	 */
	@Override
	public void destroy() {
		if (line != null) {
			if (line.isActive()) {
				line.drain(); // Let queued audio finish playing
				line.stop();
			}
			if (line.isOpen()) {
				line.close();
			}
			line = null;
		}
	}

	/**
	 * Starts the audio line if not already started.
	 * Audio data written to the line will begin playing after this is called.
	 */
	@Override
	public void start() {
		if (line != null && !line.isActive()) {
			line.start();
		}
	}

	/**
	 * Stops the audio line, pausing playback.
	 * The line can be restarted with {@link #start()}.
	 * <p>
	 * The guard is {@link SourceDataLine#isRunning()}, not
	 * {@link SourceDataLine#isActive()}: a line that has been started but is
	 * momentarily not performing I/O (for example just after
	 * {@link #start()}, before the next write) reports inactive, and skipping
	 * the stop in that state left the line running and its queue playing.
	 */
	@Override
	public void stop() {
		if (line != null && (line.isRunning() || line.isActive())) {
			line.stop();
		}
	}

	/**
	 * Discards the audio queued in the underlying {@link SourceDataLine}
	 * via {@link SourceDataLine#flush()}. This also releases a writer that is
	 * blocked in {@link #write(PackedCollection)} waiting for queue space.
	 */
	@Override
	public void flush() {
		if (line != null && line.isOpen()) {
			line.flush();
		}
	}

	/**
	 * Returns whether the line is currently active (playing or ready to play).
	 *
	 * @return true if the line is active, false otherwise
	 */
	@Override
	public boolean isActive() {
		return line != null && line.isActive();
	}

	/**
	 * Returns whether the line is currently open.
	 *
	 * @return true if the line is open, false otherwise
	 */
	public boolean isOpen() {
		return line != null && line.isOpen();
	}

	/**
	 * Resets the audio line by closing the current {@link SourceDataLine} and
	 * creating a new one with the same format and buffer configuration, on the same device.
	 * <p>
	 * This method can be used to recover from audio issues caused by device
	 * switching (e.g., when Bluetooth audio devices are connected/disconnected).
	 * <p>
	 * Note: After reset, the frame position returned by {@link #getReadPosition()}
	 * will restart from 0, which may cause temporary synchronization issues with
	 * any scheduler tracking playback position.
	 *
	 * @throws RuntimeException if the new line cannot be opened
	 */
	@Override
	public synchronized void reset() {
		try {
			resetting = true;

			boolean wasActive = false;

			// Close existing line
			if (line != null) {
				if (line.isActive()) {
					line.stop();
					wasActive = true;
				}
				if (line.isOpen()) {
					line.close();
				}

				line = null;
			}

			// Create new line with same format
			DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
			try {
				line = (SourceDataLine) (device == null ? AudioSystem.getLine(info)
						: AudioSystem.getMixer(device).getLine(info));
				line.open(format, Math.max(1024, bufferSize * format.getFrameSize()));

				if (wasActive) {
					// Start the line automatically if the previous line
					// had been active at the time of the reset
					line.start();
				}
			} catch (LineUnavailableException e) {
				throw new RuntimeException("Failed to reset audio line", e);
			}
		} finally {
			resetting = false;
		}
	}
}
