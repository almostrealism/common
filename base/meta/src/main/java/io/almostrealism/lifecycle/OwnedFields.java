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

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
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

	/** The descriptor of {@link Owned} in a class file. */
	private static final String OWNED_DESCRIPTOR = "L" + Owned.class.getName().replace('.', '/') + ";";

	/** The owned fields, in the order they are released. */
	private final List<Field> fields;

	/**
	 * Collects and validates the owned fields of {@code type} and its superclasses.
	 *
	 * <p>Every class in the hierarchy is inspected with {@link Class#getDeclaredFields()}, which
	 * resolves the type of each declared field, annotated or not. When a class has a field whose
	 * type cannot be loaded at runtime (an absent optional dependency) that call fails with a
	 * {@link LinkageError}, and the class file itself is read instead to learn which of its fields
	 * are {@link Owned} (see {@link #ownedFieldNames(Class, LinkageError)}). A class that declares none has
	 * nothing to release and is skipped, so the owned fields of the rest of the hierarchy are
	 * still released. A class that declares some cannot have them released, because they cannot
	 * be reached by reflection; that is reported rather than leaked.</p>
	 *
	 * @param type the class whose owned fields to collect
	 * @throws IllegalStateException if an {@link Owned} field is static, final, or of a type
	 *                               that cannot be released, or if a class that declares owned
	 *                               fields has a field whose type cannot be loaded
	 */
	private OwnedFields(Class<?> type) {
		List<Field> found = new ArrayList<>();
		Map<Field, Integer> depths = new HashMap<>();
		int depth = 0;

		for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
			for (Field field : declaredFields(c)) {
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
	 * The fields {@code type} declares, or none when they cannot be resolved and none of them
	 * is {@link Owned}.
	 *
	 * @param type a class in the hierarchy of an owner
	 * @return the declared fields
	 * @throws IllegalStateException if the fields cannot be resolved and some of them are owned
	 */
	private static Field[] declaredFields(Class<?> type) {
		try {
			return type.getDeclaredFields();
		} catch (LinkageError e) {
			List<String> owned = ownedFieldNames(type, e);
			if (owned.isEmpty()) return new Field[0];

			throw new IllegalStateException("Owned fields " + owned + " of " + type.getName() +
					" cannot be released because the type of a field it declares cannot be loaded", e);
		}
	}

	/**
	 * Reads the names of the {@link Owned} fields {@code type} declares from its class file,
	 * without resolving the type of any field.
	 *
	 * @param type    a class whose declared fields cannot be resolved by reflection
	 * @param failure the error reflection raised, attached to any failure to read the class file
	 * @return the names of the owned fields, in declaration order
	 * @throws IllegalStateException if the class file cannot be found or read
	 */
	private static List<String> ownedFieldNames(Class<?> type, LinkageError failure) {
		String resource = "/" + type.getName().replace('.', '/') + ".class";

		try (InputStream in = type.getResourceAsStream(resource)) {
			if (in == null) {
				throw new IllegalStateException("Cannot find the class file of " + type.getName() +
						" to look for owned fields", failure);
			}

			return ownedFieldNames(new DataInputStream(in));
		} catch (IOException e) {
			IllegalStateException error = new IllegalStateException("Cannot read the class file of " +
					type.getName() + " to look for owned fields", e);
			error.addSuppressed(failure);
			throw error;
		}
	}

	/**
	 * Parses a class file up to the end of its field table, returning the names of the fields
	 * carrying a runtime-visible {@link Owned} annotation.
	 *
	 * @param in the class file
	 * @return the names of the owned fields, in declaration order
	 * @throws IOException if the class file cannot be read
	 */
	private static List<String> ownedFieldNames(DataInputStream in) throws IOException {
		in.readInt();
		in.readUnsignedShort();
		in.readUnsignedShort();

		int poolSize = in.readUnsignedShort();
		String[] utf8 = new String[poolSize];

		for (int i = 1; i < poolSize; i++) {
			int tag = in.readUnsignedByte();

			if (tag == 1) {
				utf8[i] = in.readUTF();
			} else if (tag == 5 || tag == 6) {
				in.skipNBytes(8);
				i++;
			} else if (tag == 3 || tag == 4 || (tag >= 9 && tag <= 12) || tag == 17 || tag == 18) {
				in.skipNBytes(4);
			} else if (tag == 15) {
				in.skipNBytes(3);
			} else if (tag == 7 || tag == 8 || tag == 16 || tag == 19 || tag == 20) {
				in.skipNBytes(2);
			} else {
				throw new IOException("Unknown constant pool tag " + tag);
			}
		}

		in.skipNBytes(6);
		in.skipNBytes(2L * in.readUnsignedShort());

		List<String> owned = new ArrayList<>();
		int fieldCount = in.readUnsignedShort();

		for (int f = 0; f < fieldCount; f++) {
			in.readUnsignedShort();
			String name = utf8[in.readUnsignedShort()];
			in.readUnsignedShort();

			int attributes = in.readUnsignedShort();
			boolean isOwned = false;

			for (int a = 0; a < attributes; a++) {
				String attribute = utf8[in.readUnsignedShort()];
				int length = in.readInt();

				if (!"RuntimeVisibleAnnotations".equals(attribute)) {
					in.skipNBytes(length);
					continue;
				}

				int annotations = in.readUnsignedShort();
				for (int n = 0; n < annotations; n++) {
					isOwned |= OWNED_DESCRIPTOR.equals(utf8[in.readUnsignedShort()]);
					skipElementValuePairs(in);
				}
			}

			if (isOwned) owned.add(name);
		}

		return owned;
	}

	/**
	 * Skips the element-value pairs of an annotation in a class file, after its type index.
	 *
	 * @param in the class file, positioned at the pair count of an annotation
	 * @throws IOException if the class file cannot be read
	 */
	private static void skipElementValuePairs(DataInputStream in) throws IOException {
		int pairs = in.readUnsignedShort();

		for (int p = 0; p < pairs; p++) {
			in.readUnsignedShort();
			skipElementValue(in);
		}
	}

	/**
	 * Skips one element value of an annotation in a class file.
	 *
	 * @param in the class file, positioned at the tag of an element value
	 * @throws IOException if the class file cannot be read
	 */
	private static void skipElementValue(DataInputStream in) throws IOException {
		int tag = in.readUnsignedByte();

		if (tag == 'e') {
			in.skipNBytes(4);
		} else if (tag == '@') {
			in.readUnsignedShort();
			skipElementValuePairs(in);
		} else if (tag == '[') {
			int values = in.readUnsignedShort();
			for (int v = 0; v < values; v++) {
				skipElementValue(in);
			}
		} else {
			in.skipNBytes(2);
		}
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
