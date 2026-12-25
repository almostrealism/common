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

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * A computation that extracts a subset (slice) from a {@link PackedCollection} based on specified
 * shape and position parameters. This class enables efficient extraction of multi-dimensional
 * sub-arrays from larger collections, which is fundamental for tensor operations, convolutions,
 * and data windowing in machine learning and scientific computing.
 *
 * <p><strong>Key Features:</strong></p>
 * <ul>
 *   <li>Supports 1D, 2D, 3D, and higher-dimensional collections</li>
 *   <li>Allows both static positions (compile-time constants) and dynamic positions (runtime expressions)</li>
 *   <li>Preserves data types and maintains efficient memory access patterns</li>
 *   <li>Integrates with the broader AlmostRealism computation graph system</li>
 * </ul>
 *
 * <p><strong>Usage Examples:</strong></p>
 *
 * <p><em>1. Basic 2D subset extraction:</em></p>
 * <pre>{@code
 * // Create a 10x10 collection
 * PackedCollection input = new PackedCollection(shape(10, 10));
 * input.randFill();
 * 
 * // Extract a 3x3 subset starting at position (2, 3)
 * CollectionProducer producer = subset(shape(3, 3), p(input), 2, 3);
 * PackedCollection result = producer.get().evaluate();
 * 
 * // Result is a 3x3 collection containing values from input[2:5, 3:6]
 * }</pre>
 *
 * <p><em>2. 3D subset with static positions:</em></p>
 * <pre>{@code
 * PackedCollection volume = new PackedCollection(shape(100, 100, 50));
 * volume.randFill();
 * 
 * // Extract a 10x10x5 cube starting at (20, 30, 10)
 * CollectionProducer cubeProducer =
 *     subset(shape(10, 10, 5), p(volume), 20, 30, 10);
 * PackedCollection cube = cubeProducer.get().evaluate();
 * }</pre>
 *
 * <p><em>3. Dynamic subset with computed positions:</em></p>
 * <pre>{@code
 * PackedCollection data = new PackedCollection(shape(50, 50));
 * data.randFill();
 * 
 * // Position determined at runtime
 * PackedCollection position = new PackedCollection(2);
 * position.set(0, 15.0); // x-offset
 * position.set(1, 25.0); // y-offset
 * 
 * // Extract 5x5 subset at dynamic position
 * CollectionProducer dynamicProducer =
 *     subset(shape(5, 5), p(data), p(position));
 * PackedCollection window = dynamicProducer.get().evaluate();
 * }</pre>
 *
 * <p><em>4. Integration with other operations:</em></p>
 * <pre>{@code
 * // Subset can be combined with other operations like convolution
 * PackedCollection image = new PackedCollection(shape(256, 256));
 * PackedCollection kernel = new PackedCollection(shape(3, 3));
 * 
 * // Extract patches for convolution
 * for (int y = 0; y < 254; y++) {
 *     for (int x = 0; x < 254; x++) {
 *         CollectionProducer patch =
 *             subset(shape(3, 3), p(image), x, y);
 *         // Apply kernel to patch...
 *     }
 * }
 * }</pre>
 *
 * <p><strong>Performance Considerations:</strong></p>
 * <ul>
 *   <li>The subset operation copies data from the source to a new collection using optimized index projection</li>
 *   <li>Memory access patterns are optimized for the underlying hardware</li>
 *   <li>Static positions enable compile-time optimizations</li>
 *   <li>Dynamic positions provide runtime flexibility at a small performance cost</li>
 * </ul>
 *
 * @see CollectionFeatures#subset(TraversalPolicy, Producer, int...)
 * @see CollectionFeatures#subset(TraversalPolicy, Producer, Expression...)
 * @see CollectionFeatures#subset(TraversalPolicy, Producer, Producer)
 * @see PackedCollection
 * @see TraversalPolicy
 *
 * @author Michael Murray
 * @since 0.68
 */
public class PackedCollectionSubset
		extends IndexProjectionProducerComputation {
	/** The position expressions specifying the starting offset within each dimension of the source collection. */
	private Expression[] pos;

	/**
	 * Creates a subset computation with static integer positions.
	 * This is the most common constructor for extracting subsets at compile-time known positions.
	 *
	 * <p>Example usage:</p>
	 * <pre>{@code
	 * // Extract a 5x5 subset starting at position (10, 15) from a 2D collection
	 * PackedCollectionSubset<PackedCollection> subset =
	 *     new PackedCollectionSubset<>(shape(5, 5), collection, 10, 15);
	 * }</pre>
	 *
	 * @param shape The desired shape (dimensions) of the resulting subset
	 * @param collection The source collection to extract from, must implement {@link Shape}
	 * @param pos The starting position coordinates as integers, one per dimension of {@code shape}
	 *            (see {@link #PackedCollectionSubset(TraversalPolicy, Producer, Expression...)})
	 * @throws IllegalArgumentException if collection doesn't implement Shape interface
	 */
	public PackedCollectionSubset(TraversalPolicy shape, Producer<?> collection, int... pos) {
		this(shape, collection, IntStream.of(pos).mapToObj(i -> new IntegerConstant(i)).toArray(Expression[]::new));
	}

	/**
	 * Creates a subset computation with expression-based positions.
	 * This constructor allows for more complex position calculations that may involve
	 * runtime expressions or computed values.
	 *
	 * <p>Example usage:</p>
	 * <pre>{@code
	 * // Extract subset with computed starting positions
	 * Expression xOffset = e(baseX).add(e(deltaX));
	 * Expression yOffset = e(baseY).add(e(deltaY));
	 * PackedCollectionSubset<PackedCollection> subset =
	 *     new PackedCollectionSubset<>(shape(3, 3), collection, xOffset, yOffset);
	 * }</pre>
	 *
	 * <p>When {@code shape} has fewer dimensions than the collection, the subset is taken
	 * from every item of the collection: the collection's leading dimensions enumerate the
	 * items, its trailing dimensions (one per dimension of {@code shape}) form each item, and
	 * {@code pos} locates the subset within an item. The resulting computation has the
	 * collection's leading dimensions prepended to {@code shape} and traverses them, so its
	 * count is the number of items. For example, a {@code (1)} subset at position {@code 0}
	 * of an {@code (n, 2)} collection is the {@code (n, 1)} collection of the first
	 * component of every row.</p>
	 *
	 * @param shape The desired shape (dimensions) of the resulting subset, or of the subset
	 *              of each item when it has fewer dimensions than the collection
	 * @param collection The source collection to extract from, must implement {@link Shape}
	 * @param pos The starting position coordinates as expressions, one per dimension of {@code shape}
	 * @throws IllegalArgumentException if collection doesn't implement Shape interface
	 */
	public PackedCollectionSubset(TraversalPolicy shape, Producer<?> collection, Expression... pos) {
		super("subset", subsetShape(Shape.requireShape("Subset", collection), shape), null, collection);

		this.pos = itemPosition(shape, pos);
		init();
	}

	/**
	 * Returns the shape of the subset taken from every item of a collection. The leading
	 * dimensions of {@code collection} that {@code item} does not have enumerate the items:
	 * the collection is traversed at that depth and its item dimensions are replaced by
	 * {@code item}. The result carries no ordering, since it describes a new collection
	 * rather than a view of the source collection.
	 *
	 * @param collection the shape of the source collection
	 * @param item the shape of the subset of a single item
	 * @return the shape of the subset, or {@code item} when the collection has no more
	 *         dimensions than it
	 */
	private static TraversalPolicy subsetShape(TraversalPolicy collection, TraversalPolicy item) {
		int depth = collection.getDimensions() - item.getDimensions();
		if (depth <= 0) return item;

		return collection.traverse(depth).replace(item).withOrder(null);
	}

	/**
	 * Returns the position of the subset of every item within the collection: the given
	 * position within one item, preceded by a zero for each leading dimension that
	 * {@link #subsetShape(TraversalPolicy, TraversalPolicy)} added to the shape of this subset.
	 * When the subset has as many dimensions as {@code item}, the position is returned as
	 * given.
	 *
	 * @param item the shape of the subset of a single item
	 * @param pos the position within one item, one coordinate per dimension of {@code item}
	 * @return the position within the full collection
	 */
	private Expression[] itemPosition(TraversalPolicy item, Expression... pos) {
		int depth = getShape().getDimensions() - item.getDimensions();
		return Stream.concat(Stream.generate(() -> new IntegerConstant(0)).limit(depth), Stream.of(pos))
				.toArray(Expression[]::new);
	}

	/**
	 * Creates a subset computation with dynamic positions provided by another Producer.
	 * This constructor enables runtime-computed positions, where the subset location
	 * is determined by the values in another collection.
	 *
	 * <p>Example usage:</p>
	 * <pre>{@code
	 * // Create position vector
	 * PackedCollection position = new PackedCollection(3); // for 3D subset
	 * position.set(0, 20.0); // x-offset
	 * position.set(1, 30.0); // y-offset  
	 * position.set(2, 10.0); // z-offset
	 * 
	 * // Extract subset at dynamic position
	 * PackedCollectionSubset<PackedCollection> subset =
	 *     new PackedCollectionSubset<>(shape(5, 5, 5), collection, p(position));
	 * }</pre>
	 *
	 * @param shape The desired shape (dimensions) of the resulting subset
	 * @param collection The source collection to extract from, must implement {@link Shape}
	 * @param pos A Producer that generates position coordinates at runtime
	 * @throws IllegalArgumentException if collection doesn't implement Shape interface
	 * @throws IllegalArgumentException if position producer shape doesn't match input dimensions
	 */
	public PackedCollectionSubset(TraversalPolicy shape, Producer<?> collection, Producer<?> pos) {
		super("subset", shape, null, collection, pos);
		Shape.requireShape("Subset", collection);

		if (!shape(pos).equalsIgnoreAxis(shape(shape.getDimensions()))) {
			throw new IllegalArgumentException();
		}
	}

	/**
	 * Returns the memory length required for this computation.
	 * For subset operations, this is always 1 as we work with single elements.
	 *
	 * @return Always returns 1 for subset operations
	 */
	@Override
	public int getMemLength() { return 1; }

	/**
	 * Returns the total number of elements that will be processed during traversal.
	 * This corresponds to the total size of the output subset shape.
	 *
	 * @return The total count of elements in the subset
	 */
	@Override
	public long getCountLong() {
		long count = getShape().traverseEach().getCountLong();
		if (count <= 0) {
			throw new IllegalStateException(
				"PackedCollectionSubset reports count=" + count +
				" for shape " + getShape() +
				"; the source TraversalPolicy is zero-sized — " +
				"check the collection producer's shape");
		}
		return count;
	}

	/**
	 * Returns the number of statements needed for kernel generation.
	 * This is used internally by the code generation system.
	 *
	 * @param context The kernel structure context
	 * @return The number of statements required (same as memory length)
	 */
	@Override
	protected int getStatementCount(KernelStructureContext context) {
		return getMemLength();
	}

	/**
	 * Creates the destination collection for storing subset results.
	 * This is a specialized method that ensures the destination matches the subset shape.
	 *
	 * <p>Note: This custom destination creation should not be necessary in future versions,
	 * as indicated by the TODO comment in the original code.</p>
	 *
	 * @param len The expected length, must match the subset shape total size
	 * @return A new PackedCollection with the appropriate subset shape
	 * @throws IllegalArgumentException if len doesn't match the subset shape total size
	 */
	// TODO  This custom destination creation should not be necessary
	@Override
	public PackedCollection createDestination(int len) {
		if (len != getShape().getTotalSize())
			throw new IllegalArgumentException("Subset kernel size must match subset shape (" + getShape().getTotalSize() + ")");

		return new PackedCollection(getShape().traverseEach());
	}

	/**
	 * Projects an index from the output subset space to the input collection space.
	 * This is the core method that handles the mathematical transformation of indices
	 * to implement the subset operation.
	 *
	 * <p>The method handles both static positions (compile-time) and dynamic positions
	 * (runtime) by delegating to the appropriate TraversalPolicy subset method.</p>
	 *
	 * @param index The index in the output subset coordinate system
	 * @return The corresponding index in the input collection coordinate system
	 */
	@Override
	protected Expression projectIndex(Expression index) {
		Expression block;
		long blockSize = getShape().getTotalSizeLong();

		if (!isFixedCount()) {
			// Determine the current block
			block = index.divide(blockSize);
			index = index.imod(blockSize);
		} else {
			// There can be only one block
			block = e(0);
		}

		TraversalPolicy inputShape = ((Shape) getInputs().get(1)).getShape();

		Expression<?> p;

		if (pos == null) {
			Expression[] pos = new Expression[inputShape.getDimensions()];
			for (int i = 0; i < pos.length; i++)
				pos[i] = getCollectionArgumentVariable(2).getValueAt(e(i)).toInt();

			p = inputShape.subset(getShape(), index, pos);
		} else {
			p = inputShape.subset(getShape(), index, pos);
		}

		return block.multiply(inputShape.getTotalSizeLong()).add(p);
	}

	/**
	 * Computes the derivative of this subset operation with respect to a target producer.
	 *
	 * <p>For the direct case where the input matches the target (d(subset(x))/dx),
	 * this method returns an efficient sparse projection matrix via
	 * {@link SubsetProjectionComputation}. Each Jacobian entry is computed in O(1)
	 * using a conditional expression, avoiding the expensive identity matrix creation
	 * and projection that the parent class would perform.</p>
	 *
	 * <p>For the chain rule case (d(subset(f(x)))/dx), this delegates to the parent
	 * class which applies index projection to the input's delta.</p>
	 *
	 * @param target The producer with respect to which the derivative is computed
	 * @return A CollectionProducer representing the Jacobian matrix
	 */
	@Override
	protected CollectionProducer deltaDependent(Producer<?> target, ReduceAxis axis, Producer<PackedCollection> weight) {
		if (axis == ReduceAxis.NONE && pos != null && getInputs().get(1).refersTo(target)) {
			TraversalPolicy outputShape = getShape();
			TraversalPolicy inputShape = ((Shape) getInputs().get(1)).getShape();
			TraversalPolicy jacobianShape = outputShape.append(inputShape);
			return new SubsetProjectionComputation(jacobianShape, outputShape, inputShape, pos);
		}

		return super.deltaDependent(target, axis, weight);
	}

	/**
	 * Returns the transpose of this subset applied to {@code values}: the values placed at the
	 * position of the subset within a collection the shape of the input, with zero everywhere the
	 * subset does not read. Each input element is read at most once, so this is exactly what the
	 * output-reduced delta carries back to the input, and it is no larger than the input.
	 *
	 * <p>Only a subset at a position known when the graph is built, taken once from an input with
	 * as many dimensions as the subset, has this form; a subset at a position computed at run time,
	 * or one that repeats over several blocks, returns {@code null} and contracts the Jacobian.</p>
	 *
	 * @param values a producer in the shape of this subset
	 * @return the values padded with zeros to the shape of the input, or {@code null}
	 */
	@Override
	protected CollectionProducer transposeProjection(Producer<PackedCollection> values) {
		if (pos == null || !isFixedCount()) return null;

		TraversalPolicy inputShape = ((Shape) getInputs().get(1)).getShape();
		if (inputShape.getDimensions() != getShape().getDimensions() || pos.length != inputShape.getDimensions()) {
			return null;
		}

		int[] position = new int[pos.length];
		for (int i = 0; i < pos.length; i++) {
			if (pos[i].intValue().isEmpty()) return null;
			position[i] = pos[i].intValue().getAsInt();
		}

		return pad(inputShape.traverseEach(), values, position);
	}

	/**
	 * Generates a new instance of this computation with different child processes.
	 * This method is used internally by the computation graph system for optimization
	 * and transformation purposes.
	 *
	 * @param children The new child processes to use
	 * @return A new PackedCollectionSubset instance with the updated children
	 * @throws UnsupportedOperationException if an unsupported number of children is provided
	 */
	@Override
	public PackedCollectionSubset generate(List<Process<?, ?>> children) {
		if (getChildren().size() == 3) {
			return new PackedCollectionSubset(getShape(), (Producer<?>) children.get(1), (Producer<?>) children.get(2));
		} else if (getChildren().size() == 2) {
			return new PackedCollectionSubset(getShape(), (Producer<?>) children.get(1), pos);
		} else {
			throw new UnsupportedOperationException();
		}
	}

	/**
	 * Describes the position of this subset: the position expressions when they are fixed,
	 * or that the position is read from the second input, whose own signature is part of
	 * the {@link #signature() signature}, when it is dynamic. The projection itself cannot
	 * be applied for a dynamic position until the kernel arguments exist.
	 *
	 * @return a description of the position of this subset
	 */
	@Override
	protected String projectionSignature() {
		if (pos == null) return "dynamicPosition";

		return Stream.of(pos).map(Expression::signature)
				.collect(Collectors.joining("[%]"));
	}
}
