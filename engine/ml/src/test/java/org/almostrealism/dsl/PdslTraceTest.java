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
import io.almostrealism.relation.Graph;
import io.almostrealism.relation.Tree;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Tests the {@link PdslTrace} hook: that a traced load records every stage and links each built
 * block to the parse node that produced it, and — the non-invasiveness guarantee — that a traced
 * build produces exactly the blocks and shapes an untraced build does.
 *
 * <p>The fixtures are {@code feed_forward.pdsl}'s {@code swiglu_ffn} (the {@code product} and its
 * inline branches) and {@code trace_fixtures.pdsl} (a nested user-layer call, an inline-block
 * {@code let} and a {@code for} loop), which {@code swiglu_ffn} does not exercise.</p>
 */
public class PdslTraceTest extends TestSuiteBase {

	/** The bundled SwiGLU feed-forward asset. */
	private static final String FEED_FORWARD_ASSET = "/pdsl/feed_forward.pdsl";

	/** The trace-only fixtures asset. */
	private static final String TRACE_FIXTURES = "/pdsl/trace_fixtures.pdsl";

	/** Model dimension of the {@code swiglu_ffn} configuration under test. */
	private static final int DIM = 4;

	/** Hidden dimension of the {@code swiglu_ffn} configuration under test. */
	private static final int HIDDEN = 8;

	/** RMSNorm epsilon for the {@code swiglu_ffn} configuration under test. */
	private static final double EPSILON = 1e-5;

	/**
	 * A traced build of {@code swiglu_ffn} produces exactly the block structure and input/output
	 * shapes an untraced build does: the non-invasiveness guarantee.
	 */
	@Test(timeout = 120000)
	public void tracedBuildMatchesUntraced() {
		String source = new PdslLoader().readResource(FEED_FORWARD_ASSET);

		PdslLoader untracedLoader = new PdslLoader();
		Block untraced = untracedLoader.buildLayer(untracedLoader.parse(source), "swiglu_ffn",
				shape(1, DIM), swigluArgs());

		PdslLoader tracedLoader = new PdslLoader(interpreter -> { }, new PdslTrace());
		Block traced = tracedLoader.buildLayer(tracedLoader.parse(source), "swiglu_ffn",
				shape(1, DIM), swigluArgs());

		Assert.assertEquals("traced build must match untraced block structure",
				structure(untraced, 0), structure(traced, 0));
	}

	/**
	 * A traced build of {@code swiglu_ffn} records the source, token, parse, interpreted and built
	 * stages.
	 */
	@Test(timeout = 120000)
	public void allStagesPresent() {
		PdslTrace trace = traceSwiglu();

		Assert.assertEquals("one source document", 1, trace.getSource().size());
		Assert.assertFalse("tokens recorded", trace.getTokens().isEmpty());
		Assert.assertEquals("one parsed program", 1, trace.getParse().size());
		Assert.assertTrue("swiglu_ffn in sorted definitions",
				trace.getDefinitions().stream().anyMatch(d -> d.getName().equals("swiglu_ffn")
						&& d.getKind().equals("layer")));
		Assert.assertTrue("norm_weights binding recorded with shape",
				trace.getBindings().stream().anyMatch(b -> b.getName().equals("norm_weights")
						&& b.getShape() != null));
		Assert.assertEquals("three top-level built blocks", 3, trace.getBuilt().size());
	}

	/**
	 * Each built block of {@code swiglu_ffn} links to a parse node whose span lies within the layer
	 * definition, the built shapes equal the untraced shapes ({@code [1,DIM]} around a
	 * {@code [1,HIDDEN]} gated product), and the {@code product}'s inline branches nest beneath it
	 * with spans inside the product statement.
	 */
	@Test(timeout = 120000)
	public void builtBlocksLinkToParseSpans() {
		PdslTrace trace = traceSwiglu();
		List<PdslTrace.BlockRecord> built = trace.getBuilt();

		PdslNode.Definition swiglu = trace.getParse().get(0).getDefinitions().stream()
				.filter(d -> d.getName().equals("swiglu_ffn")).findFirst().orElseThrow();

		for (PdslTrace.BlockRecord record : built) {
			assertSpanWithin(swiglu, record.getNode());
		}

		PdslTrace.BlockRecord rmsnorm = built.get(0);
		Assert.assertEquals("rmsnorm label", "rmsnorm", rmsnorm.getLabel());
		assertShape(shape(1, DIM), rmsnorm.getOutputShape());

		PdslTrace.BlockRecord product = built.get(1);
		Assert.assertEquals("product output shape at the gated hidden dimension",
				HIDDEN, product.getOutputShape().length(product.getOutputShape().getDimensions() - 1));
		Assert.assertFalse("product nests its inline-branch blocks", product.getChildren().isEmpty());
		for (PdslTrace.BlockRecord child : product.getChildren()) {
			assertSpanWithin(product.getNode(), child.getNode());
		}
		Assert.assertTrue("product nests a dense gate projection",
				product.getChildren().stream().anyMatch(c -> c.getLabel().equals("dense")));

		PdslTrace.BlockRecord down = built.get(2);
		Assert.assertEquals("down projection label", "dense", down.getLabel());
		assertShape(shape(1, DIM), down.getOutputShape());
	}

	/**
	 * A traced load of {@code feed_forward.pdsl} as a classpath resource records the source, token
	 * and parse stages even when an earlier untraced load already cached the resource — the traced
	 * loader bypasses the parse cache.
	 */
	@Test(timeout = 120000)
	public void cacheBypassStillRecords() {
		PdslLoader warm = new PdslLoader();
		warm.buildLayer(warm.parseResource(FEED_FORWARD_ASSET), "swiglu_ffn", shape(1, DIM), swigluArgs());

		PdslTrace trace = new PdslTrace();
		PdslLoader traced = new PdslLoader(interpreter -> { }, trace);
		traced.buildLayer(traced.parseResource(FEED_FORWARD_ASSET), "swiglu_ffn", shape(1, DIM), swigluArgs());

		Assert.assertEquals("source recorded on a cache-warm resource", 1, trace.getSource().size());
		Assert.assertEquals(FEED_FORWARD_ASSET, trace.getSource().get(0).getLabel());
		Assert.assertFalse("tokens recorded on a cache-warm resource", trace.getTokens().isEmpty());
		Assert.assertEquals("parse recorded on a cache-warm resource", 1, trace.getParse().size());
	}

	/**
	 * A layer that calls another PDSL layer nests the callee's blocks beneath the calling statement,
	 * with the callee's block spans inside the callee's definition rather than the call site.
	 */
	@Test(timeout = 120000)
	public void nestedUserLayerNestsUnderCall() {
		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		Map<String, Object> args = new HashMap<>();
		args.put("w", zeros(DIM, DIM));
		loader.buildLayer(loader.parseResource(TRACE_FIXTURES), "caller", shape(1, DIM), args);

		PdslNode.Definition innerProj = trace.getParse().get(0).getDefinitions().stream()
				.filter(d -> d.getName().equals("inner_proj")).findFirst().orElseThrow();

		PdslTrace.BlockRecord call = trace.getBuilt().get(0);
		Assert.assertEquals("inner_proj call records a block", "inner_proj", call.getLabel());
		Assert.assertFalse("callee's blocks nest under the calling statement", call.getChildren().isEmpty());
		for (PdslTrace.BlockRecord child : call.getChildren()) {
			assertSpanWithin(innerProj, child.getNode());
		}
	}

	/**
	 * An inline-block {@code let} records the branch it appends, and a {@code for} loop records one
	 * child block per iteration beneath the loop statement.
	 */
	@Test(timeout = 120000)
	public void inlineLetAndForRecorded() {
		Map<String, Object> args = new HashMap<>();
		args.put("w", zeros(DIM, DIM));

		PdslTrace letTrace = new PdslTrace();
		PdslLoader letLoader = new PdslLoader(interpreter -> { }, letTrace);
		letLoader.buildLayer(letLoader.parseResource(TRACE_FIXTURES), "with_let", shape(1, DIM), args);
		Assert.assertTrue("inline-block let appends a recorded block",
				letTrace.getBuilt().stream().anyMatch(r -> r.getNode() instanceof PdslNode.LetStatement));

		PdslTrace forTrace = new PdslTrace();
		PdslLoader forLoader = new PdslLoader(interpreter -> { }, forTrace);
		forLoader.buildLayer(forLoader.parseResource(TRACE_FIXTURES), "looped", shape(1, DIM), args);
		PdslTrace.BlockRecord loop = forTrace.getBuilt().stream()
				.filter(r -> r.getNode() instanceof PdslNode.ForStatement).findFirst().orElseThrow();
		Assert.assertEquals("for loop records one child per iteration", 2, loop.getChildren().size());
		for (PdslTrace.BlockRecord child : loop.getChildren()) {
			assertSpanWithin(loop.getNode(), child.getNode());
		}
	}

	/**
	 * Each top-level built record of {@code swiglu_ffn}, held as a {@code Tree<BlockRecord>}, is a
	 * tree in the {@code base/relation} sense: {@link Tree#children()} streams the record and every
	 * record built within it in build pre-order, {@link Tree#countNodes()} counts the same records,
	 * {@link Graph#neighbors} of each record is its child list, and the {@code product}, whose
	 * inline branches nest beneath it, is deeper than a single level.
	 */
	@Test(timeout = 120000)
	public void builtRecordsAreTrees() {
		PdslTrace trace = traceSwiglu();
		List<Tree<PdslTrace.BlockRecord>> roots = new ArrayList<>(trace.getBuilt());

		int total = 0;
		for (PdslTrace.BlockRecord root : trace.getBuilt()) {
			Tree<PdslTrace.BlockRecord> tree = root;
			Graph<PdslTrace.BlockRecord> graph = root;
			List<PdslTrace.BlockRecord> preOrder = new ArrayList<>();
			appendPreOrder(root, preOrder);

			List<PdslTrace.BlockRecord> streamed = tree.children().collect(Collectors.toList());
			Assert.assertSame("the subtree stream starts at the root", tree, streamed.get(0));
			Assert.assertEquals("the subtree stream is the build pre-order", preOrder, streamed);
			Assert.assertEquals("countNodes counts every record of the build", preOrder.size(), tree.countNodes());
			for (PdslTrace.BlockRecord record : streamed) {
				Assert.assertEquals("the neighbors of " + record.getLabel() + " are its children",
						record.getChildren(), new ArrayList<>(graph.neighbors(record)));
			}
			total += tree.countNodes();
		}

		Tree<PdslTrace.BlockRecord> product = roots.get(1);
		Assert.assertTrue("the product nests its inline branches beneath it", product.treeDepth() >= 2);
		Assert.assertTrue("the nested records are counted beyond the three roots", total > roots.size());
	}

	/**
	 * Appends {@code record} and then, recursively, each of its children in order.
	 *
	 * @param record the subtree root
	 * @param target the list to append to
	 */
	private static void appendPreOrder(PdslTrace.BlockRecord record, List<PdslTrace.BlockRecord> target) {
		target.add(record);
		for (PdslTrace.BlockRecord child : record.getChildren()) {
			appendPreOrder(child, target);
		}
	}

	/**
	 * A statement that appends several blocks is described as a whole: a {@code for} loop whose body
	 * widens {@code [1,DIM]} to {@code [1,HIDDEN]} and narrows back records the loop's input shape
	 * from its first appended block ({@code [1,DIM]}), not from its last ({@code [1,HIDDEN]}), and
	 * its output shape and representative block from its last.
	 */
	@Test(timeout = 120000)
	public void multiBlockStatementShapesSpanFirstToLast() {
		Map<String, Object> args = new HashMap<>();
		args.put("w_up", zeros(HIDDEN, DIM));
		args.put("w_down", zeros(DIM, HIDDEN));

		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		Block built = loader.buildLayer(loader.parseResource(TRACE_FIXTURES), "looped_projection",
				shape(1, DIM), args);

		Assert.assertEquals("one top-level record for the loop", 1, trace.getBuilt().size());
		PdslTrace.BlockRecord loop = trace.getBuilt().get(0);
		Assert.assertTrue("record belongs to the for statement", loop.getNode() instanceof PdslNode.ForStatement);
		Assert.assertEquals("one child per body statement", 2, loop.getChildren().size());

		assertShape(shape(1, DIM), loop.getInputShape());
		assertShape(shape(1, DIM), loop.getOutputShape());
		assertShape(shape(1, HIDDEN), loop.getChildren().get(0).getOutputShape());
		assertShape(shape(1, HIDDEN), loop.getChildren().get(1).getInputShape());

		List<Block> blocks = ((SequentialBlock) built).getBlocks();
		Assert.assertSame("representative block is the last block the loop appended",
				blocks.get(blocks.size() - 1), loop.getBlock());
	}

	/**
	 * A3: the parse stage recurses past definitions into statements and expressions. The
	 * {@code product} statement is {@code parse/swiglu_ffn/1}, a {@code ProductStatement} whose span
	 * equals the built {@code block/1}'s node span, with its two inline-block branches as children.
	 */
	@Test(timeout = 120000)
	public void parseStageRecursesToStatements() {
		Map<String, Object> payload = traceSwiglu().toPayload();

		Map<String, Object> product = findItem(items(stage(payload, "parse")), "parse/swiglu_ffn/1");
		Assert.assertNotNull("product statement parse item present", product);
		Assert.assertEquals("ProductStatement", product.get("kind"));

		Map<String, Object> block1 = findItem(items(stage(payload, "built")), "block/1");
		Assert.assertEquals("product parse span equals block/1 node span",
				block1.get("node"), product.get("span"));

		long inlineBlocks = children(product).stream()
				.filter(child -> "InlineBlock".equals(child.get("kind"))).count();
		Assert.assertEquals("product has two inline-block children", 2, inlineBlocks);
	}

	/**
	 * A definition with no statement body still exposes its expressions in the parse stage: the
	 * {@code sliced_weights} data block lists its three parameters under their {@code param/} ids and
	 * its two {@code range(...)} derivations as {@code expr/} children whose own expression trees are
	 * recorded beneath them.
	 */
	@Test(timeout = 120000)
	public void dataDefinitionParseItemCarriesDerivations() {
		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		loader.parse(loader.readResource("/pdsl/test_data_block.pdsl"));
		Map<String, Object> payload = trace.toPayload();

		Map<String, Object> data = findItem(items(stage(payload, "parse")), "parse/sliced_weights");
		Assert.assertNotNull("data definition parse item present", data);
		for (String param : List.of("stacked", "in_dim", "hid_dim")) {
			Assert.assertNotNull("parameter " + param + " present",
					findItem(children(data), "parse/sliced_weights/param/" + param));
		}
		for (String derivation : List.of("parse/sliced_weights/expr/0", "parse/sliced_weights/expr/1")) {
			Map<String, Object> item = findItem(children(data), derivation);
			Assert.assertNotNull("derivation " + derivation + " present", item);
			Assert.assertFalse("derivation " + derivation + " records its expression tree",
					children(item).isEmpty());
		}
	}

	/**
	 * A4: interpreted definitions carry source spans and the payload reports a single document for an
	 * import-free load.
	 */
	@Test(timeout = 120000)
	public void interpretedDefinitionsCarrySpansAndDocumentCount() {
		Map<String, Object> payload = traceSwiglu().toPayload();
		Assert.assertEquals("single document", 1, ((Number) payload.get("documentCount")).intValue());

		boolean sawDefinitionSpan = false;
		for (Map<String, Object> item : items(stage(payload, "interpreted"))) {
			if (((String) item.get("id")).startsWith("def/")) {
				Assert.assertTrue("interpreted definition " + item.get("id") + " carries a span",
						item.containsKey("span"));
				sawDefinitionSpan = true;
			}
		}
		Assert.assertTrue("at least one interpreted definition present", sawDefinitionSpan);
	}

	/**
	 * A traced load of an import-bearing resource records each document exactly once. The root is
	 * parsed first to read its imports and again while merging; because a traced loader bypasses the
	 * shared parse cache, that second parse would otherwise record the root's source, tokens and parse
	 * tree a second time — inflating {@code documentCount} and emitting duplicate parse ids that
	 * collide in the envelope. The per-run parse memoization keeps each resource recorded once.
	 */
	@Test(timeout = 120000)
	public void tracedImportRecordsEachDocumentOnce() {
		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		loader.parseResource("/pdsl/imports/single.pdsl");

		Assert.assertEquals("root not double-recorded: one source document per imported resource",
				2, trace.getSource().size());
		Assert.assertEquals("one parsed program per imported resource", 2, trace.getParse().size());

		Map<String, Object> payload = trace.toPayload();
		Assert.assertEquals("documentCount counts each resource once",
				2, ((Number) payload.get("documentCount")).intValue());

		List<String> topLevelIds = new ArrayList<>();
		for (Map<String, Object> item : items(stage(payload, "parse"))) {
			topLevelIds.add((String) item.get("id"));
		}
		Assert.assertEquals("single_wrap definition appears once in the parse stage",
				1, topLevelIds.stream().filter("parse/single_wrap"::equals).count());
		Assert.assertEquals("no duplicate top-level parse ids",
				topLevelIds.size(), new HashSet<>(topLevelIds).size());
	}

	/** Returns the payload stage with the given id. */
	private static Map<String, Object> stage(Map<String, Object> payload, String id) {
		for (Object stageObj : (List<Object>) payload.get("stages")) {
			Map<String, Object> stage = (Map<String, Object>) stageObj;
			if (id.equals(stage.get("id"))) return stage;
		}
		throw new AssertionError("no stage " + id);
	}

	/** Returns a stage's top-level items. */
	private static List<Map<String, Object>> items(Map<String, Object> stage) {
		List<Map<String, Object>> result = new ArrayList<>();
		for (Object itemObj : (List<Object>) stage.getOrDefault("items", List.of())) {
			result.add((Map<String, Object>) itemObj);
		}
		return result;
	}

	/** Returns an item's child items, or an empty list. */
	private static List<Map<String, Object>> children(Map<String, Object> item) {
		List<Map<String, Object>> result = new ArrayList<>();
		for (Object childObj : (List<Object>) item.getOrDefault("children", List.of())) {
			result.add((Map<String, Object>) childObj);
		}
		return result;
	}

	/** Finds the item with {@code id} among {@code items} or their descendants. */
	private static Map<String, Object> findItem(List<Map<String, Object>> items, String id) {
		for (Map<String, Object> item : items) {
			if (id.equals(item.get("id"))) return item;
			Map<String, Object> found = findItem(children(item), id);
			if (found != null) return found;
		}
		return null;
	}

	/**
	 * Outside any statement, {@link PdslTrace#recordCount()} counts the top-level built records and
	 * {@link PdslTrace#discardRecordsSince(int)} drops exactly the records after the mark, keeping
	 * the earlier ones; a mark at or past the end, or a repeated discard, changes nothing.
	 */
	@Test(timeout = 120000)
	public void discardRecordsSinceTopLevel() {
		PdslTrace trace = traceSwiglu();
		List<PdslTrace.BlockRecord> before = new ArrayList<>(trace.getBuilt());
		Assert.assertEquals("record count is the top-level built count", 3, trace.recordCount());

		trace.discardRecordsSince(3);
		trace.discardRecordsSince(10);
		Assert.assertEquals("a mark at or past the end discards nothing", 3, trace.recordCount());

		trace.discardRecordsSince(1);
		Assert.assertEquals("records after the mark are discarded", 1, trace.getBuilt().size());
		Assert.assertSame("the record before the mark is kept", before.get(0), trace.getBuilt().get(0));

		trace.discardRecordsSince(1);
		Assert.assertEquals("a repeated discard changes nothing", 1, trace.recordCount());

		trace.discardRecordsSince(0);
		Assert.assertTrue("a zero mark discards every record", trace.getBuilt().isEmpty());
	}

	/**
	 * Inside a statement, {@link PdslTrace#recordCount()} and
	 * {@link PdslTrace#discardRecordsSince(int)} act on that statement's child records, not on the
	 * top-level built stage: discarding an abandoned nested record leaves the statement with nothing
	 * to report, so it adds no record, and the top-level records are untouched.
	 */
	@Test(timeout = 120000)
	public void discardRecordsSinceWithinStatement() {
		PdslTrace trace = traceSwiglu();
		PdslNode.Statement statement = trace.getBuilt().get(0).getNode();

		trace.enterStatement();
		int mark = trace.recordCount();
		Assert.assertEquals("a new statement starts with no child records", 0, mark);

		trace.enterStatement();
		trace.recordWeight(shape(DIM));
		trace.exitStatement(statement, List.of());
		Assert.assertEquals("the nested statement is a child record", 1, trace.recordCount());
		Assert.assertEquals("the top level is unaffected while a statement is open",
				3, trace.getBuilt().size());

		trace.discardRecordsSince(mark);
		Assert.assertEquals("the abandoned child record is discarded", 0, trace.recordCount());
		Assert.assertEquals("discarding inside a statement leaves the top level intact",
				3, trace.getBuilt().size());

		trace.exitStatement(statement, List.of());
		Assert.assertFalse("no statement remains open", trace.inStatement());
		Assert.assertEquals("a statement left with nothing to report adds no record",
				3, trace.getBuilt().size());
	}

	/**
	 * The outline of {@code swiglu_ffn} lists its three statements in build order with their source
	 * text, shapes and lines, and nests the {@code product}'s records beneath it under one heading
	 * per inline block, placed by the block whose span {@link PdslNode#encloses encloses} them.
	 */
	@Test(timeout = 120000)
	public void outlineListsBuiltStatementsInOrder() {
		PdslTrace trace = traceSwiglu();
		List<String> outline = trace.outline();
		String text = String.join("\n", outline);

		Assert.assertTrue(text, outline.get(0).startsWith("1. rmsnorm(norm_weights, epsilon)  [1, 4] -> [1, 4]"));
		int start = trace.getBuilt().get(0).getNode().getLine();
		Assert.assertEquals("a span's line n is element n - 1", "rmsnorm(norm_weights, epsilon)",
				trace.getSource().get(0).getLines().get(start - 1).trim());
		Assert.assertTrue(text, outline.get(0).endsWith("(line " + start + ")"));
		Assert.assertTrue(text, outline.get(1).startsWith("2. product( ...  [1, 4] -> "));
		Assert.assertEquals(text, "  branch 1 of 2:", outline.get(2));
		Assert.assertTrue(text, outline.get(3).startsWith("    2.1.1. "));
		Assert.assertTrue(text, outline.contains("  branch 2 of 2:"));
		Assert.assertTrue(text, outline.stream().anyMatch(line -> line.startsWith("    2.2.1. ")));
		Assert.assertTrue(text, outline.get(outline.size() - 1).startsWith("3. dense(w2)  [1, " + HIDDEN + "] -> [1, " + DIM + "]"));

		PdslTrace.BlockRecord product = trace.getBuilt().get(1);
		List<PdslNode> arms = product.getNode().getChildren().stream()
				.filter(PdslNode.InlineBlock.class::isInstance).collect(Collectors.toList());
		Assert.assertEquals(2, arms.size());
		Assert.assertTrue(arms.get(0).encloses(product.getChildren().get(0).getNode()));
		Assert.assertFalse(arms.get(1).encloses(product.getChildren().get(0).getNode()));
		Assert.assertTrue(product.getNode().encloses(arms.get(1)));
		Assert.assertFalse(arms.get(1).encloses(product.getNode()));
	}

	/**
	 * A statement built several times at one level (a {@code for} body) is one outline line that
	 * says how many times, and the blocks of a called layer are nested beneath the call.
	 */
	@Test(timeout = 120000)
	public void outlineCountsRepeatsAndNestsCalls() {
		PdslTrace looped = traceFixture("looped");
		List<String> outline = looped.outline();
		String text = String.join("\n", outline);
		Assert.assertEquals(text, 3, outline.size());
		Assert.assertTrue(text, outline.get(0).startsWith("1. dense(w)  "));
		Assert.assertFalse("a statement built once has no count: " + text, outline.get(0).contains("built"));
		Assert.assertTrue(text, outline.get(1).startsWith("2. for i in 0..2 { ...  "));
		Assert.assertTrue(text, outline.get(2).startsWith("  2.1. relu()  "));
		Assert.assertTrue(text, outline.get(2).endsWith(", built 2 times)"));

		outline = traceFixture("caller").outline();
		text = String.join("\n", outline);
		Assert.assertEquals(text, 3, outline.size());
		Assert.assertTrue(text, outline.get(0).startsWith("1. inner_proj(w)  "));
		Assert.assertTrue(text, outline.get(1).startsWith("  1.1. dense(w)  "));
		Assert.assertTrue(text, outline.get(2).startsWith("2. relu()  "));
	}

	/**
	 * An outline with nothing built is empty; with no source document each statement is named by its
	 * label, and one that added no block shows no shapes. A record written outside every inline block
	 * of its parent is listed without a branch heading, before or after the records of a branch, and
	 * numbered after the branches, so that no two statements share a number.
	 */
	@Test(timeout = 120000)
	public void outlineWithoutSourceOrBranch() {
		Assert.assertEquals(List.of(), new PdslTrace().outline());

		List<PdslTrace.BlockRecord> built = traceSwiglu().getBuilt();
		PdslNode.Statement rmsnorm = built.get(0).getNode();
		PdslNode.Statement product = built.get(1).getNode();
		PdslNode.Statement projection = built.get(2).getNode();
		PdslNode.Statement gate = built.get(1).getChildren().get(0).getNode();

		PdslTrace trace = new PdslTrace();
		trace.enterStatement();
		for (PdslNode.Statement child : List.of(rmsnorm, gate, projection)) {
			trace.enterStatement();
			trace.recordWeight(shape(DIM));
			trace.exitStatement(child, List.of());
		}
		trace.exitStatement(product, List.of());

		Assert.assertEquals(List.of(
				"1. " + built.get(1).getLabel() + " ...  (line " + product.getLine() + ")",
				"  1.3. rmsnorm  (line " + rmsnorm.getLine() + ")",
				"  branch 1 of 2:",
				"    1.1.1. " + built.get(1).getChildren().get(0).getLabel() + "  (line " + gate.getLine() + ")",
				"  1.4. dense  (line " + projection.getLine() + ")"), trace.outline());
	}

	/** A node encloses what starts from its first position up to, but not at, the end of its span. */
	@Test(timeout = 120000)
	public void enclosesExcludesTheEndOfTheSpan() {
		PdslNode.Statement node = traceSwiglu().getBuilt().get(0).getNode();
		Assert.assertEquals("the statement is on one line", node.getLine(), node.getEndLine());

		Assert.assertTrue(node.encloses(node));
		Assert.assertTrue(node.encloses(nodeAt(node.getLine(), node.getEndColumn() - 1)));
		Assert.assertFalse("the end is just past the last character",
				node.encloses(nodeAt(node.getLine(), node.getEndColumn())));
		Assert.assertFalse(node.encloses(nodeAt(node.getLine(), node.getColumn() - 1)));
		Assert.assertFalse(node.encloses(nodeAt(node.getLine() - 1, node.getColumn() + 1)));
		Assert.assertFalse(node.encloses(nodeAt(node.getLine() + 1, node.getColumn() + 1)));
	}

	/**
	 * A statement of an imported document is quoted from that document, which its line names; a
	 * statement of the root document is quoted from the root.
	 */
	@Test(timeout = 120000)
	public void outlineQuotesImportedDocuments() {
		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		loader.buildLayer(loader.parseResource("/pdsl/imports/single.pdsl"), "single_wrap", shape(1, 4), Map.of());

		PdslTrace.BlockRecord call = trace.getBuilt().get(0);
		PdslNode.Statement imported = call.getChildren().get(0).getNode();
		Assert.assertEquals("leaf_identity()", trace.textOf(call.getNode()));
		Assert.assertEquals("identity()", trace.textOf(imported));

		List<String> outline = trace.outline();
		Assert.assertTrue(outline.toString(), outline.get(0).startsWith("1. leaf_identity()  "));
		Assert.assertTrue(outline.toString(),
				outline.get(0).endsWith("(line " + call.getNode().getLine() + ")"));
		Assert.assertTrue(outline.toString(), outline.get(1).startsWith("  1.1. identity()  "));
		Assert.assertTrue(outline.toString(), outline.get(1).endsWith(
				"(line " + imported.getLine() + " of /pdsl/imports/leaf.pdsl)"));
	}

	/**
	 * A node's text is exactly its span, over several lines and beside other code, with lines
	 * counted as the lexer counts them; a node of no recorded document has none.
	 */
	@Test(timeout = 120000)
	public void textOfIsTheNodesSpan() {
		String first = "layer a() -> [1, 4] {\r\n\tidentity() // \u2028 kept\r\n}";
		String second = "layer b() -> [1, 4] { identity() }";
		PdslTrace trace = new PdslTrace();
		PdslNode.Program program = new PdslLoader(interpreter -> { }, trace).parse(first + " " + second + "\n");

		Assert.assertEquals(first, trace.textOf(program.getLayer("a")));
		Assert.assertEquals(second, trace.textOf(program.getLayer("b")));
		Assert.assertNull(program.getLayer("c"));
		Assert.assertNull(trace.textOf(nodeAt(1, 1)));
	}

	/** A document's lines keep blank and trailing empty lines, and are empty with no text. */
	@Test(timeout = 120000)
	public void sourceDocumentLines() {
		PdslTrace trace = new PdslTrace();
		trace.recordSource("text", "a\n\nb\n");
		trace.recordSource("none", null);
		Assert.assertEquals(List.of("a", "", "b", ""), trace.getSource().get(0).getLines());
		Assert.assertEquals(List.of(), trace.getSource().get(1).getLines());
	}

	/** Returns a node at the given one-based position. */
	private static PdslNode nodeAt(int line, int column) {
		return new PdslNode.Import("/position", line, column);
	}

	/** Records a traced build of a {@code trace_fixtures.pdsl} layer taking one square weight. */
	private PdslTrace traceFixture(String layer) {
		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		loader.buildLayer(loader.parseResource(TRACE_FIXTURES), layer, shape(1, DIM),
				Map.of("w", zeros(DIM, DIM)));
		return trace;
	}

	/** Records a traced build of {@code swiglu_ffn} and returns the trace. */
	private PdslTrace traceSwiglu() {
		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		String source = loader.readResource(FEED_FORWARD_ASSET);
		loader.buildLayer(loader.parse(source), "swiglu_ffn", shape(1, DIM), swigluArgs());
		return trace;
	}

	/** Builds the {@code swiglu_ffn} argument map with zero-filled weights of the right shapes. */
	private Map<String, Object> swigluArgs() {
		Map<String, Object> args = new HashMap<>();
		args.put("norm_weights", zeros(DIM));
		args.put("w1", zeros(HIDDEN, DIM));
		args.put("w2", zeros(DIM, HIDDEN));
		args.put("w3", zeros(HIDDEN, DIM));
		args.put("epsilon", EPSILON);
		return args;
	}

	/** A zero-filled collection of the given shape. */
	private PackedCollection zeros(int... dims) {
		return new PackedCollection(shape(dims));
	}

	/** Asserts {@code inner}'s span lies within {@code outer}'s span. */
	private static void assertSpanWithin(PdslNode outer, PdslNode inner) {
		long outerStart = position(outer.getLine(), outer.getColumn());
		long outerEnd = position(outer.getEndLine(), outer.getEndColumn());
		long innerStart = position(inner.getLine(), inner.getColumn());
		long innerEnd = position(inner.getEndLine(), inner.getEndColumn());
		Assert.assertTrue("span [" + inner.getLine() + ":" + inner.getColumn() + "-"
						+ inner.getEndLine() + ":" + inner.getEndColumn() + "] must lie within ["
						+ outer.getLine() + ":" + outer.getColumn() + "-"
						+ outer.getEndLine() + ":" + outer.getEndColumn() + "]",
				outerStart <= innerStart && innerEnd <= outerEnd);
	}

	/** Packs a line and column into one comparable position. */
	private static long position(int line, int column) {
		return line * 1_000_000L + column;
	}

	/** Asserts two shapes have equal dimensions. */
	private static void assertShape(TraversalPolicy expected, TraversalPolicy actual) {
		Assert.assertNotNull(actual);
		Assert.assertEquals("dimensions", expected.getDimensions(), actual.getDimensions());
		for (int i = 0; i < expected.getDimensions(); i++) {
			Assert.assertEquals("axis " + i, expected.length(i), actual.length(i));
		}
	}

	/**
	 * Returns a canonical description of a block's structure: its class and shapes, with each child
	 * of a {@link SequentialBlock} on its own indented line. Two structurally identical blocks have
	 * equal descriptions, so comparing the descriptions compares the whole block trees.
	 *
	 * @param block the block to describe
	 * @param depth the current nesting depth, for indentation
	 * @return the canonical structure description
	 */
	private static String structure(Block block, int depth) {
		StringBuilder sb = new StringBuilder();
		sb.append("  ".repeat(depth))
				.append(block.getClass().getSimpleName())
				.append(" ").append(block.getInputShape())
				.append(" -> ").append(block.getOutputShape())
				.append("\n");
		if (block instanceof SequentialBlock) {
			for (Block child : ((SequentialBlock) block).getBlocks()) {
				sb.append(structure(child, depth + 1));
			}
		}
		return sb.toString();
	}
}
