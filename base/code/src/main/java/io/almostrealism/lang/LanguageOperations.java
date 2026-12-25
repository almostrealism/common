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

package io.almostrealism.lang;

import io.almostrealism.code.Accessibility;
import io.almostrealism.code.Precision;
import io.almostrealism.compute.PhysicalScope;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Method;

/**
 * The interface that all target language backends must implement to participate in
 * code generation.
 *
 * <p>Defines the vocabulary of primitive operations needed to generate valid code for a
 * given language (C, OpenCL, Metal, etc.): arithmetic functions, variable declarations,
 * assignments, and kernel index access.</p>
 */
public interface LanguageOperations {

	/**
	 * Returns the floating-point precision setting active for this language backend.
	 *
	 * @return the current {@link Precision}
	 */
	Precision getPrecision();

	/**
	 * Returns {@code true} if this backend uses 64-bit integers ({@link Precision#FP64}).
	 *
	 * @return {@code true} for 64-bit integer mode
	 */
	default boolean isInt64() {
		return getPrecision() == Precision.FP64;
	}

	/**
	 * Formats a long value as a string literal appropriate for this language backend.
	 *
	 * @param value the long value to format
	 * @return the language-specific literal string
	 */
	default String stringForLong(long value) {
		if (isInt64()) {
			return Precision.FP64.stringForLong(value);
		}

		return getPrecision().stringForLong(value);
	}

	/**
	 * Formats a floating-point value as a literal appropriate for this language backend.
	 *
	 * <p>A finite value is formatted by the {@link #getPrecision() precision}. A non-finite
	 * value is rendered as the IEEE-754 division that yields it: a signed one over zero for
	 * an infinity and zero over zero for not-a-number, which every target language evaluates
	 * to that value and none of them has a shared literal for. It is never replaced by a
	 * finite stand-in, which would silently change the result of every operation that reads
	 * it. A compiler that assumes finite math folds this division like any other non-finite
	 * operand, so a program that {@link io.almostrealism.expression.Expression#containsNonFiniteLiteral() contains one}
	 * must be compiled without that assumption by the backend that compiles it.</p>
	 *
	 * @param value the value to format
	 * @return the language-specific literal string
	 */
	default String stringForDouble(double value) {
		Precision precision = getPrecision();
		if (Double.isFinite(value)) return precision.stringForDouble(value);

		double numerator = Double.isNaN(value) ? 0.0 : Math.signum(value);
		return "(" + precision.stringForDouble(numerator) + " / " + precision.stringForDouble(0.0) + ")";
	}

	/**
	 * Formats a boolean value as a literal appropriate for this language backend.
	 *
	 * <p>The default is {@code true} or {@code false}. A backend that represents booleans
	 * as integers overrides this to render the integer literal instead.</p>
	 *
	 * @param value the boolean value to format
	 * @return the language-specific literal string
	 */
	default String stringForBoolean(boolean value) {
		return String.valueOf(value);
	}

	/**
	 * Returns the language-specific literal or constant for the mathematical constant pi.
	 *
	 * @return a string expression for pi
	 */
	String pi();

	/**
	 * Returns a language-specific power expression ({@code a^b}).
	 *
	 * @param a the base expression string
	 * @param b the exponent expression string
	 * @return the rendered power expression
	 */
	String pow(String a, String b);

	/**
	 * Returns a language-specific expression for two raised to the power {@code fraction + whole},
	 * where {@code whole} is an integer value, that is exact whenever {@code fraction} is zero.
	 *
	 * <p>A general power function, in particular a fast-math one, need not return an exact power
	 * of two, and {@link #pow(String, String)} receives only rendered text, from which it cannot
	 * tell the integer part of its exponent. An implementation therefore scales by {@code whole}
	 * with an exact operation (such as {@code ldexp}) and applies only {@code fraction} through an
	 * approximate function. The decomposition of the exponent into the two parts is made by the
	 * expression tree, not here.</p>
	 *
	 * @param fraction the fractional part of the exponent, an expression string
	 * @param whole    the integer part of the exponent, an expression string with an integer value
	 * @return the rendered power of two
	 * @see io.almostrealism.expression.PowerOfTwo
	 */
	String powerOfTwo(String fraction, String whole);

	/**
	 * Returns an expression for the integer modulo {@code a mod b} that is
	 * guaranteed to produce a non-negative result even when {@code a} is
	 * negative. The default implementation emits {@code ((a % b) + b) % b}
	 * because C, OpenCL, and Metal all follow C99 semantics where {@code %}
	 * preserves the sign of the dividend.
	 *
	 * @param a the dividend expression
	 * @param b the divisor expression
	 * @return a language-appropriate non-negative modulo expression
	 */
	default String floorMod(String a, String b) {
		return "((" + a + " % " + b + ") + " + b + ") % " + b;
	}

	/**
	 * Returns a language-specific minimum expression.
	 *
	 * @param a the first operand expression string
	 * @param b the second operand expression string
	 * @return the rendered minimum expression
	 */
	String min(String a, String b);

	/**
	 * Returns a language-specific maximum expression.
	 *
	 * @param a the first operand expression string
	 * @param b the second operand expression string
	 * @return the rendered maximum expression
	 */
	String max(String a, String b);

	/**
	 * Returns a language-specific greater-than comparison. The default renders the
	 * C-family infix operator {@code a > b}, or {@code a >= b} when {@code orEqual}.
	 *
	 * @param a       the left operand expression string
	 * @param b       the right operand expression string
	 * @param orEqual {@code true} for greater-than-or-equal, {@code false} for strict
	 * @return the rendered comparison expression
	 */
	default String greaterThan(String a, String b, boolean orEqual) {
		return a + (orEqual ? " >= " : " > ") + b;
	}

	/**
	 * Returns a language-specific less-than comparison. The default renders the
	 * C-family infix operator {@code a < b}, or {@code a <= b} when {@code orEqual}.
	 *
	 * @param a       the left operand expression string
	 * @param b       the right operand expression string
	 * @param orEqual {@code true} for less-than-or-equal, {@code false} for strict
	 * @return the rendered comparison expression
	 */
	default String lessThan(String a, String b, boolean orEqual) {
		return a + (orEqual ? " <= " : " < ") + b;
	}

	/**
	 * Returns a language-specific absolute-value expression.
	 *
	 * @param value the operand expression string
	 * @return the rendered absolute-value expression
	 */
	String abs(String value);

	/**
	 * Returns the language-specific kernel index variable for the given axis.
	 *
	 * @param axis the kernel dimension axis (0-based)
	 * @return the kernel index expression string
	 */
	String kernelIndex(int axis);

	/**
	 * Returns the variable holding the lane that is executing, within its work item, in a kernel
	 * that assigns several lanes to each work item (see
	 * {@link io.almostrealism.scope.Scope#getLaneCount()}). The lanes of a work item run its code
	 * together, and the lane distinguishes them, from zero up to but excluding the lane count.
	 *
	 * <p>The default refuses: a language whose kernels never assign lanes to a work item is never
	 * asked to render one.</p>
	 *
	 * @return the lane variable
	 * @throws UnsupportedOperationException if kernels in this language have no lanes
	 */
	default String laneIndex() {
		throw new UnsupportedOperationException(getClass().getSimpleName() + " kernels have no lanes");
	}

	/**
	 * Returns the sum of {@code value} over every lane of the work item that is executing, the
	 * same total being received by each of those lanes, in a kernel that assigns several lanes to
	 * each work item (see {@link io.almostrealism.scope.Scope#getLaneCount()}).
	 *
	 * <p>The default refuses: a language whose kernels never assign lanes to a work item is never
	 * asked to render one.</p>
	 *
	 * @param value the rendered value each lane contributes
	 * @return the rendered sum across the lanes
	 * @throws UnsupportedOperationException if kernels in this language have no lanes
	 */
	default String laneSum(String value) {
		throw new UnsupportedOperationException(getClass().getSimpleName() + " kernels have no lanes");
	}

	/**
	 * Returns a variable declaration string without an array length (scalar declaration).
	 *
	 * @param type        the Java type to declare
	 * @param destination the variable name
	 * @param expression  the initialisation expression, or {@code null}
	 * @return the declaration statement
	 */
	default String declaration(Class type, String destination, String expression) {
		return declaration(type, destination, expression, null);
	}

	/**
	 * Returns a variable declaration string, optionally with an array length suffix.
	 *
	 * @param type        the Java type to declare
	 * @param destination the variable name
	 * @param expression  the initialisation expression, or {@code null}
	 * @param arrayLength the array length expression, or {@code null} for a scalar
	 * @return the declaration statement
	 */
	String declaration(Class type, String destination, String expression, String arrayLength);

	/**
	 * Returns an assignment statement string.
	 *
	 * @param destination the lvalue expression string
	 * @param expression  the rvalue expression string
	 * @return the assignment statement
	 */
	String assignment(String destination, String expression);

	/**
	 * Returns a statement that adds {@code value} to the element {@code destination} as one
	 * indivisible update, so that kernel threads accumulating into the same element concurrently
	 * all contribute and none of their additions is lost (see
	 * {@link io.almostrealism.code.AtomicAccumulation}).
	 *
	 * <p>The order in which concurrent additions land is not defined. The accumulated value is
	 * therefore exact only when every partial sum is exactly representable at the precision of the
	 * destination; otherwise it agrees with an ordered sum to within floating-point rounding.</p>
	 *
	 * <p>The default refuses: a language that cannot express an indivisible update of a
	 * floating-point element at its precision must not be asked to render one, rather than
	 * silently rendering a plain read-modify-write that would lose colliding updates.</p>
	 *
	 * @param destination the rendered element to accumulate into, an addressable element of an
	 *                    array in device or host memory
	 * @param value       the rendered value to add
	 * @return the accumulation statement, without a statement terminator
	 * @throws UnsupportedOperationException if this language cannot render an atomic accumulation
	 *         at its precision
	 */
	default String atomicAccumulation(String destination, String value) {
		throw new UnsupportedOperationException(getClass().getSimpleName() +
				" cannot render an atomic accumulation at " + getPrecision());
	}

	/**
	 * Returns the annotation or keyword required for a variable with the given physical scope.
	 *
	 * @param access the accessibility level
	 * @param scope  the physical memory scope
	 * @return the scope annotation string
	 */
	String annotationForPhysicalScope(Accessibility access, PhysicalScope scope);

	/**
	 * Returns the language-specific type name for the given Java type.
	 *
	 * @param type the Java type
	 * @return the target language type name
	 */
	String nameForType(Class<?> type);

	/**
	 * Renders a {@link Method} call to a string.
	 *
	 * @param method the method call to render
	 * @return the rendered method-call expression
	 */
	String renderMethod(Method<?> method);

	/**
	 * Returns the name of the size variable associated with the given array variable.
	 *
	 * @param v the array variable
	 * @return the size variable name (default: {@code variableName + "Size"})
	 */
	default String getVariableSizeName(ArrayVariable v) {
		return v.getName() + "Size";
	}

	/**
	 * Renders a reference to the element at a position of the named array.
	 *
	 * @param name     the name of the array
	 * @param position the rendered position expression
	 * @return the dereferencing expression (default: {@code name[position]})
	 */
	default String dereference(String name, String position) {
		return name + "[" + position + "]";
	}

	/**
	 * Returns {@code true} if this backend supports offset-based array access
	 * (i.e. the generated code can apply a base offset to an array pointer).
	 *
	 * @return {@code true} if variable offsets are supported
	 */
	default boolean isVariableOffsetSupported() {
		return true;
	}

	/**
	 * Returns the statement terminator string (e.g. {@code ";"} for C-family languages,
	 * or {@code ""} if statements do not require a terminator in this backend).
	 *
	 * @return the statement terminator string
	 */
	default String getStatementTerminator() {
		return "";
	}

	/**
	 * Returns the keyword that terminates execution of the current kernel or function
	 * (e.g. {@code return} for C-family languages).
	 *
	 * @return the termination keyword
	 */
	default String getReturnKeyword() {
		return "return";
	}
}
