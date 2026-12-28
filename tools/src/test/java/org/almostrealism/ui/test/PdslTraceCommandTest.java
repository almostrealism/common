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

package org.almostrealism.ui.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ui.PdslTraceCommand;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Runs {@link PdslTraceCommand} on one bundled layer ({@code feed_forward.pdsl}'s
 * {@code swiglu_ffn}) and one bundled model ({@code tiny_mlp.pdsl}) and checks that each emitted
 * {@code pdsl-trace} envelope has the structure the payload schema requires. No JSON Schema
 * validator is on the class path, so the required fields are checked with jackson, and the schema
 * file itself is checked to be valid JSON.
 */
public class PdslTraceCommandTest extends TestSuiteBase {

	/** Shared JSON mapper. */
	private static final ObjectMapper MAPPER = new ObjectMapper();

	/**
	 * The command traces the {@code swiglu_ffn} layer into a well-formed envelope: kind
	 * {@code pdsl-trace}, the required stages, built blocks that carry a node span and nested
	 * children, and no compiled stage for a layer.
	 */
	@Test(timeout = 120000)
	public void tracesBundledLayer() throws IOException {
		Map<String, Object> args = new HashMap<>();
		args.put("norm_weights", zeros(4));
		args.put("w1", zeros(8, 4));
		args.put("w2", zeros(4, 8));
		args.put("w3", zeros(8, 4));
		args.put("epsilon", 1e-5);

		Map<String, Object> envelope = PdslTraceCommand.trace(
				"/pdsl/feed_forward.pdsl", "swiglu_ffn", "layer", new TraversalPolicy(1, 4), args);

		JsonNode root = MAPPER.valueToTree(envelope);
		assertEnvelope(root);
		Assert.assertFalse("a layer trace has no compiled stage", hasStage(root, "compiled"));
		assertBuiltStage(root);
	}

	/**
	 * The command traces the {@code tiny_mlp} model into a well-formed envelope that includes the
	 * compiled stage, and writing it through {@link PdslTraceCommand#run} with a binding file
	 * produces a file that parses and validates the same way.
	 */
	@Test(timeout = 120000)
	public void tracesBundledModel() throws IOException {
		Map<String, Object> args = new HashMap<>();
		args.put("w1", zeros(8, 4));
		args.put("w2", zeros(4, 8));

		Map<String, Object> envelope = PdslTraceCommand.trace(
				"/pdsl/tiny_mlp.pdsl", "tiny_mlp", "model", new TraversalPolicy(1, 4), args);
		JsonNode root = MAPPER.valueToTree(envelope);
		assertEnvelope(root);
		Assert.assertTrue("a model trace includes the compiled stage", hasStage(root, "compiled"));
		assertCompiledSource(stage(root, "compiled"));

		Path bindings = Files.createTempFile("tiny_mlp_bindings", ".json");
		Path out = Files.createTempFile("pdsl-trace", ".json");
		Files.write(bindings, ("{\"w1\": {\"shape\": [8,4]}, \"w2\": {\"shape\": [4,8]}}")
				.getBytes(StandardCharsets.UTF_8));

		int code = PdslTraceCommand.run("--document", "/pdsl/tiny_mlp.pdsl",
				"--entry", "tiny_mlp", "--kind", "model", "--input", "1,4",
				"--bindings", bindings.toString(), "--out", out.toString());
		Assert.assertEquals("command succeeds", 0, code);

		JsonNode written = MAPPER.readTree(out.toFile());
		assertEnvelope(written);
		Assert.assertTrue("written model trace includes the compiled stage", hasStage(written, "compiled"));

		Files.deleteIfExists(bindings);
		Files.deleteIfExists(out);
	}

	/**
	 * An absolute path that names an existing file is read from disk, not mistaken for a classpath
	 * resource: the command traces a {@code .pdsl} written to an absolute temp-file path and labels
	 * the document by its file name.
	 */
	@Test(timeout = 120000)
	public void tracesAbsoluteFilePath() throws IOException {
		Path file = Files.createTempFile("feed_forward", ".pdsl");
		Files.write(file, new PdslLoader().readResource("/pdsl/feed_forward.pdsl")
				.getBytes(StandardCharsets.UTF_8));
		try {
			Assert.assertTrue("temp path is absolute", file.isAbsolute());

			Map<String, Object> args = new HashMap<>();
			args.put("norm_weights", zeros(4));
			args.put("w1", zeros(8, 4));
			args.put("w2", zeros(4, 8));
			args.put("w3", zeros(8, 4));
			args.put("epsilon", 1e-5);

			Map<String, Object> envelope = PdslTraceCommand.trace(
					file.toString(), "swiglu_ffn", "layer", new TraversalPolicy(1, 4), args);
			JsonNode root = MAPPER.valueToTree(envelope);
			assertEnvelope(root);
			Assert.assertEquals("document labelled by file name, not resource path",
					file.getFileName().toString(),
					root.path("payload").path("document").path("label").asText());
		} finally {
			Files.deleteIfExists(file);
		}
	}

	/**
	 * Rendering the compiled stage tolerates an operation whose recorded source carries no argument
	 * metadata. {@link OperationSource} permits {@code getArgumentKeys()}/{@code getArgumentNames()}
	 * to return {@code null} (a compilation recorded without arguments), and the renderer must then
	 * omit those fields rather than dereference them and fail with a {@link NullPointerException}.
	 */
	@Test(timeout = 60000)
	public void compiledStageToleratesMissingArgumentMetadata() {
		OperationMetadata metadata = new OperationMetadata("kernel_op", "kernel_op");
		OperationProfileNode root = new OperationProfileNode("root");
		root.recordCompilation(metadata, null, "void kernel() { }", 0L);

		List<Object> items = PdslTraceCommand.compiledItems(root);
		JsonNode rendered = MAPPER.valueToTree(items);

		boolean[] sawCode = { false };
		for (JsonNode item : rendered) {
			assertMissingMetadataSource(item, sawCode);
		}
		Assert.assertTrue("the null-metadata source was rendered", sawCode[0]);
	}

	/** Asserts a compiled item's {@code source} carries code and omits absent argument metadata. */
	private static void assertMissingMetadataSource(JsonNode item, boolean[] sawCode) {
		for (JsonNode source : item.path("source")) {
			Assert.assertEquals("source code preserved", "void kernel() { }", source.path("code").asText());
			Assert.assertFalse("absent argumentKeys omitted", source.has("argumentKeys"));
			Assert.assertFalse("absent argumentNames omitted", source.has("argumentNames"));
			sawCode[0] = true;
		}
		for (JsonNode child : item.path("children")) {
			assertMissingMetadataSource(child, sawCode);
		}
	}

	/**
	 * The {@code pdsl-trace} schema is valid JSON, references the shared envelope through
	 * {@code allOf}, and declares the item definition the payload uses.
	 */
	@Test(timeout = 60000)
	public void payloadSchemaIsValidJson() throws IOException {
		Path schema = locateRepoFile("docs/visualise/schema/pdsl-trace.schema.json");
		Assert.assertNotNull("pdsl-trace schema file present", schema);
		JsonNode root = MAPPER.readTree(schema.toFile());
		Assert.assertEquals("pdsl-trace.schema.json", root.path("$id").asText());
		Assert.assertTrue("schema references the envelope through allOf",
				root.path("allOf").toString().contains("envelope.schema.json"));
		Assert.assertTrue("schema defines an item", root.path("$defs").has("item"));
	}

	/** Asserts the envelope has the kind and payload-stage structure the schema requires. */
	private static void assertEnvelope(JsonNode root) {
		Assert.assertEquals("pdsl-trace", root.path("kind").asText());
		Assert.assertTrue("payload present", root.has("payload"));
		JsonNode stages = root.path("payload").path("stages");
		Assert.assertTrue("stages is an array", stages.isArray());
		Assert.assertTrue("at least the five load stages", stages.size() >= 5);
		for (JsonNode stage : stages) {
			Assert.assertTrue("stage has id", stage.hasNonNull("id"));
			Assert.assertTrue("stage has label", stage.hasNonNull("label"));
		}
		Assert.assertTrue("source stage present", hasStage(root, "source"));
		Assert.assertTrue("tokens stage present", hasStage(root, "tokens"));
		Assert.assertTrue("parse stage present", hasStage(root, "parse"));
		Assert.assertTrue("interpreted stage present", hasStage(root, "interpreted"));
		Assert.assertTrue("built stage present", hasStage(root, "built"));
	}

	/** Asserts the built stage's items carry a four-element node span and a children array. */
	private static void assertBuiltStage(JsonNode root) {
		JsonNode built = stage(root, "built");
		Assert.assertTrue("built items present", built.path("items").size() > 0);
		for (JsonNode item : built.path("items")) {
			Assert.assertTrue("built item has id", item.hasNonNull("id"));
			Assert.assertEquals("node span has four coordinates", 4, item.path("node").size());
			Assert.assertTrue("built item has children array", item.path("children").isArray());
		}
	}

	/**
	 * Asserts the compiled stage carries generated source: at least one operation in the tree has a
	 * {@code source} array whose entries each carry a non-empty {@code code}, and every {@code source}
	 * entry anywhere in the tree is well-formed.
	 */
	private static void assertCompiledSource(JsonNode compiled) {
		boolean[] sawSource = { false };
		for (JsonNode item : compiled.path("items")) {
			assertCompiledSource(item, sawSource);
		}
		Assert.assertTrue("compiled stage carries generated source", sawSource[0]);
	}

	/** Recursively validates {@code source} entries of a compiled item and its children. */
	private static void assertCompiledSource(JsonNode item, boolean[] sawSource) {
		if (item.has("source")) {
			Assert.assertTrue("source is an array", item.path("source").isArray());
			for (JsonNode source : item.path("source")) {
				Assert.assertTrue("source entry has code", source.path("code").isTextual());
				if (!source.path("code").asText().isEmpty()) sawSource[0] = true;
				Assert.assertTrue("argumentKeys, when present, is an array",
						source.path("argumentKeys").isMissingNode() || source.path("argumentKeys").isArray());
				Assert.assertTrue("argumentNames, when present, is an array",
						source.path("argumentNames").isMissingNode() || source.path("argumentNames").isArray());
			}
		}
		for (JsonNode child : item.path("children")) {
			assertCompiledSource(child, sawSource);
		}
	}

	/** Returns whether the payload has a stage with the given id. */
	private static boolean hasStage(JsonNode root, String id) {
		return !stage(root, id).isMissingNode();
	}

	/** Returns the payload stage with the given id, or a missing node. */
	private static JsonNode stage(JsonNode root, String id) {
		for (JsonNode stage : root.path("payload").path("stages")) {
			if (id.equals(stage.path("id").asText())) return stage;
		}
		return MAPPER.missingNode();
	}

	/**
	 * A1: the envelope carries the format marker, the {@code {commit, at, by}} provenance stamp, and
	 * every field the shared envelope schema requires on groups, nodes and edges.
	 */
	@Test(timeout = 120000)
	public void envelopeConformsToTheSharedSchema() {
		JsonNode root = MAPPER.valueToTree(PdslTraceCommand.trace(
				"/pdsl/feed_forward.pdsl", "swiglu_ffn", "layer", new TraversalPolicy(1, 4), swigluArgs()));

		Assert.assertEquals("almostrealism-visualise", root.path("schema").asText());
		Assert.assertEquals("pdsl-trace", root.path("kind").asText());
		JsonNode generated = root.path("generated");
		Assert.assertEquals("unknown", generated.path("commit").asText());
		Assert.assertTrue("generated.at is UTC ISO-8601",
				generated.path("at").asText().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z"));
		Assert.assertEquals("PdslTraceCommand", generated.path("by").asText());

		Assert.assertTrue("groups present", root.path("groups").size() > 0);
		for (JsonNode group : root.path("groups")) {
			for (String field : List.of("id", "label", "kind")) {
				Assert.assertTrue("group has " + field, group.hasNonNull(field));
			}
			Assert.assertTrue("group has parent", group.has("parent"));
			Assert.assertEquals("stage", group.path("kind").asText());
		}
		Assert.assertTrue("nodes present", root.path("nodes").size() > 0);
		for (JsonNode node : root.path("nodes")) {
			for (String field : List.of("id", "label", "kind", "group", "attrs")) {
				Assert.assertTrue("node has " + field, node.hasNonNull(field));
			}
			Assert.assertEquals("node position has three coordinates", 3, node.path("position").size());
			Assert.assertTrue("node has docs", node.path("docs").isArray());
			Assert.assertTrue("node has source", node.has("source"));
		}
		Assert.assertTrue("edges present", root.path("edges").size() > 0);
		for (JsonNode edge : root.path("edges")) {
			for (String field : List.of("from", "to", "kind")) {
				Assert.assertTrue("edge has " + field, edge.hasNonNull(field));
			}
		}
	}

	/**
	 * A2: positions are a pure function of the payload (two traces place every node identically); the
	 * {@code becomes} edges link each built record to the parse statement whose span equals it, and no
	 * {@code becomes} edge runs from a parse definition to a built record (the old behaviour).
	 */
	@Test(timeout = 120000)
	public void layoutIsDeterministicAndEdgesAreTyped() {
		JsonNode first = MAPPER.valueToTree(PdslTraceCommand.trace(
				"/pdsl/feed_forward.pdsl", "swiglu_ffn", "layer", new TraversalPolicy(1, 4), swigluArgs()));
		JsonNode second = MAPPER.valueToTree(PdslTraceCommand.trace(
				"/pdsl/feed_forward.pdsl", "swiglu_ffn", "layer", new TraversalPolicy(1, 4), swigluArgs()));
		Assert.assertEquals("positions are deterministic", positions(first), positions(second));

		for (JsonNode edge : first.path("edges")) {
			if (!"becomes".equals(edge.path("kind").asText())) continue;
			String from = edge.path("from").asText();
			String to = edge.path("to").asText();
			boolean parseDefToBuilt = from.startsWith("parse/")
					&& from.indexOf('/', "parse/".length()) < 0 && to.startsWith("block/");
			Assert.assertFalse("no becomes edge from a parse definition to a built record: "
					+ from + " -> " + to, parseDefToBuilt);
		}

		JsonNode built = stage(first, "built");
		for (JsonNode item : built.path("items")) {
			assertBuiltHasEqualSpanBecomes(first, item);
		}
	}

	/** Asserts a built item (and each child) has a {@code becomes} edge from an equal-span parse item. */
	private static void assertBuiltHasEqualSpanBecomes(JsonNode root, JsonNode built) {
		String id = built.path("id").asText();
		JsonNode nodeSpan = built.path("node");
		String from = becomesFrom(root, id);
		Assert.assertNotNull("built " + id + " has an incoming becomes edge", from);
		JsonNode parse = parseItemById(stage(root, "parse"), from);
		Assert.assertNotNull("becomes source " + from + " is a parse item", parse);
		Assert.assertEquals("parse statement span equals the built record's node span",
				nodeSpan, parse.path("span"));
		for (JsonNode child : built.path("children")) {
			assertBuiltHasEqualSpanBecomes(root, child);
		}
	}

	/**
	 * A6: {@code --kind layer --compile --input 1,4} parses {@code compile} as a valueless flag and
	 * {@code input} as the shape, compiles the layer, and attributes at least one operation to the
	 * product block {@code block/1} or one of its children.
	 */
	@Test(timeout = 180000)
	public void compiledLayerAttributesOperations() throws IOException {
		Path bindings = Files.createTempFile("swiglu_bindings", ".json");
		Path out = Files.createTempFile("pdsl-trace", ".json");
		Files.write(bindings, ("{\"norm_weights\": {\"shape\": [4]}, \"w1\": {\"shape\": [8,4]},"
				+ " \"w2\": {\"shape\": [4,8]}, \"w3\": {\"shape\": [8,4]}, \"epsilon\": 1e-5}")
				.getBytes(StandardCharsets.UTF_8));
		try {
			int code = PdslTraceCommand.run("--document", "/pdsl/feed_forward.pdsl",
					"--entry", "swiglu_ffn", "--kind", "layer", "--compile", "--input", "1,4",
					"--bindings", bindings.toString(), "--out", out.toString());
			Assert.assertEquals("compiled layer trace written", 0, code);

			JsonNode root = MAPPER.readTree(out.toFile());
			assertEnvelope(root);
			Assert.assertTrue("a compiled layer carries the compiled stage", hasStage(root, "compiled"));

			boolean attributed = false;
			for (JsonNode edge : root.path("edges")) {
				if (!"becomes".equals(edge.path("kind").asText())) continue;
				String from = edge.path("from").asText();
				String to = edge.path("to").asText();
				if (from.startsWith("block/1") && to.startsWith("op")) attributed = true;
			}
			Assert.assertTrue("at least one operation attributed to block/1 or its children", attributed);
		} finally {
			Files.deleteIfExists(bindings);
			Files.deleteIfExists(out);
		}
	}

	/**
	 * A5: a document that fails to parse still writes a trace — one carrying {@code payload.error}
	 * with the parse stage and a source span — and the command exits 2 (trace written, document
	 * failed), distinct from 1 (bad arguments or I/O).
	 */
	@Test(timeout = 120000)
	public void brokenDocumentWritesErrorTraceAndExitsTwo() throws IOException {
		Path bindings = Files.createTempFile("parse_error_bindings", ".json");
		Path out = Files.createTempFile("pdsl-trace", ".json");
		Files.write(bindings, "{}".getBytes(StandardCharsets.UTF_8));
		try {
			int code = PdslTraceCommand.run("--document", "/pdsl/unclosed_product.pdsl", "--entry", "broken",
					"--kind", "layer", "--input", "1,4", "--bindings", bindings.toString(),
					"--out", out.toString());
			Assert.assertEquals("trace written but document failed", 2, code);

			JsonNode root = MAPPER.readTree(out.toFile());
			Assert.assertEquals("almostrealism-visualise", root.path("schema").asText());
			JsonNode error = root.path("payload").path("error");
			Assert.assertEquals("error caught in the parse stage", "parse", error.path("stage").asText());
			Assert.assertEquals("error span has four coordinates", 4, error.path("span").size());
			Assert.assertTrue("error span marks a real line", error.path("span").get(0).asInt() > 0);
		} finally {
			Files.deleteIfExists(bindings);
			Files.deleteIfExists(out);
		}
	}

	/**
	 * A document that parses but fails to build — here a model whose weights are not bound — still
	 * writes a trace carrying {@code payload.error} in the built stage, and the command exits 2
	 * rather than 1, whatever exception type the build failure surfaces as.
	 */
	@Test(timeout = 120000)
	public void buildFailureWritesErrorTraceAndExitsTwo() throws IOException {
		Path bindings = Files.createTempFile("unbound_bindings", ".json");
		Path out = Files.createTempFile("pdsl-trace", ".json");
		Files.write(bindings, "{}".getBytes(StandardCharsets.UTF_8));
		try {
			int code = PdslTraceCommand.run("--document", "/pdsl/tiny_mlp.pdsl", "--entry", "tiny_mlp",
					"--kind", "model", "--input", "1,4", "--bindings", bindings.toString(),
					"--out", out.toString());
			Assert.assertEquals("trace written but document failed", 2, code);

			JsonNode root = MAPPER.readTree(out.toFile());
			assertEnvelope(root);
			Assert.assertEquals("error caught in the built stage", "built",
					root.path("payload").path("error").path("stage").asText());
		} finally {
			Files.deleteIfExists(bindings);
			Files.deleteIfExists(out);
		}
	}

	/**
	 * A {@code --compile}d layer whose build fails — here {@code swiglu_ffn} with no weights bound —
	 * records the failure in the built stage and exits 2, without throwing out of {@code trace()}. The
	 * build fails before the wrapping {@link org.almostrealism.model.Model} is constructed, which is
	 * the path that must not leak a model; the command still returns an error trace.
	 */
	@Test(timeout = 120000)
	public void compiledLayerBuildFailureWritesErrorTraceAndExitsTwo() throws IOException {
		Path bindings = Files.createTempFile("unbound_layer_bindings", ".json");
		Path out = Files.createTempFile("pdsl-trace", ".json");
		Files.write(bindings, "{}".getBytes(StandardCharsets.UTF_8));
		try {
			int code = PdslTraceCommand.run("--document", "/pdsl/feed_forward.pdsl", "--entry", "swiglu_ffn",
					"--kind", "layer", "--compile", "--input", "1,4", "--bindings", bindings.toString(),
					"--out", out.toString());
			Assert.assertEquals("trace written but the compiled-layer build failed", 2, code);

			JsonNode root = MAPPER.readTree(out.toFile());
			assertEnvelope(root);
			Assert.assertEquals("error caught in the built stage", "built",
					root.path("payload").path("error").path("stage").asText());
			Assert.assertFalse("a failed build records no compiled stage", hasStage(root, "compiled"));
		} finally {
			Files.deleteIfExists(bindings);
			Files.deleteIfExists(out);
		}
	}

	/**
	 * An {@code --entry} that names no definition in the document is an interpretation failure of the
	 * document, not a bad-argument error: the command writes an error trace recorded in the built
	 * stage and exits 2, rather than throwing and exiting 1.
	 */
	@Test(timeout = 120000)
	public void unknownEntryWritesErrorTraceAndExitsTwo() throws IOException {
		Path bindings = Files.createTempFile("unknown_entry_bindings", ".json");
		Path out = Files.createTempFile("pdsl-trace", ".json");
		Files.write(bindings, "{}".getBytes(StandardCharsets.UTF_8));
		try {
			int code = PdslTraceCommand.run("--document", "/pdsl/feed_forward.pdsl", "--entry", "no_such_layer",
					"--kind", "layer", "--input", "1,4", "--bindings", bindings.toString(),
					"--out", out.toString());
			Assert.assertEquals("an unknown entry is a document failure, not a bad argument", 2, code);

			JsonNode root = MAPPER.readTree(out.toFile());
			assertEnvelope(root);
			JsonNode error = root.path("payload").path("error");
			Assert.assertEquals("error caught in the built stage", "built", error.path("stage").asText());
			Assert.assertTrue("the error names the missing entry",
					error.path("message").asText().contains("no_such_layer"));
		} finally {
			Files.deleteIfExists(bindings);
			Files.deleteIfExists(out);
		}
	}

	/**
	 * A7: a JSON object binding without a {@code shape} binds a {@link java.util.Map} whose fields a
	 * {@code settings.dim}-style field access reads, so a layer parameterised by a config object
	 * builds through the trace.
	 */
	@Test(timeout = 120000)
	public void objectBindingReachesFieldAccess() throws IOException {
		Map<String, Object> config = new HashMap<>();
		config.put("epsilon", 1e-5);
		Map<String, Object> args = new HashMap<>();
		args.put("settings", config);
		args.put("norm", zeros(4));

		Map<String, Object> envelope = PdslTraceCommand.trace("/pdsl/uses_config.pdsl", "uses_config",
				"layer", new TraversalPolicy(1, 4), args);
		JsonNode root = MAPPER.valueToTree(envelope);
		Assert.assertFalse("the config-parameterised layer built without an error",
				root.path("payload").has("error"));
		assertEnvelope(root);
		Assert.assertTrue("rmsnorm built from the object binding's epsilon field",
				stage(root, "built").path("items").size() > 0);
	}

	/** Collects node id to position across an envelope, for the determinism comparison. */
	private static Map<String, String> positions(JsonNode root) {
		Map<String, String> positions = new LinkedHashMap<>();
		for (JsonNode node : root.path("nodes")) {
			positions.put(node.path("id").asText(), node.path("position").toString());
		}
		return positions;
	}

	/** Returns the {@code from} of the first {@code becomes} edge whose {@code to} is {@code id}. */
	private static String becomesFrom(JsonNode root, String id) {
		for (JsonNode edge : root.path("edges")) {
			if ("becomes".equals(edge.path("kind").asText()) && id.equals(edge.path("to").asText())) {
				return edge.path("from").asText();
			}
		}
		return null;
	}

	/** Finds a parse item by id within a parse stage, recursing into item children. */
	private static JsonNode parseItemById(JsonNode parseStage, String id) {
		for (JsonNode item : parseStage.path("items")) {
			JsonNode found = findInItem(item, id);
			if (found != null) return found;
		}
		return null;
	}

	/** Returns the item with {@code id} at or beneath {@code item}, or null. */
	private static JsonNode findInItem(JsonNode item, String id) {
		if (id.equals(item.path("id").asText())) return item;
		for (JsonNode child : item.path("children")) {
			JsonNode found = findInItem(child, id);
			if (found != null) return found;
		}
		return null;
	}

	/** The binding file content for {@code feed_forward.pdsl}'s {@code swiglu_ffn}. */
	private static final String SWIGLU_BINDINGS = "{\"norm_weights\": {\"shape\": [4]}, \"w1\": {\"shape\": [8,4]},"
			+ " \"w2\": {\"shape\": [4,8]}, \"w3\": {\"shape\": [8,4]}, \"epsilon\": 1e-5}";

	/**
	 * Each of the four required options ({@code --document}, {@code --entry}, {@code --input},
	 * {@code --bindings}) is mandatory: omitting any one of them is a bad-argument exit {@code 1}
	 * and no trace file is written.
	 */
	@Test(timeout = 60000)
	public void missingRequiredOptionExitsOneWithoutWriting() throws IOException {
		Path dir = Files.createTempDirectory("pdsl-trace-usage");
		Path bindings = write(dir.resolve("bindings.json"), "{}");
		Path out = dir.resolve("trace.json");
		try {
			String[][] invocations = {
					{ "--entry", "swiglu_ffn", "--input", "1,4", "--bindings", bindings.toString() },
					{ "--document", "/pdsl/feed_forward.pdsl", "--input", "1,4", "--bindings", bindings.toString() },
					{ "--document", "/pdsl/feed_forward.pdsl", "--entry", "swiglu_ffn", "--bindings", bindings.toString() },
					{ "--document", "/pdsl/feed_forward.pdsl", "--entry", "swiglu_ffn", "--input", "1,4" }
			};
			for (String[] args : invocations) {
				String[] withOut = append(args, "--out", out.toString());
				Assert.assertEquals("missing option is a bad argument: " + String.join(" ", args),
						1, PdslTraceCommand.run(withOut));
				Assert.assertFalse("nothing written for " + String.join(" ", args), Files.exists(out));
			}
		} finally {
			deleteAll(dir);
		}
	}

	/**
	 * A {@code --kind} other than {@code layer} or {@code model} is rejected: {@link PdslTraceCommand#trace}
	 * throws an {@link IllegalArgumentException} naming the kind, and {@link PdslTraceCommand#run}
	 * reports it as a bad argument (exit {@code 1}) without writing a trace.
	 */
	@Test(timeout = 60000)
	public void unknownKindIsRejected() throws IOException {
		try {
			PdslTraceCommand.trace("/pdsl/feed_forward.pdsl", "swiglu_ffn", "block",
					new TraversalPolicy(1, 4), new HashMap<>());
			Assert.fail("an unknown kind must be rejected");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("'block'"));
		}

		Path dir = Files.createTempDirectory("pdsl-trace-kind");
		Path bindings = write(dir.resolve("bindings.json"), SWIGLU_BINDINGS);
		Path out = dir.resolve("trace.json");
		try {
			int code = PdslTraceCommand.run("--document", "/pdsl/feed_forward.pdsl", "--entry", "swiglu_ffn",
					"--kind", "block", "--input", "1,4", "--bindings", bindings.toString(), "--out", out.toString());
			Assert.assertEquals("an unknown kind is a bad argument", 1, code);
			Assert.assertFalse("no trace written for a bad argument", Files.exists(out));
		} finally {
			deleteAll(dir);
		}
	}

	/**
	 * Bad invocations that are not the document's fault all exit {@code 1} without writing: a binding
	 * file that does not exist, a binding file with a value that is neither an object, a number nor a
	 * boolean, and a relative document path that names no file.
	 */
	@Test(timeout = 60000)
	public void unreadableInputsExitOne() throws IOException {
		Path dir = Files.createTempDirectory("pdsl-trace-inputs");
		Path out = dir.resolve("trace.json");
		Path stringBinding = write(dir.resolve("string.json"), "{\"epsilon\": \"small\"}");
		Path emptyBindings = write(dir.resolve("empty.json"), "{}");
		try {
			Assert.assertEquals("missing binding file", 1, PdslTraceCommand.run(
					"--document", "/pdsl/feed_forward.pdsl", "--entry", "swiglu_ffn", "--input", "1,4",
					"--bindings", dir.resolve("absent.json").toString(), "--out", out.toString()));
			Assert.assertEquals("unsupported string binding", 1, PdslTraceCommand.run(
					"--document", "/pdsl/feed_forward.pdsl", "--entry", "swiglu_ffn", "--input", "1,4",
					"--bindings", stringBinding.toString(), "--out", out.toString()));
			Assert.assertEquals("relative document path naming no file", 1, PdslTraceCommand.run(
					"--document", "no_such_dir/no_such.pdsl", "--entry", "swiglu_ffn", "--input", "1,4",
					"--bindings", emptyBindings.toString(), "--out", out.toString()));
			Assert.assertFalse("no trace written for any of them", Files.exists(out));
		} finally {
			deleteAll(dir);
		}
	}

	/**
	 * An output path whose parent is a regular file cannot be written: the trace is built, but the
	 * write fails, which is an I/O error (exit {@code 1}) rather than a document failure.
	 */
	@Test(timeout = 120000)
	public void unwritableOutputExitsOne() throws IOException {
		Path dir = Files.createTempDirectory("pdsl-trace-out");
		Path bindings = write(dir.resolve("bindings.json"), SWIGLU_BINDINGS);
		Path blocker = write(dir.resolve("blocker"), "not a directory");
		try {
			int code = PdslTraceCommand.run("--document", "/pdsl/feed_forward.pdsl", "--entry", "swiglu_ffn",
					"--input", "1,4", "--bindings", bindings.toString(),
					"--out", blocker.resolve("trace.json").toString());
			Assert.assertEquals("an unwritable output is an I/O error", 1, code);
			Assert.assertEquals("the blocking file is untouched", "not a directory",
					new String(Files.readAllBytes(blocker), StandardCharsets.UTF_8));
		} finally {
			deleteAll(dir);
		}
	}

	/**
	 * Through the binding file, a JSON object without {@code shape} becomes a config map read by
	 * field access and a boolean is accepted as a scalar. A positional token that is not an option is
	 * ignored, the default kind is {@code layer}, the output's missing parent directories are created,
	 * and {@code --commit} is stamped into {@code generated.commit}.
	 */
	@Test(timeout = 120000)
	public void bindingFileObjectAndBooleanValuesBuild() throws IOException {
		Path dir = Files.createTempDirectory("pdsl-trace-config");
		Path bindings = write(dir.resolve("bindings.json"),
				"{\"settings\": {\"epsilon\": 1e-5, \"enabled\": true}, \"norm\": {\"shape\": [4]}}");
		Path out = dir.resolve("nested").resolve("deeper").resolve("trace.json");
		try {
			int code = PdslTraceCommand.run("stray", "--document", "/pdsl/uses_config.pdsl",
					"--entry", "uses_config", "--input", "1,4", "--bindings", bindings.toString(),
					"--commit", "abc123", "--out", out.toString());
			Assert.assertEquals("config-parameterised layer traced", 0, code);

			JsonNode root = MAPPER.readTree(out.toFile());
			Assert.assertEquals("pdsl-trace", root.path("kind").asText());
			Assert.assertFalse("no document error", root.path("payload").has("error"));
			Assert.assertEquals("commit stamped from --commit", "abc123",
					root.path("generated").path("commit").asText());
			Assert.assertFalse("a layer without --compile has no compiled stage",
					root.path("payload").path("stages").toString().contains("\"id\":\"compiled\""));
		} finally {
			deleteAll(dir);
		}
	}

	/**
	 * With a source path, every node that carries a span links back to the document as
	 * {@code {path, line}}, and a built node's line is the first coordinate of its {@code node} span.
	 * Without a source path, no node carries a source link and a {@code null} commit is reported as
	 * {@code unknown}.
	 */
	@Test(timeout = 120000)
	public void sourcePathLinksNodesToDocumentLines() {
		String sourcePath = "engine/ml/src/main/resources/pdsl/feed_forward.pdsl";
		JsonNode linked = MAPPER.valueToTree(PdslTraceCommand.trace("/pdsl/feed_forward.pdsl", "swiglu_ffn",
				"layer", new TraversalPolicy(1, 4), swigluArgs(), false, sourcePath, "abc123"));
		Assert.assertEquals("abc123", linked.path("generated").path("commit").asText());

		int linkedNodes = 0;
		int builtNodes = 0;
		for (JsonNode node : linked.path("nodes")) {
			JsonNode source = node.path("source");
			if (source.isNull()) continue;
			linkedNodes++;
			Assert.assertEquals(sourcePath, source.path("path").asText());
			Assert.assertTrue("source line is a real line", source.path("line").asInt() > 0);
			JsonNode span = node.path("attrs").path("node");
			if (span.isArray() && !node.path("attrs").has("span")) {
				builtNodes++;
				Assert.assertEquals("built node links to its node span's first line",
						span.get(0).asInt(), source.path("line").asInt());
			}
		}
		Assert.assertTrue("nodes are linked to the document", linkedNodes > 0);
		Assert.assertTrue("built nodes are linked through their node span", builtNodes > 0);

		JsonNode unlinked = MAPPER.valueToTree(PdslTraceCommand.trace("/pdsl/feed_forward.pdsl", "swiglu_ffn",
				"layer", new TraversalPolicy(1, 4), swigluArgs(), false, null, null));
		Assert.assertEquals("unknown", unlinked.path("generated").path("commit").asText());
		for (JsonNode node : unlinked.path("nodes")) {
			Assert.assertTrue("no source link without a source path", node.path("source").isNull());
		}
	}

	/** Writes {@code content} to {@code path} and returns the path. */
	private static Path write(Path path, String content) throws IOException {
		Files.write(path, content.getBytes(StandardCharsets.UTF_8));
		return path;
	}

	/** Returns {@code args} followed by {@code extra}. */
	private static String[] append(String[] args, String... extra) {
		String[] result = new String[args.length + extra.length];
		System.arraycopy(args, 0, result, 0, args.length);
		System.arraycopy(extra, 0, result, args.length, extra.length);
		return result;
	}

	/** Deletes {@code dir} and everything beneath it. */
	private static void deleteAll(Path dir) throws IOException {
		if (!Files.exists(dir)) return;
		try (Stream<Path> paths = Files.walk(dir)) {
			paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
		}
	}

	/** A zero-filled collection of the given shape. */
	private static PackedCollection zeros(int... dims) {
		return new PackedCollection(new TraversalPolicy(dims));
	}

	/** The {@code swiglu_ffn} argument bindings with zero-filled weights of the right shapes. */
	private static Map<String, Object> swigluArgs() {
		Map<String, Object> args = new HashMap<>();
		args.put("norm_weights", zeros(4));
		args.put("w1", zeros(8, 4));
		args.put("w2", zeros(4, 8));
		args.put("w3", zeros(8, 4));
		args.put("epsilon", 1e-5);
		return args;
	}

	/** Locates a repository file by walking up from the working directory. */
	private static Path locateRepoFile(String relative) {
		Path dir = Path.of("").toAbsolutePath();
		for (int i = 0; i < 6 && dir != null; i++) {
			Path candidate = dir.resolve(relative);
			if (Files.exists(candidate)) return candidate;
			dir = dir.getParent();
		}
		return null;
	}
}
