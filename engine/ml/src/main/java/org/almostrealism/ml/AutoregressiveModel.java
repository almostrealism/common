/*
 * Copyright 2024 Michael Murray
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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.Ops;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.CompiledModel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Manages autoregressive token generation for language models, parameterized
 * by the token type {@code T}.
 *
 * <p>This class wraps a compiled transformer model and provides the autoregressive
 * inference loop needed for generation. It handles:</p>
 * <ul>
 *   <li><strong>Token-by-token generation:</strong> Produces one token at a time via a caller-supplied sample function</li>
 *   <li><strong>Prompt handling:</strong> Pre-fills the model with prompt tokens before generation</li>
 *   <li><strong>Temperature sampling:</strong> Controls randomness of token selection</li>
 *   <li><strong>Position tracking:</strong> Maintains the current step in the sequence</li>
 * </ul>
 *
 * <p>For standard integer-token text models use the
 * {@link #of(CompiledModel, PackedCollection, IntFunction)} factory, which returns
 * {@code AutoregressiveModel<Integer>} and handles all sampling infrastructure internally.
 * For compound or structured token types, use the generic constructor directly. A generator
 * whose decoding state is more than a forward pass over a fixed input, such as
 * {@link SlidingWindowAutoregressiveModel}, extends this class and overrides
 * {@link #load(Object)}, {@link #forward()} and {@link #sample(PackedCollection)}.</p>
 *
 * <h2>Position</h2>
 * <p>The caller supplies the single-element collection that its computation graph reads as
 * the sequence position, and this class maintains it <em>on the device</em>: {@link #reset()}
 * zeroes it and {@link #advance()} adds one to it, each as a compiled operation over an
 * invariant constant. Both compile exactly once and are reused for every token of every
 * sequence, so generation transfers no position value from the host and adds no compiled
 * operations as a sequence grows. Writing the position per step from the host instead —
 * for example by assigning a constant built from the step index — would compile a distinct
 * operation for every position in the sequence.</p>
 *
 * <h2>Generation Modes</h2>
 * <ul>
 *   <li><strong>Greedy (temperature=0):</strong> Always selects the highest-probability token</li>
 *   <li><strong>Sampling (temperature&gt;0):</strong> Samples from the tempered softmax distribution,
 *       optionally restricted to the nucleus (top-p) of most probable tokens</li>
 * </ul>
 *
 * <h2>Usage Example (Integer tokens)</h2>
 * <pre>{@code
 * // Create from compiled transformer model
 * AutoregressiveModel<Integer> model = AutoregressiveModel.of(
 *     compiledTransformer,
 *     position,
 *     tokenId -> embeddings.range(shape(dim), tokenId * dim)
 * );
 *
 * // Configure sampling
 * model.setTemperature(0.7);
 *
 * // Set prompt tokens
 * Integer[] promptTokens = Arrays.stream(tokenizer.encodeAsInt("Once upon a time"))
 *                                 .boxed().toArray(Integer[]::new);
 * model.setPrompt(promptTokens, promptTokens.length);
 * model.setCurrentToken(BOS_TOKEN);
 *
 * // Generate tokens
 * while (model.getCurrentStep() < maxSteps) {
 *     int nextToken = model.next();
 *     if (nextToken == EOS_TOKEN) break;
 *     System.out.print(tokenizer.decode(nextToken));
 * }
 * }</pre>
 *
 * <h2>Lifecycle</h2>
 * <p>{@link #destroy()} releases the position operations this class compiles. The
 * position, temperature and generation steps passed to the constructor are not released,
 * because they may be shared with other parts of the computation graph. A generator that
 * allocates resources of its own, such as its input buffers or a compiled model, is a subclass
 * that overrides {@link #destroy()} to release them.</p>
 *
 * <h2>Token Selection Process</h2>
 * <p>The {@link #next()} method implements the following logic:</p>
 * <ol>
 *   <li>If within prompt range: return the next prompt token</li>
 *   <li>Otherwise: apply the sample function to the cached model output</li>
 * </ol>
 *
 * @param <T> the token type (e.g. {@code Integer} for text, {@code MidiCompoundToken} for MIDI)
 * @author Michael Murray
 * @see CompiledModel
 */
public class AutoregressiveModel<T> implements Destroyable {

	/**
	 * The device-resident sequence position, shared with the model's computation graph
	 * (attention consumes it as {@code p(position)} to index the KV cache and apply
	 * rotary embeddings). It is never written from the host: {@link #resetPosition} and
	 * {@link #advancePosition} maintain it entirely on the device.
	 */
	private final PackedCollection position;

	/** Returns {@link #position} to zero. Compiled once; reused for every sequence. */
	private final Runnable resetPosition;

	/** Advances {@link #position} by one. Compiled once; reused for every token. */
	private final Runnable advancePosition;

	/**
	 * Consumer invoked with the current token before each forward pass.
	 * Responsible for loading the token's representation into the model's input buffer.
	 */
	private final Consumer<T> token;

	/** Supplier that executes the model forward pass and returns the model's output. */
	private final Supplier<PackedCollection> forward;

	/**
	 * Function that converts the cached model output to the next token.
	 * For text models this applies temperature scaling, softmax, and sampling.
	 * For structured token types (e.g. MIDI compound tokens) this may invoke
	 * a specialized decoder such as a GRU.
	 */
	private final Function<PackedCollection, T> sample;

	/** The current generation step index; incremented after each call to {@link #next()}. */
	private int currentStep;

	/** The most recently generated or input token. */
	private T currentToken;

	/** A single-element collection holding the current sampling temperature value. */
	private PackedCollection temperature;

	/**
	 * The nucleus (top-p) sampling threshold, in {@code (0, 1]}; {@code 1.0} (the default) disables
	 * filtering and samples from the full tempered distribution. Unlike {@link #temperature}, this
	 * value never enters a computation graph: it is read only on the host by the
	 * {@link #draw(PackedCollection, double, Random) draw} of a token, so it is a plain field
	 * rather than a device-resident collection.
	 */
	private double topP = 1.0;

	/** The prompt token array set by {@link #setPrompt(Object[], int)}. */
	private T[] prompt;

	/** Number of valid tokens in {@link #prompt}. */
	private int promptLength;

	/** The model output produced by the most recent forward pass; used to sample the next token. */
	private PackedCollection cachedOutput;

	/**
	 * The collection every selection of this generator writes into, the selected position of a
	 * greedy selection or the probabilities of a draw, so that selecting a token allocates no
	 * destination after the first selection that needs one of its size; null until first needed.
	 * See {@link #sampleToken(PackedCollection, int, Random)}.
	 */
	private PackedCollection selection;

	/**
	 * Creates a new autoregressive model with the specified components.
	 *
	 * @param position    single-element collection holding the sequence position, shared with
	 *                    the model's computation graph
	 * @param token       consumer to load the current input token before each forward pass
	 * @param forward     supplier that executes the model forward pass and returns output
	 * @param sample      function that converts the cached model output to the next token
	 * @param temperature shared temperature collection (may be updated via {@link #setTemperature(double)})
	 */
	public AutoregressiveModel(PackedCollection position, Consumer<T> token, Supplier<PackedCollection> forward,
							   Function<PackedCollection, T> sample, PackedCollection temperature) {
		this.position = position;
		this.token = token;
		this.forward = forward;
		this.sample = sample;
		this.temperature = temperature;

		Ops ops = Ops.o();
		this.resetPosition = ops.a(ops.cp(position), ops.c(0.0)).get();
		this.advancePosition = ops.a(ops.cp(position),
				ops.add(ops.cp(position), ops.c(1.0))).get();
	}

	/**
	 * Creates an autoregressive model whose subclass implements the generation steps by
	 * overriding {@link #load(Object)}, {@link #forward()} and {@link #sample(PackedCollection)},
	 * all three of which it must override.
	 *
	 * @param position    single-element collection holding the sequence position
	 * @param temperature single-element collection holding the sampling temperature
	 */
	protected AutoregressiveModel(PackedCollection position, PackedCollection temperature) {
		this(position, null, null, null, temperature);
	}

	/**
	 * Returns the device-resident collection holding the current sequence position.
	 *
	 * @return the position collection shared with the model's computation graph
	 */
	public PackedCollection getPosition() { return position; }

	/**
	 * Returns the current step (position) in the generation sequence.
	 *
	 * @return the current step index, starting from 0
	 */
	public int getCurrentStep() { return currentStep; }

	/**
	 * Returns to the start of a sequence, zeroing both the device-resident
	 * {@link #position} and the host-side step index, and discarding any cached output and
	 * the {@link #getCurrentToken() current token}.
	 *
	 * <p>Clearing the current token means the previous sequence's last token never carries
	 * over into the next one: a sequence started without a prompt must be given its first
	 * token (for example BOS) with {@link #setCurrentToken(Object)} after this call, and
	 * {@link #next()} rejects one that was not.</p>
	 *
	 * <p>The zeroing runs as a compiled operation over a constant of zero, so it compiles
	 * once and no value is transferred from the host.</p>
	 */
	public void reset() {
		resetPosition.run();
		this.currentStep = 0;
		this.cachedOutput = null;
		this.currentToken = null;
	}

	/**
	 * Advances to the next position in the sequence, moving the device-resident
	 * {@link #position} and the host-side step index together so that they remain equal.
	 *
	 * <p>The advance runs as a compiled operation adding a constant of one, so it compiles
	 * once and is reused for every token of every sequence; no value is transferred from
	 * the host per token.</p>
	 */
	public void advance() {
		advancePosition.run();
		this.currentStep++;
	}

	/**
	 * Releases the compiled position operations this class creates and the collection token
	 * selections write into; every release is attempted even when one fails. The position,
	 * temperature and generation steps passed to the constructor are not released. A subclass that allocates resources of its own overrides
	 * this method to release them, releasing its compiled operations before the memory they
	 * read and calling this method. The generator cannot be used afterwards; a repeated call is
	 * harmless.
	 */
	@Override
	public void destroy() {
		Try.runAll(List.<Runnable>of(
				() -> Destroyable.destroy(resetPosition),
				() -> Destroyable.destroy(advancePosition),
				() -> Destroyable.destroy(selection)));
	}

	/**
	 * Returns the most recently generated (or input) token.
	 *
	 * @return the current token
	 */
	public T getCurrentToken() { return currentToken; }

	/**
	 * Sets the current token. Use this to initialize with a BOS or SOS token before generation.
	 *
	 * @param currentToken the token to set
	 */
	public void setCurrentToken(T currentToken) { this.currentToken = currentToken; }

	/**
	 * Returns the current sampling temperature.
	 *
	 * @return the temperature value (0.0 for greedy, higher values for more randomness)
	 */
	public double getTemperature() {
		return temperature.toDouble(0);
	}

	/**
	 * Sets the sampling temperature for token selection.
	 *
	 * <p>Temperature controls the randomness of token selection:</p>
	 * <ul>
	 *   <li><strong>0.0:</strong> Greedy decoding - always select the most probable token</li>
	 *   <li><strong>0.1-0.7:</strong> Low randomness - mostly coherent, occasionally creative</li>
	 *   <li><strong>0.7-1.0:</strong> Moderate randomness - balanced creativity and coherence</li>
	 *   <li><strong>&gt;1.0:</strong> High randomness - more creative but potentially less coherent</li>
	 * </ul>
	 *
	 * @param temperature the temperature value (0.0 or higher)
	 */
	public void setTemperature(double temperature) {
		this.temperature.set(0, temperature);
	}

	/**
	 * Returns the current nucleus (top-p) sampling threshold.
	 *
	 * @return the threshold in {@code (0, 1]}; {@code 1.0} means no filtering
	 */
	public double getTopP() {
		return topP;
	}

	/**
	 * Sets the nucleus (top-p) sampling threshold for token selection.
	 *
	 * <p>Nucleus sampling restricts each draw to the smallest set of most probable tokens whose
	 * cumulative probability reaches {@code topP}, renormalizes over that set, and samples within
	 * it, cutting off the unreliable low-probability tail that full-distribution temperature
	 * sampling can draw from. It applies only when {@link #getTemperature() temperature} is
	 * positive; greedy decoding (temperature {@code 0}) is unaffected.</p>
	 *
	 * <p>The default of {@code 1.0} disables filtering, so behavior is unchanged unless a caller
	 * opts in. The threshold is validated here, at the call site that owns the contract, rather
	 * than inside {@link #sampleToken(PackedCollection, int, double, double, Random)}.</p>
	 *
	 * @param topP the threshold, which must be in {@code (0, 1]}
	 * @throws IllegalArgumentException if {@code topP} is not in {@code (0, 1]} (including NaN)
	 */
	public void setTopP(double topP) {
		if (!(topP > 0.0 && topP <= 1.0)) {
			throw new IllegalArgumentException("topP must be in (0, 1], got " + topP);
		}

		this.topP = topP;
	}

	/**
	 * Sets the prompt tokens to pre-fill before generation.
	 *
	 * <p>During generation, the model will return prompt tokens for the first {@code length}
	 * steps instead of sampling from the model output. This allows the model to process
	 * the prompt context while still providing token outputs for each step.</p>
	 *
	 * @param promptTokens array containing the prompt tokens
	 * @param length       number of tokens to use from the array
	 */
	public void setPrompt(T[] promptTokens, int length) {
		this.prompt = promptTokens;
		this.promptLength = length;
	}

	/**
	 * Generates and returns the next token in the sequence.
	 *
	 * <p>This method performs one step of autoregressive generation: it loads the current
	 * token, executes the forward pass, selects the token for this step, and then
	 * {@linkplain #advance() advances} to the next position.</p>
	 *
	 * <p>While the step index remains below the prompt length, each prompt token is fed at
	 * its own position to build the KV cache across the whole prompt. Thereafter each step
	 * samples from the <em>previous</em> step's output to decide what comes next, feeds that
	 * token at the current position, and caches this step's output for the step after it.
	 * When there is no previous output to sample from, because there was no prompt, the
	 * {@link #setCurrentToken(Object) current token} (for example BOS) is first fed at the
	 * current position to produce one, and the sampled token takes the position after it.</p>
	 *
	 * <p>The forward pass reads the position from the device, where {@link #advance()} left
	 * it; {@link #reset()} establishes the invariant that the device-resident position
	 * always holds {@link #getCurrentStep()}.</p>
	 *
	 * @return the selected token for this step
	 */
	public T next() {
		if (currentStep < promptLength) {
			load(prompt[currentStep]);
			cachedOutput = forward();
			currentToken = prompt[currentStep];
		} else {
			if (cachedOutput == null) seed();
			currentToken = sample(cachedOutput);
			load(currentToken);
			cachedOutput = forward();
		}

		advance();
		return currentToken;
	}

	/**
	 * Starts a new sequence with a prompt and continues it, one {@link #next() step} at a time,
	 * until a stop token is generated or {@code limit} tokens have been.
	 *
	 * @param prompt the prompt, at least one token
	 * @param limit  the most tokens to generate
	 * @param stop   whether a generated token ends the continuation; that token is included
	 * @return the generated tokens, in order
	 * @throws IllegalArgumentException if the prompt is empty or {@code limit} is negative; either
	 *                                  is refused before anything is fed
	 */
	public List<T> generate(T[] prompt, int limit, Predicate<T> stop) {
		if (prompt.length == 0) {
			throw new IllegalArgumentException("A prompt needs at least one token");
		}

		if (limit < 0) {
			throw new IllegalArgumentException("A limit of " + limit + " tokens is negative");
		}

		reset();
		setPrompt(prompt, prompt.length);
		for (int i = 0; i < prompt.length; i++) {
			next();
		}

		List<T> generated = new ArrayList<>();
		while (generated.size() < limit) {
			generated.add(next());
			if (stop.test(generated.get(generated.size() - 1))) break;
		}

		return generated;
	}

	/**
	 * Feeds the {@link #setCurrentToken(Object) current token} at the current position and
	 * advances past it, so that a sequence with no prompt (or with no forward pass since
	 * {@link #reset()}) has an output to sample its first generated token from.
	 *
	 * @throws IllegalStateException if there is no current token to seed generation with
	 */
	private void seed() {
		if (currentToken == null) {
			throw new IllegalStateException("Generation without a prompt requires a current token, " +
					"such as BOS, set with setCurrentToken");
		}

		load(currentToken);
		cachedOutput = forward();
		advance();
	}

	/**
	 * Loads a token into the model input before the forward pass of the current step. Applies
	 * the token consumer given to the constructor.
	 *
	 * @param t the token fed at the current position
	 */
	protected void load(T t) {
		requireStep("load", token).accept(t);
	}

	/**
	 * Runs the forward pass of the current step. Uses the forward supplier given to the
	 * constructor.
	 *
	 * @return the model output, from which the next token is sampled
	 */
	protected PackedCollection forward() {
		return requireStep("forward", forward).get();
	}

	/**
	 * Selects the next token from the output of the previous forward pass. Applies the sample
	 * function given to the constructor.
	 *
	 * @param output the model output of the previous step
	 * @return the selected token
	 */
	protected T sample(PackedCollection output) {
		return requireStep("sample", sample).apply(output);
	}

	/**
	 * Returns a generation step given to the constructor, failing when it is absent because a
	 * subclass created through {@link #AutoregressiveModel(PackedCollection, PackedCollection)}
	 * did not override the method that uses it.
	 *
	 * @param <S>  the type of the step
	 * @param name the name of the overridable method that uses the step
	 * @param step the step, or null
	 * @return the step
	 * @throws IllegalStateException if {@code step} is null
	 */
	private <S> S requireStep(String name, S step) {
		if (step == null) {
			throw new IllegalStateException(getClass().getSimpleName() + " must override " + name);
		}

		return step;
	}

	/**
	 * Samples a token at this generator's {@link #getTemperature() temperature} and
	 * {@link #getTopP() top-p} threshold, as
	 * {@link #sampleToken(PackedCollection, int, double, double, Random)} does.
	 *
	 * <p>The selection runs through the same path as the static form, but reads this generator's
	 * own temperature collection and writes into a collection the generator owns, the selected
	 * position of a greedy selection or the probabilities of a draw, so that neither form of
	 * selection allocates a destination for every token. The generator holds no compiled
	 * operation: instruction set reuse matches each selection to the kernel already compiled.</p>
	 *
	 * @param logits    logit collection, whose first {@code vocabSize} entries are considered
	 * @param vocabSize number of entries to consider
	 * @param random    random number generator (null = greedy)
	 * @return selected token index, or {@code -1} when there are no entries to consider
	 * @throws IllegalStateException if sampling finds no entry with a positive probability
	 */
	protected int sampleToken(PackedCollection logits, int vocabSize, Random random) {
		if (vocabSize == 0) return -1;

		boolean greedy = isGreedy(getTemperature(), random);
		return sampleToken(logits, vocabSize, greedy, temperature, getTopP(), random,
				selection(greedy ? 1 : vocabSize));
	}

	/**
	 * Returns the first {@code size} entries of the collection this generator's selections write
	 * into, replacing it with a larger one when it holds fewer.
	 *
	 * @param size the number of entries the selection writes
	 * @return a collection of {@code size} entries, owned by this generator
	 */
	private PackedCollection selection(int size) {
		if (selection == null || selection.getMemLength() < size) {
			Destroyable.destroy(selection);
			selection = new PackedCollection(size);
		}

		return selection.getMemLength() == size ? selection
				: selection.range(new TraversalPolicy(size), 0);
	}

	/**
	 * Returns whether a token is selected greedily rather than sampled.
	 *
	 * @param temperature the sampling temperature
	 * @param random      the source of randomness, or null
	 * @return whether the most probable token is selected
	 */
	private static boolean isGreedy(double temperature, Random random) {
		return temperature <= 0.0 || random == null;
	}

	/**
	 * Compiles the greedy selection of {@code sampleToken}: the position of the
	 * largest of {@code vocabSize} logits, the first of any that tie. The selection is optimized
	 * before it is compiled, so {@link Process#optimize()} decides its kernels.
	 *
	 * @param vocabSize number of entries the operation considers
	 * @return the compiled operation, taking the logits as its argument
	 */
	private static Evaluable<PackedCollection> greedySelection(int vocabSize) {
		return (Evaluable<PackedCollection>) Process.optimized(Ops.o().indexOfMax(Ops.o().x(vocabSize))).get();
	}

	/**
	 * Compiles the distribution {@code sampleToken} draws from: the softmax of
	 * {@code vocabSize} logits divided by the temperature. The temperature is an argument, so one
	 * kernel serves every temperature.
	 *
	 * @param vocabSize number of entries the operation considers
	 * @return the compiled operation, taking the logits and the temperature as its arguments
	 */
	static Evaluable<PackedCollection> distribution(int vocabSize) {
		Ops ops = Ops.o();
		return (Evaluable<PackedCollection>) Process.optimized(
				ops.logSoftmax(ops.x(1, vocabSize).divide(ops.y(1))).exp()).get();
	}

	/**
	 * Draws a token from a distribution, restricted to its nucleus: the smallest set of most probable
	 * tokens whose cumulative probability reaches {@code topP}. The draw is scaled to the total
	 * probability of the nucleus, so the probabilities are used as the device computed them. The
	 * source of randomness, and with it the choice, is the host's.
	 *
	 * @param probabilities the probability of every token
	 * @param topP          nucleus sampling threshold (1.0 = no filtering)
	 * @param random        random number generator
	 * @return the drawn token, which has a positive probability
	 * @throws IllegalStateException if no token has a positive probability, as when a logit is not a
	 *                               number
	 */
	static int draw(PackedCollection probabilities, double topP, Random random) {
		double[] probs = probabilities.toArray();
		double total = 1.0;

		if (topP < 1.0) {
			Integer[] ranked = new Integer[probs.length];
			Arrays.setAll(ranked, i -> i);
			Arrays.sort(ranked, (a, b) -> Double.compare(probs[b], probs[a]));

			int size = 0;
			total = 0.0;
			while (size < ranked.length && !(total >= topP)) {
				total += probs[ranked[size++]];
			}

			for (int i = size; i < ranked.length; i++) {
				probs[ranked[i]] = 0.0;
			}
		}

		double r = random.nextDouble() * total;
		double cumulative = 0.0;
		int last = -1;
		for (int i = 0; i < probs.length; i++) {
			if (probs[i] > 0.0) last = i;
			cumulative += probs[i];
			if (r < cumulative) return i;
		}

		if (last < 0) {
			throw new IllegalStateException("The logits do not define a distribution to sample from");
		}

		return last;
	}

	/**
	 * Samples a token from logits using temperature scaling and nucleus (top-p) filtering.
	 *
	 * <p>Greedy selection (a temperature that is not positive, or no source of randomness) finds
	 * the largest logit on the device and reads back only its position. Any other selection computes
	 * the probability of every token on the device, reads the probabilities back and
	 * {@link #draw(PackedCollection, double, Random) draws} the token.</p>
	 *
	 * <p>Each call builds its operation anew and releases it before returning. The shared
	 * instruction cache matches the operation by signature to the kernel the first call compiled,
	 * and releasing an operation leaves shared instructions in place, so a caller choosing one token
	 * per step compiles the selection only once, without holding on to it. The collection the
	 * selection is written into, and the temperature a draw divides by, are created for the call;
	 * a generator supplies its own through {@link #sampleToken(PackedCollection, int, Random)}.</p>
	 *
	 * @param logits      logit collection of shape (vocabSize)
	 * @param vocabSize   number of entries to consider
	 * @param temperature scaling factor (0 = greedy argmax)
	 * @param topP        nucleus sampling threshold (1.0 = no filtering)
	 * @param random      random number generator (null = greedy)
	 * @return selected token index, or {@code -1} when there are no entries to consider
	 * @throws IllegalStateException if sampling finds no entry with a positive probability, as when
	 *                               a logit is not a number
	 */
	public static int sampleToken(PackedCollection logits, int vocabSize,
								  double temperature, double topP, Random random) {
		if (vocabSize == 0) return -1;

		boolean greedy = isGreedy(temperature, random);
		try (PackedCollection scale = PackedCollection.of(temperature);
			 PackedCollection destination = new PackedCollection(greedy ? 1 : vocabSize)) {
			return sampleToken(logits, vocabSize, greedy, scale, topP, random, destination);
		}
	}

	/**
	 * Selects a token, the one computation behind both public forms of {@code sampleToken}. A
	 * greedy selection finds the largest logit on the device and reads back only its position.
	 * Any other selection computes the probability of every token on the device, reads the
	 * probabilities back and {@link #draw(PackedCollection, double, Random) draws} the token. Either
	 * is written into {@code destination}. The operation is built for this call and released before
	 * it returns.
	 *
	 * @param logits      logit collection, whose first {@code vocabSize} entries, at least one, are
	 *                    considered
	 * @param vocabSize   number of entries to consider
	 * @param greedy      whether to select the most probable token rather than draw one
	 * @param temperature single-element collection holding the temperature a draw divides the
	 *                    logits by
	 * @param topP        nucleus sampling threshold (1.0 = no filtering)
	 * @param random      random number generator, used only by a draw
	 * @param destination the collection the selection is written into: one entry for a greedy
	 *                    selection, {@code vocabSize} for a draw
	 * @return selected token index
	 * @throws IllegalStateException if a draw finds no entry with a positive probability
	 */
	private static int sampleToken(PackedCollection logits, int vocabSize, boolean greedy,
								   PackedCollection temperature, double topP, Random random,
								   PackedCollection destination) {
		PackedCollection considered = logits.range(new TraversalPolicy(vocabSize), 0);
		Evaluable<PackedCollection> operation = greedy ? greedySelection(vocabSize) : distribution(vocabSize);

		try {
			if (greedy) return (int) operation.into(destination).evaluate(considered).toDouble(0);
			return draw(operation.into(destination.each()).evaluate(considered, temperature), topP, random);
		} finally {
			Destroyable.destroy(operation);
		}
	}

	/**
	 * Builds an operation that a generation step runs on a fixed number of values known only at
	 * that step: the attribute values of a token to embed into a model input, or the bounds of the
	 * tokens the step permits, by which its logits are filtered. The computation is compiled once,
	 * with the values as a kernel argument, and reused for every step: one built from the values as
	 * literals would be a different program per distinct token, which is the cost every
	 * autoregressive model would otherwise pay each step. The compiled operation assigns
	 * the result directly into {@code destination}, so no intermediate result is copied
	 * through the host. The computation may read other collections too, such as an embedding table
	 * or the output of a compiled model, whose contents are read each time the operation runs.
	 *
	 * <p>The loader owns the value buffer and the compiled operation it creates, and
	 * {@link TokenLoader#destroy() destroying} it releases them; {@code destination} remains the
	 * caller's, and so is the loader: the generator that creates it releases it.</p>
	 *
	 * @param <T>         the type a step supplies its values as, such as the token type
	 * @param destination the collection the result is written into, such as a model input
	 * @param values      how many values a step packs
	 * @param pack        writes a step's values into a collection of {@code values} elements
	 * @param computation builds the result, such as an embedding, from the values behind the given
	 *                    producer
	 * @return a loader that computes {@code destination} from the values of a step
	 */
	public static <T> TokenLoader<T> tokenLoader(PackedCollection destination, int values,
												 BiConsumer<T, PackedCollection> pack,
												 Function<Producer<PackedCollection>, Producer<PackedCollection>> computation) {
		Ops ops = Ops.o();
		PackedCollection tokenValues = new PackedCollection(values);
		TraversalPolicy shape = ops.shape(destination.getShape().getTotalSize());
		Runnable load = Process.optimized(ops.a(ops.cp(destination.reshape(shape)),
				ops.c(computation.apply(ops.cp(tokenValues))).reshape(shape))).get();

		return new TokenLoader<>() {
			@Override
			public void accept(T token) {
				pack.accept(token, tokenValues);
				load.run();
			}

			@Override
			public void destroy() {
				Try.runAll(List.<Runnable>of(
						() -> Destroyable.destroy(load),
						tokenValues::destroy));
			}
		};
	}

	/**
	 * Computes a collection, such as a model input, from the values of one generation step, as
	 * created by {@link #tokenLoader}, and releases the resources it computes with when destroyed.
	 *
	 * @param <T> the type a step supplies its values as, such as the token type
	 */
	public interface TokenLoader<T> extends Consumer<T>, Destroyable {
	}

	/**
	 * Creates an {@code AutoregressiveModel<Integer>} from a compiled transformer model.
	 *
	 * <p>This factory method creates an autoregressive model that:</p>
	 * <ul>
	 *   <li>Advances the position on the device for each generation step</li>
	 *   <li>Copies token embeddings into a reusable input buffer</li>
	 *   <li>Executes the compiled model's forward pass for logits</li>
	 *   <li>Samples the next token using temperature scaling, softmax, and optional nucleus
	 *       (top-p) filtering</li>
	 * </ul>
	 *
	 * <p>The returned model owns the input buffer and temperature created
	 * here, so {@link #destroy()} releases them; {@code model}, {@code position} and the
	 * embeddings returned by {@code tokenEmbed} remain the caller's.</p>
	 *
	 * @param model      the compiled transformer model
	 * @param position   single-element collection that {@code model} reads as the sequence
	 *                   position, maintained on the device by {@link #reset()}/{@link #advance()}
	 * @param tokenEmbed function that returns the embedding for a given token ID
	 * @return a new {@code AutoregressiveModel<Integer>} ready for generation
	 */
	public static AutoregressiveModel<Integer> of(CompiledModel model, PackedCollection position,
												 IntFunction<PackedCollection> tokenEmbed) {
		return of(model, position, tokenEmbed, new Random());
	}

	/**
	 * Creates an {@code AutoregressiveModel<Integer>} from a compiled transformer model with a
	 * caller-supplied source of randomness, so that sampling is reproducible. The three-argument
	 * {@link #of(CompiledModel, PackedCollection, IntFunction)} form delegates here with a fresh,
	 * unseeded {@link Random}.
	 *
	 * <p>Sampling matches {@link SlidingWindowAutoregressiveModel}: both route the raw model output
	 * through {@link #sampleToken(PackedCollection, int, Random)}, so the two generators sample
	 * identically from the same logits under the same temperature, top-p and seed.</p>
	 *
	 * <p>The returned model owns the input buffer and temperature created here, so
	 * {@link #destroy()} releases them; {@code model}, {@code position} and the
	 * embeddings returned by {@code tokenEmbed} remain the caller's.</p>
	 *
	 * @param model      the compiled transformer model
	 * @param position   single-element collection that {@code model} reads as the sequence position
	 * @param tokenEmbed function that returns the embedding for a given token ID
	 * @param random     the source of randomness for positive temperatures
	 * @return a new {@code AutoregressiveModel<Integer>} ready for generation
	 */
	public static AutoregressiveModel<Integer> of(CompiledModel model, PackedCollection position,
												 IntFunction<PackedCollection> tokenEmbed, Random random) {
		PackedCollection in = new PackedCollection(model.getInputShape());
		int vocabSize = model.getOutputShape().getTotalSize();

		PackedCollection temperature = new PackedCollection(1);

		return new AutoregressiveModel<>(position, temperature) {
			@Override
			protected void load(Integer t) {
				in.setFrom(0, tokenEmbed.apply(t), 0, model.getInputShape().getTotalSize());
			}

			@Override
			protected PackedCollection forward() {
				return model.forward(in);
			}

			@Override
			protected Integer sample(PackedCollection logits) {
				return sampleToken(logits, vocabSize, random);
			}

			@Override
			public void destroy() {
				Try.runAll(List.<Runnable>of(
						super::destroy,
						in::destroy,
						temperature::destroy));
			}
		};
	}

}
