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

package org.almostrealism.algebra.computations;

import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Equals;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.Mask;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.AggregatedProducerComputation;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;

import java.util.List;

/**
 * A computation that performs a weighted sum with a loop over one dimension
 * (outer loop, using native Repeated scope) and an unrolled weighted sum
 * over another dimension (inner sum, unrolled expressions).
 *
 * <p>This is designed for operations like ConvTranspose1d where we need to sum
 * over inputChannels * kernelSize elements. Instead of unrolling all 32K operations,
 * we loop over inputChannels (native loop) and unroll only kernelSize elements
 * (small expression tree).</p>
 *
 * <h2>Mathematical Operation</h2>
 * <p>For each output element, computes:</p>
 * <pre>
 * output[o] = sum(outer=0..outerCount-1) sum(inner=0..innerCount-1)
 *             input[outer, o+inner] * weights[outer, inner]
 * </pre>
 *
 * <p>The outer sum becomes a native for-loop, and the inner sum is unrolled
 * into a small expression tree.</p>
 *
 * <h2>Generated Code Structure</h2>
 * <pre>
 * double result = 0.0;
 * for (int ic = 0; ic &lt; outerCount; ic++) {
 *     // Unrolled inner sum (small)
 *     double partial = input[...] * weight[...];  // k=0
 *     partial += input[...] * weight[...];        // k=1
 *     ...
 *     partial += input[...] * weight[...];        // k=innerCount-1
 *     result += partial;
 * }
 * </pre>
 *
 * @author Michael Murray
 */
public class LoopedWeightedSumComputation extends AggregatedProducerComputation {

	/** The number of inner (kernel) elements summed together for each output element. */
	private final int innerCount;

	/** The shape of the input collection. */
	private final TraversalPolicy inputShape;

	/** The shape of the weight collection. */
	private final TraversalPolicy weightShape;

	/** Strategy for computing the linear index into the input array during accumulation. */
	private final InputIndexer inputIndexer;

	/** Strategy for computing the linear index into the weight array during accumulation. */
	private final WeightIndexer weightIndexer;

	/**
	 * Functional interface for computing input array indices.
	 */
	@FunctionalInterface
	public interface InputIndexer {
		/**
		 * Computes the linear index into the input array.
		 *
		 * @param outputIndex the current output element index (global)
		 * @param outerIndex the outer loop index (e.g., inputChannel)
		 * @param innerIndex the inner loop index (e.g., kernel position)
		 * @return the linear index into the input array
		 */
		Expression<?> index(Expression<?> outputIndex, Expression<?> outerIndex, Expression<?> innerIndex);
	}

	/**
	 * Functional interface for computing weight array indices.
	 */
	@FunctionalInterface
	public interface WeightIndexer {
		/**
		 * Computes the linear index into the weight array.
		 *
		 * @param outputIndex the current output element index (global)
		 * @param outerIndex the outer loop index (e.g., inputChannel)
		 * @param innerIndex the inner loop index (e.g., kernel position)
		 * @return the linear index into the weight array
		 */
		Expression<?> index(Expression<?> outputIndex, Expression<?> outerIndex, Expression<?> innerIndex);
	}

	/**
	 * Creates a new LoopedWeightedSumComputation.
	 *
	 * @param name the computation name
	 * @param outputShape the shape of the output
	 * @param outerCount the number of iterations in the outer loop (becomes native loop)
	 * @param innerCount the number of elements in the inner sum (becomes unrolled)
	 * @param inputShape the shape of the input tensor
	 * @param weightShape the shape of the weight tensor
	 * @param inputIndexer function to compute input indices
	 * @param weightIndexer function to compute weight indices
	 * @param input the input producer
	 * @param weights the weights producer
	 */
	public LoopedWeightedSumComputation(String name,
										TraversalPolicy outputShape,
										int outerCount,
										int innerCount,
										TraversalPolicy inputShape,
										TraversalPolicy weightShape,
										InputIndexer inputIndexer,
										WeightIndexer weightIndexer,
										Producer<PackedCollection> input,
										Producer<PackedCollection> weights) {
		super(name, outputShape, outerCount, input, weights);
		this.innerCount = innerCount;
		this.inputShape = inputShape;
		this.weightShape = weightShape;
		this.inputIndexer = inputIndexer;
		this.weightIndexer = weightIndexer;

		// Refresh the signature captured before the indexers were assigned
		init();
	}

	/**
	 * Returns zero: every output element starts the weighted sum empty.
	 *
	 * @param args  the traversable arguments
	 * @param index the position within the output block
	 * @return the constant {@code 0.0}
	 */
	@Override
	protected Expression<?> getInitialValue(TraversableExpression[] args, Expression index) {
		return new DoubleConstant(0.0);
	}

	/**
	 * Adds the inner sum of one outer iteration to the accumulator.
	 *
	 * @param accumulator the weighted sum so far
	 * @param element     the inner sum of the next outer iteration
	 * @return {@code accumulator + element}
	 */
	@Override
	protected Expression<?> combine(Expression<?> accumulator, Expression<?> element) {
		return accumulator.add(element);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>When inlined, this weighted sum unrolls both its loops (see
	 * {@link #getValueAt(Expression)}): the {@code count} outer iterations each emit the
	 * {@code innerCount} products of their inner sum, so each output element's expression holds
	 * {@code count * innerCount} product terms. The width is therefore that product, larger than
	 * the {@code count} the base aggregation reports because the inner sum is unrolled as well.</p>
	 */
	@Override
	public long getExpansionWidth() {
		return Math.max(1L, (long) count * innerCount);
	}

	/**
	 * Computes the inner weighted sum for a given output index and outer loop index.
	 * This method is shared by both getValueAt() and getExpression().
	 *
	 * @param args the traversable arguments
	 * @param outputIndex the output element index
	 * @param outerIndex the outer loop index
	 * @return expression computing the inner weighted sum
	 */
	private Expression<?> computeInnerSum(TraversableExpression[] args, Expression<?> outputIndex, Expression<?> outerIndex) {
		Expression<?> innerSum = new DoubleConstant(0.0);
		for (int i = 0; i < innerCount; i++) {
			Expression<Integer> innerIdx = new IntegerConstant(i);
			Expression<?> inputIdx = inputIndexer.index(outputIndex, outerIndex, innerIdx);
			Expression<?> weightIdx = weightIndexer.index(outputIndex, outerIndex, innerIdx);

			Expression<?> inputVal = args[1].getValueAt(inputIdx);
			Expression<?> weightVal = args[2].getValueAt(weightIdx);

			innerSum = innerSum.add(inputVal.multiply(weightVal));
			innerSum = innerSum.generate(innerSum.flatten());
		}
		return innerSum;
	}

	/**
	 * Unrolls both the outer and inner sums into a single weighted-sum expression for one output
	 * element, over the given traversable arguments. Each outer iteration's result is flattened
	 * via {@code generate(flatten())} to keep the expression tree flat.
	 *
	 * @param args  the traversable arguments [output, input, weights]
	 * @param index the output element index
	 * @return expression computing the weighted sum at this index
	 */
	private Expression<?> computeFullSum(TraversableExpression[] args, Expression<?> index) {
		Expression<?> result = getInitialValue(args, index);
		for (int outer = 0; outer < count; outer++) {
			Expression<Integer> outerIdx = new IntegerConstant(outer);
			result = combine(result, computeInnerSum(args, index, outerIdx));
			result = result.generate(result.flatten());
		}

		return result;
	}

	/**
	 * Computes the value at a given index when embedded in another computation.
	 *
	 * <p>This override unrolls both loops using the same incremental flattening
	 * approach as the base class, delegating the inner sum to
	 * {@link #computeInnerSum}.</p>
	 *
	 * <p>For truly efficient computation with native loops, the computation must be
	 * isolated so that getScope() is called instead.</p>
	 *
	 * @param index the output index
	 * @return expression computing the weighted sum at this index
	 */
	@Override
	public Expression<Double> getValueAt(Expression index) {
		return (Expression<Double>) computeFullSum(getTraversableArguments(index), index);
	}

	/**
	 * Computes the expression for one iteration of the outer loop.
	 *
	 * <p>This method generates the inner weighted sum (unrolled over innerCount)
	 * for the current outer loop index. This is called by getScope() when
	 * generating a native loop.</p>
	 *
	 * @param args the traversable arguments [output, input, weights]
	 * @param globalIndex the global output element index
	 * @param localIndex the outer loop index (0 to outerCount-1)
	 * @return expression computing the inner weighted sum for this outer index
	 */
	@Override
	protected Expression<?> getExpression(TraversableExpression[] args, Expression globalIndex, Expression localIndex) {
		Expression<?> currentValue = getCurrentOutputValue(getOutputVariable(), globalIndex);
		return combine(currentValue, computeInnerSum(args, globalIndex, localIndex));
	}

	/**
	 * Returns the full Jacobian of this weighted sum with respect to one of its two operands, as a
	 * closed form rather than by differentiating the unrolled {@link #getValueAt(Expression)}
	 * expression.
	 *
	 * <p>This computation is bilinear: each output is a sum of products of one input element and
	 * one weight element, so the derivative of an output with respect to a target element of one
	 * operand is the matching element of the <em>other</em> operand, summed over every
	 * {@code (outer, inner)} term whose index into the differentiated operand equals the target.
	 * The Jacobian is formed here by reading the other operand as a coefficient — exactly as the
	 * forward pass reads it — masked by that index match. The base
	 * {@code AggregatedProducerComputation} instead forms the Jacobian through a
	 * {@code ConstantRepeatedDeltaComputation}, whose single iteration index cannot carry both the
	 * output position and the outer-loop position this computation's two-level indexing needs, and
	 * which asks this computation for its compiled output variable while it is embedded in the
	 * delta. Differentiating the unrolled expression instead (through a
	 * {@code TraversableDeltaComputation}) drops the boundary mask of a non-trivial input operand,
	 * such as the zero-padded upsampled input of a transposed convolution, so the gradient reads
	 * values the forward pass treats as zero. Reading the other operand directly avoids all three:
	 * the forward construction — the native loop of {@link #getScope} and {@link #getExpression} —
	 * is untouched.</p>
	 *
	 * @param target the producer with respect to which to differentiate; it is one of the two
	 *               operands (or the stub that replaces it during chain-rule differentiation)
	 * @return the Jacobian, in the shape of this computation followed by that of the target
	 */
	@Override
	protected CollectionProducer deltaMatrix(Producer<?> target) {
		Producer<PackedCollection> input = getInputs().get(1);
		Producer<PackedCollection> weights = getInputs().get(2);

		if (weights.refersTo(target) && input.cannotMatch(target)) {
			return jacobian(false, target, input);
		} else if (input.refersTo(target) && weights.cannotMatch(target)) {
			return jacobian(true, target, weights);
		}

		return super.deltaMatrix(target);
	}

	/**
	 * Builds the closed-form Jacobian of this weighted sum with respect to one operand.
	 *
	 * <p>For each joint index into {@code output_shape.append(target_shape)}, the high-order part
	 * selects the output element and the low-order part selects the target element. The value is
	 * the sum, over the {@code outer * inner} terms of that output element, of the other operand's
	 * element — read through {@code args[1]} so that a non-trivial operand's own expression (for
	 * example a pad's boundary zeros) is honoured — masked to zero unless the differentiated
	 * operand's index for that term equals the target element.</p>
	 *
	 * @param wrtInput {@code true} to differentiate with respect to the input, {@code false} for
	 *                 the weights
	 * @param target   the operand (or its stub) with respect to which to differentiate
	 * @param other    the operand read as the coefficient: the weights when {@code wrtInput}, the
	 *                 input otherwise
	 * @return the Jacobian, in the shape of this computation followed by that of the target
	 */
	private CollectionProducer jacobian(boolean wrtInput, Producer<?> target,
										Producer<PackedCollection> other) {
		TraversalPolicy targetShape = shape(target);
		long targetSize = targetShape.getTotalSizeLong();
		TraversalPolicy jacobianShape = getShape().append(targetShape);

		return new DefaultTraversableExpressionComputation(
				wrtInput ? getName() + "InputDelta" : getName() + "WeightDelta",
				jacobianShape,
				args -> CollectionExpression.create(jacobianShape, jointIndex -> {
					Expression<?> outputIndex = jointIndex.divide(targetSize);
					Expression<?> targetIndex = jointIndex.imod(targetSize);

					Expression<?> sum = new DoubleConstant(0.0);
					for (int outer = 0; outer < count; outer++) {
						Expression<Integer> outerIdx = new IntegerConstant(outer);
						for (int inner = 0; inner < innerCount; inner++) {
							Expression<Integer> innerIdx = new IntegerConstant(inner);
							Expression<?> inputIdx = inputIndexer.index(outputIndex, outerIdx, innerIdx);
							Expression<?> weightIdx = weightIndexer.index(outputIndex, outerIdx, innerIdx);

							Expression<?> matchIdx = wrtInput ? inputIdx : weightIdx;
							Expression<?> coeffIdx = wrtInput ? weightIdx : inputIdx;
							sum = sum.add(Mask.of(Equals.of(matchIdx, targetIndex),
									args[1].getValueAt(coeffIdx)));
						}
					}

					return sum;
				}),
				other);
	}

	/**
	 * Supports the chain rule, so that the dependent delta can differentiate this computation with
	 * respect to a target reached through one of its inputs, by differentiating the regenerated
	 * expression with respect to a stub for that input (its {@link #deltaMatrix(Producer) Jacobian}).
	 *
	 * @return {@code true}
	 */
	@Override
	protected boolean isChainRuleSupported() {
		return true;
	}

	/**
	 * Always returns true to force isolation of this computation.
	 *
	 * <p>This ensures that getScope() is called (producing a native loop)
	 * rather than getValueAt() (which would unroll all iterations).</p>
	 *
	 * @param context the process context
	 * @return always true
	 */
	@Override
	public boolean isIsolationTarget(ProcessContext context) {
		// Always isolate to ensure native loop generation via getScope()
		return true;
	}

	@Override
	public LoopedWeightedSumComputation generate(List<Process<?, ?>> children) {
		return new LoopedWeightedSumComputation(
				getName(), getShape(), count, innerCount,
				inputShape, weightShape,
				inputIndexer, weightIndexer,
				(Producer<PackedCollection>) children.get(1),
				(Producer<PackedCollection>) children.get(2));
	}

	/**
	 * Returns this computation unchanged when the setting already matches.
	 * The generated loop is determined by this computation's index functions,
	 * which the base implementation's reconstruction would not carry, so a
	 * change to the loop replacement setting is not supported here.
	 *
	 * @param replaceLoop the requested loop replacement setting
	 * @return this computation
	 * @throws UnsupportedOperationException if the setting differs from the current one
	 */
	@Override
	public LoopedWeightedSumComputation withReplaceLoop(boolean replaceLoop) {
		if (isReplaceLoop() == replaceLoop) return this;
		throw new UnsupportedOperationException();
	}

	/**
	 * Extends the aggregation signature with the state that determines the
	 * generated loop: the inner element count, the operand shapes, and the
	 * structure of the two index functions (rendered against placeholder
	 * references). Without this, two looped weighted sums with matching
	 * shapes but different index arithmetic would share a signature while
	 * generating different kernels.
	 *
	 * @return The signature string, or null when the base signature is
	 *         unavailable or the indexers have not been assigned yet
	 */
	@Override
	public String signature() {
		// Superclass construction requests the signature before the indexers
		// are assigned; the constructor refreshes it once they are
		if (inputIndexer == null || weightIndexer == null) return null;

		String signature = super.signature();
		if (signature == null) return null;

		Expression output = new StaticReference(Integer.class, "signatureOutput");
		Expression outer = new StaticReference(Integer.class, "signatureOuter");
		Expression inner = new StaticReference(Integer.class, "signatureInner");
		String indexers = inputIndexer.index(output, outer, inner)
				.getExpression(Expression.defaultLanguage()) + ";" +
				weightIndexer.index(output, outer, inner)
						.getExpression(Expression.defaultLanguage());

		return signature + "{innerCount:" + innerCount +
				",input:" + inputShape.toStringDetail() +
				",weight:" + weightShape.toStringDetail() +
				",indexers:" + indexers + "}";
	}
}
