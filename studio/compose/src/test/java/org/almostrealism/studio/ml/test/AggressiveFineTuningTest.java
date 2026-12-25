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

package org.almostrealism.studio.ml.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.audio.WavFile;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.LoRALinear;
import org.almostrealism.ml.DiffusionTrainingDataset;
import org.almostrealism.ml.diffusion.DiffusionNoiseScheduler;
import org.almostrealism.ml.diffusion.DiffusionSampler;
import org.almostrealism.ml.audio.LoRADiffusionTransformer;
import org.almostrealism.ml.audio.PingPongSamplingStrategy;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.optimize.MeanSquaredError;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * End-to-end LoRA fine-tuning pipeline test for diffusion transformers.
 *
 * <p>This test validates the complete training and inference pipeline using
 * synthetic latents so that no external audio files or pre-trained weights
 * are required.  The pipeline exercised is:
 * <ol>
 *   <li>Create a LoRA-wrapped DiffusionTransformer (random init)</li>
 *   <li>Compile for training (forward + backward pass)</li>
 *   <li>Train with {@link ModelOptimizer} on synthetic diffusion data</li>
 *   <li>Save LoRA adapter weights</li>
 *   <li>Run inference via {@link DiffusionSampler} and write WAV output</li>
 * </ol>
 *
 * <p>{@link #testAggressiveFineTuning()} uses production-scale parameters
 * (depth=16, embed=1024) and is expected to require significant compilation
 * time.  {@link #testCompilationScaling()} systematically measures forward
 * and backward pass compilation time and memory across increasing model
 * sizes to identify where the practical limits are.
 *
 * <h2>Feasibility threshold</h2>
 *
 * <p>A method of this class is <em>feasible</em> for the CI suite when, run
 * alone in a fresh JVM with the {@code test-media} lane's driver and memory
 * settings ({@code AR_HARDWARE_DRIVER=native}, {@code AR_HARDWARE_MEMORY_SCALE=7},
 * {@code AR_HARDWARE_NATIVE_DIRECT_BUFFERS=disabled},
 * {@code -XX:MaxDirectMemorySize=16g}) on the weakest Linux runner class,
 * GitHub-hosted {@code ubuntu-latest} (4 vCPU, 16 GB RAM), it completes in at
 * most <b>300 s wall time</b> (its own {@code @Test} timeout) with a
 * <b>peak resident set size of at most 8 GB</b> (half the runner; resident
 * size rather than JVM heap, because {@link PackedCollection} memory is
 * off-heap).  A method that meets the threshold carries no
 * {@code knownIssue} marker and runs in the media lanes; a method that keeps
 * the marker records in its own javadoc the measured wall time and peak
 * resident size and the reason the threshold is not met.  Figures described
 * as proxy measurements were taken on a 20-core arm64 macOS host with the
 * settings above, which is faster than the reference class, so a proxy figure
 * near the threshold is treated as not meeting it.</p>
 *
 * @see ModelOptimizer
 * @see DiffusionSampler
 * @see LoRADiffusionTransformer
 */
public class AggressiveFineTuningTest extends TestSuiteBase {

	/** Module-relative directory where profiles are written for ar-profile-analyzer. */
	private static final Path RESULTS_DIR = Path.of("results");

	/**
	 * Directory for generated audio output files.  Module-relative, so it is
	 * writable on every runner (an absolute container path is read-only on a
	 * macOS runner and not writable by an unprivileged CI user).
	 */
	private static final Path OUTPUT_DIR = RESULTS_DIR.resolve("generated_audio");

	// Production model parameters (from Stable Audio Open)
	/** IO channel count for production model. */
	private static final int PROD_IO_CHANNELS = 64;
	/** Embed dimension for production model. */
	private static final int PROD_EMBED_DIM = 1024;
	/** Number of transformer layers for production model. */
	private static final int PROD_DEPTH = 16;
	/** Number of attention heads for production model. */
	private static final int PROD_NUM_HEADS = 8;
	/** Cross-attention conditioning dimension for production model. */
	private static final int PROD_COND_TOKEN_DIM = 768;
	/** Global conditioning dimension for production model. */
	private static final int PROD_GLOBAL_COND_DIM = 768;

	/** Patch size for diffusion transformer. */
	private static final int PATCH_SIZE = 1;
	/** Diffusion objective identifier. */
	private static final String DIFFUSION_OBJECTIVE = "rf_denoiser";
	/** Latent sequence length for training. */
	private static final int LATENT_LENGTH = 4;

	/** Latent sequence length used by the compilation-scaling measurements. */
	private static final int SCALING_LATENT_LENGTH = 2;

	/**
	 * JUnit timeout for each individually selectable measurement method.
	 * Kept strictly below the 40-minute test-runner budget so the method can
	 * unwind (and persist its profile) before the runner kills the JVM.
	 */
	private static final int MEASUREMENT_TIMEOUT = 30 * 60000;

	/**
	 * Production-scale fine-tuning pipeline test.
	 *
	 * <p>Uses the same model dimensions as the Stable Audio Open
	 * DiffusionTransformer (depth=16, embed=1024, heads=8).  This test
	 * exercises the full pipeline: create model, compile for training,
	 * train, save adapters, run inference, and write WAV output.
	 *
	 * <p>This method does not meet the class's feasibility threshold and keeps
	 * its {@code knownIssue} marker.  Proxy measurement (one method, fresh JVM):
	 * 195 s in the test (training compile 24 s, five epochs 156 s, ten-step
	 * inference 13 s) and a peak resident set size of about 27.7 GiB.  Peak
	 * memory alone exceeds the 8 GB budget more than threefold and the 16 GB
	 * of the reference runner, and five epochs of training at embed=1024,
	 * depth=16 already take more than half the 300 s budget on a host faster
	 * than the reference class.  The model is built with cross-attention
	 * ({@code condTokenDim=768}) but trained and sampled with no
	 * cross-attention input, so a pass does not exercise conditioned
	 * fine-tuning.</p>
	 */
	@Test(timeout = 5 * 60000)
	@TestProperties(knownIssue = true)
	@TestDepth(1)
	public void testAggressiveFineTuning() throws IOException {
		Files.createDirectories(OUTPUT_DIR);

		runFineTuningPipeline(
				PROD_IO_CHANNELS, PROD_EMBED_DIM, PROD_DEPTH, PROD_NUM_HEADS,
				PROD_COND_TOKEN_DIM, PROD_GLOBAL_COND_DIM,
				LATENT_LENGTH, 3, 5, 2,
				OUTPUT_DIR.resolve("production_lora.pb"),
				OUTPUT_DIR.resolve("production_generated.wav")
		);
	}

	/**
	 * Measures forward-pass compilation time, backward-pass compilation
	 * time, and JVM heap usage across increasing model sizes.
	 *
	 * <p>Each configuration creates a LoRA DiffusionTransformer with
	 * synthetic random weights, compiles the forward pass, then compiles
	 * the training (backward) pass, and reports elapsed time and memory
	 * at each stage.  The results are logged as a table so that scaling
	 * trends are easy to identify.
	 *
	 * <p>Configurations tested (all with depth=1, latent_len=2):
	 * <ul>
	 *   <li>embed=8, io=4, heads=1</li>
	 *   <li>embed=16, io=8, heads=1</li>
	 *   <li>embed=32, io=16, heads=1</li>
	 *   <li>embed=64, io=32, heads=2</li>
	 *   <li>embed=128, io=64, heads=2</li>
	 *   <li>embed=256, io=64, heads=4</li>
	 * </ul>
	 * A configuration that throws is logged and the remaining ones are still
	 * measured; the method fails at the end if any configuration failed.
	 *
	 * <p>This method does not meet the class's feasibility threshold and keeps
	 * its {@code knownIssue} marker.  Proxy measurement (one method, fresh JVM):
	 * 266-267 s in the test over two runs, with a peak resident set size of
	 * about 1.3 GiB.  Memory
	 * is well within budget, but the six configurations run in sequence and each
	 * cold first training step takes 19-26 s, so the total is within 35 s of the
	 * 300 s budget on a host faster than the 4 vCPU reference class.  The
	 * {@code testScalingLockstep*} methods measure the same six configurations
	 * one per method.</p>
	 */
	@Test(timeout = 5 * 60000)
	@TestProperties(knownIssue = true)
	@TestDepth(2)
	public void testCompilationScaling() {
		int[][] configs = {
				// {embedDim, ioChannels, depth, numHeads, condTokenDim, globalCondDim}
				{8,   4,  1, 1, 0, 8},
				{16,  8,  1, 1, 0, 16},
				{32,  16, 1, 1, 0, 32},
				{64,  32, 1, 2, 0, 64},
				{128, 64, 1, 2, 0, 128},
				{256, 64, 1, 4, 0, 256},
		};

		log("=== Compilation Scaling Test ===");
		log("");
		log(ScalingMeasurement.HEADER);

		List<String> failed = new ArrayList<>();
		for (int[] cfg : configs) {
			int embedDim = cfg[0];
			int ioChannels = cfg[1];
			int depth = cfg[2];
			int numHeads = cfg[3];
			int condTokenDim = cfg[4];
			int globalCondDim = cfg[5];

			log("");
			log("--- Testing embed=" + embedDim + " io=" + ioChannels
					+ " depth=" + depth + " heads=" + numHeads + " ---");

			try {
				ScalingMeasurement m = measureCompilation(embedDim, ioChannels, depth, numHeads,
						condTokenDim, globalCondDim);
				if (m.coldMs() <= 0 || m.warmMs() <= 0) {
					failed.add("embed=" + embedDim + " (training step not measured)");
				}
			} catch (Exception e) {
				log(String.format("%-8d %-6d %-6d %-6d FAILED: %s",
						embedDim, ioChannels, depth, numHeads, e.getMessage()));
				failed.add("embed=" + embedDim + " (" + e.getMessage() + ")");
			}
		}

		log("");
		log("=== Scaling Test Complete ===");
		Assert.assertTrue("Scaling configurations failed: " + failed, failed.isEmpty());
	}

	/*
	 * Individually selectable compilation-scaling measurements.
	 *
	 * Each method measures exactly one configuration so that every point can be
	 * run in its own JVM (an independent cold start) within a bounded timeout.
	 * The "Lockstep" series reproduces the configurations of
	 * testCompilationScaling, where ioChannels, numHeads and globalCondDim grow
	 * together with embedDim.  The "FixedDims" series varies embedDim alone
	 * (io=8, heads=1, globalCond=16, depth=1; embed=16 is shared with the
	 * lockstep series) and the "Depth" series varies depth alone at the
	 * embed=16 lockstep configuration.
	 */

	/** Lockstep scaling point: embed=8, io=4, depth=1, heads=1, globalCond=8. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingLockstepEmbed8() {
		assertScalingPoint(8, 4, 1, 1, 8);
	}

	/** Lockstep scaling point: embed=16, io=8, depth=1, heads=1, globalCond=16. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingLockstepEmbed16() {
		assertScalingPoint(16, 8, 1, 1, 16);
	}

	/** Lockstep scaling point: embed=32, io=16, depth=1, heads=1, globalCond=32. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingLockstepEmbed32() {
		assertScalingPoint(32, 16, 1, 1, 32);
	}

	/** Lockstep scaling point: embed=64, io=32, depth=1, heads=2, globalCond=64. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingLockstepEmbed64() {
		assertScalingPoint(64, 32, 1, 2, 64);
	}

	/** Lockstep scaling point: embed=128, io=64, depth=1, heads=2, globalCond=128. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingLockstepEmbed128() {
		assertScalingPoint(128, 64, 1, 2, 128);
	}

	/** Lockstep scaling point: embed=256, io=64, depth=1, heads=4, globalCond=256. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingLockstepEmbed256() {
		assertScalingPoint(256, 64, 1, 4, 256);
	}

	/** Embed-only scaling point: embed=32 with io=8, depth=1, heads=1, globalCond=16. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingFixedDimsEmbed32() {
		assertScalingPoint(32, 8, 1, 1, 16);
	}

	/** Embed-only scaling point: embed=64 with io=8, depth=1, heads=1, globalCond=16. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingFixedDimsEmbed64() {
		assertScalingPoint(64, 8, 1, 1, 16);
	}

	/** Depth scaling point: the embed=16 lockstep configuration with depth=2. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingDepth2Embed16() {
		assertScalingPoint(16, 8, 2, 1, 16);
	}

	/** Depth scaling point: the embed=16 lockstep configuration with depth=3. */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testScalingDepth3Embed16() {
		assertScalingPoint(16, 8, 3, 1, 16);
	}

	/**
	 * Profiles only the first backward pass of the embed=64, depth=1 LoRA
	 * transformer (the configuration of {@link #testProfiledFineTuning()}).
	 *
	 * <p>Model construction, {@link LoRADiffusionTransformer#compileForTraining()}
	 * and a forward pass all happen before the profile is assigned, so the
	 * emitted XML contains only the work done by the first
	 * {@link CompiledModel#backward(PackedCollection)} call: any lazy
	 * compilation of the backward kernels plus one execution of them.  A
	 * whole-profile compile ranking over this file is therefore
	 * backward-specific.</p>
	 *
	 * <p>The profile is written to {@code results/finetune_backward_profile_embed64.xml}
	 * relative to the module directory whether the backward pass succeeds or
	 * fails, so a partial profile of a failing run is still available.  The
	 * outcome and the cold and warm backward latencies are logged as
	 * {@code profiledBackward outcome=... coldBackwardMs=...}.</p>
	 */
	@Test(timeout = MEASUREMENT_TIMEOUT)
	@TestProperties(excludeProfiles = TestUtils.PIPELINE)
	@TestDepth(2)
	public void testProfiledBackwardEmbed64() throws IOException {
		Files.createDirectories(RESULTS_DIR);
		Path profilePath = RESULTS_DIR.resolve("finetune_backward_profile_embed64.xml");

		int ioChannels = 32;
		int globalCondDim = 64;
		LoRADiffusionTransformer model = createScalingModel(64, ioChannels, 1, 2, 0, globalCondDim);
		CompiledModel compiled = model.compileForTraining();

		DiffusionTrainingDataset dataset = syntheticDataset(ioChannels, SCALING_LATENT_LENGTH, globalCondDim, 1);
		ValueTarget<PackedCollection> target = dataset.iterator().next();
		compiled.forward(target.getInput(), target.getArguments());

		PackedCollection gradient = new PackedCollection(compiled.getOutputShape());
		gradient.randnFill(new Random(7));

		OperationProfileNode profile = new OperationProfileNode("finetune_backward_embed64");
		boolean succeeded = false;
		long start = System.nanoTime();
		try {
			profile(profile, () -> compiled.backward(gradient));
			succeeded = true;
		} finally {
			long coldMs = (System.nanoTime() - start) / 1_000_000;
			profile.save(profilePath.toString());
			log("profiledBackward outcome=" + (succeeded ? "success" : "failure")
					+ " coldBackwardMs=" + coldMs
					+ " profile=" + profilePath.toAbsolutePath());
		}

		long warmStart = System.nanoTime();
		compiled.backward(gradient);
		log("profiledBackward warmBackwardMs=" + (System.nanoTime() - warmStart) / 1_000_000);

		model.releaseCompiledModel();

		Assert.assertTrue("Profile was not written to " + profilePath, Files.size(profilePath) > 0);
		Assert.assertFalse("Backward profile recorded no operations", profile.getChildren().isEmpty());
	}

	/**
	 * Profiled fine-tuning run at embed=64 to capture detailed performance
	 * data for analysis with the ar-profile-analyzer MCP tools.
	 *
	 * <p>This test creates an XML profile file that can be analyzed to
	 * identify which operations dominate backward pass compilation time.
	 * The profile is saved to {@code results/finetune_profile_embed64.xml}
	 * relative to the module directory.  It covers model creation, forward
	 * execution and three epochs; {@link #testProfiledBackwardEmbed64()}
	 * produces a profile scoped to the backward pass alone.</p>
	 *
	 * <p>This method meets the class's feasibility threshold and runs in the
	 * media lanes.  Proxy measurement (one method per fresh JVM, three runs
	 * under the pipeline profile): median 56 s in the test (range 39-57 s; in
	 * one run training compile took 25 s and three epochs 28 s) with a peak
	 * resident set size of about 1.4 GiB in every run.</p>
	 */
	@Test(timeout = 5 * 60000)
	@TestDepth(2)
	public void testProfiledFineTuning() throws IOException {
		Files.createDirectories(RESULTS_DIR);

		int embedDim = 64;
		int ioChannels = 32;
		int depth = 1;
		int numHeads = 2;
		int condTokenDim = 0;
		int globalCondDim = 64;
		int latentLen = 2;

		log("=== Profiled Fine-Tuning (embed=" + embedDim + ") ===");
		log("");

		OperationProfileNode profile = new OperationProfileNode("finetune_embed64");

		Path profilePath = RESULTS_DIR.resolve("finetune_profile_embed64.xml");
		try {
			profile(profile, () -> {
				try {
					runProfiledFineTuning(embedDim, ioChannels, depth, numHeads,
							condTokenDim, globalCondDim, latentLen);
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			});
		} finally {
			profile.save(profilePath.toString());
			log("");
			log("Profile saved to: " + profilePath.toAbsolutePath());
		}
	}

	/**
	 * Runs the profiled fine-tuning pipeline with detailed timing logs.
	 */
	private void runProfiledFineTuning(int embedDim, int ioChannels, int depth,
									   int numHeads, int condTokenDim,
									   int globalCondDim, int latentLen) throws IOException {
		AdapterConfig adapterConfig = AdapterConfig.forAudioDiffusion();

		// Step 1: Create model
		log("Step 1: Creating LoRA model...");
		long start = System.currentTimeMillis();
		LoRADiffusionTransformer model = LoRADiffusionTransformer.create(
				ioChannels, embedDim, depth, numHeads, PATCH_SIZE,
				condTokenDim, globalCondDim, DIFFUSION_OBJECTIVE,
				latentLen, 0, null, adapterConfig, false
		);
		log("  Model created in " + (System.currentTimeMillis() - start) + " ms");

		long compileMs;
		long trainMs;
		try {
			// Step 2: Compile for training (forward + backward)
			log("");
			log("Step 2: Compiling for training (forward + backward)...");
			start = System.currentTimeMillis();
			CompiledModel compiled = model.compileForTraining();
			compileMs = System.currentTimeMillis() - start;
			log("  Compiled in " + compileMs + " ms");
			log("  LoRA layers: " + model.getLoraLayers().size());

			// Step 3: Create training data
			log("");
			log("Step 3: Creating training data...");
			TraversalPolicy latentShape = new TraversalPolicy(1, ioChannels, latentLen);
			DiffusionTrainingDataset dataset = syntheticDataset(ioChannels, latentLen, globalCondDim, 3);
			log("  Created " + dataset.uniqueSize() + " training samples");

			// Step 4: Train for 3 epochs
			log("");
			log("Step 4: Training (3 epochs)...");
			ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> dataset);
			optimizer.setLossFunction(new MeanSquaredError(latentShape.traverseEach()));
			optimizer.setLogFrequency(1);
			optimizer.setLogConsumer(this::log);

			start = System.currentTimeMillis();
			TrainingResult result = optimizer.optimize(3);
			trainMs = System.currentTimeMillis() - start;
			log("  Training completed in " + trainMs + " ms");
			log("  Final loss: " + result.getFinalTrainLoss());
			Assert.assertTrue("Training did not produce finite losses: " + result, result.isFinite());
		} finally {
			model.releaseCompiledModel();
		}

		log("");
		log("=== Profiled Run Summary ===");
		log("  Compile time: " + compileMs + " ms");
		log("  Train time: " + trainMs + " ms");
	}

	/**
	 * Measures a single scaling configuration in the current JVM and checks that
	 * both training steps completed.  The result is logged as a table row and as
	 * a greppable {@code scalingResult ...} line.
	 *
	 * @param embedDim      transformer embedding dimension
	 * @param ioChannels    latent channel count
	 * @param depth         number of transformer blocks
	 * @param numHeads      number of attention heads
	 * @param globalCondDim global conditioning dimension
	 */
	private void assertScalingPoint(int embedDim, int ioChannels, int depth,
									int numHeads, int globalCondDim) {
		log(ScalingMeasurement.HEADER);
		ScalingMeasurement m = measureCompilation(embedDim, ioChannels, depth,
				numHeads, 0, globalCondDim);
		log("scalingResult embed=" + embedDim + " io=" + ioChannels + " depth=" + depth
				+ " heads=" + numHeads + " globalCond=" + globalCondDim
				+ " fwdCompileMs=" + m.fwdMs() + " coldStepMs=" + m.coldMs()
				+ " warmStepMs=" + m.warmMs() + " compileEstimateMs=" + m.compileEstimateMs());
		Assert.assertTrue("Cold first step was not measured", m.coldMs() > 0);
		Assert.assertTrue("Warm second step was not measured", m.warmMs() > 0);
	}

	/**
	 * Measures compilation and first/second training step timing for a single
	 * model configuration.
	 *
	 * <p>The backward pass is compiled lazily inside the first training step,
	 * so the first {@code optimize(1)} call is reported as the <em>cold</em>
	 * step latency (lazy compile plus forward, loss, backward and update) and
	 * the second as the <em>warm</em> step latency (the same work with every
	 * kernel already compiled).  {@link ScalingMeasurement#compileEstimateMs()}
	 * is the derived {@code cold - warm} estimate of the lazy compile cost.</p>
	 *
	 * @return the measured timings for this configuration
	 */
	private ScalingMeasurement measureCompilation(int embedDim, int ioChannels, int depth,
												  int numHeads, int condTokenDim,
												  int globalCondDim) {
		Runtime runtime = Runtime.getRuntime();
		int latentLen = SCALING_LATENT_LENGTH;

		LoRADiffusionTransformer model = createScalingModel(embedDim, ioChannels, depth,
				numHeads, condTokenDim, globalCondDim);

		try {
			// Forward pass compilation (compileForTraining includes forward)
			runtime.gc();
			long startFwd = System.nanoTime();
			CompiledModel compiled = model.compileForTraining();
			long fwdMs = (System.nanoTime() - startFwd) / 1_000_000;

			runtime.gc();

			TraversalPolicy latentShape = new TraversalPolicy(1, ioChannels, latentLen);
			DiffusionTrainingDataset dataset = syntheticDataset(ioChannels, latentLen, globalCondDim, 1);

			ModelOptimizer optimizer = new ModelOptimizer(compiled, () -> dataset);
			optimizer.setLossFunction(new MeanSquaredError(latentShape.traverseEach()));
			optimizer.setLogFrequency(1);
			optimizer.setLogConsumer(this::log);

			// First training step (triggers lazy backward pass compilation)
			long startCold = System.nanoTime();
			optimizer.optimize(1);
			long coldMs = (System.nanoTime() - startCold) / 1_000_000;

			// Second training step (no recompilation, measures pure runtime)
			long startWarm = System.nanoTime();
			optimizer.optimize(1);
			long warmMs = (System.nanoTime() - startWarm) / 1_000_000;

			runtime.gc();
			long heapUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
			long heapMaxMb = runtime.maxMemory() / (1024 * 1024);

			ScalingMeasurement m = new ScalingMeasurement(embedDim, ioChannels, depth, numHeads,
					fwdMs, coldMs, warmMs, heapUsedMb, heapMaxMb);
			log(m.row());
			return m;
		} finally {
			model.releaseCompiledModel();
		}
	}

	/**
	 * Creates a LoRA diffusion transformer with random weights for the
	 * compilation-scaling measurements.
	 */
	private static LoRADiffusionTransformer createScalingModel(int embedDim, int ioChannels, int depth,
															   int numHeads, int condTokenDim,
															   int globalCondDim) {
		return LoRADiffusionTransformer.create(
				ioChannels, embedDim, depth, numHeads, PATCH_SIZE,
				condTokenDim, globalCondDim, DIFFUSION_OBJECTIVE,
				SCALING_LATENT_LENGTH, 0, null, AdapterConfig.forAudioDiffusion(), false
		);
	}

	/**
	 * Creates a diffusion training dataset of random latents (seeded for
	 * reproducibility) with a zero global conditioning vector when
	 * {@code globalCondDim} is positive.
	 */
	private static DiffusionTrainingDataset syntheticDataset(int ioChannels, int latentLen,
															 int globalCondDim, int samples) {
		List<PackedCollection> latents = new ArrayList<>();
		Random rng = new Random(42);
		for (int i = 0; i < samples; i++) {
			PackedCollection latent = new PackedCollection(1, ioChannels, latentLen);
			latent.randnFill(rng);
			latents.add(latent);
		}

		DiffusionTrainingDataset dataset = new DiffusionTrainingDataset(
				latents, new DiffusionNoiseScheduler(100), 1);
		if (globalCondDim > 0) {
			dataset.setExtraArguments(new PackedCollection(1, globalCondDim));
		}
		return dataset;
	}

	/**
	 * Timings for one compilation-scaling configuration.
	 *
	 * @param embedDim   transformer embedding dimension
	 * @param ioChannels latent channel count
	 * @param depth      number of transformer blocks
	 * @param numHeads   number of attention heads
	 * @param fwdMs      wall-clock of {@code compileForTraining()}
	 * @param coldMs     wall-clock of the first training step (includes lazy backward compile)
	 * @param warmMs     wall-clock of the second training step (no compilation)
	 * @param heapUsedMb JVM heap in use after both steps
	 * @param heapMaxMb  JVM maximum heap
	 */
	private record ScalingMeasurement(int embedDim, int ioChannels, int depth, int numHeads,
									  long fwdMs, long coldMs, long warmMs,
									  long heapUsedMb, long heapMaxMb) {
		/** Table header matching {@link #row()}. */
		static final String HEADER = String.format("%-8s %-6s %-6s %-6s %-12s %-12s %-12s %-16s %-14s %-14s",
				"Embed", "IO", "Depth", "Heads", "Fwd(ms)", "Cold1(ms)", "Warm2(ms)",
				"CompileEst(ms)", "HeapUsed(MB)", "HeapMax(MB)");

		/** Derived lazy-compile estimate: cold first-step minus warm second-step latency. */
		long compileEstimateMs() { return coldMs - warmMs; }

		/** Formats this measurement as a row of the {@link #HEADER} table. */
		String row() {
			return String.format("%-8d %-6d %-6d %-6d %-12d %-12d %-12d %-16d %-14d %-14d",
					embedDim, ioChannels, depth, numHeads, fwdMs, coldMs, warmMs,
					compileEstimateMs(), heapUsedMb, heapMaxMb);
		}
	}

	/**
	 * Runs the full fine-tuning and inference pipeline for the given
	 * model configuration.
	 *
	 * @param ioChannels     latent channel count
	 * @param embedDim       transformer embedding dimension
	 * @param depth          number of transformer blocks
	 * @param numHeads       number of attention heads
	 * @param condTokenDim   cross-attention conditioning dimension (0 to disable)
	 * @param globalCondDim  global conditioning dimension
	 * @param latentLen      latent sequence length
	 * @param numSamples     number of synthetic training samples
	 * @param epochs         training epochs
	 * @param repeatFactor   dataset repeat factor
	 * @param adaptersPath   output path for LoRA adapter bundle
	 * @param wavPath        output path for generated WAV
	 */
	private void runFineTuningPipeline(int ioChannels, int embedDim, int depth,
									   int numHeads, int condTokenDim,
									   int globalCondDim, int latentLen,
									   int numSamples, int epochs,
									   int repeatFactor, Path adaptersPath,
									   Path wavPath) throws IOException {
		int diffusionSteps = 1000;

		log("=== LoRA Fine-Tuning Pipeline ===");
		log("  embed=" + embedDim + " depth=" + depth + " heads=" + numHeads
				+ " io=" + ioChannels + " latentLen=" + latentLen);
		log("");

		// Step 1: Create synthetic training data
		log("Step 1: Creating synthetic latent training data...");
		List<PackedCollection> syntheticLatents = new ArrayList<>();
		Random rng = new Random(42);
		for (int i = 0; i < numSamples; i++) {
			PackedCollection latent = new PackedCollection(1, ioChannels, latentLen);
			latent.randnFill(rng);
			syntheticLatents.add(latent);
		}
		log("  Created " + numSamples + " synthetic latents, shape (1, "
				+ ioChannels + ", " + latentLen + ")");

		// Step 2: Create LoRA model
		log("");
		log("Step 2: Creating LoRA diffusion model (random init)...");
		AdapterConfig adapterConfig = AdapterConfig.forAudioDiffusion();
		log("  LoRA rank: " + adapterConfig.getRank());
		log("  LoRA alpha: " + adapterConfig.getAlpha());

		LoRADiffusionTransformer loraModel = LoRADiffusionTransformer.create(
				ioChannels, embedDim, depth, numHeads, PATCH_SIZE,
				condTokenDim, globalCondDim, DIFFUSION_OBJECTIVE,
				latentLen, 0, null, adapterConfig, false
		);
		log("  Model object created");

		TraversalPolicy latentShape = new TraversalPolicy(1, ioChannels, latentLen);
		long compileMs;
		long trainMs;
		try {
			// Step 3: Compile for training
			log("");
			log("Step 3: Compiling model for training...");
			long compileStart = System.nanoTime();
			CompiledModel compiledModel = loraModel.compileForTraining();
			compileMs = (System.nanoTime() - compileStart) / 1_000_000;
			log("  Model compiled in " + compileMs + " ms");
			log("  LoRA layers created: " + loraModel.getLoraLayers().size());

			long trainableParams = 0;
			for (LoRALinear layer : loraModel.getLoraLayers()) {
				for (PackedCollection weight : layer.getWeights()) {
					trainableParams += weight.getMemLength();
				}
			}
			log("  Trainable parameters: " + trainableParams);

			// Step 4: Train
			log("");
			log("Step 4: Starting training...");
			log("  Epochs: " + epochs + ", repeat factor: " + repeatFactor);

			DiffusionNoiseScheduler scheduler = new DiffusionNoiseScheduler(diffusionSteps);

			DiffusionTrainingDataset diffusionDataset = new DiffusionTrainingDataset(
					syntheticLatents, scheduler, repeatFactor
			);
			if (globalCondDim > 0) {
				diffusionDataset.setExtraArguments(new PackedCollection(1, globalCondDim));
			}

			ModelOptimizer optimizer = new ModelOptimizer(compiledModel, () -> {
				diffusionDataset.shuffle();
				return diffusionDataset;
			});
			optimizer.setLossFunction(new MeanSquaredError(latentShape.traverseEach()));
			optimizer.setLogFrequency(1);
			optimizer.setLogConsumer(this::log);

			long trainStart = System.nanoTime();
			TrainingResult result = optimizer.optimize(epochs);
			trainMs = (System.nanoTime() - trainStart) / 1_000_000;

			log("");
			log("Training completed in " + trainMs + " ms:");
			log("  Total steps: " + result.getTotalSteps());
			for (int i = 0; i < result.getTrainLossHistory().size(); i++) {
				log(String.format("  Epoch %d: %.6f", i + 1,
						result.getTrainLossHistory().get(i)));
			}
			Assert.assertTrue("Training did not produce finite losses: " + result, result.isFinite());

			// Step 5: Save LoRA adapters
			log("");
			log("Step 5: Saving LoRA adapters...");
			loraModel.saveAdaptersBundle(
					adaptersPath, "test-model",
					Map.of(
							"final_loss", result.getFinalTrainLoss(),
							"epochs", (double) epochs,
							"repeat_factor", (double) repeatFactor
					),
					"Pipeline validation test with synthetic data"
			);
			log("  Saved to: " + adaptersPath);
			Assert.assertTrue("Adapter bundle was not written: " + adaptersPath,
					Files.size(adaptersPath) > 0);
		} finally {
			loraModel.releaseCompiledModel();
		}

		// Step 6: Run inference
		log("");
		log("Step 6: Running inference...");

		DiffusionSampler sampler = new DiffusionSampler(
				loraModel, new PingPongSamplingStrategy(),
				diffusionSteps, latentShape
		);
		sampler.setNumInferenceSteps(10);

		PackedCollection globalCond = globalCondDim > 0
				? new PackedCollection(1, globalCondDim) : null;
		long inferStart = System.nanoTime();
		PackedCollection generatedLatent = sampler.sample(42L, null, globalCond);
		long inferMs = (System.nanoTime() - inferStart) / 1_000_000;
		log("  Inference completed in " + inferMs + " ms");
		log("  Generated latent size: " + generatedLatent.getMemLength());
		Assert.assertEquals("Generated latent size", latentShape.getTotalSize(),
				generatedLatent.getMemLength());

		// Step 7: Write WAV output
		log("");
		log("Step 7: Writing WAV output...");
		int totalSamples = generatedLatent.getMemLength();
		double[] latentValues = generatedLatent.toArray();
		double[][] buffer = new double[1][totalSamples];
		for (int i = 0; i < totalSamples; i++) {
			Assert.assertTrue("Generated latent is not finite at " + i,
					Double.isFinite(latentValues[i]));
			buffer[0][i] = Math.max(-1.0, Math.min(1.0, latentValues[i]));
		}
		File wavFile = wavPath.toFile();
		WavFile wav = WavFile.newWavFile(wavFile, 1, totalSamples, 16, 44100);
		wav.writeFrames(buffer, totalSamples);
		wav.close();
		log("  Saved WAV to: " + wavPath);
		Assert.assertTrue("WAV output was not written: " + wavPath,
				Files.size(wavPath) > 0);

		// Summary
		log("");
		log("=== Pipeline Complete ===");
		log("  Compile: " + compileMs + " ms");
		log("  Train: " + trainMs + " ms");
		log("  Infer: " + inferMs + " ms");
		log("  Adapter file: " + adaptersPath);
		log("  WAV file: " + wavPath);
	}
}
