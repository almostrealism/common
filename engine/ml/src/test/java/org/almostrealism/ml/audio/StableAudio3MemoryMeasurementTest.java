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

package org.almostrealism.ml.audio;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.tokenization.SentencePieceBPETokenizer;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestDepth;
import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Measures the device and physical memory of the Stable Audio 3 generator through the stages a
 * client goes through: building the generator, three text clips, compiling a blend encoder for
 * the generator's audio length, and two blends that start from an encoded clip.
 *
 * <p>The generator is compiled for 11 seconds (plus the generator's headroom) and each clip is
 * 4 seconds with the default number of steps. <em>Tracked</em> memory is the sum of the
 * allocations the Metal or OpenCL memory providers account for; <em>physical</em> memory is the
 * {@code Footprint:} total reported by {@code /usr/bin/footprint} for this process, and its
 * {@code IOAccelerator (graphics)} category is the GPU-buffer part of it. A daemon thread samples
 * tracked memory every 200 ms and the footprint every second ({@link MemoryPeakSampler}), keeping
 * the peaks, which are reset at the start of each stage; at the end of each stage the heap is collected and the process left to
 * settle, three times, before the settled values are recorded.</p>
 *
 * <p>The table is logged, not asserted on: it is the measurement that compares memory sharing
 * ({@link CompiledModel#enableMemorySharing}) with one buffer per layer. Run it once as is and
 * once with {@code -DAR_GRAPH_MEMORY_SHARING=disabled}, on the same node and settings, to
 * obtain both tables. It needs the released weights and the exported tokenizer (see
 * {@link StableAudio3TestBase}) and {@code AR_HARDWARE_MEMORY_SCALE=7}.</p>
 */
public class StableAudio3MemoryMeasurementTest extends StableAudio3TestBase {
	/** The longest duration the generator is compiled for, before its headroom. */
	private static final double MAX_SECONDS = 11.0;

	/** The duration of each generated clip. */
	private static final double CLIP_SECONDS = 4.0;

	/** The prompt of every clip. */
	private static final String PROMPT = "a warm analog synth pad";

	/** How far a blend moves from its start latent. */
	private static final double BLEND_STRENGTH = 0.7;

	/**
	 * Runs the stages and logs the memory table.
	 *
	 * @throws Exception if a weight directory cannot be read or the sampler is interrupted
	 */
	@Test(timeout = 2400000)
	@TestDepth(10)
	public void measuresMemoryThroughGenerationAndBlending() throws Exception {
		if (skipLongTests) return;

		File exported = firstFile(TOKENIZER_PATHS);
		requireLocalResource("exported T5Gemma tokenizer (tried " + Arrays.toString(TOKENIZER_PATHS) + ")",
				"AR_T5GEMMA_TOKENIZER", exported != null);
		SentencePieceBPETokenizer tokenizer = new SentencePieceBPETokenizer(exported.getPath());

		log("enableMemorySharing=" + CompiledModel.enableMemorySharing);
		List<String> rows = new ArrayList<>();
		MemoryPeakSampler sampler = new MemoryPeakSampler().start();

		try {
			withModel(MAX_SECONDS, (model, autoencoderWeights) -> {
				model.setTokenizer(tokenizer);
				rows.add(settle(sampler, "Generator built", 0));
				assertTrue("tracked memory is only measurable on the Metal or OpenCL backend",
						sampler.allocatedMemory() > 0);

				for (int i = 1; i <= 3; i++) {
					sampler.resetPeaks();
					long start = System.nanoTime();
					model.generateFromText(i, PROMPT, CLIP_SECONDS).evaluate().destroy();
					rows.add(settle(sampler, "After text clip " + i, System.nanoTime() - start));
				}

				sampler.resetPeaks();
				Block encoderBlock = SAMEAutoEncoder.small(autoencoderWeights).encoder(1, model.getAudioLength());
				Model encoderModel = new Model(encoderBlock.getInputShape());
				encoderModel.add(encoderBlock);
				CompiledModel encoder = encoderModel.compile(false);
				rows.add(settle(sampler, "Blend encoder compiled", 0));

				try {
					Random random = new Random(11);
					for (int i = 1; i <= 2; i++) {
						sampler.resetPeaks();
						long start = System.nanoTime();
						PackedCollection clip = new PackedCollection(encoder.getInputShape()).randnFill(random);
						PackedCollection latent = encoder.forward(clip);
						try {
							model.generateFromText(i, PROMPT, CLIP_SECONDS, BLEND_STRENGTH, latent).evaluate().destroy();
						} finally {
							clip.destroy();
						}
						rows.add(settle(sampler, "After blend " + i, System.nanoTime() - start));
					}
				} finally {
					encoder.destroy();
				}
			});
		} finally {
			sampler.stop();
		}

		log(MemoryPeakSampler.Reading.HEADER);
		rows.forEach(this::log);

		assertEquals("every stage must be recorded", 7, rows.size());
	}

	/**
	 * Settles the sampler at the end of a stage and logs and returns the stage's table row.
	 *
	 * @param sampler the sampler
	 * @param stage   the name of the stage
	 * @param nanos   the duration of the stage, or 0 if it is not timed
	 * @return the table row
	 */
	private String settle(MemoryPeakSampler sampler, String stage, long nanos) {
		String row = sampler.settle().row(stage, nanos);
		log(row);
		return row;
	}
}
