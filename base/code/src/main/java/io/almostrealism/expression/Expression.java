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

package io.almostrealism.expression;

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.ArrayIndexSequence;
import io.almostrealism.sequence.Index;
import io.almostrealism.sequence.IndexSequence;
import io.almostrealism.sequence.IndexRange;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.sequence.KernelSeries;
import io.almostrealism.sequence.KernelSeriesMatcher;
import io.almostrealism.kernel.KernelSeriesProvider;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.kernel.KernelTree;
import io.almostrealism.kernel.NoOpKernelStructureContext;
import io.almostrealism.sequence.SequenceGenerator;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.profile.ScopeTimingListener;
import io.almostrealism.scope.ExpressionCache;
import io.almostrealism.scope.LeafInternTable;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.scope.Variable;
import io.almostrealism.uml.Signature;
import io.almostrealism.util.FrequencyCache;
import org.almostrealism.io.Bits;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Abstract base class for all expressions in the code generation system.
 *
 * <p>The {@code Expression} class implements a tree-based representation of mathematical
 * and logical expressions used for generating code across multiple target languages
 * (C, OpenCL, Metal, etc.). Each expression node maintains references to its children,
 * enabling recursive traversal and transformation of the expression tree.</p>
 *
 * <h2>Expression Tree Pattern</h2>
 * <p>Expressions form a directed acyclic graph (DAG) where:</p>
 * <ul>
 *   <li><b>Leaf nodes</b>: Constants ({@link IntegerConstant}, {@link DoubleConstant}),
 *       variables ({@link Variable}), and indices ({@link Index})</li>
 *   <li><b>Internal nodes</b>: Operations like {@link Sum}, {@link Product}, {@link Quotient},
 *       {@link Conditional}, etc.</li>
 *   <li><b>Children</b>: Operands of each operation, stored as an immutable list</li>
 * </ul>
 *
 * <h2>Type System</h2>
 * <p>Each expression is parameterized with a type {@code T} that represents the
 * result type of evaluating the expression. Common types include:</p>
 * <ul>
 *   <li>{@link Integer} - 32-bit integer values</li>
 *   <li>{@link Long} - 64-bit integer values</li>
 *   <li>{@link Double} - 64-bit floating-point values</li>
 *   <li>{@link Boolean} - logical values</li>
 * </ul>
 *
 * <h2>Key Operations</h2>
 * <ul>
 *   <li><b>Code Generation</b>: {@link #getExpression(LanguageOperations)} renders the
 *       expression to target language code</li>
 *   <li><b>Simplification</b>: {@link #simplify(KernelStructureContext)} reduces expression
 *       complexity through algebraic transformations</li>
 *   <li><b>Evaluation</b>: {@link #value(IndexValues)} computes the concrete value given
 *       index assignments</li>
 *   <li><b>Transformation</b>: Methods like {@link #withIndex(Index, Expression)} and
 *       {@link #replace(Expression, Expression)} create modified expression trees</li>
 * </ul>
 *
 * <h2>Tree Metrics</h2>
 * <p>Each expression tracks structural metrics for optimization decisions:</p>
 * <ul>
 *   <li>{@link #treeDepth()} - Maximum path length to any leaf node</li>
 *   <li>{@link #countNodes()} - Total number of nodes in the subtree</li>
 *   <li>Hash values for efficient equality checking and caching</li>
 * </ul>
 *
 * <h2>Arithmetic Operations</h2>
 * <p>The class provides fluent methods for constructing expressions:</p>
 * <pre>{@code
 * Expression<?> x = new IntegerConstant(5);
 * Expression<?> result = x.add(3).multiply(2).divide(4);  // ((5 + 3) * 2) / 4
 * }</pre>
 *
 * <h2>Thread Safety</h2>
 * <p>Expression trees are effectively immutable after construction. Transformation
 * operations return new expression instances rather than modifying existing ones.
 * The static fields ({@link #timing}, {@link #lang}) are shared across threads.</p>
 *
 * @param <T> the result type of this expression when evaluated
 *
 * @see KernelTree
 * @see SequenceGenerator
 * @see ExpressionFeatures
 *
 * @author Michael Murray
 */
public abstract class Expression<T> implements
		KernelTree<Expression<?>>, SequenceGenerator, Signature,
		ExpressionFeatures, ConsoleFeatures, ExpressionArithmetic<T>,
		ExpressionProperties<T>, ExpressionRendering<T>, ExpressionReferences {

	/**
	 * Optional listener for recording timing metrics of expression operations.
	 * When non-null, operations like {@link #equals(Object)}, {@link #hashCode()},
	 * and {@link #signature()} will record their execution duration.
	 */
	public static ScopeTimingListener timing;

	/**
	 * Default language operations used for expression rendering when no specific
	 * language context is provided. Initialized to a {@link LanguageOperationsStub}
	 * which provides basic language-agnostic rendering.
	 */
	protected static LanguageOperations lang;

	/**
	 * Cache for storing computed index sequences to avoid redundant calculations.
	 * Enabled when {@link ScopeSettings#enableKernelSeqCache} is true. The cache
	 * uses frequency-based eviction with a maximum of {@link ScopeSettings#maxCacheItems}
	 * entries.
	 */
	private static FrequencyCache<String, IndexSequence> kernelSeqCache;

	static {
		lang = new LanguageOperationsStub();

		if (ScopeSettings.enableKernelSeqCache) {
			kernelSeqCache = new FrequencyCache<>(ScopeSettings.maxCacheItems, 0.7);
		}
	}

	/** The result type class for this expression (e.g., Integer.class, Double.class). */
	private Class<T> type;

	/** Immutable list of child expressions representing operands of this expression. */
	private List<Expression<?>> children;

	/** Maximum depth from this node to any leaf in the subtree. */
	private int depth;

	/** Total count of nodes in the expression subtree rooted at this node. */
	private int nodeCount;

	/** Total runtime compute cost of this expression subtree. */
	private long computeCost;

	/** Compact hash of {@link #nodeHash()} and the children's hashes, for efficient equality checks. */
	private short hash;

	/** Cached set of all {@link Index} instances referenced in this expression subtree. */
	private Set<Index> indices;

	/** Flag indicating whether this expression or any descendant has type {@link Long}. */
	private boolean containsLong;

	/** Flag indicating this expression has been fully simplified and needs no further processing. */
	private boolean isSimple;

	/** Flag indicating this expression is a child of a series simplification result. */
	private boolean isSeriesSimplificationChild;

	/** The series provider that was used to simplify this expression, if any. */
	private KernelSeriesProvider seriesProvider;

	/** Context-free upper bound memoized by {@link #upperBound(KernelStructureContext)}, or {@code null}. */
	private OptionalLong memoizedUpperBound;

	/** Context-free lower bound memoized by {@link #lowerBound(KernelStructureContext)}, or {@code null}. */
	private OptionalLong memoizedLowerBound;

	/** Sign analysis memoized by {@link #isPossiblyNegative()}, or {@code null}. */
	private Boolean memoizedPossiblyNegative;

	/**
	 * Creates a leaf expression with the specified result type and no children.
	 *
	 * <p>This constructor is typically used for leaf nodes like constants and variables.
	 * Note that {@link #init()} is not called automatically; subclasses should call it
	 * if needed after setting up any additional state.</p>
	 *
	 * @param type the class representing the result type of this expression; must not be null
	 */
	public Expression(Class<T> type) {
		this.type = type;
	}

	/**
	 * Creates an expression with the specified result type and child expressions.
	 *
	 * <p>This constructor automatically calls {@link #init()} to compute tree metrics
	 * and validate the expression structure.</p>
	 *
	 * @param type the class representing the result type of this expression; must not be null
	 * @param children the operand expressions for this operation
	 * @throws IllegalArgumentException if type is null
	 * @throws ExpressionException if the resulting tree is too deep or too large
	 */
	public Expression(Class<T> type, Expression<?>... children) {
		this(type, true, children);
	}

	/**
	 * Creates an expression with the specified result type and child expressions,
	 * with optional deferred initialization.
	 *
	 * <p>This constructor allows subclasses to defer initialization when additional
	 * setup is required before computing tree metrics.</p>
	 *
	 * @param type the class representing the result type of this expression; must not be null
	 * @param init if true, calls {@link #init()} immediately; if false, subclass must call it later
	 * @param children the operand expressions for this operation
	 * @throws IllegalArgumentException if type is null
	 * @throws ExpressionException if init is true and the resulting tree is too deep or too large
	 */
	protected Expression(Class<T> type, boolean init, Expression<?>... children) {
		if (type == null) {
			throw new IllegalArgumentException("Type is required");
		}

		this.type = type;
		this.children = List.of(LeafInternTable.canonicalize(children));
		if (init) init();
	}

	/**
	 * Initializes computed fields for this expression based on its children.
	 *
	 * <p>This method computes and caches:</p>
	 * <ul>
	 *   <li>Tree depth (maximum child depth + 1)</li>
	 *   <li>Node count (sum of child node counts + 1)</li>
	 *   <li>Hash value for equality checking</li>
	 *   <li>Whether the expression contains long types</li>
	 * </ul>
	 *
	 * <p>This method also validates that the expression does not exceed size limits
	 * defined in {@link ScopeSettings}.</p>
	 *
	 * <p>Every expression node runs this once at construction, and compilation constructs
	 * millions of nodes, so the child metrics are gathered in a single pass over the
	 * children rather than one stream pipeline per metric.</p>
	 *
	 * @throws ExpressionException if the expression exceeds maximum depth or node count limits
	 */
	protected void init() {
		List<Expression<?>> children = getChildren();
		ScopeSettings.reviewChildren(children);

		int childDepth = -1;
		long c = 0;
		long childCost = 0;
		boolean childLong = false;
		int childHash = nodeHash();

		for (int i = 0; i < children.size(); i++) {
			Expression<?> child = children.get(i);
			childDepth = Math.max(childDepth, child.treeDepth());
			c += child.countNodes();
			childCost += child.totalComputeCost();
			childLong = childLong || child.containsLong();
			childHash = 31 * childHash + child.hash;
		}

		this.depth = childDepth + 1;

		if (type == null) {
			throw new ExpressionException("Expression requires a type", depth, c);
		} else if (c >= Integer.MAX_VALUE) {
			throw new ExpressionException("Expression too large", depth, c);
		} else {
			this.nodeCount = Math.toIntExact(c + 1);
		}

		this.computeCost = childCost + getComputeCost();
		this.containsLong = (getType() == Long.class || childLong) && intValue().isEmpty();
		this.hash = (short) (childHash ^ (childHash >>> 16));

		if (depth > ScopeSettings.maxDepth) {
			throw new ExpressionException("Expression too deep", depth, nodeCount);
		}
	}

	/**
	 * Returns the hash of this node apart from its children, which {@link #init()} combines,
	 * in order, with the hashes of the children. It must be the same for any two nodes that
	 * {@link #compare(Expression) compare} equal when their children are equal, so it is
	 * the hash of the class for a node that only equals nodes of its own class. A node that
	 * equals nodes of other classes, or that is distinguished by a value rather than by its
	 * children, overrides it, reading only state assigned before {@link #init()}, which runs
	 * while the node is constructed.
	 *
	 * @return the hash of this node, excluding its children
	 */
	protected int nodeHash() {
		return getClass().getName().hashCode();
	}

	/**
	 * Returns the result type class of this expression.
	 *
	 * @return the class representing the type of value this expression produces
	 */
	public Class<T> getType() { return this.type; }

	/**
	 * Returns the maximum depth of the expression tree rooted at this node.
	 *
	 * <p>A leaf node has depth 0, and the depth of an internal node is
	 * 1 plus the maximum depth of its children.</p>
	 *
	 * @return the tree depth
	 */
	@Override
	public int treeDepth() { return depth; }

	/**
	 * Returns the total number of nodes in the expression subtree rooted at this node.
	 *
	 * @return the node count including this node and all descendants
	 */
	@Override
	public int countNodes() { return nodeCount; }

	/**
	 * Returns the intrinsic compute cost of this node only, excluding children.
	 *
	 * <p>The default is 0 for leaf nodes (no children) and 1 for internal nodes
	 * (a single arithmetic operation). Subclasses representing expensive operations
	 * (transcendentals, power, division) should override this to return a higher cost.</p>
	 *
	 * @return the intrinsic cost of this node (unitless, 1 = single arithmetic op)
	 */
	public int getComputeCost() {
		return getChildren().isEmpty() ? 0 : 1;
	}

	/**
	 * Returns the total runtime compute cost of the expression subtree rooted at this node.
	 *
	 * <p>This is the sum of {@link #getComputeCost()} for this node plus
	 * {@code totalComputeCost()} for all children, computed and cached during {@link #init()}.</p>
	 *
	 * @return the total compute cost of this subtree
	 */
	public long totalComputeCost() { return computeCost; }

	/**
	 * Creates a new expression with all occurrences of a named variable replaced by a constant value.
	 *
	 * <p>This method recursively traverses the expression tree and substitutes any variable
	 * with the given name with the specified numeric value.</p>
	 *
	 * @param name the name of the variable to replace
	 * @param value the numeric value to substitute
	 * @return a new expression with the substitution applied, or this expression if no substitution was needed
	 */
	public Expression<T> withValue(String name, Number value) {
		return generate(getChildren().stream()
				.map(e -> e.withValue(name, value))
				.collect(Collectors.toList()));
	}

	/**
	 * Creates a new expression with all occurrences of a target expression replaced by a replacement.
	 *
	 * <p>This method uses structural equality ({@link #equals(Object)}) to find matching
	 * expressions. If this expression equals the target, it returns the replacement directly.</p>
	 *
	 * @param target the expression to find and replace
	 * @param replacement the expression to substitute for the target
	 * @return a new expression with all substitutions applied
	 */
	public Expression<T> replace(Expression target, Expression replacement) {
		if (this.equals(target)) return replacement;

		return generate(getChildren().stream()
				.map(e -> e.replace(target, replacement))
				.collect(Collectors.toList()));
	}

	/**
	 * Creates a new expression with all occurrences of an index replaced by another expression.
	 *
	 * <p>This is commonly used for index substitution during code generation or when
	 * inlining expressions. If this expression does not contain the specified index,
	 * it returns itself unchanged for efficiency; otherwise the substitution is applied
	 * to each child. The index expressions ({@link io.almostrealism.sequence.DefaultIndex},
	 * {@link io.almostrealism.sequence.IndexChild}) override this to be replaced themselves
	 * when the index has their name.</p>
	 *
	 * @param index the index to replace
	 * @param e the expression to substitute for the index
	 * @return a new expression with the index substituted, or this expression if the index is not present
	 */
	public Expression<T> withIndex(Index index, Expression<?> e) {
		if (!containsIndex(index)) return this;

		return generate(getChildren().stream()
				.map(c -> c.withIndex(index, e))
				.collect(Collectors.toList()));
	}

	/**
	 * Creates a new expression with all occurrences of an index replaced by an integer constant.
	 *
	 * <p>This is a convenience method equivalent to {@code withIndex(index, new IntegerConstant(value))}.</p>
	 *
	 * @param index the index to replace
	 * @param value the integer value to substitute
	 * @return a new expression with the index substituted
	 */
	public Expression<T> withIndex(Index index, int value) {
		return withIndex(index, new IntegerConstant(value));
	}

	/**
	 * Returns all {@link Index} instances referenced anywhere in this expression subtree.
	 *
	 * <p>The result is computed once and cached for subsequent calls. A leaf node references
	 * no index and returns an empty set; the index expressions
	 * ({@link io.almostrealism.sequence.DefaultIndex}, {@link io.almostrealism.sequence.IndexChild})
	 * override this to return a singleton set containing themselves.</p>
	 *
	 * <p>This method is essential for determining which indices an expression depends on,
	 * which is used for parallelization decisions and code generation.</p>
	 *
	 * @return an unmodifiable set of all indices referenced in this expression
	 */
	@Override
	public Set<Index> getIndices() {
		if (indices != null) return indices;
		if (getChildren().isEmpty()) return Collections.emptySet();

		for (Expression<?> e : getChildren()) {
			Set<Index> indices = e.getIndices();

			if (this.indices == null || this.indices.isEmpty()) {
				this.indices = indices;
			} else if (!indices.isEmpty() && !Objects.equals(this.indices, indices)) {
				this.indices = new HashSet<>(this.indices);
				this.indices.addAll(indices);
			}
		}

		return indices;
	}

	/**
	 * Attempts to determine the smallest set of distinct integer values (the domain)
	 * for the provided index that would be required to generate all possible results
	 * (the range) for this expression.
	 *
	 * <p>The domain is the set of distinct values of the returned {@link IndexSequence};
	 * the positions at which it takes them carry no meaning. An expression that needs no
	 * value of the index answers with an {@link IndexSequence#isEmpty() empty} sequence.</p>
	 *
	 * <p>This method may return an empty {@link Optional} even when it is theoretically
	 * possible to determine the domain, if either:</p>
	 * <ul>
	 *   <li>The domain would contain more than {@link ScopeSettings#indexOptionLimit} values</li>
	 *   <li>Some members of the domain would exceed {@link Integer#MAX_VALUE}</li>
	 * </ul>
	 *
	 * <p>This base implementation combines the domains required by each child, sharing a
	 * child's domain when it already contains the others. The index
	 * expressions ({@link io.almostrealism.sequence.DefaultIndex},
	 * {@link io.almostrealism.sequence.IndexChild}) override it to answer for themselves
	 * ({@link Index#getIndexOptions(Index)}), and
	 * operations whose structure narrows the domain (such as {@link Sum}, {@link Mod} and
	 * {@link Quotient}) override it to account for that structure.</p>
	 *
	 * @param index the index to analyze
	 * @return an {@link Optional} containing the required index values,
	 *         or empty if the domain cannot be determined or would be too large
	 */
	public Optional<IndexSequence> getIndexOptions(Index index) {
		IndexSequence options = ArithmeticIndexSequence.range(0);

		for (Expression<?> e : getChildren()) {
			Optional<IndexSequence> o = e.getIndexOptions(index);
			if (o.isEmpty()) return Optional.empty();
			if (o.get().distinctCount() >= ScopeSettings.indexOptionLimit) return Optional.empty();

			options = options.union(o.get());
			if (options.distinctCount() >= ScopeSettings.indexOptionLimit) return Optional.empty();
		}

		return Optional.of(options);
	}

	/**
	 * Checks if this expression or any descendant uses the {@link Long} type.
	 *
	 * <p>This is used to determine if 64-bit integer operations are needed,
	 * which may affect code generation for certain target platforms.</p>
	 *
	 * @return {@code true} if this expression tree contains any long-typed expressions
	 */
	public boolean containsLong() { return containsLong; }

	/**
	 * Checks if this expression or any descendant is the {@link #isKernelIndex() kernel index}.
	 *
	 * @return {@code true} if the kernel index appears anywhere in this expression tree
	 */
	public boolean containsKernelIndex() {
		return isKernelIndex() || getChildren().stream().anyMatch(Expression::containsKernelIndex);
	}

	/**
	 * Returns the kernel series that describes the repetition pattern of this expression.
	 *
	 * <p>The kernel series is used for optimization to identify expressions that
	 * repeat in a predictable pattern across kernel iterations.</p>
	 *
	 * @return the kernel series; default implementation returns an infinite series
	 */
	public KernelSeries kernelSeries() {
		return KernelSeries.infinite();
	}

	/**
	 * Returns an upper bound on the value this expression can produce.
	 *
	 * <p>This method is {@code final}; subclasses define their bounds by overriding
	 * {@link #computeUpperBound(KernelStructureContext)}. The context-free bound of a
	 * composite node is memoized; see {@link #isBoundsMemoized(KernelStructureContext)}.</p>
	 *
	 * @param context the kernel structure context for bounds analysis, or {@code null}
	 * @return an upper bound if determinable; empty otherwise
	 */
	@Override
	public final OptionalLong upperBound(KernelStructureContext context) {
		if (!isBoundsMemoized(context)) return computeUpperBound(context);
		if (memoizedUpperBound == null) memoizedUpperBound = computeUpperBound(null);
		return memoizedUpperBound;
	}

	/**
	 * Computes an upper bound on the value this expression can produce.
	 *
	 * <p>For constant expressions, returns the constant value (ceiling for doubles).
	 * Subclasses should override to provide tighter bounds when possible, obtaining the
	 * bounds of their children through {@link #upperBound(KernelStructureContext)} and
	 * {@link #lowerBound(KernelStructureContext)} so that those are memoized.</p>
	 *
	 * @param context the kernel structure context for bounds analysis, or {@code null}
	 * @return an upper bound if determinable; empty otherwise
	 */
	protected OptionalLong computeUpperBound(KernelStructureContext context) {
		OptionalInt i = intValue();
		if (i.isPresent()) return OptionalLong.of(i.getAsInt());

		OptionalDouble d = doubleValue();
		if (d.isPresent()) return OptionalLong.of((long) Math.ceil(d.getAsDouble()));

		return OptionalLong.empty();
	}

	/**
	 * Returns a lower bound on the value this expression can produce.
	 *
	 * <p>This method is {@code final}; subclasses define their bounds by overriding
	 * {@link #computeLowerBound(KernelStructureContext)}. The context-free bound of a
	 * composite node is memoized; see {@link #isBoundsMemoized(KernelStructureContext)}.</p>
	 *
	 * @param context the kernel structure context for bounds analysis, or {@code null}
	 * @return a lower bound if determinable; empty otherwise
	 */
	@Override
	public final OptionalLong lowerBound(KernelStructureContext context) {
		if (!isBoundsMemoized(context)) return computeLowerBound(context);
		if (memoizedLowerBound == null) memoizedLowerBound = computeLowerBound(null);
		return memoizedLowerBound;
	}

	/**
	 * Computes a lower bound on the value this expression can produce.
	 *
	 * <p>For constant expressions, returns the constant value (floor for doubles).
	 * Subclasses should override to provide tighter bounds when possible, obtaining the
	 * bounds of their children as described for {@link #computeUpperBound(KernelStructureContext)}.</p>
	 *
	 * @param context the kernel structure context for bounds analysis, or {@code null}
	 * @return a lower bound if determinable; empty otherwise
	 */
	protected OptionalLong computeLowerBound(KernelStructureContext context) {
		OptionalInt i = intValue();
		if (i.isPresent()) return OptionalLong.of(i.getAsInt());

		OptionalDouble d = doubleValue();
		if (d.isPresent()) return OptionalLong.of((long) Math.floor(d.getAsDouble()));

		return OptionalLong.empty();
	}

	/**
	 * Checks if this expression could possibly produce a negative value.
	 *
	 * <p>This method is {@code final}; subclasses refine the answer by overriding
	 * {@link #computePossiblyNegative()}. The answer for a composite node is memoized,
	 * like its context-free bounds (see {@link #isBoundsMemoized(KernelStructureContext)}).</p>
	 *
	 * @return {@code true} if this expression might produce negative values
	 */
	public final boolean isPossiblyNegative() {
		if (!isBoundsMemoized(null)) return computePossiblyNegative();
		if (memoizedPossiblyNegative == null) memoizedPossiblyNegative = computePossiblyNegative();
		return memoizedPossiblyNegative;
	}

	/**
	 * Determines whether this expression could possibly produce a negative value from its
	 * lower bound: {@code true} if the lower bound is negative or cannot be determined.
	 *
	 * @return {@code true} if this expression might produce negative values
	 */
	protected boolean computePossiblyNegative() {
		return lowerBound(null).orElse(-1) < 0;
	}

	/**
	 * Returns whether the bounds of this expression requested under the given context
	 * are memoized on this node.
	 *
	 * <p>Bounds analysis recurses through the children, and the expression factories and
	 * simplification ask for the bounds of the same shared sub-expressions over and over:
	 * {@link io.almostrealism.collect.TraversalPolicy#position(Expression)} refers to each
	 * level of its index decomposition twice in the next, and a {@link Product},
	 * {@link Quotient} or {@link Mod} consults the bounds of a child more than once. Without
	 * memoization the shared nodes are visited a number of times exponential in the depth of
	 * the expression. An {@link Expression} is immutable, so the context-free bounds and sign
	 * of a composite node cannot change once computed, and they are memoized when
	 * {@link ScopeSettings#enableBoundsMemoization} is {@code true}. Leaves are cheap to
	 * answer and are not memoized; the limit of a {@link io.almostrealism.sequence.DefaultIndex}
	 * is fixed at construction, so the memoized bounds of an expression over it cannot go
	 * stale. Bounds for a specific {@link KernelStructureContext} depend on that context
	 * and are always computed.</p>
	 *
	 * @param context the kernel structure context the bounds are requested for, or {@code null}
	 * @return {@code true} if the bounds are memoized
	 */
	private boolean isBoundsMemoized(KernelStructureContext context) {
		return ScopeSettings.enableBoundsMemoization && context == null && !getChildren().isEmpty();
	}

	/**
	 * Returns {@code true} if this expression reads a declared {@link Variable} directly,
	 * so its value is only known at runtime and can be the destination of an assignment.
	 */
	public boolean isVariableReference() { return false; }

	/** Returns {@code true} if this expression references {@code variable} as a whole, at no position. */
	public boolean isReferenceTo(Variable<?, ?> variable) { return false; }

	/**
	 * Returns {@code true} if any subset of the children of this expression may be combined,
	 * through {@link #generate(List)} of that subset, into one child that takes their place
	 * without changing the value of this expression. Only an associative and commutative
	 * operation whose children share one arithmetic, such as {@link Sum}, can promise this.
	 */
	public boolean isOperandGroupable() { return false; }

	/**
	 * Returns a simplified form of the equality {@code this == other} that follows from
	 * the structure of this expression, if there is one. {@link Equals} consults the
	 * left-hand side of every equality it creates; subtypes that know how an equality
	 * against them reduces (for example {@link Mask}) override this. A reduction must preserve
	 * the value of the equality for every value of its operands: under integer division,
	 * for instance, {@code x / d == c} is not {@code x == c * d}, so {@link Quotient} offers none.
	 *
	 * @param other  the right-hand side of the equality
	 * @return the simplified equality; empty if this expression offers none (the default)
	 */
	public Optional<Expression<?>> equalityWith(Expression<?> other) {
		return Optional.empty();
	}

	/**
	 * Returns the additive terms of this expression. An expression that is not a
	 * sum is its own single term; {@link Sum} overrides this to return its operands.
	 *
	 * @return the list of additive terms
	 */
	public List<Expression<?>> getTerms() {
		return List.of(this);
	}

	/**
	 * Returns an expression equivalent to the integer modulus {@code this % m}
	 * that this expression can derive from its own structure, for example by
	 * recognising that the modulus is redundant.
	 *
	 * <p>This is consulted by {@link Mod} when it simplifies an integer modulus
	 * by a known constant. The default reports no reduction; subclasses whose
	 * structure admits one override it.</p>
	 *
	 * @param m the constant modulus
	 * @return the reduced expression, or empty if this expression admits no
	 *         structural reduction modulo {@code m}
	 */
	protected Optional<Expression<?>> reducedModulo(long m) {
		return Optional.empty();
	}

	/**
	 * Evaluates this expression given concrete values for its children.
	 *
	 * <p>This is the core evaluation method that subclasses must override to implement
	 * the actual operation (e.g., addition, multiplication). The default implementation
	 * throws {@link UnsupportedOperationException}.</p>
	 *
	 * @param children the evaluated values of child expressions, in order
	 * @return the result of evaluating this expression
	 * @throws UnsupportedOperationException if this expression type does not support direct evaluation
	 */
	public Number evaluate(Number... children) {
		throw new UnsupportedOperationException();
	}

	/**
	 * Converts a numeric value computed for this expression to the Java type that
	 * represents its result type.
	 *
	 * <p>For a floating-point expression, returns the value as a double. For an integer
	 * expression, returns an integer if the value fits within integer range, otherwise a
	 * long; any other expression type also receives a long.</p>
	 *
	 * @param value the numeric value to convert
	 * @return the value converted to the Java type of this expression's result
	 */
	protected Number adjustType(Number value) {
		if (isFP()) return value.doubleValue();

		long l = value.longValue();
		if (isInt() && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return (int) l;
		return l;
	}

	/**
	 * Computes the values of this expression across a range of index values.
	 *
	 * <p>This method is {@code final}; subclasses customize evaluation by overriding
	 * {@link #computeValues(IndexRange)}. Results are memoized in the range by node
	 * identity, so a node shared by many paths of the expression graph is evaluated
	 * once per range rather than once per path. This is the block counterpart of
	 * {@link #value(IndexValues)} and agrees with it at every position of the range.</p>
	 *
	 * @param range the index values to evaluate over
	 * @return the value at each position of the range
	 */
	public final double[] values(IndexRange range) {
		double[] cached = range.getCachedValues(this);
		if (cached != null) return cached;

		double[] result = computeValues(range);
		range.putCachedValues(this, result);
		return result;
	}

	/**
	 * Computes the values of this expression across a range of index values by
	 * evaluating the children across the range and combining them position by
	 * position via {@link #evaluate(Number...)}.
	 *
	 * <p>Subclasses that override {@link #computeValue(IndexValues)} must override this
	 * method as well so that the two agree; those relying on the default point
	 * evaluation inherit the matching block evaluation here. Overrides should compute in
	 * a tight loop over the range using primitive arithmetic, integer-typed expressions
	 * in exact {@code long} converted with {@link IndexRange#exact(long)}, and should
	 * obtain child values through {@link #values(IndexRange)} so they are memoized.</p>
	 *
	 * @param range the index values to evaluate over
	 * @return the value at each position of the range
	 * @throws UnsupportedOperationException if this is a leaf that does not define its values
	 */
	protected double[] computeValues(IndexRange range) {
		if (getChildren().isEmpty()) {
			throw new UnsupportedOperationException(getClass().getSimpleName() +
					" cannot be evaluated over an index range");
		}

		double[][] children = range.values(getChildren());
		double[] out = new double[range.getLength()];
		Number[] args = new Number[children.length];

		for (int i = 0; i < out.length; i++) {
			for (int j = 0; j < args.length; j++) {
				args[j] = children[j][i];
			}

			out[i] = evaluate(args).doubleValue();
		}

		return out;
	}

	/**
	 * Computes the concrete value of this expression for given index assignments.
	 *
	 * <p>This method is {@code final}; subclasses customize evaluation by overriding
	 * {@link #computeValue(IndexValues)}. By default it delegates straight to
	 * {@link #computeValue(IndexValues)} without caching. When
	 * {@link io.almostrealism.scope.ScopeSettings#enableValueMemoization} is {@code true} it
	 * instead memoizes each composite node's result in the supplied {@link IndexValues} (keyed
	 * by node identity) for the duration of the evaluation, so a node shared by many DAG paths
	 * is computed once; leaf nodes are always evaluated directly. The cache is off by default
	 * because the deep-DAG case it targeted is now bounded by the gather-analysis gate and the
	 * bookkeeping otherwise slowed the common shallow case.</p>
	 *
	 * @param indexValues the index value assignments
	 * @return the computed value
	 */
	@Override
	public final Number value(IndexValues indexValues) {
		if (!ScopeSettings.enableValueMemoization || getChildren().isEmpty())
			return computeValue(indexValues);

		Number cached = indexValues.getCachedValue(this);
		if (cached != null) return cached;

		Number result = computeValue(indexValues);
		indexValues.putCachedValue(this, result);
		return result;
	}

	/**
	 * Computes the concrete value of this expression for given index assignments by
	 * recursively evaluating children and combining their results via
	 * {@link #evaluate(Number...)}.
	 *
	 * <p>Subclasses override this to define their evaluation semantics; callers and recursive
	 * descent should invoke {@link #value(IndexValues)}, which adds DAG-aware memoization.</p>
	 *
	 * @param indexValues the index value assignments
	 * @return the computed value
	 */
	protected Number computeValue(IndexValues indexValues) {
		return evaluate(getChildren().stream().map(e -> e.value(indexValues)).toArray(Number[]::new));
	}

	/**
	 * Generates an index sequence representing this expression's values across its index range.
	 *
	 * <p>This method requires that the expression depends on at most one index.
	 * If the expression has no indices, generates a single-element sequence.
	 * Otherwise, uses the index's limit to determine the sequence length.</p>
	 *
	 * @return the computed index sequence
	 * @throws UnsupportedOperationException if the expression depends on more than one index
	 */
	public IndexSequence sequence() {
		Set<Index> indices = getIndices();
		if (indices.size() > 1) throw new UnsupportedOperationException();

		if (indices.isEmpty()) {
			return sequence(null, 1, Integer.MAX_VALUE);
		}

		return sequence(indices.iterator().next(),
				Math.toIntExact(indices.iterator().next().getLimit().orElse(-1)), Integer.MAX_VALUE);
	}

	/**
	 * Generates an index sequence of the specified length for this expression.
	 *
	 * <p>This method requires that the expression depends on exactly one index.
	 * The sequence will contain values computed for index values 0 through len-1.</p>
	 *
	 * @param len the number of elements in the sequence
	 * @return the computed index sequence
	 * @throws UnsupportedOperationException if the expression does not depend on exactly one index
	 */
	public IndexSequence sequence(int len) {
		Set<Index> indices = getIndices();
		if (indices.size() != 1) throw new UnsupportedOperationException();

		return sequence(indices.iterator().next(), len);
	}

	/**
	 * Generates an index sequence for this expression varying the specified index.
	 *
	 * <p>This method computes the expression's value for each integer assignment
	 * to the given index from 0 to len-1, evaluating in blocks via
	 * {@link #values(IndexRange)} (see {@link ArrayIndexSequence#of(Class, Expression, Index, int)}).
	 * Results are cached when caching is enabled in {@link ScopeSettings}.</p>
	 *
	 * <p>For expressions that are simple arithmetic progressions, an optimized
	 * {@link ArithmeticIndexSequence} may be returned instead of computing all values.</p>
	 *
	 * @param index the index to vary
	 * @param len the number of elements in the sequence
	 * @param limit maximum allowed sequence length; returns {@code null} if len exceeds this
	 * @return the computed index sequence, or {@code null} if len exceeds limit
	 * @throws IllegalArgumentException if len is negative or the expression cannot be evaluated
	 */
	@Override
	public IndexSequence sequence(Index index, long len, long limit) {
		if (ScopeSettings.enableArithmeticSequence && equals(index)) {
			return new ArithmeticIndexSequence(1, 1, len);
		}

		if (len < 0 || !isValue(new IndexValues().put(index, 0))) {
			throw new IllegalArgumentException();
		}

		int nodes = countNodes();
		String exp = nodes <= ScopeSettings.maxCacheItemSize ? getExpression(lang) : null;

		if (kernelSeqCache != null && exp != null) {
			IndexSequence cached = kernelSeqCache.get(exp);
			if (cached != null && cached.lengthLong() >= len) {
				return cached.subset(len);
			}
		}

		Class type = getType();
		if (type == Boolean.class) type = Integer.class;
		if (len > limit) {
			return null;
		}

		IndexSequence seq;

		try {
			seq = ArrayIndexSequence.of(type, this, index, Math.toIntExact(len));
		} catch (IndexRange.InexactValueException e) {
			seq = ArrayIndexSequence.of(type, (SequenceGenerator) this, index, len);
		}

		if (kernelSeqCache != null && exp != null) {
			kernelSeqCache.put(exp, seq);
		}

		return seq;
	}

	/**
	 * Recognises the kernel series of this expression over the first {@code len}
	 * values of the given index, without necessarily enumerating all of them.
	 *
	 * <p>The values are produced block by block via {@link #values(IndexRange)} and
	 * consumed by a {@link KernelSeriesMatcher}, which stops as soon as no recognisable
	 * form remains possible (see {@link KernelSeriesMatcher#consume(Expression, Index)}).
	 * The returned matcher is either complete or already refuted; in both cases
	 * {@link KernelSeriesMatcher#getExpression(Expression, boolean)} gives the result.</p>
	 *
	 * @param index the index to vary
	 * @param len the number of elements in the sequence
	 * @param limit maximum allowed sequence length; returns {@code null} if len exceeds this
	 * @return the matcher holding the recognition result, or {@code null} if len exceeds limit
	 * @throws IllegalArgumentException if len is negative or the expression cannot be evaluated
	 */
	public KernelSeriesMatcher matchSeries(Index index, long len, long limit) {
		if (len < 0 || !isValue(new IndexValues().put(index, 0))) {
			throw new IllegalArgumentException();
		}

		if (len > limit) {
			return null;
		}

		return new KernelSeriesMatcher(len).consume(this, index);
	}

	/**
	 * Returns a simplified version of this expression.
	 *
	 * <p>This method retrieves or creates a kernel structure context and delegates
	 * to {@link #getSimplified(KernelStructureContext)}. If the expression already
	 * has an associated context, it is used; otherwise, a no-op context is created.</p>
	 *
	 * @return a simplified expression equivalent to this one
	 */
	public Expression<?> getSimplified() {
		KernelStructureContext context = getStructureContext();
		if (context != null) {
			return getSimplified(context);
		}

		return getSimplified(new NoOpKernelStructureContext());
	}

	/**
	 * Returns a simplified version of this expression using the given context.
	 *
	 * <p>This is a convenience method that delegates to {@link #getSimplified(KernelStructureContext, int)}
	 * with depth 0.</p>
	 *
	 * @param context the kernel structure context providing optimization hints
	 * @return a simplified expression equivalent to this one
	 */
	public Expression<?> getSimplified(KernelStructureContext context) {
		return getSimplified(context, 0);
	}

	/**
	 * Returns a simplified version of this expression, iteratively applying simplification rules.
	 *
	 * <p>This method repeatedly applies {@link #simplify(KernelStructureContext)} until
	 * the expression stabilizes (no further changes), returns to a form it already took,
	 * or is marked as simple. The depth parameter tracks recursion depth for optimization
	 * decisions.</p>
	 *
	 * <p>Simplification includes:</p>
	 * <ul>
	 *   <li>Constant folding (e.g., {@code 2 + 3} becomes {@code 5})</li>
	 *   <li>Identity elimination (e.g., {@code x * 1} becomes {@code x})</li>
	 *   <li>Algebraic simplification (e.g., {@code x - x} becomes {@code 0})</li>
	 *   <li>Series optimization when a series provider is available</li>
	 * </ul>
	 *
	 * @param context the kernel structure context providing optimization hints
	 * @param depth the current recursion depth
	 * @return a simplified expression equivalent to this one
	 */
	public Expression<?> getSimplified(KernelStructureContext context, int depth) {
		if (isSimple(context)) return this;

		Expression<?> simplified = simplify(context, depth);
		if (simplified.isSimple(context)) return simplified;

		Set<Expression<?>> forms = new HashSet<>();
		forms.add(simplified);

		while (true) {
			Expression<?> next = simplified.simplify(context);
			if (next.isSimple(context)) return next;
			if (!forms.add(next)) break;

			simplified = next;
		}

		if (context == null || context.getKernelMaximum().isEmpty())
			simplified.markSimple();

		return simplified;
	}

	/**
	 * Records that this expression is fully simplified, so that {@link #isSimple()}
	 * reports it as needing no further simplification.
	 */
	private void markSimple() {
		isSimple = true;
	}

	/**
	 * Returns all variables that this expression depends on.
	 *
	 * <p>This method recursively collects all variable references from this expression
	 * and its children. The result is useful for dependency analysis and determining
	 * which variables must be defined before this expression can be evaluated.</p>
	 *
	 * @return a list of all variables referenced in this expression tree
	 */
	@Override
	public List<Variable<?, ?>> getDependencies() {
		Set<Variable<?, ?>> dependencies = new HashSet<>();
		for (Expression<?> child : getChildren()) dependencies.addAll(child.getDependencies());
		return new ArrayList<>(dependencies);
	}

	/**
	 * Returns the compile-time constant value of this expression, if known.
	 *
	 * <p>This method checks for constant values in order: integer, double, boolean.
	 * Returns {@code null} if the expression is not a compile-time constant.</p>
	 *
	 * @return the constant value cast to type T, or {@code null} if not constant
	 */
	public T getValue() {
		OptionalInt i = intValue();
		if (i.isPresent()) return (T) (Integer) i.getAsInt();

		OptionalDouble v = doubleValue();
		if (v.isPresent()) return (T) (Double) v.getAsDouble();

		Optional<Boolean> b = booleanValue();
		if (b.isPresent()) return (T) b.get();

		return null;
	}

	/**
	 * Creates an assignment statement that assigns the given expression to this expression.
	 *
	 * <p>This method is only valid for expressions that can be assignment targets
	 * (l-values), such as variable references or array accesses. The default
	 * implementation throws {@link UnsupportedOperationException}.</p>
	 *
	 * @param exp the expression to assign to this target
	 * @return an assignment statement
	 * @throws UnsupportedOperationException if this expression cannot be an assignment target
	 */
	public ExpressionAssignment<T> assign(Expression exp) {
		throw new UnsupportedOperationException();
	}

	/**
	 * Returns the child expressions (operands) of this expression.
	 *
	 * @return an unmodifiable list of child expressions; empty list for leaf nodes
	 */
	@Override
	public List<Expression<?>> getChildren() {
		return children == null ? Collections.emptyList() : children;
	}

	/**
	 * Creates a new expression of the same type with the specified children.
	 *
	 * <p>This method supports expression transformation by creating modified copies.
	 * If the provided children are identical to the current children (by reference),
	 * returns this expression unchanged for efficiency.</p>
	 *
	 * @param children the new child expressions
	 * @return a new expression with the specified children, or this if unchanged
	 */
	@Override
	public Expression<T> generate(List<Expression<?>> children) {
		List<Expression<?>> current = getChildren();
		if (children.size() != current.size()) return recreate(children);

		for (int i = 0; i < children.size(); i++) {
			if (children.get(i) != current.get(i)) return recreate(children);
		}

		return this;
	}

	/**
	 * Creates a new instance of this expression type with the specified children.
	 *
	 * <p>Subclasses must override this method to implement proper expression copying.
	 * The default implementation throws {@link UnsupportedOperationException}.</p>
	 *
	 * @param children the child expressions for the new instance
	 * @return a new expression instance with the specified children
	 * @throws UnsupportedOperationException if this expression type does not support recreation
	 */
	protected Expression<T> recreate(List<Expression<?>> children) {
		throw new UnsupportedOperationException();
	}

	/**
	 * Copies simplification metadata from another expression to this one.
	 *
	 * <p>This method is used during expression transformation to preserve
	 * optimization state like simplification flags and series provider information.</p>
	 *
	 * @param oldExpression the expression to copy metadata from
	 * @return this expression for method chaining
	 */
	protected Expression<T> populate(Expression<?> oldExpression) {
		if (oldExpression.isSimple) this.isSimple = true;
		if (oldExpression.isSeriesSimplificationChild) this.isSeriesSimplificationChild = true;
		if (oldExpression.seriesProvider != null) this.seriesProvider = oldExpression.seriesProvider;
		return this;
	}

	/**
	 * Checks if this expression has been marked as fully simplified.
	 *
	 * <p>An expression is considered simple if it has been explicitly marked as such,
	 * or if it is a leaf node (has no children).</p>
	 *
	 * @return {@code true} if this expression needs no further simplification
	 */
	public boolean isSimple() { return isSimple || getChildren().isEmpty(); }

	/**
	 * Checks if this expression is considered simple within the given kernel context.
	 *
	 * <p>An expression may be simple in one context but require further simplification
	 * in another, particularly when series providers change.</p>
	 *
	 * @param ctx the kernel structure context to check against
	 * @return {@code true} if this expression needs no further simplification in this context
	 */
	public boolean isSimple(KernelStructureContext ctx) {
		if (!isSimple()) return false;
		if (ctx == null) return true;
		if (seriesProvider != null && seriesProvider == ctx.getSeriesProvider()) return true;
		return ctx.getKernelMaximum().isEmpty();
	}

	/**
	 * Flattens this expression, returning its children.
	 *
	 * <p>Subclasses may override this to provide custom flattening behavior,
	 * such as combining nested operations of the same type.</p>
	 *
	 * @return the flattened list of child expressions
	 */
	public List<Expression<?>> flatten() { return getChildren(); }

	/**
	 * Simplifies this expression using the default or embedded context.
	 *
	 * <p>This method retrieves the structure context from the expression tree
	 * or creates a no-op context if none exists.</p>
	 *
	 * @return a simplified expression equivalent to this one
	 */
	public Expression<?> simplify() {
		KernelStructureContext ctx = getStructureContext();
		if (ctx == null) ctx = new NoOpKernelStructureContext();
		return simplify(ctx);
	}

	/**
	 * Simplifies this expression only when its node count exceeds {@code threshold},
	 * avoiding the cost of simplification for expressions that are already small.
	 *
	 * @param threshold the node count above which simplification is applied
	 * @return the simplified expression, or this expression if it is within the threshold
	 */
	public Expression<?> simplifyAbove(int threshold) {
		return countNodes() > threshold ? simplify() : this;
	}

	/**
	 * Simplifies this expression within the given kernel structure context.
	 *
	 * <p>This method delegates to {@link KernelTree#simplify(KernelStructureContext)}
	 * and optionally records the simplification for debugging.</p>
	 *
	 * @param context the kernel structure context providing optimization hints
	 * @return a simplified expression equivalent to this one
	 */
	@Override
	public Expression<?> simplify(KernelStructureContext context) {
		return ScopeSettings.reviewSimplification(this,
				KernelTree.super.simplify(context));
	}

	/**
	 * Performs one level of simplification on this expression and its children.
	 *
	 * <p>This method first simplifies all children, then applies series simplification
	 * if a series provider is available in the context. Series simplification can
	 * convert expressions that depend on kernel indices into precomputed series.
	 * Whether a child can be evaluated is probed by assigning one of its indices,
	 * preferring an index that determines the kernel index
	 * ({@link Index#kernelIndexGranularity()}).</p>
	 *
	 * @param context the kernel structure context providing optimization hints
	 * @param depth the current recursion depth for optimization decisions
	 * @return a simplified expression, possibly with series substitutions
	 */
	@Override
	public Expression<T> simplify(KernelStructureContext context, int depth) {
		KernelSeriesProvider provider = context.getSeriesProvider();

		if ((provider == null && isSimple(context)) || (provider != null && provider == seriesProvider)) {
			return this;
		}

		boolean altered = false;
		Expression<?> simplified[] = new Expression[getChildren().size()];

		i: for (int i = 0; i < simplified.length; i++) {
			try {
				simplified[i] = children.get(i);
				simplified[i] = simplified[i].simplify(context, depth + 1);

				if (provider == null || simplified[i].isSeriesSimplificationChild || !simplified[i].isSeriesSimplificationTarget(depth)) {
					continue i;
				}

				Set<Index> indices = simplified[i].getIndices();
				Index target = null;

				if (!indices.isEmpty()) {
					target = indices.stream().filter(idx -> idx.kernelIndexGranularity().isPresent()).findFirst()
							.orElse(indices.stream().findFirst().orElse(null));
				}

				IndexValues v = new IndexValues();
				if (target != null) v.put(target, 0);

				simplified[i] = ScopeSettings.reviewSimplification(children.get(i), simplified[i]);

				if (simplified[i].isValue(v)) {
					simplified[i] = ScopeSettings.reviewSimplification(simplified[i],
								provider.getSeries(simplified[i]));

					if (ScopeSettings.isDeepSimplification())
						simplified[i] = simplified[i].getSimplified(context);

					simplified[i].children().forEach(Expression::markSeriesSimplificationChild);
				}
			} finally {
				altered = altered || simplified[i] != children.get(i);
			}
		}

		if (altered) {
			return generate(List.of(simplified)).populate(this).simplifiedBy(provider);
		} else {
			return this;
		}
	}

	/**
	 * Records that this expression is part of the result of a series simplification,
	 * so that it is not itself considered for series simplification again.
	 */
	private void markSeriesSimplificationChild() {
		isSeriesSimplificationChild = true;
	}

	/**
	 * Records the series provider that simplified this expression, so that a later
	 * simplification with the same provider returns it unchanged.
	 *
	 * @param provider the series provider used for the simplification
	 * @return this expression
	 */
	private Expression<T> simplifiedBy(KernelSeriesProvider provider) {
		seriesProvider = provider;
		return this;
	}

	/**
	 * Checks if this expression should be considered for series simplification at the given depth.
	 *
	 * <p>Series simplification converts index-dependent expressions into precomputed series
	 * when beneficial for performance. The decision depends on expression complexity and depth,
	 * as judged by {@link ScopeSettings#isSeriesSimplificationTarget(Expression, int)}. A
	 * {@link Constant} and the index expressions, which a series could only reproduce, override
	 * this to never be targets.</p>
	 *
	 * @param depth the current recursion depth
	 * @return {@code true} if this expression is a candidate for series simplification
	 */
	public boolean isSeriesSimplificationTarget(int depth) {
		return ScopeSettings.isSeriesSimplificationTarget(this, depth);
	}

	/**
	 * Performs structural equality comparison with another expression.
	 *
	 * <p>Two expressions are structurally equal if they have the same type, class,
	 * tree metrics (depth, node count, hash), and recursively equal children.
	 * This method uses cached metrics for efficient early rejection.</p>
	 *
	 * @param e the expression to compare against
	 * @return {@code true} if the expressions are structurally equal
	 */
	public boolean compare(Expression e) {
		if (this == e) return true;

		if (hash != e.hash) return false;
		if (!isSameOperation(e)) return false;
		if (treeDepth() != e.treeDepth()) return false;
		if (countNodes() != e.countNodes()) return false;

		List<Expression<?>> children = getChildren();
		List<Expression<?>> other = e.getChildren();
		if (children.size() != other.size()) return false;

		for (int i = 0; i < children.size(); i++) {
			if (!Objects.equals(children.get(i), other.get(i))) return false;
		}

		return true;
	}

	/**
	 * Checks whether this node and {@code other} apply the same operation, ignoring their
	 * children: they must have the same result type, be of the same class and carry the
	 * same {@link #compareAttributes(Expression) attributes}. This is the node-local half
	 * of both {@link #compare(Expression)} and {@link #matches(Expression)}, so the two
	 * never disagree about which nodes can be the same term.
	 *
	 * @param other the expression to compare with
	 * @return {@code true} if both nodes apply the same operation
	 */
	protected boolean isSameOperation(Expression<?> other) {
		return type == other.getType() && getClass() == other.getClass() && compareAttributes(other);
	}

	/**
	 * Checks whether the state this node carries beyond its type, its class and its
	 * children, such as an operator or a flag selecting between related operations, is the
	 * same as that of {@code other}. Both {@link #compare(Expression)} and
	 * {@link #matches(Expression)} call this only once they have established that the two
	 * expressions are of the same class, so an override may cast {@code other} to its own
	 * class. Without such state, the attributes of any two expressions of the same class
	 * are equal.
	 *
	 * @param other an expression of the same class as this one
	 * @return {@code true} if the node-local state of both expressions is equal
	 */
	protected boolean compareAttributes(Expression<?> other) {
		return true;
	}

	/**
	 * Returns the condition under which this expression and {@code other} are the same term.
	 *
	 * <p>Where {@link #compare(Expression)} decides structural equality outright, the match
	 * is itself an expression, which may depend on the indices the two trees contain. Two
	 * expressions of different classes, or with different numbers of children, never match;
	 * two leaves match where they are {@link #eq(Expression) equal}; and any other pair
	 * matches where every child matches the corresponding child of {@code other}. An
	 * {@link InstanceReference} matches another reference to the same variable where their
	 * indices are equal. When the answer does not depend on any index, the condition is a
	 * {@link BooleanConstant}.</p>
	 *
	 * @param other the expression to match against
	 * @return a boolean expression that holds wherever this expression matches {@code other}
	 */
	public Expression<Boolean> matches(Expression<?> other) {
		if (!isSameOperation(other)) return new BooleanConstant(false);

		List<Expression<?>> children = getChildren();
		List<Expression<?>> others = other.getChildren();
		if (children.size() != others.size()) return new BooleanConstant(false);
		if (children.isEmpty()) return eq(other);

		Expression<Boolean> childMatches[] = new Expression[children.size()];

		for (int i = 0; i < childMatches.length; i++) {
			childMatches[i] = children.get(i).matches(others.get(i));
		}

		return Conjunction.of(childMatches);
	}

	/**
	 * Checks equality with another object.
	 *
	 * <p>Uses {@link #compare(Expression)} for structural equality. If timing is enabled,
	 * records the duration of the comparison.</p>
	 *
	 * @param obj the object to compare against
	 * @return {@code true} if the object is an expression that is structurally equal to this one
	 */
	@Override
	public boolean equals(Object obj) {
		if (!(obj instanceof Expression)) return false;

		return isTimed() ?
				timing.recordDuration("expressionEquals", () -> compare((Expression) obj)) :
				compare((Expression) obj);
	}

	/**
	 * Whether this class's own operations should report their durations.
	 *
	 * <p>Distinct from {@code timing != null}, which only says a profile is assigned.
	 * {@link #equals}, {@link #hashCode} and {@link #signature} run often enough and
	 * briefly enough that timing them changes what is being timed, so they are also
	 * gated on {@link ScopeSettings#enableExpressionTiming}, and on the listener
	 * actually keeping what it is given — a profile that collects no scope timings
	 * supplies {@link ScopeTimingListener#NONE}, and there is nothing to be gained by
	 * measuring for it.</p>
	 *
	 * @return true if a measurement taken here would be recorded
	 */
	private static boolean isTimed() {
		return ScopeSettings.enableExpressionTiming
				&& timing != null && timing.isRecording();
	}

	/**
	 * Returns a string signature for this expression.
	 *
	 * <p>The signature is the code representation of the expression, which uniquely
	 * identifies it for caching and deduplication purposes.</p>
	 *
	 * @return the expression rendered as code
	 */
	@Override
	public String signature() {
		return isTimed() ?
				timing.recordDuration("expressionSignature", () -> getExpression(lang)) :
				getExpression(lang);
	}

	/**
	 * Returns a hash code for this expression.
	 *
	 * <p>The hash code is computed from the compact hash value, node count, depth,
	 * and number of children, packed into a 32-bit integer. This provides good
	 * distribution while being fast to compute.</p>
	 *
	 * @return the hash code
	 */
	@Override
	public int hashCode() {
		return isTimed() ? timing.recordDuration("expressionHashCode", this::hash) : hash();
	}

	/**
	 * Computes the hash code by packing structural metrics into a 32-bit integer.
	 *
	 * @return the computed hash code
	 */
	private int hash() {
		return Bits.put(0, 16, hash) +
				Bits.put(16, 10, nodeCount) +
				Bits.put(26, 4, depth) +
				Bits.put(30, 2, getChildren().size());
	}

	/**
	 * Prepares this expression for use in code generation.
	 *
	 * <p>This method performs two optimizations:</p>
	 * <ol>
	 *   <li>If this expression exceeds {@link ScopeSettings#maxNodeCount}, simplifies it</li>
	 *   <li>Checks the expression cache for an equivalent existing expression</li>
	 * </ol>
	 *
	 * @return the processed expression, possibly simplified and/or deduplicated
	 * @throws ExpressionException if this expression is too large and simplification doesn't help
	 */
	public Expression<T> process() {
		if (countNodes() <= ScopeSettings.maxNodeCount) {
			return ExpressionCache.match(this);
		}

		Expression<T> simplified = (Expression<T>) simplify();

		if (simplified.countNodes() == countNodes()) {
			throw new ExpressionException(
					"Large expression not improved by simplification",
					simplified.treeDepth(), simplified.countNodes());
		}

		return ExpressionCache.match(simplified);
	}

	/**
	 * Returns a comparator that orders expressions by depth in descending order.
	 *
	 * <p>Deeper expressions (higher depth values) come before shallower ones.
	 * This ordering is useful for bottom-up simplification where leaf expressions
	 * should be processed before their parents.</p>
	 *
	 * @return a comparator for depth-based ordering
	 */
	public static Comparator<? super Expression> depthOrder() {
		return (a, b) -> {
			int aDepth = a.treeDepth();
			int bDepth = b.treeDepth();
			if (aDepth == bDepth) return 0;
			return aDepth < bDepth ? 1 : -1;
		};
	}

	/**
	 * Returns the default language operations used for expression rendering.
	 *
	 * <p>This provides access to the shared language operations instance used
	 * when no specific language context is provided.</p>
	 *
	 * @return the default language operations
	 */
	public static LanguageOperations defaultLanguage() {
		return lang;
	}

}
