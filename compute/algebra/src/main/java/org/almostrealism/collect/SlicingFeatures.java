/*
 * Copyright 2026 Michael Murray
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

import io.almostrealism.collect.Algebraic;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.computations.CollectionPermute;
import org.almostrealism.collect.computations.IndexProjectionProducerComputation;
import org.almostrealism.collect.computations.PackedCollectionEnumerate;
import org.almostrealism.collect.computations.PackedCollectionPad;
import org.almostrealism.collect.computations.PackedCollectionRepeat;
import org.almostrealism.collect.computations.PackedCollectionSubset;
import org.almostrealism.collect.computations.SingleConstantComputation;

import java.util.Optional;
import java.util.stream.IntStream;


/**
 * Factory interface for slicing, subsetting, and transformation operations on collections.
 * This interface provides methods for extracting subsets, repeating, enumerating,
 * permuting, padding, and mapping collections.
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @author Michael Murray
 * @see CollectionFeatures
 * @see TraversalPolicy
 */
public interface SlicingFeatures extends CollectionCreationFeatures {

	/**
	 * Creates a subset computation that extracts a sub-collection from a larger collection
	 * using static integer positions. This is the most commonly used subset method for
	 * extracting fixed-size windows or slices from multi-dimensional data.
	 *
	 * <p>The subset operation is fundamental for many tensor operations including:</p>
	 * <ul>
	 *   <li>Image patch extraction for convolutions</li>
	 *   <li>Time series windowing</li>
	 *   <li>Matrix block operations</li>
	 *   <li>Data sampling and cropping</li>
	 * </ul>
	 *
	 * <p><strong>Example - 2D image patch extraction:</strong></p>
	 * <pre>{@code
	 * // Extract a 5x5 patch from a 256x256 image starting at (100, 150)
	 * PackedCollection image = new PackedCollection(shape(256, 256));
	 * image.randFill();
	 * 
	 * CollectionProducer patch =
	 *     subset(shape(5, 5), p(image), 100, 150);
	 * PackedCollection result = patch.get().evaluate();
	 * 
	 * // result now contains image[100:105, 150:155]
	 * }</pre>
	 *
	 * <p><strong>Example - 3D volume extraction:</strong></p>
	 * <pre>{@code
	 * // Extract a 10x10x5 sub-volume from a 100x100x50 volume
	 * PackedCollection volume = new PackedCollection(shape(100, 100, 50));
	 * integers(0, 100 * 100 * 50).into(volume.traverseEach()).evaluate(); // example fill
	 * 
	 * CollectionProducer subVolume =
	 *     subset(shape(10, 10, 5), p(volume), 20, 30, 15);
	 * PackedCollection result = subVolume.get().evaluate();
	 * }</pre>
	 *
	 * @param shape The desired shape/dimensions of the resulting subset
	 * @param collection The source collection to extract from
	 * @param position The starting position coordinates (one integer per dimension)
	 * @return A CollectionProducerComputation that will produce the subset when evaluated
	 * @throws IllegalArgumentException if position array length doesn't match collection dimensions
	 * @throws IllegalArgumentException if resulting subset would extend beyond collection bounds
	 * 
	 * @see PackedCollectionSubset
	 * @see TraversalPolicy
	 */
	default CollectionProducerComputation subset(TraversalPolicy shape, Producer<?> collection, int... position) {
		return new PackedCollectionSubset(shape, collection, position);
	}

	/**
	 * Extracts {@code length} consecutive layers of a collection along one axis, starting at
	 * layer {@code start}; every other axis is kept whole. This is a {@link #subset} whose shape
	 * is the collection's shape with the length of {@code axis} replaced by {@code length}.
	 *
	 * <pre>{@code
	 * // Rows 2 and 3 of a (5, 7) matrix, as a (2, 7) collection
	 * CollectionProducer rows = slice(0, 2, 2, p(matrix));
	 * }</pre>
	 *
	 * @param axis       the axis along which layers are taken, in {@code [0, dimensions)}
	 * @param start      the index of the first layer
	 * @param length     the number of layers, at least one
	 * @param collection the source collection
	 * @return a computation producing the layers, without the ordering of the source
	 * @throws IllegalArgumentException if the axis is out of range, or the half-open range
	 *                                  {@code [start, start + length)} is not within the axis
	 */
	default CollectionProducerComputation slice(int axis, int start, int length, Producer<?> collection) {
		TraversalPolicy shape = shape(collection);
		if (axis < 0 || axis >= shape.getDimensions()) {
			throw new IllegalArgumentException("axis " + axis + " is not an axis of " + shape);
		}

		if (length < 1 || start < 0 || start + (long) length > shape.length(axis)) {
			throw new IllegalArgumentException("slice [" + start + ", " + (start + (long) length)
					+ ") is out of range for axis " + axis + " of " + shape);
		}

		int[] position = new int[shape.getDimensions()];
		position[axis] = start;
		return subset(shape.replaceDimension(axis, length).withOrder(null), collection, position);
	}

	/**
	 * Creates a subset computation that extracts a sub-collection using expression-based positions.
	 * This method allows for more complex position calculations that may involve runtime expressions,
	 * mathematical operations, or computed offsets.
	 *
	 * <p>This variant is useful when subset positions need to be calculated based on other values
	 * or when implementing adaptive algorithms where positions are determined dynamically.</p>
	 *
	 * <p><strong>Example - Computed position subset:</strong></p>
	 * <pre>{@code
	 * PackedCollection data = new PackedCollection(shape(50, 50));
	 * data.randFill();
	 * 
	 * // Calculate positions using expressions
	 * Expression centerX = e(25);
	 * Expression centerY = e(25);
	 * Expression offset = e(5);
	 * 
	 * Expression startX = centerX.subtract(offset);
	 * Expression startY = centerY.subtract(offset);
	 * 
	 * // Extract 10x10 subset around center
	 * CollectionProducer centeredSubset =
	 *     subset(shape(10, 10), p(data), startX, startY);
	 * }</pre>
	 *
	 * @param shape The desired shape/dimensions of the resulting subset
	 * @param collection The source collection to extract from
	 * @param position The starting position coordinates as expressions (one per dimension)
	 * @return A CollectionProducerComputation that will produce the subset when evaluated
	 * 
	 * @see PackedCollectionSubset
	 * @see Expression
	 */
	default CollectionProducerComputation subset(TraversalPolicy shape, Producer<?> collection, Expression... position) {
		return new PackedCollectionSubset(shape, collection, position);
	}

	/**
	 * Creates a subset computation with fully dynamic positions provided by another Producer.
	 * This is the most flexible subset method, allowing positions to be computed at runtime
	 * and potentially changed between evaluations.
	 *
	 * <p>This method is particularly useful for:</p>
	 * <ul>
	 *   <li>Implementing sliding window operations</li>
	 *   <li>Dynamic region-of-interest extraction</li>
	 *   <li>Adaptive sampling based on runtime conditions</li>
	 *   <li>Batch processing with varying positions</li>
	 * </ul>
	 *
	 * <p><strong>Example - Dynamic sliding window:</strong></p>
	 * <pre>{@code
	 * PackedCollection timeSeries = new PackedCollection(shape(1000));
	 * sin(integers(0, 1000).multiply(0.1)).into(timeSeries.traverseEach()).evaluate(); // example signal
	 * 
	 * // Position determined at runtime
	 * PackedCollection windowStart = new PackedCollection(1);
	 * 
	 * // Extract different windows by changing the position
	 * for (int i = 0; i < 950; i += 10) {
	 *     windowStart.set(0, (double) i);
	 *     
	 *     CollectionProducer window =
	 *         subset(shape(50), p(timeSeries), p(windowStart));
	 *     PackedCollection result = window.get().evaluate();
	 *     
	 *     // Process this window...
	 * }
	 * }</pre>
	 *
	 * <p><strong>Example - 2D dynamic region extraction:</strong></p>
	 * <pre>{@code
	 * PackedCollection image = new PackedCollection(shape(640, 480));
	 * image.randFill();
	 * 
	 * // Dynamic position based on some computed region of interest
	 * PackedCollection roiPosition = new PackedCollection(2);
	 * roiPosition.set(0, detectedObjectX);
	 * roiPosition.set(1, detectedObjectY);
	 * 
	 * // Extract region around detected object
	 * CollectionProducer objectRegion =
	 *     subset(shape(64, 64), p(image), p(roiPosition));
	 * PackedCollection objectPatch = objectRegion.get().evaluate();
	 * }</pre>
	 *
	 * @param shape The desired shape/dimensions of the resulting subset
	 * @param collection The source collection to extract from
	 * @param position A Producer that generates position coordinates at runtime
	 * @return A CollectionProducerComputation that will produce the subset when evaluated
	 * @throws IllegalArgumentException if position producer shape doesn't match collection dimensions
	 * 
	 * @see PackedCollectionSubset
	 * @see Producer
	 */
	default CollectionProducerComputation subset(TraversalPolicy shape, Producer<?> collection, Producer<?> position) {
		return new PackedCollectionSubset(shape, collection, position);
	}

	/**
	 * Creates a computation that repeats a collection a specified number of times.
	 * 
	 * <p>This is the primary method for creating repeat operations. It handles
	 * optimization for constant collections by avoiding the full computation
	 * pipeline when possible, and delegates to {@link PackedCollectionRepeat}
	 * for general cases.</p>
	 * 
	 * <pre>{@code
	 * // Repeat a collection 5 times along a new leading dimension
	 * CollectionProducer<?> input = cp(someCollection);
	 * CollectionProducer<?> repeated = repeat(5, input);
	 * 
	 * // Can be chained with other operations
	 * CollectionProducer<?> result = repeat(3, input)
	 *     .multiply(otherCollection)
	 *     .traverse(1).sum();
	 * }</pre>
	 * 
	 * <h4>Optimization Notes:</h4>
	 * <ul>
	 * <li>Constant collections ({@link SingleConstantComputation}) are optimized using reshape operations,
	 *     which keeps the constant's value and type (a {@code c(0.0)} stays a floating-point constant)</li>
	 * <li>Any other zero collection ({@link Algebraic#isZero(Object)}) collapses to a zeros of the repeated shape</li>
	 * <li>Regular collections use the full {@link PackedCollectionRepeat} implementation</li>
	 * <li>The output shape is automatically computed based on the input</li>
	 * </ul>
	 *
	 * @param repeat the number of times to repeat the collection (must be positive)
	 * @param collection the source collection to repeat
	 * @return a computation that produces the repeated collection
	 * 
	 * @see PackedCollectionRepeat
	 * @see PackedCollectionRepeat#shape(int, TraversalPolicy)
	 * @see SingleConstantComputation#reshape(TraversalPolicy)
	 */
	default CollectionProducerComputation repeat(int repeat, Producer<?> collection) {
		if (collection instanceof SingleConstantComputation) {
			return ((SingleConstantComputation) collection)
					.reshape(PackedCollectionRepeat.shape(repeat, shape(collection)));
		}

		if (Algebraic.isZero(collection)) {
			return zeros(PackedCollectionRepeat.shape(repeat, shape(collection)));
		}

		return new PackedCollectionRepeat(repeat, collection);
	}

	/**
	 * Creates a computation that repeats a collection along a specific axis.
	 * 
	 * <p>This method provides axis-specific repetition by first traversing to
	 * the specified axis and then performing the repetition. This is useful
	 * for repeating along specific dimensions rather than adding a new leading
	 * dimension.</p>
	 * 
	 * <pre>{@code
	 * // Repeat along axis 1 (the second dimension) 3 times
	 * CollectionProducer<?> input = cp(someCollection);  // Shape: (5, 7, 9)
	 * CollectionProducer<?> repeated = repeat(1, 3, input);
	 * // Result: axis 1 is used as repetition context
	 * }</pre>
	 * 
	 * <h4>Implementation:</h4>
	 * <p>This method is equivalent to:</p>
	 * <pre>{@code
	 * repeat(repeat, traverse(axis, collection))
	 * }</pre>
	 *
	 * @param axis the axis along which to perform repetition
	 * @param repeat the number of times to repeat
	 * @param collection the source collection to repeat
	 * @return a computation that produces the repeated collection
	 * 
	 * @see #repeat(int, Producer)
	 * @see #traverse(int, Producer)
	 */
	default CollectionProducerComputation repeat(int axis, int repeat, Producer<PackedCollection> collection) {
		return repeat(repeat, traverse(axis, collection));
	}

	/**
	 * Returns the shape of a batch of items, for an operation whose inputs may be single items
	 * or batches of them. An input is a batch when it has more dimensions than {@code item}:
	 * its trailing dimensions (one per dimension of {@code item}) form each of its items and
	 * its leading dimensions enumerate them. The result is {@code item} with the leading
	 * dimensions of the input that has the most of them prepended, traversed so that its
	 * count is the number of items; it is {@code item} itself when no input is a batch.
	 *
	 * <p>For example, the batch shape of a {@code (3)} vector built from three {@code (n, 1)}
	 * components is {@code (n, 3)}.</p>
	 *
	 * @param item the shape of the result for a single item
	 * @param inputs the inputs, each a single item or a batch of them
	 * @return the shape of the result for the batch
	 */
	default TraversalPolicy batchShape(TraversalPolicy item, Producer<?>... inputs) {
		TraversalPolicy batch = null;

		for (Producer<?> input : inputs) {
			TraversalPolicy shape = shape(input);
			if (shape.getDimensions() > item.getDimensions() &&
					(batch == null || shape.getDimensions() > batch.getDimensions())) {
				batch = shape;
			}
		}

		return batch == null ? item : batch.batchOf(item);
	}

	/**
	 * Repeats an item over the leading dimensions of {@code shape} that it does not have, so
	 * that a single item can be combined with a batch of them. An input that already has as
	 * many dimensions as {@code shape} is returned unchanged.
	 *
	 * @param shape the shape of the batch, whose trailing dimensions form each item
	 * @param item the item, or a batch that already has the dimensions of {@code shape}
	 * @return the item repeated once for every item of the batch
	 */
	default Producer<PackedCollection> repeatItems(TraversalPolicy shape, Producer<PackedCollection> item) {
		TraversalPolicy itemShape = shape(item);
		if (shape.getDimensions() <= itemShape.getDimensions()) return item;

		TraversalPolicy batch = shape.batchOf(itemShape);
		return repeat(0, Math.toIntExact(batch.getCountLong()), item).reshape(batch);
	}

	/**
	 * Creates an enumeration of a collection along a specific axis with specified length.
	 * This operation extracts consecutive elements along the specified axis, creating
	 * sliding windows or sequential patterns. The stride defaults to the sequence length,
	 * creating non-overlapping sequences.
	 * 
	 * <p>This method delegates to {@link PackedCollectionEnumerate} to perform the
	 * enumeration computation, which transforms the input shape by adding a new dimension
	 * for the enumerated sequences.</p>
	 * 
	 *
	 * @param axis the axis along which to enumerate (0-based)
	 * @param len the length of each enumerated sequence
	 * @param collection the collection to enumerate
	 * @return a {@link CollectionProducer} containing the enumerated sequences
	 * 
	 *
	 * <p><strong>1D Vector Enumeration:</strong></p>
	 * <pre>{@code
	 * // Input: [1, 2, 3, 4, 5, 6] (shape: [6])
	 * CollectionProducer vector = c(1, 2, 3, 4, 5, 6);
	 * CollectionProducer enumerated = enumerate(0, 3, vector);
	 * // Output: [[1,2,3], [4,5,6]] (shape: [2, 3])
	 * // Creates 2 non-overlapping sequences of length 3
	 * }</pre>
	 * 
	 *
	 * <p><strong>2D Matrix Column Enumeration:</strong></p>
	 * <pre>{@code
	 * // Input: 3x6 matrix (shape: [3, 6])
	 * CollectionProducer matrix = c(shape(3, 6), 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18);
	 * CollectionProducer colEnum = enumerate(1, 2, matrix);
	 * // Output: shape [3, 3, 2] - extracts 3 pairs from each row
	 * // Each row [1,2,3,4,5,6] becomes [[1,2], [3,4], [5,6]]
	 * }</pre>
	 * 
	 * @see PackedCollectionEnumerate
	 * @see #enumerate(int, int, int, io.almostrealism.relation.Producer)
	 */
	default CollectionProducer enumerate(int axis, int len, Producer<?> collection) {
		return enumerate(axis, len, len, collection);
	}

	/**
	 * Creates an enumeration with custom stride between elements.
	 * This allows for more flexible enumeration patterns by specifying
	 * how far apart the starting positions of consecutive sequences should be.
	 * When stride is less than length, sequences will overlap.
	 * 
	 * <p>This method delegates to {@link PackedCollectionEnumerate} to perform the
	 * strided enumeration computation.</p>
	 * 
	 *
	 * @param axis the axis along which to enumerate
	 * @param len the length of each enumerated sequence
	 * @param stride the step size between consecutive sequence starts
	 * @param collection the collection to enumerate
	 * @return a {@link CollectionProducer} containing the enumerated sequences
	 * 
	 *
	 * <p><strong>Overlapping Sliding Windows:</strong></p>
	 * <pre>{@code
	 * // Input: [1, 2, 3, 4, 5, 6, 7, 8] (shape: [8])
	 * CollectionProducer vector = c(1, 2, 3, 4, 5, 6, 7, 8);
	 * CollectionProducer sliding = enumerate(0, 3, 1, vector);
	 * // Output: [[1,2,3], [2,3,4], [3,4,5], [4,5,6], [5,6,7], [6,7,8]] (shape: [6, 3])
	 * // Stride of 1 creates overlapping windows
	 * }</pre>
	 * 
	 *
	 * <p><strong>Strided Convolution Pattern:</strong></p>
	 * <pre>{@code
	 * // Input: 8x10 matrix for 2D stride enumeration
	 * CollectionProducer input = c(shape(8, 10), 1, 2, 3, ...);
	 * CollectionProducer strided = enumerate(1, 2, 1, input);
	 * // Output: shape [8, 9, 2] - sliding window of size 2 with stride 1 along axis 1
	 * // Each row [a,b,c,d,e,f,g,h,i,j] becomes [[a,b], [b,c], [c,d], ..., [i,j]]
	 * }</pre>
	 * 
	 *
	 * <p><strong>Non-overlapping Blocks:</strong></p>
	 * <pre>{@code
	 * // Input: [1, 2, 3, 4, 5, 6, 7, 8] (shape: [8])
	 * CollectionProducer blocks = enumerate(0, 2, 2, vector);
	 * // Output: [[1,2], [3,4], [5,6], [7,8]] (shape: [4, 2])
	 * // Stride equals length, creating non-overlapping blocks
	 * }</pre>
	 * 
	 * @see PackedCollectionEnumerate
	 * @see #enumerate(int, int, io.almostrealism.relation.Producer)
	 */
	default CollectionProducer enumerate(int axis, int len, int stride, Producer<?> collection) {
		return enumerate(axis, len, stride, 1, collection);
	}

	/**
	 * Creates multiple levels of enumeration with repetition.
	 * This advanced enumeration applies the enumeration operation multiple times,
	 * creating nested patterns useful for complex data transformations and
	 * multi-dimensional convolution operations.
	 * 
	 * <p>Each repetition applies enumeration to the result of the previous enumeration,
	 * progressively building more complex structural patterns in the data.</p>
	 * 
	 *
	 * @param axis the axis along which to enumerate
	 * @param len the length of each enumerated sequence
	 * @param stride the step size between consecutive sequence starts
	 * @param repeat the number of times to repeat the enumeration process
	 * @param collection the collection to enumerate
	 * @return a {@link CollectionProducer} containing the multi-level enumerated sequences
	 * 
	 *
	 * <p><strong>Double Enumeration for 2D Patches:</strong></p>
	 * <pre>{@code
	 * // Input: 4x4 matrix 
	 * CollectionProducer matrix = c(shape(4, 4),
	 *     1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16);
	 * 
	 * // First enumerate along axis 1, then along axis 0
	 * CollectionProducer patches =
	 *     enumerate(1, 2, 2, 2, matrix); // 2 repetitions of (len=2, stride=2)
	 * // Output: shape [2, 2, 2, 2] - creates 2x2 grid of 2x2 patches
	 * // Result: 4 non-overlapping 2x2 patches from the input matrix
	 * }</pre>
	 * 
	 *
	 * <p><strong>Multi-dimensional Convolution Pattern:</strong></p>
	 * <pre>{@code
	 * // Input: 4D tensor (batch, channels, height, width)
	 * CollectionProducer input = c(shape(2, 5, 10, 6), 1, 2, 3, ...);
	 * CollectionProducer conv =
	 *     cp(input).traverse(2).enumerate(3, 3, 1, 2); // Extract 3x3 patches
	 * // Applies enumerate twice along spatial dimensions
	 * // Useful for 2D convolution operations
	 * }</pre>
	 * 
	 *
	 * <p><strong>Attention Window Creation:</strong></p>
	 * <pre>{@code
	 * // Input: sequence of length 8
	 * CollectionProducer sequence = c(1, 2, 3, 4, 5, 6, 7, 8);
	 * CollectionProducer windows =
	 *     enumerate(0, 3, 1, 3, sequence); // 3 levels of enumeration
	 * // Creates progressively nested window structures
	 * // Useful for hierarchical attention mechanisms
	 * }</pre>
	 * 
	 * @see PackedCollectionEnumerate
	 * @see #enumerate(int, int, int, io.almostrealism.relation.Producer)
	 */
	default CollectionProducer enumerate(int axis, int len, int stride, int repeat, Producer<?> collection) {
		CollectionProducer result = null;

		TraversalPolicy inputShape = shape(collection);
		int traversalDepth = PackedCollectionEnumerate.enableDetectTraversalDepth ? inputShape.getTraversalAxis() : 0;

		inputShape = inputShape.traverse(traversalDepth).item();
		axis = axis - traversalDepth;

		for (int i = 0; i < repeat; i++) {
			TraversalPolicy shp = inputShape.traverse(axis).replaceDimension(len);
			TraversalPolicy st = inputShape.traverse(axis).stride(stride);
			result = enumerate(shp, st, result == null ? collection : result);
			inputShape = shape(result).traverse(traversalDepth).item();
		}

		return result;
	}

	/**
	 * Creates an enumeration using explicit {@link TraversalPolicy} shapes.
	 * This low-level method provides direct control over the enumeration shape
	 * and automatically computes an appropriate stride pattern.
	 * 
	 * <p>Note: This method delegates to {@link PackedCollectionEnumerate#of}.</p>
	 * 
	 *
	 * @param shape the {@link TraversalPolicy} defining the subset shape
	 * @param collection the collection to enumerate
	 * @return a {@link CollectionProducer} containing the enumerated sequences
	 * 
	 *
	 * <pre>{@code
	 * // Enumerate 2D patches from a matrix
	 * CollectionProducer matrix = c(shape(10, 10), 1, 2, 3, ...);
	 * CollectionProducer patches =
	 *     enumerate(shape(10, 2), matrix);
	 * // Output: shape [5, 10, 2] - 5 slices of 10x2 from the input
	 * }</pre>
	 * 
	 * @see PackedCollectionEnumerate
	 */
	default CollectionProducer enumerate(TraversalPolicy shape, Producer<?> collection) {
		return enumerated(new PackedCollectionEnumerate(shape, collection), collection);
	}

	/**
	 * Creates an enumeration using explicit {@link TraversalPolicy} shapes for both subset and stride patterns.
	 *
	 * <p>An enumeration that {@link PackedCollectionEnumerate#isTranspose() amounts to the
	 * transpose} of a 2D collection whose ordering can describe its transpose (such as a sparse
	 * matrix) is resolved to the {@link #transpose(Producer) structural transpose}, in the shape
	 * of the enumeration, so that it stays sparse whichever way the transpose is written. Every
	 * enumeration overload, and {@link #permute(Producer, int...)} of the two axes of a 2D
	 * collection, is resolved the same way.</p>
	 *
	 * @param shape the {@link TraversalPolicy} defining the subset shape
	 * @param stride the {@link TraversalPolicy} defining the stride pattern
	 * @param collection the collection to enumerate
	 * @return a {@link CollectionProducer} containing the enumerated sequences
	 */
	default CollectionProducer enumerate(TraversalPolicy shape, TraversalPolicy stride, Producer<?> collection) {
		return enumerated(new PackedCollectionEnumerate(shape, stride, collection), collection);
	}

	/**
	 * Returns the result of the given enumeration in its cheapest form: zeros when the
	 * enumerated collection is zero, and the {@link #transpose(Producer) structural transpose}
	 * of the enumerated collection when the enumeration
	 * {@link PackedCollectionEnumerate#isTranspose() amounts to a transpose} of a collection whose
	 * ordering can describe it, so that such an enumeration of a sparse matrix stays sparse.
	 *
	 * @param enumerate the enumeration
	 * @param collection the collection it enumerates
	 * @return the enumeration, or an equivalent producer in the enumeration's shape
	 */
	private CollectionProducer enumerated(PackedCollectionEnumerate enumerate, Producer<?> collection) {
		if (enumerate.isZero()) {
			return zeros(enumerate.getShape());
		}

		if (enumerate.isTranspose()) {
			Optional<CollectionProducer> transposed = orderedTranspose(collection);
			if (transposed.isPresent()) return transposed.get().reshape(enumerate.getShape());
		}

		return enumerate;
	}

	/**
	 * Returns the transpose of a 2D collection, or of the items of a collection along its
	 * traversal axis, by enumerating along the axis after the traversal axis.
	 *
	 * <p>A square diagonal 2D collection is symmetric and is returned as it is, whatever
	 * {@link TraversalOrdering} its shape carries. Any other 2D collection whose ordering can
	 * {@link TraversalOrdering#transpose(int, int) describe its transpose} (such as a sparse
	 * matrix in compressed-sparse-row form) is transposed without moving any element: the result
	 * reads the same memory through the ordering of the transpose, so it stays sparse and a
	 * product of it visits only the stored entries. Every other collection is transposed by an
	 * enumeration, which {@link #enumerate(TraversalPolicy, TraversalPolicy, Producer)} itself
	 * resolves to the same structural transpose when it amounts to one, so that an enumeration
	 * written directly does not lose the sparse form either.</p>
	 *
	 * @param collection the collection to transpose
	 * @return a producer for the transposed collection
	 */
	default CollectionProducer transpose(Producer<PackedCollection> collection) {
		TraversalPolicy shape = shape(collection);

		if (shape.getTraversalAxis() == 0 && shape.getDimensions() == 2 &&
				shape.length(0) == shape.length(1) &&
				Algebraic.isDiagonal(shape.length(0), collection)) {
			// Square, diagonal, 2D matrices are symmetric
			// and do not require any transformation
			return collection instanceof CollectionProducer ?
					(CollectionProducer) collection : traverse(0, collection);
		}

		Optional<CollectionProducer> transposed = orderedTranspose(collection);
		if (transposed.isPresent()) return transposed.get();

		CollectionProducer result = enumerate(shape.getTraversalAxis() + 1, 1, collection);
		return result.reshape(shape(result).trim());
	}

	/**
	 * Returns the transpose of a 2D collection whose {@link TraversalOrdering} can
	 * {@link TraversalOrdering#transpose(int, int) describe its transpose}: a reshape of the
	 * collection to the transposed dimensions, carrying the ordering of the transpose, which
	 * reads the same memory as the collection in transposed order.
	 *
	 * @param collection the collection to transpose
	 * @return the structural transpose, or empty if the collection is not 2D or its ordering
	 *         cannot describe its transpose
	 */
	private Optional<CollectionProducer> orderedTranspose(Producer<?> collection) {
		TraversalPolicy shape = shape(collection);
		if (shape.getDimensions() != 2 || shape.getOrder() == null) return Optional.empty();

		return shape.getOrder().transpose(shape.length(0), shape.length(1))
				.map(order -> (CollectionProducer) reshape(
						new TraversalPolicy(order, shape.length(1), shape.length(0)), collection));
	}

	/**
	 * Reverses the order of a collection's elements along one axis: output position {@code i}
	 * of that axis reads input position {@code length - 1 - i}, and every other axis is
	 * unchanged. The reversal is an index projection, so no data is copied on the host and the
	 * result composes with other computations (reversing the channel axis is the permutation
	 * step between the coupling layers of a normalising flow).
	 *
	 * <p>The axis is part of the computation's name, because the signature that identifies a
	 * compiled kernel is built from the name and the inputs, not from the projection itself:
	 * reversals of different axes of the same input must not share a kernel.</p>
	 *
	 * @param axis       the axis to reverse
	 * @param collection the collection to reverse
	 * @return a computation producing the reversed collection, with the input's shape
	 * @throws IllegalArgumentException if {@code axis} is not an axis of the collection
	 */
	default CollectionProducer reverse(int axis, Producer<?> collection) {
		TraversalPolicy shape = shape(collection);
		if (axis < 0 || axis >= shape.getDimensions()) {
			throw new IllegalArgumentException("Cannot reverse axis " + axis + " of " + shape);
		}

		int stride = 1;
		for (int d = axis + 1; d < shape.getDimensions(); d++) {
			stride *= shape.length(d);
		}

		int axisStride = stride;
		int length = shape.length(axis);
		return new IndexProjectionProducerComputation("reverseAxis" + axis, shape.traverseEach(),
				idx -> idx.add(idx.divide(axisStride).imod(length).multiply(-2 * axisStride))
						.add((length - 1) * axisStride),
				collection);
	}

	/**
	 * Creates a computation that permutes (reorders) the dimensions of a collection.
	 * This method provides a high-level interface to {@link CollectionPermute} for
	 * dimension transposition and reordering operations.
	 * 
	 * <p>Dimension permutation allows you to rearrange the axes of a multi-dimensional
	 * collection without changing the actual data values. This is commonly used for:</p>
	 * <ul>
	 *   <li>Matrix/tensor transposition</li>
	 *   <li>Changing data layout for optimal access patterns</li>
	 *   <li>Preparing data for operations that expect specific dimension orders</li>
	 *   <li>Converting between different tensor format conventions (e.g., NCHW &lt;-&gt; NHWC)</li>
	 * </ul>
	 * 
	 * <p><strong>Usage Examples:</strong></p>
	 * <pre>{@code
	 * // Matrix transpose (2D)
	 * Producer<?> matrix = ...; // Shape: (rows, cols)
	 * Producer<?> transposed = permute(matrix, 1, 0); // Shape: (cols, rows)
	 * 
	 * // 3D tensor reordering  
	 * Producer<?> tensor = ...; // Shape: (batch, height, width)
	 * Producer<?> reordered = permute(tensor, 2, 0, 1); // Shape: (width, batch, height)
	 * 
	 * // 4D convolution format conversion
	 * Producer<?> nchw = ...; // Shape: (N, C, H, W)
	 * Producer<?> nhwc = permute(nchw, 0, 2, 3, 1); // Shape: (N, H, W, C)
	 * }</pre>
	 * 
	 * <p><strong>Optimization:</strong> If the input collection is zero (as determined by
	 * {@link Algebraic#isZero()}), this method returns an optimized zero collection
	 * with the permuted shape instead of creating a full computation.</p>
	 *
	 * @param collection The input collection to permute. Must implement {@link io.almostrealism.collect.Shape}
	 *                  to provide dimensional information.
	 * @param order The dimension permutation order. Each element specifies which input
	 *              dimension should appear at that position in the output. Must be a
	 *              valid permutation of dimension indices (0 to numDims-1).
	 * @return A computation that produces the permuted collection
	 * 
	 * @throws IllegalArgumentException if the collection doesn't implement Shape
	 * @throws IllegalArgumentException if the order array is not a valid permutation
	 *
	 * @see CollectionPermute
	 * @see io.almostrealism.collect.TraversalPolicy#permute(int...)
	 * @see #zeros(io.almostrealism.collect.TraversalPolicy)
	 */
	default CollectionProducer permute(Producer<?> collection, int... order) {
		if (Algebraic.isZero(collection)) {
			return zeros(shape(collection).permute(order).extentShape());
		}

		if (order.length == 2 && order[0] == 1 && order[1] == 0) {
			Optional<CollectionProducer> transposed = orderedTranspose(collection);
			if (transposed.isPresent()) return transposed.get();
		}

		return new CollectionPermute(collection, order);
	}

	/**
	 * Pads a collection along specified axes with a uniform depth.
	 * This convenience method applies symmetric padding (same amount on all sides) to selected dimensions.
	 *
	 * <p>The input may carry a {@link io.almostrealism.collect.TraversalOrdering}: the ordering
	 * determines how the elements of the input are read, while the padding depends only on the
	 * dimensions of its shape.</p>
	 *
	 * @param axes Array of axis indices to pad (0-based)
	 * @param depth Amount of padding to add on each side of the specified axes
	 * @param collection The input collection to pad
	 * @return A CollectionProducer that produces the padded collection
	 *
	 * @see #pad(Producer, int...)
	 */
	default CollectionProducer pad(int[] axes, int depth, Producer<?> collection) {
		TraversalPolicy shape = shape(collection);

		int[] depths = new int[shape.getDimensions()];
		for (int i = 0; i < axes.length; i++) {
			depths[axes[i]] = depth;
		}

		return pad(collection, depths);
	}

	/**
	 * Pads a collection with specified depths for each dimension.
	 * This method applies symmetric padding where each dimension gets the specified amount
	 * of padding on both sides (before and after the original data).
	 * 
	 * <p><strong>Example:</strong></p>
	 * <pre>{@code
	 * // Pad a 2x3 collection with 1 unit on all sides of both dimensions
	 * PackedCollection input = new PackedCollection(2, 3);
	 * CollectionProducer<?> padded = pad(input, 1, 1); // Results in 4x5 collection
	 * }</pre>
	 * 
	 * @param collection The input collection to pad
	 * @param depths Padding depth for each dimension. depths[i] specifies how much padding
	 *               to add before and after the data in dimension i
	 * @return A CollectionProducer that produces the padded collection
	 * 
	 * @see PackedCollectionPad
	 * @see #pad(TraversalPolicy, TraversalPolicy, Producer)
	 */
	default CollectionProducer pad(Producer<?> collection, int... depths) {
		TraversalPolicy shape = shape(collection);

		int[] dims = new int[shape.getDimensions()];
		for (int i = 0; i < dims.length; i++) {
			dims[i] = shape.length(i) + 2 * depths[i];
		}

		shape = new TraversalPolicy(dims).traverse(shape.getTraversalAxis());
		return pad(shape, new TraversalPolicy(true, depths), collection);
	}

	/**
	 * Pads a collection to a specific output shape with specified positioning.
	 * This method provides fine-grained control over where the input data is placed
	 * within the output shape.
	 * 
	 * <p><strong>Examples:</strong></p>
	 * <pre>{@code
	 * // Place a 2x3 input at position (1,1) within a 4x5 output
	 * TraversalPolicy outputShape = new TraversalPolicy(4, 5);
	 * TraversalPolicy position = new TraversalPolicy(1, 1);
	 * CollectionProducer<?> padded = pad(outputShape, input, 1, 1);
	 * 
	 * // Asymmetric padding: 2 units before, 1 unit after in first dimension
	 * CollectionProducer<?> asymmetric = pad(outputShape, input, 2, 0);
	 * }</pre>
	 * 
	 * @param shape The desired output shape after padding
	 * @param collection The input collection to pad  
	 * @param pos Position offsets for placing the input within the output shape.
	 *            pos[i] specifies how many zeros to add before the input data in dimension i
	 * @return A CollectionProducer that produces the padded collection, or the input itself
	 *         (traversed along the axis of {@code shape}) when {@code shape} has the input's
	 *         dimensions and every offset is zero, so that no padding is needed
	 *
	 * @see PackedCollectionPad
	 */
	default CollectionProducer pad(TraversalPolicy shape, Producer<?> collection, int... pos) {
		return pad(shape, new TraversalPolicy(true, pos), collection);
	}

	/**
	 * Creates a PackedCollectionPad computation with explicit shape and position policies.
	 * This is the most flexible padding method, allowing complete control over the output shape
	 * and input positioning through TraversalPolicy objects.
	 * 
	 * <p>The padding is a {@link PackedCollectionPad} that computes each element of the output as its
	 * own kernel position, whatever the traversal axis of {@code shape}; the result is then traversed
	 * along that axis. If the input collection is known to be zero (via {@link Algebraic#isZero()}),
	 * this method optimizes by returning a zeros collection instead. If the output shape has the
	 * input's dimensions and every offset is zero there is nothing to pad, and the input itself is
	 * returned. Every other {@code pad} method builds its result here, so one request is one
	 * computation whichever of them makes it.</p>
	 *
	 * <p>As with {@link #reshape} and {@link #traverse}, evaluating a pad that returns its input may
	 * yield the input's own memory; a caller that needs a copy evaluates into a collection it
	 * owns.</p>
	 *
	 * <p><strong>Usage in Neural Networks:</strong></p>
	 * <p>Padding is commonly used in convolutional neural networks to:</p>
	 * <ul>
	 * <li>Preserve spatial dimensions after convolution</li>
	 * <li>Handle boundary conditions in image processing</li>
	 * <li>Implement specific architectural patterns (e.g., "same" padding)</li>
	 * </ul>
	 * 
	 * @param shape The complete output shape specification
	 * @param position The positioning policy specifying where input data is placed
	 * @param collection The input collection producer
	 * @return A CollectionProducer that implements the padding operation, a zeros collection if
	 *         the input is zero, or the input (traversed along the axis of {@code shape}) if no
	 *         padding is needed
	 *
	 * @see PackedCollectionPad
	 * @see TraversalPolicy
	 * @see Algebraic#isZero() 
	 */
	default CollectionProducer pad(TraversalPolicy shape, TraversalPolicy position, Producer<?> collection) {
		if (Algebraic.isZero(collection)) {
			return zeros(shape);
		} else if (isIdentityPad(shape, position, collection)) {
			if (collection instanceof CollectionProducer &&
					shape(collection).getTraversalAxis() == shape.getTraversalAxis()) {
				return (CollectionProducer) collection;
			}

			return traverse(shape.getTraversalAxis(), (Producer<PackedCollection>) collection);
		}

		CollectionProducer padded = new PackedCollectionPad(shape.traverseEach(), position, collection);
		return shape.getTraversalAxis() == shape.getDimensions() ?
				padded : padded.traverse(shape.getTraversalAxis());
	}

	/**
	 * Returns whether a pad leaves its input as it is: the output has the input's dimensions, and
	 * there is one offset for each of them, all zero.
	 *
	 * @param shape      the output shape
	 * @param position   the offset of the input within the output along each dimension
	 * @param collection the input
	 * @return {@code true} if the padded collection is the input
	 */
	private boolean isIdentityPad(TraversalPolicy shape, TraversalPolicy position, Producer<?> collection) {
		return position.getDimensions() == shape.getDimensions() &&
				IntStream.range(0, position.getDimensions()).allMatch(i -> position.length(i) == 0) &&
				shape(collection).equalsIgnoreAxis(shape);
	}
}
