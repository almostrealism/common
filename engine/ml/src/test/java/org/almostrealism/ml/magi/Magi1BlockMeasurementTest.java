/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.ml.magi;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Model;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Records the compile time, kernel count and peak device memory of one denoiser block at the
 * published width of the 4.5B model (3072 wide, 24 query heads in 8 groups, a feed-forward width
 * of 12288) on synthetic weights, over one chunk of 6 latent frames of 32×32 (a 256×256 video,
 * 1536 tokens) and 64 caption tokens. The published default resolution (720×720, 12150 tokens per
 * chunk) is beyond what this measurement attempts; the design document gives the estimate.
 */
public class Magi1BlockMeasurementTest extends TestSuiteBase implements CompilationMeasurementFeatures {

	/**
	 * Measures one block at the published width.
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	public void measureBlockAtPublishedWidth() {
		Magi1Config config = Magi1Config.base4_5B().withLayers(1);
		Map<String, PackedCollection> weights = new HashMap<>();
		for (Map.Entry<String, TraversalPolicy> entry : config.checkpointShapes().entrySet()) {
			PackedCollection value = new PackedCollection(entry.getValue()).randnFill();
			weights.put(entry.getKey(), cp(value).multiply(0.02).evaluate().reshape(entry.getValue()));
		}

		Magi1Denoiser denoiser = new Magi1Denoiser(config, new StateDictionary(weights));
		int frames = config.getChunkFrames();
		int height = 16;
		int width = 16;
		int tokens = frames * height * width;
		int captionTokens = 64;

		PackedCollection input = new PackedCollection(shape(tokens, config.getHiddenSize())).randnFill();
		PackedCollection condition = new PackedCollection(shape(1, config.getConditionSize())).randnFill();
		PackedCollection caption = new PackedCollection(shape(captionTokens, config.getHiddenSize())).randnFill();

		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			CompilationMeasurement measurement = measureCompilation("magi1 block 3072 x 1536 tokens", () -> {
				CollectionProducer angles = denoiser.ropeAngles(frames, height, width, 0);
				CollectionProducer mask = denoiser.chunkCausalLogitMask(
						shape(1, config.getHeads(), tokens, tokens), tokens, 0, null);
				Model model = new Model(shape(tokens, config.getHiddenSize()));
				model.add(denoiser.layer(0, tokens, cp(condition), cp(caption),
						denoiser.everyPositionValid(1, captionTokens).reshape(shape(captionTokens)),
						angles, mask));
				return model.compile(false).forward(input);
			});

			log(measurement.summary());
			log("peakTrackedMB=" + sampler.getPeakTracked() / MemoryPeakSampler.MB
					+ " peakPhysicalMB=" + sampler.getPeakPhysical() / MemoryPeakSampler.MB);
			assertEquals(tokens * config.getHiddenSize(), measurement.getOutput().getShape().getTotalSize());
		}
	}
}
