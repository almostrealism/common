/*
 * Copyright 2023 Michael Murray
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
import io.almostrealism.compute.PhysicalScope;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Delegated;
import io.almostrealism.relation.DynamicProducer;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.uml.Nameable;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.Describable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * A {@link Variable} wraps some data that can be included in a {@link Scope}.
 *
 * <p>Variables represent named storage locations within a computation scope,
 * holding data of a specific type. They support delegation to other variables,
 * enabling aliasing and reference tracking in code generation.</p>
 *
 * <p>Key features:</p>
 * <ul>
 *   <li>Named storage with optional type information</li>
 *   <li>Physical scope assignment for memory allocation strategies</li>
 *   <li>Delegation support for variable aliasing</li>
 *   <li>Producer functions for lazy value computation</li>
 *   <li>Sort hints for ordering during code generation</li>
 * </ul>
 *
 * <p>Example usage:</p>
 * <pre>{@code
 * Variable<Double, ?> x = new Variable<>("x", Double.class);
 * Variable<Integer, ?> count = Variable.integer("count");
 *
 * // Create an instance reference for code generation
 * InstanceReference<?, ?> ref = x.ref();
 * }</pre>
 *
 * @param <T> the type of the underlying data this variable represents
 * @param <V> the self-referential type for delegation (typically the same as the implementing class)
 *
 * @see Scope
 * @see PhysicalScope
 * @see InstanceReference
 *
 * @author Michael Murray
 */
public class Variable<T, V extends Variable<T, ?>>
		implements Nameable, Delegated<V>, Describable, ConsoleFeatures {
	/** The name of this variable as it appears in generated code. */
	private String name;

	/** The physical scope that determines the memory allocation strategy for this variable. */
	private PhysicalScope physicalScope;

	/** A hint used to order this variable relative to others during code generation. */
	private int sortHint;

	/** The Java class representing the type of data this variable holds. */
	private Class<?> type;

	/** An optional supplier that produces evaluable values for this variable. */
	private Supplier<Evaluable<? extends T>> producer;

	/** An optional delegate variable to which operations are forwarded. */
	private V delegate;

	/**
	 * Creates a new variable with the specified name.
	 *
	 * @param name the name of the variable
	 */
	public Variable(String name) {
		this(name, null, null, null);
	}

	/**
	 * Creates a new variable with the specified name and type.
	 *
	 * @param name the name of the variable
	 * @param type the Java class representing the variable's data type
	 */
	public Variable(String name, Class<?> type) {
		this(name, null, type, null);
	}

	/**
	 * Creates a new variable with full specification.
	 *
	 * @param name     the name of the variable
	 * @param scope    the physical scope for memory allocation, or {@code null}
	 * @param type     the Java class representing the variable's data type, or {@code null}
	 * @param producer a supplier that can produce evaluable values for this variable, or {@code null}
	 */
	public Variable(String name, PhysicalScope scope,
					Class<?> type,
					Supplier<Evaluable<? extends T>> producer) {
		setName(name);
		setPhysicalScope(scope);
		setType(type);
		setProducer(producer);
	}

	/** {@inheritDoc} */
	@Override
	public void setName(String n) { this.name = n; }

	/**
	 * {@inheritDoc}
	 *
	 * @return the name of this variable
	 */
	@Override
	public String getName() {
		return this.name;
	}

	/**
	 * Creates an {@link InstanceReference} pointing to this variable.
	 *
	 * <p>If this variable has a delegate, the reference will point to
	 * the delegate instead, ensuring proper aliasing behavior.</p>
	 *
	 * @return an instance reference for use in expressions and code generation
	 */
	public InstanceReference<?, ?> ref() {
		if (getDelegate() == null) {
			return new InstanceReference<>(this);
		} else {
			return getDelegate().ref();
		}
	}

	/**
	 * Renders a reference to this variable in the given language. A variable
	 * that is not an array has no elements, so the position is not used and
	 * the reference is the variable's name.
	 *
	 * @param lang     the language to render for
	 * @param position the position of the referenced element, or {@code null}
	 *                 for a reference to the variable as a whole
	 * @return the rendered reference
	 */
	public String referenceExpression(LanguageOperations lang, Expression<?> position) {
		return getName();
	}

	/**
	 * Returns the supplementary index of a reference to the element of this variable at the given
	 * position (see {@link InstanceReference#getIndex()}), which is derived from the position
	 * alone. A variable that is not an array has no elements to tell apart, so it is the position
	 * itself.
	 *
	 * @param position the position of the referenced element
	 * @return the supplementary index
	 */
	public Expression<?> getElementIndex(Expression<?> position) { return position; }

	/**
	 * Sets the physical scope for this variable.
	 *
	 * @param physicalScope the physical scope defining memory allocation strategy
	 */
	public void setPhysicalScope(PhysicalScope physicalScope) { this.physicalScope = physicalScope; }

	/**
	 * Returns the physical scope for this variable.
	 *
	 * @return the physical scope, or {@code null} if not set
	 */
	public PhysicalScope getPhysicalScope() { return physicalScope; }

	/**
	 * {@inheritDoc}
	 *
	 * @return the delegate variable, or {@code null} if this variable has no delegate
	 */
	@Override
	public V getDelegate() {
		if (delegate != null) {
			return delegate;
		}

		return null;
	}

	/**
	 * Sets the delegate variable for aliasing.
	 *
	 * @param delegate the variable to delegate to, or {@code null} to remove delegation
	 */
	public void setDelegate(V delegate) { this.delegate = delegate; }

	/**
	 * Sets a sort hint for ordering this variable during code generation.
	 *
	 * @param hint the sort hint value (lower values sort first)
	 * @deprecated Use explicit ordering mechanisms instead
	 */
	@Deprecated
	public void setSortHint(int hint) { this.sortHint = hint; }

	/**
	 * {@inheritDoc}
	 *
	 * @return the sort hint value
	 */
	public int getSortHint() { return sortHint; }

	/**
	 * Sets the producer function for this variable.
	 *
	 * @param producer the supplier that produces evaluable values; may be {@code null}
	 */
	private void setProducer(Supplier<Evaluable<? extends T>> producer) {
		this.producer = producer;
	}

	/**
	 * Returns the producer function for this variable.
	 *
	 * @return the supplier that can produce evaluable values, or {@code null}
	 */
	public Supplier<Evaluable<? extends T>> getProducer() { return producer; }

	/**
	 * Shorthand for {@code getProducer().getDelegate()}: the {@link Delegated#getDelegate()
	 * delegate} of the {@link #getProducer() producer} when the producer is {@link Delegated},
	 * or the producer itself otherwise. This does not redefine what the producer of a
	 * variable is; it only saves subclasses from repeating the check and the cast.
	 *
	 * <p>Exactly one level is unwrapped, rather than following the chain to
	 * {@link Delegated#getRootDelegate() the root}, because of what that first level is.
	 * The producer of a variable that is {@link Delegated} is a destination wrapper that
	 * supplies the memory for the output of a computation, and its delegate is that
	 * computation. The computation is what determines the count and the values held in
	 * this variable's memory. Anything the computation might in turn delegate to describes
	 * the output of a different producer, so continuing past it would answer questions
	 * about data this variable does not hold.</p>
	 *
	 * @return the producer delegate, or {@code null} if there is no producer
	 * @throws ClassCastException if the delegate is not a {@link Supplier}
	 */
	protected Supplier<Evaluable<? extends T>> getProducerDelegate() {
		Supplier<Evaluable<? extends T>> p = getProducer();
		return p instanceof Delegated ? (Supplier<Evaluable<? extends T>>) ((Delegated<?>) p).getDelegate() : p;
	}

	/**
	 * Returns the {@link Computation} from which the {@link Scope} that produces this variable's
	 * value can be generated: the {@link #getProducer() producer} when it is such a computation, or
	 * else its {@link Delegated#getDelegate() delegate} when the producer is {@link Delegated} and
	 * the delegate is one. A {@link DynamicProducer} does not qualify, because it is generally
	 * powered by a function and cannot generate a scope, and neither does a
	 * {@link ProducerArgumentReference}, which refers directly to data passed in at evaluation.
	 *
	 * @return the computation generating this variable's value, or {@code null} if there is none
	 */
	public Computation<?> getGeneratingComputation() {
		Supplier<Evaluable<? extends T>> p = getProducer();
		if (p instanceof ProducerArgumentReference) return null;
		if (p instanceof Computation && !(p instanceof DynamicProducer)) return (Computation<?>) p;
		if (!(p instanceof Delegated)) return null;

		Object delegate = ((Delegated<?>) p).getDelegate();
		if (delegate instanceof Computation && !(delegate instanceof DynamicProducer)
				&& !(delegate instanceof ProducerArgumentReference)) {
			return (Computation<?>) delegate;
		}

		return null;
	}

	/**
	 * Returns the {@link ProducerArgumentReference} this variable's value resolves to &mdash;
	 * the {@link #getProducer() producer} when it is itself a {@link ProducerArgumentReference},
	 * or its {@link Delegated#getDelegate() delegate} when the producer is {@link Delegated} and
	 * that delegate is a reference. A variable whose producer is neither is not an argument
	 * reference and yields {@code null}.
	 *
	 * <p>The producer is checked directly before its delegate, so a producer that is itself a
	 * reference is returned as-is rather than unwrapped &mdash; this is why the check is written
	 * out here rather than delegating to {@link #getProducerDelegate()}, which unwraps a
	 * {@link Delegated} producer first.</p>
	 *
	 * @return the argument reference this variable resolves to, or {@code null} if it is not one
	 */
	public ProducerArgumentReference getProducerArgumentReference() {
		Supplier<Evaluable<? extends T>> p = getProducer();

		if (p instanceof ProducerArgumentReference) {
			return (ProducerArgumentReference) p;
		}

		if (p instanceof Delegated && ((Delegated<?>) p).getDelegate() instanceof ProducerArgumentReference) {
			return (ProducerArgumentReference) ((Delegated<?>) p).getDelegate();
		}

		return null;
	}

	/**
	 * Sets the type of data this variable holds.
	 *
	 * @param type the Java class representing the data type; may be {@code null}
	 */
	private void setType(Class<?> type) {
		this.type = type;
	}

	/**
	 * Returns the type of data this variable holds.
	 *
	 * <p>If this variable has a delegate with a defined type, the delegate's
	 * type is returned instead.</p>
	 *
	 * @return the Java class representing the data type, or {@code null} if unknown
	 */
	public Class<?> getType() {
		if (getDelegate() != null && getDelegate().getType() != null) return getDelegate().getType();
		return type;
	}

	/**
	 * Returns a list of variables that this variable depends on.
	 *
	 * <p>Currently, this only includes the delegate variable if one exists.</p>
	 *
	 * @return a mutable list of dependency variables
	 */
	public List<Variable<?, ?>> getDependencies() {
		List<Variable<?, ?>> deps = new ArrayList<>();
		if (delegate != null) deps.add(delegate);
		return deps;
	}

	/**
	 * Adds to {@code arguments} the arguments that code using this variable requires: an
	 * argument for this variable with the given {@link Argument.Expectation}, followed by an
	 * argument for every variable it {@link #getDependencies() depends on}, recursively, each of
	 * which must be {@link Argument.Expectation#EVALUATE_AHEAD evaluated ahead} of that code.
	 * An argument already present is not added again.
	 *
	 * @param expectation how the code is expected to use this variable
	 * @param arguments   the list to which the arguments are added
	 */
	public void appendArguments(Argument.Expectation expectation, List<Argument<?>> arguments) {
		Argument<T> argument = new Argument<>(this, expectation);
		if (!arguments.contains(argument)) arguments.add(argument);

		for (Variable<?, ?> dependency : getDependencies()) {
			if (dependency != null) dependency.appendArguments(Argument.Expectation.EVALUATE_AHEAD, arguments);
		}
	}

	/**
	 * Determines whether {@code other} stands for the same data as this variable, so that a
	 * reference to one is a reference to the other. Unlike {@link #equals(Object)}, which
	 * requires every property of the two variables to agree, a variable is identified by its
	 * name, or by its producer when the two variables {@link #hasMatchingProducer have
	 * matching producers}, so that a reference to an argument still matches the target of a
	 * derivative when the two variables have different names.
	 *
	 * @param other the variable to compare with
	 * @return {@code true} if {@code other} stands for the same data as this variable
	 */
	public boolean isSameAs(Variable<?, ?> other) {
		return Objects.equals(getName(), other.getName()) || hasMatchingProducer(other);
	}

	/**
	 * Determines whether the {@link #getProducerDelegate() producer delegates} of this
	 * variable and {@code other} are {@link Computable} computations that
	 * {@link Computable#matches match}, and therefore stand for the same data even when
	 * either reaches that computation through a {@link Delegated} wrapper.
	 *
	 * @param other the variable to compare with
	 * @return {@code true} if both producer delegates are {@link Computable} and match
	 */
	public boolean hasMatchingProducer(Variable<?, ?> other) {
		Supplier<?> a = getProducerDelegate();
		Supplier<?> b = other.getProducerDelegate();
		return a instanceof Computable && b instanceof Computable && ((Computable) a).matches((Computable) b);
	}

	/**
	 * Determines whether this variable and {@code other} have {@link Delegated#getRootDelegate()
	 * root delegates} of the same name, and therefore refer to the same storage. A reference to
	 * a variable that delegates to another is created as a reference to the delegate, so a view
	 * of a variable and the variable itself, or two views of the same storage, share a root.
	 *
	 * @param other the variable to compare with
	 * @return {@code true} if both variables resolve to a root of the same name
	 */
	public boolean hasSameRoot(Variable<?, ?> other) {
		return Objects.equals(getRootDelegate().getName(), other.getRootDelegate().getName());
	}

	@Override
	public boolean equals(Object obj) {
		if (!(obj instanceof Variable)) return false;

		Variable v = (Variable) obj;
		if (!Objects.equals(name, v.name)) return false;
		if (!Objects.equals(physicalScope, v.getPhysicalScope())) return false;
		if (!Objects.equals(type, v.type)) return false;
		if (!Objects.equals(producer, v.getProducer())) return false;
		if (!Objects.equals(delegate, v.getDelegate())) return false;

		return true;
	}

	@Override
	public int hashCode() { return delegate == null ? name.hashCode() : delegate.hashCode(); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>If the producer implements {@link Describable}, includes its description.
	 * Otherwise, returns a simple representation with the class name and variable name.</p>
	 *
	 * @return a human-readable description of this variable
	 */
	@Override
	public String describe() {
		Supplier<?> p = getProducer();

		if (p instanceof Describable) {
			return getName() + " " + ((Describable) p).describe();
		}

		return getClass().getSimpleName() + " " + getName();
	}

	/**
	 * Creates a new integer variable with the specified name.
	 *
	 * <p>This is a convenience factory method for creating variables
	 * with {@link Integer} type.</p>
	 *
	 * @param name the name of the variable
	 * @return a new integer variable
	 */
	public static Variable<Integer, ?> integer(String name) {
		return new Variable<>(name, null, Integer.class, null);
	}
}
