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
import org.almostrealism.dsl.PdslParseException;
import org.almostrealism.dsl.PdslTrace;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.io.Console;
import org.almostrealism.model.Block;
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
	 * @return {@code 0} when a valid trace was written; {@code 2} when a trace was written but the
	 *         document failed to process (a parse, interpretation or compilation error); {@code 1} on
	 *         bad arguments or an I/O error
	 */
	public static int run(String... args) {
		Map<String, String> options = parseOptions(args);
		String document = options.get("document");
		String entry = options.get("entry");
		String kind = options.getOrDefault("kind", "layer");
		String input = options.get("input");
		String bindings = options.get("bindings");
		String out = options.getOrDefault("out", DEFAULT_OUT);
		boolean compile = options.containsKey("compile");
		String sourcePath = options.get("source-path");
		String commit = options.getOrDefault("commit", "unknown");

		if (document == null || entry == null || input == null || bindings == null) {
			Console.root().warn("Usage: PdslTraceCommand --document <path|resource> --entry <name>"
					+ " --kind layer|model --input d0,d1,... --bindings <file> [--compile]"
					+ " [--source-path <repo-relative-path>] [--commit <sha>] [--out <path>]."
					+ " Exit 0 = trace written and valid; 2 = trace written, document failed;"
					+ " 1 = bad arguments or I/O error.", null);
			return 1;
		}

		Map<String, Object> envelope;
		try {
			envelope = trace(document, entry, kind, parseShape(input), readBindings(bindings),
					compile, sourcePath, commit);
		} catch (RuntimeException e) {
			Console.root().warn("PdslTraceCommand failed: " + e.getMessage(), e);
			return 1;
		}

		try {
			Path target = Path.of(out);
			if (target.getParent() != null) Files.createDirectories(target.getParent());
			Files.write(target, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(envelope));
			Console.root().features(PdslTraceCommand.class).log("wrote pdsl-trace to " + target);
		} catch (IOException e) {
			Console.root().warn("PdslTraceCommand failed to write " + out + ": " + e.getMessage(), e);
			return 1;
		}

		if (documentFailed(envelope)) {
			Console.root().features(PdslTraceCommand.class)
					.warn("the document failed to process; see payload.error in " + out, null);
			return 2;
		}
		return 0;
	}

	/** Returns whether the written trace carries a {@code payload.error} (the document failed). */
	private static boolean documentFailed(Map<String, Object> envelope) {
		Object payload = envelope.get("payload");
		return payload instanceof Map && ((Map<String, Object>) payload).containsKey("error");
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
		return trace(document, entry, kind, inputShape, args, false, null, "unknown");
	}

	/**
	 * Runs the pipeline with a trace and returns the conformant {@code pdsl-trace} envelope. When the
	 * document fails to parse, interpret or compile, the failure is recorded in the trace and the
	 * envelope is still built and returned, carrying {@code payload.error}; only a truly invalid
	 * invocation (a bad argument, an unreadable file) throws. An {@code entry} that names no matching
	 * definition is an interpretation failure of the document, not a thrown bad argument: it is
	 * recorded in the trace and reported as a document failure (exit {@code 2}). A {@code layer}
	 * compiles only when {@code compile} is set, by building the block first and then wrapping it in a
	 * one-block {@link Model} compiled through the same path the {@code model} kind uses; the block is
	 * built into a local before the {@code Model} is constructed, so a failed build leaks no model. An
	 * uncompiled {@code layer} build destroys its block once the trace has recorded it, since the block's
	 * native resources are not otherwise released.
	 *
	 * @param document   the {@code .pdsl} file path or absolute classpath resource
	 * @param entry      the layer or model name to build
	 * @param kind       {@code layer} or {@code model}
	 * @param inputShape the input shape to build for
	 * @param args       the argument bindings (zero-filled weights, scalars and config maps)
	 * @param compile    whether to compile a {@code layer} (a {@code model} always compiles)
	 * @param sourcePath the document's repository-relative path for node source links, or {@code null}
	 * @param commit     the source commit of the export, or {@code "unknown"}
	 * @return the envelope as a map of plain JSON values
	 */
	public static Map<String, Object> trace(String document, String entry, String kind,
											 TraversalPolicy inputShape, Map<String, Object> args,
											 boolean compile, String sourcePath, String commit) {
		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		File file = new File(document);
		boolean classpath = document.startsWith("/") && !file.isFile();
		if (!classpath) trace.setPendingLabel(file.getName());

		if (!"model".equals(kind) && !"layer".equals(kind)) {
			throw new IllegalArgumentException("Unknown --kind '" + kind + "'; expected layer or model");
		}

		PdslNode.Program program;
		try {
			program = classpath ? loader.parseResource(document) : parseFile(loader, document);
		} catch (PdslParseException e) {
			trace.recordError("parse", e);
			return envelope(trace, sourcePath, commit);
		}

		Model model = null;
		try {
			if ("model".equals(kind)) {
				model = loader.buildModel(program, entry, inputShape, args);
			} else if (compile) {
				Block block = loader.buildLayer(program, entry, inputShape, args);
				model = new Model(inputShape).add(block);
			} else {
				Block block = loader.buildLayer(program, entry, inputShape, args);
				block.destroy();
			}
		} catch (PdslParseException e) {
			trace.recordError("built", e);
			return envelope(trace, sourcePath, commit);
		} catch (RuntimeException e) {
			trace.recordError("built", e);
			return envelope(trace, sourcePath, commit);
		}

		if (model != null) {
			try {
				compileModel(trace, model, entry);
			} catch (RuntimeException e) {
				trace.recordError("compiled", e);
			}
		}

		return envelope(trace, sourcePath, commit);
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
	 * Compiles {@code model} on the default backend with an {@link OperationProfileNode} attached,
	 * records the compiled stage (the operation tree with its generated source) into {@code trace},
	 * and attributes the operations to the built records (A6). The model is destroyed afterwards; the
	 * shared compile path for both the {@code model} kind and a {@code --compile}d {@code layer}.
	 *
	 * @param trace the trace to record the compiled stage and attribution into
	 * @param model the model to compile (owned by this method, which destroys it)
	 * @param entry the entry name, used to label the profile
	 */
	private static void compileModel(PdslTrace trace, Model model, String entry) {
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
	}

	/**
	 * Wraps a trace's payload in the shared visualisation envelope: the format marker, the
	 * {@code pdsl-trace} kind, the provenance stamp, and the groups, nodes and typed edges with their
	 * deterministic positions computed by {@link PdslTraceEnvelope}.
	 *
	 * @param trace      the recorded trace
	 * @param sourcePath the document's repository-relative path for node source links, or {@code null}
	 * @param commit     the source commit of the export, or {@code "unknown"}
	 * @return the envelope as a map of plain JSON values
	 */
	private static Map<String, Object> envelope(PdslTrace trace, String sourcePath, String commit) {
		Map<String, Object> payload = trace.toPayload();
		PdslTraceEnvelope graph = new PdslTraceEnvelope(payload, sourcePath, attribution(payload));

		Map<String, Object> generated = new LinkedHashMap<>();
		generated.put("commit", commit == null ? "unknown" : commit);
		generated.put("at", Instant.now().toString());
		generated.put("by", PdslTraceCommand.class.getSimpleName());

		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("schema", "almostrealism-visualise");
		envelope.put("kind", KIND);
		envelope.put("generated", generated);
		envelope.put("groups", graph.getGroups());
		envelope.put("nodes", graph.getNodes());
		envelope.put("edges", graph.getEdges());
		envelope.put("payload", payload);
		return envelope;
	}

	/**
	 * Attributes compiled operations to built records by walking the leaf operations of the compiled
	 * stage in pre-order alongside the leaf built records in build order, assigning each operation to
	 * the record at the same position (V7, A6). Order-preserving rather than name-based, because layer
	 * names repeat and no interface exposes a block-to-operation mapping; an operation past the last
	 * built record is left unattributed. Returns an empty map when the trace carries no compiled stage.
	 *
	 * @param payload the {@code pdsl-trace} payload
	 * @return operation id to the built-record id it is attributed to
	 */
	private static Map<String, String> attribution(Map<String, Object> payload) {
		List<String> operations = new ArrayList<>();
		List<String> built = new ArrayList<>();
		for (Object stageObj : (List<Object>) payload.getOrDefault("stages", List.of())) {
			Map<String, Object> stage = (Map<String, Object>) stageObj;
			if ("compiled".equals(stage.get("id"))) {
				collectLeafIds((List<Object>) stage.getOrDefault("items", List.of()), operations);
			} else if ("built".equals(stage.get("id"))) {
				collectLeafIds((List<Object>) stage.getOrDefault("items", List.of()), built);
			}
		}
		Map<String, String> attribution = new LinkedHashMap<>();
		for (int i = 0; i < operations.size() && i < built.size(); i++) {
			attribution.put(operations.get(i), built.get(i));
		}
		return attribution;
	}

	/** Collects the ids of the leaf items (those with no children) of a stage, in pre-order. */
	private static void collectLeafIds(List<Object> items, List<String> leaves) {
		for (Object itemObj : items) {
			Map<String, Object> item = (Map<String, Object>) itemObj;
			List<Object> children = (List<Object>) item.getOrDefault("children", List.of());
			if (children.isEmpty()) {
				leaves.add((String) item.get("id"));
			} else {
				collectLeafIds(children, leaves);
			}
		}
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

	/**
	 * Strips the non-deterministic JVM identity an operation's name may carry — a synthetic lambda
	 * name such as {@code ...DynamicProducer$$Lambda$35/0x00000040010db098@130d63be} — down to the
	 * stable class name. The identity (the {@code $$Lambda$NN}, the {@code /0x...} class address and
	 * the {@code @hex} object hash) differs from one JVM run to the next, so keeping it would make a
	 * regenerated trace differ from the last for no real reason (D9) and would bake a run-specific
	 * token into any committed sample. Only the operation's display label is cleaned; the generated
	 * kernel source is never touched.
	 *
	 * @param name the operation name reported by the profile
	 * @return the name with any JVM identity suffix removed
	 */
	private static String stableOperationName(String name) {
		if (name == null) return null;
		String stripped = name.replaceAll("\\$\\$Lambda.*$", "");
		stripped = stripped.replaceAll("@[0-9a-fA-F]+$", "");
		return stripped.isEmpty() ? name : stripped;
	}

	/** Renders one operation node with its generated source, recursing into its children. */
	private static Map<String, Object> compiledItem(OperationProfileNode node, String id,
													Map<String, List<OperationSource>> sources) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("id", id);
		item.put("label", stableOperationName(node.getName()));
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

	/**
	 * Converts one binding JSON value to an argument: a zero-filled weight for a {@code {"shape":[…]}}
	 * object, a {@link Map} of converted fields for any other object (a config-style parameter read
	 * through {@code settings.dim}-style field access), else a scalar number or boolean.
	 */
	private static Object binding(JsonNode value) {
		if (value.isObject()) {
			if (value.has("shape")) {
				return new PackedCollection(parseShape(value.get("shape")));
			}
			Map<String, Object> fields = new LinkedHashMap<>();
			value.fields().forEachRemaining(field -> fields.put(field.getKey(), binding(field.getValue())));
			return fields;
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

	/**
	 * Parses the {@code --flag value} options into a map. A flag followed by another {@code --flag},
	 * or standing at the end of the arguments, is a valueless flag and maps to {@code "true"}; this is
	 * what lets {@code --compile --input 1,4} read {@code compile} as the flag {@code "true"} and
	 * {@code input} as {@code 1,4} rather than swallowing {@code --input} as {@code compile}'s value.
	 *
	 * @param args the command-line arguments
	 * @return the parsed options
	 */
	private static Map<String, String> parseOptions(String[] args) {
		Map<String, String> options = new LinkedHashMap<>();
		int i = 0;
		while (i < args.length) {
			if (args[i].startsWith("--")) {
				String key = args[i].substring(2);
				if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
					options.put(key, args[i + 1]);
					i += 2;
				} else {
					options.put(key, "true");
					i += 1;
				}
			} else {
				i += 1;
			}
		}
		return options;
	}
}
