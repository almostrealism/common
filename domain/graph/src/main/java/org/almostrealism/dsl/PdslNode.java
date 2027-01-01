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

import io.almostrealism.relation.Tree;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Abstract syntax tree (AST) nodes for the Producer DSL.
 * All node types are defined as static inner classes for
 * cohesive grouping.
 *
 * <p>A parse node <em>is a</em> {@link Tree} of parse nodes: every node owns an ordered list of
 * child nodes ({@link #getChildren()}, the {@link io.almostrealism.relation.Parent} contract), so
 * a parsed {@link Program} is the root of an ordered tree whose leaves are the nodes with no
 * sub-statements or sub-expressions, such as literals, identifiers, imports and weight
 * references. Because the AST is stated through the general tree vocabulary of
 * {@code base/relation}, the tree operations every {@link Tree} has apply to it directly:
 * {@link Tree#children()} streams the whole subtree in source pre-order, {@link Tree#countNodes()}
 * counts it, and {@link Tree#treeDepth()} measures its nesting, without each PDSL tool
 * re-deriving the children of every node type.</p>
 *
 * <p>As a {@link io.almostrealism.relation.Graph}, the edges of the tree are directed from a
 * node to its children, so {@link #neighbors(PdslNode)} of a node is its child list.
 * {@link io.almostrealism.relation.Parent#generate(List)} keeps the interface default: parse
 * nodes are built by {@link PdslParser}, never rebuilt from a replacement child list.</p>
 *
 * @see Tree
 */
public abstract class PdslNode implements Tree<PdslNode> {

	/** Source line number of this node, used for error reporting. */
	private final int line;

	/** Source column number of this node, used for error reporting. */
	private final int column;

	/**
	 * One-based source line where this node's span ends. Defaults to {@link #line} so a node whose
	 * end is never set reports a zero-width span at its start rather than a wrong one. It is pure
	 * additive metadata — the AST's node types, fields, values and nesting are unaffected by it — so
	 * recording it does not change any parse result.
	 */
	private int endLine;

	/** One-based source column just past the last character of this node's span; defaults to {@link #column}. */
	private int endColumn;

	/**
	 * Constructs a node with source location information. The span end defaults to the start until
	 * {@link #spanTo(PdslToken)} widens it to the last token the node's production consumed.
	 *
	 * @param line   one-based source line number
	 * @param column one-based source column number
	 */
	protected PdslNode(int line, int column) {
		this.line = line;
		this.column = column;
		this.endLine = line;
		this.endColumn = column;
	}

	/** Source line number for error reporting. */
	public int getLine() { return line; }

	/** Source column number for error reporting. */
	public int getColumn() { return column; }

	/** One-based line where this node's source span ends; the start line until {@link #spanTo} widens it. */
	public int getEndLine() { return endLine; }

	/** One-based column just past the last character of this node's span; the start column until {@link #spanTo} widens it. */
	public int getEndColumn() { return endColumn; }

	/**
	 * Returns whether {@code other} starts within this node's source span: at or after this node's
	 * start and before its end, which is the position just past its last character. A statement
	 * written inside a block starts within it; one written directly after the block does not.
	 *
	 * @param other the node to place
	 * @return true when {@code other}'s start lies within this node's span
	 */
	public boolean encloses(PdslNode other) {
		return comparePositions(line, column, other.getLine(), other.getColumn()) <= 0
				&& comparePositions(other.getLine(), other.getColumn(), endLine, endColumn) < 0;
	}

	/**
	 * Compares two one-based source positions.
	 *
	 * @param line1   the first position's line
	 * @param column1 the first position's column
	 * @param line2   the second position's line
	 * @param column2 the second position's column
	 * @return negative, zero or positive as the first position is before, at or after the second
	 */
	private static int comparePositions(int line1, int column1, int line2, int column2) {
		return line1 != line2 ? Integer.compare(line1, line2) : Integer.compare(column1, column2);
	}

	/**
	 * Widens this node's span to end at {@code last}, the final token its production consumed. The
	 * end is the token's own end position, which covers the whole lexeme even when the token's value
	 * is narrower than its source text (a string literal drops its quotes and may unescape). Called
	 * by {@link PdslParser} after a node is constructed; it adds metadata only and never alters the
	 * node's value, so a tree built with it is structurally identical to one built without it.
	 *
	 * @param last the last token consumed for this node's production
	 */
	void spanTo(PdslToken last) {
		this.endLine = last.getEndLine();
		this.endColumn = last.getEndColumn();
	}

	/**
	 * Returns this node's child nodes in source order: the sub-statements and sub-expressions it
	 * contains. A leaf (a literal, an identifier) has none. This is the structural traversal a
	 * consumer walks to describe a parse tree — the trace's parse stage, and any later PDSL tool that
	 * needs the tree's shape — without each consumer re-deriving the children of every node type.
	 *
	 * <p>This is the {@link io.almostrealism.relation.Parent#getChildren()} member of the
	 * {@link Tree} contract, narrowed covariantly to an ordered {@link List}.</p>
	 *
	 * @return the child nodes in source order, or an empty list for a leaf
	 */
	@Override
	public List<PdslNode> getChildren() {
		return Collections.emptyList();
	}

	/**
	 * Returns the nodes {@code node} has an edge to in this parse tree: its children, in source
	 * order. Tree edges are directed from a node to its children, which is the meaning the
	 * {@link io.almostrealism.relation.Graph} contract gives a tree's neighbors.
	 *
	 * @param node the node whose neighbors to return
	 * @return the children of {@code node}, or an empty list for a leaf
	 */
	@Override
	public Collection<PdslNode> neighbors(PdslNode node) {
		return node.getChildren();
	}

	/**
	 * Returns a short human-readable label for this node: the called function for a
	 * {@link FunctionCall}, the name for an {@link Identifier}, the operator for an operation, the
	 * literal value for a literal, and the node's type name otherwise. Used to label a parse item in
	 * the trace and wherever a parse node is shown to a developer.
	 *
	 * @return the display label
	 */
	public String getDisplayLabel() {
		return getClass().getSimpleName();
	}

	/**
	 * Builds a {@link #getChildren()} result by concatenating the given groups of children in
	 * order, skipping any group that is {@code null}. Each group is an ordered list of this node's
	 * children — its statement body, its argument expressions, a single optional expression wrapped
	 * as a one-element list, and so on — so an override states its children as a single expression
	 * without repeating the list-building boilerplate.
	 *
	 * @param groups the ordered child groups
	 * @return the concatenated, unmodifiable child list
	 */
	protected static List<PdslNode> childNodes(List<? extends PdslNode>... groups) {
		List<PdslNode> collected = new ArrayList<>();
		for (List<? extends PdslNode> group : groups) {
			if (group != null) collected.addAll(group);
		}
		return Collections.unmodifiableList(collected);
	}

	/** Wraps a single, possibly {@code null}, child as an ordered group for {@link #childNodes}. */
	protected static List<PdslNode> only(PdslNode child) {
		return child == null ? Collections.emptyList() : Collections.singletonList(child);
	}

	// ---- Top-level structures ----

	/** A complete PDSL program: the resources it imports and its own definitions. */
	public static class Program extends PdslNode {
		/** Classpath resources this program imports, in source order; empty when it imports none. */
		private final List<Import> imports;

		/** Top-level definitions (layers, models, configs) that make up this program. */
		private final List<Definition> definitions;

		/**
		 * Constructs a program node with no imports.
		 *
		 * @param definitions Top-level definitions in source order
		 */
		public Program(List<Definition> definitions) {
			this(Collections.emptyList(), definitions);
		}

		/**
		 * Constructs a program node from its imports and top-level definitions.
		 *
		 * <p>Both lists are stored as unmodifiable copies so a parsed program cannot be
		 * structurally altered after construction. This is what makes it safe for
		 * {@link PdslLoader#parseResource(String)} to cache and share one parsed program
		 * across every build: a caller of {@link #getDefinitions()} cannot corrupt the
		 * shared instance for later loads.</p>
		 *
		 * @param imports     Imported resource references in source order
		 * @param definitions Top-level definitions in source order
		 */
		public Program(List<Import> imports, List<Definition> definitions) {
			super(1, 1);
			this.imports = Collections.unmodifiableList(new ArrayList<>(imports));
			this.definitions = Collections.unmodifiableList(new ArrayList<>(definitions));
		}

		/** Returns the ordered, unmodifiable list of imported resource references. */
		public List<Import> getImports() { return imports; }

		/** Returns the ordered, unmodifiable list of top-level definitions. */
		public List<Definition> getDefinitions() { return definitions; }

		/**
		 * Returns the layer this program defines under the given name.
		 *
		 * @param name the layer name
		 * @return the first layer with that name, or {@code null} when the program defines none
		 */
		public LayerDef getLayer(String name) {
			return definitions.stream()
					.filter(LayerDef.class::isInstance).map(LayerDef.class::cast)
					.filter(layer -> layer.getName().equals(name))
					.findFirst().orElse(null);
		}

		/**
		 * Returns the program's imports followed by its definitions, in source order, so a parsed
		 * program is the root of the whole parse tree.
		 */
		@Override
		public List<PdslNode> getChildren() {
			return childNodes(imports, definitions);
		}
	}

	/**
	 * An {@code import "resource"} statement declaring that this program depends on the
	 * definitions of another {@code .pdsl} asset. The resource is the same absolute classpath
	 * path a Java caller would pass to {@link PdslLoader#parseResource(String)}; the loader
	 * resolves imports transitively so a caller need only name the asset it builds from.
	 */
	public static class Import extends PdslNode {
		/** Absolute classpath resource path of the imported {@code .pdsl} asset. */
		private final String resource;

		/**
		 * Constructs an import node.
		 *
		 * @param resource Absolute classpath path of the imported resource
		 * @param line     Source line number
		 * @param column   Source column number
		 */
		public Import(String resource, int line, int column) {
			super(line, column);
			this.resource = resource;
		}

		/** Returns the absolute classpath resource path of the imported asset. */
		public String getResource() { return resource; }
	}

	/** Base class for top-level definitions (layer, model, config). */
	public abstract static class Definition extends PdslNode {
		/** The reserved word that introduces this definition. */
		private final PdslToken.Type keyword;

		/** Identifier name given to this definition in the PDSL source. */
		private final String name;

		/**
		 * Constructs a definition node.
		 *
		 * @param keyword The reserved word that introduces this kind of definition
		 * @param name    Identifier name as declared in the source
		 * @param line    Source line number
		 * @param column  Source column number
		 */
		protected Definition(PdslToken.Type keyword, String name, int line, int column) {
			super(line, column);
			this.keyword = keyword;
			this.name = name;
		}

		/** Returns the reserved word that introduces this definition, such as {@link PdslToken.Type#LAYER}. */
		public PdslToken.Type getKeyword() { return keyword; }

		/** Returns the definition's identifier name. */
		public String getName() { return name; }

		/**
		 * Returns this definition's formal parameter declarations, or an empty list for a definition
		 * kind that declares none. A consumer that walks a definition's parts — the trace's parse
		 * stage, giving each parameter a stable {@code param/<name>} path distinct from the statement
		 * indices — reads parameters and body through these two accessors rather than casting to the
		 * concrete definition type.
		 *
		 * @return the parameter declarations in source order
		 */
		public List<Parameter> getParameterNodes() { return Collections.emptyList(); }

		/**
		 * Returns this definition's statement body, or an empty list for a definition kind that has
		 * none (a {@code config} or {@code data} block).
		 *
		 * @return the body statements in source order
		 */
		public List<Statement> getBodyStatements() { return Collections.emptyList(); }
	}

	/** A config block defining named constants. */
	public static class ConfigDef extends Definition {
		/** Named constant entries in this config block, mapping name to value expression. */
		private final Map<String, Expression> entries;

		/**
		 * Constructs a config definition node.
		 *
		 * @param name    Config block name
		 * @param entries Map of constant names to their value expressions
		 * @param line    Source line number
		 * @param column  Source column number
		 */
		public ConfigDef(String name, Map<String, Expression> entries, int line, int column) {
			super(PdslToken.Type.CONFIG, name, line, column);
			this.entries = entries;
		}

		/** Returns the named constant entries in this config block. */
		public Map<String, Expression> getEntries() { return entries; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(new ArrayList<>(entries.values()));
		}
	}

	/**
	 * A data block declaring external weight inputs and derived zero-copy sub-views.
	 *
	 * <p>Data blocks are top-level definitions. When a layer or model is built,
	 * all data blocks in the program are pre-populated into the environment before
	 * the layer body is interpreted. Parameter declarations ({@code name: type})
	 * are satisfied from caller-supplied arguments; derivations ({@code name = expr})
	 * are evaluated in declaration order, with earlier entries visible to later ones.</p>
	 *
	 * <p>Example:
	 * <pre>
	 * data gru_weights {
	 *     weight_ih: weight
	 *     input_size: int
	 *     hidden_size: int
	 *
	 *     w_ir = range(weight_ih, [hidden_size, input_size], 0)
	 *     w_iz = range(weight_ih, [hidden_size, input_size], hidden_size * input_size)
	 * }
	 * </pre>
	 * </p>
	 */
	public static class DataDef extends Definition {
		/** External input declarations in the order they appear in source. */
		private final List<Parameter> parameters;

		/**
		 * Derived bindings in declaration order.
		 * Earlier entries are visible when evaluating later expressions.
		 */
		private final Map<String, Expression> derivations;

		/**
		 * Constructs a data block definition.
		 *
		 * @param name        data block name
		 * @param parameters  external input declarations
		 * @param derivations derived bindings, in declaration order
		 * @param line        source line number
		 * @param column      source column number
		 */
		public DataDef(String name, List<Parameter> parameters,
					   Map<String, Expression> derivations,
					   int line, int column) {
			this(PdslToken.Type.DATA, name, parameters, derivations, line, column);
		}

		/** Constructs the definition of a kind of data block that {@code keyword} introduces. */
		protected DataDef(PdslToken.Type keyword, String name, List<Parameter> parameters,
						  Map<String, Expression> derivations, int line, int column) {
			super(keyword, name, line, column);
			this.parameters = parameters;
			this.derivations = derivations;
		}

		/** Returns the external input declarations. */
		public List<Parameter> getParameters() { return parameters; }

		/** Returns the derived bindings in declaration order. */
		public Map<String, Expression> getDerivations() { return derivations; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(parameters, new ArrayList<>(derivations.values()));
		}

		@Override
		public List<Parameter> getParameterNodes() { return parameters; }
	}

	/**
	 * A state block declaring persistent mutable DSP state.
	 *
	 * <p>Structurally identical to {@link DataDef} — the same parameter declarations and
	 * derivations are supported. The different class type signals write-intent: state block
	 * entries are read <em>and</em> written during execution by state-aware primitives
	 * such as {@code biquad}, {@code delay}, and {@code lfo}.</p>
	 *
	 * <p>Example:
	 * <pre>
	 * state biquad_state {
	 *     history: weight    // 4-element PackedCollection [x1, x2, y1, y2]
	 * }
	 * </pre>
	 * </p>
	 */
	public static class StateDef extends DataDef {
		/**
		 * Constructs a state block definition.
		 *
		 * @param name        state block name
		 * @param parameters  external input declarations
		 * @param derivations derived bindings, in declaration order
		 * @param line        source line number
		 * @param column      source column number
		 */
		public StateDef(String name, List<Parameter> parameters,
						Map<String, Expression> derivations,
						int line, int column) {
			super(PdslToken.Type.STATE, name, parameters, derivations, line, column);
		}
	}

	/** A layer definition: reusable block builder. */
	public static class LayerDef extends Definition {
		/** Formal parameters accepted by this layer. */
		private final List<Parameter> parameters;

		/**
		 * The {@code -> [shape]} annotation, or {@code null} if omitted: the input shape the layer
		 * is built for when another layer calls it. A layer without one is built for the shape of
		 * the signal where the call is placed.
		 */
		private final Expression returnShape;

		/** Statements that build the layer's computation graph. */
		private final List<Statement> body;

		/**
		 * Constructs a layer definition node.
		 *
		 * @param name        Layer name
		 * @param parameters  Formal parameter declarations
		 * @param returnShape The {@code -> [shape]} annotation, or {@code null}
		 * @param body        Statements forming the layer body
		 * @param line        Source line number
		 * @param column      Source column number
		 */
		public LayerDef(String name, List<Parameter> parameters,
						Expression returnShape, List<Statement> body,
						int line, int column) {
			super(PdslToken.Type.LAYER, name, line, column);
			this.parameters = parameters;
			this.returnShape = returnShape;
			this.body = body;
		}

		/** Returns the formal parameter list. */
		public List<Parameter> getParameters() { return parameters; }

		/** The {@code -> [shape]} annotation (the input shape of a call from another layer), or null if omitted. */
		public Expression getReturnShape() { return returnShape; }

		/** Returns the statements that form the layer body. */
		public List<Statement> getBody() { return body; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(parameters, only(returnShape), body);
		}

		@Override
		public List<Parameter> getParameterNodes() { return parameters; }

		@Override
		public List<Statement> getBodyStatements() { return body; }
	}

	/** A model definition: top-level model builder. */
	public static class ModelDef extends Definition {
		/** Formal parameters accepted by this model. */
		private final List<Parameter> parameters;

		/** Statements that build the model's computation graph. */
		private final List<Statement> body;

		/**
		 * Constructs a model definition node.
		 *
		 * @param name       Model name
		 * @param parameters Formal parameter declarations
		 * @param body       Statements forming the model body
		 * @param line       Source line number
		 * @param column     Source column number
		 */
		public ModelDef(String name, List<Parameter> parameters,
						List<Statement> body, int line, int column) {
			super(PdslToken.Type.MODEL, name, line, column);
			this.parameters = parameters;
			this.body = body;
		}

		/** Returns the formal parameter list. */
		public List<Parameter> getParameters() { return parameters; }

		/** Returns the statements that form the model body. */
		public List<Statement> getBody() { return body; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(parameters, body);
		}

		@Override
		public List<Parameter> getParameterNodes() { return parameters; }

		@Override
		public List<Statement> getBodyStatements() { return body; }
	}

	// ---- Parameters ----

	/** A parameter declaration in a layer or model definition. */
	public static class Parameter extends PdslNode {
		/** Name of this parameter as declared in the PDSL source. */
		private final String name;

		/** The first token of the declared type, which determines the type and its name. */
		private final PdslToken typeToken;

		/** Shape annotation for weight-typed parameters; {@code null} for scalar/int/float types. */
		private final Expression shape;

		/**
		 * @param name      parameter name
		 * @param typeToken the first token of the declared type
		 * @param shape     shape expression for weight types, or null
		 * @param line      source line number
		 * @param column    source column number
		 */
		public Parameter(String name, PdslToken typeToken, Expression shape, int line, int column) {
			super(line, column);
			this.name = name;
			this.typeToken = typeToken;
			this.shape = shape;
		}

		/** Returns the parameter name. */
		public String getName() { return name; }

		/** Returns the type of the token the declared type starts with, which tells the types apart. */
		public PdslToken.Type getType() { return typeToken.getType(); }

		/** Returns whether this parameter takes the weights a model is built from. */
		public boolean isCheckpoint() { return typeToken.is(PdslToken.ContextualWord.CHECKPOINT); }

		/**
		 * Returns the name of the type as declared, {@code shape} for a bare shape. Unlike
		 * {@link #getType()} it tells apart parameters of two different named configurations.
		 */
		public String getTypeName() {
			return getType() == PdslToken.Type.LBRACKET ? "shape" : typeToken.getValue();
		}

		/** Shape annotation (for weight parameters), or null. */
		public Expression getShape() { return shape; }

		@Override
		public List<PdslNode> getChildren() {
			return only(shape);
		}

		@Override
		public String getDisplayLabel() {
			return name;
		}
	}

	// ---- Statements ----

	/** Base class for statements within a block body. */
	public abstract static class Statement extends PdslNode {
		/**
		 * Constructs a statement node with source location.
		 *
		 * @param line   Source line number
		 * @param column Source column number
		 */
		protected Statement(int line, int column) {
			super(line, column);
		}
	}

	/** Variable binding: {@code let name = expression}. */
	public static class LetStatement extends Statement {
		/** Name of the variable being bound. */
		private final String name;

		/** Expression whose value is bound to the variable. */
		private final Expression value;

		/**
		 * Constructs a let statement.
		 *
		 * @param name   Variable name
		 * @param value  Bound expression
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public LetStatement(String name, Expression value, int line, int column) {
			super(line, column);
			this.name = name;
			this.value = value;
		}

		/** Returns the variable name. */
		public String getName() { return name; }

		/** Returns the bound expression. */
		public Expression getValue() { return value; }

		@Override
		public List<PdslNode> getChildren() {
			return only(value);
		}
	}

	/** Return statement: {@code return expression}. */
	public static class ReturnStatement extends Statement {
		/** Expression whose value is returned from the block. */
		private final Expression value;

		/**
		 * Constructs a return statement.
		 *
		 * @param value  The expression to return
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public ReturnStatement(Expression value, int line, int column) {
			super(line, column);
			this.value = value;
		}

		/** Returns the expression being returned. */
		public Expression getValue() { return value; }

		@Override
		public List<PdslNode> getChildren() {
			return only(value);
		}
	}

	/** Branch statement: {@code branch name { body }}. */
	public static class BranchStatement extends Statement {
		/** Name of this branch, used to reference it from product/attention expressions. */
		private final String name;

		/** Statements forming the body of this branch. */
		private final List<Statement> body;

		/**
		 * Constructs a branch statement.
		 *
		 * @param name   Branch name
		 * @param body   Statements forming the branch body
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public BranchStatement(String name, List<Statement> body,
							   int line, int column) {
			super(line, column);
			this.name = name;
			this.body = body;
		}

		/** The branch name (used to reference from product/attention). */
		public String getName() { return name; }

		/** Returns the statements forming the branch body. */
		public List<Statement> getBody() { return body; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(body);
		}
	}

	/** Accumulation (residual connection): {@code accum { body }}. */
	public static class AccumStatement extends Statement {
		/** Statements forming the body of this accumulation block. */
		private final List<Statement> body;

		/**
		 * Constructs an accumulation statement.
		 *
		 * @param body   Statements forming the accum body
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public AccumStatement(List<Statement> body, int line, int column) {
			super(line, column);
			this.body = body;
		}

		/** Returns the statements forming the accum body. */
		public List<Statement> getBody() { return body; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(body);
		}
	}

	/**
	 * Product statement: element-wise multiply of two sub-blocks.
	 * {@code product(blockA, blockB)}
	 */
	public static class ProductStatement extends Statement {
		/** The left-hand sub-block expression. */
		private final Expression left;

		/** The right-hand sub-block expression. */
		private final Expression right;

		/**
		 * Constructs a product statement.
		 *
		 * @param left   Left-hand sub-block
		 * @param right  Right-hand sub-block
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public ProductStatement(Expression left, Expression right,
								int line, int column) {
			super(line, column);
			this.left = left;
			this.right = right;
		}

		/** Returns the left-hand sub-block expression. */
		public Expression getLeft() { return left; }

		/** Returns the right-hand sub-block expression. */
		public Expression getRight() { return right; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(List.of(left, right));
		}
	}

	/**
	 * ConcatBlocks statement: concatenation of N sub-block outputs.
	 * All sub-blocks receive the same input; their outputs are concatenated in order.
	 * {@code concat_blocks(blockA, blockB, ...)}
	 */
	public static class ConcatBlocksStatement extends Statement {
		/** The list of sub-block expressions to apply in parallel and concatenate. */
		private final List<Expression> blocks;

		/**
		 * Constructs a ConcatBlocksStatement.
		 *
		 * @param blocks the list of sub-block expressions
		 * @param line   the source line number
		 * @param column the source column number
		 */
		public ConcatBlocksStatement(List<Expression> blocks, int line, int column) {
			super(line, column);
			this.blocks = blocks;
		}

		/** Returns the list of sub-block expressions to be concatenated. */
		public List<Expression> getBlocks() { return blocks; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(blocks);
		}
	}

	/**
	 * AccumBlocks statement: element-wise accumulation (sum) of N sub-block outputs.
	 * Every sub-block receives the same input; their outputs are summed element-wise.
	 * {@code accum_blocks(blockA, blockB, ...)}
	 */
	public static class AccumBlocksStatement extends Statement {
		/** The list of sub-block expressions to apply in parallel and sum. */
		private final List<Expression> blocks;

		/**
		 * Constructs an AccumBlocksStatement.
		 *
		 * @param blocks the list of sub-block expressions (must contain at least one)
		 * @param line   the source line number
		 * @param column the source column number
		 */
		public AccumBlocksStatement(List<Expression> blocks, int line, int column) {
			super(line, column);
			this.blocks = blocks;
		}

		/** Returns the list of sub-block expressions to be summed. */
		public List<Expression> getBlocks() { return blocks; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(blocks);
		}
	}

	/**
	 * Repetition over a weight group: {@code stack weights.model.layers as layer { body }}.
	 *
	 * <p>The body is built once for each member of the group, in the group's order, with the
	 * member bound to {@code name}. The number of repetitions is the number of members the data
	 * holds, and the body has no index to compute with: each repetition differs from the others
	 * only in the members it reads. That keeps the text the same shape as a diagram of the
	 * model, which draws the stack as one box repeated.</p>
	 */
	public static class StackStatement extends Statement {
		/** The weight group whose members the body is repeated over. */
		private final Expression group;

		/** The name each repetition binds its member to. */
		private final String name;

		/** Statements forming the repeated body. */
		private final List<Statement> body;

		/**
		 * Constructs a stack statement.
		 *
		 * @param group  The weight group expression
		 * @param name   The member name
		 * @param body   The repeated body
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public StackStatement(Expression group, String name, List<Statement> body, int line, int column) {
			super(line, column);
			this.group = group;
			this.name = name;
			this.body = body;
		}

		/** Returns the weight group expression. */
		public Expression getGroup() { return group; }

		/** Returns the name each repetition binds its member to. */
		public String getName() { return name; }

		/** Returns the repeated body. */
		public List<Statement> getBody() { return body; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(only(group), body);
		}
	}

	/**
	 * A sparse mixture: {@code mixture group as name by router { body }}.
	 *
	 * <p>The body describes one member of the group, reading that member's weights through
	 * {@code name}, exactly as the body of a {@code stack} does. Where a {@code stack} applies every
	 * member in turn, a {@code mixture} applies only the members the router chooses for the input,
	 * side by side, and sums their outputs weighted by the router's gates. Which members those are
	 * is decided when the model runs, so the body is written once and never names a member.</p>
	 */
	public static class MixtureStatement extends Statement {
		/** The weight group whose members are the mixture's experts. */
		private final Expression group;

		/** The name the body reads its member's weights through. */
		private final String name;

		/** The router that chooses members and weighs their outputs. */
		private final Expression router;

		/** Statements describing one member. */
		private final List<Statement> body;

		/**
		 * Constructs a mixture statement.
		 *
		 * @param group  The weight group expression
		 * @param name   The member name
		 * @param router The router expression
		 * @param body   The body describing one member
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public MixtureStatement(Expression group, String name, Expression router,
								List<Statement> body, int line, int column) {
			super(line, column);
			this.group = group;
			this.name = name;
			this.router = router;
			this.body = body;
		}

		/** Returns the weight group expression. */
		public Expression getGroup() { return group; }

		/** Returns the name the body reads its member's weights through. */
		public String getName() { return name; }

		/** Returns the router expression. */
		public Expression getRouter() { return router; }

		/** Returns the body describing one member. */
		public List<Statement> getBody() { return body; }

		/**
		 * Returns the group expression, the router expression and then the body statements, in
		 * source order.
		 */
		@Override
		public List<PdslNode> getChildren() {
			return childNodes(only(group), only(router), body);
		}
	}

	/** For-loop: {@code for i in start..end { body }}. */
	public static class ForStatement extends Statement {
		/** Loop variable name. */
		private final String variable;

		/** Inclusive loop start expression. */
		private final Expression start;

		/** Exclusive loop end expression. */
		private final Expression end;

		/** Statements forming the loop body. */
		private final List<Statement> body;

		/**
		 * Constructs a for statement.
		 *
		 * @param variable Loop variable name
		 * @param start    Inclusive start expression
		 * @param end      Exclusive end expression
		 * @param body     Loop body statements
		 * @param line     Source line number
		 * @param column   Source column number
		 */
		public ForStatement(String variable, Expression start, Expression end,
							List<Statement> body, int line, int column) {
			super(line, column);
			this.variable = variable;
			this.start = start;
			this.end = end;
			this.body = body;
		}

		/** Returns the loop variable name. */
		public String getVariable() { return variable; }

		/** Returns the inclusive start expression. */
		public Expression getStart() { return start; }

		/** Returns the exclusive end expression. */
		public Expression getEnd() { return end; }

		/** Returns the loop body statements. */
		public List<Statement> getBody() { return body; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(List.of(start, end), body);
		}
	}

	/**
	 * For-each-channel statement: {@code for each channel { body }}.
	 *
	 * <p>Iterates over all channels declared on the enclosing layer (via the {@code channels: int}
	 * parameter). The body is interpreted once per channel with the variable {@code channel}
	 * bound to the current channel index (0-based). The resulting per-channel blocks are
	 * dispatched in parallel: each receives a single-channel slice of the multi-channel input
	 * and the outputs are concatenated.</p>
	 */
	public static class ForEachChannelStatement extends Statement {
		/** Statements forming the per-channel body. */
		private final List<Statement> body;

		/**
		 * Constructs a for-each-channel statement.
		 *
		 * @param body   Statements forming the per-channel body
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public ForEachChannelStatement(List<Statement> body, int line, int column) {
			super(line, column);
			this.body = body;
		}

		/** Returns the statements forming the per-channel body. */
		public List<Statement> getBody() { return body; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(body);
		}
	}

	/**
	 * Subscript expression: {@code expr[index]}.
	 *
	 * <p>Indexes into a {@link org.almostrealism.collect.PackedCollection} by channel,
	 * returning a zero-copy sub-view. The stride is inferred as {@code total / channels}
	 * where {@code channels} is the current loop variable from {@code for each channel}.</p>
	 */
	public static class Subscript extends Expression {
		/** The collection expression being indexed. */
		private final Expression object;

		/** The index expression. */
		private final Expression index;

		/**
		 * Constructs a subscript expression.
		 *
		 * @param object The collection expression being indexed
		 * @param index  The index expression
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public Subscript(Expression object, Expression index, int line, int column) {
			super(line, column);
			this.object = object;
			this.index = index;
		}

		/** Returns the subscripted collection expression. */
		public Expression getObject() { return object; }

		/** Returns the index expression. */
		public Expression getIndex() { return index; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(List.of(object, index));
		}
	}

	/** An expression used as a statement (typically a function call that adds a block). */
	public static class ExpressionStatement extends Statement {
		/** The expression being used as a statement. */
		private final Expression expression;

		/**
		 * Constructs an expression statement.
		 *
		 * @param expression The expression to evaluate as a statement
		 * @param line       Source line number
		 * @param column     Source column number
		 */
		public ExpressionStatement(Expression expression, int line, int column) {
			super(line, column);
			this.expression = expression;
		}

		/** Returns the wrapped expression. */
		public Expression getExpression() { return expression; }

		@Override
		public List<PdslNode> getChildren() {
			return only(expression);
		}

		@Override
		public String getDisplayLabel() {
			return expression.getDisplayLabel();
		}
	}

	// ---- Expressions ----

	/** Base class for all expressions. */
	public abstract static class Expression extends PdslNode {
		/**
		 * Constructs an expression node with source location.
		 *
		 * @param line   Source line number
		 * @param column Source column number
		 */
		protected Expression(int line, int column) {
			super(line, column);
		}
	}

	/** Numeric literal. */
	public static class NumberLiteral extends Expression {
		/** The numeric value of this literal. */
		private final double value;

		/**
		 * Constructs a numeric literal node.
		 *
		 * @param value  The literal value
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public NumberLiteral(double value, int line, int column) {
			super(line, column);
			this.value = value;
		}

		/** Returns the literal numeric value. */
		public double getValue() { return value; }
	}

	/** String literal. */
	public static class StringLiteral extends Expression {
		/** The string value without surrounding quotes. */
		private final String value;

		/**
		 * Constructs a string literal node.
		 *
		 * @param value  The literal string value (without quotes)
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public StringLiteral(String value, int line, int column) {
			super(line, column);
			this.value = value;
		}

		/** Returns the string value. */
		public String getValue() { return value; }
	}

	/** Boolean literal. */
	public static class BoolLiteral extends Expression {
		/** The boolean value of this literal. */
		private final boolean value;

		/**
		 * Constructs a boolean literal node.
		 *
		 * @param value  The boolean value
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public BoolLiteral(boolean value, int line, int column) {
			super(line, column);
			this.value = value;
		}

		/** Returns the boolean value. */
		public boolean getValue() { return value; }
	}

	/** Null literal. */
	public static class NullLiteral extends Expression {
		/**
		 * Constructs a null literal node.
		 *
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public NullLiteral(int line, int column) {
			super(line, column);
		}
	}

	/** Identifier reference. */
	public static class Identifier extends Expression {
		/** The identifier name as it appears in the source. */
		private final String name;

		/**
		 * Constructs an identifier reference node.
		 *
		 * @param name   The identifier name
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public Identifier(String name, int line, int column) {
			super(line, column);
			this.name = name;
		}

		/** Returns the identifier name. */
		public String getName() { return name; }

		@Override
		public String getDisplayLabel() {
			return name;
		}
	}

	/** Shape literal: {@code [dim1, dim2, ...]}. */
	public static class ShapeLiteral extends Expression {
		/** Expressions for each dimension of the shape. */
		private final List<Expression> dimensions;

		/**
		 * Constructs a shape literal node.
		 *
		 * @param dimensions Expressions for each dimension
		 * @param line       Source line number
		 * @param column     Source column number
		 */
		public ShapeLiteral(List<Expression> dimensions, int line, int column) {
			super(line, column);
			this.dimensions = dimensions;
		}

		/** Returns the per-dimension expressions. */
		public List<Expression> getDimensions() { return dimensions; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(dimensions);
		}
	}

	/** Function call: {@code name(arg1, arg2, ...)}. */
	public static class FunctionCall extends Expression {
		/** The name of the function being called. */
		private final String name;

		/** Argument expressions passed to the function. */
		private final List<Expression> arguments;

		/**
		 * Constructs a function call node.
		 *
		 * @param name      Function name
		 * @param arguments Argument expressions
		 * @param line      Source line number
		 * @param column    Source column number
		 */
		public FunctionCall(String name, List<Expression> arguments,
							int line, int column) {
			super(line, column);
			this.name = name;
			this.arguments = arguments;
		}

		/** Returns the function name. */
		public String getName() { return name; }

		/** Returns the argument expressions. */
		public List<Expression> getArguments() { return arguments; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(arguments);
		}

		@Override
		public String getDisplayLabel() {
			return name;
		}
	}

	/** Binary operation: {@code left op right}. */
	public static class BinaryOp extends Expression {
		/** The left-hand operand. */
		private final Expression left;

		/** The operator token, for example a {@link PdslToken.Type#PLUS}. */
		private final PdslToken operator;

		/** The right-hand operand. */
		private final Expression right;

		/**
		 * Constructs a binary operation node.
		 *
		 * @param left     Left-hand operand
		 * @param operator Operator token
		 * @param right    Right-hand operand
		 * @param line     Source line number
		 * @param column   Source column number
		 */
		public BinaryOp(Expression left, PdslToken operator, Expression right,
						int line, int column) {
			super(line, column);
			this.left = left;
			this.operator = operator;
			this.right = right;
		}

		/** Returns the left-hand operand. */
		public Expression getLeft() { return left; }

		/** Returns the kind of operation. */
		public PdslToken.Type getOperator() { return operator.getType(); }

		/** Returns the right-hand operand. */
		public Expression getRight() { return right; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(List.of(left, right));
		}

		@Override
		public String getDisplayLabel() {
			return operator.getValue();
		}
	}

	/** Unary operation: {@code -expr}. */
	public static class UnaryOp extends Expression {
		/** The operator token, for example a {@link PdslToken.Type#MINUS}. */
		private final PdslToken operator;

		/** The operand expression. */
		private final Expression operand;

		/**
		 * Constructs a unary operation node.
		 *
		 * @param operator Operator token
		 * @param operand  Operand expression
		 * @param line     Source line number
		 * @param column   Source column number
		 */
		public UnaryOp(PdslToken operator, Expression operand, int line, int column) {
			super(line, column);
			this.operator = operator;
			this.operand = operand;
		}

		/** Returns the kind of operation. */
		public PdslToken.Type getOperator() { return operator.getType(); }

		/** Returns the operand expression. */
		public Expression getOperand() { return operand; }

		@Override
		public List<PdslNode> getChildren() {
			return only(operand);
		}

		@Override
		public String getDisplayLabel() {
			return operator.getValue();
		}
	}

	/** Field access: {@code expr.field}. */
	public static class FieldAccess extends Expression {
		/** The object expression whose field is being accessed. */
		private final Expression object;

		/** The field name being accessed. */
		private final String field;

		/**
		 * Constructs a field access node.
		 *
		 * @param object The receiver expression
		 * @param field  The field name
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public FieldAccess(Expression object, String field, int line, int column) {
			super(line, column);
			this.object = object;
			this.field = field;
		}

		/** Returns the receiver expression. */
		public Expression getObject() { return object; }

		/** Returns the field name. */
		public String getField() { return field; }

		@Override
		public List<PdslNode> getChildren() {
			return only(object);
		}

		@Override
		public String getDisplayLabel() {
			return field;
		}
	}

	/**
	 * Inline block expression used inside product:
	 * {@code block { stmt; stmt; }}
	 */
	public static class InlineBlock extends Expression {
		/** Statements forming the inline block body. */
		private final List<Statement> body;

		/**
		 * Constructs an inline block expression.
		 *
		 * @param body   Statements in the block
		 * @param line   Source line number
		 * @param column Source column number
		 */
		public InlineBlock(List<Statement> body, int line, int column) {
			super(line, column);
			this.body = body;
		}

		/** Returns the statements forming the block body. */
		public List<Statement> getBody() { return body; }

		@Override
		public List<PdslNode> getChildren() {
			return childNodes(body);
		}
	}

	/**
	 * Weight reference expression: {@code weight("key.path")}.
	 * Used in model definitions to reference StateDictionary keys.
	 */
	public static class WeightRef extends Expression {
		/** Expression that evaluates to the StateDictionary key string. */
		private final Expression keyExpression;

		/**
		 * Constructs a weight reference node.
		 *
		 * @param keyExpression Expression evaluating to the weight key
		 * @param line          Source line number
		 * @param column        Source column number
		 */
		public WeightRef(Expression keyExpression, int line, int column) {
			super(line, column);
			this.keyExpression = keyExpression;
		}

		/** Returns the expression that evaluates to the weight key. */
		public Expression getKeyExpression() { return keyExpression; }

		@Override
		public List<PdslNode> getChildren() {
			return only(keyExpression);
		}

		@Override
		public String getDisplayLabel() {
			return PdslToken.Type.WEIGHT.getKeyword();
		}
	}
}
