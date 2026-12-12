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
 * user correction writes the override slot (through {@link #withOverride(Object)}).
 * Because the two writers never share a slot, re-analysis cannot overwrite a
 * user correction, and the machine estimate is retained after a correction so it
 * can be re-estimated or compared with the user's value.</p>
 *
 * <p>{@link #resolved()} applies the precedence rule in one place: the override
 * when present, otherwise the computed value. Either slot may be {@code null},
 * meaning absent. Instances are immutable; the {@code with...} methods return a
 * new value.</p>
 *
 * <p>A person may also say that the attribute has <em>no</em> value (for example,
 * that a sound has no key) against an estimate that found one. That is recorded as
 * an explicit-none override ({@link #withOverrideNone()}): {@link #isUserSet()} is
 * true and {@link #resolved()} is {@code null}, while the computed slot is kept.
 * {@link #withOverride(Object) withOverride(null)} still means "no correction" and
 * clears an explicit-none override.</p>
 *
 * @param computed     the value written by analysis, or {@code null} when none
 * @param override     the value set by a user correction, or {@code null} when none
 * @param overrideNone true when a person stated that the attribute has no value;
 *                     only meaningful when {@code override} is {@code null}
 * @param <T>          the type of the attribute's value
 * @see WaveDetails#getKey()
 * @see WaveDetails#getTempo()
 * @see WaveDetails#getInstrument()
 */
public record OverridableValue<T>(T computed, T override, boolean overrideNone) {

	/**
	 * Normalises the components so that an explicit-none override never
	 * coexists with an override value.
	 */
	public OverridableValue {
		if (override != null) overrideNone = false;
	}

	/**
	 * Creates a value with the given computed and override slots and no
	 * explicit-none override.
	 *
	 * @param computed the value written by analysis, or {@code null} when none
	 * @param override the value set by a user correction, or {@code null} when none
	 */
	public OverridableValue(T computed, T override) {
		this(computed, override, false);
	}

	/**
	 * Returns a value with neither slot populated.
	 *
	 * @param <T> the type of the attribute's value
	 * @return an empty value
	 */
	public static <T> OverridableValue<T> empty() {
		return new OverridableValue<>(null, null, false);
	}

	/**
	 * Returns the value consumers should read: the user override when present,
	 * {@code null} when a person stated there is none, otherwise the computed value.
	 *
	 * @return the resolved value, or {@code null} when there is none
	 */
	public T resolved() {
		if (override != null) return override;
		return overrideNone ? null : computed;
	}

	/**
	 * Returns whether the resolved value comes from a user correction, including
	 * a correction stating that there is no value.
	 *
	 * @return true if the override slot is populated or an explicit-none override is set
	 */
	public boolean isUserSet() {
		return override != null || overrideNone;
	}

	/**
	 * Returns whether a person stated that the attribute has no value.
	 *
	 * @return true if an explicit-none override is set
	 */
	public boolean isOverrideNone() {
		return overrideNone && override == null;
	}

	/**
	 * Returns whether neither slot is populated and no explicit-none override is set.
	 *
	 * @return true if both the computed and the override slots are absent and the
	 *         value carries no explicit-none override
	 */
	public boolean isEmpty() {
		return computed == null && override == null && !overrideNone;
	}

	/**
	 * Returns a copy with the computed slot replaced and the override untouched.
	 *
	 * @param value the new computed value, or {@code null} to clear it
	 * @return the updated value
	 */
	public OverridableValue<T> withComputed(T value) {
		return new OverridableValue<>(value, override, overrideNone);
	}

	/**
	 * Returns a copy with the override slot replaced and the computed value untouched.
	 * Any explicit-none override is cleared.
	 *
	 * @param value the new override, or {@code null} to remove the correction
	 * @return the updated value
	 */
	public OverridableValue<T> withOverride(T value) {
		return new OverridableValue<>(computed, value, false);
	}

	/**
	 * Returns a copy recording that a person stated the attribute has no value.
	 * The computed slot is kept.
	 *
	 * @return the updated value
	 */
	public OverridableValue<T> withOverrideNone() {
		return new OverridableValue<>(computed, null, true);
	}

	/**
	 * Returns a copy whose user correction (value or explicit none) is taken
	 * from {@code other}, keeping this value's computed slot.
	 *
	 * @param other the value whose correction is carried over
	 * @return the updated value
	 */
	public OverridableValue<T> withUserCorrectionOf(OverridableValue<T> other) {
		return new OverridableValue<>(computed, other.override, other.overrideNone);
	}

	/**
	 * Returns this value with each populated slot mapped, keeping an explicit-none
	 * override; an absent slot stays absent.
	 *
	 * @param mapping maps a populated slot's value
	 * @param <R>     the mapped value type
	 * @return the mapped value
	 */
	public <R> OverridableValue<R> map(Function<? super T, ? extends R> mapping) {
		return new OverridableValue<>(computed == null ? null : mapping.apply(computed),
				override == null ? null : mapping.apply(override), overrideNone);
	}
}
