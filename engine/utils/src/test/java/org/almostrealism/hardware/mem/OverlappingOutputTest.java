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

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.collect.RepeatTraversalOrdering;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.Mask;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.Variable;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationEvaluable;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.instructions.ComputableInstructionSetManager;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.BiConsumer;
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
	 * Memory that begins where the output does but is laid out by another ordering does not have the
	 * same element at each position, so it is staged even when the kernel reads it element by element.
	 * Memory laid out by the ordering of the output is not.
	 */
	@Test(timeout = 30000)
	public void argumentWithAnotherOrderingIsStaged() {
		TraversalOrdering ordering = new RepeatTraversalOrdering(2);

		try (PackedCollection root = pack(1.0, 2.0, 3.0, 4.0)) {
			Bytes ordered = new Bytes(4, 4, root, 0, ordering);
			Assert.assertEquals("another ordering", 1, countStaged(argument -> false, root, ordered));
			Assert.assertEquals("the same ordering", 0,
					countStaged(argument -> false, ordered, new Bytes(4, 4, root, 0, ordering)));
		}
	}

	/**
	 * An argument the kernel also writes is left where it is, although it overlaps the output and is
	 * read apart from it, since what the kernel wrote to a copy would be lost.
	 */
	@Test(timeout = 30000)
	public void writtenArgumentIsNotStaged() {
		try (PackedCollection root = pack(1.0, 2.0, 3.0, 4.0)) {
			Object[] args = { root.range(shape(2), 0), root.range(shape(2), 1) };
			MemoryReplacementManager manager = new MemoryReplacementManager(null, root.getMem().getProvider(),
					(length, atomic) -> new Bytes(length, atomic), argument -> true, 0, argument -> true);

			Object[] replaced = manager.processArguments(args);
			Assert.assertSame(args[0], replaced[0]);
			Assert.assertSame(args[1], replaced[1]);
			Assert.assertTrue(manager.isEmpty());
		}
	}

	/**
	 * A sequence of assignments reads its input apart from the output only when a read is of an
	 * element no later assignment writes: reading the element an assignment writes, or one a later
	 * assignment writes, is safe, while reading one an earlier assignment already wrote, or one
	 * never written, is not.
	 */
	@Test(timeout = 60000)
	public void sequenceIsReadApartOnlyWhenAReadPrecedesNoWrite() {
		withArguments((input, output) -> {
			Scope<Void> elementwise = new Scope<>("elementwise");
			elementwise.assign(output.reference(new KernelIndex()), input.reference(new KernelIndex()));
			Assert.assertFalse("each element is read where it is written", elementwise.isReadApart(input, output));

			Scope<Void> readFirst = new Scope<>("readFirst");
			readFirst.assign(output.reference(new IntegerConstant(1)),
					input.reference(new IntegerConstant(0)).add(input.reference(new IntegerConstant(1))));
			readFirst.assign(output.reference(new IntegerConstant(0)), input.reference(new IntegerConstant(0)));
			Assert.assertFalse("every element read is still to be written", readFirst.isReadApart(input, output));

			Scope<Void> writeFirst = new Scope<>("writeFirst");
			writeFirst.assign(output.reference(new IntegerConstant(0)), input.reference(new IntegerConstant(0)));
			writeFirst.assign(output.reference(new IntegerConstant(1)),
					input.reference(new IntegerConstant(0)).add(input.reference(new IntegerConstant(1))));
			Assert.assertTrue("element 0 is read after it is written", writeFirst.isReadApart(input, output));

			Scope<Void> neverWritten = new Scope<>("neverWritten");
			neverWritten.assign(output.reference(new IntegerConstant(0)), input.reference(new IntegerConstant(1)));
			Assert.assertTrue("element 1 is never written", neverWritten.isReadApart(input, output));

			Scope<Void> unread = new Scope<>("unread");
			unread.assign(output.reference(new IntegerConstant(0)), new IntegerConstant(1));
			Assert.assertFalse("an array that is not read", unread.isReadApart(input, output));
		});
	}

	/**
	 * The order of reads and writes is known only for a plain sequence of assignments: inside a
	 * loop any read of the input counts, even one at the position written, while an input the loop
	 * does not read is still not read apart.
	 */
	@Test(timeout = 60000)
	public void loopIsReadApartWheneverItReads() {
		withArguments((input, output) -> {
			Repeated<Void> loop = new Repeated<>(Variable.integer("i"), new DefaultIndex("i", 2).lessThan(new IntegerConstant(2)));
			Scope<Void> body = new Scope<>("body");
			body.assign(output.reference(new KernelIndex()), input.reference(new KernelIndex()));
			loop.getChildren().add(body);
			Assert.assertTrue(loop.isReadApart(input, output));

			Repeated<Void> constant = new Repeated<>(Variable.integer("j"), new DefaultIndex("j", 2).lessThan(new IntegerConstant(2)));
			Scope<Void> constantBody = new Scope<>("constantBody");
			constantBody.assign(output.reference(new KernelIndex()), new IntegerConstant(1));
			constant.getChildren().add(constantBody);
			Assert.assertFalse(constant.isReadApart(input, output));
		});
	}

	/**
	 * A write through a mask names no position of the output, so which element it replaces is not
	 * known: any read of the input counts then, even one at a position a later assignment writes.
	 */
	@Test(timeout = 60000)
	public void maskedWriteIsReadApartWheneverItReads() {
		withArguments((input, output) -> {
			Expression<Boolean> condition = new KernelIndex().lessThan(new IntegerConstant(2));
			Expression<Double> element = (Expression<Double>) output.reference(new IntegerConstant(1));

			Scope<Void> masked = new Scope<>("masked");
			masked.getStatements().add(new ExpressionAssignment<>(Mask.of(condition, element), new DoubleConstant(1.0)));
			masked.assign(output.reference(new IntegerConstant(1)), input.reference(new IntegerConstant(1)));
			Assert.assertTrue("element 1 may be replaced before it is read", masked.isReadApart(input, output));

			Scope<Void> unread = new Scope<>("unread");
			unread.getStatements().add(new ExpressionAssignment<>(Mask.of(condition, element), new DoubleConstant(1.0)));
			Assert.assertFalse("an array that is not read", unread.isReadApart(input, output));
		});
	}

	/**
	 * Memory data overlap only when they share a {@link io.almostrealism.code.Memory} and their
	 * ranges intersect: ranges that merely touch, or separate memory, do not overlap.
	 */
	@Test(timeout = 30000)
	public void overlapRequiresSharedElements() {
		try (PackedCollection root = new PackedCollection(6);
			 PackedCollection other = new PackedCollection(6)) {
			PackedCollection first = root.range(shape(3), 0);
			PackedCollection middle = root.range(shape(3), 2);
			PackedCollection last = root.range(shape(3), 3);

			Assert.assertTrue(first.overlaps(middle));
			Assert.assertTrue(middle.overlaps(first));
			Assert.assertTrue(middle.overlaps(last));
			Assert.assertFalse("adjacent ranges", first.overlaps(last));
			Assert.assertFalse("adjacent ranges", last.overlaps(first));
			Assert.assertTrue(root.overlaps(last));
			Assert.assertFalse("separate memory", root.overlaps(other));
		}
	}

	/**
	 * Runs {@code test} with array variables for two collections long enough that each is an
	 * argument of its own rather than a slice of an aggregate.
	 *
	 * @param test receives the input and the output variables
	 */
	private void withArguments(BiConsumer<ArrayVariable<?>, ArrayVariable<?>> test) {
		try (PackedCollection input = new PackedCollection(shape(LENGTH));
			 PackedCollection output = new PackedCollection(shape(LENGTH))) {
			MemoryDataArgumentMap map = MemoryDataArgumentMap.create(
					Hardware.getLocalHardware().getComputeContext(), PackedCollection::new);

			try {
				test.accept(map.get(p(input)), map.get(p(output)));
			} finally {
				map.destroy();
			}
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
