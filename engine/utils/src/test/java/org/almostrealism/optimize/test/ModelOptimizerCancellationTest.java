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
import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests the two ways a caller stops {@link ModelOptimizer} training: {@link ModelOptimizer#setCancellation}
 * between two samples, and an exception thrown by the {@link ModelOptimizer#setProgressCallback progress
 * callback} after an epoch; and the way training stops by itself when an epoch's loss is not finite.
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
		ModelOptimizer optimizer = optimizer();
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

	/**
	 * A runtime exception thrown by the progress callback after the second epoch of five ends
	 * training there and reaches the caller unchanged, with both epochs counted; once the callback
	 * stops throwing, the same optimizer trains on.
	 */
	@Test(timeout = 120000)
	public void callbackExceptionStopsAfterTheEpoch() {
		ModelOptimizer optimizer = optimizer();
		IllegalStateException failure = new IllegalStateException("Could not keep the epoch");
		AtomicInteger told = new AtomicInteger();
		optimizer.setProgressCallback(progress -> {
			if (told.incrementAndGet() == 2) throw failure;
		});

		try {
			optimizer.optimize(5);
			Assert.fail("Training went on after the progress callback failed");
		} catch (IllegalStateException e) {
			Assert.assertSame("The callback's exception is passed on unchanged", failure, e);
		}

		Assert.assertEquals("Told of the first two epochs only", 2, told.get());
		Assert.assertEquals("Both epochs the callback was told of are counted", 2, optimizer.getTotalIterations());

		optimizer.setProgressCallback(null);
		Assert.assertEquals(1, optimizer.optimize(1).getEpochsCompleted());
		Assert.assertEquals(3, optimizer.getTotalIterations());
		optimizer.destroy();
	}

	/**
	 * An epoch whose average loss is infinite stops training there as divergent, even with the
	 * opt-in divergence guard disabled: the result is not finite, not converged and reports one
	 * epoch, and the progress callback was told of that epoch before training stopped.
	 */
	@Test(timeout = 120000)
	public void anInfiniteEpochLossStopsAsDiverged() {
		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			samples.add(ValueTarget.of(pack(i, 1.0, -1.0, 0.5 * i),
					pack(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY)));
		}

		ModelOptimizer optimizer = optimizer(samples);
		Assert.assertEquals(0, optimizer.getDivergenceThreshold(), 0);
		List<Double> told = new ArrayList<>();
		optimizer.setProgressCallback(progress -> told.add(progress.getTrainLoss()));

		TrainingResult result = optimizer.optimize(5);
		Assert.assertEquals(1, result.getEpochsCompleted());
		Assert.assertEquals(1, told.size());
		Assert.assertFalse(Double.isFinite(told.get(0)));
		Assert.assertTrue(result.isDiverged());
		Assert.assertTrue(result.isEarlyStopped());
		Assert.assertFalse(result.isFinite());
		Assert.assertFalse(result.converged());
		optimizer.destroy();
	}

	/** Returns an optimizer of a small dense layer over four samples, which logs nothing. */
	private ModelOptimizer optimizer() {
		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			samples.add(ValueTarget.of(pack(i, 1.0, -1.0, 0.5 * i), pack(0.1 * i, -0.2, 0.3)));
		}

		return optimizer(samples);
	}

	/** Returns an optimizer of a small dense layer over the given samples, which logs nothing. */
	private ModelOptimizer optimizer(List<ValueTarget<PackedCollection>> samples) {
		Model model = new Model(shape(4), 1e-2);
		model.add(dense(pack(0.12, -0.31, 0.25, 0.08, -0.17, 0.22, -0.05, 0.41, 0.33, -0.26, 0.14, -0.09)
				.reshape(shape(3, 4)), pack(0.05, -0.1, 0.02)));
		CompiledModel compiled = model.compile();
		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		optimizer.setLogFrequency(0);
		return optimizer;
	}
}
