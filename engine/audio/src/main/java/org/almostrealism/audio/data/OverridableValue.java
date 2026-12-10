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
 * @param computed the value written by analysis, or {@code null} when none
 * @param override the value set by a user correction, or {@code null} when none
 * @param <T>      the type of the attribute's value
 * @see WaveDetails#getKey()
 * @see WaveDetails#getTempo()
 * @see WaveDetails#getInstrument()
 */
public record OverridableValue<T>(T computed, T override) {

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
	 * Returns the value consumers should read: the user override when present,
	 * otherwise the computed value.
	 *
	 * @return the resolved value, or {@code null} when neither slot is populated
	 */
	public T resolved() {
		return override != null ? override : computed;
	}

	/**
	 * Returns whether the resolved value comes from a user correction.
	 *
	 * @return true if and only if the override slot is populated
	 */
	public boolean isUserSet() {
		return override != null;
	}

	/**
	 * Returns whether neither slot is populated.
	 *
	 * @return true if both the computed and the override slots are absent
	 */
	public boolean isEmpty() {
		return computed == null && override == null;
	}

	/**
	 * Returns a copy with the computed slot replaced and the override untouched.
	 *
	 * @param value the new computed value, or {@code null} to clear it
	 * @return the updated value
	 */
	public OverridableValue<T> withComputed(T value) {
		return new OverridableValue<>(value, override);
	}

	/**
	 * Returns a copy with the override slot replaced and the computed value untouched.
	 *
	 * @param value the new override, or {@code null} to clear it
	 * @return the updated value
	 */
	public OverridableValue<T> withOverride(T value) {
		return new OverridableValue<>(computed, value);
	}
}
