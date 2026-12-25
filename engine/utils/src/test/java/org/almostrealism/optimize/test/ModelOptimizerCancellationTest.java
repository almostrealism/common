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

package org.almostrealism.optimize.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests that {@link ModelOptimizer#setCancellation} stops training between two samples.
 */
public class ModelOptimizerCancellationTest extends TestSuiteBase implements LayerFeatures {

	/**
	 * A cancellation that answers {@code true} before the third sample stops the epoch there with
	 * a {@link CancellationException}, after two samples were trained and before the epoch is
	 * counted; once the cancellation answers {@code false} again, the same optimizer trains a
	 * whole epoch.
	 */
	@Test(timeout = 120000)
	public void cancellationStopsBetweenSamples() {
		Model model = new Model(shape(4), 1e-2);
		model.add(dense(pack(0.12, -0.31, 0.25, 0.08, -0.17, 0.22, -0.05, 0.41, 0.33, -0.26, 0.14, -0.09)
				.reshape(shape(3, 4)), pack(0.05, -0.1, 0.02)));
		CompiledModel compiled = model.compile();

		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			samples.add(ValueTarget.of(pack(i, 1.0, -1.0, 0.5 * i), pack(0.1 * i, -0.2, 0.3)));
		}

		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		optimizer.setLogFrequency(0);
		AtomicInteger asked = new AtomicInteger();
		optimizer.setCancellation(() -> asked.incrementAndGet() > 2);

		try {
			optimizer.optimize(1);
			Assert.fail("Training went on after it was cancelled");
		} catch (CancellationException expected) {
			Assert.assertEquals("Asked before each of the first three samples", 3, asked.get());
		}

		Assert.assertEquals("The cancelled epoch is not counted", 0, optimizer.getTotalIterations());

		optimizer.setCancellation(() -> false);
		Assert.assertEquals(1, optimizer.optimize(1).getEpochsCompleted());
		Assert.assertEquals(1, optimizer.getTotalIterations());
		optimizer.destroy();
	}
}
