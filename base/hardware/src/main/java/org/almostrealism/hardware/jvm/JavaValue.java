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

package org.almostrealism.hardware.jvm;

import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.function.ToLongFunction;

/**
 * One node of an interpreted program: the executable form of an
 * {@link io.almostrealism.expression.Expression}, built once when a scope is delivered and then
 * evaluated for every work item against a {@link JavaFrame}.
 *
 * <p>Every value has a {@link Kind}, the representation it is computed in: a floating point value,
 * a 64-bit integer or a boolean. It can be read in any of the three, with the conversions of the
 * C family of languages the framework's kernels are written in: a floating point value read as an
 * integer is truncated toward zero, and any non-zero value read as a boolean is true. Floating
 * point values are rounded to the precision of the program by whoever produces them (see
 * {@link JavaExpressionCompiler}), so a reader never rounds.</p>
 */
abstract class JavaValue {
	/** The representation a value is computed in. */
	enum Kind {
		/** A floating point number, held as a {@code double} rounded to the program's precision. */
		FP,
		/** An integer, held as a {@code long}. */
		INT,
		/** A boolean. */
		BOOL;

		/**
		 * Returns the kind of value a declared type holds.
		 *
		 * @param name the name being declared or read, for the error message
		 * @param type the type
		 * @return the kind
		 * @throws UnsupportedConstructException for a type no kind holds
		 */
		static Kind of(String name, Class<?> type) {
			if (type == Double.class) return FP;
			if (type == Integer.class || type == Long.class) return INT;
			if (type == Boolean.class) return BOOL;

			throw new UnsupportedConstructException("variable of type " + type, String.valueOf(name));
		}
	}

	/**
	 * Returns the representation this value is computed in.
	 *
	 * @return the kind of this value
	 */
	abstract Kind getKind();

	/**
	 * Evaluates this value as a floating point number.
	 *
	 * @param frame the state of the running work item
	 * @return the value
	 */
	abstract double fp(JavaFrame frame);

	/**
	 * Evaluates this value as an integer, truncating a floating point value toward zero.
	 *
	 * @param frame the state of the running work item
	 * @return the value
	 */
	abstract long integer(JavaFrame frame);

	/**
	 * Evaluates this value as a boolean: true when it is non-zero.
	 *
	 * @param frame the state of the running work item
	 * @return the value
	 */
	abstract boolean bool(JavaFrame frame);

	/**
	 * Returns the arithmetic negation of this value, of the same kind.
	 *
	 * @return the negated value
	 */
	JavaValue negate() {
		if (getKind() == Kind.FP) {
			return fp(f -> -fp(f));
		}

		return integer(f -> -integer(f));
	}

	/**
	 * Returns the logical negation of this value.
	 *
	 * @return the negated value
	 */
	JavaValue not() {
		return bool(f -> !bool(f));
	}

	/**
	 * Returns the absolute value of this value, of the same kind.
	 *
	 * @return the absolute value
	 */
	JavaValue abs() {
		if (getKind() == Kind.FP) {
			return fp(f -> Math.abs(fp(f)));
		}

		return integer(f -> Math.abs(integer(f)));
	}

	/**
	 * Creates a floating point value.
	 *
	 * @param function computes the value, already rounded to the program's precision
	 * @return the value
	 */
	static JavaValue fp(ToDoubleFunction<JavaFrame> function) {
		return new Fp(function);
	}

	/**
	 * Creates an integer value.
	 *
	 * @param function computes the value
	 * @return the value
	 */
	static JavaValue integer(ToLongFunction<JavaFrame> function) {
		return new Int(function);
	}

	/**
	 * Creates a boolean value.
	 *
	 * @param function computes the value
	 * @return the value
	 */
	static JavaValue bool(Predicate<JavaFrame> function) {
		return new Bool(function);
	}

	/** A value computed as a floating point number. */
	private static final class Fp extends JavaValue {
		/** Computes the value. */
		private final ToDoubleFunction<JavaFrame> function;

		/**
		 * Creates the value.
		 *
		 * @param function computes the value
		 */
		Fp(ToDoubleFunction<JavaFrame> function) { this.function = function; }

		@Override
		Kind getKind() { return Kind.FP; }

		@Override
		double fp(JavaFrame frame) { return function.applyAsDouble(frame); }

		@Override
		long integer(JavaFrame frame) { return (long) function.applyAsDouble(frame); }

		@Override
		boolean bool(JavaFrame frame) { return function.applyAsDouble(frame) != 0.0; }
	}

	/** A value computed as an integer. */
	private static final class Int extends JavaValue {
		/** Computes the value. */
		private final ToLongFunction<JavaFrame> function;

		/**
		 * Creates the value.
		 *
		 * @param function computes the value
		 */
		Int(ToLongFunction<JavaFrame> function) { this.function = function; }

		@Override
		Kind getKind() { return Kind.INT; }

		@Override
		double fp(JavaFrame frame) { return function.applyAsLong(frame); }

		@Override
		long integer(JavaFrame frame) { return function.applyAsLong(frame); }

		@Override
		boolean bool(JavaFrame frame) { return function.applyAsLong(frame) != 0; }
	}

	/** A value computed as a boolean. */
	private static final class Bool extends JavaValue {
		/** Computes the value. */
		private final Predicate<JavaFrame> function;

		/**
		 * Creates the value.
		 *
		 * @param function computes the value
		 */
		Bool(Predicate<JavaFrame> function) { this.function = function; }

		@Override
		Kind getKind() { return Kind.BOOL; }

		@Override
		double fp(JavaFrame frame) { return function.test(frame) ? 1.0 : 0.0; }

		@Override
		long integer(JavaFrame frame) { return function.test(frame) ? 1 : 0; }

		@Override
		boolean bool(JavaFrame frame) { return function.test(frame); }
	}
}
