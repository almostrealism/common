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

package io.almostrealism.scope;

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.Statement;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.StaticReference;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The common sub-expressions of the statements of a {@link Scope}, each declared once as a
 * variable of the scope ahead of the statements, which then obtain the value from that variable
 * rather than computing it again. {@link Scope#simplify(io.almostrealism.kernel.KernelStructureContext, int)}
 * replaces them in its simplified statements through {@link Scope#processReplacements}.
 *
 * <p>The candidates are offered by a supplier; while a kernel is compiled it offers the
 * {@link ExpressionCache#getCurrentFrequentExpressions() frequent expressions} of the active
 * expression cache. The replacement proceeds in rounds:</p>
 * <ol>
 *   <li>Each candidate that has not been reviewed before is declared if a statement
 *       {@link Statement#computes(Expression) computes} it, no statement
 *       {@link Statement#isDeclarationOf(Expression) declares} it already, and it reads no local
 *       variable that a statement assigns before another computes it, until
 *       {@link ScopeSettings#getMaximumReplacements()} have been declared.</li>
 *   <li>If any was declared, every statement
 *       {@link Statement#replaceComputed(Expression, Expression) obtains} every value declared
 *       so far from its variable.</li>
 *   <li>The candidates are asked for again, and those not yet reviewed are reviewed by the next
 *       round, until no candidate is left or the maximum has been reached.</li>
 * </ol>
 *
 * <p>Targets are considered in the order the supplier ranks them, which for the expression
 * cache is by estimated savings, so the most valuable sub-expressions are declared first.
 * Replacements are then applied in the order they were declared. Both orders change the
 * generated code, since a replacement can absorb part of another target, so both must stay
 * deterministic: the supplier's order is a list, and the declarations are kept in a list; neither
 * depends on hash iteration order, which for the {@link StaticReference} variables (all sharing
 * one hash) would order by identity and differ from one run to the next.</p>
 *
 * <p>Considering the outer, higher-savings targets first depends on loop-invariant code motion
 * being sound under buffer aliasing: when a declared sub-expression reads a buffer the loop
 * writes, {@link Repeated} must keep it inside the loop rather than hoist it (see the buffer
 * aliasing hazard documented on {@link Repeated}). Were that unsound, savings order would replace
 * the outer targets first and the loop would read the hoisted, stale values on every iteration.</p>
 *
 * <p>A kernel can offer thousands of candidates to each of thousands of scopes, so a
 * round does no more per candidate than it must. When the supplier returns the list it
 * returned before, as {@link ExpressionCache#getFrequentExpressions()} does while the cache
 * is unchanged, every candidate has been reviewed and the replacement ends; the targets a
 * round reviewed, which are the first ones its iteration visited, are only recorded when a
 * later round must exclude them.</p>
 *
 * <p>An instance accumulates the declarations it makes, so it holds the replacement of one list
 * of statements.</p>
 *
 * @see Scope#processReplacements
 * @see ExpressionCache
 */
public class CommonSubexpressions implements ConsoleFeatures {
	/** The scope that names the declared variables. */
	private final Scope<?> scope;

	/** The declaration of the variable for each replaced sub-expression, in the order they were declared. */
	private final List<ExpressionAssignment<?>> declarations;

	/** The statements, rewritten after each round to obtain every declared value from its variable. */
	private List<Statement<?>> statements;

	/**
	 * The names of the variables each statement {@link Statement#appendReplacedNames(Set) replaces},
	 * in the order of the statements. Rewriting a statement leaves the variables it replaces as
	 * they are, so the names hold for every round.
	 */
	private final List<Set<String>> replacedNames;

	/**
	 * Prepares the replacement of the common sub-expressions of the given statements by
	 * variables of the given scope.
	 *
	 * @param scope      the scope that names the declared variables
	 * @param statements the statements whose common sub-expressions are replaced
	 */
	public CommonSubexpressions(Scope<?> scope, List<Statement<?>> statements) {
		this.scope = scope;
		this.declarations = new ArrayList<>();
		this.statements = statements;
		this.replacedNames = new ArrayList<>(statements.size());

		for (Statement<?> statement : statements) {
			Set<String> names = new HashSet<>();
			statement.appendReplacedNames(names);
			replacedNames.add(names);
		}
	}

	/**
	 * Replaces the candidates offered by the given supplier, in rounds as described for this
	 * class, and returns the statements that result.
	 *
	 * @param candidates the supplier of the candidates for replacement, in priority order; it is
	 *                   asked again after every round, and returning the very list it returned
	 *                   before says that it offers nothing new
	 * @return the declarations of the replaced sub-expressions followed by the rewritten
	 *         statements, or the statements as given if nothing was replaced
	 */
	public List<Statement<?>> replace(Supplier<List<Expression<?>>> candidates) {
		Set<Expression<?>> processed = new HashSet<>();
		List<Expression<?>> offered = candidates.get();
		Set<Expression<?>> targets = new LinkedHashSet<>(offered);

		while (!targets.isEmpty() && !isFull()) {
			if (Scope.verbose) log("Processing " + targets.size() + " replacement targets");

			int declared = declarations.size();
			int reviewed = review(targets);

			// The process will be repeated, but with the updated statements
			// and any new targets that may have been identified in the process
			if (declarations.size() > declared) rewrite();

			List<Expression<?>> refreshed = candidates.get();
			if (refreshed == offered) break;

			// Record the reviewed targets, as they should not be visited again
			Iterator<Expression<?>> visited = targets.iterator();
			for (int i = 0; i < reviewed; i++) {
				processed.add(visited.next());
			}

			// Reset the targets to the new replacement
			// opportunities that have not been reviewed
			offered = refreshed;
			targets.clear();
			refreshed.stream()
					.filter(Predicate.not(processed::contains))
					.forEach(targets::add);
		}

		if (declarations.isEmpty()) return statements;

		List<Statement<?>> result = new ArrayList<>(declarations);
		result.addAll(statements);
		return result;
	}

	/**
	 * Reviews the given targets in their iteration order, declaring each that is
	 * {@link #isReplaceable(Expression) replaceable}, until the maximum number of replacements
	 * has been declared.
	 *
	 * @param targets the targets of this round
	 * @return the number of targets reviewed, which are the first ones the iteration visited
	 */
	private int review(Set<Expression<?>> targets) {
		int reviewed = 0;

		for (Expression<?> e : targets) {
			if (isFull()) break;
			if (isReplaceable(e)) declare(e);
			reviewed++;
		}

		return reviewed;
	}

	/**
	 * Returns whether {@link ScopeSettings#getMaximumReplacements()} sub-expressions have been
	 * declared, so that no more may be.
	 *
	 * @return {@code true} if no further sub-expression may be declared
	 */
	private boolean isFull() {
		return declarations.size() >= ScopeSettings.getMaximumReplacements();
	}

	/**
	 * Returns whether some statement {@link Statement#computes(Expression) computes}
	 * {@code e}, none {@link Statement#isDeclarationOf(Expression) declares} it already, and no
	 * local variable it reads is {@link #isReassigned(Expression) assigned} before it is computed.
	 *
	 * @param e the candidate
	 * @return {@code true} if declaring a variable for {@code e} lets a statement use it
	 */
	private boolean isReplaceable(Expression<?> e) {
		boolean computed = false;

		for (Statement<?> statement : statements) {
			if (statement.isDeclarationOf(e)) return false;
			computed = computed || statement.computes(e);
		}

		return computed && !isReassigned(e);
	}

	/**
	 * Returns whether a statement that computes {@code e} follows one that
	 * {@link Statement#appendReplacedNames(Set) replaces} a variable {@code e} reads. A variable for {@code e} is declared ahead of all the
	 * statements, so it would hold a value from before that assignment, or refer to a local
	 * variable that is not declared yet.
	 *
	 * <p>Only local variables are considered, not the elements of arrays. The statements of an
	 * assignment that updates several elements of an array in place, each from a value computed
	 * from all of them, depend on that value being declared before the first is written.</p>
	 *
	 * @param e the candidate
	 * @return {@code true} if the value of {@code e} may change before a statement computes it
	 */
	private boolean isReassigned(Expression<?> e) {
		Set<String> names = new HashSet<>();
		e.appendReferencedNames(names);

		boolean assigned = false;

		for (int i = 0; i < statements.size(); i++) {
			if (assigned && statements.get(i).computes(e)) return true;
			assigned = assigned || !Collections.disjoint(names, replacedNames.get(i));
		}

		return false;
	}

	/**
	 * Declares a variable of the {@link #scope} holding the value of {@code e}, of the
	 * {@link Expression#getDeclarationType() type} that keeps the arithmetic of the
	 * statements referring to it unchanged.
	 *
	 * @param e the sub-expression to declare
	 */
	private void declare(Expression<?> e) {
		StaticReference ref = new StaticReference<>(e.getDeclarationType(), scope.nextVariableName());
		declarations.add(new ExpressionAssignment(true, ref, e));
	}

	/**
	 * Rewrites every statement to obtain the value of each declared sub-expression from its
	 * variable, applying the declarations in the order they were made.
	 */
	private void rewrite() {
		List<Statement<?>> next = new ArrayList<>(statements.size());

		for (Statement<?> statement : statements) {
			Statement<?> rewritten = statement;

			for (ExpressionAssignment<?> declaration : declarations) {
				rewritten = rewritten.replaceComputed(declaration.getExpression(), declaration.getDestination());
			}

			next.add(rewritten);
		}

		statements = next;
	}

	/**
	 * Returns the console of the scopes whose statements this replaces.
	 *
	 * @return {@link Scope#console}
	 */
	@Override
	public Console console() { return Scope.console; }
}
