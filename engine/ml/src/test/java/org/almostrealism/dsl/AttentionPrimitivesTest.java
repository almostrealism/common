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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.AttentionFeatures;
import org.almostrealism.ml.RotationFeatures;
import org.almostrealism.ml.midi.HeadGroupConfig;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pins each tensor primitive that {@code attention.pdsl} is composed from, on its own,
 * through the single-primitive layers of {@code test_attention_primitives.pdsl}: the
 * split-half rotary layout and its inverse, row duplication, the cache write, rotary
 * embedding (shared table and per-head-group tables), attention scores, the causal mask,
 * row-wise softmax, the weighted sum of a value cache, configuration-time {@code sqrt}, and
 * a projection whose bias is bound to {@code null}.
 *
 * <p>Every expectation is computed on the host from values read back off the device, so a
 * primitive is checked against its definition rather than against another primitive. Head
 * counts of two and four are both used where the layout depends on them.</p>
 */
public class AttentionPrimitivesTest extends TestSuiteBase implements AttentionFeatures {

	/** Absolute tolerance between single-precision kernels and double-precision expectations. */
	private static final double TOLERANCE = 1e-5;

	/** Classpath location of the fixture program. */
	private static final String FIXTURE = "/pdsl/test_attention_primitives.pdsl";

	/** Classpath location of the fixture program for the per-head form of {@code rope_rotation}. */
	private static final String PER_HEAD_ROTATION_FIXTURE = "/pdsl/test_rope_rotation_per_head.pdsl";

	/**
	 * {@code split_half_rope} pairs element {@code f} of a head with element
	 * {@code f + head_size / 2}: output {@code [h, f, 0]} is the first half, {@code [h, f, 1]}
	 * the second.
	 */
	@Test(timeout = 120000)
	public void splitHalfRopePairsHalvesOfEachHead() {
		for (int heads : new int[] { 2, 4 }) {
			int headSize = 4;
			PackedCollection input = ramp(shape(1, heads * headSize));
			double[] x = input.toArray();
			double[] actual = run("half_rope_split", shape(1, heads * headSize),
					args("heads", heads, "head_size", headSize), input);

			double[] expected = new double[heads * headSize];
			for (int h = 0; h < heads; h++) {
				for (int f = 0; f < headSize / 2; f++) {
					expected[(h * (headSize / 2) + f) * 2] = x[h * headSize + f];
					expected[(h * (headSize / 2) + f) * 2 + 1] = x[h * headSize + headSize / 2 + f];
				}
			}
			assertClose("split heads=" + heads, expected, actual);
		}
	}

	/** {@code merge_half_rope} undoes {@code split_half_rope}. */
	@Test(timeout = 120000)
	public void mergeHalfRopeInvertsTheSplit() {
		for (int heads : new int[] { 2, 4 }) {
			int headSize = 6;
			PackedCollection input = ramp(shape(1, heads * headSize));
			double[] actual = run("half_rope_roundtrip", shape(1, heads * headSize),
					args("heads", heads, "head_size", headSize), input);
			assertClose("roundtrip heads=" + heads, input.toArray(), actual);
		}
	}

	/** {@code repeat_each(n)} places the {@code n} copies of a row next to each other. */
	@Test(timeout = 120000)
	public void repeatEachDuplicatesRowsConsecutively() {
		TraversalPolicy inputShape = shape(2, 3);
		PackedCollection input = pack(inputShape, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
		double[] actual = run("repeat_rows", shape(2, 3),
				args("rows", 2, "size", 3, "n", 2), input);
		assertClose("repeat_each(2)", new double[] {
				1.0, 2.0, 3.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 4.0, 5.0, 6.0 }, actual);

		double[] single = run("repeat_rows", shape(2, 3),
				args("rows", 2, "size", 3, "n", 1), input);
		assertClose("repeat_each(1)", input.toArray(), single);
	}

	/**
	 * The {@code repeat_each(1)} pass-through fast path must apply the same
	 * {@code [rows, size]} shape check as the general case: a copy count of one does not
	 * exempt the input from the contract every other copy count enforces.
	 */
	@Test(timeout = 60000)
	public void repeatEachOnePassThroughRejectsNonRowsSizeShape() {
		PdslLoader loader = new PdslLoader();
		try {
			loader.buildLayer(loader.parse(fixture()), "repeat_each_one_after_split",
					shape(1, 2 * 4), args("heads", 2, "head_size", 4));
			Assert.fail("repeat_each(1) should reject a non-[rows, size] input shape");
		} catch (PdslParseException expected) {
			// expected
		}
	}

	/**
	 * Both {@link org.almostrealism.layers.LayerFeatures#repeatEach} overloads reject shapes
	 * that would make the duplication ambiguous or silently mismatched: a non-2-D input, fewer
	 * than one copy, a run length the input does not divide into evenly, and an output that
	 * does not hold exactly {@code n} copies of the input.
	 */
	@Test(timeout = 60000)
	public void repeatEachRejectsInvalidInput() {
		try {
			repeatEach(shape(2, 3, 1), 2);
			Assert.fail("repeatEach should reject an input that is not [rows, size]");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		try {
			repeatEach(shape(1, 4), shape(1, 8), 4, 0);
			Assert.fail("repeatEach should reject fewer than one copy");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		try {
			repeatEach(shape(1, 5), shape(1, 10), 2, 2);
			Assert.fail("repeatEach should reject a run length the input does not divide into evenly");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		try {
			repeatEach(shape(1, 4), shape(1, 6), 2, 2);
			Assert.fail("repeatEach should reject an output that does not hold n copies of the input");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * {@code cache_write} replaces row {@code position} of the caller-owned cache on every
	 * forward pass, keeps every other row, and passes its input through unchanged.
	 */
	@Test(timeout = 120000)
	public void cacheWriteRecordsOneRowPerPass() {
		PackedCollection cache = new PackedCollection(shape(4, 3));
		PackedCollection position = new PackedCollection(shape(1));
		Map<String, Object> args = args("size", 3, "position", p(position));
		args.put("row_cache", cache);
		CompiledModel model = compile("write_row", shape(1, 3), args);

		TraversalPolicy rowShape = shape(1, 3);
		PackedCollection[] rows = {
				pack(rowShape, 1.0, 2.0, 3.0),
				pack(rowShape, 4.0, 5.0, 6.0),
				pack(rowShape, 7.0, 8.0, 9.0) };
		for (int step = 0; step < rows.length; step++) {
			position.fill(step);
			double[] output = model.forward(rows[step]).toArray();
			assertClose("pass-through at " + step, rows[step].toArray(), output);
		}
		assertClose("cache after three passes", new double[] {
				1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 0.0, 0.0, 0.0 }, cache.toArray());

		position.fill(1);
		model.forward(pack(rowShape, 10.0, 11.0, 12.0));
		assertClose("row 1 rewritten", new double[] {
				1.0, 2.0, 3.0, 10.0, 11.0, 12.0, 7.0, 8.0, 9.0, 0.0, 0.0, 0.0 }, cache.toArray());
	}

	/**
	 * {@code cacheWrite} rejects a cache that is not {@code [rows, rowSize]} and an input that
	 * does not fill exactly one row of the cache it is given.
	 */
	@Test(timeout = 60000)
	public void cacheWriteRejectsInvalidInput() {
		Producer<PackedCollection> position = p(new PackedCollection(shape(1)));

		try {
			CollectionProducer cache = cp(new PackedCollection(shape(2, 3, 4)));
			cacheWrite(shape(1, 3), cache, position);
			Assert.fail("cacheWrite should reject a cache that is not [rows, rowSize]");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		try {
			CollectionProducer cache = cp(new PackedCollection(shape(4, 3)));
			cacheWrite(shape(1, 5), cache, position);
			Assert.fail("cacheWrite should reject an input that does not fill one cache row");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * {@code rope_rotation} rotates the pair {@code (x[f], x[f + head_size / 2])} of every
	 * head by the angle the frequency table holds for the current position, and only that
	 * position's row of the table.
	 */
	@Test(timeout = 180000)
	public void rotationUsesTheTableRowOfThePosition() {
		int headSize = 4;
		int seqLen = 4;
		PackedCollection freqCis = RotationFeatures.computeRopeFreqs(10000.0, headSize, seqLen).evaluate();
		double[] table = freqCis.toArray();

		for (int heads : new int[] { 2, 4 }) {
			PackedCollection position = new PackedCollection(shape(1));
			CompiledModel model = compile("rotate", shape(1, heads * headSize),
					args("heads", heads, "head_size", headSize, "freq_cis", freqCis, "position", p(position)));
			PackedCollection input = wave(shape(1, heads * headSize), 0.7);
			double[] x = input.toArray();

			for (int pos = 0; pos < seqLen; pos++) {
				position.fill(pos);
				double[] actual = model.forward(input).toArray();
				double[] expected = x.clone();
				for (int h = 0; h < heads; h++) {
					rotate(expected, h, headSize, table, pos);
				}
				assertClose("rotate heads=" + heads + " position " + pos, expected, actual);
			}
		}
	}

	/**
	 * The per-head form {@code rope_rotation(heads, head_size, freq_cis, position)} applies, as one
	 * layer, the rotation that {@code split_half_rope}, the shape form of {@code rope_rotation} and
	 * {@code merge_half_rope} apply in turn:
	 * from a frequency table it matches the table row of the position, and from inverse
	 * frequencies it rotates by {@code position * inv_freq}, including at positions past the end
	 * of any table. The output is {@code [heads, head_size]}.
	 */
	@Test(timeout = 180000)
	public void fusedRotationMatchesTheThreeStageRotation() {
		int headSize = 4;
		int seqLen = 4;
		PackedCollection freqCis = RotationFeatures.computeRopeFreqs(10000.0, headSize, seqLen).evaluate();
		PackedCollection invFreq = computeInvFreq(headSize, 10000.0).evaluate();

		try {
			double[] table = freqCis.toArray();
			double[] inverse = invFreq.toArray();

			for (int heads : new int[] { 2, 4 }) {
				assertFusedRotation(heads, headSize, seqLen, freqCis, invFreq, table, inverse);
			}
		} finally {
			freqCis.destroy();
			invFreq.destroy();
		}
	}

	/**
	 * Compiles the fused rotation from the table and from the inverse frequencies, and the
	 * three-stage rotation, for {@code heads} heads, checks them against a host rotation at
	 * positions inside and past the end of the table, and releases the models and buffers.
	 */
	private void assertFusedRotation(int heads, int headSize, int seqLen,
									 PackedCollection freqCis, PackedCollection invFreq,
									 double[] table, double[] inverse) {
		TraversalPolicy inputShape = shape(1, heads * headSize);
		PackedCollection position = new PackedCollection(shape(1));
		PackedCollection input = wave(inputShape, 0.7);
		List<CompiledModel> models = new ArrayList<>();

		try {
			CompiledModel fromTable = compile(PER_HEAD_ROTATION_FIXTURE, "rotate_per_head", inputShape,
					args("heads", heads, "head_size", headSize, "freq_cis", freqCis, "position", p(position)));
			models.add(fromTable);
			CompiledModel fromInverse = compile(PER_HEAD_ROTATION_FIXTURE, "rotate_per_head", inputShape,
					args("heads", heads, "head_size", headSize, "freq_cis", invFreq, "position", p(position)));
			models.add(fromInverse);
			CompiledModel threeStage = compile("rotate", inputShape,
					args("heads", heads, "head_size", headSize, "freq_cis", freqCis, "position", p(position)));
			models.add(threeStage);
			double[] x = input.toArray();

			for (int pos : new int[] { 0, 2, seqLen - 1, 300 }) {
				position.fill(pos);

				double[] expected = x.clone();
				double[] angles = angleTable(inverse, pos);
				for (int h = 0; h < heads; h++) {
					rotate(expected, h, headSize, angles, pos);
				}

				PackedCollection computed = fromInverse.forward(input);
				Assert.assertEquals(shape(heads, headSize).toString(), computed.getShape().toString());
				assertClose("inverse heads=" + heads + " position " + pos, expected, computed.toArray());

				if (pos < seqLen) {
					double[] tabulated = x.clone();
					for (int h = 0; h < heads; h++) {
						rotate(tabulated, h, headSize, table, pos);
					}

					double[] actual = fromTable.forward(input).toArray();
					assertClose("table heads=" + heads + " position " + pos, tabulated, actual);
					assertClose("three-stage heads=" + heads + " position " + pos,
							threeStage.forward(input).toArray(), actual);
				}
			}
		} finally {
			models.forEach(CompiledModel::destroy);
			input.destroy();
			position.destroy();
		}
	}

	/**
	 * The per-head form of {@code rope_rotation} rejects an input that does not hold {@code heads} heads of
	 * {@code head_size}, and the rotation it builds rejects an odd head size.
	 */
	@Test(timeout = 60000)
	public void fusedRotationRejectsInvalidInput() {
		PackedCollection freqCis = RotationFeatures.computeRopeFreqs(10000.0, 4, 4).evaluate();
		PackedCollection positionData = new PackedCollection(shape(1));
		Producer<PackedCollection> position = p(positionData);
		PdslLoader loader = new PdslLoader();

		try {
			assertFusedRotationRejects(loader, freqCis, position);
		} finally {
			freqCis.destroy();
			positionData.destroy();
		}
	}

	/**
	 * {@code rope_rotation} with neither three nor four arguments is rejected with a message that
	 * names both accepted forms, so a per-head call missing an argument is not told only about the
	 * shape form.
	 */
	@Test(timeout = 60000)
	public void ropeRotationRejectsWrongArgumentCount() {
		PackedCollection freqCis = RotationFeatures.computeRopeFreqs(10000.0, 4, 4).evaluate();
		PackedCollection positionData = new PackedCollection(shape(1));
		Producer<PackedCollection> position = p(positionData);

		try {
			assertRopeRotationArgumentCountRejected(2, "rope_rotation(heads, freq_cis)", freqCis, position);
			assertRopeRotationArgumentCountRejected(5,
					"rope_rotation(heads, head_size, freq_cis, position, position)", freqCis, position);
		} finally {
			freqCis.destroy();
			positionData.destroy();
		}
	}

	/**
	 * Asserts that a layer whose body is the given {@code rope_rotation} call fails to build with a
	 * message naming both the three- and four-argument forms and the count actually given.
	 */
	private void assertRopeRotationArgumentCountRejected(int count, String call, PackedCollection freqCis,
														 Producer<PackedCollection> position) {
		String program = "layer bad(heads: int, head_size: int, freq_cis: weight, position: scalar)"
				+ " -> [1, heads * head_size] {\n    " + call + "\n}\n";
		PdslLoader loader = new PdslLoader();
		try {
			loader.buildLayer(loader.parse(program), "bad", shape(1, 8),
					args("heads", 2, "head_size", 4, "freq_cis", freqCis, "position", position));
			Assert.fail("rope_rotation should reject " + count + " arguments");
		} catch (PdslParseException expected) {
			String message = expected.getMessage();
			Assert.assertTrue(message, message.contains("3 arguments (shape, freq_cis, position)"));
			Assert.assertTrue(message, message.contains("4 arguments (heads, head_size, freq_cis, position)"));
			Assert.assertTrue(message, message.contains("got " + count));
		}
	}

	/** Asserts the two rejections {@link #fusedRotationRejectsInvalidInput} describes. */
	private void assertFusedRotationRejects(PdslLoader loader, PackedCollection freqCis,
											Producer<PackedCollection> position) {
		try {
			loader.buildLayer(loader.parse(fixture(PER_HEAD_ROTATION_FIXTURE)), "rotate_per_head", shape(1, 10),
					args("heads", 2, "head_size", 4, "freq_cis", freqCis, "position", position));
			Assert.fail("rope_rotation should reject an input that is not heads * head_size");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("2 heads of 4"));
		}

		try {
			splitHalfRopeRotation(2, 5, cp(freqCis), position);
			Assert.fail("splitHalfRopeRotation should reject an odd head size");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * {@code mra_rope_rotation} rotates each head group by its own frequency table at its own
	 * position.
	 */
	@Test(timeout = 180000)
	public void groupRotationUsesEachGroupsTableAndPosition() {
		int heads = 4;
		int headSize = 4;
		int seqLen = 6;
		PackedCollection[] positions = { new PackedCollection(shape(1)), new PackedCollection(shape(1)) };
		Producer<PackedCollection>[] positionProducers = new Producer[2];
		positionProducers[0] = p(positions[0]);
		positionProducers[1] = p(positions[1]);
		HeadGroupConfig[] groups = HeadGroupConfig.fromParams(new double[] { 10000.0, 500.0 },
				headSize, seqLen, new int[] { 1, 3 }, positionProducers);
		double[][] tables = { groups[0].freqCis.evaluate().toArray(), groups[1].freqCis.evaluate().toArray() };

		CompiledModel model = compile("rotate_groups", shape(1, heads * headSize),
				args("heads", heads, "head_size", headSize, "groups", groups));
		PackedCollection input = wave(shape(1, heads * headSize), 0.9);
		double[] x = input.toArray();

		int[][] groupPositions = { { 0, 5 }, { 3, 1 }, { 2, 2 } };
		for (int[] pair : groupPositions) {
			int pos0 = pair[0];
			int pos1 = pair[1];
			positions[0].fill(pos0);
			positions[1].fill(pos1);
			double[] actual = model.forward(input).toArray();
			double[] expected = x.clone();
			rotate(expected, 0, headSize, tables[0], pair[0]);
			for (int h = 1; h < heads; h++) {
				rotate(expected, h, headSize, tables[1], pair[1]);
			}
			assertClose("groups at " + pair[0] + "/" + pair[1], expected, actual);
		}
	}

	/**
	 * {@link HeadGroupConfig#forKvHeads(int)} covers the group's heads for the KV heads that
	 * serve them, dividing the head count evenly, and rejects a {@code headsPerKvGroup} that
	 * does not divide the group's heads into whole KV heads. The array overload applies this
	 * to every group in order.
	 */
	@Test(timeout = 60000)
	public void headGroupConfigForKvHeadsDividesOrRejects() {
		Producer<PackedCollection> position = p(new PackedCollection(shape(1)));
		CollectionProducer freqCis = cp(new PackedCollection(shape(4, 2, 2)));
		HeadGroupConfig group = new HeadGroupConfig(6, freqCis, position);

		HeadGroupConfig kv = group.forKvHeads(3);
		Assert.assertEquals("6 heads served 3 at a time cover 2 KV heads", 2, kv.headCount);

		try {
			group.forKvHeads(4);
			Assert.fail("forKvHeads should reject a headsPerKvGroup that does not divide the group evenly");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		HeadGroupConfig[] groups = { group, new HeadGroupConfig(4, freqCis, position) };
		HeadGroupConfig[] kvGroups = HeadGroupConfig.forKvHeads(groups, 2);
		Assert.assertEquals("first group covers 3 KV heads", 3, kvGroups[0].headCount);
		Assert.assertEquals("second group covers 2 KV heads", 2, kvGroups[1].headCount);
	}

	/**
	 * {@link HeadGroupConfig#forKvHeads(int)} rejects a non-positive ratio before the
	 * modulo/division reaches it (a zero ratio would otherwise throw {@link ArithmeticException}
	 * rather than the documented {@link IllegalArgumentException}), and rejects a ratio larger
	 * than the group's head count, which would otherwise silently cover zero KV heads.
	 */
	@Test(timeout = 60000)
	public void headGroupConfigForKvHeadsRejectsNonPositiveOrOversizedRatio() {
		Producer<PackedCollection> position = p(new PackedCollection(shape(1)));
		CollectionProducer freqCis = cp(new PackedCollection(shape(4, 2, 2)));
		HeadGroupConfig group = new HeadGroupConfig(6, freqCis, position);

		try {
			group.forKvHeads(0);
			Assert.fail("forKvHeads should reject a zero headsPerKvGroup");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		try {
			group.forKvHeads(-1);
			Assert.fail("forKvHeads should reject a negative headsPerKvGroup");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		try {
			group.forKvHeads(7);
			Assert.fail("forKvHeads should reject a headsPerKvGroup larger than the group's head count");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * {@code attention_scores} is every head's query dotted with that head's slice of every
	 * cached row, without scaling.
	 */
	@Test(timeout = 180000)
	public void attentionScoresAreUnscaledDotProducts() {
		int headSize = 4;
		int seqLen = 4;
		for (int heads : new int[] { 2, 4 }) {
			int dim = heads * headSize;
			PackedCollection keys = wave(shape(seqLen, dim), 0.37);
			PackedCollection query = wave(shape(heads, headSize), 0.53);
			double[] k = keys.toArray();
			double[] q = query.toArray();
			double[] actual = run("scores", shape(heads, headSize),
					args("heads", heads, "head_size", headSize, "keys", keys), query);

			double[] expected = new double[heads * seqLen];
			for (int h = 0; h < heads; h++) {
				for (int s = 0; s < seqLen; s++) {
					for (int i = 0; i < headSize; i++) {
						expected[h * seqLen + s] += q[h * headSize + i] * k[s * dim + h * headSize + i];
					}
				}
			}
			assertClose("scores heads=" + heads, expected, actual);
		}
	}

	/**
	 * {@code attentionScores} rejects a query that is not {@code [heads, headSize]} and a key
	 * cache whose element count does not divide evenly into whole rows of {@code heads} heads
	 * of {@code headSize}.
	 */
	@Test(timeout = 60000)
	public void attentionScoresRejectsInvalidInput() {
		Producer<PackedCollection> keys = p(new PackedCollection(shape(4, 8)));

		try {
			attentionScores(shape(2, 4, 1), keys);
			Assert.fail("attentionScores should reject a query that is not [heads, headSize]");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		try {
			Producer<PackedCollection> oddCache = p(new PackedCollection(shape(5, 5)));
			attentionScores(shape(2, 4), oddCache);
			Assert.fail("attentionScores should reject a key cache that does not hold whole rows");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * {@code causal_mask} followed by {@code softmax} gives every head a distribution over the
	 * positions up to and including the current one, with nothing on later positions, and the
	 * position is read on every pass.
	 */
	@Test(timeout = 180000)
	public void causalMaskLeavesOnlyPastAndPresentPositions() {
		int heads = 4;
		int seqLen = 4;
		PackedCollection position = new PackedCollection(shape(1));
		CompiledModel model = compile("masked_softmax", shape(heads, seqLen),
				args("heads", heads, "seq_len", seqLen, "position", p(position)));
		PackedCollection scores = wave(shape(heads, seqLen), 1.3);
		double[] s = scores.toArray();

		for (int pos : new int[] { 1, 3, 0 }) {
			position.fill(pos);
			double[] actual = model.forward(scores).toArray();
			double[] expected = new double[heads * seqLen];
			for (int h = 0; h < heads; h++) {
				double sum = 0;
				for (int t = 0; t <= pos; t++) {
					sum += Math.exp(s[h * seqLen + t]);
				}
				for (int t = 0; t <= pos; t++) {
					expected[h * seqLen + t] = Math.exp(s[h * seqLen + t]) / sum;
				}
			}
			assertClose("masked softmax at " + pos, expected, actual);
		}
	}

	/** {@code causalMask} rejects a score matrix that is not {@code [heads, seqLength]}. */
	@Test(timeout = 60000)
	public void causalMaskRejectsInvalidShape() {
		Producer<PackedCollection> position = p(new PackedCollection(shape(1)));
		try {
			causalMask(shape(2, 4, 1), position);
			Assert.fail("causalMask should reject a shape that is not [heads, seqLength]");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * {@code softmax()} normalizes each row separately and survives logits far too large
	 * for a naive exponential.
	 */
	@Test(timeout = 120000)
	public void softmaxIsPerRowAndStable() {
		TraversalPolicy inputShape = shape(3, 4);
		PackedCollection input = pack(inputShape,
				1.0, 2.0, 3.0, 4.0,
				1000.0, 1000.0, 999.0, 998.0,
				-5.0, 0.0, 5.0, 0.0);
		double[] x = input.toArray();
		double[] actual = run("row_softmax", shape(3, 4), args("rows", 3, "size", 4), input);

		double[] expected = new double[12];
		for (int row = 0; row < 3; row++) {
			double max = Double.NEGATIVE_INFINITY;
			for (int i = 0; i < 4; i++) max = Math.max(max, x[row * 4 + i]);
			double sum = 0;
			for (int i = 0; i < 4; i++) sum += Math.exp(x[row * 4 + i] - max);
			for (int i = 0; i < 4; i++) expected[row * 4 + i] = Math.exp(x[row * 4 + i] - max) / sum;
		}
		assertClose("row softmax", expected, actual);
	}

	/**
	 * {@code weighted_values} weights each head's slice of every cached row by that head's
	 * distribution and sums over the positions.
	 */
	@Test(timeout = 180000)
	public void weightedValuesSumOverTheSequence() {
		int headSize = 4;
		int seqLen = 4;
		for (int heads : new int[] { 2, 4 }) {
			int dim = heads * headSize;
			PackedCollection values = wave(shape(seqLen, dim), 0.41);
			PackedCollection weights = wave(shape(heads, seqLen), 0.29);
			double[] v = values.toArray();
			double[] w = weights.toArray();
			double[] actual = run("weighted", shape(heads, seqLen),
					args("heads", heads, "seq_len", seqLen, "values", values), weights);

			double[] expected = new double[dim];
			for (int h = 0; h < heads; h++) {
				for (int s = 0; s < seqLen; s++) {
					for (int i = 0; i < headSize; i++) {
						expected[h * headSize + i] += w[h * seqLen + s] * v[s * dim + h * headSize + i];
					}
				}
			}
			assertClose("weighted values heads=" + heads, expected, actual);
		}
	}

	/**
	 * {@code weightedValues} rejects an attention-weight input that is not
	 * {@code [heads, seqLength]} and a value cache whose element count does not divide evenly
	 * into {@code seqLength} rows of {@code heads} heads.
	 */
	@Test(timeout = 60000)
	public void weightedValuesRejectsInvalidInput() {
		Producer<PackedCollection> values = p(new PackedCollection(shape(4, 8)));

		try {
			weightedValues(shape(2, 4, 1), values);
			Assert.fail("weightedValues should reject weights that are not [heads, seqLength]");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		try {
			Producer<PackedCollection> oddCache = p(new PackedCollection(shape(5, 5)));
			weightedValues(shape(2, 4), oddCache);
			Assert.fail("weightedValues should reject a value cache that does not hold whole rows");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/** {@code sqrt} is evaluated in configuration arithmetic. */
	@Test(timeout = 120000)
	public void sqrtEvaluatesInConfigurationArithmetic() {
		TraversalPolicy inputShape = shape(1, 4);
		PackedCollection input = pack(inputShape, 4.0, 8.0, -12.0, 0.0);
		double[] actual = run("scaled_by_inverse_root", shape(1, 4), args("size", 4, "n", 16), input);
		assertClose("scale(1 / sqrt(16))", new double[] { 1.0, 2.0, -3.0, 0.0 }, actual);
	}

	/**
	 * {@code rmsnorm} with {@code [heads, head_size]} weights takes its statistic over each
	 * head separately: a head an order of magnitude larger than its neighbour does not change
	 * the neighbour's normalization, and each head is scaled by its own row of weights.
	 */
	@Test(timeout = 120000)
	public void rmsnormWithPerHeadWeightsNormalizesEachHead() {
		int heads = 2;
		int headSize = 4;
		TraversalPolicy weightsShape = shape(heads, headSize);
		TraversalPolicy inputShape = shape(1, heads * headSize);
		PackedCollection weights = pack(weightsShape, 0.5, 1.0, 1.5, 2.0, 2.0, 1.5, 1.0, 0.5);
		PackedCollection input = pack(inputShape, 10.0, -20.0, 30.0, -40.0, 1.0, 2.0, -3.0, 4.0);
		double[] x = input.toArray();
		double[] scale = weights.toArray();
		double[] actual = run("head_norm", shape(1, heads * headSize),
				args("heads", heads, "head_size", headSize, "weights", weights), input);

		double[] expected = new double[heads * headSize];
		for (int h = 0; h < heads; h++) {
			double sumSq = 0;
			for (int i = 0; i < headSize; i++) sumSq += x[h * headSize + i] * x[h * headSize + i];
			double rms = Math.sqrt(sumSq / headSize + 1e-6);
			for (int i = 0; i < headSize; i++) {
				expected[h * headSize + i] = x[h * headSize + i] / rms * scale[h * headSize + i];
			}
		}
		assertClose("per-head rmsnorm", expected, actual);
	}

	/**
	 * {@code rmsnorm(shape, weights, biases, epsilon)} rejects biases whose element count does
	 * not match the weights, rather than silently normalizing with a mismatched bias shape.
	 */
	@Test(timeout = 120000)
	public void rmsnormRejectsMismatchedBiases() {
		TraversalPolicy normShape = shape(1, 4);
		TraversalPolicy weightsShape = shape(4);
		TraversalPolicy biasesShape = shape(3);
		PackedCollection weights = pack(weightsShape, 1.0, 1.0, 1.0, 1.0);
		PackedCollection biases = pack(biasesShape, 0.0, 0.0, 0.0);
		try {
			rmsnorm(normShape, weights, biases, 1e-6);
			Assert.fail("rmsnorm should reject biases that do not match the weights element count");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/** {@code dense(w, b)} with {@code b} bound to {@code null} is the projection without a bias. */
	@Test(timeout = 120000)
	public void denseWithNullBiasProjectsWithoutBias() {
		TraversalPolicy wShape = shape(3, 2);
		TraversalPolicy inputShape = shape(1, 2);
		PackedCollection w = pack(wShape, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
		PackedCollection input = pack(inputShape, 1.0, -1.0);
		Map<String, Object> args = args("in_size", 2, "w", w);
		args.put("b", null);
		double[] actual = run("projection", shape(1, 2), args, input);
		assertClose("dense(w, null)", new double[] { -1.0, -1.0, -1.0 }, actual);
	}

	/**
	 * Rotates head {@code head} of {@code v} in place in the split-half layout: element
	 * {@code f} pairs with element {@code f + headSize / 2}, and the pair is rotated by the
	 * {@code [cos, sin]} entry {@code table} holds for {@code position} and frequency {@code f}.
	 */
	private static void rotate(double[] v, int head, int headSize, double[] table, int position) {
		int half = headSize / 2;
		int base = head * headSize;
		for (int f = 0; f < half; f++) {
			double cos = table[(position * half + f) * 2];
			double sin = table[(position * half + f) * 2 + 1];
			double a = v[base + f];
			double b = v[base + half + f];
			v[base + f] = a * cos - b * sin;
			v[base + half + f] = b * cos + a * sin;
		}
	}

	/**
	 * Builds a {@code [cos, sin]} table in the layout {@link #rotate} reads, holding at row
	 * {@code position} the angles {@code position * invFreq[f]}; the other rows are unused.
	 */
	private static double[] angleTable(double[] invFreq, int position) {
		int half = invFreq.length;
		double[] table = new double[(position + 1) * half * 2];
		for (int f = 0; f < half; f++) {
			double angle = position * invFreq[f];
			table[(position * half + f) * 2] = Math.cos(angle);
			table[(position * half + f) * 2 + 1] = Math.sin(angle);
		}
		return table;
	}

	/** Compiles one layer of the attention primitives fixture on its own inside a {@link Model}. */
	private CompiledModel compile(String layer, TraversalPolicy inputShape, Map<String, Object> args) {
		return compile(FIXTURE, layer, inputShape, args);
	}

	/** Compiles one layer of the fixture program at {@code resource} on its own inside a {@link Model}. */
	private CompiledModel compile(String resource, String layer, TraversalPolicy inputShape,
								  Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		Block block = loader.buildLayer(loader.parse(fixture(resource)), layer, inputShape, args);
		Model model = new Model(inputShape);
		model.add(block);
		return model.compile();
	}

	/** Runs one fixture layer over a single input and returns the output values. */
	private double[] run(String layer, TraversalPolicy inputShape, Map<String, Object> args,
						 PackedCollection input) {
		return compile(layer, inputShape, args).forward(input).toArray();
	}

	/** Reads the attention primitives fixture program source from the test classpath. */
	private String fixture() {
		return fixture(FIXTURE);
	}

	/** Reads the fixture program source at {@code resource} from the test classpath. */
	private String fixture(String resource) {
		try (InputStream in = getClass().getResourceAsStream(resource)) {
			Assert.assertNotNull("Fixture " + resource + " missing from the test classpath", in);
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new IllegalStateException("Failed to read " + resource, e);
		}
	}

	/** Builds an argument map from alternating names and values. */
	private static Map<String, Object> args(Object... namesAndValues) {
		Map<String, Object> args = new HashMap<>();
		for (int i = 0; i < namesAndValues.length; i += 2) {
			args.put((String) namesAndValues[i], namesAndValues[i + 1]);
		}
		return args;
	}

	/** A collection holding {@code 0, 1, 2, ...} in the given shape, produced on the device. */
	private PackedCollection ramp(TraversalPolicy shape) {
		return integers(0, shape.getTotalSize()).reshape(shape).evaluate();
	}

	/** A deterministic, non-degenerate collection: the sine of a scaled index ramp, produced on the device. */
	private PackedCollection wave(TraversalPolicy shape, double frequency) {
		return sin(integers(0, shape.getTotalSize()).multiply(frequency)).reshape(shape).evaluate();
	}

	/** Compares two vectors element-wise within {@link #TOLERANCE}. */
	private static void assertClose(String label, double[] expected, double[] actual) {
		Assert.assertEquals(label + " length", expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals(label + " element " + i, expected[i], actual[i], TOLERANCE);
		}
	}
}
