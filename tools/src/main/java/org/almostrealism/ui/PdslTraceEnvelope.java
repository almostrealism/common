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

import org.almostrealism.dsl.PdslTrace;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The shared-visualisation envelope of one PDSL trace: the groups, nodes, typed edges and
 * deterministic 3-D positions a {@code pdsl-trace} payload is wrapped in so the browser renders it
 * without doing any layout of its own.
 *
 * <p>It is constructed from the payload a {@link org.almostrealism.dsl.PdslTrace} renders (and an
 * optional repository-relative source path and operation attribution), and exposes the envelope's
 * {@code groups}, {@code nodes} and {@code edges}. It <em>is</em> the envelope of a trace rather
 * than a helper that assembles one from the outside, so it owns the layout and the edge derivation
 * that {@link PdslTraceCommand} previously held in private {@code collectGraph}/{@code addNode}
 * helpers.</p>
 *
 * <h2>Layout</h2>
 * <p>Each processing stage is a plane perpendicular to Z, receding from the viewer: plane <i>k</i>
 * sits at {@code z = -k * PLANE_GAP}. Positions are a pure function of the payload — spans and item
 * order — with no randomness and no clock, so a regenerated trace places every item identically.</p>
 *
 * <h2>Edges</h2>
 * <ul>
 *   <li>{@code becomes} — a token to the smallest parse item covering it; a parse definition to its
 *       interpreted definition; a parse statement to the built record whose node span equals the
 *       statement's span; a built record to each operation attributed to it.</li>
 *   <li>{@code contains} — a parent item to each of its children, within one stage.</li>
 *   <li>{@code flows} — consecutive built records on a data-flow path.</li>
 *   <li>{@code reads} — a binding to the parse identifiers that name it.</li>
 * </ul>
 */
public class PdslTraceEnvelope {

	/** Distance between adjacent stage planes along Z. */
	public static final double PLANE_GAP = 60.0;

	/** Column width of the monospaced source/parse page, in layout units. */
	public static final double COLUMN_WIDTH = 0.6;

	/** Line height of the monospaced source/parse page, in layout units. */
	public static final double LINE_HEIGHT = 1.6;

	/** Depth step pushing a deeper parse item further back behind the text it came from. */
	public static final double PARSE_DEPTH_STEP = 3.0;

	/** The format marker every shared-visualisation envelope carries in its {@code schema} field. */
	public static final String SCHEMA = "almostrealism-visualise";

	/** The envelope {@code kind} of a PDSL trace. */
	public static final String KIND = "pdsl-trace";

	/** The stage ids, in pipeline order; the plane index of a stage is its position here, capped. */
	private static final List<String> STAGE_PLANES =
			List.of("source", "tokens", "parse", "interpreted", "built", "compiled");

	/** The payload the envelope wraps. */
	private final Map<String, Object> payload;

	/** The repository-relative path of the traced document, or {@code null} when none was given. */
	private final String sourcePath;

	/** Operation id to built-record id: the operations attributed to each built record (A6). */
	private final Map<String, String> attribution;

	/** The assembled stage groups. */
	private final List<Object> groups = new ArrayList<>();

	/** The assembled nodes. */
	private final List<Object> nodes = new ArrayList<>();

	/** The assembled edges. */
	private final List<Object> edges = new ArrayList<>();

	/** Every parse item flattened in document order, for span and name lookups. */
	private final List<Map<String, Object>> parseItems = new ArrayList<>();

	/** Every built item flattened in build order, for the parse-statement and flow edges. */
	private final List<Map<String, Object>> builtItems = new ArrayList<>();

	/**
	 * Builds the envelope graph for a trace payload.
	 *
	 * @param payload     the {@code pdsl-trace} payload
	 * @param sourcePath  the traced document's repository-relative path, or {@code null}
	 * @param attribution operation id to the built-record id it is attributed to, or an empty map
	 */
	public PdslTraceEnvelope(Map<String, Object> payload, String sourcePath,
							 Map<String, String> attribution) {
		this.payload = payload;
		this.sourcePath = sourcePath;
		this.attribution = attribution == null ? Map.of() : attribution;
		build();
	}

	/**
	 * Wraps a recorded trace in the complete shared-visualisation envelope a visualiser consumes:
	 * the {@link #SCHEMA} format marker, the {@link #KIND} kind, the {@code generated} provenance
	 * stamp ({@code commit}, {@code at}, {@code by}), the groups, nodes and typed edges with their
	 * deterministic positions, and the trace's payload. Compiled operations are attributed to the
	 * built records that produced them (see {@link #attribution(Map)}).
	 *
	 * <p>This is the in-process entry point for any caller that made a trace itself — a command
	 * line tool or an application that embeds the visualiser — so that every producer emits the
	 * same envelope. Only {@code generated.at} (the wall-clock time of the call) differs between
	 * two envelopes of the same trace.</p>
	 *
	 * @param trace       the recorded trace
	 * @param sourcePath  the traced document's repository-relative path for node source links, or
	 *                    {@code null} for none
	 * @param commit      the source commit of the export, or {@code null} for {@code "unknown"}
	 * @param producer    the name of the producer, stamped into {@code generated.by}
	 * @return the envelope as a map of plain JSON values
	 */
	public static Map<String, Object> wrap(PdslTrace trace, String sourcePath, String commit,
										   String producer) {
		Map<String, Object> payload = trace.toPayload();
		PdslTraceEnvelope graph = new PdslTraceEnvelope(payload, sourcePath, attribution(payload));

		Map<String, Object> generated = new LinkedHashMap<>();
		generated.put("commit", commit == null ? "unknown" : commit);
		generated.put("at", Instant.now().toString());
		generated.put("by", producer);

		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("schema", SCHEMA);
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
	 * the record at the same position. Order-preserving rather than name-based, because layer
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
				appendLeafIds((List<Object>) stage.getOrDefault("items", List.of()), operations);
			} else if ("built".equals(stage.get("id"))) {
				appendLeafIds((List<Object>) stage.getOrDefault("items", List.of()), built);
			}
		}
		Map<String, String> attribution = new LinkedHashMap<>();
		for (int i = 0; i < operations.size() && i < built.size(); i++) {
			attribution.put(operations.get(i), built.get(i));
		}
		return attribution;
	}

	/** Appends the ids of the leaf items (those with no children) of a stage to {@code leaves}, in pre-order. */
	private static void appendLeafIds(List<Object> items, List<String> leaves) {
		for (Object itemObj : items) {
			Map<String, Object> item = (Map<String, Object>) itemObj;
			List<Object> children = (List<Object>) item.getOrDefault("children", List.of());
			if (children.isEmpty()) {
				leaves.add((String) item.get("id"));
			} else {
				appendLeafIds(children, leaves);
			}
		}
	}

	/** Returns the stage groups. */
	public List<Object> getGroups() { return groups; }

	/** Returns the nodes. */
	public List<Object> getNodes() { return nodes; }

	/** Returns the edges. */
	public List<Object> getEdges() { return edges; }

	/** Assembles the groups, nodes and edges from the payload's stages. */
	private void build() {
		List<Object> stages = (List<Object>) payload.getOrDefault("stages", List.of());
		for (Object stageObj : stages) {
			Map<String, Object> stage = (Map<String, Object>) stageObj;
			String stageId = (String) stage.get("id");
			Map<String, Object> group = new LinkedHashMap<>();
			group.put("id", stageId);
			group.put("label", stage.get("label"));
			group.put("kind", "stage");
			group.put("parent", null);
			groups.add(group);

			List<Object> items = (List<Object>) stage.getOrDefault("items", List.of());
			layoutStage(stageId, items);
		}

		becomesTokenToParse();
		becomesParseDefToInterpreted();
		becomesParseStatementToBuilt();
		becomesBuiltToOperation();
		readsBindingToIdentifiers();
		flowsBetweenBuiltRecords();
	}

	/** Lays out and records every node of one stage, recursing into item children. */
	private void layoutStage(String stageId, List<Object> items) {
		double z = -planeIndex(stageId) * PLANE_GAP;
		int order = 0;
		for (Object itemObj : items) {
			Map<String, Object> item = (Map<String, Object>) itemObj;
			layoutItem(stageId, item, 0, order, z);
			order++;
		}
	}

	/** Records a node for {@code item} and recurses into its children, numbering siblings by order. */
	private void layoutItem(String stageId, Map<String, Object> item, int depth, int order, double z) {
		if ("parse".equals(stageId)) parseItems.add(item);
		if ("built".equals(stageId)) builtItems.add(item);

		Map<String, Object> node = new LinkedHashMap<>();
		String id = (String) item.get("id");
		node.put("id", id);
		node.put("label", item.getOrDefault("label", id));
		node.put("kind", nodeKind(stageId, item));
		node.put("group", stageId);
		node.put("position", position(stageId, item, depth, order, z));
		node.put("attrs", attrs(item));
		node.put("docs", new ArrayList<>());
		node.put("source", source(item));
		nodes.add(node);

		List<Object> children = (List<Object>) item.getOrDefault("children", List.of());
		int childOrder = 0;
		for (Object childObj : children) {
			Map<String, Object> child = (Map<String, Object>) childObj;
			edges.add(edge(id, (String) child.get("id"), "contains"));
			layoutItem(stageId, child, depth + 1, childOrder, z);
			childOrder++;
		}
	}

	/** Returns the plane index of a stage: its pipeline position, with source and tokens sharing 0. */
	private static int planeIndex(String stageId) {
		int index = STAGE_PLANES.indexOf(stageId);
		if (index < 0) return STAGE_PLANES.size();
		return index == 0 ? 0 : index - 1;
	}

	/** Chooses a glyph-selector kind for a node from its stage and payload kind. */
	private static String nodeKind(String stageId, Map<String, Object> item) {
		switch (stageId) {
			case "tokens":
				return "token";
			case "parse":
				return parseKind((String) item.get("kind"));
			case "interpreted":
				return ((String) item.get("id")).startsWith("def/") ? "definition" : "binding";
			case "built":
				return "block";
			case "compiled":
				return item.containsKey("source") ? "operationSource" : "operation";
			default:
				return "item";
		}
	}

	/** Maps a parse node type to a glyph category: definition, inlineBlock, statement or expression. */
	private static String parseKind(String kind) {
		if (kind == null) return "expression";
		if (kind.endsWith("Def")) return "definition";
		if (kind.equals("InlineBlock")) return "inlineBlock";
		if (kind.equals("Parameter")) return "parameter";
		if (kind.endsWith("Statement")) return "statement";
		return "expression";
	}

	/** Computes a deterministic {@code [x, y, z]} position for an item on its stage plane. */
	private List<Object> position(String stageId, Map<String, Object> item, int depth,
								  int order, double z) {
		switch (stageId) {
			case "tokens":
				return pagePosition(span(item), z);
			case "parse":
				return parsePosition(span(item), depth, z);
			case "interpreted":
				return interpretedPosition(item, order, z);
			case "built":
				return xy(order * 10.0 + depth * 2.0, -depth * 3.0, z);
			case "compiled":
				return xy(depth * PARSE_DEPTH_STEP, -nodes.size() * 1.2, z);
			default:
				return xy(0.0, -order * LINE_HEIGHT, z);
		}
	}

	/** Positions an item on the monospaced page at the column and line of its span start. */
	private static List<Object> pagePosition(List<Object> span, double z) {
		if (span == null) return xy(0.0, 0.0, z);
		return xy((coord(span, 1) - 1) * COLUMN_WIDTH, -(coord(span, 0) - 1) * LINE_HEIGHT, z);
	}

	/** Positions a parse item behind the centre of its span, pushed back by its tree depth. */
	private static List<Object> parsePosition(List<Object> span, int depth, double z) {
		if (span == null) return xy(0.0, 0.0, z - depth * PARSE_DEPTH_STEP);
		double centreColumn = (coord(span, 1) + coord(span, 3)) / 2.0;
		return xy((centreColumn - 1) * COLUMN_WIDTH, -(coord(span, 0) - 1) * LINE_HEIGHT,
				z - depth * PARSE_DEPTH_STEP);
	}

	/** Positions interpreted definitions in a left column and bindings in a column to their right. */
	private List<Object> interpretedPosition(Map<String, Object> item, int order, double z) {
		boolean definition = ((String) item.get("id")).startsWith("def/");
		List<Object> anchor = span(item);
		if (anchor == null) anchor = span(item, "param");
		double y = anchor != null ? -(coord(anchor, 0) - 1) * LINE_HEIGHT : -order * LINE_HEIGHT;
		return xy(definition ? 0.0 : 8.0, y, z);
	}

	/** Builds an {@code [x, y, z]} position list. */
	private static List<Object> xy(double x, double y, double z) {
		List<Object> position = new ArrayList<>(3);
		position.add(x);
		position.add(y);
		position.add(z);
		return position;
	}

	/** Builds the {@code attrs} object the details panel reads from a payload item. */
	private Map<String, Object> attrs(Map<String, Object> item) {
		Map<String, Object> attrs = new LinkedHashMap<>();
		copy(item, attrs, "span");
		copy(item, attrs, "type");
		copy(item, attrs, "value");
		copy(item, attrs, "kind");
		copy(item, attrs, "shape");
		copy(item, attrs, "inputShape");
		copy(item, attrs, "outputShape");
		copy(item, attrs, "weights");
		copy(item, attrs, "node");
		copy(item, attrs, "param");
		if (item.containsKey("node") || item.containsKey("inputShape")) {
			attrs.put("statementKind", item.get("kind"));
		}
		String id = (String) item.get("id");
		if (attribution.containsValue(id) || "block".equals(nodeKindOfBuilt(item))) {
			attrs.put("iteration", item.get("iteration"));
		}
		attrs.put("hasSource", item.containsKey("source"));
		if (attribution.containsKey(id)) attrs.put("attributed", true);
		else if (((String) id).startsWith("op")) attrs.put("attributed", false);
		return attrs;
	}

	/** Returns {@code "block"} when {@code item} is a built record (carries a node span). */
	private static String nodeKindOfBuilt(Map<String, Object> item) {
		return item.containsKey("node") ? "block" : "";
	}

	/** Copies {@code key} from {@code from} to {@code to} when present. */
	private static void copy(Map<String, Object> from, Map<String, Object> to, String key) {
		if (from.containsKey(key)) to.put(key, from.get(key));
	}

	/** Builds the node {@code source} link for an item: {@code {path, line}}, or {@code null}. */
	private Map<String, Object> source(Map<String, Object> item) {
		if (sourcePath == null) return null;
		List<Object> span = span(item);
		if (span == null) span = span(item, "node");
		if (span == null) return null;
		Map<String, Object> source = new LinkedHashMap<>();
		source.put("path", sourcePath);
		source.put("line", (int) coord(span, 0));
		return source;
	}

	/** Emits a {@code becomes} edge from each token to the smallest parse item whose span covers it. */
	private void becomesTokenToParse() {
		List<Map<String, Object>> tokens = stageItems("tokens");
		for (Map<String, Object> token : tokens) {
			List<Object> tokenSpan = span(token);
			Map<String, Object> smallest = null;
			long smallestSize = Long.MAX_VALUE;
			for (Map<String, Object> parse : parseItems) {
				List<Object> parseSpan = span(parse);
				if (covers(parseSpan, tokenSpan)) {
					long size = spanSize(parseSpan);
					if (size < smallestSize) {
						smallestSize = size;
						smallest = parse;
					}
				}
			}
			if (smallest != null) {
				edges.add(edge((String) token.get("id"), (String) smallest.get("id"), "becomes"));
			}
		}
	}

	/** Emits a {@code becomes} edge from each parse definition to its interpreted definition. */
	private void becomesParseDefToInterpreted() {
		List<Map<String, Object>> defs = stageItems("interpreted");
		for (Map<String, Object> parse : parseItems) {
			String id = (String) parse.get("id");
			if (id.indexOf('/', "parse/".length()) >= 0) continue;
			String name = id.substring("parse/".length());
			for (Map<String, Object> interp : defs) {
				String interpId = (String) interp.get("id");
				if (interpId.startsWith("def/") && interpId.endsWith("/" + name)) {
					edges.add(edge(id, interpId, "becomes"));
				}
			}
		}
	}

	/** Emits a {@code becomes} edge from the parse statement to each built record with an equal span. */
	private void becomesParseStatementToBuilt() {
		for (Map<String, Object> built : builtItems) {
			List<Object> nodeSpan = span(built, "node");
			if (nodeSpan == null) continue;
			Map<String, Object> match = equalSpanParseItem(nodeSpan);
			if (match != null) {
				edges.add(edge((String) match.get("id"), (String) built.get("id"), "becomes"));
			}
		}
	}

	/** Emits a {@code becomes} edge from a built record to each operation attributed to it (A6). */
	private void becomesBuiltToOperation() {
		for (Map.Entry<String, String> entry : attribution.entrySet()) {
			edges.add(edge(entry.getValue(), entry.getKey(), "becomes"));
		}
	}

	/**
	 * Emits a {@code reads} edge from each binding to the parse identifiers that name it.
	 *
	 * <p>Only {@code Identifier} items can name a binding. A {@code weight("key")} reference
	 * names a weight-dictionary key rather than a parameter binding, so it has no binding to
	 * read; an identifier inside its key expression is its own {@code Identifier} item and is
	 * linked like any other.</p>
	 */
	private void readsBindingToIdentifiers() {
		for (Map<String, Object> binding : stageItems("interpreted")) {
			String id = (String) binding.get("id");
			if (!id.startsWith("bind/")) continue;
			String name = id.substring("bind/".length());
			for (Map<String, Object> parse : parseItems) {
				if ("Identifier".equals(parse.get("kind")) && name.equals(parse.get("label"))) {
					edges.add(edge(id, (String) parse.get("id"), "reads"));
				}
			}
		}
	}

	/** Emits {@code flows} edges between consecutive built records at the same nesting level. */
	private void flowsBetweenBuiltRecords() {
		List<Object> stages = (List<Object>) payload.getOrDefault("stages", List.of());
		for (Object stageObj : stages) {
			Map<String, Object> stage = (Map<String, Object>) stageObj;
			if (!"built".equals(stage.get("id"))) continue;
			flowsAmong((List<Object>) stage.getOrDefault("items", List.of()));
		}
	}

	/** Links each built record to its successor sibling, then recurses into their children. */
	private void flowsAmong(List<Object> siblings) {
		for (int i = 0; i < siblings.size(); i++) {
			Map<String, Object> item = (Map<String, Object>) siblings.get(i);
			if (i + 1 < siblings.size()) {
				Map<String, Object> next = (Map<String, Object>) siblings.get(i + 1);
				edges.add(edge((String) item.get("id"), (String) next.get("id"), "flows"));
			}
			flowsAmong((List<Object>) item.getOrDefault("children", List.of()));
		}
	}

	/** Returns the first parse item whose span equals {@code target}, preferring a statement. */
	private Map<String, Object> equalSpanParseItem(List<Object> target) {
		Map<String, Object> fallback = null;
		for (Map<String, Object> parse : parseItems) {
			if (spanEquals(span(parse), target)) {
				if ("statement".equals(parseKind((String) parse.get("kind")))) return parse;
				if (fallback == null) fallback = parse;
			}
		}
		return fallback;
	}

	/** Returns the direct items of a stage, flattened (parse/built are also indexed during layout). */
	private List<Map<String, Object>> stageItems(String stageId) {
		List<Map<String, Object>> collected = new ArrayList<>();
		List<Object> stages = (List<Object>) payload.getOrDefault("stages", List.of());
		for (Object stageObj : stages) {
			Map<String, Object> stage = (Map<String, Object>) stageObj;
			if (stageId.equals(stage.get("id"))) {
				for (Object itemObj : (List<Object>) stage.getOrDefault("items", List.of())) {
					collected.add((Map<String, Object>) itemObj);
				}
			}
		}
		return collected;
	}

	/** Builds one envelope edge. */
	private static Map<String, Object> edge(String from, String to, String kind) {
		Map<String, Object> edge = new LinkedHashMap<>();
		edge.put("from", from);
		edge.put("to", to);
		edge.put("kind", kind);
		return edge;
	}

	/** Returns the item's {@code span}, or {@code null} when it carries none. */
	private static List<Object> span(Map<String, Object> item) {
		return (List<Object>) item.get("span");
	}

	/** Returns the item's span under {@code key} (e.g. {@code node} or {@code param}), or null. */
	private static List<Object> span(Map<String, Object> item, String key) {
		return (List<Object>) item.get(key);
	}

	/** Reads a numeric span coordinate. */
	private static long coord(List<Object> span, int index) {
		return ((Number) span.get(index)).longValue();
	}

	/** Returns whether {@code outer} covers {@code inner} as source spans. */
	private static boolean covers(List<Object> outer, List<Object> inner) {
		if (outer == null || inner == null) return false;
		return start(outer) <= start(inner) && end(inner) <= end(outer);
	}

	/** Returns whether two spans are identical. */
	private static boolean spanEquals(List<Object> a, List<Object> b) {
		if (a == null || b == null) return false;
		return start(a) == start(b) && end(a) == end(b);
	}

	/** Returns a span's size as covered positions, for choosing the smallest covering item. */
	private static long spanSize(List<Object> span) {
		return end(span) - start(span);
	}

	/** Packs a span's start line and column into one comparable position. */
	private static long start(List<Object> span) {
		return coord(span, 0) * 1_000_000L + coord(span, 1);
	}

	/** Packs a span's end line and column into one comparable position. */
	private static long end(List<Object> span) {
		return coord(span, 2) * 1_000_000L + coord(span, 3);
	}
}
