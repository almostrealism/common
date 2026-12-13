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
import org.almostrealism.util.GradientRecorder;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Standalone tests of the {@code blend(mask, alternate)}, {@code concat_input(other, axis)} and
 * {@code prepend(other, axis, w1..wN)} built-ins: the two composition primitives introduced by the
 * Stable Audio 3 conditioner migration and the one introduced by the diffusion transformer migration.
 * {@code blend} interpolates the input with a second full-shape operand under a mask
 * ({@code input * mask + alternate * (1 - mask)}); {@code concat_input} appends a bound operand onto
 * the input along an axis; {@code prepend} places an operand ahead of the input along an axis, sharing
 * a lower-rank operand across the leading axes it lacks and training it when it is listed as a
 * weight. Each fixture layer of {@code /pdsl/test_blend_concat_primitives.pdsl} and
 * {@code /pdsl/test_prepend_primitives.pdsl} applies one stage and is compared with a reference
 * computed on the host, so the built-ins are pinned independently of the migrations: their forward
 * values, the shapes they reject, and the gradient they pass back.
 */
public class BlendConcatInputPrimitivesTest extends TestSuiteBase {

	/** Classpath location of the {@code blend} and {@code concat_input} fixtures. */
	private static final String FIXTURE = "/pdsl/test_blend_concat_primitives.pdsl";

	/** Classpath location of the {@code prepend} fixtures, parsed together with {@link #FIXTURE}. */
	private static final String PREPEND_FIXTURE = "/pdsl/test_prepend_primitives.pdsl";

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
	 * {@code prepend(other, 1)} places the operand ahead of the input along axis 1: a {@code [1, 3, 2]}
	 * input and a {@code [1, 1, 2]} operand give {@code [1, 4, 2]}, the operand row first and the input
	 * rows after it.
	 */
	@Test(timeout = 120000)
	public void prependPlacesTheOperandAheadOfTheInputAlongAxisOne() {
		TraversalPolicy inputShape = shape(1, 3, 2);
		PackedCollection other = wave(shape(1, 1, 2), 0.8, 0.61);
		PackedCollection input = wave(inputShape, 1.2, 0.23);

		double[] actual = forward(inputShape, build("prepend_axis1", inputShape, other), input);
		assertPrepended(1, other, input, actual);
	}

	/**
	 * {@code prepend(other, 0)} places the operand ahead of the input along axis 0: a {@code [2, 3]}
	 * input and a {@code [1, 3]} operand give {@code [3, 3]}, the operand row first.
	 */
	@Test(timeout = 120000)
	public void prependPlacesTheOperandAheadOfTheInputAlongAxisZero() {
		TraversalPolicy inputShape = shape(2, 3);
		PackedCollection other = wave(shape(1, 3), 0.9, 0.37);
		PackedCollection input = wave(inputShape, 1.0, 0.17);

		double[] actual = forward(inputShape, build("prepend_axis0", inputShape, other), input);
		assertPrepended(1, other, input, actual);
	}

	/**
	 * An operand with fewer axes than the input is one item shared by every index of the leading axes
	 * it lacks: one {@code [2, 2]} set of tokens goes in front of the sequence of each of the two batch
	 * entries of a {@code [2, 3, 2]} input, giving {@code [2, 5, 2]}.
	 */
	@Test(timeout = 120000)
	public void prependSharesALowerRankOperandAcrossTheLeadingAxes() {
		TraversalPolicy inputShape = shape(2, 3, 2);
		PackedCollection tokens = wave(shape(2, 2), 0.7, 0.47);
		PackedCollection input = wave(inputShape, 1.1, 0.13);

		double[] actual = forward(inputShape, build("prepend_axis1", inputShape, tokens), input);
		assertPrepended(2, tokens, input, actual);
	}

	/**
	 * An operand differing from the input on an axis other than the prepend axis, one with more axes
	 * than the input, and a lower-rank operand that lacks the prepend axis itself are all rejected.
	 */
	@Test(timeout = 60000)
	public void prependRejectsAnOperandItCannotPlace() {
		TraversalPolicy inputShape = shape(2, 3, 2);
		assertRejected("prepend_axis1", inputShape, new PackedCollection(shape(2, 1, 5)),
				"prepend() should reject an operand differing on a non-prepend axis");
		assertRejected("prepend_axis1", inputShape, new PackedCollection(shape(1, 2, 1, 2)),
				"prepend() should reject an operand with more axes than the input");
		assertRejected("prepend_axis1", inputShape, new PackedCollection(shape(2)),
				"prepend() should reject a shared operand that lacks the prepend axis");
	}

	/** An axis past the rank of the input is rejected rather than silently clamped. */
	@Test(timeout = 60000)
	public void prependRejectsAnAxisOutOfRange() {
		TraversalPolicy inputShape = shape(2, 3);
		assertRejected("prepend_axis_out_of_range", inputShape, new PackedCollection(shape(1, 3)),
				"prepend() should reject axis 3 for a two-dimensional input");
	}

	/**
	 * Without listed weights the operand is a graph constant: the backward pass records no gradient
	 * for it, and passes the trailing segment of the output gradient, the part that belongs to the
	 * input's own positions, back to the input.
	 */
	@Test(timeout = 120000)
	public void prependPassesTheTrailingSegmentOfTheGradientToItsInput() {
		TraversalPolicy inputShape = shape(1, 3, 2);
		PackedCollection other = wave(shape(1, 1, 2), 0.8, 0.61);
		PackedCollection input = wave(inputShape, 1.2, 0.23);
		PackedCollection outputGradient = wave(shape(1, 4, 2), 0.5, 0.31);
		double[] g = outputGradient.doubleStream().toArray();
		int operandSize = (int) other.getShape().getTotalSize();

		GradientRecorder recorder = new GradientRecorder();
		Model model = new Model(inputShape, recorder);
		model.add(build("prepend_axis1", inputShape, other));
		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input);
			double[] inputGradient = compiled.backward(outputGradient).doubleStream().toArray();
			Assert.assertEquals(g.length - operandSize, inputGradient.length);
			for (int i = 0; i < inputGradient.length; i++) {
				Assert.assertEquals("input gradient " + i, g[operandSize + i], inputGradient[i], TOLERANCE);
			}
		}

		boolean recorded = true;
		try {
			recorder.gradientOfSize(operandSize);
		} catch (AssertionError expected) {
			recorded = false;
		}
		Assert.assertFalse("an operand that is not listed as a weight should receive no gradient", recorded);
	}

	/**
	 * Listing the operand as a weight, {@code prepend(other, 1, other)}, makes it train: a set of tokens
	 * shared across the batch receives the sum over the batch of the leading segment of each entry's
	 * output gradient, and each input entry still receives its own trailing segment.
	 */
	@Test(timeout = 120000)
	public void prependTrainsAnOperandListedAsAWeight() {
		int batch = 2;
		TraversalPolicy inputShape = shape(batch, 3, 2);
		PackedCollection tokens = wave(shape(2, 2), 0.7, 0.47);
		PackedCollection input = wave(inputShape, 1.1, 0.13);
		PackedCollection outputGradient = wave(shape(batch, 5, 2), 0.6, 0.29);
		double[] g = outputGradient.doubleStream().toArray();
		int tokenSize = (int) tokens.getShape().getTotalSize();
		int inputItem = (int) inputShape.getTotalSize() / batch;
		int outputItem = tokenSize + inputItem;

		GradientRecorder recorder = new GradientRecorder();
		Model model = new Model(inputShape, recorder);
		model.add(build("prepend_trained", inputShape, tokens));
		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input);
			double[] inputGradient = compiled.backward(outputGradient).doubleStream().toArray();

			double[] tokenGradient = recorder.gradientOfSize(tokenSize);
			for (int k = 0; k < tokenSize; k++) {
				double expected = 0.0;
				for (int b = 0; b < batch; b++) {
					expected += g[b * outputItem + k];
				}
				Assert.assertEquals("token gradient " + k, expected, tokenGradient[k], TOLERANCE);
			}

			Assert.assertEquals(batch * inputItem, inputGradient.length);
			for (int b = 0; b < batch; b++) {
				for (int i = 0; i < inputItem; i++) {
					Assert.assertEquals("input gradient [" + b + ", " + i + "]",
							g[b * outputItem + tokenSize + i], inputGradient[b * inputItem + i], TOLERANCE);
				}
			}
		}
	}

	/**
	 * The operand is read from the collection it is bound to on every forward pass, so a conditioning
	 * token written between passes reaches the next pass without a rebuild: one compiled stage, run
	 * twice, places the token of each pass in front of every batch entry.
	 */
	@Test(timeout = 120000)
	public void prependReadsItsOperandOnEveryForwardPass() {
		TraversalPolicy inputShape = shape(2, 3, 2);
		PackedCollection token = new PackedCollection(shape(1, 2));
		PackedCollection input = wave(inputShape, 1.2, 0.23);

		Model model = new Model(inputShape);
		model.add(build("prepend_axis1", inputShape, token));
		try (CompiledModel compiled = model.compile(false)) {
			for (double amplitude : new double[] { 0.8, 1.4 }) {
				PackedCollection pass = wave(shape(1, 2), amplitude, 0.61);
				token.setFrom(0, pass);
				assertPrepended(2, pass, input, compiled.forward(input).doubleStream().toArray());
			}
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
	 * Builds a {@code concat_input} or {@code prepend} fixture layer with the given operand.
	 *
	 * @param name       the fixture layer
	 * @param inputShape the layer's input shape
	 * @param other      the operand to append or prepend
	 * @return the layer
	 */
	private Block build(String name, TraversalPolicy inputShape, PackedCollection other) {
		Map<String, Object> args = new HashMap<>();
		args.put("other", other);
		return build(name, inputShape, args);
	}

	/**
	 * Builds a fixture layer from the program of {@link #FIXTURE} and {@link #PREPEND_FIXTURE} with the
	 * given argument map.
	 *
	 * @param name       the fixture layer
	 * @param inputShape the layer's input shape
	 * @param args       the arguments to bind
	 * @return the layer
	 */
	private Block build(String name, TraversalPolicy inputShape, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResources(FIXTURE, PREPEND_FIXTURE), name, inputShape, args);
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
	 * Asserts that building a {@code concat_input} or {@code prepend} fixture layer with the given
	 * operand is rejected: with a {@link PdslParseException} from the built-in itself, or with the
	 * {@link IllegalArgumentException} that {@link TraversalPolicy#concat(String, int, TraversalPolicy)}
	 * throws for an operand the input cannot be joined with.
	 *
	 * @param name       the fixture layer
	 * @param inputShape the layer's input shape
	 * @param other      the operand to append or prepend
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
	 * Asserts that an output of {@code prepend} along the first axis after {@code items} leading items
	 * holds, for each item, every value of the operand followed by that item's share of the input. A
	 * full-rank operand is the single-item case, {@code items == 1}.
	 *
	 * @param items   the number of leading items the operand is placed in front of
	 * @param operand the operand, shared by every item
	 * @param input   the stage input
	 * @param actual  the stage output, flattened
	 */
	private void assertPrepended(int items, PackedCollection operand, PackedCollection input, double[] actual) {
		double[] o = operand.doubleStream().toArray();
		double[] in = input.doubleStream().toArray();
		int inputItem = in.length / items;
		int outputItem = o.length + inputItem;
		Assert.assertEquals(items * outputItem, actual.length);
		for (int b = 0; b < items; b++) {
			for (int k = 0; k < o.length; k++) {
				Assert.assertEquals("item " + b + " operand element " + k, o[k], actual[b * outputItem + k], TOLERANCE);
			}
			for (int i = 0; i < inputItem; i++) {
				Assert.assertEquals("item " + b + " input element " + i,
						in[b * inputItem + i], actual[b * outputItem + o.length + i], TOLERANCE);
			}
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
