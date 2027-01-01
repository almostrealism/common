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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Tests for the Producer DSL parser, interpreter, and loader.
 * Validates that .pdsl files can be parsed into ASTs, interpreted
 * into Block objects, and that the resulting blocks have correct shapes.
 */
public class PdslLoaderTest extends TestSuiteBase {

	/** Embedding dimension for transformer layers. */
	private static final int DIM = 64;

	/** Output dimension for transformer layers. */
	private static final int HIDDEN_DIM = 128;

	/** Number of attention heads. */
	private static final int HEADS = 4;

	/** Number of key/value heads for grouped query attention. */
	private static final int KV_HEADS = 1;

	/** Size of each attention head. */
	private static final int HEAD_SIZE = DIM / HEADS;

	/** Maximum sequence length for rotary embeddings. */
	private static final int SEQ_LEN = 32;

	/** Epsilon value for layer normalization. */
	private static final double EPSILON = 1e-6;

	/**
	 * Test that the lexer and parser can handle basic PDSL syntax
	 * including layer definitions, function calls, and composition.
	 */
	@Test(timeout = 60000)
	public void testParseTransformerBlock() {
		String source = loadPdslSource();
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(source);

		Assert.assertNotNull("Program should not be null", program);
		Assert.assertFalse("Program should have definitions",
				program.getDefinitions().isEmpty());

		PdslInterpreter interpreter = new PdslInterpreter(program);
		Assert.assertTrue("Should have 'swiglu_ffn' layer",
				interpreter.getLayerNames().contains("swiglu_ffn"));
		Assert.assertTrue("Should have 'transformer_block' layer",
				interpreter.getLayerNames().contains("transformer_block"));
		Assert.assertTrue("Should have 'dense_relu' layer",
				interpreter.getLayerNames().contains("dense_relu"));
		Assert.assertTrue("Should have 'normed_projection' layer",
				interpreter.getLayerNames().contains("normed_projection"));
	}

	/**
	 * Test that a dense_relu layer can be loaded and has correct shapes.
	 */
	@Test(timeout = 60000)
	public void testDenseReluLayer() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(loadPdslSource());

		int inDim = 32;
		int outDim = 64;
		PackedCollection weights = new PackedCollection(new TraversalPolicy(outDim, inDim));
		PackedCollection biases = new PackedCollection(new TraversalPolicy(1, outDim));

		Map<String, Object> args = new HashMap<>();
		args.put("weights", weights);
		args.put("biases", biases);

		Block block = loader.buildLayer(program, "dense_relu",
				new TraversalPolicy(1, inDim), args);

		Assert.assertNotNull("Block should not be null", block);
		Assert.assertNotNull("Block should have input shape",
				block.getInputShape());
	}

	/**
	 * Test that a normed_projection layer can be loaded correctly.
	 */
	@Test(timeout = 60000)
	public void testNormedProjectionLayer() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(loadPdslSource());

		PackedCollection normWeights = new PackedCollection(new TraversalPolicy(DIM));
		PackedCollection projWeights = new PackedCollection(new TraversalPolicy(HIDDEN_DIM, DIM));

		Map<String, Object> args = new HashMap<>();
		args.put("norm_weights", normWeights);
		args.put("proj_weights", projWeights);
		args.put("epsilon", EPSILON);

		Block block = loader.buildLayer(program, "normed_projection",
				new TraversalPolicy(1, DIM), args);

		Assert.assertNotNull("Block should not be null", block);
	}

	/**
	 * Test that a SwiGLU FFN layer can be loaded from primitives.
	 * This validates the product() composition construct.
	 */
	@Test(timeout = 60000)
	public void testSwigluFfnLayer() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(loadPdslSource());

		PackedCollection normWeights = new PackedCollection(new TraversalPolicy(DIM));
		PackedCollection w1 = new PackedCollection(new TraversalPolicy(HIDDEN_DIM, DIM));
		PackedCollection w2 = new PackedCollection(new TraversalPolicy(DIM, HIDDEN_DIM));
		PackedCollection w3 = new PackedCollection(new TraversalPolicy(HIDDEN_DIM, DIM));

		Map<String, Object> args = new HashMap<>();
		args.put("norm_weights", normWeights);
		args.put("w1", w1);
		args.put("w2", w2);
		args.put("w3", w3);
		args.put("epsilon", EPSILON);

		Block block = loader.buildLayer(program, "swiglu_ffn",
				new TraversalPolicy(1, DIM), args);

		Assert.assertNotNull("SwiGLU FFN block should not be null", block);
		Assert.assertNotNull("Block should have input shape",
				block.getInputShape());
	}

	/**
	 * Test that a complete transformer block can be loaded.
	 * The block composes the decomposed attention layer (imported from
	 * /pdsl/attention.pdsl) + SwiGLU FFN (user-defined) with residual connections.
	 */
	@Test(timeout = 60000)
	public void testTransformerBlockLayer() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource("/pdsl/test_layers.pdsl");

		PackedCollection rmsAttWeight = new PackedCollection(new TraversalPolicy(DIM));
		PackedCollection wq = new PackedCollection(new TraversalPolicy(DIM, DIM));
		PackedCollection wk = new PackedCollection(new TraversalPolicy(DIM, DIM));
		PackedCollection wv = new PackedCollection(new TraversalPolicy(DIM, DIM));
		PackedCollection wo = new PackedCollection(new TraversalPolicy(DIM, DIM));
		PackedCollection freqCis = new PackedCollection(
				new TraversalPolicy(SEQ_LEN, HEAD_SIZE / 2, 2));
		PackedCollection position = new PackedCollection(1);
		PackedCollection rmsFfnWeight = new PackedCollection(new TraversalPolicy(DIM));
		PackedCollection w1 = new PackedCollection(new TraversalPolicy(HIDDEN_DIM, DIM));
		PackedCollection w2 = new PackedCollection(new TraversalPolicy(DIM, HIDDEN_DIM));
		PackedCollection w3 = new PackedCollection(new TraversalPolicy(HIDDEN_DIM, DIM));

		Map<String, Object> args = new HashMap<>();
		args.put("heads", HEADS);
		args.put("kv_heads", KV_HEADS);
		args.put("rms_att_weight", rmsAttWeight);
		args.put("wq", wq);
		args.put("wk", wk);
		args.put("wv", wv);
		args.put("wo", wo);
		args.put("freq_cis", freqCis);
		args.put("position", position);
		args.put("rms_ffn_weight", rmsFfnWeight);
		args.put("w1", w1);
		args.put("w2", w2);
		args.put("w3", w3);
		args.put("epsilon", EPSILON);

		Block block = loader.buildLayer(program, "transformer_block",
				new TraversalPolicy(1, DIM), args);

		Assert.assertNotNull("Transformer block should not be null", block);
		Assert.assertNotNull("Block should have input shape",
				block.getInputShape());
	}

	/**
	 * Test parsing of inline PDSL source with config blocks.
	 */
	@Test(timeout = 60000)
	public void testConfigParsing() {
		String source = "config test_config {\n"
				+ "    dim = 512\n"
				+ "    heads = 8\n"
				+ "    epsilon = 1e-6\n"
				+ "    hidden_dim = 512 * 4\n"
				+ "}\n";

		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(source);
		Map<String, Object> config = loader.evaluateConfig(program, "test_config");

		Assert.assertEquals(512.0, (Double) config.get("dim"), 0.001);
		Assert.assertEquals(8.0, (Double) config.get("heads"), 0.001);
		Assert.assertEquals(1e-6, (Double) config.get("epsilon"), 1e-10);
		Assert.assertEquals(2048.0, (Double) config.get("hidden_dim"), 0.001);
	}

	/**
	 * Test parsing of various expression types.
	 */
	@Test(timeout = 60000)
	public void testExpressionParsing() {
		String source = "config math_test {\n"
				+ "    a = 10 + 5\n"
				+ "    b = 10 - 3\n"
				+ "    c = 4 * 8\n"
				+ "    d = 100 / 4\n"
				+ "    e = (2 + 3) * 4\n"
				+ "    f = -1\n"
				+ "}\n";

		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(source);
		Map<String, Object> config = loader.evaluateConfig(program, "math_test");

		Assert.assertEquals(15.0, (Double) config.get("a"), 0.001);
		Assert.assertEquals(7.0, (Double) config.get("b"), 0.001);
		Assert.assertEquals(32.0, (Double) config.get("c"), 0.001);
		Assert.assertEquals(25.0, (Double) config.get("d"), 0.001);
		Assert.assertEquals(20.0, (Double) config.get("e"), 0.001);
		Assert.assertEquals(-1.0, (Double) config.get("f"), 0.001);
	}

	/**
	 * Test that comments are properly skipped during parsing.
	 */
	@Test(timeout = 60000)
	public void testCommentHandling() {
		String source = "// This is a line comment\n"
				+ "/* This is a block comment */\n"
				+ "config commented {\n"
				+ "    x = 42 // inline comment\n"
				+ "    /* multi\n"
				+ "       line */\n"
				+ "    y = 7\n"
				+ "}\n";

		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(source);
		Map<String, Object> config = loader.evaluateConfig(program, "commented");

		Assert.assertEquals(42.0, (Double) config.get("x"), 0.001);
		Assert.assertEquals(7.0, (Double) config.get("y"), 0.001);
	}

	/**
	 * Test that a {@code data} block with {@code range()} derivations can be
	 * parsed, that {@code evaluateDataDef} returns correctly-shaped sub-views,
	 * and that a parameter-free layer referencing data block entries builds
	 * successfully.
	 */
	@Test(timeout = 60000)
	public void testDataBlockWithRange() {
		int inDim = 8;
		int hidDim = 16;

		// Stacked weight: two rows of hidDim × inDim stacked vertically
		PackedCollection stacked = new PackedCollection(new TraversalPolicy(2 * hidDim, inDim));

		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(loadDataBlockSource());

		PdslInterpreter interpreter = new PdslInterpreter(program);
		Assert.assertTrue("Program should contain 'sliced_weights' data block",
				interpreter.getDataDefNames().contains("sliced_weights"));
		Assert.assertTrue("Program should contain 'accum_dense' layer",
				interpreter.getLayerNames().contains("accum_dense"));

		Map<String, Object> args = new HashMap<>();
		args.put("stacked", stacked);
		args.put("in_dim", inDim);
		args.put("hid_dim", hidDim);

		// evaluateDataDef should return both declared params and derived slices
		Map<String, Object> data = loader.evaluateDataDef(program, "sliced_weights", args);
		Assert.assertNotNull("slice_a should be present", data.get("slice_a"));
		Assert.assertNotNull("slice_b should be present", data.get("slice_b"));

		PackedCollection sliceA = (PackedCollection) data.get("slice_a");
		Assert.assertEquals("slice_a rows", hidDim, sliceA.getShape().length(0));
		Assert.assertEquals("slice_a cols", inDim, sliceA.getShape().length(1));

		PackedCollection sliceB = (PackedCollection) data.get("slice_b");
		Assert.assertEquals("slice_b rows", hidDim, sliceB.getShape().length(0));
		Assert.assertEquals("slice_b cols", inDim, sliceB.getShape().length(1));

		// Build a parameter-free layer that uses data block entries directly
		Block block = loader.buildLayer(program, "accum_dense",
				new TraversalPolicy(1, inDim), args);
		Assert.assertNotNull("accum_dense block should not be null", block);
		Assert.assertNotNull("accum_dense block should have an input shape",
				block.getInputShape());
	}

	/**
	 * Test that a {@code model} definition can be built from a named layer and
	 * that the resulting {@link Model} has the input/output shapes of that layer.
	 */
	@Test(timeout = 60000)
	public void testBuildModelFromDefinition() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(loadPdslSourceWithModels());

		Map<String, Object> args = swigluFfnModelArgs();

		Model model = loader.buildModel(program, "swiglu_ffn_model",
				new TraversalPolicy(1, DIM), args);

		Assert.assertNotNull("Model should not be null", model);
		Assert.assertEquals("Model input size should match the layer's input size",
				DIM, model.getInputShape().getTotalSize());
		Assert.assertEquals("Model output size should match the layer's output size",
				DIM, model.getOutputShape().getTotalSize());
	}

	/**
	 * A {@code model} definition rejects an argument list that omits one of its declared
	 * parameters, rather than binding it to a stale or unrelated value from an enclosing
	 * scope.
	 */
	@Test(timeout = 60000)
	public void testBuildModelRejectsMissingArgument() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(loadPdslSourceWithModels());

		Map<String, Object> args = swigluFfnModelArgs();
		args.remove("epsilon");

		try {
			loader.buildModel(program, "swiglu_ffn_model", new TraversalPolicy(1, DIM), args);
			Assert.fail("buildModel() should reject a missing 'epsilon' argument");
		} catch (PdslParseException expected) {
			// expected
		}
	}

	/**
	 * Argument bindings for {@code swiglu_ffn_model}, matching the shapes
	 * {@link #testSwigluFfnLayer()} uses for the underlying layer.
	 */
	private Map<String, Object> swigluFfnModelArgs() {
		Map<String, Object> args = new HashMap<>();
		args.put("norm_weights", new PackedCollection(new TraversalPolicy(DIM)));
		args.put("w1", new PackedCollection(new TraversalPolicy(HIDDEN_DIM, DIM)));
		args.put("w2", new PackedCollection(new TraversalPolicy(DIM, HIDDEN_DIM)));
		args.put("w3", new PackedCollection(new TraversalPolicy(HIDDEN_DIM, DIM)));
		args.put("epsilon", EPSILON);
		return args;
	}

	/**
	 * {@link PdslLoader#readResource} returns the same source text that
	 * {@link PdslLoader#parseResource} parses, so callers can combine raw resource text (for
	 * example, concatenating a wrapper layer onto a production asset) before parsing it. The asset
	 * used here declares no imports, so {@link PdslLoader#parse(String)} — which parses raw text and
	 * does not resolve imports — yields exactly the definitions {@link PdslLoader#parseResource}
	 * does. ({@code test_layers.pdsl} is no longer suitable: it now imports {@code attention.pdsl},
	 * whose definitions {@code parseResource} resolves in but {@code parse} does not.)
	 */
	@Test(timeout = 60000)
	public void testReadResourceMatchesParseResource() {
		PdslLoader loader = new PdslLoader();
		String text = loader.readResource("/pdsl/attention.pdsl");
		PdslNode.Program fromText = loader.parse(text);
		PdslNode.Program fromResource = loader.parseResource("/pdsl/attention.pdsl");

		Assert.assertEquals("Definitions parsed from readResource() text should match parseResource()",
				fromResource.getDefinitions().size(), fromText.getDefinitions().size());
	}

	/**
	 * {@link PdslLoader#readResource} rejects a classpath path with no resource, the same way
	 * {@link PdslLoader#parseResource} does.
	 */
	@Test(timeout = 60000)
	public void testReadResourceRejectsMissingResource() {
		PdslLoader loader = new PdslLoader();
		try {
			loader.readResource("/pdsl/does_not_exist.pdsl");
			Assert.fail("readResource() should reject a missing classpath resource");
		} catch (IllegalStateException expected) {
			// expected
		}
	}

	/**
	 * {@link PdslLoader#parseResources} forms one program from several assets: the transformer
	 * asset together with the attention and feed-forward assets whose layers it calls holds every
	 * layer and state block of the three. Because {@code transformer.pdsl} now imports the other
	 * two, they are named both explicitly in this call and by that import, yet each resource's
	 * definitions appear exactly once — the resources are deduped, not the definitions.
	 */
	@Test(timeout = 60000)
	public void testParseResourcesCombinesAssets() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResources(
				"/pdsl/attention.pdsl", "/pdsl/feed_forward.pdsl", "/pdsl/transformer.pdsl");

		int ownDefinitions = loader.parse(loader.readResource("/pdsl/attention.pdsl")).getDefinitions().size()
				+ loader.parse(loader.readResource("/pdsl/feed_forward.pdsl")).getDefinitions().size()
				+ loader.parse(loader.readResource("/pdsl/transformer.pdsl")).getDefinitions().size();
		Assert.assertEquals(ownDefinitions, program.getDefinitions().size());

		PdslInterpreter interpreter = new PdslInterpreter(program);
		for (String layer : new String[] { "attention", "attention_qk_norm", "attention_mra", "swiglu_ffn",
				"transformer", "transformer_qk_norm", "transformer_mra" }) {
			Assert.assertTrue("combined program should define '" + layer + "'",
					interpreter.getLayerNames().contains(layer));
		}
		PdslNode.LayerDef attention = program.getDefinitions().stream()
				.filter(def -> def instanceof PdslNode.LayerDef && "attention".equals(def.getName()))
				.map(def -> (PdslNode.LayerDef) def)
				.findFirst().orElseThrow();
		Assert.assertTrue("attention should take its KV cache as parameters",
				attention.getParameters().stream().map(PdslNode.Parameter::getName)
						.collect(Collectors.toList())
						.containsAll(List.of("key_cache", "value_cache")));
	}

	/**
	 * {@link PdslLoader#parseResource} parses a classpath resource once and reuses the result, so
	 * a model that builds one layer per call does not re-parse its assets. Every call for the same
	 * path returns the same {@link PdslNode.Program}, even from a fresh loader (each per-layer
	 * {@code attentionLayer}/{@code transformerLayer} call constructs its own {@link PdslLoader}),
	 * and different paths are cached independently.
	 */
	@Test(timeout = 60000)
	public void testParseResourceIsCached() {
		PdslNode.Program first = new PdslLoader().parseResource("/pdsl/attention.pdsl");
		PdslNode.Program again = new PdslLoader().parseResource("/pdsl/attention.pdsl");
		Assert.assertSame("parseResource() should reuse the parsed program for the same resource",
				first, again);

		PdslNode.Program other = new PdslLoader().parseResource("/pdsl/feed_forward.pdsl");
		Assert.assertNotSame("different resources must parse to different programs", first, other);
	}

	/**
	 * A merged program is cached the same way whichever entry point asks for it: an asset that
	 * imports others ({@code transformer.pdsl}) requested through {@link PdslLoader#parseResource}
	 * or through {@link PdslLoader#parseResources} with that one root yields one shared instance,
	 * and repeating a multi-root {@link PdslLoader#parseResources} request does not merge again. The
	 * same holds for an asset that imports nothing ({@code attention.pdsl}).
	 */
	@Test(timeout = 60000)
	public void testMergedProgramIsCachedForEveryEntryPoint() {
		PdslNode.Program single = new PdslLoader().parseResource("/pdsl/transformer.pdsl");
		Assert.assertFalse("transformer.pdsl should import other assets",
				new PdslLoader().parse(new PdslLoader().readResource("/pdsl/transformer.pdsl")).getImports().isEmpty());
		Assert.assertSame("parseResource() should reuse the merged program",
				single, new PdslLoader().parseResource("/pdsl/transformer.pdsl"));
		Assert.assertSame("parseResources() of the same root should share the merged program",
				single, new PdslLoader().parseResources("/pdsl/transformer.pdsl"));

		Assert.assertSame("an asset without imports should have one program too",
				new PdslLoader().parseResource("/pdsl/attention.pdsl"),
				new PdslLoader().parseResources("/pdsl/attention.pdsl"));

		PdslNode.Program combined = new PdslLoader().parseResources("/pdsl/attention.pdsl", "/pdsl/feed_forward.pdsl");
		Assert.assertSame("parseResources() should reuse the merged program for the same roots",
				combined, new PdslLoader().parseResources("/pdsl/attention.pdsl", "/pdsl/feed_forward.pdsl"));
		Assert.assertSame("naming a root again should not change the merged program", combined,
				new PdslLoader().parseResources("/pdsl/attention.pdsl", "/pdsl/feed_forward.pdsl", "/pdsl/attention.pdsl"));
		Assert.assertNotSame("different roots must merge to different programs",
				combined, new PdslLoader().parseResources("/pdsl/attention.pdsl", "/pdsl/transformer.pdsl"));
	}

	/**
	 * The roots of {@link PdslLoader#parseResources} are merged in the order they are named, whatever
	 * their alphabetical order or the order an earlier request named them in. {@code data} blocks are
	 * evaluated in definition order, so the block of {@code derived_data.pdsl}, which reads an entry of
	 * the block of {@code source_data.pdsl}, resolves only when {@code source_data.pdsl} is named first.
	 */
	@Test(timeout = 60000)
	public void testRootsAreMergedInTheOrderNamed() {
		String source = "/pdsl/imports/source_data.pdsl";
		String derived = "/pdsl/imports/derived_data.pdsl";
		Map<String, Object> args = new HashMap<>();
		args.put("source_weights", new PackedCollection(shape(32)).fill(1.0));
		args.put("derived_size", 4);

		PdslLoader loader = new PdslLoader();
		PdslNode.Program reversed = loader.parseResources(derived, source);
		Assert.assertThrows(PdslParseException.class,
				() -> loader.buildLayer(reversed, "derived_layer", shape(1, 4), args));

		PdslNode.Program ordered = loader.parseResources(source, derived);
		Assert.assertEquals("source_data", ordered.getDefinitions().get(0).getName());
		Assert.assertNotNull(loader.buildLayer(ordered, "derived_layer", shape(1, 4), args));
	}

	/**
	 * The parsed program returned by {@link PdslLoader#parseResource} exposes an unmodifiable
	 * definition list, so a caller cannot corrupt the shared cached instance for every later load.
	 * A structural edit through {@link PdslNode.Program#getDefinitions()} must fail, and the cached
	 * program's definition count must be unchanged afterward.
	 */
	@Test(timeout = 60000)
	public void testCachedProgramDefinitionsAreUnmodifiable() {
		PdslNode.Program program = new PdslLoader().parseResource("/pdsl/attention.pdsl");
		int before = program.getDefinitions().size();
		Assert.assertTrue("attention.pdsl should define at least one layer", before > 0);

		try {
			program.getDefinitions().clear();
			Assert.fail("getDefinitions() must return an unmodifiable list");
		} catch (UnsupportedOperationException expected) {
			// expected — the shared AST cannot be structurally altered
		}

		PdslNode.Program again = new PdslLoader().parseResource("/pdsl/attention.pdsl");
		Assert.assertEquals("cached program must be unchanged after an attempted mutation",
				before, again.getDefinitions().size());
	}

	/**
	 * {@link PdslLoader#parseResources} rejects assets that define the same layer, since only one
	 * of the two definitions could ever be reached: {@code test_layers.pdsl} carries its own copy
	 * of {@code swiglu_ffn}.
	 */
	@Test(timeout = 60000)
	public void testParseResourcesRejectsDuplicateDefinitions() {
		PdslLoader loader = new PdslLoader();
		try {
			loader.parseResources("/pdsl/feed_forward.pdsl", "/pdsl/test_layers.pdsl");
			Assert.fail("parseResources() should reject a layer defined by two resources");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("'swiglu_ffn'"));
		}
	}

	/**
	 * A single {@code import} brings the imported file's definitions into the resolved program,
	 * so a layer of the importing file can call a layer of the imported file and both are built
	 * from a single {@link PdslLoader#parseResource} of the importing file.
	 */
	@Test(timeout = 60000)
	public void testImportBringsInDefinitions() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource("/pdsl/imports/single.pdsl");

		PdslInterpreter interpreter = new PdslInterpreter(program);
		Assert.assertTrue("imported leaf_identity should be in scope",
				interpreter.getLayerNames().contains("leaf_identity"));
		Assert.assertTrue("single_wrap should be defined",
				interpreter.getLayerNames().contains("single_wrap"));

		Block block = loader.buildLayer(program, "single_wrap",
				new TraversalPolicy(1, 4), new HashMap<>());
		Assert.assertNotNull("single_wrap should build from the imported layer", block);
	}

	/**
	 * Imports are resolved transitively: importing an asset that itself imports another pulls the
	 * whole chain into one program, so {@code chain_top.pdsl} (imports {@code single.pdsl}, which
	 * imports {@code leaf.pdsl}) yields all three layers from one {@link PdslLoader#parseResource}.
	 */
	@Test(timeout = 60000)
	public void testTransitiveImportChain() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource("/pdsl/imports/chain_top.pdsl");

		PdslInterpreter interpreter = new PdslInterpreter(program);
		for (String layer : new String[] { "leaf_identity", "single_wrap", "chain_top_wrap" }) {
			Assert.assertTrue("transitive chain should define '" + layer + "'",
					interpreter.getLayerNames().contains(layer));
		}
	}

	/**
	 * A diamond of imports — {@code diamond_top.pdsl} imports {@code single.pdsl} and
	 * {@code diamond_other.pdsl}, both of which import {@code leaf.pdsl} — resolves the shared
	 * {@code leaf.pdsl} exactly once and succeeds, rather than reporting {@code leaf_identity}
	 * as a duplicate. Exactly four distinct layers result.
	 */
	@Test(timeout = 60000)
	public void testDiamondImportResolvesOnce() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource("/pdsl/imports/diamond_top.pdsl");

		Assert.assertEquals("shared leaf.pdsl must be merged once, giving four distinct layers",
				4, program.getDefinitions().size());

		PdslInterpreter interpreter = new PdslInterpreter(program);
		for (String layer : new String[] { "leaf_identity", "single_wrap", "diamond_other_wrap",
				"diamond_top_wrap" }) {
			Assert.assertTrue("diamond should define '" + layer + "'",
					interpreter.getLayerNames().contains(layer));
		}
	}

	/**
	 * A diamond whose two branches reach the same leaf resource through different spellings of its
	 * path — {@code alias_diamond.pdsl} imports {@code single.pdsl} (which imports the canonical
	 * {@code /pdsl/imports/leaf.pdsl}) and imports the same file through a {@code ../imports} alias —
	 * resolves the leaf exactly once. Path normalization makes the two spellings one resource key,
	 * so {@code leaf_identity} is not reported as a duplicate and exactly three layers result.
	 */
	@Test(timeout = 60000)
	public void testAliasedImportPathsDedupToOneResource() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource("/pdsl/imports/alias_diamond.pdsl");

		Assert.assertEquals("aliased leaf.pdsl must be merged once, giving three distinct layers",
				3, program.getDefinitions().size());

		PdslInterpreter interpreter = new PdslInterpreter(program);
		for (String layer : new String[] { "leaf_identity", "single_wrap", "alias_diamond_wrap" }) {
			Assert.assertTrue("aliased diamond should define '" + layer + "'",
					interpreter.getLayerNames().contains(layer));
		}
	}

	/**
	 * An import cycle is rejected with a {@link PdslParseException} that names the cycle, mirroring
	 * the interpreter's rejection of a layer that calls itself.
	 */
	@Test(timeout = 60000)
	public void testImportCycleRejected() {
		PdslLoader loader = new PdslLoader();
		try {
			loader.parseResource("/pdsl/imports/cycle_x.pdsl");
			Assert.fail("parseResource() should reject an import cycle");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(),
					expected.getMessage().contains("/pdsl/imports/cycle_x.pdsl -> "
							+ "/pdsl/imports/cycle_y.pdsl -> /pdsl/imports/cycle_x.pdsl"));
		}
	}

	/**
	 * When two distinct resources define the same layer name — {@code dup_child.pdsl} imports
	 * {@code leaf.pdsl} and then redefines its {@code leaf_identity} layer — resolution rejects it
	 * as a duplicate definition, since only one of the two could ever be reached.
	 */
	@Test(timeout = 60000)
	public void testImportDuplicateDefinitionRejected() {
		PdslLoader loader = new PdslLoader();
		try {
			loader.parseResource("/pdsl/imports/dup_child.pdsl");
			Assert.fail("parseResource() should reject a layer defined by an import and the importer");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(),
					expected.getMessage().contains("'leaf_identity'"));
			Assert.assertTrue(expected.getMessage(),
					expected.getMessage().contains("is defined more than once"));
		}
	}

	/**
	 * An {@code import} of a resource that is not on the classpath fails clearly, naming the
	 * missing resource, the same way {@link PdslLoader#parseResource} does for a missing root.
	 */
	@Test(timeout = 60000)
	public void testMissingImportFailsClearly() {
		PdslLoader loader = new PdslLoader();
		try {
			loader.parseResource("/pdsl/imports/missing_import.pdsl");
			Assert.fail("parseResource() should reject an import of a missing resource");
		} catch (IllegalStateException expected) {
			Assert.assertTrue(expected.getMessage(),
					expected.getMessage().contains("/pdsl/imports/does_not_exist.pdsl"));
		}
	}

	/**
	 * Every spelling of a resource path that differs only in empty, {@code .} or {@code ..}
	 * segments — including a {@code ..} that would climb above the classpath root — resolves to
	 * the one cached program of the canonical path, so {@link PdslLoader#parseResource} parses the
	 * resource once and returns the same instance for each alias.
	 */
	@Test(timeout = 60000)
	public void testResourcePathAliasesShareOneCachedProgram() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program canonical = loader.parseResource("/pdsl/imports/leaf.pdsl");
		for (String alias : new String[] { "/pdsl/imports/./leaf.pdsl", "//pdsl//imports/leaf.pdsl",
				"/pdsl/other/../imports/leaf.pdsl", "/../pdsl/imports/leaf.pdsl" }) {
			Assert.assertSame("'" + alias + "' should resolve to the canonical resource",
					canonical, loader.parseResource(alias));
		}
	}

	/**
	 * An {@code import} must name an absolute classpath resource. A relative path would be
	 * resolved against the loader's package rather than the importing file, so the parser rejects
	 * it with the position of the offending import instead of failing later as a missing resource.
	 */
	@Test(timeout = 60000)
	public void testRelativeImportRejected() {
		PdslLoader loader = new PdslLoader();
		try {
			loader.parse("import \"imports/leaf.pdsl\"\nlayer f() -> [1, 4] { identity() }");
			Assert.fail("parse() should reject a relative import path");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(),
					expected.getMessage().contains("'imports/leaf.pdsl'"));
			Assert.assertTrue(expected.getMessage(),
					expected.getMessage().contains("absolute classpath resource"));
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("at line " + 1 + ","));
		}
	}

	/**
	 * Imports come before every definition. An {@code import} after a definition is rejected
	 * with a message saying so and the line of the misplaced import, while imports at the top of
	 * a program parse into {@link PdslNode.Program#getImports()} in source order.
	 */
	@Test(timeout = 60000)
	public void testImportPlacement() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse("import \"/a.pdsl\"\nimport \"/b.pdsl\"\n"
				+ "layer f() -> [1, 4] { identity() }");
		Assert.assertEquals(2, program.getImports().size());
		Assert.assertEquals("/a.pdsl", program.getImports().get(0).getResource());
		Assert.assertEquals("/b.pdsl", program.getImports().get(1).getResource());
		Assert.assertEquals(1, program.getDefinitions().size());

		try {
			loader.parse("layer f() -> [1, 4] { identity() }\nimport \"/a.pdsl\"");
			Assert.fail("parse() should reject an import that follows a definition");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(),
					expected.getMessage().contains("Import statements must precede every definition"));
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("at line " + 2 + ","));
		}
	}

	/**
	 * Load the data-block PDSL test fixture from the classpath resource.
	 *
	 * @return the PDSL source text
	 */
	private String loadDataBlockSource() {
		return loadPdslResource("/pdsl/test_data_block.pdsl");
	}

	/**
	 * Load the PDSL test fixture from the classpath resource.
	 *
	 * <p>The fixture lives at {@code src/test/resources/pdsl/test_layers.pdsl}
	 * and uses hardcoded dimensions matching the {@link #DIM} constant used by
	 * these tests.  Keeping the source in a {@code .pdsl} file (rather than
	 * Java string literals) lets it be syntax-highlighted, validated
	 * independently, and avoids triggering the {@code check-pdsl-in-strings}
	 * build rule.
	 *
	 * @return the PDSL source text
	 */
	private String loadPdslSource() {
		return loadPdslResource("/pdsl/test_layers.pdsl");
	}

	/**
	 * Load {@link #loadPdslSource()} together with the {@code model} definitions
	 * in {@code test_model_definitions.pdsl}. Those definitions reference layers
	 * declared in {@code test_layers.pdsl} and so cannot be parsed on their own.
	 *
	 * @return the combined PDSL source text
	 */
	private String loadPdslSourceWithModels() {
		return loadPdslSource() + loadPdslResource("/pdsl/test_model_definitions.pdsl");
	}

	/**
	 * Load a PDSL test fixture from a classpath resource.
	 *
	 * @param path the classpath-relative resource path
	 * @return the PDSL source text
	 */
	private String loadPdslResource(String path) {
		try (InputStream is = getClass().getResourceAsStream(path)) {
			if (is == null) {
				throw new IllegalStateException("Test resource not found: " + path);
			}
			return new String(is.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new IllegalStateException("Failed to load PDSL test fixture: " + path, e);
		}
	}
}
