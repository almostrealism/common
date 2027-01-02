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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Delegated;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;

import java.util.function.Supplier;

/**
 * A delegating implementation of {@link AudioLine} that forwards input and output operations
 * to separate underlying lines. This enables flexible composition where input and output
 * can be routed to different destinations, or switched dynamically at runtime.
 * <p>
 * The delegate pattern allows for layering additional behavior (logging, monitoring, etc.)
 * or routing audio through different hardware or virtual devices without modifying the
 * core processing logic.
 * </p>
 * <p>
 * The delegates may be replaced from any thread while another thread, such as that of a
 * {@link BufferedOutputScheduler}, reads from and writes to this line: a read or write that
 * begins after the replacement uses the new delegate. One already in progress finishes with
 * the delegate it began with.
 * </p>
 *
 * @see AudioLine
 * @see InputLine
 * @see OutputLine
 */
public class DelegatedAudioLine implements AudioLine, Delegated<AudioLine> {
	/** The input line used for reading audio data; may be null if no input is configured. */
	private volatile InputLine inputDelegate;

	/** The output line used for writing audio data; may be null if no output is configured. */
	private volatile OutputLine outputDelegate;

	/** Nominal buffer size in frames reported by {@link #getBufferSize()}. */
	private final int bufferSize;

	/** Current passthrough level (0.0–1.0) applied to audio passing through this line. */
	private double passthrough;

	/** Creates a DelegatedAudioLine with no delegate and the default buffer size. */
	public DelegatedAudioLine() { this(null, BufferDefaults.defaultBufferSize); }

	/**
	 * Creates a DelegatedAudioLine backed by a single AudioLine for both input and output.
	 *
	 * @param line       the AudioLine to use for both input and output
	 * @param bufferSize the nominal buffer size in frames
	 */
	public DelegatedAudioLine(AudioLine line, int bufferSize) {
		this(line, line, bufferSize);
	}

	/**
	 * Creates a DelegatedAudioLine with separate input and output delegates.
	 *
	 * @param inputDelegate  the line to delegate read operations to
	 * @param outputDelegate the line to delegate write operations to
	 * @param bufferSize     the nominal buffer size in frames
	 */
	public DelegatedAudioLine(InputLine inputDelegate,
							  OutputLine outputDelegate,
							  int bufferSize) {
		this.inputDelegate = inputDelegate;
		this.outputDelegate = outputDelegate;
		this.bufferSize = bufferSize;
	}

	@Override
	public AudioLine getDelegate() {
		OutputLine out = outputDelegate;
		return out == inputDelegate ? (AudioLine) out : null;
	}

	/**
	 * Sets both the input and output delegates to the given AudioLine and propagates settings.
	 *
	 * @param delegate the AudioLine to use for both input and output
	 */
	public void setDelegate(AudioLine delegate) {
		setInputDelegate(delegate);
		setOutputDelegate(delegate);
		updateDelegateSettings();
	}

	/** Returns the delegate used for read (input) operations, or null if none is configured. */
	public InputLine getInputDelegate() {
		return inputDelegate;
	}

	/**
	 * Sets the input delegate used for read operations.
	 *
	 * @param delegate the new input delegate
	 */
	public void setInputDelegate(InputLine delegate) {
		this.inputDelegate = delegate;
	}

	/** Returns the delegate used for write (output) operations, or null if none is configured. */
	public OutputLine getOutputDelegate() {
		return outputDelegate;
	}

	/**
	 * Sets the output delegate used for write operations.
	 *
	 * @param delegate the new output delegate
	 */
	public void setOutputDelegate(OutputLine delegate) {
		this.outputDelegate = delegate;
	}

	@Override
	public int getWritePosition() {
		InputLine in = inputDelegate;
		return in == null ? 0 : in.getWritePosition();
	}

	@Override
	public int getReadPosition() {
		OutputLine out = outputDelegate;
		return out == null ? 0 : out.getReadPosition();
	}

	@Override
	public int getBufferSize() {
		InputLine in = inputDelegate;
		OutputLine out = outputDelegate;
		if (out != null && bufferSize != out.getBufferSize()) {
			throw new UnsupportedOperationException();
		} else if (in != null && bufferSize != in.getBufferSize()) {
			throw new UnsupportedOperationException();
		}

		return bufferSize;
	}

	@Override
	public void setPassthroughLevel(double level) {
		this.passthrough = level;
		updateDelegateSettings();
	}

	@Override
	public double getPassthroughLevel() { return passthrough; }

	/**
	 * Propagates the current passthrough level to the delegate if it provides a single unified line.
	 */
	protected void updateDelegateSettings() {
		AudioLine line = getDelegate();
		if (line != null) line.setPassthroughLevel(getPassthroughLevel());
	}

	@Override
	public void read(PackedCollection sample) {
		InputLine in = inputDelegate;
		if (in != null) in.read(sample);
	}

	/**
	 * Returns an operation that runs the input delegate's own {@link InputLine#read(Producer)}
	 * operation, so a delegate that cannot be read immediately works through this line.
	 *
	 * <p>The delegate's operation is compiled when this one is. Because the delegate can be
	 * replaced while the operation is in use, each run checks for a change, and the first run
	 * after one compiles the operation of the new delegate and destroys the one it replaces.
	 * A run with no input delegate leaves the destination unchanged.</p>
	 *
	 * <p>The compiled operation is {@link Destroyable}; destroying it releases the operation of
	 * the delegate in use, but not the delegate itself.</p>
	 *
	 * @param destination a Producer yielding the buffer into which audio data will be read
	 * @return the operation that reads from whichever input delegate is set when it is run
	 */
	@Override
	public Supplier<Runnable> read(Producer<PackedCollection> destination) {
		return () -> new DelegatedRead(destination);
	}

	@Override
	public void write(PackedCollection sample) {
		OutputLine out = outputDelegate;
		if (out != null) out.write(sample);
	}

	/**
	 * Starts the current output delegate, if any. Without this forwarding a
	 * {@link BufferedOutputScheduler} writing through this line could not
	 * start or stop the hardware line behind it.
	 */
	@Override
	public void start() {
		OutputLine out = outputDelegate;
		if (out != null) out.start();
	}

	/**
	 * Stops the current output delegate, if any, so that it stops consuming
	 * its queue of written audio.
	 */
	@Override
	public void stop() {
		OutputLine out = outputDelegate;
		if (out != null) out.stop();
	}

	/**
	 * Discards the audio queued in the current output delegate, if any.
	 *
	 * @see OutputLine#flush()
	 */
	@Override
	public void flush() {
		OutputLine out = outputDelegate;
		if (out != null) out.flush();
	}

	/**
	 * Resets the current output delegate, if any, so that a device-recovery
	 * reset routed through this line reaches the line behind it.
	 */
	@Override
	public void reset() {
		OutputLine out = outputDelegate;
		if (out != null) out.reset();
	}

	/**
	 * Runs the read operation of the current input delegate, compiling it when the delegate
	 * changes. It owns that operation, and destroys it when it is replaced or when this is
	 * destroyed.
	 */
	private final class DelegatedRead implements Runnable, Destroyable {
		/** Yields the buffer every delegate reads into. */
		private final Producer<PackedCollection> destination;

		/** The delegate that {@link #operation} reads from, or null if there is none. */
		private InputLine source;

		/** The compiled read operation of {@link #source}, or null if there is no delegate. */
		private Runnable operation;

		/**
		 * Compiles the read operation of the current input delegate, if there is one.
		 *
		 * @param destination yields the buffer to read into
		 */
		private DelegatedRead(Producer<PackedCollection> destination) {
			this.destination = destination;
			update();
		}

		/**
		 * Compiles the operation of the current input delegate if it is not the one in use, and
		 * destroys the one it replaces. If the new operation cannot be compiled, the previous
		 * one is kept.
		 */
		private void update() {
			InputLine current = inputDelegate;
			if (current == source) return;

			Runnable previous = operation;
			operation = current == null ? null : current.read(destination).get();
			source = current;
			Destroyable.destroy(previous);
		}

		@Override
		public void run() {
			update();
			if (operation != null) operation.run();
		}

		@Override
		public void destroy() {
			Runnable previous = operation;
			operation = null;
			source = null;
			Destroyable.destroy(previous);
			Destroyable.super.destroy();
		}
	}
}
