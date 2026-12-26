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

package org.almostrealism.hardware.test;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

/**
 * The default {@link Destroyable#destroy()} of an object whose class declares a field of a type
 * that cannot be loaded at runtime, as happens when an optional dependency is absent.
 *
 * <p>Each test defines a fixture class in a class loader that refuses to load
 * {@link OptionalDependency}, so the fixture's field of that type cannot be resolved, exactly as
 * if the library that supplies the type were missing from the class path. Every other class,
 * including the fixture's superclass, is loaded normally.</p>
 */
public class OwnedFieldLinkageTest extends TestSuiteBase implements AllocationTestFeatures {
	/** The number of values in the buffer each fixture owns. */
	private static final int SIZE = 1 << 18;

	/** A type that stands for a class of an optional dependency absent at runtime. */
	public static class OptionalDependency {
	}

	/** A loadable superclass that owns a buffer it allocates. */
	public static class BufferOwner implements Destroyable {
		/** Allocated by this object and released by the default destroy. */
		@Owned
		private PackedCollection buffer;

		/**
		 * Allocates the owned buffer.
		 *
		 * @param size the number of values in the buffer
		 */
		public BufferOwner(int size) {
			buffer = new PackedCollection(size);
		}

		/**
		 * The owned buffer, or {@code null} once it has been released.
		 *
		 * @return the buffer
		 */
		public PackedCollection getBuffer() { return buffer; }
	}

	/**
	 * A subclass that declares no owned field of its own, but a field whose type belongs to
	 * the optional dependency.
	 */
	public static class OptionalFieldHolder extends BufferOwner {
		/** Never assigned: only its declared type matters. */
		protected OptionalDependency optional;

		/**
		 * Allocates the buffer the superclass owns.
		 *
		 * @param size the number of values in the buffer
		 */
		public OptionalFieldHolder(int size) {
			super(size);
		}
	}

	/**
	 * A subclass that declares an owned field of its own beside a field whose type belongs to
	 * the optional dependency.
	 */
	public static class OwningOptionalFieldHolder extends BufferOwner {
		/** Allocated by this object. */
		@Owned
		private PackedCollection extra;

		/** Never assigned: only its declared type matters. */
		protected OptionalDependency optional;

		/**
		 * Allocates the buffer the superclass owns and one of its own.
		 *
		 * @param size the number of values in each buffer
		 */
		public OwningOptionalFieldHolder(int size) {
			super(size);
			extra = new PackedCollection(size);
		}

		/** Releases the buffer this subclass owns, for cleanup after the test. */
		public void releaseExtra() {
			extra.destroy();
			extra = null;
		}
	}

	/**
	 * Loads the named fixture classes itself and refuses {@link OptionalDependency}, delegating
	 * every other class to its parent.
	 */
	private static class MissingDependencyLoader extends ClassLoader {
		/** The classes this loader defines itself. */
		private final Set<String> defined;

		/**
		 * Creates a loader that defines {@code defined} from the parent's class files.
		 *
		 * @param defined the binary names of the classes to define here
		 */
		MissingDependencyLoader(Set<String> defined) {
			super(OwnedFieldLinkageTest.class.getClassLoader());
			this.defined = defined;
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			if (name.equals(OptionalDependency.class.getName())) {
				throw new ClassNotFoundException(name);
			}

			if (!defined.contains(name)) {
				return super.loadClass(name, resolve);
			}

			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);
				if (loaded != null) return loaded;

				try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
					if (in == null) throw new ClassNotFoundException(name);
					byte[] bytes = in.readAllBytes();
					return defineClass(name, bytes, 0, bytes.length);
				} catch (IOException e) {
					throw new ClassNotFoundException(name, e);
				}
			}
		}
	}

	/**
	 * Creates an instance of {@code type} in a loader where {@link OptionalDependency} is absent.
	 *
	 * @param type the fixture class
	 * @return the instance, owning a buffer of {@link #SIZE} values
	 */
	private static BufferOwner createWithoutDependency(Class<? extends BufferOwner> type) {
		try {
			ClassLoader loader = new MissingDependencyLoader(Set.of(type.getName()));
			Class<?> isolated = loader.loadClass(type.getName());
			Assert.assertNotSame(type, isolated);
			return (BufferOwner) isolated.getConstructor(int.class).newInstance(SIZE);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * Destroying an object whose class has a field of an unresolvable type, but declares no
	 * owned field, succeeds and releases the owned fields of the rest of the hierarchy.
	 */
	@Test(timeout = 60000)
	public void unresolvableFieldTypeWithoutOwnedFieldsReleasesTheHierarchy() {
		long bufferBytes = (long) SIZE * Hardware.getLocalHardware().getPrecision().bytes();
		long before = allocatedMemory();

		BufferOwner holder = createWithoutDependency(OptionalFieldHolder.class);
		long inUse = allocatedMemory();
		log("before=" + before + " inUse=" + inUse);
		Assert.assertTrue("the owned buffer was not allocated", inUse >= before + bufferBytes);

		holder.destroy();

		long destroyed = settledAllocatedMemory(before + bufferBytes / 2, 5000);
		log("destroyed=" + destroyed);
		Assert.assertNull(holder.getBuffer());
		Assert.assertTrue("destroy left " + (destroyed - before) + " bytes: " + describeAllocatedMemory(5),
				destroyed <= before + bufferBytes / 2);
	}

	/**
	 * Destroying an object whose class has a field of an unresolvable type and also declares an
	 * owned field fails with an {@link IllegalStateException} naming the class and that field,
	 * rather than leaking the field silently or failing with a bare linkage error.
	 */
	@Test(timeout = 60000)
	public void unresolvableFieldTypeBesideOwnedFieldIsReported() {
		BufferOwner instance = createWithoutDependency(OwningOptionalFieldHolder.class);

		try {
			IllegalStateException failure = null;

			try {
				instance.destroy();
			} catch (IllegalStateException e) {
				failure = e;
			}

			Assert.assertNotNull("destroy did not report the unreleasable owned field", failure);
			log("failure=" + failure.getMessage());
			Assert.assertTrue(failure.getMessage(), failure.getMessage().contains(OwningOptionalFieldHolder.class.getName()));
			Assert.assertTrue(failure.getMessage(), failure.getMessage().contains("extra"));
			Assert.assertTrue(failure.getCause() instanceof LinkageError);
		} finally {
			try {
				instance.getClass().getMethod("releaseExtra").invoke(instance);
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException(e);
			}

			instance.getBuffer().destroy();
		}
	}
}
