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

import java.util.function.Function;

/**
 * An attribute of an audio sample that has a machine-computed value and,
 * independently, an optional value set by a person.
 *
 * <p>The two values occupy separate slots. Background analysis replaces only
 * the computed slot (through {@link #withComputed(Object)}); only an explicit
 * user correction writes the user slot (through {@link #withUser(ValueOption)}).
 * Because the two writers never share a slot, re-analysis cannot overwrite a
 * user correction, and the machine estimate is retained after a correction so it
 * can be re-estimated or compared with the user's value.</p>
 *
 * <p>The user slot holds a {@link ValueOption}, so a person's correction is assigned
 * directly: either a value, or {@linkplain ValueOption#none() none} (the person stated
 * the attribute has no value, for example that a sound has no key, against an estimate
 * that found one). A {@code null} user slot means there is no correction.</p>
 *
 * <p>{@link #resolved()} applies the precedence rule in one place: the user
 * correction when present (which resolves to {@code null} when it is none),
 * otherwise the computed value. Instances are immutable; the {@code with...}
 * methods return a new value.</p>
 *
 * @param computed the value written by analysis, or {@code null} when none
 * @param user     the correction a person made, or {@code null} when there is none
 * @param <T>      the type of the attribute's value
 * @see WaveDetails#getKey()
 * @see WaveDetails#getTempo()
 * @see WaveDetails#getInstrument()
 */
public record OverridableValue<T>(T computed, ValueOption<T> user) {

	/**
	 * Creates a value from a computed value and a plain override, where a {@code null} override means
	 * there is no correction. A correction stating there is no value is assigned through the canonical
	 * constructor or {@link #withUser(ValueOption)} instead. This is the record's earlier
	 * {@code (computed, override)} form, kept so existing source and compiled clients keep working.
	 *
	 * @param computed the value written by analysis, or {@code null} when none
	 * @param override the value a person set, or {@code null} when there is no correction
	 */
	public OverridableValue(T computed, T override) {
		this(computed, ValueOption.ofNullable(override));
	}

	/**
	 * Returns a value with neither slot populated.
	 *
	 * @param <T> the type of the attribute's value
	 * @return an empty value
	 */
	public static <T> OverridableValue<T> empty() {
		return new OverridableValue<>(null, null);
	}

	/**
	 * Returns the value consumers should read: the user correction when present
	 * ({@code null} when a person stated there is none), otherwise the computed value.
	 *
	 * @return the resolved value, or {@code null} when there is none
	 */
	public T resolved() {
		return user != null ? user.value() : computed;
	}

	/**
	 * Returns whether the resolved value comes from a user correction, including
	 * a correction stating that there is no value.
	 *
	 * @return true if the user slot is populated
	 */
	public boolean isUserSet() {
		return user != null;
	}

	/**
	 * Returns whether a person stated that the attribute has no value.
	 *
	 * @return true if the user slot holds {@linkplain ValueOption#none() none}
	 */
	public boolean isOverrideNone() {
		return user != null && user.isNone();
	}

	/**
	 * Returns the value a person assigned.
	 *
	 * @return the user correction's value, or {@code null} when there is no correction
	 *         or the correction is none
	 */
	public T override() {
		return user == null ? null : user.value();
	}

	/**
	 * Returns whether neither slot is populated.
	 *
	 * @return true if both the computed and the user slots are absent
	 */
	public boolean isEmpty() {
		return computed == null && user == null;
	}

	/**
	 * Returns a copy with the computed slot replaced and the user slot untouched.
	 *
	 * @param value the new computed value, or {@code null} to clear it
	 * @return the updated value
	 */
	public OverridableValue<T> withComputed(T value) {
		return new OverridableValue<>(value, user);
	}

	/**
	 * Returns a copy with the user slot assigned and the computed value untouched.
	 *
	 * @param correction the correction (a value or {@linkplain ValueOption#none() none}),
	 *                   or {@code null} to remove the correction
	 * @return the updated value
	 */
	public OverridableValue<T> withUser(ValueOption<T> correction) {
		return new OverridableValue<>(computed, correction);
	}

	/**
	 * Returns a copy with the user slot set to a value, or removed when it is {@code null};
	 * shorthand for {@link #withUser(ValueOption) withUser(ValueOption.ofNullable(value))}.
	 *
	 * @param value the new override, or {@code null} to remove the correction
	 * @return the updated value
	 */
	public OverridableValue<T> withOverride(T value) {
		return withUser(ValueOption.ofNullable(value));
	}

	/**
	 * Returns a copy whose user correction is taken from {@code other}, keeping this
	 * value's computed slot.
	 *
	 * @param other the value whose correction is carried over
	 * @return the updated value
	 */
	public OverridableValue<T> withUserCorrectionOf(OverridableValue<T> other) {
		return withUser(other.user);
	}

	/**
	 * Returns this value with each populated slot mapped, keeping a none correction;
	 * an absent slot stays absent.
	 *
	 * @param mapping maps a populated slot's value
	 * @param <R>     the mapped value type
	 * @return the mapped value
	 */
	public <R> OverridableValue<R> map(Function<? super T, ? extends R> mapping) {
		return new OverridableValue<>(computed == null ? null : mapping.apply(computed),
				user == null ? null : user.map(mapping));
	}
}
