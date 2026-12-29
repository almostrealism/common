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

package org.almostrealism.render.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.render.SuperSampler;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.stream.DoubleStream;

/**
 * Tests that {@link SuperSampler} averages its samples and forwards a release to the
 * evaluables it created from them, which nothing else refers to.
 */
public class SuperSamplerReleaseTest extends TestSuiteBase {
	/** Evaluating at a pixel averages the samples and releases each of them once. */
	@Test(timeout = 60000)
	public void samplesAreReleased() {
		List<ReleaseCountingEvaluable<PackedCollection>> colors = DoubleStream.of(0.2, 0.4, 0.6, 0.8)
				.mapToObj(v -> new ReleaseCountingEvaluable<PackedCollection>(new RGB(v, v, v))).toList();
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ () -> colors.get(0), () -> colors.get(1) },
				{ () -> colors.get(2), () -> colors.get(3) }
		};

		PackedCollection result = new SuperSampler(samples).evaluate(new Pair(0.0, 0.0));

		for (int i = 0; i < 3; i++) {
			assertEquals(0.5, result.toDouble(i), 1e-5);
		}

		colors.forEach(color -> Assert.assertEquals(1, color.getReleaseCount()));
	}
}
