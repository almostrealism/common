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

package org.almostrealism.collect;

import io.almostrealism.code.MemoryProvider;
import io.almostrealism.collect.Algebraic;
import io.almostrealism.collect.CollectionProducerBase;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.calculus.ReduceAxis;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Core interface for producers that generate {@link PackedCollection} instances through computational graphs.
 *
 * <p>
 * {@link CollectionProducer} is the fundamental building block for all collection-based computations
 * in the Almost Realism framework. It provides a rich API for building complex computational graphs
 * through method chaining, supporting:
 * <ul>
 *   <li><b>Shape transformations:</b> reshape, traverse, transpose, subset</li>
 *   <li><b>Arithmetic operations:</b> add, subtract, multiply, divide, pow, sqrt, exp, log</li>
 *   <li><b>Statistical operations:</b> sum, mean, variance, max, min, magnitude</li>
 *   <li><b>Comparison operations:</b> greaterThan, lessThan, and (logical)</li>
 *   <li><b>Advanced transformations:</b> repeat, enumerate, permute, pad, map, reduce</li>
 *   <li><b>Automatic differentiation:</b> delta, grad for gradient computation</li>
 * </ul>
 *
 * <h2>Core Design Principles</h2>
 * <ul>
 *   <li><b>Immutable Operations:</b> All operations return new producers, never modifying the original</li>
 *   <li><b>Deferred Execution:</b> Operations build a computational graph; actual computation happens on evaluation</li>
 *   <li><b>Hardware Acceleration:</b> Computations compile to optimized kernels for CPU/GPU execution</li>
 *   <li><b>Type Safety:</b> Shape information is tracked through the type system where possible</li>
 * </ul>
 *
 * <h2>Method Chaining Example</h2>
 * <pre>{@code
 * // Build a computation graph through method chaining
 * CollectionProducer input = v(Vector.class);
 * CollectionProducer result = input
 *     .reshape(shape(10, 3))      // Reshape to 10x3
 *     .subtract(input.mean(0))    // Subtract mean along axis 0
 *     .divide(input.variance(0))  // Divide by variance
 *     .pow(2.0)                   // Square all elements
 *     .sum();                     // Sum all elements
 *
 * // Execute the graph
 * PackedCollection output = result.get().evaluate();
 * }</pre>
 *
 * <h2>Shape Operations</h2>
 * <p>
 * Shape operations manipulate the traversal policy without changing data:
 * </p>
 * <pre>{@code
 * CollectionProducer x = ...; // shape (2, 3, 4)
 *
 * x.reshape(shape(6, 4))           // Reshape to 6x4
 * x.traverse(1)                    // Traverse along axis 1
 * x.transpose()                    // Transpose matrix (2D only)
 * x.subset(shape(2, 2), 0, 1)      // Extract 2x2 subset starting at (0,1)
 * }</pre>
 *
 * <h2>Arithmetic Operations</h2>
 * <p>
 * Element-wise arithmetic with automatic broadcasting:
 * </p>
 * <pre>{@code
 * CollectionProducer a = ...;
 * CollectionProducer b = ...;
 *
 * a.add(b)           // Element-wise addition
 * a.add(5.0)         // Add scalar to all elements
 * a.multiply(b)      // Element-wise multiplication
 * a.divide(2.0)      // Divide all elements by 2
 * a.pow(2.0)         // Square all elements
 * a.sqrt()           // Square root
 * a.exp()            // e^x
 * a.log()            // ln(x)
 * }</pre>
 *
 * <h2>Statistical Operations</h2>
 * <p>
 * Reduction operations with optional axis specification:
 * </p>
 * <pre>{@code
 * CollectionProducer data = ...; // shape (10, 5)
 *
 * data.sum()         // Sum all elements -> shape (1)
 * data.sum(0)        // Sum along axis 0 -> shape (5)
 * data.mean()        // Mean of all elements
 * data.mean(1)       // Mean along axis 1 -> shape (10)
 * data.variance()    // Variance
 * data.max()         // Maximum value
 * data.magnitude()   // L2 norm
 * }</pre>
 *
 * <h2>Comparison and Logical Operations</h2>
 * <p>
 * Boolean operations that produce 1.0 (true) or 0.0 (false):
 * </p>
 * <pre>{@code
 * CollectionProducer x = ...;
 * CollectionProducer y = ...;
 *
 * x.greaterThan(y)           // 1.0 where x > y, 0.0 elsewhere
 * x.lessThan(y)              // 1.0 where x < y, 0.0 elsewhere
 * x.and(y)                   // 1.0 where both non-zero
 *
 * // Conditional selection
 * x.greaterThan(y, trueVal, falseVal)  // Select based on comparison
 * }</pre>
 *
 * <h2>Advanced Transformations</h2>
 * <pre>{@code
 * CollectionProducer x = ...; // shape (3, 4)
 *
 * x.repeat(5)                // Repeat along axis 0 -> shape (15, 4)
 * x.enumerate(10)            // Enumerate indices -> shape (10)
 * x.permute(1, 0)            // Permute dimensions -> shape (4, 3)
 * x.pad(1, 2)                // Add padding -> shape (5, 8)
 * x.map(elem -> elem.pow(2)) // Map function over elements
 * }</pre>
 *
 * <h2>Automatic Differentiation</h2>
 * <p>
 * Compute gradients for backpropagation:
 * </p>
 * <pre>{@code
 * CollectionProducer x = v(PackedCollection.class);
 * CollectionProducer y = x.pow(2).sum();
 *
 * // Compute dy/dx
 * CollectionProducer gradient = y.delta(x);
 * // Result: 2x (derivative of x^2)
 * }</pre>
 *
 * @author  Michael Murray
 * @see CollectionProducerBase
 * @see MatrixFeatures
 * @see PackedCollection
 * @see CollectionProducerComputation
 */
public interface CollectionProducer extends
		CollectionProducerBase<PackedCollection, CollectionProducer>,
		MatrixFeatures {

	/**
	 * Indicates whether the value of this producer, once it is large, should be computed one time
	 * into a buffer that its consumers read, instead of being recomputed from the index by each
	 * consumer for each element it reads.
	 *
	 * <p><b>How this differs from {@link #isConstant()}.</b> The two methods answer different
	 * questions. {@link #isConstant()} states a <em>fact about the value</em>: it depends on no
	 * runtime input, so every evaluation gives the same result. This method makes a <em>judgement
	 * of cost</em> about a value already known to be constant: whether a stored copy is better than
	 * the formula. It is therefore never {@code true} for a producer that is not constant, but it
	 * is {@code false} for some that are:</p>
	 * <ul>
	 *   <li><b>Not constant</b> (this is {@code false} too): the value can change between
	 *       evaluations, so a stored copy could be out of date.</li>
	 *   <li><b>Constant and materializable:</b> the formula costs more than a memory read, as the
	 *       sine of a sequence, {@code sin(integers(0, n))}, does. A large instance is computed
	 *       once.</li>
	 *   <li><b>Constant but not materializable:</b> the formula is as cheap as a memory read, or
	 *       cheaper, so a buffer would only use memory. A uniform fill such as {@code zeros(shape)}
	 *       or a repeated {@code c(2.0)}, and the sequence {@code integers(0, n)}, are of this
	 *       kind.</li>
	 * </ul>
	 *
	 * <p>In the last case, where the two methods disagree, the value is no less constant, and
	 * everything that relies on {@link #isConstant()} still applies: it may be folded into the
	 * operation that uses it, and a compiled operation that receives it as an argument evaluates
	 * it once and keeps the result. The only thing the {@code false} answer changes is
	 * {@link Process#optimize() optimization}: the producer is not made an isolation target
	 * <em>because of its size</em>, and remains an expression inside the kernel that reads it.
	 * Deciding that from {@link #isConstant()} alone would allocate a buffer for every large fill
	 * of zeros.</p>
	 *
	 * <p>The default is {@code true} for every constant that is not
	 * {@link Algebraic#isZero(Object) zero}; isolating a zero (for example a repeat of a zeros)
	 * would isolate the zeros it is built on. A producer whose own formula is trivial overrides this
	 * to return {@code false}. A producer that only selects from its inputs (a projection, a
	 * reshape, a comparison) is as cheap as they are, so it answers from what its inputs answer;
	 * this method is public so that it can ask them.</p>
	 *
	 * <p>Known limitation: a large composite built on an arithmetic sequence (for example
	 * {@code integers(0, n).multiply(2)}) is still materializable, so when its buffer is single
	 * precision the values past {@code 2^24} are rounded. Narrowing this rule to every leaf input
	 * would also stop real-valued tables derived from {@code integers()} from isolating, which
	 * is what the rule exists for; telling the two apart is a separate design decision.</p>
	 *
	 * @return {@code true} if this producer is constant and a large instance of it should be
	 *         isolated during {@link Process#optimize() optimization}
	 */
	default boolean isMaterializableConstant() {
		return isConstant() && !Algebraic.isZero(this);
	}

	@Override
	default CollectionProducer reshape(int... dims) {
		return CollectionProducerBase.super.reshape(dims);
	}

	@Override
	CollectionProducer reshape(TraversalPolicy shape);

	@Override
	CollectionProducer traverse(int axis);

	@Override
	default CollectionProducer consolidate() {
		return CollectionProducerBase.super.consolidate();
	}

	/**
	 * Repeats this collection the specified number of times along the traversal axis.
	 *
	 * @param repeat the number of repetitions
	 * @return a computation for the repeated collection
	 */
	default CollectionProducerComputation repeat(int repeat) {
		return repeat(repeat, this);
	}

	/**
	 * Repeats this collection the specified number of times along the given axis.
	 *
	 * @param axis   the axis along which to repeat
	 * @param repeat the number of repetitions
	 * @return a computation for the repeated collection
	 */
	default CollectionProducerComputation repeat(int axis, int repeat) {
		return repeat(axis, repeat, this);
	}

	/**
	 * Extracts a contiguous sub-region from this collection.
	 *
	 * @param shape    the shape of the desired subset
	 * @param position the starting position (per dimension) within this collection
	 * @return a producer for the extracted subset
	 */
	default CollectionProducer subset(TraversalPolicy shape, int... position) {
		return subset(shape, this, position);
	}

	/**
	 * Returns the transpose of this collection, as {@link SlicingFeatures#transpose(Producer)}
	 * produces it: a square diagonal 2D collection is returned as it is, a 2D collection whose
	 * {@link io.almostrealism.collect.TraversalOrdering} can describe its transpose (such as a
	 * sparse matrix in compressed-sparse-row form) is transposed without moving any element,
	 * and any other collection is transposed by enumerating along the traversal axis.
	 *
	 * @return a producer for the transposed collection
	 */
	default CollectionProducer transpose() {
		return transpose(this);
	}

	/**
	 * Returns the transpose of this collection along the specified axis.
	 *
	 * <p>The transpose is an enumeration, so a 2D collection transposed along axis 1 whose
	 * ordering can describe its transpose stays sparse, as
	 * {@link SlicingFeatures#enumerate(TraversalPolicy, TraversalPolicy, Producer)} describes.</p>
	 *
	 * @param axis the axis to transpose along
	 * @return a producer for the transposed collection
	 */
	default CollectionProducer transpose(int axis) {
		CollectionProducer result = traverse(axis - 1).enumerate(axis, 1);
		return result.reshape(shape(result).trim());
	}

	/**
	 * Enumerates this collection with windows of the specified length along axis 0.
	 *
	 * @param len the window length
	 * @return a computation for the enumerated collection
	 */
	default CollectionProducer enumerate(int len) {
		return enumerate(0, len, len, 1);
	}

	/**
	 * Enumerates this collection with windows of the specified length along the given axis.
	 *
	 * @param axis the axis along which to slide the window
	 * @param len  the window length
	 * @return a computation for the enumerated collection
	 */
	default CollectionProducer enumerate(int axis, int len) {
		return enumerate(axis, len, len, 1);
	}

	/**
	 * Enumerates this collection with the specified window length and stride along the given axis.
	 *
	 * @param axis   the axis along which to slide the window
	 * @param len    the window length
	 * @param stride the step size between window positions
	 * @return a computation for the enumerated collection
	 */
	default CollectionProducer enumerate(int axis, int len, int stride) {
		return enumerate(axis, len, stride, 1);
	}

	/**
	 * Enumerates this collection with the specified window length, stride, and repetition count
	 * along the given axis.
	 *
	 * @param axis   the axis along which to slide the window
	 * @param len    the window length
	 * @param stride the step size between window positions
	 * @param repeat the number of times to repeat each window
	 * @return a computation for the enumerated collection
	 */
	default CollectionProducer enumerate(int axis, int len, int stride, int repeat) {
		return enumerate(axis, len, stride, repeat, this);
	}

	/**
	 * Enumerates this collection using the specified window shape.
	 *
	 * @param shape the shape of each enumerated window
	 * @return a computation for the enumerated collection
	 */
	default CollectionProducer enumerate(TraversalPolicy shape) {
		return enumerate(shape, this);
	}

	/**
	 * Enumerates this collection using the specified window shape and stride shape.
	 *
	 * @param shape  the shape of each enumerated window
	 * @param stride the stride shape defining the step between windows
	 * @return a computation for the enumerated collection
	 */
	default CollectionProducer enumerate(TraversalPolicy shape, TraversalPolicy stride) {
		return enumerate(shape, stride, this);
	}

	/**
	 * Permutes the dimensions of this collection in the specified order.
	 *
	 * @param order the new dimension ordering (e.g., {1, 0} swaps dimensions)
	 * @return a computation for the permuted collection
	 */
	default CollectionProducer permute(int... order) {
		return permute(this, order);
	}

	/**
	 * Convenience method to apply symmetric padding to this collection.
	 * This method creates a {@link org.almostrealism.collect.computations.PackedCollectionPad}
	 * computation that adds the specified amount of zero-padding to each dimension.
	 * 
	 * <p><strong>Example:</strong></p>
	 * <pre>{@code
	 * CollectionProducer<?> input = ...; // 2x3 collection
	 * CollectionProducer<?> padded = input.pad(1, 2); // Results in 4x7 collection
	 * // Adds 1 unit of padding to each side of dimension 0: 2 + 1+1 = 4
	 * // Adds 2 units of padding to each side of dimension 1: 3 + 2+2 = 7
	 * }</pre>
	 * 
	 * @param depths Padding depth for each dimension. depths[i] specifies the amount of
	 *               zero-padding to add before and after the data in dimension i
	 * @return A CollectionProducerComputation that produces the padded collection
	 * 
	 * @see org.almostrealism.collect.computations.PackedCollectionPad
	 * @see org.almostrealism.collect.CollectionFeatures#pad(Producer, int...)
	 */
	default CollectionProducerComputation pad(int... depths) {
		return pad(this, depths);
	}

	/**
	 * Selects values from this collection at the given position indices.
	 *
	 * @param pos the position producers specifying which elements to retrieve
	 * @return a producer for the values at the given positions
	 */
	default CollectionProducer valueAt(Producer<PackedCollection>... pos) {
		return c(this, pos);
	}

	/**
	 * @deprecated Use {@link #repeat(int)}
	 */
	@Deprecated
	default CollectionProducer expand(int repeat) {
		return repeat(repeat, this).consolidate();
	}

	/**
	 * Adds the given producer to this collection element-wise.
	 *
	 * @param value the collection to add
	 * @return a producer for the element-wise sum
	 */
	default CollectionProducer add(Producer<PackedCollection> value) {
		return add(this, value);
	}

	/**
	 * Adds the given scalar value to every element of this collection.
	 *
	 * @param value the scalar to add
	 * @return a producer for the resulting collection
	 */
	default CollectionProducer add(double value) {
		return add(this, c(value));
	}

	/**
	 * Subtracts the given scalar value from every element of this collection.
	 *
	 * @param value the scalar to subtract
	 * @return a producer for the resulting collection
	 */
	default CollectionProducer subtract(double value) {
		return subtract(this, c(value));
	}

	/**
	 * Subtracts the given collection from this collection element-wise.
	 *
	 * @param value the collection to subtract
	 * @return a producer for the element-wise difference
	 */
	default CollectionProducer subtract(Producer<PackedCollection> value) {
		return subtract(this, value);
	}

	/**
	 * Subtracts the given collection from this collection element-wise, treating zero values
	 * in either operand as if they were the identity (ignoring them).
	 *
	 * @param value the collection to subtract
	 * @return a computation for the result
	 */
	default CollectionProducer subtractIgnoreZero(Producer<PackedCollection> value) {
		return subtractIgnoreZero(this, value);
	}

	/**
	 * Multiplies every element of this collection by the given scalar. Alias for {@link #multiply(double)}.
	 *
	 * @param <T>   the collection type
	 * @param value the scalar multiplier
	 * @return a producer for the scaled collection
	 */
	default <T extends PackedCollection> CollectionProducer mul(double value) {
		return multiply(value);
	}

	/**
	 * Multiplies every element of this collection by the given scalar. A producer with a
	 * representation of its own scaled values, such as an arithmetic sequence that rescales
	 * its parameters, overrides this to return that representation; otherwise the
	 * {@link #product(Producer, Producer) product} with the scalar is formed. Every
	 * scalar-by-collection product built by {@link #multiply(Producer, Producer)} goes
	 * through this method.
	 *
	 * <p>A constant small enough to be embedded in an expression (fewer than
	 * {@link ScopeSettings#maxConditionSize} elements, the same bound
	 * {@link CollectionCreationFeatures#c(PackedCollection)} applies) is scaled once, on the host, and embedded. A larger
	 * constant would only be embedded as a copied buffer, so folding it gains nothing and costs
	 * evaluating every element onto the Java heap; it is scaled by the product instead, as any
	 * other collection is.</p>
	 *
	 * @param <T>   the collection type
	 * @param value the scalar multiplier
	 * @return a producer for the scaled collection
	 */
	default <T extends PackedCollection> CollectionProducer multiply(double value) {
		if (value == 0) {
			return zeros(getShape());
		} else if (value == 1.0) {
			return this;
		} else if (value == -1.0) {
			return minus();
		} else if (isConstant() && getShape().getTotalSizeLong() < ScopeSettings.maxConditionSize) {
			return multiply(getShape(), value, get());
		}

		return product(this, c(value));
	}

	/**
	 * Multiplies this collection by the given producer element-wise. Alias for {@link #multiply(Producer)}.
	 *
	 * @param value the collection to multiply by
	 * @return a producer for the element-wise product
	 */
	default CollectionProducer mul(Producer<PackedCollection> value) {
		return multiply(value);
	}

	/**
	 * Multiplies this collection by the given producer element-wise.
	 *
	 * @param value the collection to multiply by
	 * @return a producer for the element-wise product
	 */
	default CollectionProducer multiply(Producer<PackedCollection> value) {
		return multiply(this, value);
	}

	/**
	 * Divides every element of this collection by the given scalar. Alias for {@link #divide(double)}.
	 *
	 * @param value the scalar divisor
	 * @return a producer for the resulting collection
	 */
	default CollectionProducer div(double value) {
		return divide(value);
	}

	/**
	 * Divides every element of this collection by the given scalar.
	 *
	 * @param value the scalar divisor
	 * @return a producer for the resulting collection
	 */
	default CollectionProducer divide(double value) {
		return divide(this, c(value));
	}

	/**
	 * Divides this collection by the given producer element-wise.
	 *
	 * @param value the collection to divide by
	 * @return a producer for the element-wise quotient
	 */
	default CollectionProducer divide(Producer<PackedCollection> value) {
		return divide(this, value);
	}

	/**
	 * Applies the square root to every element of this collection.
	 *
	 * @param <T> the collection type
	 * @return a producer for the element-wise square root
	 */
	default <T extends PackedCollection> CollectionProducer sqrt() {
		return sqrt(this);
	}

	/**
	 * Raises every element of this collection to the given power.
	 *
	 * @param <T>   the collection type
	 * @param value the exponent
	 * @return a producer for the element-wise power
	 */
	default <T extends PackedCollection> CollectionProducer pow(double value) {
		return pow(this, c(value));
	}

	/**
	 * Raises every element of this collection to the corresponding power in the given producer.
	 *
	 * @param value the exponent collection
	 * @return a producer for the element-wise power
	 */
	default CollectionProducer pow(Producer<PackedCollection> value) {
		return pow(this, value);
	}

	/**
	 * Returns the reciprocal of every element in this collection. This is
	 * {@link #reciprocal(Producer)} of this collection, the quotient {@code 1 / x}, which is also
	 * what {@code pow(-1.0)} builds.
	 *
	 * @return a producer for the element-wise reciprocal
	 */
	default CollectionProducer reciprocal() {
		return reciprocal(this);
	}

	/**
	 * Negates every element of this collection.
	 *
	 * @return a producer for the element-wise negation
	 */
	default CollectionProducer minus() {
		return minus(this);
	}

	/**
	 * Applies the natural exponential function (e^x) to every element of this collection.
	 *
	 * @return a producer for the element-wise exponential
	 */
	default CollectionProducer exp() {
		return exp(this);
	}

	/**
	 * Applies the natural exponential function to every element, treating zero inputs
	 * as producing zero outputs rather than 1.0.
	 *
	 * @return a producer for the element-wise exponential, with zero-ignoring behavior
	 */
	default CollectionProducer expIgnoreZero() {
		return expIgnoreZero(this);
	}

	/**
	 * Applies the natural logarithm to every element of this collection.
	 *
	 * @return a producer for the element-wise natural log
	 */
	default CollectionProducer log() {
		return log(this);
	}

	/**
	 * Squares every element of this collection.
	 *
	 * @return a producer for the element-wise square
	 */
	default CollectionProducer sq() {
		return sq(this);
	}

	/**
	 * Applies the absolute value to every element of this collection.
	 *
	 * @return a producer for the element-wise absolute value
	 */
	default CollectionProducer abs() {
		return abs(this);
	}

	/**
	 * Computes the magnitude (Euclidean norm) of this collection treated as a vector.
	 *
	 * @return a producer for the scalar magnitude
	 */
	default CollectionProducer magnitude() {
		return magnitude(this);
	}

	/**
	 * Computes the magnitude (Euclidean norm) along the specified axis.
	 *
	 * @param axis the axis along which to compute the magnitude
	 * @return a producer for the magnitude along the given axis
	 */
	default CollectionProducer magnitude(int axis) {
		return magnitude(traverse(axis, this));
	}

	/**
	 * Computes the cosine similarity between this collection and another of the same
	 * shape, reducing over all elements of both.
	 *
	 * @param other the collection to compare with
	 * @return a producer for the single-element cosine similarity
	 * @see ArithmeticFeatures#cosineSimilarity(Producer, Producer)
	 */
	default CollectionProducer cosineSimilarity(Producer<PackedCollection> other) {
		return cosineSimilarity(this, other);
	}

	/**
	 * Returns the maximum element along the specified axis.
	 *
	 * @param axis the axis to reduce over
	 * @return a computation for the maximum value along the axis
	 */
	default CollectionProducer max(int axis) {
		return max(traverse(axis, this));
	}

	/**
	 * Returns the maximum element across the entire collection.
	 *
	 * @return a computation for the maximum value
	 */
	default CollectionProducer max() {
		return max(this);
	}

	/**
	 * Returns the index of the maximum element in this collection.
	 *
	 * @return a computation for the index of the maximum value
	 */
	default CollectionProducer indexOfMax() {
		return indexOfMax(this);
	}

	/**
	 * Returns the minimum element along the specified axis.
	 *
	 * @param axis the axis to reduce over
	 * @return a computation for the minimum value along the axis
	 */
	default CollectionProducer min(int axis) {
		return min(traverse(axis, this));
	}

	/**
	 * Returns the minimum element across this collection.
	 *
	 * @return a computation for the minimum value
	 */
	default CollectionProducer min() {
		return min(this);
	}

	/**
	 * Applies element-wise modulo with the given scalar.
	 *
	 * @param mod the modulus value
	 * @return a producer for the element-wise modulo result
	 */
	default CollectionProducer mod(double mod) {
		return mod(this, c(mod));
	}

	/**
	 * Applies element-wise modulo with the given producer.
	 *
	 * @param mod the modulus collection
	 * @return a producer for the element-wise modulo result
	 */
	default CollectionProducer mod(Producer<PackedCollection> mod) {
		return mod(this, mod);
	}

	/**
	 * Computes the sum of all elements along the specified axis.
	 *
	 * @param axis the axis to sum over
	 * @return a producer for the summed result
	 */
	default CollectionProducer sum(int axis) {
		return sum(traverse(axis, this));
	}

	/**
	 * Computes the sum of all elements in this collection.
	 *
	 * @return a producer for the total sum
	 */
	default CollectionProducer sum() {
		return sum(this);
	}

	/**
	 * Computes the mean of all elements along the specified axis.
	 *
	 * @param axis the axis to average over
	 * @return a producer for the mean along the axis
	 */
	default CollectionProducer mean(int axis) {
		return mean(traverse(axis, this));
	}

	/**
	 * Computes the mean of all elements in this collection.
	 *
	 * @return a producer for the overall mean
	 */
	default CollectionProducer mean() {
		return mean(this);
	}

	/**
	 * Subtracts the mean along the specified axis from each element.
	 *
	 * @param axis the axis along which to compute and subtract the mean
	 * @return a producer for the mean-centered collection
	 */
	default CollectionProducer subtractMean(int axis) {
		return subtractMean(traverse(axis, this));
	}

	/**
	 * Subtracts the overall mean from each element of this collection.
	 *
	 * @return a producer for the mean-centered collection
	 */
	default CollectionProducer subtractMean() {
		return subtractMean(this);
	}

	/**
	 * Computes the variance of all elements along the specified axis.
	 *
	 * @param axis the axis along which to compute variance
	 * @return a producer for the variance along the axis
	 */
	default CollectionProducer variance(int axis) {
		return variance(traverse(axis, this));
	}

	/**
	 * Computes the variance of all elements in this collection.
	 *
	 * @return a producer for the overall variance
	 */
	default CollectionProducer variance() {
		return variance(this);
	}

	/**
	 * Applies the sigmoid function (1 / (1 + e^-x)) element-wise to this collection.
	 *
	 * @return a producer for the element-wise sigmoid
	 */
	default CollectionProducer sigmoid() {
		return sigmoid(this);
	}

	/**
	 * Returns the true value where this {@code > operand}, the false value elsewhere.
	 *
	 * @param operand    the collection to compare against
	 * @param trueValue  the value returned where the condition holds
	 * @param falseValue the value returned where the condition does not hold
	 * @return a producer for the conditional result
	 */
	default CollectionProducer greaterThan(Producer<PackedCollection> operand,
																		Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue) {
		return greaterThan(operand, trueValue, falseValue, false);
	}

	/**
	 * Returns the true value where this {@code > operand} (or {@code >=} if {@code includeEqual}),
	 * the false value elsewhere.
	 *
	 * @param operand      the collection to compare against
	 * @param trueValue    the value returned where the condition holds
	 * @param falseValue   the value returned where the condition does not hold
	 * @param includeEqual if true, the condition also includes equality
	 * @return a producer for the conditional result
	 */
	default CollectionProducer greaterThan(Producer<PackedCollection> operand,
																		Producer<PackedCollection> trueValue, Producer<PackedCollection> falseValue,
																		boolean includeEqual) {
		return greaterThan(this, operand, trueValue, falseValue, includeEqual);
	}

	/**
	 * Returns 1.0 where this {@code < operand}, 0.0 elsewhere.
	 *
	 * @param <T>     the collection type
	 * @param operand the collection or supplier to compare against
	 * @return a producer for the binary comparison result
	 */
	default <T extends PackedCollection> CollectionProducer lessThan(Supplier operand) {
		return lessThan(operand, false);
	}

	/**
	 * Returns 1.0 where this {@code < operand} (or {@code <=} if {@code includeEqual}), 0.0 elsewhere.
	 *
	 * @param <T>          the collection type
	 * @param operand      the collection or supplier to compare against
	 * @param includeEqual if true, the condition also includes equality
	 * @return a producer for the binary comparison result
	 */
	default <T extends PackedCollection> CollectionProducer lessThan(Supplier operand, boolean includeEqual) {
		return lessThan(operand, null, null, includeEqual);
	}

	/**
	 * Returns the true value where this {@code < operand}, the false value elsewhere.
	 *
	 * @param <T>        the collection type
	 * @param operand    the collection supplier to compare against
	 * @param trueValue  the value returned where the condition holds
	 * @param falseValue the value returned where the condition does not hold
	 * @return a producer for the conditional result
	 */
	default <T extends PackedCollection> CollectionProducer lessThan(Supplier<Evaluable<? extends PackedCollection>> operand,
																	 Supplier<Evaluable<? extends PackedCollection>> trueValue,
																	 Supplier<Evaluable<? extends PackedCollection>> falseValue) {
		return lessThan(operand, trueValue, falseValue, false);
	}

	/**
	 * Returns the true value where this {@code < operand} (or {@code <=} if {@code includeEqual}),
	 * the false value elsewhere.
	 *
	 * @param <T>          the collection type
	 * @param operand      the collection supplier to compare against
	 * @param trueValue    the value returned where the condition holds (or null for 1.0)
	 * @param falseValue   the value returned where the condition does not hold (or null for 0.0)
	 * @param includeEqual if true, the condition also includes equality
	 * @return a producer for the conditional result
	 */
	default <T extends PackedCollection> CollectionProducer lessThan(Supplier<Evaluable<? extends PackedCollection>> operand,
																	 Supplier<Evaluable<? extends PackedCollection>> trueValue,
																	 Supplier<Evaluable<? extends PackedCollection>> falseValue,
																	 boolean includeEqual) {
		return lessThan(this, (Producer) operand, (Producer) trueValue, (Producer) falseValue, includeEqual);
	}

	/**
	 * Produces 1.0 if this > operand, 0.0 otherwise.
	 */
	default CollectionProducer greaterThan(Producer<PackedCollection> operand) {
		return greaterThan(this, operand);
	}

	/**
	 * Produces 1.0 if this >= operand, 0.0 otherwise.
	 */
	default CollectionProducer greaterThanOrEqual(Producer<PackedCollection> operand) {
		return greaterThanOrEqual(this, operand);
	}

	/**
	 * Produces 1.0 if this &lt; operand, 0.0 otherwise.
	 */
	default CollectionProducer lessThan(Producer<PackedCollection> operand) {
		return lessThan(this, operand);
	}

	/**
	 * Produces 1.0 if this &lt;= operand, 0.0 otherwise.
	 */
	default CollectionProducer lessThanOrEqual(Producer<PackedCollection> operand) {
		return lessThanOrEqual(this, operand);
	}

	/**
	 * Produces 1.0 if this AND operand are both non-zero, 0.0 otherwise.
	 */
	default CollectionProducer and(Producer<PackedCollection> operand) {
		return and(this, operand);
	}

	/**
	 * Produces trueValue if this AND operand are both non-zero, otherwise returns falseValue.
	 */
	default CollectionProducer and(Producer<PackedCollection> operand,
																Producer<PackedCollection> trueValue,
																Producer<PackedCollection> falseValue) {
		return and(this, operand, trueValue, falseValue);
	}

	/**
	 * Computes the full Jacobian of this producer with respect to the given target: the
	 * {@link #delta(Producer, ReduceAxis, Producer) delta} with
	 * {@link ReduceAxis#NONE no axis} summed away.
	 *
	 * @param target the producer with respect to which to differentiate
	 * @return the Jacobian, in the shape of this producer followed by that of the target
	 * @throws UnsupportedOperationException if this producer cannot be differentiated
	 */
	default CollectionProducer delta(Producer<?> target) {
		return delta(target, ReduceAxis.NONE, null);
	}

	/**
	 * Computes the delta of this computation with respect to {@code target}, with every
	 * entry along the reduced axis weighted by one. See
	 * {@link #delta(Producer, ReduceAxis, Producer)}.
	 *
	 * @param target the producer with respect to which to differentiate
	 * @param axis   the axis of the Jacobian to sum away
	 * @return the delta, in the shape of the axes that remain
	 */
	default CollectionProducer delta(Producer<?> target, ReduceAxis axis) {
		return delta(target, axis, null);
	}

	/**
	 * Computes the delta of this computation with respect to {@code target}: its Jacobian
	 * {@code J}, with one axis summed away after weighting each entry along it, or none.
	 * <ul>
	 *   <li>{@link ReduceAxis#NONE} produces {@code J} itself, in the shape of this
	 *       computation followed by that of the target, and takes no weight.</li>
	 *   <li>{@link ReduceAxis#OUT} produces the vector-Jacobian product {@code gᵀJ} for a
	 *       weight {@code g} with the shape of this computation, and has the shape of the
	 *       target.</li>
	 *   <li>{@link ReduceAxis#IN} produces the Jacobian-vector product {@code J t} for a
	 *       weight {@code t} with the shape of the target, and has the shape of this
	 *       computation.</li>
	 * </ul>
	 *
	 * <p>This is the only method through which a delta is obtained. This implementation
	 * answers the cases determined by this producer's identity alone: a target this
	 * producer cannot depend on gives zeros, and a target this producer is gives the
	 * identity (the weight itself, once reduced). A producer with no derivative of its own
	 * has no Jacobian with respect to anything else, and its reduced deltas are
	 * {@link #jacobianContraction contractions} of that Jacobian.</p>
	 *
	 * <p>A producer that knows its derivative overrides this method, and leaves the
	 * identity cases above to this implementation by deferring to it whenever
	 * {@link #cannotMatch(Producer)} or {@link #refersTo(Producer)} holds for the target.
	 * Computations do not override it:
	 * {@link org.almostrealism.collect.computations.CollectionProducerComputationBase} does so
	 * on their behalf, and offers protected extension points for the derivative of a
	 * computation instead.</p>
	 *
	 * @param target the producer with respect to which to differentiate
	 * @param axis   the axis of the Jacobian to sum away
	 * @param weight the weight of each entry along that axis, or null to weight every
	 *               entry by one
	 * @return the delta, in the shape of the axes that remain
	 * @throws UnsupportedOperationException if this producer cannot be differentiated
	 *                                       with respect to the target
	 */
	default CollectionProducer delta(Producer<?> target, ReduceAxis axis, Producer<PackedCollection> weight) {
		TraversalPolicy resultShape = axis.resultShape(getShape(), shape(target));

		if (cannotMatch(target)) {
			return zeros(resultShape);
		} else if (!refersTo(target)) {
			if (axis == ReduceAxis.NONE) {
				throw new UnsupportedOperationException("No Jacobian of " + describe());
			}

			return jacobianContraction(this, target, axis, weight);
		} else if (axis == ReduceAxis.NONE) {
			return identity(shape(getShape().getTotalSize(), shape(target).getTotalSize())).reshape(resultShape);
		}

		return weight == null ? constant(resultShape, 1.0) : c(weight).reshape(resultShape);
	}

	/**
	 * Declares an {@link Evaluable} that produces the same result as this computation
	 * and may be used in its place when this computation is evaluated on its own. The
	 * short-circuit is an optimization of evaluation, not a change to its result: a
	 * producer that has nowhere to keep it ignores it and is evaluated in full.
	 *
	 * @param shortCircuit an evaluable equal in result to this computation
	 * @return this producer (for method chaining)
	 */
	default CollectionProducer withShortCircuit(Evaluable<PackedCollection> shortCircuit) {
		return this;
	}

	/**
	 * Indicates whether this producer is itself a reduction, combining groups of its
	 * input elements into single outputs (an aggregation or a weighted sum). A reduction
	 * already compiles to an accumulation, so a reduction applied to its output (see
	 * {@link AggregationFeatures#sum(Producer)}) is not re-expressed in another form.
	 *
	 * @return true if this producer reduces its input, false otherwise
	 */
	default boolean isReduction() {
		return false;
	}

	/**
	 * Indicates whether an arbitrary producer is a reduction, as {@link #isReduction()}
	 * does for a {@link CollectionProducer}. A producer that is not a
	 * {@link CollectionProducer} is not known to be a reduction.
	 *
	 * @param producer the producer to inspect
	 * @return true if the producer reduces its input, false otherwise
	 */
	static boolean isReduction(Producer<?> producer) {
		return producer instanceof CollectionProducer && ((CollectionProducer) producer).isReduction();
	}

	/**
	 * Indicates whether this producer may be isolated into an independent process.
	 * Isolation is permitted only when the process isolation settings allow it and
	 * the total size of this producer's output does not exceed the maximum memory
	 * reservation.
	 *
	 * @return true if isolation is permitted
	 * @see Process#isolationPermitted(Supplier)
	 */
	default boolean isIsolationPermitted() {
		return Process.isolationPermitted(this) &&
				getShape().getTotalSizeLong() <= MemoryProvider.MAX_RESERVATION;
	}
}
