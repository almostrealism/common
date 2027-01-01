/*
 * Copyright 2024 Michael Murray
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

package org.almostrealism.hardware;

import io.almostrealism.collect.Shape;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Producer;
import org.almostrealism.hardware.computations.Assignment;

import java.util.function.Supplier;

/**
 * Feature interface providing convenience methods for {@link MemoryData} operations like assignment and copying.
 *
 * <p>{@link MemoryDataFeatures} offers high-level methods to create {@link Assignment} operations
 * without verbose constructor calls. {@link Assignment} is the one way to evaluate a computation into a
 * destination and the one way to copy memory from one place to another: an assignment of a value to a
 * destination, and a copy of memory, are both an {@link Assignment}. These methods are mixed into classes that work with memory
 * operations.</p>
 *
 * <h2>Assignment Operations</h2>
 *
 * <p>The {@link #a} method creates {@link Assignment} operations for updating memory in-place:</p>
 * <pre>{@code
 * public class Example implements MemoryDataFeatures {
 *     public void updateMemory() {
 *         Producer<PackedCollection> destination = ...;
 *         Producer<PackedCollection> newValue = ...;
 *
 *         // Create assignment: destination = newValue
 *         Assignment<PackedCollection> assignment = a(1000, destination, newValue);
 *         assignment.get().run();  // Execute assignment
 *     }
 * }
 * }</pre>
 *
 * <h2>Copy Operations</h2>
 *
 * <p>The {@link #copy} methods create an {@link Assignment} of the source to the target. Between
 * existing collections it is performed by the compute context that manages the target, as a plain
 * memory copy that batches with the surrounding work; otherwise it is a kernel.</p>
 *
 * <h3>Copy</h3>
 * <pre>{@code
 * public class Example implements MemoryDataFeatures {
 *     public void copyData() {
 *         Supplier<MemoryData> source = () -> sourceMemory;
 *         Supplier<MemoryData> target = () -> targetMemory;
 *
 *         // Create copy operation (an Assignment)
 *         Supplier<Runnable> copyOp = copy(source, target, 1000);
 *         copyOp.get().run();  // Execute copy
 *     }
 * }
 * }</pre>
 *
 * <h2>Producer vs Supplier Overloads</h2>
 *
 * <p>Methods accept both {@link Producer} and {@link Supplier}:</p>
 * <pre>{@code
 * // Using Producers (preferred for computation graphs)
 * Producer<PackedCollection> src = ...;
 * Producer<PackedCollection> dst = ...;
 * Supplier<Runnable> copy1 = copy(src, dst, 1000);
 *
 * // Using Suppliers (for direct memory references)
 * Supplier<MemoryData> srcMem = () -> memory1;
 * Supplier<MemoryData> dstMem = () -> memory2;
 * Supplier<Runnable> copy2 = copy(srcMem, dstMem, 1000);
 * }</pre>
 *
 * <h2>Named Copy Operations</h2>
 *
 * <p>Copy operations can be named for debugging and profiling:</p>
 * <pre>{@code
 * Supplier<Runnable> copyOp = copy(
 *     "copyInputToGPU",
 *     source,
 *     target,
 *     1000
 * );
 * // Name appears in logs and profiling data
 * }</pre>
 *
 * <h2>Common Patterns</h2>
 *
 * <h3>Batch Assignment</h3>
 * <pre>{@code
 * public class Batch implements MemoryDataFeatures {
 *     public void updateAll(List<Producer<PackedCollection>> destinations,
 *                           Producer<PackedCollection> value) {
 *         for (Producer<PackedCollection> dest : destinations) {
 *             a(1000, dest, value).get().run();
 *         }
 *     }
 * }
 * }</pre>
 *
 * <h3>Pipeline with Copies</h3>
 * <pre>{@code
 * // Stage 1: Copy input to GPU
 * copy("cpuToGpu", cpuMemory, gpuMemory, size).get().run();
 *
 * // Stage 2: Process on GPU
 * processOnGPU(gpuMemory);
 *
 * // Stage 3: Copy result back to CPU
 * copy("gpuToCpu", gpuMemory, cpuMemory, size).get().run();
 * }</pre>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see Assignment
 */
public interface MemoryDataFeatures {
	/**
	 * Creates an {@link Assignment} operation that assigns the value producer's output to the result producer.
	 *
	 * @param memLength The memory length in elements
	 * @param result The destination producer
	 * @param value The source value producer
	 * @param <T> The type of {@link MemoryData}
	 * @return An assignment operation that can be compiled and executed
	 */
	default <T extends MemoryData> Assignment<T> a(int memLength,
												   Producer<T> result,
												   Producer<T> value) {
		return new Assignment<>(memLength, result, value);
	}

	/**
	 * Creates a memory copy operation from source to target.
	 *
	 * <p>The copy is an {@link Assignment}.</p>
	 *
	 * @param source Supplier providing the source memory
	 * @param target Supplier providing the target memory
	 * @param length Number of elements to copy
	 * @return A supplier that produces a runnable copy operation
	 */
	default Supplier<Runnable> copy(Supplier<MemoryData> source, Supplier<MemoryData> target, int length) {
		return copy(null, source, target, length);
	}

	/**
	 * Creates a named memory copy operation from source to target.
	 *
	 * <p>The copy is an {@link Assignment}. The name is used for debugging and profiling.</p>
	 *
	 * <p>The suppliers are called each time the copy runs, so the memory they return may change from
	 * one run to the next. They are for memory that already exists: a supplier that evaluates a
	 * {@link Producer} hides that computation from optimization, and may run it before the work
	 * ahead of the copy has completed. Copy a computed value with
	 * {@link #copy(String, Producer, Producer, int)} instead.</p>
	 *
	 * @param name Optional name for the copy operation (for debugging/profiling)
	 * @param source Supplier providing the source memory
	 * @param target Supplier providing the target memory
	 * @param length Number of elements to copy
	 * @return A supplier that produces a runnable copy operation
	 */
	default Supplier<Runnable> copy(String name, Supplier<MemoryData> source, Supplier<MemoryData> target, int length) {
		return copy(name, new DynamicProducerForMemoryData<>(source, length),
				new DynamicProducerForMemoryData<>(target, length), length);
	}

	/**
	 * Creates a memory copy operation from source producer to target producer.
	 *
	 * <p>The copy is an {@link Assignment}.</p>
	 *
	 * @param source Producer that outputs the source memory
	 * @param target Producer that outputs the target memory
	 * @param length Number of elements to copy
	 * @return A supplier that produces a runnable copy operation
	 */
	default Supplier<Runnable> copy(Producer<? extends MemoryData> source,
									Producer<? extends MemoryData> target, int length) {
		return copy(null, source, target, length);
	}

	/**
	 * Creates a named memory copy operation from source producer to target producer.
	 *
	 * <p>The copy is an {@link Assignment}. The name is used for debugging and profiling.</p>
	 *
	 * <p>The {@link Assignment} has one kernel thread per element of a target that is {@link Countable}
	 * or has a {@link Shape}, so its kernel is the same size whatever the length. A target that reports
	 * no count is written by one thread, whose length cannot exceed
	 * {@link io.almostrealism.scope.ScopeSettings#maxStatements}. An {@link Assignment} writes its whole
	 * destination, so a target with more elements than {@code length} is rejected rather than
	 * overwritten beyond the requested length; to copy into part of a longer target, copy into a
	 * range of it.</p>
	 *
	 * @param name Optional name for the copy operation (for debugging/profiling)
	 * @param source Producer that outputs the source memory
	 * @param target Producer that outputs the target memory
	 * @param length Number of elements to copy
	 * @return A supplier that produces a runnable copy operation
	 * @throws IllegalArgumentException if the shape of the source or target has fewer elements than
	 *                                  {@code length}, or the {@link Assignment} cannot write
	 *                                  exactly {@code length} elements of the target
	 */
	default Supplier<Runnable> copy(String name, Producer<? extends MemoryData> source,
									Producer<? extends MemoryData> target, int length) {
		if (source instanceof Shape && ((Shape<?>) source).getShape().getTotalSizeLong() < length) {
			throw new IllegalArgumentException("Source has fewer than " + length + " elements");
		} else if (target instanceof Shape && ((Shape<?>) target).getShape().getTotalSizeLong() < length) {
			throw new IllegalArgumentException("Target has fewer than " + length + " elements");
		}

		Producer from = source instanceof Shape ? (Producer) ((Shape<?>) source).traverseEach() : source;
		Producer to = target instanceof Shape ? (Producer) ((Shape<?>) target).traverseEach() : target;

		long count = Countable.countLong(to);
		if (length % count != 0) {
			throw new IllegalArgumentException("Cannot copy " + length +
					" elements into a target with " + count);
		}

		Assignment<MemoryData> assignment = a(Math.toIntExact(length / count), to, from);
		if (name != null) assignment.getMetadata().setShortDescription(name);
		return assignment;
	}
}
