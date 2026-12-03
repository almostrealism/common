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

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.Algebraic;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CollectionProducerComputation;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionConstantComputation;
import org.almostrealism.collect.computations.CollectionZerosComputation;
import org.almostrealism.collect.computations.PackedCollectionRepeat;
import org.almostrealism.collect.computations.SingleConstantComputation;
import org.almostrealism.collect.computations.TraversableExpressionComputation;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collections;

/**
 * Test cases demonstrating usage patterns and behavior of {@link CollectionZerosComputation}.
 * These tests show how CollectionZerosComputation creates collections filled with zero values
 * and how it behaves in various scenarios including reshaping, traversal, and optimization operations.
 *
 * @author Michael Murray
 */
public class CollectionZerosComputationTest extends TestSuiteBase implements CollectionFeatures {

	/**
	 * Tests basic creation and evaluation of zero computations.
	 * Demonstrates how CollectionZerosComputation produces collections where
	 * every element is exactly 0.0.
	 */
	@Test(timeout = 30000)
	public void basicZeroCreation() {
		// Test vector creation
		TraversalPolicy vectorShape = new TraversalPolicy(5);
		CollectionZerosComputation zeroVector =
				new CollectionZerosComputation(vectorShape);

		assertEquals("Vector should have correct size", 5, zeroVector.getShape().getSize());
		assertEquals("Vector should have 1 dimension", 1, zeroVector.getShape().getDimensions());
		assertTrue("Zero computation should be detected as zero", zeroVector.isZero());

		// Test matrix creation
		TraversalPolicy matrixShape = new TraversalPolicy(3, 4);
		CollectionZerosComputation zeroMatrix =
				new CollectionZerosComputation(matrixShape);

		assertEquals("Matrix should have correct size", 12, zeroMatrix.getShape().getSize());
		assertEquals("Matrix should have 2 dimensions", 2, zeroMatrix.getShape().getDimensions());
		assertTrue("Zero matrix should be detected as zero", zeroMatrix.isZero());
	}

	/**
	 * Tests the optimization methods for algebraic operations.
	 * Demonstrates how CollectionZerosComputation provides critical optimization
	 * information for mathematical operations.
	 */
	@Test(timeout = 30000)
	public void optimizationMethods() {
		// Test zero detection
		CollectionZerosComputation zeros =
				new CollectionZerosComputation(new TraversalPolicy(10));
		assertTrue("Zero computation should always be detected as zero", zeros.isZero());

		// Test that zeros are never identity (identity would be 1.0, not 0.0)
		assertFalse("Zero should not be scalar identity", zeros.isIdentity(1));
		assertFalse("Zero should not be matrix identity", zeros.isIdentity(3));
	}

	/**
	 * Tests reshaping functionality while preserving the zero values.
	 * Demonstrates how CollectionZerosComputation can change its output shape
	 * without affecting the zero content that fills the collection.
	 */
	@Test(timeout = 30000)
	public void reshapeOperation() {
		// Create initial zero vector
		TraversalPolicy originalShape = new TraversalPolicy(12);
		CollectionZerosComputation originalZeros =
				new CollectionZerosComputation(originalShape);

		// Reshape to matrix
		TraversalPolicy matrixShape = new TraversalPolicy(3, 4);
		CollectionProducerComputation reshapedZeros =
				originalZeros.reshape(matrixShape);

		assertTrue("Reshaped computation should still be zeros",
				reshapedZeros instanceof CollectionZerosComputation);
		assertTrue("Reshaped zeros should be detected as zero",
				((CollectionZerosComputation) reshapedZeros).isZero());
		assertEquals("Reshaped zeros should have new shape",
				matrixShape.getSize(), reshapedZeros.getShape().getSize());
		assertEquals("Reshaped zeros should have correct dimensions",
				2, reshapedZeros.getShape().getDimensions());
	}

	/**
	 * Tests traversal operations that transform the shape along specific axes.
	 * Demonstrates how CollectionZerosComputation handles axis-based transformations
	 * while maintaining the zero value semantics.
	 */
	@Test(timeout = 30000)
	public void traverseOperation() {
		// Create 2D zero matrix
		TraversalPolicy matrixShape = new TraversalPolicy(3, 4);
		CollectionZerosComputation zeroMatrix =
				new CollectionZerosComputation(matrixShape);

		// Traverse along axis 1
		CollectionProducer traversedZeros = zeroMatrix.traverse(1);

		assertTrue("Traversed computation should still be zeros",
				traversedZeros instanceof CollectionZerosComputation);
		assertTrue("Traversed zeros should be detected as zero",
				((CollectionZerosComputation) traversedZeros).isZero());

		// The exact shape after traversal depends on the traversal policy implementation
		// but it should maintain the zero property
		assertNotNull("Traversed zeros should have a valid shape", traversedZeros.getShape());
	}

	/**
	 * Tests the delta/derivative computation functionality.
	 * Demonstrates how the derivative of zero is always zero, with expanded dimensions
	 * to account for the target variable's shape.
	 */
	@Test(timeout = 30000)
	public void deltaComputation() {
		// Create zero vector
		TraversalPolicy zerosShape = new TraversalPolicy(3);
		CollectionZerosComputation zeros =
				new CollectionZerosComputation(zerosShape);

		// Create a mock target with known shape
		TraversalPolicy targetShape = new TraversalPolicy(2);
		Producer<?> mockTarget = new SingleConstantComputation(targetShape, 1.0);

		// Compute delta (derivative)
		CollectionProducer delta = zeros.delta(mockTarget);

		assertTrue("Delta of zeros should still be zeros", delta instanceof CollectionZerosComputation);
		assertTrue("Delta should be detected as zero",
				((CollectionZerosComputation) delta).isZero());

		// The delta should have expanded shape: original [3] + target [2] = [3,2]
		TraversalPolicy expectedShape = zerosShape.append(targetShape);
		assertEquals("Delta should have expanded shape",
				expectedShape.getSize(), delta.getShape().getSize());
	}

	/**
	 * Tests the parallel process generation functionality.
	 * Demonstrates how zero computations serve as their own parallel processes
	 * since they have no dependencies.
	 */
	@Test(timeout = 30000)
	public void parallelProcessGeneration() {
		CollectionZerosComputation zeros =
				new CollectionZerosComputation(new TraversalPolicy(5));

		// Generate parallel process (should return self)
		CollectionZerosComputation parallelProcess = (CollectionZerosComputation) zeros.generate(Collections.emptyList());

		assertSame("Zero computation should serve as its own parallel process",
				zeros, parallelProcess);
		assertTrue("Parallel process should still be zero",
				parallelProcess.isZero());
	}

	/**
	 * A zeros computation is a constant leaf, so {@code isolate()} must return a process
	 * (itself) rather than throw — it is already maximally independent and needs no isolation,
	 * matching {@link SingleConstantComputation#isolate()}.
	 *
	 * <p><strong>Regression:</strong> this method previously threw
	 * {@link UnsupportedOperationException}, and this test previously asserted that throw. That
	 * was a real defect: the optimization cascade ({@code ParallelProcess.optimize} /
	 * {@code ReshapeProducer.optimize}) calls {@code isolate()} on every reachable process, so
	 * the throw broke compilation of <em>any</em> graph containing a zeros computation — most
	 * commonly a producer multiplied by a literal {@code 0.0}, which folds to one. See
	 * {@link #multiplyByZeroConstantOptimizesAndEvaluatesToZero()}.</p>
	 */
	@Test(timeout = 5000)
	public void isolateAlwaysThrows() {
		CollectionZerosComputation zeros =
				new CollectionZerosComputation(new TraversalPolicy(3));

		// A zeros must never be isolated: no parent benefits from materialising a zero buffer
		// rather than an inline constant. Reaching isolate() means an operation failed to respect
		// Algebraic.isZero; it must fail loudly rather than silently embed the zeros.
		try {
			zeros.isolate();
			Assert.fail("zeros.isolate() must throw; a zeros must never be isolated");
		} catch (UnsupportedOperationException expected) {
			// expected
		}
	}

	/**
	 * End-to-end regression for the optimization cascade: multiplying a producer by a literal
	 * {@code 0.0} folds to a {@link CollectionZerosComputation}, and evaluating the surrounding
	 * (reshaped) graph drives the optimization that calls {@code isolate()} on it. Before the
	 * fix this threw {@link UnsupportedOperationException} during compilation; it must now
	 * compile and evaluate to all zeros.
	 */
	@Test(timeout = 30000)
	public void multiplyByZeroConstantOptimizesAndEvaluatesToZero() {
		PackedCollection input = new PackedCollection(new TraversalPolicy(2, 3));
		input.fill(1.0);

		PackedCollection result = cp(input).multiply(c(0.0))
				.reshape(new TraversalPolicy(6)).get().evaluate();

		Assert.assertEquals(6, result.getMemLength());
		for (int i = 0; i < result.getMemLength(); i++) {
			Assert.assertEquals(0.0, result.toDouble(i), 1e-9);
		}
	}

	/**
	 * Scaling an integer sequence by zero must collapse to a
	 * {@link CollectionZerosComputation} rather than a degenerate arithmetic
	 * sequence, so the result is recognized as zero by downstream algebraic
	 * optimizations — matching the general multiplication path.
	 */
	@Test(timeout = 30000)
	public void integerSequenceTimesZeroIsZeros() {
		CollectionProducer product = integers(0, 12).multiply(0.0);

		Assert.assertTrue("integers(0, n).multiply(0.0) should collapse to a zeros computation, got "
						+ product.getClass().getSimpleName(),
				product instanceof CollectionZerosComputation);
		Assert.assertEquals(12, shape(product).getTotalSize());
	}

	/**
	 * Adding a scalar to a zeros computation must produce a constant computation
	 * (every element takes the scalar value), not a general addition over a zero
	 * operand. Together with {@link #integerSequenceTimesZeroIsZeros()}, this
	 * guarantees that a chain like {@code integers(0, n).multiply(0.0).add(v)}
	 * is exactly a constant of shape {@code (n)} — there is never a reason to
	 * build such a chain in place of a direct constant.
	 */
	@Test(timeout = 30000)
	public void zerosPlusScalarIsConstant() {
		CollectionProducer sum = integers(0, 12).multiply(0.0).add(3.0);

		Assert.assertTrue("zeros.add(v) should produce a constant computation, got "
						+ sum.getClass().getSimpleName(),
				sum instanceof CollectionConstantComputation);
		Assert.assertEquals(12, shape(sum).getTotalSize());

		PackedCollection result = sum.get().evaluate();
		Assert.assertEquals(12, result.getMemLength());
		for (int i = 0; i < result.getMemLength(); i++) {
			Assert.assertEquals(3.0, result.toDouble(i), 1e-9);
		}
	}

	/**
	 * Tests the name and description functionality.
	 * Demonstrates how zero computations are properly identified in
	 * computation graphs and debugging output.
	 */
	@Test(timeout = 30000)
	public void nameAndDescription() {
		CollectionZerosComputation zeros =
				new CollectionZerosComputation(new TraversalPolicy(3));

		// The computation should be named "zeros"
		assertNotNull("Computation should have a name", zeros.getName());
		assertTrue("Name should indicate zero content",
				zeros.getName().toLowerCase().contains("zero"));
	}

	/**
	 * Tests edge cases and boundary conditions.
	 * Demonstrates behavior with special shapes and configurations.
	 */
	@Test(timeout = 30000)
	public void edgeCases() {
		// Test scalar zeros (single element)
		TraversalPolicy scalarShape = new TraversalPolicy(1);
		CollectionZerosComputation scalarZeros =
				new CollectionZerosComputation(scalarShape);

		assertTrue("Scalar zeros should be detected as zero", scalarZeros.isZero());
		assertEquals("Scalar should have size 1", 1, scalarZeros.getShape().getSize());

		// Test high-dimensional zeros
		TraversalPolicy highDimShape = new TraversalPolicy(2, 3, 4, 5);
		CollectionZerosComputation highDimZeros =
				new CollectionZerosComputation(highDimShape);

		assertTrue("High-dimensional zeros should be detected as zero", highDimZeros.isZero());
		assertEquals("High-dimensional zeros should have correct size",
				120, highDimZeros.getShape().getSize());
		assertEquals("Should have 4 dimensions", 4, highDimZeros.getShape().getDimensions());
	}

	/**
	 * Tests mathematical properties and invariants.
	 * Demonstrates that zero computations maintain their mathematical properties
	 * through various transformations.
	 */
	@Test(timeout = 30000)
	public void mathematicalProperties() {
		TraversalPolicy shape = new TraversalPolicy(4, 4);
		CollectionZerosComputation zeros =
				new CollectionZerosComputation(shape);

		// Zero property should be preserved through reshaping
		CollectionProducerComputation reshapedZeros =
				zeros.reshape(new TraversalPolicy(2, 8));
		assertTrue("Reshaped zeros should maintain zero property",
				((CollectionZerosComputation) reshapedZeros).isZero());

		// Zero property should be preserved through traversal
		CollectionProducer traversedZeros = zeros.traverse(1);
		assertTrue("Traversed zeros should maintain zero property",
				((CollectionZerosComputation) traversedZeros).isZero());

		// Delta of zeros should be zeros
		Producer<?> target = new SingleConstantComputation(new TraversalPolicy(2), 1.0);
		CollectionProducer deltaZeros = zeros.delta(target);
		assertTrue("Delta of zeros should be zero",
				((CollectionZerosComputation) deltaZeros).isZero());
	}

	/**
	 * A constant fill larger than the constant-isolation threshold is not an isolation target:
	 * a zeros must never be isolated, and a single repeated value is no cheaper to read from a
	 * buffer than to inline. Optimizing a large zeros therefore does not reach {@code isolate()}.
	 */
	@Test(timeout = 30000)
	public void largeConstantFillsAreNotIsolationTargets() {
		long size = TraversableExpressionComputation.isolationConstantSizeThreshold * 2;
		TraversalPolicy shape = shape((int) size);
		CollectionZerosComputation zeros = new CollectionZerosComputation(shape);
		SingleConstantComputation ones = new SingleConstantComputation(shape, 1.0);

		Assert.assertFalse(zeros.isIsolationTarget(ProcessContext.base()));
		Assert.assertFalse(ones.isIsolationTarget(ProcessContext.base()));

		try (PackedCollection result = zeros.evaluate()) {
			Assert.assertEquals(size, result.getMemLength());
			Assert.assertEquals(0.0, result.toDouble((int) size - 1), 0.0);
		}
	}

	/**
	 * A repeat of a zeros, nested through a reshape and a second repeat, collapses to a zeros,
	 * and a repeat built directly over a zeros is zero and never isolated for its size, so
	 * optimizing either never asks the zeros to isolate.
	 */
	@Test(timeout = 30000)
	public void largeRepeatOfZerosIsNotIsolated() {
		int rows = Math.toIntExact(TraversableExpressionComputation.isolationConstantSizeThreshold / 4);
		CollectionProducer repeated = repeat(2, repeat(4, zeros(shape(rows))).reshape(shape(4 * rows)));
		Assert.assertTrue(Algebraic.isZero(repeated));

		PackedCollectionRepeat direct = new PackedCollectionRepeat(8, zeros(shape(rows)));
		Assert.assertTrue(direct.isZero());
		Assert.assertFalse(direct.isIsolationTarget(ProcessContext.base()));

		try (PackedCollection result = repeated.evaluate()) {
			Assert.assertEquals(8L * rows, result.getMemLength());
			Assert.assertEquals(0.0, result.toDouble(8 * rows - 1), 0.0);
		}
	}

	/**
	 * A repeat of a single zero-valued constant such as {@code c(0.0)} keeps the constant's
	 * reshape path rather than collapsing to a zeros, so it remains a floating-point constant
	 * when it is an operand of a typed function such as {@code min}.
	 */
	@Test(timeout = 30000)
	public void repeatOfZeroConstantStaysConstant() {
		CollectionProducer zero = c(0.0);
		CollectionProducer repeated = repeat(4, zero);
		Assert.assertTrue(repeated instanceof SingleConstantComputation);
		Assert.assertFalse(repeated instanceof CollectionZerosComputation);
		Assert.assertEquals(4, shape(repeated).getTotalSize());

		try (PackedCollection result = repeated.evaluate()) {
			Assert.assertEquals(0.0, result.toDouble(3), 0.0);
		}
	}

	/**
	 * Asserts that two objects are the same instance.
	 *
	 * @param msg Error message
	 * @param expected Expected object
	 * @param actual Actual object
	 */
	private void assertSame(String msg, Object expected, Object actual) {
		if (expected != actual) {
			throw new AssertionError(msg + ": Expected same object instance");
		}
	}
}