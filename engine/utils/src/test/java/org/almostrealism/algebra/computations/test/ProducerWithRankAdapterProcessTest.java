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

package org.almostrealism.algebra.computations.test;

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.DynamicProducer;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.computations.ProducerWithRankAdapter;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.PackedCollectionSubset;
import org.almostrealism.util.IsolateEveryChildStrategy;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Verifies that a {@link ProducerWithRankAdapter} is a well-behaved {@link Process}: placed under
 * a {@link PackedCollectionSubset}, which reads its children back as producers, the graph
 * survives {@link Process#optimize(ProcessContext)} and bulk isolation, and evaluates to the
 * same value as the unoptimized graph.
 *
 * <p>Before the adapter was a process, the subset presented it through a wrapper that is not a
 * producer, and regenerating the subset failed with a {@link ClassCastException}.</p>
 */
public class ProducerWithRankAdapterProcessTest extends TestSuiteBase {

	/** The values whose doubled subset the graphs under test select. */
	private final PackedCollection values = pack(1.0, 2.0, 3.0, 4.0);

	/**
	 * Builds a subset of elements 1 and 2 of a ranked {@code values * 2}.
	 *
	 * @param ranked the ranked producer to take the subset of
	 * @return the subset
	 */
	private PackedCollectionSubset subsetOf(ProducerWithRankAdapter<PackedCollection> ranked) {
		return new PackedCollectionSubset(shape(2), ranked, 1);
	}

	/**
	 * Asserts that the result is the doubled subset of {@link #values} at positions 1 and 2.
	 *
	 * @param result the evaluated subset
	 */
	private void assertDoubledSubset(PackedCollection result) {
		assertEquals(4.0, result.toDouble(0));
		assertEquals(6.0, result.toDouble(1));
	}

	/**
	 * The adapter is a leaf of its parent's tree that stays a producer through every process
	 * operation: it has no children, regenerating and isolating it return it unchanged, and
	 * optimizing it optimizes the wrapped producer and keeps the rank.
	 */
	@Test(timeout = 30000)
	public void adapterIsALeafProducerThroughEveryProcessOperation() {
		CollectionProducer rank = c(1.0);
		ProducerWithRankAdapter<PackedCollection> ranked =
				new ProducerWithRankAdapter<>(cp(values).multiply(2.0), rank);

		Assert.assertTrue(ranked.getChildren().isEmpty());
		Assert.assertSame(ranked, ranked.generate(List.of()));
		Assert.assertSame(ranked, ranked.isolate());
		Assert.assertSame(ranked, Process.asProcess(ranked));

		Process<?, ?> optimized = ranked.optimize(ProcessContext.base());
		Assert.assertTrue(optimized instanceof ProducerWithRankAdapter);
		Assert.assertSame(rank, ((ProducerWithRankAdapter<?>) optimized).getRank());
		assertDoubledSubset(subsetOf((ProducerWithRankAdapter<PackedCollection>) optimized).evaluateExplicit());

		Producer<PackedCollection> notProcess = new DynamicProducer<>(args -> values);
		ProducerWithRankAdapter<PackedCollection> opaque = new ProducerWithRankAdapter<>(notProcess, rank);
		Assert.assertSame(opaque, opaque.optimize(ProcessContext.base()));
	}

	/**
	 * A subclass built with the self-referencing constructor that supplies its producer by
	 * overriding {@link ProducerWithRankAdapter#getProducer()} has no wrapped producer of its own,
	 * so optimizing it returns the same instance rather than a plain adapter that drops the subclass.
	 */
	@Test(timeout = 30000)
	public void selfReferencingSubclassKeepsItsTypeThroughOptimize() {
		CollectionProducer color = cp(values).multiply(2.0);
		ProducerWithRankAdapter<PackedCollection> engine = new ProducerWithRankAdapter<>(c(1.0)) {
			@Override
			public Producer<PackedCollection> getProducer() { return color; }
		};

		Assert.assertSame(engine, engine.optimize(ProcessContext.base()));
	}

	/**
	 * A self-referencing subclass that overrides only {@link ProducerWithRankAdapter#getProducer()}
	 * evaluates through that producer, both directly and after optimization, instead of recursing
	 * into itself; one that overrides neither method reports that it cannot be evaluated.
	 */
	@Test(timeout = 30000)
	public void selfReferencingSubclassEvaluatesThroughItsProducer() {
		CollectionProducer color = cp(values).multiply(2.0);
		ProducerWithRankAdapter<PackedCollection> engine = new ProducerWithRankAdapter<>(c(1.0)) {
			@Override
			public Producer<PackedCollection> getProducer() { return color; }
		};

		PackedCollection direct = engine.get().evaluate();
		assertEquals(2.0, direct.toDouble(0));
		assertEquals(8.0, direct.toDouble(3));

		Producer<PackedCollection> optimized =
				(Producer<PackedCollection>) engine.optimize(ProcessContext.base());
		assertEquals(6.0, optimized.get().evaluate().toDouble(2));

		ProducerWithRankAdapter<PackedCollection> bare = new ProducerWithRankAdapter<>(c(1.0)) { };
		try {
			bare.get();
			Assert.fail("A self-referencing adapter with no producer must not be evaluable");
		} catch (UnsupportedOperationException expected) {
			Assert.assertNotNull(expected);
		}
	}

	/** Optimizing a subset of a ranked producer succeeds and leaves the value unchanged. */
	@Test(timeout = 60000)
	public void optimizedSubsetMatchesUnoptimized() {
		PackedCollectionSubset subset = subsetOf(new ProducerWithRankAdapter<>(cp(values).multiply(2.0), c(1.0)));
		assertDoubledSubset(subset.evaluateExplicit());

		Process<?, ?> optimized = subset.optimize(ProcessContext.base());
		Assert.assertTrue(optimized instanceof Producer);
		assertDoubledSubset(((Producer<PackedCollection>) optimized).evaluateExplicit());
	}

	/**
	 * Bulk isolation of a subset whose child is a ranked producer regenerates the subset with a
	 * child it can read back as a producer, and leaves the value unchanged.
	 */
	@Test(timeout = 60000)
	public void bulkIsolatedSubsetMatchesUnoptimized() {
		PackedCollectionSubset subset = subsetOf(new ProducerWithRankAdapter<>(cp(values).multiply(2.0), c(1.0)));
		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> parent = subset;

		Process<Process<?, ?>, Evaluable<? extends PackedCollection>> generated =
				new IsolateEveryChildStrategy().isolateChildren(parent);

		Assert.assertTrue(generated.getChildren().stream()
				.anyMatch(c -> c instanceof ProducerWithRankAdapter));
		assertDoubledSubset(((Producer<PackedCollection>) generated).evaluateExplicit());
	}
}
