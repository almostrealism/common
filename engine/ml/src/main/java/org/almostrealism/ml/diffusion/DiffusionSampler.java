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

package org.almostrealism.ml.diffusion;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.Random;
import java.util.function.DoubleConsumer;
import java.util.function.IntPredicate;

/**
 * Diffusion sampler that owns the sampling (inference) loop.
 *
 * <p>This class is the single authoritative implementation of the diffusion
 * sampling loop. All diffusion generators should delegate to this class rather
 * than implementing their own loops.
 *
 * <p><b>YOU DO NOT OWN THE SAMPLING LOOP.</b> If you find yourself writing
 * a for-loop that iterates through diffusion timesteps, you are doing it wrong.
 * Use this class instead.
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Create sampler with model
 * DiffusionSampler sampler = new DiffusionSampler(
 *     diffusionModel,
 *     new PingPongSamplingStrategy(),
 *     numSteps,
 *     latentShape
 * );
 *
 * // Sample from noise with conditioning
 * PackedCollection latent = sampler.sample(seed, crossAttnCond, globalCond);
 *
 * // Sample from existing latent (img2img style)
 * PackedCollection latent = sampler.sampleFrom(startLatent, strength, seed, crossAttnCond, globalCond);
 * }</pre>
 *
 * @see SamplingStrategy
 * @see org.almostrealism.ml.audio.PingPongSamplingStrategy
 * @see DDIMSamplingStrategy
 * @see DiffusionModel
 * @author Michael Murray
 */
public class DiffusionSampler implements CodeFeatures {

	/** Diffusion model used to compute noise predictions during the sampling loop. */
	private final DiffusionModel model;

	/** Sampling strategy (e.g., DDIM or ping-pong) that determines each denoising step. */
	private final SamplingStrategy strategy;

	/** Total number of diffusion training timesteps the scheduler was trained with. */
	private final int numSteps;

	/** Shape of the latent tensor that is iteratively denoised. */
	private final TraversalPolicy latentShape;

	/** Number of inference steps to actually run (may be less than {@link #numSteps}). */
	private int numInferenceSteps;

	/** Optional callback invoked with progress fraction (0.0–1.0) after each step. */
	private DoubleConsumer progressCallback;

	/** Whether to log per-step progress and NaN diagnostics. */
	private boolean verbose = true;

	/** Classifier-free guidance applied to every model prediction; null when disabled. */
	private ClassifierFreeGuidance guidance;

	/** Cross-attention conditioning for the unconditional prediction used by guidance. */
	private PackedCollection negativeCrossAttnCond;

	/** Global conditioning for the unconditional prediction used by guidance. */
	private PackedCollection negativeGlobalCond;

	/**
	 * Creates a diffusion sampler.
	 *
	 * @param model The diffusion model
	 * @param strategy Sampling strategy (DDIM, ping-pong, etc.)
	 * @param numSteps Total number of diffusion steps
	 * @param latentShape Shape of the latent tensor
	 */
	public DiffusionSampler(DiffusionModel model, SamplingStrategy strategy,
							int numSteps, TraversalPolicy latentShape) {
		this.model = model;
		this.strategy = strategy;
		this.numSteps = numSteps;
		this.latentShape = latentShape;
		this.numInferenceSteps = numSteps;
	}

	/**
	 * Sets the number of inference steps.
	 *
	 * @param steps Number of steps (fewer = faster, more = higher quality)
	 * @return This sampler for chaining
	 */
	public DiffusionSampler setNumInferenceSteps(int steps) {
		this.numInferenceSteps = steps;
		return this;
	}

	/**
	 * Sets a progress callback that receives values from 0.0 to 1.0.
	 *
	 * @param callback Progress callback
	 * @return This sampler for chaining
	 */
	public DiffusionSampler setProgressCallback(DoubleConsumer callback) {
		this.progressCallback = callback;
		return this;
	}

	/**
	 * Sets verbose logging.
	 *
	 * @param verbose Whether to log progress
	 * @return This sampler for chaining
	 */
	public DiffusionSampler setVerbose(boolean verbose) {
		this.verbose = verbose;
		return this;
	}

	/**
	 * Enables classifier-free guidance. Every sampling step then runs the model twice, once
	 * with the conditioning passed to {@link #sample} or {@link #sampleFrom} and once with the
	 * negative conditioning given here, and combines the two predictions with the guidance.
	 *
	 * <p>The negative conditioning is whatever the conditioner produces for the negative (or
	 * empty) prompt; it is not a zero tensor. Either negative input may be null when the model
	 * does not take that input.</p>
	 *
	 * @param guidance the guidance to apply, or null to disable guidance
	 * @param negativeCrossAttnCond cross-attention conditioning for the unconditional prediction
	 * @param negativeGlobalCond global conditioning for the unconditional prediction
	 * @return This sampler for chaining
	 */
	public DiffusionSampler setGuidance(ClassifierFreeGuidance guidance,
										PackedCollection negativeCrossAttnCond,
										PackedCollection negativeGlobalCond) {
		this.guidance = guidance;
		this.negativeCrossAttnCond = negativeCrossAttnCond;
		this.negativeGlobalCond = negativeGlobalCond;
		return this;
	}

	/**
	 * Returns the number of inference steps.
	 *
	 * @return Number of inference steps
	 */
	public int getNumInferenceSteps() {
		return numInferenceSteps;
	}

	/**
	 * Samples a latent from pure noise.
	 *
	 * @param seed Random seed
	 * @param crossAttnCond Cross-attention conditioning (e.g., text embeddings)
	 * @param globalCond Global conditioning (e.g., timing, style)
	 * @return Generated latent
	 */
	public PackedCollection sample(long seed, PackedCollection crossAttnCond,
								   PackedCollection globalCond) {
		Random random = new Random(seed);
		PackedCollection x = realize(strategy.sampleInitialNoise(latentShape.extent(), random));

		double[] timesteps = strategy.getTimesteps(numSteps, numInferenceSteps, latentSequenceLength());
		return runSchedule(x, timesteps, 0, random, crossAttnCond, globalCond);
	}

	/**
	 * Samples a latent from pure noise with a time per chunk of the latent: the chunk-wise
	 * schedule of autoregressive diffusion, in which consecutive chunks of a sequence are
	 * denoised concurrently at different noise levels.
	 *
	 * <p>The latent's sequence axis (its final axis) is cut into {@code chunks} equal chunks.
	 * {@code chunkTimes} has the shape {@code (steps + 1, chunks)}: row {@code s} holds the time
	 * of each chunk at step boundary {@code s}, and step {@code s} takes chunk {@code c} from
	 * {@code chunkTimes[s, c]} to {@code chunkTimes[s + 1, c]}. A chunk whose time does not change
	 * over a step (one that has not yet entered the window, or one already finished) is left
	 * unchanged by a deterministic strategy, so a staggered window of chunks is expressed by the
	 * times alone. The model receives a {@code (batch, chunks)} time tensor holding every chunk's
	 * time, and each step is made through {@link SamplingStrategy#step(CollectionProducer,
	 * CollectionProducer, CollectionProducer, CollectionProducer, CollectionProducer)}, with every
	 * element of the latent given the time of its chunk.</p>
	 *
	 * <p>This generalizes {@link #sample}, which is this computation for one chunk whose times are
	 * those of the strategy's scalar schedule. The times stay on the device throughout: each step
	 * reads its two rows of {@code chunkTimes} there. Classifier-free guidance that
	 * {@link ClassifierFreeGuidance#requiresUniformNoiseLevel() needs one noise level} for the whole
	 * latent cannot be combined with more than one chunk; plain guidance can.</p>
	 *
	 * @param seed Random seed
	 * @param chunkTimes The time of every chunk at every step boundary, {@code (steps + 1, chunks)}
	 * @param crossAttnCond Cross-attention conditioning (e.g., text embeddings)
	 * @param globalCond Global conditioning (e.g., timing, style)
	 * @return Generated latent
	 * @throws IllegalArgumentException if {@code chunkTimes} is not two-dimensional with at least
	 *         two rows, or its chunk count does not divide the latent's sequence length
	 * @throws IllegalStateException if there is more than one chunk and the guidance needs one noise
	 *         level for the whole latent
	 */
	public PackedCollection sampleChunked(long seed, PackedCollection chunkTimes,
										  PackedCollection crossAttnCond, PackedCollection globalCond) {
		TraversalPolicy timesShape = chunkTimes.getShape();
		if (timesShape.getDimensions() != 2 || timesShape.length(0) < 2
				|| latentSequenceLength() % timesShape.length(1) != 0) {
			throw new IllegalArgumentException("Chunk times of shape " + timesShape + " need (steps + 1, chunks) "
					+ "with at least one step and a chunk count dividing the latent sequence length "
					+ latentSequenceLength());
		}

		int steps = timesShape.length(0) - 1;
		int chunks = timesShape.length(1);

		if (chunks > 1 && guidance != null && guidance.requiresUniformNoiseLevel()) {
			throw new IllegalStateException("Projected guidance needs one time for the whole latent");
		}

		Random random = new Random(seed);
		PackedCollection x = realize(strategy.sampleInitialNoise(latentShape.extent(), random));
		return runSamplingLoop(x, cp(chunkTimes), step -> strategy.usesNoise(), 0, steps,
				random, crossAttnCond, globalCond);
	}

	/**
	 * Samples starting from a given latent at the top of the schedule rather than from fresh noise:
	 * the whole schedule runs, exactly as {@link #sample(long, PackedCollection, PackedCollection)}
	 * runs it, over {@code start} in place of the strategy's initial noise. This is how a sample is
	 * conditioned on known parts of the result, such as the prompt tokens of a sequence whose other
	 * positions are masked.
	 *
	 * @param start The latent to start from, which is copied and not modified
	 * @param seed Random seed
	 * @param crossAttnCond Cross-attention conditioning (e.g., text embeddings)
	 * @param globalCond Global conditioning (e.g., timing, style)
	 * @return Generated latent
	 * @throws IllegalArgumentException if {@code start} does not have the latent shape
	 */
	public PackedCollection sample(PackedCollection start, long seed, PackedCollection crossAttnCond,
								   PackedCollection globalCond) {
		requireLatentShape(start, "Start latent");
		double[] timesteps = strategy.getTimesteps(numSteps, numInferenceSteps, latentSequenceLength());
		return runSchedule(start.clone(), timesteps, 0, new Random(seed), crossAttnCond, globalCond);
	}

	/**
	 * Rejects a latent of any shape other than {@link #latentShape} rather than silently reshaping
	 * it: a mismatch means the caller produced the wrong tensor and must be corrected at the source.
	 *
	 * @param latent the latent supplied by the caller
	 * @param name   what the latent is, for the message
	 * @throws IllegalArgumentException if the shapes differ
	 */
	private void requireLatentShape(PackedCollection latent, String name) {
		if (!latent.getShape().equalsIgnoreAxis(latentShape)) {
			throw new IllegalArgumentException(name + " shape " + latent.getShape() +
					" does not match the expected latent shape " + latentShape);
		}
	}

	/**
	 * Samples starting from an existing latent (img2img style).
	 *
	 * @param startLatent The starting latent
	 * @param strength Strength parameter (0 = keep original, 1 = full generation)
	 * @param seed Random seed
	 * @param crossAttnCond Cross-attention conditioning (e.g., text embeddings)
	 * @param globalCond Global conditioning (e.g., timing, style)
	 * @return Generated latent
	 * @throws IllegalArgumentException if the start latent is not in the sampler's latent shape
	 *         (the model's latent input shape)
	 */
	public PackedCollection sampleFrom(PackedCollection startLatent, double strength,
									   long seed, PackedCollection crossAttnCond,
									   PackedCollection globalCond) {
		if (!(strength >= 0.0 && strength <= 1.0)) {
			throw new IllegalArgumentException("Strength must be between 0.0 and 1.0");
		}

		requireLatentShape(startLatent, "Start latent");

		// Special case: strength = 0.0 means no diffusion
		if (strength == 0.0) {
			if (verbose) log("Strength is 0.0 - returning input latent directly");
			return startLatent;
		}

		Random random = new Random(seed);
		double[] timesteps = strategy.getTimesteps(numSteps, numInferenceSteps, latentSequenceLength());

		// Calculate start step based on strength
		int startStep = (int) ((1.0 - strength) * numInferenceSteps);
		if (startStep >= numInferenceSteps) startStep = numInferenceSteps - 1;

		// Add noise to start latent at the target timestep
		double startT = timesteps[startStep];
		PackedCollection noise = realize(strategy.sampleNoise(startLatent.getShape().extent(), random));
		// A strategy may return the noise itself at a time where the start latent has no weight;
		// it then becomes the loop's latent and must not be released here.
		PackedCollection x = null;
		try (PackedCollection t = PackedCollection.of(startT)) {
			x = strategy.addNoise(cp(startLatent), cp(t), cp(noise)).evaluate();
		} finally {
			if (x == null || x.getRootDelegate() != noise.getRootDelegate()) noise.destroy();
		}

		if (verbose) {
			log("Starting diffusion from step " + startStep + "/" + numInferenceSteps +
					" (t=" + String.format("%.4f", startT) + ", strength=" + strength + ")");
		}

		// Advance random state to match what would have happened if we started from beginning
		advanceRandomState(random, timesteps, startStep);

		return runSchedule(x, timesteps, startStep, random, crossAttnCond, globalCond);
	}

	/**
	 * Runs the loop over the strategy's own schedule: one chunk, whose times are the schedule's.
	 *
	 * <p>The times of this schedule are known here, so a step draws noise only when the strategy
	 * consumes it at that step's target time ({@link SamplingStrategy#usesNoise(double)}).</p>
	 *
	 * @param x the latent to start from, which is released once superseded
	 * @param timesteps the strategy's schedule, one time per step boundary
	 * @param startStep the first step
	 * @param random the source of the noise of each step
	 * @param crossAttnCond cross-attention conditioning
	 * @param globalCond global conditioning
	 * @return the denoised latent
	 */
	private PackedCollection runSchedule(PackedCollection x, double[] timesteps, int startStep, Random random,
										 PackedCollection crossAttnCond, PackedCollection globalCond) {
		return runSamplingLoop(x, c(shape(timesteps.length, 1), timesteps),
				step -> strategy.usesNoise(timesteps[step + 1]), startStep, numInferenceSteps,
				random, crossAttnCond, globalCond);
	}

	/**
	 * The core sampling loop. This is THE loop - no other class should have one.
	 *
	 * <p>Noise is sampled on CPU (inherently CPU-bound), but all math operations
	 * use the Producer pattern and are evaluated on GPU.</p>
	 *
	 * <p>The latent is a sequence of {@code chunks} equal chunks, each with its own time;
	 * {@link #sample} and {@link #sampleFrom} are runs of a single chunk. The times of a step's
	 * two boundaries are rows of the schedule, selected on the device by the boundary's index,
	 * which is the loop's state.</p>
	 *
	 * <p>The caller decides which steps draw noise. The target times of a chunk schedule are on the
	 * device and may differ between chunks, so there every step of a strategy that uses noise draws
	 * it, and the step itself ignores the noise of an element that needs none.</p>
	 *
	 * <p>The model prediction enters the step as a producer: under classifier-free guidance the
	 * combination of the two predictions is composed into the step's computation rather than
	 * realized ahead of it.</p>
	 *
	 * <p>The timestep is supplied in the model's declared {@code (batchSize, chunks)} shape
	 * rather than as a bare 1-D tensor, so the model receives exactly the rank it was
	 * compiled for. The whole batch advances through the schedule together, so every batch
	 * element of that tensor carries the current times.</p>
	 *
	 * <p>Every step allocates fresh native buffers for the noise sample and the denoised
	 * latent, and a copy of the conditional prediction whenever guidance is active (the model
	 * may hand back the same output buffer on every call, so the conditional prediction is
	 * copied before the unconditional pass overwrites it; that output buffer itself must not be
	 * released here). Each is destroyed once superseded by the next step's result, and the
	 * boundary indices are destroyed when the loop exits, so a generator that calls this repeatedly
	 * does not accumulate native allocations beyond the latent it ultimately returns. A step's
	 * noise and conditional copy are also tracked outside the loop body so that an exception
	 * from the model, the NaN checks, {@link SamplingStrategy#step}, or the progress callback
	 * still releases them (and the latent then in flight) on the way out, rather than only on
	 * the normal path.</p>
	 *
	 * @param x the latent to start from, which is released once superseded
	 * @param schedule the time of every chunk at every step boundary, {@code (boundaries, chunks)}
	 * @param noisy whether the step of a given index is given noise
	 * @param startStep the first step; step {@code s} goes from boundary {@code s} to {@code s + 1}
	 * @param endStep the step boundary at which the run ends
	 * @param random the source of the noise of each step
	 * @param crossAttnCond cross-attention conditioning
	 * @param globalCond global conditioning
	 * @return the denoised latent
	 */
	private PackedCollection runSamplingLoop(PackedCollection x, CollectionProducer schedule,
											 IntPredicate noisy, int startStep, int endStep,
											 Random random, PackedCollection crossAttnCond,
											 PackedCollection globalCond) {
		int[] shapeArray = latentShape.extent();
		int batch = latentShape.length(0);
		int chunks = shape(schedule).length(1);

		if (verbose) {
			log("Starting sampling with " + (endStep - startStep) + " steps");
		}

		long modelTotal = 0;
		long samplingTotal = 0;

		PackedCollection tTensor = new PackedCollection(batch, chunks);
		PackedCollection currentBoundary = new PackedCollection(1);
		PackedCollection nextBoundary = new PackedCollection(1);
		CollectionProducer currentTimes = rows(shape(chunks), schedule, cp(currentBoundary));
		CollectionProducer nextTimes = rows(shape(chunks), schedule, cp(nextBoundary));
		int totalSteps = endStep - startStep;
		boolean guided = guidance != null && guidance.isActive();

		PackedCollection currentNoise = null;
		PackedCollection conditional = null;
		boolean completed = false;

		try {
			for (int step = startStep; step < endStep; step++) {
				currentBoundary.fill(step);
				nextBoundary.fill(step + 1);
				repeat(batch, currentTimes).reshape(tTensor.getShape()).into(tTensor).evaluate();

				long start = System.currentTimeMillis();
				PackedCollection output = model.forward(x, tTensor, crossAttnCond, globalCond);
				checkNan(x, "input at step " + step);
				checkNan(output, "output at step " + step);

				CollectionProducer prediction = cp(output);
				if (guided) {
					conditional = output.clone();
					PackedCollection unconditional =
							model.forward(x, tTensor, negativeCrossAttnCond, negativeGlobalCond);
					checkNan(unconditional, "unconditional output at step " + step);
					CollectionProducer denoised = strategy.cleanSample(cp(x), cp(conditional),
							elementTimes(currentTimes, chunks));
					prediction = guidance.guide(denoised, cp(conditional), cp(unconditional));
				}
				modelTotal += System.currentTimeMillis() - start;

				PackedCollection noise = noisy.test(step) ? realize(strategy.sampleNoise(shapeArray, random)) : null;
				currentNoise = noise;

				start = System.currentTimeMillis();
				PackedCollection next = strategy.step(cp(x), prediction,
						elementTimes(currentTimes, chunks), elementTimes(nextTimes, chunks),
						noise == null ? null : cp(noise)).evaluate();
				samplingTotal += System.currentTimeMillis() - start;

				x.destroy();
				if (noise != null) noise.destroy();
				currentNoise = null;
				if (conditional != null) conditional.destroy();
				conditional = null;
				x = next;

				checkNan(x, "result at step " + step);

				if (progressCallback != null) {
					progressCallback.accept((double) (step - startStep + 1) / totalSteps);
				}

				if (verbose && (step - startStep + 1) % 10 == 0) {
					log(String.format("Step %d/%d", step - startStep + 1, totalSteps));
				}
			}

			completed = true;
		} finally {
			tTensor.destroy();
			currentBoundary.destroy();
			nextBoundary.destroy();
			if (currentNoise != null) currentNoise.destroy();
			if (conditional != null) conditional.destroy();
			if (!completed) x.destroy();
		}

		if (verbose) {
			log("Sampling completed - " + samplingTotal + "ms sampling, " + modelTotal + "ms model");
		}

		return x;
	}

	/**
	 * The time of each element of the latent, given the time of each chunk of it: every element of
	 * chunk {@code c} of the sequence axis (the final axis) takes the time of that chunk.
	 *
	 * @param chunkTimes the time of each chunk
	 * @param chunks the number of chunks
	 * @return a producer of the element times, in the latent's shape
	 */
	private CollectionProducer elementTimes(CollectionProducer chunkTimes, int chunks) {
		int sequence = latentSequenceLength();
		CollectionProducer positionTimes = chunkTimes.reshape(shape(chunks, 1))
				.repeat(1, sequence / chunks).reshape(shape(sequence));
		return broadcast(latentShape, latentShape.getDimensions() - 1,
				positionTimes.repeat(0, latentShape.length(0)));
	}

	/**
	 * The sequence length of the sampler's latent, used to drive length-adaptive schedules.
	 *
	 * <p>The latent is channels-first, so its sequence length is the final axis.</p>
	 *
	 * @return the latent sequence length
	 */
	private int latentSequenceLength() {
		return latentShape.length(latentShape.getDimensions() - 1);
	}

	/**
	 * Realizes a sample the strategy drew ({@link SamplingStrategy#sampleInitialNoise} or
	 * {@link SamplingStrategy#sampleNoise}) at the step or run boundary that consumes it, and then
	 * destroys the producer, releasing whatever native state its generator holds (the seed and
	 * counter of a counter-based generator).
	 *
	 * <p>Destroying the producer never releases the realized values: a host-drawn generator owns
	 * no fields that {@code destroy()} releases, and returns its held values, which the caller now
	 * owns and destroys; a counter-based generator evaluates into a fresh destination.</p>
	 *
	 * @param drawn the producer of the sample, whose values were drawn when it was created
	 * @return the sample, owned by the caller
	 */
	private static PackedCollection realize(CollectionProducer drawn) {
		try {
			return drawn.evaluate();
		} finally {
			drawn.destroy();
		}
	}

	/**
	 * Advances the random state to simulate having run earlier steps, by creating and discarding the
	 * noise producer each of them would have created, so that it matches whatever form of noise the
	 * strategy samples. A noise producer draws its values when it is created
	 * ({@link SamplingStrategy#sampleNoise}), so nothing is evaluated; each producer is destroyed at
	 * once, releasing whatever native state its generator holds. As in {@link #runSchedule}, a
	 * step draws only when the strategy consumes noise at its target time. This ensures
	 * reproducibility when starting from a non-zero step.
	 *
	 * @param random the source of the noise of each step
	 * @param timesteps the strategy's schedule, one time per step boundary
	 * @param startStep the first step that is run
	 */
	private void advanceRandomState(Random random, double[] timesteps, int startStep) {
		int[] shapeArray = latentShape.extent();
		for (int i = 0; i < startStep; i++) {
			if (strategy.usesNoise(timesteps[i + 1])) strategy.sampleNoise(shapeArray, random).destroy();
		}
	}

	/**
	 * Checks the given collection for NaN values and logs a warning if any are found.
	 * Only active when {@link #verbose} is {@code true}.
	 *
	 * @param x       Collection to check
	 * @param context Human-readable description for the warning message
	 */
	private void checkNan(PackedCollection x, String context) {
		if (verbose) {
			long nanCount = x.count(Double::isNaN);
			if (nanCount > 0) {
				warn(nanCount + " NaN values detected at " + context);
			}
		}
	}
}
