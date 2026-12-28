/*
 * Copyright 2023 Michael Murray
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

package io.almostrealism.code;

import io.almostrealism.expression.Expression;
import io.almostrealism.kernel.KernelStructure;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Fragment;
import io.almostrealism.scope.ReadPositions;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.Variable;
import io.almostrealism.scope.VariableReferenceSupport;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Represents a code statement that can be rendered into target language code.
 * <p>
 * This interface combines {@link Fragment} for code generation and {@link KernelStructure}
 * for kernel-aware processing. Statements are the building blocks of generated code,
 * representing individual executable units such as variable declarations, assignments,
 * function calls, or control flow constructs.
 * </p>
 * <p>
 * Implementations must provide:
 * <ul>
 *   <li>A method to generate the statement text for a target language</li>
 *   <li>A list of variable dependencies for dependency analysis</li>
 *   <li>Simplification support (inherited from KernelStructure)</li>
 * </ul>
 * </p>
 * <p>
 * Every statement also gives an account of what it writes and reads (inherited from
 * {@link VariableReferenceSupport}), so that a {@link io.almostrealism.scope.Scope} learns this
 * by asking each of them rather than by inspecting its kind. The defaults are conservative: a
 * statement that does not say otherwise may write, and may read, any element of any array.
 * Statements whose effects are known override them with a precise answer.
 * </p>
 *
 * <h2>Implementation Examples</h2>
 * <ul>
 *   <li>{@link io.almostrealism.expression.ArrayDeclaration} - array variable declarations</li>
 *   <li>Assignment statements</li>
 *   <li>Control flow statements (if, for, while)</li>
 * </ul>
 *
 * @param <T> the specific statement type (for self-referential simplification)
 * @see Fragment
 * @see KernelStructure
 * @see Variable
 */
public interface Statement<T extends KernelStructure> extends Fragment, KernelStructure<T>, VariableReferenceSupport {
	/**
	 * Generates the statement code for the target language.
	 * <p>
	 * The returned string should be a complete, valid statement in the target
	 * language, including any necessary syntax (e.g., semicolons in C).
	 * </p>
	 *
	 * @param lang the language operations for the target language
	 * @return the statement code as a string
	 */
	String getStatement(LanguageOperations lang);

	/**
	 * Returns the list of variables that this statement depends on.
	 * <p>
	 * This information is used for dependency analysis, ordering statements,
	 * and determining which variables must be defined before this statement
	 * can be executed.
	 * </p>
	 *
	 * @return a list of variable dependencies, may be empty but not null
	 */
	List<Variable<?, ?>> getDependencies();

	/**
	 * {@inheritDoc}
	 *
	 * <p>This default answers {@code true}: a statement that does not account for its writes
	 * may write anything.</p>
	 */
	@Override
	default boolean containsAssignment(ArrayVariable<?> array, long start, long end) {
		return true;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>This default adds the name of every variable the statement
	 * {@link #getDependencies() depends on}: a statement that does not account for its writes
	 * may assign any of the variables it refers to.</p>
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
	 * <p>This default records a read of every position: a statement that does not account for
	 * its reads may read anything.</p>
	 */
	@Override
	default void appendReadPositions(ReadPositions reads) {
		reads.addEverything();
	}

	/**
	 * Adds to {@code arrays} the {@link ArrayVariable} of every local array this statement
	 * declares, so that a {@link io.almostrealism.scope.Scope} can learn which arrays are its own
	 * storage by asking its statements rather than by inspecting their kind.
	 *
	 * <p>This default adds nothing: a statement that does not say otherwise declares no array.</p>
	 *
	 * @param arrays the list to add the declared arrays to
	 */
	default void appendDeclaredArrays(List<ArrayVariable<?>> arrays) { }

	/**
	 * Adds to {@code names} the name of every variable and array this statement declares, so that
	 * a {@link io.almostrealism.scope.Scope} can tell whether two pieces of code written into one
	 * block would declare the same name.
	 *
	 * <p>This default adds the names of the {@link #appendDeclaredArrays(List) declared arrays}.</p>
	 *
	 * @param names the set to add the declared names to
	 */
	default void appendDeclaredNames(Set<String> names) {
		List<ArrayVariable<?>> arrays = new ArrayList<>();
		appendDeclaredArrays(arrays);
		arrays.stream().map(Variable::getName).filter(Objects::nonNull).forEach(names::add);
	}

	/**
	 * Returns whether this statement updates memory with an atomic operation, so that a
	 * compute context can learn whether a program needs the language extensions atomics require
	 * by asking its statements rather than by inspecting their kind.
	 *
	 * <p>This default answers {@code false}: a statement that does not say otherwise performs no
	 * atomic update.</p>
	 *
	 * @return {@code true} if this statement performs an atomic update
	 * @see io.almostrealism.scope.Scope#containsAtomicUpdate()
	 */
	default boolean isAtomicUpdate() { return false; }

	/**
	 * Returns whether this statement calls a function whose body is not part of it, so that a
	 * {@link io.almostrealism.scope.Scope} can learn whether it runs code besides its own content
	 * by asking its statements rather than by inspecting their kind.
	 *
	 * <p>This default answers {@code false}: a statement that does not say otherwise calls
	 * nothing.</p>
	 *
	 * @return {@code true} if this statement is a call
	 * @see io.almostrealism.scope.Scope#isCallingOnlyRequiredScopes()
	 */
	default boolean isCall() { return false; }

	/**
	 * Returns whether this statement is a plain call of {@code scope}: one that runs nothing but
	 * the function generated for {@code scope}, so that what it reads and writes is what
	 * {@code scope} reads and writes.
	 *
	 * <p>This default answers {@code false}: a statement that does not say otherwise is not
	 * a call of any scope.</p>
	 *
	 * @param scope a scope that may be generated as a separate function
	 * @return {@code true} if this statement is a plain call of {@code scope}
	 * @see io.almostrealism.scope.Scope#isRequiredCall(Statement)
	 */
	default boolean isCallOf(Scope<?> scope) { return false; }

	/**
	 * Adds to {@code roots} every {@link Expression} this statement is made of, so that an
	 * analysis of the expressions in a {@link io.almostrealism.scope.Scope} tree can reach them
	 * by asking each statement rather than by inspecting its kind.
	 *
	 * <p>There is no default: an expression a statement left out would be invisible to every such
	 * analysis, so each statement states its expressions, and one made of none adds nothing.</p>
	 *
	 * @param roots the list to add the expressions to
	 * @see io.almostrealism.scope.Scope#appendExpressionRoots(List)
	 * @see io.almostrealism.scope.ScopeExpressionCollector
	 */
	void appendExpressionRoots(List<Expression<?>> roots);

	/**
	 * Returns a copy of this statement with every occurrence of {@code target} within its
	 * expressions replaced by {@code replacement}, mirroring
	 * {@link Expression#replace(Expression, Expression)} at the statement level.
	 *
	 * <p>Like {@link #simplify(io.almostrealism.kernel.KernelStructureContext, int)}, this
	 * returns the statement's own type; a statement with no expressions returns itself
	 * unchanged.</p>
	 *
	 * @param target      the expression to find and replace
	 * @param replacement the expression to substitute for the target
	 * @return a statement of the same type with the substitution applied
	 */
	T replace(Expression target, Expression replacement);

	/**
	 * Returns whether this statement declares a variable holding the value of {@code e}, so
	 * that the statements following it already have a name for that value.
	 *
	 * <p>This default answers {@code false}: a statement that does not say otherwise declares
	 * no such variable.</p>
	 *
	 * @param e the expression whose value is in question
	 * @return {@code true} if this statement declares a variable holding exactly the value of
	 *         {@code e}
	 */
	default boolean isDeclarationOf(Expression<?> e) {
		return false;
	}

	/**
	 * Returns whether {@code e} occurs in the value this statement computes, so that the
	 * statement could obtain that part of its value from a variable holding the value of
	 * {@code e} rather than computing it, as the
	 * {@link io.almostrealism.scope.CommonSubexpressions common sub-expression replacement} of
	 * a scope arranges with {@link #replaceComputed(Expression, Expression)}.
	 *
	 * <p>This default answers {@code false}: a statement that does not say otherwise computes
	 * no value that could be obtained from a variable, and is left as it is.</p>
	 *
	 * @param e the expression in question
	 * @return {@code true} if {@code e} occurs in the value this statement computes
	 */
	default boolean computes(Expression<?> e) {
		return false;
	}

	/**
	 * Returns a copy of this statement in which every occurrence of {@code target} within the
	 * value it {@link #computes(Expression) computes} is replaced by {@code replacement},
	 * typically a reference to a variable holding the value of {@code target}. Unlike
	 * {@link #replace(Expression, Expression)}, which rewrites every expression of the
	 * statement, this leaves the rest of the statement, such as where an assignment stores its
	 * value, as it is.
	 *
	 * <p>This default returns this statement unchanged, since by default a statement computes
	 * nothing that {@link #computes(Expression)} reports.</p>
	 *
	 * @param target      the expression whose occurrences are replaced
	 * @param replacement the expression to substitute for the target
	 * @return this statement if it does not compute {@code target}, otherwise a copy with the
	 *         replacement applied
	 */
	default Statement<?> replaceComputed(Expression<?> target, Expression<?> replacement) {
		return this;
	}

	/**
	 * Returns a scope that does what this statement does in several smaller statements, when the
	 * value it computes contains a floating-point sum of more than
	 * {@link io.almostrealism.scope.ScopeSettings#maxSumTerms} terms.
	 *
	 * <p>This default returns nothing: a statement that does not say otherwise is left as it
	 * is.</p>
	 *
	 * @param name the name of the scope, from which its variables are named
	 * @param <S>  the return type of the scope
	 * @return the scope that takes the place of this statement, or empty if it needs none
	 * @see io.almostrealism.scope.Scope#simplify(io.almostrealism.kernel.KernelStructureContext, int)
	 */
	default <S> Optional<Scope<S>> divideWideSum(String name) {
		return Optional.empty();
	}

	/**
	 * Returns the scopes that take the place of the last of the given statements, from the first
	 * that must be {@link #divideWideSum(String) divided} because it adds too many terms. There is
	 * one for each statement, in order, to run after the statements that are left.
	 *
	 * @param name       the name of the scope the statements belong to, from which the scopes are named
	 * @param statements the statements, in the order they run
	 * @param <S>        the return type of the scopes
	 * @return the scopes for the statements that cannot stay together, usually none
	 */
	static <S> List<Scope<S>> divideWideSums(String name, List<Statement<?>> statements) {
		List<Scope<S>> divided = new ArrayList<>();

		for (int i = 0; i < statements.size(); i++) {
			String part = name + "_s" + i;
			Optional<Scope<S>> replacement = statements.get(i).divideWideSum(part);

			if (replacement.isPresent()) {
				divided.add(replacement.get());
			} else if (!divided.isEmpty()) {
				Scope<S> single = new Scope<>(part);
				single.getStatements().add(statements.get(i));
				divided.add(single);
			}
		}

		return divided;
	}
}
