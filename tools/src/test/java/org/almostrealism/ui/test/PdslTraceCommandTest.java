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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

	/** The payload schema fragment is valid JSON and declares the item definition the payload uses. */
	@Test(timeout = 60000)
	public void payloadSchemaIsValidJson() throws IOException {
		Path schema = locateRepoFile("docs/visualise/schema/pdsl-trace-payload.schema.json");
		Assert.assertNotNull("payload schema file present", schema);
		JsonNode root = MAPPER.readTree(schema.toFile());
		Assert.assertEquals("pdsl-trace", "pdsl-visualise/pdsl-trace-payload", root.path("$id").asText());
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

	/** A zero-filled collection of the given shape. */
	private static PackedCollection zeros(int... dims) {
		return new PackedCollection(new TraversalPolicy(dims));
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
