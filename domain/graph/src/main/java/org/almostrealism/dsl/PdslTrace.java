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

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Tree;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;
import org.almostrealism.model.WeightGroup;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An ordered, passive record of one PDSL processing run: how a {@code .pdsl} document became a
 * {@link Block} or {@link org.almostrealism.model.Model}. A trace is attached to a single
 * {@link PdslLoader} through constructor injection (the same non-static seam that already accepts
 * a primitive registrar), and the loader and interpreter call into it at stage boundaries only
 * when a trace is present. Every call is an observation of an already-built artefact, so a trace's
 * presence never changes what the pipeline builds — a {@code PdslLoader} with no trace behaves
 * exactly as it does without this class.
 *
 * <p>A trace holds references to what the pipeline produced and derives everything it reports from
 * them. It records, in order:</p>
 * <ol>
 *   <li><b>Source</b> — the document text and a label (its resource path or file name).</li>
 *   <li><b>Tokens</b> — each {@link PdslToken}'s type, value and position.</li>
 *   <li><b>Parse</b> — the {@link PdslNode.Program} and, per definition, its source span.</li>
 *   <li><b>Interpreted</b> — the definitions the interpreter sorted and the argument bindings in
 *       scope for the build (name to shape or kind; values are not recorded).</li>
 *   <li><b>Built</b> — each {@link Block} produced for each statement, nested as built, with its
 *       input/output {@link TraversalPolicy}, its weight shapes, and the parse node it came from.</li>
 *   <li><b>Compiled</b> — present only when the caller compiled a model and handed the result in.</li>
 * </ol>
 *
 * <p>The record types never evaluate a {@link io.almostrealism.relation.Producer} and build no
 * Producer graphs; they read shapes and structure off already-built objects. They are
 * orchestration metadata, not computation.</p>
 *
 * <p>A trace records one run and is single-use: build one dedicated loader per trace. The built
 * stage is assembled through a frame stack ({@link #enterStatement()}/{@link #exitStatement}) that
 * nests a statement's child blocks — the sub-blocks of a {@code product}, the body of a called
 * {@code layer} — beneath the statement that produced them. {@code for each channel}, whose
 * interpreter path may interpret a body more than once, is not represented faithfully by that
 * diff and is out of scope for this recorder.</p>
 */
public class PdslTrace {

	/** The source documents processed in this run, in the order the loader parsed them. */
	private final List<SourceDocument> documents = new ArrayList<>();

	/** The tokens of every parsed document, flattened in parse order. */
	private final List<TokenRecord> tokens = new ArrayList<>();

	/** The programs parsed in this run; a single-document load records exactly one. */
	private final List<PdslNode.Program> programs = new ArrayList<>();

	/** The definitions the interpreter sorted for the build, or empty until recorded. */
	private final List<DefinitionRecord> definitions = new ArrayList<>();

	/** The argument bindings in scope for the build, or empty until recorded. */
	private final List<BindingRecord> bindings = new ArrayList<>();

	/** The top-level block records of the build, filled as the interpreter builds. */
	private final List<BlockRecord> built = new ArrayList<>();

	/** The compiled stage, or {@code null} for a layer-only trace. */
	private CompiledStage compiled;

	/** The failure that ended this run early, or {@code null} when every stage completed. */
	private ErrorRecord error;

	/** Label applied to the next {@link #recordSource} call, set by the loader before a parse. */
	private String pendingLabel;

	/** Whether the interpreted stage has been recorded, so a nested build does not record it again. */
	private boolean interpretedRecorded;

	/** Frames under construction; each holds the child records and weight shapes of one statement. */
	private final Deque<Frame> frames = new ArrayDeque<>();

	/** Creates an empty trace, ready to be attached to one {@link PdslLoader}. */
	public PdslTrace() { }

	// ---- Recording (called by the loader and interpreter behind trace != null) ----

	/**
	 * Sets the label the next {@link #recordSource(String, String)} call applies to its document.
	 * The loader sets the resource path before parsing a classpath resource; an entry point sets a
	 * file or document name before parsing source text.
	 *
	 * @param label the document label, or {@code null}
	 */
	public void setPendingLabel(String label) { this.pendingLabel = label; }

	/**
	 * Records the source and token stages of one parsed document. Called by
	 * {@link PdslLoader#parse(String)} after the lexer has produced the tokens.
	 *
	 * @param label  the document label, or {@code null}; when {@code null} the pending label is used
	 * @param source the document text
	 */
	public void recordSource(String label, String source) {
		String resolved = label != null ? label : pendingLabel;
		pendingLabel = null;
		documents.add(new SourceDocument(resolved, source));
	}

	/**
	 * Records the token stage from the lexer output of the document most recently sourced.
	 *
	 * @param tokenList the tokens, in order
	 */
	public void recordTokens(List<PdslToken> tokenList) {
		for (PdslToken token : tokenList) {
			if (token.getType() == PdslToken.Type.EOF) continue;
			tokens.add(new TokenRecord(token));
		}
	}

	/**
	 * Records the parse stage from the parsed program of the document most recently sourced. A
	 * single-document load records one program; a load that resolves imports records one per
	 * document parsed.
	 *
	 * @param program the parsed program
	 */
	public void recordParse(PdslNode.Program program) {
		programs.add(program);
		if (!documents.isEmpty()) documents.get(documents.size() - 1).program = program;
	}

	/**
	 * Records the interpreted stage once per run: the definitions the interpreter sorted and the
	 * argument bindings of the build. A nested build (a called user layer) does not record it again.
	 *
	 * @param definitionRecords the sorted definitions
	 * @param args              the build's argument bindings (name to value)
	 */
	public void recordInterpreted(List<DefinitionRecord> definitionRecords, Map<String, Object> args) {
		if (interpretedRecorded) return;
		interpretedRecorded = true;
		definitions.addAll(definitionRecords);
		for (Map.Entry<String, Object> entry : args.entrySet()) {
			bindings.add(new BindingRecord(entry.getKey(), entry.getValue()));
		}
	}

	/**
	 * Begins recording the blocks a statement produces: pushes a frame that collects the child
	 * block records and weight shapes created while the statement is interpreted.
	 */
	public void enterStatement() {
		frames.push(new Frame());
	}

	/**
	 * Finishes recording a statement: pops its frame, builds a {@link BlockRecord} for the blocks it
	 * added (attributing them to {@code statement}'s node, with the frame's child records nested
	 * beneath), and appends the record to the enclosing frame — or to the top-level built list when
	 * the statement is at the top of a body.
	 *
	 * @param statement the statement just interpreted
	 * @param added     the blocks added to the target during the statement, in order
	 */
	public void exitStatement(PdslNode.Statement statement, List<Block> added) {
		Frame frame = frames.pop();
		if (added.isEmpty() && frame.children.isEmpty() && frame.weights.isEmpty()) {
			return;
		}
		sink().add(new BlockRecord(statement, added, frame.weights, frame.children));
	}

	/**
	 * Records the shape of a weight or parameter the interpreter resolved for the current statement.
	 * Called as each shaped argument of a function call is evaluated; attributed to the innermost
	 * statement under construction.
	 *
	 * @param shape the weight/parameter shape
	 */
	public void recordWeight(TraversalPolicy shape) {
		if (!frames.isEmpty() && shape != null) {
			frames.peek().weights.add(shape);
		}
	}

	/** Returns whether a statement is currently under construction (a frame is open). */
	public boolean inStatement() { return !frames.isEmpty(); }

	/**
	 * Returns how many records the statement under construction (or, outside any statement, the
	 * top-level built stage) holds so far: a mark for {@link #discardRecordsSince(int)}.
	 *
	 * @return the record count of the current sink
	 */
	public int recordCount() { return sink().size(); }

	/**
	 * Discards the records completed since {@link #recordCount()} returned {@code count}, for an
	 * attempt the interpreter abandoned and rebuilt another way (such as a vectorized
	 * {@code for each channel} body that was rejected part way). The abandoned blocks are not part
	 * of the build, so the trace neither reports them nor keeps them reachable.
	 *
	 * @param count the record count to return to
	 */
	public void discardRecordsSince(int count) {
		List<BlockRecord> records = sink();
		if (count < records.size()) records.subList(count, records.size()).clear();
	}

	/**
	 * Drops the reference every built record holds to its block, keeping the node, shapes and
	 * children it recorded, for a trace that outlives the blocks it observed (a dry-run build whose
	 * blocks were destroyed once it completed). Afterwards {@link BlockRecord#getBlock()} returns
	 * {@code null} for every record, so the trace never hands out a released block, while
	 * {@link #toPayload()} renders exactly what it rendered before.
	 */
	public void detachBlocks() {
		built.stream().flatMap(BlockRecord::all).forEach(BlockRecord::detach);
	}

	/**
	 * Records the compiled stage from a compiled model.
	 *
	 * @param stage the compiled stage
	 */
	public void recordCompiled(CompiledStage stage) { this.compiled = stage; }

	/**
	 * Records the failure that ended this run early. The {@code stage} is the processing phase the
	 * failure was caught in — {@code "tokens"} or {@code "parse"} for lexing and parsing,
	 * {@code "interpreted"} or {@code "built"} for interpretation and building, {@code "compiled"}
	 * for compilation — supplied by the caller that caught it, never derived from the exception type
	 * (the interpreter throws the same {@link PdslParseException} type the parser does). A non-positive
	 * {@code line} records an error with no source position. Only the first failure is kept.
	 *
	 * @param stage   the stage the failure was caught in
	 * @param message the failure message
	 * @param line    the one-based source line, or {@code 0} when unknown
	 * @param column  the one-based source column, or {@code 0} when unknown
	 */
	public void recordError(String stage, String message, int line, int column) {
		if (error == null) error = new ErrorRecord(stage, message, line, column);
	}

	/**
	 * Records a {@link PdslParseException} as the failure of {@code stage}, with the source position
	 * it carries. Only the first failure is kept.
	 *
	 * @param stage   the stage the failure was caught in
	 * @param failure the failure
	 */
	public void recordError(String stage, PdslParseException failure) {
		recordError(stage, failure.getMessage(), failure.getLine(), failure.getColumn());
	}

	/**
	 * Records an unchecked failure with no source position as the failure of {@code stage}: a build or
	 * compile failure that did not come from the PDSL parser or interpreter. Only the first failure is
	 * kept.
	 *
	 * @param stage   the stage the failure was caught in
	 * @param failure the failure
	 */
	public void recordError(String stage, RuntimeException failure) {
		String message = failure.getMessage() == null
				? failure.getClass().getSimpleName() : failure.getMessage();
		recordError(stage, message, 0, 0);
	}

	/** Returns the recorded failure, or {@code null} when every stage completed. */
	public ErrorRecord getError() { return error; }

	/** Returns the enclosing collection the next completed record is appended to. */
	private List<BlockRecord> sink() {
		return frames.isEmpty() ? built : frames.peek().children;
	}

	// ---- Accessors ----

	/** Returns the source documents, in parse order. */
	public List<SourceDocument> getSource() { return Collections.unmodifiableList(documents); }

	/** Returns the token records of every parsed document, flattened in parse order. */
	public List<TokenRecord> getTokens() { return Collections.unmodifiableList(tokens); }

	/** Returns the parsed programs; a single-document load returns one. */
	public List<PdslNode.Program> getParse() { return Collections.unmodifiableList(programs); }

	/** Returns the sorted definitions the interpreter recorded. */
	public List<DefinitionRecord> getDefinitions() { return Collections.unmodifiableList(definitions); }

	/** Returns the argument bindings of the build. */
	public List<BindingRecord> getBindings() { return Collections.unmodifiableList(bindings); }

	/** Returns the top-level built block records, each nesting the blocks it produced. */
	public List<BlockRecord> getBuilt() { return Collections.unmodifiableList(built); }

	/** Returns the compiled stage, or {@code null} for a layer-only trace. */
	public CompiledStage getCompiled() { return compiled; }

	// ---- Payload serialisation ----

	/**
	 * Renders this trace's stages to the {@code pdsl-trace} payload object: a plain map of JSON
	 * values ({@link String}, {@link Number}, {@link List}, {@link Map}) that a caller wraps in the
	 * shared visualisation envelope and serialises. The trace owns the rendering of its own stages;
	 * the envelope (schema, kind, generated stamp, nodes, edges, groups) is not a language-core
	 * concern and is added by the caller.
	 *
	 * <p>This rendering describes a single-document load: {@code document} is the first (and, for a
	 * load that resolves no {@code import}s, the only) source document, and the tokens and parse
	 * items of every recorded document are flattened into one {@code tokens} and one {@code parse}
	 * stage with no per-document attribution. A load that resolves imports records several documents;
	 * attributing each token and parse item to the document it came from (and emitting every
	 * document's text) is tracked as follow-up work, not supported here.</p>
	 *
	 * @return the payload as a map of plain JSON values
	 */
	public Map<String, Object> toPayload() {
		Map<String, Object> payload = new LinkedHashMap<>();
		if (!documents.isEmpty()) {
			SourceDocument doc = documents.get(0);
			Map<String, Object> document = new LinkedHashMap<>();
			document.put("label", doc.getLabel());
			document.put("text", doc.getText());
			payload.put("document", document);
		}

		List<Object> stages = new ArrayList<>();
		stages.add(stage("source", "Source", null));

		List<Object> tokenItems = new ArrayList<>();
		for (int i = 0; i < tokens.size(); i++) {
			TokenRecord token = tokens.get(i);
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("id", "tok/" + i);
			item.put("type", token.getType().name());
			item.put("value", token.getValue());
			item.put("span", span(token.getLine(), token.getColumn(),
					token.getEndLine(), token.getEndColumn()));
			tokenItems.add(item);
		}
		stages.add(stage("tokens", "Tokens", tokenItems));

		List<Object> parseItems = new ArrayList<>();
		for (PdslNode.Program program : programs) {
			for (PdslNode.Definition def : program.getDefinitions()) {
				parseItems.add(parseDefinitionItem(def));
			}
		}
		stages.add(stage("parse", "Parse tree", parseItems));

		List<Object> interpItems = new ArrayList<>();
		for (DefinitionRecord def : definitions) {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("id", "def/" + def.getKind() + "/" + def.getName());
			item.put("kind", def.getKind());
			item.put("label", def.getName());
			if (def.getNode() != null) item.put("span", spanOf(def.getNode()));
			interpItems.add(item);
		}
		for (BindingRecord binding : bindings) {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("id", "bind/" + binding.getName());
			item.put("kind", binding.getKind());
			if (binding.getShape() != null) item.put("shape", dims(binding.getShape()));
			PdslNode.Parameter param = parameterNamed(binding.getName());
			if (param != null) item.put("param", spanOf(param));
			interpItems.add(item);
		}
		stages.add(stage("interpreted", "Interpreted", interpItems));

		List<Object> builtItems = new ArrayList<>();
		for (int i = 0; i < built.size(); i++) {
			builtItems.add(blockItem(built.get(i), "block/" + i));
		}
		stages.add(stage("built", "Built blocks", builtItems));

		if (compiled != null) {
			stages.add(stage("compiled", "Compiled", compiled.toItems()));
		}

		payload.put("stages", stages);
		payload.put("documentCount", documents.size());
		if (error != null) payload.put("error", error.toPayload());
		return payload;
	}

	/**
	 * Returns the first formal parameter named {@code name} declared by any recorded definition, or
	 * {@code null} when none is. Used to place a binding beside the parameter declaration it satisfies
	 * in the interpreted stage; a parameter's declaration carries the span the binding takes its
	 * {@code param} position from.
	 */
	private PdslNode.Parameter parameterNamed(String name) {
		for (DefinitionRecord def : definitions) {
			if (def.getNode() == null) continue;
			for (PdslNode.Parameter param : def.getNode().getParameterNodes()) {
				if (param.getName().equals(name)) return param;
			}
		}
		return null;
	}

	/**
	 * Renders one top-level definition as a parse item whose children are every child node of the
	 * definition, in {@link PdslNode#getChildren()} order. A parameter takes the id
	 * {@code <def>/param/<name>} and the {@code i}th body statement {@code <def>/<i>}; any other child
	 * — a config entry, a data or state derivation, a layer's return shape — takes
	 * {@code <def>/expr/<n>}, numbered in order among those children.
	 */
	private Map<String, Object> parseDefinitionItem(PdslNode.Definition def) {
		String id = "parse/" + def.getName();
		Map<String, Object> item = parseItemShell(def, id, def.getName());
		Map<PdslNode, String> namedIds = new IdentityHashMap<>();
		for (PdslNode.Parameter param : def.getParameterNodes()) {
			namedIds.put(param, id + "/param/" + param.getName());
		}
		List<PdslNode.Statement> body = def.getBodyStatements();
		for (int i = 0; i < body.size(); i++) {
			namedIds.put(body.get(i), id + "/" + i);
		}
		List<Object> children = new ArrayList<>();
		int other = 0;
		for (PdslNode child : def.getChildren()) {
			String childId = namedIds.get(child);
			if (childId == null) childId = id + "/expr/" + other++;
			children.add(parseNodeItem(child, childId));
		}
		item.put("children", children);
		return item;
	}

	/** Renders a parse node and its children recursively; each child id extends the parent's path. */
	private Map<String, Object> parseNodeItem(PdslNode node, String id) {
		Map<String, Object> item = parseItemShell(node, id, node.getDisplayLabel());
		List<Object> children = new ArrayList<>();
		List<PdslNode> childNodes = node.getChildren();
		for (int i = 0; i < childNodes.size(); i++) {
			children.add(parseNodeItem(childNodes.get(i), id + "/" + i));
		}
		item.put("children", children);
		return item;
	}

	/** Builds the common fields of a parse item: id, kind (node type), label and source span. */
	private static Map<String, Object> parseItemShell(PdslNode node, String id, String label) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("id", id);
		item.put("kind", node.getClass().getSimpleName());
		item.put("label", label);
		item.put("span", spanOf(node));
		return item;
	}

	/** Builds one stage object of the payload. */
	private static Map<String, Object> stage(String id, String label, List<Object> items) {
		Map<String, Object> stage = new LinkedHashMap<>();
		stage.put("id", id);
		stage.put("label", label);
		if (items != null) stage.put("items", items);
		return stage;
	}

	/** Renders one built block record, recursing into its children. */
	private Map<String, Object> blockItem(BlockRecord record, String id) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("id", id);
		item.put("label", record.getLabel());
		if (record.getInputShape() != null) item.put("inputShape", dims(record.getInputShape()));
		if (record.getOutputShape() != null) item.put("outputShape", dims(record.getOutputShape()));
		if (!record.getWeightShapes().isEmpty()) {
			List<Object> weights = new ArrayList<>();
			for (TraversalPolicy weight : record.getWeightShapes()) weights.add(dims(weight));
			item.put("weights", weights);
		}
		item.put("node", spanOf(record.getNode()));
		List<Object> children = new ArrayList<>();
		for (int i = 0; i < record.getChildren().size(); i++) {
			children.add(blockItem(record.getChildren().get(i), id + "/" + i));
		}
		item.put("children", children);
		return item;
	}

	// ---- Outline rendering ----

	/**
	 * Renders the built stage as a plain text outline, one line per statement in the order the
	 * blocks were built (the order data passes through them): the first source line of the
	 * statement ({@code ...} appended when the statement goes on), its input and output shapes as
	 * per-axis lengths ({@code [rows, frames]}, {@code ?} when unknown) and its source line. Records
	 * built within a statement are indented beneath it and numbered after it ({@code 2.1.},
	 * {@code 2.2.}). When the statement has several inline blocks (the arms of a {@code product} or
	 * of an accumulation), its records are grouped under a heading per arm ({@code branch 1 of 2:}),
	 * by the arm whose span {@link PdslNode#encloses encloses} them (a record written outside every
	 * arm is listed without a heading and numbered after the arms, so every number is unique); how
	 * the arms' outputs combine is the statement's own, shown on its line. A statement built more
	 * than once at one level (the body of a {@code for each channel} built per channel) is listed
	 * once with the number of times.
	 *
	 * <p>This is the compact, readable counterpart of the {@code built} stage of
	 * {@link #toPayload()}: the same records, shapes and spans, for a reader rather than a
	 * visualiser. Each statement is quoted from the document it was parsed from; one from an
	 * imported document also names that document beside its line, and one whose document was not
	 * recorded is named by its {@link BlockRecord#getLabel() label}.</p>
	 *
	 * @return the outline lines, empty when nothing was built
	 */
	public List<String> outline() {
		List<String> out = new ArrayList<>();
		appendOutline(out, built, null, "", "");
		return out;
	}

	/**
	 * Returns the document a parse node came from: the one whose parsed program holds that node.
	 *
	 * @param node the node
	 * @return the document, or {@code null} when no recorded document holds the node
	 */
	private SourceDocument documentOf(PdslNode node) {
		return documents.stream().filter(document -> document.holds(node)).findFirst().orElse(null);
	}

	/**
	 * Returns the source text of a parse node, exactly as written in the document it was parsed
	 * from (comments within its span included).
	 *
	 * @param node the node
	 * @return the text, or {@code null} when no recorded document holds the node
	 */
	public String textOf(PdslNode node) {
		SourceDocument document = documentOf(node);
		return document == null ? null : document.textOf(node);
	}

	/**
	 * Appends one level of the {@link #outline()}: the distinct statements among {@code records},
	 * in order, grouped by the inline block of {@code parent} each belongs to when it has several.
	 *
	 * @param out     the outline lines
	 * @param records the records of this level
	 * @param parent  the statement these records were built within, or {@code null} at the top
	 * @param number  the number of the enclosing statement, such as {@code "2."}, or empty
	 * @param indent  the indentation of this level
	 */
	private void appendOutline(List<String> out, List<BlockRecord> records, PdslNode parent,
							   String number, String indent) {
		List<PdslNode> arms = parent == null ? List.of() : parent.getChildren().stream()
				.filter(PdslNode.InlineBlock.class::isInstance).toList();

		Map<PdslNode, Integer> builds = new IdentityHashMap<>();
		List<BlockRecord> distinct = new ArrayList<>();
		for (BlockRecord record : records) {
			if (builds.merge(record.getNode(), 1, Integer::sum) == 1) distinct.add(record);
		}

		// Statements outside every arm are numbered after the arms, so no number is given twice
		int[] armPositions = new int[arms.size()];
		int position = arms.size() > 1 ? arms.size() : 0;
		int arm = -1;
		for (BlockRecord record : distinct) {
			int a = arms.size() > 1 ? armOf(arms, record.getNode()) : -1;
			if (a != arm) {
				arm = a;
				if (arm >= 0) out.add(indent + "branch " + (arm + 1) + " of " + arms.size() + ":");
			}

			String recordIndent = arm >= 0 ? indent + "  " : indent;
			String recordNumber = number + (arm >= 0 ? (arm + 1) + "." + (++armPositions[arm]) : ++position) + ".";
			out.add(recordIndent + recordNumber + " " + outlineLine(record, builds.get(record.getNode())));
			appendOutline(out, record.getChildren(), record.getNode(), recordNumber, recordIndent + "  ");
		}
	}

	/**
	 * Returns the index of the inline block that encloses a statement, or {@code -1}.
	 *
	 * @param arms      the inline blocks
	 * @param statement the statement
	 * @return the index
	 */
	private static int armOf(List<PdslNode> arms, PdslNode statement) {
		for (int i = 0; i < arms.size(); i++) {
			if (arms.get(i).encloses(statement)) return i;
		}
		return -1;
	}

	/**
	 * Describes one statement of the {@link #outline()}: the first line of its source (marked when
	 * the statement goes on), its shapes, its line, and how many times it was built when more than
	 * once.
	 *
	 * @param record the statement's record
	 * @param builds how many times the statement was built at its level
	 * @return the description
	 */
	private String outlineLine(BlockRecord record, int builds) {
		PdslNode.Statement node = record.getNode();
		int line = node.getLine();
		SourceDocument document = documentOf(node);
		String text = document == null ? record.getLabel()
				: PdslLexer.lines(document.textOf(node)).get(0).trim();
		if (node.getEndLine() > line) text = text + " ...";

		StringBuilder description = new StringBuilder(text);
		if (record.getInputShape() != null || record.getOutputShape() != null) {
			description.append("  ").append(outlineDims(record.getInputShape()))
					.append(" -> ").append(outlineDims(record.getOutputShape()));
		}
		description.append("  (line ").append(line);
		if (document != null && document != documents.get(0)) {
			description.append(" of ").append(document.getLabel());
		}
		if (builds > 1) description.append(", built ").append(builds).append(" times");
		return description.append(')').toString();
	}

	/**
	 * Writes a shape's per-axis lengths as the {@link #outline()} shows them.
	 *
	 * @param shape the shape, or {@code null}
	 * @return for example {@code [4, 1024]}, or {@code ?} when unknown
	 */
	private static String outlineDims(TraversalPolicy shape) {
		return shape == null ? "?" : dims(shape).toString();
	}

	/** Renders a node's source span as {@code [startLine, startColumn, endLine, endColumn]}. */
	private static List<Object> spanOf(PdslNode node) {
		return span(node.getLine(), node.getColumn(), node.getEndLine(), node.getEndColumn());
	}

	/** Builds a span list from its four coordinates. */
	private static List<Object> span(int startLine, int startColumn, int endLine, int endColumn) {
		List<Object> span = new ArrayList<>(4);
		span.add(startLine);
		span.add(startColumn);
		span.add(endLine);
		span.add(endColumn);
		return span;
	}

	/** Renders a shape as a list of its per-axis lengths. */
	private static List<Object> dims(TraversalPolicy shape) {
		List<Object> dims = new ArrayList<>(shape.getDimensions());
		for (int i = 0; i < shape.getDimensions(); i++) dims.add(shape.length(i));
		return dims;
	}

	// ---- Stage record types ----

	/** The frame of one statement under construction: its child records and weight shapes. */
	private static final class Frame {
		/** The block records produced while interpreting the statement, in order. */
		private final List<BlockRecord> children = new ArrayList<>();
		/** The weight/parameter shapes resolved for the statement, in order. */
		private final List<TraversalPolicy> weights = new ArrayList<>();
	}

	/** One source document: its label, its text and, once parsed, its program. */
	public static final class SourceDocument {
		/** The document label (resource path or file name), or {@code null}. */
		private final String label;
		/** The document text. */
		private final String text;
		/** The program parsed from the text, or {@code null} until (or unless) it parsed. */
		private PdslNode.Program program;

		/**
		 * @param label the document label, or {@code null}
		 * @param text  the document text
		 */
		public SourceDocument(String label, String text) {
			this.label = label;
			this.text = text;
		}

		/** Returns the document label, or {@code null}. */
		public String getLabel() { return label; }

		/** Returns the document text. */
		public String getText() { return text; }

		/**
		 * Returns the document's lines, so that line {@code n} of a source span is element
		 * {@code n - 1}; empty when the document has no text.
		 *
		 * @return the lines
		 */
		public List<String> getLines() {
			return text == null ? List.of() : PdslLexer.lines(text);
		}

		/**
		 * Returns whether a node is part of the program parsed from this document.
		 *
		 * @param node the node
		 * @return true when this document's parse tree holds that very node
		 */
		private boolean holds(PdslNode node) {
			return program != null && program.children().anyMatch(n -> n == node);
		}

		/**
		 * Returns the text of a node of this document, from its start to its end position.
		 *
		 * @param node a node this document {@link #holds}
		 * @return the text
		 */
		private String textOf(PdslNode node) {
			List<String> span = new ArrayList<>(getLines().subList(node.getLine() - 1, node.getEndLine()));
			int last = span.size() - 1;
			span.set(last, span.get(last).substring(0, node.getEndColumn() - 1));
			span.set(0, span.get(0).substring(node.getColumn() - 1));
			return String.join("\n", span);
		}
	}

	/** One token: its type, value and start position. */
	public static final class TokenRecord {
		/** The token type. */
		private final PdslToken.Type type;
		/** The token's textual value. */
		private final String value;
		/** The token's one-based start line. */
		private final int line;
		/** The token's one-based start column. */
		private final int column;
		/** The token's one-based end line. */
		private final int endLine;
		/** The token's one-based end column, one past the last character of its lexeme. */
		private final int endColumn;

		/**
		 * @param token the lexer token this record observes
		 */
		public TokenRecord(PdslToken token) {
			this.type = token.getType();
			this.value = token.getValue();
			this.line = token.getLine();
			this.column = token.getColumn();
			this.endLine = token.getEndLine();
			this.endColumn = token.getEndColumn();
		}

		/** Returns the token type. */
		public PdslToken.Type getType() { return type; }

		/** Returns the token's textual value. */
		public String getValue() { return value; }

		/** Returns the one-based start line. */
		public int getLine() { return line; }

		/** Returns the one-based start column. */
		public int getColumn() { return column; }

		/** Returns the one-based end line. */
		public int getEndLine() { return endLine; }

		/** Returns the one-based end column, one past the last character of the lexeme. */
		public int getEndColumn() { return endColumn; }
	}

	/** One sorted definition: its kind, name and defining node. */
	public static final class DefinitionRecord {
		/** The definition kind: {@code layer}, {@code model}, {@code config}, {@code data} or {@code state}. */
		private final String kind;
		/** The definition name. */
		private final String name;
		/** The defining parse node. */
		private final PdslNode.Definition node;

		/**
		 * @param kind the definition kind
		 * @param name the definition name
		 * @param node the defining parse node
		 */
		public DefinitionRecord(String kind, String name, PdslNode.Definition node) {
			this.kind = kind;
			this.name = name;
			this.node = node;
		}

		/** Returns the definition kind. */
		public String getKind() { return kind; }

		/** Returns the definition name. */
		public String getName() { return name; }

		/** Returns the defining parse node. */
		public PdslNode.Definition getNode() { return node; }
	}

	/** One argument binding in scope for the build: its name, kind and shape (when it has one). */
	public static final class BindingRecord {
		/** The bound parameter name. */
		private final String name;
		/** The binding kind: {@code weight}, {@code producer}, {@code scalar}, {@code weights} or {@code value}. */
		private final String kind;
		/** The bound value's shape, or {@code null} for a value with no shape. */
		private final TraversalPolicy shape;

		/**
		 * Records a binding by inspecting {@code value}'s kind and shape; the value itself is not kept.
		 *
		 * @param name  the parameter name
		 * @param value the bound value
		 */
		public BindingRecord(String name, Object value) {
			this.name = name;
			if (value instanceof Shape) {
				this.kind = value instanceof PackedCollection ? "weight" : "producer";
				this.shape = ((Shape<?>) value).getShape();
			} else if (value instanceof WeightGroup) {
				this.kind = "weights";
				this.shape = null;
			} else if (value instanceof Number) {
				this.kind = "scalar";
				this.shape = null;
			} else {
				this.kind = "value";
				this.shape = null;
			}
		}

		/** Returns the parameter name. */
		public String getName() { return name; }

		/** Returns the binding kind. */
		public String getKind() { return kind; }

		/** Returns the bound value's shape, or {@code null}. */
		public TraversalPolicy getShape() { return shape; }
	}

	/**
	 * One built block attributed to the statement that produced it, holding the block and its parse
	 * node by reference so a consumer can ask the node for its span and read the block's shapes
	 * without the trace duplicating either.
	 *
	 * <p>A statement may append several blocks (a {@code for} or {@code stack} loop appends its body
	 * once per iteration). The record then describes the statement as a whole: its input shape is
	 * that of the first block it appended, its output shape that of the last, and the last block is
	 * the representative {@link #getBlock() block}.</p>
	 *
	 * <p>A block record <em>is a</em> {@link Tree} of block records: each record owns the ordered
	 * list of records built within its statement ({@link #getChildren()}, the
	 * {@link io.almostrealism.relation.Parent} contract) — the sub-blocks of a {@code product}, the
	 * body of a called {@code layer} — so the tree operations of {@code base/relation} apply to a
	 * build directly: {@link Tree#children()} streams every record of a statement's build in the
	 * order it was built, {@link Tree#countNodes()} counts them and {@link Tree#treeDepth()} measures
	 * how deeply calls nest. This mirrors the parse tree, {@link PdslNode}, which is a
	 * {@code Tree<PdslNode>} for the same reason. Edges run from a record to its children, so
	 * {@link #neighbors(BlockRecord)} of a record is its child list. The {@link #getBuilt() built}
	 * stage of a trace is a list of root records, so a whole trace is a forest of these trees.</p>
	 */
	public static final class BlockRecord implements Tree<BlockRecord> {
		/** The statement node that produced this block. */
		private final PdslNode.Statement node;
		/**
		 * The representative block, or {@code null} when the statement added none (e.g. a plain
		 * {@code let}) or the trace was {@link PdslTrace#detachBlocks() detached} from its blocks.
		 */
		private Block block;
		/** The input shape of the first block the statement appended, or {@code null} when there is none. */
		private final TraversalPolicy inputShape;
		/** The output shape of the last block the statement appended, or {@code null} when there is none. */
		private final TraversalPolicy outputShape;
		/** The weight/parameter shapes resolved for the statement. */
		private final List<TraversalPolicy> weightShapes;
		/** The block records produced within this statement, nested beneath it. */
		private final List<BlockRecord> children;

		/**
		 * @param node    the producing statement node
		 * @param added   the blocks the statement appended, in order (possibly empty)
		 * @param weights the weight/parameter shapes resolved for the statement
		 * @param children the nested child records
		 */
		BlockRecord(PdslNode.Statement node, List<Block> added,
					List<TraversalPolicy> weights, List<BlockRecord> children) {
			this.node = node;
			this.block = added.isEmpty() ? null : added.get(added.size() - 1);
			this.inputShape = added.isEmpty() ? null : added.get(0).getInputShape();
			this.outputShape = block == null ? null : block.getOutputShape();
			this.weightShapes = Collections.unmodifiableList(new ArrayList<>(weights));
			this.children = Collections.unmodifiableList(new ArrayList<>(children));
		}

		/** Returns the statement node that produced this block. */
		public PdslNode.Statement getNode() { return node; }

		/**
		 * Returns the representative block, or {@code null} when the statement added none or the
		 * trace was {@link PdslTrace#detachBlocks() detached} from its blocks.
		 */
		public Block getBlock() { return block; }

		/** Drops this record's block reference; {@link PdslTrace#detachBlocks()} visits every record. */
		private void detach() { block = null; }

		/** Returns the statement's input shape (that of its first appended block), or {@code null}. */
		public TraversalPolicy getInputShape() { return inputShape; }

		/** Returns the statement's output shape (that of its last appended block), or {@code null}. */
		public TraversalPolicy getOutputShape() { return outputShape; }

		/** Returns the weight/parameter shapes resolved for the statement. */
		public List<TraversalPolicy> getWeightShapes() { return weightShapes; }

		/**
		 * Returns the nested child records, in the order they were built. This is the
		 * {@link io.almostrealism.relation.Parent#getChildren()} member of the {@link Tree}
		 * contract, narrowed covariantly to an ordered {@link List}.
		 */
		@Override
		public List<BlockRecord> getChildren() { return children; }

		/**
		 * Returns the children of {@code record}: tree edges are directed from a record to the
		 * records built within it, which is the meaning the {@link io.almostrealism.relation.Graph}
		 * contract gives a tree's neighbors.
		 *
		 * @param record the record whose neighbors to return
		 * @return the record's child records
		 */
		@Override
		public Collection<BlockRecord> neighbors(BlockRecord record) {
			return record.getChildren();
		}

		/** Returns a human-readable label: the called function for an expression, else the statement kind. */
		public String getLabel() {
			if (node instanceof PdslNode.ExpressionStatement) {
				PdslNode.Expression expr = ((PdslNode.ExpressionStatement) node).getExpression();
				if (expr instanceof PdslNode.FunctionCall) {
					return ((PdslNode.FunctionCall) expr).getName();
				}
			}
			return node.getClass().getSimpleName();
		}
	}

	/**
	 * The compiled form of a model: the operation-list structure read off the compiled model, and
	 * (when the caller compiled with a profile) the operation tree with its generated source. The
	 * compiled artefacts are supplied as already-rendered items so the language core does not depend
	 * on the compilation or profiling types.
	 */
	public static final class CompiledStage {
		/** The already-rendered compiled items (operation tree), as plain JSON values. */
		private final List<Object> items;

		/**
		 * @param items the compiled items, as plain JSON values
		 */
		public CompiledStage(List<Object> items) {
			this.items = Collections.unmodifiableList(new ArrayList<>(items));
		}

		/** Returns the compiled items as plain JSON values. */
		public List<Object> toItems() { return new ArrayList<>(items); }
	}

	/** One recorded failure: the stage it was caught in, its message and its source position. */
	public static final class ErrorRecord {
		/** The stage the failure was caught in. */
		private final String stage;
		/** The failure message. */
		private final String message;
		/** The one-based source line, or {@code 0} when unknown. */
		private final int line;
		/** The one-based source column, or {@code 0} when unknown. */
		private final int column;

		/**
		 * @param stage   the stage the failure was caught in
		 * @param message the failure message
		 * @param line    the one-based source line, or {@code 0} when unknown
		 * @param column  the one-based source column, or {@code 0} when unknown
		 */
		ErrorRecord(String stage, String message, int line, int column) {
			this.stage = stage;
			this.message = message;
			this.line = line;
			this.column = column;
		}

		/** Returns the stage the failure was caught in. */
		public String getStage() { return stage; }

		/** Returns the failure message. */
		public String getMessage() { return message; }

		/** Returns the one-based source line, or {@code 0} when unknown. */
		public int getLine() { return line; }

		/** Returns the one-based source column, or {@code 0} when unknown. */
		public int getColumn() { return column; }

		/**
		 * Renders this error as the payload's {@code error} object: its stage, message, and — when a
		 * position is known — a zero-width source {@code span} at that position.
		 *
		 * @return the error object as plain JSON values
		 */
		public Map<String, Object> toPayload() {
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("stage", stage);
			payload.put("message", message);
			if (line > 0) payload.put("span", span(line, column, line, column));
			return payload;
		}
	}
}
