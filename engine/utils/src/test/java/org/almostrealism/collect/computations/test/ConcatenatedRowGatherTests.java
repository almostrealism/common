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

import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionConcatenateComputation;
import org.almostrealism.collect.computations.CollectionRowChoiceComputation;
import org.almostrealism.collect.computations.CollectionRowGatherComputation;
import org.almostrealism.collect.computations.CollectionRowSelectionComputation;
import org.almostrealism.collect.computations.GroupedRowGatherComputation;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Checks a row gathered at run time from the concatenation of more large inputs than one kernel
 * can take as arguments, the way a routed mixture member gathers one expert's weights from the
 * stack of every expert, and reports what evaluating it costs: how many kernels the optimized
 * graph runs, how many values those kernels materialize between them, how much device memory an
 * evaluation holds, and how long it takes.
 */
public class ConcatenatedRowGatherTests extends TestSuiteBase implements AllocationTestFeatures {

	/** Number of inputs, as many as the experts of a large mixture. */
	private static final int INPUTS = 128;

	/** Number of values in each input of the small case. */
	private static final int SIZE = 64 * 128;

	/** Number of values in each input of the large case, a quarter of a million. */
	private static final int LARGE_SIZE = 256 * 1024;

	/** The argument limit the explicit-limit tests group for, below that of any backend. */
	private static final int LIMIT = 16;

	/** Positions gathered by each test, covering the first, last and group-boundary inputs. */
	private static final int[] POSITIONS = {0, 1, 13, 14, 27, 28, 29, 77, INPUTS - 1};

	/**
	 * Builds {@link #INPUTS} collections of shape {@code [1, size]}, input {@code e} holding
	 * {@code 100000 e + j} at position {@code j}.
	 *
	 * @param size the number of values in each input
	 * @return the inputs
	 */
	private List<PackedCollection> inputs(int size) {
		List<PackedCollection> inputs = new ArrayList<>();
		for (int e = 0; e < INPUTS; e++) {
			inputs.add(integers(0, size).add(c(100000.0 * e)).reshape(shape(1, size)).evaluate());
		}
		return inputs;
	}

	/**
	 * Builds the gather of the input at {@code position} from the given stack of every input, the
	 * way a routed mixture member selects one expert's tensor.
	 *
	 * @param stack    the concatenation of every input along the leading axis
	 * @param position the one-element collection holding the position of the gathered input
	 * @param size     the number of values in each input
	 * @return the gather
	 */
	private CollectionProducer gather(Producer<PackedCollection> stack, PackedCollection position, int size) {
		return rows(shape(1, size), reshape(shape(INPUTS, size), stack), p(position));
	}

	/**
	 * Returns the producers of the given inputs.
	 *
	 * @param inputs the inputs
	 * @return their producers, in order
	 */
	private Producer<PackedCollection>[] producers(List<PackedCollection> inputs) {
		return inputs.stream().map(this::cp).toArray(Producer[]::new);
	}

	/**
	 * Optimizing the gather for the context it compiles for, and evaluating it, holds exactly the
	 * chosen input's values for every position; the cost of the optimized gather is logged.
	 */
	@Test(timeout = 300000)
	public void gathersOneInputOfManyLargeInputs() {
		List<PackedCollection> inputs = inputs(SIZE);
		try (PackedCollection position = new PackedCollection(1)) {
			CollectionProducer gather = gather(concat(0, producers(inputs)), position, SIZE);
			assertGathers("optimized", (Process<?, ?>) Process.optimized(gather), position, SIZE);
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * For a limit of {@link #LIMIT} arguments, the gather reads the {@link #INPUTS} inputs through
	 * the selections of their groups: no kernel materializes more than one row of any group, so the
	 * values materialized between kernels are one input per selection rather than every input, and
	 * every position still gathers exactly that input's values. Unlike
	 * {@link #gathersOneInputOfManyLargeInputs()}, this exercises the grouping on every backend.
	 */
	@Test(timeout = 300000)
	public void explicitLimitGathersFromSelectionsOfGroups() {
		List<PackedCollection> inputs = inputs(SIZE);
		try (PackedCollection position = new PackedCollection(1)) {
			CollectionProducer gather = gather(concat(0, producers(inputs)), position, SIZE);
			Process<?, ?> optimized = optimize(gather);

			List<Process<?, ?>> isolated = isolated(optimized);
			long selections = isolated.stream()
					.map(p -> p.getChildren().iterator().next())
					.filter(p -> p instanceof CollectionRowSelectionComputation)
					.count();
			Assert.assertTrue(selections > 1);
			Assert.assertEquals((long) selections * SIZE, materializedValues(isolated));
			assertGathers("selections", optimized, position, SIZE);
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Compares, for a limit of {@link #LIMIT} arguments and inputs of a quarter of a million
	 * values, the gather from the selections of the groups with the gather from a concatenation
	 * whose groups are each computed in full by a kernel of its own, which is how a concatenation
	 * too large for one kernel was gathered from before the gather divided it. Both gather exactly
	 * the chosen input's values; the selections materialize a small fraction of what the full
	 * groups do.
	 */
	@Test(timeout = 600000)
	public void selectionsMaterializeLessThanGroups() {
		List<PackedCollection> inputs = inputs(LARGE_SIZE);
		try (PackedCollection position = new PackedCollection(1)) {
			Producer<PackedCollection>[] producers = producers(inputs);
			CollectionProducer grouped = gather(
					CollectionConcatenateComputation.create(shape(INPUTS, LARGE_SIZE), 0, LIMIT, producers),
					position, LARGE_SIZE);
			Process<?, ?> groups = optimize(grouped);
			assertGathers("groups", groups, position, LARGE_SIZE);

			Process<?, ?> selections = optimize(gather(concat(0, producers), position, LARGE_SIZE));
			assertGathers("selections", selections, position, LARGE_SIZE);

			Assert.assertEquals((long) INPUTS * LARGE_SIZE, materializedValues(isolated(groups)));
			Assert.assertTrue(materializedValues(isolated(selections)) * 8 < materializedValues(isolated(groups)));
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * For a limit of {@link #LIMIT} arguments, a gather of several output rows from a stack of
	 * inputs that each hold two rows chooses, for every output row independently, the selection of
	 * the group holding that row: rows from the last and first inputs, and from both sides of a
	 * group boundary, are each copied exactly, including the second row of an input. Each input
	 * holds two rows of the largest length that can be folded, so no input is folded.
	 */
	@Test(timeout = 300000)
	public void gathersSeveralRowsFromDifferentGroups() {
		int rowLength = MemoryDataArgumentMap.maxAggregateLength;
		int[] chosen = {2 * INPUTS - 1, 0, 29, 31, 28};
		List<PackedCollection> inputs = new ArrayList<>();
		for (int e = 0; e < INPUTS; e++) {
			inputs.add(integers(0, 2 * rowLength).add(c(100000.0 * e))
					.reshape(shape(2, rowLength)).evaluate());
		}

		try (PackedCollection index = pack(2 * INPUTS - 1, 0, 29, 31, 28)) {
			CollectionProducer gather = rows(shape(chosen.length, rowLength),
					reshape(shape(2 * INPUTS, rowLength), concat(0, producers(inputs))), p(index));
			Assert.assertTrue(((CollectionRowGatherComputation) gather)
					.grouped(ProcessContext.base((Process<?, ?>) gather), LIMIT) instanceof CollectionRowChoiceComputation);
			Process<?, ?> optimized = optimize(gather);

			List<Process<?, ?>> isolated = isolated(optimized);
			long selections = isolated.stream()
					.map(p -> p.getChildren().iterator().next())
					.filter(p -> p instanceof CollectionRowSelectionComputation)
					.count();
			Assert.assertTrue(selections > 1);

			try (PackedCollection result = ((Producer<PackedCollection>) optimized).get().evaluate()) {
				double[] values = result.toArray();
				Assert.assertEquals(chosen.length * rowLength, values.length);
				for (int r = 0; r < chosen.length; r++) {
					int row = chosen[r];
					for (int j = 0; j < rowLength; j++) {
						Assert.assertEquals("row " + row + " value " + j,
								100000.0 * (row / 2) + (row % 2) * rowLength + j,
								values[r * rowLength + j], 0.0);
					}
				}
			}
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * A gather is left as it is when it fits the limit, when its collection is not a
	 * concatenation along the leading axis, or when it is already the choice among selections.
	 */
	@Test(timeout = 120000)
	public void gatherIsUnchangedWhenGroupingDoesNotApply() {
		List<PackedCollection> inputs = inputs(SIZE);
		try (PackedCollection position = new PackedCollection(1)) {
			Producer<PackedCollection>[] all = producers(inputs);

			CollectionRowGatherComputation few = (CollectionRowGatherComputation) rows(shape(1, SIZE),
					reshape(shape(4, SIZE), concat(0, all[0], all[1], all[2], all[3])), p(position));
			Assert.assertSame(few, few.grouped(ProcessContext.base(few), LIMIT));

			CollectionRowGatherComputation alongRow = (CollectionRowGatherComputation) rows(shape(1, SIZE),
					reshape(shape(INPUTS, SIZE), concat(1, all)), p(position));
			Assert.assertSame(alongRow, alongRow.grouped(ProcessContext.base(alongRow), LIMIT));

			CollectionRowGatherComputation plain = (CollectionRowGatherComputation) rows(shape(1, SIZE),
					cp(inputs.get(0)), p(position));
			Assert.assertSame(plain, plain.grouped(ProcessContext.base(plain), LIMIT));

			CollectionRowGatherComputation many = (CollectionRowGatherComputation) gather(concat(0, all), position, SIZE);
			Assert.assertFalse(many instanceof GroupedRowGatherComputation);
			CollectionRowGatherComputation choice = many.grouped(ProcessContext.base(many), LIMIT);
			Assert.assertNotSame(many, choice);
			Assert.assertTrue(choice instanceof CollectionRowChoiceComputation);
			Assert.assertFalse(choice instanceof CollectionRowSelectionComputation);
			Assert.assertSame(choice, choice.grouped(ProcessContext.base(choice), LIMIT));
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * The selections of different groups map rows by different group positions, which their
	 * compiled kernels bake in, so no two of them, and neither the choice nor any selection, share
	 * a signature with each other or with the gather they replace; otherwise a kernel compiled
	 * for one group could be reused for another and read the wrong rows.
	 */
	@Test(timeout = 120000)
	public void selectionsAndChoiceHaveDistinctSignatures() {
		List<PackedCollection> inputs = inputs(SIZE);
		try (PackedCollection position = new PackedCollection(1)) {
			CollectionRowGatherComputation many = (CollectionRowGatherComputation)
					gather(concat(0, producers(inputs)), position, SIZE);
			CollectionRowGatherComputation choice = many.grouped(ProcessContext.base(many), LIMIT);
			Assert.assertTrue(choice instanceof CollectionRowChoiceComputation);

			List<String> signatures = new ArrayList<>();
			signatures.add(many.signature());
			signatures.add(choice.signature());

			CollectionConcatenateComputation selected = (CollectionConcatenateComputation) choice.getInputs().get(1);
			List<?> selections = selected.getInputs().subList(1, selected.getInputs().size());
			Assert.assertTrue(selections.size() > 1);
			for (Object selection : selections) {
				Assert.assertTrue(selection instanceof CollectionRowSelectionComputation);
				signatures.add(((CollectionRowGatherComputation) selection).signature());
			}

			Assert.assertFalse(signatures.contains(null));
			Assert.assertEquals(signatures.size(), Set.copyOf(signatures).size());
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Optimizes the given gather for a context whose kernels declare at most {@link #LIMIT}
	 * arguments.
	 *
	 * @param gather the gather
	 * @return the optimized gather
	 */
	private Process<?, ?> optimize(CollectionProducer gather) {
		return ((Process<?, ?>) gather).optimize(
				ProcessContext.base((Process<?, ?>) gather, p -> OptionalInt.of(LIMIT)));
	}

	/**
	 * Evaluates the given optimized gather for each of the {@link #POSITIONS} and asserts that it
	 * holds exactly that input's values, then logs the number of kernels it runs, the values they
	 * materialize between them, the device memory an evaluation holds beyond what was allocated
	 * before it, and the time an evaluation takes.
	 *
	 * @param label     the name the measurements are logged under
	 * @param optimized the optimized gather
	 * @param position  the one-element collection holding the position of the gathered input
	 * @param size      the number of values in each input
	 */
	private void assertGathers(String label, Process<?, ?> optimized, PackedCollection position, int size) {
		List<Process<?, ?>> isolated = isolated(optimized);
		long before = allocatedMemory();
		Evaluable<? extends PackedCollection> evaluable = ((Producer<PackedCollection>) optimized).get();

		long held = 0;
		for (int e : POSITIONS) {
			a(cp(position), c((double) e)).get().run();
			try (PackedCollection chosen = evaluable.evaluate()) {
				held = Math.max(held, allocatedMemory() - before);
				double[] values = chosen.toArray();
				Assert.assertEquals(size, values.length);
				for (int j = 0; j < size; j++) {
					Assert.assertEquals(100000.0 * e + j, values[j], 0.0);
				}
			}
		}

		int runs = 20;
		long start = System.nanoTime();
		for (int i = 0; i < runs; i++) {
			evaluable.evaluate().destroy();
		}

		log(label + " inputSize=" + size + " kernels=" + (1 + isolated.size())
				+ " materializedValues=" + materializedValues(isolated) + " heldBytes=" + held
				+ " microsPerRun=" + (System.nanoTime() - start) / runs / 1000);
	}

	/**
	 * Returns the number of values the given {@link Isolated isolated} processes materialize.
	 *
	 * @param isolated the isolated processes of an optimized graph
	 * @return the number of values
	 */
	private long materializedValues(List<Process<?, ?>> isolated) {
		return isolated.stream().mapToLong(p -> shape(p).getTotalSizeLong()).sum();
	}

	/**
	 * Returns every {@link Isolated isolated} process below the given optimized graph, each once:
	 * the kernels it runs before its own.
	 *
	 * @param optimized the optimized graph
	 * @return the isolated processes
	 */
	private List<Process<?, ?>> isolated(Process<?, ?> optimized) {
		List<Process<?, ?>> isolated = new ArrayList<>();
		appendIsolated(optimized, Collections.newSetFromMap(new IdentityHashMap<>()), isolated);
		return isolated;
	}

	/**
	 * Appends every {@link Isolated isolated} process below the given process, each once.
	 *
	 * @param process  the process to search below
	 * @param visited  the processes already searched
	 * @param isolated the list the isolated processes are appended to
	 */
	private void appendIsolated(Process<?, ?> process, Set<Process<?, ?>> visited,
								List<Process<?, ?>> isolated) {
		for (Process<?, ?> child : process.getChildren()) {
			if (child == null || !visited.add(child)) continue;
			if (child instanceof Isolated) isolated.add(child);
			appendIsolated(child, visited, isolated);
		}
	}
}
