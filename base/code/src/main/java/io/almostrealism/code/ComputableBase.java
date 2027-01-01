/*
 * Copyright 2025 Michael Murray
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

package io.almostrealism.code;

import io.almostrealism.compute.Process;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.Argument;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.uml.Named;
import io.almostrealism.util.DescribableParent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * {@link ComputableBase} is a foundational abstract class that provides the core infrastructure
 * for computable operations in the Almost Realism computation framework. It serves as the base
 * class for operations that can be compiled into executable compute kernels.
 *
 * <p>This class manages:
 * <ul>
 *   <li>Input producers that supply data to the computation</li>
 *   <li>Arguments that represent compiled input variables</li>
 *   <li>Expression variables used during computation</li>
 *   <li>Operation metadata for profiling and identification</li>
 *   <li>Function naming for generated code</li>
 * </ul>
 *
 * <p>The lifecycle of a {@link ComputableBase} instance typically involves:
 * <ol>
 *   <li>Construction with input {@link Producer}s</li>
 *   <li>Initialization via {@link #init()} to set up metadata and function names</li>
 *   <li>Argument assignment during scope preparation</li>
 *   <li>Execution of the compiled operation</li>
 *   <li>Resource cleanup via {@link #destroy()}</li>
 * </ol>
 *
 * <p>Subclasses should implement the abstract methods to define specific computation logic
 * and how the operation should be compiled and executed.
 *
 * @param <I> the type of input data consumed by this computation
 * @param <T> the type of result produced by this computation
 *
 * @author Michael Murray
 * @see ComputableParallelProcess
 * @see ComputationBase
 * @see Producer
 */
public abstract class ComputableBase<I, T> implements
		ComputableParallelProcess<Process<?, ?>, T>,
		DescribableParent<Process<?, ?>>,
		Destroyable, OperationInfo, Named, NamedFunction {

	/**
	 * The name of the function that will be generated for this computation.
	 * This is used as an identifier in generated code and for debugging purposes.
	 */
	private String function;

	/**
	 * The list of input {@link Producer}s that supply data to this computation.
	 * These producers are evaluated to provide the input values when the computation executes.
	 */
	private List<Producer<I>> inputs;

	/**
	 * The list of {@link Argument}s corresponding to the compiled input variables.
	 * This is populated during scope preparation and represents the mapping between
	 * input producers and their corresponding variables in the generated code.
	 */
	private List<Argument<? extends I>> arguments;

	/**
	 * Intermediate expression variables used during the computation.
	 * These are temporary variables that may be needed for complex calculations.
	 */
	private List<ExpressionAssignment<?>> variables;

	/**
	 * Metadata about this operation, including its name, signature, and profiling information.
	 * This is used for debugging, logging, and performance analysis.
	 */
	private OperationMetadata metadata;

	/** Whether this computation has been {@link #destroy() destroyed} since it was last used. */
	private boolean destroyed;

	/**
	 * Whether {@link #destroy()} has reset the arguments of this computation and of everything
	 * beneath it since this computation was last used, so that none are held on its account.
	 */
	private boolean released;

	/**
	 * Constructs a new {@link ComputableBase} with the specified input producers.
	 *
	 * @param input the input producers that will supply data to this computation
	 */
	@SafeVarargs
	public ComputableBase(Producer<I>... input) {
		setInputs(input);
	}

	/**
	 * Sets the function name for this computation.
	 * This name is used as an identifier in generated code.
	 *
	 * @param name the function name to set
	 */
	@Override
	public void setFunctionName(String name) { function = name; }

	/**
	 * Returns the function name for this computation.
	 *
	 * @return the function name, or {@code null} if not set
	 */
	@Override
	public String getFunctionName() { return function; }

	/**
	 * Sets the operation metadata for this computation.
	 *
	 * @param metadata the metadata to associate with this operation
	 */
	protected void setMetadata(OperationMetadata metadata) { this.metadata = metadata; }

	/**
	 * Returns the operation metadata for this computation.
	 *
	 * @return the operation metadata, or {@code null} if not initialized
	 */
	@Override
	public OperationMetadata getMetadata() { return metadata; }

	/**
	 * Returns the human-readable name of this operation.
	 * The name is derived from the class name and function name using {@link OperationAdapter}.
	 *
	 * @return the operation name
	 */
	@Override
	public String getName() { return OperationAdapter.operationName(null, getClass(), getFunctionName()); }

	/**
	 * Sets the input producers from a varargs array.
	 *
	 * @param input the input producers
	 */
	@SafeVarargs
	protected final void setInputs(Producer<I>... input) { setInputs(Arrays.asList(input)); }

	/**
	 * Sets the input producers from a list.
	 *
	 * @param inputs the list of input producers
	 */
	protected void setInputs(List<Producer<I>> inputs) {
		this.inputs = inputs;
		markInUse();
	}

	/**
	 * Returns the list of input producers for this computation.
	 *
	 * @return the list of input producers
	 */
	public List<Producer<I>> getInputs() { return inputs; }

	/**
	 * Sets the compiled arguments for this computation.
	 * Arguments represent the mapping between input producers and generated code variables.
	 *
	 * @param arguments the list of arguments
	 */
	protected void setArguments(List<Argument<? extends I>> arguments) {
		this.arguments = arguments;
		markInUse();
	}

	/**
	 * Returns the compiled arguments for this computation.
	 * This method is synchronized to ensure thread-safe access.
	 *
	 * @return the list of arguments, or {@code null} if not yet compiled
	 */
	public synchronized List<Argument<? extends I>> getArguments() {
		return arguments;
	}

	/**
	 * Returns the array variables corresponding to the compiled arguments.
	 * Each argument's variable represents an input array in the generated code.
	 *
	 * @return the list of argument variables, or {@code null} if arguments are not set
	 */
	public synchronized List<ArrayVariable<? extends I>> getArgumentVariables() {
		if (getArguments() == null) return null;

		return getArguments().stream()
				.map(arg -> Optional.ofNullable(arg).map(Argument::getVariable).orElse(null))
				.map(var -> (ArrayVariable<? extends I>) var)
				.collect(Collectors.toList());
	}

	/**
	 * Retrieves the argument variable corresponding to a specific input producer.
	 *
	 * @param input the input supplier to find the argument for
	 * @return the corresponding array variable
	 * @throws IllegalArgumentException if this computation is not compiled
	 */
	public ArrayVariable getArgumentForInput(Supplier<Evaluable<? extends I>> input) {
		if (getArgumentVariables() == null) {
			throw new IllegalArgumentException(getName() + " is not compiled");
		}

		return OperationAdapter.getArgumentForInput((List) getArgumentVariables(), (Supplier) input);
	}

	/**
	 * Resets the compiled arguments, clearing the argument list.
	 * This should be called when the computation needs to be recompiled.
	 */
	public void resetArguments() { this.arguments = null; }

	/**
	 * Initializes this computation by setting up the function name and metadata.
	 * This method should be called before the computation is compiled or executed.
	 *
	 * <p>If no function name has been set, a default name is generated based on the class.
	 * The metadata is created and prepared using {@link #prepareMetadata(OperationMetadata)}.
	 * Any existing intermediate variables are purged.
	 */
	public void init() {
		if (function == null) setFunctionName(OperationAdapter.functionName(getClass()));
		metadata = prepareMetadata(new OperationMetadata(getFunctionName(), getName()));

		purgeVariables();
	}

	/**
	 * Prepares and potentially modifies the operation metadata before it is finalized.
	 * Subclasses can override this method to add additional metadata.
	 *
	 * @param metadata the initial metadata to prepare
	 * @return the prepared metadata (may be the same instance or a modified version)
	 */
	protected OperationMetadata prepareMetadata(OperationMetadata metadata) {
		return metadata;
	}

	/**
	 * Adds an intermediate expression variable to this computation.
	 * These variables are used for temporary calculations during execution.
	 *
	 * @param v the expression assignment to add
	 */
	public void addVariable(ExpressionAssignment<?> v) {
		if (variables == null) {
			variables = new ArrayList<>();
		}

		variables.add(v);
	}

	/**
	 * Returns the list of intermediate expression variables.
	 *
	 * @return the list of variables, or an empty list if none have been added
	 */
	public List<ExpressionAssignment<?>> getVariables() { return variables == null ? Collections.emptyList() : variables; }

	/**
	 * Clears all intermediate expression variables.
	 * This is typically called during initialization or reset.
	 */
	public void purgeVariables() { this.variables = null; }

	/**
	 * Destroys this computation and releases associated resources.
	 * This method recursively destroys all input producers and resets the arguments.
	 *
	 * <p>It is safe to call any number of times: once this computation has been destroyed, it does
	 * nothing until the computation is {@link #markInUse() used again}. An input that several
	 * computations share therefore destroys its own inputs for the first of them only, and
	 * destroying a graph takes time proportional to its size rather than to the number of paths
	 * through it. Resetting the arguments does not repeat the work of the inputs either, since each
	 * of them has been {@link #isReleased() released} by the time it is reached.</p>
	 *
	 * <p>Because a second call does nothing, everything is attempted by the first: an input that
	 * cannot be destroyed does not prevent the other inputs from being destroyed or the arguments
	 * from being reset. The failure is rethrown afterwards, as {@link Try#runAll(Iterable)}
	 * describes.</p>
	 *
	 * <p>After calling this method, the computation should not be used without
	 * re-initialization.
	 */
	@Override
	public void destroy() {
		synchronized (this) {
			if (destroyed) return;
			destroyed = true;
		}

		List<Runnable> releases = new ArrayList<>();
		if (getInputs() != null) {
			getInputs().stream().filter(Objects::nonNull)
					.forEach(input -> releases.add(input::destroy));
		}

		Try.runAll(releases, () -> {
			resetArguments();
			markReleased();
		});
	}

	/** Records that {@link #destroy()} has reset the arguments, unless this computation is in use again. */
	private synchronized void markReleased() { released = destroyed; }

	/**
	 * Returns whether this computation has been {@link #destroy() destroyed}, and not used since,
	 * with its arguments and those of everything beneath it reset, so that a reset that reaches it
	 * has nothing to do beneath it. An input that could not be destroyed was still reset. If the
	 * reset itself failed, this is false and a later reset descends again.
	 *
	 * @return true if nothing beneath this computation holds arguments on its account
	 */
	protected synchronized boolean isReleased() { return released; }

	/**
	 * Records that this computation has obtained something that {@link #destroy()} releases, so
	 * that the next call to it takes effect even if this computation was destroyed before. This is
	 * done when the inputs or the arguments are set; a subclass that obtains anything else calls
	 * this when it does.
	 */
	protected synchronized void markInUse() {
		destroyed = false;
		released = false;
	}

	/**
	 * Returns a human-readable description of this computation including its children.
	 * The description includes the short description from metadata and a comma-separated
	 * list of child descriptions.
	 *
	 * @param children the list of child descriptions
	 * @return a formatted description string
	 */
	@Override
	public String description(List<String> children) {
		return Optional.ofNullable(getMetadata()).map(OperationMetadata::getShortDescription).orElse("null") +
				"(" + String.join(", ", children) + ")";
	}
}
