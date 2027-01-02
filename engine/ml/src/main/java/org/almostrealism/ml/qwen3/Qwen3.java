package org.almostrealism.ml.qwen3;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationProfile;
import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.ml.AttentionFeatures;
import org.almostrealism.ml.AutoregressiveModel;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Qwen3 language model implementation using the Almost Realism framework.
 *
 * <p>This class implements the Qwen3 transformer architecture with full support for
 * autoregressive text generation. It loads model weights from protobuf format
 * (exported via extract_qwen3_weights.py) and provides a high-level API for
 * text generation.</p>
 *
 * <h2>Architecture Details (Qwen3-4B-Instruct)</h2>
 * <table>
 * <caption>Qwen3 Model Parameters</caption>
 *   <tr><th>Parameter</th><th>Value</th></tr>
 *   <tr><td>Transformer Layers</td><td>36</td></tr>
 *   <tr><td>Model Dimension</td><td>3584</td></tr>
 *   <tr><td>FFN Hidden Dimension</td><td>11008</td></tr>
 *   <tr><td>Query Heads</td><td>32</td></tr>
 *   <tr><td>KV Heads (GQA)</td><td>8</td></tr>
 *   <tr><td>Head Dimension</td><td>112</td></tr>
 *   <tr><td>Vocabulary Size</td><td>151,669</td></tr>
 *   <tr><td>Context Length</td><td>128K</td></tr>
 *   <tr><td>RoPE Theta</td><td>1,000,000</td></tr>
 * </table>
 *
 * <h2>Key Features</h2>
 * <ul>
 *   <li><strong>Grouped Query Attention (GQA):</strong> 4:1 query-to-KV head ratio for efficiency</li>
 *   <li><strong>QK-Normalization:</strong> Per-head normalization for training stability</li>
 *   <li><strong>SwiGLU FFN:</strong> Gated linear unit with SiLU activation</li>
 *   <li><strong>RoPE:</strong> Rotary embeddings with 1M base frequency for extended context</li>
 *   <li><strong>Shared Embeddings:</strong> Input and output embeddings are tied</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Load model from protobuf weights
 * Qwen3 model = new Qwen3("/path/to/weights", "/path/to/tokenizer.bin");
 *
 * // Configure generation
 * model.setTemperature(0.7);  // 0.0 for greedy, higher for more creativity
 *
 * // Generate text
 * model.run(256, "Once upon a time", token -> System.out.print(token));
 *
 * // View performance metrics
 * model.getProfile().print();
 * }</pre>
 *
 * <h2>Weight Loading</h2>
 * <p>Weights are loaded via {@link StateDictionary} from protobuf files exported using
 * the provided Python script. The configuration can be explicitly provided or inferred
 * from weight shapes.</p>
 *
 * @see StateDictionary
 * @see Qwen3Config
 * @see Qwen3Tokenizer
 * @see AttentionFeatures
 * @author Michael Murray
 */
public class Qwen3 implements AttentionFeatures, ConsoleFeatures, Destroyable {
	static {
		// Disable off-heap memory allocation for simplicity
		System.setProperty("AR_HARDWARE_OFF_HEAP_SIZE", "0");
		// Suppress warnings for cleaner output
		System.setProperty("AR_EXPRESSION_WARNINGS", "disabled");
		System.setProperty("AR_GRAPH_PROPAGATION_WARNINGS", "disabled");
	}

	/** Model hyperparameters, either explicitly provided or inferred from weight shapes. */
	private Qwen3Config config;

	/** Weight tensors loaded from the protobuf checkpoint directory. */
	private StateDictionary stateDict;

	/** Byte-level BPE tokenizer specific to the Qwen3 vocabulary. */
	private Qwen3Tokenizer tokenizer;

	/** The autoregressive inference model managing the generation loop. */
	private AutoregressiveModel<Integer> model;

	/** Performance profile node for tracking per-operation execution times. */
	private OperationProfileNode profile;

	/** The compiled transformer model ready for forward-pass execution. */
	private CompiledModel compiledModel;

	/**
	 * The transformer {@link #compiledModel} was compiled from. Its layers hold the buffers and
	 * routing state the build allocated, and borrow the checkpoint's weights, so destroying it
	 * releases what this instance's build created and leaves the {@link StateDictionary} alive.
	 */
	private Model transformer;

	/** A single-element collection holding the current generation position index. */
	private PackedCollection position;

	/**
	 * The key caches of every decoder layer, {@link Qwen3Config#keyValueCacheShape() stacked} along
	 * a leading layer axis: created with the transformer, which writes and reads them, and released
	 * with it by {@link #destroy()}.
	 */
	private PackedCollection keyCaches;

	/** The value caches of every decoder layer, laid out as {@link #keyCaches} are. */
	private PackedCollection valueCaches;

	/**
	 * Main entry point for running Qwen3 from command line.
	 *
	 * Usage: java Qwen3 [checkpoint_path] [prompt]
	 */
	public static void main(String[] args) throws IOException {
		int steps = 256;

		String checkpoint = args.length > 0 ? args[0] : "qwen3-4B.bin";
		String tokenizer = args.length > 1 ? args[1] : "tokenizer.bin";
		String prompt = args.length > 2 ? args[2] : null;

		Console.root().println("Loading Qwen3 model from: " + checkpoint);
		Qwen3 qwen = new Qwen3(checkpoint, tokenizer);
		qwen.setTemperature(0.7);

		Console.root().println("Generating " + steps + " tokens...");
		long duration = qwen.run(steps, prompt,
				token -> Console.root().println(String.valueOf(token)));

		Console.root().println("\n\nTokens per second: " + String.format("%.2f", (steps - 1) / (double) duration * 1000));
		qwen.getProfile().print();

		Console.root().println("Done");
	}

	/**
	 * Load Qwen3 model from StateDictionary (protobuf format from Hugging Face).
	 *
	 * This constructor is for loading weights extracted using extract_qwen3_weights.py.
	 * The configuration is inferred from the weight shapes if not provided.
	 *
	 * @param weightsDirectory Directory containing protobuf weight files
	 * @param tokenizerPath Path to tokenizer files (or null to skip)
	 * @throws IOException If weight or tokenizer loading fails
	 */
	public Qwen3(String weightsDirectory, String tokenizerPath) throws IOException {
		this(weightsDirectory, tokenizerPath, null);
	}

	/**
	 * Load Qwen3 model from StateDictionary with explicit config.
	 *
	 * @param weightsDirectory Directory containing protobuf weight files
	 * @param tokenizerPath Path to tokenizer files (or null to skip)
	 * @param config Explicit configuration (or null to infer from weights)
	 * @throws IOException If weight or tokenizer loading fails
	 */
	public Qwen3(String weightsDirectory, String tokenizerPath, Qwen3Config config) throws IOException {
		long start = System.currentTimeMillis();

		// Load state dictionary
		log("Loading weights from: " + weightsDirectory);
		this.stateDict = new StateDictionary(weightsDirectory);

		// Infer or validate config
		if (config == null) {
			log("Inferring configuration from weight shapes...");
			config = inferConfigFromWeights(stateDict);
		}
		this.config = config;
		log("Config: " + config);
		config.validate();

		log("Loaded weights in " + (System.currentTimeMillis() - start) + "ms");

		// Load tokenizer if provided
		if (tokenizerPath != null) {
			this.tokenizer = new Qwen3Tokenizer(tokenizerPath);
			log("Loaded tokenizer with " + tokenizer.getVocabSize() + " tokens");
		} else {
			warn("No tokenizer provided. Model can only run with token IDs.");
			this.tokenizer = null;
		}

		// Create the model with profiling
		profile = new OperationProfileNode("qwen3");
		model = model(profile);
		log("Model initialized");
	}

	/**
	 * Infer Qwen3 configuration from StateDictionary weight shapes.
	 */
	private static Qwen3Config inferConfigFromWeights(StateDictionary stateDict) {
		// Get embedding shape to determine dim and vocabSize
		PackedCollection embeddings = stateDict.get("model.embed_tokens.weight");
		if (embeddings == null) {
			throw new IllegalArgumentException("Cannot find model.embed_tokens.weight in StateDictionary");
		}

		int vocabSize = embeddings.getShape().length(0);
		int dim = embeddings.getShape().length(1);

		// Count layers
		int layerCount = 0;
		while (stateDict.containsKey("model.layers." + layerCount + ".input_layernorm.weight")) {
			layerCount++;
		}

		// Get head count from q_norm shape
		PackedCollection qNorm = stateDict.get("model.layers.0.self_attn.q_norm.weight");
		if (qNorm == null) {
			throw new IllegalArgumentException("Cannot find QK-Norm weights");
		}
		int headCount = qNorm.getShape().length(0);

		// Get KV head count
		PackedCollection kNorm = stateDict.get("model.layers.0.self_attn.k_norm.weight");
		int kvHeadCount = kNorm.getShape().length(0);

		// Get hidden dim from FFN
		PackedCollection w1 = stateDict.get("model.layers.0.mlp.gate_proj.weight");
		int hiddenDim = w1.getShape().length(0);

		// Use default values for seqLen (128K) and sharedWeights
		int seqLen = 131072;  // 128K
		boolean sharedWeights = !stateDict.containsKey("lm_head.weight") ||
				stateDict.get("lm_head.weight") == stateDict.get("model.embed_tokens.weight");
		double ropeTheta = 1000000.0;

		Console.root().println("Inferred config: dim=" + dim + ", hiddenDim=" + hiddenDim +
				", layers=" + layerCount + ", heads=" + headCount + "/" + kvHeadCount +
				", vocab=" + vocabSize);

		return new Qwen3Config(dim, hiddenDim, layerCount, headCount, kvHeadCount,
				vocabSize, seqLen, sharedWeights, ropeTheta);
	}

	/**
	 * Constructor for testing with custom configuration and weights.
	 *
	 * @param config Model configuration
	 * @param stateDict StateDictionary containing model weights
	 * @param tokenizer Tokenizer instance
	 */
	public Qwen3(Qwen3Config config, StateDictionary stateDict, Qwen3Tokenizer tokenizer) {
		this.config = config;
		this.stateDict = stateDict;
		this.tokenizer = tokenizer;
		this.profile = new OperationProfileNode("qwen3");
		this.model = model(profile);
	}

	/**
	 * Returns the tokenizer used by this model.
	 *
	 * @return the Qwen3-specific tokenizer
	 */
	public Qwen3Tokenizer getTokenizer() {
		return tokenizer;
	}

	/**
	 * Returns the operation profile node for performance analysis.
	 *
	 * @return the profile node accumulated during model execution
	 */
	public OperationProfileNode getProfile() {
		return profile;
	}

	/**
	 * Returns the model configuration hyperparameters.
	 *
	 * @return the Qwen3 configuration
	 */
	public Qwen3Config getConfig() {
		return config;
	}

	/**
	 * Sets the sampling temperature for token selection.
	 *
	 * @param temperature 0.0 for greedy decoding; higher values increase randomness
	 */
	public void setTemperature(double temperature) {
		model.setTemperature(temperature);
	}

	/**
	 * For testing: Get the autoregressive model to access internals.
	 */
	public AutoregressiveModel<Integer> getAutoregressiveModel() {
		return model;
	}

	/**
	 * For testing: Get the token embeddings.
	 */
	public PackedCollection getTokenEmbeddings() {
		return stateDict.get("model.embed_tokens.weight");
	}

	/**
	 * For testing: Get the compiled model to inspect raw logits.
	 */
	public CompiledModel getCompiledModel() {
		return compiledModel;
	}

	/**
	 * For testing: Get the position collection to manually control position.
	 */
	public PackedCollection getPosition() {
		return position;
	}

	/**
	 * Build the transformer from the PDSL model file the configuration
	 * {@link Qwen3Config#pdslModel names}: {@code /pdsl/qwen3.pdsl} for a checkpoint with QK-norm
	 * weights, {@code /pdsl/qwen2.pdsl} (Qwen2 and Qwen2.5) for one without, and
	 * {@code /pdsl/qwen3_moe.pdsl} for a {@link Qwen3MoeConfig mixture of experts}. The file
	 * describes everything from the token's embedding to the vocabulary logits: every decoder
	 * layer, the final RMSNorm and the output projection. This method binds the checkpoint
	 * together with each layer's {@link #attentionCaches() caches}, the configuration and the
	 * position, compiles the result, and looks up each token's embedding row as the model's input.
	 *
	 * <p>The position, the key and value caches and the compiled transformer created here belong to
	 * this instance, which releases them in {@link #destroy()}. If building or compiling the
	 * transformer fails, they are released here before the failure is rethrown, because a
	 * constructor that fails leaves no instance for a caller to destroy; a failure to release them
	 * is attached to it as suppressed.</p>
	 *
	 * @param profile Operation profile for performance tracking
	 * @param requirements Compute requirements for hardware acceleration
	 * @return Autoregressive model ready for inference
	 */
	protected AutoregressiveModel<Integer> model(OperationProfile profile, ComputeRequirement... requirements) {
		String modelName = config.pdslModel(stateDict);

		// Placeholder for the index of the current step (position in sequence)
		this.position = new PackedCollection(1);

		try {
			this.keyCaches = new PackedCollection(config.keyValueCacheShape());
			this.valueCaches = new PackedCollection(config.keyValueCacheShape());

			Map<String, Object> args = new HashMap<>();
			args.put("settings", config.toPdslSettings());
			args.put("position", p(position));

			PdslLoader loader = new PdslLoader();
			this.transformer = loader.buildModel(loader.parseResource("/pdsl/" + modelName + ".pdsl"),
					modelName, shape(1, config.dim), stateDict.extend(attentionCaches()), args, requirements);

			// Compile the transformer and store for testing
			this.compiledModel = transformer.compile(false, profile);

			return AutoregressiveModel.of(compiledModel, position, this::embedding);
		} catch (RuntimeException | Error e) {
			Try.runAfterFailure(e,
					() -> Destroyable.destroy(compiledModel),
					() -> Destroyable.destroy(transformer),
					() -> Destroyable.destroy(keyCaches),
					() -> Destroyable.destroy(valueCaches),
					() -> Destroyable.destroy(position));
			compiledModel = null;
			transformer = null;
			keyCaches = null;
			valueCaches = null;
			position = null;
			throw e;
		}
	}

	/**
	 * Names each decoder layer's part of {@link #keyCaches} and {@link #valueCaches} after the
	 * attention it belongs to: {@code model.layers.N.self_attn.key_cache} and
	 * {@code model.layers.N.self_attn.value_cache}, beside that attention's projections. The model
	 * programs read a layer's caches by those names, as they read its weights.
	 *
	 * @return the {@code [seqLen, width]} caches of every layer, which are views that own no memory
	 */
	private StateDictionary attentionCaches() {
		TraversalPolicy cache = config.keyValueCacheShape().traverse(1).item();
		Map<String, PackedCollection> caches = new HashMap<>();
		int offset = 0;
		for (String layer : stateDict.group("model.layers").members()) {
			String attention = "model.layers." + layer + ".self_attn.";
			caches.put(attention + "key_cache", keyCaches.range(cache, offset));
			caches.put(attention + "value_cache", valueCaches.range(cache, offset));
			offset += cache.getTotalSize();
		}
		return new StateDictionary(caches);
	}

	/**
	 * Returns the input the decoder is fed at the current position for a token: the token's row
	 * of {@code model.embed_tokens.weight}. A model whose prompts carry other inputs in place of
	 * some tokens, such as encoded audio, overrides this.
	 *
	 * @param token the token fed at the current position
	 * @return the {@code [1, dim]} input
	 */
	protected PackedCollection embedding(int token) {
		return stateDict.get("model.embed_tokens.weight").range(shape(1, config.dim), token * config.dim);
	}

	/**
	 * Refuses a continuation that {@link #generate(int[], int, int...)} could not carry out within
	 * the {@link Qwen3Config#seqLen} positions of the caches. A caller that must do costly work
	 * before generating, such as encoding a prompt's audio, calls this first so that a continuation
	 * which cannot fit is refused before that work is done.
	 *
	 * @param promptLength the number of tokens of the prompt
	 * @param limit        the most tokens to generate
	 * @throws IllegalArgumentException if {@code promptLength} or {@code limit} is negative, or the
	 *                                  prompt and {@code limit} tokens would not fit in the caches
	 */
	public void requireFits(int promptLength, int limit) {
		if (promptLength < 0) {
			throw new IllegalArgumentException("A prompt of " + promptLength + " tokens is negative");
		}

		if (limit < 0) {
			throw new IllegalArgumentException("A limit of " + limit + " tokens is negative");
		}

		if (promptLength > config.seqLen || limit > config.seqLen - promptLength) {
			throw new IllegalArgumentException("A prompt of " + promptLength + " tokens and "
					+ limit + " more do not fit in " + config.seqLen + " positions");
		}
	}

	/**
	 * Feeds a prompt of token ids and {@link AutoregressiveModel#generate continues} it until a
	 * stop token is generated or {@code limit} tokens have been, choosing each at the
	 * {@link #setTemperature(double) current temperature}.
	 *
	 * @param prompt the prompt's token ids, at least one
	 * @param limit  the most tokens to generate
	 * @param stop   the tokens that end the continuation; the stop token generated is included
	 * @return the generated token ids
	 * @throws IllegalArgumentException if the prompt is empty, {@code limit} is negative, or the
	 *                                  prompt and {@code limit} tokens would not fit in the
	 *                                  {@link Qwen3Config#seqLen} positions of the caches; each
	 *                                  is refused before anything is fed
	 */
	public int[] generate(int[] prompt, int limit, int... stop) {
		requireFits(prompt.length, limit);
		return model.generate(Arrays.stream(prompt).boxed().toArray(Integer[]::new), limit,
						t -> Arrays.stream(stop).anyMatch(s -> s == t))
				.stream().mapToInt(Integer::intValue).toArray();
	}

	/**
	 * Releases the generator, together with the compiled transformer, the transformer it was
	 * compiled from and the position and key and value caches it was built with; every release is
	 * attempted even when an earlier one fails. The transformer's layers borrow the checkpoint's weights, so the
	 * {@link StateDictionary} and tokenizer are not released. This instance cannot generate
	 * afterwards; a repeated call is harmless.
	 */
	@Override
	public void destroy() {
		Model source = transformer;
		transformer = null;
		Try.runAll(List.<Runnable>of(
				() -> Destroyable.destroy(model),
				() -> Destroyable.destroy(compiledModel),
				() -> Destroyable.destroy(source),
				() -> Destroyable.destroy(keyCaches),
				() -> Destroyable.destroy(valueCaches),
				() -> Destroyable.destroy(position)));
	}


	/**
	 * Run autoregressive generation for the specified number of steps.
	 *
	 * @param steps Maximum number of tokens to generate
	 * @param prompt Initial prompt text (null for unconditional generation)
	 * @param output Callback to receive generated tokens
	 * @return Generation time in milliseconds
	 */
	public long run(int steps, String prompt, Consumer<String> output) {
		if (steps <= 0 || steps > config.seqLen) {
			steps = config.seqLen;
		}

		if (tokenizer == null) {
			throw new IllegalStateException("No tokenizer loaded. Cannot process text input.");
		}

		// Encode prompt if provided
		Integer[] promptTokens = null;
		int promptTokenCount = 0;
		if (prompt != null) {
			int[] encoded = tokenizer.encode(prompt, true, false);  // Add BOS, no EOS
			promptTokens = Arrays.stream(encoded).boxed().toArray(Integer[]::new);
			promptTokenCount = promptTokens.length;
			log("Encoded prompt: " + promptTokenCount + " tokens");
		}

		long start = 0;
		int next;

		model.reset();
		model.setCurrentToken(Qwen3Tokenizer.BOS_TOKEN);
		model.setPrompt(promptTokens, promptTokenCount);

		output.accept("<|im_start|>\n");

		// Collect tokens for decoding
		List<Integer> generatedTokens = new ArrayList<>();

		while (model.getCurrentStep() < steps) {
			next = model.next();
			generatedTokens.add(next);

			// Decode token
			String tokenStr = tokenizer.decode(new int[]{next});
			output.accept(tokenStr);

			// Check for EOS
			if (next == Qwen3Tokenizer.EOS_TOKEN) {
				break;
			}

			// Start timing after first token (excludes prompt processing)
			if (start == 0) {
				start = System.currentTimeMillis();
			}
		}

		output.accept("<|im_end|>");
		return start == 0 ? 0 : System.currentTimeMillis() - start;
	}
}
