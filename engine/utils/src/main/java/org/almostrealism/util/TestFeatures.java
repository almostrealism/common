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

package org.almostrealism.util;

import io.almostrealism.code.OperationAdapter;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.error.Try;
import io.almostrealism.expression.Expression;
import io.almostrealism.kernel.KernelTraversalProvider;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.OperationProfile;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.sequence.IndexSequence;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.collect.computations.TraversableRepeatedProducerComputation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.kernel.KernelSeriesCache;
import org.almostrealism.io.Console;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.time.Temporal;
import org.junit.Assert;
import org.junit.Assume;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/**
 * Primary testing interface providing comprehensive utilities for unit testing, kernel testing,
 * and hardware performance validation in the Almost Realism framework.
 *
 * <p>This interface extends {@link CodeFeatures}, {@link TensorTestFeatures},
 * {@link ProgramTestFeatures}, and {@link TestSettings}
 * to provide a unified API for:</p>
 * <ul>
 *   <li><b>Assertions</b> - Standard assertions ({@link #assertTrue}, {@link #assertEquals}, etc.)
 *       with support for {@link PackedCollection} comparisons</li>
 *   <li><b>Collection Comparison</b> - Methods like {@link #assertSimilar} for tolerance-based
 *       floating-point comparisons accounting for hardware precision</li>
 *   <li><b>Kernel Testing</b> - {@link #kernelTest} for validating kernel operations across
 *       multiple execution modes (evaluation, operation, optimized)</li>
 *   <li><b>Hardware Metrics</b> - {@link #initKernelMetrics} and {@link #logKernelMetrics} for
 *       profiling kernel execution and performance analysis</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * public class MyTest implements TestFeatures {
 *     @Test
 *     public void testOperation() {
 *         // Initialize hardware profiling
 *         initKernelMetrics();
 *
 *         // Create operation
 *         Producer<PackedCollection> op = createOperation();
 *
 *         // Run kernel test with validation
 *         kernelTest(() -> op, result -> {
 *             assertEquals(expectedValue, result.toDouble());
 *         });
 *
 *         // Log performance metrics
 *         logKernelMetrics();
 *     }
 * }
 * }</pre>
 *
 * <h2>Environment Setup</h2>
 * <p>Tests using this interface require the hardware acceleration library path to be set:</p>
 * <pre>
 * export AR_HARDWARE_LIBS=/tmp/ar_libs/
 * </pre>
 * <p>{@code AR_HARDWARE_DRIVER} is optional and best left unset to inherit the best
 * available backend for the current platform.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @author Michael Murray
 * @see TestSettings for test configuration options
 * @see ModelTestFeatures for ML-specific testing utilities
 * @see TensorTestFeatures for tensor creation utilities
 */
public interface TestFeatures extends CodeFeatures, TensorTestFeatures, ProgramTestFeatures, TestSettings {
	/** Child console used for test-scoped logging, isolated from the root console output. */
	Console console = Console.root.child();

	/**
	 * Prints a {@link PackedCollection} as a formatted grid with the specified dimensions.
	 * If the collection is larger than the grid size, only the first portion is displayed.
	 *
	 * @param rows     the number of rows to display
	 * @param colWidth the number of columns per row
	 * @param value    the collection to print
	 */
	default void print(int rows, int colWidth, PackedCollection value) {
		if (value.getShape().getTotalSize() > (rows * colWidth)) {
			value = value.range(shape(rows * colWidth), 0);
		}

		value.reshape(shape(rows, colWidth).traverse()).print();
		log("--");
	}

	/**
	 * Returns a string describing the index options for an expression, useful for debugging
	 * kernel traversal behavior.
	 *
	 * @param e the expression to describe
	 * @return a string containing the expression and its index options
	 */
	default String describeOptions(Expression<?> e) {
		IndexSequence options = e.getIndexOptions(kernel()).orElseThrow();
		return e.getExpression(Expression.defaultLanguage()) + " | " +
				Arrays.toString(options.longValues().distinct().sorted().toArray());
	}

	/**
	 * Asserts that the specified object is not null.
	 *
	 * @param o the object to check
	 * @throws NullPointerException if the object is null
	 */
	default void assertNotNull(Object o) {
		if (o == null) {
			throw new NullPointerException();
		}
	}

	/**
	 * Asserts that the specified object is not null, with a custom error message.
	 *
	 * @param msg the message to display if the assertion fails
	 * @param o   the object to check
	 * @throws NullPointerException if the object is null
	 */
	default void assertNotNull(String msg, Object o) {
		if (o == null) {
			throw new NullPointerException(msg);
		}
	}

	/**
	 * Asserts that the specified condition is true.
	 *
	 * @param condition the condition to verify
	 * @throws AssertionError if the condition is false
	 */
	default void assertTrue(boolean condition) {
		assertTrue(null, condition);
	}

	/**
	 * Asserts that the specified condition is true, with a custom error message.
	 *
	 * @param msg       the message to display if the assertion fails
	 * @param condition the condition to verify
	 * @throws AssertionError if the condition is false
	 */
	default void assertTrue(String msg, boolean condition) {
		if (!condition) {
			throw new AssertionError(msg);
		}
	}

	/**
	 * Asserts that the specified condition is false, with a custom error message.
	 *
	 * @param msg       the message to display if the assertion fails
	 * @param condition the condition to verify is false
	 * @throws AssertionError if the condition is true
	 */
	default void assertFalse(String msg, boolean condition) {
		assertTrue(msg, !condition);
	}

	/**
	 * Asserts that the specified condition is false.
	 *
	 * @param condition the condition to verify is false
	 * @throws AssertionError if the condition is true
	 */
	default void assertFalse(boolean condition) {
		assertTrue(!condition);
	}

	/**
	 * Asserts that two objects are not equal using {@link Objects#equals}.
	 *
	 * @param expected the first value
	 * @param actual   the second value that should not equal the first
	 * @throws AssertionError if the objects are equal
	 */
	default void assertNotEquals(Object expected, Object actual) {
		if (Objects.equals(expected, actual)) {
			throw new AssertionError(actual + " == " + expected);
		}
	}

	/**
	 * Asserts that two objects are equal using {@link Objects#equals}.
	 * Supports {@link PackedCollection} and {@link Number} comparisons.
	 *
	 * @param expected the expected value
	 * @param actual   the actual value to compare
	 * @throws AssertionError if the objects are not equal
	 */
	default void assertEquals(Object expected, Object actual) {
		if (actual instanceof PackedCollection) {
			assertEquals(expected, (PackedCollection) actual);
		} else if (!Objects.equals(expected, actual)) {
			throw new AssertionError(actual + " != " + expected);
		}
	}

	/**
	 * Asserts that an expected value equals a {@link PackedCollection} value.
	 * Supports {@link Number} and {@link PackedCollection} expected types.
	 *
	 * @param expected the expected value (Number or PackedCollection)
	 * @param actual   the actual collection value
	 * @throws AssertionError if the values are not equal
	 */
	default void assertEquals(Object expected, PackedCollection actual) {
		if (expected instanceof Number) {
			assertEquals(((Number) expected).doubleValue(), actual.toDouble());
		} else if (expected instanceof PackedCollection) {
			assertEquals((PackedCollection) expected, actual);
		} else if (!Objects.equals(expected, actual)) {
			throw new AssertionError(actual + " != " + expected);
		}
	}

	/**
	 * Asserts that two {@link PackedCollection} instances are equal, with a custom error message.
	 *
	 * @param msg      the message to display if the assertion fails
	 * @param expected the expected collection
	 * @param actual   the actual collection to compare
	 * @throws AssertionError if the collections are not equal
	 */
	default void assertEquals(String msg, PackedCollection expected, PackedCollection actual) {
		try {
			assertEquals(expected, actual);
		} catch (AssertionError e) {
			if (msg != null) {
				throw new AssertionError(msg, e);
			}

			throw e;
		}
	}

	/**
	 * Computes the average absolute difference between two {@link PackedCollection} instances.
	 * Useful for measuring how similar two collections are without triggering an assertion failure.
	 *
	 * @param expected the expected collection values
	 * @param actual   the actual collection values
	 * @return the average absolute difference between corresponding elements
	 */
	default double compare(PackedCollection expected, PackedCollection actual) {
		double exp[] = expected.toArray();
		double act[] = actual.toArray();
		return IntStream.range(0, exp.length)
				.mapToDouble(i -> Math.abs(exp[i] - act[i]))
				.average().orElseThrow();
	}

	/**
	 * Computes the average absolute difference between a device-computed
	 * {@link PackedCollection} and expected values derived, position by position,
	 * from a function.
	 *
	 * <p>This is for the case where the expectation is a formula rather than
	 * another collection — a reference that exists to be worked out independently
	 * of the device, so that agreement means something. The expected values are
	 * evaluated here and compared directly; they never become a collection, and so
	 * are never uploaded only to be read back for the comparison.</p>
	 *
	 * <p>When the expectation is itself a collection — the same computation on
	 * another device, an earlier result, a stored fixture — use
	 * {@link #compare(PackedCollection, PackedCollection)} instead.</p>
	 *
	 * @param shape    the shape whose positions are visited
	 * @param expected the function supplying the expected value at each position
	 * @param actual   the device-computed collection to check
	 * @return the average absolute difference between corresponding elements
	 */
	default double compare(TraversalPolicy shape, Function<int[], Double> expected,
						   PackedCollection actual) {
		double act[] = actual.toArray();
		return shape.stream()
				.mapToDouble(pos -> Math.abs(expected.apply(pos) - act[shape.index(pos)]))
				.average().orElseThrow();
	}

	/**
	 * Computes the largest absolute deviation of a collection from a single value every
	 * element is required to hold.
	 *
	 * <p>This is the reduction to reach for when a requirement is uniform across the
	 * output — a constant fill, a clamp that saturates, a padded region that must stay
	 * zero. The whole comparison settles in one reduction, so the collection is read once
	 * rather than once per element, and a single failure reports the worst offender
	 * instead of the first one encountered.</p>
	 *
	 * <p>Unlike {@link #compare(PackedCollection, PackedCollection)}, which averages, this
	 * does not let one large deviation hide among many small ones.</p>
	 *
	 * <p>The reduction spans the whole collection whatever traversal axis {@code actual}
	 * carries, so a view traversed per element (such as a {@code traverseEach()} range)
	 * is compared in full rather than only at its first item.</p>
	 *
	 * @param expected the value every element is required to hold
	 * @param actual   the device-computed collection to check
	 * @return the largest absolute deviation from {@code expected}
	 */
	default double largestDeviation(double expected, PackedCollection actual) {
		return max(traverse(0, cp(actual).subtract(c(expected)).abs())).evaluate().toDouble(0);
	}

	/**
	 * Computes the largest absolute difference between two {@link PackedCollection}
	 * instances, element by element, as a single reduction on the device.
	 *
	 * <p>The averaging form, {@link #compare(PackedCollection, PackedCollection)}, reads
	 * both collections back to the host and lets one large difference hide among many
	 * small ones; this reports the worst element and leaves the data where it was computed.</p>
	 *
	 * <p>Both collections are supplied to the reduction as kernel arguments rather than
	 * captured with {@code cp(...)}. A captured collection's memory offset is part of the
	 * kernel's signature, so comparing successive rows of one collection would compile a
	 * new kernel for every row; as arguments, every comparison of the same shapes reuses
	 * a single compiled reduction.</p>
	 *
	 * <p>The reduction spans the whole collection whatever traversal axis either argument
	 * carries, so views traversed per element are compared in full rather than only at
	 * their first item.</p>
	 *
	 * @param expected the expected collection values
	 * @param actual   the actual collection values
	 * @return the largest absolute difference between corresponding elements
	 */
	default double largestDeviation(PackedCollection expected, PackedCollection actual) {
		Producer<PackedCollection> act = v(actual.getShape(), 0);
		Producer<PackedCollection> exp = v(expected.getShape(), 1);
		return max(traverse(0, subtract(act, exp).abs())).get().evaluate(actual, expected).toDouble(0);
	}

	/**
	 * Computes the largest absolute deviation of a device-computed
	 * {@link PackedCollection} from expected values derived, position by position, from
	 * a function.
	 *
	 * <p>This is the strict counterpart to
	 * {@link #compare(TraversalPolicy, Function, PackedCollection)}, for the same case:
	 * an expectation that is a formula worked out independently of the device, so that
	 * agreement means something. It is what a test wants in place of a loop of
	 * per-element assertions — the reference stays a function rather than becoming an
	 * array, the collection is read once rather than once per element, and asserting
	 * that the result is zero is exactly as strict as asserting every element
	 * individually, because the largest deviation is within tolerance precisely when
	 * all of them are.</p>
	 *
	 * @param shape    the shape whose positions are visited
	 * @param expected the function supplying the expected value at each position
	 * @param actual   the device-computed collection to check
	 * @return the largest absolute difference between corresponding elements
	 */
	default double largestDeviation(TraversalPolicy shape, Function<int[], Double> expected,
									PackedCollection actual) {
		double act[] = actual.toArray();
		return shape.stream()
				.mapToDouble(pos -> Math.abs(expected.apply(pos) - act[shape.index(pos)]))
				.max().orElseThrow();
	}

	/**
	 * Asserts that every element of a collection is finite.
	 *
	 * <p>Counted on the device by testing each element's magnitude against the largest
	 * representable value, which excludes the infinities and, because a comparison
	 * against {@code NaN} is false whichever way it is written, the not-a-numbers too.
	 * The count is what comes back, so a result riddled with them is one read rather
	 * than one per element.</p>
	 *
	 * @param msg    the message to report if any element is not finite
	 * @param actual the collection to check
	 * @throws AssertionError if any element is infinite or not a number
	 */
	default void assertAllFinite(String msg, PackedCollection actual) {
		int len = actual.getMemLength();
		double nonFinite = sum(lessThan(cp(actual).abs(), c(Double.MAX_VALUE), c(0.0), c(1.0))
				.reshape(shape(len))).evaluate().toDouble(0);

		if (nonFinite > 0.0) {
			throw new AssertionError(msg + " (" + (int) nonFinite + " of " + len + ")");
		}
	}

	/**
	 * Returns the central finite difference of a scalar function with respect to every element
	 * of {@code values}: element {@code i} of the result is
	 * {@code (f(values + eps e_i) - f(values - eps e_i)) / (2 eps)}, where {@code e_i} is the
	 * {@code i}-th basis vector in memory order. The perturbation is performed, and the values
	 * restored, as by {@link #centralDifferences(PackedCollection, DoubleSupplier, double...)}.
	 *
	 * @param values the collection to perturb, which {@code f} must read
	 * @param eps    the perturbation step
	 * @param f      evaluates the function at the current contents of {@code values}
	 * @return the numeric derivative with respect to each element, in memory order
	 */
	default double[] centralDifferences(PackedCollection values, double eps, DoubleSupplier f) {
		return centralDifferences(values, f, eps)[0];
	}

	/**
	 * Returns the fourth-order finite difference of a scalar function with respect to every element
	 * of {@code values}: element {@code i} of the result is
	 * {@code (8 (f(x + eps e_i) - f(x - eps e_i)) - (f(x + 2 eps e_i) - f(x - 2 eps e_i))) / (12 eps)}.
	 *
	 * <p>This is the Richardson extrapolation {@code (4 D(eps) - D(2 eps)) / 3} of the
	 * {@link #centralDifferences central differences} {@code D}. The error of a central difference
	 * is {@code eps^2 f'''/6 + O(eps^4)}; the extrapolation cancels the {@code eps^2} term, leaving
	 * {@code -eps^4 f'''''/30}. Where the function bends sharply on the scale of {@code eps} — a
	 * normalization over a few nearly equal features, for instance — the central difference
	 * misestimates the derivative by far more than rounding does, and this estimate does not.
	 * Rounding is amplified by {@code (8 + 8 + 1 + 1) / 12 = 1.5} times as much as in a central
	 * difference with the same {@code eps}.</p>
	 *
	 * @param values the collection to perturb, which {@code f} must read
	 * @param eps    the smaller perturbation step
	 * @param f      evaluates the function at the current contents of {@code values}
	 * @return the numeric derivative with respect to each element, in memory order
	 */
	default double[] extrapolatedDifferences(PackedCollection values, double eps, DoubleSupplier f) {
		double[][] differences = centralDifferences(values, f, eps, 2 * eps);
		double[] result = new double[differences[0].length];
		for (int i = 0; i < result.length; i++) {
			result[i] = (4 * differences[0][i] - differences[1][i]) / 3;
		}
		return result;
	}

	/**
	 * Returns the central finite differences of a scalar function with respect to every element of
	 * {@code values}, for each of several perturbation steps: element {@code [s][i]} of the result is
	 * {@code (f(values + steps[s] e_i) - f(values - steps[s] e_i)) / (2 steps[s])}. The perturbation
	 * is performed, and the values restored, as by
	 * {@link #centralDifferences(PackedCollection, IntPredicate, DoubleSupplier, double...)}.
	 *
	 * @param values the collection to perturb, which {@code f} must read
	 * @param f      evaluates the function at the current contents of {@code values}
	 * @param steps  the perturbation steps
	 * @return the numeric derivatives for each step, each in memory order
	 */
	default double[][] centralDifferences(PackedCollection values, DoubleSupplier f, double... steps) {
		return centralDifferences(values, i -> true, f, steps);
	}

	/**
	 * Returns the central finite differences of a scalar function with respect to the selected
	 * elements of {@code values}, for each of several perturbation steps: element {@code [s][i]} of
	 * the result is {@code (f(values + steps[s] e_i) - f(values - steps[s] e_i)) / (2 steps[s])}
	 * when element {@code i} is selected and {@code NaN} when it is not. For each selected element,
	 * in memory order, the function is evaluated at the steps in order, the positive perturbation of
	 * a step before its negative one; it is not evaluated for the others.
	 *
	 * <p>Each perturbed copy is written on the device by an assignment from a snapshot of the
	 * unperturbed values plus a one-hot step whose position is a device-side counter, so the
	 * perturbation never computes a value on the host and every kernel is compiled once. The
	 * original values are restored, and the snapshot and compiled perturbations released, before
	 * returning, including when {@code f} throws or a perturbation fails to compile.</p>
	 *
	 * @param values   the collection to perturb, which {@code f} must read
	 * @param selected whether to differentiate by the element at a position in memory order
	 * @param f        evaluates the function at the current contents of {@code values}
	 * @param steps    the perturbation steps
	 * @return the numeric derivatives for each step, each in memory order
	 */
	default double[][] centralDifferences(PackedCollection values, IntPredicate selected,
										  DoubleSupplier f, double... steps) {
		int n = values.getMemLength();
		TraversalPolicy flat = shape(n);
		PackedCollection original = new PackedCollection(flat);
		original.setFrom(0, values);
		PackedCollection position = new PackedCollection(1);
		position.clear();

		List<Runnable> compiled = new ArrayList<>();

		try {
			Runnable[] plus = new Runnable[steps.length];
			Runnable[] minus = new Runnable[steps.length];
			for (int s = 0; s < steps.length; s++) {
				CollectionProducer step = oneHot(n, cp(position)).multiply(steps[s]);
				plus[s] = a(p(values.reshape(flat)), cp(original).add(step)).get();
				compiled.add(plus[s]);
				minus[s] = a(p(values.reshape(flat)), cp(original).subtract(step)).get();
				compiled.add(minus[s]);
			}
			Runnable advance = a(p(position), cp(position).add(1.0)).get();
			compiled.add(advance);

			double[][] result = new double[steps.length][n];
			for (int i = 0; i < n; i++) {
				boolean evaluate = selected.test(i);
				for (int s = 0; s < steps.length; s++) {
					if (!evaluate) {
						result[s][i] = Double.NaN;
						continue;
					}

					plus[s].run();
					double up = f.getAsDouble();
					minus[s].run();
					double down = f.getAsDouble();
					result[s][i] = (up - down) / (2 * steps[s]);
				}
				advance.run();
			}

			return result;
		} finally {
			Try.runAll(List.<Runnable>of(
					() -> values.setFrom(0, original),
					() -> Destroyable.destroy(compiled),
					original::destroy,
					position::destroy));
		}
	}

	/**
	 * Asserts that a gradient a backward pass delivered matches its finite-difference estimate (see
	 * {@link #centralDifferences}): the two may differ by at most {@code tolerance} times the
	 * estimate's largest magnitude, and that magnitude must exceed {@code minimum}, so that a gradient
	 * which is trivially zero cannot pass by agreeing with an estimate that is zero too.
	 *
	 * @param label     what the gradient is of, for the messages
	 * @param numeric   the finite-difference estimate
	 * @param analytic  the gradient the backward pass delivered
	 * @param tolerance the permitted largest difference, relative to the estimate's largest magnitude
	 * @param minimum   the largest magnitude the estimate must exceed
	 */
	default void assertGradientMatches(String label, double[] numeric, double[] analytic,
									   double tolerance, double minimum) {
		assertEquals(label + ": gradient size", numeric.length, analytic.length);
		double magnitude = 0.0;
		double difference = 0.0;
		for (int i = 0; i < numeric.length; i++) {
			magnitude = Math.max(magnitude, Math.abs(numeric[i]));
			difference = Math.max(difference, Math.abs(numeric[i] - analytic[i]));
		}
		log(label + ": largest |numeric|=" + magnitude + " largestDifference=" + difference);
		assertTrue(label + ": the gradient is trivially zero", magnitude > minimum);
		assertTrue(label + ": the gradient differs from the finite differences by " + difference,
				difference <= tolerance * magnitude);
	}

	/**
	 * Asserts that a one-dimensional collection is symmetric about its centre.
	 *
	 * <p>The reversed collection is gathered on the device, so the property is checked
	 * without reading index against mirrored index from the host.</p>
	 *
	 * @param actual the collection to check
	 * @throws AssertionError if any element differs from its mirror
	 */
	default void assertSymmetric(PackedCollection actual) {
		int size = actual.getShape().getTotalSize();
		PackedCollection reversed = cp(actual)
				.valueAt(c(size - 1.0).subtract(integers(0, size)))
				.evaluate();
		assertEquals(0.0, largestDeviation(actual, reversed));
	}

	/**
	 * Asserts that two {@link PackedCollection} instances are equal.
	 * Compares shapes (ignoring axis differences) and element values.
	 *
	 * @param expected the expected collection
	 * @param actual   the actual collection to compare
	 * @throws AssertionError if shapes differ or any element values differ
	 */
	default void assertEquals(PackedCollection expected, PackedCollection actual) {
		if (!expected.getShape().equalsIgnoreAxis(actual.getShape())) {
			throw new AssertionError(actual.getShape() + " != " + expected.getShape());
		}

		double[] ev = expected.toArray();
		double[] ov = actual.toArray();
		assertEquals(ev.length, ov.length);

		for (int i = 0; i < ev.length; i++) {
			assertEquals(ev[i], ov[i]);
		}
	}

	/**
	 * Asserts that two double values are equal within hardware precision tolerance.
	 * The tolerance is determined by the local hardware's precision epsilon.
	 *
	 * <p>A non-finite value is compared for exact equality rather than within the epsilon
	 * tolerance, so a {@code NaN} actual fails against any finite expected (and a finite actual
	 * fails against a {@code NaN} expected), while two identical non-finite values — such as
	 * {@code NaN} against {@code NaN} — are equal. See
	 * {@link #decideNonFinite(String, double, double, boolean)}.</p>
	 *
	 * @param a the expected value
	 * @param b the actual value
	 * @throws AssertionError if the values differ beyond tolerance
	 */
	default void assertEquals(double a, double b) {
		assertEquals(a, b, true);
	}

	/**
	 * Asserts that two double values are equal within hardware precision tolerance,
	 * with a custom error message.
	 *
	 * @param msg the message to display if the assertion fails
	 * @param a   the expected value
	 * @param b   the actual value
	 * @throws AssertionError if the values differ beyond tolerance
	 */
	default void assertEquals(String msg, double a, double b) {
		assertEquals(msg, a, b, true);
	}

	/**
	 * Asserts that two double values are equal within a specified delta.
	 *
	 * @param expected the expected value
	 * @param actual   the actual value
	 * @param delta    the maximum difference allowed between values
	 * @throws AssertionError if the values differ by more than delta
	 */
	default void assertEquals(double expected, double actual, double delta) {
		assertEquals(null, expected, actual, delta);
	}

	/**
	 * Asserts that two double values are equal within a specified delta, with a custom error message.
	 *
	 * <p>A non-finite value is never within any finite delta of a different value, because
	 * {@code Math.abs(expected - actual)} is {@code NaN} whenever either operand is {@code NaN}
	 * and {@code NaN > delta} is false — so a difference-against-delta test alone would silently
	 * pass a {@code NaN} result. Non-finite values are therefore compared for exact equality
	 * instead: the assertion passes only when {@code expected} and {@code actual} are the same
	 * double (both {@code NaN}, or the same signed infinity), and fails for any other pairing
	 * (a {@code NaN} against a finite value either way, {@code +Infinity} against
	 * {@code -Infinity}, an infinity against a finite value). See
	 * {@link #decideNonFinite(String, double, double, boolean)}.</p>
	 *
	 * @param msg      the message to display if the assertion fails
	 * @param expected the expected value
	 * @param actual   the actual value
	 * @param delta    the maximum difference allowed between values
	 * @throws AssertionError if the values differ by more than delta
	 */
	default void assertEquals(String msg, double expected, double actual, double delta) {
		if (decideNonFinite(msg, expected, actual, true)) {
			return;
		}

		if (Math.abs(expected - actual) > delta) {
			if (msg == null) {
				throw new AssertionError(actual + " != " + expected);
			} else  {
				throw new AssertionError(msg + "(" + actual + " != " + expected + ")");
			}
		}
	}

	/**
	 * Asserts that two int values are equal, with a custom error message.
	 *
	 * @param msg      the message to display if the assertion fails
	 * @param expected the expected value
	 * @param actual   the actual value
	 * @throws AssertionError if the values are not equal
	 */
	default void assertEquals(String msg, int expected, int actual) {
		try {
			assertEquals(expected, actual);
		} catch (AssertionError e) {
			if (msg != null) {
				throw new AssertionError(msg, e);
			}

			throw e;
		}
	}

	/**
	 * Asserts that two int values are equal.
	 *
	 * @param expected the expected value
	 * @param actual   the actual value
	 * @throws AssertionError if the values are not equal
	 */
	default void assertEquals(int expected, int actual) {
		if (actual != expected) {
			throw new AssertionError(actual + " != " + expected);
		}
	}

	/**
	 * Asserts that two boolean values are equal, with a custom error message.
	 *
	 * @param msg      the message to display if the assertion fails
	 * @param expected the expected value
	 * @param actual   the actual value
	 * @throws AssertionError if the values are not equal
	 */
	default void assertEquals(String msg, boolean expected, boolean actual) {
		if (actual != expected) {
			throw new AssertionError(msg == null ? actual + " != " + expected : msg);
		}
	}

	/**
	 * Asserts that two boolean values are equal.
	 *
	 * @param expected the expected value
	 * @param actual   the actual value
	 * @throws AssertionError if the values are not equal
	 */
	default void assertEquals(boolean expected, boolean actual) {
		if (actual != expected) {
			throw new AssertionError(actual + " != " + expected);
		}
	}

	/**
	 * Asserts that two double values are not equal within hardware precision tolerance.
	 *
	 * <p>Non-finite values are judged equal by exact equality, the same way
	 * {@link #assertEquals(double, double)} judges them: two identical non-finite values (such as
	 * {@code NaN} against {@code NaN}, or {@code +Infinity} against {@code +Infinity}) count as
	 * equal and so fail this assertion, while a non-finite value against a different value (finite
	 * or not) counts as unequal and passes.</p>
	 *
	 * @param a the first value
	 * @param b the second value that should differ
	 * @throws AssertionError if the values are equal within tolerance
	 */
	default void assertNotEquals(double a, double b) {
		assertEquals(a, b, false);
	}

	/**
	 * Decides a comparison between an expected and an actual value whenever either is not finite,
	 * where a tolerance comparison would be meaningless.
	 *
	 * <p>Every tolerance-based comparison helper in this interface expresses the test as
	 * {@code Math.abs(expected - actual)} against a threshold. That subtraction is {@code NaN}
	 * whenever either operand is {@code NaN}, and every ordering comparison against {@code NaN}
	 * is false, so the threshold test alone silently passes any {@code NaN} result — a
	 * computation that produced {@code NaN} would assert as correct. Two equal infinities also
	 * subtract to {@code NaN}, and an infinity against a finite value subtracts to an infinity
	 * that no finite threshold bounds, so infinities cannot be handled by the threshold test
	 * either.</p>
	 *
	 * <p>The rule applied here, consistently across the helpers that call it, is that two values
	 * are equal when either is non-finite only if they are the same double — both {@code NaN}, or
	 * the same signed infinity. An equality assertion ({@code positive}) therefore fails for a
	 * {@code NaN} actual against any finite expected, a finite actual against a {@code NaN}
	 * expected, {@code +Infinity} against {@code -Infinity}, and an infinity against a finite
	 * value, while a genuinely identical non-finite pair (such as {@code NaN} compared with
	 * {@code NaN}) passes. An inequality assertion applies the same notion of equality and so
	 * fails exactly for the identical pairs.</p>
	 *
	 * @param msg      context to report when the assertion fails, or {@code null}
	 * @param expected the expected value
	 * @param actual   the actual value
	 * @param positive {@code true} to assert equality, {@code false} to assert inequality
	 * @return {@code true} if at least one value is non-finite and the comparison has been fully
	 *         decided here (returning normally when it holds, throwing otherwise); {@code false} if
	 *         both values are finite and the caller must apply its own tolerance comparison
	 * @throws AssertionError if at least one value is non-finite and the asserted equality or
	 *                        inequality does not hold under exact comparison
	 */
	private static boolean decideNonFinite(String msg, double expected, double actual, boolean positive) {
		if (Double.isFinite(expected) && Double.isFinite(actual)) {
			return false;
		}

		boolean same = Double.compare(expected, actual) == 0;
		if (same != positive) {
			String detail = actual + (positive ? " != " : " == ") + expected;
			Console.root().warn(msg == null ? detail : detail + " " + msg, null);
			throw new AssertionError(msg == null ? detail : detail + " " + msg);
		}

		return true;
	}

	/**
	 * Asserts equality or inequality of two doubles using the hardware precision epsilon.
	 *
	 * @param a        the expected value
	 * @param b        the actual value
	 * @param positive {@code true} to assert equality, {@code false} to assert inequality
	 */
	private static void assertEquals(double a, double b, boolean positive) {
		assertEquals(null, a, b, positive);
	}

	/**
	 * Asserts equality or inequality of two doubles using the hardware precision epsilon,
	 * with an optional message included in the assertion error.
	 *
	 * @param msg      optional message to include in the assertion error, or {@code null}
	 * @param a        the expected value
	 * @param b        the actual value
	 * @param positive {@code true} to assert equality, {@code false} to assert inequality
	 */
	private static void assertEquals(String msg, double a, double b, boolean positive) {
		if (decideNonFinite(msg, a, b, positive)) {
			return;
		}

		double gap = Math.pow(10, 3) * Hardware.getLocalHardware().getPrecision().epsilon(true);
		double fallbackGap = 10 * gap;

		if (Math.abs(a - b) >= gap) {
			if (positive) {
				if (Math.abs(a - b) >= fallbackGap) {
					Console.root().warn(b + " != " + a, null);
					throw new AssertionError(msg == null ? b + " != " + a : msg);
				} else {
					Console.root().println(String.valueOf(b) + " != " + a);
				}
			}
		} else if (!positive) {
			Console.root().warn(b + " == " + a, null);
			throw new AssertionError(msg == null ? b + " == " + a : msg);
		}
	}

	/**
	 * Asserts that two double values are similar within a default tolerance of 0.1% (0.001).
	 * Uses a relative comparison that accounts for the magnitude of the values.
	 *
	 * @param a the expected value
	 * @param b the actual value
	 * @throws AssertionError if the values differ by more than 0.1%
	 * @see #assertSimilar(double, double, double)
	 */
	default void assertSimilar(double a, double b) {
		assertSimilar(a, b, 0.001);
	}

	/**
	 * Asserts that two double values are similar within a specified relative tolerance.
	 * The tolerance is relative to the larger absolute value, with a minimum bound
	 * of the hardware epsilon.
	 *
	 * <p>For example, with {@code r = 0.01} (1% tolerance):</p>
	 * <ul>
	 *   <li>{@code assertSimilar(100.0, 100.5, 0.01)} passes (0.5% difference)</li>
	 *   <li>{@code assertSimilar(100.0, 102.0, 0.01)} fails (2% difference)</li>
	 * </ul>
	 *
	 * @param a the expected value
	 * @param b the actual value
	 * @param r the relative tolerance (e.g., 0.001 for 0.1% tolerance)
	 * @throws AssertionError if the values differ by more than the specified tolerance
	 */
	default void assertSimilar(double a, double b, double r) {
		assertSimilar(null, a, b, r);
	}

	/**
	 * Asserts that two double values are similar within the default relative tolerance,
	 * reporting {@code msg} alongside the values when they differ.
	 *
	 * <p>Use this wherever the inputs are generated rather than fixed — a random or
	 * data-dependent case that fails is only actionable if the failure carries the inputs
	 * that produced it, otherwise it is unreproducible.</p>
	 *
	 * @param msg context to report when the assertion fails, such as the generating inputs
	 * @param a   the expected value
	 * @param b   the actual value
	 * @throws AssertionError if the values differ by more than 0.1%
	 */
	default void assertSimilar(String msg, double a, double b) {
		assertSimilar(msg, a, b, 0.001);
	}

	/**
	 * Asserts that two double values are similar within a specified relative tolerance,
	 * reporting {@code msg} alongside the values when they differ.
	 *
	 * @param msg context to report when the assertion fails, such as the generating inputs
	 * @param a   the expected value
	 * @param b   the actual value
	 * @param r   the relative tolerance (e.g., 0.001 for 0.1% tolerance)
	 * @throws AssertionError if the values differ by more than the specified tolerance
	 */
	default void assertSimilar(String msg, double a, double b, double r) {
		assertSimilar(msg, a, b, r, 1.0);
	}

	/**
	 * Asserts that two double values are similar within a specified relative tolerance,
	 * where the values were computed by adding or subtracting terms as large as
	 * {@code magnitude}.
	 *
	 * <p>A value that is the difference of large terms carries the rounding error of
	 * those terms, which can be far larger than the value itself when the terms nearly
	 * cancel. No implementation at the hardware precision can then match it to a fixed
	 * fraction of its own size, so the absolute floor of the comparison, the hardware
	 * epsilon, is applied relative to {@code magnitude} rather than to 1. A
	 * {@code magnitude} of 1 or less leaves the comparison exactly as
	 * {@link #assertSimilar(String, double, double, double)} makes it.</p>
	 *
	 * <p>A non-finite value has no tolerance comparison: {@code Math.abs(a - b)} is {@code NaN}
	 * whenever either value is {@code NaN}, and any comparison against {@code NaN} is false, so
	 * this test alone would silently pass a {@code NaN} result — the defect this method's
	 * tightening exists to close. A non-finite value is therefore required to match exactly: the
	 * assertion passes only when {@code a} and {@code b} are the same double (both {@code NaN},
	 * or the same signed infinity), and fails for any other pairing (a {@code NaN} against a
	 * finite value either way, {@code +Infinity} against {@code -Infinity}, an infinity against a
	 * finite value). See {@link #decideNonFinite(String, double, double, boolean)}.</p>
	 *
	 * @param msg       context to report when the assertion fails, or {@code null}
	 * @param a         the expected value
	 * @param b         the actual value
	 * @param r         the relative tolerance (e.g., 0.001 for 0.1% tolerance)
	 * @param magnitude the sum of the magnitudes of the terms the expected value
	 *                  was computed from
	 * @throws AssertionError if the values differ by more than the tolerance
	 */
	default void assertSimilar(String msg, double a, double b, double r, double magnitude) {
		if (decideNonFinite(msg, a, b, true)) {
			return;
		}

		double gap = Math.max(Math.abs(a), Math.abs(b));
		double eps = Hardware.getLocalHardware().epsilon() * Math.max(1.0, magnitude);
		double comp = Math.max(eps, r * gap);

		double c = Math.abs(a - b);

		if (c >= comp) {
			double s = c / gap;
			String detail = b + " != " + a + " (" + s + " > " + r + ")";
			warn(msg == null ? detail : detail + " " + msg);
			throw new AssertionError(msg == null ? detail : detail + " " + msg);
		}
	}

	/**
	 * Compares two {@link CollectionProducer} instances by evaluating them and asserting
	 * their shapes and element values are equal. Logs comparison details during execution.
	 *
	 * @param expected the producer yielding the expected values
	 * @param result   the producer yielding the actual values to compare
	 * @throws AssertionError if shapes differ or any element values differ
	 */
	default void compare(CollectionProducer expected,
						 CollectionProducer result) {
		PackedCollection e = expected.evaluate();
		PackedCollection o = result.evaluate();

		if (!e.getShape().equals(o.getShape())) {
			log(o.getShape().toStringDetail() + " != " + e.getShape().toStringDetail());
			throw new AssertionError();
		}

		log(o.getShape());

		double ev[] = e.toArray();
		double ov[] = o.toArray();

		for (int i = 0; i < ev.length; i++) {
			log(ev[i] + " vs " + ov[i]);
			assertEquals(ev[i], ov[i]);
		}
	}

	/**
	 * Runs a comprehensive kernel test validating an operation across all execution modes:
	 * kernel evaluation, operation execution, and optimized operation execution.
	 *
	 * @param supply   a supplier that creates the producer to test
	 * @param validate a consumer that validates the output collection
	 * @see #kernelTest(String, Supplier, Consumer, boolean, boolean, boolean)
	 */
	default void kernelTest(Supplier<? extends Producer<PackedCollection>> supply,
							Consumer<PackedCollection> validate) {
		kernelTest(supply, validate, true, true, true);
	}

	/**
	 * Runs a named kernel test with profiling support, validating across all execution modes.
	 *
	 * @param name     the name for the profiling node (or null for no profiling)
	 * @param supply   a supplier that creates the producer to test
	 * @param validate a consumer that validates the output collection
	 * @return the operation profile node containing timing information, or null if name was null
	 */
	default OperationProfileNode kernelTest(String name,
											Supplier<? extends Producer<PackedCollection>> supply,
											Consumer<PackedCollection> validate) {
		return kernelTest(name, supply, validate, true, true, true);
	}

	/**
	 * Runs a kernel test with selective execution modes.
	 *
	 * @param supply    a supplier that creates the producer to test
	 * @param validate  a consumer that validates the output collection
	 * @param kernel    if true, tests direct kernel evaluation
	 * @param operation if true, tests operation list execution
	 * @param optimized if true, tests optimized parallel process execution
	 */
	default void kernelTest(Supplier<? extends Producer<PackedCollection>> supply,
							Consumer<PackedCollection> validate,
							boolean kernel, boolean operation, boolean optimized) {
		kernelTest(null, supply, validate, kernel, operation, optimized);
	}

	/**
	 * Runs a comprehensive kernel test with full control over execution modes and profiling.
	 *
	 * <p>This is the primary kernel testing method that validates an operation across
	 * multiple execution strategies:</p>
	 * <ul>
	 *   <li><b>Kernel mode</b>: Direct evaluation using {@code producer.get().evaluate()}</li>
	 *   <li><b>Operation mode</b>: Execution via {@link OperationList} with explicit output destination</li>
	 *   <li><b>Optimized mode</b>: Execution via optimized {@link ParallelProcess} with copy verification</li>
	 * </ul>
	 *
	 * @param name      the name for the profiling node (or null for no profiling)
	 * @param supply    a supplier that creates the producer to test (called fresh for each mode)
	 * @param validate  a consumer that validates the output collection
	 * @param kernel    if true, tests direct kernel evaluation
	 * @param operation if true, tests operation list execution
	 * @param optimized if true, tests optimized parallel process execution
	 * @return the operation profile node containing timing information, or null if name was null
	 */
	default OperationProfileNode kernelTest(String name,
											Supplier<? extends Producer<PackedCollection>> supply, Consumer<PackedCollection> validate,
											boolean kernel, boolean operation, boolean optimized) {
		OperationProfileNode profile = name == null ? null : new OperationProfileNode(name);

		AtomicReference<PackedCollection> outputRef = new AtomicReference<>();

		if (kernel) {
			log("Running kernel evaluation...");
			Producer<PackedCollection> p = supply.get();
			profile(profile, () -> {
				PackedCollection output = p.get().evaluate();
				log("Output Shape = " + output.getShape() +
						" [" + output.getShape().getCountLong() + "x" + output.getShape().getSize() + "]");
				log("Validating kernel output...");
				validate.accept(output);
				outputRef.set(output);
			});
		} else {
			outputRef.set(new PackedCollection(shape(supply.get())));
		}

		if (operation) {
			outputRef.get().clear();

			PackedCollection output = outputRef.get();

			log("Running kernel operation...");
			OperationList op = new OperationList();
			op.add(a(p(output), supply.get()));
			profile(profile, op);
			log("Validating kernel output...");
			validate.accept(output);
		}

		if (optimized) {
			outputRef.get().clear();

			PackedCollection output = outputRef.get();
			PackedCollection dest = new PackedCollection(output.getShape());

			log("Running optimized kernel operation...");
			OperationList op = new OperationList();
			op.add(a(p(output), supply.get()));
			op.add(copy(p(output), p(dest), output.getMemLength()));

			ParallelProcess<?, Runnable> p = op.optimize();
			profile(profile, p);
			log("Validating optimized kernel output...");
			validate.accept(output);
			log("Validating optimized kernel output copy...");
			validate.accept(dest);
		}

		return profile;
	}

	/**
	 * Initializes kernel metrics collection using a default hardware operator profile.
	 * This sets up profiling for subsequent kernel operations.
	 *
	 * <p>Call this at the beginning of a test to enable performance measurement,
	 * then call {@link #logKernelMetrics()} at the end to output results.</p>
	 *
	 * @see #logKernelMetrics()
	 */
	default void initKernelMetrics() {
		initKernelMetrics(new OperationProfile(null, "HardwareOperator",
				OperationProfile.appendContext(OperationMetadata::getDisplayName)));
	}

	/**
	 * Initializes kernel metrics collection with a custom profile, capturing both timing
	 * and generated kernel source.
	 *
	 * <p>Assigns the profile as the active profile (see
	 * {@link org.almostrealism.hardware.Hardware#assignProfile}), which installs its
	 * compilation listener so that the generated kernel source of every scope compiled
	 * <em>after this call</em> is recorded into the profile. To capture the source of an
	 * operation, call this method <em>before</em> the operation is compiled, then save the
	 * profile:</p>
	 *
	 * <pre>{@code
	 * OperationProfileNode profile = initKernelMetrics(new OperationProfileNode("myKernel"));
	 * Runnable r = ((OperationList) op.optimize()).get(profile); // compiles -> source captured
	 * r.run();
	 * profile.save(new File("results/myKernel.xml"));
	 * // Inspect with ar-profile-analyzer: load_profile, then get_source on the operation node.
	 * }</pre>
	 *
	 * <p>An operation compiled before this call (for example a warm-up run, or a prior run
	 * whose signature is still in the instruction cache) is served from cache without
	 * recompiling, so no source is recorded for it and {@code get_source} returns nothing.</p>
	 *
	 * @param <T>     the profile type
	 * @param profile the operation profile to use for metrics and source collection
	 * @return the same profile instance for method chaining
	 */
	default <T extends OperationProfile> T initKernelMetrics(T profile) {
		Hardware.getLocalHardware().assignProfile(profile);
		KernelTraversalProvider.clearTimes();
		return profile;
	}

	/**
	 * Converts an int array to a string representation.
	 *
	 * @param a the array to convert
	 * @return the string representation of the array
	 */
	default String s(int[] a) {
		return Arrays.toString(a);
	}

	/**
	 * Logs kernel metrics and performance statistics to the console.
	 * Outputs kernel traversal times, scope settings statistics, and cache configuration.
	 *
	 * @see #initKernelMetrics()
	 */
	default void logKernelMetrics() {
		logKernelMetrics(null);
	}

	/**
	 * Logs kernel metrics with an optional operation profile.
	 * Prints the profile summary if provided, followed by kernel traversal times,
	 * scope statistics, and cache configuration details.
	 *
	 * @param profile the operation profile to print (may be null)
	 */
	default void logKernelMetrics(OperationProfile profile) {
		if (profile != null) profile.print();

		KernelTraversalProvider.printTimes();
		ScopeSettings.printStats();
		log("KernelSeriesCache min nodes - " + KernelSeriesCache.minNodeCountMatch +
				" (match) | " + KernelSeriesCache.minNodeCountCache + " (cache)");
		log("KernelSeriesCache size = " + KernelSeriesCache.defaultMaxExpressions +
				" expressions | " + KernelSeriesCache.defaultMaxEntries + " entries | "
				+ (KernelSeriesCache.enableCache ? "on" : "off"));
		log("Expression kernelSeq cache is " + (ScopeSettings.enableKernelSeqCache ? "on" : "off"));
		log("TraversableRepeatedProducerComputation isolation count threshold = " +
				TraversableRepeatedProducerComputation.isolationCountThreshold);
	}

	/**
	 * Executes a runnable with verbose logging enabled if configured in {@link TestSettings}.
	 * When verbose logs are enabled, hardware operator logging is activated during execution.
	 *
	 * @param r the runnable to execute
	 */
	default void verboseLog(Runnable r) {
		if (TestSettings.verboseLogs) {
			HardwareOperator.verboseLog(r);
		} else {
			r.run();
		}
	}

	/**
	 * Builds a {@link Temporal} test double that steps {@code state <- operator @ state} by a
	 * {@code matmul} into a next-state buffer followed by a copy back, so every element reads every
	 * other element of the state (the step is globally coupled, not element-local, which is why it
	 * cannot update the state in place).
	 *
	 * @param label    the name given to the step's {@link OperationList} and its {@code matmul}
	 *                 operation (e.g. {@code "Ring Diffusion"})
	 * @param operator the coupling matrix, shape {@code (n, n)}
	 * @param state    the state vector, shape {@code (n)}, updated in place as the system steps
	 * @return the coupled system
	 */
	default Temporal coupledMatmulStep(String label, PackedCollection operator, PackedCollection state) {
		PackedCollection next = new PackedCollection(state.getShape());
		return () -> {
			OperationList tick = new OperationList(label);
			tick.add(a(label, cp(next), matmul(cp(operator), cp(state))));
			tick.add(a("copyBack", cp(state), cp(next)));
			return tick;
		};
	}

	/**
	 * Creates a predicate that filters operations by their IDs.
	 *
	 * @param operationIds the operation IDs to match
	 * @return a predicate that returns true for operations with matching IDs
	 */
	default Predicate<Process> operationFilter(long... operationIds) {
		return operationFilter(LongStream.of(operationIds)
				.mapToObj(Long::valueOf).collect(Collectors.toSet()));
	}

	/**
	 * Creates a predicate that filters operations by a set of IDs.
	 *
	 * @param operationIds the set of operation IDs to match
	 * @return a predicate that returns true for operations with IDs in the set
	 */
	default Predicate<Process> operationFilter(Set<Long> operationIds) {
		return p -> p instanceof OperationInfo &&
				operationIds.contains(((OperationInfo) p).getMetadata().getId());
	}

	/**
	 * Creates a predicate that filters operations by class name substring or function name.
	 * Unwraps {@link ReshapeProducer} instances to find the underlying operation.
	 *
	 * @param classSubstringOrFunctionName a substring to match against the class simple name,
	 *                                     or an exact function name to match
	 * @return a predicate that returns true for matching operations
	 */
	default Predicate<Process> operationFilter(String classSubstringOrFunctionName) {
		return p -> {
			while (p instanceof ReshapeProducer) {
				p = ((ReshapeProducer) p).getChildren().iterator().next();
			}

			return p.getClass().getSimpleName().contains(classSubstringOrFunctionName) ||
					(p instanceof OperationAdapter && ((OperationAdapter) p).getFunctionName().equals(classSubstringOrFunctionName));
		};
	}

	@Override
	default Console console() {return console;}

	/**
	 * Returns whether a real GPU accelerator (Metal, OpenCL on a GPU device, or CUDA) is
	 * present on this host. By default it is the host property that makes a
	 * {@link #requireResource(String, String, boolean) required resource} mandatory: a host
	 * without any GPU (the CPU-only {@code native} lanes) is not expected to carry the resources
	 * the accelerated workloads read.
	 *
	 * <p>Delegates to {@link Hardware#isAvailable(ComputeRequirement...)} with
	 * {@link ComputeRequirement#GPU}, which strictly filters the data contexts built from
	 * {@code AR_HARDWARE_DRIVER}. This is not {@code getDataContext(..., GPU) != null}: when
	 * only one data context exists that returns the sole (native) context regardless of the
	 * requirement, falsely reporting a GPU on a CPU-only host.</p>
	 *
	 * @return whether a GPU accelerator is present on this host
	 */
	default boolean isGpuAvailable() {
		return Hardware.getLocalHardware().isAvailable(ComputeRequirement.GPU);
	}

	/**
	 * Makes the calling test fail, skip, or proceed according to whether a resource it needs
	 * (a sample library, a data set, a model file) is present. This is the single place the
	 * missing-resource policy is decided; a test must call it rather than check for the
	 * resource and return, which reports a test that did nothing as passed.
	 *
	 * <ul>
	 *   <li>{@code available} → return, and the test runs its real workload;</li>
	 *   <li>absent, but {@code locationProperty} is set on this host (the lane declared where
	 *       the resource lives) → {@link Assert#fail}, because that host is meant to have it;</li>
	 *   <li>absent on a host with a GPU accelerator ({@link #isGpuAvailable()}) →
	 *       {@link Assert#fail}, because every accelerated host is meant to carry it;</li>
	 *   <li>absent on a host with no GPU at all, which did not declare it →
	 *       {@link Assume}-skip. This is the only case in which a missing resource may decline
	 *       to run, and it is reported as skipped, never as passed.</li>
	 * </ul>
	 *
	 * <p>This is {@link #requireResource(String, String, boolean, ComputeRequirement...)} with
	 * {@link ComputeRequirement#GPU} as the requirement that makes the resource mandatory.</p>
	 *
	 * @param resource         description of the resource, including where it was looked for
	 * @param locationProperty the property or environment variable that declares the
	 *                         resource's location on a host, or {@code null} if there is none
	 * @param available        whether the resource is present
	 * @see #requireLocalResource(String, String, boolean)
	 */
	default void requireResource(String resource, String locationProperty, boolean available) {
		requireResource(resource, locationProperty, available, ComputeRequirement.GPU);
	}

	/**
	 * Makes the calling test fail, skip, or proceed according to whether a resource it needs is
	 * present, with the test choosing which hosts are meant to carry it: a missing resource fails
	 * on a host that declares {@code locationProperty}, and on a host where any of
	 * {@code mandatoryWhereAvailable} is {@link Hardware#isAvailable(ComputeRequirement...)
	 * available}; on any other host it is {@link Assume}-skipped, reported as skipped and never
	 * as passed.
	 *
	 * <p>The requirements name the hosts on which running without the resource is not
	 * tolerable. {@link ComputeRequirement#GPU} alone (the default of
	 * {@link #requireResource(String, String, boolean)}) tolerates its absence on CPU-only hosts.
	 * A test that must never run without its resource passes {@code GPU, CPU}, which every host
	 * provides at least one of, so a missing resource always fails. No requirements at all means
	 * that only a declared location makes the resource mandatory, as
	 * {@link #requireLocalResource(String, String, boolean)} does.</p>
	 *
	 * @param resource                description of the resource, including where it was looked for
	 * @param locationProperty        the property or environment variable that declares the
	 *                                resource's location on a host, or {@code null} if there is none
	 * @param available               whether the resource is present
	 * @param mandatoryWhereAvailable the compute requirements whose availability on this host makes
	 *                                the resource mandatory
	 */
	default void requireResource(String resource, String locationProperty, boolean available,
								 ComputeRequirement... mandatoryWhereAvailable) {
		if (isLocationDeclared(locationProperty)) {
			requireResource(resource, available, true,
					locationProperty + " is set, so this host is meant to carry it");
			return;
		}

		Optional<ComputeRequirement> present = Stream.of(mandatoryWhereAvailable)
				.filter(r -> Hardware.getLocalHardware().isAvailable(r))
				.findFirst();
		requireResource(resource, available, present.isPresent(),
				present.map(r -> r + " is available, so this host is meant to carry it").orElse(""));
	}

	/**
	 * Requires a resource that is a directory, as {@link #requireResource(String, String, boolean)}
	 * does, and additionally fails, on every host, when the directory exists but is empty. An
	 * empty directory is a mount point whose content never arrived (a bind-mount of a missing
	 * host path, or a sync that did not run), not a host that was never meant to have the
	 * resource, so it is never a reason to skip.
	 *
	 * @param resource         description of the resource
	 * @param locationProperty the property or environment variable that declares the
	 *                         directory's location on a host, or {@code null} if there is none
	 * @param directory        the directory the resource is expected in
	 * @return {@code directory}, which is guaranteed to exist and to have at least one entry
	 */
	default File requireResourceDirectory(String resource, String locationProperty, File directory) {
		return requireResourceDirectory(resource, locationProperty, directory, ComputeRequirement.GPU);
	}

	/**
	 * Requires a resource that is a directory, as
	 * {@link #requireResource(String, String, boolean, ComputeRequirement...)} does with the same
	 * requirements, and additionally fails, on every host, when the directory exists but is empty.
	 *
	 * @param resource                description of the resource
	 * @param locationProperty        the property or environment variable that declares the
	 *                                directory's location on a host, or {@code null} if there is none
	 * @param directory               the directory the resource is expected in
	 * @param mandatoryWhereAvailable the compute requirements whose availability on this host makes
	 *                                the directory mandatory
	 * @return {@code directory}, which is guaranteed to exist and to have at least one entry
	 */
	default File requireResourceDirectory(String resource, String locationProperty, File directory,
										  ComputeRequirement... mandatoryWhereAvailable) {
		String description = resource + " " + directory.getAbsolutePath();
		requireResource(description, locationProperty, directory.isDirectory(), mandatoryWhereAvailable);

		String[] entries = directory.list();
		Assert.assertTrue("Required resource " + description + " exists but is empty;"
				+ " the mount or sync that should populate it did not run.",
				entries != null && entries.length > 0);
		return directory;
	}

	/**
	 * Returns the directory a resource lives in, named by {@code locationProperty} or else
	 * {@code defaultDirectory}, after requiring that it holds {@code file}, as
	 * {@link #requireResource(String, String, boolean, ComputeRequirement...)} does with the same
	 * requirements.
	 *
	 * @param locationProperty        the property or environment variable that names the directory
	 * @param defaultDirectory        the directory used when the property is not set
	 * @param file                    a file the directory must hold
	 * @param mandatoryWhereAvailable the compute requirements whose availability on this host makes
	 *                                the resource mandatory
	 * @return the directory
	 */
	default File requireResourceIn(String locationProperty, String defaultDirectory, String file,
								   ComputeRequirement... mandatoryWhereAvailable) {
		File directory = new File(SystemUtils.getProperty(locationProperty, defaultDirectory));
		requireResource(file + " in " + directory.getAbsolutePath(), locationProperty,
				new File(directory, file).isFile(), mandatoryWhereAvailable);
		return directory;
	}

	/**
	 * Makes the calling test fail, skip, or proceed according to whether a resource that no
	 * lane carries by default (model weights, a developer's local data) is present. It differs
	 * from {@link #requireResource(String, String, boolean)} only in that a GPU does not make
	 * the resource mandatory: it is absent → fail only on a host that declares
	 * {@code locationProperty}, and absent anywhere else → {@link Assume}-skip, which is
	 * reported as skipped rather than passed.
	 *
	 * @param resource         description of the resource, including where it was looked for
	 * @param locationProperty the property or environment variable that declares the
	 *                         resource's location on a host, or {@code null} if there is none
	 * @param available        whether the resource is present
	 */
	default void requireLocalResource(String resource, String locationProperty, boolean available) {
		requireResource(resource, locationProperty, available, new ComputeRequirement[0]);
	}

	/**
	 * Returns whether a host declared where a resource lives.
	 *
	 * @param locationProperty the property or environment variable naming the location, or {@code null}
	 * @return whether {@code locationProperty} is set as a system property or environment variable
	 */
	private boolean isLocationDeclared(String locationProperty) {
		return locationProperty != null && SystemUtils.getProperty(locationProperty) != null;
	}

	/**
	 * Fails, skips, or returns for a resource check.
	 *
	 * @param resource     description of the resource
	 * @param available    whether the resource is present
	 * @param required     whether this host is meant to carry the resource
	 * @param requiredWhy  why this host is meant to carry it, used in the failure message
	 */
	private void requireResource(String resource, boolean available, boolean required, String requiredWhy) {
		if (available) return;

		String detail = "Required resource not available: " + resource + ".";
		if (required) {
			Assert.fail(detail + " " + requiredWhy + "; failing rather than reporting a pass for"
					+ " a workload that did not run.");
		}

		Assume.assumeTrue(detail + " This host is not meant to carry it; skipping.", false);
	}

	/**
	 * Creates a {@link TestDepthRule} for use with {@link TestDepth} annotations.
	 * Use this when implementing TestFeatures directly instead of extending
	 * {@link TestSuiteBase}.
	 *
	 * <h2>Usage</h2>
	 * <pre>{@code
	 * public class MyTest implements TestFeatures {
	 *     @Rule public TestDepthRule depthRule = testDepthRule();
	 *
	 *     @Test(timeout = 30000)
	 *     @TestDepth(2)
	 *     public void expensiveTest() {
	 *         // Automatically skipped if depth < 2
	 *     }
	 * }
	 * }</pre>
	 *
	 * @return a new TestDepthRule configured with the current test depth
	 * @see TestDepth
	 * @see TestSuiteBase
	 */
	default TestDepthRule testDepthRule() {
		return new TestDepthRule(testDepth);
	}
}
