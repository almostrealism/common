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
import io.almostrealism.code.ProducerArgumentReference;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Delegated;
import io.almostrealism.relation.DynamicProducer;
import io.almostrealism.scope.Argument.Expectation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * The arguments of one {@link Scope}: the variables its code depends on that are not its own
 * storage, which the function generated from it receives. They are collected from the content of
 * the scope, and those a {@link Computation} produces are converted into
 * {@link Scope#getRequiredScopes() required scopes} of it, so that the computation is inlined or
 * called ahead of the scope's content rather than evaluated as a kernel of its own.
 *
 * <p>{@link Scope#arguments(Function)} and
 * {@link Scope#convertArgumentsToRequiredScopes(KernelStructureContext)} are answered by this
 * class. Each scope holds its own instance, which keeps the arguments a conversion leaves, so that
 * they are converted once.</p>
 *
 * @see Scope#getArguments()
 * @see Scope#getDependencies()
 */
class ScopeArguments {
	/** The scope whose arguments these are. */
	private final Scope<?> scope;

	/** The arguments the last {@link #convert(KernelStructureContext) conversion} left, if any. */
	private List<Argument<?>> converted;

	/**
	 * Creates the arguments of the given scope.
	 *
	 * @param scope the scope whose arguments these are
	 */
	ScopeArguments(Scope<?> scope) {
		this.scope = scope;
	}

	/**
	 * Returns whether the arguments have been {@link #convert(KernelStructureContext) converted},
	 * in which case the arguments the conversion left are kept: those it did not convert, the
	 * dependencies of the scopes it inlined, and the arguments of the scopes it calls ahead of the
	 * content of the scope.
	 *
	 * @return true if a conversion has taken place
	 */
	boolean isConverted() { return converted != null; }

	/**
	 * Collects and maps all arguments of the scope.
	 * <p>Arguments are collected from statements, child scopes, calls, metrics, and required
	 * scopes. Once the arguments have been {@link #isConverted() converted}, the arguments the
	 * conversion left are used instead of those of the statements, child scopes, calls and
	 * metrics.</p>
	 *
	 * <p>An array {@link Scope#appendDeclaredArrays(List) declared} by the scope or by a descendant
	 * is local storage, not an argument, whichever of them declares it: a child is written in the
	 * same block as the children after it, so an array one child declares may be used by the
	 * next.</p>
	 *
	 * @param <A>  the type to map arguments to
	 * @param mapper function to transform each argument
	 * @return list of mapped arguments with duplicates removed
	 * @throws UnsupportedOperationException if any argument is null
	 */
	<A> List<A> collect(Function<Argument<?>, A> mapper) {
		List<Argument<?>> args = new ArrayList<>();

		if (converted == null) {
			List<ArrayVariable<?>> localArrays = new ArrayList<>();
			scope.appendDeclaredArrays(localArrays);
			List<String> declaredArrays = localArrays.stream()
					.map(Variable::getName)
					.collect(Collectors.toList());

			Argument.dependencies(scope.getStatements().stream()
					.filter(Predicate.not(scope::isRequiredCall))
					.flatMap(e -> e.getDependencies().stream()).collect(Collectors.toList())).stream()
					.filter(v -> !declaredArrays.contains(v.getVariable().getName()))
					.forEach(args::add);
			Argument.sort(args);

			List<String> declaredParameters = scope.getParameters().stream()
					.map(Variable::getName)
					.collect(Collectors.toList());

			scope.stream()
					.map(Scope::arguments)
					.flatMap(List::stream)
					.filter(v -> !declaredArrays.contains(v.getVariable().getName()))
					.filter(v -> !declaredParameters.contains(v.getVariable().getName()))
					.forEach(args::add);

			scope.getRequiredScopes().stream()
					.filter(s -> scope.getStatements().stream().anyMatch(st -> st.isCallOf(s)))
					.map(Scope::getArgumentVariables)
					.flatMap(List::stream)
					.forEach(v -> args.add(new Argument((Variable) v, Expectation.EVALUATE_AHEAD)));

			scope.getMetrics().stream()
					.map(Metric::getArguments)
					.flatMap(List::stream)
					.map(v -> v.getDependencies())
					.flatMap(List::stream)
					.forEach(v -> args.add(new Argument(v, Expectation.WILL_ALTER)));
		} else {
			args.addAll(converted.stream()
					.map(arg -> (Argument<?>) arg)
					.collect(Collectors.toList()));
		}

		scope.getRequiredScopes().stream()
				.map(Scope::arguments)
				.flatMap(List::stream)
				.forEach(v -> args.add((Argument<?>) v));

		if (args.stream().anyMatch(Objects::isNull)) {
			throw new UnsupportedOperationException();
		}

		return Argument.removeDuplicates(args).stream().map(mapper).collect(Collectors.toList());
	}

	/**
	 * Converts argument dependencies of the scope that are backed by {@link Computation}s into
	 * required scopes, as described by {@link Scope#convertArgumentsToRequiredScopes(KernelStructureContext)},
	 * and keeps the arguments that are left, which {@link #collect(Function)} uses from then on.
	 *
	 * <p>Because of the fact that child scopes have dependencies which are included in
	 * the dependencies of the parent scope, this conversion must be depth first.
	 * This gives the scope where the dependency originated the opportunity to
	 * converted it into a dependency, rather than converting everything into a
	 * required scope at the top level which will often not preserve the expected
	 * order of execution of those requirements, unless somehow the dependency list
	 * is coincidentally in the correct order.</p>
	 *
	 * <p>Each dependency is then considered in turn:</p>
	 * <ul>
	 *   <li>Argument references may be Computations, but they cannot
	 *       be converted to required scopes because they refer directly
	 *       to data passed into evaluation of the compiled Scope.</li>
	 *   <li>If the argument variable is produced by a computation, or is
	 *       produced by something that delegates to a computation, it
	 *       should be converted to a required scope.
	 *       DynamicProducers are excluded, however, because it is not
	 *       generally possible to generate a Scope from a producer
	 *       that is powered by a Function, as most are.</li>
	 *   <li>If the computation has already been converted,
	 *       skip over it.</li>
	 *   <li>If the variable in fact refers to this Scope, it should not be
	 *       recursively made into a requirement of itself.
	 *       Function names are globally unique, making this detection possible
	 *       but there is perhaps a better way than string comparison eventually.</li>
	 *   <li>If the computation produces a Scope that was already
	 *       converted by a child scope, skip over it.</li>
	 *   <li>If the Scope contains this Scope, it should not be
	 *       recursively made into a requirement of itself.</li>
	 *   <li>If the Scope has ComputeRequirements that are not
	 *       included in this Scope, it should not be included
	 *       as it may need to target a different computing device.</li>
	 *   <li>A kernel that assigns several lanes to each work item is dispatched
	 *       with its own number of threads, so it remains a kernel of its own.</li>
	 *   <li>Otherwise the required Scope's arguments are recursively converted
	 *       into required scopes themselves, and the scope is inlined, or else
	 *       called ahead of this scope's content. The dependencies of a called
	 *       scope will be covered by inspecting the required scope, so there is
	 *       no need to add them here.</li>
	 * </ul>
	 *
	 * @param context the kernel structure context for scope generation
	 * @return list of scope names that were converted (for deduplication in parent scopes)
	 */
	List<String> convert(KernelStructureContext context) {
		List<String> convertedScopes = new ArrayList<>();
		scope.stream().map(tScope -> tScope.convertArgumentsToRequiredScopes(context))
				.flatMap(List::stream).forEach(convertedScopes::add);

		List<Argument<?>> args = new ArrayList<>();
		List<Computation> convertedComputations = new ArrayList<>();
		List<Scope<?>> called = new ArrayList<>();

		scope.getDependencies()
				.stream()
				.map(arg -> {
					Variable<?, ?> var = arg.getVariable();

					if (var.getProducer() instanceof ProducerArgumentReference) {
						return Collections.singletonList(arg);
					}

					Computation computation = null;

					if (var.getProducer() instanceof Computation &&
							!(var.getProducer() instanceof DynamicProducer)) {
						computation = (Computation) var.getProducer();
					} else if (var.getProducer() instanceof Delegated) {
						Delegated delegated = (Delegated) var.getProducer();
						if (delegated.getDelegate() instanceof Computation &&
								!(delegated.getDelegate() instanceof DynamicProducer) &&
								!(delegated.getDelegate() instanceof ProducerArgumentReference)) {
							computation = (Computation) delegated.getDelegate();
						}
					}

					if (computation == null) {
						return Collections.singletonList(arg);
					}

					if (convertedComputations.contains(computation)) {
						return Collections.emptyList();
					}

					Scope<?> s = computation.getScope(context);
					if (s.getName() != null && s.getName().equals(scope.getName())) {
						return Collections.singletonList(arg);
					}

					if (convertedScopes.contains(s.getName())) {
						return Collections.singletonList(arg);
					}

					if (s.contains(scope)) {
						return Collections.singletonList(arg);
					}

					if (s.getComputeRequirements() != null &&
							s.getComputeRequirements().stream().anyMatch(r -> !scope.includesComputeRequirement(r))) {
						return Collections.singletonList(arg);
					}

					if (s.getLaneCount() > 1) {
						return Collections.singletonList(arg);
					}

					// Recursively convert the required Scope's arguments
					// into required scopes themselves
					// s.convertArgumentsToRequiredScopes();
					convertedScopes.addAll(s.convertArgumentsToRequiredScopes(context));

					// Inline the scope, otherwise call it ahead of this scope's content
					if (scope.tryAbsorb(s)) {
						convertedComputations.add(computation);
						convertedScopes.add(s.getName());
						return s.getDependencies();
					} else if (!scope.isSequence()) {
						return Collections.singletonList(arg);
					} else {
						s.setEmbedded(true);
						called.add(s);
						convertedComputations.add(computation);
						convertedScopes.add(s.getName());
						return Collections.emptyList();
					}
				})
				.map(list -> (List<Argument<?>>) list)
				.flatMap(List::stream)
				.forEach(args::add);

		scope.callAhead(called);
		called.forEach(s -> args.addAll(s.arguments()));
		this.converted = args;
		return convertedScopes;
	}
}
