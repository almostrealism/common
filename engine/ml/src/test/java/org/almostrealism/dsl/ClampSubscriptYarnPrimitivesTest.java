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
import org.almostrealism.ml.RotationFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Tests of general primitives first needed by the gpt-oss decoder: {@code clamp}, subscripting a
 * weight group by member index, and YaRN's rotary frequencies (the YaRN form of {@code rope_freqs} and
 * {@link RotationFeatures#computeYarnInvFreq}).
 */
public class ClampSubscriptYarnPrimitivesTest extends TestSuiteBase implements RotationFeatures {
	/** Fixture whose layers each run over one input row. */
	private static final String FIXTURE = "/pdsl/test_clamp_subscript_yarn_primitives.pdsl";

	/** clamp bounds every value on both sides, or one side when the other bound is null. */
	@Test(timeout = 120000)
	public void clampBoundsValues() {
		PackedCollection input = pack(-3.0, 0.75, 1.5, 5.0);
		assertLayer("both", new HashMap<>(), input, new double[] {-1.0, 0.75, 1.5, 2.0});
		assertLayer("above", new HashMap<>(), input, new double[] {-3.0, 0.75, 1.0, 1.0});
		assertLayer("below", new HashMap<>(), input, new double[] {0.5, 0.75, 1.5, 5.0});
	}

	/**
	 * clamp is rejected when the layer is built if it has neither bound, a minimum above its
	 * maximum, or other than two arguments.
	 */
	@Test(timeout = 120000)
	public void clampRejectsInvalidBounds() {
		assertLayerRejected("unbounded", new HashMap<>(), "at least one bound");
		assertLayerRejected("inverted", new HashMap<>(), "exceeds its maximum");
		assertLayerRejected("single", new HashMap<>(), "clamp() expects");
	}

	/**
	 * A weight group subscripted by an index, or by an expression, is that member: each layer of a
	 * three-member group is an identity scaled by its index plus one, so the output names the
	 * member that was read.
	 */
	@Test(timeout = 120000)
	public void weightGroupSubscriptSelectsMember() {
		Map<String, PackedCollection> weights = new HashMap<>();
		for (int m = 0; m < 3; m++) {
			weights.put("layers." + m + ".w", identity(4).multiply(m + 1).evaluate());
		}

		PackedCollection input = pack(1.0, -2.0, 0.5, 3.0);
		double[] values = input.toArray();
		try (StateDictionary group = new StateDictionary(weights)) {
			for (int m = 0; m < 3; m++) {
				Map<String, Object> args = new HashMap<>();
				args.put("weights", group);
				args.put("i", m);
				double[] expected = new double[4];
				for (int i = 0; i < 4; i++) expected[i] = (m + 1) * values[i];
				assertLayer("pick", args, input, expected);
			}

			Map<String, Object> args = new HashMap<>();
			args.put("weights", group);
			assertLayer("last", args, input, new double[] {3.0, -6.0, 1.5, 9.0});

			args.put("i", 3);
			assertLayerRejected("pick", args, "No member 3");
			args.put("i", -1);
			assertLayerRejected("pick", args, "No member -1");
		}
	}

	/**
	 * YaRN keeps the frequencies of pairs that turn more than {@code betaFast} times over the
	 * original context, divides by the factor those that turn fewer than {@code betaSlow} times, and
	 * moves linearly between the two; with a factor of one it is the ordinary rotary embedding.
	 */
	@Test(timeout = 120000)
	public void yarnFrequenciesFollowTheirDefinition() {
		int dim = 64;
		double theta = 150000;
		double factor = 32.0;
		double[] base = computeInvFreq(dim, theta).evaluate().toArray();
		double[] yarn = computeYarnInvFreq(dim, theta, factor, 4096, 32.0, 1.0).evaluate().toArray();
		double[] identity = computeYarnInvFreq(dim, theta, 1.0, 4096, 32.0, 1.0).evaluate().toArray();

		double low = dim / 2.0 * Math.log(4096 / (2 * Math.PI * 32.0)) / Math.log(theta);
		double high = dim / 2.0 * Math.log(4096 / (2 * Math.PI * 1.0)) / Math.log(theta);
		boolean kept = false;
		boolean divided = false;
		boolean between = false;
		for (int i = 0; i < dim / 2; i++) {
			double expectedBase = 1.0 / Math.pow(theta, 2.0 * i / dim);
			Assert.assertEquals(expectedBase, base[i], 1e-6 * expectedBase);
			double ramp = Math.max(0.0, Math.min(1.0, (i - low) / (high - low)));
			double expected = expectedBase * (1 - ramp) + expectedBase / factor * ramp;
			Assert.assertEquals("pair " + i, expected, yarn[i], 1e-6 * expectedBase);
			Assert.assertEquals("pair " + i, base[i], identity[i], 1e-6 * expectedBase);
			kept |= ramp == 0.0;
			divided |= ramp == 1.0;
			between |= ramp > 0.0 && ramp < 1.0;
		}

		Assert.assertTrue("the test covers kept, divided and interpolated pairs", kept && divided && between);
		Assert.assertEquals(0.1 * Math.log(factor) + 1.0, yarnConcentration(factor), 1e-12);
		Assert.assertEquals(1.0, yarnConcentration(1.0), 0.0);
	}

	/**
	 * YaRN raises the lower ramp bound to zero when the original context is so short that even
	 * the first pair turns fewer than {@code betaFast} times: with the gpt-oss head and base, an
	 * original context of 64 puts the unclamped bound near -3, so pairs 1 and 2 would be partly
	 * interpolated without the clamp, and are interpolated by {@code i / high} with it.
	 */
	@Test(timeout = 120000)
	public void yarnRaisesNegativeLowBoundToZero() {
		double rawLow = yarnBound(64, 150000, 64, 32.0);
		Assert.assertTrue("the case needs a negative lower bound, not " + rawLow, rawLow < -1.0);
		assertYarnFrequencies(64, 150000, 32.0, 64, 32.0, 1.0);
	}

	/**
	 * YaRN lowers the upper ramp bound to {@code dimHead - 1}: a small base and wide turn
	 * thresholds put the unclamped bounds at about -4.4 and 7.6 for a head of 8, and the clamped
	 * ramp over pairs 0 to 3 is {@code i / 7} rather than {@code (i + 4.4) / 12}.
	 */
	@Test(timeout = 120000)
	public void yarnLowersHighBoundToLastDimension() {
		double rawHigh = yarnBound(8, 100, 40000, 1.0);
		Assert.assertTrue("the case needs an upper bound past 7, not " + rawHigh, rawHigh > 7.0);
		Assert.assertTrue(yarnBound(8, 100, 40000, 1e6) < 0.0);
		assertYarnFrequencies(8, 100, 4.0, 40000, 1e6, 1.0);
	}

	/**
	 * When the clamped bounds coincide, here both at zero because the original context is exactly
	 * {@code 2 pi betaSlow}, the ramp is a step at the first pair rather than a division by zero:
	 * pair zero keeps its frequency and every later pair is divided by the factor.
	 */
	@Test(timeout = 120000)
	public void yarnCoincidentBoundsGiveAStep() {
		double betaSlow = 1.0 / (2 * Math.PI);
		Assert.assertEquals("the case needs an upper bound of zero", 0.0, yarnBound(8, 10000, 1, betaSlow), 0.0);
		double[] base = computeInvFreq(8, 10000).evaluate().toArray();
		double[] yarn = computeYarnInvFreq(8, 10000, 4.0, 1, 1.0, betaSlow).evaluate().toArray();
		Assert.assertEquals(base[0], yarn[0], 1e-6 * base[0]);
		for (int i = 1; i < 4; i++) {
			Assert.assertEquals("pair " + i, base[i] / 4.0, yarn[i], 1e-6 * base[i]);
		}
	}

	/**
	 * A RoPE base of one or below is rejected: the ramp bounds divide by its logarithm, which is
	 * zero at one (so the bounds are infinite and the ramp {@code NaN}) and negative below it.
	 */
	@Test(timeout = 60000)
	public void yarnRejectsBaseNotAboveOne() {
		for (double theta : new double[] { 1.0, 0.5 }) {
			try {
				computeYarnInvFreq(64, theta, 32.0, 4096, 32.0, 1.0);
				Assert.fail("accepted base " + theta);
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("RoPE base above one"));
			}
		}
	}

	/**
	 * Returns the unclamped YaRN ramp bound for a turn threshold,
	 * {@code (d / 2) ln(originalContext / (2 pi beta)) / ln(theta)}.
	 *
	 * @param dim             the head dimension
	 * @param theta           the RoPE base
	 * @param originalContext the original context length
	 * @param beta            the turn threshold
	 * @return the bound, before it is limited to {@code [0, dim - 1]}
	 */
	private static double yarnBound(int dim, double theta, int originalContext, double beta) {
		return dim / 2.0 * Math.log(originalContext / (2 * Math.PI * beta)) / Math.log(theta);
	}

	/**
	 * Requires {@link #computeYarnInvFreq} to match the reference YaRN definition, with the lower
	 * bound raised to zero and the upper bound lowered to {@code dim - 1}, and to differ from the
	 * ramp the unclamped bounds would give, so that the clamps are what the case exercises.
	 *
	 * @param dim             the head dimension
	 * @param theta           the RoPE base
	 * @param factor          the context extension factor
	 * @param originalContext the original context length
	 * @param betaFast        the fast turn threshold
	 * @param betaSlow        the slow turn threshold
	 */
	private void assertYarnFrequencies(int dim, double theta, double factor, int originalContext,
									   double betaFast, double betaSlow) {
		double rawLow = yarnBound(dim, theta, originalContext, betaFast);
		double rawHigh = yarnBound(dim, theta, originalContext, betaSlow);
		double low = Math.max(0.0, rawLow);
		double high = Math.min(dim - 1.0, rawHigh);
		double[] yarn = computeYarnInvFreq(dim, theta, factor, originalContext, betaFast, betaSlow)
				.evaluate().toArray();

		boolean clampMatters = false;
		for (int i = 0; i < dim / 2; i++) {
			double base = 1.0 / Math.pow(theta, 2.0 * i / dim);
			double ramp = Math.max(0.0, Math.min(1.0, (i - low) / (high - low)));
			double unclamped = Math.max(0.0, Math.min(1.0, (i - rawLow) / (rawHigh - rawLow)));
			Assert.assertEquals("pair " + i, base * (1 - ramp) + base / factor * ramp, yarn[i], 1e-6 * base);
			clampMatters |= Math.abs(ramp - unclamped) > 0.05;
		}

		Assert.assertTrue("the clamped bounds change the ramp of some pair", clampMatters);
	}

	/**
	 * YaRN frequencies are undefined for a factor below one (or not a number), an original context
	 * that is not positive, and turn thresholds that are not {@code betaFast > betaSlow > 0}; each
	 * is rejected rather than computed as a meaningless ramp.
	 */
	@Test(timeout = 60000)
	public void yarnRejectsUndefinedParameters() {
		assertYarnRejected(0.5, 4096, 32.0, 1.0);
		assertYarnRejected(Double.NaN, 4096, 32.0, 1.0);
		assertYarnRejected(32.0, 0, 32.0, 1.0);
		assertYarnRejected(32.0, 4096, 1.0, 1.0);
		assertYarnRejected(32.0, 4096, 1.0, 32.0);
		assertYarnRejected(32.0, 4096, 32.0, 0.0);
	}

	/**
	 * Requires YaRN's inverse frequencies for the given parameters to be rejected.
	 *
	 * @param factor          the context extension factor
	 * @param originalContext the original context length
	 * @param betaFast        the fast turn threshold
	 * @param betaSlow        the slow turn threshold
	 */
	private void assertYarnRejected(double factor, int originalContext, double betaFast, double betaSlow) {
		try {
			computeYarnInvFreq(64, 150000, factor, originalContext, betaFast, betaSlow);
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("YaRN needs"));
			return;
		}

		Assert.fail("accepted factor " + factor + ", context " + originalContext
				+ ", betaFast " + betaFast + ", betaSlow " + betaSlow);
	}

	/**
	 * The YaRN form of the PDSL primitive rope_freqs is the table computeYarnRopeFreqs computes: a head of
	 * eight rotated at position three by that table, read through rope_rotation, is the split-half
	 * rotation by the table's cosines and sines, which already carry YaRN's attention scaling.
	 */
	@Test(timeout = 120000)
	public void yarnRopeFreqsPrimitiveMatchesTable() {
		int position = 3;
		double[] table = computeYarnRopeFreqs(8, 8, 150000.0, 32.0, 4096, 32.0, 1.0).evaluate().toArray();
		PackedCollection input = pack(1.0, -0.5, 0.25, 2.0, -1.5, 0.75, 1.25, -2.0);
		double[] expected = splitHalfRotation(table, position, input.toArray());

		Map<String, Object> args = new HashMap<>();
		args.put("seq_len", 8);
		args.put("position", p(pack(position)));
		assertLayer("yarn", args, input, expected);
		Assert.assertEquals("cos at position zero is the concentration", yarnConcentration(32.0), table[0], 1e-6);
		Assert.assertEquals("sin at position zero is zero", 0.0, table[1], 1e-6);
	}

	/**
	 * The three-argument form of rope_freqs is still the ordinary rotary table of
	 * computeRopeFreqs, and a call with five arguments, neither form, is rejected when the layer
	 * is built with a message naming both forms.
	 */
	@Test(timeout = 120000)
	public void ropeFreqsDispatchesOnArgumentCount() {
		int position = 5;
		double[] table = RotationFeatures.computeRopeFreqs(10000.0, 8, 8).evaluate().toArray();
		PackedCollection input = pack(0.5, 1.0, -1.5, 2.0, -0.25, 0.75, 1.25, -1.0);
		double[] expected = splitHalfRotation(table, position, input.toArray());

		Map<String, Object> args = new HashMap<>();
		args.put("seq_len", 8);
		args.put("position", p(pack(position)));
		assertLayer("plain", args, input, expected);
		Assert.assertEquals("an ordinary table is unscaled at position zero", 1.0, table[0], 1e-6);

		assertLayerRejected("partial_yarn", shape(1, 8), args,
				"rope_freqs() expects 3 arguments", "or 7 arguments", "got 5");
	}

	/**
	 * Rotates a head of eight by the split-half rotation of one position of a frequency table:
	 * each value {@code i} of the first half pairs with value {@code i + 4}, turned by the table's
	 * cosine and sine of pair {@code i} at that position.
	 *
	 * @param table    the frequency table, {@code [seq_len, 4, 2]} flattened
	 * @param position the position to read
	 * @param values   the head of eight
	 * @return the rotated head
	 */
	private static double[] splitHalfRotation(double[] table, int position, double[] values) {
		double[] rotated = new double[8];
		for (int i = 0; i < 4; i++) {
			double cos = table[(position * 4 + i) * 2];
			double sin = table[(position * 4 + i) * 2 + 1];
			rotated[i] = values[i] * cos - values[i + 4] * sin;
			rotated[i + 4] = values[i + 4] * cos + values[i] * sin;
		}
		return rotated;
	}

	/**
	 * Requires building a layer of {@link #FIXTURE} over a row of four to fail with a message
	 * containing the given text.
	 *
	 * @param name     the layer
	 * @param args     its arguments
	 * @param fragment text the failure's message must contain
	 */
	private void assertLayerRejected(String name, Map<String, Object> args, String fragment) {
		assertLayerRejected(name, shape(1, 4), args, fragment);
	}

	/**
	 * Requires building a layer of {@link #FIXTURE} over the given input shape to fail with a
	 * message containing every one of the given fragments.
	 *
	 * @param name       the layer
	 * @param inputShape the shape of the layer's input
	 * @param args       its arguments
	 * @param fragments  text the failure's message must contain
	 */
	private void assertLayerRejected(String name, TraversalPolicy inputShape,
									 Map<String, Object> args, String... fragments) {
		try {
			PdslLoader loader = new PdslLoader();
			loader.buildLayer(loader.parseResource(FIXTURE), name, inputShape, args);
			Assert.fail("layer " + name + " was built, expected a failure on " + String.join(", ", fragments));
		} catch (PdslParseException expected) {
			for (String fragment : fragments) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(fragment));
			}
		}
	}

	/**
	 * Builds a layer of {@link #FIXTURE}, runs it on one row and compares its output.
	 *
	 * @param name     the layer
	 * @param args     its arguments
	 * @param input    the input row
	 * @param expected the expected output row
	 */
	private void assertLayer(String name, Map<String, Object> args, PackedCollection input, double[] expected) {
		PdslLoader loader = new PdslLoader();
		TraversalPolicy row = shape(1, input.getShape().getTotalSize());
		Model model = new Model(row);
		model.add(loader.buildLayer(loader.parseResource(FIXTURE), name, row, args));
		CompiledModel compiled = model.compile(false);
		try {
			double[] output = compiled.forward(input.reshape(row)).toArray();
			Assert.assertEquals(expected.length, output.length);
			for (int i = 0; i < expected.length; i++) {
				Assert.assertEquals(name + " [" + i + "]", expected[i], output[i], 1e-6);
			}
		} finally {
			compiled.destroy();
		}
	}
}
