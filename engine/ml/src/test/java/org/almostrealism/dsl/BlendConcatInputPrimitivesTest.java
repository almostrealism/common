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
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Standalone tests of the {@code blend(mask, alternate)} and {@code concat_input(other, axis)}
 * built-ins, the two composition primitives introduced by the Stable Audio 3 conditioner migration.
 * {@code blend} interpolates the input with a second full-shape operand under a mask
 * ({@code input * mask + alternate * (1 - mask)}); {@code concat_input} appends a bound operand onto
 * the input along an axis. Each fixture layer of {@code /pdsl/test_blend_concat_primitives.pdsl}
 * applies one stage and is compared with a reference computed on the host, so the built-ins are
 * pinned independently of the migration: their forward values, the shapes they reject, and the
 * gradient they pass back.
 */
public class BlendConcatInputPrimitivesTest extends TestSuiteBase {

	/** Classpath location of the fixtures. */
	private static final String FIXTURE = "/pdsl/test_blend_concat_primitives.pdsl";

	/** Largest absolute difference permitted from a host reference of single-precision arithmetic. */
	private static final double TOLERANCE = 1e-6;

	/**
	 * With a hard {@code 0}/{@code 1} mask {@code blend} is a per-element select: the input is kept
	 * where the mask is {@code 1} and the alternate is taken where it is {@code 0}.
	 */
	@Test(timeout = 120000)
	public void blendSelectsBetweenInputAndAlternateWithAHardMask() {
		TraversalPolicy inputShape = shape(1, 4);
		PackedCollection mask = PackedCollection.of(1.0, 0.0, 1.0, 0.0).reshape(inputShape);
		PackedCollection alternate = wave(inputShape, 0.7, 0.41);
		PackedCollection input = wave(inputShape, 1.1, 0.29);
		double[] in = input.doubleStream().toArray();
		double[] alt = alternate.doubleStream().toArray();
		double[] m = mask.doubleStream().toArray();

		double[] actual = forward(inputShape, build("blend_fixture", inputShape, mask, alternate), input);
		Assert.assertEquals(in.length, actual.length);
		for (int i = 0; i < in.length; i++) {
			Assert.assertEquals("element " + i, m[i] == 1.0 ? in[i] : alt[i], actual[i], TOLERANCE);
		}
	}

	/**
	 * With a soft mask in {@code [0, 1]} {@code blend} is a linear interpolation,
	 * {@code input * mask + alternate * (1 - mask)}, element by element.
	 */
	@Test(timeout = 120000)
	public void blendInterpolatesTheInputAndAlternateWithASoftMask() {
		TraversalPolicy inputShape = shape(2, 3);
		PackedCollection mask = PackedCollection.of(0.25, 0.5, 0.75, 1.0, 0.0, 0.1).reshape(inputShape);
		PackedCollection alternate = wave(inputShape, 0.9, 0.53);
		PackedCollection input = wave(inputShape, 1.3, 0.19);
		double[] in = input.doubleStream().toArray();
		double[] alt = alternate.doubleStream().toArray();
		double[] m = mask.doubleStream().toArray();

		double[] actual = forward(inputShape, build("blend_fixture", inputShape, mask, alternate), input);
		Assert.assertEquals(in.length, actual.length);
		for (int i = 0; i < in.length; i++) {
			Assert.assertEquals("element " + i, in[i] * m[i] + alt[i] * (1.0 - m[i]), actual[i], TOLERANCE);
		}
	}

	/**
	 * The mask and the alternate do not depend on the input, so the stage's Jacobian is diagonal with
	 * each element's mask value on the diagonal: the backward pass delivers its output gradient, times
	 * the mask, to its input and none to the mask or the alternate.
	 */
	@Test(timeout = 120000)
	public void blendPassesTheGradientTimesItsMask() {
		TraversalPolicy inputShape = shape(2, 3);
		PackedCollection mask = PackedCollection.of(0.25, 0.5, 0.75, 1.0, 0.0, 0.1).reshape(inputShape);
		PackedCollection alternate = wave(inputShape, 0.9, 0.53);
		PackedCollection input = wave(inputShape, 1.3, 0.19);
		PackedCollection outputGradient = wave(inputShape, 0.6, 0.43);
		double[] m = mask.doubleStream().toArray();
		double[] g = outputGradient.doubleStream().toArray();

		Model model = new Model(inputShape);
		model.add(build("blend_fixture", inputShape, mask, alternate));
		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input);
			double[] inputGradient = compiled.backward(outputGradient).doubleStream().toArray();
			Assert.assertEquals(g.length, inputGradient.length);
			for (int i = 0; i < g.length; i++) {
				Assert.assertEquals("input gradient " + i, g[i] * m[i], inputGradient[i], TOLERANCE);
			}
		}
	}

	/** A mask that is neither the input's size nor a single value is rejected. */
	@Test(timeout = 60000)
	public void blendRejectsAMaskThatIsNotTheInputSize() {
		TraversalPolicy inputShape = shape(1, 4);
		PackedCollection wrong = PackedCollection.of(1.0, 0.0).reshape(shape(1, 2));
		PackedCollection alternate = new PackedCollection(inputShape);
		assertRejected("blend_fixture", inputShape, wrong, alternate,
				"blend() should reject a two-element mask for a four-element input");
	}

	/**
	 * {@code concat_input(other, 1)} appends the operand after the input along axis 1: a
	 * {@code [1, 3, 2]} input and a {@code [1, 1, 2]} operand give {@code [1, 4, 2]}, the input rows
	 * first and the operand last.
	 */
	@Test(timeout = 120000)
	public void concatInputAppendsTheOperandAlongAxisOne() {
		TraversalPolicy inputShape = shape(1, 3, 2);
		PackedCollection other = wave(shape(1, 1, 2), 0.8, 0.61);
		PackedCollection input = wave(inputShape, 1.2, 0.23);
		double[] in = input.doubleStream().toArray();
		double[] o = other.doubleStream().toArray();

		double[] actual = forward(inputShape, build("concat_input_axis1", inputShape, other), input);
		Assert.assertEquals(in.length + o.length, actual.length);
		for (int i = 0; i < in.length; i++) {
			Assert.assertEquals("input element " + i, in[i], actual[i], TOLERANCE);
		}
		for (int i = 0; i < o.length; i++) {
			Assert.assertEquals("appended element " + i, o[i], actual[in.length + i], TOLERANCE);
		}
	}

	/**
	 * {@code concat_input(other, 0)} appends the operand after the input along axis 0: a
	 * {@code [2, 3]} input and a {@code [1, 3]} operand give {@code [3, 3]}.
	 */
	@Test(timeout = 120000)
	public void concatInputAppendsTheOperandAlongAxisZero() {
		TraversalPolicy inputShape = shape(2, 3);
		PackedCollection other = wave(shape(1, 3), 0.9, 0.37);
		PackedCollection input = wave(inputShape, 1.0, 0.17);
		double[] in = input.doubleStream().toArray();
		double[] o = other.doubleStream().toArray();

		double[] actual = forward(inputShape, build("concat_input_axis0", inputShape, other), input);
		Assert.assertEquals(in.length + o.length, actual.length);
		for (int i = 0; i < in.length; i++) {
			Assert.assertEquals("input element " + i, in[i], actual[i], TOLERANCE);
		}
		for (int i = 0; i < o.length; i++) {
			Assert.assertEquals("appended element " + i, o[i], actual[in.length + i], TOLERANCE);
		}
	}

	/** An operand of a different rank, or one differing on a non-append axis, is rejected. */
	@Test(timeout = 60000)
	public void concatInputRejectsAnOperandOfADifferentRankOrShape() {
		TraversalPolicy inputShape = shape(1, 3, 2);
		assertRejected("concat_input_axis1", inputShape, new PackedCollection(shape(3, 2)),
				"concat_input() should reject an operand of a lower rank");
		assertRejected("concat_input_axis1", inputShape, new PackedCollection(shape(1, 1, 5)),
				"concat_input() should reject an operand differing on a non-append axis");
	}

	/** An axis past the rank of the input is rejected rather than silently clamped or appended. */
	@Test(timeout = 60000)
	public void concatInputRejectsAnAxisOutOfRange() {
		TraversalPolicy inputShape = shape(2, 3);
		assertRejected("concat_input_axis_out_of_range", inputShape, new PackedCollection(shape(1, 3)),
				"concat_input() should reject axis 3 for a two-dimensional input");
	}

	/**
	 * The appended operand is a graph constant, so the stage delivers no gradient to it and passes the
	 * input's leading segment of the output gradient back to its input.
	 */
	@Test(timeout = 120000)
	public void concatInputPassesTheInputSegmentOfTheGradient() {
		TraversalPolicy inputShape = shape(1, 3, 2);
		PackedCollection other = wave(shape(1, 1, 2), 0.8, 0.61);
		PackedCollection input = wave(inputShape, 1.2, 0.23);
		PackedCollection outputGradient = wave(shape(1, 4, 2), 0.5, 0.31);
		double[] g = outputGradient.doubleStream().toArray();

		Model model = new Model(inputShape);
		model.add(build("concat_input_axis1", inputShape, other));
		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input);
			double[] inputGradient = compiled.backward(outputGradient).doubleStream().toArray();
			Assert.assertEquals(input.getShape().getTotalSize(), inputGradient.length);
			for (int i = 0; i < inputGradient.length; i++) {
				Assert.assertEquals("input gradient " + i, g[i], inputGradient[i], TOLERANCE);
			}
		}
	}

	/**
	 * The operand is read from the collection it is bound to on every forward pass, so a caller that
	 * writes a new token between passes needs no rebuild: one compiled stage, run twice with different
	 * operands, appends the operand of each pass.
	 */
	@Test(timeout = 120000)
	public void concatInputReadsItsOperandOnEveryForwardPass() {
		TraversalPolicy inputShape = shape(1, 3, 2);
		PackedCollection other = new PackedCollection(shape(1, 1, 2));
		PackedCollection first = wave(shape(1, 1, 2), 0.8, 0.61);
		PackedCollection later = wave(shape(1, 1, 2), 1.4, 0.19);
		PackedCollection input = wave(inputShape, 1.2, 0.23);
		int inLength = (int) input.getShape().getTotalSize();

		Model model = new Model(inputShape);
		model.add(build("concat_input_axis1", inputShape, other));
		try (CompiledModel compiled = model.compile(false)) {
			other.setFrom(0, first);
			double[] firstOut = compiled.forward(input).doubleStream().toArray();
			Assert.assertEquals(first.toDouble(0), firstOut[inLength], TOLERANCE);
			Assert.assertEquals(first.toDouble(1), firstOut[inLength + 1], TOLERANCE);

			other.setFrom(0, later);
			double[] laterOut = compiled.forward(input).doubleStream().toArray();
			Assert.assertEquals(later.toDouble(0), laterOut[inLength], TOLERANCE);
			Assert.assertEquals(later.toDouble(1), laterOut[inLength + 1], TOLERANCE);
		}
	}

	/**
	 * Builds the {@code blend_fixture} layer with the given mask and alternate.
	 *
	 * @param name       the fixture layer
	 * @param inputShape the layer's input shape
	 * @param mask       the mask to bind
	 * @param alternate  the alternate to bind
	 * @return the layer
	 */
	private Block build(String name, TraversalPolicy inputShape, PackedCollection mask, PackedCollection alternate) {
		Map<String, Object> args = new HashMap<>();
		args.put("mask", mask);
		args.put("alternate", alternate);
		return build(name, inputShape, args);
	}

	/**
	 * Builds a {@code concat_input} fixture layer with the given operand.
	 *
	 * @param name       the fixture layer
	 * @param inputShape the layer's input shape
	 * @param other      the operand to append
	 * @return the layer
	 */
	private Block build(String name, TraversalPolicy inputShape, PackedCollection other) {
		Map<String, Object> args = new HashMap<>();
		args.put("other", other);
		return build(name, inputShape, args);
	}

	/**
	 * Builds a fixture layer from {@link #FIXTURE} with the given argument map.
	 *
	 * @param name       the fixture layer
	 * @param inputShape the layer's input shape
	 * @param args       the arguments to bind
	 * @return the layer
	 */
	private Block build(String name, TraversalPolicy inputShape, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(FIXTURE), name, inputShape, args);
	}

	/**
	 * Compiles a block as a one-block model, forwards the input once and returns the output.
	 *
	 * @param inputShape the block's input shape
	 * @param block      the block
	 * @param input      the input
	 * @return the output, flattened
	 */
	private double[] forward(TraversalPolicy inputShape, Block block, PackedCollection input) {
		Model model = new Model(inputShape);
		model.add(block);
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(input).doubleStream().toArray();
		}
	}

	/**
	 * Asserts that building the {@code blend_fixture} layer with the given mask and alternate is
	 * rejected with a {@link PdslParseException}.
	 *
	 * @param name       the fixture layer
	 * @param inputShape the layer's input shape
	 * @param mask       the mask to bind
	 * @param alternate  the alternate to bind
	 * @param message    the failure message when the layer is not rejected
	 */
	private void assertRejected(String name, TraversalPolicy inputShape, PackedCollection mask,
								PackedCollection alternate, String message) {
		Map<String, Object> args = new HashMap<>();
		args.put("mask", mask);
		args.put("alternate", alternate);
		assertRejected(name, inputShape, args, message);
	}

	/**
	 * Asserts that building a {@code concat_input} fixture layer with the given operand is rejected
	 * with a {@link PdslParseException}.
	 *
	 * @param name       the fixture layer
	 * @param inputShape the layer's input shape
	 * @param other      the operand to append
	 * @param message    the failure message when the layer is not rejected
	 */
	private void assertRejected(String name, TraversalPolicy inputShape, PackedCollection other, String message) {
		Map<String, Object> args = new HashMap<>();
		args.put("other", other);
		assertRejected(name, inputShape, args, message);
	}

	/**
	 * Asserts that building a fixture layer with the given argument map is rejected.
	 *
	 * @param name       the fixture layer
	 * @param inputShape the layer's input shape
	 * @param args       the arguments to bind
	 * @param message    the failure message when the layer is not rejected
	 */
	private void assertRejected(String name, TraversalPolicy inputShape, Map<String, Object> args, String message) {
		try {
			build(name, inputShape, args);
			Assert.fail(message);
		} catch (PdslParseException | IllegalArgumentException expected) {
			log("rejected " + name + ": " + expected.getMessage());
		}
	}

	/**
	 * A deterministic collection, {@code amplitude * sin(frequency * i + 0.3)} for element {@code i},
	 * computed on the device.
	 *
	 * @param shape     the shape of the collection
	 * @param amplitude the amplitude of the sinusoid
	 * @param frequency the angular step between consecutive elements
	 * @return the collection
	 */
	private PackedCollection wave(TraversalPolicy shape, double amplitude, double frequency) {
		return sin(integers(0, shape.getTotalSize()).multiply(frequency).add(0.3))
				.multiply(amplitude).reshape(shape).evaluate();
	}
}
