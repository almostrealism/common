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
import org.almostrealism.ml.AttentionFeatures;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * Standalone tests of the {@code scaled_dot_product}, {@code key_mask}, {@code sequence_causal_mask}
 * and {@code sequence_window_mask} PDSL primitives, each exercised by its own small fixture layer and
 * compared against a pure-Java reference. Operands the caller binds are exercised by
 * {@code /pdsl/test_sdpa_primitives.pdsl}; operands a full-sequence attention layer derives from
 * its own input (a branch as the operand of {@code scaled_dot_product}, and the causal mask of the
 * full score tensor) by {@code /pdsl/test_sdpa_sequence_primitives.pdsl}. These pin the primitives
 * independently of the scaled dot-product attention migration that motivated them, so they remain
 * meaningful whatever the {@code sdpa} asset does.
 */
public class SdpaPrimitivesTest extends TestSuiteBase implements AttentionFeatures {

	/** Classpath location of the primitive fixtures whose operands the caller binds. */
	private static final String FIXTURE = "/pdsl/test_sdpa_primitives.pdsl";

	/**
	 * Classpath location of the primitive fixtures whose operands come from the layer itself: a
	 * branch as the operand of {@code scaled_dot_product}, and the full-sequence causal mask.
	 */
	private static final String SEQUENCE_FIXTURE = "/pdsl/test_sdpa_sequence_primitives.pdsl";

	/** Batch size the primitives are exercised at. */
	private static final int BATCH = 1;

	/** Head count of the fixtures. */
	private static final int HEADS = 2;

	/** Query length of the fixtures. */
	private static final int QUERIES = 3;

	/** Key length of the fixtures. */
	private static final int KEYS = 4;

	/** Dimension per head of the fixtures. */
	private static final int DIM = 5;

	/** Sequence length of the attention-block fixtures: not a multiple of their block length. */
	private static final int BLOCK_POSITIONS = 7;

	/** The factor the branch fixtures scale their input by to form the product's operand. */
	private static final double BRANCH_FACTOR = 2.0;

	/**
	 * Runs one primitive layer of {@link #FIXTURE} over {@code input} with a single tensor argument.
	 *
	 * @param layer      the fixture layer name
	 * @param inputShape the layer's input shape
	 * @param argName    the layer's parameter name
	 * @param argValue   the bound argument
	 * @param input      the input tensor to forward
	 * @return the layer's output, flattened
	 */
	private double[] run(String layer, TraversalPolicy inputShape,
						 String argName, PackedCollection argValue, PackedCollection input) {
		return run(FIXTURE, layer, inputShape, argMap(argName, argValue), input);
	}

	/**
	 * {@code scaled_dot_product(other, true)} computes {@code Q Kᵀ}: for a
	 * {@code [batch, heads, queries, dim]} input and a {@code [batch, heads, keys, dim]} operand,
	 * the result is {@code sum_d input[b,h,i,d] other[b,h,j,d]} at {@code [b,h,i,j]}.
	 */
	@Test(timeout = 120000)
	public void scaledDotProductTransposeIsQKt() {
		PackedCollection input = new PackedCollection(shape(BATCH, HEADS, QUERIES, DIM)).randnFill();
		PackedCollection other = new PackedCollection(shape(BATCH, HEADS, KEYS, DIM)).randnFill();
		double[] in = input.doubleStream().toArray();
		double[] o = other.doubleStream().toArray();

		double[] expected = new double[HEADS * QUERIES * KEYS];
		for (int h = 0; h < HEADS; h++) {
			for (int i = 0; i < QUERIES; i++) {
				for (int j = 0; j < KEYS; j++) {
					double dot = 0;
					for (int d = 0; d < DIM; d++) {
						dot += in[(h * QUERIES + i) * DIM + d] * o[(h * KEYS + j) * DIM + d];
					}
					expected[(h * QUERIES + i) * KEYS + j] = dot;
				}
			}
		}

		double[] actual = run("sdp_transpose", shape(BATCH, HEADS, QUERIES, DIM), "other", other, input);
		assertEquals(expected.length, actual.length);
		for (int idx = 0; idx < expected.length; idx++) {
			assertEquals("Q Kᵀ element " + idx, expected[idx], actual[idx], 1e-4);
		}
	}

	/**
	 * {@code scaled_dot_product(other, false)} computes {@code A V}: for a
	 * {@code [batch, heads, queries, keys]} input and a {@code [batch, heads, keys, dim]} operand,
	 * the result is {@code sum_j input[b,h,i,j] other[b,h,j,d]} at {@code [b,h,i,d]}.
	 */
	@Test(timeout = 120000)
	public void scaledDotProductPlainIsAv() {
		PackedCollection input = new PackedCollection(shape(BATCH, HEADS, QUERIES, KEYS)).randnFill();
		PackedCollection other = new PackedCollection(shape(BATCH, HEADS, KEYS, DIM)).randnFill();
		double[] in = input.doubleStream().toArray();
		double[] o = other.doubleStream().toArray();

		double[] expected = new double[HEADS * QUERIES * DIM];
		for (int h = 0; h < HEADS; h++) {
			for (int i = 0; i < QUERIES; i++) {
				for (int d = 0; d < DIM; d++) {
					double sum = 0;
					for (int j = 0; j < KEYS; j++) {
						sum += in[(h * QUERIES + i) * KEYS + j] * o[(h * KEYS + j) * DIM + d];
					}
					expected[(h * QUERIES + i) * DIM + d] = sum;
				}
			}
		}

		double[] actual = run("sdp_plain", shape(BATCH, HEADS, QUERIES, KEYS), "other", other, input);
		assertEquals(expected.length, actual.length);
		for (int idx = 0; idx < expected.length; idx++) {
			assertEquals("A V element " + idx, expected[idx], actual[idx], 1e-4);
		}
	}

	/**
	 * {@code key_mask(mask)} adds {@code (mask[b,j] - 1) * MASKED_LOGIT_PENALTY} to every score at
	 * key {@code j}: zero for a valid key (mask 1) and the large penalty for a masked one (mask 0),
	 * broadcast across the head and query axes.
	 */
	@Test(timeout = 120000)
	public void keyMaskBiasesMaskedKeys() {
		PackedCollection input = new PackedCollection(shape(BATCH, HEADS, QUERIES, KEYS)).randnFill();
		PackedCollection mask = new PackedCollection(shape(BATCH, KEYS));
		int validKeys = 2;
		lessThan(integers(0, KEYS), c((double) validKeys), c(1.0), c(0.0))
				.into(mask.traverseEach()).evaluate();

		double[] in = input.doubleStream().toArray();
		double[] m = mask.doubleStream().toArray();

		double[] expected = new double[HEADS * QUERIES * KEYS];
		for (int h = 0; h < HEADS; h++) {
			for (int i = 0; i < QUERIES; i++) {
				for (int j = 0; j < KEYS; j++) {
					int idx = (h * QUERIES + i) * KEYS + j;
					expected[idx] = in[idx] + (m[j] - 1.0) * MASKED_LOGIT_PENALTY;
				}
			}
		}

		double[] actual = run("km", shape(BATCH, HEADS, QUERIES, KEYS), "mask", mask, input);
		assertEquals(expected.length, actual.length);
		for (int idx = 0; idx < expected.length; idx++) {
			// Masked scores are near -1e9, where single precision loses the sub-unit input term;
			// tolerate that with a magnitude-relative bound while pinning valid scores tightly.
			double tolerance = Math.max(1e-3, Math.abs(expected[idx]) * 1e-5);
			assertEquals("key_mask element " + idx, expected[idx], actual[idx], tolerance);
		}
	}

	/**
	 * {@code key_mask(mask)} rejects a mask whose shape does not match the score shape's batch and
	 * key extents rather than letting the broadcast silently reshape it: a rank other than two, a
	 * mismatched batch, and a mismatched key count are each rejected.
	 */
	@Test(timeout = 60000)
	public void keyMaskRejectsMismatchedMaskShape() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource(FIXTURE);
		TraversalPolicy scoresShape = shape(BATCH, HEADS, QUERIES, KEYS);

		try {
			loader.buildLayer(program, "km", scoresShape,
					argMap("mask", new PackedCollection(shape(BATCH, KEYS, 1))));
			Assert.fail("key_mask should reject a mask that is not [batch, keys]");
		} catch (PdslParseException expected) {
			// expected
		}

		try {
			loader.buildLayer(program, "km", scoresShape,
					argMap("mask", new PackedCollection(shape(BATCH + 1, KEYS))));
			Assert.fail("key_mask should reject a mask whose batch does not match the score shape");
		} catch (PdslParseException expected) {
			// expected
		}

		try {
			loader.buildLayer(program, "km", scoresShape,
					argMap("mask", new PackedCollection(shape(BATCH, KEYS + 1))));
			Assert.fail("key_mask should reject a mask whose key count does not match the score shape");
		} catch (PdslParseException expected) {
			// expected
		}
	}

	/**
	 * {@code scaled_dot_product(other, transpose)} rejects an operand whose batch, head, or
	 * contracted extent is incompatible with the input rather than reinterpreting it: a mismatched
	 * head count (transpose) and a mismatched contracted key count (plain) are each rejected.
	 */
	@Test(timeout = 60000)
	public void scaledDotProductRejectsIncompatibleOperand() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource(FIXTURE);

		try {
			loader.buildLayer(program, "sdp_transpose", shape(BATCH, HEADS, QUERIES, DIM),
					argMap("other", new PackedCollection(shape(BATCH, HEADS + 1, KEYS, DIM))));
			Assert.fail("scaled_dot_product(true) should reject an operand with a mismatched head count");
		} catch (PdslParseException expected) {
			// expected
		}

		try {
			loader.buildLayer(program, "sdp_plain", shape(BATCH, HEADS, QUERIES, KEYS),
					argMap("other", new PackedCollection(shape(BATCH, HEADS, KEYS + 1, DIM))));
			Assert.fail("scaled_dot_product(false) should reject an operand with a mismatched key count");
		} catch (PdslParseException expected) {
			// expected
		}
	}

	/**
	 * {@code scaled_dot_product(keys, true)} reads its operand from a branch of the same layer: the
	 * fixture splits a keys branch {@code K = 2 Q} off its {@code [batch, heads, n, dim]} input and
	 * the result is {@code Q Kᵀ}, {@code sum_d q[h,i,d] * 2 q[h,j,d]} at {@code [b,h,i,j]}.
	 */
	@Test(timeout = 120000)
	public void scaledDotProductReadsAKeysBranch() {
		PackedCollection input = new PackedCollection(shape(BATCH, HEADS, QUERIES, DIM)).randnFill();
		double[] q = input.doubleStream().toArray();

		double[] expected = new double[HEADS * QUERIES * QUERIES];
		for (int h = 0; h < HEADS; h++) {
			for (int i = 0; i < QUERIES; i++) {
				for (int j = 0; j < QUERIES; j++) {
					double dot = 0;
					for (int d = 0; d < DIM; d++) {
						dot += q[(h * QUERIES + i) * DIM + d] * BRANCH_FACTOR * q[(h * QUERIES + j) * DIM + d];
					}
					expected[(h * QUERIES + i) * QUERIES + j] = dot;
				}
			}
		}

		double[] actual = run(SEQUENCE_FIXTURE, "sdp_branch_keys", shape(BATCH, HEADS, QUERIES, DIM),
				factorArgument(), input);
		assertEquals(expected.length, actual.length);
		for (int idx = 0; idx < expected.length; idx++) {
			assertEquals("Q Kᵀ against the keys branch, element " + idx, expected[idx], actual[idx], 1e-4);
		}
	}

	/**
	 * {@code scaled_dot_product(values, false)} reads its operand from a branch of the same layer: the
	 * fixture splits a values branch {@code V = 2 A} off its square {@code [batch, heads, n, n]}
	 * input and the result is {@code A V}, {@code sum_j a[h,i,j] * 2 a[h,j,d]} at {@code [b,h,i,d]}.
	 */
	@Test(timeout = 120000)
	public void scaledDotProductReadsAValuesBranch() {
		PackedCollection input = new PackedCollection(shape(BATCH, HEADS, KEYS, KEYS)).randnFill();
		double[] a = input.doubleStream().toArray();

		double[] expected = new double[HEADS * KEYS * KEYS];
		for (int h = 0; h < HEADS; h++) {
			for (int i = 0; i < KEYS; i++) {
				for (int d = 0; d < KEYS; d++) {
					double sum = 0;
					for (int j = 0; j < KEYS; j++) {
						sum += a[(h * KEYS + i) * KEYS + j] * BRANCH_FACTOR * a[(h * KEYS + j) * KEYS + d];
					}
					expected[(h * KEYS + i) * KEYS + d] = sum;
				}
			}
		}

		double[] actual = run(SEQUENCE_FIXTURE, "sdp_branch_values", shape(BATCH, HEADS, KEYS, KEYS),
				factorArgument(), input);
		assertEquals(expected.length, actual.length);
		for (int idx = 0; idx < expected.length; idx++) {
			assertEquals("A V against the values branch, element " + idx, expected[idx], actual[idx], 1e-4);
		}
	}

	/**
	 * A backward pass carries the product's gradient into the branch that supplied its operand.
	 * For {@code S = Q Kᵀ} with the keys branch {@code K = c Q} and an output gradient {@code G},
	 * the input receives the gradient of both paths: {@code c (G Q + Gᵀ Q)} for each head — the
	 * first term along the query path and the second back through the keys branch. A product whose
	 * operand was a constant copy of the keys would deliver the first term alone.
	 */
	@Test(timeout = 300000)
	public void branchOperandCarriesTheGradientIntoTheBranch() {
		TraversalPolicy inputShape = shape(BATCH, HEADS, QUERIES, DIM);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection outputGradient = new PackedCollection(shape(BATCH, HEADS, QUERIES, QUERIES)).randnFill();
		double[] q = input.doubleStream().toArray();
		double[] g = outputGradient.doubleStream().toArray();

		double[] expected = new double[HEADS * QUERIES * DIM];
		for (int h = 0; h < HEADS; h++) {
			for (int r = 0; r < QUERIES; r++) {
				for (int d = 0; d < DIM; d++) {
					double sum = 0;
					for (int j = 0; j < QUERIES; j++) {
						sum += g[(h * QUERIES + r) * QUERIES + j] * q[(h * QUERIES + j) * DIM + d];
						sum += g[(h * QUERIES + j) * QUERIES + r] * q[(h * QUERIES + j) * DIM + d];
					}
					expected[(h * QUERIES + r) * DIM + d] = BRANCH_FACTOR * sum;
				}
			}
		}

		PdslLoader loader = new PdslLoader();
		Model model = new Model(inputShape);
		model.add(loader.buildLayer(loader.parseResource(SEQUENCE_FIXTURE), "sdp_branch_keys",
				inputShape, factorArgument()));
		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input);
			double[] actual = compiled.backward(outputGradient).doubleStream().toArray();
			assertEquals(expected.length, actual.length);
			for (int idx = 0; idx < expected.length; idx++) {
				assertEquals("input gradient element " + idx, expected[idx], actual[idx], 1e-4);
			}
		}
	}

	/**
	 * A branch is an operand of {@code scaled_dot_product} only when its output has the
	 * {@code [batch, heads, seq, dim]} shape the product contracts: a branch reshaped to three axes
	 * is rejected rather than reinterpreted.
	 */
	@Test(timeout = 60000)
	public void scaledDotProductRejectsABranchOfTheWrongShape() {
		Map<String, Object> args = new HashMap<>();
		args.put("heads", HEADS);
		args.put("rows", QUERIES);
		args.put("dim", DIM);

		PdslLoader loader = new PdslLoader();
		try {
			loader.buildLayer(loader.parseResource(SEQUENCE_FIXTURE), "sdp_branch_wrong_shape",
					shape(BATCH, HEADS, QUERIES, DIM), args);
			Assert.fail("scaled_dot_product should reject a branch whose output has three axes");
		} catch (PdslParseException expected) {
			// expected
		}
	}

	/**
	 * A branch feeds one product: {@code compose} wires a branch into a product by replacing the
	 * branch's forward receptor, so reading the same branch from a second {@code scaled_dot_product}
	 * would silently displace the first product's consumer. The interpreter rejects the second use
	 * rather than overwriting the first.
	 */
	@Test(timeout = 60000)
	public void scaledDotProductRejectsReuseOfABranch() {
		PdslLoader loader = new PdslLoader();
		try {
			loader.buildLayer(loader.parseResource(SEQUENCE_FIXTURE), "sdp_branch_reused",
					shape(BATCH, HEADS, QUERIES, DIM), factorArgument());
			Assert.fail("scaled_dot_product should reject a branch already consumed by another product");
		} catch (PdslParseException expected) {
			// expected
		}
	}

	/**
	 * {@code sequence_causal_mask()} adds {@code -MASKED_LOGIT_PENALTY} to every score whose key
	 * comes after its query ({@code j > i}) and leaves every other score unchanged, on a rectangular
	 * {@code [batch, heads, queries, keys]} score tensor whose last key is after every query.
	 */
	@Test(timeout = 120000)
	public void sequenceCausalMaskPenalizesEveryLaterKey() {
		PackedCollection input = new PackedCollection(shape(BATCH, HEADS, QUERIES, KEYS)).randnFill();
		double[] in = input.doubleStream().toArray();

		double[] expected = new double[HEADS * QUERIES * KEYS];
		for (int h = 0; h < HEADS; h++) {
			for (int i = 0; i < QUERIES; i++) {
				for (int j = 0; j < KEYS; j++) {
					int idx = (h * QUERIES + i) * KEYS + j;
					expected[idx] = j > i ? in[idx] - MASKED_LOGIT_PENALTY : in[idx];
				}
			}
		}

		double[] actual = run(SEQUENCE_FIXTURE, "causal_scores", shape(BATCH, HEADS, QUERIES, KEYS),
				new HashMap<>(), input);
		assertEquals(expected.length, actual.length);
		for (int idx = 0; idx < expected.length; idx++) {
			// Masked scores are near -1e9, where single precision loses the sub-unit input term;
			// tolerate that with a magnitude-relative bound while pinning unmasked scores tightly.
			double tolerance = Math.max(1e-6, Math.abs(expected[idx]) * 1e-5);
			assertEquals("sequence_causal_mask element " + idx, expected[idx], actual[idx], tolerance);
		}
	}

	/**
	 * Followed by a softmax, {@code sequence_causal_mask()} gives each query a distribution over the
	 * keys up to and including its own position: every later key receives no weight, and the
	 * earlier keys share the weight a softmax over them alone would give.
	 */
	@Test(timeout = 120000)
	public void sequenceCausalMaskLeavesNoWeightOnLaterKeys() {
		PackedCollection input = new PackedCollection(shape(BATCH, HEADS, KEYS, KEYS)).randnFill();
		double[] in = input.doubleStream().toArray();

		double[] expected = new double[HEADS * KEYS * KEYS];
		for (int row = 0; row < HEADS * KEYS; row++) {
			int i = row % KEYS;
			double max = Double.NEGATIVE_INFINITY;
			for (int j = 0; j <= i; j++) {
				max = Math.max(max, in[row * KEYS + j]);
			}
			double total = 0;
			for (int j = 0; j <= i; j++) {
				total += Math.exp(in[row * KEYS + j] - max);
			}
			for (int j = 0; j <= i; j++) {
				expected[row * KEYS + j] = Math.exp(in[row * KEYS + j] - max) / total;
			}
		}

		double[] actual = run(SEQUENCE_FIXTURE, "causal_weights", shape(BATCH, HEADS, KEYS, KEYS),
				new HashMap<>(), input);
		assertEquals(expected.length, actual.length);
		for (int idx = 0; idx < expected.length; idx++) {
			assertEquals("causal attention weight " + idx, expected[idx], actual[idx], 1e-5);
		}
	}

	/**
	 * {@code sequence_causal_mask()} takes no arguments and masks only a
	 * {@code [batch, heads, queries, keys]} score tensor: an argument, and a score shape without four
	 * axes, are each rejected.
	 */
	@Test(timeout = 60000)
	public void sequenceCausalMaskRejectsArgumentsAndScoresWithoutFourAxes() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource(SEQUENCE_FIXTURE);

		try {
			loader.buildLayer(program, "causal_with_argument", shape(BATCH, HEADS, QUERIES, KEYS), new HashMap<>());
			Assert.fail("sequence_causal_mask should reject an argument");
		} catch (PdslParseException expected) {
			// expected
		}

		try {
			loader.buildLayer(program, "causal_scores", shape(HEADS, QUERIES, KEYS), new HashMap<>());
			Assert.fail("sequence_causal_mask should reject a score shape without four axes");
		} catch (PdslParseException expected) {
			// expected
		}
	}

	/**
	 * {@code sequence_window_mask(left, right)} adds {@code -MASKED_LOGIT_PENALTY} to every score whose
	 * key lies outside {@code i - left <= j <= i + right} and leaves the others unchanged, on a
	 * rectangular score tensor with asymmetric windows, so swapped sides or axes would be detected.
	 */
	@Test(timeout = 120000)
	public void sequenceWindowMaskPenalizesKeysOutsideTheWindow() {
		assertWindowScores(0, 1);
		assertWindowScores(1, 0);
	}

	/**
	 * A window that reaches every key from every query leaves the scores unchanged: the stage passes
	 * them through.
	 */
	@Test(timeout = 120000)
	public void sequenceWindowMaskSpanningEveryKeyPassesScoresThrough() {
		assertWindowScores(QUERIES - 1, KEYS - 1);
	}

	/**
	 * {@code sequence_window_mask} takes both sides of the window and masks only a
	 * {@code [batch, heads, queries, keys]} score tensor: a single argument, and a score shape without
	 * four axes, are each rejected.
	 */
	@Test(timeout = 60000)
	public void sequenceWindowMaskRejectsMissingSideAndScoresWithoutFourAxes() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource(SEQUENCE_FIXTURE);
		Map<String, Object> args = new HashMap<>();
		args.put("left", 1);

		try {
			loader.buildLayer(program, "window_with_one_side", shape(BATCH, HEADS, QUERIES, KEYS), args);
			Assert.fail("sequence_window_mask should reject a single argument");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("expects 2 arguments"));
		}

		args.put("right", 1);
		try {
			loader.buildLayer(program, "window_scores", shape(HEADS, QUERIES, KEYS), args);
			Assert.fail("sequence_window_mask should reject a score shape without four axes");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(),
					expected.getMessage().contains("[batch, heads, queries, keys]"));
		}
	}

	/**
	 * {@code attention_blocks(block, halo)} folds {@code [batch, heads, positions, features]} rows into
	 * blocks of {@code block} positions, each holding the {@code halo} blocks on either side, with zero
	 * rows beyond the sequence: with a halo, without one (where only the rows completing the last
	 * block are zero), and over a batch of two, so that sequences are not mixed across the batch.
	 */
	@Test(timeout = 120000)
	public void attentionBlocksFoldEachBlockWithItsNeighbours() {
		assertAttentionBlocks(1, 3, 1);
		assertAttentionBlocks(1, 3, 0);
		assertAttentionBlocks(2, 2, 1);
	}

	/**
	 * One block without a halo is the input itself, and {@code join_attention_blocks} after
	 * {@code attention_blocks(block, 0)} recovers the sequence, dropping the rows that completed the
	 * last block.
	 */
	@Test(timeout = 120000)
	public void joinAttentionBlocksRecoversTheSequence() {
		PackedCollection input = new PackedCollection(shape(2, HEADS, BLOCK_POSITIONS, DIM)).randnFill();
		double[] in = input.doubleStream().toArray();

		Map<String, Object> single = new HashMap<>();
		single.put("block", BLOCK_POSITIONS);
		single.put("halo", 0);
		assertArrayEquals("single block", in,
				run(SEQUENCE_FIXTURE, "blocks", input.getShape(), single, input), 0.0);

		Map<String, Object> args = new HashMap<>();
		args.put("block", 3);
		args.put("batch", 2);
		args.put("positions", BLOCK_POSITIONS);
		assertArrayEquals("joined blocks", in,
				run(SEQUENCE_FIXTURE, "blocks_joined", input.getShape(), args, input), 0.0);
	}

	/**
	 * {@code attention_blocks} rejects a block that is not positive, a negative halo and rows without
	 * four axes; {@code join_attention_blocks} rejects blocks that do not make up the sequence it is
	 * given.
	 */
	@Test(timeout = 60000)
	public void attentionBlocksRejectInvalidArgumentsAndShapes() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource(SEQUENCE_FIXTURE);
		TraversalPolicy rows = shape(BATCH, HEADS, BLOCK_POSITIONS, DIM);

		assertBlocksRejected(loader, program, "blocks", rows, Map.of("block", 0, "halo", 0),
				"positive block");
		assertBlocksRejected(loader, program, "blocks", rows, Map.of("block", 3, "halo", -1),
				"non-negative halo");
		assertBlocksRejected(loader, program, "blocks", shape(HEADS, BLOCK_POSITIONS, DIM),
				Map.of("block", 3, "halo", 0), "[batch, heads, positions, features]");
		assertBlocksRejected(loader, program, "blocks_joined", rows,
				Map.of("block", 3, "batch", BATCH, "positions", 4), "is not a batch of");
		assertBlocksRejected(loader, program, "blocks_joined", rows,
				Map.of("block", 3, "batch", 0, "positions", BLOCK_POSITIONS), "is not a batch of");
	}

	/**
	 * Asserts that building a fixture layer is rejected with a message containing {@code expected}.
	 *
	 * @param loader     the loader
	 * @param program    the parsed fixture
	 * @param layer      the fixture layer name
	 * @param inputShape the layer's input shape
	 * @param args       the layer's arguments
	 * @param expected   text the rejection's message must contain
	 */
	private void assertBlocksRejected(PdslLoader loader, PdslNode.Program program, String layer,
									  TraversalPolicy inputShape, Map<String, Object> args, String expected) {
		try {
			loader.buildLayer(program, layer, inputShape, new HashMap<>(args));
			Assert.fail(layer + " " + args + " on " + inputShape + " should be rejected");
		} catch (PdslParseException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(expected));
		}
	}

	/**
	 * Runs {@code attention_blocks(block, halo)} over random rows of {@link #BLOCK_POSITIONS} positions
	 * and compares every element with the definition of the folding.
	 *
	 * @param batch the batch dimension of the rows
	 * @param block the number of positions in a block
	 * @param halo  how many neighbouring blocks each block holds on either side
	 */
	private void assertAttentionBlocks(int batch, int block, int halo) {
		PackedCollection input = new PackedCollection(shape(batch, HEADS, BLOCK_POSITIONS, DIM)).randnFill();
		double[] in = input.doubleStream().toArray();
		Map<String, Object> args = new HashMap<>();
		args.put("block", block);
		args.put("halo", halo);

		int blocks = (BLOCK_POSITIONS + block - 1) / block;
		int width = (1 + 2 * halo) * block;
		double[] actual = run(SEQUENCE_FIXTURE, "blocks", input.getShape(), args, input);
		assertEquals("folded length", batch * blocks * HEADS * width * DIM, actual.length);
		for (int idx = 0; idx < actual.length; idx++) {
			int f = idx % DIM;
			int n = (idx / DIM) % width;
			int h = (idx / (DIM * width)) % HEADS;
			int k = (idx / (DIM * width * HEADS)) % blocks;
			int b = idx / (DIM * width * HEADS * blocks);
			int position = k * block - halo * block + n;
			double expected = position < 0 || position >= BLOCK_POSITIONS ? 0.0
					: in[((b * HEADS + h) * BLOCK_POSITIONS + position) * DIM + f];
			assertEquals("blocks (" + block + ", " + halo + ") batch " + batch + " element " + idx,
					expected, actual[idx], 0.0);
		}
	}

	/**
	 * Runs {@code sequence_window_mask(left, right)} over random scores and compares every element with
	 * the definition of the window.
	 *
	 * @param left  how many keys before the query's position are attended
	 * @param right how many keys after the query's position are attended
	 */
	private void assertWindowScores(int left, int right) {
		PackedCollection input = new PackedCollection(shape(BATCH, HEADS, QUERIES, KEYS)).randnFill();
		double[] in = input.doubleStream().toArray();
		Map<String, Object> args = new HashMap<>();
		args.put("left", left);
		args.put("right", right);

		double[] actual = run(SEQUENCE_FIXTURE, "window_scores", shape(BATCH, HEADS, QUERIES, KEYS), args, input);
		assertEquals(in.length, actual.length);
		for (int idx = 0; idx < in.length; idx++) {
			int query = (idx / KEYS) % QUERIES;
			int key = idx % KEYS;
			boolean inside = key >= query - left && key <= query + right;
			double expected = inside ? in[idx] : in[idx] - MASKED_LOGIT_PENALTY;
			assertEquals("window (" + left + ", " + right + ") element " + idx, expected, actual[idx],
					Math.max(1e-6, Math.abs(expected) * 1e-5));
		}
	}

	/**
	 * Runs one layer of a fixture over {@code input} with the given arguments.
	 *
	 * @param fixture    classpath location of the fixture that declares the layer
	 * @param layer      the fixture layer name
	 * @param inputShape the layer's input shape
	 * @param args       the layer's arguments
	 * @param input      the input tensor to forward
	 * @return the layer's output, flattened
	 */
	private double[] run(String fixture, String layer, TraversalPolicy inputShape,
						 Map<String, Object> args, PackedCollection input) {
		PdslLoader loader = new PdslLoader();
		Model model = new Model(inputShape);
		model.add(loader.buildLayer(loader.parseResource(fixture), layer, inputShape, args));
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(input).doubleStream().toArray();
		}
	}

	/**
	 * The argument of the branch fixtures: the factor their branch scales the input by.
	 *
	 * @return the argument map
	 */
	private static Map<String, Object> factorArgument() {
		Map<String, Object> args = new HashMap<>();
		args.put("factor", BRANCH_FACTOR);
		return args;
	}

	/**
	 * Builds a single-entry argument map for a fixture layer.
	 *
	 * @param name  the layer's parameter name
	 * @param value the bound argument
	 * @return the argument map
	 */
	private static Map<String, Object> argMap(String name, PackedCollection value) {
		Map<String, Object> args = new HashMap<>();
		args.put(name, value);
		return args;
	}
}
