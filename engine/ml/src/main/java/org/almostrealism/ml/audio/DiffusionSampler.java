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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.ConsoleFeatures;

import java.util.Random;
import java.util.function.DoubleConsumer;

/**
 * Diffusion sampler that owns the sampling (inference) loop.
 *
 * <p>This class is the single authoritative implementation of the diffusion
 * sampling loop. All audio generators should delegate to this class rather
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
 * @see PingPongSamplingStrategy
 * @see DDIMSamplingStrategy
 * @see DiffusionModel
 * @author Michael Murray
 */
public class DiffusionSampler implements ConsoleFeatures {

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
	 * Enables classifier-free guidance. Every sampling step then makes two predictions, one
	 * with the conditioning passed to {@link #sample} or {@link #sampleFrom} and one with the
	 * negative conditioning given here, and combines the two with the guidance.
	 *
	 * <p>A model that {@linkplain DiffusionModel#supportsBatchSize accepts} twice the batch size of
	 * the latent is run once per step, over a batch holding the conditional entries followed by the
	 * unconditional ones. Each negative input must then have the shape of the input it replaces,
	 * with the latent's batch size as its first axis. Any other model is run twice per step.</p>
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
		int[] shapeArray = latentShape.extent();
		PackedCollection x = strategy.sampleInitialNoise(shapeArray, random);

		return runSamplingLoop(x, 0, random, crossAttnCond, globalCond);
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
		return runSamplingLoop(start.clone(), 0, new Random(seed), crossAttnCond, globalCond);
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
		PackedCollection noise = sampleNoise(startLatent.getShape().extent(), random);
		// At the top of the schedule (t = 1) the start latent's coefficient is zero and the noise's
		// is one, so the computation can simplify to the noise itself and evaluate to that very
		// collection; it then becomes the loop's latent and must not be released here.
		PackedCollection x = null;
		try {
			x = strategy.addNoise(startLatent, startT, noise).evaluate();
		} finally {
			if (x == null || x.getRootDelegate() != noise.getRootDelegate()) noise.destroy();
		}

		if (verbose) {
			log("Starting diffusion from step " + startStep + "/" + numInferenceSteps +
					" (t=" + String.format("%.4f", startT) + ", strength=" + strength + ")");
		}

		// Advance random state to match what would have happened if we started from beginning
		advanceRandomState(random, startStep);

		return runSamplingLoop(x, startStep, random, crossAttnCond, globalCond);
	}

	/**
	 * The core sampling loop. This is THE loop - no other class should have one.
	 *
	 * <p>Noise is sampled on CPU (inherently CPU-bound), but all math operations
	 * use the Producer pattern and are evaluated on GPU.</p>
	 *
	 * <p>The timestep is supplied in the model's declared {@code (batchSize, 1)} shape
	 * rather than as a bare 1-D tensor, so the model receives exactly the rank it was
	 * compiled for. The embedding reads one timestep per batch element, and the whole
	 * batch advances through the schedule together, so every element of that tensor
	 * carries the current step — writing only the first would leave the rest of the
	 * batch denoising at a timestep of zero.</p>
	 *
	 * <p>Every step allocates fresh native buffers for the noise sample and the denoised
	 * latent, and {@link #predict} allocates a fresh guided prediction whenever guidance
	 * is active (the unguided model prediction is the model's own reused output buffer
	 * and must not be released here). Each is destroyed once superseded by the next
	 * step's result, and the timestep tensor is destroyed when the loop exits, so a
	 * generator that calls this repeatedly does not accumulate native allocations beyond
	 * the latent it ultimately returns. A step's noise and guided prediction are also
	 * tracked outside the loop body so that an exception from {@link #predict}, the NaN
	 * checks, {@link SamplingStrategy#step}, or the progress callback still releases
	 * them (and the latent then in flight) on the way out, rather than only on the
	 * normal path.</p>
	 *
	 * <p>When both guided predictions are made in one batch, the conditioning they share across
	 * every step is joined once, ahead of the first.</p>
	 */
	private PackedCollection runSamplingLoop(PackedCollection x, int startStep,
											 Random random, PackedCollection crossAttnCond,
											 PackedCollection globalCond) {
		double[] timesteps = strategy.getTimesteps(numSteps, numInferenceSteps, latentSequenceLength());
		int[] shapeArray = latentShape.extent();

		if (verbose) {
			log("Starting sampling with " + (numInferenceSteps - startStep) + " steps");
		}

		long modelTotal = 0;
		long samplingTotal = 0;

		int totalSteps = numInferenceSteps - startStep;
		boolean guided = guidance != null && guidance.isActive();
		int guidedBatch = 2 * latentShape.length(0);
		boolean batched = guided && model.supportsBatchSize(guidedBatch);
		PackedCollection tTensor = new PackedCollection(
				new TraversalPolicy(batched ? guidedBatch : latentShape.length(0), 1));

		PackedCollection crossAttn = null;
		PackedCollection global = null;
		PackedCollection currentNoise = null;
		PackedCollection currentModelOutput = null;
		boolean completed = false;

		try {
			crossAttn = batched ? joinBatches("cross-attention conditioning",
					crossAttnCond, negativeCrossAttnCond) : crossAttnCond;
			global = batched ? joinBatches("global conditioning", globalCond, negativeGlobalCond) : globalCond;

			for (int step = startStep; step < numInferenceSteps; step++) {
				double t = timesteps[step];
				double tPrev = timesteps[step + 1];

				tTensor.fill(t);

				long start = System.currentTimeMillis();
				PackedCollection modelOutput = predict(x, tTensor, t, crossAttn, global, batched);
				currentModelOutput = guided ? modelOutput : null;
				modelTotal += System.currentTimeMillis() - start;

				checkNan(x, "input at step " + step);
				checkNan(modelOutput, "output at step " + step);

				PackedCollection noise = (tPrev > 0) ? sampleNoise(shapeArray, random) : null;
				currentNoise = noise;

				start = System.currentTimeMillis();
				PackedCollection next = strategy.step(x, modelOutput, t, tPrev, noise).evaluate();
				samplingTotal += System.currentTimeMillis() - start;

				x.destroy();
				if (noise != null) noise.destroy();
				currentNoise = null;
				if (guided) modelOutput.destroy();
				currentModelOutput = null;
				x = next;

				checkNan(x, "result at step " + step);

				if (progressCallback != null) {
					progressCallback.accept((double) (step - startStep + 1) / totalSteps);
				}

				if (verbose && (step - startStep + 1) % 10 == 0) {
					log(String.format("Step %d/%d (t=%.4f)", step - startStep + 1, totalSteps, t));
				}
			}

			completed = true;
		} finally {
			tTensor.destroy();
			if (batched && crossAttn != null) crossAttn.destroy();
			if (batched && global != null) global.destroy();
			if (currentNoise != null) currentNoise.destroy();
			if (currentModelOutput != null) currentModelOutput.destroy();
			if (!completed) x.destroy();
		}

		if (verbose) {
			log("Sampling completed - " + samplingTotal + "ms sampling, " + modelTotal + "ms model");
		}

		return x;
	}

	/**
	 * Makes the prediction of one step, applying classifier-free guidance when it is enabled.
	 *
	 * <p>Guidance combines a conditional and an unconditional prediction. They come from a single
	 * call to the model over a batch holding the conditional entries followed by the unconditional
	 * ones, or from two calls. The model may hand back the same output buffer on every call, so with
	 * two calls the conditional prediction is copied before the second overwrites it. The guided
	 * prediction is evaluated here because the sampling step consumes it as data.</p>
	 *
	 * @param x the current noisy latent
	 * @param tTensor the timestep tensor supplied to the model, with an entry for each of its batch
	 * @param t the timestep value (the noise level of {@code x})
	 * @param crossAttn cross-attention conditioning, already joined with its negative if batched
	 * @param global global conditioning, already joined with its negative if batched
	 * @param batched whether one call to the model makes both predictions
	 * @return the prediction for this step, which the caller owns only if guidance is active
	 */
	private PackedCollection predict(PackedCollection x, PackedCollection tTensor, double t,
									 PackedCollection crossAttn, PackedCollection global, boolean batched) {
		PackedCollection latents = batched ? joinBatches("latent", x, x) : x;
		PackedCollection copy = null;

		try {
			PackedCollection output = model.forward(latents, tTensor, crossAttn, global);
			if (guidance == null || !guidance.isActive()) return output;

			PackedCollection conditional;
			PackedCollection unconditional;
			if (batched) {
				if (output.getMemLength() != 2L * latentShape.getTotalSize()) {
					throw new IllegalArgumentException("The model returned " + output.getShape() +
							" for two batches of " + latentShape);
				}

				conditional = output.get(0, latentShape);
				unconditional = output.get(1, latentShape);
			} else {
				copy = output.clone();
				conditional = copy;
				unconditional = model.forward(x, tTensor, negativeCrossAttnCond, negativeGlobalCond);
			}

			return guidance.guide(x, t, conditional, unconditional).evaluate();
		} finally {
			if (batched) latents.destroy();
			if (copy != null) copy.destroy();
		}
	}

	/**
	 * Copies the conditional and the unconditional value of one model input into a single batch.
	 *
	 * @param name what the input is, for the failure message
	 * @param conditional the value for the conditional prediction, or null if the model takes none
	 * @param unconditional the value for the unconditional prediction, or null if the model takes none
	 * @return a new collection holding both, or null when both are null
	 * @throws IllegalArgumentException if only one is given, their shapes differ, or their first
	 *                                  axis is not the latent's batch
	 */
	private PackedCollection joinBatches(String name, PackedCollection conditional,
										 PackedCollection unconditional) {
		if (conditional == null && unconditional == null) return null;

		if (conditional == null || unconditional == null) {
			throw new IllegalArgumentException("The " + name + " is given for only one of the two " +
					"predictions; a model that makes both in one batch needs it for both");
		}

		TraversalPolicy shape = conditional.getShape();
		if (!shape.equalsIgnoreAxis(unconditional.getShape()) || shape.length(0) != latentShape.length(0)) {
			throw new IllegalArgumentException("The " + name + " of shape " + shape + " and its negative of shape " +
					unconditional.getShape() + " cannot form one batch; both need the same shape, starting with " +
					"the latent's batch size of " + latentShape.length(0));
		}

		PackedCollection joined = new PackedCollection(
				shape.traverse(0).replaceDimension(0, 2L * shape.length(0)));
		joined.setFrom(0, conditional);
		joined.setFrom(conditional.getMemLength(), unconditional);
		return joined;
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
	 * Samples the noise of one step, in the form the strategy's step consumes. This is inherently
	 * CPU-bound due to random number generation.
	 */
	private PackedCollection sampleNoise(int[] shape, Random random) {
		return strategy.sampleNoise(shape, random);
	}

	/**
	 * Advances the random state to simulate having run earlier steps, by drawing and discarding the
	 * noise each of them would have drawn, so that it matches whatever form of noise the strategy
	 * samples. This ensures reproducibility when starting from a non-zero step.
	 */
	private void advanceRandomState(Random random, int startStep) {
		int[] shapeArray = latentShape.extent();
		for (int i = 0; i < startStep; i++) {
			sampleNoise(shapeArray, random).destroy();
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
