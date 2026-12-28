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

package io.almostrealism.scope.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.Model;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Measures how much expression memory compiling a workload leaves on the heap, in addition to the
 * workloads of {@code CompilationSettingMeasurementTest} and
 * {@code FilterCompilationSettingMeasurementTest}: the rmsnorm layer, and a deliberately large,
 * leaf-heavy synthetic expression at three sizes. Each test logs one {@code comparison=} line per
 * setting of {@link CompilationMeasurementFeatures#compilationSettings()} (see
 * {@link CompilationMeasurementFeatures#verifyCompilationSettings}), including the memory figures
 * of {@link CompilationMeasurementFeatures#measureCompilationMemory}. The measurements are
 * recorded in {@code docs/internals/compilation-setting-measurements.md}.
 */
public class ExpressionMemoryMeasurementTest extends TestSuiteBase
		implements LayerFeatures, CompilationMeasurementFeatures {

	/** Number of measured rounds per setting. */
	private static final int ROUNDS = 3;

	/** Elements of each output of the wide sum. */
	private static final int WIDE_OUTPUT = 256;

	/** A model holding one rmsnorm layer over 768 elements. */
	@Test(timeout = 20 * 60000)
	@TestDepth(3)
	public void rmsnorm() {
		int size = 768;
		PackedCollection input = new PackedCollection(shape(size)).randFill();
		PackedCollection weights = new PackedCollection(shape(size)).randFill();

		verifyCompilationSettings("rmsnorm", () -> {
			Model model = new Model(shape(size));
			model.sequential().add(rmsnorm(weights));
			return model.compile(false).forward(input);
		}, compilationSettings(), ROUNDS);
	}

	/**
	 * A sum of 512 shifted reads of one input, each scaled by one of eight weights: one kernel
	 * whose expression repeats the same input variable, the same kernel index and the same eight
	 * constants hundreds of times.
	 */
	@Test(timeout = 20 * 60000)
	@TestDepth(3)
	public void wideLeafHeavySum512() {
		verifyWideLeafHeavySum(512);
	}

	/** The wide sum of {@link #wideLeafHeavySum512()} with 4096 terms. */
	@Test(timeout = 30 * 60000)
	@TestDepth(3)
	public void wideLeafHeavySum4096() {
		verifyWideLeafHeavySum(4096);
	}

	/**
	 * The wide sum of {@link #wideLeafHeavySum512()} with 16384 terms, whose expression objects
	 * alone occupy about 9 MB. Its terms repeat, so its kernel is a loop of a few thousand
	 * characters (see {@link io.almostrealism.code.ExpressionAssignment#divideWideSum}).
	 */
	@Test(timeout = 30 * 60000)
	@TestDepth(3)
	public void wideLeafHeavySum16384() {
		verifyWideLeafHeavySum(16384);
	}

	/**
	 * Measures a sum of {@code terms} shifted reads of one input, each scaled by one of eight
	 * weights.
	 *
	 * @param terms the number of terms
	 */
	protected void verifyWideLeafHeavySum(int terms) {
		PackedCollection input = new PackedCollection(shape(WIDE_OUTPUT + terms)).randFill();

		verifyCompilationSettings("wideLeafHeavySum" + terms, () -> {
			List<Producer<?>> operands = new ArrayList<>();
			for (int k = 0; k < terms; k++) {
				operands.add(cp(input).subset(shape(WIDE_OUTPUT), k).multiply(c(0.125 * (k % 8 + 1))));
			}

			return add(operands).evaluate();
		}, compilationSettings(), ROUNDS);
	}
}
