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
import io.almostrealism.expression.Constant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.sequence.Index;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.CodePrintWriter;
import io.almostrealism.profile.OperationMetadata;
import org.almostrealism.io.SystemUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * A {@link Scope} representing a repeated (loop) block of code.
 *
 * <p>{@code Repeated} generates a for-loop in the output code, iterating from 0
 * while the condition is true, incrementing by the specified interval.</p>
 *
 * <h2>Loop-Invariant Code Motion (LICM)</h2>
 * <p>During simplification, {@code Repeated} hoists loop-invariant statements
 * outside the loop body. A statement is loop-invariant if its expression does
 * not depend on the loop index variable or any variable assigned inside the loop.
 * This optimization reduces per-iteration computation cost.</p>
 *
 * <p>LICM is enabled by default. Invariant statements are moved from
 * descendant scopes to this scope's statements list, which is rendered before
 * the loop body. The hoisting recurses into all descendant scopes (including
 * grandchildren and deeper) to find invariant declarations at any nesting
 * depth.</p>
 *
 * <h3>Buffer aliasing hazard</h3>
 * <p>A declaration is loop-invariant only if its value cannot change across iterations, so a
 * declaration that reads a buffer the loop writes is <em>variant</em> and must not be hoisted:
 * hoisting it computes the value once, from the buffer's state before the loop, and every
 * iteration then reads that stale value. The danger is that the read is easy to miss. The loop
 * records what it writes partly by variable name, but an element read through an
 * {@link InstanceReference} contributes no name, and argument aggregation can let one buffer be
 * reached through variables of different names, so a write recorded under one name does not mark
 * such a read as variant. The analysis therefore also asks, by array, which buffers the loop may
 * write ({@link Scope#collectWrittenArrays()}, on the conservative terms of
 * {@link VariableReferenceSupport#containsAssignment(ArrayVariable, long, long)}, so a call
 * or a masked destination counts as a write), and treats a declaration that may
 * read any of them ({@link VariableReferenceSupport#containsReadOfAny(java.util.Collection)}, on
 * the terms of {@link VariableReferenceSupport#containsRead(ArrayVariable, long, long)}, so a
 * {@link StaticReference} referring to the buffer counts as a read) as variant. Buffers are
 * matched on {@link Variable#hasSameRoot(Variable) shared storage}, as everywhere else. A
 * change that makes replacement substitution more effective (a different target order, a higher
 * replacement cap, smarter matching) relies on this soundness: without it, hoisted reads of
 * written buffers silently corrupt loop kernels.</p>
 *
 * <p>An array the loop declares itself ({@link Scope#declareArray(String, Expression)}, among
 * its own statements or within its body) is treated the same way whether or not the loop
 * writes it: hoisted statements are emitted ahead of everything in the loop, including that
 * declaration, so a hoisted read of the array would use it before it is declared.</p>
 *
 * @param <T> the return type of this scope
 * @see Scope
 * @see ScopeSettings
 */
public class Repeated<T> extends Scope<T> {

	/**
	 * Controls whether loop-invariant code motion is enabled.
	 * When true, statements that do not depend on the loop index or any
	 * variable assigned inside the loop will be hoisted outside the loop.
	 *
	 * <p>Defaults to {@code true}. This field is public to support
	 * differential testing (comparing LICM-enabled vs LICM-disabled output).
	 * Production code should not disable LICM. The invariance analysis uses a
	 * fixed-point algorithm that correctly handles:</p>
	 * <ul>
	 *   <li>Loop indices via the {@link Index} interface (using {@code containsIndex})</li>
	 *   <li>Variable dependencies via {@code getDependencies()}</li>
	 *   <li>Named Index objects like {@link io.almostrealism.kernel.DefaultIndex}
	 *       (using {@code getIndices()} to check names against assigned variables)</li>
	 *   <li>Local declaration dependency chains via {@link StaticReference} name matching
	 *       (ensures declarations referencing other loop-variant declarations are not hoisted)</li>
	 * </ul>
	 */
	public static boolean enableLoopInvariantHoisting = true;

	/**
	 * Controls whether LICM diagnostic logging is enabled.
	 * When true, detailed information about variance classification is printed
	 * to stderr for Repeated scopes with more than 10 declarations.
	 * Can also be enabled via the system property {@code AR_LICM_DIAGNOSTICS=enabled}.
	 */
	public static boolean enableLicmDiagnostics =
			SystemUtils.isEnabled("AR_LICM_DIAGNOSTICS").orElse(false);

	/** The variable incremented on each loop iteration and used as the loop index. */
	private Variable<Integer, ?> index;

	/** The expression by which the index is incremented each iteration; defaults to 1. */
	private Expression<Integer> interval;

	/** The boolean guard expression evaluated before each iteration; the loop continues while true. */
	private Expression<Boolean> condition;

	/**
	 * Creates an empty {@link Repeated} scope with no index, condition, or interval set.
	 */
	public Repeated() { }

	/**
	 * Creates an empty {@link Repeated} scope with the given name.
	 *
	 * @param name the function name for this scope
	 */
	public Repeated(String name) {
		this();
		setName(name);
	}

	/**
	 * Creates a {@link Repeated} scope with the given name and operation metadata.
	 *
	 * @param name     the function name for this scope
	 * @param metadata the operation metadata; must not be {@code null}
	 * @throws IllegalArgumentException if {@code metadata} is {@code null}
	 */
	public Repeated(String name, OperationMetadata metadata) {
		this(name);
		if (metadata == null)
			throw new IllegalArgumentException();
		setMetadata(new OperationMetadata(metadata));
	}

	/**
	 * Creates a {@link Repeated} scope with the given name and operation metadata that counts the
	 * given index from zero up to, but excluding, its {@link DefaultIndex#getLimit() limit}, one
	 * at a time: {@code for (int i = 0; i < limit; i++)}. The index is the expression the body
	 * uses to refer to the current iteration.
	 *
	 * @param name     the function name for this scope
	 * @param metadata the operation metadata; must not be {@code null}
	 * @param index    the index the loop counts, which must have a limit that fits in an {@code int}
	 * @throws IllegalArgumentException if {@code metadata} is {@code null} or {@code index} has no limit
	 * @throws ArithmeticException if the limit of {@code index} does not fit in an {@code int}
	 */
	public Repeated(String name, OperationMetadata metadata, DefaultIndex index) {
		this(name, metadata);
		int limit = Math.toIntExact(index.getLimit().orElseThrow(IllegalArgumentException::new));
		setIndex(new Variable<>(index.getName()));
		setInterval(new IntegerConstant(1));
		setCondition(index.lessThan(new IntegerConstant(limit)));
	}

	/**
	 * Creates a {@link Repeated} scope that increments the index by 1 each iteration.
	 *
	 * @param idx       the loop index variable
	 * @param condition the loop continuation condition
	 */
	public Repeated(Variable<Integer, ?> idx, Expression<Boolean> condition) {
		this(idx, condition, new IntegerConstant(1));
	}

	/**
	 * Creates a {@link Repeated} scope with a custom increment interval.
	 *
	 * @param idx       the loop index variable
	 * @param condition the loop continuation condition
	 * @param interval  the increment applied to the index at the end of each iteration
	 */
	public Repeated(Variable<Integer, ?> idx, Expression<Boolean> condition, Expression<Integer> interval) {
		this();
		setIndex(idx);
		setInterval(interval);
		setCondition(condition);
	}

	/**
	 * Returns the loop index variable for this scope.
	 *
	 * @return the loop index variable
	 */
	public Variable<Integer, ?> getIndex() { return index; }

	/**
	 * Sets the loop index variable for this scope.
	 *
	 * @param index the loop index variable
	 */
	public void setIndex(Variable<Integer, ?> index) { this.index = index; }

	/**
	 * Returns the interval by which the loop index is incremented each iteration.
	 *
	 * @return the increment interval expression
	 */
	public Expression<Integer> getInterval() { return interval; }

	/**
	 * Sets the interval by which the loop index is incremented each iteration.
	 *
	 * @param interval the increment interval expression
	 */
	public void setInterval(Expression<Integer> interval) { this.interval = interval; }

	/**
	 * Returns the boolean condition expression that controls loop continuation.
	 *
	 * @return the loop condition
	 */
	public Expression<Boolean> getCondition() { return condition; }

	/**
	 * Sets the boolean condition expression that controls loop continuation.
	 *
	 * @param condition the loop condition
	 */
	public void setCondition(Expression<Boolean> condition) { this.condition = condition; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>The loop {@link #getCondition() condition} and {@link #getInterval() interval} are
	 * evaluated on every iteration, so the arguments they read are arguments of this scope even
	 * when no statement in the body reads them, as {@link Cases} does for its branch conditions.</p>
	 */
	@Override
	protected <A> List<A> arguments(Function<Argument<?>, A> mapper) {
		List<Argument<?>> args = new ArrayList<>();
		if (condition != null) args.addAll(Argument.dependencies(condition.getDependencies()));
		if (interval != null) args.addAll(Argument.dependencies(interval.getDependencies()));
		args.addAll(super.arguments(Function.identity()));
		return Argument.removeDuplicates(args).stream().map(mapper).collect(Collectors.toList());
	}

	@Override
	public void write(CodePrintWriter w) {
		w.renderMetadata(getMetadata());
		for (Statement s : getStatements()) { w.println(s); }

		w.println("for (int " + getIndex().getName() + " = 0; " + getCondition().getExpression(w.getLanguage()) + ";) {");
		writeChildren(w, new HashSet<>());
		w.println(getIndex().getName() + " = " + getIndex().getName() + " + " + interval.getExpression(w.getLanguage()) + ";");
		w.println("}");

		for (Metric m : getMetrics()) { w.println(m); }
		w.flush();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>In addition to standard simplification, this method performs loop-invariant
	 * code motion (LICM) when {@link #enableLoopInvariantHoisting} is true. Declaration
	 * statements whose expressions do not reference the loop index variable are hoisted
	 * from child scopes to this scope's statements list, where they execute once before
	 * the loop rather than on every iteration.</p>
	 */
	@Override
	public Scope<T> simplify(KernelStructureContext context, int depth) {
		Repeated<T> scope = (Repeated<T>) super.simplify(context, depth);
		scope.setInterval(getInterval().simplify(context, depth + 1));
		scope.setCondition(getCondition().simplify(context, depth + 1));

		if (enableLoopInvariantHoisting && index != null) {
			scope.hoistLoopInvariantStatements();
		}

		if (ScopeSettings.enableAccumulatorPromotion) {
			return scope.promoteAccumulators();
		}

		return scope;
	}

	/**
	 * Identifies and hoists loop-invariant declaration statements from child scopes.
	 *
	 * <p>A declaration statement is loop-invariant if its expression does not contain
	 * a reference to the loop index variable OR any variable that is assigned inside
	 * the loop body. Such statements can be safely moved outside the loop since their
	 * value doesn't change across iterations.</p>
	 *
	 * <p>Note: This is a conservative optimization that only hoists declarations.
	 * Non-declaration assignments might have side effects or depend on values
	 * assigned earlier in the loop, so they are not hoisted.</p>
	 *
	 * <p>This loop is modified in place; {@link #simplify(KernelStructureContext, int)}
	 * applies it to the simplified copy it returns.</p>
	 */
	private void hoistLoopInvariantStatements() {
		// Phase 1: collect the declarations that may be hoisted, and the base set of
		// loop-variant names: everything else the loop assigns, and its indices.
		List<ExpressionAssignment<?>> allDeclarations = new ArrayList<>();
		for (Scope<T> child : getChildren()) {
			allDeclarations.addAll(child.collectDeclarations());
		}

		Set<String> variantNames = collectBaseVariantNames(allDeclarations);
		variantNames.addAll(collectAmbiguousNames(allDeclarations));

		// Arrays the loop may write, from this scope so its own statements count, plus every
		// array it declares: a hoisted read of one would precede the declaration.
		List<ArrayVariable<?>> writtenArrays = collectWrittenArrays();
		appendDeclaredArrays(writtenArrays);

		List<Index> loopIndices = collectLoopIndices();

		// Phase 2: propagate variance through declaration dependency chains (fixed-point).
		propagateVariance(allDeclarations, variantNames, writtenArrays, loopIndices);

		// Phase 3: hoist declarations whose names are NOT in the variant set.
		List<Statement<?>> hoisted = new ArrayList<>();

		for (Scope<T> child : getChildren()) {
			hoistInvariantDeclarations(child, variantNames, hoisted);
		}

		// Phase 4: extract loop-invariant sub-expressions from remaining variant
		// declaration expressions.
		List<Statement<?>> extractedDeclarations = new ArrayList<>();
		extractInvariantSubExpressions(variantNames, writtenArrays, loopIndices, extractedDeclarations);

		if (enableLicmDiagnostics && allDeclarations.size() > 10) {
			log(getName() + ": " +
					allDeclarations.size() + " decls, " +
					hoisted.size() + " hoisted, " +
					extractedDeclarations.size() + " extracted");
		}

		// Add all hoisted statements to this scope (before the loop).
		// Standard hoisted declarations come first, then extracted sub-expression
		// declarations (which may reference kernel arguments used by hoisted decls).
		List<Statement<?>> allHoisted = new ArrayList<>();
		allHoisted.addAll(hoisted);
		allHoisted.addAll(extractedDeclarations);
		getStatements().addAll(0, allHoisted);
	}

	/**
	 * Returns an equivalent scope in which reduction accumulators in this loop's body
	 * have been promoted to local variables, or this loop unchanged when no promotion
	 * applies.
	 *
	 * <p>A statement like {@code out[p] = out[p] + in[i]} whose element position
	 * {@code p} is constant across iterations performs a global-memory read and write
	 * on every iteration. Promotion rewrites it to accumulate in a local variable,
	 * seeded before the loop and stored back once after it:</p>
	 * <pre>
	 * double acc = out[p];            // declared before the loop
	 * for (...) { acc = acc + in[i]; }
	 * out[p] = acc;                   // stored once, after the loop
	 * </pre>
	 *
	 * <p>Rather than special-casing the trailing store, the result is expressed with
	 * the ordinary scope vocabulary: a plain {@link Scope} whose statements are the
	 * accumulator declarations, whose first child is this loop with its body rewritten
	 * to use the accumulators, and whose second child is a {@link Scope} holding the
	 * final stores. Promotion of an array is abandoned unless every reference to it in
	 * the loop body addresses one of the promoted elements, and the loop condition and
	 * interval do not reference it at all.</p>
	 *
	 * <p>The code this loop renders before its body, including the declarations that
	 * loop-invariant code motion hoisted out of it, moves to the start of the result,
	 * ahead of the accumulator declarations. It executes before the loop begins, and a
	 * promoted element is often addressed through one of those declarations (a
	 * destination position that does not depend on the loop index), so each seed must
	 * follow it.</p>
	 *
	 * <p>The result replaces this loop wherever it appears, including as the root scope of
	 * a kernel, so it carries this loop's name, metadata, compute requirements, lane count,
	 * parameters and required scopes. This loop's metrics move to the result as well, so
	 * they are still rendered after the loop, now following the final stores. Kernel index
	 * children stay on the rewritten loop, which renders them exactly as this loop did.</p>
	 *
	 * @return a new scope with accumulators promoted, or this loop if nothing qualifies
	 */
	public Scope<T> promoteAccumulators() {
		if (getIndex() == null || getIndex().getName() == null) return this;

		List<ExpressionAssignment<?>> body = new ArrayList<>();
		for (Scope<T> child : getChildren()) {
			List<ExpressionAssignment<?>> childAssignments = child.collectAssignments();
			if (childAssignments == null) return this;
			body.addAll(childAssignments);
		}
		if (body.isEmpty()) return this;

		// Names whose value changes across iterations (the loop index and every scalar
		// assigned in the body) and the arrays written non-declaratively in the body.
		Set<String> loopScalars = new HashSet<>();
		loopScalars.add(getIndex().getName());
		Map<String, Variable<?, ?>> storedArrays = new LinkedHashMap<>();

		for (ExpressionAssignment<?> assignment : body) {
			Expression<?> dest = assignment.getDestination();

			if (dest instanceof StaticReference) {
				String name = ((StaticReference<?>) dest).getName();
				if (name != null) loopScalars.add(name);
			} else if (dest instanceof InstanceReference) {
				Variable<?, ?> referent = ((InstanceReference<?, ?>) dest).getReferent();
				if (referent == null || referent.getName() == null) return this;
				if (!assignment.isDeclaration()) storedArrays.putIfAbsent(referent.getName(), referent);
			} else if (dest != null) {
				// An unrecognized destination may mutate anything it references, so
				// every name it mentions is treated as loop-variant.
				dest.appendReferencedNames(loopScalars);
			}
		}

		if (storedArrays.isEmpty()) return this;

		List<Index> loopIndices = collectLoopIndices();

		// Distinct element references stored at a loop-invariant position, per array;
		// an array with any variant-position store is disqualified outright.
		Map<String, List<InstanceReference<?, ?>>> elementsByArray = new LinkedHashMap<>();
		Set<String> disqualified = new HashSet<>();

		for (ExpressionAssignment<?> assignment : body) {
			if (assignment.isDeclaration() || !(assignment.getDestination() instanceof InstanceReference)) continue;

			InstanceReference<?, ?> element = (InstanceReference<?, ?>) assignment.getDestination();
			String name = element.getReferent().getName();
			Expression<?> position = element.getChildren().isEmpty() ? null : element.getChildren().get(0);

			if (position == null || !position.isLoopInvariant(loopScalars, storedArrays.values(), loopIndices)) {
				disqualified.add(name);
				continue;
			}

			List<InstanceReference<?, ?>> elements = elementsByArray.computeIfAbsent(name, k -> new ArrayList<>());
			if (elements.stream().noneMatch(element::equals)) elements.add(element);
		}

		// Element references to promote, paired with the accumulators that replace them.
		List<InstanceReference<?, ?>> promoted = new ArrayList<>();
		List<StaticReference<?>> accumulators = new ArrayList<>();

		for (Map.Entry<String, List<InstanceReference<?, ?>>> entry : elementsByArray.entrySet()) {
			if (disqualified.contains(entry.getKey())) continue;

			Variable<?, ?> array = storedArrays.get(entry.getKey());
			if (getCondition().containsReference(array) || getInterval().containsReference(array)) continue;

			List<InstanceReference<?, ?>> elements = entry.getValue();
			List<StaticReference<?>> locals = new ArrayList<>();
			for (InstanceReference<?, ?> element : elements) {
				Class type = element.getType();
				if (type == null) break;
				locals.add(new StaticReference<>(type,
						getIndex().getName() + "_acc" + (promoted.size() + locals.size())));
			}
			if (locals.size() != elements.size()) continue;

			// Substituting every promoted element must leave no remaining reference to
			// the array; a leftover reference addresses an element we are not promoting.
			if (body.stream().anyMatch(a -> a.referencesArrayBeyond(array, elements, locals))) continue;

			promoted.addAll(elements);
			accumulators.addAll(locals);
		}

		if (promoted.isEmpty()) return this;

		// Rewrite the loop to read and write the accumulators. The condition and interval
		// are known not to reference the promoted arrays, so they are left untouched.
		Scope<T> loop = this;
		for (int i = 0; i < promoted.size(); i++) {
			loop = loop.replace(promoted.get(i), accumulators.get(i));
		}

		// The result stands in for this loop; see the method documentation for what moves. It is
		// a plain Scope wrapper, not a Repeated — generate() would reproduce this loop's own type
		// and render a for-loop with the null condition and interval this wrapper does not carry.
		Scope<T> result = new Scope<>(getName(), getMetadata());
		copyConfigurationTo(result);
		result.getParameters().addAll(getParameters());
		result.getRequiredScopes().addAll(getRequiredScopes());
		result.getStatements().addAll(getStatements());
		result.getMetrics().addAll(getMetrics());
		loop.getRequiredScopes().clear();
		loop.getStatements().clear();
		loop.getMetrics().clear();

		// Seed the accumulators before the loop and store them back after it closes.
		Scope<T> stores = new Scope<>(getName() + "_stores");

		for (int i = 0; i < promoted.size(); i++) {
			result.getStatements().add(new ExpressionAssignment(true, accumulators.get(i), promoted.get(i)));
			stores.getStatements().add(new ExpressionAssignment(promoted.get(i), accumulators.get(i)));
		}

		result.getChildren().add(loop);
		result.getChildren().add(stores);
		return result;
	}

	/**
	 * Recursively finds and removes loop-invariant declaration statements from a scope
	 * and all its descendants. Removed declarations are added to the {@code hoisted} list
	 * for placement before the loop.
	 *
	 * <p>A name that several scopes declare, as the scopes of an operation listed twice do, always
	 * has the same value here (see {@link #collectAmbiguousNames(List)}), so it is hoisted once.</p>
	 *
	 * <p>This recursion ensures that invariant declarations in grandchild scopes (and deeper)
	 * are hoisted, not just those in direct children. This is critical for the AudioScene
	 * pipeline where {@code f_assignment} declarations live in nested scope structures.</p>
	 *
	 * @param scope the scope to scan for invariant declarations
	 * @param variantNames the set of loop-variant variable names
	 * @param hoisted the list to add hoisted statements to
	 */
	private static void hoistInvariantDeclarations(Scope<?> scope, Set<String> variantNames,
												List<Statement<?>> hoisted) {
		List<Statement<?>> toRemove = new ArrayList<>();

		for (Statement<?> stmt : scope.getStatements()) {
			if (stmt instanceof ExpressionAssignment) {
				ExpressionAssignment<?> assignment = (ExpressionAssignment<?>) stmt;

				if (assignment.isDeclaration()) {
					String declName = assignment.getDeclaredName();
					if (declName != null && !variantNames.contains(declName)) {
						boolean declared = hoisted.stream().anyMatch(s ->
								declName.equals(((ExpressionAssignment<?>) s).getDeclaredName()));
						if (!declared) hoisted.add(stmt);
						toRemove.add(stmt);
					}
				}
			}
		}

		scope.getStatements().removeAll(toRemove);

		for (Scope<?> child : scope.getChildren()) {
			hoistInvariantDeclarations(child, variantNames, hoisted);
		}
	}

	/**
	 * Extracts loop-invariant sub-expressions from variant declaration expressions
	 * in the loop body.
	 *
	 * <p>After the standard LICM hoisting (Phase 3), variant declarations may still
	 * contain invariant sub-trees. For example, an envelope accumulate expression like:</p>
	 * <pre>
	 * double f_result = pow((- pow(genome[offset+5], 3.0)) + 1.0, -1.0) * frameCounter
	 * </pre>
	 * <p>is loop-variant (references frameCounter), but the sub-expression
	 * {@code pow((- pow(genome[offset+5], 3.0)) + 1.0, -1.0)} is loop-invariant
	 * (only references kernel arguments at constant offsets). This method finds such
	 * sub-expressions, creates new declarations for them, replaces the sub-expressions
	 * with references to the declarations, and returns the declarations for hoisting.</p>
	 *
	 * <p>Both declaration and non-declaration assignments are processed. Declaration
	 * assignments use a lower extraction depth threshold ({@code minDepth = 1}) while
	 * non-declaration assignments use a higher threshold ({@code minDepth = 3}) to avoid
	 * extracting trivially cheap sub-expressions.</p>
	 *
	 * @param variantNames the set of loop-variant variable names
	 * @param writtenArrays the arrays the loop body may write, and those it declares
	 * @param loopIndices all loop indices (outer and nested)
	 * @param extractedDeclarations list to receive the new extracted declarations
	 */
	private void extractInvariantSubExpressions(Set<String> variantNames,
												List<ArrayVariable<?>> writtenArrays,
												List<Index> loopIndices,
												List<Statement<?>> extractedDeclarations) {
		Map<Expression<?>, StaticReference<?>> extracted = new HashMap<>();
		int[] extractIdx = { 0 };

		for (Scope<T> child : getChildren()) {
			extractFromScope(child, variantNames, writtenArrays, loopIndices, extracted, extractIdx, extractedDeclarations);
		}
	}

	/**
	 * Recursively scans a scope and its descendants for variant assignment expressions
	 * containing invariant sub-trees and extracts them into declarations.
	 *
	 * <p>Both declaration assignments and non-declaration assignments (array element writes)
	 * are processed. Non-declaration assignments like envelope accumulate expressions contain
	 * genome-only sub-expressions (e.g., {@code pow((- pow(genome[offset+1], 3.0)) + 1.0, -1.0)})
	 * that are loop-invariant and can be extracted into hoisted declarations.</p>
	 *
	 * @param scope the scope to scan
	 * @param variantNames the set of loop-variant variable names
	 * @param writtenArrays the arrays the loop body may write, and those it declares
	 * @param loopIndices all loop indices
	 * @param extracted map of already-extracted sub-expressions to their references (for dedup)
	 * @param extractIdx counter for generating unique declaration names
	 * @param declarations list to receive new extracted declarations
	 */
	private void extractFromScope(Scope<?> scope, Set<String> variantNames,
								  List<ArrayVariable<?>> writtenArrays,
								  List<Index> loopIndices,
								  Map<Expression<?>, StaticReference<?>> extracted,
								  int[] extractIdx, List<Statement<?>> declarations) {
		List<Statement<?>> updatedStatements = new ArrayList<>();
		boolean statementsChanged = false;

		for (Statement<?> stmt : scope.getStatements()) {
			if (stmt instanceof ExpressionAssignment) {
				ExpressionAssignment<?> assignment = (ExpressionAssignment<?>) stmt;
				ExpressionAssignment<?> result = extractSubExpressionsFromAssignment(
						assignment, variantNames, writtenArrays, loopIndices, extracted, extractIdx, declarations);
				updatedStatements.add(result);
				if (result != assignment) statementsChanged = true;
			} else {
				updatedStatements.add(stmt);
			}
		}

		if (statementsChanged) {
			scope.getStatements().clear();
			scope.getStatements().addAll(updatedStatements);
		}

		for (Scope<?> child : scope.getChildren()) {
			extractFromScope(child, variantNames, writtenArrays, loopIndices, extracted, extractIdx, declarations);
		}
	}

	/**
	 * Replaces loop-invariant sub-expressions within an assignment's expression.
	 * Returns the original assignment if no replacements were made.
	 *
	 * <p>Works for both declaration assignments (e.g., {@code double f_0 = expr}) and
	 * non-declaration assignments (e.g., {@code array[offset] = expr}). Only the
	 * right-hand side expression is processed; the destination is left unchanged.</p>
	 *
	 * <p>The extraction depth threshold differs by assignment type: declarations use a
	 * lower threshold ({@code treeDepth >= 1}) since they typically appear in moderate
	 * numbers, while non-declaration assignments (e.g., envelope accumulate lines) use
	 * a higher threshold ({@code treeDepth >= 3}) to avoid extracting trivially cheap
	 * sub-expressions that would cause code blowup.</p>
	 *
	 * @param assignment the assignment to process
	 * @param variantNames the set of loop-variant variable names
	 * @param writtenArrays the arrays the loop body may write, and those it declares
	 * @param loopIndices all loop indices
	 * @param extracted map of already-extracted sub-expressions (for dedup)
	 * @param extractIdx counter for generating unique declaration names
	 * @param declarations list to receive new extracted declarations
	 * @return a new assignment with replacements, or the original if unchanged
	 */
	private ExpressionAssignment<?> extractSubExpressionsFromAssignment(
			ExpressionAssignment<?> assignment, Set<String> variantNames,
			List<ArrayVariable<?>> writtenArrays,
			List<Index> loopIndices, Map<Expression<?>, StaticReference<?>> extracted,
			int[] extractIdx, List<Statement<?>> declarations) {
		Expression<?> expr = assignment.getExpression();
		if (expr != null && !isLoopInvariant(expr, variantNames, writtenArrays, loopIndices)) {
			int minDepth = assignment.isDeclaration() ? 1 : 3;
			Expression<?> replaced = replaceInvariantSubExpressions(
					expr, variantNames, writtenArrays, loopIndices, extracted, extractIdx, declarations, minDepth);
			if (replaced != expr) {
				return new ExpressionAssignment(
						assignment.isDeclaration(), assignment.getDestination(), replaced);
			}
		}
		return assignment;
	}

	/**
	 * Replaces maximal loop-invariant sub-expressions within a variant expression using
	 * position-based child replacement instead of {@link Expression#replace}.
	 *
	 * <p>For each child of the expression:</p>
	 * <ul>
	 *   <li>If the child is loop-invariant and substantial, it is extracted into a new
	 *       {@code f_licm_*} declaration and replaced with a reference.</li>
	 *   <li>If the child is loop-variant, this method recurses into it to find deeper
	 *       invariant sub-trees.</li>
	 *   <li>If the child is invariant but trivial (constant or simple reference), it is
	 *       left in place.</li>
	 * </ul>
	 *
	 * <p>When the expression is an associative and commutative operation (see
	 * {@link Expression#isOperandGroupable()}), its trivial invariant operands are also
	 * grouped: their combination, such as the {@code x * x * x} of {@code x * x * x * i}, is
	 * extracted as one declaration when it is substantial. Without this, invariant factors
	 * merged into a variant product would never be hoisted.</p>
	 *
	 * <p>This uses {@link Expression#generate} with explicit child lists instead of
	 * {@link Expression#replace}, which avoids issues where structural equality matching
	 * could replace unintended sub-expressions in complex expression trees.</p>
	 *
	 * <p>Loop invariance is checked via {@link #isLoopInvariant}, which calls
	 * {@code getDependencies()}, {@code getIndices()}, and {@code containsIndex()} on the
	 * full subtree. This is necessary because some expression types store variable references
	 * internally rather than as child expressions, meaning a bottom-up child-only traversal
	 * (like the previous {@code markVariantNodes} approach) would miss them.</p>
	 *
	 * @param expr the variant expression to process
	 * @param variantNames the set of loop-variant variable names
	 * @param loopIndices all loop indices
	 * @param extracted map of already-extracted sub-expressions to their references (for dedup)
	 * @param extractIdx counter for generating unique declaration names
	 * @param declarations list to receive new extracted declarations
	 * @param minDepth minimum tree depth for extraction (1 for declarations, 3 for non-declarations)
	 * @return the expression with invariant sub-expressions replaced, or the original if unchanged
	 */
	private Expression<?> replaceInvariantSubExpressions(Expression<?> expr,
														 Set<String> variantNames,
														 List<ArrayVariable<?>> writtenArrays,
														 List<Index> loopIndices,
														 Map<Expression<?>, StaticReference<?>> extracted,
														 int[] extractIdx,
														 List<Statement<?>> declarations,
														 int minDepth) {
		List<Expression<?>> children = expr.getChildren();
		if (children.isEmpty()) return expr;

		List<Expression<?>> newChildren = new ArrayList<>(children);
		List<Integer> trivialInvariants = new ArrayList<>();
		boolean changed = false;

		for (int i = 0; i < children.size(); i++) {
			Expression<?> child = children.get(i);

			if (isLoopInvariant(child, variantNames, writtenArrays, loopIndices)) {
				if (isSubstantialForExtraction(child, minDepth)) {
					newChildren.set(i, extractInvariant(child, extracted, extractIdx, declarations));
					changed = true;
				} else {
					trivialInvariants.add(i);
				}
			} else {
				Expression<?> replaced = replaceInvariantSubExpressions(
						child, variantNames, writtenArrays, loopIndices, extracted, extractIdx, declarations, minDepth);
				if (replaced != child) {
					newChildren.set(i, replaced);
					changed = true;
				}
			}
		}

		if (trivialInvariants.size() > 1 && trivialInvariants.size() < children.size()
				&& expr.isOperandGroupable()) {
			List<Expression<?>> group = new ArrayList<>();
			for (int i : trivialInvariants) {
				group.add(children.get(i));
			}

			Expression<?> combined = expr.generate(group);
			if (isSubstantialForExtraction(combined, minDepth)) {
				List<Expression<?>> grouped = new ArrayList<>();
				for (int i = 0; i < newChildren.size(); i++) {
					if (i == trivialInvariants.get(0)) {
						grouped.add(extractInvariant(combined, extracted, extractIdx, declarations));
					} else if (!trivialInvariants.contains(i)) {
						grouped.add(newChildren.get(i));
					}
				}

				newChildren = grouped;
				changed = true;
			}
		}

		if (!changed) return expr;
		return expr.generate(newChildren);
	}

	/**
	 * Returns the reference to the hoisted declaration of the given loop-invariant
	 * expression, adding a new {@code f_licm_*} declaration for it unless a structurally
	 * equal expression has already been extracted.
	 *
	 * <p>The declaration is named by {@link #getInvariantDeclarationName(int)}, so the
	 * declarations hoisted out of sibling loops in the same block never share a name.</p>
	 *
	 * @param invariant the loop-invariant expression to extract
	 * @param extracted map of already-extracted sub-expressions to their references (for dedup)
	 * @param extractIdx counter for generating unique declaration names
	 * @param declarations list to receive the new declaration, if one is created
	 * @return the reference that replaces {@code invariant} in the loop body
	 */
	private StaticReference<?> extractInvariant(Expression<?> invariant,
												Map<Expression<?>, StaticReference<?>> extracted,
												int[] extractIdx,
												List<Statement<?>> declarations) {
		StaticReference<?> ref = extracted.get(invariant);
		if (ref == null) {
			ref = new StaticReference<>(invariant.getDeclarationType(),
					getInvariantDeclarationName(extractIdx[0]++));
			extracted.put(invariant, ref);
			declarations.add(new ExpressionAssignment(true, ref, invariant));
		}

		return ref;
	}

	/**
	 * Returns the name of the {@code n}th loop-invariant declaration extracted from this loop.
	 *
	 * <p>The declarations are placed before the loop, in the block that contains it, so a
	 * kernel with several sibling loops holds all of their declarations in one block. The name
	 * therefore includes the name of this loop's index and stays deterministic, so that
	 * identical kernels render identical source.</p>
	 *
	 * <p>The names are unique only as long as no two loops in one kernel share an index name.
	 * Computations that build loops guarantee this by deriving the index name from their
	 * kernel-unique variable prefix, or from a per-computation counter.</p>
	 *
	 * @param n the position of the declaration among those extracted from this loop
	 * @return the declaration name
	 */
	private String getInvariantDeclarationName(int n) {
		return "f_licm_" + index.getName() + "_" + n;
	}

	/**
	 * Determines whether a loop-invariant sub-expression is substantial enough to
	 * warrant extraction into a separate declaration.
	 *
	 * <p>Constants and simple static references are not worth extracting since they
	 * add a declaration overhead without meaningful reduction in per-iteration
	 * computation.</p>
	 *
	 * <p>The {@code minDepth} parameter controls the extraction threshold and differs
	 * by context:</p>
	 * <ul>
	 *   <li><b>Declaration assignments</b> ({@code minDepth = 1}): These appear in moderate
	 *       numbers so even binary operations like {@code pow(genome, 3.0)} are worth
	 *       extracting.</li>
	 *   <li><b>Non-declaration assignments</b> ({@code minDepth = 3}): Envelope accumulate
	 *       lines and similar non-declaration assignments can contain thousands of trivial
	 *       invariant sub-expressions (array accesses, simple arithmetic). A higher threshold
	 *       filters these out while still capturing genome-derived computations like
	 *       {@code pow((- pow(genome[offset+1], 3.0)) + 1.0, -1.0)}.</li>
	 * </ul>
	 *
	 * @param expr the invariant expression to evaluate
	 * @param minDepth minimum tree depth for extraction
	 * @return true if the expression should be extracted into a declaration
	 */
	private static boolean isSubstantialForExtraction(Expression<?> expr, int minDepth) {
		if (expr instanceof Constant) return false;
		if (expr instanceof StaticReference) return false;
		return expr.treeDepth() >= minDepth
				|| expr.totalComputeCost() >= ScopeSettings.getComputeCostCacheThreshold();
	}

	/**
	 * Returns the names that the given declarations give more than one value. Such a name cannot be
	 * hoisted, because the block ahead of the loop may declare it only once.
	 *
	 * @param declarations the declarations in the loop body
	 * @return the names declared again with a different expression, usually none
	 */
	private static Set<String> collectAmbiguousNames(List<ExpressionAssignment<?>> declarations) {
		Map<String, Expression<?>> values = new HashMap<>();
		Set<String> ambiguous = new HashSet<>();

		for (ExpressionAssignment<?> declaration : declarations) {
			String name = declaration.getDeclaredName();
			if (name == null) continue;

			Expression<?> value = values.putIfAbsent(name, declaration.getExpression());
			if (value != null && !value.equals(declaration.getExpression())) ambiguous.add(name);
		}

		return ambiguous;
	}

	/**
	 * Collects the base set of loop-variant variable names: the loop index, and every name the
	 * loop body {@link Scope#appendAssignedNames(Set, java.util.function.Predicate) assigns}
	 * other than by the given declarations, including the indices of nested loops.
	 *
	 * <p>The given declarations are the candidates for hoisting, whose names are decided
	 * separately via variance propagation in {@link #propagateVariance}. Anything else that
	 * assigns a name (array element writes, a later reassignment of a declared name, a
	 * statement that does not account for its writes) changes it on every iteration.</p>
	 *
	 * @param declarations the declarations whose variance is decided by propagation
	 * @return a set of variable names that are inherently loop-variant
	 */
	private Set<String> collectBaseVariantNames(List<ExpressionAssignment<?>> declarations) {
		Set<String> variantNames = new HashSet<>();

		if (index != null && index.getName() != null) {
			variantNames.add(index.getName());
		}

		Set<Statement<?>> propagated = Collections.newSetFromMap(new IdentityHashMap<>());
		propagated.addAll(declarations);

		for (Scope<T> child : getChildren()) {
			child.appendAssignedNames(variantNames, statement -> !propagated.contains(statement));
		}

		return variantNames;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The loop also assigns its {@link #getIndex() index}, which it advances on every
	 * iteration.</p>
	 */
	@Override
	public void appendAssignedNames(Set<String> names, Predicate<Statement<?>> included) {
		if (index != null && index.getName() != null) names.add(index.getName());
		super.appendAssignedNames(names, included);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The loop also reads whatever its {@link #getCondition() condition} and
	 * {@link #getInterval() interval} read, on every iteration.</p>
	 */
	@Override
	public void appendReadPositions(ReadPositions reads) {
		super.appendReadPositions(reads);
		if (condition != null && reads.visit(condition)) condition.appendReadPositions(reads);
		if (interval != null && reads.visit(interval)) interval.appendReadPositions(reads);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The loop also holds its {@link #getCondition() condition} and
	 * {@link #getInterval() interval}.</p>
	 */
	@Override
	public void appendExpressionRoots(List<Expression<?>> roots) {
		super.appendExpressionRoots(roots);
		if (getCondition() != null) roots.add(getCondition());
		if (getInterval() != null) roots.add(getInterval());
	}

	/**
	 * Propagates variance through declaration dependency chains using a fixed-point algorithm.
	 *
	 * <p>A declaration is loop-variant if its expression references any variant name (through
	 * any mechanism: Index objects, Variable dependencies, StaticReference names, or named Index
	 * objects). When a declaration is found to be variant, its name is added to the variant set,
	 * which may cause other declarations that reference it to become variant as well.</p>
	 *
	 * <p>A declaration that may read an array the loop may write (one of {@code writtenArrays},
	 * matched by storage rather than by name) is loop-variant unconditionally: the buffer holds a different value once the loop
	 * has run, and an element read through an {@link InstanceReference} contributes no name to the
	 * name-based set, so the dependency-chain test alone would miss it.</p>
	 *
	 * @param declarations all declarations in the loop body
	 * @param variantNames the set of variant names (modified in place)
	 * @param writtenArrays the arrays the loop body may write, and those it declares
	 * @param loopIndices indices from this and nested loops
	 */
	private static void propagateVariance(List<ExpressionAssignment<?>> declarations,
										  Set<String> variantNames, List<ArrayVariable<?>> writtenArrays,
										  List<Index> loopIndices) {
		// Precompute declaration names and the set of all names referenced by each
		// declaration's expression in a single O(N) traversal per declaration.
		List<String> declNames = new ArrayList<>(declarations.size());
		List<Set<String>> referencedNameSets = new ArrayList<>(declarations.size());
		List<Boolean> containsLoopIndexFlags = new ArrayList<>(declarations.size());
		List<Boolean> readsWrittenArrayFlags = new ArrayList<>(declarations.size());

		for (ExpressionAssignment<?> decl : declarations) {
			declNames.add(decl.getDeclaredName());

			Expression<?> expr = decl.getExpression();
			Set<String> names = new HashSet<>();
			expr.appendReferencedNames(names);

			boolean hasLoopIdx = false;
			for (Index idx : loopIndices) {
				if (expr.containsIndex(idx)) {
					hasLoopIdx = true;
					break;
				}
			}

			referencedNameSets.add(names);
			containsLoopIndexFlags.add(hasLoopIdx);
			readsWrittenArrayFlags.add(expr.containsReadOfAny(writtenArrays));
		}

		// Fixed-point loop using precomputed name sets
		boolean changed = true;
		while (changed) {
			changed = false;
			for (int i = 0; i < declarations.size(); i++) {
				String name = declNames.get(i);
				if (name != null && !variantNames.contains(name)) {
					if (containsLoopIndexFlags.get(i) || readsWrittenArrayFlags.get(i)
							|| intersectsVariant(referencedNameSets.get(i), variantNames)) {
						variantNames.add(name);
						changed = true;
					}
				}
			}
		}
	}

	/**
	 * Checks whether any name in the referenced set is in the variant set.
	 */
	private static boolean intersectsVariant(Set<String> referencedNames, Set<String> variantNames) {
		for (String name : referencedNames) {
			if (variantNames.contains(name)) return true;
		}
		return false;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The loop adds its own {@link #getIndex() index}, when that is an {@link Index},
	 * before the indices of the loops nested in it.</p>
	 */
	@Override
	public void appendLoopIndices(List<Index> indices) {
		if (index instanceof Index) indices.add((Index) index);
		super.appendLoopIndices(indices);
	}

	/**
	 * Checks if an expression is loop-invariant.
	 *
	 * <p>An expression is loop-invariant if it does not reference the loop index
	 * variable or any variable that is assigned inside the loop body.</p>
	 *
	 * <p>This check handles multiple ways that loop variables can be referenced:</p>
	 * <ul>
	 *   <li>Via {@link Index} objects (checked via {@code containsIndex})</li>
	 *   <li>Via {@link Variable} dependencies (checked via {@code getDependencies})</li>
	 *   <li>Via named Index objects like {@link io.almostrealism.kernel.DefaultIndex}
	 *       that may not be in the loopIndices list but reference the same variable
	 *       name (checked via {@code getIndices})</li>
	 *   <li>Via {@link StaticReference} nodes whose name matches a loop-assigned variable
	 *       (handles local declarations like {@code double f_0 = ...} that are referenced
	 *       by subsequent expressions via {@code StaticReference("f_0")})</li>
	 *   <li>Via a read of an array the loop may write (checked against {@code writtenArrays}
	 *       with {@link VariableReferenceSupport#containsReadOfAny(java.util.Collection)}, by
	 *       {@link Variable#hasSameRoot(Variable) shared storage} rather than by name, so a read
	 *       that names no array and a read through an aggregated view are both caught)</li>
	 * </ul>
	 *
	 * <p>The written-array read test
	 * ({@link VariableReferenceSupport#containsReadOfAny(java.util.Collection)}) costs nothing when
	 * the loop writes no buffers (the overwhelmingly common case), and otherwise one walk of
	 * {@code expr} per written buffer. Phase 4 calls this at each node it descends into, so for a
	 * loop that writes buffers the sub-expression scan does that per-buffer walk at every level; a
	 * single-traversal read-set collection would remove the repetition but is not required for
	 * correctness.</p>
	 *
	 * @param expr the expression to check
	 * @param loopAssignedVariables names of variables assigned inside the loop
	 * @param writtenArrays the arrays the loop body may write, and those it declares
	 * @param loopIndices indices from this and nested loops
	 * @return true if the expression does not depend on any loop-variant variables
	 */
	private boolean isLoopInvariant(Expression<?> expr, Set<String> loopAssignedVariables,
									List<ArrayVariable<?>> writtenArrays, List<Index> loopIndices) {
		if (index == null) return false;
		return expr.isLoopInvariant(loopAssignedVariables, Collections.emptyList(), loopIndices)
				&& !expr.containsReadOfAny(writtenArrays);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Always {@code null}: the loop condition and interval are expressions the loop generates
	 * besides its statements, and they may read memory that a flat list of assignments does not
	 * account for.</p>
	 */
	@Override
	public List<ExpressionAssignment<?>> collectAssignments() {
		return null;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Always {@code false}: the children of a loop are its body, which runs once per
	 * iteration after the statements that precede the loop.</p>
	 */
	@Override
	public boolean isSequence() {
		return false;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Narrows the return type to {@link Repeated}; the generated scope is created by
	 * {@link #createGenerated()} and configured by {@link Scope#generate(List)}.</p>
	 */
	@Override
	public Repeated<T> generate(List<Scope<T>> children) {
		return (Repeated<T>) super.generate(children);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Creates an empty {@link Repeated} scope carrying this loop's name, metadata and
	 * {@link #getIndex() index}. {@link Scope#generate(List)} copies the reference index,
	 * compute requirements and lane count onto it.</p>
	 */
	@Override
	protected Scope<T> createGenerated() {
		Repeated<T> scope = getMetadata() == null ?
				new Repeated<>(getName()) : new Repeated<>(getName(), getMetadata());
		scope.setIndex(getIndex());
		return scope;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>In addition to the statements and children rewritten by the superclass, this
	 * rewrites the loop condition and interval so that substitutions reach the
	 * expressions a {@link Repeated} scope stores outside its statement list.</p>
	 */
	@Override
	public Repeated<T> replace(Expression<?> target, Expression<?> replacement) {
		Repeated<T> scope = (Repeated<T>) super.replace(target, replacement);
		if (getInterval() != null) scope.setInterval((Expression<Integer>) getInterval().replace(target, replacement));
		if (getCondition() != null) scope.setCondition((Expression<Boolean>) getCondition().replace(target, replacement));
		return scope;
	}
}
