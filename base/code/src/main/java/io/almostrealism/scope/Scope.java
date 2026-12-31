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

package io.almostrealism.scope;

import io.almostrealism.code.Computation;
import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.Statement;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.expression.ArrayDeclaration;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.kernel.KernelIndexChild;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.kernel.KernelTree;
import io.almostrealism.lang.CodePrintWriter;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.ScopeTimingListener;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Parent;
import io.almostrealism.scope.Argument.Expectation;
import io.almostrealism.sequence.Index;
import io.almostrealism.uml.Nameable;
import io.almostrealism.uml.Signature;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * A {@link Scope} is the primary container for executable code elements in the Almost Realism
 * computation framework. It serves as a hierarchical structure that holds {@link Statement}s,
 * {@link Method}s, {@link Variable}s, and nested child {@link Scope}s.
 *
 * <p>{@link Scope} is central to the code generation pipeline, representing a unit of computation
 * that can be compiled into native code for hardware acceleration. Scopes can be nested to create
 * complex control flow structures, and they support conditional execution through the
 * {@link #addCase(Expression, Scope)} mechanism.</p>
 *
 * <h2>Key Features</h2>
 * <ul>
 *   <li><b>Hierarchical Structure</b>: Scopes can contain child scopes, creating a tree structure
 *       that represents nested code blocks</li>
 *   <li><b>Argument Management</b>: Automatically tracks dependencies and arguments required
 *       for scope execution through {@link #getArguments()} and {@link #getDependencies()}</li>
 *   <li><b>Inlining Support</b>: Can absorb simpler scopes via {@link #tryAbsorb(Scope)} to
 *       reduce method call overhead</li>
 *   <li><b>Code Generation</b>: Writes generated code through {@link #write(CodePrintWriter)}</li>
 *   <li><b>Simplification</b>: Supports expression simplification via {@link #simplify(KernelStructureContext, int)}</li>
 *   <li><b>Compute Requirements</b>: Can specify hardware requirements (CPU, GPU, etc.) for execution</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Create a scope for a computation
 * Scope<Double> scope = new Scope<>("myComputation", metadata);
 *
 * // Add statements
 * Expression<Double> result = scope.declareDouble("result", someExpression);
 * scope.assign(outputVar, result);
 *
 * // Add conditional logic
 * scope.addCase(condition, trueBranchScope, falseBranchScope);
 *
 * // Write generated code
 * scope.write(codePrintWriter);
 * }</pre>
 *
 * <h2>Scope Lifecycle</h2>
 * <ol>
 *   <li>Creation: Scope is instantiated with a name and optional metadata</li>
 *   <li>Population: Statements and child scopes are added</li>
 *   <li>Argument Resolution: Dependencies are resolved via {@link #convertArgumentsToRequiredScopes(KernelStructureContext)}</li>
 *   <li>Simplification: Expressions are simplified for optimal code generation</li>
 *   <li>Code Generation: The scope is written to a {@link CodePrintWriter}</li>
 * </ol>
 *
 * @param <T> the type of value returned by this {@link Scope}, typically representing
 *            the output type of the computation
 *
 * @see Statement
 * @see Variable
 * @see Argument
 * @see Cases
 * @see Method
 * @see CodePrintWriter
 */
public class Scope<T> extends ArrayList<Scope<T>>
		implements Fragment, KernelTree<Scope<T>>,
					OperationInfo, Signature, Nameable,
					VariableReferenceSupport, ConsoleFeatures {
	/**
	 * Global flag controlling whether scope inlining is enabled.
	 * When true, simple scopes can be absorbed into their parent scope
	 * to reduce method call overhead during code generation.
	 */
	public static final boolean enableInlining = true;

	/**
	 * Console instance for logging scope-related messages.
	 * Child of the root console for hierarchical logging.
	 */
	public static final Console console = Console.root().child();

	/**
	 * Global flag for verbose logging. Controlled by the AR_SCOPE_VERBOSE
	 * environment variable. When enabled, additional debug information
	 * is logged during scope processing.
	 */
	public static boolean verbose = SystemUtils.isEnabled("AR_SCOPE_VERBOSE").orElse(false);

	/**
	 * Optional timing listener for performance profiling of scope operations.
	 * When set, records duration metrics for simplification and replacement processing.
	 */
	public static ScopeTimingListener timing;

	/** The unique name identifier for this scope. */
	private String name;

	/**
	 * Reference index counter used for generating unique variable names
	 * during expression replacement processing (see {@link #nextVariableName()}).
	 */
	private int refIdx;

	/** Metadata describing this scope's operation for profiling and debugging. */
	private OperationMetadata metadata;

	/**
	 * List of compute requirements specifying hardware constraints
	 * (e.g., GPU, specific memory requirements) for this scope's execution.
	 */
	private List<ComputeRequirement> requirements;

	/** The number of lanes the kernel rooted at this scope assigns to each work item. */
	private int laneCount = 1;

	/** The list of executable statements contained in this scope. */
	private final List<Statement<?>> statements;

	/**
	 * Parameters declared within this scope, representing local variables
	 * that are not passed as arguments from parent scopes.
	 */
	private final List<Variable<?, ?>> parameters;

	/** Performance metrics to be recorded during scope execution. */
	private final List<Metric> metrics;

	/**
	 * List of scopes that must be executed before this scope.
	 * These represent dependencies that have been converted from arguments.
	 */
	private final List<Scope> required;

	/**
	 * Set of kernel index children for parallel execution contexts.
	 * @deprecated Use of kernel children is being phased out.
	 */
	private Set<KernelIndexChild> kernelChildren;

	/**
	 * The arguments of this scope, which keep what
	 * {@link #convertArgumentsToRequiredScopes(KernelStructureContext)} leaves.
	 */
	private final ScopeArguments arguments = new ScopeArguments(this);

	/**
	 * For a scope returned by {@link #simplify(KernelStructureContext, int)} that is not a
	 * {@link #isSequence() sequence}, and some of whose statements simplified into scopes: those
	 * simplified statements, which {@link #placeSimplifiedStatements()} places ahead of this scope.
	 * {@code null} when there is nothing left to place. A scope still holding them is refused by
	 * {@link #write(CodePrintWriter)}, so a caller that skips the placement fails instead of
	 * rendering a kernel without them.
	 */
	private StatementSimplification<T> simplifiedStatements;

	/**
	 * Flag indicating whether this scope is embedded within another scope
	 * as a required dependency rather than as a direct child.
	 */
	private boolean embedded;

	/**
	 * Creates an empty {@link Scope} with no name or metadata.
	 * <p>All internal collections (statements, parameters, metrics, and
	 * required scopes) are initialized as empty lists.</p>
	 */
	public Scope() {
		this.statements = new ArrayList<>();
		this.parameters = new ArrayList<>();
		this.metrics = new ArrayList<>();
		this.required = new ArrayList<>();
	}

	/**
	 * Creates an empty {@link Scope} with the specified name.
	 * <p><b>Note:</b> This constructor does not include {@link OperationMetadata},
	 * which is recommended for proper profiling and debugging. Consider using
	 * {@link #Scope(String, OperationMetadata)} instead.</p>
	 *
	 * @param name the unique identifier for this scope, used in code generation
	 *             and for referencing this scope from other scopes
	 */
	public Scope(String name) {
		this();
		setName(name);
	}

	/**
	 * Creates an empty {@link Scope} with the specified name and metadata.
	 * <p>This is the preferred constructor as it ensures proper metadata
	 * tracking for profiling and debugging purposes.</p>
	 *
	 * @param name     the unique identifier for this scope
	 * @param metadata operation metadata describing this scope's purpose and origin;
	 *                 a copy is made to prevent external modification
	 * @throws IllegalArgumentException if metadata is null
	 */
	public Scope(String name, OperationMetadata metadata) {
		this();
		setName(name);
		setMetadata(new OperationMetadata(metadata));

		if (metadata == null)
			throw new IllegalArgumentException();
	}

	/**
	 * Returns the unique name identifier for this scope.
	 *
	 * @return the scope name, or null if not set
	 */
	@Override
	public String getName() { return name; }

	/**
	 * Sets the unique name identifier for this scope.
	 *
	 * @param name the scope name to set
	 */
	@Override
	public void setName(String name) { this.name = name; }

	/**
	 * Returns the operation metadata for this scope.
	 * <p>If no metadata has been set, creates a default metadata instance
	 * with name "Unknown".</p>
	 *
	 * @return the operation metadata, never null
	 */
	@Override
	public OperationMetadata getMetadata() {
		if (metadata == null) {
			metadata = new OperationMetadata("Unknown", null);
		}

		// It might be useful for the metadata to include the children of this Scope,
		// but this will hide the children of the operation which produced the Scope
		// metadata.setChildren(getChildren().stream().map(Scope::getMetadata).collect(Collectors.toList()));
		return metadata;
	}

	/**
	 * Sets the operation metadata for this scope.
	 *
	 * @param metadata the operation metadata to associate with this scope
	 */
	public void setMetadata(OperationMetadata metadata) { this.metadata = metadata; }

	/**
	 * Returns the list of compute requirements for this scope.
	 *
	 * @return the compute requirements, or null if none specified
	 */
	@Override
	public List<ComputeRequirement> getComputeRequirements() { return requirements; }

	/**
	 * Sets the compute requirements for this scope.
	 *
	 * @param requirements the list of hardware/compute constraints
	 */
	public void setComputeRequirements(List<ComputeRequirement> requirements) { this.requirements = requirements; }

	/**
	 * Returns the number of lanes the kernel rooted at this scope assigns to each work item: 1
	 * (the default) for an ordinary kernel, or the lane count of its compute context (see
	 * {@link KernelStructureContext#getLaneCount()}) for a kernel whose code uses a
	 * {@link io.almostrealism.kernel.LaneIndex}. Such a kernel is dispatched with that many threads
	 * for every work item, so it is never absorbed into a kernel with a different lane count.
	 *
	 * @return the lanes of each work item, at least 1
	 */
	public int getLaneCount() { return laneCount; }

	/**
	 * Sets the number of lanes the kernel rooted at this scope assigns to each work item.
	 *
	 * @param laneCount the lanes of each work item, at least 1
	 * @see #getLaneCount()
	 */
	public void setLaneCount(int laneCount) {
		if (laneCount < 1) throw new IllegalArgumentException("A work item needs at least one lane");
		this.laneCount = laneCount;
	}

	/**
	 * Returns the list of statements contained in this scope.
	 * <p>The returned list is mutable and can be modified to add or remove statements.</p>
	 *
	 * @return the mutable list of statements
	 */
	public List<Statement<?>> getStatements() { return statements; }

	/**
	 * Returns the list of parameters (local variables) declared in this scope.
	 * <p>Parameters are variables that are declared within the scope rather than
	 * being passed in as arguments.</p>
	 *
	 * @return the mutable list of parameters
	 */
	public List<Variable<?, ?>> getParameters() {
		return parameters;
	}

	/**
	 * Adds a child scope to this scope.
	 *
	 * @param child the child scope to add; must not be null
	 * @return true (as specified by {@link ArrayList#add(Object)})
	 * @throws IllegalArgumentException if child is null
	 */
	@Override
	public boolean add(Scope<T> child) {
		if (child == null) {
			throw new IllegalArgumentException();
		}

		return super.add(child);
	}

	/**
	 * Adds a conditional case with a single statement.
	 * <p>Creates a new scope containing the statement and adds it as a conditional case.</p>
	 *
	 * @param condition the boolean condition that must be true for the statement to execute
	 * @param statement the statement to execute when the condition is true
	 * @return the created scope containing the statement
	 */
	public Scope<T> addCase(Expression<Boolean> condition, Statement<?> statement) {
		Scope<T> scope = new Scope<>();
		scope.getStatements().add(statement);
		return addCase(condition, scope, null);
	}

	/**
	 * Adds a conditional case with a scope to execute when the condition is true.
	 *
	 * @param condition the boolean condition that must be true for the scope to execute
	 * @param scope     the scope to execute when the condition is true
	 * @return the provided scope
	 */
	public Scope<T> addCase(Expression<Boolean> condition, Scope<T> scope) {
		return addCase(condition, scope, null);
	}

	/**
	 * Adds a conditional case with optional alternative scope (if-else pattern).
	 * <p>If the condition can be statically evaluated to a constant boolean value,
	 * only the appropriate branch is added (optimization). Otherwise, a {@link Cases}
	 * structure is created to represent the conditional at runtime.</p>
	 *
	 * @param condition the boolean condition to evaluate
	 * @param scope     the scope to execute when the condition is true
	 * @param altScope  the scope to execute when the condition is false (may be null)
	 * @return the provided scope (the "true" branch)
	 */
	public Scope<T> addCase(Expression<Boolean> condition, Scope<T> scope, Scope<T> altScope) {
		Optional<Boolean> v = condition.getSimplified().booleanValue();
		if (v.isPresent()) {
			if (v.get()) {
				add(scope);
			} else if (altScope != null) {
				add(altScope);
			}

			return scope;
		}

		Cases cases = new Cases<>();
		cases.addCase(condition, scope);
		if (altScope != null) cases.add(altScope);
		add(cases);
		return scope;
	}

	/**
	 * Returns whether {@code statement} is a {@link Statement#isCallOf(Scope) plain call} of one of
	 * the {@link #getRequiredScopes() required scopes} of this scope. Such a call reads and writes
	 * what the required scope reads and writes, so the analyses of this scope account for it
	 * through the required scope. Any other statement answers for itself.
	 *
	 * @param statement a statement of this scope
	 * @return true if the statement is a plain call of a required scope of this scope
	 */
	public boolean isRequiredCall(Statement<?> statement) {
		return requiredScopeIndex(statement) >= 0;
	}

	/** Returns the position of the required scope {@code statement} is a plain call of, or -1. */
	int requiredScopeIndex(Statement<?> statement) {
		return IntStream.range(0, required.size())
				.filter(i -> statement.isCallOf(required.get(i))).findFirst().orElse(-1);
	}

	/**
	 * Returns whether the code this scope generates is its statements followed by each of its
	 * children once, in order, as {@link #callAhead(List)} requires. A scope that repeats its
	 * children ({@link Repeated}) or chooses among them ({@link Cases}) answers {@code false}.
	 *
	 * @return true if the children of this scope run once each, in order, after its statements
	 */
	public boolean isSequence() {
		return true;
	}

	/**
	 * Composes this scope so that a call of each of the given scopes runs ahead of all of its
	 * content. Its children become a new child that {@link #getRequiredScopes() requires} the given
	 * scopes and holds only a {@link #call(Expression[]) call} of each, a new child holding the
	 * statements of this scope (when it has any), and the children it already had. A pass that places
	 * statements at the front of a scope therefore cannot place them ahead of the calls.
	 *
	 * @param called the scopes to call, in the order the calls must run
	 * @throws UnsupportedOperationException if this scope is not a {@link #isSequence() sequence},
	 *                                       so that a child placed first would not run first
	 */
	public void callAhead(List<? extends Scope<?>> called) {
		if (called.isEmpty()) return;
		if (!isSequence()) {
			throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot run calls ahead of its content");
		}

		Scope<T> calls = new Scope<>(getName() + "_calls");

		for (Scope<?> s : called) {
			calls.getRequiredScopes().add(s);
			calls.getStatements().add(s.call());
		}

		if (!statements.isEmpty()) {
			Scope<T> body = new Scope<>(getName() + "_body");
			body.getStatements().addAll(statements);
			statements.clear();
			add(0, body);
		}

		add(0, calls);
	}

	/**
	 * Returns the child scopes contained within this scope.
	 * <p>This scope extends {@link ArrayList}, so this method returns {@code this}.</p>
	 *
	 * @return this scope as a list of child scopes
	 */
	@Override
	public List<Scope<T>> getChildren() { return this; }

	/**
	 * Returns the kernel index children for parallel execution contexts.
	 *
	 * @return the set of kernel index children, or null if not set
	 * @deprecated Use of kernel children is being phased out.
	 */
	@Deprecated
	public Set<KernelIndexChild> getKernelChildren() { return kernelChildren; }

	/**
	 * Sets the kernel index children for parallel execution contexts.
	 *
	 * @param kernelChildren the set of kernel index children
	 * @deprecated Use of kernel children is being phased out.
	 */
	@Deprecated
	public void setKernelChildren(Set<KernelIndexChild> kernelChildren) { this.kernelChildren = kernelChildren; }

	/**
	 * Returns the performance metrics associated with this scope.
	 *
	 * @return the mutable list of metrics
	 */
	public List<Metric> getMetrics() { return metrics; }

	/**
	 * Checks whether this scope is embedded within another scope as a required dependency.
	 *
	 * @return true if this scope is embedded, false otherwise
	 */
	public boolean isEmbedded() { return embedded; }

	/**
	 * Sets whether this scope is embedded within another scope as a required dependency.
	 *
	 * @param embedded true to mark this scope as embedded
	 */
	public void setEmbedded(boolean embedded) { this.embedded = embedded; }

	/**
	 * Checks whether this scope includes the specified compute requirement.
	 *
	 * @param requirement the compute requirement to check for
	 * @return true if the requirement is included, false if not included or if no requirements are set
	 */
	public boolean includesComputeRequirement(ComputeRequirement requirement) {
		if (requirements == null) return false;
		return requirements.contains(requirement);
	}

	/**
	 * Returns the neighboring scopes of the given node in the kernel tree.
	 * <p>This method is not supported for {@link Scope}.</p>
	 *
	 * @param node the node to find neighbors for
	 * @return never returns normally
	 * @throws UnsupportedOperationException always
	 */
	@Override
	public Collection<Scope<T>> neighbors(Scope<T> node) {
		throw new UnsupportedOperationException();
	}

	/**
	 * Returns the scopes that are required by this scope as direct dependencies.
	 * <p>Required scopes must be executed before this scope. The returned list
	 * is mutable and can be modified to add or remove requirements.</p>
	 *
	 * @return the mutable list of required scopes
	 */
	public List<Scope> getRequiredScopes() { return required; }

	/**
	 * Returns all scopes required by this scope and its descendants.
	 * <p>This method recursively collects required scopes from all child scopes.</p>
	 *
	 * @return an immutable view of all required scopes in the hierarchy
	 */
	public List<Scope> getAllRequiredScopes() {
		List<Scope> all = new ArrayList<>(required);
		stream().map(Scope::getAllRequiredScopes).flatMap(List::stream).forEach(all::add);
		return all;
	}

	/**
	 * Returns the input producers for this scope's arguments.
	 * <p>Extracts the producer suppliers from all argument variables.</p>
	 *
	 * @param <A> the type of value produced by the inputs
	 * @return list of supplier-wrapped evaluables for each argument
	 */
	public <A> List<Supplier<Evaluable<? extends A>>> getInputs() {
		return getArgumentVariables().stream()
				.map(var -> (Supplier) var.getProducer())
				.map(sup -> (Supplier<Evaluable<? extends A>>) sup).collect(Collectors.toList());
	}

	/**
	 * Returns all dependencies of this scope as arguments.
	 * <p>Dependencies include all variables that this scope depends on,
	 * sorted by their sort hints.</p>
	 *
	 * @param <A> the type of value held by the dependencies
	 * @return sorted list of dependency arguments
	 */
	public <A> List<Argument<? extends A>> getDependencies() {
		List<Argument<? extends A>> result = arguments(arg -> (Argument<? extends A>) arg);
		Argument.sort(result);
		return result;
	}

	/**
	 * Returns the arguments required for this scope's execution.
	 * <p>Arguments are the external inputs that must be provided when executing
	 * this scope. This method filters dependencies to include only those that
	 * are {@link ArrayVariable}s and resolves delegate variables to their roots.</p>
	 *
	 * @param <A> the type of value held by the arguments
	 * @return sorted list of arguments with duplicates removed
	 * @throws IllegalArgumentException if a delegate variable is not an ArrayVariable
	 */
	public <A> List<Argument<? extends A>> getArguments() {
		List<Argument<? extends A>> args = arguments(arg -> {
			if (arg.getVariable().getDelegate() == null) {
				return arg.getVariable() instanceof ArrayVariable ? (Argument<? extends A>) arg : null;
			}

			if (!(arg.getVariable().getRootDelegate() instanceof ArrayVariable)) {
				throw new IllegalArgumentException("Only ArrayVariables can be used as Arguments");
			}

			// TODO  The specified Expectation probably is not accurate
			return new Argument(arg.getVariable().getRootDelegate(), Expectation.EVALUATE_AHEAD);
		});

		args = Argument.removeDuplicates(args);
		Argument.sort(args);
		return args;
	}

	/**
	 * Returns the array variables representing this scope's arguments.
	 * <p>Extracts the underlying {@link ArrayVariable}s from the arguments.</p>
	 *
	 * @param <A> the type of value held by the variables
	 * @return list of array variables for this scope's arguments
	 */
	public <A> List<ArrayVariable<? extends A>> getArgumentVariables() {
		return getArguments().stream()
				.map(Argument::getVariable)
				.filter(Objects::nonNull)
				.map(v -> (ArrayVariable<? extends A>) v)
				.collect(Collectors.toList());
	}

	/**
	 * Declares an integer variable within this scope and initializes it with the given value.
	 * <p>Adds an {@link ExpressionAssignment} statement to this scope's statements.</p>
	 *
	 * @param name  the name of the variable to declare
	 * @param value the initial value expression
	 * @return a reference expression to the declared variable
	 */
	public Expression<Integer> declareInteger(String name, Expression<? extends Number> value) {
		Expression<Integer> i = new StaticReference(Integer.class, name);
		getStatements().add(new ExpressionAssignment<>(true, i, (Expression<Integer>) value));
		return i;
	}

	/**
	 * Declares a double-precision variable within this scope and initializes it with the given value.
	 * <p>Adds an {@link ExpressionAssignment} statement to this scope's statements.</p>
	 *
	 * @param name  the name of the variable to declare
	 * @param value the initial value expression
	 * @return a reference expression to the declared variable
	 */
	public Expression<Double> declareDouble(String name, Expression<? extends Number> value) {
		Expression<Double> i = new StaticReference(Double.class, name);
		getStatements().add(new ExpressionAssignment<>(true, i, (Expression) value));
		return i;
	}

	/**
	 * Declares an array variable within this scope.
	 * <p>Adds an {@link ArrayDeclaration} statement and returns a reference to the array.
	 * The array is configured with offset disabled.</p>
	 *
	 * @param name the name of the array variable
	 * @param size the size expression for the array; must evaluate to a value greater than 0
	 * @return an {@link ArrayVariable} reference to the declared array
	 * @throws IllegalArgumentException if the size is less than 1
	 */
	public ArrayVariable<?> declareArray(String name, Expression<Integer> size) {
		if (size.intValue().orElse(1) <= 0) {
			throw new IllegalArgumentException("Array size cannot be less than 1");
		}

		ArrayDeclaration<Double> declaration = new ArrayDeclaration<>(Double.class, name, size);
		getStatements().add(declaration);
		return declaration.getVariable();
	}

	/**
	 * Creates an assignment statement within this scope.
	 * <p>Adds an {@link ExpressionAssignment} statement that assigns the source expression
	 * to the destination expression.</p>
	 *
	 * @param <V>  the type of value being assigned
	 * @param dest the destination expression (left-hand side)
	 * @param src  the source expression (right-hand side)
	 * @return the created assignment statement
	 */
	public <V> ExpressionAssignment<V> assign(Expression<V> dest, Expression<?> src) {
		ExpressionAssignment<V> assignment = new ExpressionAssignment<>(dest, (Expression) src);
		getStatements().add(assignment);
		return assignment;
	}

	/**
	 * Returns the arguments for this scope using the identity mapper.
	 *
	 * @return list of arguments
	 */
	protected List<Argument<?>> arguments() { return arguments(Function.identity()); }

	/**
	 * Collects and maps all arguments for this scope.
	 * <p>Arguments are collected from statements, child scopes, calls, metrics, and required
	 * scopes. If arguments have already been computed and cached, the cached
	 * version is returned.</p>
	 *
	 * @param <A>    the type to map arguments to
	 * @param mapper function to transform each argument
	 * @return list of mapped arguments with duplicates removed
	 * @throws UnsupportedOperationException if any argument is null
	 */
	protected <A> List<A> arguments(Function<Argument<?>, A> mapper) {
		return arguments.collect(mapper);
	}

	/**
	 * Converts argument dependencies that are backed by {@link Computation}s into required scopes.
	 * <p>This method performs a depth-first traversal to ensure that dependencies are converted
	 * in the correct order. Arguments backed by computations are either inlined (if simple enough)
	 * or added as required scopes with method calls.</p>
	 *
	 * <p>The conversion process:</p>
	 * <ol>
	 *   <li>Recursively process child scopes first (depth-first)</li>
	 *   <li>For each dependency, check if it's backed by a {@link Computation}</li>
	 *   <li>If the computation can be inlined, absorb it; otherwise, call it as a required scope</li>
	 *   <li>{@link #callAhead(List) Compose} this scope so that those calls run ahead of its content</li>
	 *   <li>Cache the resulting arguments list for future calls</li>
	 * </ol>
	 *
	 * <p>The dependencies of child scopes are included in those of their parent, so the conversion
	 * is depth first: the scope where a dependency originated converts it, which preserves the
	 * order in which the requirements must execute. Converting everything at the top level would
	 * preserve that order only when the dependency list happened to be in it.</p>
	 *
	 * <p>Only a variable with a {@link Variable#getGeneratingComputation() generating computation}
	 * is converted; any other dependency, such as an argument reference, stays an argument.</p>
	 *
	 * <p>A scope that is not a {@link #isSequence() sequence} cannot run a call ahead of its
	 * content, so it leaves such a dependency as an argument: the parent scope, which runs before
	 * it, converts it in turn, and at the top of the tree the computation remains a kernel of its
	 * own whose result is passed in.</p>
	 *
	 * @param context the kernel structure context for scope generation
	 * @return list of scope names that were converted (for deduplication in parent scopes)
	 */
	public List<String> convertArgumentsToRequiredScopes(KernelStructureContext context) {
		return arguments.convert(context);
	}

	/**
	 * Creates a method call expression for invoking this scope.
	 * <p>Constructs a {@link Method} reference that can be used to call this scope
	 * as a function, passing all argument variables and any additional parameters.</p>
	 *
	 * @param parameters additional parameters to pass to the method call
	 * @return a method reference for calling this scope
	 */
	public Method<?> call(Expression<?>... parameters) {
		List<Expression> args = new ArrayList<>();
		getArgumentVariables().stream()
				.map(a -> new InstanceReference((Variable) a))
				.forEach(args::add);
		for (Expression<?> p : parameters) { args.add(p); }
		return new Method(Double.class, getName(), args);
	}

	/**
	 * Determines whether this scope can be inlined into a parent scope.
	 * <p>Subclasses can override this method to indicate that they cannot be inlined
	 * due to structural constraints or other requirements.</p>
	 *
	 * @return true if this scope can be inlined, false otherwise
	 */
	public boolean isInlineable() {
		return true;
	}

	/**
	 * Attempts to inline the specified scope into this scope.
	 * <p>Inlining is only successful if the specified scope contains only simple
	 * assignments without declarations. Scopes with child scopes, required scopes, or variable
	 * declarations cannot be inlined.</p>
	 *
	 * <p>When successful, the statements of the specified scope are placed ahead of the
	 * statements of this scope.</p>
	 *
	 * @param s the scope to attempt to inline
	 * @return true if the scope was successfully inlined, false otherwise
	 */
	public boolean tryAbsorb(Scope<?> s) {
		if (!enableInlining) return false;

		if (!s.isInlineable()) return false;
		if (!s.getChildren().isEmpty()) return false;
		if (!s.getRequiredScopes().isEmpty()) return false;
		if (s.getStatements().stream()
				.map(v -> v instanceof ExpressionAssignment ? (ExpressionAssignment) v : null)
				.filter(Objects::nonNull).anyMatch(ExpressionAssignment::isDeclaration)) {
			return false;
		}

		statements.addAll(0, s.getStatements());
		return true;
	}

	/**
	 * Writes the {@link Statement}s of this {@link Scope} to the specified
	 * {@link CodePrintWriter}, then writes any {@link Scope}s included as children
	 * of this {@link Scope}, and then its {@link Metric}s, in that order.
	 *
	 * @param w  {@link CodePrintWriter} to use for encoding the {@link Scope}.
	 * @throws IllegalStateException if simplified statements remain to be
	 *         {@link #placeSimplifiedStatements() placed} ahead of this scope
	 */
	public void write(CodePrintWriter w) {
		writeMetadata(w);

		if (getKernelChildren() != null) {
			for (KernelIndexChild c : getKernelChildren()) {
				StaticReference ref = new StaticReference(c.getAliasType(), c.getName());
				w.println(new ExpressionAssignment(true, ref, c));
			}
		}

		for (Statement s : getStatements()) { w.println(s); }
		for (Scope s : getChildren()) { s.write(w); }
		for (Metric m : getMetrics()) { w.println(m); }
		w.flush();
	}

	/**
	 * Begins writing this scope, whatever its kind, by rendering its metadata. A scope whose
	 * simplified statements were never {@link #placeSimplifiedStatements() placed} would render
	 * without them, so it is refused.
	 *
	 * @param w the writer the scope is written to
	 * @throws IllegalStateException if simplified statements remain to be placed ahead of this scope
	 */
	protected void writeMetadata(CodePrintWriter w) {
		if (simplifiedStatements != null) {
			throw new IllegalStateException(getName() + " is written before the statements its " +
					"simplification left to placeSimplifiedStatements() were placed ahead of it");
		}

		w.renderMetadata(getMetadata());
	}

	/**
	 * Creates a simplified version of this scope by applying expression simplification
	 * to all contained elements.
	 * <p>This method recursively simplifies child scopes, required scopes and statements.
	 * It also processes expression replacements to extract common subexpressions. Simplifying a
	 * required scope can remove arguments from its function, so a {@link #isRequiredCall(Statement)
	 * call} of one becomes the {@link #call(Expression[]) call} of the simplified scope.</p>
	 *
	 * <p>A statement may {@link Statement#simplify(KernelStructureContext, int) simplify} into a
	 * {@link Scope} rather than a statement. Whatever kind of statement it is, the scope it became
	 * runs where the statement ran, after the statements before it and before those after it, which
	 * {@link StatementSimplification} arranges as leading statements and the scopes that follow
	 * them. The statements of every kind of scope run before the rest of its code, so the following
	 * scopes run between the leading statements and the rest: in a {@link #isSequence() sequence}
	 * they are its first children. A scope that is not a sequence repeats or chooses among its
	 * children, so its simplified statements are left for {@link #placeSimplifiedStatements()} to
	 * place ahead of it, and the scope returned has none.</p>
	 *
	 * <p>The scope returned is always of this scope's type, generated by {@link #generate(List)}, so
	 * a subclass overrides this method, calls it through {@code super}, and simplifies whatever else
	 * it holds on the result, as {@link Repeated} and {@link Cases} do. The statements are placed
	 * ahead of the scope only once the subclass is done, by whoever receives the simplified scope:
	 * {@link #simplify(KernelStructureContext)} at the root, and this method for children and
	 * required scopes.</p>
	 *
	 * @param context the kernel structure context providing simplification rules
	 * @param depth   the current recursion depth (used for nested simplification)
	 * @return a new simplified scope of this scope's type, whose simplified statements may remain
	 *         to be {@link #placeSimplifiedStatements() placed}
	 */
	@Override
	public Scope<T> simplify(KernelStructureContext context, int depth) {
		Scope<T> scope = (Scope<T>) generate(getChildren().stream()
				.map(s -> s.simplify(context, depth + 1).placeSimplifiedStatements())
				.collect(Collectors.toList()));
		scope.getRequiredScopes().addAll(getRequiredScopes().stream()
				.map(s -> s.simplify(context, depth + 1).placeSimplifiedStatements())
				.collect(Collectors.toList()));
		scope.getParameters().addAll(getParameters());

		StatementSimplification<T> statements =
				new StatementSimplification<>(this, scope.getRequiredScopes(), context);
		if (!statements.placeWithin(scope)) scope.simplifiedStatements = statements;
		scope.getMetrics().addAll(getMetrics());

		Set<KernelIndexChild> kernelChildren = new HashSet<>();
		if (getKernelChildren() != null) kernelChildren.addAll(getKernelChildren());
		scope.setKernelChildren(kernelChildren);
		return scope;
	}

	/**
	 * Simplifies this scope as the root of the structure being simplified, and
	 * {@link #placeSimplifiedStatements() places} its simplified statements.
	 *
	 * @param context the kernel structure context providing simplification rules
	 * @return the simplified scope, which runs everything this scope runs
	 */
	@Override
	public Scope<T> simplify(KernelStructureContext context) {
		return simplify(context, 0).placeSimplifiedStatements();
	}

	/**
	 * Returns the scope that runs the simplified statements of this simplified scope and then the
	 * rest of it. That is this scope itself unless {@link #simplify(KernelStructureContext, int)}
	 * left statements to place, because some of them became scopes and this scope is not a
	 * {@link #isSequence() sequence}. In that case it is a plain scope that
	 * {@link #createStandIn(Scope) stands in} for this one and runs the statements, then the scopes
	 * they became, and then this scope, so the code this scope renders before its children, such as
	 * declarations hoisted out of a loop, runs after all of them.
	 *
	 * <p>A subclass that overrides {@link #simplify(KernelStructureContext, int)} does not call this:
	 * the caller of {@code simplify} does, after the subclass has finished.</p>
	 *
	 * @return the scope that runs everything this scope runs
	 */
	public Scope<T> placeSimplifiedStatements() {
		if (simplifiedStatements == null) return this;

		StatementSimplification<T> statements = simplifiedStatements;
		simplifiedStatements = null;
		return statements.placeAhead(this);
	}

	/**
	 * Returns a plain {@link Scope} that stands in for this scope wherever it appears, including as
	 * the root scope of a kernel, so that code can run before {@code content}, a version of this
	 * scope that the caller adds among the children of the stand-in. The stand-in carries this
	 * scope's name, metadata, compute requirements, lane count, parameters, required scopes and
	 * metrics, and the simplified statements that remain to be
	 * {@link #placeSimplifiedStatements() placed} ahead of this scope; the required scopes and
	 * metrics are removed from {@code content}, so that the metrics still run last. Statements are
	 * not moved: the caller decides which code runs in the stand-in and which in {@code content}.
	 *
	 * <p>It is a plain scope rather than one of this scope's type: {@link #generate(List)} would
	 * reproduce the type, which for a {@link Repeated} loop renders a loop around its children.</p>
	 *
	 * @param content the version of this scope that the stand-in will run, which may be this scope
	 * @return a new plain scope with no statements and no children
	 */
	protected Scope<T> createStandIn(Scope<T> content) {
		Scope<T> standIn = new Scope<>(getName(), getMetadata());
		copyConfigurationTo(standIn);
		standIn.getParameters().addAll(getParameters());
		standIn.getRequiredScopes().addAll(getRequiredScopes());
		standIn.getMetrics().addAll(getMetrics());
		standIn.simplifiedStatements = simplifiedStatements;
		simplifiedStatements = null;
		content.getRequiredScopes().clear();
		content.getMetrics().clear();
		return standIn;
	}

	/**
	 * Generates a new scope with the given children while preserving this scope's configuration.
	 * <p>The new instance is created by {@link #createGenerated()}, which carries this scope's
	 * name, metadata and any subclass-specific state. This method then copies the configuration
	 * every scope shares — the reference index, compute requirements and lane count — onto it,
	 * and appends the given children.</p>
	 *
	 * @param children the child scopes to include in the generated scope
	 * @return a new scope with the specified children
	 */
	@Override
	public Parent<Scope<T>> generate(List<Scope<T>> children) {
		Scope<T> scope = createGenerated();
		copyConfigurationTo(scope);
		scope.getChildren().addAll(children);
		return scope;
	}

	/**
	 * Copies the configuration every scope shares — the reference index,
	 * {@link #getComputeRequirements() compute requirements} and {@link #getLaneCount() lane
	 * count} — from this scope onto {@code target}.
	 *
	 * <p>{@link #generate(List)} uses this after {@link #createGenerated()} so that the shared
	 * configuration is copied in one place. A caller that builds a replacement scope of a
	 * different type than this one — as {@link Repeated#promoteAccumulators()} does when it wraps
	 * a loop in a plain {@link Scope} — uses it directly rather than routing through
	 * {@link #generate(List)}, which would reproduce this scope's own type.</p>
	 *
	 * @param target the scope to copy this scope's shared configuration onto
	 */
	protected void copyConfigurationTo(Scope<T> target) {
		target.refIdx = refIdx;
		target.setComputeRequirements(getComputeRequirements());
		target.setLaneCount(getLaneCount());
	}

	/**
	 * Creates an empty scope of this scope's own type to receive the children and configuration
	 * copied by {@link #generate(List)}. The returned scope carries this scope's
	 * {@link #getName() name}, {@link #getMetadata() metadata} and any state particular to the
	 * subclass, such as a {@link Repeated} loop index; it does not carry the reference index,
	 * {@link #getComputeRequirements() compute requirements} or {@link #getLaneCount() lane count},
	 * which {@link #generate(List)} copies uniformly onto whatever this returns.
	 *
	 * <p>A subclass overrides only this method, so the shared configuration is copied in one
	 * place and a subclass cannot omit part of it — as the reference index and compute
	 * requirements were once omitted by the subclasses that supplied their own {@code generate}.</p>
	 *
	 * @return a new empty scope of this scope's type carrying its name, metadata and
	 *         subclass-specific state
	 */
	protected Scope<T> createGenerated() {
		return new Scope<>(getName(), getMetadata());
	}

	/**
	 * Returns a copy of this scope and its descendants in which every occurrence of
	 * {@code target} within a statement or variable expression has been replaced by
	 * {@code replacement}, mirroring {@link Expression#replace(Expression, Expression)}
	 * at the scope level.
	 *
	 * <p>Each statement rewrites its own expressions through
	 * {@link Statement#replace(Expression, Expression)}, except a {@link #isRequiredCall(Statement)
	 * call of a required scope}, whose arguments must remain those of the function it calls, and
	 * child scopes are rewritten recursively. Those calls, metrics, parameters, required scopes
	 * and kernel children are carried over unchanged. Subclasses that store expressions outside the
	 * statement list — such as {@link Repeated} loop bounds or {@link Cases} branch
	 * conditions — override this method to rewrite those as well.</p>
	 *
	 * @param target      the expression to find and replace
	 * @param replacement the expression to substitute for the target
	 * @return a new scope tree with the substitution applied
	 */
	public Scope<T> replace(Expression<?> target, Expression<?> replacement) {
		Scope<T> scope = (Scope<T>) generate(getChildren().stream()
				.map(c -> c.replace(target, replacement))
				.collect(Collectors.toList()));

		scope.getRequiredScopes().addAll(getRequiredScopes());
		scope.getParameters().addAll(getParameters());
		getStatements().forEach(s -> scope.getStatements().add(
				isRequiredCall(s) ? s : (Statement<?>) s.replace(target, replacement)));
		scope.getMetrics().addAll(getMetrics());

		if (getKernelChildren() != null) scope.setKernelChildren(new HashSet<>(getKernelChildren()));

		return scope;
	}

	/**
	 * Returns every {@link ExpressionAssignment} contained in this scope and its
	 * descendants as a flat list, or {@code null} when the scope tree contains anything
	 * whose memory behavior cannot be analyzed as a plain sequence of assignments.
	 *
	 * <p>Metrics, and statements that are not {@link ExpressionAssignment}s (such as calls), are
	 * opaque to this analysis, so any of them yields {@code null}. So does a scope that
	 * generates code besides its statements, declarations and children, which is why each
	 * subclass that generates such code overrides this method to return {@code null}: the code it adds may
	 * read memory invisibly to a flat list of assignments, as {@link Cases} branch conditions
	 * and {@link Repeated} loop bounds do.</p>
	 *
	 * @return the assignments in traversal order, or {@code null} if the tree is not analyzable
	 */
	public List<ExpressionAssignment<?>> collectAssignments() {
		if (!getMetrics().isEmpty()) return null;

		List<ExpressionAssignment<?>> assignments = new ArrayList<>();

		for (Statement<?> stmt : getStatements()) {
			if (!(stmt instanceof ExpressionAssignment)) return null;
			assignments.add((ExpressionAssignment<?>) stmt);
		}

		for (Scope<?> child : getChildren()) {
			List<ExpressionAssignment<?>> childAssignments = child.collectAssignments();
			if (childAssignments == null) return null;
			assignments.addAll(childAssignments);
		}

		return assignments;
	}

	/**
	 * Returns whether the only code this scope runs besides its statements, declarations and
	 * children is the body of its {@link #getRequiredScopes() required scopes}: it has no metrics,
	 * no required scope declares parameters of its own, and every {@link Statement#isCall() call} among
	 * its statements is a {@link #isRequiredCall(Statement) plain call} of a required scope. Its reads
	 * and writes are then those of its content and of its required scopes.
	 *
	 * @return true if this scope calls nothing but its parameterless required scopes
	 */
	public boolean isCallingOnlyRequiredScopes() {
		if (!getMetrics().isEmpty()) return false;

		for (Scope<?> required : getRequiredScopes()) {
			if (!required.getParameters().isEmpty()) return false;
		}

		return getStatements().stream()
				.filter(Statement::isCall)
				.allMatch(this::isRequiredCall);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The answer is read off the scope itself: each of its {@link Statement statements} and
	 * declarations answers for what it writes, an assignment through its destination, and each
	 * child scope answers for its own content in turn. A required scope is generated as a separate
	 * function that answers for its own writes the same way, so when the scope
	 * {@link #isCallingOnlyRequiredScopes() calls nothing else} they are part of the answer. Any
	 * other call, and any metric, runs code that is not among its statements, so a scope with one
	 * may write anything and the answer is always {@code true}.</p>
	 *
	 * <p>This accounts for the code that {@link #write(CodePrintWriter)} generates from the
	 * scope's statements, declarations and children, which is all the code any scope generates. A
	 * scope that repeats its children or chooses among them ({@link Repeated}, {@link Cases}) adds
	 * only bounds and conditions, which are expressions: they read memory but never write it.</p>
	 *
	 * <p>That an expression never writes is a contract on the code generated here, not a
	 * property checked for each expression: a call that may write ({@link Method}, such as a
	 * {@link #call(Expression[]) call of a scope}) belongs among the statements of the
	 * scope, where it is accounted for, and the function it calls among the required scopes,
	 * which answer for it.</p>
	 */
	@Override
	public boolean containsAssignment(ArrayVariable<?> array, long start, long end) {
		if (!isCallingOnlyRequiredScopes()) return true;

		for (Scope<?> required : getRequiredScopes()) {
			if (required.containsAssignment(array, start, end)) return true;
		}

		for (Statement<?> statement : getStatements()) {
			if (!isRequiredCall(statement) && statement.containsAssignment(array, start, end)) return true;
		}

		for (Scope<?> child : getChildren()) {
			if (child.containsAssignment(array, start, end)) return true;
		}

		return false;
	}

	/**
	 * Returns whether any {@link Statement#isAtomicUpdate() atomic update} is among the statements
	 * of this scope, of its children, or of the scopes it requires: whether the code generated
	 * from it needs whatever a language demands of a program that uses atomics.
	 *
	 * @return {@code true} if a statement anywhere in this scope's program is an atomic update
	 */
	public boolean containsAtomicUpdate() {
		return getStatements().stream().anyMatch(Statement::isAtomicUpdate)
				|| getChildren().stream().anyMatch(Scope::containsAtomicUpdate)
				|| getRequiredScopes().stream().anyMatch(Scope::containsAtomicUpdate);
	}

	/**
	 * Returns whether a {@link Expression#containsNonFiniteLiteral() non-finite literal} is in
	 * this scope's program (its statements, children and required scopes): whether the code
	 * generated from it must be compiled without assuming finite math.
	 *
	 * @return {@code true} if an expression anywhere in this scope's program is non-finite
	 */
	public boolean containsNonFiniteLiteral() {
		return getStatements().stream().anyMatch(Statement::containsNonFiniteLiteral)
				|| getChildren().stream().anyMatch(Scope::containsNonFiniteLiteral)
				|| getRequiredScopes().stream().anyMatch(Scope::containsNonFiniteLiteral);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Like {@link #containsAssignment(ArrayVariable, long, long)}, the names are read off the
	 * scope itself: each of its {@link Statement statements} and declarations adds what it
	 * assigns, and each child scope adds what its own content assigns. A {@link #isRequiredCall(Statement)
	 * call of a required scope} adds nothing: what the called function writes is accounted for
	 * by {@link #containsAssignment(ArrayVariable, long, long)}.</p>
	 */
	@Override
	public void appendAssignedNames(Set<String> names) {
		appendAssignedNames(names, statement -> true);
	}

	/**
	 * Adds to {@code names} the names of the variables assigned by the
	 * {@link Statement statements} and declarations of this scope and of its descendants that
	 * {@code included} accepts, so that an analysis which accounts for some statements by
	 * other means (as loop-invariant code motion does for the declarations it may hoist) learns
	 * what the rest of the scope assigns without walking the scope itself.
	 *
	 * <p>A subclass that assigns a variable besides its statements and declarations adds it
	 * here, as {@link Repeated} does for its index.</p>
	 *
	 * @param names    the set to which the names are added
	 * @param included which statements and declarations contribute their assigned names
	 */
	public void appendAssignedNames(Set<String> names, Predicate<Statement<?>> included) {
		for (Statement<?> statement : getStatements()) {
			if (!isRequiredCall(statement) && included.test(statement)) statement.appendAssignedNames(names);
		}

		for (Scope<?> child : getChildren()) {
			child.appendAssignedNames(names, included);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Like {@link #appendAssignedNames(Set)}, the names are read off the scope itself: each of
	 * its {@link Statement statements} adds what it replaces, and each child scope what its own
	 * content replaces. A subclass that replaces a variable besides its statements adds it here,
	 * as {@link Repeated} does for its index.</p>
	 */
	@Override
	public void appendReplacedNames(Set<String> names) {
		getStatements().forEach(statement -> statement.appendReplacedNames(names));
		getChildren().forEach(child -> child.appendReplacedNames(names));
	}

	/**
	 * Returns every {@link ArrayVariable} this scope {@link #getDependencies() depends on} that
	 * it may also write any element of, by {@link #containsAssignment(ArrayVariable, long, long)}.
	 *
	 * <p>The answer is as conservative as {@link #containsAssignment(ArrayVariable, long, long)}
	 * itself: code whose writes cannot be enumerated (a call of anything but a required scope,
	 * a metric) may write anything, so every array the scope refers to is returned for it,
	 * and a write through a wrapped destination (such as a {@link io.almostrealism.expression.Mask}
	 * of an element reference) counts as a write of every array the destination refers to. An
	 * analysis that must know which memory a body of code may change, such as the loop-variance
	 * analysis of {@link Repeated}, therefore cannot miss a write the scope can make to an array it
	 * refers to.</p>
	 *
	 * <p>An array declared within this scope or a descendant ({@link #declareArray(String, Expression)})
	 * is local storage, which {@link #getDependencies()} omits, so the arrays those
	 * {@link ArrayDeclaration}s declare are considered as well, after the dependencies.</p>
	 *
	 * @return a new list of the arrays this scope may write, dependencies first and then declared
	 *         arrays in traversal order
	 */
	public List<ArrayVariable<?>> collectWrittenArrays() {
		List<ArrayVariable<?>> candidates = new ArrayList<>();

		for (Argument<?> dependency : getDependencies()) {
			if (dependency.getVariable() instanceof ArrayVariable) {
				candidates.add((ArrayVariable<?>) dependency.getVariable());
			}
		}

		appendDeclaredArrays(candidates);

		List<ArrayVariable<?>> written = new ArrayList<>();

		for (ArrayVariable<?> array : candidates) {
			if (!written.contains(array) && containsAssignment(array, Long.MIN_VALUE, Long.MAX_VALUE)) {
				written.add(array);
			}
		}

		return written;
	}

	/**
	 * Returns the positions in {@link #getArgumentVariables()}, which are those of
	 * {@link #getArguments()}, of the arguments this scope may write any element of, by
	 * {@link #containsAssignment(ArrayVariable, long, long)}: the counterpart of
	 * {@link #collectWrittenArrays()} for the code that binds memory to each argument and needs to
	 * know which of that memory the scope can change.
	 *
	 * <p>The answer is as conservative as {@link #containsAssignment(ArrayVariable, long, long)}
	 * itself, so an argument is left out only when no code of the scope can write it.</p>
	 *
	 * @return a new set of the positions of the arguments this scope may write
	 */
	public BitSet getWrittenArguments() {
		return getArgumentPositions(argument -> containsAssignment(argument, Long.MIN_VALUE, Long.MAX_VALUE));
	}

	/**
	 * Returns the positions in {@link #getArgumentVariables()} of the arguments this scope
	 * {@link #isReadApart(ArrayVariable, ArrayVariable) may read apart} from {@code output}, for the
	 * code that binds memory to each argument and needs to know which of it {@code output} may share.
	 *
	 * @param output the array this scope writes its result to
	 * @return a new set of the positions of the arguments that may be read apart from {@code output}
	 */
	public BitSet getArgumentsReadApart(ArrayVariable<?> output) {
		return getArgumentPositions(argument -> isReadApart(argument, output));
	}

	/**
	 * Returns the positions in {@link #getArgumentVariables()} of the arguments {@code included} accepts.
	 *
	 * @param included which arguments are wanted
	 * @return a new set of the positions of those arguments
	 */
	private BitSet getArgumentPositions(Predicate<ArrayVariable<?>> included) {
		List<? extends ArrayVariable<?>> arguments = getArgumentVariables();
		return IntStream.range(0, arguments.size())
				.filter(i -> included.test(arguments.get(i)))
				.collect(BitSet::new, BitSet::set, BitSet::or);
	}

	/**
	 * Returns whether this scope may read an element of {@code array} other than one it writes in
	 * {@code output} later. If the arrays were the same memory, such an element could
	 * already have been replaced, by an earlier assignment or another work item. An array that is not
	 * read apart can share its memory with {@code output}, as in an in-place {@code x = x + y}.
	 *
	 * <p>Only a plain {@link #collectAssignments() sequence of assignments} says in which order
	 * elements are read and written. With any other code (a loop, a branch or a call), or when an
	 * assignment may write {@code output} at a position it does not name (as through a
	 * {@link io.almostrealism.expression.Mask} of an element), any read of {@code array} counts.</p>
	 *
	 * @param array  the array whose reads are in question
	 * @param output the array this scope writes its result to
	 * @return true unless every read of {@code array} is certain to be of an element still to be written
	 */
	public boolean isReadApart(ArrayVariable<?> array, ArrayVariable<?> output) {
		List<ExpressionAssignment<?>> assignments = getRequiredScopes().isEmpty() ? collectAssignments() : null;
		if (assignments == null || assignments.stream().anyMatch(assignment ->
				assignment.getAssignedPositions(output).isEmpty()
						&& assignment.containsAssignment(output, Long.MIN_VALUE, Long.MAX_VALUE))) {
			return containsRead(array, Long.MIN_VALUE, Long.MAX_VALUE);
		}

		List<Expression<?>> unwritten = new ArrayList<>();
		assignments.forEach(assignment -> unwritten.addAll(assignment.getAssignedPositions(output)));

		for (ExpressionAssignment<?> assignment : assignments) {
			if (!assignment.getReadPositions(array).isWithin(unwritten)) return true;
			unwritten.removeAll(assignment.getAssignedPositions(output));
		}

		return false;
	}

	/**
	 * Adds to {@code arrays} every array {@link Statement#appendDeclaredArrays(List) declared} by
	 * the statements of this scope and its descendants, in traversal order.
	 *
	 * @param arrays the list to add the declared arrays to
	 */
	public void appendDeclaredArrays(List<ArrayVariable<?>> arrays) {
		getStatements().forEach(statement -> statement.appendDeclaredArrays(arrays));

		for (Scope<?> child : getChildren()) {
			child.appendDeclaredArrays(arrays);
		}
	}

	/** Adds to {@code roots} the {@link Statement#appendExpressionRoots(List) expressions} of this scope's
	 * own statements, not those of its children. A subclass that holds other expressions adds them too. */
	public void appendExpressionRoots(List<Expression<?>> roots) {
		getStatements().stream().filter(Objects::nonNull).forEach(s -> s.appendExpressionRoots(roots));
	}

	/**
	 * Returns the {@link Index} of every loop in this scope and its descendants, in traversal
	 * order.
	 *
	 * @return a new list of the loop indices
	 * @see #appendLoopIndices(List)
	 */
	public List<Index> collectLoopIndices() {
		List<Index> indices = new ArrayList<>();
		appendLoopIndices(indices);
		return indices;
	}

	/**
	 * Adds to {@code indices} the {@link Index} of every loop in this scope and its
	 * descendants, in traversal order, so that an analysis of expressions which may refer to a
	 * loop index through the {@link Index} interface, rather than through a variable
	 * dependency, knows which indices advance inside this scope.
	 *
	 * <p>A plain scope declares no index of its own and only asks its children; a subclass
	 * that advances an index adds it here, as {@link Repeated} does.</p>
	 *
	 * @param indices the list to which the indices are added
	 */
	public void appendLoopIndices(List<Index> indices) {
		for (Scope<?> child : getChildren()) {
			child.appendLoopIndices(indices);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Like {@link #containsAssignment(ArrayVariable, long, long)}, the answer is read off the
	 * scope itself: each of its {@link Statement statements} and declarations records what it
	 * reads, each child scope records what its own content reads, and so does each required scope
	 * when the scope {@link #isCallingOnlyRequiredScopes() calls nothing else}. A scope with any
	 * other call, or a metric, may read anything, so for it every position is read.</p>
	 *
	 * <p>A subclass that generates any other code which may read memory must override this
	 * method to account for it, as {@link Repeated} does for its loop condition and interval,
	 * and {@link Cases} for its branch conditions.</p>
	 */
	@Override
	public void appendReadPositions(ReadPositions reads) {
		if (!isCallingOnlyRequiredScopes()) {
			reads.addEverything();
			return;
		}

		for (Scope<?> required : getRequiredScopes()) {
			if (reads.isEverything()) return;
			required.appendReadPositions(reads);
		}

		for (Statement<?> statement : getStatements()) {
			if (reads.isEverything()) return;
			if (!isRequiredCall(statement)) statement.appendReadPositions(reads);
		}

		for (Scope<?> child : getChildren()) {
			if (reads.isEverything()) return;
			child.appendReadPositions(reads);
		}
	}

	/**
	 * Returns the signature string for this scope.
	 * <p>Uses the metadata signature if available, otherwise falls back to the scope name.</p>
	 *
	 * @return the signature string identifying this scope
	 */
	@Override
	public String signature() {
		String signature = getMetadata().getSignature();
		if (signature == null) signature = getName();

		return signature;
	}

	/**
	 * Compares this scope to another object for equality.
	 * <p>Two scopes are considered equal if they have the same name.</p>
	 *
	 * @param o the object to compare with
	 * @return true if the objects are equal, false otherwise
	 */
	@Override
	public boolean equals(Object o) {
		return Objects.equals(getName(), ((Scope) o).getName());
	}

	/**
	 * Returns a hash code for this scope based on its name.
	 *
	 * @return the hash code value
	 */
	@Override
	public int hashCode() {
		return getName() == null ? 0 : getName().hashCode();
	}

	/**
	 * Returns a description of this scope (its name).
	 *
	 * @return the scope name
	 */
	@Override
	public String describe() { return getName(); }

	/**
	 * Returns the console instance for logging.
	 *
	 * @return the scope's console
	 */
	@Override
	public Console console() { return console; }

	/**
	 * Replaces the common sub-expressions of the given statements: each candidate offered by
	 * {@code replacementTargets} that the statements compute is declared once, as a variable of
	 * this scope ahead of them, and the statements obtain its value from that variable, as
	 * described by {@link CommonSubexpressions}. {@link #simplify(KernelStructureContext, int)}
	 * applies this to its simplified statements, offering the
	 * {@link ExpressionCache#getCurrentFrequentExpressions() frequent expressions} of the active
	 * expression cache.
	 *
	 * @param statements         the list of statements to process
	 * @param replacementTargets supplier of expressions that are candidates for replacement,
	 *                           asked again after every round of replacements
	 * @return the processed statements with common subexpressions extracted
	 */
	protected List<Statement<?>> processReplacements(List<Statement<?>> statements,
													 Supplier<List<Expression<?>>> replacementTargets) {
		if (!ScopeSettings.enableReplacements) return statements;

		long start = System.nanoTime();

		try {
			return new CommonSubexpressions(this, statements).replace(replacementTargets);
		} finally {
			if (timing != null) {
				timing.recordDuration(getMetadata(), getMetadata(),
						"processReplacements", System.nanoTime() - start);
			}
		}
	}

	/**
	 * Returns the name of a new variable of this scope: the name of the scope followed by its
	 * reference index, which advances with every name returned, so no two names this scope
	 * returns are the same. {@link CommonSubexpressions} names the variables it declares for
	 * this scope this way.
	 *
	 * @return the name for the next variable of this scope
	 */
	String nextVariableName() {
		return getName() + "_" + refIdx++;
	}

	/**
	 * Recursively collects all declaration {@link ExpressionAssignment}s from this scope
	 * and all descendant scopes.
	 *
	 * <p>A declaration assignment is one where {@link ExpressionAssignment#isDeclaration()}
	 * returns true (e.g., {@code double f_0 = ...}). This is useful for scope-wide
	 * analysis such as dependency tracking, variance propagation, and optimization passes
	 * like loop-invariant code motion.</p>
	 *
	 * @return a list of all declaration assignments in this scope tree
	 */
	public List<ExpressionAssignment<?>> collectDeclarations() {
		List<ExpressionAssignment<?>> declarations = new ArrayList<>();
		appendDeclarations(declarations);
		return declarations;
	}

	/**
	 * Recursively collects declaration assignments into the provided list.
	 *
	 * @param declarations the list to add declarations to
	 */
	private void appendDeclarations(List<ExpressionAssignment<?>> declarations) {
		for (Statement<?> stmt : getStatements()) {
			if (stmt instanceof ExpressionAssignment) {
				ExpressionAssignment<?> assignment = (ExpressionAssignment<?>) stmt;
				if (assignment.isDeclaration()) {
					declarations.add(assignment);
				}
			}
		}

		for (Scope<?> child : getChildren()) {
			child.appendDeclarations(declarations);
		}
	}
}
