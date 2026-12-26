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

package io.almostrealism.collect;

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.kernel.ExpressionMatrix;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexChild;
import io.almostrealism.sequence.IndexSequence;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.io.ConsoleFeatures;

import java.util.function.IntFunction;
import java.util.stream.IntStream;

/**
 * A functional interface representing an expression that can be traversed by index
 * to produce values. {@link TraversableExpression} provides the core abstraction for
 * accessing elements in a collection or computed sequence through index-based lookup.
 *
 * <p>This interface combines several capabilities:
 * <ul>
 *   <li>{@link IndexSet} - Defines which indices are valid for this expression</li>
 *   <li>{@link Algebraic} - Enables algebraic optimizations (zero detection, identity checks)</li>
 *   <li>{@link ExpressionFeatures} - Provides expression construction utilities</li>
 *   <li>{@link ConsoleFeatures} - Enables logging and debugging output</li>
 * </ul>
 *
 * <h2>Core Method</h2>
 *
 * <p>The primary method {@link #getValueAt(Expression)} is the only abstract method,
 * making this a functional interface. It returns an {@link Expression} representing
 * the value at a given index, enabling lazy evaluation and expression tree construction.
 *
 * <h2>Index Modes</h2>
 *
 * <p>Values can be accessed in multiple ways:
 * <ul>
 *   <li>{@link #getValueAt(Expression)} - Access by flat (linear) index</li>
 *   <li>{@link #getValue(Expression...)} - Access by multi-dimensional position</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 *
 * <pre>{@code
 * // Create a simple traversable expression
 * TraversableExpression<Double> squared = index -> index.multiply(index);
 *
 * // Get value at index 5
 * Expression<Double> value = squared.getValueAt(e(5)); // Returns 25
 *
 * // Use with a kernel argument
 * ArrayVariable<?> argument = ...;
 * TraversableExpression<?> traversable = argument.getTraversableExpression();
 * if (traversable != null) {
 *     Expression<Double> first = traversable.getValueAt(e(0));
 * }
 * }</pre>
 *
 * <h2>Unique Non-Zero Offset</h2>
 *
 * <p>The {@link #uniqueNonZeroOffset(Index, Index, Expression)} method supports
 * optimization analysis by determining if, for a given local index range, there
 * exists exactly one index that produces a non-zero value. This is useful for
 * sparse operations and reduction optimizations.
 *
 * @param <T> the type of values produced by this expression (typically {@link Double})
 * @see CollectionExpression
 * @see IndexSet
 * @see Algebraic
 * @author Michael Murray
 */
@FunctionalInterface
public interface TraversableExpression<T> extends IndexSet, Algebraic, ExpressionFeatures, ConsoleFeatures {

	/**
	 * Retrieves the value at the specified multi-dimensional position.
	 *
	 * <p>The default implementation throws {@link UnsupportedOperationException}
	 * since flat indexing via {@link #getValueAt(Expression)} is the primary
	 * access method. Subinterfaces like {@link CollectionExpression} override
	 * this to provide multi-dimensional access.
	 *
	 * @param pos the position expressions, one for each dimension
	 * @return an {@link Expression} representing the value at the position
	 * @throws UnsupportedOperationException by default; subclasses may override
	 */
	default Expression<T> getValue(Expression... pos) {
		throw new UnsupportedOperationException();
	}

	/**
	 * Retrieves the value at the specified flat (linear) index.
	 *
	 * <p>This is the primary abstract method of the interface. Implementations
	 * must define how values are computed or retrieved for each index position.
	 *
	 * @param index an {@link Expression} representing the index position
	 * @return an {@link Expression} representing the value at the specified index
	 */
	Expression<T> getValueAt(Expression<?> index);

	/**
	 * Determines if the specified index is contained in this expression's valid index set.
	 *
	 * <p>Membership means that the index addresses an element this expression defines: for
	 * an ordered collection, an element with a physical position. It does not depend on the
	 * value of the element, so a member may hold zero; an index that is not a member reads
	 * as zero.</p>
	 *
	 * <p>A traversable expression defines a value at every non-negative index, so the default
	 * returns {@code index >= 0}. Types that know their extent, or that carry a
	 * {@link TraversalOrdering}, override this to say more (see {@link Shape}).</p>
	 *
	 * @param index an {@link Expression} representing the index to test
	 * @return an {@link Expression} evaluating to true if the index is valid
	 */
	@Override
	default Expression<Boolean> containsIndex(Expression<Integer> index) {
		return index.greaterThanOrEqual(0);
	}

	/**
	 * Computes the unique non-zero offset for this expression within a local index range.
	 *
	 * <p>This method analyzes the expression to determine if, for each global index,
	 * there is exactly one local index that produces a non-zero value. This information
	 * is crucial for optimizing sparse operations and reduction computations.
	 *
	 * <p>The analysis proceeds as follows:
	 * <ol>
	 *   <li>If the local index has a limit of 1, returns 0 (trivially unique)</li>
	 *   <li>Returns null if reading a few rows already finds one with several non-zero values
	 *       ({@link #hasOverlappingValues}), as a sum of overlapping
	 *       contributions has</li>
	 *   <li>Creates an {@link ExpressionMatrix} mapping global/local indices to target indices</li>
	 *   <li>Checks if columns follow a recognizable sequence pattern</li>
	 *   <li>Returns null if the value has no symbolic form ({@link #getValueAt(Expression)}
	 *       returns null) or is only a reference to a variable</li>
	 *   <li>Evaluates actual values to find unique non-zero positions</li>
	 * </ol>
	 *
	 * @param globalIndex the global index representing the outer iteration
	 * @param localIndex the local index representing the inner iteration
	 * @param targetIndex the target index expression to analyze
	 * @return an {@link Expression} representing the unique non-zero offset for each
	 *         global index, or null if no unique offset can be determined
	 */
	default Expression uniqueNonZeroOffset(Index globalIndex, Index localIndex, Expression<?> targetIndex) {
		if (localIndex.getLimit().orElse(-1) == 1)
			return new IntegerConstant(0);

		// The gather-collapse analysis below materialises one expression per matrix entry (via
		// ExpressionMatrix.populate -> Expression.withIndex, whose simplification also calls
		// upperBound etc.). Each is a traversal of the target, so for deep shared-DAG gradient
		// targets the cost (counted over paths) is exponential in depth and explodes
		// at compile time. Bound it by tree depth (with a node-count backstop) and fall back to the
		// normal compilation path for pathological targets; legitimate gather targets are shallow.
		if (targetIndex.treeDepth() > ScopeSettings.maxGatherAnalysisDepth ||
				targetIndex.countNodes() > ScopeSettings.maxGatherAnalysisNodes) {
			return null;
		}

		if (hasOverlappingValues(globalIndex, localIndex, targetIndex)) {
			return null;
		}

		ExpressionMatrix<?> indices = ExpressionMatrix.create(globalIndex, localIndex, targetIndex);
		if (indices == null) {
			if (ScopeSettings.enableExpressionWarnings)
				warn("Unable to create ExpressionMatrix for " + targetIndex.getExpressionSummary());
			return null;
		}

		IndexSequence columnSeq = indices.columnSequence();
		if (columnSeq != null) {
			return columnSeq.getExpression(globalIndex);
		}

		Expression<?> column[] = indices.allColumnsMatch();
		if (column != null) {
			// TODO
			// throw new RuntimeException("localIndex is irrelevant");
			warn("localIndex is irrelevant");
		}

		// A value with no symbolic form (a deferred producer) or one that is only a
		// reference to a variable has no per-entry structure to analyse
		Expression<T> sample = getValueAt(DefaultIndex.temporary());
		if (sample == null || sample.isVariableReference()) {
			return null;
		}

		ExpressionMatrix<T> values = indices.apply(this::getValueAt);
		if (values == null) {
			if (ScopeSettings.enableExpressionWarnings)
				warn("Unable to create ExpressionMatrix for " + getClass().getSimpleName());
			return null;
		}

		return values.uniqueNonZeroOffset(globalIndex);
	}

	/**
	 * Returns whether this expression is found to be non-zero for more than one local index at the
	 * first, middle or last global index, which is enough to know that
	 * {@link #uniqueNonZeroOffset(Index, Index, Expression)} has no answer. Each of those global
	 * indices is read only up to its second non-zero value, so a sum of overlapping contributions
	 * is recognised without building an {@link ExpressionMatrix}.
	 *
	 * <p>A value that is not {@link Expression#isKnownZero(IndexValues) known to be zero} counts
	 * as non-zero, as it does for the matrix, which cannot be built from values the two indices do
	 * not determine. {@code false} proves nothing: the global indices that were not read may still
	 * overlap, and a target that does not differ between the first two local indices is not
	 * examined, because the local index is then possibly irrelevant to it.</p>
	 *
	 * <p>Each entry read evaluates the value once along every path through its tree, without
	 * memoizing a shared subexpression, so an entry costs {@link Expression#countNodes()} (which
	 * counts those paths) and a deep value sharing its subexpressions would cost exponentially in
	 * its depth. A value with more nodes than {@link ScopeSettings#maxGatherAnalysisNodes}, the
	 * bound the target index is held to, is therefore not read, and the answer is {@code false}.</p>
	 *
	 * @param globalIndex the global index representing the outer iteration
	 * @param localIndex the local index representing the inner iteration
	 * @param targetIndex the target index expression to analyze
	 * @return whether some global index is known to have more than one non-zero value
	 */
	default boolean hasOverlappingValues(Index globalIndex, Index localIndex, Expression<?> targetIndex) {
		IndexChild child = Index.child(globalIndex, localIndex, (long) Integer.MAX_VALUE);
		if (child == null || child.getLimit().isEmpty()) return false;

		int cols = Math.toIntExact(localIndex.getLimit().getAsLong());
		int rows = Math.toIntExact(globalIndex.getLimit().getAsLong());
		IntFunction<IndexValues> entry = position -> new IndexValues()
				.put(globalIndex, position / cols).put(localIndex, position % cols).put(child, position);
		if (cols < 2 || !targetIndex.isValue(entry.apply(0)) ||
				targetIndex.value(entry.apply(0)).equals(targetIndex.value(entry.apply(1)))) {
			return false;
		}

		Expression<T> value = getValueAt(targetIndex);
		if (value == null || value.isVariableReference() ||
				value.countNodes() > ScopeSettings.maxGatherAnalysisNodes) {
			return false;
		}

		return IntStream.of(0, rows / 2, rows - 1).distinct().anyMatch(i ->
				IntStream.range(i * cols, (i + 1) * cols)
						.filter(position -> !value.isKnownZero(entry.apply(position)))
						.limit(2).count() > 1);
	}

	/**
	 * Checks if this expression produces values that are independent of the index.
	 *
	 * <p>An index-independent expression produces the same value for all indices,
	 * effectively representing a constant or broadcast value. This property can
	 * be used for optimization during code generation.
	 *
	 * @return {@code true} if values are independent of the index; {@code false} otherwise
	 */
	default boolean isIndexIndependent() { return false; }

	/**
	 * Checks if this expression can be traversed.
	 *
	 * <p>Returns {@code true} by default, indicating that {@link #getValueAt(Expression)}
	 * can be called to access values. Implementations may return {@code false} to
	 * indicate that traversal is not supported or not meaningful.
	 *
	 * @return {@code true} if this expression supports traversal; {@code false} otherwise
	 */
	default boolean isTraversable() {
		return true;
	}
}
