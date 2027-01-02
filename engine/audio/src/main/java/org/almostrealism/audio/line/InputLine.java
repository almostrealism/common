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
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;

import java.util.function.Supplier;

/**
 * An audio input line for reading audio data from a source (e.g., microphone, line-in).
 * Extends {@link BufferedAudio} for buffering configuration and {@link Destroyable}
 * for lifecycle management.
 *
 * <p>{@link #read(Producer)} is the operation a consumer composes into its own; it is how
 * {@link BufferedOutputScheduler} reads its input. A line that can also be read immediately
 * implements {@link #read(PackedCollection)}, which {@link #read(Producer)} uses by default. A
 * line whose audio only exists as part of an operation overrides {@link #read(Producer)} and
 * leaves the immediate read unsupported. Every line implements one of the two.</p>
 */
public interface InputLine extends BufferedAudio, Destroyable {
	/**
	 * Returns the position in the buffer where the last frame was written by the device.
	 * This is used to track how much data has been captured and is available for reading.
	 *
	 * @return The write position in frames, or 0 if not tracking
	 */
	default int getWritePosition() {
		return 0;
	}

	/**
	 * Read all the samples that can fit in the provided {@link PackedCollection},
	 * which cannot be larger than the buffer size. This is optional: a line whose audio is
	 * only produced by the operation from {@link #read(Producer)} does not support it.
	 *
	 * @param sample the buffer to fill
	 * @throws UnsupportedOperationException if this line cannot be read immediately, which
	 *                                       is the default
	 * @see  BufferedAudio#getBufferSize()
	 */
	default void read(PackedCollection sample) {
		throw new UnsupportedOperationException(
				getClass().getSimpleName() + " can only be read with read(Producer)");
	}

	/**
	 * Creates a compiled operation that evaluates the given {@link Producer} to obtain
	 * a destination buffer and reads audio data from this input line into it. By default the
	 * operation calls {@link #read(PackedCollection)}.
	 *
	 * @param destination a Producer yielding the buffer into which audio data will be read
	 * @return a Supplier that, when executed, evaluates the producer and reads audio into the result
	 */
	default Supplier<Runnable> read(Producer<PackedCollection> destination) {
		return () -> {
			Evaluable<PackedCollection> sample = destination.get();
			return () -> read(sample.evaluate());
		};
	}
}
