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

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.midi.HeadGroupConfig;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;

/**
 * Builds the multi-group RoPE workloads at the scale of {@code MoonbeamConfig.testConfig()}: a
 * {@link MoonbeamScaleFixture} with lazy {@code freqCis}, the standalone
 * {@link RotationFeatures#mraRopeRotation} model, and the same rotation preceded by a
 * Q-projection. Shared by the tests that reproduce the RoPE compilation regression and by those
 * that measure compilation settings on the same workloads, so both exercise the exact same shape.
 */
public interface MoonbeamRopeFeatures extends AttentionFeatures {

	/**
	 * Bundle of shape parameters and {@link HeadGroupConfig}s matching
	 * {@code MoonbeamConfig.testConfig()}.
	 */
	final class MoonbeamScaleFixture {

		/** Dimensionality of each attention head. */
		final int headDim = 8;

		/** Frequency dimension (half of headDim). */
		final int freqDim = headDim / 2;

		/** Number of heads per group. */
		final int[] headsPerGroup = { 1, 1, 1, 1, 1, 1 };

		/** Total number of heads across all groups. */
		final int totalHeads;

		/** Head group configurations with lazy freqCis. */
		final HeadGroupConfig[] headGroups;

		/**
		 * Creates a new fixture with the specified head groups and total head count.
		 *
		 * @param headGroups the head group configurations
		 * @param totalHeads the total number of heads
		 */
		MoonbeamScaleFixture(HeadGroupConfig[] headGroups, int totalHeads) {
			this.totalHeads = totalHeads;
			this.headGroups = headGroups;
		}

		/**
		 * Returns the width of a Q-projection feeding the rotation: one feature per head dimension.
		 *
		 * @return {@code totalHeads * headDim}
		 */
		int hiddenSize() {
			return totalHeads * headDim;
		}
	}

	/**
	 * Builds a {@link MoonbeamScaleFixture} with freshly-allocated attribute positions and
	 * {@link HeadGroupConfig}s, so the underlying {@link PackedCollection}s are not shared
	 * between tests.
	 *
	 * @return a new fixture configured for Moonbeam-scale testing
	 */
	default MoonbeamScaleFixture moonbeamScaleFixture() {
		int headDim = 8;
		int maxSeqLen = 16;
		int[] headsPerGroup = { 1, 1, 1, 1, 1, 1 };
		double[] thetas = { 199999, 1031, 19, 20, 199999, 131 };
		int totalHeads = 0;
		for (int h : headsPerGroup) totalHeads += h;

		PackedCollection attrPositions = new PackedCollection(thetas.length);
		Producer<PackedCollection>[] positions = new Producer[thetas.length];
		for (int g = 0; g < thetas.length; g++) {
			positions[g] = cp(attrPositions).subset(shape(1), g);
		}

		HeadGroupConfig[] headGroups = HeadGroupConfig.fromParams(
				thetas, headDim, maxSeqLen, headsPerGroup, positions);

		return new MoonbeamScaleFixture(headGroups, totalHeads);
	}

	/**
	 * Builds a model that applies {@link RotationFeatures#mraRopeRotation} with the fixture's
	 * head groups to an input of shape {@code (totalHeads, freqDim, 2)}.
	 *
	 * @param fixture the RoPE shape and head groups
	 * @return the uncompiled model
	 */
	default Model mraRopeModel(MoonbeamScaleFixture fixture) {
		Model model = new Model(shape(fixture.totalHeads, fixture.freqDim, 2));
		model.sequential().add(mraRopeRotation(fixture.totalHeads, fixture.headDim,
				fixture.headsPerGroup, fixture.headGroups));
		return model;
	}

	/**
	 * Builds a model that applies a Q-projection with the given square weights to a single
	 * position of width {@link MoonbeamScaleFixture#hiddenSize()}, reshapes it into
	 * {@code (totalHeads, freqDim, 2)} and applies {@link RotationFeatures#mraRopeRotation}, as
	 * the production transformer does.
	 *
	 * @param fixture the RoPE shape and head groups
	 * @param wq      Q-projection weights of shape {@code (hiddenSize, hiddenSize)}
	 * @return the uncompiled model
	 */
	default Model projectedMraRopeModel(MoonbeamScaleFixture fixture, PackedCollection wq) {
		int hiddenSize = fixture.hiddenSize();
		Model model = new Model(shape(1, hiddenSize));
		SequentialBlock seq = model.sequential();
		seq.add(dense(shape(1, hiddenSize), wq, null, false));
		seq.add(reshape(shape(1, hiddenSize), shape(fixture.totalHeads, fixture.freqDim, 2)));
		seq.add(mraRopeRotation(fixture.totalHeads, fixture.headDim,
				fixture.headsPerGroup, fixture.headGroups));
		return model;
	}
}
