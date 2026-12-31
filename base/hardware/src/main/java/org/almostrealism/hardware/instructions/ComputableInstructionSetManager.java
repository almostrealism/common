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

package org.almostrealism.hardware.instructions;

import io.almostrealism.code.Computation;
import org.almostrealism.hardware.kernel.CompiledKernelStructureContext;
import org.almostrealism.hardware.mem.AggregateLayout;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;

/**
 * Extended {@link InstructionSetManager} that tracks output argument location for each operation.
 *
 * <p>{@link ComputableInstructionSetManager} adds metadata tracking for operations that write results
 * to specific output arguments. This is critical for:</p>
 * <ul>
 *   <li><strong>Argument routing:</strong> Knowing which argument receives the output</li>
 *   <li><strong>Memory management:</strong> Preallocating output buffers</li>
 *   <li><strong>Process trees:</strong> Connecting outputs to downstream inputs</li>
 * </ul>
 *
 * <h2>Output Argument Index</h2>
 *
 * <p>The output argument index identifies which parameter in the operation's argument list
 * receives the computed result:</p>
 *
 * <pre>{@code
 * // Operation signature: add(input1, input2, output)
 * // Output argument index = 2 (zero-based)
 *
 * ComputableInstructionSetManager<K> manager = ...;
 * int outputIndex = manager.getOutputArgumentIndex(key);  // Returns 2
 * }</pre>
 *
 * <h2>Output Offset</h2>
 *
 * <p>The output offset specifies the starting position within the output argument's memory region
 * where results are written. This enables multiple operations to write to different sections
 * of the same buffer:</p>
 *
 * <pre>{@code
 * // Two operations writing to different offsets in the same output buffer:
 * operation1.getOutputOffset(key1);  // Returns 0
 * operation2.getOutputOffset(key2);  // Returns 1024
 * }</pre>
 *
 * <h2>Usage in Process Trees</h2>
 *
 * <p>{@link ComputableInstructionSetManager} is essential for wiring together {@link io.almostrealism.compute.Process}
 * trees, where outputs from one operation feed into inputs of another:</p>
 *
 * <pre>{@code
 * // Build computation graph
 * Process<?, Matrix> matmul = matmul(a, b);
 * Process<?, Matrix> add = add(matmul, c);
 *
 * // Compile to operations
 * ComputableInstructionSetManager<K> manager = ...;
 *
 * // Get matmul output location
 * int matmulOutputIndex = manager.getOutputArgumentIndex(matmulKey);
 * int matmulOffset = manager.getOutputOffset(matmulKey);
 *
 * // Wire to add input
 * ArgumentList addArgs = ...;
 * addArgs.getArgument(0).setSource(matmulOutputIndex, matmulOffset);
 * }</pre>
 *
 * <h2>Implementation Example</h2>
 *
 * <pre>{@code
 * public class MyInstructionSetManager
 *         implements ComputableInstructionSetManager<MyKey> {
 *
 *     private Map<MyKey, Integer> outputIndices = new HashMap<>();
 *     private Map<MyKey, Integer> outputOffsets = new HashMap<>();
 *
 *     @Override
 *     public int getOutputArgumentIndex(MyKey key) {
 *         return outputIndices.getOrDefault(key, -1);
 *     }
 *
 *     @Override
 *     public int getOutputOffset(MyKey key) {
 *         return outputOffsets.getOrDefault(key, 0);
 *     }
 * }
 * }</pre>
 *
 * @param <K> The {@link ExecutionKey} type used for operation lookup
 * @see InstructionSetManager
 * @see ScopeInstructionsManager
 * @see org.almostrealism.hardware.arguments.ProcessArgumentMap
 */
public interface ComputableInstructionSetManager<K extends ExecutionKey> extends InstructionSetManager<K> {
	/**
	 * Returns the index of the output argument for the given operation.
	 *
	 * @param key The execution key identifying the operation
	 * @return The zero-based index of the output argument, or -1 if not set
	 */
	int getOutputArgumentIndex(K key);

	/**
	 * Returns the offset within the output argument where results are written.
	 *
	 * @param key The execution key identifying the operation
	 * @return The byte offset within the output argument's memory region
	 */
	int getOutputOffset(K key);

	/**
	 * Records the layout of the compiled kernel's aggregate argument: the replacement positions
	 * the generated source addresses, and which aggregated slices the kernel may write and read.
	 *
	 * <p>Folded arguments are addressed by the generated source at fixed positions within the
	 * single aggregate parameter, so those positions are part of the compiled kernel's
	 * identity — while per-argument element counts travel with each dispatch and are not (see
	 * {@link MemoryDataArgumentMap#describeAggregatePositions()}). The layout is recorded by the
	 * operation that compiles the scope, immediately after compilation (see
	 * {@link MemoryDataArgumentMap#limitCopiesTo(io.almostrealism.scope.Scope)}), and is a property
	 * of the compiled kernel rather than of any one operation using it: every operation reusing
	 * these instructions is verified against its positions and limits its copies to its slices.</p>
	 *
	 * @param layout the layout read off the compiled scope by the compiling operation's argument map
	 */
	void setAggregateLayout(AggregateLayout layout);

	/**
	 * Returns the layout of the compiled kernel's aggregate argument, or null if no compilation
	 * has recorded it yet.
	 *
	 * <p>An operation reusing these instructions must reproduce its positions exactly (see
	 * {@link MemoryDataArgumentMap#reproduces(AggregateLayout)}); a difference means two distinct
	 * kernels were matched to one signature — an instruction cache collision — and the reuse must
	 * fail with an exception rather than proceed.</p>
	 *
	 * @return the recorded layout, or null
	 */
	AggregateLayout getAggregateLayout();

	/**
	 * Returns whether the compiled kernel may write the argument at the given position of its
	 * argument list, as {@link io.almostrealism.scope.Scope#getWrittenArguments() read off} the
	 * scope the instructions are compiled from. Like the {@link #getAggregateLayout() aggregate
	 * layout}, this is a property of the compiled kernel rather than of any one operation using it:
	 * every operation reusing these instructions binds its memory to the same arguments, so it copies
	 * back from a staged argument only what the kernel may have written to it.
	 *
	 * <p>Nothing is known about what the kernel writes before its scope is compiled, so until then
	 * every argument may be written. That conservative answer is also what this method gives for
	 * a manager that does not analyze its scope; one that does overrides it.</p>
	 *
	 * @param index the position of the argument
	 * @return true if the compiled kernel may write the argument
	 */
	default boolean isArgumentWritten(int index) {
		return true;
	}

	/**
	 * Returns whether the compiled kernel {@link
	 * io.almostrealism.scope.Scope#isReadApart(io.almostrealism.scope.ArrayVariable,
	 * io.almostrealism.scope.ArrayVariable) may read} the argument at the given position of its
	 * argument list apart from its output, so that the two cannot share memory. Like
	 * {@link #isArgumentWritten(int)}, this is a property of the compiled kernel, and the answer
	 * is {@code true} unless the scope has been analyzed.
	 *
	 * @param index the position of the argument
	 * @return true if the compiled kernel may read the argument apart from its output
	 */
	default boolean isArgumentReadApart(int index) {
		return true;
	}

	/**
	 * Returns the {@link CompiledKernelStructureContext} of this manager's compiled
	 * instructions, creating it on first request.
	 *
	 * <p>The context owns the kernel structure resources the compiled code references
	 * (series cache, traversal operations), so it is created and destroyed by this
	 * manager — the owner of the instructions — and lives exactly as long as they do.
	 * The computation supplied on the first request determines the context's structure;
	 * later requests return the same context, which is sound because instructions are
	 * only ever shared between computations with equal signatures, whose structural
	 * inputs are identical.</p>
	 *
	 * @param computation the computation the instructions are compiled from
	 * @return the structure context of the compiled instructions
	 */
	CompiledKernelStructureContext getKernelStructureContext(Computation<?> computation);
}
