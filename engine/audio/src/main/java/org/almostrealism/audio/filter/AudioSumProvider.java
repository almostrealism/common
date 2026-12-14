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

package org.almostrealism.audio.filter;

import io.almostrealism.code.ComputationBase;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.concurrent.Delivery;
import io.almostrealism.kernel.KernelPreferences;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionProducerComputationBase;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.io.TimingMetric;

import java.util.List;

/**
 * Provider of optimized audio summation and volume scaling operations.
 *
 * <p>AudioSumProvider provides hardware-accelerated operations for summing
 * audio buffers and applying volume adjustments. Operations can run in
 * parallel (kernel) mode or sequential (repeated) mode.</p>
 *
 * @see CellFeatures
 */
public class AudioSumProvider implements CellFeatures {
	/** Timing metric tracking the duration of sum and adjustVolume operations. */
	public static TimingMetric timing = CellFeatures.console.timing("audioSumProvider");

	/** When true, kernel-mode (parallel) evaluation is used; otherwise repeated (sequential) mode. */
	private final boolean parallel;

	/** Compiled evaluable that adds two audio buffers element-wise. */
	private final Evaluable<PackedCollection> sum;

	/** Compiled evaluable that multiplies an audio buffer by a scalar volume factor. */
	private final Evaluable<PackedCollection> scaleVolume;

	/**
	 * Creates an AudioSumProvider using the default kernel preference setting.
	 */
	public AudioSumProvider() {
		this(KernelPreferences.isPreferKernels());
	}

	/**
	 * Creates an AudioSumProvider with the specified execution mode.
	 *
	 * @param parallel {@code true} to use kernel (parallel) mode; {@code false} for sequential mode
	 */
	public AudioSumProvider(boolean parallel) {
		if (Heap.getDefault() != null) {
			throw new RuntimeException();
		}

		this.parallel = parallel;

		CollectionProducer sum = add(v(shape(-1), 0), v(shape(-1), 1));
		((ComputationBase) sum).setComputeRequirements(List.of(ComputeRequirement.CPU));

		CollectionProducer scaleVolume = multiply(v(shape(-1), 0), v(shape(1), 1));

		if (parallel) {
			this.sum = sum.get();
			this.scaleVolume = scaleVolume.get();
		} else {
			this.sum = ((CollectionProducerComputationBase) sum).toRepeated().get();
			this.scaleVolume = ((CollectionProducerComputationBase) scaleVolume).toRepeated().get();
		}
	}

	/**
	 * Adds {@code in} to {@code dest} in-place and returns the updated {@code dest}.
	 *
	 * @param dest destination buffer (also the first operand)
	 * @param in   source buffer to add into {@code dest}
	 * @return the updated {@code dest}
	 */
	public PackedCollection sum(PackedCollection dest, PackedCollection in) {
		long start = System.nanoTime();

		try {
			if (parallel) {
				sum.into(dest.traverse(1)).evaluate(dest.traverse(1), in.traverse(1));
			} else {
				sum.into(dest.traverse(0)).evaluate(dest.traverse(0), in.traverse(0));
			}

			return dest;
		} finally {
			timing.addEntry("sum", System.nanoTime() - start);
		}
	}

	/**
	 * Adds {@code in} to {@code dest} in place, ordered after {@code dependsOn}, and returns the
	 * completion of the addition without waiting for it.
	 *
	 * <p>This is the submitting form of {@link #sum(PackedCollection, PackedCollection)}: a caller
	 * that adds several buffers into a destination chains each addition on the completion of the
	 * one before it and waits once, where host code needs the destination, instead of waiting for
	 * every addition. Under a batching backend (Metal) every wait commits the open command buffer
	 * and blocks until the GPU has run it, so a sequence of additions waited one at a time costs a
	 * round trip each, while a chained sequence shares one. Neither buffer may be read on the host,
	 * or written by anything not ordered after the returned completion, until it has fired.</p>
	 *
	 * @param dest      destination buffer (also the first operand)
	 * @param in        source buffer to add into {@code dest}
	 * @param dependsOn completion of the work the addition must follow, such as an earlier addition
	 *                  into {@code dest}, or {@code null} when nothing it reads is still being written
	 * @return the completion of the addition, or {@code null} if it has already completed
	 */
	public Semaphore sum(PackedCollection dest, PackedCollection in, Semaphore dependsOn) {
		long start = System.nanoTime();

		try {
			PackedCollection target = parallel ? dest.traverse(1) : dest.traverse(0);
			PackedCollection source = parallel ? in.traverse(1) : in.traverse(0);
			return Delivery.request(sum, target, dependsOn, target, source).getCompletion();
		} finally {
			timing.addEntry("submitSum", System.nanoTime() - start);
		}
	}

	/**
	 * Multiplies each frame of {@code dest} by the given {@code volume} factor in-place.
	 *
	 * @param dest   audio buffer to scale
	 * @param volume single-element collection containing the volume scale factor
	 * @return the updated {@code dest}
	 */
	public PackedCollection adjustVolume(PackedCollection dest, PackedCollection volume) {
		long start = System.nanoTime();

		try {
			if (parallel) {
				scaleVolume.into(dest.traverse(1)).evaluate(dest.traverse(1), volume);
			} else {
				scaleVolume.into(dest.traverse(0)).evaluate(dest.traverse(0), volume);
			}

			return dest;
		} finally {
			timing.addEntry("adjustVolume", System.nanoTime() - start);
		}
	}
}
