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

package org.almostrealism.collect.computations;

import io.almostrealism.collect.ArithmeticSequenceExpression;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;

import java.util.List;
import java.util.stream.IntStream;

/**
 * A computation that generates arithmetic sequences (linear sequences) with configurable
 * initial value and rate of change.
 *
 * <p>This class extends {@link TraversableExpressionComputation} to produce sequences of
 * values that follow the pattern: {@code value[i] = initial + i * rate}. It is commonly
 * used for generating index sequences, positional encodings, and other linearly-varying
 * values in computational graphs.</p>
 *
 * <h2>Arithmetic Sequence Formula</h2>
 * <p>For a sequence with initial value {@code a0} and rate {@code r}, the i-th element is:</p>
 * <pre>
 * ai = a0 + i x r
 * </pre>
 *
 * <h2>Common Use Cases</h2>
 * <ul>
 *   <li><strong>Index Sequences:</strong> [0, 1, 2, 3, ...] for array indexing</li>
 *   <li><strong>Position Encodings:</strong> Linearly-varying positional information</li>
 *   <li><strong>Range Generation:</strong> [start, start+step, start+2*step, ...]</li>
 *   <li><strong>Testing/Debugging:</strong> Predictable test data patterns</li>
 * </ul>
 *
 * <h2>Fixed Count vs Dynamic Count</h2>
 * <p>The {@link #fixedCount} parameter controls shape behavior:</p>
 * <ul>
 *   <li><strong>Fixed Count (true):</strong> Sequence length is determined by shape at construction time</li>
 *   <li><strong>Dynamic Count (false):</strong> Sequence length can be determined at runtime</li>
 * </ul>
 *
 * <h2>Usage Examples</h2>
 *
 * <p><strong>Simple index sequence [0, 1, 2, ...]:</strong></p>
 * <pre>{@code
 * ArithmeticSequenceComputation<PackedCollection> indices =
 *     new ArithmeticSequenceComputation<>(shape(10), 0.0);
 * PackedCollection result = indices.get().evaluate();
 * // Result: [0.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0]
 * }</pre>
 *
 * <p><strong>Sequence starting at 10 with step 2:</strong></p>
 * <pre>{@code
 * ArithmeticSequenceComputation<PackedCollection> seq =
 *     new ArithmeticSequenceComputation<>(shape(5), true, 10.0, 2.0);
 * PackedCollection result = seq.get().evaluate();
 * // Result: [10.0, 12.0, 14.0, 16.0, 18.0]
 * }</pre>
 *
 * <p><strong>Negative rate (descending sequence):</strong></p>
 * <pre>{@code
 * ArithmeticSequenceComputation<PackedCollection> descending =
 *     new ArithmeticSequenceComputation<>(shape(6), true, 100.0, -10.0);
 * PackedCollection result = descending.get().evaluate();
 * // Result: [100.0, 90.0, 80.0, 70.0, 60.0, 50.0]
 * }</pre>
 *
 * <p><strong>Scaling a sequence:</strong></p>
 * <pre>{@code
 * ArithmeticSequenceComputation<PackedCollection> original =
 *     new ArithmeticSequenceComputation<>(shape(4), 1.0);
 * CollectionProducer scaled = original.multiply(5.0);
 * // Original: [1.0, 2.0, 3.0, 4.0]
 * // Scaled:   [5.0, 10.0, 15.0, 20.0]
 * }</pre>
 *
 * <h2>Performance Characteristics</h2>
 * <ul>
 *   <li><strong>Memory:</strong> O(n) where n is the sequence length</li>
 *   <li><strong>Computation:</strong> O(n) generation, can be optimized in kernel code</li>
 *   <li><strong>Kernel Optimization:</strong> Simple arithmetic enables efficient GPU/CPU kernels</li>
 *   <li><strong>Direct Evaluation:</strong> Falls back to Java stream for non-kernel execution</li>
 * </ul>
 *
 * <h2>Implementation Notes</h2>
 * <p>The {@link #getExpression(TraversableExpression...)} method creates an
 * {@link ArithmeticSequenceExpression} using both the {@code initial} value and
 * the {@code rate}, correctly generating {@code initial + rate * index} in kernel code.</p>
 *
 * @see TraversableExpressionComputation
 * @see ArithmeticSequenceExpression
 * @see org.almostrealism.collect.CollectionFeatures#integers(int)
 *
 * @author Michael Murray
 */
public class ArithmeticSequenceComputation extends TraversableExpressionComputation {
	/**
	 * Controls how {@link #get()} produces the sequence.
	 *
	 * <p>When {@code true}, a native kernel is compiled for the sequence, exactly like any other
	 * {@link TraversableExpressionComputation}. When {@code false} (the default), the sequence is
	 * generated on the host with a Java stream. Index sequences are pervasive, and each distinct
	 * {@code (shape, initial, rate)} would otherwise reserve a slot in the finite native operator
	 * pool; the host path avoids that while still supporting {@link Evaluable#into(Object)} so it
	 * composes with destination-based evaluation.</p>
	 */
	public static boolean enableKernel = false;

	/**
	 * Whether the sequence length is fixed at construction time (true) or
	 * can be determined dynamically at runtime (false).
	 */
	private final boolean fixedCount;

	/**
	 * The initial value (first element) of the arithmetic sequence.
	 */
	private final double initial;

	/**
	 * The rate of change (step size) between consecutive elements.
	 */
	private final double rate;

	/**
	 * Constructs a single-element arithmetic sequence with the specified initial value.
	 *
	 * <p>This constructor creates a sequence of length 1 with dynamic count (not fixed),
	 * containing only the initial value. The rate defaults to 1, though it's not used
	 * for a single-element sequence.</p>
	 *
	 * @param initial The value of the single element
	 */
	public ArithmeticSequenceComputation(double initial) {
		this(new TraversalPolicy(1), false, initial);
	}

	/**
	 * Constructs an arithmetic sequence with the specified shape, starting at the
	 * initial value with a rate of 1.
	 *
	 * <p>This constructor creates a fixed-count sequence (length determined by shape)
	 * with unit steps: {@code [initial, initial+1, initial+2, ...]}.</p>
	 *
	 * @param shape The {@link TraversalPolicy} defining the sequence length and shape
	 * @param initial The starting value of the sequence
	 */
	public ArithmeticSequenceComputation(TraversalPolicy shape, double initial) {
		this(shape, true, initial, 1);
	}

	/**
	 * Constructs an arithmetic sequence with the specified shape and initial value,
	 * using a rate of 1.
	 *
	 * <p>This constructor allows specification of whether the count is fixed or dynamic.
	 * The sequence has unit steps: {@code [initial, initial+1, initial+2, ...]}.</p>
	 *
	 * @param shape The {@link TraversalPolicy} defining the sequence length and shape
	 * @param fixedCount Whether the sequence length is fixed (true) or dynamic (false)
	 * @param initial The starting value of the sequence
	 */
	public ArithmeticSequenceComputation(TraversalPolicy shape, boolean fixedCount, double initial) {
		this(shape, fixedCount, initial, 1);
	}

	/**
	 * Constructs an arithmetic sequence with full control over all parameters.
	 *
	 * <p>This is the primary constructor that accepts all configuration parameters.
	 * The resulting sequence follows the formula: {@code value[i] = initial + i * rate}.</p>
	 *
	 * @param shape The {@link TraversalPolicy} defining the sequence length and shape
	 * @param fixedCount Whether the sequence length is fixed (true) or dynamic (false)
	 * @param initial The starting value of the sequence
	 * @param rate The step size between consecutive elements
	 */
	public ArithmeticSequenceComputation(TraversalPolicy shape, boolean fixedCount, double initial, double rate) {
		super("linearSeq", shape);
		this.fixedCount = fixedCount;
		this.initial = initial;
		this.rate = rate;
		init();
	}

	/**
	 * Creates a new arithmetic sequence by scaling this sequence by the specified factor.
	 *
	 * <p>Both the initial value and the rate are multiplied by the factor, resulting in
	 * a sequence where every element is {@code factor} times the corresponding element
	 * in the original sequence:</p>
	 * <pre>
	 * original[i] = initial + i x rate
	 * scaled[i]   = (initial x factor) + i x (rate x factor)
	 *             = factor x (initial + i x rate)
	 *             = factor x original[i]
	 * </pre>
	 *
	 * <p>Scaling by zero (or scaling a sequence whose values are all zero) collapses to a
	 * {@link CollectionZerosComputation} rather than a degenerate sequence, so the result
	 * is recognized as zero ({@code Algebraic.isZero}) by downstream algebraic
	 * optimizations — matching the behavior of the general multiplication path.</p>
	 *
	 * @param factor The scaling factor to apply
	 * @return A producer for the scaled sequence, or a {@link CollectionZerosComputation}
	 *         when every scaled value is zero
	 */
	@Override
	public CollectionProducer multiply(double factor) {
		if (initial * factor == 0.0 && rate * factor == 0.0) {
			return new CollectionZerosComputation(getShape());
		}

		return new ArithmeticSequenceComputation(getShape(), fixedCount, initial * factor, rate * factor);
	}

	/**
	 * Returns whether this sequence has a fixed count determined at construction time.
	 *
	 * <p>When {@code true}, the sequence length is determined by the {@link TraversalPolicy}
	 * shape at construction. When {@code false}, the length can be determined dynamically
	 * at runtime based on the output buffer size.</p>
	 *
	 * @return {@code true} if the count is fixed, {@code false} if dynamic
	 */
	@Override
	public boolean isFixedCount() { return fixedCount; }

	/**
	 * Returns {@code false} although a sequence is always {@link #isConstant() constant}. The two
	 * answers do not conflict: its values never change, which is what {@link #isConstant()}
	 * reports, but storing them in a buffer is never worthwhile, which is what this method
	 * reports (see {@link CollectionProducer#isMaterializableConstant()}).
	 *
	 * <p>There are two reasons not to store them. Each value is {@code initial + rate * index}, so
	 * computing it costs no more than reading it from memory. A buffer would also round every value
	 * to its own precision: past {@code 2^24} a single-precision buffer can no longer hold each
	 * index exactly, and a consumer such as {@code integers(0, n).mod(k)} would compute its result
	 * from the rounded values instead of the exact index.</p>
	 *
	 * <p>The effect is that a sequence of any length stays an expression in the kernel that reads
	 * it, and is never isolated for its size. It is still treated as a constant everywhere
	 * else.</p>
	 *
	 * @return Always {@code false}
	 */
	@Override
	public boolean isMaterializableConstant() { return false; }

	/**
	 * Returns a signature that includes the {@code initial} and {@code rate} constants,
	 * ensuring that arithmetic sequences with different constants produce different
	 * compiled kernels rather than sharing a cached kernel from the instruction cache.
	 *
	 * <p>Without this override, the instruction cache would key only on operation type
	 * and shape, causing two sequences with different rates (e.g., from different
	 * {@code theta} values in RoPE frequency computation) to receive the same cached
	 * kernel and produce incorrect results.</p>
	 *
	 * @return A signature string that includes the constant values, or null if the
	 *         parent signature is null
	 */
	@Override
	public String signature() {
		String signature = super.signature();
		if (signature == null) return null;
		return signature + "{" + initial + "," + rate + "}";
	}

	/**
	 * Creates the expression for generating arithmetic sequence values.
	 *
	 * <p>Returns an {@link ArithmeticSequenceExpression} with the configured initial value
	 * and rate, producing the sequence {@code initial + rate * index} for each kernel index.</p>
	 *
	 * @param args Array of {@link TraversableExpression}s (not used for sequence generation)
	 * @return An {@link ArithmeticSequenceExpression} for kernel code generation
	 */
	@Override
	protected CollectionExpression getExpression(TraversableExpression... args) {
		return new ArithmeticSequenceExpression(getShape(), initial, rate);
	}

	/**
	 * Returns an {@link Evaluable} for the sequence. When {@link #enableKernel} is set the compiled
	 * kernel path of the superclass is used; otherwise the sequence is produced on the host, which
	 * avoids reserving a native operator slot per distinct sequence.
	 *
	 * <p>The host evaluable supports {@link Evaluable#into(Object)}: it writes the generated values
	 * into an existing destination with a {@link MemoryData} copy rather than compiling a kernel, so
	 * {@code sequence.into(dest).evaluate()} works without native compilation. The collection the
	 * values are generated in is released once they are copied. The host evaluable creates its
	 * destinations with this computation's own {@link #createDestination(int)}, so a destination
	 * is sized identically whichever of the two evaluables provides it; an operation evaluating
	 * the sequence as one of its arguments can then own the result and release it with the
	 * invocation rather than leaving it to nobody.</p>
	 *
	 * @return an {@link Evaluable} producing the arithmetic sequence
	 */
	@Override
	public Evaluable<PackedCollection> get() {
		if (enableKernel) {
			return super.get();
		}

		return new Evaluable<>() {
			@Override
			public PackedCollection evaluate(Object... args) {
				return pack(values());
			}

			@Override
			public Multiple<PackedCollection> createDestination(int size) {
				return ArithmeticSequenceComputation.this.createDestination(size);
			}

			@Override
			public Multiple<PackedCollection> createDestinationFor(Object... args) {
				return ArithmeticSequenceComputation.this.createDestination(getShape().getCount());
			}

			@Override
			public boolean acceptsDestination(Object destination, Object... args) {
				return destination instanceof MemoryData &&
						((MemoryData) destination).getMemLength() == getShape().getTotalSize();
			}

			@Override
			public Evaluable<PackedCollection> into(Object destination) {
				return args -> {
					PackedCollection sequence = pack(values());

					try {
						((MemoryData) destination).setFrom(0, sequence, 0, sequence.getMemLength());
					} finally {
						sequence.destroy();
					}

					return (PackedCollection) destination;
				};
			}
		};
	}

	/**
	 * Computes the sequence values on the host as {@code value[i] = initial + i * rate}.
	 *
	 * @return the host array of sequence values
	 */
	private double[] values() {
		return IntStream.range(0, getShape().getTotalSize())
				.mapToDouble(i -> initial + i * rate).toArray();
	}

	/**
	 * Generates a computation with the specified child processes.
	 *
	 * <p>For arithmetic sequences, there are no child processes (the sequence is
	 * self-generating), so this method simply returns this computation unchanged.</p>
	 *
	 * @param children List of child {@link Process} instances (ignored)
	 * @return This computation (arithmetic sequences have no children to update)
	 */
	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		return this;
	}
}
