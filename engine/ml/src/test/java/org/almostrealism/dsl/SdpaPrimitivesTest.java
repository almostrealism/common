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
import org.almostrealism.model.Block;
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
 * Standalone tests of the {@code scaled_dot_product}, {@code key_mask}, {@code sequence_causal_mask},
 * {@code sequence_windows} and {@code windowed_attention} PDSL primitives, each exercised by its own
 * small fixture layer and compared against a pure-Java reference. Operands the caller binds are exercised by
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

	/** Batch size of the windowed-attention fixtures, so that sequences mixed across it would show. */
	private static final int WINDOW_BATCH = 2;

	/** Sequence length of the window fixtures: not a multiple of their block lengths. */
	private static final int POSITIONS = 7;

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
	 * {@code windowed_attention(keys, values, key_mask, before, after)} gives each query the softmax
	 * weighted sum of the values within its window alone, over keys and values the caller binds and over
	 * branches of the calling layer. The windows are asymmetric, so swapped sides would be detected; two
	 * are short enough to be scored in blocks, the last of them incomplete, and one is not.
	 */
	@Test(timeout = 240000)
	public void windowedAttentionAttendsWithinTheWindow() {
		assertWindowedAttention(0, 1);
		assertWindowedAttention(2, 1);
		assertWindowedAttention(4, 2);
	}

	/** A window that reaches every key from every query removes only the keys the key mask does. */
	@Test(timeout = 120000)
	public void windowedAttentionSpanningEveryKeyIsFullAttention() {
		assertWindowedAttention(POSITIONS - 1, POSITIONS - 1);
	}

	/**
	 * {@code windowed_attention} takes both sides of the window, neither of them negative, and queries,
	 * keys and values of one four-axis shape; the keys and values are both branches or both tensors.
	 */
	@Test(timeout = 60000)
	public void windowedAttentionRejectsInvalidArgumentsAndShapes() {
		TraversalPolicy rows = shape(WINDOW_BATCH, HEADS, POSITIONS, DIM);
		PackedCollection sequence = new PackedCollection(rows);
		Map<String, Object> args = new HashMap<>();
		args.put("k", sequence);
		args.put("v", sequence);
		args.put("key_mask", new PackedCollection(shape(WINDOW_BATCH, POSITIONS)).fill(1.0));
		args.put("before", 1);
		assertRejected("windowed_with_one_side", rows, args, "expects 5 arguments");

		args.put("after", 1);
		assertRejected("windowed", shape(HEADS, POSITIONS, DIM), args, "[batch, heads, seq_len, head_dim]");
		assertRejected("windowed", shape(WINDOW_BATCH, HEADS, POSITIONS - 1, DIM), args, "of one shape");

		args.put("v", new PackedCollection(shape(WINDOW_BATCH, HEADS, POSITIONS + 1, DIM)));
		assertRejected("windowed", rows, args, "of one shape");

		args.put("v", sequence);
		args.put("after", -1);
		Assert.assertThrows(IllegalArgumentException.class, () -> buildFixture("windowed", rows, args));
	}

	/**
	 * A branch feeds one product, whichever stage builds it: {@code windowed_attention} rejects one
	 * branch as both keys and values, and {@code scaled_dot_product} a branch it already reads.
	 */
	@Test(timeout = 60000)
	public void windowedAttentionClaimsItsBranches() {
		TraversalPolicy rows = shape(WINDOW_BATCH, HEADS, POSITIONS, DIM);
		Map<String, Object> args = factorArgument();
		args.put("key_mask", new PackedCollection(shape(WINDOW_BATCH, POSITIONS)).fill(1.0));
		assertRejected("windowed_branch_reused", rows, args, "already consumed by another product");
		assertRejected("windowed_then_product", rows, args, "already consumed by another product");
	}

	/**
	 * {@code sequence_windows(windows, size, stride, lead)} makes each window of the rows a batch entry,
	 * with zero rows beyond the sequence: with a lead, without one (where only the rows completing the
	 * last window are zero), and over a batch of two, so that sequences are not mixed across the batch.
	 */
	@Test(timeout = 120000)
	public void sequenceWindowsHoldTheRowsOfEachWindow() {
		assertSequenceWindows(1, 3, 1);
		assertSequenceWindows(1, 3, 0);
		assertSequenceWindows(2, 2, 1);
	}

	/**
	 * A single window of the whole sequence is the sequence itself, and {@code merge_sequence_windows}
	 * after {@code sequence_windows} without a lead recovers the sequence, dropping the rows that
	 * completed the last window.
	 */
	@Test(timeout = 120000)
	public void mergeSequenceWindowsRecoversTheSequence() {
		PackedCollection input = new PackedCollection(shape(2, HEADS, POSITIONS, DIM)).randnFill();
		double[] in = input.doubleStream().toArray();
		assertArrayEquals("single window", in, run(SEQUENCE_FIXTURE, "windows", input.getShape(),
				windowArguments(1, POSITIONS, POSITIONS, 0), input), 0.0);

		Map<String, Object> args = new HashMap<>();
		args.put("blocks", 3);
		args.put("block", 3);
		args.put("batch", 2);
		args.put("heads", HEADS);
		args.put("positions", POSITIONS);
		args.put("dim", DIM);
		assertArrayEquals("merged windows", in,
				run(SEQUENCE_FIXTURE, "windows_merged", input.getShape(), args, input), 0.0);
	}

	/**
	 * {@code sequence_windows} rejects windows that are empty, do not advance, start after the sequence
	 * does or end before it does, and rows without four axes.
	 */
	@Test(timeout = 60000)
	public void sequenceWindowsRejectInvalidArgumentsAndShapes() {
		TraversalPolicy rows = shape(BATCH, HEADS, POSITIONS, DIM);
		int[][] invalid = {{0, 3, 3, 0}, {3, 0, 3, 0}, {3, 3, 0, 0}, {3, 3, 3, -3}, {2, 3, 3, 0}};
		for (int[] w : invalid) {
			Assert.assertThrows(IllegalArgumentException.class, () ->
					buildFixture("windows", rows, windowArguments(w[0], w[1], w[2], w[3])));
		}

		assertRejected("windows", shape(HEADS, POSITIONS, DIM), windowArguments(3, 3, 3, 0),
				"[batch, heads, seq_len, head_dim]");
	}

	/**
	 * Builds a layer of {@link #SEQUENCE_FIXTURE}.
	 *
	 * @param layer      the fixture layer name
	 * @param inputShape the layer's input shape
	 * @param args       the layer's arguments
	 * @return the layer
	 */
	private Block buildFixture(String layer, TraversalPolicy inputShape, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(SEQUENCE_FIXTURE), layer, inputShape, args);
	}

	/**
	 * Asserts that building a layer of {@link #SEQUENCE_FIXTURE} is rejected with a message containing
	 * {@code expected}.
	 *
	 * @param layer      the fixture layer name
	 * @param inputShape the layer's input shape
	 * @param args       the layer's arguments
	 * @param expected   text the rejection's message must contain
	 */
	private void assertRejected(String layer, TraversalPolicy inputShape, Map<String, Object> args, String expected) {
		PdslParseException rejection = Assert.assertThrows(PdslParseException.class,
				() -> buildFixture(layer, inputShape, args));
		Assert.assertTrue(rejection.getMessage(), rejection.getMessage().contains(expected));
	}

	/**
	 * The arguments of the {@code windows} fixture.
	 *
	 * @param windows the number of windows
	 * @param size    the positions in each window
	 * @param stride  the positions between the starts of consecutive windows
	 * @param lead    the positions of the first window that precede the sequence
	 * @return the argument map
	 */
	private static Map<String, Object> windowArguments(int windows, int size, int stride, int lead) {
		return new HashMap<>(Map.of("count", windows, "size", size, "stride", stride, "lead", lead));
	}

	/**
	 * Runs {@code sequence_windows} over random rows of {@link #POSITIONS} positions, for windows that
	 * hold a block of positions and its neighbours, and compares every element with the definition.
	 *
	 * @param batch the batch dimension of the rows
	 * @param block the number of positions between windows
	 * @param halo  how many neighbouring blocks each window holds on either side of its own
	 */
	private void assertSequenceWindows(int batch, int block, int halo) {
		PackedCollection input = new PackedCollection(shape(batch, HEADS, POSITIONS, DIM)).randnFill();
		double[] in = input.doubleStream().toArray();

		int windows = (POSITIONS + block - 1) / block;
		int size = (1 + 2 * halo) * block;
		double[] actual = run(SEQUENCE_FIXTURE, "windows", input.getShape(),
				windowArguments(windows, size, block, halo * block), input);
		assertEquals("length", batch * windows * HEADS * size * DIM, actual.length);
		for (int idx = 0; idx < actual.length; idx++) {
			int f = idx % DIM;
			int n = (idx / DIM) % size;
			int h = (idx / (DIM * size)) % HEADS;
			int k = (idx / (DIM * size * HEADS)) % windows;
			int b = idx / (DIM * size * HEADS * windows);
			int position = k * block - halo * block + n;
			double expected = position < 0 || position >= POSITIONS ? 0.0
					: in[((b * HEADS + h) * POSITIONS + position) * DIM + f];
			assertEquals("windows (" + block + ", " + halo + ") batch " + batch + " element " + idx,
					expected, actual[idx], 0.0);
		}
	}

	/**
	 * Runs {@code windowed_attention} over random queries with one key of the second batch entry masked,
	 * once over bound keys and values and once over branches that compute the same ones, and compares
	 * every element with attention computed on the host from the definition of the window.
	 *
	 * @param before how many keys before the query's position are attended
	 * @param after  how many keys after the query's position are attended
	 */
	private void assertWindowedAttention(int before, int after) {
		double keyFactor = 0.5;
		double valueFactor = -2.0;
		int masked = POSITIONS + 2;
		TraversalPolicy rows = shape(WINDOW_BATCH, HEADS, POSITIONS, DIM);
		PackedCollection input = new PackedCollection(rows).randnFill();
		PackedCollection valid = new PackedCollection(shape(WINDOW_BATCH, POSITIONS)).fill(1.0);
		valid.setMem(masked, 0.0);

		double[] q = input.doubleStream().toArray();
		double[] expected = new double[q.length];
		for (int row = 0; row < WINDOW_BATCH * HEADS; row++) {
			for (int i = 0; i < POSITIONS; i++) {
				double[] weights = new double[POSITIONS];
				double total = 0.0;
				for (int j = Math.max(0, i - before); j <= Math.min(POSITIONS - 1, i + after); j++) {
					if (row / HEADS * POSITIONS + j == masked) continue;
					double dot = 0.0;
					for (int d = 0; d < DIM; d++) {
						dot += q[(row * POSITIONS + i) * DIM + d] * keyFactor * q[(row * POSITIONS + j) * DIM + d];
					}
					weights[j] = Math.exp(dot / Math.sqrt(DIM));
					total += weights[j];
				}
				for (int j = 0; j < POSITIONS; j++) {
					for (int d = 0; d < DIM; d++) {
						expected[(row * POSITIONS + i) * DIM + d] +=
								weights[j] / total * valueFactor * q[(row * POSITIONS + j) * DIM + d];
					}
				}
			}
		}

		Map<String, Object> args = new HashMap<>();
		args.put("key_mask", valid);
		args.put("before", before);
		args.put("after", after);
		args.put("key_factor", keyFactor);
		args.put("value_factor", valueFactor);
		String window = "window (" + before + ", " + after + ") over ";
		assertArrayEquals(window + "branches", expected,
				run(SEQUENCE_FIXTURE, "windowed_branches", rows, args, input), 1e-4);

		args.remove("key_factor");
		args.remove("value_factor");
		args.put("k", cp(input).multiply(keyFactor).evaluate());
		args.put("v", cp(input).multiply(valueFactor).evaluate());
		assertArrayEquals(window + "tensors", expected,
				run(SEQUENCE_FIXTURE, "windowed", rows, args, input), 1e-4);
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
