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

package org.almostrealism.collect.computations;

import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducerParallelProcess;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A concrete implementation of {@link TraversableExpressionComputation} that accepts
 * a function to define the expression logic. This is the most commonly used implementation
 * for creating custom traversable expression computations without needing to extend
 * the abstract base class.
 * By default, instances of {@link DefaultTraversableExpressionComputation} will not have
 * signatures generated as there may be details of the {@link CollectionExpression} which
 * would not be captured in the signature.
 * 
 * <p>This class allows users to provide a {@link Function} that transforms input
 * {@link TraversableExpression} arguments into a {@link CollectionExpression}, making it
 * easy to create custom mathematical operations on multi-dimensional collections.
 * 
 * <h3>Common Usage Patterns</h3>
 * 
 * <p><strong>Element-wise operations:</strong>
 * <pre>{@code
 * // Create a computation that squares each element
 * DefaultTraversableExpressionComputation<PackedCollection> square =
 *     new DefaultTraversableExpressionComputation<>(
 *         "square", inputShape,
 *         args -> DefaultCollectionExpression.create(inputShape,
 *             idx -> Product.of(
 *                 args[1].getValueAt(idx),
 *                 args[1].getValueAt(idx))),
 *         inputProducer);
 * }</pre>
 * 
 * <p><strong>Reduction operations:</strong>
 * <pre>{@code
 * // Sum pairs of adjacent elements
 * DefaultTraversableExpressionComputation<PackedCollection> pairSum =
 *     new DefaultTraversableExpressionComputation<>(
 *         "pairSum", outputShape,
 *         args -> DefaultCollectionExpression.create(outputShape,
 *             idx -> Sum.of(
 *                 args[1].getValueAt(new IntegerConstant(0)),
 *                 args[1].getValueAt(new IntegerConstant(1)))),
 *         inputProducer);
 * }</pre>
 *
 * @see TraversableExpressionComputation
 * @see TraversableExpression
 * @see CollectionExpression
 *
 * @author Michael Murray
 */
public class DefaultTraversableExpressionComputation
		extends TraversableExpressionComputation {

	/**
	 * The function that defines how to transform input traversable expressions
	 * into a collection expression representing the desired computation.
	 */
	private final Function<TraversableExpression[], CollectionExpression> expression;

	/**
	 * The details of the {@link CollectionExpression} that the standard signature (the name, the
	 * output shape and the signatures of the inputs) does not capture, such as a position the
	 * expression function reads, or null when this computation generates no signature. When null,
	 * signature() returns null, preventing caching of the generated program. An empty string means
	 * the standard signature determines the expression on its own.
	 */
	private final String signatureDetail;

	/**
	 * Constructs a DefaultTraversableExpressionComputation.
	 * 
	 * @param name The name of this computation for debugging and identification
	 * @param shape The {@link TraversalPolicy} defining the output shape and traversal pattern
	 * @param expression A function that transforms input {@link TraversableExpression} arrays
	 *                   into a {@link CollectionExpression} representing the computation logic
	 * @param args Variable number of {@link Producer}s providing input collections
	 */
	@SafeVarargs
	public DefaultTraversableExpressionComputation(String name, TraversalPolicy shape,
												   Function<TraversableExpression[], CollectionExpression> expression,
												   Producer<PackedCollection>... args) {
		this(name, shape, false, expression, args);
	}

	/**
	 * Constructs a DefaultTraversableExpressionComputation, choosing whether it generates a
	 * signature.
	 * 
	 * @param name The name of this computation for debugging and identification
	 * @param shape The {@link TraversalPolicy} defining the output shape and traversal pattern
	 * @param generateSignature Whether to generate a signature for identifying the generated
	 *                         program for reuse
	 * @param expression A function that transforms input {@link TraversableExpression} arrays
	 *                   into a {@link CollectionExpression} representing the computation logic
	 * @param args Variable number of {@link Supplier} arguments providing evaluable input collections
	 */
	@SafeVarargs
	public DefaultTraversableExpressionComputation(String name, TraversalPolicy shape,
												   boolean generateSignature,
												   Function<TraversableExpression[], CollectionExpression> expression,
												   Producer<PackedCollection>... args) {
		this(name, shape, generateSignature ? "" : null, expression, args);
	}

	/**
	 * Constructs a DefaultTraversableExpressionComputation whose signature is the standard
	 * signature extended by the details of its expression that the standard signature does not
	 * capture. Two computations with the same name, output shape, inputs and details must
	 * produce the same expression.
	 *
	 * @param name            The name of this computation for debugging and identification
	 * @param shape           The {@link TraversalPolicy} defining the output shape and traversal pattern
	 * @param signatureDetail The details of the expression the standard signature does not
	 *                        capture, empty if there are none, or null to generate no signature
	 * @param expression      A function that transforms input {@link TraversableExpression} arrays
	 *                        into a {@link CollectionExpression} representing the computation logic
	 * @param args            Variable number of {@link Producer}s providing input collections
	 */
	@SafeVarargs
	public DefaultTraversableExpressionComputation(String name, TraversalPolicy shape,
												   String signatureDetail,
												   Function<TraversableExpression[], CollectionExpression> expression,
												   Producer<PackedCollection>... args) {
		super(name, shape, validateArgs(args));
		this.expression = expression;
		this.signatureDetail = signatureDetail;
		setMetadata(getMetadata().withSignature(signature()));
	}

	/**
	 * Constructs a DefaultTraversableExpressionComputation with a fixed collection expression.
	 * This constructor is useful when the computation logic doesn't depend on the input arguments
	 * and always produces the same expression pattern.
	 * 
	 * @param name The name of this computation for debugging and identification
	 * @param shape The {@link TraversalPolicy} defining the output shape and traversal pattern
	 * @param expression A fixed {@link CollectionExpression} that will be used regardless of inputs
	 */
	public DefaultTraversableExpressionComputation(String name, TraversalPolicy shape,
												   CollectionExpression expression) {
		super(name, shape);
		this.expression = (arguments) -> expression;
		this.signatureDetail = null;
	}

	/**
	 * Implements the abstract method from {@link TraversableExpressionComputation}.
	 * Applies the stored expression function to transform the input traversable expressions
	 * into a collection expression.
	 * 
	 * @param args Array of {@link TraversableExpression} objects representing the inputs
	 * @return The {@link CollectionExpression} resulting from applying the expression function
	 */
	@Override
	protected CollectionExpression getExpression(TraversableExpression... args) {
		return expression.apply(args);
	}

	/**
	 * Generates a new instance of this computation with different child processes.
	 * This method is used internally for computation graph transformations and optimizations.
	 * 
	 * @param children List of child {@link Process} objects to use as inputs for the new instance
	 * @return A new {@link DefaultTraversableExpressionComputation} with the specified children
	 */
	@Override
	public CollectionProducerParallelProcess generate(List<Process<?, ?>> children) {
		return copyConfigurationTo(new DefaultTraversableExpressionComputation(getName(), getShape(),
						signatureDetail, expression,
					children.stream().skip(1).toArray(Producer[]::new)));
	}

	/**
	 * Delegates to {@link TraversableExpressionComputation#signature()}, extended by the
	 * {@link #signatureDetail details} of the expression it does not capture, if the computation
	 * is configured to generate a signature.
	 *
	 * @return The signature string, or null if signature is disabled
	 */
	@Override
	public String signature() {
		if (signatureDetail == null) return null;

		String signature = super.signature();
		if (signature == null || signatureDetail.isEmpty()) return signature;
		return signature + "{" + signatureDetail + "}";
	}

	/**
	 * Creates a computation that always returns a fixed collection value.
	 * This is useful for creating constant computations that don't depend on any inputs.
	 *
	 * @param value The fixed collection value to return
	 * @return A {@link FixedCollectionComputation} that always produces the fixed value
	 */
	public static FixedCollectionComputation fixed(PackedCollection value) {
		return fixed(value, null);
	}

	/**
	 * Creates a computation that always returns a fixed collection value with custom post-processing.
	 * This is useful for creating constant computations that don't depend on any inputs but require
	 * specific post-processing of the output.
	 *
	 * @param value The fixed collection value to return
	 * @param postprocessor Optional function for post-processing the output, or null for no post-processing
	 * @return A {@link FixedCollectionComputation} that always produces the fixed value
	 */
	public static FixedCollectionComputation fixed(
			PackedCollection value, BiFunction<MemoryData, Integer, PackedCollection> postprocessor) {
		return (FixedCollectionComputation)
				new FixedCollectionComputation(value).setPostprocessor(postprocessor);
	}
}
