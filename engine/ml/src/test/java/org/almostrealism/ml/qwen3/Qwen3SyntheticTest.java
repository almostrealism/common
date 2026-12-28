package org.almostrealism.ml.qwen3;

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.Console;
import org.almostrealism.ml.AutoregressiveModel;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.fail;

/**
 * Synthetic test for Qwen3 using random weights.
 *
 * <p>This test creates a tiny Qwen3 model with random weights to verify:
 * <ul>
 *   <li>Model construction doesn't crash</li>
 *   <li>Forward pass executes without errors</li>
 *   <li>Output shapes are correct</li>
 *   <li>No null pointer exceptions or indexing errors</li>
 * </ul></p>
 *
 * <p>This does NOT validate:
 * <ul>
 *   <li>Weight shapes match HuggingFace format</li>
 *   <li>Output is meaningful</li>
 *   <li>Attention mechanism is correct</li>
 * </ul></p>
 */
public class Qwen3SyntheticTest extends TestSuiteBase {

	/**
	 * Creates random weights with correct shapes for a Qwen3 config.
	 *
	 * @param config the model configuration
	 * @param seed random seed for reproducibility
	 * @return StateDictionary populated with HuggingFace-style key names
	 */
	private static StateDictionary createRandomWeights(Qwen3Config config, long seed) {
		Random random = new Random(seed);
		Map<String, PackedCollection> weights = new HashMap<>();

		int kvDim = config.dim * config.kvHeadCount / config.headCount;

		Console.root().println("Creating random weights for config: " + config);
		Console.root().println("  kvDim: " + kvDim);

		// Token embeddings
		weights.put("model.embed_tokens.weight",
				randomCollection(random, config.vocabSize, config.dim));

		// Final RMS norm
		weights.put("model.norm.weight",
				randomCollection(random, config.dim));

		// Per-layer weights
		for (int i = 0; i < config.layerCount; i++) {
			String prefix = String.format("model.layers.%d", i);

			// RMS norm weights
			weights.put(prefix + ".input_layernorm.weight",
					randomCollection(random, config.dim));
			weights.put(prefix + ".post_attention_layernorm.weight",
					randomCollection(random, config.dim));

			// Attention weights (in HuggingFace format: output_dim, input_dim)
			weights.put(prefix + ".self_attn.q_proj.weight",
					randomCollection(random, config.dim, config.dim));
			weights.put(prefix + ".self_attn.k_proj.weight",
					randomCollection(random, kvDim, config.dim));
			weights.put(prefix + ".self_attn.v_proj.weight",
					randomCollection(random, kvDim, config.dim));
			weights.put(prefix + ".self_attn.o_proj.weight",
					randomCollection(random, config.dim, config.dim));

			// QK-Norm weights
			weights.put(prefix + ".self_attn.q_norm.weight",
					randomCollection(random, config.headCount, config.headSize));
			weights.put(prefix + ".self_attn.k_norm.weight",
					randomCollection(random, config.kvHeadCount, config.headSize));

			// FFN weights
			weights.put(prefix + ".mlp.gate_proj.weight",
					randomCollection(random, config.hiddenDim, config.dim));
			weights.put(prefix + ".mlp.down_proj.weight",
					randomCollection(random, config.dim, config.hiddenDim));
			weights.put(prefix + ".mlp.up_proj.weight",
					randomCollection(random, config.hiddenDim, config.dim));
		}

		// Classifier weights (shared with embeddings if configured)
		if (!config.sharedWeights) {
			weights.put("lm_head.weight",
					randomCollection(random, config.vocabSize, config.dim));
		}

		return new StateDictionary(weights);
	}

	/**
	 * Creates a PackedCollection filled with small random values.
	 *
	 * @param random the random number generator
	 * @param dims the tensor dimensions
	 * @return collection filled with random values in range [-0.1, 0.1]
	 */
	private static PackedCollection randomCollection(Random random, int... dims) {
		TraversalPolicy shape = new TraversalPolicy(dims);
		PackedCollection collection = new PackedCollection(shape);

		// Fill with small random values (-0.1 to 0.1)
		CollectionFeatures ops = CollectionFeatures.getInstance();
		ops.a(ops.cp(collection), ops.rand(shape, random).add(-0.5).multiply(0.2)).get().run();

		return collection;
	}

	/**
	 * Test that tiny model can be constructed without errors.
	 * Uses heads==kvHeads because GQA is not yet fully implemented.
	 */
	@Test(timeout = 120000)
	public void testTinyModelConstruction() {
		log("\n=== Test 1: Tiny Model Construction ===");

		// Create a very small config
		// NOTE: Using heads==kvHeads because GQA is not yet fully implemented
		Qwen3Config config = new Qwen3Config(
				64,    // dim (tiny!)
				192,   // hiddenDim (3x)
				2,     // layers (just 2)
				4,     // heads
				4,     // kvHeads (same as heads - no GQA for now)
				100,   // vocab (tiny)
				32,    // seqLen (short)
				true,  // sharedWeights
				10000.0
		);

		log("Config: " + config);

		try {
			config.validate();
			log("Config validation passed");
		} catch (Exception e) {
			fail("Config validation failed: " + e.getMessage());
		}

		// Create random weights
		StateDictionary stateDict;
		try {
			stateDict = createRandomWeights(config, 12345L);
			log("Random weights created");
		} catch (Exception e) {
			fail("Failed to create random weights: " + e.getMessage());
			return;
		}

		// Create tokenizer
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.createTestTokenizer();
		log("Test tokenizer created");

		// Try to create model
		try {
			Qwen3 model = new Qwen3(config, stateDict, tokenizer);
			log("Model instance created");
			assertNotNull("Model should not be null", model);
		} catch (Exception e) {
			warn(e.getMessage(), e);
			fail("Model construction failed: " + e.getMessage());
		}

		log("All construction tests passed!\n");
	}

	/**
	 * Test that model is ready for compilation.
	 */
	@Test(timeout = 120000)
	public void testModelCompilation() {
		log("\n=== Test 2: Model Compilation ===");

		// NOTE: Using heads==kvHeads because GQA is not yet fully implemented
		Qwen3Config config = new Qwen3Config(
				64, 192, 2, 4, 4, 100, 32, true, 10000.0
		);

		StateDictionary stateDict = createRandomWeights(config, 12345L);
		Qwen3Tokenizer tokenizer = Qwen3Tokenizer.createTestTokenizer();

		try {
			new Qwen3(config, stateDict, tokenizer);
			log("Model created");

			// The model should compile when we try to run it
			// We won't actually run it yet, just create it
			log("Model ready for compilation (happens on first run)");

		} catch (Exception e) {
			warn(e.getMessage(), e);
			fail("Model compilation setup failed: " + e.getMessage());
		}

		log("Compilation test passed!\n");
	}

	/**
	 * Test that weight shapes are correct for the model configuration.
	 */
	@Test(timeout = 120000)
	public void testWeightShapes() {
		log("\n=== Test 3: Weight Shape Verification ===");

		Qwen3Config config = Qwen3Config.qwen3_test();
		log("Using test config: " + config);

		int kvDim = config.dim * config.kvHeadCount / config.headCount;

		StateDictionary stateDict = createRandomWeights(config, 12345L);

		// Check token embeddings
		PackedCollection embeddings = stateDict.get("model.embed_tokens.weight");
		assertNotNull("Token embeddings should exist", embeddings);
		assertEquals("tokenEmbeddings shape",
				config.vocabSize * config.dim,
				embeddings.getShape().getTotalSize());

		// Check first layer attention weights
		PackedCollection wq = stateDict.get("model.layers.0.self_attn.q_proj.weight");
		assertNotNull("Query weights should exist", wq);
		assertEquals("wq shape per layer",
				config.dim * config.dim,
				wq.getShape().getTotalSize());

		PackedCollection wk = stateDict.get("model.layers.0.self_attn.k_proj.weight");
		assertNotNull("Key weights should exist", wk);
		assertEquals("wk shape per layer (GQA)",
				kvDim * config.dim,
				wk.getShape().getTotalSize());

		PackedCollection qkNormQ = stateDict.get("model.layers.0.self_attn.q_norm.weight");
		assertNotNull("QK-Norm Q should exist", qkNormQ);
		assertEquals("qkNormQ shape per layer",
				config.headCount * config.headSize,
				qkNormQ.getShape().getTotalSize());

		PackedCollection qkNormK = stateDict.get("model.layers.0.self_attn.k_norm.weight");
		assertNotNull("QK-Norm K should exist", qkNormK);
		assertEquals("qkNormK shape per layer (GQA)",
				config.kvHeadCount * config.headSize,
				qkNormK.getShape().getTotalSize());

		log("All weight shapes correct");
		log("  Token embeddings: " + embeddings.getShape());
		log("  Query weights (layer 0): " + wq.getShape());
		log("  Key weights (layer 0, GQA): " + wk.getShape());
		log("  QK-Norm Q (layer 0): " + qkNormQ.getShape());
		log("  QK-Norm K (layer 0): " + qkNormK.getShape());
		log("Shape verification passed!\n");
	}

	/**
	 * {@link Qwen3#run(int, String, java.util.function.Consumer)} with a null prompt generates
	 * unconditionally: generation is seeded with BOS, so sampling at a positive temperature reads
	 * a real model output and the run emits tokens.
	 */
	@Test(timeout = 300000)
	public void unconditionalGenerationWithNullPrompt() {
		// The vocabulary must include the BOS embedding row that seeds generation
		int vocabSize = Qwen3Tokenizer.EOS_TOKEN + 1;
		Qwen3Config config = new Qwen3Config(64, 192, 2, 4, 4, vocabSize, 32, true, 10000.0);
		Qwen3 model = new Qwen3(config, createRandomWeights(config, 12345L),
				Qwen3Tokenizer.createTestTokenizer());

		try {
			model.setTemperature(0.7);

			List<String> out = new ArrayList<>();
			model.run(3, null, out::add);

			// The chat markers bracket at least one decoded generation step
			assertTrue("No tokens were emitted: " + out, out.size() > 2);
			assertEquals("<|im_start|>\n", out.get(0));
			assertEquals("<|im_end|>", out.get(out.size() - 1));
		} finally {
			model.destroy();
		}
	}

	/**
	 * When the first generated token is EOS no token is timed, so
	 * {@link Qwen3#run(int, String, java.util.function.Consumer)} reports a duration of zero
	 * rather than the current time.
	 */
	@Test(timeout = 60000)
	public void eosAsFirstTokenReportsZeroDuration() {
		Qwen3Config config = new Qwen3Config(64, 192, 2, 4, 4, 100, 32, true, 10000.0);
		Qwen3 model = new Qwen3(config, null, Qwen3Tokenizer.createTestTokenizer()) {
			@Override
			protected AutoregressiveModel<Integer> model(OperationProfile profile,
														 ComputeRequirement... requirements) {
				return new AutoregressiveModel<>(new PackedCollection(1), token -> { },
						() -> new PackedCollection(1), output -> Qwen3Tokenizer.EOS_TOKEN,
						new PackedCollection(1));
			}
		};

		try {
			List<String> out = new ArrayList<>();
			assertEquals(0, model.run(5, null, out::add));
			assertEquals("BOS and the EOS sampled after it should occupy two positions",
					2, model.getAutoregressiveModel().getCurrentStep());
		} finally {
			model.destroy();
		}
	}

	/**
	 * {@link Qwen3#generate(int[], int, int...)} feeds the prompt, stops at the first of any of
	 * the stop tokens (which it includes), and refuses a prompt and limit that would not fit in
	 * the {@link Qwen3Config#seqLen} positions of the caches before feeding anything.
	 */
	@Test(timeout = 60000)
	public void generateStopsAtAnyStopTokenAndChecksCacheLength() {
		List<Integer> loaded = new ArrayList<>();
		Qwen3 model = successorModel(loaded);

		try {
			assertArrayEquals(new int[] { 11, 12, 13 }, model.generate(new int[] { 9, 10 }, 6, 20, 13));
			assertEquals(List.of(9, 10, 11, 12, 13), loaded);

			assertArrayEquals(new int[] { 4, 5 }, model.generate(new int[] { 3 }, 2));

			loaded.clear();
			try {
				model.generate(new int[] { 1, 2, 3 }, 6, 4);
				fail("A prompt of 3 tokens and 6 more fit in 8 positions");
			} catch (IllegalArgumentException expected) {
				assertTrue("A refused prompt was fed to the model", loaded.isEmpty());
			}

			try {
				model.generate(new int[] { 1, 2, 3, 4, 5, 6, 7, 8, 9 }, -1);
				fail("A negative limit let a prompt of 9 tokens past 8 positions");
			} catch (IllegalArgumentException expected) {
				assertTrue("A prompt longer than the caches was fed to the model", loaded.isEmpty());
			}

			try {
				model.generate(new int[] { 1, 2, 3 }, Integer.MAX_VALUE);
				fail("A limit whose sum with the prompt overflows fit in 8 positions");
			} catch (IllegalArgumentException expected) {
				assertTrue("A prompt with an overflowing limit was fed to the model", loaded.isEmpty());
			}

			assertArrayEquals(new int[] { 4, 5, 6, 7, 8 }, model.generate(new int[] { 1, 2, 3 }, 5));
		} finally {
			model.destroy();
		}
	}

	/**
	 * {@link Qwen3#requireFits(int, int)} accepts exactly the prompts and limits that fit in the
	 * 8 positions of the caches, and refuses a negative limit, a prompt longer than the caches and
	 * a limit whose sum with the prompt would overflow.
	 */
	@Test(timeout = 60000)
	public void requireFitsBoundsPromptAndLimit() {
		Qwen3 model = successorModel(new ArrayList<>());

		try {
			model.requireFits(8, 0);
			model.requireFits(3, 5);
			model.requireFits(0, 8);

			int[][] refused = { { 3, 6 }, { 9, 0 }, { 0, 9 }, { 3, -1 }, { 0, Integer.MIN_VALUE },
					{ 3, Integer.MAX_VALUE }, { Integer.MAX_VALUE, 1 } };
			for (int[] args : refused) {
				try {
					model.requireFits(args[0], args[1]);
					fail("A prompt of " + args[0] + " tokens and a limit of " + args[1] + " fit in 8 positions");
				} catch (IllegalArgumentException expected) {
					assertTrue(expected.getMessage(), expected.getMessage().contains(String.valueOf(args[1])));
				}
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * {@link Qwen3#requireFits(int, int)} refuses a negative prompt length, including one whose
	 * negative value would otherwise make room for a limit longer than the 8 positions of the caches.
	 */
	@Test(timeout = 60000)
	public void requireFitsRefusesNegativePromptLength() {
		Qwen3 model = successorModel(new ArrayList<>());

		try {
			int[][] refused = { { -1, 0 }, { -5, 11 }, { -1, 8 }, { Integer.MIN_VALUE, Integer.MAX_VALUE } };
			for (int[] args : refused) {
				try {
					model.requireFits(args[0], args[1]);
					fail("A prompt of " + args[0] + " tokens and a limit of " + args[1] + " fit in 8 positions");
				} catch (IllegalArgumentException expected) {
					assertTrue(expected.getMessage(), expected.getMessage().contains(String.valueOf(args[0])));
				}
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * Creates a {@link Qwen3} with a {@link Qwen3Config#seqLen} of 8 whose compiled model is
	 * replaced by a stub: every token fed to it is appended to {@code loaded}, and the token it
	 * samples is always one more than the last token it was fed.
	 *
	 * @param loaded receives every token fed to the stub model, in order
	 * @return a model that needs no weights and compiles nothing
	 */
	private static Qwen3 successorModel(List<Integer> loaded) {
		Qwen3Config config = new Qwen3Config(64, 192, 2, 4, 4, 100, 8, true, 10000.0);
		return new Qwen3(config, null, Qwen3Tokenizer.createTestTokenizer()) {
			@Override
			protected AutoregressiveModel<Integer> model(OperationProfile profile,
														 ComputeRequirement... requirements) {
				return new AutoregressiveModel<>(new PackedCollection(1), loaded::add,
						() -> new PackedCollection(1), output -> loaded.get(loaded.size() - 1) + 1,
						new PackedCollection(1));
			}
		};
	}

	/**
	 * Main method for running tests without JUnit.
	 *
	 * @param args command line arguments
	 */
	public static void main(String[] args) {
		Console.root().println("+============================================================+");
		Console.root().println("|  Qwen3 Synthetic Test - Random Weights                    |");
		Console.root().println("|  Purpose: Verify model doesn't crash with valid shapes    |");
		Console.root().println("+============================================================+");

		Qwen3SyntheticTest test = new Qwen3SyntheticTest();
		int passed = 0;
		int failed = 0;

		// Test 1: Construction
		try {
			test.testTinyModelConstruction();
			passed++;
		} catch (AssertionError | Exception e) {
			Console.root().warn("Test 1 FAILED: " + e.getMessage(), e);
			failed++;
		}

		// Test 2: Compilation
		try {
			test.testModelCompilation();
			passed++;
		} catch (AssertionError | Exception e) {
			Console.root().warn("Test 2 FAILED: " + e.getMessage(), e);
			failed++;
		}

		// Test 3: Weight Shapes
		try {
			test.testWeightShapes();
			passed++;
		} catch (AssertionError | Exception e) {
			Console.root().warn("Test 3 FAILED: " + e.getMessage(), e);
			failed++;
		}

		Console.root().println("\n+============================================================+");
		Console.root().println("|  Test Results                                              |");
		Console.root().println("+------------------------------------------------------------+");
		Console.root().println(String.format("|  Passed: %d                                                  |%n", passed));
		Console.root().println(String.format("|  Failed: %d                                                  |%n", failed));
		Console.root().println("+============================================================+");

		if (failed > 0) {
			System.exit(1);
		}
	}
}
