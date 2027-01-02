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

package org.almostrealism.ml.audio;

import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Checks the checkpoint lifecycle {@link CheckpointDiffusionModel} gives every subclass, on a
 * network of one dense projection {@code [2, 3]}: weights are read by name and shape, a checkpoint
 * holding a weight the network does not read is rejected unless it is declared unused, compiling
 * happens once, and without a dictionary the weights are allocated empty and released with the model.
 */
public class CheckpointDiffusionModelTest extends TestSuiteBase {

	/** The weight of the projection. */
	private static final String WEIGHT = "proj.weight";

	/** The bias of the projection. */
	private static final String BIAS = "proj.bias";

	/** A weight no network reads. */
	private static final String EXTRA = "extra.weight";

	/** A {@link CheckpointDiffusionModel} whose network is the dense projection of three features to two. */
	private static class ProjectionModel extends CheckpointDiffusionModel implements LayerFeatures {
		/** Whether {@link #buildModel()} declares {@link #EXTRA} unused. */
		private final boolean declareExtra;

		/** The projection's weight, as {@link #buildModel()} obtained it. */
		private PackedCollection weight;

		/** The projection's bias, as {@link #buildModel()} obtained it. */
		private PackedCollection bias;

		/** How many times {@link #buildModel()} ran. */
		private int builds;

		/**
		 * Creates the model.
		 *
		 * @param weights      the checkpoint, or {@code null} to allocate empty weights
		 * @param declareExtra whether to declare {@link #EXTRA} unused
		 */
		ProjectionModel(StateDictionary weights, boolean declareExtra) {
			super("the projection", weights);
			this.declareExtra = declareExtra;
		}

		@Override
		protected Model buildModel() {
			builds++;
			weight = createWeight(WEIGHT, 2, 3);
			bias = createWeight(BIAS, 2);
			if (declareExtra) declareUnusedWeights(EXTRA);

			Model model = new Model(shape(1, 3));
			model.add(dense(weight, bias));
			return model;
		}

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										PackedCollection crossAttnCond, PackedCollection globalCond) {
			compile(null);
			return getCompiled().forward(x);
		}
	}

	/**
	 * Builds a checkpoint with the projection {@code [[1, 2, 3], [4, 5, 6]]} and bias {@code [10, 20]}.
	 *
	 * @param weightShape the stored shape of the projection's weight, which the network reads as {@code [2, 3]}
	 * @param extra       whether to add a weight the network does not read
	 * @return the checkpoint, which owns its weights
	 */
	private StateDictionary checkpoint(int[] weightShape, boolean extra) {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put(WEIGHT, PackedCollection.of(1.0, 2.0, 3.0, 4.0, 5.0, 6.0).reshape(shape(weightShape)));
		weights.put(BIAS, PackedCollection.of(10.0, 20.0));

		if (extra) weights.put(EXTRA, new PackedCollection(shape(1)));
		return new StateDictionary(weights);
	}

	/** The network computes with the checkpoint's weights, compiles once, and destroy releases the checkpoint. */
	@Test(timeout = 120000)
	public void readsTheCheckpointAndCompilesOnce() {
		StateDictionary weights = checkpoint(new int[] {2, 3}, false);
		ProjectionModel model = new ProjectionModel(weights, false);
		PackedCollection x = PackedCollection.of(1.0, 1.0, 2.0).reshape(shape(1, 3));

		try {
			Assert.assertSame(model, model.compile(null));
			CompiledModel first = model.getCompiled();
			Assert.assertNotNull(first);
			Assert.assertSame(model, model.compile(null));
			Assert.assertSame(first, model.getCompiled());
			Assert.assertEquals(1, model.builds);
			Assert.assertNull(model.getProfile());

			double[] out = model.forward(x, null, null, null).toArray();
			Assert.assertArrayEquals(new double[] {19.0, 41.0}, out, 1e-5);
			Assert.assertTrue(weights.unreadKeys().isEmpty());
		} finally {
			model.destroy();
			x.destroy();
		}

		Assert.assertTrue(model.weight.isDestroyed());
		Assert.assertNull(model.getCompiled());
		model.destroy();
	}

	/** A weight the network does not read fails compilation, naming the weight and the model, unless declared unused. */
	@Test(timeout = 120000)
	public void unreadWeightIsRejectedUnlessDeclared() {
		ProjectionModel strict = new ProjectionModel(checkpoint(new int[] {2, 3}, true), false);
		try {
			IllegalStateException error = Assert.assertThrows(IllegalStateException.class,
					() -> strict.compile(null));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains(EXTRA));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("the projection"));
			Assert.assertNull(strict.getCompiled());
		} finally {
			strict.destroy();
		}

		ProjectionModel lenient = new ProjectionModel(checkpoint(new int[] {2, 3}, true), true);
		try {
			lenient.compile(null);
			Assert.assertNotNull(lenient.getCompiled());
		} finally {
			lenient.destroy();
		}
	}

	/**
	 * Compiling for training checks the weights as compiling for inference does, and takes the place
	 * of a network compiled earlier without building the network again.
	 */
	@Test(timeout = 120000)
	public void trainingCompilationChecksWeightsAndReplacesTheEarlierOne() {
		ProjectionModel strict = new ProjectionModel(checkpoint(new int[] {2, 3}, true), false);
		try {
			Assert.assertThrows(IllegalStateException.class, () -> strict.compile(true, null));
			Assert.assertNull(strict.getCompiled());
		} finally {
			strict.destroy();
		}

		ProjectionModel model = new ProjectionModel(checkpoint(new int[] {2, 3}, false), false);
		PackedCollection x = PackedCollection.of(1.0, 1.0, 2.0).reshape(shape(1, 3));
		try {
			CompiledModel inference = model.compile(null).getCompiled();
			CompiledModel training = model.compile(true, null);
			Assert.assertNotSame(inference, training);
			Assert.assertSame(training, model.getCompiled());
			Assert.assertEquals(1, model.builds);
			Assert.assertArrayEquals(new double[] {19.0, 41.0},
					model.forward(x, null, null, null).toArray(), 1e-5);
		} finally {
			model.destroy();
			x.destroy();
		}
	}

	/** A profile given after compilation would record nothing, so it is rejected unless it is the one in use. */
	@Test(timeout = 120000)
	public void profileGivenAfterCompilationIsRejected() {
		ProjectionModel model = new ProjectionModel(checkpoint(new int[] {2, 3}, false), false);
		OperationProfileNode profile = new OperationProfileNode("first");
		OperationProfileNode late = new OperationProfileNode("late");
		try {
			model.compile(profile);
			Assert.assertSame(profile, model.getProfile());
			Assert.assertSame(model, model.compile(profile));
			Assert.assertSame(model, model.compile(null));
			Assert.assertThrows(IllegalStateException.class, () -> model.compile(late));
			Assert.assertSame(profile, model.getProfile());

			model.releaseCompiled();
			Assert.assertNull(model.getProfile());
			Assert.assertSame(late, model.compile(late).getProfile());
		} finally {
			model.destroy();
		}
	}

	/** A weight stored in another shape than the topology implies is rejected when the network is built. */
	@Test(timeout = 120000)
	public void mismatchedWeightShapeIsRejected() {
		ProjectionModel model = new ProjectionModel(checkpoint(new int[] {3, 2}, false), false);
		try {
			Assert.assertThrows(IllegalArgumentException.class, () -> model.compile(null));
			Assert.assertNull(model.getCompiled());
		} finally {
			model.destroy();
		}
	}

	/** Without a dictionary the weights are allocated in the topology's shapes and released with the model. */
	@Test(timeout = 120000)
	public void withoutCheckpointWeightsAreAllocatedAndReleased() {
		ProjectionModel model = new ProjectionModel(null, true);
		try {
			model.compile(null);
			Assert.assertNull(model.getStateDictionary());
			Assert.assertEquals(shape(2, 3), model.weight.getShape());
			Assert.assertEquals(shape(2), model.bias.getShape());
			Assert.assertFalse(model.weight.isDestroyed());
			Assert.assertFalse(model.bias.isDestroyed());
		} finally {
			model.destroy();
		}

		Assert.assertTrue(model.weight.isDestroyed());
		Assert.assertTrue(model.bias.isDestroyed());
	}
}
