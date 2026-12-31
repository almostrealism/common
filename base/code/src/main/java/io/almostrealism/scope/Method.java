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

package io.almostrealism.scope;

import io.almostrealism.code.Statement;
import io.almostrealism.expression.Expression;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.uml.Nameable;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A {@link Method} is included in a {@link Scope} to indicate that a function should
 * be called in whatever language that the {@link Scope} is being exported to.
 *
 * <p>A {@code Method} is both an {@link Expression} (so it can appear as a sub-expression
 * in larger expression trees) and a {@link Statement} (so it can be emitted as a standalone
 * function-call statement). The optional {@link #getMember() member} field allows object- or
 * struct-qualified calls of the form {@code member.name(args)}.</p>
 *
 * @param <T> the return type of the method call
 */
public class Method<T> extends Expression<T> implements Statement<Expression<?>>, Nameable {
	/** The object or struct on which this method is called, or {@code null} for free functions. */
	private String member, name;

	/**
	 * Optional substitutions that replace specific {@link ArrayVariable} names before
	 * rendering the argument list, used to remap kernel array parameters.
	 */
	private Map<String, String> arrayVariableReplacements;

	/**
	 * Creates a {@link Method} with {@link String} return type and no member qualifier.
	 *
	 * @param name      the function name
	 * @param arguments the argument list
	 */
	public Method(String name, List<Expression<?>> arguments) {
		this((Class<T>) String.class, name, arguments);
	}

	/**
	 * Creates a {@link Method} with an explicit return type and no member qualifier.
	 *
	 * @param type      the return type of the method
	 * @param name      the function name
	 * @param arguments the argument list
	 */
	public Method(Class<T> type, String name, List<Expression<?>> arguments) {
		this(type, null, name, arguments);
	}

	/**
	 * Creates a {@link Method} with {@link String} return type and a member qualifier.
	 *
	 * @param member    the object or struct name
	 * @param name      the function name
	 * @param arguments the argument list
	 */
	public Method(String member, String name, List<Expression<?>> arguments) {
		this((Class<T>) String.class, member, name, arguments);
	}

	/**
	 * Creates a {@link Method} with an explicit return type, member qualifier, and argument list.
	 *
	 * @param type      the return type of the method
	 * @param member    the object or struct name, or {@code null} for free functions
	 * @param name      the function name
	 * @param arguments the argument list
	 */
	public Method(Class<T> type, String member, String name, List<Expression<?>> arguments) {
		super(type, arguments.toArray(new Expression[0]));
		this.member = member;
		this.name = name;
	}

	/**
	 * Creates a {@link Method} with {@link String} return type, no member qualifier, and
	 * vararg arguments.
	 *
	 * @param name the function name
	 * @param v    the arguments
	 */
	public Method(String name, Expression<?>... v) {
		this((Class<T>) String.class, name, v);
	}

	/**
	 * Creates a {@link Method} with an explicit return type, no member qualifier, and
	 * vararg arguments.
	 *
	 * @param type the return type of the method
	 * @param name the function name
	 * @param v    the arguments
	 */
	public Method(Class<T> type, String name, Expression<?>... v) {
		this(type, null, name, v);
	}

	/**
	 * Creates a {@link Method} with {@link String} return type, a member qualifier, and
	 * vararg arguments.
	 *
	 * @param member the object or struct name
	 * @param name   the function name
	 * @param v      the arguments
	 */
	public Method(String member, String name, Expression<?>... v) {
		this((Class<T>) String.class, member, name, v);
	}

	/**
	 * Creates a {@link Method} with an explicit return type, member qualifier, and vararg arguments.
	 *
	 * @param type   the return type of the method
	 * @param member the object or struct name, or {@code null} for free functions
	 * @param name   the function name
	 * @param v      the arguments
	 */
	public Method(Class<T> type, String member, String name, Expression<?>... v) {
		this(type, member, name, Arrays.asList(v));
	}

	/**
	 * Registers a substitution that replaces the name of {@code methodArg} with the name
	 * of {@code replacement} when rendering this method's argument list.
	 *
	 * @param methodArg   the array variable whose name should be replaced
	 * @param replacement the array variable providing the replacement name
	 */
	public void setArgument(ArrayVariable<?> methodArg, ArrayVariable<?> replacement) {
		setArgument(methodArg.getName(), replacement.getName());
	}

	/**
	 * Registers a name substitution for an argument position.
	 *
	 * @param methodArg   the original argument name
	 * @param replacement the replacement name to emit in generated code
	 */
	protected void setArgument(String methodArg, String replacement) {
		if (arrayVariableReplacements == null) {
			arrayVariableReplacements = new HashMap<>();
		}

		arrayVariableReplacements.put(methodArg, replacement);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Renders a call expression of the form {@code name(args)} or
	 * {@code member.name(args)} depending on whether a member qualifier is set.</p>
	 */
	@Override
	public String getExpression(LanguageOperations lang) {
		if (getMember() == null) {
			return getName() + "(" + toString(lang, getArguments()) + ")";
		} else {
			return getMember() + "." + getName() + "(" + toString(lang, getArguments()) + ")";
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Delegates to {@link #getExpression(LanguageOperations)} — the statement form
	 * of a method call is the same as its expression form.</p>
	 */
	@Override
	public String getStatement(LanguageOperations lang) { return getExpression(lang); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Always {@code true}: a call runs a function whose body is not part of this expression,
	 * so what it writes cannot be read off the call, and it may write anything.</p>
	 */
	@Override
	public boolean containsAssignment(ArrayVariable<?> array, long start, long end) {
		return true;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The names of the variables the call refers to, as for any other {@link Expression}. The
	 * function it calls may change other values as well, which
	 * {@link #containsAssignment(ArrayVariable, long, long)} accounts for.</p>
	 *
	 * <p>This override is required even though it only defers to {@link Expression}: a method
	 * inherits conflicting defaults of it from
	 * {@link io.almostrealism.expression.ExpressionReferences} and {@link Statement}, and must
	 * choose one.</p>
	 */
	@Override
	public void appendAssignedNames(Set<String> names) {
		super.appendAssignedNames(names);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Every position: like what it writes ({@link #containsAssignment(ArrayVariable, long, long)}),
	 * what the called function reads cannot be read off the call, whose arguments are only part of
	 * it. A scope that calls only its required scopes accounts for their reads through
	 * {@link Scope#isRequiredCall(Statement)}, not through the call itself.</p>
	 */
	@Override
	public void appendReadPositions(ReadPositions reads) {
		reads.addEverything();
	}

	/** {@inheritDoc} A call is as wide as its return type, whatever its arguments are. */
	@Override
	protected boolean computeWide() { return isLong(); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Always {@code true}: a method runs the body of the function it names.</p>
	 */
	@Override
	public boolean isCall() { return true; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>The call itself, whose arguments are its children.</p>
	 */
	@Override
	public void appendExpressionRoots(List<Expression<?>> roots) {
		roots.add(this);
	}

	/** {@inheritDoc} */
	@Override
	public void setName(String n) { this.name = n; }

	/** {@inheritDoc} */
	@Override
	public String getName() { return name; }

	/**
	 * Sets the member qualifier for this method call.
	 *
	 * @param m the object or struct name; {@code null} produces a free-function call
	 */
	public void setMember(String m) { this.member = m; }

	/**
	 * Returns the member qualifier for this method call, or {@code null} for free functions.
	 *
	 * @return the member qualifier, or {@code null}
	 */
	public String getMember() { return this.member; }

	/**
	 * Returns the list of arguments passed to this method call.
	 *
	 * <p>The arguments are the {@link #getChildren() children} of this expression, fixed when
	 * it is constructed: changing the list given to the constructor afterwards does not change
	 * the call, so its rendering, its equality and its cached depth, size and hash always
	 * describe the same arguments.</p>
	 *
	 * @return the unmodifiable argument list
	 */
	public List<Expression<?>> getArguments() { return getChildren(); }

	/**
	 * Returns whether this method is a plain call of {@code scope}, as {@link Scope#call(Expression[])}
	 * makes it when given no further parameters: a call, by name and with no member, of the function
	 * generated for {@code scope}, whose arguments are exactly references to the argument variables of
	 * {@code scope}, in order, none of them renamed. The function such a call runs reads and writes
	 * nothing but what {@code scope} itself reads and writes, so the call can be analyzed through it.
	 *
	 * @param scope a scope that may be generated as a separate function
	 * @return true if this method is a plain call of {@code scope}
	 */
	@Override
	public boolean isCallOf(Scope<?> scope) {
		if (getMember() != null || arrayVariableReplacements != null || !Objects.equals(getName(), scope.getName())) {
			return false;
		}

		List<? extends ArrayVariable<?>> parameters = scope.getArgumentVariables();
		List<Expression<?>> arguments = getArguments();
		if (arguments.size() != parameters.size()) return false;

		for (int i = 0; i < arguments.size(); i++) {
			if (!arguments.get(i).isReferenceTo(parameters.get(i))) return false;
		}

		return true;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Returns a new {@link Method} with the same type, member, and name but with
	 * the provided child expressions as arguments. Any array variable replacements
	 * are copied to the new instance.</p>
	 */
	@Override
	public Expression<T> recreate(List<Expression<?>> children) {
		Method m = new Method<>(getType(), getMember(), getName(), children);
		if (arrayVariableReplacements != null) {
			arrayVariableReplacements.forEach(m::setArgument);
		}
		return m;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Two {@link Method} expressions are equal when they have the same result type, name,
	 * member qualifier, and argument list.</p>
	 */
	@Override
	public boolean compare(Expression e) {
		return isSameOperation(e) &&
				((Method) e).getArguments().equals(getArguments());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Calls with the same arguments are the same term only if they invoke the same
	 * function on the same member, if any.</p>
	 */
	@Override
	protected boolean compareAttributes(Expression<?> other) {
		Method<?> m = (Method<?>) other;
		return Objects.equals(m.getName(), getName()) && Objects.equals(m.getMember(), getMember());
	}

	/**
	 * Renders the given argument list to a comma-separated string using the supplied
	 * {@link LanguageOperations}.
	 *
	 * @param lang      the language backend used for expression rendering
	 * @param arguments the arguments to render
	 * @return a comma-separated string of the rendered argument expressions
	 */
	protected static String toString(LanguageOperations lang, List<Expression<?>> arguments) {
		StringBuilder buf = new StringBuilder();

		for (int i = 0; i < arguments.size(); i++) {
			Expression<?> v = arguments.get(i);
			buf.append(v.getExpression(lang));

			if (i < (arguments.size() - 1)) {
				buf.append(", ");
			}
		}

		return buf.toString();
	}
}
