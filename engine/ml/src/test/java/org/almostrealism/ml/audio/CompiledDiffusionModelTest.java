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

package org.almostrealism.ml.audio;

import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Tests of the life cycle {@link CompiledDiffusionModel} gives every denoiser, on a one-layer
 * network small enough to compile in moments: weights are read under their names and in their
 * shapes, a weight the network does not read is rejected before compiling, a model without a
 * dictionary runs on freshly allocated weights, and the network is compiled once, refusing a
 * profile it could no longer honour.
 */
public class CompiledDiffusionModelTest extends TestSuiteBase {

	/** The name of the dense weight of {@link DenseDenoiser}. */
	private static final String WEIGHT_KEY = "dense.weight";

	/** The name of the dense bias of {@link DenseDenoiser}. */
	private static final String BIAS_KEY = "dense.bias";

	/** A weight {@link DenseDenoiser} marks as used without reading it. */
	private static final String MARKED_KEY = "dense.ignored";

	/** The network reads its weights from the dictionary and computes {@code weights * x + bias}. */
	@Test(timeout = 120000)
	public void forwardUsesTheDictionaryWeights() {
		DenseDenoiser model = new DenseDenoiser(new StateDictionary(weights()));
		try {
			PackedCollection out = model.forward(pack(1.0, 1.0, 1.0).reshape(shape(1, 3)), null, null, null);
			Assert.assertArrayEquals(new double[] { 6.5, 14.0 }, out.doubleStream().toArray(), 1e-5);

			PackedCollection other = model.forward(pack(1.0, 0.0, -1.0).reshape(shape(1, 3)), null, null, null);
			Assert.assertArrayEquals(new double[] { -1.5, -3.0 }, other.doubleStream().toArray(), 1e-5);
		} finally {
			model.destroy();
		}
	}

	/**
	 * A weight the network neither read nor marked as used is rejected when compiling, naming it and
	 * counting the unused weights; a weight the network marked as used is accepted.
	 */
	@Test(timeout = 120000)
	public void compileRejectsAWeightTheNetworkDoesNotUse() {
		Map<String, PackedCollection> extra = weights();
		extra.put("dense.unknown", new PackedCollection(shape(2)));
		DenseDenoiser rejected = new DenseDenoiser(new StateDictionary(extra));
		try {
			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
					() -> rejected.compile(null));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("dense.unknown"));
			Assert.assertTrue(error.getMessage(), error.getMessage().startsWith("1 weights"));
		} finally {
			rejected.destroy();
		}

		Map<String, PackedCollection> marked = weights();
		marked.put(MARKED_KEY, new PackedCollection(shape(2)));
		DenseDenoiser accepted = new DenseDenoiser(new StateDictionary(marked));
		try {
			accepted.compile(null);
			Assert.assertNotNull(accepted.getCompiledModel());
		} finally {
			accepted.destroy();
		}
	}

	/** A missing weight, or one held in a shape other than the network expects, is rejected by name. */
	@Test(timeout = 120000)
	public void buildRejectsAMissingOrMisshapenWeight() {
		Map<String, PackedCollection> missing = weights();
		missing.remove(BIAS_KEY);
		DenseDenoiser withoutBias = new DenseDenoiser(new StateDictionary(missing));
		try {
			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class, withoutBias::getModel);
			Assert.assertTrue(error.getMessage(), error.getMessage().contains(BIAS_KEY));
		} finally {
			withoutBias.destroy();
		}

		Map<String, PackedCollection> misshapen = weights();
		misshapen.put(WEIGHT_KEY, new PackedCollection(shape(3, 3)));
		DenseDenoiser wrongShape = new DenseDenoiser(new StateDictionary(misshapen));
		try {
			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class, wrongShape::getModel);
			Assert.assertTrue(error.getMessage(), error.getMessage().contains(WEIGHT_KEY));
		} finally {
			wrongShape.destroy();
		}
	}

	/** Without a dictionary every weight is freshly allocated in its expected shape, holding zeros. */
	@Test(timeout = 120000)
	public void withoutADictionaryWeightsAreAllocated() {
		DenseDenoiser model = new DenseDenoiser(null);
		try {
			Assert.assertNull(model.getStateDictionary());
			Assert.assertEquals(shape(2, 3), model.weight(WEIGHT_KEY, 2, 3).getShape());

			PackedCollection out = model.forward(pack(1.0, 2.0, 3.0).reshape(shape(1, 3)), null, null, null);
			Assert.assertArrayEquals(new double[] { 0.0, 0.0 }, out.doubleStream().toArray(), 0.0);
		} finally {
			model.destroy();
		}
	}

	/**
	 * Compiling again with no profile, or with the profile already used, does nothing and keeps the
	 * compiled network; compiling with another profile is refused, whether the network was compiled
	 * with a profile or without one.
	 */
	@Test(timeout = 120000)
	public void compileHappensOnceAndRefusesAnotherProfile() {
		DenseDenoiser unprofiled = new DenseDenoiser(new StateDictionary(weights()));
		try {
			unprofiled.compile(null);
			Object compiled = unprofiled.getCompiledModel();
			unprofiled.compile(null);
			Assert.assertSame(compiled, unprofiled.getCompiledModel());
			Assert.assertNull(unprofiled.getProfile());

			IllegalStateException error = Assert.assertThrows(IllegalStateException.class,
					() -> unprofiled.compile(new OperationProfileNode("late")));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("without a profile"));
		} finally {
			unprofiled.destroy();
		}

		OperationProfileNode profile = new OperationProfileNode("first");
		DenseDenoiser profiled = new DenseDenoiser(new StateDictionary(weights()));
		try {
			profiled.compile(profile);
			Object compiled = profiled.getCompiledModel();
			profiled.compile(profile);
			profiled.compile(null);
			Assert.assertSame(compiled, profiled.getCompiledModel());
			Assert.assertSame(profile, profiled.getProfile());

			IllegalStateException error = Assert.assertThrows(IllegalStateException.class,
					() -> profiled.compile(new OperationProfileNode("second")));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("with another profile"));
		} finally {
			profiled.destroy();
		}
	}

	/**
	 * Compiling for training checks the weights as compiling for inference does, and gives the network
	 * {@code forward} runs from then on. A network that is already compiled is refused until it is
	 * released, whichever way it was compiled; after releasing it the same weights run again.
	 */
	@Test(timeout = 120000)
	public void compileForTrainingSharesTheCompiledNetwork() {
		Map<String, PackedCollection> extra = weights();
		extra.put("dense.unknown", new PackedCollection(shape(2)));
		DenseDenoiser rejected = new DenseDenoiser(new StateDictionary(extra));
		try {
			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
					rejected::compileForTraining);
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("dense.unknown"));
		} finally {
			rejected.destroy();
		}

		DenseDenoiser model = new DenseDenoiser(new StateDictionary(weights()));
		try {
			PackedCollection input = pack(1.0, 1.0, 1.0).reshape(shape(1, 3));
			double[] expected = { 6.5, 14.0 };

			Object training = model.compileForTraining();
			Assert.assertSame(training, model.getCompiledModel());
			Assert.assertArrayEquals(expected, model.forward(input, null, null, null).toArray(), 1e-5);
			Assert.assertThrows(IllegalStateException.class, model::compileForTraining);

			model.releaseCompiledModel();
			Assert.assertFalse(model.isCompiled());
			Assert.assertArrayEquals(expected, model.forward(input, null, null, null).toArray(), 1e-5);
			Assert.assertNotSame(training, model.getCompiledModel());
			Assert.assertThrows(IllegalStateException.class, model::compileForTraining);
		} finally {
			model.destroy();
		}
	}

	/**
	 * The weights of {@link DenseDenoiser}: a {@code [2, 3]} matrix of {@code 1..6} and the bias
	 * {@code (0.5, -1)}.
	 *
	 * @return a new, modifiable map of the weights
	 */
	private Map<String, PackedCollection> weights() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put(WEIGHT_KEY, pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0).reshape(shape(2, 3)));
		weights.put(BIAS_KEY, pack(0.5, -1.0).reshape(shape(2)));
		return weights;
	}

	/**
	 * A denoiser of one dense layer over a {@code [1, 3]} input, which ignores the timestep and the
	 * conditioning, and marks {@link #MARKED_KEY} as used without reading it.
	 */
	private static class DenseDenoiser extends CompiledDiffusionModel implements LayerFeatures {

		/**
		 * Creates the denoiser over the given weights.
		 *
		 * @param stateDictionary the weights, or {@code null} for freshly allocated weights
		 */
		DenseDenoiser(StateDictionary stateDictionary) {
			super(stateDictionary);
		}

		@Override
		protected Model buildModel() {
			Model model = new Model(shape(1, 3));
			model.add(dense(shape(1, 3), weight(WEIGHT_KEY, 2, 3), weight(BIAS_KEY, 2), false));
			markWeightUsed(MARKED_KEY);
			return model;
		}

		@Override
		public PackedCollection forward(PackedCollection x, PackedCollection t,
										PackedCollection crossAttnCond, PackedCollection globalCond) {
			return getCompiledModel().forward(x);
		}
	}
}
