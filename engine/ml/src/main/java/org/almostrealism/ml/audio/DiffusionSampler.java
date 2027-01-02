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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.function.DoubleConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;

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
public class DiffusionSampler implements CollectionFeatures, ConsoleFeatures {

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

	/** Guidance applied to every model prediction; null when disabled. */
	private DiffusionGuidance guidance;

	/** Cross-attention conditioning that stands for its absence in guided predictions. */
	private PackedCollection nullCrossAttnCond;

	/** Global conditioning that stands for its absence in guided predictions. */
	private PackedCollection nullGlobalCond;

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
	 * Enables guidance. Every sampling step then runs the model once for each conditioning the
	 * guidance {@link DiffusionGuidance#getConditionings() declares}, replacing the conditioning
	 * passed to {@link #sample} or {@link #sampleFrom} with the null conditioning given here where
	 * the declaration says so, and combines the predictions with the guidance.
	 * {@link ClassifierFreeGuidance} makes two passes (its null conditioning is the negative
	 * prompt) and {@link DualClassifierFreeGuidance} four.
	 *
	 * <p>A model that {@linkplain DiffusionModel#supportsBatchSize accepts} the latent's batch size
	 * times the number of declared conditionings is run once per step, over a batch holding the
	 * entries of each conditioning in the declared order. Each null input must then have the shape
	 * of the input it replaces, with the latent's batch size as its first axis. Any other model is
	 * run once per conditioning.</p>
	 *
	 * <p>Each null conditioning is whatever the model was trained to see when that condition is
	 * absent (the encoding of a negative, empty or placeholder prompt); it is not a zero tensor.
	 * Either may be null when the model does not take that input. Sampling with active guidance
	 * rejects an input that is given for only some of the declared conditionings.</p>
	 *
	 * @param guidance          the guidance to apply, or null to disable guidance
	 * @param nullCrossAttnCond the cross-attention conditioning that stands for its absence
	 * @param nullGlobalCond    the global conditioning that stands for its absence
	 * @return This sampler for chaining
	 */
	public DiffusionSampler setGuidance(DiffusionGuidance guidance,
										PackedCollection nullCrossAttnCond,
										PackedCollection nullGlobalCond) {
		this.guidance = guidance;
		this.nullCrossAttnCond = nullCrossAttnCond;
		this.nullGlobalCond = nullGlobalCond;
		return this;
	}

	/**
	 * Whether every prediction is a guided combination of several model predictions, which the
	 * sampler allocates and releases, rather than the model's own output buffer.
	 *
	 * @return whether guidance is enabled and changes the prediction
	 */
	private boolean isGuided() {
		return guidance != null && guidance.isActive();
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
	 * <p>When the guided predictions are made in one batch, the conditioning they share across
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
		boolean guided = isGuided();
		int passes = guided ? guidance.getConditionings().size() : 1;
		boolean batched = passes > 1 && model.supportsBatchSize(passes * latentShape.length(0));
		PackedCollection tTensor = new PackedCollection(
				new TraversalPolicy((batched ? passes : 1) * latentShape.length(0), 1));

		PackedCollection joinedCrossAttn = null;
		PackedCollection joinedGlobal = null;
		PackedCollection currentNoise = null;
		PackedCollection currentModelOutput = null;
		boolean completed = false;

		try {
			List<PackedCollection> crossAttn = guided ? conditioningValues("cross-attention conditioning",
					c -> c.crossAttn(crossAttnCond, nullCrossAttnCond)) : Collections.singletonList(crossAttnCond);
			List<PackedCollection> global = guided ? conditioningValues("global conditioning",
					c -> c.global(globalCond, nullGlobalCond)) : Collections.singletonList(globalCond);

			if (batched) {
				joinedCrossAttn = joinBatches("cross-attention conditioning", crossAttn);
				joinedGlobal = joinBatches("global conditioning", global);
				crossAttn = Collections.singletonList(joinedCrossAttn);
				global = Collections.singletonList(joinedGlobal);
			}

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
			if (joinedCrossAttn != null) joinedCrossAttn.destroy();
			if (joinedGlobal != null) joinedGlobal.destroy();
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
	 * Makes the prediction of one step, applying guidance when it is enabled.
	 *
	 * <p>Guidance combines one prediction per declared conditioning. They come from a single call
	 * to the model over a batch holding the entries of each conditioning in the declared order, or
	 * from one call per conditioning. The model may hand back the same output buffer on every call,
	 * so with separate calls every prediction but the last is copied before the next pass
	 * overwrites it. The guided prediction is evaluated here because the sampling step consumes it
	 * as data.</p>
	 *
	 * @param x the current noisy latent
	 * @param tTensor the timestep tensor supplied to the model, with an entry for each of its batch
	 * @param t the timestep value (the noise level of {@code x})
	 * @param crossAttn the cross-attention conditioning of each call to the model, in order: one
	 *                  value per prediction, or the single value they are joined into if batched
	 * @param global the global conditioning of each call to the model, in the same form
	 * @param batched whether one call to the model makes every prediction
	 * @return the prediction for this step, which the caller owns only if guidance is active
	 */
	private PackedCollection predict(PackedCollection x, PackedCollection tTensor, double t,
									 List<PackedCollection> crossAttn, List<PackedCollection> global,
									 boolean batched) {
		if (!isGuided()) {
			return model.forward(x, tTensor, crossAttn.get(0), global.get(0));
		}

		int count = guidance.getConditionings().size();
		List<PackedCollection> predictions = new ArrayList<>();
		List<PackedCollection> copies = new ArrayList<>();
		PackedCollection latents = null;

		try {
			if (batched) {
				latents = joinBatches("latent", Collections.nCopies(count, x));
				PackedCollection output = model.forward(latents, tTensor, crossAttn.get(0), global.get(0));
				if (output.getMemLength() != (long) count * latentShape.getTotalSize()) {
					throw new IllegalArgumentException("The model returned " + output.getShape() + " for " +
							count + " batches of " + latentShape);
				}

				for (int i = 0; i < count; i++) {
					predictions.add(output.get(i, latentShape));
				}
			} else {
				for (int i = 0; i < count; i++) {
					PackedCollection output = model.forward(x, tTensor, crossAttn.get(i), global.get(i));
					if (i < count - 1) {
						output = output.clone();
						copies.add(output);
					}

					predictions.add(output);
				}
			}

			return guidance.combine(x, t, predictions).evaluate();
		} finally {
			if (latents != null) latents.destroy();
			copies.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Returns the values one conditioning input takes in each pass the guidance declares, in the
	 * declared order. An input is given for every pass or for none, whether the model makes the
	 * passes in one batch or one at a time.
	 *
	 * @param name  what the input is, for the failure message
	 * @param input the value of the input under a conditioning, or null if the model takes none
	 * @return the value for each pass; every one null when the model takes none
	 * @throws IllegalArgumentException if the input is given for only some of the passes
	 */
	private List<PackedCollection> conditioningValues(String name,
													  Function<DiffusionGuidance.Conditioning, PackedCollection> input) {
		List<PackedCollection> values = guidance.getConditionings().stream().map(input).collect(Collectors.toList());
		if (values.stream().anyMatch(Objects::isNull) && values.stream().anyMatch(Objects::nonNull)) {
			throw new IllegalArgumentException("The " + name + " is given for only some of the " +
					values.size() + " predictions the guidance combines; it is needed for each or for none");
		}

		return values;
	}

	/**
	 * Joins the values of one model input, one per prediction, into a single batch: their
	 * {@link #concat(int, Producer[]) concatenation} along the batch axis. It is evaluated here
	 * because {@link DiffusionModel#forward} takes its inputs as data.
	 *
	 * @param name   what the input is, for the failure message
	 * @param values the value for each of at least two predictions, in order; every one null if the
	 *               model takes none
	 * @return a new collection holding all of them, or null when every value is null
	 * @throws IllegalArgumentException if their shapes differ, or their first axis is not the
	 *                                  latent's batch
	 */
	private PackedCollection joinBatches(String name, List<PackedCollection> values) {
		if (values.stream().allMatch(Objects::isNull)) return null;

		TraversalPolicy shape = values.get(0).getShape();
		for (PackedCollection value : values) {
			if (!shape.equalsIgnoreAxis(value.getShape()) || shape.length(0) != latentShape.length(0)) {
				throw new IllegalArgumentException("The " + name + " of shape " + shape + " and its value of shape " +
						value.getShape() + " for another prediction cannot form one batch; each needs the same " +
						"shape, starting with the latent's batch size of " + latentShape.length(0));
			}
		}

		Producer<PackedCollection>[] entries = values.stream().map(this::cp).toArray(Producer[]::new);
		return concat(0, entries).evaluate();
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
