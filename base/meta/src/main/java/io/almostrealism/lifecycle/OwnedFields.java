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

import io.almostrealism.error.Try;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@link Owned} fields of one class, including those it inherits, in release order.
 *
 * <p>The fields are found by reflection once per class and cached for the life of the class
 * (see {@link #of(Class)}), so releasing the owned fields of an instance costs a read and a
 * write per field. A class with no owned fields has an empty layout, and releasing it does
 * nothing.</p>
 *
 * @see Destroyable#destroy()
 */
final class OwnedFields {
	/** The layout of every class whose owned fields have been released, computed on first use. */
	private static final ClassValue<OwnedFields> layouts = new ClassValue<>() {
		@Override
		protected OwnedFields computeValue(Class<?> type) {
			return new OwnedFields(type);
		}
	};

	/** The owned fields, in the order they are released. */
	private final List<Field> fields;

	/**
	 * Collects and validates the owned fields of {@code type} and its superclasses.
	 *
	 * <p>Every class in the hierarchy is inspected with {@link Class#getDeclaredFields()}, which
	 * resolves the type of each declared field, annotated or not. A class with a field whose type
	 * cannot be loaded at runtime (an absent optional dependency) therefore fails here with a
	 * {@link LinkageError} rather than being skipped. Skipping it could leak an owned field that
	 * class declares. Because {@link ClassValue} does not cache a failed computation, the same
	 * error is raised again on every later release.</p>
	 *
	 * @param type the class whose owned fields to collect
	 * @throws IllegalStateException if an {@link Owned} field is static, final, or of a type
	 *                               that cannot be released
	 * @throws NoClassDefFoundError  if the type of a field declared in the hierarchy cannot be
	 *                               loaded
	 */
	private OwnedFields(Class<?> type) {
		List<Field> found = new ArrayList<>();
		Map<Field, Integer> depths = new HashMap<>();
		int depth = 0;

		for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
			for (Field field : c.getDeclaredFields()) {
				if (!field.isAnnotationPresent(Owned.class)) continue;

				validate(field);
				field.setAccessible(true);
				found.add(field);
				depths.put(field, depth);
			}

			depth++;
		}

		found.sort(Comparator.<Field>comparingInt(f -> f.getAnnotation(Owned.class).order())
				.thenComparingInt(depths::get)
				.thenComparing(Field::getName));
		this.fields = Collections.unmodifiableList(found);
	}

	/**
	 * Returns the owned-field layout of the given class, computing it the first time.
	 *
	 * @param type the class of the object whose owned fields are released
	 * @return the owned fields of that class, in release order
	 * @throws IllegalStateException if an {@link Owned} field of the class is not supported
	 */
	static OwnedFields of(Class<?> type) {
		return layouts.get(type);
	}

	/**
	 * Clears every owned field of {@code owner} and then releases the values they held.
	 *
	 * <p>The fields are read and cleared while holding the owner's monitor, so a concurrent or
	 * repeated release finds them already {@code null} and releases nothing twice. The values
	 * are released after the monitor is released, in field order, with the failure aggregation
	 * of {@link Try#runAll(Iterable)}: every value is attempted, the first failure
	 * is rethrown, and later failures are attached to it as suppressed. The value of an
	 * {@link Iterable} field counts as one release, so a failure while iterating it does not
	 * prevent the release of the other fields, and the elements reached before that failure
	 * are still destroyed. The iteration failure is the one rethrown for that field, with any
	 * failure destroying those elements attached to it as suppressed, so a cleanup failure
	 * never hides the reason the iteration stopped.</p>
	 *
	 * @param owner the object whose owned fields to release
	 */
	void release(Destroyable owner) {
		if (fields.isEmpty()) return;

		List<Object> values = new ArrayList<>(fields.size());

		synchronized (owner) {
			for (Field field : fields) {
				try {
					values.add(field.get(owner));
					field.set(owner, null);
				} catch (IllegalAccessException e) {
					throw new IllegalStateException("Cannot release owned field " + describe(field), e);
				}
			}
		}

		List<Runnable> releases = new ArrayList<>(values.size());

		for (Object value : values) {
			if (value instanceof Destroyable) {
				releases.add(((Destroyable) value)::destroy);
			} else if (value instanceof Iterable) {
				Iterable<?> elements = (Iterable<?>) value;
				releases.add(() -> {
					List<Runnable> elementReleases = new ArrayList<>();

					try {
						for (Object element : elements) {
							if (element instanceof Destroyable) {
								elementReleases.add(((Destroyable) element)::destroy);
							}
						}
					} catch (RuntimeException | Error e) {
						elementReleases.add(0, () -> { throw e; });
					}

					Try.runAll(elementReleases);
				});
			}
		}

		Try.runAll(releases);
	}

	/**
	 * Rejects an {@link Owned} field that cannot be released: a static field (which no single
	 * instance owns), a final field (which cannot be cleared, so a second destroy would release
	 * its value again), or a field whose type is neither {@link Destroyable} nor {@link Iterable}.
	 *
	 * @param field the annotated field
	 * @throws IllegalStateException if the field is not supported
	 */
	private static void validate(Field field) {
		int modifiers = field.getModifiers();

		if (Modifier.isStatic(modifiers)) {
			throw new IllegalStateException("Owned field " + describe(field) + " must not be static");
		}

		if (Modifier.isFinal(modifiers)) {
			throw new IllegalStateException("Owned field " + describe(field) + " must not be final");
		}

		Class<?> type = field.getType();
		if (!Destroyable.class.isAssignableFrom(type) && !Iterable.class.isAssignableFrom(type)) {
			throw new IllegalStateException("Owned field " + describe(field) +
					" must be Destroyable or Iterable, not " + type.getName());
		}
	}

	/**
	 * Names a field for an error message.
	 *
	 * @param field the field
	 * @return the declaring class and field name
	 */
	private static String describe(Field field) {
		return field.getDeclaringClass().getName() + "." + field.getName();
	}
}
