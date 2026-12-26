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

package io.almostrealism.expression;

import io.almostrealism.sequence.ArrayIndexSequence;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexSequence;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.sequence.KernelSeries;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.LanguageOperations;

import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * A constant {@link Double} expression node that holds a literal floating-point value.
 *
 * <p>Renders to the language-specific representation of the value via
 * {@link io.almostrealism.lang.LanguageOperations#getPrecision()}. The value is
 * also exposed as an {@link java.util.OptionalDouble} and a {@link io.almostrealism.sequence.KernelSeries}
 * with constant periodicity.</p>
 */
public class DoubleConstant extends Constant<Double> {
	/** The literal double value held by this constant. */
	private double value;

	/**
	 * Constructs a constant expression for the given double value.
	 *
	 * @param value the literal floating-point value
	 */
	public DoubleConstant(Double value) {
		super(Double.class);
		this.value = value;
		init();
	}

	@Override
	public String getExpression(LanguageOperations lang) { return lang.getPrecision().stringForDouble(value); }

	/**
	 * Reports whether the value is infinite or not a number.
	 *
	 * @return {@code true} if the value is not finite
	 */
	@Override
	public boolean isNonFiniteLiteral() { return !Double.isFinite(value); }

	/**
	 * Reports the value as an {@code int} when an {@code int} represents it
	 * without loss. This is a value accessor, not a type conversion; the
	 * expression remains {@link Double} typed.
	 *
	 * @return the value as an {@code int}, or empty when conversion would lose information
	 */
	@Override
	public OptionalInt intValue() {
		if ((double) ((int) value) == value) {
			return OptionalInt.of((int) value);
		}

		return OptionalInt.empty();
	}

	/**
	 * Reports the value as a {@code long} when a {@code long} represents it
	 * without loss. This is a value accessor, not a type conversion; the
	 * expression remains {@link Double} typed.
	 *
	 * @return the value as a {@code long}, or empty when conversion would lose information
	 */
	@Override
	public OptionalLong longValue() {
		if ((double) ((long) value) == value) {
			return OptionalLong.of((long) value);
		}

		return OptionalLong.empty();
	}

	@Override
	public OptionalDouble doubleValue() {
		return OptionalDouble.of(value);
	}

	@Override
	public KernelSeries kernelSeries() {
		return KernelSeries.constant(value);
	}

	@Override
	public Number computeValue(IndexValues indexValues) {
		return value;
	}

	@Override
	public IndexSequence sequence(Index index, long len, long limit) {
		return ArrayIndexSequence.of(value, len);
	}

	@Override
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		return OptionalLong.of((long) Math.ceil(value));
	}

	@Override
	public Number evaluate(Number... children) {
		return value;
	}

	@Override
	public Expression minus() {
		if (enableNegationOptimization) {
			return new DoubleConstant(-value);
		}

		return super.minus();
	}

	@Override
	public boolean compare(Expression e) {
		if (!(e instanceof DoubleConstant)) {
			return false;
		}

		return Double.compare(((DoubleConstant) e).value, value) == 0;
	}
}
