/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.hardware.mem;

import io.almostrealism.relation.Evaluable;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationEvaluable;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.instructions.ComputableInstructionSetManager;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

/**
 * Tests that evaluating a computation into memory it also reads gives the values an evaluation
 * into separate memory gives. A kernel that reads elements of the output other than the one it is
 * about to write is given a copy of them by {@link MemoryReplacementManager}, while an element-wise
 * kernel, for which no element is read after it is replaced, still runs without one.
 */
public class OverlappingOutputTest extends TestSuiteBase {
	/** Number of elements evaluated, longer than a folded argument may be, so each is a kernel argument. */
	private static final int LENGTH = 4 * MemoryDataArgumentMap.maxAggregateLength;

	/**
	 * Evaluates a computation into separate memory and then into its own input, both with and
	 * without optimizing it, and asserts that every result is the same.
	 *
	 * @param length      the number of elements of the input and of the result
	 * @param computation the computation of the result from the input
	 */
	private void assertSameInPlace(int length, Function<CollectionProducer, CollectionProducer> computation) {
		try (PackedCollection original = new PackedCollection(shape(length)).randFill();
			 PackedCollection expected = new PackedCollection(shape(length));
			 PackedCollection optimized = new PackedCollection(shape(length));
			 PackedCollection direct = new PackedCollection(shape(length))) {
			computation.apply(cp(original)).into(expected.each()).evaluate();

			optimized.setFrom(0, original);
			computation.apply(cp(optimized)).into(optimized.each()).evaluate();

			direct.setFrom(0, original);
			computation.apply(cp(direct)).get().into(direct.each()).evaluate();

			for (int i = 0; i < length; i++) {
				Assert.assertEquals("optimized element " + i, expected.toDouble(i), optimized.toDouble(i), 1e-6);
				Assert.assertEquals("unoptimized element " + i, expected.toDouble(i), direct.toDouble(i), 1e-6);
			}
		}
	}

	/** Every component of a normalized vector depends on the length of the original one. */
	@Test(timeout = 60000)
	public void normalizationIntoItsInput() {
		Vector v = new Vector(3.0, 4.0, 12.0);
		normalize(cp(v)).get().into(v).evaluate();

		Assert.assertEquals(3.0 / 13.0, v.toDouble(0), 1e-6);
		Assert.assertEquals(4.0 / 13.0, v.toDouble(1), 1e-6);
		Assert.assertEquals(12.0 / 13.0, v.toDouble(2), 1e-6);
	}

	/** The last half of a reversal reads elements the first half has replaced. */
	@Test(timeout = 60000)
	public void gatherIntoItsInput() {
		assertSameInPlace(LENGTH, x -> c(shape(LENGTH), x, integers(0, LENGTH).multiply(-1).add(LENGTH - 1)));
	}

	/** Every element of a matrix product depends on a whole row of the input. */
	@Test(timeout = 60000)
	public void matrixProductIntoItsInput() {
		int size = 24;
		try (PackedCollection weights = new PackedCollection(shape(size, size)).randFill()) {
			assertSameInPlace(size * size, x ->
					matmul(cp(weights), x.reshape(shape(size, size))).reshape(shape(size * size)));
		}
	}

	/**
	 * An element-wise computation is not element-wise in shared memory when the output begins at
	 * another element than the input: here each result replaces the next element to be read.
	 */
	@Test(timeout = 60000)
	public void elementwiseIntoShiftedInput() {
		try (PackedCollection data = new PackedCollection(shape(LENGTH + 1)).randFill();
			 PackedCollection original = new PackedCollection(shape(LENGTH + 1))) {
			original.setFrom(0, data);

			cp(data.range(shape(LENGTH))).multiply(2.0)
					.into(data.range(shape(LENGTH), 1).each()).evaluate();

			Assert.assertEquals(original.toDouble(0), data.toDouble(0), 0.0);
			for (int i = 0; i < LENGTH; i++) {
				Assert.assertEquals("element " + i, 2.0 * original.toDouble(i), data.toDouble(i + 1), 1e-6);
			}
		}
	}

	/**
	 * The instructions of an element-wise sum record neither operand as read apart from the
	 * output, so evaluating it into one of them makes no copy, and it gives the sum.
	 */
	@Test(timeout = 60000)
	public void elementwiseIsNotReadApart() {
		try (PackedCollection x = new PackedCollection(shape(LENGTH)).randFill();
			 PackedCollection y = new PackedCollection(shape(LENGTH)).randFill();
			 PackedCollection original = new PackedCollection(shape(LENGTH))) {
			original.setFrom(0, x);

			Evaluable<PackedCollection> sum = cp(x).add(cp(y)).get();
			Assert.assertEquals("no operand is read apart", 0, countReadApart(sum));

			sum.into(x.each()).evaluate();
			for (int i = 0; i < LENGTH; i++) {
				Assert.assertEquals("element " + i, original.toDouble(i) + y.toDouble(i), x.toDouble(i), 1e-6);
			}
		}
	}

	/** The instructions of an unoptimized normalization record its input as read apart from the output. */
	@Test(timeout = 60000)
	public void reductionIsReadApart() {
		try (PackedCollection x = new PackedCollection(shape(LENGTH)).randFill()) {
			Assert.assertTrue(countReadApart(cp(x).divide(cp(x).sum()).get()) > 0);
		}
	}

	/**
	 * An argument read apart from the output is staged only when it overlaps the output, even though it
	 * is already on the target provider, and it is not copied back.
	 */
	@Test(timeout = 30000)
	public void onlyOverlappingArgumentsReadApartAreStaged() {
		PackedCollection root = pack(1.0, 2.0, 3.0, 4.0);
		PackedCollection first = root.range(shape(2), 0);
		PackedCollection middle = root.range(shape(2), 1);
		PackedCollection last = root.range(shape(2), 2);

		try {
			Assert.assertEquals("the same memory, read element by element", 0,
					countStaged(argument -> false, first, root.range(shape(2), 0)));
			Assert.assertEquals("the same memory, read apart", 1,
					countStaged(argument -> true, first, root.range(shape(2), 0)));
			Assert.assertEquals("shifted memory", 1, countStaged(argument -> false, first, middle));
			Assert.assertEquals("separate ranges of one root", 0,
					countStaged(argument -> true, first, last));
		} finally {
			root.destroy();
		}
	}

	/**
	 * Returns how many arguments are staged for a kernel that writes only the first of them,
	 * asserting that none is copied back.
	 *
	 * @param readApart whether the kernel reads an argument apart from the output
	 * @param args      the arguments, of which the first is the output
	 * @return the number of arguments copied in
	 */
	private int countStaged(IntPredicate readApart, Object... args) {
		MemoryReplacementManager manager = new MemoryReplacementManager(null,
				((MemoryData) args[0]).getMem().getProvider(),
				(length, atomic) -> new Bytes(length, atomic), argument -> argument == 0, 0, readApart);

		try {
			Object[] replaced = manager.processArguments(args);
			Assert.assertSame("the output is written directly", args[0], replaced[0]);
			Assert.assertTrue("nothing is copied back", manager.getPostprocessOperations().isEmpty());
			return manager.getPrepareOperations().size();
		} finally {
			manager.releaseTemporaries();
		}
	}

	/**
	 * Returns how many arguments of a compiled computation its instructions record as read apart
	 * from the output.
	 *
	 * @param evaluable the compiled computation
	 * @return the number of arguments that cannot share memory with the output
	 */
	private long countReadApart(Evaluable<PackedCollection> evaluable) {
		AcceleratedComputationEvaluable<?> operation = (AcceleratedComputationEvaluable<?>)
				((HardwareEvaluable<PackedCollection>) evaluable).getDestinationOperation();
		operation.load();
		ComputableInstructionSetManager<?> instructions = operation.getInstructionSetManager();
		return IntStream.range(0, operation.getArgsCount()).filter(instructions::isArgumentReadApart).count();
	}
}
