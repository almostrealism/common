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

import io.almostrealism.profile.CompilationTimingListener;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.ScopeTimingListener;
import io.almostrealism.scope.ArrayVariable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.almostrealism.hardware.instructions.ComputationScopeCompiler;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.heredity.Genome;
import org.almostrealism.music.pattern.BatchedPatternLayerRenderer;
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
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Regression gate for the transient device memory of scoring a single arrangement genome: the
 * most device memory allocated at any moment while one genome is evaluated.
 *
 * <p>{@link ArrangementGenomeMemoryTest} checks that a cycle does not <em>accumulate</em> memory
 * from one genome to the next. This test checks the other half of the budget: the peak inside one
 * genome's evaluation. The memory provider's allocated total is sampled on a background thread
 * every few milliseconds while each genome is scored through the same path an optimizer takes
 * ({@link AudioScenePopulation#enableGenome(int)}, {@link StableDurationHealthComputation#computeHealth()},
 * {@link AudioScenePopulation#disableGenome()}), and the largest reading is the genome's peak.</p>
 *
 * <p>Two defects of the batched pattern renderers once made that peak several times what earlier
 * releases needed, and drove a client application to the memory provider's cap. The melodic
 * dispatch was compiled through the optimizer, which isolated the large constant index tables
 * its envelope and placement stages derive from {@code integers()}, so that every consumer kernel
 * evaluated and held its own copy of each. And a note's source row held its source from frame 0,
 * so every window of a long note needed a longer row, and so another renderer shape with its own
 * device buffers and compiled kernels. With the curated arrangement at Metal, the peak was at
 * most 3 GB at an earlier release and 8 to 9 GB with both defects; {@link #MAX_GENOME_PEAK} lies
 * between them.</p>
 *
 * <p>Each genome's wall time is logged beside its peak, with the time spent compiling kernels
 * (code generation and native compilation) and the batched renderers' own dispatch, marshalling
 * and gather times, so that a run of this test also reports the per-genome cost. When
 * {@code AR_HARDWARE_ALLOCATION_TRACE_FRAMES} is set, the allocation sites holding the memory near
 * each genome's peak are logged as well.</p>
 *
 * <p>The scene is the curated arrangement at the full feature level, scored in stereo with stems,
 * so the test runs where a Metal data context and the curated sample library are available.</p>
 */
public class ArrangementGenomePeakMemoryTest extends AudioSceneTestBase implements AllocationTestFeatures {
	/** The number of genomes scored in sequence. */
	private static final int GENOMES = 3;

	/** The seconds of audio each genome is scored over, at most. */
	private static final int SECONDS_PER_GENOME = 30;

	/** The measures in the arrangement. */
	private static final int MEASURES = 64;

	/** The interval between samples of the allocated total, in milliseconds. */
	private static final long SAMPLE_INTERVAL_MILLIS = 5;

	/** The growth of a genome's peak, in bytes, after which the allocation sites are described again. */
	private static final long SITE_REPORT_STEP = 1024L * 1024 * 1024;

	/**
	 * The most device memory, in bytes, that may be allocated at any moment while one genome is
	 * scored, the initialized runner included. The absolute allocation is bounded, rather than the
	 * growth over the reading taken after initialization, because memory an earlier test in the
	 * same JVM is still releasing would raise that reading and hide growth.
	 */
	private static final long MAX_GENOME_PEAK = 5L * 1024 * 1024 * 1024;

	/** The largest reading of the allocated total since the sampler was last reset. */
	private final AtomicLong peak = new AtomicLong();

	/** The peak at which the allocation sites were last described. */
	private final AtomicLong reportedPeak = new AtomicLong();

	/** The description of the allocation sites near the current peak, if recorded. */
	private volatile String peakSites = "";

	/**
	 * Scores {@value #GENOMES} genomes through one population and asserts that the device memory
	 * allocated at any moment while each is scored stays under {@link #MAX_GENOME_PEAK}.
	 *
	 * @throws IOException if the curated scene cannot be loaded
	 * @throws InterruptedException if the sampling thread cannot be joined
	 */
	@Test(timeout = 1_800_000)
	public void scoredGenomePeakStaysBounded() throws IOException, InterruptedException {
		Assume.assumeTrue("The per-genome peak is measured on Metal", isMetalAvailable());
		File library = requireCuratedLibrary();
		AudioSceneOptimizer.setFeatureLevel(7);

		boolean output = StableDurationHealthComputation.enableOutput;
		StableDurationHealthComputation.enableOutput = false;

		CompilationTimingListener compilationListener = AbstractComputeContext.compilationTimingListener;
		ScopeTimingListener scopeListener = ComputationScopeCompiler.timing;
		CompileTimes compileTimes = new CompileTimes();
		AbstractComputeContext.compilationTimingListener = compileTimes;
		ComputationScopeCompiler.timing = compileTimes;

		boolean traced = RAM.allocationTraceFrames > 0;
		AudioScene<?> scene = null;
		AudioScenePopulation population = null;
		long[] peaks = new long[GENOMES];
		long base = 0;

		Thread sampler = new Thread(() -> sample(traced), "genome-peak-sampler");
		sampler.setDaemon(true);

		try {
			scene = loadCuratedScene(library, new File(PATTERN_FACTORY), 120.0, MEASURES);
			StableDurationHealthComputation health =
					new StableDurationHealthComputation(scene.getChannelCount() + 1, true);
			health.setMaxDuration(SECONDS_PER_GENOME);
			health.setOutputFile("results/arrangement-genome-peak-memory.wav");

			List<Genome<PackedCollection>> genomes = new ArrayList<>();
			for (int i = 0; i < GENOMES; i++) {
				genomes.add(fixedGenome(scene, 1000 + i));
			}

			population = new AudioScenePopulation(scene, genomes);
			population.init(genomes.get(0), health.getOutput(), null, health.getBatchSize());

			System.gc();
			base = settledAllocatedMemory(0, 1_000);
			log("afterInitAllocatedMb=" + mb(base));
			sampler.start();

			for (int i = 0; i < GENOMES; i++) {
				resetPeak();
				compileTimes.reset();
				long collections = collectionCount();
				BatchedPatternLayerRenderer.resetCounters();
				long start = System.nanoTime();
				health.setTarget(population.enableGenome(i));

				try {
					health.computeHealth();
				} finally {
					population.disableGenome();
				}

				long wallMillis = (System.nanoTime() - start) / 1_000_000;
				peaks[i] = Math.max(peak.get(), allocatedMemory());
				log("genome=" + i + " peakMb=" + mb(peaks[i]) + " peakAboveInitMb=" + mb(peaks[i] - base) +
						" wallMs=" + wallMillis + " collections=" + (collectionCount() - collections) +
						" " + compileTimes.describe() +
						" dispatches=" + BatchedPatternLayerRenderer.batchedDispatchCount.get() +
						" dispatchEvalMs=" + BatchedPatternLayerRenderer.evalNanos.get() / 1_000_000 +
						" marshalMs=" + BatchedPatternLayerRenderer.marshalNanos.get() / 1_000_000 +
						" gatherMs=" + BatchedPatternLayerRenderer.gatherNanos.get() / 1_000_000);
				if (traced) log("genome=" + i + " peakSites:\n" + peakSites);
			}
		} finally {
			sampler.interrupt();
			sampler.join(5_000);
			AbstractComputeContext.compilationTimingListener = compilationListener;
			ComputationScopeCompiler.timing = scopeListener;
			StableDurationHealthComputation.enableOutput = output;
			if (population != null) population.destroy();
			if (scene != null) scene.destroy();
		}

		for (int i = 0; i < GENOMES; i++) {
			Assert.assertTrue("Scoring genome " + i + " reached " + mb(peaks[i]) + "mb of device memory, " +
							mb(peaks[i] - base) + "mb above the " + mb(base) + "mb held after initialization (limit " +
							mb(MAX_GENOME_PEAK) + "mb)",
					peaks[i] <= MAX_GENOME_PEAK);
		}
	}

	/**
	 * Samples the allocated total until interrupted, raising {@link #peak} to each larger reading
	 * and, when {@code traced}, describing the allocation sites whenever the peak has grown by
	 * {@link #SITE_REPORT_STEP} since they were last described.
	 *
	 * @param traced whether allocation sites are recorded
	 */
	private void sample(boolean traced) {
		while (!Thread.currentThread().isInterrupted()) {
			long allocated = allocatedMemory();
			long previous = peak.getAndAccumulate(allocated, Math::max);

			if (traced && allocated > previous && allocated >= reportedPeak.get() + SITE_REPORT_STEP) {
				reportedPeak.set(allocated);
				peakSites = "at " + mb(allocated) + "mb:\n" + describeAllocatedMemory(12);
			}

			try {
				Thread.sleep(SAMPLE_INTERVAL_MILLIS);
			} catch (InterruptedException e) {
				return;
			}
		}
	}

	/**
	 * Returns the number of garbage collections the JVM has run, over all collectors.
	 *
	 * @return the collection count
	 */
	private long collectionCount() {
		return ManagementFactory.getGarbageCollectorMXBeans().stream()
				.mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
	}

	/** Starts a new peak measurement. */
	private void resetPeak() {
		long now = allocatedMemory();
		peak.set(now);
		reportedPeak.set(now);
		peakSites = "";
	}

	/**
	 * Converts bytes to whole megabytes.
	 *
	 * @param bytes the bytes
	 * @return the megabytes
	 */
	private static long mb(long bytes) {
		return bytes / (1024 * 1024);
	}

	/**
	 * Accumulates the time spent compiling kernels: each code generation stage of
	 * {@link ComputationScopeCompiler} and each native compilation, by stage.
	 */
	private static class CompileTimes implements CompilationTimingListener, ScopeTimingListener {
		/** The nanoseconds recorded for each stage. */
		private final Map<String, AtomicLong> stages = new ConcurrentHashMap<>();

		/** The number of native compilations recorded. */
		private final AtomicLong compilations = new AtomicLong();

		@Override
		public void recordCompilation(OperationMetadata metadata, List<ArrayVariable<?>> arguments,
									  String code, long nanos) {
			compilations.incrementAndGet();
			stages.computeIfAbsent("nativeCompile", k -> new AtomicLong()).addAndGet(nanos);
		}

		@Override
		public void recordDuration(OperationMetadata root, OperationMetadata metadata, String stage, long nanos) {
			stages.computeIfAbsent(stage, k -> new AtomicLong()).addAndGet(nanos);
		}

		/** Clears the recorded times. */
		void reset() {
			stages.clear();
			compilations.set(0);
		}

		/**
		 * Describes the recorded times, in milliseconds per stage.
		 *
		 * @return the description
		 */
		String describe() {
			StringBuilder out = new StringBuilder("compilations=" + compilations.get());
			stages.forEach((stage, nanos) ->
					out.append(' ').append(stage).append("Ms=").append(nanos.get() / 1_000_000));
			return out.toString();
		}
	}
}
