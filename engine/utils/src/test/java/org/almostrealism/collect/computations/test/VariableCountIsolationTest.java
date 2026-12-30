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

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessOptimizationStrategy;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.PassThroughProducer;
import org.almostrealism.util.IsolateEveryChildStrategy;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collection;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Verifies that the optimizer never gives a variable-count computation a kernel of its own:
 * bulk isolation through {@link ProcessOptimizationStrategy#generate(Process, Collection, boolean)}
 * keeps such a child inline, and a {@link PassThroughProducer} (a kernel argument) is its own
 * isolated form.
 *
 * <p>A kernel of its own is sized from the count a computation reports when the graph is built,
 * so a subset of every item of a variable-count argument, isolated, computed only the first item,
 * and every item of its reader then read that one.</p>
 */
public class VariableCountIsolationTest extends TestSuiteBase {

	/** A kernel argument is already memory of its own, so isolating it returns it unchanged. */
	@Test(timeout = 5000)
	public void passThroughIsItsOwnIsolation() {
		PassThroughProducer<PackedCollection> argument = new PassThroughProducer<>(shape(-1, 6), 0);
		Assert.assertSame(argument, argument.isolate());
	}

	/**
	 * Bulk isolation of a product of two subsets of a variable-count argument keeps both subsets
	 * inline, and the product, optimized and evaluated over a batch, reads every item.
	 */
	@Test(timeout = 60000)
	public void bulkIsolationKeepsVariableCountChildrenInline() {
		Producer<PackedCollection> rows = v(shape(-1, 6), 0);
		CollectionProducer product = multiply(subset(shape(3), rows, 0), subset(shape(3), rows, 3));
		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> parent =
				(Process<Process<?, ?>, Evaluable<? extends PackedCollection>>) product;

		List<Process<?, ?>> variable = parent.getChildren().stream()
				.filter(c -> !Countable.isFixedCount(c)).toList();
		Assert.assertEquals(2, variable.size());

		Assert.assertEquals("A variable-count child must not be isolated", 0, replacedChildren(parent));

		PackedCollection data = pack(1, 2, 3, 2, 3, 4, 1, 1, 1, 5, 6, 7)
				.reshape(shape(2, 6).traverse(1));
		PackedCollection result = new PackedCollection(shape(2, 3).traverse(1));
		product.into(result.each()).evaluate(data);

		double[] expected = { 2, 6, 12, 5, 6, 7 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], result.toDouble(i));
		}
	}

	/** The same product of an argument whose count is fixed still has its subsets isolated. */
	@Test(timeout = 60000)
	public void bulkIsolationStillIsolatesFixedCountChildren() {
		Producer<PackedCollection> rows = v(shape(2, 6), 0);
		CollectionProducer product = multiply(subset(shape(3), rows, 0), subset(shape(3), rows, 3));
		Assert.assertTrue(((Process<?, ?>) product).getChildren().stream()
				.skip(1).allMatch(Countable::isFixedCount));

		Assert.assertTrue("A fixed-count computed child must still be isolated",
				replacedChildren((Process<Process<?, ?>, Evaluable<? extends PackedCollection>>) product) > 0);
	}

	/**
	 * Asks {@link IsolateEveryChildStrategy} to isolate every child of {@code parent} and returns
	 * how many of its operands (every child after the first, which is the destination) are not
	 * the child they were generated from, which is how many were isolated.
	 *
	 * @param parent the process whose children are isolated
	 * @return the number of children that isolation replaced
	 */
	private long replacedChildren(Process<Process<?, ?>, Evaluable<? extends PackedCollection>> parent) {
		List<Process<?, ?>> original = List.copyOf(parent.getChildren());
		List<Process<?, ?>> generated = List.copyOf(new IsolateEveryChildStrategy().isolateChildren(parent).getChildren());
		Assert.assertEquals(original.size(), generated.size());
		return IntStream.range(1, original.size()).filter(i -> original.get(i) != generated.get(i)).count();
	}
}
