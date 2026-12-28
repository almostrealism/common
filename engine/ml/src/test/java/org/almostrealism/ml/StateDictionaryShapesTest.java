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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Checks {@link StateDictionary#requireShapes(Map)}: a weight must have the expected shape, except
 * that trailing dimensions of length one which the expectation declares may be absent.
 */
public class StateDictionaryShapesTest extends TestSuiteBase {

	/** Name of the only weight in the dictionaries under test. */
	private static final String KEY = "conv.weight";

	/**
	 * Checks a dictionary holding one weight against one expectation.
	 *
	 * @param stored   the shape of the stored weight
	 * @param key      the name the expectation gives
	 * @param expected the shape the expectation gives
	 */
	private void check(TraversalPolicy stored, String key, TraversalPolicy expected) {
		StateDictionary dictionary = new StateDictionary(new HashMap<>(Map.of(KEY, new PackedCollection(stored))));
		try {
			dictionary.requireShapes(Map.of(key, expected));
		} finally {
			dictionary.destroy();
		}
	}

	/** Trailing dimensions of length one that the expectation declares may be missing from the stored weight. */
	@Test(timeout = 60000)
	public void declaredTrailingUnitDimensionsMayBeAbsent() {
		check(shape(4, 3), KEY, shape(4, 3));
		check(shape(4, 3, 1), KEY, shape(4, 3, 1));
		check(shape(4, 3), KEY, shape(4, 3, 1));
	}

	/** A stored weight with a trailing dimension that the expectation does not declare is refused. */
	@Test(timeout = 60000)
	public void undeclaredTrailingUnitDimensionIsRejected() {
		Assert.assertThrows(IllegalArgumentException.class,
				() -> check(shape(4, 3, 1), KEY, shape(4, 3)));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> check(shape(4, 1), KEY, shape(4)));
	}

	/** A shape with the same number of values in another arrangement is refused. */
	@Test(timeout = 60000)
	public void sameSizeInAnotherArrangementIsRejected() {
		Assert.assertThrows(IllegalArgumentException.class,
				() -> check(shape(4, 3), KEY, shape(3, 4)));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> check(shape(4, 3), KEY, shape(1, 4, 3)));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> check(shape(4, 3), KEY, shape(12)));
	}

	/** A missing weight is refused. */
	@Test(timeout = 60000)
	public void missingWeightIsRejected() {
		Assert.assertThrows(IllegalArgumentException.class,
				() -> check(shape(4, 3), "conv.bias", shape(4)));
	}

	/**
	 * An optional weight may be absent, but one that is stored must have the expected shape, and the
	 * weights that are not optional are still required.
	 */
	@Test(timeout = 60000)
	public void optionalWeightMayBeAbsentButNotMisshapen() {
		StateDictionary dictionary = new StateDictionary(new HashMap<>(Map.of(KEY, new PackedCollection(shape(4, 3)))));
		try {
			Map<String, TraversalPolicy> shapes = new LinkedHashMap<>();
			shapes.put(KEY, shape(4, 3));
			shapes.put("conv.bias", shape(4));
			dictionary.requireShapes(shapes, Set.of("conv.bias"));

			Assert.assertThrows(IllegalArgumentException.class,
					() -> dictionary.requireShapes(shapes, Set.of()));
			Assert.assertThrows(IllegalArgumentException.class,
					() -> dictionary.requireShapes(Map.of(KEY, shape(3, 4)), Set.of(KEY)));
		} finally {
			dictionary.destroy();
		}
	}
}
