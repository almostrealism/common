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

package io.almostrealism.compute.test;

import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Optimizes the same consumer of a small reduction in two passes whose graphs give the
 * reduction a different number of readers, and checks both the values and the isolation
 * decision of the second pass.
 *
 * <p>The input {@code x} is {@code (ROWS, COLS, 1)} with {@code x[r, c] = c + 1}, so the sum of
 * every row is {@code 1 + 2 + ... + 40 = 820}. The consumer is {@code x * total}, whose element
 * {@code [r, c]} is {@code 820 (c + 1)}, and the shared graph adds {@code x / total}, whose
 * element is {@code (c + 1) / 820}.</p>
 */
public class ReusedOptimizationReadersTests extends TestSuiteBase {
	/** The number of rows. */
	private static final int ROWS = 10;

	/** The number of elements summed for each row. */
	private static final int COLS = 40;

	/** The sum of every row of the input, {@code COLS (COLS + 1) / 2}. */
	private static final double ROW_SUM = COLS * (COLS + 1) / 2.0;

	/** Creates the input, {@code x[r, c] = c + 1}. */
	private PackedCollection input() {
		return integers(0, ROWS * COLS).mod(COLS).add(1.0).evaluate().reshape(shape(ROWS, COLS, 1));
	}

	/**
	 * Returns whether a reduction is reached from {@code process} without passing through an
	 * isolated process, that is whether some kernel of the optimized graph embeds a reduction.
	 */
	private boolean embedsReduction(Process<?, ?> process) {
		for (Process<?, ?> child : process.getChildren()) {
			if (child instanceof Isolated) continue;
			if (child instanceof Producer && CollectionProducer.isReduction((Producer<?>) child)) return true;
			if (embedsReduction(child)) return true;
		}

		return false;
	}

	/**
	 * Asserts the value of the graph {@code x * total + x / total}: element {@code [r, c]} is
	 * {@code 820 (c + 1) + (c + 1) / 820}.
	 *
	 * <p>The largest element is about {@code 32800}, where one unit in the last place of a
	 * 32-bit float is about {@code 0.004}, so the comparison is relative to the size of the
	 * value rather than a fixed absolute difference.</p>
	 */
	private void assertSharedValue(PackedCollection result) {
		for (int r = 0; r < ROWS; r++) {
			for (int c = 0; c < COLS; c++) {
				double expected = ROW_SUM * (c + 1) + (c + 1) / ROW_SUM;
				assertSimilar("[" + r + ", " + c + "]", expected, result.toDouble(r * COLS + c), 1e-6);
			}
		}
	}

	/**
	 * The consumer is first optimized alone, where the reduction has one reader and is
	 * embedded, then reused in a graph where the reduction has two readers. In the second graph
	 * the shared reduction must not be embedded in any reader, and the value is unchanged.
	 */
	@Test(timeout = 120000)
	public void consumerReusedWhereReductionIsShared() {
		PackedCollection x = input();
		CollectionProducer total = cp(x).sum(1).reshape(ROWS, 1, 1);
		CollectionProducer consumer = cp(x).multiply(total);

		Assert.assertTrue("A reduction with one reader is embedded",
				embedsReduction(Process.asProcess(consumer).optimize()));

		CollectionProducer shared = consumer.add(cp(x).divide(total));
		assertSharedValue(shared.evaluate());

		Assert.assertFalse("A reduction with two readers is embedded in one of them",
				embedsReduction(Process.asProcess(shared).optimize()));
	}

	/**
	 * Optimizing the consumer again in a pass whose reader counts give the same answers reuses
	 * the cached optimization: both passes return the same optimized instance.
	 */
	@Test(timeout = 120000)
	public void consumerReusedWithSameReadersHitsCache() {
		PackedCollection x = input();
		CollectionProducer total = cp(x).sum(1).reshape(ROWS, 1, 1);
		CollectionProducer consumer = cp(x).multiply(total);

		Process<?, ?> first = Process.asProcess(consumer).optimize();
		Process<?, ?> second = Process.asProcess(consumer).optimize();
		Assert.assertSame("The second pass reuses the cached optimization", first, second);
	}

	/**
	 * The consumer is first optimized in a graph where the reduction has two readers, and then
	 * alone, where the reduction has one reader and embedding it is favored.
	 */
	@Test(timeout = 120000)
	public void consumerReusedWhereReductionHasOneReader() {
		PackedCollection x = input();
		CollectionProducer total = cp(x).sum(1).reshape(ROWS, 1, 1);
		CollectionProducer consumer = cp(x).multiply(total);
		CollectionProducer shared = consumer.add(cp(x).divide(total));

		Assert.assertFalse("A reduction with two readers is embedded in one of them",
				embedsReduction(Process.asProcess(shared).optimize()));

		PackedCollection result = consumer.evaluate();
		for (int r = 0; r < ROWS; r++) {
			for (int c = 0; c < COLS; c++) {
				Assert.assertEquals("[" + r + ", " + c + "]", ROW_SUM * (c + 1),
						result.toDouble(r * COLS + c), 1e-3);
			}
		}

		Assert.assertTrue("A reduction with one reader is embedded",
				embedsReduction(Process.asProcess(consumer).optimize()));
	}
}
