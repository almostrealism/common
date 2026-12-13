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

package io.almostrealism.compute.test;

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessCollection;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.function.Supplier;

/**
 * Tests {@link ProcessCollection}, the type of {@link Process#getDestinations()}: the
 * processes it holds, its completeness flag, and the completeness the default
 * {@link Process#getDestinations()} and the {@link Process#of(Supplier)} wrapper report.
 */
public class ProcessCollectionTest extends TestSuiteBase {
	/** The empty collections carry the requested completeness and hold nothing. */
	@Test(timeout = 10000)
	public void emptyCarriesCompleteness() {
		ProcessCollection complete = ProcessCollection.empty(true);
		ProcessCollection incomplete = ProcessCollection.empty(false);

		Assert.assertTrue(complete.isComplete());
		Assert.assertFalse(incomplete.isComplete());
		Assert.assertTrue(complete.isEmpty());
		Assert.assertTrue(incomplete.isEmpty());
		Assert.assertEquals(0, complete.size());
		Assert.assertFalse(complete.iterator().hasNext());
		Assert.assertSame(complete, ProcessCollection.empty(true));
		Assert.assertSame(incomplete, ProcessCollection.empty(false));
	}

	/** A collection holds the given processes in order, with the given completeness. */
	@Test(timeout = 10000)
	public void holdsProcessesInOrder() {
		Process<?, ?> first = (Process<?, ?>) p(new PackedCollection(4));
		Process<?, ?> second = (Process<?, ?>) p(new PackedCollection(4));

		ProcessCollection incomplete = new ProcessCollection(List.of(first, second), false);
		Assert.assertFalse(incomplete.isComplete());
		Assert.assertEquals(2, incomplete.size());
		Iterator<Process<?, ?>> it = incomplete.iterator();
		Assert.assertSame(first, it.next());
		Assert.assertSame(second, it.next());
		Assert.assertFalse(it.hasNext());

		ProcessCollection complete = ProcessCollection.complete(List.of(second));
		Assert.assertTrue(complete.isComplete());
		Assert.assertEquals(1, complete.size());
		Assert.assertTrue(complete.contains(second));
		Assert.assertFalse(complete.contains(first));
	}

	/** A collection copies its source, so a later change to the source does not reach it. */
	@Test(timeout = 10000)
	public void copiesItsSource() {
		Process<?, ?> first = (Process<?, ?>) p(new PackedCollection(4));
		Process<?, ?> second = (Process<?, ?>) p(new PackedCollection(4));

		List<Process<?, ?>> source = new ArrayList<>();
		source.add(first);
		ProcessCollection collection = ProcessCollection.complete(source);
		source.add(second);

		Assert.assertEquals(1, collection.size());
		Assert.assertFalse(collection.contains(second));
	}

	/** A collection cannot be modified through the collection or its iterator. */
	@Test(timeout = 10000)
	public void isUnmodifiable() {
		Process<?, ?> first = (Process<?, ?>) p(new PackedCollection(4));
		ProcessCollection collection = ProcessCollection.complete(List.of(first));

		assertUnsupported(() -> collection.add(first));
		assertUnsupported(() -> collection.remove(first));
		assertUnsupported(collection::clear);
		assertUnsupported(() -> {
			Iterator<Process<?, ?>> it = collection.iterator();
			it.next();
			it.remove();
		});
		assertUnsupported(() -> ProcessCollection.empty(true).add(first));
		Assert.assertEquals(1, collection.size());
		Assert.assertTrue(ProcessCollection.empty(true).isEmpty());
	}

	/**
	 * The default destinations are empty, complete for a process with children and incomplete
	 * for one without children, including one whose children are null.
	 */
	@Test(timeout = 10000)
	public void defaultCompletenessFollowsChildren() {
		Process<?, ?> child = (Process<?, ?>) p(new PackedCollection(4));

		ProcessCollection parent = new StubProcess(List.of(child)).getDestinations();
		Assert.assertTrue(parent.isComplete());
		Assert.assertTrue(parent.isEmpty());

		ProcessCollection leaf = new StubProcess(Collections.emptyList()).getDestinations();
		Assert.assertFalse(leaf.isComplete());
		Assert.assertTrue(leaf.isEmpty());

		ProcessCollection missing = new StubProcess(null).getDestinations();
		Assert.assertFalse(missing.isComplete());
		Assert.assertTrue(missing.isEmpty());
	}

	/**
	 * {@link Process#of(Supplier)} forwards the destinations of a process it wraps, and reports
	 * incomplete destinations for a supplier that is not a process.
	 */
	@Test(timeout = 10000)
	public void wrapperForwardsOrReportsIncomplete() {
		Process<?, ?> child = (Process<?, ?>) p(new PackedCollection(4));

		Process<?, ?> wrappedProcess = Process.of(new StubProcess(List.of(child)));
		Assert.assertTrue(wrappedProcess.getDestinations().isComplete());

		Process<?, ?> wrappedLeaf = Process.of(new StubProcess(Collections.emptyList()));
		Assert.assertFalse(wrappedLeaf.getDestinations().isComplete());

		Supplier<Runnable> opaque = () -> () -> { };
		Process<?, ?> wrappedSupplier = Process.of(opaque);
		Assert.assertFalse(wrappedSupplier.getDestinations().isComplete());
		Assert.assertTrue(wrappedSupplier.getDestinations().isEmpty());
	}

	/**
	 * Asserts that running the given action throws {@link UnsupportedOperationException}.
	 *
	 * @param action the action expected to be refused
	 */
	private static void assertUnsupported(Runnable action) {
		try {
			action.run();
			Assert.fail("Expected UnsupportedOperationException");
		} catch (UnsupportedOperationException expected) {
			// The collection refused the modification
		}
	}

	/**
	 * A {@link Process} that relies on the default {@link Process#getDestinations()} and has
	 * the given children.
	 */
	private static class StubProcess implements Process<Process<?, ?>, Runnable> {
		/** The children of this process, possibly null. */
		private final Collection<Process<?, ?>> children;

		/**
		 * Creates a process with the given children.
		 *
		 * @param children the children, possibly null
		 */
		StubProcess(Collection<Process<?, ?>> children) {
			this.children = children;
		}

		@Override
		public Collection<Process<?, ?>> getChildren() { return children; }

		@Override
		public Runnable get() { return () -> { }; }
	}
}
