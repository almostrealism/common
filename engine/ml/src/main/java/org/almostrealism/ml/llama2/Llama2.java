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

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.ml.AttentionFeatures;
import org.almostrealism.ml.AutoregressiveModel;
import org.almostrealism.ml.BPE;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Llama2 transformer implementation using the AR compute pipeline.
 *
 * <p>Loads a binary checkpoint in the llama2.c format and constructs
 * an {@link AutoregressiveModel} backed by the {@link AttentionFeatures}
 * building blocks. Supports greedy and temperature-based sampling with
 * BPE tokenization.</p>
 *
 * <p>An instance owns what it builds to generate with: {@link #destroy()} releases the generator,
 * then the compiled transformer, the transformer it was compiled from, and the caches and position
 * they read. The checkpoint weights, which the transformer's layers borrow, are not released. An
 * instance cannot generate after it is destroyed; destroying it again is harmless.</p>
 *
 * @author Michael Murray
 * @see Llama2Config
 * @see Llama2Weights
 * @see AutoregressiveModel
 */
public class Llama2 implements AttentionFeatures, ConsoleFeatures, Destroyable {
	static {
		System.setProperty("AR_HARDWARE_OFF_HEAP_SIZE", "0");
		System.setProperty("AR_EXPRESSION_WARNINGS", "disabled");
		System.setProperty("AR_GRAPH_PROPAGATION_WARNINGS", "disabled");
	}

	/** Classpath location of the model asset defining the Llama 2 forward pass. */
	private static final String LLAMA2_ASSET = "/pdsl/llama2.pdsl";

	/** Configuration hyperparameters read from the checkpoint header. */
	private Llama2Config config;

	/** All weight tensors loaded from the checkpoint file. */
	private Llama2Weights weights;

	/** Vocabulary strings indexed by token ID. */
	private String[] vocab;

	/** BPE merge scores indexed by token ID; higher scores indicate preferred merges. */
	private float[] vocabScores;

	/** The sequence position the transformer reads, created by {@link #model}. */
	@Owned(order = 3)
	private PackedCollection position;

	/**
	 * The key caches of every layer, {@link Llama2Config#keyValueCacheShape() stacked} along a
	 * leading layer axis, created by {@link #model} for the transformer to write and read.
	 */
	@Owned(order = 3)
	private PackedCollection keyCaches;

	/** The value caches of every layer, laid out as {@link #keyCaches} are. */
	@Owned(order = 3)
	private PackedCollection valueCaches;

	/**
	 * The transformer {@link #compiled} was compiled from, created by {@link #model}. Its layers
	 * hold the buffers the build allocated, and borrow the checkpoint weights.
	 */
	@Owned(order = 2)
	private Model transformer;

	/** The compiled transformer the generator decodes with, created by {@link #model}. */
	@Owned(order = 1)
	private CompiledModel compiled;

	/** The compiled autoregressive model used for inference. */
	@Owned
	private AutoregressiveModel<Integer> model;

	/** Performance profile for tracking kernel execution times. */
	private OperationProfile profile;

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

		Llama2 llama = new Llama2(checkpoint);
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
	 * @throws IOException if the checkpoint or tokenizer cannot be read
	 */
	public Llama2(String checkpoint) throws IOException {
		this(checkpoint, "tokenizer.bin");
	}

	/**
	 * Loads a Llama2 model from a binary checkpoint and tokenizer. If the generator cannot be
	 * built, what was created for it is released before the failure propagates.
	 *
	 * @param checkpoint path to the checkpoint file
	 * @param tokenizer  path to the tokenizer binary file
	 * @throws IOException if the checkpoint or tokenizer cannot be read
	 */
	public Llama2(String checkpoint, String tokenizer) throws IOException {
		long start = System.currentTimeMillis();

		try (FileChannel fileChannel = FileChannel.open(Paths.get(checkpoint), StandardOpenOption.READ)) {
			ByteBuffer bb = fileChannel.map(FileChannel.MapMode.READ_ONLY, 0, fileChannel.size());
			bb.order(ByteOrder.LITTLE_ENDIAN);

			config = new Llama2Config(bb);
			weights = new Llama2Weights(config, bb);
			log("Loaded weights in " + (System.currentTimeMillis() - start) + "ms");
		}

		// Load the tokenizer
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

		profile = new OperationProfile();
		Destroyable.initialize(this, llama -> llama.model = llama.model(profile));
	}

	/**
	 * Returns the profiling data collected during inference.
	 */
	public OperationProfile getProfile() { return profile; }

	/**
	 * Returns the generator {@link #run} decodes with, which {@link #destroy()} releases.
	 *
	 * @return the autoregressive model built from the checkpoint
	 */
	public AutoregressiveModel<Integer> getAutoregressiveModel() { return model; }

	/**
	 * Sets the sampling temperature.
	 *
	 * @param temperature 0.0 for greedy decoding, higher values for more randomness
	 */
	public void setTemperature(double temperature) {
		model.setTemperature(temperature);
	}

	/**
	 * Constructs the autoregressive model from the loaded weights.
	 *
	 * <p>The forward-pass structure — the stack of pre-norm transformer layers, the final
	 * RMSNorm and the vocabulary projection — is defined by the {@value #LLAMA2_ASSET} model
	 * asset; this method binds the flat checkpoint tensors and the position, builds the model and
	 * compiles it, then looks up each token's embedding row as the model's input.</p>
	 *
	 * <p>The position, the key and value caches, the transformer and its compiled form created here
	 * belong to this instance, which releases them in {@link #destroy()}.</p>
	 *
	 * @param profile      the operation profile to record timing data
	 * @param requirements optional compute requirements (e.g., GPU)
	 * @return the compiled autoregressive model
	 */
	protected AutoregressiveModel<Integer> model(OperationProfile profile, ComputeRequirement... requirements) {
		position = new PackedCollection(1);
		keyCaches = new PackedCollection(config.keyValueCacheShape());
		valueCaches = new PackedCollection(config.keyValueCacheShape());
		keyCaches.clear();
		valueCaches.clear();

		Map<String, Object> args = new HashMap<>();
		args.put("settings", config.toPdslSettings());
		args.putAll(weights.toPdslArguments());
		args.put("position", p(position));
		args.put("key_caches", keyCaches);
		args.put("value_caches", valueCaches);

		PdslLoader loader = new PdslLoader();
		transformer = loader.buildModel(loader.parseResource(LLAMA2_ASSET), "llama2",
				shape(1, config.dim), args, requirements);

		compiled = transformer.compile(false, profile);
		return AutoregressiveModel.of(compiled, position,
				t -> weights.tokenEmbeddings.range(shape(config.dim), t * config.dim));
	}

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
