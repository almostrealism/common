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

package org.almostrealism.ml.llama2;

import io.almostrealism.error.Try;
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.io.Console;
import org.almostrealism.ml.AutoregressiveModel;
import org.almostrealism.ml.BPE;
import org.almostrealism.ml.CheckpointDecoder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Llama2 transformer implementation using the AR compute pipeline.
 *
 * <p>Loads a binary checkpoint in the llama2.c format and decodes it with
 * {@code /pdsl/llama2.pdsl}, driven one token at a time by an {@link AutoregressiveModel}.
 * Supports greedy and temperature-based sampling with BPE tokenization.</p>
 *
 * <p>The checkpoint is read by {@link #load(String, String)}, so unlike other {@link CheckpointDecoder}s it is owned
 * here: {@link #destroy()} releases it together with the compiled decoder.</p>
 *
 * <p>An instance owns what it builds to generate with: {@link #destroy()} releases the generator,
 * then the compiled transformer, the transformer it was compiled from, and the caches and position
 * they read, and finally the checkpoint. An instance cannot generate after it is destroyed;
 * destroying it again is harmless.</p>
 *
 * @author Michael Murray
 * @see Llama2Config
 * @see Llama2Weights
 * @see AutoregressiveModel
 */
public class Llama2 extends CheckpointDecoder<Llama2Config, Llama2Weights> {
	static {
		System.setProperty("AR_HARDWARE_OFF_HEAP_SIZE", "0");
		System.setProperty("AR_EXPRESSION_WARNINGS", "disabled");
		System.setProperty("AR_GRAPH_PROPAGATION_WARNINGS", "disabled");
	}

	/** Vocabulary strings indexed by token ID. */
	private String[] vocab;

	/** BPE merge scores indexed by token ID; higher scores indicate preferred merges. */
	private float[] vocabScores;

	/** Performance profile for tracking kernel execution times. */
	private final OperationProfile profile;

	/**
	 * Entry point for standalone inference.
	 *
	 * @param args checkpoint path (optional), prompt (optional)
	 * @throws IOException if the checkpoint or tokenizer cannot be read
	 */
	public static void main(String[] args) throws IOException {
		int steps = 256;

		String checkpoint = args.length > 0 ? args[0] : "stories110M.bin";
		String prompt = args.length > 1 ? args[1] : null;

		Llama2 llama = Llama2.load(checkpoint);
		llama.setTemperature(0.0);

		long duration = llama.run(steps, prompt,
				token -> Console.root().println(String.valueOf(token)));

		Console.root().println("\ntokens per second: " + ((steps - 1) / (double) duration * 1000));
		llama.getProfile().print();

		Console.root().println("Done");
	}

	/**
	 * Loads a Llama2 model from a binary checkpoint, looking for
	 * {@code tokenizer.bin} in the current working directory.
	 *
	 * @param checkpoint path to the checkpoint file
	 * @return the model, which owns the checkpoint it read
	 * @throws IOException if the checkpoint or tokenizer cannot be read
	 */
	public static Llama2 load(String checkpoint) throws IOException {
		return load(checkpoint, "tokenizer.bin");
	}

	/**
	 * Loads a Llama2 model from a binary checkpoint and tokenizer. The model owns the checkpoint it
	 * reads: if the decoder cannot be compiled or the tokenizer cannot be read, the checkpoint is
	 * released before the failure is rethrown.
	 *
	 * @param checkpoint path to the checkpoint file
	 * @param tokenizer  path to the tokenizer binary file
	 * @return the model, which owns the checkpoint it read
	 * @throws IOException if the checkpoint or tokenizer cannot be read
	 */
	public static Llama2 load(String checkpoint, String tokenizer) throws IOException {
		Llama2Weights weights = Llama2Weights.read(checkpoint);

		try {
			return new Llama2(weights, tokenizer, new OperationProfile());
		} catch (IOException | RuntimeException | Error e) {
			Try.runAfterFailure(e, weights::destroy);
			throw e;
		}
	}

	/**
	 * Builds and compiles the decoder of a checkpoint, then reads the tokenizer. If the tokenizer
	 * cannot be read, the compiled decoder is released before the failure is rethrown; the
	 * checkpoint is released by the caller that read it, such as {@link #load(String, String)}.
	 *
	 * @param weights   the checkpoint, owned and released by this decoder once it is constructed
	 * @param tokenizer path to the tokenizer binary file
	 * @param profile   the profile to record the compiled operations in
	 * @throws IOException if the tokenizer cannot be read
	 */
	protected Llama2(Llama2Weights weights, String tokenizer, OperationProfile profile) throws IOException {
		super(weights.getConfig(), weights, profile);
		this.profile = profile;

		try {
			readTokenizer(tokenizer);
		} catch (IOException | RuntimeException | Error e) {
			Try.runAfterFailure(e, super::destroy);
			throw e;
		}
	}

	/**
	 * Reads the vocabulary and its BPE merge scores from a tokenizer binary file.
	 *
	 * @param tokenizer path to the tokenizer binary file
	 * @throws IOException if the file cannot be read
	 */
	private void readTokenizer(String tokenizer) throws IOException {
		vocab = new String[config.vocabSize];
		vocabScores = new float[config.vocabSize];

		try (FileChannel channel = FileChannel.open(Paths.get(tokenizer), StandardOpenOption.READ)) {
			ByteBuffer bb = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
			bb.order(ByteOrder.LITTLE_ENDIAN);

			bb.getInt(); // skip max token length
			for (int i = 0; i < config.vocabSize; i++) {
				vocabScores[i] = bb.getFloat();
				int len = bb.getInt();
				byte[] bytes = new byte[len];
				bb.get(bytes);
				vocab[i] = new String(bytes);
			}
		}
	}

	/**
	 * Returns the profiling data collected during inference.
	 *
	 * @return the profile the decoder was compiled with
	 */
	public OperationProfile getProfile() { return profile; }

	/**
	 * Releases the compiled decoder, as {@link CheckpointDecoder#destroy()} does, and then the
	 * checkpoint this decoder read; both releases are attempted even when the first fails. A
	 * repeated call is harmless.
	 */
	@Override
	public void destroy() {
		Try.runAll(List.<Runnable>of(super::destroy, weights::destroy));
	}

	/** Returns {@code llama2}. @return the model's name */
	@Override
	protected String modelName() { return "llama2"; }

	/**
	 * Runs autoregressive generation.
	 *
	 * @param steps  maximum number of tokens to generate
	 * @param prompt optional text prompt (null for unconditional generation)
	 * @param output callback for each generated token string
	 * @return generation duration in milliseconds (excluding first token)
	 */
	public long run(int steps, String prompt, Consumer<String> output) {
		if (steps <= 0 || steps > config.seqLen) {
			steps = config.seqLen;
		}

		// Build prompt with BOS as the first token so that the model
		// always processes BOS at position 0 (matching llama2.c behavior
		// and the AutoregressiveModel contract used by Qwen3).
		int[] rawTokens = new int[config.seqLen];
		rawTokens[0] = 1; // BOS
		int tokenCount = 1;
		if (prompt != null) {
			int[] textTokens = new int[config.seqLen];
			int textCount = BPE.encode(prompt, vocab, vocabScores, config.vocabSize, textTokens);
			System.arraycopy(textTokens, 0, rawTokens, 1, textCount);
			tokenCount += textCount;
		}
		Integer[] allTokens = Arrays.stream(rawTokens).boxed().toArray(Integer[]::new);

		long start = 0;
		int next;
		int token = 1;

		model.reset();
		model.setCurrentToken(1);
		model.setPrompt(allTokens, tokenCount);

		output.accept("<s>\n");
		while (model.getCurrentStep() < steps) {
			next = model.next();

			// Only output tokens generated after the prompt phase
			if (model.getCurrentStep() > tokenCount) {
				String tokenStr = (token == 1 && vocab[next].charAt(0) == ' ')
						? vocab[next].substring(1) : vocab[next];
				output.accept(tokenStr);
			}

			token = next;

			if (start == 0 && model.getCurrentStep() > tokenCount) {
				start = System.currentTimeMillis();
			}
		}

		return start == 0 ? 0 : System.currentTimeMillis() - start;
	}
}
