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

import io.almostrealism.code.ComputeContext;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.jni.NativeInstructionSet;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.mem.MemoryReplacementManager;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

/**
 * Validates the built-in {@link Destroyable#destroy()} for {@link Owned} fields: overrides that
 * reach it through the overridden {@code destroy()}, release order, partial-failure aggregation, idempotence,
 * null fields, borrowed fields that must survive, {@link Iterable} fields, and rejection of
 * fields that cannot be owned.
 *
 * <p>Unlike most tests in this project, this one does not extend {@code TestSuiteBase}:
 * that class lives in the engine layer, which sits above this module.</p>
 */
public class OwnedDestroyTest {

	/** A resource that records each time it is destroyed, and optionally fails. */
	private static class Resource implements Destroyable {
		/** The log every resource of one test appends its name to when destroyed. */
		private final List<String> log;
		/** The name recorded in the log. */
		private final String name;
		/** The failure thrown when destroyed, or {@code null}. */
		private final RuntimeException failure;
		/** The number of times this resource has been destroyed. */
		private int destroyed;

		/**
		 * Creates a resource that does not fail.
		 *
		 * @param log  the shared destroy log
		 * @param name the name recorded in the log
		 */
		Resource(List<String> log, String name) {
			this(log, name, null);
		}

		/**
		 * Creates a resource.
		 *
		 * @param log     the shared destroy log
		 * @param name    the name recorded in the log
		 * @param failure the failure to throw when destroyed, or {@code null}
		 */
		Resource(List<String> log, String name, RuntimeException failure) {
			this.log = log;
			this.name = name;
			this.failure = failure;
		}

		@Override
		public void destroy() {
			destroyed++;
			log.add(name);
			if (failure != null) throw failure;
		}
	}

	/** An owner with fields of every kind: owned with explicit orders, owned by default, borrowed. */
	private static class Owner implements Destroyable {
		/** Released after the default-order fields. */
		@Owned(order = 1)
		private Resource late;
		/** Released in name order with {@link #beta}, after {@link #early}. */
		@Owned
		private Resource alpha;
		/** Released in name order with {@link #alpha}, after {@link #early}. */
		@Owned
		private Resource beta;
		/** Released first. */
		@Owned(order = -1)
		private Resource early;
		/** Left null: skipped. */
		@Owned
		private Resource absent;
		/** Supplied by the caller and not annotated, so never released. */
		private Resource borrowed;
	}

	/** A subclass whose owned field is released before its superclass's at the same order. */
	private static class DerivedOwner extends Owner {
		/** Released before the superclass's default-order fields. */
		@Owned
		private Resource zeta;
	}

	/** An owner with further cleanup, which calls the overridden destroy to reach the built-in release. */
	private static class CleaningOwner implements Destroyable {
		/** The owned resource. */
		@Owned
		private Resource buffer;
		/** The number of times the further cleanup ran. */
		private int cleanups;

		@Override
		public void destroy() {
			cleanups++;
			Destroyable.super.destroy();
		}
	}

	/** A subclass with further cleanup of its own, which calls the overridden destroy. */
	private static class DerivedCleaningOwner extends CleaningOwner {
		/** Owned by the subclass. */
		@Owned
		private Resource scratch;
		/** The number of times the subclass's further cleanup ran. */
		private int derivedCleanups;

		@Override
		public void destroy() {
			derivedCleanups++;
			super.destroy();
		}
	}

	/** A field type that {@link HidingLoader} refuses to load. */
	public static class Absent implements Destroyable {
	}

	/** A resource that counts the times it is destroyed, visible to classes {@link HidingLoader} defines. */
	public static class Tracked implements Destroyable {
		/** The number of times this resource has been destroyed. */
		public int destroyed;

		@Override
		public void destroy() { destroyed++; }
	}

	/** An owner of a {@link Tracked} resource, the superclass of {@link WithAbsentField}. */
	public static class OwnerOfTracked implements Destroyable {
		/** The owned resource. */
		@Owned
		public Tracked tracked;
	}

	/** A subclass that declares no owned field but a field whose type may be unloadable. */
	public static class WithAbsentField extends OwnerOfTracked {
		/** Not owned; its type is the one {@link HidingLoader} refuses. */
		public Absent absent;
	}

	/** An owner whose only owned field has a type that may be unloadable. */
	public static class WithAbsentOwnedField implements Destroyable {
		/** Owned; its type is the one {@link HidingLoader} refuses. */
		@Owned
		public Absent absent;
	}

	/**
	 * Defines {@link WithAbsentField} and {@link WithAbsentOwnedField} itself, from the class files
	 * of the test classpath, and refuses to load {@link Absent}, so that the fields of the classes it
	 * defines cannot be resolved, as when an optional dependency is missing at runtime. Every other
	 * class comes from the test's own loader.
	 */
	private static final class HidingLoader extends ClassLoader {
		/** Creates a loader whose parent is the test's own loader. */
		HidingLoader() {
			super(OwnedDestroyTest.class.getClassLoader());
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			if (name.equals(Absent.class.getName())) throw new ClassNotFoundException(name);
			if (!name.equals(WithAbsentField.class.getName()) &&
					!name.equals(WithAbsentOwnedField.class.getName())) {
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

	/** An owner of a list of resources. */
	private static class ListOwner implements Destroyable {
		/** The owned resources, released in iteration order. */
		@Owned
		private List<Object> buffers;
	}

	/** A resource that is also an Iterable of other resources, which it does not own. */
	private static class ResourceGroup extends Resource implements Iterable<Resource> {
		/** The members, which destroying the group as a whole must leave alone. */
		private final List<Resource> members;

		/**
		 * Creates a group.
		 *
		 * @param log     the shared destroy log
		 * @param name    the name recorded in the log
		 * @param members the members, not destroyed with the group
		 */
		ResourceGroup(List<String> log, String name, List<Resource> members) {
			super(log, name);
			this.members = members;
		}

		@Override
		public Iterator<Resource> iterator() { return members.iterator(); }
	}

	/** An owner of a value that is both Destroyable and Iterable. */
	private static class GroupOwner implements Destroyable {
		/** Destroyed as a whole, not element by element. */
		@Owned
		private Iterable<Resource> group;
	}

	/** An owner of an Iterable released before a plain owned resource. */
	private static class MixedOwner implements Destroyable {
		/** Released first; its iteration may fail. */
		@Owned(order = -1)
		private Iterable<Object> buffers;
		/** Released after {@link #buffers}. */
		@Owned
		private Resource tail;
	}

	/**
	 * A native instruction set that owns a resource and declares no {@code destroy()} of its own,
	 * so it relies on the default inherited through {@link NativeInstructionSet}.
	 */
	private static class OwningInstructionSet implements NativeInstructionSet {
		/** Released by the inherited default destroy. */
		@Owned
		private Resource staging;
		/** Borrowed: never released by destroy. */
		private Resource shared;

		@Override
		public ComputeContext<MemoryData> getComputeContext() { return null; }

		@Override
		public void setComputeContext(ComputeContext<MemoryData> context) { }

		@Override
		public OperationMetadata getMetadata() { return null; }

		@Override
		public void setMetadata(OperationMetadata metadata) { }

		@Override
		public int getParallelism() { return 1; }

		@Override
		public void setParallelism(int parallelism) { }

		@Override
		public void apply(long commandQueue, long[] arg, int[] offset, int[] size,
						  int count, int globalId, long kernelSize) {
			throw new UnsupportedOperationException();
		}
	}

	/** An owner that declares a final owned field, which cannot be cleared. */
	private static class FinalOwner implements Destroyable {
		/** Not supported: final. */
		@Owned
		private final Resource resource = null;
	}

	/** An owner that declares a static owned field, which no instance owns. */
	private static class StaticOwner implements Destroyable {
		/** Not supported: static. */
		@Owned
		private static Resource resource;
	}

	/** An owner that declares an owned field of a type that cannot be released. */
	private static class StringOwner implements Destroyable {
		/** Not supported: neither Destroyable nor Iterable. */
		@Owned
		private String name;
	}

	/**
	 * Fields are released in ascending order, then subclass first, then by name; null fields
	 * are skipped, every owned field is cleared, and the borrowed field survives untouched.
	 */
	@Test(timeout = 10000)
	public void releasesInDefinedOrderAndKeepsBorrowed() {
		List<String> log = new ArrayList<>();
		DerivedOwner derived = new DerivedOwner();
		Owner owner = derived;
		owner.late = new Resource(log, "late");
		owner.alpha = new Resource(log, "alpha");
		owner.beta = new Resource(log, "beta");
		owner.early = new Resource(log, "early");
		derived.zeta = new Resource(log, "zeta");
		Resource borrowed = new Resource(log, "borrowed");
		owner.borrowed = borrowed;

		derived.destroy();

		Assert.assertEquals(List.of("early", "zeta", "alpha", "beta", "late"), log);
		Assert.assertNull(owner.late);
		Assert.assertNull(owner.alpha);
		Assert.assertNull(owner.beta);
		Assert.assertNull(owner.early);
		Assert.assertNull(derived.zeta);
		Assert.assertNull(owner.absent);
		Assert.assertSame(borrowed, owner.borrowed);
		Assert.assertEquals(0, borrowed.destroyed);
	}

	/** Destroying twice releases each owned value exactly once. */
	@Test(timeout = 10000)
	public void doubleDestroyReleasesOnce() {
		List<String> log = new ArrayList<>();
		Owner owner = new Owner();
		Resource alpha = new Resource(log, "alpha");
		owner.alpha = alpha;

		owner.destroy();
		owner.destroy();
		owner.close();

		Assert.assertEquals(1, alpha.destroyed);
		Assert.assertEquals(List.of("alpha"), log);
	}

	/** An owner whose owned fields are all null destroys without error and releases nothing. */
	@Test(timeout = 10000)
	public void allNullFieldsAreSkipped() {
		List<String> log = new ArrayList<>();
		Owner owner = new DerivedOwner();
		Resource borrowed = new Resource(log, "borrowed");
		owner.borrowed = borrowed;

		owner.destroy();
		new ListOwner().destroy();

		Assert.assertTrue(log.isEmpty());
		Assert.assertSame(borrowed, owner.borrowed);
		Assert.assertNull(owner.alpha);
	}

	/**
	 * A failing release does not stop the later ones: the first failure is rethrown with later
	 * ones suppressed, and every field is cleared so a retry releases nothing again.
	 */
	@Test(timeout = 10000)
	public void failureDoesNotSkipLaterFields() {
		List<String> log = new ArrayList<>();
		IllegalStateException first = new IllegalStateException("first");
		IllegalArgumentException second = new IllegalArgumentException("second");

		Owner owner = new Owner();
		owner.early = new Resource(log, "early", first);
		Resource alpha = new Resource(log, "alpha", second);
		owner.alpha = alpha;
		Resource late = new Resource(log, "late");
		owner.late = late;

		try {
			owner.destroy();
			Assert.fail("The first failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(first, e);
			Assert.assertEquals(1, e.getSuppressed().length);
			Assert.assertSame(second, e.getSuppressed()[0]);
		}

		Assert.assertEquals(List.of("early", "alpha", "late"), log);
		Assert.assertNull(owner.early);
		Assert.assertNull(owner.alpha);
		Assert.assertNull(owner.late);

		owner.destroy();
		Assert.assertEquals(1, alpha.destroyed);
		Assert.assertEquals(1, late.destroyed);
	}

	/**
	 * A {@link NativeInstructionSet} implementation inherits the {@link Destroyable} default, so
	 * destroy releases its owned field exactly once and leaves its borrowed field alone.
	 */
	@Test(timeout = 10000)
	public void nativeInstructionSetReleasesOwnedFields() {
		List<String> log = new ArrayList<>();
		OwningInstructionSet set = new OwningInstructionSet();
		Resource staging = new Resource(log, "staging");
		Resource shared = new Resource(log, "shared");
		set.staging = staging;
		set.shared = shared;

		set.destroy();
		set.destroy();

		Assert.assertEquals(1, staging.destroyed);
		Assert.assertEquals(0, shared.destroyed);
		Assert.assertNull(set.staging);
		Assert.assertSame(shared, set.shared);
		Assert.assertEquals(List.of("staging"), log);
	}

	/** An overriding destroy that calls the built-in release gets both behaviours, idempotently. */
	@Test(timeout = 10000)
	public void overrideCallsBuiltInRelease() {
		List<String> log = new ArrayList<>();
		CleaningOwner owner = new CleaningOwner();
		Resource buffer = new Resource(log, "buffer");
		owner.buffer = buffer;

		owner.destroy();
		owner.destroy();

		Assert.assertEquals(2, owner.cleanups);
		Assert.assertEquals(1, buffer.destroyed);
		Assert.assertNull(owner.buffer);
	}

	/**
	 * An override chain where each destroy calls the one it overrides releases the owned fields
	 * of every class in the hierarchy, once, and runs every level's further cleanup.
	 */
	@Test(timeout = 10000)
	public void overrideChainReachesBuiltInRelease() {
		List<String> log = new ArrayList<>();
		DerivedCleaningOwner owner = new DerivedCleaningOwner();
		CleaningOwner base = owner;
		Resource buffer = new Resource(log, "buffer");
		Resource scratch = new Resource(log, "scratch");
		base.buffer = buffer;
		owner.scratch = scratch;

		owner.destroy();
		owner.destroy();

		Assert.assertEquals(2, owner.derivedCleanups);
		Assert.assertEquals(2, base.cleanups);
		Assert.assertEquals(1, buffer.destroyed);
		Assert.assertEquals(1, scratch.destroyed);
		Assert.assertEquals(Arrays.asList("scratch", "buffer"), log);
		Assert.assertNull(base.buffer);
		Assert.assertNull(owner.scratch);
	}

	/** An Iterable field releases its Destroyable elements in order and skips the others. */
	@Test(timeout = 10000)
	public void iterableFieldReleasesEachElement() {
		List<String> log = new ArrayList<>();
		ListOwner owner = new ListOwner();
		Resource first = new Resource(log, "first");
		Resource second = new Resource(log, "second");
		owner.buffers = new ArrayList<>(Arrays.asList(first, "not destroyable", null, second));

		owner.destroy();
		owner.destroy();

		Assert.assertEquals(List.of("first", "second"), log);
		Assert.assertNull(owner.buffers);
	}

	/**
	 * A value that is Destroyable as well as Iterable is destroyed as a whole, even when the
	 * field is declared only as an Iterable, and its elements are not destroyed one by one.
	 */
	@Test(timeout = 10000)
	public void destroyableIterableIsDestroyedAsWhole() {
		List<String> log = new ArrayList<>();
		Resource member = new Resource(log, "member");
		ResourceGroup group = new ResourceGroup(log, "group", List.of(member));
		GroupOwner owner = new GroupOwner();
		owner.group = group;

		owner.destroy();
		owner.destroy();

		Assert.assertEquals(List.of("group"), log);
		Assert.assertEquals(1, ((Resource) group).destroyed);
		Assert.assertEquals(0, member.destroyed);
		Assert.assertNull(owner.group);
	}

	/**
	 * A failure while iterating an owned Iterable is aggregated like any other release failure:
	 * the elements before it and the other owned fields are still released.
	 */
	@Test(timeout = 10000)
	public void iterationFailureDoesNotSkipOtherFields() {
		List<String> log = new ArrayList<>();
		IllegalStateException failure = new IllegalStateException("iteration");
		Resource head = new Resource(log, "head");

		MixedOwner owner = new MixedOwner();
		owner.buffers = failingAfter(head, failure);
		Resource tail = new Resource(log, "tail");
		owner.tail = tail;

		try {
			owner.destroy();
			Assert.fail("The iteration failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(failure, e);
		}

		Assert.assertEquals(List.of("head", "tail"), log);
		Assert.assertNull(owner.buffers);
		Assert.assertNull(owner.tail);
		Assert.assertEquals(1, tail.destroyed);
	}

	/**
	 * When iterating an owned Iterable fails after reaching an element whose destroy also fails,
	 * the iteration failure is the one rethrown and the element's failure is suppressed on it.
	 */
	@Test(timeout = 10000)
	public void iterationFailureIsNotHiddenByElementFailure() {
		List<String> log = new ArrayList<>();
		IllegalStateException iteration = new IllegalStateException("iteration");
		IllegalArgumentException element = new IllegalArgumentException("element");
		Resource head = new Resource(log, "head", element);

		MixedOwner owner = new MixedOwner();
		owner.buffers = failingAfter(head, iteration);
		Resource tail = new Resource(log, "tail");
		owner.tail = tail;

		try {
			owner.destroy();
			Assert.fail("The iteration failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(iteration, e);
			Assert.assertEquals(1, e.getSuppressed().length);
			Assert.assertSame(element, e.getSuppressed()[0]);
		}

		Assert.assertEquals(List.of("head", "tail"), log);
		Assert.assertEquals(1, head.destroyed);
		Assert.assertEquals(1, tail.destroyed);
		Assert.assertNull(owner.buffers);
		Assert.assertNull(owner.tail);
	}

	/** An owned field that is final is rejected, since it cannot be cleared. */
	@Test(timeout = 10000)
	public void finalFieldIsRejected() {
		FinalOwner owner = new FinalOwner();
		Assert.assertNull(owner.resource);
		assertRejected(owner, "must not be final");
	}

	/** An owned field that is static is rejected, since no single instance owns it. */
	@Test(timeout = 10000)
	public void staticFieldIsRejected() {
		Assert.assertNull(StaticOwner.resource);
		assertRejected(new StaticOwner(), "must not be static");
	}

	/** An owned field that is neither Destroyable nor Iterable is rejected. */
	@Test(timeout = 10000)
	public void unreleasableTypeIsRejected() {
		StringOwner owner = new StringOwner();
		Assert.assertNull(owner.name);
		assertRejected(owner, "must be Destroyable or Iterable");
	}

	/**
	 * A class in an owner's hierarchy whose declared fields cannot be resolved, because the type of
	 * one of them cannot be loaded, is skipped when its class file shows it declares no owned field:
	 * the owned fields of its superclass are still released.
	 */
	@Test(timeout = 10000)
	public void unloadableFieldTypeWithoutOwnedFieldsIsSkipped() throws ReflectiveOperationException {
		Class<?> type = new HidingLoader().loadClass(WithAbsentField.class.getName());
		Assert.assertThrows(LinkageError.class, type::getDeclaredFields);

		OwnerOfTracked owner = (OwnerOfTracked) type.getDeclaredConstructor().newInstance();
		Tracked tracked = new Tracked();
		owner.tracked = tracked;
		owner.destroy();

		Assert.assertEquals(1, tracked.destroyed);
		Assert.assertNull(owner.tracked);
	}

	/**
	 * A class whose declared fields cannot be resolved, and whose class file shows it declares an
	 * owned field, cannot have that field released, and destroying it reports this rather than
	 * leaking the field.
	 */
	@Test(timeout = 10000)
	public void unloadableFieldTypeWithOwnedFieldsIsRejected() throws ReflectiveOperationException {
		Class<?> type = new HidingLoader().loadClass(WithAbsentOwnedField.class.getName());
		Assert.assertThrows(LinkageError.class, type::getDeclaredFields);

		Destroyable owner = (Destroyable) type.getDeclaredConstructor().newInstance();
		IllegalStateException e = Assert.assertThrows(IllegalStateException.class, owner::destroy);
		Assert.assertTrue(e.getMessage(), e.getMessage().contains("[absent]"));
	}

	/**
	 * {@link AcceleratedProcessDetails#destroy()} releases its owned temporary destinations
	 * through the built-in release even when returning a destination lease fails first, rethrows
	 * that lease failure, and releases nothing further when destroyed again.
	 */
	@Test(timeout = 10000)
	public void processDetailsReleaseOwnedDestinationsDespiteLeaseFailure() {
		List<CountingBytes> created = new ArrayList<>();
		Evaluable<Bytes> evaluable = countingDestinations(created);

		AcceleratedProcessDetails details = new AcceleratedProcessDetails(
				new Object[0], 0, new MemoryReplacementManager(null, null, null), Runnable::run);
		details.createTemporaryDestination(evaluable, 4);
		details.createTemporaryDestination(evaluable, 8);
		Assert.assertTrue(details.hasResources());

		IllegalStateException leaseFailure = new IllegalStateException("lease failed");
		details.addDestinationLease(() -> { throw leaseFailure; });

		try {
			details.destroy();
			Assert.fail("The lease failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(leaseFailure, e);
		}

		Assert.assertEquals(2, created.size());
		for (CountingBytes destination : created) {
			Assert.assertEquals("each owned destination is destroyed once", 1, destination.destroyed);
		}
		Assert.assertFalse("nothing is held after destroy", details.hasResources());

		details.destroy();
		for (CountingBytes destination : created) {
			Assert.assertEquals("a second destroy releases nothing further", 1, destination.destroyed);
		}
	}

	/**
	 * {@link AcceleratedProcessDetails#destroy()} detaches its owned temporary destinations before
	 * releasing its other resources, so a destination recorded while that release is in progress
	 * is not destroyed by the destroy already under way, and is released by the next destroy.
	 */
	@Test(timeout = 10000)
	public void processDetailsDoNotDestroyDestinationRecordedDuringRelease() {
		List<CountingBytes> created = new ArrayList<>();
		Evaluable<Bytes> evaluable = countingDestinations(created);

		AcceleratedProcessDetails details = new AcceleratedProcessDetails(
				new Object[0], 0, new MemoryReplacementManager(null, null, null), Runnable::run);
		details.createTemporaryDestination(evaluable, 4);
		details.addDestinationLease(() -> details.createTemporaryDestination(evaluable, 8));

		details.destroy();

		Assert.assertEquals(2, created.size());
		Assert.assertEquals("the destination held before destroy is destroyed", 1, created.get(0).destroyed);
		Assert.assertEquals("a destination recorded during the release is left alone",
				0, created.get(1).destroyed);
		Assert.assertTrue("the late destination is still held", details.hasResources());

		details.destroy();
		Assert.assertEquals("the next destroy releases the late destination", 1, created.get(1).destroyed);
		Assert.assertEquals("the earlier destination is not destroyed again", 1, created.get(0).destroyed);
		Assert.assertFalse("nothing is held after the second destroy", details.hasResources());
	}

	/**
	 * Returns an {@link Evaluable} whose destinations are {@link CountingBytes}, each added to
	 * {@code created} as it is allocated.
	 *
	 * @param created receives every destination the evaluable creates
	 * @return the evaluable
	 */
	private static Evaluable<Bytes> countingDestinations(List<CountingBytes> created) {
		return new Evaluable<>() {
			@Override
			public Bytes evaluate(Object... args) { throw new UnsupportedOperationException(); }

			@Override
			public Multiple<Bytes> createDestination(int size) {
				CountingBytes destination = new CountingBytes(size);
				created.add(destination);
				return destination;
			}
		};
	}

	/** A destination buffer that counts how many times it is destroyed. */
	private static final class CountingBytes extends Bytes {
		/** The number of times this buffer has been destroyed. */
		private int destroyed;

		/**
		 * Allocates the buffer.
		 *
		 * @param length the number of elements
		 */
		CountingBytes(int length) {
			super(length);
		}

		/** Records the destroy, then frees the memory. */
		@Override
		public void destroy() {
			destroyed++;
			super.destroy();
		}
	}

	/**
	 * Returns an Iterable whose iterator yields {@code head} and then throws {@code failure}.
	 *
	 * @param head    the only element reached before the failure
	 * @param failure the failure thrown by the second call to {@code next()}
	 * @return the failing Iterable
	 */
	private static Iterable<Object> failingAfter(Object head, RuntimeException failure) {
		return () -> new Iterator<Object>() {
			private int position;

			@Override
			public boolean hasNext() { return true; }

			@Override
			public Object next() {
				if (position++ == 0) return head;
				throw failure;
			}
		};
	}

	/**
	 * Asserts that destroying the given owner fails because of how its owned field is declared.
	 *
	 * @param owner   the owner with an unsupported owned field
	 * @param message the text the failure message must contain
	 */
	private static void assertRejected(Destroyable owner, String message) {
		try {
			owner.destroy();
			Assert.fail("An unsupported owned field must be rejected");
		} catch (IllegalStateException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(message));
		}
	}
}
