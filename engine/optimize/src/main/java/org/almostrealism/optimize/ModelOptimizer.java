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

package org.almostrealism.optimize;

import io.almostrealism.compute.Process;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.profile.OperationProfile;
import io.almostrealism.relation.Producer;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionContainer;
import org.almostrealism.graph.Receptor;
import org.almostrealism.io.Console;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.TrainableModel;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Complete training loop optimizer for neural network models.
 * <p>
 * {@code ModelOptimizer} provides a high-level API for training neural networks with
 * gradient descent. It handles the complete training loop including forward passes,
 * loss computation, backpropagation, and parameter updates.
 * </p>
 *
 * <h2>Training Loop</h2>
 * <p>
 * Each iteration of {@link #optimize(int)} performs:
 * </p>
 * <ol>
 *   <li>Forward pass through the model</li>
 *   <li>Loss computation using the configured {@link LossProvider}</li>
 *   <li>Gradient computation via automatic differentiation</li>
 *   <li>Backward pass (backpropagation)</li>
 *   <li>Parameter updates via the model's configured optimizer</li>
 * </ol>
 *
 * <h2>Features</h2>
 * <ul>
 *   <li>Configurable loss functions (MSE, MAE, NLL)</li>
 *   <li>Early stopping based on loss target or validation loss</li>
 *   <li>Periodic logging of training progress</li>
 *   <li>Validation dataset evaluation</li>
 *   <li>Progress callbacks for UI integration</li>
 *   <li>Accuracy evaluation on validation data</li>
 *   <li>Loss receptor for external monitoring</li>
 * </ul>
 *
 * <h2>Ownership</h2>
 * <p>
 * The optimizer allocates the gradient of the loss and the loss terms it writes for every sample,
 * and compiles the operations that write them; {@link #destroy()} releases all of them. Whoever
 * created the optimizer destroys it once it is no longer used. The model it trains, including a
 * model the optimizer compiled from a {@link Model} it was given, and the datasets it reads are
 * not released: the model's layers remain the caller's, and may be compiled again.
 * </p>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * // Prepare dataset
 * List<ValueTarget<PackedCollection>> data = new ArrayList<>();
 * for (int i = 0; i < 1000; i++) {
 *     data.add(ValueTarget.of(inputs[i], targets[i]));
 * }
 *
 * // Create optimizer
 * ModelOptimizer optimizer = new ModelOptimizer(
 *     model.compile(),
 *     () -> Dataset.of(data)
 * );
 *
 * // Configure
 * optimizer.setLossFunction(new MeanSquaredError(outputShape.traverseEach()));
 * optimizer.setLogFrequency(10);    // Log every 10 epochs
 * optimizer.setLossTarget(0.001);   // Early stopping threshold
 *
 * // Train
 * TrainingResult result = optimizer.optimize(100);  // Up to 100 epochs
 *
 * // Evaluate
 * double accuracy = optimizer.accuracy((expected, output) ->
 *     argmax(expected) == argmax(output)
 * );
 *
 * System.out.println("Final loss: " + result.getFinalTrainLoss());
 * System.out.println("Accuracy: " + (accuracy * 100) + "%");
 * }</pre>
 *
 * @see CompiledModel
 * @see LossProvider
 * @see Dataset
 * @see TrainingResult
 * @see TrainingProgress
 *
 * @author Michael Murray
 */
public class ModelOptimizer implements Destroyable, CodeFeatures {
	/** The model being trained: a compiled layer graph or any other {@link TrainableModel}. */
	private final TrainableModel model;

	/** Supplier for the training dataset; called at the start of each training run. */
	private Supplier<Dataset<?>> dataset;

	/** Supplier for the validation dataset; optional, enables validation loss tracking. */
	private Supplier<Dataset<?>> validationDataset;

	/** Optional receptor that receives loss values during training for external monitoring. */
	private Receptor<Double> receptor;

	/** Optional callback invoked at the end of each epoch with training progress. */
	private Consumer<TrainingProgress> progressCallback;

	/** Whether the caller has asked for training to stop; checked before each sample. */
	private BooleanSupplier cancellation = () -> false;

	/** Number of iterations between logged loss messages; 0 disables logging. */
	private int logFrequency;

	/** Optional custom log consumer; when null, uses the default console logger. */
	private Consumer<String> log;

	/** The loss function the model is trained with. */
	private LossProvider lossFunction;

	/**
	 * The gradient of the loss with respect to the model output, written for each sample by
	 * {@link #lossGradient}, or {@code null} until that operation is first needed. Allocated here
	 * and released by {@link #destroy()} after the operation that writes it.
	 */
	@Owned
	private PackedCollection gradient;

	/**
	 * Container of the expected output of the sample being trained, in the target shape of the
	 * loss function, which {@link #lossGradient} binds when it is issued.
	 */
	private CollectionContainer expectedOutput;

	/**
	 * Compiled operation that writes the gradient of the loss for {@link #expectedOutput} into
	 * {@link #gradient}, or {@code null} until it is first needed for the current loss function.
	 */
	private Runnable lossGradient;

	/**
	 * The terms of the loss of the sample being trained (see {@link LossProvider#loss}), written
	 * by {@link #lossTerms}, or {@code null} until that operation is first needed.
	 */
	private PackedCollection terms;

	/**
	 * Compiled operation that writes the terms of the loss for {@link #expectedOutput} into
	 * {@link #terms}, or {@code null} until it is first needed for the current loss function.
	 */
	private Runnable lossTerms;

	/** Running average loss from the most recent training iteration. */
	private double averageLoss;

	/** Whether the next training run goes on from the epoch whose average is {@link #averageLoss}; see {@link #resume}. */
	private boolean resuming;

	/** Whether the weights hold updates of an epoch that did not finish; see {@link #isEpochUnfinished()}. */
	private boolean epochUnfinished;

	/** Loss threshold for early stopping; training halts when loss falls below this value. */
	private double lossTarget;

	/** Total number of training iterations completed across all calls to optimize. */
	private int totalIterations;

	/** Number of epochs without validation loss improvement before early stopping; 0 disables. */
	private int earlyStoppingPatience = 0;

	/** Minimum decrease in validation loss that counts as an improvement. */
	private double earlyStoppingMinDelta = 1e-6;

	/** Number of epochs without training loss improvement before early stopping; 0 disables. */
	private int trainingPatience = 0;

	/** Minimum decrease in training loss that counts as an improvement. */
	private double trainingPatienceMinDelta = 1e-6;

	/**
	 * Maximum increase in the epoch-average loss, from one epoch to the next, tolerated before
	 * training is stopped as divergent; 0 disables the guard (default). The guard acts on the epoch
	 * average rather than on any single sample's loss, and reports the stop through
	 * {@link TrainingResult#isEarlyStopped()} instead of throwing.
	 */
	private double divergenceThreshold = 0;

	/**
	 * Creates a model optimizer for an uncompiled model.
	 * <p>
	 * The model will be compiled automatically. Use {@link #setDataset(Supplier)}
	 * to set the training data before calling {@link #optimize(int)}.
	 * </p>
	 *
	 * @param model the model to train
	 */
	public ModelOptimizer(Model model) {
		this(model, null);
	}

	/**
	 * Creates a model optimizer with an uncompiled model and dataset.
	 * <p>
	 * The model will be compiled automatically.
	 * </p>
	 *
	 * @param model   the model to train
	 * @param dataset supplier for the training dataset
	 */
	public ModelOptimizer(Model model, Supplier<Dataset<?>> dataset) {
		this(model.compile(), dataset);
	}

	/**
	 * Creates a model optimizer with profiling support.
	 * <p>
	 * The model will be compiled with the specified operation profile for
	 * performance monitoring.
	 * </p>
	 *
	 * @param model   the model to train
	 * @param profile the operation profile for performance tracking
	 * @param dataset supplier for the training dataset
	 */
	public ModelOptimizer(Model model, OperationProfile profile, Supplier<Dataset<?>> dataset) {
		this(model.compile(profile), dataset);
	}

	/**
	 * Creates a model optimizer for any {@link TrainableModel}: a {@link CompiledModel}, or a
	 * recurrent system trained by backpropagation through time
	 * ({@link org.almostrealism.model.TrajectoryModel}).
	 *
	 * @param model the model to train
	 */
	public ModelOptimizer(TrainableModel model) {
		this(model, null);
	}

	/**
	 * Creates a model optimizer for any {@link TrainableModel} with a dataset. The default loss
	 * function is Mean Squared Error. Use {@link #setLossFunction(LossProvider)} to change it.
	 *
	 * @param model   the model to train
	 * @param dataset supplier for the training dataset
	 */
	public ModelOptimizer(TrainableModel model, Supplier<Dataset<?>> dataset) {
		this.model = model;
		this.averageLoss = -1;

		setDataset(dataset);
		setLossFunction(new MeanSquaredError(model.getOutputShape().traverseEach()));
	}

	/**
	 * Sets the loss function for training.
	 * <p>
	 * The loss function determines how model predictions are compared to targets.
	 * Common choices include:
	 * </p>
	 * <ul>
	 *   <li>{@link MeanSquaredError} - For regression</li>
	 *   <li>{@link MeanAbsoluteError} - For robust regression</li>
	 *   <li>{@link NegativeLogLikelihood} - For classification</li>
	 * </ul>
	 * <p>
	 * The loss gradient and loss terms operations compiled for the previous loss function, if
	 * any, are destroyed, together with the collection the terms were written to; the operations
	 * for the new one are compiled when they are next needed. The expected output of each sample
	 * is read in the {@link LossProvider#targetShape target shape} of the new loss function. The
	 * loss function must not be changed while a call to {@link #optimize(int)} is in progress.
	 * </p>
	 *
	 * @param lossFunction the loss function to use
	 */
	public void setLossFunction(LossProvider lossFunction) {
		this.lossFunction = lossFunction;
		this.expectedOutput = container(lossFunction.targetShape(model.getOutputShape()).traverseEach());
		releaseLossOperations();
	}

	/**
	 * Destroys the loss gradient and loss terms operations compiled for the current loss
	 * function, if any, and the collection the terms were written to, so that they are compiled
	 * again when they are next needed.
	 */
	private void releaseLossOperations() {
		Destroyable.destroy(lossGradient);
		this.lossGradient = null;
		Destroyable.destroy(lossTerms);
		this.lossTerms = null;
		Destroyable.destroy(terms);
		this.terms = null;
	}

	/**
	 * Releases the loss gradient, the loss terms and the operations compiled to write them: the
	 * operations and the terms first, then the {@link Owned} gradient the operations write. The
	 * model and the datasets are not released (see the ownership notes on this class). The
	 * optimizer must not be used afterwards, and must not be destroyed while a call to
	 * {@link #optimize(int)} is in progress; a repeated call is harmless.
	 */
	@Override
	public void destroy() {
		releaseLossOperations();
		Destroyable.super.destroy();
	}

	/**
	 * Returns the operation that writes the gradient of the loss, for the model output and the
	 * collection set on {@link #expectedOutput} when it is issued, into {@link #gradient},
	 * compiling it for the current loss function on first use. The gradient is allocated once,
	 * with the first operation, and every later operation writes the same collection. The
	 * operation is optimized before it is compiled, so a reduction that several elements of the
	 * gradient read (the normalizer of a softmax, for instance) is computed once.
	 *
	 * @return the loss gradient operation
	 */
	private Submittable lossGradient() {
		if (lossGradient == null) {
			if (gradient == null) gradient = new PackedCollection(model.getOutputShape());

			lossGradient = Process.optimized(a("Loss Gradient", p(gradient.each()),
					lossFunction.gradient(p(model.getOutput().each()), expectedOutput))).get();
		}

		return Submittable.of(lossGradient);
	}

	/**
	 * Returns the operation that writes the terms of the loss (see {@link LossProvider#loss}),
	 * for the model output and the collection set on {@link #expectedOutput} when it is issued,
	 * into {@link #terms}, compiling it for the current loss function on first use. The terms are
	 * allocated once, with the first operation, in the shape the loss function computes them in.
	 * Like the gradient, the operation is optimized before it is compiled.
	 *
	 * @return the loss terms operation
	 */
	private Submittable lossTerms() {
		if (lossTerms == null) {
			CollectionProducer producer =
					lossFunction.loss(p(model.getOutput().each()), expectedOutput);
			terms = new PackedCollection(producer.getShape());
			lossTerms = Process.optimized(a("Loss Terms", p(terms.each()), producer)).get();
		}

		return Submittable.of(lossTerms);
	}

	/**
	 * Returns the loss of the sample whose terms were last written by {@link #lossTerms}, once
	 * the work that writes them has completed: the mean of {@link #terms}.
	 *
	 * @return the loss of the sample
	 */
	private double sampleLoss() {
		return terms.doubleStream().average().orElse(0);
	}

	/**
	 * Runs the forward pass for {@code input} and the loss of its output against
	 * {@code expected}, as one chain with a single wait, and returns the loss.
	 *
	 * @param input     the primary input
	 * @param expected  the expected output, of the size of the loss function's
	 *                  {@link LossProvider#targetShape target shape}
	 * @param arguments additional inputs for multi-input models
	 * @return the loss of the model output
	 */
	private double forwardLoss(PackedCollection input, PackedCollection expected,
							   PackedCollection... arguments) {
		expectedOutput.set(expected.reshape(expectedOutput.getShape()));
		Semaphore completion = lossTerms().submit(model.submitForward(null, input, arguments));
		if (completion != null) completion.waitFor();
		return sampleLoss();
	}

	/**
	 * Sets the training dataset supplier.
	 * <p>
	 * The supplier is called at the start of each call to {@link #optimize(int)}
	 * to obtain the dataset.
	 * </p>
	 *
	 * @param dataset supplier for the training dataset
	 */
	public void setDataset(Supplier<Dataset<?>> dataset) {
		this.dataset = dataset;
	}

	/**
	 * Sets the validation dataset supplier.
	 * <p>
	 * When set, validation loss is computed after each epoch and included
	 * in progress callbacks and the training result.
	 * </p>
	 *
	 * @param validationDataset supplier for the validation dataset
	 */
	public void setValidationDataset(Supplier<Dataset<?>> validationDataset) {
		this.validationDataset = validationDataset;
	}

	/**
	 * Sets a receptor to receive loss values during training.
	 * <p>
	 * This can be used for external monitoring or visualization.
	 * </p>
	 *
	 * @param receptor the loss receptor
	 */
	public void setReceptor(Receptor<Double> receptor) {
		this.receptor = receptor;
	}

	/**
	 * Sets a callback to receive progress updates at the end of each epoch. It is told once the
	 * epoch's work has finished and the epoch is counted, before any decision to stop. A runtime
	 * exception it throws stops training there and is passed on unchanged by {@link #optimize(int)},
	 * so a caller that keeps each epoch (such as by saving the weights) can report a failure to keep
	 * one by throwing; the weights hold the updates of every epoch the callback was told of.
	 *
	 * @param callback the progress callback, or null for none
	 */
	public void setProgressCallback(Consumer<TrainingProgress> callback) {
		this.progressCallback = callback;
	}

	/**
	 * Sets what tells training to stop. It is asked before each sample; once it answers
	 * {@code true}, {@link #optimize(int)} waits for the work already issued and throws a
	 * {@link CancellationException}. The weights then hold the updates of the samples trained so
	 * far, which is part way through an epoch ({@link #isEpochUnfinished()}) unless training
	 * stopped before the first update of one.
	 *
	 * @param cancellation answers whether training should stop; never null
	 */
	public void setCancellation(BooleanSupplier cancellation) {
		this.cancellation = Objects.requireNonNull(cancellation, "cancellation");
	}

	/**
	 * Returns the logging frequency.
	 *
	 * @return the number of iterations between log messages
	 */
	public int getLogFrequency() {
		return logFrequency;
	}

	/**
	 * Sets the logging frequency.
	 * <p>
	 * When set to a positive value, loss information is logged every N iterations.
	 * Set to 0 to disable logging.
	 * </p>
	 *
	 * @param logFrequency the number of iterations between log messages
	 */
	public void setLogFrequency(int logFrequency) {
		this.logFrequency = logFrequency;
	}

	/**
	 * Returns the custom log consumer.
	 *
	 * @return the log consumer, or null if using default logging
	 */
	public Consumer<String> getLogConsumer() {
		return log;
	}

	/**
	 * Sets a custom log consumer for training output.
	 *
	 * @param log the consumer for log messages
	 */
	public void setLogConsumer(Consumer<String> log) {
		this.log = log;
	}

	/**
	 * Sets the loss target for early stopping.
	 * <p>
	 * Training will stop early if the average loss falls below this threshold.
	 * </p>
	 *
	 * @param lossTarget the target loss value
	 */
	public void setLossTarget(double lossTarget) {
		this.lossTarget = lossTarget;
	}

	/**
	 * Returns the loss target for early stopping.
	 *
	 * @return the target loss value
	 */
	public double getLossTarget() { return lossTarget; }

	/**
	 * Sets the early stopping patience for validation loss.
	 * <p>
	 * Training will stop if validation loss doesn't improve for this many epochs.
	 * Set to 0 to disable early stopping on validation loss.
	 * </p>
	 *
	 * @param patience number of epochs without improvement before stopping
	 */
	public void setEarlyStoppingPatience(int patience) {
		this.earlyStoppingPatience = patience;
	}

	/**
	 * Returns the early stopping patience.
	 *
	 * @return number of epochs without improvement before stopping
	 */
	public int getEarlyStoppingPatience() {
		return earlyStoppingPatience;
	}

	/**
	 * Sets the minimum improvement required to reset early stopping counter.
	 *
	 * @param minDelta minimum improvement in validation loss
	 */
	public void setEarlyStoppingMinDelta(double minDelta) {
		this.earlyStoppingMinDelta = minDelta;
	}

	/**
	 * Returns the minimum improvement for early stopping.
	 *
	 * @return minimum improvement in validation loss
	 */
	public double getEarlyStoppingMinDelta() {
		return earlyStoppingMinDelta;
	}

	/**
	 * Sets the training loss patience for early stopping.
	 * <p>
	 * When set to a positive value, training will stop if the training loss
	 * does not improve by at least {@link #getTrainingPatienceMinDelta()} for
	 * this many consecutive epochs. Set to 0 to disable (default).
	 * </p>
	 *
	 * @param patience number of epochs without training loss improvement before stopping
	 */
	public void setTrainingPatience(int patience) {
		this.trainingPatience = patience;
	}

	/**
	 * Returns the training loss patience.
	 *
	 * @return number of epochs without training loss improvement before stopping
	 */
	public int getTrainingPatience() {
		return trainingPatience;
	}

	/**
	 * Sets the minimum improvement required to reset the training patience counter.
	 *
	 * @param minDelta minimum improvement in training loss
	 */
	public void setTrainingPatienceMinDelta(double minDelta) {
		this.trainingPatienceMinDelta = minDelta;
	}

	/**
	 * Returns the minimum training loss improvement for patience reset.
	 *
	 * @return minimum improvement in training loss
	 */
	public double getTrainingPatienceMinDelta() {
		return trainingPatienceMinDelta;
	}

	/**
	 * Sets the maximum increase in epoch-average loss tolerated before training stops as divergent.
	 * <p>
	 * When set to a positive value, training stops, and {@link TrainingResult#isEarlyStopped()} is
	 * {@code true}, if the average loss of an epoch exceeds the previous epoch's average by more
	 * than this threshold. Set to 0 to disable (default). Unlike a per-sample check, this guard
	 * acts on the epoch average, which already reflects divergence, and never throws. An epoch
	 * whose average loss is not finite always stops training as divergent, whatever the threshold.
	 * </p>
	 *
	 * @param threshold the maximum tolerated increase in epoch-average loss
	 */
	public void setDivergenceThreshold(double threshold) {
		this.divergenceThreshold = threshold;
	}

	/**
	 * Returns the maximum increase in epoch-average loss tolerated before training stops as
	 * divergent.
	 *
	 * @return the divergence threshold, or 0 when the guard is disabled
	 */
	public double getDivergenceThreshold() {
		return divergenceThreshold;
	}

	/**
	 * Returns the current average loss.
	 *
	 * @return the average loss from the last epoch, or -1 if not yet computed
	 */
	public double getLoss() {
		return averageLoss;
	}

	/**
	 * Has the next call to {@link #optimize(int)}, and only that one, go on from an epoch trained
	 * before it, such as by another optimizer whose training was interrupted. Its first epoch is then
	 * compared with that epoch as the second epoch of a run is compared with the first, so training
	 * whose average loss stopped changing, or that diverged, across the interruption ends where it
	 * would have ended without one. The patience counts, which span more than one epoch, start afresh.
	 * The caller has put the weights, and the state of their updates, as that epoch left them, so
	 * they are no longer part way through one ({@link #isEpochUnfinished()}).
	 *
	 * @param loss the average loss of the epoch trained before, as {@link #getLoss()} gave it; -1,
	 *             when there was none to go on from, makes the next run's first epoch the first
	 */
	public void resume(double loss) {
		this.averageLoss = loss;
		this.resuming = loss != -1;
		this.epochUnfinished = false;
	}

	/**
	 * Returns whether the weights are part way through an epoch: a run of {@link #optimize(int)}
	 * ended, by a {@link #setCancellation cancellation} or a failure, after updating them for some
	 * samples of an epoch but not all. The position in that epoch is not kept, so the next run
	 * starts from the first sample again. It is {@code false} whenever the progress callback is
	 * told of an epoch.
	 *
	 * @return whether the last epoch started was left unfinished
	 */
	public boolean isEpochUnfinished() { return epochUnfinished; }

	/**
	 * Returns the total number of training iterations completed.
	 *
	 * @return the total iteration count across all calls to {@link #optimize(int)}
	 */
	public int getTotalIterations() { return totalIterations; }

	/**
	 * Runs the training loop for the specified number of epochs.
	 * <p>
	 * For each epoch, iterates through all samples in the dataset, performing:
	 * </p>
	 * <ol>
	 *   <li>Forward pass to compute predictions</li>
	 *   <li>Loss and gradient computation</li>
	 *   <li>Backward pass (backpropagation)</li>
	 *   <li>Parameter updates</li>
	 * </ol>
	 * <p>
	 * The passes of a sample are issued as one chain (see {@link CompiledModel#submitForward}):
	 * the loss gradient is ordered after the forward pass, the backward pass after the gradient,
	 * and the next sample's forward pass after the backward pass. The host waits only where it
	 * reads a result: once per sample, before the {@link LossProvider#loss loss} it needs to skip
	 * a sample with an undefined loss and to average over the epoch, and once at the end of each
	 * epoch, so no training work is in flight when validation, the progress callback or the
	 * caller observes the model. The terms of the loss are part of the chain too, ordered after
	 * the loss gradient, and the loss of the sample is their mean, read after that one wait.
	 * </p>
	 * <p>
	 * A single update is not guaranteed to reduce the loss of the sample it was computed from, so a
	 * per-sample increase is not treated as a failure; divergence is observable through the epoch
	 * averages, the progress callback and {@link #getTrainingPatience() training patience}. Training
	 * stops early, with {@link TrainingResult#isEarlyStopped()} set, if:
	 * </p>
	 * <ul>
	 *   <li>Average loss stops changing between epochs (converged)</li>
	 *   <li>Validation loss doesn't improve for {@link #getEarlyStoppingPatience()} epochs</li>
	 *   <li>Training loss doesn't improve for {@link #getTrainingPatience()} epochs</li>
	 *   <li>The epoch-average loss rises by more than {@link #getDivergenceThreshold()}, when that
	 *       opt-in guard is enabled; the result also reports {@link TrainingResult#isDiverged()}</li>
	 *   <li>The epoch-average loss is not finite, always; the result also reports
	 *       {@link TrainingResult#isDiverged()}, so an infinite loss repeated over two epochs is never
	 *       taken for a loss that stopped changing</li>
	 * </ul>
	 * <p>
	 * It also stops, without marking an early stop, when the average loss falls below
	 * {@link #getLossTarget()}.
	 * </p>
	 * <p>
	 * A training step is one dataset entry whose loss was valid, so it is one batch when the
	 * dataset is batched. The steps reported through {@link TrainingProgress#getStep()} and
	 * {@link TrainingResult#getTotalSteps()} are counted from the start of this call, not
	 * across earlier calls on the same optimizer.
	 * </p>
	 *
	 * @param iterations the maximum number of epochs to run
	 * @return TrainingResult containing loss history and metrics
	 * @throws RuntimeException if no dataset samples produce valid results
	 * @throws CancellationException if the {@link #setCancellation cancellation} asked for training
	 *                               to stop, once the work already issued has finished
	 * @throws RuntimeException      whatever the {@link #setProgressCallback progress callback}
	 *                               threw, unchanged, ending training after the epoch it was told of
	 * @throws IllegalStateException if a validation dataset is set and none of its samples
	 *                               produces a valid loss, including when it has no samples
	 */
	public TrainingResult optimize(int iterations) {
		Dataset<?> data = dataset.get();
		Dataset<?> valData = validationDataset != null ? validationDataset.get() : null;

		List<Double> trainLossHistory = new ArrayList<>();
		List<Double> validationLossHistory = new ArrayList<>();
		Instant startTime = Instant.now();

		int bestEpoch = 0;
		double bestValidationLoss = Double.MAX_VALUE;
		int epochsWithoutImprovement = 0;
		boolean earlyStopped = false;
		boolean diverged = false;

		double bestTrainingLoss = Double.MAX_VALUE;
		int trainingEpochsWithoutImprovement = 0;
		int totalSteps = 0;

		boolean resumed = resuming;
		resuming = false;

		for (int i = 0; i < iterations; i++) {
			double totalLoss = 0.0;
			int count = 0;

			Semaphore pending = null;

			try {
				v: for (ValueTarget<?> target : data) {
					if (cancellation.getAsBoolean()) {
						throw new CancellationException("Training was cancelled");
					}

					// Input
					PackedCollection input = target.getInput();
					PackedCollection[] arguments = target.getArguments();

					// Target
					PackedCollection valid = target.getExpectedOutput();

					// Forward pass, loss gradient and loss; the target is read in the target shape
					// of the loss function, and must match its size
					expectedOutput.set(valid.reshape(expectedOutput.getShape()));
					pending = lossTerms().submit(lossGradient().submit(model.submitForward(pending, input, arguments)));
					if (pending != null) pending.waitFor();

					double ls = sampleLoss();
					if (Double.isNaN(ls)) continue v;

					if (i == 0 && count == 0 && logIteration(totalIterations + 1))
						log("loss = " + ls);

					totalLoss += ls;
					count++;
					totalSteps++;

					if (receptor != null)
						receptor.push(() -> args -> ls).get().run();

					epochUnfinished = true;
					pending = model.submitBackward(pending, gradient);
				}

				if (pending != null) pending.waitFor();
				epochUnfinished = false;
			} catch (RuntimeException | Error e) {
				// Work issued before the failure may still be running
				if (pending != null) pending.waitForSettled(e);
				throw e;
			}

			if (count == 0) {
				throw new RuntimeException("No members of the dataset produced valid results");
			}

			totalIterations++;

			double previousLoss = averageLoss;
			averageLoss = totalLoss / count;
			trainLossHistory.add(averageLoss);

			// Validation phase
			Double avgValidationLoss = null;
			boolean validationStalled = false;
			if (valData != null) {
				avgValidationLoss = evaluate(valData);
				if (Double.isNaN(avgValidationLoss)) {
					throw new IllegalStateException("No members of the validation dataset produced valid results");
				}

				validationLossHistory.add(avgValidationLoss);

				if (avgValidationLoss < bestValidationLoss - earlyStoppingMinDelta) {
					bestValidationLoss = avgValidationLoss;
					bestEpoch = i;
					epochsWithoutImprovement = 0;
				} else {
					epochsWithoutImprovement++;
				}

				validationStalled = earlyStoppingPatience > 0 &&
						epochsWithoutImprovement >= earlyStoppingPatience;
			}

			if (logIteration(totalIterations)) {
				String summary = "Average Loss = " + averageLoss;
				if (avgValidationLoss != null) {
					summary += " - Validation Loss = " + avgValidationLoss;
				}
				log(summary);
			}

			// Progress callback, reported before any stop decision so the final epoch is observed
			if (progressCallback != null) {
				progressCallback.accept(new TrainingProgress(
						i, totalSteps, averageLoss, avgValidationLoss
				));
			}

			// An epoch whose average loss is not finite has diverged, whatever the guard below is set to;
			// training on would compare infinite averages, which never rise and may look like a plateau
			if (!Double.isFinite(averageLoss)) {
				log("Training stopped at epoch " + (i + 1) + " after the average loss became " + averageLoss);
				earlyStopped = true;
				diverged = true;
				break;
			}

			if (validationStalled) {
				log("Early stopping at epoch " + i + " (no improvement for " +
						epochsWithoutImprovement + " epochs)");
				earlyStopped = true;
				break;
			}

			if (trainingPatience > 0) {
				if (averageLoss < bestTrainingLoss - trainingPatienceMinDelta) {
					bestTrainingLoss = averageLoss;
					trainingEpochsWithoutImprovement = 0;
				} else {
					trainingEpochsWithoutImprovement++;
				}

				if (trainingEpochsWithoutImprovement >= trainingPatience) {
					log("Training patience exhausted at epoch " + (i + 1));
					earlyStopped = true;
					break;
				}
			}

			// Gate on the loop index, not the previous loss value: averageLoss persists across
			// optimize calls, so the first epoch of a run has no prior epoch to compare against,
			// unless the run was told to go on from one.
			boolean comparable = i > 0 || resumed;
			if (divergenceThreshold > 0 && comparable &&
					averageLoss > previousLoss + divergenceThreshold) {
				log("Training stopped at epoch " + (i + 1) + " after the average loss rose from " +
						previousLoss + " to " + averageLoss);
				earlyStopped = true;
				diverged = true;
				break;
			}

			if (averageLoss < lossTarget) {
				break;
			}

			if (comparable && averageLoss == previousLoss) {
				earlyStopped = true;
				break;
			}
		}

		Duration trainingTime = Duration.between(startTime, Instant.now());

		return new TrainingResult(
				trainLossHistory,
				validationLossHistory,
				totalSteps,
				bestEpoch,
				bestValidationLoss,
				trainingTime,
				earlyStopped,
				diverged
		);
	}

	/**
	 * Evaluates the model on a dataset and returns the average loss.
	 *
	 * @param data the dataset to evaluate
	 * @return the average loss over the samples whose loss is defined, or {@code NaN} when there
	 *         are none, as for a dataset with no samples
	 */
	public double evaluate(Dataset<?> data) {
		double totalLoss = 0;
		int count = 0;

		for (ValueTarget<?> target : data) {
			PackedCollection input = target.getInput();
			PackedCollection expected = target.getExpectedOutput();
			PackedCollection[] arguments = target.getArguments();

			double ls = forwardLoss(input, expected, arguments);

			if (!Double.isNaN(ls)) {
				totalLoss += ls;
				count++;
			}
		}

		return count > 0 ? totalLoss / count : Double.NaN;
	}

	/**
	 * Returns whether the given iteration should produce a log entry.
	 * <p>
	 * Logging occurs when {@link #logFrequency} is positive and the iteration
	 * index is a multiple of the frequency.
	 * </p>
	 *
	 * @param iteration the current iteration index (0-based)
	 * @return true if a log entry should be written for this iteration
	 */
	protected boolean logIteration(int iteration) {
		return logFrequency > 0 && iteration % logFrequency == 0;
	}

	/**
	 * Evaluates model accuracy on the dataset using a custom validator.
	 * <p>
	 * Iterates through all samples, counting how many predictions match
	 * the expected outputs according to the validator predicate.
	 * </p>
	 *
	 * @param validator a predicate that returns true if the prediction matches
	 *                  the expected output; receives (expected, predicted)
	 * @return the accuracy as a ratio from 0.0 to 1.0
	 * @throws IllegalStateException if the dataset has no members
	 */
	public double accuracy(BiPredicate<PackedCollection, PackedCollection> validator) {
		Dataset<?> data = dataset.get();

		int success = 0;
		int count = 0;

		for (ValueTarget<?> target : data) {
			PackedCollection input = target.getInput();

			double ls = forwardLoss(input, target.getExpectedOutput(), target.getArguments());
			count++;

			if (validator.test(target.getExpectedOutput(), model.getOutput()))
				success++;

			if (receptor != null)
				receptor.push(() -> args -> ls).get().run();
		}

		if (count == 0) {
			throw new IllegalStateException("Accuracy is undefined for a dataset with no members");
		}

		return success / (double) count;
	}

	@Override
	public void log(String message) {
		if (getLogConsumer() == null) {
			CodeFeatures.super.log(message);
		} else {
			getLogConsumer().accept(message);
		}
	}

	/**
	 * Returns the console used for training log output.
	 * <p>
	 * Delegates to the shared console configured on {@link HealthCallable}.
	 * </p>
	 *
	 * @return the console instance for logging
	 */
	@Override
	public Console console() {
		return HealthCallable.console;
	}
}
