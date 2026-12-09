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

package org.almostrealism.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.profile.OperationSource;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.dsl.PdslTrace;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.io.Console;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Entry point that runs the PDSL pipeline with a {@link PdslTrace} attached and writes the trace
 * as a {@code pdsl-trace.json} payload inside the shared visualisation envelope. It produces a
 * trace — it is named for what it is, not a {@code …Exporter}/{@code …Writer} utility — and it is
 * the only part of the trace machinery that lives in {@code ar-tools}; the trace type and its stage
 * records are language-core concerns in {@code ar-graph}.
 *
 * <h2>Usage</h2>
 * <pre>
 * java org.almostrealism.ui.PdslTraceCommand \
 *     --document /pdsl/feed_forward.pdsl \
 *     --entry swiglu_ffn --kind layer \
 *     --input 1,4 \
 *     --bindings bindings.json \
 *     [--out docs/visualise/data/pdsl-trace.json]
 * </pre>
 *
 * <p>{@code --document} is a {@code .pdsl} file path or an absolute classpath resource (one that
 * begins with {@code /}), whose imports are resolved. A path that names an existing file on the
 * host filesystem is read from disk even when it is absolute, so an absolute file path works as a
 * {@code --document}; a leading {@code /} is treated as a classpath resource only when no such file
 * exists. {@code --kind} is {@code layer} or
 * {@code model}; a model is compiled on the default backend with an {@link OperationProfileNode}, so
 * the compiled stage carries the operation tree and its generated source. {@code --bindings} is a
 * JSON object mapping each argument name to either a shape ({@code {"shape": [8,4]}}, allocated as
 * a zero-filled weight) or a scalar number. The binding file carries structure, not checkpoints:
 * the trace records shapes, never values.</p>
 */
public class PdslTraceCommand {

	/** The default output path, relative to the working directory, when {@code --out} is omitted. */
	public static final String DEFAULT_OUT = "docs/visualise/data/pdsl-trace.json";

	/** The envelope {@code kind} this command writes. */
	public static final String KIND = "pdsl-trace";

	/** Shared JSON mapper for reading the binding file and writing the envelope. */
	private static final ObjectMapper MAPPER = new ObjectMapper();

	/**
	 * Entry point: parses the arguments, runs the pipeline with a trace, writes the envelope, and
	 * exits with the returned code.
	 *
	 * @param args the command-line arguments
	 */
	public static void main(String[] args) {
		System.exit(run(args));
	}

	/**
	 * Runs the command without terminating the JVM: the testable core of {@link #main(String[])}.
	 * Parses the arguments, builds the named layer or model with a trace attached, writes the
	 * {@code pdsl-trace} envelope, and returns the process exit code.
	 *
	 * @param args the command-line arguments
	 * @return {@code 0} on success, or {@code 1} on bad arguments or a processing error
	 */
	public static int run(String... args) {
		Map<String, String> options = parseOptions(args);
		String document = options.get("document");
		String entry = options.get("entry");
		String kind = options.getOrDefault("kind", "layer");
		String input = options.get("input");
		String bindings = options.get("bindings");
		String out = options.getOrDefault("out", DEFAULT_OUT);

		if (document == null || entry == null || input == null || bindings == null) {
			Console.root().warn("Usage: PdslTraceCommand --document <path|resource> --entry <name>"
					+ " --kind layer|model --input d0,d1,... --bindings <file> [--out <path>]", null);
			return 1;
		}

		try {
			Map<String, Object> envelope = trace(document, entry, kind,
					parseShape(input), readBindings(bindings));
			Path target = Path.of(out);
			if (target.getParent() != null) Files.createDirectories(target.getParent());
			Files.write(target, MAPPER.writerWithDefaultPrettyPrinter()
					.writeValueAsBytes(envelope));
			Console.root().features(PdslTraceCommand.class).log("wrote pdsl-trace to " + target);
			return 0;
		} catch (RuntimeException | IOException e) {
			Console.root().warn("PdslTraceCommand failed: " + e.getMessage(), e);
			return 1;
		}
	}

	/**
	 * Runs the pipeline with a trace and returns the {@code pdsl-trace} envelope wrapping the trace's
	 * payload. Exposed for tests, which validate the emitted structure without writing a file.
	 *
	 * @param document   the {@code .pdsl} file path or absolute classpath resource
	 * @param entry      the layer or model name to build
	 * @param kind       {@code layer} or {@code model}
	 * @param inputShape the input shape to build for
	 * @param args       the argument bindings (zero-filled weights and scalars)
	 * @return the envelope as a map of plain JSON values
	 */
	public static Map<String, Object> trace(String document, String entry, String kind,
											 TraversalPolicy inputShape, Map<String, Object> args) {
		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		File file = new File(document);
		boolean classpath = document.startsWith("/") && !file.isFile();
		if (!classpath) trace.setPendingLabel(file.getName());
		PdslNode.Program program = classpath
				? loader.parseResource(document)
				: parseFile(loader, document);

		if ("model".equals(kind)) {
			Model model = loader.buildModel(program, entry, inputShape, args);
			try {
				OperationProfileNode profile = new OperationProfileNode(entry);
				Hardware.getLocalHardware().assignProfile(profile);
				CompiledModel compiled;
				try {
					compiled = model.compile(false, profile);
				} finally {
					Hardware.getLocalHardware().clearProfile();
				}
				try {
					trace.recordCompiled(new PdslTrace.CompiledStage(compiledItems(profile)));
				} finally {
					compiled.destroy();
				}
			} finally {
				model.destroy();
			}
		} else if ("layer".equals(kind)) {
			loader.buildLayer(program, entry, inputShape, args);
		} else {
			throw new IllegalArgumentException("Unknown --kind '" + kind + "'; expected layer or model");
		}

		return envelope(document, trace);
	}

	/** Parses a {@code .pdsl} file from the host filesystem through {@code loader}. */
	private static PdslNode.Program parseFile(PdslLoader loader, String path) {
		try {
			return loader.parse(new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8));
		} catch (IOException e) {
			throw new IllegalStateException("Failed to read PDSL document: " + path, e);
		}
	}

	/**
	 * Wraps a trace's payload in the shared visualisation envelope. The envelope shell (schema,
	 * kind, generated stamp, groups, nodes, edges) is owned by the shared-foundation work; this
	 * command contributes the {@code pdsl-trace} payload and a functional envelope around it, with
	 * one group per stage and {@code becomes} edges linking each built block to the definition that
	 * produced it.
	 *
	 * @param document the document label
	 * @param trace    the recorded trace
	 * @return the envelope as a map of plain JSON values
	 */
	private static Map<String, Object> envelope(String document, PdslTrace trace) {
		Map<String, Object> payload = trace.toPayload();

		Map<String, Object> generated = new LinkedHashMap<>();
		generated.put("generator", PdslTraceCommand.class.getSimpleName());
		generated.put("time", Instant.now().toString());
		generated.put("document", document);

		List<Object> groups = new ArrayList<>();
		List<Object> nodes = new ArrayList<>();
		List<Object> edges = new ArrayList<>();
		collectGraph(payload, groups, nodes, edges);

		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("schema", "pdsl-visualise");
		envelope.put("kind", KIND);
		envelope.put("generated", generated);
		envelope.put("groups", groups);
		envelope.put("nodes", nodes);
		envelope.put("edges", edges);
		envelope.put("payload", payload);
		return envelope;
	}

	/**
	 * Derives the envelope's groups, nodes and {@code becomes} edges from the payload stages: one
	 * group per stage, one node per item (recursing into built-block children), a {@code contains}
	 * edge from each built block to its children, and a {@code becomes} edge from each built block to
	 * the parse definition whose span contains the block's statement span.
	 */
	private static void collectGraph(Map<String, Object> payload, List<Object> groups,
									 List<Object> nodes, List<Object> edges) {
		List<Object> stages = (List<Object>) payload.getOrDefault("stages", List.of());
		List<Map<String, Object>> parseItems = new ArrayList<>();
		for (Object stageObj : stages) {
			Map<String, Object> stage = (Map<String, Object>) stageObj;
			Map<String, Object> group = new LinkedHashMap<>();
			group.put("id", stage.get("id"));
			group.put("label", stage.get("label"));
			groups.add(group);

			String stageId = (String) stage.get("id");
			List<Object> items = (List<Object>) stage.getOrDefault("items", List.of());
			for (Object itemObj : items) {
				Map<String, Object> item = (Map<String, Object>) itemObj;
				if ("parse".equals(stageId)) parseItems.add(item);
				addNode(stageId, item, nodes, edges, parseItems);
			}
		}
	}

	/** Adds a node for {@code item} in {@code stageId}, recursing into built-block children. */
	private static void addNode(String stageId, Map<String, Object> item, List<Object> nodes,
								List<Object> edges, List<Map<String, Object>> parseItems) {
		Map<String, Object> node = new LinkedHashMap<>();
		node.put("id", item.get("id"));
		node.put("group", stageId);
		node.put("label", item.getOrDefault("label", item.get("id")));
		nodes.add(node);

		if ("built".equals(stageId)) {
			List<Object> span = (List<Object>) item.get("node");
			for (Map<String, Object> parse : parseItems) {
				if (spanContains((List<Object>) parse.get("span"), span)) {
					edges.add(edge(parse.get("id"), item.get("id"), "becomes"));
				}
			}
			for (Object childObj : (List<Object>) item.getOrDefault("children", List.of())) {
				Map<String, Object> child = (Map<String, Object>) childObj;
				edges.add(edge(item.get("id"), child.get("id"), "contains"));
				addNode(stageId, child, nodes, edges, parseItems);
			}
		}
	}

	/** Builds one envelope edge. */
	private static Map<String, Object> edge(Object from, Object to, String relation) {
		Map<String, Object> edge = new LinkedHashMap<>();
		edge.put("from", from);
		edge.put("to", to);
		edge.put("relation", relation);
		return edge;
	}

	/** Returns whether the {@code [sl,sc,el,ec]} span {@code outer} covers {@code inner}. */
	private static boolean spanContains(List<Object> outer, List<Object> inner) {
		if (outer == null || inner == null) return false;
		long outerStart = line(outer, 0) * 1_000_000L + line(outer, 1);
		long outerEnd = line(outer, 2) * 1_000_000L + line(outer, 3);
		long innerStart = line(inner, 0) * 1_000_000L + line(inner, 1);
		long innerEnd = line(inner, 2) * 1_000_000L + line(inner, 3);
		return outerStart <= innerStart && innerEnd <= outerEnd;
	}

	/** Reads a numeric span coordinate as a long. */
	private static long line(List<Object> span, int index) {
		return ((Number) span.get(index)).longValue();
	}

	/**
	 * Renders a profiled operation tree to plain JSON items, recursing into its children. The
	 * generated source the profile recorded for each operation ({@code root.getOperationSources()},
	 * keyed by operation key) is attached to the item whose node carries that key, so the compiled
	 * stage carries the operation tree together with its generated kernel source and argument
	 * metadata, as the command's contract promises.
	 *
	 * @param root the profiled operation tree recorded for the compiled model
	 * @return the compiled-stage items as plain JSON maps
	 */
	public static List<Object> compiledItems(OperationProfileNode root) {
		Map<String, List<OperationSource>> sources = root.getOperationSources();
		List<Object> items = new ArrayList<>();
		items.add(compiledItem(root, "op", sources));
		return items;
	}

	/** Renders one operation node with its generated source, recursing into its children. */
	private static Map<String, Object> compiledItem(OperationProfileNode node, String id,
													Map<String, List<OperationSource>> sources) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("id", id);
		item.put("label", node.getName());
		List<Object> operationSources = operationSources(node, sources);
		if (!operationSources.isEmpty()) item.put("source", operationSources);
		List<Object> children = new ArrayList<>();
		Collection<OperationProfileNode> childNodes = node.getChildren();
		int i = 0;
		if (childNodes != null) {
			for (OperationProfileNode child : childNodes) {
				children.add(compiledItem(child, id + "/" + i, sources));
				i++;
			}
		}
		item.put("children", children);
		return item;
	}

	/**
	 * Renders the generated source recorded for {@code node} — the operations compiled under its
	 * key — to plain JSON, each carrying its code and, when the profile recorded them, the keys and
	 * names of the arguments bound into it ({@link OperationSource} permits either to be absent).
	 * Returns an empty list when the profile recorded no source for the node (a grouping node, or
	 * a backend that emitted none).
	 */
	private static List<Object> operationSources(OperationProfileNode node,
												  Map<String, List<OperationSource>> sources) {
		List<Object> rendered = new ArrayList<>();
		if (sources == null) return rendered;
		List<OperationSource> recorded = sources.get(node.getKey());
		if (recorded == null) return rendered;
		for (OperationSource source : recorded) {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("code", source.getSource());
			if (source.getArgumentKeys() != null) {
				item.put("argumentKeys", new ArrayList<Object>(source.getArgumentKeys()));
			}
			if (source.getArgumentNames() != null) {
				item.put("argumentNames", new ArrayList<Object>(source.getArgumentNames()));
			}
			rendered.add(item);
		}
		return rendered;
	}

	/** Reads the binding JSON file into an argument map of zero-filled weights and scalars. */
	private static Map<String, Object> readBindings(String path) {
		try {
			JsonNode root = MAPPER.readTree(new File(path));
			Map<String, Object> args = new LinkedHashMap<>();
			root.fields().forEachRemaining(field -> args.put(field.getKey(), binding(field.getValue())));
			return args;
		} catch (IOException e) {
			throw new IllegalStateException("Failed to read binding file: " + path, e);
		}
	}

	/** Converts one binding JSON value to an argument: a zero-filled weight for a shape, else a scalar. */
	private static Object binding(JsonNode value) {
		if (value.isObject() && value.has("shape")) {
			return new PackedCollection(parseShape(value.get("shape")));
		}
		if (value.isNumber()) {
			return value.doubleValue();
		}
		if (value.isBoolean()) {
			return value.booleanValue();
		}
		throw new IllegalArgumentException("Unsupported binding value: " + value);
	}

	/** Parses a comma-separated shape string such as {@code "1,4"} into a {@link TraversalPolicy}. */
	private static TraversalPolicy parseShape(String shape) {
		String[] parts = shape.split(",");
		int[] dims = new int[parts.length];
		for (int i = 0; i < parts.length; i++) {
			dims[i] = Integer.parseInt(parts[i].trim());
		}
		return new TraversalPolicy(dims);
	}

	/** Parses a JSON array of dimensions into a {@link TraversalPolicy}. */
	private static TraversalPolicy parseShape(JsonNode array) {
		int[] dims = new int[array.size()];
		for (int i = 0; i < dims.length; i++) {
			dims[i] = array.get(i).asInt();
		}
		return new TraversalPolicy(dims);
	}

	/** Parses the {@code --flag value} options into a map. */
	private static Map<String, String> parseOptions(String[] args) {
		Map<String, String> options = new LinkedHashMap<>();
		for (int i = 0; i < args.length - 1; i++) {
			if (args[i].startsWith("--")) {
				options.put(args[i].substring(2), args[i + 1]);
				i++;
			}
		}
		return options;
	}
}
