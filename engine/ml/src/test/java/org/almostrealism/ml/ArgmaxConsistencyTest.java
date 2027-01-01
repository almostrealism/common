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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

/**
 * Pins the argmax behavior shared by the host-side
 * {@link org.almostrealism.collect.CollectionFeatures#argmax(double[])} and
 * {@link PackedCollection#argmax()} and the device greedy selection of
 * {@link AutoregressiveModel#sampleToken(PackedCollection, int, double, double, java.util.Random)},
 * so that all three agree on the same input: the index of the largest value,
 * the first such index when the maximum is tied, and {@code -1} for an empty input.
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
	 * All three implementations select the unique maximum.
	 */
	@Test(timeout = 30000)
	public void distinctMaximum() {
		Assert.assertEquals(2, argmax(distinct().toArray()));
		Assert.assertEquals(2, distinct().argmax());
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
	 * {@link PackedCollection#argmax()} selects the first of tied maxima, agreeing with
	 * the array form. It previously reduced with {@code a > b ? a : b}, which kept the
	 * last of tied maxima and returned {@code 3} here.
	 */
	@Test(timeout = 30000)
	public void tiedMaximumCollection() {
		Assert.assertEquals(1, tied().argmax());
	}

	/**
	 * {@link PackedCollection#argmax()} on a row of a traversed collection searches
	 * only that row, as {@code NegativeLogLikelihood} relies on.
	 */
	@Test(timeout = 30000)
	public void collectionRowView() {
		PackedCollection rows = pack(0.0, 9.0, 1.0, 5.0, 2.0, 7.0)
				.reshape(shape(2, 3)).traverse(1);
		Assert.assertEquals(1, rows.get(0).argmax());
		Assert.assertEquals(2, rows.get(1).argmax());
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
	 * The greedy selection of a generator agrees with the host argmax: the
	 * unique maximum, the first of tied maxima, and only the first {@code vocabSize} logits
	 * considered. A positive temperature without a source of randomness is still greedy. Destroying a generator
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
	 * A generator holds no compiled selection, and needs none: once a token has been selected
	 * greedily and another drawn, selecting either way again compiles nothing, whatever the logits
	 * and the temperature, and neither does a second generator that has selected nothing yet.
	 */
	@Test(timeout = 60000)
	public void generatorSelectionReusesKernels() {
		try (PackedCollection position = new PackedCollection(1);
			 PackedCollection temperature = new PackedCollection(1);
			 AutoregressiveModel<Integer> first =
					 new AutoregressiveModel<>(position, null, null, null, temperature);
			 AutoregressiveModel<Integer> second =
					 new AutoregressiveModel<>(position, null, null, null, temperature)) {
			Random random = new Random(7);
			first.sampleToken(distinct(), SIZE, null);
			first.setTemperature(1.0);
			first.sampleToken(distinct(), SIZE, random);

			for (AutoregressiveModel<Integer> model : List.of(first, second)) {
				CompilationMeasurement greedy = measureWarmCompilation("generatorGreedy/warm", () -> {
					PackedCollection logits = tied();
					Assert.assertEquals(1, model.sampleToken(logits, SIZE, null));
					return logits;
				});
				CompilationMeasurement drawn = measureWarmCompilation("generatorDrawn/warm", () -> {
					PackedCollection logits = tied();
					model.setTemperature(0.01);
					int token = model.sampleToken(logits, SIZE, random);
					Assert.assertTrue("token " + token, token == 1 || token == 3);
					return logits;
				});

				Assert.assertEquals(0, greedy.getKernels());
				Assert.assertEquals(0, drawn.getKernels());
			}
		}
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
}
