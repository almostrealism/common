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

import java.util.OptionalInt;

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
 * {@code size} elements and {@code k} positions and needs no storage beyond the output. The kernel
 * updates one slot in each iteration, from the last slot to the first, so its size does not depend
 * on {@code k}. With one position the insertion is the familiar search for the extremum: the held index is replaced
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
 * for the eight largest positions of a random vector and records the generated source and timing.
 * On a 64-bit ARM Linux machine with the JNI backend it compiles one kernel for either 256 or
 * 32768 candidates (1936 and 1950 characters), whose first evaluation, compilation included, takes
 * 48 ms and 42 ms and whose later ones take 0.24 ms and 0.68 ms; its work grows with
 * {@code size * k}. The figures are for one machine; Metal, OpenCL and CUDA were not measured.</p>
 *
 * @see IndexOfMaxComputation
 * @see IndexOfMinComputation
 *
 * @author Michael Murray
 */
public abstract class IndexOfExtremumComputation extends TraversableRepeatedProducerComputation {
	/**
	 * The largest group for which a search for one position may be embedded in its consumer. The
	 * embedded expression doubles with every element, while an isolated kernel has the same size
	 * for any group, so beyond a few elements the cost of compiling the expression exceeds that of
	 * compiling one more kernel.
	 *
	 * <p>Measured on a 64-bit ARM Linux machine with the JNI backend, for a consumer of the
	 * positions in 1024 rows: embedded, the source is 2,700 characters for rows of 4 elements,
	 * 41,000 for 8, 166,000 for 10 and 5.3 million for 15, which takes 6 seconds to compile;
	 * isolated, it is about 2,500 characters in two kernels for every size. The two compile in
	 * about the same time at 8 elements. A later run is 30 to 50 microseconds faster embedded.
	 * Metal, OpenCL and CUDA were not measured.</p>
	 */
	private static final int EMBEDDED_SIZE_LIMIT = 8;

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
	 * every iteration. The search is therefore embedded only when its group is within
	 * {@link #EMBEDDED_SIZE_LIMIT}, whatever its consumer (see
	 * {@link #isIsolationTarget(ProcessContext)}).
	 *
	 * @param context the {@link ProcessContext} of the consumer
	 * @return {@code false}
	 */
	@Override
	protected boolean isEmbeddingFavored(ProcessContext context) {
		return false;
	}

	/**
	 * Recommends isolating a search for more than one position, or for one position in a group
	 * larger than {@link #EMBEDDED_SIZE_LIMIT}, whenever its output can be reserved; a search for
	 * one position in a smaller group is recommended for isolation as the parent class decides.
	 * The recommendation is about cost, not correctness: the slots of an iteration read one
	 * another, so the embedded form, {@link #getValueAt(Expression)}, repeats the whole search of
	 * a group for every element of the output, while an isolated kernel searches each group once;
	 * and even for one position the embedded expression grows exponentially with the group.
	 * Either form produces the same positions, and the optimizer may decline the recommendation.
	 *
	 * @param context the {@link ProcessContext} in which the computation will execute
	 * @return {@code true} if isolating this computation is recommended
	 */
	@Override
	public boolean isIsolationTarget(ProcessContext context) {
		boolean costly = positions > 1 || size > EMBEDDED_SIZE_LIMIT;
		if (costly && getOutputSize() <= MemoryProvider.MAX_RESERVATION) return true;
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
	 * Returns one: each pass through the loop body updates one slot of the work item's group for
	 * one element (see {@link #appendIterationStatements}), rather than one iteration per slot.
	 *
	 * @return {@code 1}
	 */
	@Override
	protected int getIterationStep() {
		return 1;
	}

	/**
	 * Returns the number of iterations of the loop: one for every slot of every element, since
	 * {@link #appendIterationStatements} updates one slot at a time.
	 *
	 * @return the size of a group times the number of positions
	 */
	@Override
	protected OptionalInt getIndexLimit() {
		return OptionalInt.of(Math.multiplyExact(count, positions));
	}

	/** Continues until every slot has been updated for every element (see {@link #getIndexLimit()}). */
	@Override
	protected Expression<Boolean> getCondition(TraversableExpression[] args, Expression index) {
		return index.lessThan(e(getIndexLimit().getAsInt()));
	}

	/**
	 * Adds the update of one slot of the work item's group for the insertion of one element.
	 * Successive iterations take the slots of an element from the last to the first, so that each
	 * reads the values its own slot and the slot before it held before the element arrived, and
	 * then move to the next element. The kernel is therefore the same size however many positions
	 * are found: a statement for each slot instead made its compilation time grow much faster than
	 * the number of positions.
	 */
	@Override
	protected void appendIterationStatements(Scope<PackedCollection> body, KernelStructureContext context,
											 Expression index, DefaultIndex ref) {
		if (positions == 1) {
			super.appendIterationStatements(body, context, index, ref);
			return;
		}

		TraversableExpression input = getTraversableArguments(index)[1];
		Expression<?> group = new KernelIndex(context).multiply(size);

		Expression<?> candidate = ref.divide(e(positions));
		Expression<?> s = e(positions - 1).subtract(ref.imod(positions));
		Expression<?> previous = s.eq(e(0)).conditional(e(0), s.subtract(e(1)));

		Expression<?> slot = getDestination(new KernelIndex(context), ref, s);
		Expression<?> before = getDestination(new KernelIndex(context), ref, previous);
		Expression<Boolean> shifted = s.greaterThan(e(0))
				.and(isDisplaced(input, group, before, previous, candidate));
		Expression<Boolean> displaced = isDisplaced(input, group, slot, s, candidate);
		body.getStatements().add(slot.assign(afterInsertion(displaced, shifted, slot, before, candidate)));
	}

	/**
	 * Returns the slots of a group after the element at the candidate position is inserted, each
	 * as {@link #afterInsertion} describes. Slot zero has no slot before it, so once displaced
	 * it always receives the candidate.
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
			Expression<Boolean> displaced = isDisplaced(input, group, slots[s], e(s), candidate);
			next[s] = s == 0 ? displaced.conditional(candidate, slots[s]) :
					afterInsertion(displaced, previous, slots[s], slots[s - 1], candidate);
			previous = displaced;
		}

		return next;
	}

	/**
	 * Returns the position a slot holds after an element is inserted, the one rule that both the
	 * embedded search and the loop of its own kernel apply. The slot keeps its position unless the
	 * candidate displaces it; a displaced slot receives the candidate if the slot before it was not
	 * displaced, and otherwise the position the slot before it held.
	 *
	 * @param displaced whether the candidate displaces the slot
	 * @param shifted   whether the candidate displaces the slot before it
	 * @param held      the position the slot holds before the insertion
	 * @param before    the position the slot before it holds before the insertion
	 * @param candidate the position within the group of the element inserted
	 * @return the position the slot holds after the insertion
	 */
	private static Expression<?> afterInsertion(Expression<Boolean> displaced, Expression<Boolean> shifted,
												Expression<?> held, Expression<?> before,
												Expression<?> candidate) {
		return displaced.conditional(shifted.conditional(before, candidate), held);
	}

	/**
	 * Returns whether the element at the candidate position displaces slot {@code s}: when the
	 * element is {@link #isReplacement more extreme} than the one at the slot's position, or when
	 * the slot is still vacant. Slot zero is never vacant, since it starts at the first position;
	 * slot {@code s > 0} is vacant until {@code s} elements after the first have been inserted.
	 *
	 * @param input     the collection searched
	 * @param group     the position in the input of the group's first element
	 * @param held      the position the slot holds
	 * @param s         the slot
	 * @param candidate the position within the group of the element inserted
	 * @return the condition under which the candidate displaces the slot
	 */
	private Expression<Boolean> isDisplaced(TraversableExpression input, Expression<?> group,
											Expression<?> held, Expression<?> s, Expression<?> candidate) {
		Expression<Boolean> replaced = isReplacement(input.getValueAt(group.add(candidate)),
				input.getValueAt(group.add(held)));
		if (s.intValue().orElse(-1) == 0) return replaced;

		Expression<Boolean> vacant = candidate.greaterThan(e(0)).and(candidate.lessThanOrEqual(s));
		return vacant.not().and(replaced.not()).not();
	}
}
