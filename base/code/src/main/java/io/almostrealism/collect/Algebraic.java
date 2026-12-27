/*
 * Copyright 2024 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.almostrealism.collect;

import io.almostrealism.relation.Computable;

import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Represents a data structure, system, or process that adheres to the rules of
 * linear algebra. Types implementing this interface can be interpreted as
 * transformations in a vector space, enabling algebraic optimizations during
 * computation graph construction.
 *
 * <p>This interface provides methods to classify and identify special transformation
 * types that can be optimized during code generation and execution:
 * <ul>
 *   <li><b>Zero transformations</b> - Operations that always produce zero vectors,
 *       allowing entire computation branches to be eliminated</li>
 *   <li><b>Identity transformations</b> - Operations that leave input unchanged,
 *       enabling pass-through optimizations</li>
 *   <li><b>Diagonal transformations</b> - Operations that scale vector components
 *       independently, enabling element-wise optimizations</li>
 * </ul>
 *
 * <h2>Usage Patterns</h2>
 *
 * <p>The static utility methods allow safe type checking and method invocation
 * on arbitrary objects:
 * <pre>{@code
 * // Check if a producer represents zero multiplication
 * if (Algebraic.isZero(producer)) {
 *     return zeros(shape);  // Short-circuit the computation
 * }
 *
 * // Check if a matrix is an identity transformation
 * if (Algebraic.isIdentity(vectorWidth, matrix)) {
 *     return input;  // Skip the matrix multiplication
 * }
 *
 * // Get the scalar for diagonal matrices
 * Optional<Computable> scalar = Algebraic.getDiagonalScalar(width, matrix);
 * if (scalar.isPresent()) {
 *     return multiply(input, scalar.get());  // Use scalar multiplication
 * }
 * }</pre>
 *
 * <h2>Implementation Notes</h2>
 *
 * <p>Classes implementing this interface should override the default methods
 * when the transformation type can be determined. The default implementations
 * return conservative values (false for boolean checks, empty for optionals).
 *
 * <p>This interface is commonly implemented alongside {@link IndexSet} in
 * {@link TraversableExpression} to provide both algebraic classification
 * and index-based traversal capabilities.
 *
 * @see Computable
 * @see TraversableExpression
 * @author Michael Murray
 */
public interface Algebraic extends Computable {
	/**
	 * Checks if this {@link Algebraic} represents an annihilating (zero)
	 * transformation. An annihilating transformation always produces a zero
	 * vector regardless of input, making it equivalent to multiplication by
	 * a zero matrix.
	 *
	 * <p>When this method returns {@code true}, computations involving this
	 * transformation can be optimized by short-circuiting to produce zeros
	 * directly, eliminating unnecessary computation.
	 *
	 * @return {@code true} if this transformation always produces zeros;
	 *         {@code false} otherwise or if the property cannot be determined
	 */
	default boolean isZero() {
		return false;
	}

	/**
	 * Checks if this {@link Algebraic} represents an identity transformation
	 * on vectors of the specified size. An identity transformation leaves the
	 * input vector unaltered, equivalent to multiplication by an identity matrix
	 * (a matrix with 1s on the diagonal and 0s elsewhere).
	 *
	 * <p>When this method returns {@code true}, the transformation can be
	 * eliminated entirely from the computation graph since the output equals
	 * the input.
	 *
	 * @param width the dimension of the vector space on which the transformation
	 *              operates; used to verify the transformation is identity for
	 *              vectors of this specific size
	 * @return {@code true} if this transformation is the identity for the
	 *         given width; {@code false} otherwise or if undetermined
	 */
	default boolean isIdentity(int width) {
		return false;
	}

	/**
	 * Checks if this {@link Algebraic} represents a diagonal transformation on
	 * vectors of the specified size. A diagonal transformation scales each
	 * component of the input vector independently (possibly by the same factor),
	 * equivalent to multiplication by a diagonal matrix.
	 *
	 * <p>This method returns {@code true} if either:
	 * <ul>
	 *   <li>The transformation is an identity (scaling by 1)</li>
	 *   <li>A diagonal scalar factor can be retrieved via {@link #getDiagonalScalar(int)}</li>
	 * </ul>
	 *
	 * <p>Diagonal transformations enable optimized element-wise operations
	 * instead of full matrix multiplications.
	 *
	 * @param width the dimension of the vector space on which the transformation
	 *              operates
	 * @return {@code true} if this transformation is diagonal for the given width;
	 *         {@code false} otherwise or if undetermined
	 * @see #getDiagonalScalar(int)
	 */
	default boolean isDiagonal(int width) {
		return isIdentity(width) || getDiagonalScalar(width).isPresent();
	}

	/**
	 * Retrieves the scalar factor if this {@link Algebraic} represents a uniform
	 * diagonal (scalar) transformation on vectors of the specified size. A uniform
	 * diagonal transformation scales all components of the input vector by the
	 * same constant factor.
	 *
	 * <p>When present, the returned {@link Computable} represents the scalar
	 * multiplier. This enables optimization of matrix-vector multiplication
	 * to simple scalar multiplication when the matrix is a scalar multiple
	 * of the identity matrix.
	 *
	 * <p>Note: This method does not return a value for identity transformations
	 * (scaling by 1); use {@link #isIdentity(int)} to check for that case.
	 *
	 * @param width the dimension of the vector space on which the transformation
	 *              operates
	 * @return an {@link Optional} containing the scalar factor {@link Computable}
	 *         if this is a uniform diagonal transformation; {@link Optional#empty()}
	 *         if the transformation is not a uniform diagonal or cannot be determined
	 * @see #isDiagonal(int)
	 */
	default Optional<Computable> getDiagonalScalar(int width) {
		return Optional.empty();
	}

	/**
	 * Checks if this {@link Algebraic} represents a <em>row-monomial</em> transformation:
	 * a matrix in which every row has at most one non-zero entry (equivalently, each row
	 * is either zero or a scalar multiple of a standard basis vector).
	 *
	 * <p>This generalizes {@link #isIdentity(int)} and {@link #isDiagonal(int)}: a diagonal
	 * matrix is the row-monomial matrix whose (at most one) non-zero per row sits on the
	 * diagonal, and the identity is the 0/1 diagonal case. A row-monomial matrix relaxes "on
	 * the diagonal" to "at an arbitrary, computable column," and — unlike diagonal/identity —
	 * it need not be square: the (output x input) Jacobian of a subset, slice, or gather is a
	 * row-monomial matrix. A row that is entirely zero (for example where a row-monomial
	 * Jacobian is scaled by a factor that annihilates its one candidate entry) is consistent
	 * with the property: "at most one" rather than "exactly one" is what every consumer of
	 * this method actually relies on, since a downstream contraction still gathers the true
	 * (possibly zero) value at the candidate column rather than assuming it is non-zero.</p>
	 *
	 * <p>The significance for optimization is that a contraction against a row-monomial
	 * matrix (summing over the column index) collapses to a direct gather of at most one
	 * element per row, eliminating the dense reduction loop. When this method returns
	 * {@code true} the containing computation can be kept visible (rather than isolated) so
	 * that downstream reduction machinery can perform that collapse.</p>
	 *
	 * <p>No dimension argument is taken: a row-monomial matrix is generally non-square, so a
	 * single {@code width} (as used by {@link #isIdentity(int)}) does not apply. An
	 * implementing computation determines the property from its own shape.</p>
	 *
	 * @return {@code true} if this transformation has at most one non-zero entry per row;
	 *         {@code false} otherwise or if the property cannot be determined
	 */
	default boolean isRowMonomial() {
		return false;
	}

	/**
	 * Returns the constant scalar value of this transformation if it uniformly scales
	 * all components by the same amount, or empty if no such scalar exists.
	 *
	 * <p>The default implementation returns {@link OptionalDouble#empty()}.</p>
	 *
	 * @return the constant scalar value, or empty if not a scalar transformation
	 */
	default OptionalDouble getConstant() {
		return OptionalDouble.empty();
	}

	/**
	 * Returns whether this is known to be the given constant everywhere: whether
	 * {@link #getConstant()} holds exactly {@code constant}.
	 *
	 * @param constant the constant to compare against
	 * @return {@code true} if every value is known to be {@code constant}
	 */
	default boolean isConstant(double constant) {
		OptionalDouble value = getConstant();
		return value.isPresent() && value.getAsDouble() == constant;
	}

	/**
	 * Static utility method to check if an arbitrary value represents a zero
	 * transformation. This method performs type checking before delegating
	 * to {@link #isZero()}.
	 *
	 * @param <T> the type of the value to check
	 * @param value the value to check; may be any type
	 * @return {@code true} if the value is an {@link Algebraic} and represents
	 *         a zero transformation; {@code false} otherwise
	 */
	static <T> boolean isZero(T value) {
		return value instanceof Algebraic && ((Algebraic) value).isZero();
	}

	/**
	 * Static utility method to check if an arbitrary value represents an identity
	 * transformation for the specified width. This method performs type checking
	 * before delegating to {@link #isIdentity(int)}.
	 *
	 * @param <T> the type of the value to check
	 * @param width the dimension of the vector space
	 * @param value the value to check; may be any type
	 * @return {@code true} if the value is an {@link Algebraic} and represents
	 *         an identity transformation; {@code false} otherwise
	 */
	static <T> boolean isIdentity(int width, T value) {
		return value instanceof Algebraic && ((Algebraic) value).isIdentity(width);
	}

	/**
	 * Static utility method to check if an arbitrary value represents a diagonal
	 * transformation for the specified width. This method performs type checking
	 * before delegating to {@link #isDiagonal(int)}.
	 *
	 * @param <T> the type of the value to check
	 * @param width the dimension of the vector space
	 * @param value the value to check; may be any type
	 * @return {@code true} if the value is an {@link Algebraic} and represents
	 *         a diagonal transformation; {@code false} otherwise
	 */
	static <T> boolean isDiagonal(int width, T value) {
		return value instanceof Algebraic && ((Algebraic) value).isDiagonal(width);
	}

	/**
	 * Static utility method to check if an arbitrary value represents a row-monomial
	 * transformation. This method performs type checking before delegating to
	 * {@link #isRowMonomial()}.
	 *
	 * @param <T> the type of the value to check
	 * @param value the value to check; may be any type
	 * @return {@code true} if the value is an {@link Algebraic} and represents a
	 *         row-monomial transformation; {@code false} otherwise
	 */
	static <T> boolean isRowMonomial(T value) {
		return value instanceof Algebraic && ((Algebraic) value).isRowMonomial();
	}

	/**
	 * Static utility method to retrieve the diagonal scalar factor from an
	 * arbitrary value. This method performs type checking before delegating
	 * to {@link #getDiagonalScalar(int)}.
	 *
	 * @param <T> the type of the value to check
	 * @param width the dimension of the vector space
	 * @param value the value to check; may be any type
	 * @return an {@link Optional} containing the scalar factor if the value
	 *         is an {@link Algebraic} with a uniform diagonal transformation;
	 *         {@link Optional#empty()} otherwise
	 */
	static <T> Optional<Computable> getDiagonalScalar(int width, T value) {
		if (!(value instanceof Algebraic)) {
			return Optional.empty();
		}

		return ((Algebraic) value).getDiagonalScalar(width);
	}

	/**
	 * Static utility method to retrieve the constant scalar factor from an arbitrary value.
	 * Performs type checking before delegating to {@link #getConstant()}.
	 *
	 * @param <T>   the type of the value to check
	 * @param value the value to check; may be any type
	 * @return the constant scalar if the value is {@link Algebraic} and has a uniform scaling;
	 *         {@link OptionalDouble#empty()} otherwise
	 */
	static <T> OptionalDouble getConstant(T value) {
		if (!(value instanceof Algebraic)) {
			return OptionalDouble.empty();
		}

		return ((Algebraic) value).getConstant();
	}

	/**
	 * Static utility method to check if an arbitrary value is known to be the given constant
	 * everywhere. Performs type checking before delegating to {@link #isConstant(double)}.
	 *
	 * @param <T>      the type of the value to check
	 * @param constant the constant to compare against
	 * @param value    the value to check; may be any type
	 * @return {@code true} if the value is {@link Algebraic} and every value of it is known to be
	 *         {@code constant}; {@code false} otherwise
	 */
	static <T> boolean isConstant(double constant, T value) {
		return value instanceof Algebraic && ((Algebraic) value).isConstant(constant);
	}
}

