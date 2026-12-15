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

import io.almostrealism.compute.ComputableProcessContext;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.ParallelProcessContext;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.compute.ProcessOptimizationStrategy;
import io.almostrealism.compute.ProcessReaders;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collection;
import java.util.List;

/**
 * Pins the {@link ProcessReaders reader counts} of process graphs: the number of paths from
 * the root to each process, which is how many readers would embed the process if it were not
 * isolated. The processes here are stubs, so the tests hold on any backend.
 */
public class ProcessReadersTests extends TestSuiteBase {

	/** A process with a fixed parallelism and the given children. */
	private static final class Vertex implements ParallelProcess<Process<?, ?>, Object> {
		/** The parallelism of this vertex. */
		private final long parallelism;

		/** The children of this vertex. */
		private final List<Process<?, ?>> children;

		/**
		 * Creates a vertex.
		 *
		 * @param parallelism the parallelism of the vertex
		 * @param children    the children of the vertex
		 */
		private Vertex(long parallelism, List<Process<?, ?>> children) {
			this.parallelism = parallelism;
			this.children = children;
		}

		/**
		 * Returns a vertex of parallelism one with the given children.
		 *
		 * @param children the children of the vertex
		 * @return the vertex
		 */
		private static Vertex of(Process<?, ?>... children) {
			return new Vertex(1, List.of(children));
		}

		@Override
		public Collection<Process<?, ?>> getChildren() { return children; }

		@Override
		public Object get() {
			throw new UnsupportedOperationException();
		}

		@Override
		public long getCountLong() { return parallelism; }

		@Override
		public ParallelProcess<Process<?, ?>, Object> generate(List<Process<?, ?>> children) {
			return new Vertex(parallelism, children);
		}
	}

	/**
	 * In a diamond, the process both branches read has two readers, and so does everything
	 * below it, while the root and each branch have one.
	 */
	@Test(timeout = 10000)
	public void diamondHasTwoReadersBelowTheJoin() {
		Vertex leaf = Vertex.of();
		Vertex shared = Vertex.of(leaf);
		Vertex left = Vertex.of(shared);
		Vertex right = Vertex.of(shared);
		Vertex root = Vertex.of(left, right);

		ProcessReaders readers = ProcessReaders.of(root);
		Assert.assertEquals(1, readers.getReaderCount(root));
		Assert.assertEquals(1, readers.getReaderCount(left));
		Assert.assertEquals(1, readers.getReaderCount(right));
		Assert.assertEquals(2, readers.getReaderCount(shared));
		Assert.assertEquals(2, readers.getReaderCount(leaf));
	}

	/**
	 * A process that one parent lists twice is read twice, and a process with a single parent
	 * that is itself read by two paths has two readers.
	 */
	@Test(timeout = 10000)
	public void readersCountPathsNotParents() {
		Vertex reduction = Vertex.of();
		Vertex wrapper = Vertex.of(reduction);
		Vertex twice = Vertex.of(wrapper, wrapper);
		Vertex other = Vertex.of();
		Vertex root = Vertex.of(twice, other);

		ProcessReaders readers = ProcessReaders.of(root);
		Assert.assertEquals(1, readers.getReaderCount(twice));
		Assert.assertEquals(2, readers.getReaderCount(wrapper));
		Assert.assertEquals(2, readers.getReaderCount(reduction));
		Assert.assertEquals(1, readers.getReaderCount(other));
	}

	/**
	 * Path counts that grow beyond the range of a {@code long} saturate rather than overflow:
	 * a chain of 80 processes that each list the next twice has 2^79 paths to its end.
	 */
	@Test(timeout = 10000)
	public void readerCountsSaturate() {
		Vertex node = Vertex.of();
		Vertex end = node;
		for (int i = 0; i < 79; i++) {
			node = Vertex.of(node, node);
		}

		ProcessReaders readers = ProcessReaders.of(node);
		Assert.assertEquals(1, readers.getReaderCount(node));
		Assert.assertEquals(Long.MAX_VALUE, readers.getReaderCount(end));
	}

	/**
	 * A very deep graph is counted without exhausting the stack.
	 */
	@Test(timeout = 30000)
	public void deepChainIsCounted() {
		Vertex end = Vertex.of();
		Vertex node = end;
		for (int i = 0; i < 100_000; i++) {
			node = Vertex.of(node);
		}

		Assert.assertEquals(1, ProcessReaders.of(node).getReaderCount(end));
	}

	/**
	 * A process outside the graph, the counts of no graph, and the counts of a missing root
	 * all report a single reader.
	 */
	@Test(timeout = 10000)
	public void uncoveredProcessesHaveOneReader() {
		Vertex shared = Vertex.of();
		Vertex root = Vertex.of(shared, shared);
		Vertex outside = Vertex.of();

		Assert.assertEquals(1, ProcessReaders.of(root).getReaderCount(outside));
		Assert.assertEquals(1, ProcessReaders.unknown().getReaderCount(shared));
		Assert.assertEquals(1, ProcessReaders.of(null).getReaderCount(shared));
	}

	/**
	 * Only a process the counts cover and that one path reaches has a single reader: a
	 * shared process, a process outside the graph, and every process of counts with no root
	 * do not, even though {@link ProcessReaders#getReaderCount(Process)} reports one for
	 * those that are not covered. A recorded optimized copy has the answer of its original.
	 */
	@Test(timeout = 10000)
	public void singleReaderRequiresCoverage() {
		Vertex leaf = Vertex.of();
		Vertex shared = Vertex.of(leaf);
		Vertex single = Vertex.of();
		Vertex root = Vertex.of(shared, shared, single);
		Vertex outside = Vertex.of();
		ProcessReaders readers = ProcessReaders.of(root);

		Assert.assertTrue(readers.hasSingleReader(root));
		Assert.assertTrue(readers.hasSingleReader(single));
		Assert.assertFalse(readers.hasSingleReader(shared));
		Assert.assertFalse(readers.hasSingleReader(leaf));
		Assert.assertFalse(readers.hasSingleReader(outside));
		Assert.assertFalse(ProcessReaders.unknown().hasSingleReader(single));
		Assert.assertFalse(ProcessReaders.of(null).hasSingleReader(single));
		Assert.assertFalse(ProcessContext.base().getReaders().hasSingleReader(root));
		Assert.assertTrue(ProcessContext.base(root).getReaders().hasSingleReader(single));

		Vertex singleCopy = Vertex.of();
		Vertex sharedCopy = Vertex.of();
		readers.recordOptimized(single, singleCopy);
		readers.recordOptimized(shared, sharedCopy);
		Assert.assertTrue(readers.hasSingleReader(singleCopy));
		Assert.assertFalse(readers.hasSingleReader(sharedCopy));
	}

	/**
	 * An optimized copy recorded as the replacement of a process has the readers of that
	 * process, while recording a replacement for a process outside the graph changes nothing.
	 */
	@Test(timeout = 10000)
	public void optimizedCopyKeepsReaders() {
		Vertex shared = Vertex.of();
		Vertex root = Vertex.of(shared, shared);
		ProcessReaders readers = ProcessReaders.of(root);

		Vertex copy = Vertex.of();
		readers.recordOptimized(shared, copy);
		Assert.assertEquals(2, readers.getReaderCount(copy));

		Vertex outside = Vertex.of();
		Vertex outsideCopy = Vertex.of();
		readers.recordOptimized(outside, outsideCopy);
		Assert.assertEquals(1, readers.getReaderCount(outsideCopy));

		readers.recordOptimized(shared, null);
		Assert.assertEquals(2, readers.getReaderCount(shared));
	}

	/**
	 * The context of an optimization pass carries the counts of its root, and the contexts
	 * derived from it while descending the graph share them.
	 */
	@Test(timeout = 10000)
	public void derivedContextsShareReaders() {
		Vertex shared = Vertex.of();
		Vertex root = new Vertex(100, List.of(shared, shared));

		ProcessContext base = ProcessContext.base(root);
		Assert.assertEquals(2, base.getReaders().getReaderCount(shared));
		Assert.assertEquals(1, ProcessContext.base().getReaders().getReaderCount(shared));

		ParallelProcessContext converted = ParallelProcessContext.of(base);
		Assert.assertSame(base.getReaders(), converted.getReaders());

		ParallelProcessContext child = ParallelProcessContext.of(base, root, 40);
		Assert.assertSame(base.getReaders(), child.getReaders());
		Assert.assertEquals(2, child.getReaders().getReaderCount(shared));
	}

	/**
	 * A {@link ComputableProcessContext} derived from a context of an optimization pass keeps
	 * the counts of that pass along with the compute requirements it adds.
	 */
	@Test(timeout = 10000)
	public void computableContextSharesReaders() {
		Vertex shared = Vertex.of();
		Vertex root = new Vertex(100, List.of(shared, shared, shared));

		ParallelProcessContext child = ParallelProcessContext.of(ProcessContext.base(root), root, 40);
		ComputableProcessContext computable =
				ComputableProcessContext.of(child, List.of(ComputeRequirement.CPU));

		Assert.assertSame(child.getReaders(), computable.getReaders());
		Assert.assertEquals(3, computable.getReaders().getReaderCount(shared));
		Assert.assertEquals(List.of(ComputeRequirement.CPU), computable.getRequirements());
		Assert.assertEquals(40, computable.getAggregationCount());
	}

	/**
	 * A {@link ProcessContext} implementation that does not track reader counts reports a
	 * single reader for every process, and contexts derived from it do the same.
	 */
	@Test(timeout = 10000)
	public void contextWithoutReaderTrackingReportsOneReader() {
		Vertex shared = Vertex.of();
		Vertex root = new Vertex(100, List.of(shared, shared));

		ProcessContext custom = new ProcessContext() {
			@Override
			public ProcessOptimizationStrategy getOptimizationStrategy() {
				return ProcessContext.base().getOptimizationStrategy();
			}

			@Override
			public int getDepth() { return 3; }
		};

		Assert.assertSame(ProcessReaders.unknown(), custom.getReaders());
		Assert.assertEquals(1, custom.getReaders().getReaderCount(shared));

		ParallelProcessContext converted = ParallelProcessContext.of(custom);
		Assert.assertEquals(3, converted.getDepth());
		Assert.assertEquals(1, converted.getReaders().getReaderCount(shared));

		ParallelProcessContext child = ParallelProcessContext.of(custom, root, 40);
		Assert.assertEquals(1, child.getReaders().getReaderCount(shared));
	}
}
