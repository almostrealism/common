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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.collect.ExplicitIndexTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Pins the argmax behavior shared by the host-side
 * {@link org.almostrealism.collect.CollectionFeatures#argmax(double[])}, the device search of
 * {@link org.almostrealism.collect.CollectionFeatures#indicesOfMax} and the device greedy selection of
 * {@link AutoregressiveModel#sampleToken(PackedCollection, int, double, double, java.util.Random)},
 * so that all three agree on the same input: the index of the largest value,
 * the first such index when the maximum is tied and, where the kernel keeps IEEE comparisons, a
 * {@code NaN} chosen only when it is the first element. An empty input is {@code -1} for the array form and the greedy selection; the
 * device search has none, because no collection is empty.
 */
public class ArgmaxConsistencyTest extends TestSuiteBase implements CompilationMeasurementFeatures {

	/** Number of values in {@link #distinct()} and {@link #tied()}. */
	private static final int SIZE = 5;

	/**
	 * Returns values with a single, unambiguous maximum at index 2.
	 *
	 * @return the values
	 */
	private PackedCollection distinct() {
		return pack(0.5, -1.0, 4.0, 3.5, 2.0);
	}

	/**
	 * Returns values whose maximum ({@code 3.0}) occurs at indices 1 and 3.
	 *
	 * @return the values
	 */
	private PackedCollection tied() {
		return pack(1.0, 3.0, 2.0, 3.0, -4.0);
	}

	/**
	 * Returns the position of the largest of the given values, as the device search for one
	 * position finds it.
	 *
	 * @param values the values to search, read as one vector
	 * @return the position found
	 */
	private int position(PackedCollection values) {
		try (PackedCollection position = indicesOfMax(cp(values), 1).evaluate()) {
			return (int) position.toDouble(0);
		}
	}

	/**
	 * Returns the position a device search finds with the CPU required. The rule for {@code NaN} is
	 * asserted there, because a backend that compiles with fast math, such as Metal, does not
	 * guarantee comparisons with {@code NaN}.
	 *
	 * @param search the search to run
	 * @return the position found
	 */
	private int onCpu(IntSupplier search) {
		Hardware.getLocalHardware().getComputer().pushRequirements(List.of(ComputeRequirement.CPU));

		try {
			return search.getAsInt();
		} finally {
			Hardware.getLocalHardware().getComputer().popRequirements();
		}
	}

	/**
	 * All three implementations select the unique maximum.
	 */
	@Test(timeout = 30000)
	public void distinctMaximum() {
		Assert.assertEquals(2, argmax(distinct().toArray()));
		Assert.assertEquals(2, position(distinct()));
		Assert.assertEquals(2, AutoregressiveModel.sampleToken(distinct(),
				SIZE, 0.0, 1.0, null));
	}

	/**
	 * The array form and the greedy token sampler both select the first of tied maxima.
	 */
	@Test(timeout = 30000)
	public void tiedMaximumFirstWinsForArrayAndSampler() {
		Assert.assertEquals(1, argmax(tied().toArray()));
		Assert.assertEquals(1, AutoregressiveModel.sampleToken(tied(),
				SIZE, 0.0, 1.0, null));
	}

	/**
	 * The device search selects the first of tied maxima, agreeing with the array form.
	 */
	@Test(timeout = 30000)
	public void tiedMaximumCollection() {
		Assert.assertEquals(1, position(tied()));
	}

	/**
	 * The device search of a row of a traversed collection searches only that row.
	 */
	@Test(timeout = 30000)
	public void collectionRowView() {
		PackedCollection rows = pack(0.0, 9.0, 1.0, 5.0, 2.0, 7.0)
				.reshape(shape(2, 3)).traverse(1);
		Assert.assertEquals(1, position(rows.get(0)));
		Assert.assertEquals(2, position(rows.get(1)));
	}

	/**
	 * A {@code NaN} after the first element never displaces the current maximum, for the array
	 * form, the device search and the greedy sampler alike, as their javadoc states.
	 */
	@Test(timeout = 30000)
	public void nanAfterTheFirstIsNeverChosen() {
		PackedCollection values = pack(1.0, Double.NaN, 3.0, Double.NaN, 2.0);
		Assert.assertEquals(2, argmax(values.toArray()));
		Assert.assertEquals(2, onCpu(() -> position(values)));
		Assert.assertEquals(2, onCpu(() ->
				AutoregressiveModel.sampleToken(values, SIZE, 0.0, 1.0, null)));
	}

	/**
	 * A {@code NaN} in the first position is held, because no comparison with it is true, so the
	 * array form and the device search both return {@code 0}.
	 */
	@Test(timeout = 30000)
	public void nanFirstIsHeld() {
		PackedCollection values = pack(Double.NaN, 1.0, 3.0, 2.0, -1.0);
		Assert.assertEquals(0, argmax(values.toArray()));
		Assert.assertEquals(0, onCpu(() -> position(values)));
	}

	/**
	 * The greedy sampler considers only the first {@code vocabSize} logits.
	 */
	@Test(timeout = 30000)
	public void greedySamplerHonorsVocabSize() {
		Assert.assertEquals(0, AutoregressiveModel.sampleToken(distinct(),
				2, 0.0, 1.0, null));
	}

	/**
	 * The greedy selection a generator keeps compiled agrees with the host argmax: the
	 * unique maximum, the first of tied maxima, and only the first {@code vocabSize} logits
	 * considered. The operation compiled by the first call is reused by the later ones, and a
	 * positive temperature without a source of randomness is still greedy. Destroying a generator
	 * a second time is harmless.
	 */
	@Test(timeout = 60000)
	public void deviceGreedySamplerAgreesWithHost() {
		try (PackedCollection position = new PackedCollection(1);
			 PackedCollection temperature = new PackedCollection(1)) {
			AutoregressiveModel<Integer> distinctModel =
					new AutoregressiveModel<>(position, null, null, null, temperature);
			AutoregressiveModel<Integer> truncatedModel =
					new AutoregressiveModel<>(position, null, null, null, temperature);

			try {
				Assert.assertEquals(2, distinctModel.sampleToken(distinct(), SIZE, null));
				Assert.assertEquals(1, distinctModel.sampleToken(tied(), SIZE, null));
				Assert.assertEquals(3, distinctModel.sampleToken(
						pack(0.0, 1.0, 2.0, 9.0, 4.0), SIZE, null));

				Assert.assertEquals(0, truncatedModel.sampleToken(distinct(), 2, null));

				distinctModel.setTemperature(0.8);
				Assert.assertEquals(2, distinctModel.sampleToken(distinct(), SIZE, null));
			} finally {
				distinctModel.destroy();
				truncatedModel.destroy();
			}

			distinctModel.destroy();
		}
	}

	/**
	 * The static greedy sampler builds its selection on every call, but only the first call
	 * compiles a kernel: a later call is matched by signature to the instructions the first one
	 * compiled, so a decode loop that calls it once per token does not compile once per token.
	 */
	@Test(timeout = 60000)
	public void repeatedStaticGreedySelectionReusesKernel() {
		List<Integer> tokens = new ArrayList<>();
		Supplier<PackedCollection> select = () -> {
			PackedCollection logits = distinct();
			tokens.add(AutoregressiveModel.sampleToken(logits, SIZE, 0.0, 1.0, null));
			return logits;
		};

		CompilationMeasurement cold = measureCompilation("staticGreedy/cold", select);
		CompilationMeasurement warm = measureWarmCompilation("staticGreedy/warm", select);

		Assert.assertTrue("first greedy selection compiled no kernel", cold.getKernels() > 0);
		Assert.assertEquals(0, warm.getKernels());
		Assert.assertEquals(List.of(2, 2), tokens);
	}

	/**
	 * Empty inputs have no maximum, for both the array form and the greedy sampler: with a
	 * {@code vocabSize} of {@code 0} the sampler agrees with the array form and yields
	 * {@code -1} rather than throwing.
	 */
	@Test(timeout = 30000)
	public void emptyInput() {
		Assert.assertEquals(-1, argmax(new double[0]));

		int emptyVocabToken = AutoregressiveModel.sampleToken(distinct(), 0, 0.0, 1.0, null);
		Assert.assertEquals(argmax(new double[0]), emptyVocabToken);
	}

	/**
	 * The device search has no empty case to answer: no collection, not even a
	 * view, can be built with zero elements, so the device search always has a position to choose.
	 */
	@Test(timeout = 30000)
	public void emptyCollectionCannotExist() {
		Assert.assertThrows(IllegalArgumentException.class,
				() -> distinct().range(new TraversalPolicy(true, 0)));
	}

	/** A view that starts within another collection is searched from its own first element. */
	@Test(timeout = 30000)
	public void offsetView() {
		PackedCollection view = pack(9.0, 1.0, 5.0, 2.0, 8.0).range(shape(3), 1);
		Assert.assertEquals(1, position(view));
		Assert.assertEquals(1, AutoregressiveModel.sampleToken(view, 3, 0.0, 1.0, null));
	}

	/**
	 * A collection read through a {@link io.almostrealism.collect.TraversalOrdering} is searched in
	 * its logical order, as the array form searches {@link PackedCollection#toArray()}: the index
	 * names the logical element, not the stored one, and an absent element takes part as zero.
	 */
	@Test(timeout = 30000)
	public void orderedCollectionIsSearchedLogically() {
		PackedCollection permuted = new PackedCollection(shape(4), 0, pack(10.0, 20.0, 40.0, 30.0), 0,
				new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		Assert.assertEquals(0, position(permuted));
		Assert.assertEquals(argmax(permuted.toArray()), position(permuted));

		PackedCollection sparse = new PackedCollection(shape(4), 0, pack(-2.0, -3.0), 0,
				new ExplicitIndexTraversalOrdering(pack(0, -1, -1, 1)));
		Assert.assertEquals(1, position(sparse));
		Assert.assertEquals(argmax(sparse.toArray()), position(sparse));
	}

	/** A search of a second collection of the same shape reuses the kernel compiled for the first. */
	@Test(timeout = 60000)
	public void repeatedSearchesCompileOnce() {
		PackedCollection first = distinct();
		PackedCollection second = tied();

		CompilationMeasurement cold = measureCompilation("argmax/first", () -> {
			Assert.assertEquals(2, position(first));
			return first;
		});
		CompilationMeasurement warm = measureWarmCompilation("argmax/second", () -> {
			Assert.assertEquals(1, position(second));
			return second;
		});

		Assert.assertTrue(cold.getKernels() > 0);
		Assert.assertEquals(0, warm.getKernels());
	}

	/**
	 * A collection repeated by a {@link io.almostrealism.collect.TraversalOrdering} stores fewer
	 * elements than it has, and the search covers all the elements it has.
	 */
	@Test(timeout = 30000)
	public void repeatedCollectionIsSearchedLogically() {
		PackedCollection repeated = pack(1.0, 5.0, 2.0).repeat(3);
		Assert.assertEquals(9, repeated.getShape().getTotalSize());
		Assert.assertEquals(1, position(repeated));
		Assert.assertEquals(argmax(repeated.toArray()), position(repeated));
	}
}
