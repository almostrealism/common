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

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.ParallelProcessContext;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionConcatenateComputation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

/**
 * Checks {@link org.almostrealism.collect.CollectionFeatures#concat(int, Producer[])} when it joins
 * more inputs than one kernel can take as arguments, as stacking the experts of a mixture does:
 * every input too large to be folded into an aggregate argument is a kernel argument of its own,
 * and a backend with a small argument limit (Metal accepts 29) cannot compile a kernel with one
 * argument per input.
 */
public class CollectionConcatenateTests extends TestSuiteBase {

	/** Number of inputs, more than a kernel on a backend with a small argument limit can take. */
	private static final int INPUTS = 40;

	/** Number of values in each input, more than an argument that is folded into an aggregate holds. */
	private static final int SIZE = 2 * 600;

	/**
	 * Builds {@link #INPUTS} collections of shape {@code [1, 2, 600]}, input {@code e} holding
	 * {@code 10000 e + j} at position {@code j}.
	 *
	 * @return the inputs
	 */
	private List<PackedCollection> inputs() {
		List<PackedCollection> inputs = new ArrayList<>();
		for (int e = 0; e < INPUTS; e++) {
			inputs.add(integers(0, SIZE).add(c(10000.0 * e)).reshape(shape(1, 2, 600)).evaluate());
		}
		return inputs;
	}

	/**
	 * Builds {@link #INPUTS} collections of shape {@code [2, 600]}, input {@code e} holding
	 * {@code 10000 e + j} at position {@code j}.
	 *
	 * @return the inputs
	 */
	private List<PackedCollection> columnInputs() {
		List<PackedCollection> inputs = new ArrayList<>();
		for (int e = 0; e < INPUTS; e++) {
			inputs.add(integers(0, SIZE).add(c(10000.0 * e)).reshape(shape(2, 600)).evaluate());
		}
		return inputs;
	}

	/**
	 * Evaluates a concatenation of the {@link #columnInputs()} along their second axis and asserts
	 * it has shape {@code [2, INPUTS * 600]} and places every input's rows side by side, in order.
	 *
	 * @param concat the concatenation
	 */
	private void assertColumns(CollectionProducer concat) {
		try (PackedCollection result = concat.evaluate()) {
			Assert.assertEquals(2, result.getShape().length(0));
			Assert.assertEquals(INPUTS * 600, result.getShape().length(1));
			double[] values = result.toArray();
			for (int i = 0; i < values.length; i++) {
				int row = i / (INPUTS * 600);
				int input = (i % (INPUTS * 600)) / 600;
				int column = i % 600;
				Assert.assertEquals(10000.0 * input + 600 * row + column, values[i], 0.0);
			}
		}
	}

	/**
	 * Concatenating {@link #INPUTS} large inputs along their leading axis produces every input as
	 * a row, in order.
	 */
	@Test(timeout = 120000)
	public void concatenatesMoreLargeInputsThanAKernelTakes() {
		List<PackedCollection> inputs = inputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionProducer concat = concat(0, producers);
			Assert.assertEquals(INPUTS, concat.getShape().length(0));
			assertRows(concat);
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Concatenating {@link #INPUTS} large inputs of shape {@code [2, 600]} along their second axis
	 * places every input's rows side by side, so no input fills one contiguous range of the
	 * output.
	 */
	@Test(timeout = 120000)
	public void concatenatesMoreLargeInputsThanAKernelTakesAlongALaterAxis() {
		List<PackedCollection> inputs = columnInputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			assertColumns(concat(1, producers));
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Inputs too large to be folded into an aggregate argument, and more of them than the
	 * argument limit of the context allows, are concatenated in groups that one kernel can read
	 * each. The grouping is decided when the concatenation is optimized, for the limit of the
	 * context it compiles for, not when it is built; on a context with no known limit the
	 * concatenation reads every input itself.
	 */
	@Test(timeout = 60000)
	public void largeInputsAreConcatenatedInGroups() {
		List<PackedCollection> inputs = inputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionProducer concat = concat(0, producers);
			Assert.assertTrue(concat instanceof CollectionConcatenateComputation);
			CollectionConcatenateComputation built = (CollectionConcatenateComputation) concat;
			Assert.assertFalse(built.isGroup());
			Assert.assertEquals(INPUTS, built.getInputShapes().length);

			ProcessContext ctx = ProcessContext.base(built);
			OptionalInt limit = ctx.getArgumentLimit(built);
			Assert.assertEquals(Hardware.getLocalHardware().getComputer().getContext(built).getArgumentLimit(), limit);
			if (limit.isEmpty()) {
				Assert.assertSame(built, built.grouped(ctx, Integer.MAX_VALUE));
				return;
			}

			CollectionConcatenateComputation computation = built.grouped(ctx, limit.getAsInt());
			Assert.assertFalse(computation.isGroup());
			Assert.assertTrue(built.optimize(ctx) instanceof CollectionConcatenateComputation optimized
					&& optimized.getInputShapes().length == computation.getInputShapes().length);

			int groups = computation.getInputShapes().length;
			Assert.assertTrue(groups > 1);
			Assert.assertTrue(groups < limit.getAsInt());
			for (int g = 0; g < groups; g++) {
				Object group = computation.getInputs().get(g + 1);
				Assert.assertTrue(group instanceof CollectionConcatenateComputation);
				CollectionConcatenateComputation member = (CollectionConcatenateComputation) group;
				Assert.assertTrue(member.isGroup());
				Assert.assertTrue(member.getInputShapes().length < limit.getAsInt());
			}
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * For a limit of 8 arguments, the {@link #INPUTS} large inputs are divided in order into
	 * groups of 7 (one argument is the output), each a {@link CollectionConcatenateComputation#isGroup()
	 * group}, and the result still holds every input as a row, in order. Unlike
	 * {@link #largeInputsAreConcatenatedInGroups()}, this exercises the grouping on every backend.
	 */
	@Test(timeout = 120000)
	public void explicitLimitGroupsInputsInOrder() {
		List<PackedCollection> inputs = inputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionConcatenateComputation concat = (CollectionConcatenateComputation)
					CollectionConcatenateComputation.create(shape(INPUTS, 2, 600), 0, 8, producers);
			Assert.assertFalse(concat.isGroup());
			Assert.assertEquals(6, concat.getInputShapes().length);
			for (int g = 0; g < 6; g++) {
				CollectionConcatenateComputation group = (CollectionConcatenateComputation) concat.getInputs().get(g + 1);
				Assert.assertTrue(group.isGroup());
				Assert.assertEquals(g < 5 ? 7 : 5, group.getInputShapes().length);
				Assert.assertEquals(g < 5 ? 7 : 5, group.getShape().length(0));
			}

			assertRows(concat);
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Optimizing a concatenation for a context whose kernels declare at most 8 arguments groups
	 * its {@link #INPUTS} large inputs as {@link CollectionConcatenateComputation#create} does
	 * for that limit, although the concatenation was built without knowing the limit, and the
	 * optimized concatenation holds every input as a row, in order. This exercises the grouping
	 * during optimization on every backend.
	 */
	@Test(timeout = 120000)
	public void optimizationGroupsForTheLimitOfTheContext() {
		List<PackedCollection> inputs = inputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionConcatenateComputation concat = (CollectionConcatenateComputation) concat(0, producers);
			Assert.assertEquals(INPUTS, concat.getInputShapes().length);

			Object optimized = concat.optimize(ProcessContext.base(concat, p -> OptionalInt.of(8)));
			Assert.assertTrue(optimized instanceof CollectionConcatenateComputation);
			CollectionConcatenateComputation grouped = (CollectionConcatenateComputation) optimized;
			Assert.assertFalse(grouped.isGroup());
			Assert.assertEquals(6, grouped.getInputShapes().length);
			assertRows(grouped);
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * For a limit of 8 arguments, {@link #INPUTS} inputs of shape {@code [2, 600]} concatenated
	 * along their second axis are divided in order into groups of 7, and each group spans the
	 * full leading axis and only its own members' columns, so the groups are {@code [2, 4200]}
	 * except the last, {@code [2, 3000]}. The result still places every input's rows side by side.
	 */
	@Test(timeout = 120000)
	public void explicitLimitGroupsInputsAlongALaterAxis() {
		List<PackedCollection> inputs = columnInputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionConcatenateComputation concat = (CollectionConcatenateComputation)
					CollectionConcatenateComputation.create(shape(2, INPUTS * 600), 1, 8, producers);
			Assert.assertEquals(6, concat.getInputShapes().length);
			for (int g = 0; g < 6; g++) {
				CollectionConcatenateComputation group = (CollectionConcatenateComputation) concat.getInputs().get(g + 1);
				Assert.assertTrue(group.isGroup());
				Assert.assertEquals(2, group.getShape().length(0));
				Assert.assertEquals((g < 5 ? 7 : 5) * 600, group.getShape().length(1));
			}

			assertColumns(concat);
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * For a limit of 4 arguments, the {@link #INPUTS} inputs form 14 groups of at most 3 (the
	 * last a lone input, which is left as it is rather than wrapped), which are still too many
	 * for one kernel, so they are grouped again into 5, and those into 2, which one kernel reads.
	 * Every concatenation reads at most 3 inputs, the original inputs are reached in order at the
	 * leaves, and the result holds every input as a row, in order.
	 */
	@Test(timeout = 120000)
	public void tooManyGroupsAreGroupedAgain() {
		List<PackedCollection> inputs = inputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionConcatenateComputation concat = (CollectionConcatenateComputation)
					CollectionConcatenateComputation.create(shape(INPUTS, 2, 600), 0, 4, producers);
			Assert.assertFalse(concat.isGroup());
			Assert.assertEquals(2, concat.getInputShapes().length);

			List<Object> leaves = new ArrayList<>();
			Assert.assertEquals(3, appendLeaves(concat, 3, leaves));
			Assert.assertEquals(INPUTS, leaves.size());
			for (int i = 0; i < INPUTS; i++) {
				Assert.assertSame(producers[i], leaves.get(i));
			}

			assertRows(concat);
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * For a limit no kernel reading even one input fits, grouping cannot help, so the
	 * concatenation is left reading every input itself rather than wrapping each in a group.
	 */
	@Test(timeout = 60000)
	public void limitNoInputFitsLeavesInputsUngrouped() {
		List<PackedCollection> inputs = inputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionConcatenateComputation concat = (CollectionConcatenateComputation)
					CollectionConcatenateComputation.create(shape(INPUTS, 2, 600), 0, 1, producers);
			Assert.assertEquals(INPUTS, concat.getInputShapes().length);
			for (int i = 0; i < INPUTS; i++) {
				Assert.assertSame(producers[i], concat.getInputs().get(i + 1));
			}
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * A limit that one kernel reading every input fits keeps the concatenation as one kernel.
	 */
	@Test(timeout = 60000)
	public void limitThatFitsKeepsOneKernel() {
		List<PackedCollection> inputs = inputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionConcatenateComputation concat = (CollectionConcatenateComputation)
					CollectionConcatenateComputation.create(shape(INPUTS, 2, 600), 0, INPUTS + 1, producers);
			Assert.assertEquals(INPUTS, concat.getInputShapes().length);
			Assert.assertFalse(concat.isGroup());
			Assert.assertSame(producers[0], concat.getInputs().get(1));
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Appends, in order, the inputs that the given concatenation reaches through its
	 * {@link CollectionConcatenateComputation#isGroup() groups}, asserting that every
	 * concatenation on the way reads at most {@code maxInputs} inputs and that every nested
	 * concatenation is a group.
	 *
	 * @param concat    the concatenation
	 * @param maxInputs the most inputs any concatenation may read
	 * @param leaves    the list the inputs are appended to
	 * @return the number of group levels below {@code concat}
	 */
	private static int appendLeaves(CollectionConcatenateComputation concat, int maxInputs, List<Object> leaves) {
		int count = concat.getInputShapes().length;
		Assert.assertTrue(count <= maxInputs);

		int depth = 0;
		for (int i = 0; i < count; i++) {
			Object input = concat.getInputs().get(i + 1);
			if (input instanceof CollectionConcatenateComputation group) {
				Assert.assertTrue(group.isGroup());
				depth = Math.max(depth, 1 + appendLeaves(group, maxInputs, leaves));
			} else {
				leaves.add(input);
			}
		}

		return depth;
	}

	/**
	 * Evaluates a concatenation of the {@link #inputs()} and asserts it holds every input as a
	 * row, in order.
	 *
	 * @param concat the concatenation
	 */
	private void assertRows(CollectionProducer concat) {
		try (PackedCollection result = concat.evaluate()) {
			double[] values = result.toArray();
			Assert.assertEquals(INPUTS * SIZE, values.length);
			for (int i = 0; i < values.length; i++) {
				Assert.assertEquals(10000.0 * (i / SIZE) + i % SIZE, values[i], 0.0);
			}
		}
	}

	/**
	 * Small inputs are folded into one aggregate argument, so a concatenation of more of them
	 * than the argument limit stays a single kernel reading every input.
	 */
	@Test(timeout = 60000)
	public void smallInputsAreReadByOneKernel() {
		List<PackedCollection> inputs = new ArrayList<>();
		for (int e = 0; e < INPUTS; e++) {
			inputs.add(integers(0, 6).add(c(100.0 * e)).reshape(shape(1, 6)).evaluate());
		}

		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionProducer concat = concat(0, producers);
			Assert.assertTrue(concat instanceof CollectionConcatenateComputation);
			Assert.assertEquals(INPUTS, ((CollectionConcatenateComputation) concat).getInputShapes().length);

			try (PackedCollection result = concat.evaluate()) {
				double[] values = result.toArray();
				Assert.assertEquals(INPUTS * 6, values.length);
				for (int i = 0; i < values.length; i++) {
					Assert.assertEquals(100.0 * (i / 6) + i % 6, values[i], 0.0);
				}
			}
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * A row chosen at run time from the concatenation of {@link #INPUTS} large inputs, the way a
	 * routed mixture member gathers one expert, holds that input's values.
	 */
	@Test(timeout = 120000)
	public void gathersARowOfMoreLargeInputsThanAKernelTakes() {
		List<PackedCollection> inputs = inputs();
		try (PackedCollection position = PackedCollection.of(37.0)) {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			try (PackedCollection chosen = rows(shape(1, SIZE),
					concat(0, producers).reshape(shape(INPUTS, SIZE)), p(position)).evaluate()) {
				double[] values = chosen.toArray();
				Assert.assertEquals(SIZE, values.length);
				for (int j = 0; j < SIZE; j++) {
					Assert.assertEquals(370000.0 + j, values[j], 0.0);
				}
			}
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Returns whether optimizing the given graph computes a concatenation in a kernel of its own.
	 *
	 * @param graph the graph to optimize
	 * @return {@code true} if an isolated process of the optimized graph is a concatenation
	 */
	private static boolean isolatesConcatenation(CollectionProducer graph) {
		return Process.asProcess(graph).optimize().all()
				.filter(p -> p instanceof Isolated)
				.flatMap(p -> p.getChildren().stream())
				.anyMatch(CollectionConcatenateComputation.class::isInstance);
	}

	/**
	 * The cosine of each row of a concatenation of {@link #INPUTS} inputs with a row of another
	 * collection reads the concatenation in three reductions over 32 columns. The concatenation is
	 * computed by a kernel of its own instead of being embedded once per column, and the values
	 * are exactly those for a collection that already holds the joined rows.
	 */
	@Test(timeout = 120000)
	public void reductionsReadTheConcatenationFromItsOwnKernel() {
		TraversalPolicy item = shape(48, 32);
		List<PackedCollection> inputs = new ArrayList<>();
		for (int e = 0; e < INPUTS; e++) inputs.add(new PackedCollection(item).randnFill());

		PackedCollection other = new PackedCollection(shape(INPUTS * 48, 32)).randnFill();
		Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
		PackedCollection joined = concat(0, producers).evaluate();

		CollectionProducer cosines = cosineSimilarity(1, cp(other), concat(0, producers));
		Assert.assertTrue(isolatesConcatenation(cosines));
		Assert.assertArrayEquals(cosineSimilarity(1, cp(other), cp(joined)).evaluate().toArray(),
				cosines.evaluate().toArray(), 1e-6);
	}

	/**
	 * A concatenation is not an isolation target where a kernel of its own would not pay for
	 * itself: in an element-wise product, which embeds it only twice, in a reduction when it has
	 * too few inputs for its conditionals to matter, and in the product of a vector with a few
	 * rows gathered from it, which reads less than the whole concatenation.
	 */
	@Test(timeout = 120000)
	public void concatenationReadLittleIsNotAnIsolationTarget() {
		int count = 100;
		TraversalPolicy item = shape(16, 32);
		Producer[] producers = new Producer[count];
		for (int e = 0; e < count; e++) producers[e] = cp(new PackedCollection(item).randnFill());
		CollectionProducer all = concat(0, producers);
		CollectionProducer two = concat(0, producers[0], producers[1]);

		PackedCollection other = new PackedCollection(shape(count * 16, 32)).randnFill();
		Assert.assertFalse("element-wise", isIsolatedBy(all.multiply(cp(other)), all));
		Assert.assertTrue("a reduction of every row", isIsolatedBy(all.multiply(cp(other)).sum(1), all));

		PackedCollection pair = new PackedCollection(shape(32, 32)).randnFill();
		Assert.assertFalse("two inputs", isIsolatedBy(two.multiply(cp(pair)).sum(1), two));

		CollectionProducer chosen = rows(shape(1, 16 * 32),
				all.reshape(shape(count, 16 * 32)), p(PackedCollection.of(37.0))).reshape(item);
		PackedCollection weights = new PackedCollection(item).randnFill();
		Assert.assertFalse("gathered rows", isIsolatedBy(chosen.multiply(cp(weights)).sum(1), all));
	}

	/**
	 * Joins {@code count} inputs of {@code rows} rows of {@code columns} values along the first
	 * axis, input {@code e} holding the value {@code e + 1} everywhere.
	 *
	 * @param count   the number of inputs
	 * @param rows    the number of rows of each input
	 * @param columns the number of values in each row
	 * @return the concatenation
	 */
	private CollectionProducer numberedConcatenation(int count, int rows, int columns) {
		Producer[] producers = new Producer[count];
		for (int e = 0; e < count; e++) {
			producers[e] = cp(new PackedCollection(shape(rows, columns)).fill(e + 1.0));
		}

		return concat(0, producers);
	}

	/**
	 * Asserts whether a concatenation is isolated inside a consumer and that the consumer,
	 * optimized, computes the expected values either way.
	 *
	 * @param message  what the case is
	 * @param isolated whether the concatenation is expected to be isolated
	 * @param consumer the computation reading the concatenation
	 * @param concat   the concatenation
	 * @param expected the values the consumer computes
	 */
	private static void assertIsolation(String message, boolean isolated, CollectionProducer consumer,
										CollectionProducer concat, double... expected) {
		Assert.assertEquals(message, isolated, isIsolatedBy(consumer, concat));
		Assert.assertArrayEquals(message, expected,
				Process.optimized(consumer).get().evaluate().toArray(), 0.0);
	}

	/**
	 * The isolation condition holds exactly at its bounds, with no rounding: a reduction over
	 * {@code w} values of a concatenation of {@code n} inputs isolates it only when
	 * {@code n * w} reaches {@link CollectionConcatenateComputation#isolationReadCount}, and
	 * only when it reads every element of the concatenation. Four inputs read 32 at a time
	 * reach the read count, and five read 25 at a time (125 reads) do not. A reduction that
	 * reads 32 of a concatenation of 40 reads less than the concatenation has, while one that
	 * reads all 32 of a concatenation of 32 does not. Where the concatenation is placed never
	 * changes the values computed.
	 */
	@Test(timeout = 120000)
	public void isolationBoundsAreExact() {
		CollectionProducer four = numberedConcatenation(4, 1, 32);
		assertIsolation("4 inputs, 32 reads each", true,
				four.multiply(cp(new PackedCollection(shape(4, 32)).fill(1.0))).sum(1), four,
				32.0, 64.0, 96.0, 128.0);

		CollectionProducer five = numberedConcatenation(5, 1, 25);
		assertIsolation("5 inputs, 25 reads each", false,
				five.multiply(cp(new PackedCollection(shape(5, 25)).fill(1.0))).sum(1), five,
				25.0, 50.0, 75.0, 100.0, 125.0);

		CollectionProducer whole = numberedConcatenation(4, 1, 8);
		assertIsolation("32 of 32 elements read", true,
				whole.reshape(1, 32).multiply(cp(new PackedCollection(shape(1, 32)).fill(1.0))).sum(1), whole,
				80.0);

		CollectionProducer partial = numberedConcatenation(4, 1, 10);
		assertIsolation("32 of 40 elements read", false,
				subset(shape(1, 32), partial.reshape(1, 40), 0, 0)
						.multiply(cp(new PackedCollection(shape(1, 32)).fill(1.0))).sum(1), partial,
				68.0);
	}

	/**
	 * Returns whether a concatenation is an isolation target at the position directly inside the
	 * given consumer.
	 *
	 * @param consumer the computation reading the concatenation
	 * @param concat   the concatenation
	 * @return {@code true} if the concatenation is an isolation target there
	 */
	private static boolean isIsolatedBy(CollectionProducer consumer, CollectionProducer concat) {
		Process<?, ?> root = Process.asProcess(consumer);
		return Process.asProcess(concat).isIsolationTarget(
				ParallelProcessContext.of(ProcessContext.base(root), (ParallelProcess) root));
	}
}
