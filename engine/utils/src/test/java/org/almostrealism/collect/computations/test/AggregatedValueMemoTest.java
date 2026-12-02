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

import io.almostrealism.expression.Expression;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.kernel.DefaultKernelStructureContext;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.scope.ExpressionCache;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.AggregatedProducerComputation;
import org.almostrealism.collect.computations.CollectionSumComputation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests how {@link AggregatedProducerComputation#getValueAt(Expression)} uses the value memo
 * of the active {@link ExpressionCache}. The combined form of an aggregation is kept and
 * returned again, while the direct read that loop replacement produces is never taken from the
 * memo, so a value kept under the same index before {@code prepareScope} found the unique
 * offset cannot stand in for it.
 */
public class AggregatedValueMemoTest extends TestSuiteBase {

	/**
	 * Prepares the scope of the given aggregation, as compiling it into a kernel does.
	 *
	 * @param aggregation the aggregation to prepare
	 */
	private static void prepare(AggregatedProducerComputation aggregation) {
		MemoryDataArgumentMap arguments = MemoryDataArgumentMap.create(
				Hardware.getLocalHardware().getComputeContext(), null);
		KernelStructureContext context = new DefaultKernelStructureContext();
		aggregation.prepareScope(arguments, context);
	}

	/**
	 * Returns an expression that no aggregation would build, standing for a value kept in the
	 * memo under an index.
	 *
	 * @param name the name of the reference
	 * @return the expression
	 */
	private static Expression<Double> kept(String name) {
		return new StaticReference<>(Double.class, name);
	}

	/**
	 * The rows of a diagonal matrix each hold a single non-zero entry, so their sums replace
	 * the loop with a direct read. A value kept for the same index beforehand is not returned:
	 * the sum builds the direct read, and the evaluated sums are the diagonal entries.
	 */
	@Test(timeout = 60000)
	public void replacedLoopValueIsNotTakenFromTheMemo() {
		PackedCollection vector = pack(2.0, 3.0, 5.0);
		CollectionSumComputation sum = new CollectionSumComputation(diagonal(cp(vector)).traverse(1));
		Assert.assertTrue(sum.isReplaceLoop());

		Expression<Double> stale = kept("staleCombinedValue");

		ExpressionCache cache = new ExpressionCache();
		cache.use(() -> {
			cache.getValueAt(sum, e(1), () -> stale);
			prepare(sum);

			Assert.assertTrue("a diagonal row has a unique non-zero entry",
					sum.uniqueNonZeroOffset(new DefaultIndex("memoRow", 3),
							new DefaultIndex("memoCol", 1), e(0)) != null);

			Expression<Double> value = sum.getValueAt(e(1));
			Assert.assertNotSame(stale, value);
			Assert.assertNotEquals(stale, value);
		});

		PackedCollection result = new CollectionSumComputation(diagonal(cp(vector)).traverse(1)).evaluate();
		Assert.assertEquals(2.0, result.toDouble(0), 1e-10);
		Assert.assertEquals(3.0, result.toDouble(1), 1e-10);
		Assert.assertEquals(5.0, result.toDouble(2), 1e-10);
	}

	/**
	 * The rows of a dense matrix have no unique non-zero entry, so their sums keep the loop and
	 * the combined value is built once and returned again from the memo while the cache is
	 * active.
	 */
	@Test(timeout = 60000)
	public void combinedValueIsReturnedFromTheMemo() {
		PackedCollection matrix = pack(1.0, 2.0, 3.0, 4.0).reshape(shape(2, 2));
		CollectionSumComputation sum = new CollectionSumComputation(cp(matrix).traverse(1));

		Expression<Double> kept = kept("keptCombinedValue");

		ExpressionCache cache = new ExpressionCache();
		cache.use(() -> {
			prepare(sum);
			Assert.assertNull("a dense row has no unique non-zero entry",
					sum.uniqueNonZeroOffset(new DefaultIndex("denseRow", 2),
							new DefaultIndex("denseCol", 1), e(0)));

			cache.getValueAt(sum, e(1), () -> kept);
			Assert.assertSame(kept, sum.getValueAt(e(1)));
		});

		PackedCollection result = new CollectionSumComputation(cp(matrix).traverse(1)).evaluate();
		Assert.assertEquals(3.0, result.toDouble(0), 1e-10);
		Assert.assertEquals(7.0, result.toDouble(1), 1e-10);
	}
}
