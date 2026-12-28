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

package org.almostrealism.audio.data;

import java.util.Objects;
import java.util.function.Function;

/**
 * A value a person assigned to an attribute: either a value, or <em>none</em> (the person
 * stated the attribute has no value, for example that a sound has no key).
 *
 * <p>This is what the user slot of an {@link OverridableValue} holds, so that slot can be
 * assigned "none" directly instead of carrying a separate flag beside it. The absence of a
 * {@code ValueOption} (a {@code null} user slot) means there is no correction at all, which
 * is distinct from a correction to none.</p>
 *
 * @param value the assigned value, or {@code null} for none
 * @param <T>   the type of the attribute's value
 */
public record ValueOption<T>(T value) {

	/**
	 * Returns the option stating the attribute has no value. Every none option is
	 * {@linkplain #equals(Object) equal} to every other.
	 *
	 * @param <T> the type of the attribute's value
	 * @return the none option
	 */
	public static <T> ValueOption<T> none() {
		return new ValueOption<>(null);
	}

	/**
	 * Returns the option assigning the given value.
	 *
	 * @param value the assigned value, never {@code null}
	 * @param <T>   the type of the attribute's value
	 * @return the option holding the value
	 */
	public static <T> ValueOption<T> of(T value) {
		return new ValueOption<>(Objects.requireNonNull(value));
	}

	/**
	 * Returns the option assigning the given value, or {@code null} (no correction) when the
	 * value is {@code null}. This is how a nullable "value or remove" argument becomes a user slot.
	 *
	 * @param value the assigned value, or {@code null} for no correction
	 * @param <T>   the type of the attribute's value
	 * @return the option holding the value, or {@code null}
	 */
	public static <T> ValueOption<T> ofNullable(T value) {
		return value == null ? null : of(value);
	}

	/**
	 * Returns whether this option states the attribute has no value.
	 *
	 * @return true for the none option
	 */
	public boolean isNone() { return value == null; }

	/**
	 * Returns this option with its value mapped; the none option stays none.
	 *
	 * @param mapping maps the value
	 * @param <R>     the mapped value type
	 * @return the mapped option
	 */
	public <R> ValueOption<R> map(Function<? super T, ? extends R> mapping) {
		return isNone() ? none() : of(mapping.apply(value));
	}
}
