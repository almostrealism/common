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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.ArithmeticSequenceComputation;
import org.almostrealism.collect.computations.PackedCollectionRepeat;
import org.almostrealism.collect.computations.TraversableExpressionComputation;
import org.almostrealism.hardware.DestinationEvaluable;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Set;

/**
 * Tests for {@link ArithmeticSequenceComputation} covering value correctness,
 * constructor variants, {@code multiply()}, {@code signature()}, and the
 * instruction-cache isolation regression (different constants must not share
 * a compiled kernel), and the per-axis {@code gridIndex} built from it.
 *
 * @author Michael Murray
 */
public class ArithmeticSequenceComputationTest extends TestSuiteBase implements AllocationTestFeatures {

	// -----------------------------------------------------------------------
	// Value correctness — evaluated via the kernel pipeline
	// -----------------------------------------------------------------------

	/**
	 * Default unit-step sequence: [0, 1, 2, ..., 9].
	 */
	@Test(timeout = 30000)
	public void unitStepFromZero() {
		PackedCollection result =
				new ArithmeticSequenceComputation(shape(10), 0.0).get().evaluate();

		for (int i = 0; i < 10; i++) {
			assertEquals((double) i, result.toDouble(i));
		}
	}

	/**
	 * Unit-step sequence with a non-zero start: [5, 6, 7, 8, 9].
	 */
	@Test(timeout = 30000)
	public void unitStepFromFive() {
		PackedCollection result =
				new ArithmeticSequenceComputation(shape(5), 5.0).get().evaluate();

		for (int i = 0; i < 5; i++) {
			assertEquals(5.0 + i, result.toDouble(i));
		}
	}

	/**
	 * Even-number sequence with step 2: [0, 2, 4, 6, 8].
	 */
	@Test(timeout = 30000)
	public void stepTwo() {
		PackedCollection result =
				new ArithmeticSequenceComputation(shape(5), true, 0.0, 2.0).get().evaluate();

		for (int i = 0; i < 5; i++) {
			assertEquals(2.0 * i, result.toDouble(i));
		}
	}

	/**
	 * Non-zero initial value with custom rate: [10, 12, 14, 16, 18].
	 */
	@Test(timeout = 30000)
	public void customInitialAndRate() {
		PackedCollection result =
				new ArithmeticSequenceComputation(shape(5), true, 10.0, 2.0).get().evaluate();

		for (int i = 0; i < 5; i++) {
			assertEquals(10.0 + 2.0 * i, result.toDouble(i));
		}
	}

	/**
	 * Descending sequence with a negative rate: [100, 90, 80, 70, 60, 50].
	 */
	@Test(timeout = 30000)
	public void negativeRate() {
		PackedCollection result =
				new ArithmeticSequenceComputation(shape(6), true, 100.0, -10.0).get().evaluate();

		for (int i = 0; i < 6; i++) {
			assertEquals(100.0 - 10.0 * i, result.toDouble(i));
		}
	}

	/**
	 * Fractional rate: [0.0, 0.5, 1.0, 1.5, 2.0].
	 */
	@Test(timeout = 30000)
	public void fractionalRate() {
		PackedCollection result =
				new ArithmeticSequenceComputation(shape(5), true, 0.0, 0.5).get().evaluate();

		for (int i = 0; i < 5; i++) {
			assertEquals(0.5 * i, result.toDouble(i));
		}
	}

	/**
	 * Single-element constructor: produces a sequence whose single element equals
	 * the supplied initial value.
	 */
	@Test(timeout = 30000)
	public void singleElementConstructor() {
		double initial = 42.0;
		ArithmeticSequenceComputation seq = new ArithmeticSequenceComputation(initial);

		assertEquals(1, seq.getShape().getTotalSize());
		assertFalse("Single-element constructor should produce non-fixed-count", seq.isFixedCount());

		PackedCollection result = seq.get().evaluate();
		assertEquals(initial, result.toDouble(0));
	}

	// -----------------------------------------------------------------------
	// multiply() — both values and shape
	// -----------------------------------------------------------------------

	/**
	 * {@code multiply()} scales every element: original [1,2,3,4], scaled by 5
	 * should give [5, 10, 15, 20].
	 */
	@Test(timeout = 30000)
	public void multiplyScalesValues() {
		ArithmeticSequenceComputation original =
				new ArithmeticSequenceComputation(shape(4), 1.0);
		CollectionProducer scaled = original.multiply(5.0);

		PackedCollection result = scaled.get().evaluate();
		for (int i = 0; i < 4; i++) {
			assertEquals(5.0 * (1.0 + i), result.toDouble(i));
		}
	}

	/**
	 * {@code multiply()} propagates into both {@code initial} and {@code rate},
	 * so the formula {@code factor * (initial + i * rate)} holds element-wise.
	 */
	@Test(timeout = 30000)
	public void multiplyScalesBothInitialAndRate() {
		double initial = 3.0;
		double rate = 2.0;
		double factor = 4.0;
		ArithmeticSequenceComputation original =
				new ArithmeticSequenceComputation(shape(5), true, initial, rate);
		CollectionProducer scaled = original.multiply(factor);

		assertEquals(initial * factor, scaled.get().evaluate().toDouble(0));
		assertEquals((initial + rate) * factor, scaled.get().evaluate().toDouble(1));
	}

	/**
	 * {@code multiply(0)} produces all zeros regardless of the original values.
	 */
	@Test(timeout = 30000)
	public void multiplyByZeroProducesZeros() {
		ArithmeticSequenceComputation seq =
				new ArithmeticSequenceComputation(shape(6), true, 5.0, 3.0);
		PackedCollection result = seq.multiply(0.0).get().evaluate();

		for (int i = 0; i < 6; i++) {
			assertEquals(0.0, result.toDouble(i));
		}
	}

	/**
	 * {@code multiply(-1)} negates every element.
	 */
	@Test(timeout = 30000)
	public void multiplyByNegativeOne() {
		ArithmeticSequenceComputation seq =
				new ArithmeticSequenceComputation(shape(5), true, 10.0, 2.0);
		PackedCollection result = seq.multiply(-1.0).get().evaluate();

		for (int i = 0; i < 5; i++) {
			assertEquals(-(10.0 + 2.0 * i), result.toDouble(i));
		}
	}

	/**
	 * The result of {@code multiply()} has the same shape as the original.
	 */
	@Test(timeout = 30000)
	public void multiplyPreservesShape() {
		TraversalPolicy shape = shape(7);
		ArithmeticSequenceComputation seq =
				new ArithmeticSequenceComputation(shape, true, 1.0, 1.0);
		CollectionProducer scaled = seq.multiply(2.0);

		assertEquals(shape.getTotalSize(), scaled.getShape().getTotalSize());
	}

	// -----------------------------------------------------------------------
	// isFixedCount()
	// -----------------------------------------------------------------------

	/**
	 * The two-argument constructor (shape, initial) produces a fixed-count sequence.
	 */
	@Test(timeout = 30000)
	public void shapeInitialConstructorIsFixed() {
		ArithmeticSequenceComputation seq =
				new ArithmeticSequenceComputation(shape(10), 0.0);
		assertTrue("shape+initial constructor should be fixed-count", seq.isFixedCount());
	}

	/**
	 * The three-argument constructor (shape, fixedCount=false, initial) respects
	 * the explicit flag.
	 */
	@Test(timeout = 30000)
	public void explicitDynamicCount() {
		ArithmeticSequenceComputation seq =
				new ArithmeticSequenceComputation(shape(10), false, 0.0);
		assertFalse("Explicit fixedCount=false should produce non-fixed-count", seq.isFixedCount());
	}

	/**
	 * The four-argument constructor (shape, fixedCount=true, initial, rate) with
	 * {@code fixedCount=true} produces a fixed-count sequence.
	 */
	@Test(timeout = 30000)
	public void explicitFixedCount() {
		ArithmeticSequenceComputation seq =
				new ArithmeticSequenceComputation(shape(10), true, 0.0, 1.0);
		assertTrue("Explicit fixedCount=true should produce fixed-count", seq.isFixedCount());
	}

	// -----------------------------------------------------------------------
	// signature() — regression and stability
	// -----------------------------------------------------------------------

	/**
	 * Two sequences with the same shape but different rates must have different
	 * signatures, preventing kernel cache collisions.
	 *
	 * <p>This is the direct regression for the bug where {@code computeRopeFreqs}
	 * called with different {@code theta} values but the same {@code (headDim, seqLen)}
	 * returned cached results from the first call because both sequences had identical
	 * signatures.</p>
	 */
	@Test(timeout = 30000)
	public void differentRatesHaveDifferentSignatures() {
		ArithmeticSequenceComputation seqA =
				new ArithmeticSequenceComputation(shape(8), true, 0.0, 1.0);
		ArithmeticSequenceComputation seqB =
				new ArithmeticSequenceComputation(shape(8), true, 0.0, 2.0);

		String sigA = seqA.signature();
		String sigB = seqB.signature();

		Assert.assertNotNull("Signature must not be null", sigA);
		Assert.assertNotEquals(
				"Different rates must produce different signatures to prevent kernel cache collisions",
				sigA, sigB);
	}

	/**
	 * Two sequences with the same shape but different initial values must have
	 * different signatures.
	 */
	@Test(timeout = 30000)
	public void differentInitialsHaveDifferentSignatures() {
		ArithmeticSequenceComputation seqA =
				new ArithmeticSequenceComputation(shape(8), true, 0.0, 1.0);
		ArithmeticSequenceComputation seqB =
				new ArithmeticSequenceComputation(shape(8), true, 5.0, 1.0);

		Assert.assertNotEquals(
				"Different initial values must produce different signatures",
				seqA.signature(), seqB.signature());
	}

	/**
	 * Two sequences with identical parameters must have the same signature,
	 * ensuring legitimate kernel reuse is not broken.
	 */
	@Test(timeout = 30000)
	public void identicalParametersHaveSameSignature() {
		ArithmeticSequenceComputation seqA =
				new ArithmeticSequenceComputation(shape(8), true, 3.0, 1.5);
		ArithmeticSequenceComputation seqB =
				new ArithmeticSequenceComputation(shape(8), true, 3.0, 1.5);

		Assert.assertEquals(
				"Identical parameters must produce the same signature for kernel reuse",
				seqA.signature(), seqB.signature());
	}

	/**
	 * Two sequences with different shapes (but same initial and rate) must have
	 * different signatures.
	 */
	@Test(timeout = 30000)
	public void differentShapesHaveDifferentSignatures() {
		ArithmeticSequenceComputation seqA =
				new ArithmeticSequenceComputation(shape(4), true, 0.0, 1.0);
		ArithmeticSequenceComputation seqB =
				new ArithmeticSequenceComputation(shape(8), true, 0.0, 1.0);

		Assert.assertNotEquals(
				"Different shapes must produce different signatures",
				seqA.signature(), seqB.signature());
	}

	// -----------------------------------------------------------------------
	// Kernel isolation regression — different constants must not share a kernel
	// -----------------------------------------------------------------------

	/**
	 * Evaluating two sequences with different rates must return distinct values,
	 * even when evaluated in the same JVM session where the instruction cache may
	 * already hold a kernel for the same shape.
	 *
	 * <p>This is the end-to-end regression for the kernel cache collision bug:
	 * prior to the {@code signature()} fix, the second evaluation returned the
	 * same values as the first because the cached kernel embedded the first rate
	 * as a literal constant.</p>
	 */
	@Test(timeout = 30000)
	public void differentRatesProduceDifferentValues() {
		PackedCollection result1 =
				new ArithmeticSequenceComputation(shape(5), true, 0.0, 1.0).get().evaluate();
		PackedCollection result2 =
				new ArithmeticSequenceComputation(shape(5), true, 0.0, 3.0).get().evaluate();

		// Element 0 is the same (0 + 0*rate = 0 for both), check element 1+
		boolean anyDifferent = false;
		for (int i = 1; i < 5; i++) {
			if (Math.abs(result1.toDouble(i) - result2.toDouble(i)) > 1e-10) {
				anyDifferent = true;
				break;
			}
		}
		assertTrue("Sequences with different rates must produce different values " +
				"(kernel cache must not return a stale cached result)", anyDifferent);
	}

	/**
	 * Evaluating two sequences with different initial values must return distinct
	 * values.
	 */
	@Test(timeout = 30000)
	public void differentInitialsProduceDifferentValues() {
		PackedCollection result1 =
				new ArithmeticSequenceComputation(shape(5), true, 0.0, 1.0).get().evaluate();
		PackedCollection result2 =
				new ArithmeticSequenceComputation(shape(5), true, 100.0, 1.0).get().evaluate();

		Assert.assertNotEquals(
				"Sequences with different initial values must not return the same element 0",
				result1.toDouble(0), result2.toDouble(0), 1e-10);
	}

	/**
	 * Evaluating the same sequence three times in succession must return the same
	 * values each time (stability under repeated evaluation).
	 */
	@Test(timeout = 30000)
	public void repeatedEvaluationIsStable() {
		ArithmeticSequenceComputation seq =
				new ArithmeticSequenceComputation(shape(6), true, 2.0, 3.0);

		PackedCollection r1 = seq.get().evaluate();
		PackedCollection r2 = seq.get().evaluate();
		PackedCollection r3 = seq.get().evaluate();

		for (int i = 0; i < 6; i++) {
			assertEquals(r1.toDouble(i), r2.toDouble(i));
			assertEquals(r1.toDouble(i), r3.toDouble(i));
		}
	}

	// -----------------------------------------------------------------------
	// integers() factory — via CollectionFeatures
	// -----------------------------------------------------------------------

	/**
	 * {@code integers(from, to)} must produce the range {@code [from, from+1, ..., to-1]}.
	 */
	@Test(timeout = 30000)
	public void integersFactoryRange() {
		PackedCollection result = integers(3, 8).get().evaluate();
		assertEquals(5, result.getMemLength());
		for (int i = 0; i < 5; i++) {
			assertEquals(3.0 + i, result.toDouble(i));
		}
	}

	/**
	 * {@code integers(0, n)} must produce {@code [0, 1, 2, ..., n-1]}.
	 */
	@Test(timeout = 30000)
	public void integersFactoryFromZero() {
		int n = 10;
		PackedCollection result = integers(0, n).get().evaluate();
		assertEquals(n, result.getMemLength());
		for (int i = 0; i < n; i++) {
			assertEquals((double) i, result.toDouble(i));
		}
	}

	/**
	 * Multiplying an {@code integers()} result by a scale factor must apply
	 * the factor to every element.
	 */
	@Test(timeout = 30000)
	public void integersMultiplied() {
		double factor = -2.5 * Math.log(10000.0) / 8.0;
		int len = 4;
		PackedCollection result = integers(0, len).multiply(factor).get().evaluate();
		for (int i = 0; i < len; i++) {
			assertEquals(i * factor, result.toDouble(i), 1e-6);
		}
	}

	/**
	 * {@code gridIndex(shape(rows, columns), axis)} gives every element its row (axis 0) or its
	 * column (axis 1). The row length 237 is one for which {@code floor(k * 237 / 237.0)} is not
	 * exact on every backend, so the first element of each row is checked explicitly.
	 */
	@Test(timeout = 30000)
	public void indicesAlongEachAxisOfAGrid() {
		int rows = 4;
		int columns = 237;

		PackedCollection rowIndex = gridIndex(shape(rows, columns), 0).evaluate();
		PackedCollection columnIndex = gridIndex(shape(rows, columns), 1).evaluate();
		assertEquals(rows * columns, rowIndex.getMemLength());
		assertEquals(rows * columns, columnIndex.getMemLength());

		for (int r = 0; r < rows; r++) {
			for (int c = 0; c < columns; c++) {
				assertEquals(r, rowIndex.toDouble(r * columns + c));
				assertEquals(c, columnIndex.toDouble(r * columns + c));
			}
		}
	}

	/**
	 * For a three-dimensional shape the middle axis repeats each position across the inner
	 * axis and repeats that block across the outer axis.
	 */
	@Test(timeout = 30000)
	public void indicesAlongTheMiddleAxis() {
		PackedCollection result = gridIndex(shape(2, 3, 4), 1).evaluate();
		assertEquals(24, result.getMemLength());

		for (int i = 0; i < 2; i++) {
			for (int j = 0; j < 3; j++) {
				for (int k = 0; k < 4; k++) {
					assertEquals(j, result.toDouble((i * 3 + j) * 4 + k));
				}
			}
		}
	}

	/** For a one-dimensional shape the only axis has nothing to repeat over, so the result is the sequence itself. */
	@Test(timeout = 30000)
	public void indicesOfAOneDimensionalShape() {
		PackedCollection result = gridIndex(shape(7), 0).evaluate();
		assertEquals(7, result.getMemLength());

		for (int i = 0; i < 7; i++) {
			assertEquals(i, result.toDouble(i));
		}
	}

	/** A negative axis is refused rather than being read as an offset from the last axis. */
	@Test(timeout = 10000)
	public void indicesRefusesANegativeAxis() {
		try {
			gridIndex(shape(2, 3), -1);
			Assert.fail("axis -1 must be refused");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("axis -1"));
		}
	}

	/** An axis outside the shape is refused before any computation is built. */
	@Test(timeout = 10000)
	public void indicesRefusesAnAxisOutsideTheShape() {
		try {
			gridIndex(shape(2, 3), 2);
			Assert.fail("axis 2 of a two-dimensional shape must be refused");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("axis 2"));
		}
	}

	/**
	 * A sequence larger than the constant-isolation threshold is not an isolation target:
	 * it is a closed-form function of the index, and materializing it would round indices
	 * past the single-precision range before a consumer such as {@code mod} reads them.
	 */
	@Test(timeout = 30000)
	public void largeSequenceIsNotIsolationTarget() {
		long size = TraversableExpressionComputation.isolationConstantSizeThreshold * 2;
		ArithmeticSequenceComputation sequence =
				new ArithmeticSequenceComputation(shape((int) size), 0.0);
		Assert.assertTrue(sequence.isConstant());
		Assert.assertFalse(sequence.isIsolationTarget(ProcessContext.base()));
	}

	/**
	 * A large repeat of a sequence, directly or through a reshape, is as cheap to inline as the
	 * sequence and is not isolated for its size, while a repeat of a constant that is itself worth
	 * storing (the sine of a sequence) still is.
	 */
	@Test(timeout = 30000)
	public void largeRepeatOfSequenceIsNotIsolationTarget() {
		int repeat = Math.toIntExact(TraversableExpressionComputation.isolationConstantSizeThreshold);
		CollectionProducer sequence = integers(0, 8).traverse(0);
		PackedCollectionRepeat direct = new PackedCollectionRepeat(repeat, sequence);
		PackedCollectionRepeat reshaped = new PackedCollectionRepeat(repeat, sequence.reshape(shape(2, 4)).traverse(0));
		PackedCollectionRepeat table = new PackedCollectionRepeat(repeat, sin(integers(0, 8)).traverse(0));

		Assert.assertTrue(direct.isConstant());
		Assert.assertFalse(direct.isIsolationTarget(ProcessContext.base()));
		Assert.assertTrue(reshaped.isConstant());
		Assert.assertFalse(reshaped.isIsolationTarget(ProcessContext.base()));
		Assert.assertTrue(table.isIsolationTarget(ProcessContext.base()));
	}

	/**
	 * A reshape answers as the producer it reshapes: a reshape of a table worth storing (the sine
	 * of a sequence) stays materializable, so a large repeat of it is still isolated, while a
	 * reshape of a bare sequence is not materializable.
	 */
	@Test(timeout = 30000)
	public void reshapeOfMaterializableTableIsStillIsolated() {
		int repeat = Math.toIntExact(TraversableExpressionComputation.isolationConstantSizeThreshold);
		CollectionProducer table = sin(integers(0, 8)).reshape(shape(2, 4));
		CollectionProducer sequence = integers(0, 8).reshape(shape(2, 4));

		Assert.assertTrue(table.isMaterializableConstant());
		Assert.assertFalse(sequence.isMaterializableConstant());

		PackedCollectionRepeat repeated = new PackedCollectionRepeat(repeat, table.traverse(0));
		Assert.assertTrue(repeated.isConstant());
		Assert.assertTrue(repeated.isIsolationTarget(ProcessContext.base()));
	}

	/**
	 * Being constant and being worth storing are different properties. A sequence, a fill and a
	 * zeros are constant but not materializable, the sine of a sequence is both, and a value read
	 * from a caller's collection is neither, since only a constant can be materializable.
	 */
	@Test(timeout = 30000)
	public void materializableIsNarrowerThanConstant() {
		int size = 8;
		List<CollectionProducer> cheap = List.of(integers(0, size), c(2.0), zeros(shape(size)));

		for (CollectionProducer producer : cheap) {
			Assert.assertTrue(producer.isConstant());
			Assert.assertFalse(producer.isMaterializableConstant());
		}

		CollectionProducer table = sin(integers(0, size));
		Assert.assertTrue(table.isConstant());
		Assert.assertTrue(table.isMaterializableConstant());

		try (PackedCollection values = new PackedCollection(shape(size))) {
			CollectionProducer variable = sin(cp(values));
			Assert.assertFalse(variable.isConstant());
			Assert.assertFalse(variable.isMaterializableConstant());
		}
	}

	/**
	 * A comparison answers as its inputs: a large grid comparing the positions of a sequence with
	 * each other is as cheap to inline as the positions and is not isolated for its size, while a
	 * comparison that reads a table worth storing (the sine of a sequence) still is.
	 */
	@Test(timeout = 30000)
	public void comparisonOfPositionsIsNotIsolationTarget() {
		int size = 256;
		CollectionProducer other = repeat(size, integers(0, size).traverse(0)).reshape(shape(size, size));
		CollectionProducer own = repeat(size, integers(0, size).traverse(1)).reshape(shape(size, size));
		CollectionProducer earlier = lessThan(other, own, c(1.0), c(0.0));
		CollectionProducer sines = lessThan(sin(other), own, c(1.0), c(0.0));

		Assert.assertTrue(size * size > TraversableExpressionComputation.isolationConstantSizeThreshold);
		Assert.assertTrue(earlier.isConstant());
		Assert.assertFalse(earlier.isMaterializableConstant());
		Assert.assertFalse(((Process<?, ?>) earlier).isIsolationTarget(ProcessContext.base()));
		Assert.assertTrue(sines.isMaterializableConstant());
		Assert.assertTrue(((Process<?, ?>) sines).isIsolationTarget(ProcessContext.base()));
	}

	/**
	 * The evaluable of a sequence provides a destination of its own shape and accepts it, so an
	 * operation that evaluates the sequence as one of its arguments owns the result; evaluating
	 * into that destination through a {@link DestinationEvaluable} writes the whole sequence.
	 */
	@Test(timeout = 30000)
	public void evaluatesIntoTheDestinationItProvides() {
		Evaluable<PackedCollection> sequence = new ArithmeticSequenceComputation(shape(6), true, 3.0, 2.0).get();
		PackedCollection destination = (PackedCollection) sequence.createDestinationFor();

		try {
			Assert.assertEquals(6, destination.getMemLength());
			Assert.assertTrue(sequence.acceptsDestination(destination));

			PackedCollection result = new DestinationEvaluable<>(sequence, destination).evaluate();
			Assert.assertSame(destination, result);
			for (int i = 0; i < 6; i++) {
				assertEquals(3.0 + 2.0 * i, result.toDouble(i));
			}
		} finally {
			destination.destroy();
		}
	}

	/**
	 * A destination that does not hold exactly one sequence is evaluated element by element: a bank
	 * whose elements each hold one receives it in every element, and one whose elements are longer
	 * or shorter is refused rather than partly written.
	 */
	@Test(timeout = 30000)
	public void refusesADestinationWhoseElementsItDoesNotFill() {
		Evaluable<PackedCollection> sequence = new ArithmeticSequenceComputation(shape(6), true, 3.0, 2.0).get();

		try (PackedCollection bank = new PackedCollection(shape(2, 6).traverse(1));
			 PackedCollection longer = new PackedCollection(7);
			 PackedCollection shorter = new PackedCollection(5)) {
			new DestinationEvaluable<>(sequence, bank).evaluate();
			for (int i = 0; i < 12; i++) {
				assertEquals(3.0 + 2.0 * (i % 6), bank.toDouble(i));
			}

			Assert.assertThrows(IllegalArgumentException.class,
					() -> new DestinationEvaluable<>(sequence, longer).evaluate());
			Assert.assertThrows(IllegalArgumentException.class,
					() -> new DestinationEvaluable<>(sequence, shorter).evaluate());
		}
	}

	/**
	 * The host evaluable sizes a destination exactly as the computation itself does, for a
	 * fixed and for a dynamic count, so the two evaluables of one sequence cannot disagree on
	 * a destination; and it refuses a destination whose length differs from one sequence.
	 */
	@Test(timeout = 30000)
	public void sizesDestinationsAsTheComputationDoes() {
		for (boolean fixedCount : new boolean[] { true, false }) {
			ArithmeticSequenceComputation computation =
					new ArithmeticSequenceComputation(shape(6), fixedCount, 3.0, 2.0);
			Evaluable<PackedCollection> sequence = computation.get();

			for (int len : new int[] { 6, 24 }) {
				try (PackedCollection expected = computation.createDestination(len);
					 PackedCollection actual = (PackedCollection) sequence.createDestination(len)) {
					Assert.assertEquals("fixedCount=" + fixedCount + ", len=" + len,
							expected.getShape(), actual.getShape());
				}
			}

			try (PackedCollection own = (PackedCollection) sequence.createDestinationFor();
				 PackedCollection batch = computation.createDestination(24);
				 PackedCollection shorter = new PackedCollection(5)) {
				Assert.assertEquals(computation.getShape(), own.getShape());
				Assert.assertTrue(sequence.acceptsDestination(own));
				Assert.assertEquals(!fixedCount, batch.getMemLength() != 6);
				Assert.assertEquals(fixedCount, sequence.acceptsDestination(batch));
				Assert.assertFalse(sequence.acceptsDestination(shorter));
				Assert.assertFalse(sequence.acceptsDestination(null));
			}
		}
	}

	/**
	 * The host evaluable and the compiled evaluable of one sequence accept the same destinations:
	 * the one holding exactly one sequence, and none that is shorter, down to a single element,
	 * or longer. Neither answers by failing.
	 */
	@Test(timeout = 60000)
	public void bothEvaluablesAcceptTheSameDestinations() {
		boolean original = ArithmeticSequenceComputation.enableKernel;

		try {
			for (boolean kernel : new boolean[] { false, true }) {
				ArithmeticSequenceComputation.enableKernel = kernel;

				for (boolean fixedCount : new boolean[] { true, false }) {
					Evaluable<PackedCollection> sequence =
							new ArithmeticSequenceComputation(shape(6), fixedCount, 3.0, 2.0).get();

					for (int len : new int[] { 1, 5, 6, 7, 12 }) {
						try (PackedCollection destination = new PackedCollection(len)) {
							Assert.assertEquals("kernel=" + kernel + ", fixedCount=" + fixedCount + ", len=" + len,
									len == 6, sequence.acceptsDestination(destination));
						}
					}
				}
			}
		} finally {
			ArithmeticSequenceComputation.enableKernel = original;
		}
	}

	/**
	 * When the destination is too short for the sequence, evaluating into it fails, and the
	 * collection the values were generated in is still released rather than left to nobody.
	 */
	@Test(timeout = 30000)
	public void releasesTheGeneratedValuesWhenTheCopyFails() {
		Evaluable<PackedCollection> sequence = new ArithmeticSequenceComputation(shape(6), true, 3.0, 2.0).get();

		try (PackedCollection shorter = new PackedCollection(5)) {
			Set<NativeRef<?>> baseline = allocatedBlocks();

			try {
				sequence.into(shorter).evaluate();
				Assert.fail("A destination shorter than the sequence must be refused");
			} catch (IllegalArgumentException expected) {
				Assert.assertEquals(0, allocatedSince(baseline));
			}
		}
	}
}
