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
import org.almostrealism.ml.RopeCompilationRegressionTest.MoonbeamScaleFixture;
import org.almostrealism.model.Model;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Measures compile-heavy ML workloads under the compilation settings of
 * {@link CompilationMeasurementFeatures#compilationSettings()}, so that a decision to enable or
 * remove a setting rests on numbers: compile cost, kernels, and the expression memory a build
 * retains. Each test logs one {@code comparison=} line per setting (see
 * {@link CompilationMeasurementFeatures#verifyCompilationSettings}); the numbers and the
 * decisions they supported are recorded in {@code docs/internals/compilation-setting-measurements.md}.
 *
 * <p>The workloads are the RoPE reproducers of {@link RopeCompilationRegressionTest} and the
 * scaled-dot-product attention scores of {@code AttentionTests.attentionKeys}.</p>
 */
public class CompilationSettingMeasurementTest extends TestSuiteBase
		implements AttentionFeatures, CompilationMeasurementFeatures {

	// About 30 cold builds per method run in CI; whether they should is the tracker task
	// "Decide whether compilation-setting measurement harnesses run in routine CI".
	/** Number of measured rounds per setting. */
	private static final int ROUNDS = 3;

	/** RoPE rotation with a lazy {@code freqCis}, as in {@code ropeRotationWithLazyFreqCis}. */
	@Test(timeout = 20 * 60000)
	@TestDepth(3)
	public void ropeRotation() {
		PackedCollection input = new PackedCollection(shape(2, 4, 2)).randFill();
		PackedCollection position = pack(1.0);
		verifyCompilationSettings("ropeRotation", () -> {
			Model model = new Model(shape(2, 4, 2));
			model.sequential().add(ropeRotation(shape(2, 4, 2),
					RotationFeatures.computeRopeFreqs(10000.0, 8, 4), p(position)));
			return model.compile(false).forward(input);
		}, compilationSettings(), ROUNDS);
	}

	/** Multi-group RoPE at the scale of {@link RopeCompilationRegressionTest#mraRopeRotationAtMoonbeamScale}. */
	@Test(timeout = 20 * 60000)
	@TestDepth(3)
	public void mraRopeRotationAtMoonbeamScale() {
		MoonbeamScaleFixture fixture = RopeCompilationRegressionTest.moonbeamScaleFixture(this);
		PackedCollection input = new PackedCollection(shape(fixture.totalHeads, fixture.freqDim, 2)).randFill();
		verifyCompilationSettings("mraRopeMoonbeam",
				() -> fixture.rotationModel(this).compile(false).forward(input),
				compilationSettings(), ROUNDS);
	}

	/**
	 * A Q-projection followed by multi-group RoPE, as in
	 * {@link RopeCompilationRegressionTest#mraRopeRotationAfterQProjectionAtMoonbeamScale}.
	 */
	@Test(timeout = 20 * 60000)
	@TestDepth(3)
	public void mraRopeRotationAfterQProjection() {
		MoonbeamScaleFixture fixture = RopeCompilationRegressionTest.moonbeamScaleFixture(this);
		PackedCollection wq = new PackedCollection(shape(fixture.hiddenSize(), fixture.hiddenSize())).randFill();
		PackedCollection input = new PackedCollection(shape(1, fixture.hiddenSize())).randFill();
		verifyCompilationSettings("mraRopeAfterQProjection",
				() -> fixture.projectedRotationModel(this, wq).compile(false).forward(input),
				compilationSettings(), ROUNDS);
	}

	/** Scaled-dot-product attention scores over a 128-position key cache. */
	@Test(timeout = 20 * 60000)
	@TestDepth(3)
	public void attentionKeys() {
		int seqLength = 128;
		int heads = 12;
		int headSize = 64;
		PackedCollection q = new PackedCollection(shape(heads, headSize)).randFill();
		PackedCollection keyCache = new PackedCollection(shape(seqLength, heads, headSize)).randFill();
		verifyCompilationSettings("attentionKeys", () -> c(p(keyCache))
				.traverse(1).multiply(p(q))
				.traverse(2).sum()
				.divide(c(Math.sqrt(headSize)))
				.reshape(shape(seqLength, heads))
				.enumerate(1, 1)
				.reshape(shape(heads, seqLength))
				.evaluate(), compilationSettings(), ROUNDS);
	}
}
