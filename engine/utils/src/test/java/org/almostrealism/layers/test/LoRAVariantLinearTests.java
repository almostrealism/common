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

package org.almostrealism.layers.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.algebra.VectorFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.layers.LoRAVariantLinear;
import org.almostrealism.layers.LowRankAdapter;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Tests for {@link LoRAVariantLinear} and the projection factories of the DoRA, BoRA and LoRA-XS
 * forms, with small synthetic weights: the adapted layer equals its base at initialization, its
 * forward pass follows the published formulas, only the adapter's own factors receive gradient
 * (matching finite differences), and the base weight is shared, never copied or released.
 */
public class LoRAVariantLinearTests extends TestSuiteBase implements LayerFeatures {

	/** Number of input rows. */
	private static final int ROWS = 3;

	/** Input width of the base projection. */
	private static final int IN = 6;

	/** Output width of the base projection. */
	private static final int OUT = 5;

	/** Rank of the adapters. */
	private static final int RANK = 2;

	/** Adapter scaling numerator; the delta is scaled by {@code ALPHA / RANK}. */
	private static final double ALPHA = 4.0;

	/** Every form the layer trains: all but plain LoRA. */
	private static final LowRankAdapter.Type[] VARIANTS = {
			LowRankAdapter.Type.DORA_ROWS, LowRankAdapter.Type.DORA_COLS, LowRankAdapter.Type.BORA,
			LowRankAdapter.Type.LORA_XS, LowRankAdapter.Type.DORA_ROWS_XS, LowRankAdapter.Type.DORA_COLS_XS,
			LowRankAdapter.Type.BORA_XS
	};

	/** Deterministic random source for the synthetic weights and inputs. */
	private final Random random = new Random(11);

	/**
	 * Creates a collection of Gaussian values with the given standard deviation.
	 *
	 * @param shape the shape
	 * @param std the standard deviation
	 * @return the new collection
	 */
	private PackedCollection gaussian(TraversalPolicy shape, double std) {
		PackedCollection values = new PackedCollection(shape);
		randn(shape, random).multiply(std).into(values.traverseEach()).evaluate();
		return values;
	}

	/**
	 * At initialization every form computes what the dense base layer computes, because the delta
	 * starts at exactly zero and every magnitude starts at the norm it is divided by. The column
	 * norm the forward pass recomputes on the device can round differently from the one that
	 * initialized the magnitude (by one unit in its last place, observed as two in the output), so
	 * the column forms are held to four units of single-precision rounding, relative to an output of
	 * at least one; the row-magnitude and LoRA-XS forms must match bit for bit.
	 */
	@Test(timeout = 120000)
	public void initialLayerEqualsBase() {
		TraversalPolicy inputShape = shape(ROWS, IN);
		PackedCollection base = gaussian(shape(OUT, IN), 0.5);
		PackedCollection bias = gaussian(shape(OUT), 0.1);
		PackedCollection input = gaussian(inputShape, 1.0);

		Model baseModel = new Model(inputShape);
		baseModel.add(dense(inputShape, base, bias, false));
		CompiledModel baseCompiled = baseModel.compile();
		double[] expected = baseCompiled.forward(input).toArray(0, ROWS * OUT);

		for (LowRankAdapter.Type variant : VARIANTS) {
			LoRAVariantLinear layer = new LoRAVariantLinear(inputShape, base, bias, variant, RANK, ALPHA);
			Model model = new Model(inputShape);
			model.add(layer);
			CompiledModel compiled = model.compile();

			double[] actual = compiled.forward(input).toArray(0, ROWS * OUT);
			double maxDifference = 0.0;
			for (int i = 0; i < expected.length; i++) {
				maxDifference = Math.max(maxDifference, Math.abs(expected[i] - actual[i]));
				Assert.assertEquals(variant + " output " + i + " at initialization", expected[i], actual[i],
						variant.hasColumnMagnitude() ? 4 * Math.ulp(1.0f) * Math.max(1.0, Math.abs(expected[i])) : 0.0);
			}

			log(variant + " maxDifference=" + maxDifference);
			compiled.destroy();
		}

		baseCompiled.destroy();
	}

	/**
	 * With trained (non-zero) factors, the forward pass of every form equals {@code V x + b}, with the
	 * adapted weight {@code V} computed here from the published formulas: the scaled low-rank delta
	 * added to the base, then each row rescaled to its magnitude, then each column.
	 */
	@Test(timeout = 120000)
	public void forwardFollowsPublishedFormulas() {
		TraversalPolicy inputShape = shape(ROWS, IN);
		PackedCollection base = gaussian(shape(OUT, IN), 0.5);
		PackedCollection bias = gaussian(shape(OUT), 0.1);
		PackedCollection input = gaussian(inputShape, 1.0);

		for (LowRankAdapter.Type variant : VARIANTS) {
			LoRAVariantLinear layer = new LoRAVariantLinear(inputShape, base, bias, variant, RANK, ALPHA);
			Model model = new Model(inputShape);
			model.add(layer);
			CompiledModel compiled = model.compile();
			train(layer);
			double[] actual = compiled.forward(input).toArray(0, ROWS * OUT);

			double[][] v = referenceAdaptedWeight(layer);
			double[] w = bias.toArray(0, OUT);
			double[] x = input.toArray(0, ROWS * IN);
			for (int r = 0; r < ROWS; r++) {
				for (int o = 0; o < OUT; o++) {
					double expected = w[o];
					for (int i = 0; i < IN; i++) expected += v[o][i] * x[r * IN + i];
					assertEquals(variant + " row " + r + " output " + o, expected, actual[r * OUT + o], 1e-4);
				}
			}

			compiled.destroy();
		}
	}

	/**
	 * Training reaches only the adapter's own factors, and their gradients match central finite
	 * differences of the loss {@code L = sum(g * y)} along random directions; the base weight and
	 * bias are left bit-identical by the backward pass.
	 */
	@Test(timeout = 300000)
	public void onlyAdapterFactorsReceiveGradient() {
		TraversalPolicy inputShape = shape(ROWS, IN);
		PackedCollection base = gaussian(shape(OUT, IN), 0.5);
		PackedCollection bias = gaussian(shape(OUT), 0.1);
		PackedCollection input = gaussian(inputShape, 1.0);
		PackedCollection upstream = gaussian(shape(ROWS, OUT), 1.0);
		double[] baseBefore = base.toArray(0, OUT * IN);
		double[] biasBefore = bias.toArray(0, OUT);
		double[] g = upstream.toArray(0, ROWS * OUT);

		for (LowRankAdapter.Type variant : VARIANTS) {
			LoRAVariantLinear layer = new LoRAVariantLinear(inputShape, base, bias, variant, RANK, ALPHA);
			List<PackedCollection> captured = new ArrayList<>();
			Model model = new Model(inputShape, capture(captured));
			model.add(layer);
			CompiledModel compiled = model.compile(true, true);
			train(layer);
			compiled.forward(input);
			compiled.backward(upstream);

			List<PackedCollection> weights = layer.getWeights();
			Assert.assertEquals(variant + " gradients", weights.size(), captured.size());
			Assert.assertArrayEquals(variant + " base weight", baseBefore, base.toArray(0, OUT * IN), 0.0);
			Assert.assertArrayEquals(variant + " base bias", biasBefore, bias.toArray(0, OUT), 0.0);

			for (int k = 0; k < weights.size(); k++) {
				assertDirectionalDerivatives(variant + " factor " + k, compiled, input, weights.get(k),
						captured.get(k), g);
			}

			compiled.destroy();
		}
	}

	/**
	 * The factory adapts only the targeted projections, with the configured rank, alpha and form,
	 * registering each adapter; the adapter holds the caller's base weight itself rather than a
	 * copy, and releasing the adapter leaves the base weight intact.
	 */
	@Test(timeout = 120000)
	public void factorySharesTheBaseWeight() {
		TraversalPolicy inputShape = shape(ROWS, IN);
		PackedCollection base = gaussian(shape(OUT, IN), 0.5);
		double[] baseBefore = base.toArray(0, OUT * IN);
		AdapterConfig config = new AdapterConfig().rank(RANK).alpha(ALPHA)
				.targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV);

		for (LowRankAdapter.Type variant : VARIANTS) {
			List<LoRAVariantLinear> layers = new ArrayList<>();
			ProjectionFactory factory = ProjectionFactory.loraVariant(config, variant, layers);

			CellularLayer untargeted = factory.create(inputShape, base, AdapterConfig.TargetLayer.FFN_OUT);
			Assert.assertFalse(variant + " untargeted", untargeted instanceof LoRAVariantLinear);

			CellularLayer targeted = factory.create(inputShape, base, AdapterConfig.TargetLayer.SELF_ATTENTION_QKV);
			Assert.assertEquals(1, layers.size());
			Assert.assertSame(targeted, layers.get(0));

			LoRAVariantLinear adapter = layers.get(0);
			Assert.assertSame(base, adapter.getBaseWeights());
			Assert.assertEquals(variant, adapter.getAdapter().getType());
			Assert.assertEquals(RANK, adapter.getAdapter().getRank());
			Assert.assertFalse(adapter.getWeights().contains(base));

			adapter.destroy();
			Assert.assertArrayEquals(variant + " base after release", baseBefore, base.toArray(0, OUT * IN), 0.0);
		}
	}

	/**
	 * A factory without a configuration never adapts: every projection, including one a
	 * configuration would have targeted, comes from the dense fallback and nothing is registered.
	 * A factory without a list still adapts the targeted projections.
	 */
	@Test(timeout = 120000)
	public void factoryWithoutConfigurationNeverAdapts() {
		TraversalPolicy inputShape = shape(ROWS, IN);
		PackedCollection base = gaussian(shape(OUT, IN), 0.5);

		List<LoRAVariantLinear> layers = new ArrayList<>();
		ProjectionFactory factory = ProjectionFactory.loraVariant(null, LowRankAdapter.Type.BORA, layers);
		for (AdapterConfig.TargetLayer target : AdapterConfig.TargetLayer.values()) {
			CellularLayer layer = factory.create(inputShape, base, target);
			Assert.assertFalse(target + " adapted without a configuration", layer instanceof LoRAVariantLinear);
		}
		Assert.assertTrue(layers.isEmpty());

		AdapterConfig config = new AdapterConfig().rank(RANK).alpha(ALPHA)
				.targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV);
		CellularLayer targeted = ProjectionFactory.loraVariant(config, LowRankAdapter.Type.BORA, null)
				.create(inputShape, base, AdapterConfig.TargetLayer.SELF_ATTENTION_QKV);
		Assert.assertTrue(targeted instanceof LoRAVariantLinear);
		((LoRAVariantLinear) targeted).destroy();
	}

	/**
	 * Fixed LoRA-XS bases supplied by the caller are used by reference: compiling the model does not
	 * reinitialize them, only the core is trainable, and releasing the layer leaves them intact.
	 */
	@Test(timeout = 120000)
	public void suppliedBasesAreShared() {
		TraversalPolicy inputShape = shape(ROWS, IN);
		PackedCollection base = gaussian(shape(OUT, IN), 0.5);
		PackedCollection down = gaussian(shape(RANK, IN), 0.5);
		PackedCollection up = gaussian(shape(OUT, RANK), 0.5);
		double[] downBefore = down.toArray(0, RANK * IN);
		double[] upBefore = up.toArray(0, OUT * RANK);

		LoRAVariantLinear layer = new LoRAVariantLinear(inputShape, base, null,
				LowRankAdapter.Type.LORA_XS, RANK, ALPHA, down, up);
		Assert.assertSame(down, layer.getAdapter().getDown());
		Assert.assertSame(up, layer.getAdapter().getUp());
		Assert.assertEquals(1, layer.getWeights().size());
		Assert.assertSame(layer.getAdapter().getCore(), layer.getWeights().get(0));

		Model model = new Model(inputShape);
		model.add(layer);
		CompiledModel compiled = model.compile();
		Assert.assertArrayEquals("down after setup", downBefore, down.toArray(0, RANK * IN), 0.0);
		Assert.assertArrayEquals("up after setup", upBefore, up.toArray(0, OUT * RANK), 0.0);

		compiled.destroy();
		layer.destroy();
		Assert.assertArrayEquals("down after release", downBefore, down.toArray(0, RANK * IN), 0.0);
		Assert.assertArrayEquals("up after release", upBefore, up.toArray(0, OUT * RANK), 0.0);
	}

	/**
	 * A layer built over the trained factors of another adapter computes with them, and compiling it a
	 * second time leaves them as they are rather than initializing them again.
	 */
	@Test(timeout = 120000)
	public void trainedFactorsAreKept() {
		TraversalPolicy inputShape = shape(ROWS, IN);
		PackedCollection base = gaussian(shape(OUT, IN), 0.5);
		PackedCollection input = gaussian(inputShape, 1.0);

		LowRankAdapter trained = new LowRankAdapter(gaussian(shape(RANK, IN), 0.5), gaussian(shape(OUT, RANK), 0.5),
				null, gaussian(shape(OUT), 1.0), gaussian(shape(IN), 1.0), ALPHA);
		LoRAVariantLinear layer = new LoRAVariantLinear(inputShape, base, null, trained);
		Assert.assertSame(trained, layer.getAdapter());
		Assert.assertEquals(4, layer.getWeights().size());

		List<double[]> before = new ArrayList<>();
		layer.getWeights().forEach(factor -> before.add(factor.toArray()));
		double[][] v = referenceAdaptedWeight(layer);
		double[] x = input.toArray(0, ROWS * IN);
		double[] expected = new double[ROWS * OUT];
		for (int i = 0; i < expected.length * IN; i++) {
			int row = i / (OUT * IN);
			int output = i / IN % OUT;
			expected[row * OUT + output] += v[output][i % IN] * x[row * IN + i % IN];
		}

		for (int compilation = 0; compilation < 2; compilation++) {
			Model model = new Model(inputShape);
			model.add(layer);
			CompiledModel compiled = model.compile();
			Assert.assertArrayEquals("output of compilation " + compilation, expected,
					compiled.forward(input).toArray(0, ROWS * OUT), 1e-4);
			for (int i = 0; i < before.size(); i++) {
				Assert.assertArrayEquals("factor " + i + " after compilation " + compilation,
						before.get(i), layer.getWeights().get(i).toArray(), 0.0);
			}
		}

		layer.destroy();
	}

	/**
	 * The layer rejects plain LoRA (which {@code LoRALinear} trains), a base weight that is not a
	 * matrix, a rank below one, fixed bases for a form without a core, and bases of the wrong shape.
	 */
	@Test(timeout = 120000)
	public void invalidConfigurationsAreRejected() {
		TraversalPolicy inputShape = shape(ROWS, IN);
		PackedCollection base = gaussian(shape(OUT, IN), 0.5);
		PackedCollection flat = gaussian(shape(OUT * IN), 0.5);
		PackedCollection downBasis = gaussian(shape(RANK, IN), 0.5);
		PackedCollection wrongDown = gaussian(shape(RANK + 1, IN), 0.5);

		List<Runnable> invalid = List.of(
				() -> new LoRAVariantLinear(inputShape, base, null, LowRankAdapter.Type.LORA, RANK, ALPHA),
				() -> new LoRAVariantLinear(inputShape, flat, null, LowRankAdapter.Type.BORA, RANK, ALPHA),
				() -> new LoRAVariantLinear(inputShape, base, null, LowRankAdapter.Type.BORA, 0, ALPHA),
				() -> new LoRAVariantLinear(inputShape, base, null, LowRankAdapter.Type.DORA_ROWS, RANK, ALPHA,
						downBasis, null),
				() -> new LoRAVariantLinear(inputShape, base, null, LowRankAdapter.Type.LORA_XS, RANK, ALPHA,
						wrongDown, null),
				() -> ProjectionFactory.loraVariant(new AdapterConfig(), LowRankAdapter.Type.LORA, null));

		for (int i = 0; i < invalid.size(); i++) {
			try {
				invalid.get(i).run();
				Assert.fail("configuration " + i + " must be rejected");
			} catch (IllegalArgumentException expected) {
				Assert.assertNotNull(expected.getMessage());
			}
		}
	}

	/**
	 * Sets the adapter's delta factors to non-zero values, as training would, so that the adapted
	 * weight differs from the base.
	 *
	 * @param layer the adapter layer
	 */
	private void train(LoRAVariantLinear layer) {
		LowRankAdapter adapter = layer.getAdapter();
		PackedCollection trained = adapter.getCore() != null ? adapter.getCore() : adapter.getUp();
		randn(trained.getShape(), random).multiply(0.5).into(trained.traverseEach()).evaluate();
	}

	/**
	 * Computes the adapted weight of a layer from its factors with the published formulas.
	 *
	 * @param layer the adapter layer
	 * @return the {@code [OUT][IN]} adapted weight
	 */
	private double[][] referenceAdaptedWeight(LoRAVariantLinear layer) {
		double[] w = layer.getBaseWeights().toArray(0, OUT * IN);
		LowRankAdapter adapter = layer.getAdapter();
		double[] down = adapter.getDown().toArray(0, RANK * IN);
		double[] up = adapter.getUp().toArray(0, OUT * RANK);
		double[] core = adapter.getCore() == null ? null : adapter.getCore().toArray(0, RANK * RANK);
		double scale = ALPHA / RANK;

		double[][] v = new double[OUT][IN];
		for (int o = 0; o < OUT; o++) {
			for (int i = 0; i < IN; i++) {
				double delta = 0.0;
				for (int r = 0; r < RANK; r++) {
					double effectiveUp = up[o * RANK + r];
					if (core != null) {
						effectiveUp = 0.0;
						for (int q = 0; q < RANK; q++) effectiveUp += up[o * RANK + q] * core[q * RANK + r];
					}
					delta += effectiveUp * down[r * IN + i];
				}
				v[o][i] = w[o * IN + i] + scale * delta;
			}
		}

		if (adapter.getRowMagnitude() != null) {
			double[] m = adapter.getRowMagnitude().toArray(0, OUT);
			for (int o = 0; o < OUT; o++) {
				double norm = 0.0;
				for (int i = 0; i < IN; i++) norm += v[o][i] * v[o][i];
				double factor = m[o] / (Math.sqrt(norm) + VectorFeatures.RESCALE_EPSILON);
				for (int i = 0; i < IN; i++) v[o][i] *= factor;
			}
		}

		if (adapter.getColumnMagnitude() != null) {
			double[] m = adapter.getColumnMagnitude().toArray(0, IN);
			for (int i = 0; i < IN; i++) {
				double norm = 0.0;
				for (int o = 0; o < OUT; o++) norm += v[o][i] * v[o][i];
				double factor = m[i] / (Math.sqrt(norm) + VectorFeatures.RESCALE_EPSILON);
				for (int o = 0; o < OUT; o++) v[o][i] *= factor;
			}
		}

		return v;
	}

	/**
	 * Returns a parameter update that leaves every weight unchanged and stores each gradient it is
	 * given, in the order the layer lists its weights.
	 *
	 * @param captured receives one gradient collection per weight
	 * @return the capturing update
	 */
	private ParameterUpdate<PackedCollection> capture(List<PackedCollection> captured) {
		return (name, weights, gradient) -> {
			PackedCollection destination = new PackedCollection(shape(gradient));
			captured.add(destination);
			return a(name + " gradient", each(p(destination)), gradient);
		};
	}

	/**
	 * Checks a factor's analytic gradient against central finite differences of
	 * {@code L = sum(g * y)} along two random directions, restoring the factor afterwards.
	 *
	 * @param label a name for failure messages
	 * @param model the compiled model
	 * @param input the model input
	 * @param factor the factor to perturb
	 * @param gradient the analytic gradient of the loss with respect to {@code factor}
	 * @param g the upstream gradient
	 */
	private void assertDirectionalDerivatives(String label, CompiledModel model, PackedCollection input,
											  PackedCollection factor, PackedCollection gradient, double[] g) {
		int size = factor.getShape().getTotalSize();
		double[] analytic = gradient.toArray(0, size);
		PackedCollection original = new PackedCollection(factor.getShape());
		cp(factor).into(original.traverseEach()).evaluate();
		double step = 1e-2;

		for (int d = 0; d < 2; d++) {
			PackedCollection direction = gaussian(factor.getShape(), 1.0);
			double[] v = direction.toArray(0, size);
			double expected = 0.0;
			for (int i = 0; i < size; i++) expected += analytic[i] * v[i];

			double[] losses = new double[2];
			for (int sign = 0; sign < 2; sign++) {
				double h = sign == 0 ? step : -step;
				cp(original).add(cp(direction).multiply(h)).into(factor.traverseEach()).evaluate();
				double[] y = model.forward(input).toArray(0, g.length);
				for (int i = 0; i < g.length; i++) losses[sign] += g[i] * y[i];
			}

			double numeric = (losses[0] - losses[1]) / (2 * step);
			log(label + " analytic=" + expected + " finiteDifference=" + numeric);
			Assert.assertEquals(label, expected, numeric, 1e-2 * Math.max(1.0, Math.abs(expected)));
			direction.destroy();
		}

		cp(original).into(factor.traverseEach()).evaluate();
		original.destroy();
	}
}
