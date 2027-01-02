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

import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.CompositeEvaluable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.DynamicProducerForMemoryData;

import java.util.Arrays;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * A {@link DynamicCollectionProducer} provides a flexible way to create {@link CollectionProducer}s
 * that can dynamically generate {@link PackedCollection}s based on runtime functions and inputs.
 * It extends {@link DynamicProducerForMemoryData} and implements {@link CollectionProducer},
 * offering both kernel-based and function-based computation modes.
 * 
 * <p>This class is particularly useful for creating collections with complex computation logic
 * that needs to be determined at runtime, or when working with variable input collections
 * that influence the output generation.</p>
 * 
 * <h3>Usage Examples:</h3>
 * 
 * <h4>Simple Static Function:</h4>
 * <pre>{@code
 * // Create a producer that generates a constant collection
 * TraversalPolicy shape = new TraversalPolicy(3, 4);
 * DynamicCollectionProducer producer =
 *     new DynamicCollectionProducer<>(shape, args -> new PackedCollection(shape, 1.0, 2.0, 3.0));
 * PackedCollection result = producer.get().evaluate();
 * }</pre>
 * 
 * <h4>Kernel-based Computation:</h4>
 * <pre>{@code
 * // Create a producer for kernel execution (single function call)
 * DynamicCollectionProducer kernelProducer =
 *     new DynamicCollectionProducer<>(shape, computationFunction, true);
 * }</pre>
 * 
 * <h4>Dynamic Input-based Function:</h4>
 * <pre>{@code
 * // Create a producer that depends on input collections
 * Function<PackedCollection[], Function<Object[], PackedCollection>> inputFunction =
 *     inputs -> args -> processInputs(inputs[0], inputs[1]);
 * Producer<?> input1 = someProducer();
 * Producer<?> input2 = anotherProducer();
 * DynamicCollectionProducer dynamicProducer =
 *     new DynamicCollectionProducer<>(shape, inputFunction, false, true, input1, input2);
 * }</pre>
 *
 * <h3>Shape and Count Contract</h3>
 *
 * <p>With a fixed count, the shape describes the whole collection the function returns. With a
 * variable count ({@code fixedCount == false}) the shape describes <em>one item</em> of a batch
 * whose number of items is decided by the kernel that reads this producer, as the destination
 * factory ({@code shape.prependDimension(count)}) records; the function must then return
 * {@code count} items of that shape. A kernel argument with a variable count is not wrapped to
 * the size the function happened to return, so a function that returns fewer items than the
 * kernel reads leaves the remaining positions reading memory past the end of its result.</p>
 *
 * <p>For example, a per-row condition for a batch of rows is one value per item: it is declared
 * with the item shape {@code shape(1)} (or the variable shape {@code shape(-1, 1)}) and its
 * function returns one value per row. Declaring it as {@code shape(rows, 1)} with a variable count
 * instead asks for {@code rows} values in every item.</p>
 *
 * <h3>Producer Arguments</h3>
 *
 * <p>The producer arguments are evaluated on the host each time this producer is evaluated, and
 * their values are handed to the function. Each is therefore the root of a computation of its own,
 * which {@link #optimize(ProcessContext)} optimizes. The memory an argument is computed into for one
 * evaluation belongs to that evaluation: it is released when the function has returned, unless the
 * function's result is that memory or a view of it. A function that keeps an argument's value for
 * later must copy it.</p>
 *
 * @see CollectionProducer
 * @see DynamicProducerForMemoryData
 * @see PackedCollection
 * @see TraversalPolicy
 * 
 * @author Michael Murray
 */
public class DynamicCollectionProducer extends DynamicProducerForMemoryData<PackedCollection> implements CollectionProducer {
	/** The shape/traversal policy that defines the dimensions of the output collection */
	private final TraversalPolicy shape;
	
	/** Whether this producer should use kernel execution (single function call) vs element-wise execution (multiple calls) */
	private final boolean kernel;
	
	/** Whether this producer has a fixed count (deterministic output size) */
	private final boolean fixedCount;

	/** Function that takes input collections and returns a function for generating output */
	private final Function<PackedCollection[], Function<Object[], PackedCollection>> inputFunction;
	
	/** Array of producer arguments that will be evaluated to provide inputs to the computation */
	private final Producer<?>[] args;

	/**
	 * Creates a DynamicCollectionProducer with the simplest configuration.
	 * Uses kernel-based computation by default.
	 * 
	 * @param shape The {@link TraversalPolicy} defining the output collection's dimensions
	 * @param function The function that generates the output collection from input arguments
	 */
	public DynamicCollectionProducer(TraversalPolicy shape, Function<Object[], PackedCollection> function) {
		this(shape, function, true);
	}

	/**
	 * Creates a DynamicCollectionProducer with specified kernel usage.
	 * 
	 * @param shape The {@link TraversalPolicy} defining the output collection's dimensions
	 * @param function The function that generates the output collection from input arguments
	 * @param kernel Whether to use kernel execution (single function call) vs element-wise execution (multiple calls)
	 */
	public DynamicCollectionProducer(TraversalPolicy shape, Function<Object[], PackedCollection> function, boolean kernel) {
		this(shape, function, kernel, true);
	}

	/**
	 * Creates a DynamicCollectionProducer with specified kernel usage and count behavior.
	 * 
	 * @param shape The {@link TraversalPolicy} defining the output collection's dimensions
	 * @param function The function that generates the output collection from input arguments
	 * @param kernel Whether to use kernel execution (single function call) vs element-wise execution (multiple calls)
	 * @param fixedCount Whether this producer has a deterministic output size; when it does not,
	 *                   {@code shape} is the shape of one item (see the class documentation)
	 */
	public DynamicCollectionProducer(TraversalPolicy shape, Function<Object[], PackedCollection> function,
									 boolean kernel, boolean fixedCount) {
		this(shape, inputs -> function, kernel, fixedCount, new Producer[0]);
	}

	/**
	 * Creates a DynamicCollectionProducer that depends on input collections from other producers.
	 * This constructor allows the output function to depend on the results of evaluating
	 * other producers, enabling complex chained computations.
	 * 
	 * @param shape The {@link TraversalPolicy} defining the output collection's dimensions
	 * @param function A function that takes input collections and returns a function for output generation
	 * @param kernel Whether to use kernel execution (single function call) vs element-wise execution (multiple calls)
	 * @param fixedCount Whether this producer has a deterministic output size
	 * @param argument The first producer argument to be evaluated as input
	 * @param args Additional producer arguments to be evaluated as inputs
	 */
	public DynamicCollectionProducer(TraversalPolicy shape, Function<PackedCollection[], Function<Object[], PackedCollection>> function,
										boolean kernel, boolean fixedCount, Producer argument, Producer<?>... args) {
		this(shape, function, kernel, fixedCount, Stream.concat(Stream.of(argument), Stream.of(args)).toArray(Producer[]::new));
	}

	/**
	 * Primary constructor that creates a DynamicCollectionProducer with full configuration control.
	 * This constructor handles the most complex case where the output depends on multiple input
	 * collections that are produced by evaluating the provided producer arguments.
	 * 
	 * <p>The workflow is:
	 * <ol>
	 * <li>The {@code args} producers are evaluated to get input collections</li>
	 * <li>These input collections are passed to the {@code function}</li>
	 * <li>The function returns another function that generates the final output</li>
	 * </ol></p>
	 * 
	 * @param shape The {@link TraversalPolicy} defining the output collection's dimensions
	 * @param function A function that takes input collections and returns a function for output generation
	 * @param kernel Whether to use kernel execution (single function call) vs element-wise execution (multiple calls)
	 * @param fixedCount Whether this producer has a deterministic output size
	 * @param args Array of producers whose outputs will be used as inputs to the function
	 */
	public DynamicCollectionProducer(TraversalPolicy shape, Function<PackedCollection[], Function<Object[], PackedCollection>> function,
									 boolean kernel, boolean fixedCount, Producer[] args) {
		super(args.length > 0 ? null : function.apply(null),
				len -> new PackedCollection(shape.prependDimension(len)));
		this.shape = shape;
		this.kernel = kernel;
		this.fixedCount = fixedCount;

		this.inputFunction = function;
		this.args = args;
	}

	/**
	 * Returns the {@link TraversalPolicy} that defines the shape and dimensions 
	 * of the collections produced by this producer.
	 * 
	 * @return The traversal policy defining the output collection structure
	 */
	@Override
	public TraversalPolicy getShape() { return shape; }

	/**
	 * Returns the total number of elements in the output collection.
	 * This is calculated from the shape's total size.
	 * 
	 * @return The total size of the output collection
	 */
	@Override
	public long getOutputSize() { return getShape().getTotalSize(); }

	/**
	 * Indicates whether this producer generates collections with a fixed, 
	 * deterministic size. When true, the output size can be determined 
	 * at compilation time without evaluating the function.
	 * 
	 * @return true if the output size is fixed and deterministic
	 */
	@Override
	public boolean isFixedCount() { return fixedCount; }

	/**
	 * Creates the evaluable that generates output collections. If this producer has input
	 * arguments, it first evaluates the input producers and then applies the input function:
	 * <ol>
	 * <li>evaluate all input producers to get PackedCollections</li>
	 * <li>pass these input collections to the inputFunction to get the final generator function</li>
	 * <li>apply the generator function to produce the output</li>
	 * </ol>
	 *
	 * <p>The evaluable is a {@link CompositeEvaluable} whose components are the evaluables of the
	 * input producers, which nothing else refers to, so releasing it releases what they have
	 * memoized. The input producers are optimized by {@link #optimize(ProcessContext)}, so that
	 * {@link Process#optimize()} decides their kernel boundaries, and the memory each is computed
	 * into for one evaluation is released after the function has returned. Without input
	 * arguments, the {@link #getFunction() function} is applied directly.</p>
	 *
	 * @return a new evaluable of this producer
	 */
	@Override
	protected Evaluable<PackedCollection> createEvaluable() {
		if (args == null || args.length == 0) return super.createEvaluable();

		Evaluable<PackedCollection>[] inputs = Stream.of(args).map(Producer::get).toArray(Evaluable[]::new);
		return new CompositeEvaluable<>(arguments -> apply(inputs, arguments), (Object[]) inputs);
	}

	/**
	 * Evaluates the producer arguments, applies the function to their values, and releases the
	 * memory allocated for those values, unless the result is part of it.
	 *
	 * @param eval the evaluables of the producer arguments
	 * @param args the arguments of the evaluation
	 * @return the output of the function
	 */
	private PackedCollection apply(Evaluable<PackedCollection>[] eval, Object[] args) {
		PackedCollection[] owned = new PackedCollection[eval.length];
		PackedCollection[] inputs = new PackedCollection[eval.length];
		PackedCollection result = null;

		try {
			for (int i = 0; i < eval.length; i++) {
				// An argument that computes its value does so into memory this evaluation owns;
				// one that only refers to an existing collection provides no destination
				owned[i] = (PackedCollection) eval[i].createDestinationFor(args);
				inputs[i] = (owned[i] == null ? eval[i] : eval[i].into(owned[i])).evaluate(args);
			}

			result = inputFunction.apply(inputs).apply(args);
			return result;
		} finally {
			for (PackedCollection input : owned) {
				if (input != null && (result == null || result.getRootDelegate() != input.getRootDelegate())) {
					input.destroy();
				}
			}
		}
	}

	/**
	 * Returns this producer with each of its producer arguments optimized. An argument is evaluated
	 * on the host rather than compiled into a kernel that reads this producer, so it is the root of
	 * its own process tree and is optimized as one.
	 *
	 * @param ctx the context of the process that reads this producer, which does not reach the arguments
	 * @return the producer with optimized arguments, or this producer when there is nothing to optimize
	 */
	@Override
	public ParallelProcess<Process<?, ?>, Evaluable<? extends PackedCollection>> optimize(ProcessContext ctx) {
		if (args == null || args.length == 0) return this;

		Producer<?>[] optimized = Stream.of(args)
				.map(arg -> (Producer<?>) Process.optimized((Producer) arg))
				.toArray(Producer[]::new);
		if (Arrays.equals(args, optimized)) return this;

		return new DynamicCollectionProducer(shape, inputFunction, kernel, fixedCount, optimized);
	}

	/**
	 * Returns a signature that depends only on the {@link #getShape() shape}, when the
	 * {@link #isFixedCount() count is fixed} and the shape therefore describes the whole collection.
	 * The function never becomes part of a kernel: a kernel receives the collection it returns as an
	 * argument, evaluated on every run, so otherwise identical computations that read dynamic
	 * producers of the same shape share one compiled kernel.
	 *
	 * @return the signature, or {@code null} when the count is variable or the shape has an ordering
	 *         without a signature
	 */
	@Override
	public String signature() {
		if (!isFixedCount()) return null;

		TraversalOrdering order = shape.getOrder();
		String ordering = order == null ? "" : order.signature();
		return ordering == null ? null : "dynamic|" + shape.toStringDetail() + "|order=" + ordering;
	}

	/**
	 * Returns the producer arguments of this producer. They are evaluated on the host
	 * rather than exposed as process children, so they are presented here for matching;
	 * otherwise a producer computed from a target would be reported as independent of it.
	 *
	 * @return the producer arguments, empty when there are none
	 */
	@Override
	public Stream<? extends Producer<?>> matchableInputs() {
		return args == null ? Stream.empty() : Stream.of(args);
	}

	/**
	 * Creates a new {@link CollectionProducer} that traverses along the specified axis.
	 * This operation changes how the collection is accessed and iterated, effectively
	 * creating a view that processes the collection differently along the given dimension.
	 * 
	 * @param axis The axis along which to traverse the collection
	 * @return A new ReshapeProducer configured for axis traversal
	 */
	@Override
	public CollectionProducer traverse(int axis) {
		return new ReshapeProducer(axis, this);
	}

	/**
	 * Creates a new {@link CollectionProducer} with the specified shape.
	 * This operation reshapes the output collection to match the provided
	 * {@link TraversalPolicy} without changing the underlying data generation logic.
	 * 
	 * @param shape The new {@link TraversalPolicy} defining the desired collection shape
	 * @return A new ReshapeProducer configured with the specified shape
	 */
	@Override
	public CollectionProducer reshape(TraversalPolicy shape) {
		return new ReshapeProducer(shape, this);
	}

	/**
	 * Returns an {@link Evaluable} that can be used to execute this producer and generate
	 * the output collection. The behavior depends on the kernel configuration:
	 * 
	 * <ul>
	 * <li><strong>Kernel mode (kernel=true):</strong> Uses the parent class implementation,
	 *     which applies the function once to produce the entire output collection</li>
	 * <li><strong>Function mode (kernel=false):</strong> Returns the evaluable from
	 *     {@link #createEvaluable()} directly, without destination support</li>
	 * </ul>
	 *
	 * @return An evaluable that produces collections of type T when executed
	 */
	@Override
	public Evaluable<PackedCollection> get() {
		if (kernel) {
			return super.get();
		} else {
			return createEvaluable();
		}
	}
}
