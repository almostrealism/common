/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.collect.computations;

import io.almostrealism.code.MemoryProvider;
import io.almostrealism.collect.CollectionVariable;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.Scope;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * Abstract base for the computations that find, for each group of a {@link PackedCollection}, the
 * positions of its most extreme (largest or smallest) elements. The groups are the items of the
 * input at its traversal axis, and the result holds, for each of them, the
 * {@link #getPositionCount() requested number} of positions, most extreme first. With one position
 * per group this is the index of the extremum.
 *
 * <p><b>Order.</b> A position ranks above another when its element is
 * {@link #isReplacement more extreme}, or when the two elements are equal and it is the earlier
 * position. Equal elements therefore appear in position order, and the first slot holds the first
 * occurrence of the extremum.</p>
 *
 * <p><b>Search.</b> Each group is searched by one pass over its elements in position order, keeping
 * the best positions seen so far in the group's output slots, most extreme first. Every element is
 * inserted into those slots: the slots it is not more extreme than are kept, the first slot it is
 * more extreme than (or the first vacant slot) receives it, and every later slot receives the
 * position previously held by the slot before it. Because elements arrive in position order and
 * only a strictly more extreme element displaces a held one, an equal element never displaces an
 * earlier one, which is the order above. The pass does {@code size * k} comparisons for a group of
 * {@code size} elements and {@code k} positions and needs no storage beyond the output. With one
 * position the insertion is the familiar search for the extremum: the held index is replaced
 * whenever the element at the iteration's position is more extreme.</p>
 *
 * <p>Each output element locates its group by its own position, never by the kernel index, because
 * when the computation is embedded in a kernel of a different size the kernel index identifies an
 * element of that kernel rather than of this computation. The search is correct whether or not it
 * is isolated: embedded, {@link #getValueAt(Expression)} computes each output element on its own,
 * which for more than one position repeats the whole search of the group for every slot. The
 * embedded expression also grows exponentially with the size of a group, for one position as for
 * several, because each step repeats the positions held before it, so only small groups are
 * practical to compile that way. That cost is why
 * {@link #isIsolationTarget(ProcessContext)} recommends isolating such a search; the recommendation
 * is the optimizer's to take or decline, and the positions chosen do not depend on it.</p>
 *
 * <p>The only difference between the {@link IndexOfMaxComputation maximum} and the
 * {@link IndexOfMinComputation minimum} is the direction of the comparison that decides a
 * replacement; everything else — the search itself and the kernel it compiles to — is shared
 * here.</p>
 *
 * <p><b>Measurements.</b> {@code IndicesOfMaxTest.measuresKernelSizeAndTime} compiles the search
 * for the eight largest positions of a random vector with the default backends of an Apple
 * M-series machine (Metal, OpenCL and JNI available) and records the generated source and timing.
 * The {@code [size, size]} rank grid that {@code indicesOfMax} built for {@code k > 1} before this
 * search existed compiled 7 kernels (7159 characters of source) for 256 candidates and 6 kernels
 * (6718 characters) for 32768, its rank sum on Metal, and evaluated in 2.3 ms and 9.8 ms once compiled; its
 * work grew with the square of the candidate count. This search compiles one kernel for either
 * size (4302 and 4394 characters), which runs as a single work item on the JNI backend, and
 * evaluates in 0.54 ms and 0.73 ms once compiled; its work grows with {@code size * k}. First
 * evaluation, which includes compilation, took 376 ms and 373 ms for the grid and 266 ms and
 * 234 ms for the search. The figures are for one machine; CUDA and other OpenCL devices were not
 * measured.</p>
 *
 * @see IndexOfMaxComputation
 * @see IndexOfMinComputation
 *
 * @author Michael Murray
 */
public abstract class IndexOfExtremumComputation extends TraversableRepeatedProducerComputation {
	/** The number of elements in each group of the input. */
	private final int size;

	/** The number of positions found for each group. */
	private final int positions;

	/**
	 * Constructs a computation of the positions of the {@code positions} most extreme elements
	 * of each group of an input of the given shape.
	 *
	 * @param name      the operation identifier (e.g. {@code "indexOfMax"}, {@code "indexOfMin"})
	 * @param shape     the {@link TraversalPolicy} of the input
	 * @param positions the number of positions to find for each group, at least one and at most
	 *                  the size of a group
	 * @param input     the {@link Producer} of the collection to search
	 * @throws IllegalArgumentException if {@code positions} is out of range
	 */
	protected IndexOfExtremumComputation(String name, TraversalPolicy shape, int positions,
										 Producer<PackedCollection> input) {
		super(name, shape.replace(new TraversalPolicy(positions)), positions, shape.getSize(), input);
		if (positions < 1 || positions > shape.getSize()) {
			throw new IllegalArgumentException("Cannot find " + positions +
					" positions in groups of " + shape.getSize());
		}

		this.size = shape.getSize();
		this.positions = positions;
	}

	/**
	 * Returns the number of positions found for each group.
	 *
	 * @return the number of positions, one for the index of the extremum
	 */
	public int getPositionCount() { return positions; }

	/**
	 * Returns zero: before the first iteration every slot of a group holds its first position.
	 *
	 * @param args  the traversable arguments
	 * @param index the position within the output block
	 * @return the constant {@code 0}
	 */
	@Override
	protected Expression<?> getInitialValue(TraversableExpression[] args, Expression index) {
		return new IntegerConstant(0);
	}

	/**
	 * Returns whether a candidate element should replace the current extremum, which determines
	 * the direction of the search: {@code candidate > current} for a maximum and
	 * {@code candidate < current} for a minimum. The comparison is strict, so the first
	 * occurrence of the extremum within a group is the one whose index is returned.
	 *
	 * @param candidate the element at the position being considered
	 * @param current   the element at the current extremum index
	 * @return the condition under which {@code candidate} is the new extremum
	 */
	protected abstract Expression<Boolean> isReplacement(Expression<?> candidate, Expression<?> current);

	/**
	 * Returns {@code false}: embedding this search is never favored by the size of the
	 * consumer, because its unrolled {@link #getValueAt(Expression)} is not linear in the
	 * iteration count. Every step reads the input at the current index and also returns that
	 * index, so the current index appears twice in each step and the expression doubles with
	 * every iteration. The search is therefore embedded only when its iteration count is
	 * within {@link #isolationCountThreshold}, as it was before the fusion floor existed.
	 *
	 * @param context the {@link ProcessContext} of the consumer
	 * @return {@code false}
	 */
	@Override
	protected boolean isEmbeddingFavored(ProcessContext context) {
		return false;
	}

	/**
	 * Recommends isolating a search for more than one position whenever its output can be
	 * reserved; a search for one position is recommended for isolation as its parent decides.
	 * The recommendation is about cost, not correctness: the slots of an iteration read one
	 * another, so the embedded form, {@link #getValueAt(Expression)}, repeats the whole search of
	 * a group for every element of the output, while an isolated kernel searches each group once.
	 * Either form produces the same positions, and the optimizer may decline the recommendation.
	 *
	 * @param context the {@link ProcessContext} in which the computation will execute
	 * @return {@code true} if isolating this computation is recommended
	 */
	@Override
	public boolean isIsolationTarget(ProcessContext context) {
		if (positions > 1 && getOutputSize() <= MemoryProvider.MAX_RESERVATION) return true;
		return super.isIsolationTarget(context);
	}

	/**
	 * Computes the position held by the output element at the given index, by inserting each
	 * element of that element's group into the group's slots in turn.
	 *
	 * @param index the position of the output element
	 * @return the expression for the position held by that output element
	 */
	@Override
	public Expression<Double> getValueAt(Expression index) {
		TraversableExpression[] args = getTraversableArguments(index);
		Expression<?> group = (positions == 1 ? index : index.divide(positions)).multiply(size);

		Expression<?>[] slots = new Expression[positions];
		for (int s = 0; s < positions; s++) {
			slots[s] = getInitialValue(args, e(s));
		}

		for (int i = 0; i < count; i++) {
			slots = insert(args[1], group, slots, e(i));
			for (int s = 0; s < positions; s++) {
				slots[s] = slots[s].generate(slots[s].flatten());
			}
		}

		Expression<?> slot = positions == 1 ? null : index.imod(positions);
		Expression<?> value = slots[positions - 1];
		for (int s = positions - 2; s >= 0; s--) {
			value = slot.eq(s).conditional(slots[s], value);
		}

		return (Expression<Double>) value;
	}

	/**
	 * Computes one iteration of the search for one position in a kernel of its own, where the
	 * current index of each output element is held in the output itself. A search for more than
	 * one position updates all the slots of a group together in
	 * {@link #appendIterationStatements}, so it has no iteration of a single output element.
	 *
	 * @throws UnsupportedOperationException if more than one position is searched for
	 */
	@Override
	protected Expression<?> getExpression(TraversableExpression[] args, Expression globalIndex, Expression localIndex) {
		if (positions > 1) {
			throw new UnsupportedOperationException("The " + positions +
					" slots of a group are updated together, not one output element at a time");
		}

		CollectionVariable variable = (CollectionVariable) args[0];
		Expression<?> position = new KernelIndex().multiply(variable.length());
		Expression<?>[] current = { variable.reference(position) };
		return insert(args[1], position.multiply(size), current, localIndex)[0];
	}

	/**
	 * Returns zero for every element: each position is one of the constant positions of a group,
	 * selected by comparisons, so it does not vary with the values searched except where it jumps
	 * from one position to another, and its derivative is that of the selected constant. This holds
	 * for the full Jacobian and for either reduced delta, so neither forms the Jacobian.
	 *
	 * @param target the producer with respect to which to differentiate
	 * @param axis   the axis of the Jacobian to sum away
	 * @param weight the weight of each entry along that axis, which does not affect the zeros
	 * @return zeros in the shape of the axes that remain
	 */
	@Override
	protected CollectionProducer deltaDependent(Producer<?> target, ReduceAxis axis,
												Producer<PackedCollection> weight) {
		return zeros(axis.resultShape(getShape(), shape(target)));
	}

	/**
	 * Returns one: each pass through the loop body inserts one element into all the slots of
	 * the work item's group, so the loop visits every element of the group in turn.
	 *
	 * @return {@code 1}
	 */
	@Override
	protected int getIterationStep() {
		return 1;
	}

	/**
	 * Adds the statements of one iteration: the insertion of the iteration's element into the
	 * slots of the work item's group. The slots are written from the last to the first, so that
	 * each reads the values its own slot and the slot before it held before the iteration.
	 */
	@Override
	protected void appendIterationStatements(Scope<PackedCollection> body, KernelStructureContext context,
											 Expression index, DefaultIndex ref) {
		if (positions == 1) {
			super.appendIterationStatements(body, context, index, ref);
			return;
		}

		TraversableExpression[] args = getTraversableArguments(index);
		Expression<?>[] slots = new Expression[positions];
		for (int s = 0; s < positions; s++) {
			slots[s] = getDestination(new KernelIndex(context), ref, e(s));
		}

		Expression<?>[] next = insert(args[1], new KernelIndex(context).multiply(size), slots, ref);
		for (int s = positions - 1; s >= 0; s--) {
			body.getStatements().add(slots[s].assign(next[s]));
		}
	}

	/**
	 * Returns the slots of a group after the element at the candidate position is inserted.
	 * Slot {@code s} keeps its position unless the candidate displaces it; a displaced slot
	 * receives the candidate if the slot before it was not displaced, and otherwise the
	 * position the slot before it held.
	 *
	 * @param input     the collection searched
	 * @param group     the position in the input of the group's first element
	 * @param slots     the positions held by the group's slots before the insertion
	 * @param candidate the position within the group of the element inserted, which is also
	 *                  the number of elements inserted before it
	 * @return the positions held by the slots after the insertion
	 */
	private Expression<?>[] insert(TraversableExpression input, Expression<?> group,
								   Expression<?>[] slots, Expression<?> candidate) {
		Expression<?>[] next = new Expression[slots.length];
		Expression<Boolean> previous = null;

		for (int s = 0; s < slots.length; s++) {
			Expression<Boolean> displaced = isDisplaced(input, group, slots, s, candidate);
			Expression<?> incoming = s == 0 ? candidate : previous.conditional(slots[s - 1], candidate);
			next[s] = displaced.conditional(incoming, slots[s]);
			previous = displaced;
		}

		return next;
	}

	/**
	 * Returns whether the element at the candidate position displaces slot {@code s}: when the
	 * element is {@link #isReplacement more extreme} than the one at the slot's position, or when
	 * the slot is still vacant. Slot zero is never vacant, since it starts at the first position;
	 * slot {@code s > 0} is vacant until {@code s} elements after the first have been inserted.
	 *
	 * @param input     the collection searched
	 * @param group     the position in the input of the group's first element
	 * @param slots     the positions held by the group's slots
	 * @param s         the slot
	 * @param candidate the position within the group of the element inserted
	 * @return the condition under which the candidate displaces the slot
	 */
	private Expression<Boolean> isDisplaced(TraversableExpression input, Expression<?> group,
											Expression<?>[] slots, int s, Expression<?> candidate) {
		Expression<Boolean> replaced = isReplacement(input.getValueAt(group.add(candidate)),
				input.getValueAt(group.add(slots[s])));
		if (s == 0) return replaced;

		Expression<Boolean> vacant = candidate.greaterThan(e(0)).and(candidate.lessThanOrEqual(e(s)));
		return vacant.not().and(replaced.not()).not();
	}
}
