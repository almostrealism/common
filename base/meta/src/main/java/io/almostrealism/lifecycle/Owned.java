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

package io.almostrealism.lifecycle;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares that an instance field holds something its object owns, so that destroying the
 * object destroys the field's value.
 *
 * <p>The default {@link Destroyable#destroy()} releases the owned fields of the object. A class
 * whose only cleanup is releasing what it created therefore needs no {@code destroy()} of its
 * own; a class with further cleanup overrides {@code destroy()} and calls the {@code destroy()}
 * it overrides ({@code super.destroy()}, or {@code Destroyable.super.destroy()} when it
 * implements the interface directly), so that the chain of overrides ends at the default. An
 * override that does not call the one it overrides — including one inherited from a superclass
 * — leaves every owned field of the object unreleased.</p>
 *
 * <pre>{@code
 * public class Resampler implements Destroyable {
 *     @Owned private PackedCollection buffer;   // created by this object
 *     private PackedCollection weights;         // supplied by the caller: borrowed
 *
 *     public Resampler(PackedCollection weights) {
 *         this.weights = weights;
 *         this.buffer = new PackedCollection(1024);
 *     }
 * }
 * }</pre>
 *
 * <h2>Ownership rules</h2>
 * <ul>
 *   <li><strong>An object owns what it creates.</strong> Annotate a field only when the object
 *       itself allocated or compiled the value it holds, and nothing outside the object is
 *       responsible for releasing it.</li>
 *   <li><strong>Borrowed values are never annotated.</strong> A value a caller supplied —
 *       weights loaded by a {@code StateDictionary} and shared between models, a buffer passed
 *       to a constructor, a collaborator another object compiled — belongs to whoever created
 *       it. Leaving such a field unannotated is what keeps it alive when the borrower is
 *       destroyed; nothing unannotated is ever released by {@code destroy()}.</li>
 *   <li><strong>Ownership is declared, never handed over.</strong> There is no method through
 *       which another object can give this one something to own, so a field that a setter or a
 *       constructor argument fills with a caller's value must not be annotated. The one
 *       constructor argument that may be annotated is a part created solely to construct this
 *       object, by the factory that constructs it: the factory keeps no reference to it, and the
 *       documentation of that argument says that this object releases it.</li>
 * </ul>
 *
 * <h2>Supported fields</h2>
 * <p>The field must be a non-static, non-final instance field (it is cleared to {@code null}
 * once released) whose declared type is a {@link Destroyable} or an {@link Iterable}. The value
 * of an {@link Iterable} field is released element by element, in iteration order, destroying
 * each element that is {@link Destroyable} and skipping the rest; a value that is itself
 * {@link Destroyable} is destroyed as a whole even when it is also {@link Iterable}. Arrays and
 * maps are not supported. A field that breaks these rules is reported with an
 * {@link IllegalStateException} the first time an instance of its class releases its owned
 * fields.</p>
 *
 * <h2>Order</h2>
 * <p>Owned fields are released in ascending {@link #order()}. Fields with the same order are
 * released subclass first (the reverse of construction), and within one class in field-name
 * order, so the sequence is the same on every run.</p>
 *
 * @see Destroyable#destroy()
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface Owned {
	/**
	 * The position of this field in the release sequence: lower values are released first.
	 * Give a field a lower order when its value must be released before another owned value,
	 * for example a compiled operation that reads a buffer the object also owns.
	 *
	 * @return the release position of this field
	 */
	int order() default 0;
}
