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

package org.almostrealism.ml.test;

import io.almostrealism.code.Precision;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.MemoryRegionList;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.DefaultGradientPropagation;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.layers.LoRALinear;
import org.almostrealism.layers.LoRAProjectionFactory;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.ml.audio.LoRADiffusionTransformer;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.MeanSquaredError;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.persist.assets.CollectionEncoder;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Verifies the frozen-parameter contract: a weight gets no gradient and is never updated by
 * training when the {@link Model#freeze(java.util.Collection) model froze it}, when it is the base
 * of a low-rank adapter, or when it is a read-only weight mapped from a checkpoint; and a
 * low-rank adapted model built from a base model updates only its adapter matrices.
 */
public class FrozenParameterTest extends TestSuiteBase implements LayerFeatures {
	/** Number of input rows. */
	private static final int ROWS = 2;

	/** Input width. */
	private static final int IN = 8;

	/** Width of the hidden projections. */
	private static final int HIDDEN = 16;

	/** Output width. */
	private static final int OUT = 12;

	/** Rank of the adapter. */
	private static final int RANK = 4;

	/** Standard deviation of the random weights. */
	private static final double WEIGHT_SCALE = 0.25;

	/** Learning rate of the training steps. */
	private static final double LEARNING_RATE = 0.01;

	/** Number of training steps. */
	private static final int STEPS = 3;

	/** Deterministic random source for the test data. */
	private final Random random = new Random(11);

	/**
	 * A weight in read-only memory, as a weight mapped from a checkpoint is, can never be
	 * updated, so it is frozen and needs no {@link ParameterUpdate}; a weight in writable memory
	 * with no update is not frozen.
	 */
	@Test(timeout = 60000)
	public void readOnlyWeightIsFrozen() {
		Producer<PackedCollection> mapped = p(readOnly(gaussian(shape(HIDDEN))));
		Producer<PackedCollection> writable = p(gaussian(shape(HIDDEN)));
		DefaultGradientPropagation propagation = DefaultGradientPropagation.create("mapped",
				in -> c(in).multiply(mapped).add(writable), Stream.of(mapped, writable));

		Assert.assertTrue("read-only memory is frozen", propagation.isFrozen(0));
		Assert.assertFalse("writable memory with no update is not frozen", propagation.isFrozen(1));
	}

	/**
	 * A weight in read-only memory stays frozen once an update is installed, even an update that
	 * overrides {@link ParameterUpdate#isAppliedTo} to claim every region of memory, while the
	 * writable weight beside it trains.
	 */
	@Test(timeout = 60000)
	public void readOnlyWeightIsFrozenWhateverTheUpdate() {
		Producer<PackedCollection> mapped = p(readOnly(gaussian(shape(HIDDEN))));
		Producer<PackedCollection> writable = p(gaussian(shape(HIDDEN)));
		DefaultGradientPropagation propagation = DefaultGradientPropagation.create("mapped",
				in -> c(in).multiply(mapped).add(writable), Stream.of(mapped, writable));

		ParameterUpdate<PackedCollection> scaled = ParameterUpdate.scaled(LEARNING_RATE);
		propagation.setParameterUpdate(new ParameterUpdate<>() {
			@Override
			public Supplier<Runnable> apply(String name, Producer<PackedCollection> weights,
											Producer<PackedCollection> gradient) {
				return scaled.apply(name, weights, gradient);
			}

			@Override
			public boolean isAppliedTo(MemoryData data) { return true; }
		});

		Assert.assertTrue("read-only memory is frozen whatever the update", propagation.isFrozen(0));
		Assert.assertFalse("writable memory is trained", propagation.isFrozen(1));
	}

	/**
	 * After training steps on a model holding a projection the model froze, a projection whose
	 * weight is read-only checkpoint memory and a low-rank adapter over a base it does not
	 * freeze, every frozen tensor and the adapter base are bit-identical, only the two adapter
	 * matrices changed, and the parameter update was applied to nothing else.
	 */
	@Test(timeout = 5 * 60000)
	public void onlyAdapterTensorsChange() {
		TraversalPolicy inputShape = shape(ROWS, IN);

		PackedCollection frozenWeights = gaussian(shape(HIDDEN, IN));
		PackedCollection frozenBias = gaussian(shape(HIDDEN));

		PackedCollection checkpointWeights = readOnly(gaussian(shape(HIDDEN, HIDDEN)));

		PackedCollection baseWeights = gaussian(shape(OUT, HIDDEN));
		PackedCollection baseBias = gaussian(shape(OUT));
		PackedCollection loraA = gaussian(shape(HIDDEN, RANK));
		PackedCollection loraB = gaussian(shape(RANK, OUT));
		LoRALinear adapter = new LoRALinear(shape(ROWS, HIDDEN), baseWeights, baseBias, RANK, 2.0 * RANK,
				new PackedCollection[] { loraA, loraB });

		Map<String, PackedCollection> frozen = new LinkedHashMap<>();
		frozen.put("frozenWeights", frozenWeights);
		frozen.put("frozenBias", frozenBias);
		frozen.put("checkpointWeights", checkpointWeights);
		frozen.put("baseWeights", baseWeights);
		frozen.put("baseBias", baseBias);
		Map<String, double[]> frozenBefore = snapshot(frozen);
		Map<String, double[]> adapterBefore = snapshot(Map.of("loraA", loraA, "loraB", loraB));

		List<MemoryData> updated = new ArrayList<>();
		Model model = new Model(inputShape, recording(updated, ParameterUpdate.scaled(LEARNING_RATE)));
		model.freeze(List.of(frozenWeights, frozenBias));
		model.add(dense(inputShape, frozenWeights, frozenBias, false));
		model.add(dense(shape(ROWS, HIDDEN), checkpointWeights, null, false));
		model.add(adapter);
		CompiledModel compiled = model.compile();

		assertUpdatedExactly(List.of(loraA, loraB), updated);

		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int i = 0; i < 2; i++) {
			samples.add(ValueTarget.of(new PackedCollection(inputShape).randnFill(random),
					new PackedCollection(shape(ROWS, OUT)).randnFill(random)));
		}

		ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> Dataset.of(samples));
		optimizer.setLossFunction(new MeanSquaredError(shape(ROWS, OUT).traverseEach()));
		optimizer.setLogFrequency(0);
		optimizer.optimize(STEPS);

		snapshot(frozen).forEach((name, after) ->
				Assert.assertArrayEquals(name + " must be bit-identical", frozenBefore.get(name), after, 0.0));
		Assert.assertFalse("loraA must change",
				Arrays.equals(adapterBefore.get("loraA"), loraA.toArray(0, HIDDEN * RANK)));
		Assert.assertFalse("loraB must change",
				Arrays.equals(adapterBefore.get("loraB"), loraB.toArray(0, RANK * OUT)));

		compiled.destroy();
	}

	/**
	 * Building adapters leaves the weights handed to them trainable: neither {@link LoRALinear}
	 * nor a {@link LoRAProjectionFactory}, for a targeted or an untargeted projection, freezes
	 * a caller's weights, so a model sharing them for full fine-tuning still trains them.
	 */
	@Test(timeout = 60000)
	public void adaptersLeaveCallerWeightsTrainable() {
		PackedCollection targetedWeights = gaussian(shape(OUT, HIDDEN));
		PackedCollection targetedBias = gaussian(shape(OUT));
		PackedCollection untargetedWeights = gaussian(shape(OUT, HIDDEN));
		PackedCollection untargetedBias = gaussian(shape(OUT));

		List<LoRALinear> created = new ArrayList<>();
		ProjectionFactory fallback = (shape, weights, bias, target) -> dense(shape, weights, bias, false);
		AdapterConfig config = new AdapterConfig().rank(RANK).alpha(2.0 * RANK)
				.targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV);
		LoRAProjectionFactory factory = new LoRAProjectionFactory(config, created::add, fallback);

		factory.create(shape(ROWS, HIDDEN), targetedWeights, targetedBias,
				AdapterConfig.TargetLayer.SELF_ATTENTION_QKV);
		factory.create(shape(ROWS, HIDDEN), untargetedWeights, untargetedBias,
				AdapterConfig.TargetLayer.SELF_ATTENTION_OUT);

		Assert.assertEquals("only the targeted projection is adapted", 1, created.size());
		Assert.assertSame(targetedWeights, created.get(0).getBaseWeights());
		Assert.assertSame(targetedBias, created.get(0).getBaseBias());

		DefaultGradientPropagation shared = DefaultGradientPropagation.create("shared", in -> in,
				Stream.<Producer<PackedCollection>>of(p(targetedWeights), p(untargetedWeights)));
		shared.setParameterUpdate(ParameterUpdate.scaled(LEARNING_RATE));
		Assert.assertFalse("a caller's weight must stay trainable", shared.isFrozen(0));
		Assert.assertFalse("a caller's weight must stay trainable", shared.isFrozen(1));

		shared.setParameterUpdate(ParameterUpdate.scaled(LEARNING_RATE).excluding(List.of(targetedWeights)));
		Assert.assertTrue("a weight its owner froze is frozen", shared.isFrozen(0));
		Assert.assertFalse(shared.isFrozen(1));
	}

	/**
	 * A weight a {@link Model} froze stays frozen when the model's parameter update is replaced
	 * after freezing, as a caller installing an optimizer on a model it did not build does: the
	 * replacement update is applied to the bias alone.
	 */
	@Test(timeout = 60000)
	public void freezingSurvivesReplacingTheUpdate() {
		TraversalPolicy inputShape = shape(ROWS, IN);
		PackedCollection weights = gaussian(shape(HIDDEN, IN));
		PackedCollection bias = gaussian(shape(HIDDEN));

		Model model = new Model(inputShape, ParameterUpdate.scaled(LEARNING_RATE));
		model.add(dense(inputShape, weights, bias, false));
		model.freeze(List.of(weights));

		List<MemoryData> updated = new ArrayList<>();
		model.setParameterUpdate(recording(updated, ParameterUpdate.scaled(LEARNING_RATE)));
		CompiledModel compiled = model.compile();

		assertUpdatedExactly(List.of(bias), updated);
		compiled.destroy();
	}

	/**
	 * A low-rank adapted diffusion transformer, built on a small synthetic base model, applies its
	 * parameter update to the adapter matrices and nothing else: every weight of the base model,
	 * including the projections no adapter targets, is frozen.
	 */
	@Test(timeout = 15 * 60000)
	public void adaptedTransformerUpdatesOnlyAdapters() {
		LoRADiffusionTransformer transformer = LoRADiffusionTransformer.create(
				8, 16, 1, 2, 1, 0, 16, "rf_denoiser",
				2, 0, null, AdapterConfig.forAudioDiffusion(), false);

		List<MemoryData> updated = new ArrayList<>();
		transformer.compileForTraining(recording(updated, ParameterUpdate.disabled()));

		List<PackedCollection> trainable = transformer.getTrainableParameters();
		log("adapterLayers=" + transformer.getLoraLayers().size() + " updatedWeights=" + updated.size());
		Assert.assertFalse("the configuration must target some projections", trainable.isEmpty());
		assertUpdatedExactly(trainable, updated);

		transformer.releaseCompiledModel();
	}

	/**
	 * Returns a parameter update that records the memory of every weight it is applied to and
	 * then applies {@code update}.
	 *
	 * @param updated receives the memory of each weight the update is applied to
	 * @param update  the update to apply
	 * @return the recording update
	 */
	private ParameterUpdate<PackedCollection> recording(List<MemoryData> updated,
														ParameterUpdate<PackedCollection> update) {
		return (name, weights, gradient) -> {
			updated.addAll(MemoryRegionList.providers(Process.asProcess(weights)).getRegions());
			return update.apply(name, weights, gradient);
		};
	}

	/**
	 * Asserts that the parameter update was applied to exactly the given weights, each once.
	 *
	 * @param expected the weights that must be updated
	 * @param updated  the memory of each weight the update was applied to
	 */
	private void assertUpdatedExactly(List<PackedCollection> expected, List<MemoryData> updated) {
		Set<MemoryData> roots = Collections.newSetFromMap(new IdentityHashMap<>());
		updated.forEach(m -> roots.add(m.getRootDelegate()));
		Assert.assertEquals("one update per trainable weight", expected.size(), updated.size());
		for (PackedCollection weight : expected) {
			Assert.assertTrue("every trainable weight must be updated", roots.contains(weight.getRootDelegate()));
		}
	}

	/**
	 * Copies the values of each named collection to the host.
	 *
	 * @param collections the collections by name
	 * @return their values by name
	 */
	private Map<String, double[]> snapshot(Map<String, PackedCollection> collections) {
		Map<String, double[]> values = new LinkedHashMap<>();
		collections.forEach((name, c) -> values.put(name, c.toArray(0, c.getShape().getTotalSize())));
		return values;
	}

	/**
	 * Returns a collection of normally distributed values with a standard deviation of
	 * {@link #WEIGHT_SCALE}, so that the activations of the test model stay of order one.
	 *
	 * @param shape the shape of the collection
	 * @return the collection
	 */
	private PackedCollection gaussian(TraversalPolicy shape) {
		PackedCollection values = new PackedCollection(shape);
		randn(shape, random).multiply(WEIGHT_SCALE).into(values.traverseEach()).evaluate();
		return values;
	}

	/**
	 * Returns a read-only collection holding the values of {@code source}, as a weight mapped
	 * from a checkpoint is.
	 *
	 * @param source the values
	 * @return a read-only collection holding them
	 */
	private PackedCollection readOnly(PackedCollection source) {
		PackedCollection mapped = CollectionEncoder.decode(CollectionEncoder.encode(source, Precision.FP64), false);
		Assert.assertTrue("the collection must be read-only for this test to mean anything", mapped.isReadOnly());
		return mapped;
	}
}
