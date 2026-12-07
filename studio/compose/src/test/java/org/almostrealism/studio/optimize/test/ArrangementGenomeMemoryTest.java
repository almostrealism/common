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

package org.almostrealism.studio.optimize.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.heredity.Genome;
import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.health.StableDurationHealthComputation;
import org.almostrealism.studio.optimize.AudioSceneOptimizer;
import org.almostrealism.studio.optimize.AudioScenePopulation;
import org.almostrealism.studio.pattern.test.AudioSceneTestBase;
import org.almostrealism.util.AllocationTestFeatures;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Regression gate for the device memory of an arrangement optimization cycle: scoring one
 * genome after another through the reused realtime runner must not accumulate device memory.
 *
 * <p>This follows the path an optimizer takes for every genome it scores:
 * {@link AudioScenePopulation#enableGenome(int)}, then
 * {@link StableDurationHealthComputation#computeHealth()} over the population's realtime
 * runner (the PDSL mixdown fed by the render-ahead pattern stream), then
 * {@link AudioScenePopulation#disableGenome()}. The scene is the curated arrangement at the
 * full feature level, scored in stereo with stems, as a client application scores it: a small
 * synthetic scene renders too few distinct pattern windows to show the growth.</p>
 *
 * <p>Every genome's render meets render-window shapes the earlier genomes did not, and each
 * shape has a compiled batched pattern renderer holding hundreds of megabytes of device memory.
 * Those renderers used to be kept until the last scene was destroyed, so a cycle grew by a
 * gigabyte or more per genome until the memory provider's cap was reached, and no garbage
 * collection could release them. The allocation is read after each genome without requesting
 * a collection, so that memory left for the collector rather than destroyed by its owner counts
 * as held. The memory held after the last genome must not exceed the
 * most held after any warm-up genome. It is not expected to be the same after every genome:
 * the recently compiled computations, and the constants they evaluated, stay reachable through
 * the bounded cache of compiled instructions until it evicts them, so the reading moves up and
 * down with what each genome compiled, but it does not accumulate.</p>
 *
 * <p>The growth appeared on Metal, so the test runs where a Metal data context is available,
 * with the curated sample library.</p>
 */
public class ArrangementGenomeMemoryTest extends AudioSceneTestBase implements AllocationTestFeatures {
	/** The number of genomes scored in sequence. */
	private static final int GENOMES = 6;

	/** The genomes scored before the allocation is taken as the reference. */
	private static final int WARMUP_GENOMES = 2;

	/** The seconds of audio each genome is scored over, at most. */
	private static final int SECONDS_PER_GENOME = 30;

	/** The measures in the arrangement. */
	private static final int MEASURES = 64;

	/**
	 * Scores {@value #GENOMES} genomes through one population and asserts that the memory held
	 * after the last is not materially above the most held after a warm-up genome.
	 *
	 * @throws IOException if the curated scene cannot be loaded
	 */
	@Test(timeout = 1_800_000)
	public void scoredGenomesDoNotAccumulateDeviceMemory() throws IOException {
		Assume.assumeTrue("The per-genome growth is measured on Metal", isMetalAvailable());
		File library = requireCuratedLibrary();
		AudioSceneOptimizer.setFeatureLevel(7);

		boolean output = StableDurationHealthComputation.enableOutput;
		StableDurationHealthComputation.enableOutput = false;

		AudioScene<?> scene = null;
		AudioScenePopulation population = null;
		long[] held = new long[GENOMES];

		try {
			scene = loadCuratedScene(library, new File(PATTERN_FACTORY), 120.0, MEASURES);
			StableDurationHealthComputation health =
					new StableDurationHealthComputation(scene.getChannelCount() + 1, true);
			health.setMaxDuration(SECONDS_PER_GENOME);
			health.setOutputFile("results/arrangement-genome-memory.wav");

			List<Genome<PackedCollection>> genomes = new ArrayList<>();
			for (int i = 0; i < GENOMES; i++) {
				genomes.add(fixedGenome(scene, 1000 + i));
			}

			population = new AudioScenePopulation(scene, genomes);

			log("baselineAllocated=" + allocatedMemory());
			population.init(genomes.get(0), health.getOutput(), null, health.getBatchSize());
			log("afterInitAllocated=" + allocatedMemory());

			for (int i = 0; i < GENOMES; i++) {
				health.setTarget(population.enableGenome(i));

				try {
					health.computeHealth();
				} finally {
					population.disableGenome();
				}

				long allocated = allocatedMemory();
				held[i] = heldMemory();
				log("genome=" + i + " allocatedMb=" + (allocated / (1024 * 1024)) +
						" heldMb=" + (held[i] / (1024 * 1024)));
				log(describeAllocatedMemory(4));
			}
		} finally {
			StableDurationHealthComputation.enableOutput = output;
			if (population != null) population.destroy();
			if (scene != null) scene.destroy();
		}

		long reference = 0;
		for (int i = 0; i < WARMUP_GENOMES; i++) {
			reference = Math.max(reference, held[i]);
		}

		long last = held[GENOMES - 1];
		long margin = Math.max(reference / 20, 64L * 1024 * 1024);
		Assert.assertTrue("Device memory grew by " + ((last - reference) / (1024 * 1024)) +
						"mb over " + (GENOMES - WARMUP_GENOMES) + " scored genomes (warm-up peak=" +
						reference + ", after last=" + last + ")\n" + describeAllocatedMemory(5),
				last <= reference + margin);
	}

	/**
	 * Returns the memory still allocated once pending releases have completed, which is the
	 * memory the cycle still holds. No garbage collection is requested: memory the cycle
	 * allocates is released by the destroy() of the object that owns it, so a reading that
	 * needed the collector would be hiding memory nothing owns.
	 *
	 * @return the allocated bytes
	 */
	private long heldMemory() {
		return settledAllocatedMemory(0, 1_000);
	}
}
