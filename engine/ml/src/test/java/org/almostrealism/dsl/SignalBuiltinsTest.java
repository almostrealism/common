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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * The PDSL built-ins of convolutional signal networks — the dilated and grouped forms of
 * {@code conv1d}, {@code leaky_relu}, {@code exp_sigmoid}, {@code batch_norm},
 * {@code multiband_analysis}, {@code multiband_synthesis} and {@code frame_convolve} — each built
 * from a one-line program and compared with the framework method it lowers to.
 */
public class SignalBuiltinsTest extends TestSuiteBase implements LayerFeatures, ModelTestFeatures {

	/** The dilated, grouped form of {@code conv1d} matches {@code convolution1d} with the same settings. */
	@Test(timeout = 300000)
	public void dilatedGroupedConv1dMatchesTheFrameworkLayer() {
		PackedCollection weight = values(new Random(1), 6, 2, 3);
		PackedCollection bias = values(new Random(2), 6);
		PackedCollection input = values(new Random(3), 1, 4, 16);

		Map<String, Object> args = new HashMap<>();
		args.put("w", weight);
		args.put("b", bias);
		PackedCollection actual = forward(build("layer f(w: weight, b: weight) { conv1d(w, b, 1, 2, 2, 2) }",
				shape(1, 4, 16), args), input);
		PackedCollection expected = forward(convolution1d(1, 4, 6, 16, 3, 1, 2, 2, 2, weight, bias), input);
		assertEquals(0.0, largestDeviation(expected, actual), 1e-6);

		PackedCollection unbiased = forward(build("layer f(w: weight) { conv1d(w, 1, 2, 2, 2) }",
				shape(1, 4, 16), Map.of("w", weight)), input);
		PackedCollection plain = forward(convolution1d(1, 4, 6, 16, 3, 1, 2, 2, 2, weight, null), input);
		assertEquals(0.0, largestDeviation(plain, unbiased), 1e-6);
	}

	/** {@code leaky_relu}, {@code exp_sigmoid} and {@code batch_norm} match their framework layers. */
	@Test(timeout = 300000)
	public void activationsAndBatchNormMatchTheFrameworkLayers() {
		TraversalPolicy shape = shape(1, 3, 8);
		PackedCollection input = values(new Random(4), 1, 3, 8);

		assertEquals(0.0, largestDeviation(forward(leakyRelu(0.2).apply(shape), input),
				forward(build("layer f() { leaky_relu(0.2) }", shape, Map.of()), input)), 1e-6);
		assertEquals(0.0, largestDeviation(forward(expSigmoid(2.3, 2.0, 1e-7).apply(shape), input),
				forward(build("layer f() { exp_sigmoid(2.3, 2.0, 1e-7) }", shape, Map.of()), input)), 1e-6);

		PackedCollection w = PackedCollection.of(1.0, 2.0, 0.5);
		PackedCollection b = PackedCollection.of(0.0, 0.1, -0.1);
		PackedCollection mean = PackedCollection.of(0.2, -0.2, 0.0);
		PackedCollection var = PackedCollection.of(1.0, 0.5, 2.0);
		Map<String, Object> args = new HashMap<>();
		args.put("w", w);
		args.put("b", b);
		args.put("m", mean);
		args.put("v", var);
		PackedCollection actual = forward(build("layer f(w: weight, b: weight, m: weight, v: weight) "
				+ "{ batch_norm(w, b, m, v, 1e-5) }", shape, args), input);
		PackedCollection expected = forward(batchNorm(w, b, mean, var, 1e-5).apply(shape), input);
		assertEquals(0.0, largestDeviation(expected, actual), 1e-6);
	}

	/**
	 * {@code multiband_analysis} and {@code multiband_synthesis} build the framework's filter bank
	 * halves, and {@code frame_convolve} the frame-wise convolution, with the documented shapes.
	 */
	@Test(timeout = 300000)
	public void multibandAndFrameConvolveBuildTheFrameworkLayers() {
		PackedCollection bank = pseudoQmfBank(4, 31, 60);
		PackedCollection audio = values(new Random(5), 1, 1, 64);
		Block analysis = build("layer f(bank: weight) { multiband_analysis(bank) }", shape(1, 1, 64), Map.of("bank", bank));
		assertEquals("[1, 4, 16]", Arrays.toString(analysis.getOutputShape().extent()));
		assertEquals(0.0, largestDeviation(forward(multibandAnalysis(shape(1, 1, 64), bank), audio),
				forward(analysis, audio)), 1e-6);

		PackedCollection bands = values(new Random(6), 1, 4, 16);
		Block synthesis = build("layer f(bank: weight) { multiband_synthesis(bank) }", shape(1, 4, 16), Map.of("bank", bank));
		assertEquals(0.0, largestDeviation(forward(multibandSynthesis(shape(1, 4, 16), bank), bands),
				forward(synthesis, bands)), 1e-6);

		PackedCollection other = values(new Random(7), 2, 8);
		PackedCollection frames = values(new Random(8), 2, 8);
		Block convolve = build("layer f(o: weight) { frame_convolve(o) }", shape(2, 8), Map.of("o", other));
		assertEquals(0.0, largestDeviation(forward(frameConvolution(cp(other)).apply(shape(2, 8)), frames),
				forward(convolve, frames)), 1e-6);
	}

	/** A built-in given the wrong number of arguments reports its expected arguments. */
	@Test(timeout = 60000)
	public void wrongArgumentCountsAreReported() {
		try {
			build("layer f() { leaky_relu() }", shape(1, 4), Map.of());
		} catch (PdslParseException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("leaky_relu() expects (slope)"));
			return;
		}
		throw new AssertionError("leaky_relu() without a slope was accepted");
	}

	/**
	 * Builds the layer {@code f} of a one-layer program.
	 *
	 * @param source     the program
	 * @param inputShape the input shape
	 * @param args       the arguments
	 * @return the layer
	 */
	private Block build(String source, TraversalPolicy inputShape, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parse(source), "f", inputShape, args);
	}

	/**
	 * Returns values uniform in {@code [-1, 1)}.
	 *
	 * @param random the source
	 * @param dims   the shape
	 * @return the values
	 */
	private PackedCollection values(Random random, int... dims) {
		PackedCollection unit = new PackedCollection(shape(dims)).randFill(random);
		return cp(unit).multiply(c(2.0)).add(c(-1.0)).reshape(shape(dims)).evaluate();
	}
}
