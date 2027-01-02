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

import java.util.List;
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
 * <h2>Simplification</h2>
 * <p>
 * A statement {@link #simplify(io.almostrealism.kernel.KernelStructureContext, int) simplifies}
 * into what does the same thing more simply: usually a statement, often of its own kind, but it
 * may be a {@link io.almostrealism.scope.Scope} when what it does is better done by several
 * statements, or by a loop, than by one. The type {@code T} says which of these a statement can
 * become. Whichever it returns is already simplified, contents included, and is not simplified
 * again. A scope that simplifies its statements places a scope one of them became where the
 * statement was, among the code that runs before and after it, the same way for every kind of
 * statement (see {@link io.almostrealism.scope.Scope#simplify(io.almostrealism.kernel.KernelStructureContext, int)}).
 * Every name such a scope introduces into the kernel is unique, as function names are
 * ({@link OperationAdapter#functionName(Class)}).
 * </p>
 *
 * <h2>Implementation Examples</h2>
 * <ul>
 *   <li>{@link io.almostrealism.expression.ArrayDeclaration} - array variable declarations</li>
 *   <li>Assignment statements</li>
 *   <li>Control flow statements (if, for, while)</li>
 * </ul>
 *
 * @param <T> the type of what this statement simplifies into: its own type, for a statement that
 *            always simplifies into a statement of its kind, or a type that also admits a
 *            {@link io.almostrealism.scope.Scope}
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
	 * Returns whether any expression of this statement
	 * {@link Expression#containsNonFiniteLiteral() contains a non-finite literal}, so that a
	 * compute context can learn whether a program must be compiled without the assumption of
	 * finite math by asking its statements rather than by inspecting their kind.
	 *
	 * <p>This default answers {@code true}: a statement that does not account for its
	 * expressions may hold such a literal, and compiling it with finite math would silently
	 * replace that literal with an arbitrary value.</p>
	 *
	 * @return {@code true} if this statement may contain a non-finite literal
	 * @see io.almostrealism.scope.Scope#containsNonFiniteLiteral()
	 */
	default boolean containsNonFiniteLiteral() { return true; }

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
	 * <p>The copy is a statement of the same kind, and a statement with no expressions returns
	 * itself unchanged. It is declared as {@code T}, the type of what this statement
	 * {@link #simplify(io.almostrealism.kernel.KernelStructureContext, int) simplifies} into,
	 * which admits a statement of its own kind.</p>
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
}
