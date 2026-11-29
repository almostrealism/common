/*
 * Copyright 2024 Michael Murray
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
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.PackedCollectionEnumerate;
import org.almostrealism.graph.Cell;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.jni.NativeCompiler;
import org.almostrealism.layers.BackPropagationCell;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.GradientTestFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.function.Supplier;

/**
 * Tests for normalization layers including RMSNorm and GroupNorm.
 */
public class NormTests extends TestSuiteBase implements LayerFeatures, GradientTestFeatures {
	/** Enable random input generation for tests. */
	public static boolean enableRandom = true;

	/** Threshold for numerical comparison tolerance. */
	public static double threshold = 0.005;

	/** Fixed values for deterministic testing when random is disabled. */
	protected static double[] values = {0.5, 1.5, 2.0};

	/** Position counter for deterministic value selection. */
	protected static int pos = 0;

	/**
	 * Returns a random value or a fixed value based on enableRandom flag.
	 *
	 * @return Random or fixed double value
	 */
	private static double random() {
		if (enableRandom) {
			return Math.random();
		}

		return values[pos++ % values.length];
	}

	/**
	 * Creates a random input supplier for tests.
	 */
	protected Supplier<PackedCollection> randomInput(int size) {
		return () -> rand(shape(size)).divide(10.0).evaluate();
	}

	/**
	 * Creates a random gradient supplier for tests.
	 */
	protected Supplier<PackedCollection> randomGradient(int size) {
		return () -> rand(shape(size)).multiply(4.0).add(1.0).evaluate();
	}

	/**
	 * Validates normalization computation against expected values.
	 */
	protected void validate(int groups, int groupSize, int v,
							PackedCollection in, PackedCollection out,
							PackedCollection weights, PackedCollection biases) {
		int tot = groupSize * v;

		in = in.reshape(groups, groupSize, v);
		out = out.reshape(groups, groupSize, v);
		weights = weights == null ? null : weights.reshape(groups, groupSize, v);
		biases = biases == null ? null : biases.reshape(groups, groupSize, v);

		double eps = Hardware.getLocalHardware().epsilon();

		for (int i = 0; i < groups; i++) {
			double sum = 0;

			for (int j = 0; j < groupSize; j++) {
				for (int k = 0; k < v; k++) {
					sum += in.valueAt(i, j, k);
				}
			}

			double mean = sum / tot;

			double variance = 0;
			for (int j = 0; j < groupSize; j++) {
				for (int k = 0; k < v; k++) {
					double d = in.valueAt(i, j, k) - mean;
					variance += d * d;
				}
			}

			variance /= tot;

			for (int j = 0; j < groupSize; j++) {
				for (int k = 0; k < v; k++) {
					double d = in.valueAt(i, j, k) - mean;
					double o = d / Math.sqrt(variance + eps);
					if (weights != null) o = o * weights.valueAt(i, j, k);
					if (biases != null) o = o + biases.valueAt(i, j, k);

					assertEquals(o, out.valueAt(i, j, k));
				}
			}
		}
	}

	/**
	 * Tests normalization computation without weights or biases.
	 */
	@Test(timeout = 60000)
	public void normComputationNoWeights() {
		normComputation(12, 10, 4, null, null);
	}

	/**
	 * Tests normalization computation with weights and biases.
	 */
	@Test(timeout = 60000)
	@TestDepth(1)
	public void normComputationMedium() {
		int c = 28;
		int v = 28 * 28;

		PackedCollection weights = new PackedCollection(c * v).randnFill();
		PackedCollection biases = new PackedCollection(c * v).randnFill();
		normComputation(c, v, 4, weights, biases);
	}

	/**
	 * Helper method to test normalization computation with given parameters.
	 */
	public void normComputation(int c, int v, int groups, PackedCollection weights, PackedCollection biases) {
		double eps = Hardware.getLocalHardware().epsilon();

		TraversalPolicy shape = shape(c, v);

		PackedCollection o = new PackedCollection(shape.getTotalSize());
		o.randFill();

		kernelTest(() -> {
					CollectionProducer input = cp(o).reshape(-1, groups, shape.getTotalSize() / groups);
					CollectionProducer out = input
							.subtractMean(2)
							.divide(input.variance(2).add(c(eps)).sqrt())
							.reshape(-1, shape.getTotalSize());
					if (weights != null) out = out.multiply(cp(weights));
					if (biases != null) out = out.add(cp(biases));
					return out;
				},
				output -> {
					// TODO
				}, false, false, true);
	}

	/**
	 * Tests normalization delta computation with weights.
	 */
	@Test(timeout = 60000)
	public void normComputationDeltaMedium() {

		int c = 28;
		int v = 28 * 28;

		PackedCollection weights = new PackedCollection(c * v).randnFill();
		normComputationDelta(c, v, 4, weights, null);
	}

	/**
	 * Tests the normalization delta as a reverse-mode vector-Jacobian product.
	 *
	 * <p>The full Jacobian of the group-normalised output with respect to the input has
	 * {@code totalSize * totalSize} entries; at the medium size that is 482 million values,
	 * whose materialisation exceeds the maximum single allocation. The reverse-mode
	 * reduction ({@link ReduceAxis#OUT}) with an upstream gradient contracts it to one
	 * value per input element, and the expected result is derived from the analytic
	 * group-norm Jacobian in {@link #validateDelta}.</p>
	 */
	public void normComputationDelta(int c, int v, int groups, PackedCollection weights, PackedCollection biases) {
		double eps = Hardware.getLocalHardware().epsilon();

		TraversalPolicy shape = shape(c, v);
		int total = shape.getTotalSize();

		PackedCollection o = new PackedCollection(total);
		o.randFill();

		PackedCollection grad = new PackedCollection(total);
		grad.randFill();

		kernelTest(() -> {
					CollectionProducer input = cp(o).reshape(-1, groups, total / groups);
					CollectionProducer out = input
							.subtractMean(2)
							.divide(input.variance(2).add(c(eps)).sqrt())
							.reshape(total);
					if (weights != null) out = out.multiply(cp(weights));
					if (biases != null) out = out.add(cp(biases));
					return out.delta(cp(o), ReduceAxis.OUT, cp(grad));
				},
				output -> {
					validateDelta(groups, total / groups, o, grad, weights, output, eps);
				}, false, false, true);
	}

	/**
	 * Tests the reverse-mode delta of {@link org.almostrealism.collect.AggregationFeatures#standardize
	 * standardization}, which is taken by its closed form, against the analytic group-norm
	 * Jacobian at the medium size, where the full Jacobian could not be materialized.
	 */
	@Test(timeout = 60000)
	public void standardizeDeltaMedium() {
		int total = 28 * 28 * 28;
		int groups = 4;
		double eps = Hardware.getLocalHardware().epsilon();

		PackedCollection weights = new PackedCollection(total).randnFill();
		PackedCollection o = new PackedCollection(total).randFill();
		PackedCollection grad = new PackedCollection(total).randFill();

		PackedCollection result = cp(o).reshape(-1, groups, total / groups)
				.standardize(2, eps).reshape(total).multiply(cp(weights))
				.delta(cp(o), ReduceAxis.OUT, cp(grad)).evaluate();
		Assert.assertEquals(total, result.getMemLength());
		validateDelta(groups, total / groups, o, grad, weights, result, eps);
	}

	/**
	 * Validates a reverse-mode normalization delta against the analytic group-norm Jacobian.
	 *
	 * <p>For a group of {@code N} elements with mean {@code mu}, standard deviation
	 * {@code sigma} and normalised value {@code xHat_m = (o_m - mu) / sigma}, the output is
	 * {@code y_m = weight_m * xHat_m}. The vector-Jacobian product with upstream gradient
	 * {@code g} is {@code vjp_j = (g_j w_j - A / N - xHat_j * B / N) / sigma}, where
	 * {@code A = sum_m g_m w_m} and {@code B = sum_m g_m w_m xHat_m} are summed over the
	 * group containing {@code j}. A {@code null} weight is treated as one.</p>
	 */
	protected void validateDelta(int groups, int groupTotal,
								 PackedCollection in, PackedCollection grad,
								 PackedCollection weights, PackedCollection out,
								 double eps) {
		PackedCollection result = out.reshape(groups * groupTotal);

		for (int g = 0; g < groups; g++) {
			int start = g * groupTotal;

			double mean = 0;
			for (int i = 0; i < groupTotal; i++) mean += in.valueAt(start + i);
			mean /= groupTotal;

			double variance = 0;
			for (int i = 0; i < groupTotal; i++) {
				double d = in.valueAt(start + i) - mean;
				variance += d * d;
			}
			variance /= groupTotal;

			double sigma = Math.sqrt(variance + eps);

			double a = 0;
			double b = 0;
			for (int i = 0; i < groupTotal; i++) {
				int m = start + i;
				double gw = grad.valueAt(m) * (weights == null ? 1.0 : weights.valueAt(m));
				double xHat = (in.valueAt(m) - mean) / sigma;
				a += gw;
				b += gw * xHat;
			}

			for (int i = 0; i < groupTotal; i++) {
				int j = start + i;
				double wj = weights == null ? 1.0 : weights.valueAt(j);
				double xHatj = (in.valueAt(j) - mean) / sigma;
				double expected = (grad.valueAt(j) * wj - a / groupTotal - xHatj * b / groupTotal) / sigma;
				assertEquals(expected, result.valueAt(j));
			}
		}
	}

	/**
	 * Tests norm layer computation without trainable parameters.
	 */
	@Test(timeout = 60000)
	public void normLayer() {
		int c = 12;
		int v = 10;
		int groups = 4;

		PackedCollection in = new PackedCollection(shape(c, v)).randnFill();
		PackedCollection out = new PackedCollection(shape(c, v));

		CellularLayer layer = norm(shape(c, v), groups, false);
		layer.andThen(out);

		Process.optimized(layer.forward(cp(in))).get().run();
		out.traverse(1).print();

		int groupSize = c / groups;
		validate(groups, groupSize, v, in, out, null, null);
	}

	/**
	 * Tests norm layer with trainable weights and biases.
	 */
	@Test(timeout = 60000)
	public void normLayerTrainable() {
		int c = 12;
		int v = 10;
		int groups = 4;

		PackedCollection weights = new PackedCollection(c * v).randnFill();
		PackedCollection biases = new PackedCollection(c * v).randnFill();

		PackedCollection in = new PackedCollection(shape(c, v)).randnFill();
		PackedCollection out = new PackedCollection(shape(c, v));

		CellularLayer layer = norm(groups, weights, biases);
		layer.andThen(out);

		Process.optimized(layer.forward(cp(in))).get().run();
		out.traverse(1).print();

		int groupSize = c / groups;
		validate(groups, groupSize, v, in, out, weights, biases);
	}

	/**
	 * Helper for backwards testing with default input source.
	 */
	protected void normBackwards(int c, int groups) throws IOException {
		normBackwards(null, c, groups, randomInput(c));
	}

	/**
	 * Helper for backwards testing with named input source.
	 */
	protected void normBackwards(String name, int c, int groups,
								 Supplier<PackedCollection> inputSource) throws IOException {
		log("Total native programs = " + NativeCompiler.getTotalInstructionSets());

		PackedCollection lr = pack(0.01);
		PackedCollection input = inputSource.get();
		PackedCollection gradient = randomGradient(c).get();

		PackedCollection result = new PackedCollection(shape(c));

		CellularLayer layer = norm(shape(c), groups, false);
		((BackPropagationCell) layer.getBackward()).setParameterUpdate(ParameterUpdate.scaled(cp(lr)));
		((BackPropagationCell) layer.getBackward()).setForwardInput(input);
		layer.getBackward().setReceptor(into(result));

		// Process.optimized(layer.getBackward().push(p(gradient))).get().run();
		run(name, layer.getBackward(), gradient);

		log("Total native programs after run = " + NativeCompiler.getTotalInstructionSets());

		double eps = Hardware.getLocalHardware().epsilon();

		int groupSize = c / groups;

		for (int g = 0; g < groups; g++) {
			int start = g * groupSize;

			PackedCollection xGroup = input.range(shape(groupSize), start);
			PackedCollection dLdyGroup = gradient.range(shape(groupSize), start);

			double muG = xGroup.doubleStream().sum() / groupSize;
			double varG = variance(cp(xGroup)).evaluate().toDouble();
			double stdG = Math.sqrt(varG + eps);

			PackedCollection xHatGroup = cp(xGroup).subtract(c(muG)).divide(c(stdG)).evaluate();

			PackedCollection dLdHatXGroup = dLdyGroup;

			double dLdHatXGroupMean = dLdHatXGroup.doubleStream().sum() / groupSize;
			PackedCollection dLdHatXGroupXHatGroup = cp(dLdHatXGroup).multiply(cp(xHatGroup)).evaluate();

			double dLdHatXGroupXHatGroupMean = dLdHatXGroupXHatGroup.doubleStream().sum() / groupSize;

			PackedCollection dLdXGroup = dlDxGroup(
					dLdHatXGroup, dLdHatXGroupMean,
					xHatGroup, dLdHatXGroupXHatGroupMean);
			PackedCollection magnitudes = dlDxGroupMagnitude(
					dLdHatXGroup, dLdHatXGroupMean,
					xHatGroup, dLdHatXGroupXHatGroupMean).divide(c(stdG)).evaluate();
			for (int i = 0; i < groupSize; i++) {
				double expected = dLdXGroup.valueAt(i) / stdG;
				double actual = result.valueAt(start + i);
				assertSimilar(null, expected, actual, 0.001, magnitudes.valueAt(i));
			}
		}

		log("Total native programs after validate = " + NativeCompiler.getTotalInstructionSets());
	}

	/**
	 * Tests norm backwards pass with small input and low variance.
	 */
	@Test(timeout = 60000)
	public void backwardsSmallLowVariance() throws IOException {
		normBackwards("backwardsSmallLowVariance", 2, 1,
				() -> new PackedCollection(shape(2)).fill(1.0, 1.01));
	}

	/**
	 * Tests norm backwards pass with small input.
	 */
	@Test(timeout = 60000)
	public void backwardsSmall() throws IOException {
		normBackwards(2, 1);
	}

	/**
	 * Tests norm backwards pass with medium-sized input.
	 */
	@Test(timeout = 60000)
	public void backwardsMedium() throws IOException {
		normBackwards(120, 4);
	}

	/**
	 * Tests norm backwards pass with progressively smaller inputs.
	 */
	@Test(timeout = 60000)
	@TestDepth(3)
	public void backwardsProgressive() throws IOException {
		int c = 120;

		for (int i = 0; i < 3; i++) {
			normBackwards(c, 4);
			c = c - 20;
		}
	}

	/**
	 * Tests norm backwards pass with bias and small low variance input.
	 */
	@Test(timeout = 60000)
	public void backwardsBiasSmallLowVariance() throws IOException {
		normBackwardsBias("backwardsBiasSmallLowVariance", 2, 1, true, 1.0, 1.01);
	}

	/**
	 * Tests norm backwards pass with bias on small input set 1.
	 */
	@Test(timeout = 60000)
	public void backwardsBiasSmall1() throws IOException {
		normBackwardsBias("backwardsBiasSmall1", 2, 1);
	}

	/**
	 * Tests norm backwards pass with bias on small input set 2.
	 */
	@Test(timeout = 60000)
	public void backwardsBiasSmall2() throws IOException {
		normBackwardsBias("backwardsBiasSmall2", 4, 1);
	}

	/**
	 * Tests norm backwards pass with bias on medium input set 1.
	 */
	@Test(timeout = 60000)
	@TestDepth(2)
	public void backwardsBiasMedium1() throws IOException {
		normBackwardsBias("backwardsBiasMedium1", 8, 4);
	}

	/**
	 * Tests norm backwards pass with bias on medium input set 2.
	 */
	@Test(timeout = 60000)
	public void backwardsBiasMedium2() throws IOException {
		normBackwardsBias("backwardsBiasMedium2", 16, 4);
	}

	/**
	 * Tests norm backwards pass with bias on medium input set 3.
	 */
	@Test(timeout = 60000)
	@TestDepth(1)
	public void backwardsBiasMedium3() throws IOException {
		normBackwardsBias("backwardsBiasMedium3", 64, 1);
	}

	/**
	 * Tests norm backwards pass with bias and progressive input sizes set 1.
	 */
	@Test(timeout = 60000)
	@TestDepth(2)
	public void backwardsBiasProgressive1() throws IOException {
		backwardsBiasProgressive(2, 1, 5);
	}

	/**
	 * Tests norm backwards pass with bias and progressive input sizes set 2.
	 */
	@Test(timeout = 60000)
	@TestDepth(1)
	public void backwardsBiasProgressive2() throws IOException {
		backwardsBiasProgressive(32, 4, 3);
	}

	/**
	 * Helper for testing backwards bias with progressive input sizes.
	 */
	public void backwardsBiasProgressive(int c, int groups, int n) throws IOException {
		for (int i = 0; i < n; i++) {
			log("Iteration " + i + " c = " + c);
			normBackwardsBias(null, c, groups);
			c = c * 2;
		}
	}

	/**
	 * Helper for backwards bias testing with default fail-fast behavior.
	 */
	public void normBackwardsBias(String name, int c, int groups) throws IOException {
		normBackwardsBias(name, c, groups, true);
	}

	/**
	 * Helper for backwards bias testing with configurable fail-fast behavior.
	 */
	public void normBackwardsBias(String name, int c, int groups, boolean failFast) throws IOException {
		normBackwardsBias(name, c, groups, failFast, randomInput(c));
	}

	/**
	 * Helper for backwards bias testing with fixed input values.
	 */
	public void normBackwardsBias(String name, int c, int groups, boolean failFast, double x, double y) throws IOException {
		normBackwardsBias(name, c, groups, failFast, () -> new PackedCollection(shape(c)).fill(x, y));
	}

	/**
	 * Helper for backwards bias testing with custom input supplier.
	 */
	public void normBackwardsBias(String name, int c, int groups, boolean failFast, Supplier<PackedCollection> inputSource) throws IOException {
		PackedCollection lr = pack(0.01);
		PackedCollection input = inputSource.get();
		PackedCollection gradient = randomGradient(c).get();
		PackedCollection biases = new PackedCollection(shape(c));
		PackedCollection origBiases = new PackedCollection(biases);

		PackedCollection result = new PackedCollection(shape(c));

		CellularLayer layer = norm(groups, null, biases);
		((BackPropagationCell) layer.getBackward()).setParameterUpdate(ParameterUpdate.scaled(cp(lr)));
		((BackPropagationCell) layer.getBackward()).setForwardInput(input);
		layer.getBackward().setReceptor(into(result));
		run(name, layer.getBackward(), gradient);

		double loss = 0.0;

		int groupSize = c / groups;

		for (int g = 0; g < groups; g++) {
			int start = g * groupSize;

			PackedCollection dLdBeta = gradient.range(shape(groupSize), start);
			PackedCollection magnitudes = new PackedCollection(shape(groupSize));
			PackedCollection expectedGrad = normBackwards(
					input.range(shape(groupSize), start),
					gradient.range(shape(groupSize), start),
					null,
					origBiases.range(shape(groupSize), start),
					magnitudes);

			for (int i = 0; i < groupSize; i++) {
				double expected = expectedGrad.valueAt(i);
				double actual = result.valueAt(start + i);
				double diff = Math.abs(expected - actual);
				loss += diff;
				assertSimilar(null, expected, actual, threshold, magnitudes.valueAt(i));

				expected = lr.toDouble() * dLdBeta.valueAt(i);
				actual = origBiases.valueAt(start + i) - biases.valueAt(start + i);
				diff = Math.abs(expected - actual);
				loss += diff;
				assertSimilar(expected, actual);
			}
		}

		double threshold = 2 * c * 1e-5;
		if (!failFast && loss > threshold) {
			Assert.fail(loss + " > " + threshold);
		}
	}

	/**
	 * Tests trainable norm backwards pass with small low variance input.
	 */
	@Test(timeout = 60000)
	public void backwardsTrainableSmallLowVariance() throws IOException {
		normBackwardsTrainable("backwardsTrainableSmallLowVariance",
				2, 1, true, true,
				() -> new PackedCollection(shape(2)).fill(1.0, 1.01));
	}

	/**
	 * Tests trainable norm backwards pass with small input set 1.
	 */
	@Test(timeout = 60000)
	public void backwardsTrainableSmall1() throws IOException {
		normBackwardsTrainable("backwardsTrainableSmall1", 2, 1);
	}

	/**
	 * Tests trainable norm backwards pass with small input set 2.
	 */
	@Test(timeout = 60000)
	@TestDepth(1)
	public void backwardsTrainableSmall2() throws IOException {
		ParallelProcess.explicitIsolationTargets.add(t -> {
			return t instanceof PackedCollectionEnumerate;
		});

		try {
			normBackwardsTrainable("backwardsTrainableSmall2", 3, 1);
		} finally {
			ParallelProcess.explicitIsolationTargets.clear();
		}
	}

	/**
	 * Tests trainable norm backwards pass with medium input set 1.
	 */
	@Test(timeout = 60000)
	public void backwardsTrainableMedium1() throws IOException {
		normBackwardsTrainable("backwardsTrainableMedium1", 8, 4);
	}

	/**
	 * Tests trainable norm backwards pass with medium input set 2.
	 */
	@Test(timeout = 60000)
	@TestDepth(1)
	public void backwardsTrainableMedium2() throws IOException {
		normBackwardsTrainable("backwardsTrainableMedium2", 16, 4);
	}

	/**
	 * Tests trainable norm backwards pass with large input set 1.
	 */
	@Test(timeout = 60000)
	@TestDepth(2)
	public void backwardsTrainableLarge1() throws IOException {
		int c = 120;
		int groups = 4;
		normBackwardsTrainable("backwardsTrainableLarge1", c, groups);
	}

	/**
	 * Tests trainable norm backwards pass with large input set 2.
	 */
	@Test(timeout = 60000)
	@TestDepth(1)
	public void backwardsTrainableLarge2() throws IOException {
		int c = 96;
		int groups = 6;
		normBackwardsTrainable("backwardsTrainableLarge2", c, groups);
	}

	/**
	 * Tests trainable norm backwards pass with progressive input sizes.
	 */
	@Test(timeout = 60000)
	@TestDepth(3)
	@TestProperties(knownIssue = true)
	public void backwardsTrainableProgressive() throws IOException {

		int c = 200;
		int groups = 4;

		while (c < 1400) {
			log("c = " + c);
			normBackwardsTrainable("backwardsTrainable" + c, c, groups);
			c = c + 200;
		}
	}

	/**
	 * Tests trainable norm backwards pass with very large input set 1.
	 */
	@Test(timeout = 120 * 60000)
	@TestDepth(2)
	@TestProperties(knownIssue = true)
	public void backwardsTrainableVeryLarge1() throws IOException {
		int c = 1400;
		int groups = 4;
		normBackwardsTrainable("backwardsTrainableVeryLarge1", c, groups);
	}

	/**
	 * Tests trainable norm backwards pass with very large input set 2.
	 */
	@Test(timeout = 10 * 60000)
	@TestDepth(3)
	@TestProperties(knownIssue = true)
	public void backwardsTrainableVeryLarge2() throws IOException {

		int c = 3456;
		int groups = 4;
		normBackwardsTrainable("backwardsTrainableVeryLarge2", c, groups);
	}

	/**
	 * Tests trainable norm backwards pass with very large input set 3.
	 */
	@Test(timeout = 60000)
	@TestDepth(3)
	@TestProperties(knownIssue = true, longRunning = true)
	public void backwardsTrainableVeryLarge3() throws IOException {

		int c = 21952;
		int groups = 4;
		normBackwardsTrainable("backwardsTrainableVeryLarge3", c, groups, false);
	}

	/**
	 * Helper for trainable backwards testing with default validation.
	 */
	protected void normBackwardsTrainable(String name, int c, int groups) throws IOException {
		normBackwardsTrainable(name, c, groups, true);
	}

	/**
	 * Helper for trainable backwards testing with configurable validation.
	 */
	protected void normBackwardsTrainable(String name, int c, int groups, boolean validate) throws IOException {
		normBackwardsTrainable(name, c, groups, validate, true);
	}

	/**
	 * Helper for trainable backwards testing with configurable validation and fail-fast.
	 */
	protected void normBackwardsTrainable(String name, int c, int groups, boolean validate, boolean failFast) throws IOException {
		normBackwardsTrainable(name, c, groups, validate, failFast, randomInput(c));
	}

	/**
	 * Helper for trainable backwards testing with custom input supplier.
	 *
	 * @param name Test name for profiling
	 * @param c Channel size
	 * @param groups Number of groups
	 * @param validate Whether to validate results
	 * @param failFast Whether to fail immediately on validation error
	 * @param inputSource Supplier for input collections
	 * @throws IOException If profiling fails
	 */
	protected void normBackwardsTrainable(String name, int c, int groups,
										  boolean validate, boolean failFast,
										  Supplier<PackedCollection> inputSource) throws IOException {
		double w = 1.0; // 0.5;
		double b = 0.0; // 0.5;

		PackedCollection lr = pack(0.01);
		PackedCollection input = inputSource.get();
		PackedCollection gradient = randomGradient(c).get();

		PackedCollection weights = new PackedCollection(shape(c)).fill(w);
		PackedCollection biases = new PackedCollection(shape(c)).fill(b);
		PackedCollection origWeights = new PackedCollection(weights);
		PackedCollection origBiases = new PackedCollection(biases);

		PackedCollection result = new PackedCollection(shape(c));

		CellularLayer layer = norm(groups, weights, biases);
		((BackPropagationCell) layer.getBackward()).setParameterUpdate(ParameterUpdate.scaled(cp(lr)));
		((BackPropagationCell) layer.getBackward()).setForwardInput(input);
		layer.getBackward().setReceptor(into(result));
		run(name, layer.getBackward(), gradient);

		if (!validate) return;

		double eps = Hardware.getLocalHardware().epsilon();

		double loss = 0.0;

		int groupSize = c / groups;

		Evaluable<PackedCollection> xHatGroupEval =
				cv(shape(groupSize), 0)
					.subtract(cv(shape(1), 1))
						.divide(cv(shape(1), 2)).get();
		Evaluable<PackedCollection> dLdGammaEval =
				cv(shape(groupSize), 0)
					.multiply(cv(shape(groupSize), 1)).get();

		// Be more lenient for very large groups
		double t = groupSize >= 400 ? 1.5 : 1.0;

		for (int g = 0; g < groups; g++) {
			int start = g * groupSize;

			PackedCollection xGroup = input.range(shape(groupSize), start);
			PackedCollection dLdyGroup = gradient.range(shape(groupSize), start);

			double muG = xGroup.doubleStream().sum() / groupSize;
			double varG = Process.optimized(variance(cp(xGroup))).get().evaluate().toDouble();
			double stdG = Math.sqrt(varG + eps);

			PackedCollection xHatGroup = xHatGroupEval.evaluate(xGroup, pack(muG), pack(stdG));

			PackedCollection dLdBeta = dLdyGroup;
			PackedCollection dLdGamma = dLdGammaEval.evaluate(dLdyGroup, xHatGroup);

			PackedCollection magnitudes = new PackedCollection(shape(groupSize));
			PackedCollection expectedGrad = normBackwards(
					input.range(shape(groupSize), start),
					gradient.range(shape(groupSize), start),
					origWeights.range(shape(groupSize), start),
					origBiases.range(shape(groupSize), start),
					magnitudes);

			for (int i = 0; i < groupSize; i++) {
				double expected = expectedGrad.valueAt(i);
				double actual = result.valueAt(start + i);
				double diff = Math.abs(expected - actual);
				loss += diff;
				assertSimilar(null, expected, actual, t * threshold, magnitudes.valueAt(i));

				expected = lr.toDouble() * dLdGamma.valueAt(i);
				actual = origWeights.valueAt(start + i) - weights.valueAt(start + i);
				diff = Math.abs(expected - actual);
				loss += diff;
				assertSimilar(expected, actual, t * threshold);

				expected = lr.toDouble() * dLdBeta.valueAt(i);
				actual = origBiases.valueAt(start + i) - biases.valueAt(start + i);
				diff = Math.abs(expected - actual);
				loss += diff;
				assertSimilar(expected, actual, t * threshold);
			}
		}

		log("Loss = " + loss);

		double threshold = 3 * c * 1e-5;
		if (!failFast && loss > threshold) {
			Assert.fail(loss + " > " + threshold);
		}
	}

	/**
	 * Helper to run a cell operation with optional profiling.
	 */
	protected void run(String name, Cell<PackedCollection> cell, PackedCollection input) throws IOException {
		Supplier<Runnable> op = Process.optimized(cell.push(p(input)));

		if (name == null) {
			op.get().run();
		} else {
			profile(name, op).save("results/" + name + ".xml");
		}
	}

	/**
	 * Tests norm layer as part of a model.
	 */
	@Test(timeout = 60000)
	public void normModel() throws IOException {
		int c = 12;
		int v = 10;
		int groups = 4;

		PackedCollection weights = new PackedCollection(c * v).randnFill();
		PackedCollection biases = new PackedCollection(c * v).randnFill();

		PackedCollection in = new PackedCollection(shape(c, v)).randnFill();

		Model model = new Model(shape(c, v));
		model.add(norm(groups, weights, biases));

		OperationProfileNode profile = initKernelMetrics(new OperationProfileNode());

		try {
			CompiledModel compiled = model.compile(profile);
			// Supply the input in the model's declared (flattened) input shape.
			PackedCollection out = compiled.forward(in.reshape(compiled.getInputShape()));
			validate(groups, c / groups, v, in, out, weights, biases);
		} finally {
			profile.save("results/normModel.xml");
		}
	}
}
