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

import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.ResamplingConfig;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;

/**
 * Measures, at the released sizes and on synthetic weights, what an autoencoder decode of a short
 * clip and one denoising step of the transformer cost for the small model (SAME-S, the small
 * transformer) and the medium model (SAME-L, the medium transformer): the time to build and compile
 * the graph and run it once, the time of a second run, the number of distinct kernels compiled, and
 * the peak device memory the Metal or OpenCL provider tracked (above what was still tracked when
 * the stage began, after the previous stage's memory was released and the process settled) and
 * the peak physical footprint. The weights count towards the stage that allocates them.
 *
 * <p>The clip is {@link #LATENT_LEN} latent frames (five seconds at 44.1 kHz) and the transformer
 * step is conditioned on the 257 context tokens of the released conditioner. The table is logged, not
 * asserted on; a stage that cannot be built or run is recorded with its failure, every other stage
 * still runs, and the test then fails naming it. Weight values do not affect any of the measured
 * quantities, so the weights are seeded normal draws. It needs {@code AR_HARDWARE_MEMORY_SCALE=8}
 * for the medium transformer's 1.45 billion parameters.</p>
 */
public class StableAudio3MediumMeasurementTest extends TestSuiteBase {

	/** Latent frames of the measured clip: five seconds at 44.1 kHz in frames of 4096 samples. */
	private static final int LATENT_LEN = 54;

	/** Width of the conditioner's context tokens and global conditioning. */
	private static final int COND_DIM = 768;

	/** Context tokens: the padded prompt plus the duration token. */
	private static final int COND_SEQ_LEN = 257;

	/** Latent channels of both released autoencoders. */
	private static final int LATENT_DIM = 256;

	/** Column names of the rows {@link #measure} returns. */
	private static final String HEADER =
			"stage | build+compile+first run ms | second run ms | kernels | tracked before MB"
					+ " | peak tracked above it MB | peak physical MB";

	/**
	 * Measures the four stages and logs the table.
	 */
	@Test(timeout = 2400000)
	@TestDepth(10)
	public void measuresDecodeAndDenoisingStep() {
		if (skipLongTests) return;

		List<String> rows = new ArrayList<>();
		List<String> failures = new ArrayList<>();
		MemoryPeakSampler sampler = new MemoryPeakSampler().start();
		try {
			measureDecode("SAME-S decode", SAMEAutoEncoder.smallEncoderConfig(), SAMEAutoEncoder.smallDecoderConfig(),
					SAMEAutoEncoder::small, sampler, rows, failures);
			measureDecode("SAME-L decode", SAMEAutoEncoder.largeEncoderConfig(), SAMEAutoEncoder.largeDecoderConfig(),
					SAMEAutoEncoder::large, sampler, rows, failures);
			measureStep("small DiT step", StableAudio3.smallTransformer(COND_DIM, COND_SEQ_LEN), sampler, rows, failures);
			measureStep("medium DiT step", StableAudio3.mediumTransformer(COND_DIM, COND_SEQ_LEN), sampler, rows, failures);
		} finally {
			sampler.stop();
		}

		log(HEADER);
		rows.forEach(this::log);
		assertTrue("stages that could not be measured: " + failures, failures.isEmpty());
	}

	/**
	 * Measures compiling and running an autoencoder's decoder for the clip.
	 *
	 * @param stage    the name of the stage
	 * @param encoder  the encoder resampling configuration
	 * @param decoder  the decoder resampling configuration
	 * @param factory  builds the released autoencoder from its weights
	 * @param sampler  the memory sampler
	 * @param rows     the table to add the stage's row to
	 * @param failures the failures to add the stage's failure to
	 */
	private void measureDecode(String stage, ResamplingConfig encoder, ResamplingConfig decoder,
							   Function<StateDictionary, SAMEAutoEncoder> factory, MemoryPeakSampler sampler,
							   List<String> rows, List<String> failures) {
		Map<String, TraversalPolicy> shapes = new SAMEAutoEncoder(new StateDictionary(new HashMap<>()),
				new PatchedPretransform(2, 256), encoder, decoder, LATENT_DIM,
				new SoftNormBottleneck(LATENT_DIM, new PackedCollection(shape(1, LATENT_DIM, 1)),
						new PackedCollection(shape(1, LATENT_DIM, 1)))).weightShapes();
		shapes.put("bottleneck.scaling_factor", new TraversalPolicy(1, LATENT_DIM, 1));
		shapes.put("bottleneck.bias", new TraversalPolicy(1, LATENT_DIM, 1));
		shapes.put("bottleneck.running_std", new TraversalPolicy(1));

		measure(stage, shapes, sampler, rows, failures, weights -> {
			Block block = factory.apply(weights).decoder(1, LATENT_LEN);
			Model model = new Model(block.getInputShape());
			model.add(block);
			CompiledModel compiled = model.compile(false);
			PackedCollection latent = new PackedCollection(block.getInputShape()).randnFill(new Random(5));
			return new Runnable[] {() -> compiled.forward(latent), () -> {
				compiled.destroy();
				latent.destroy();
			}};
		});
	}

	/**
	 * Measures compiling and running one forward pass of a transformer over the clip.
	 *
	 * @param stage    the name of the stage
	 * @param config   the released transformer configuration
	 * @param sampler  the memory sampler
	 * @param rows     the table to add the stage's row to
	 * @param failures the failures to add the stage's failure to
	 */
	private void measureStep(String stage, DiffusionTransformerConfig config, MemoryPeakSampler sampler,
							 List<String> rows, List<String> failures) {
		DiffusionTransformerConfig sized = config.withSequenceLengths(LATENT_LEN, COND_SEQ_LEN);
		measure(stage, sized.weightShapes(), sampler, rows, failures, weights -> {
			DiffusionTransformer transformer = new DiffusionTransformer(sized, weights);
			Random random = new Random(7);
			PackedCollection x = new PackedCollection(shape(1, sized.getIoChannels(), LATENT_LEN)).randnFill(random);
			PackedCollection t = new PackedCollection(shape(1, 1)).fill(0.5);
			PackedCollection context = new PackedCollection(shape(1, COND_SEQ_LEN, COND_DIM)).randnFill(random);
			PackedCollection global = new PackedCollection(shape(1, COND_DIM)).randnFill(random);
			return new Runnable[] {() -> transformer.forward(x, t, context, global), () -> {
				transformer.destroy();
				x.destroy();
				t.destroy();
				context.destroy();
				global.destroy();
			}};
		});
	}

	/**
	 * Builds a stage over seeded synthetic weights, compiles and runs it once under a profile (the
	 * build function compiles and, where compilation is lazy, runs it), runs it a second time, and
	 * records the timings, the number of kernels the profile saw compiled and the memory peaks.
	 *
	 * @param stage    the name of the stage
	 * @param shapes   weight key to shape, for every weight the stage reads
	 * @param sampler  the memory sampler
	 * @param rows     the table to add the stage's row to
	 * @param failures the failures to add the stage's failure to
	 * @param build    builds and compiles the stage from its weights, returning its run and its release
	 */
	private void measure(String stage, Map<String, TraversalPolicy> shapes, MemoryPeakSampler sampler,
						 List<String> rows, List<String> failures, Function<StateDictionary, Runnable[]> build) {
		long baseline = sampler.settle().tracked();
		sampler.resetPeaks();
		Random random = new Random(3);
		Map<String, PackedCollection> values = new HashMap<>();
		shapes.forEach((key, dims) -> values.put(key, new PackedCollection(dims).randnFill(random)));
		StateDictionary weights = new StateDictionary(values);

		Runnable[] stageRun = new Runnable[2];

		try {
			OperationProfileNode profile = new OperationProfileNode(stage);
			long start = System.nanoTime();
			profile(profile, () -> () -> {
				Runnable[] built = build.apply(weights);
				stageRun[0] = built[0];
				stageRun[1] = built[1];
				built[0].run();
			});
			long first = System.nanoTime() - start;

			start = System.nanoTime();
			stageRun[0].run();
			long second = System.nanoTime() - start;

			Map<String, ?> sources = profile.getOperationSources();
			int kernels = sources == null ? 0 : sources.size();
			MemoryPeakSampler.Reading reading = sampler.settle();
			rows.add(String.format("%s | %d | %d | %d | %.1f | %.1f | %.1f", stage, first / 1000000,
					second / 1000000, kernels, baseline / MemoryPeakSampler.MB,
					(reading.peakTracked() - baseline) / MemoryPeakSampler.MB,
					reading.peakPhysical() / MemoryPeakSampler.MB));
			log(rows.get(rows.size() - 1));
		} catch (RuntimeException | OutOfMemoryError e) {
			String failure = stage + " failed: " + e;
			warn(failure);
			rows.add(failure);
			failures.add(failure);
		} finally {
			if (stageRun[1] != null) stageRun[1].run();
			weights.destroy();
		}
	}
}
