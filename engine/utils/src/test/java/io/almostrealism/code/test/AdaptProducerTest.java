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

package io.almostrealism.code.test;

import io.almostrealism.code.AdaptProducer;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.test.OptimizationCountingProducer;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies how {@link AdaptProducer} compiles the producer it adapts and the producers of its
 * arguments.
 */
public class AdaptProducerTest extends TestSuiteBase {

	/**
	 * The adapted producer and each argument producer are optimized before they are compiled,
	 * so that {@link Process#optimize()} decides their kernel boundaries. Each is optimized once
	 * for the evaluable, however often that is evaluated.
	 */
	@Test(timeout = 60000)
	public void producersAreOptimizedBeforeCompilation() {
		AtomicInteger adapted = new AtomicInteger();
		AtomicInteger first = new AtomicInteger();
		AtomicInteger second = new AtomicInteger();

		try (PackedCollection a = pack(2.0, 3.0); PackedCollection b = pack(5.0, 7.0)) {
			AdaptProducer<PackedCollection> producer = new AdaptProducer<>(
					new OptimizationCountingProducer(cv(shape(2), 0).subtract(cv(shape(2), 1)), adapted),
					new OptimizationCountingProducer(cp(a).multiply(cp(b)), first),
					new OptimizationCountingProducer(cp(a).add(cp(b)), second));
			Evaluable<PackedCollection> evaluable = producer.get();

			for (int i = 0; i < 3; i++) {
				PackedCollection result = evaluable.evaluate();
				Assert.assertEquals(3.0, result.toDouble(0), 1e-5);
				Assert.assertEquals(11.0, result.toDouble(1), 1e-5);
				Assert.assertEquals(1, adapted.get());
				Assert.assertEquals(1, first.get());
				Assert.assertEquals(1, second.get());
			}
		}
	}
}
