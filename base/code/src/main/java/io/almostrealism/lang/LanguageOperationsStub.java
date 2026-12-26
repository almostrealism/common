/*
 * Copyright 2024 Michael Murray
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
import io.almostrealism.scope.Method;

/**
 * A minimal stub implementation of {@link LanguageOperations} for use in tests and
 * other contexts where a full language backend is not required.
 *
 * <p>Returns simple, human-readable expressions for all operations (e.g., {@code pow(a, b)},
 * {@code min(a, b)}) and uses the Unicode pi character ({@code \u03C0}) for {@link #pi()}.
 * Variable offsets are not supported ({@link #isVariableOffsetSupported()} returns
 * {@code false}) and the precision is {@link io.almostrealism.code.Precision#FP64} unless
 * another is given.</p>
 */
public class LanguageOperationsStub implements LanguageOperations {
	/** The precision of floating point values. */
	private final Precision precision;

	/** Creates a stub whose precision is {@link Precision#FP64}. */
	public LanguageOperationsStub() {
		this(Precision.FP64);
	}

	/**
	 * Creates a stub with the given precision.
	 *
	 * @param precision the precision of floating point values
	 */
	public LanguageOperationsStub(Precision precision) {
		this.precision = precision;
	}

	@Override
	public Precision getPrecision() { return precision; }

	@Override
	public String pi() {
		// Unicode for pi
		return "\u03C0";
	}

	@Override
	public String pow(String a, String b) {
		return "pow(" + a + ", " + b + ")";
	}

	/** {@inheritDoc} Returns {@code ldexp(exp2(fraction), (int) (whole))}. */
	@Override
	public String powerOfTwo(String fraction, String whole) {
		return "ldexp(exp2(" + fraction + "), (int) (" + whole + "))";
	}

	@Override
	public String min(String a, String b) {
		return "min(" + a + ", " + b + ")";
	}

	@Override
	public String max(String a, String b) {
		return "max(" + a + ", " + b + ")";
	}

	@Override
	public String abs(String value) {
		return "abs(" + value + ")";
	}

	@Override
	public String kernelIndex(int index) {
		return "kernel" + index;
	}

	/**
	 * {@inheritDoc} Returns {@code lane}.
	 *
	 * <p>This language renders {@link io.almostrealism.expression.Expression#signature()
	 * signatures}, which are taken of every expression, including those of kernels that assign
	 * several lanes to a work item, so it names the lane rather than refusing it.</p>
	 */
	@Override
	public String laneIndex() {
		return "lane";
	}

	/** {@inheritDoc} Returns {@code laneSum(value)}, for the same reason as {@link #laneIndex()}. */
	@Override
	public String laneSum(String value) {
		return "laneSum(" + value + ")";
	}

	@Override
	public String declaration(Class type, String destination, String expression, String arrayLength) {
		if (type == null) {
			return assignment(destination, expression);
		} else if (arrayLength != null) {
			if (expression != null) {
				throw new UnsupportedOperationException();
			}

			return nameForType(type) + " " + destination + "[" + arrayLength + "]";
		} else {
			return nameForType(type) + " " + destination + " = " + expression;
		}
	}

	@Override
	public String assignment(String destination, String expression) {
		return destination + " = " + expression;
	}

	@Override
	public String annotationForPhysicalScope(Accessibility access, PhysicalScope scope) {
		return "none";
	}

	@Override
	public String nameForType(Class<?> type) {
		return type == null ? "null" : type.getSimpleName();
	}

	@Override
	public String renderMethod(Method<?> method) {
		return method.getSimpleExpression(this);
	}

	@Override
	public boolean isVariableOffsetSupported() {
		return false;
	}
}
