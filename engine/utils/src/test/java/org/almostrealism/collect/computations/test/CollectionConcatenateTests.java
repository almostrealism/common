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
	 * Concatenating {@link #INPUTS} large inputs along their leading axis produces every input as
	 * a row, in order.
	 */
	@Test(timeout = 120000)
	public void concatenatesMoreLargeInputsThanAKernelTakes() {
		List<PackedCollection> inputs = inputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			try (PackedCollection result = concat(0, producers).evaluate()) {
				Assert.assertEquals(INPUTS, result.getShape().length(0));
				double[] values = result.toArray();
				Assert.assertEquals(INPUTS * SIZE, values.length);
				for (int i = 0; i < values.length; i++) {
					Assert.assertEquals(10000.0 * (i / SIZE) + i % SIZE, values[i], 0.0);
				}
			}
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
		List<PackedCollection> inputs = new ArrayList<>();
		for (int e = 0; e < INPUTS; e++) {
			inputs.add(integers(0, SIZE).add(c(10000.0 * e)).reshape(shape(2, 600)).evaluate());
		}

		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			try (PackedCollection result = concat(1, producers).evaluate()) {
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
		} finally {
			inputs.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Inputs too large to be folded into an aggregate argument, and more of them than the
	 * argument limit of the context allows, are concatenated in groups that one kernel can read
	 * each; on a context with no known limit the concatenation reads every input itself.
	 */
	@Test(timeout = 60000)
	public void largeInputsAreConcatenatedInGroups() {
		List<PackedCollection> inputs = inputs();
		try {
			Producer[] producers = inputs.stream().map(this::cp).toArray(Producer[]::new);
			CollectionProducer concat = concat(0, producers);
			Assert.assertTrue(concat instanceof CollectionConcatenateComputation);
			CollectionConcatenateComputation computation = (CollectionConcatenateComputation) concat;
			Assert.assertFalse(computation.isGroup());

			OptionalInt limit = Hardware.getLocalHardware().getComputer().getContext(computation).getArgumentLimit();
			if (limit.isEmpty()) {
				Assert.assertEquals(INPUTS, computation.getInputShapes().length);
				return;
			}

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
}
