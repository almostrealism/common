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

package io.almostrealism.expression;

import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.ReadPositions;
import io.almostrealism.scope.VariableReferenceSupport;
import io.almostrealism.scope.Variable;
import io.almostrealism.sequence.Index;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Queries over what an {@link Expression} tree refers to: the subexpressions, indices,
 * variables, and names that occur anywhere beneath a node.
 *
 * <p>The queries are built on three primitives every implementation supplies — its
 * {@link #getChildren() children}, its {@link #getDependencies() variable dependencies}, and
 * its {@link #getIndices() indices} — and answer by walking the subtree through them. The
 * query for a subexpression also consults the {@link #treeDepth() depth} and
 * {@link #countNodes() size} of each subtree, to pass over the subtrees too small to hold the
 * expression it looks for. A node
 * that is itself something a query looks for answers that part for itself by overriding the
 * query, and consults its children through {@code super}: a {@link Constant} references no
 * index; the indices ({@link io.almostrealism.sequence.DefaultIndex},
 * {@link io.almostrealism.sequence.IndexChild}) match their own name; {@link StaticReference}
 * and {@link InstanceReference} match their own referent; and {@link StaticReference} and
 * {@link io.almostrealism.sequence.IndexChild} contribute their own name to the referenced
 * names; and {@link Sum} reports whether it is {@link #isWideSum(int) wide}. {@link Expression} implements this interface, so every expression exposes these
 * queries.</p>
 *
 * <p>Each query visits the children of every node it reaches, and compilation evaluates them
 * over trees of millions of nodes with only a few children each, so the children are walked
 * with plain loops that stop at the first decisive child.</p>
 */
public interface ExpressionReferences extends VariableReferenceSupport {

	/**
	 * Returns the operands of this expression, the subtrees each query descends into.
	 *
	 * @return the child expressions; empty for a leaf
	 */
	List<Expression<?>> getChildren();

	/**
	 * Returns the {@link #getChildren() children} that generated code evaluates whenever it evaluates
	 * this expression. A child left out is evaluated only when a condition holds, so code that
	 * computes it ahead of this expression could read an element that does not exist.
	 *
	 * @return the children whose evaluation does not depend on a condition, all of them by default
	 */
	default List<Expression<?>> getUnconditionalChildren() { return getChildren(); }

	/**
	 * Finds a {@link #isWideSum(int) wide sum} in this expression tree, looking at each node before
	 * what it is made of.
	 *
	 * <p>Only what the tree {@link #getUnconditionalChildren() always evaluates} is searched, so
	 * that the sum may be computed ahead of it. A sum in a branch of a {@link Conditional} is not
	 * found: its condition may be all that keeps the terms from reading outside an array, as it is
	 * for the padding around a collection. A subtree that is shared by several parents is searched
	 * once, and one of no more than {@code maxTerms} nodes not at all, since it cannot hold a wide
	 * sum.</p>
	 *
	 * @param maxTerms the most terms of a sum that is not wide
	 * @return a wide sum, or empty if the tree always evaluates none
	 */
	default Optional<Expression<?>> findWideSum(int maxTerms) {
		Set<Expression<?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		Deque<Expression<?>> remaining = new ArrayDeque<>();
		remaining.push(self());

		while (!remaining.isEmpty()) {
			Expression<?> e = remaining.pop();
			if (e.countNodes() <= maxTerms || !visited.add(e)) continue;
			if (e.isWideSum(maxTerms)) return Optional.of(e);
			e.getUnconditionalChildren().forEach(remaining::push);
		}

		return Optional.empty();
	}

	/**
	 * Returns whether this node is a sum too wide for a kernel to add in one statement: one that
	 * adds floating-point values and has more than {@code maxTerms} terms. This base implementation
	 * answers {@code false}, since a node of its kind is not a sum; {@link Sum} overrides it.
	 *
	 * @param maxTerms the most terms of a sum that is not wide
	 * @return true if this node is a wide sum
	 * @see #findWideSum(int)
	 */
	default boolean isWideSum(int maxTerms) {
		return false;
	}

	/**
	 * Returns the variables this expression tree depends on.
	 *
	 * @return the variables referenced by this expression tree
	 */
	List<Variable<?, ?>> getDependencies();

	/**
	 * Returns the indices referenced anywhere in this expression tree.
	 *
	 * @return the indices referenced by this expression tree
	 */
	Set<Index> getIndices();

	/**
	 * Returns the depth of this expression tree: 0 for a leaf, and otherwise one more than
	 * the depth of its deepest child.
	 *
	 * @return the depth of this tree
	 */
	int treeDepth();

	/**
	 * Returns the number of nodes in this expression tree, including this node.
	 *
	 * @return the number of nodes in this tree
	 */
	int countNodes();

	/**
	 * Checks if this expression contains the specified expression anywhere in its subtree.
	 *
	 * <p>Uses structural equality ({@link Expression#equals(Object)}) for comparison. Equal
	 * expressions have the same {@link #treeDepth() depth} and {@link #countNodes() size}:
	 * two nodes are equal only when both are leaves or their children are equal, and the
	 * depth and size of a node follow from those of its children. A subtree that is shallower
	 * or smaller than {@code e} therefore cannot contain it, and is rejected without visiting
	 * its descendants, so a query walks only the part of the tree that is at least as deep and
	 * as large as the expression it looks for. Common sub-expression extraction asks this of
	 * every statement of a kernel for every frequent expression of the kernel, most of which a
	 * given statement does not contain, and without the bound each of those queries would walk
	 * the whole statement.</p>
	 *
	 * @param e the expression to search for
	 * @return {@code true} if the expression is found in this subtree
	 */
	default boolean contains(Expression e) {
		if (e == null || treeDepth() < e.treeDepth() || countNodes() < e.countNodes()) return false;
		if (this.equals(e)) return true;

		for (Expression<?> child : getChildren()) {
			if (child.contains(e)) return true;
		}

		return false;
	}

	/**
	 * Checks if this expression references the specified index anywhere in its subtree.
	 *
	 * <p>Indices are compared by name using {@link Index#getName()}. This base
	 * implementation delegates to the children; the index expressions
	 * ({@link io.almostrealism.sequence.DefaultIndex}, {@link io.almostrealism.sequence.IndexChild})
	 * override it to match their own name.</p>
	 *
	 * @param idx the index to search for
	 * @return {@code true} if the index is referenced in this subtree
	 */
	default boolean containsIndex(Index idx) {
		for (Expression<?> child : getChildren()) {
			if (child.containsIndex(idx)) return true;
		}

		return false;
	}

	/**
	 * Checks if this expression references the specified variable anywhere in its subtree.
	 *
	 * @param var the variable to search for
	 * @return {@code true} if the variable is referenced in this subtree
	 */
	default boolean containsReference(Variable var) {
		for (Expression<?> child : getChildren()) {
			if (child.containsReference(var)) return true;
		}

		return false;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>For an expression, the assignment in question is one with this expression as its
	 * destination: the answer is whether assigning a value to this expression may write an
	 * element of {@code array} in the range. This base implementation cannot tell which
	 * element, if any, an assignment to an expression of its kind writes, so it answers
	 * {@code true} whenever {@code array} is {@link #containsReference(Variable) referenced}
	 * anywhere in the tree. A destination that names the element it writes
	 * ({@link InstanceReference}) overrides it to bound the position.</p>
	 */
	@Override
	default boolean containsAssignment(ArrayVariable<?> array, long start, long end) {
		return containsReference(array);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>For an expression, the assignment in question is one with this expression as its
	 * destination. This base implementation cannot tell which of the variables the expression
	 * depends on such an assignment writes, so it adds the name of every one of them. A
	 * {@link StaticReference}, which names the value it refers to, overrides it to add its own
	 * name as well.</p>
	 */
	@Override
	default void appendAssignedNames(Set<String> names) {
		for (Variable<?, ?> var : getDependencies()) {
			if (var.getName() != null) names.add(var.getName());
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>For an expression, the read in question is evaluating the expression: the answer is
	 * whether its value depends on an element of {@code array} in the range. This base
	 * implementation reads only what its children read, which matches
	 * {@link #containsReference(Variable)}, which also finds a variable only through the
	 * children; a reference that names the element it reads ({@link InstanceReference})
	 * overrides it to bound the position, and a reference whose code is opaque
	 * ({@link StaticReference}) overrides it to count any mention of {@code array}.</p>
	 */
	@Override
	default void appendReadPositions(ReadPositions reads) {
		for (Expression<?> child : getChildren()) {
			if (reads.visit(child)) child.appendReadPositions(reads);
		}
	}

	/**
	 * Returns the name that a declaration with this expression as its destination introduces,
	 * by which the expressions that follow the declaration refer to the declared value.
	 *
	 * <p>This base implementation answers {@code null}, since an expression of its kind does not
	 * name a value. A {@link StaticReference}, which does, overrides it to answer its own
	 * name.</p>
	 *
	 * @return the declared name, or {@code null} if a declaration of this expression has none
	 */
	default String getDeclaredName() {
		return null;
	}

	/**
	 * Checks whether this expression tree references any variable named in {@code names}.
	 *
	 * <p>This is the name-based counterpart to {@link #containsReference(Variable)}, for
	 * callers that hold variable names rather than {@link Variable} instances. Like that
	 * method, this base implementation delegates to the children; the reference subclasses
	 * ({@link StaticReference}, {@link InstanceReference}) override it to match their own
	 * referent name.</p>
	 *
	 * @param names the variable names to look for
	 * @return true if any matching reference is found anywhere in this subtree
	 */
	default boolean containsReference(Set<String> names) {
		for (Expression<?> child : getChildren()) {
			if (child.containsReference(names)) return true;
		}

		return false;
	}

	/**
	 * Returns the kernel structure context associated with this expression.
	 *
	 * <p>The context provides information about the kernel structure, including
	 * maximum kernel size and series providers for optimization. This base implementation
	 * searches the children, returning the first context found; the
	 * {@link io.almostrealism.kernel.KernelIndex} overrides it to report its own.</p>
	 *
	 * @return the kernel structure context, or {@code null} if none is associated
	 */
	default KernelStructureContext getStructureContext() {
		for (Expression<?> child : getChildren()) {
			KernelStructureContext context = child.getStructureContext();
			if (context != null) return context;
		}

		return null;
	}

	/**
	 * Determines whether this expression yields the same value on every iteration of a
	 * loop. The expression is loop-variant if it references one of the loop indices, a
	 * loop-assigned scalar (by name), or an element of an array the loop writes (whose
	 * value changes as the loop runs).
	 *
	 * @param loopVariantNames names of the loop index and scalars assigned in the loop
	 * @param writtenArrays    the arrays written inside the loop
	 * @param loopIndices      indices from the loop and any nested loops
	 * @return true if this expression's value cannot change across iterations
	 */
	default boolean isLoopInvariant(Set<String> loopVariantNames,
									Collection<Variable<?, ?>> writtenArrays, List<Index> loopIndices) {
		for (Index idx : loopIndices) {
			if (containsIndex(idx)) return false;
		}

		for (Variable<?, ?> var : getDependencies()) {
			if (var.getName() != null && loopVariantNames.contains(var.getName())) return false;
		}

		for (Index idx : getIndices()) {
			if (idx.getName() != null && loopVariantNames.contains(idx.getName())) return false;
		}

		if (containsReference(loopVariantNames)) return false;

		for (Variable<?, ?> array : writtenArrays) {
			if (containsReference(array)) return false;
		}

		return true;
	}

	/**
	 * Collects all variable, index, and {@link StaticReference} names referenced
	 * by this expression tree in a single traversal.
	 *
	 * <p>This base implementation adds, at each leaf, the names from
	 * {@link #getDependencies()} and {@link #getIndices()}, and recurses into the
	 * children. The named nodes ({@link StaticReference}, including the
	 * {@link io.almostrealism.sequence.DefaultIndex} indices, and
	 * {@link io.almostrealism.sequence.IndexChild}) override it to add their own name as
	 * well.</p>
	 *
	 * <p>The combined set represents every named entity this expression depends on,
	 * which is useful for variance analysis, dependency tracking, and scope optimization.</p>
	 *
	 * @param names the output set to which all referenced names are added
	 */
	default void appendReferencedNames(Set<String> names) {
		List<Expression<?>> children = getChildren();
		if (children.isEmpty()) {
			for (Variable<?, ?> var : getDependencies()) {
				if (var.getName() != null) names.add(var.getName());
			}
			for (Index idx : getIndices()) {
				if (idx.getName() != null) names.add(idx.getName());
			}
		}

		for (Expression<?> child : children) {
			child.appendReferencedNames(names);
		}
	}

	/**
	 * Returns this expression as an {@link Expression}, which every implementation is.
	 *
	 * @return this expression
	 */
	private Expression<?> self() {
		return (Expression<?>) this;
	}
}
