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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LowRankAdapter;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.ml.AdapterCheckpoint;
import org.almostrealism.ml.DiffusionTransformerWeightFixture;
import org.almostrealism.ml.ReferenceActivations;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.t5gemma.T5GemmaConfig;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Loads Stable Audio 3 adapter checkpoints, in the layout the reference training code saves, onto
 * the weights of a small synthetic transformer of the released layout with {@link AdapterCheckpoint}.
 *
 * <p>Module names relative to the diffusion model reach the transformer's weights through
 * {@link StableAudio3#TRANSFORMER_ADAPTER_PREFIX} and those relative to the conditioner reach the
 * conditioner's through {@link StableAudio3#CONDITIONER_ADAPTER_PREFIX}; LoRA and LoRA-XS weights
 * match a factorized reference forward pass that never forms the delta; the DoRA and BoRA
 * magnitudes are the lengths of the adapted rows or columns; every other weight is the base's own
 * tensor; a checkpoint written as a safetensors file loads with its configuration; and a
 * transformer built from adapters whose up projections are zero gives the base transformer's
 * output exactly, while non-zero ones change it.</p>
 *
 * <p>{@link #releasedAdapterLoads()} applies a real adapter checkpoint to the released weights and
 * is skipped with a message when they are absent; see its documentation for how to run it.</p>
 */
public class StableAudio3AdapterTest extends StableAudio3TestBase {

	/** Latent channels of the small transformer. */
	private static final int LATENT = 3;

	/** Width of the small transformer. */
	private static final int DIM = 16;

	/** Number of conditioning tokens. */
	private static final int COND_TOKENS = 3;

	/** Latent frames the small transformer is built for. */
	private static final int FRAMES = 4;

	/** Rank of the synthetic adapters. */
	private static final int RANK = 2;

	/** The scaling numerator of the synthetic adapters. */
	private static final double ALPHA = 8.0;

	/** Relative tolerance of a comparison between values computed in two ways. */
	private static final double TOLERANCE = 1e-5;

	/** What separates a module name from a part name in a checkpoint. */
	private static final String PART = ".parametrizations.weight.0.";

	/** The adapted self-attention input projection, as the checkpoint names it. */
	private static final String QKV = "transformer.layers.0.self_attn.to_qkv";

	/** The adapted self-attention output projection. */
	private static final String OUT = "transformer.layers.0.self_attn.to_out";

	/** The adapted feed-forward output projection. */
	private static final String FF = "transformer.layers.0.ff.ff.2";

	/** The adapted cross-attention query projection. */
	private static final String CROSS_Q = "transformer.layers.0.cross_attn.to_q";

	/** The adapted duration projection of the conditioner. */
	private static final String SECONDS = "conditioners.seconds_total.embedder.embedding.1";

	/** Source of the synthetic factors and inputs. */
	private final Random random = new Random(19);

	/** The adapted weights evaluated by the running test. */
	private final List<StateDictionary> evaluated = new ArrayList<>();

	/** Releases the adapted weights the test evaluated. */
	@After
	public void releaseAdaptedWeights() {
		evaluated.forEach(StateDictionary::destroy);
		evaluated.clear();
	}

	/**
	 * Evaluates the weights a checkpoint adapts and overlays them on the base they were adapted
	 * from, as a caller building a model does.
	 *
	 * @param adapters the adapter checkpoint
	 * @param base     the base weights
	 * @param prefix   the prefix of the base's names in front of a module name
	 * @return the overlaid weights, whose adapted ones are released after the test
	 */
	protected StateDictionary overlay(AdapterCheckpoint adapters, StateDictionary base, String prefix) {
		StateDictionary adapted = new StateDictionary(new HashMap<>());
		evaluated.add(adapted);
		adapters.applyTo(base, prefix).forEach((name, weight) -> adapted.put(name, weight.evaluate()));
		return base.overlay(adapted);
	}

	/**
	 * A LoRA checkpoint holding a transformer module and a conditioner module adapts each in its
	 * own base, leaving the other for the other base; the adapted weights match the factorized
	 * reference with a scale of {@code alpha / rank}; every other name is the base's own tensor
	 * and the base is unchanged.
	 */
	@Test(timeout = 240000)
	public void loraReachesTheTransformerAndTheConditioner() {
		StateDictionary dit = new StateDictionary(new DiffusionTransformerWeightFixture().weights(config()));
		Map<String, PackedCollection> conditionerWeights = new HashMap<>();
		put(conditionerWeights, StableAudio3.CONDITIONER_ADAPTER_PREFIX + SECONDS + ".weight", DIM, 8);
		StateDictionary conditioner = new StateDictionary(conditionerWeights);

		Map<String, PackedCollection> factors = new LinkedHashMap<>();
		put(factors, QKV + PART + "lora_A", RANK, DIM);
		put(factors, QKV + PART + "lora_B", 3 * DIM, RANK);
		put(factors, SECONDS + PART + "lora_A", RANK, 8);
		put(factors, SECONDS + PART + "lora_B", DIM, RANK);
		StateDictionary file = new StateDictionary(factors);
		AdapterCheckpoint adapters = new AdapterCheckpoint(file, "lora", ALPHA, null);
		try {
			Map<String, double[]> before = new HashMap<>();
			for (String key : dit.keySet()) before.put(key, dit.get(key).toArray());

			StateDictionary overlay = overlay(adapters, dit, StableAudio3.TRANSFORMER_ADAPTER_PREFIX);
			String qkv = StableAudio3.TRANSFORMER_ADAPTER_PREFIX + QKV + ".weight";
			assertEquals(LowRankAdapter.Type.LORA, adapters.getAdapters().get(QKV).getType());
			Assert.assertEquals(dit.keySet(), overlay.keySet());
			for (String key : dit.keySet()) {
				Assert.assertArrayEquals(key, before.get(key), dit.get(key).toArray(), 0.0);
				if (!key.equals(qkv)) Assert.assertSame(key, dit.get(key), overlay.get(key));
			}

			assertFactorizedForward(dit.get(qkv), overlay.get(qkv), factors.get(QKV + PART + "lora_A"), null,
					factors.get(QKV + PART + "lora_B"), ALPHA / RANK);

			String seconds = StableAudio3.CONDITIONER_ADAPTER_PREFIX + SECONDS + ".weight";
			StateDictionary adaptedConditioner = overlay(adapters, conditioner, StableAudio3.CONDITIONER_ADAPTER_PREFIX);
			assertFactorizedForward(conditioner.get(seconds), adaptedConditioner.get(seconds),
					factors.get(SECONDS + PART + "lora_A"), null, factors.get(SECONDS + PART + "lora_B"), ALPHA / RANK);
		} finally {
			adapters.destroy();
			file.destroy();
			conditioner.destroy();
			dit.destroy();
		}
	}

	/**
	 * DoRA over rows, DoRA over columns (including a legacy {@code dora} magnitude stored as a
	 * single row) and BoRA give the adapted weight their trained magnitudes as the lengths of its
	 * rows or columns, BoRA's columns being rescaled last.
	 */
	@Test(timeout = 240000)
	public void magnitudesAreTheAdaptedLengths() {
		StateDictionary dit = new StateDictionary(new DiffusionTransformerWeightFixture().weights(config()));
		try {
			Map<String, PackedCollection> rows = lowRankFactors(OUT, DIM, DIM);
			put(rows, OUT + PART + "magnitude", DIM);
			assertAdaptedLengths(dit, rows, "dora-rows", OUT, "magnitude", true);

			Map<String, PackedCollection> columns = lowRankFactors(OUT, DIM, DIM);
			put(columns, OUT + PART + "magnitude", DIM);
			assertAdaptedLengths(dit, columns, "dora-cols", OUT, "magnitude", false);

			Map<String, PackedCollection> legacy = lowRankFactors(OUT, DIM, DIM);
			put(legacy, OUT + PART + "magnitude", 1, DIM);
			assertAdaptedLengths(dit, legacy, "dora", OUT, "magnitude", false);

			Map<String, PackedCollection> bora = lowRankFactors(CROSS_Q, DIM, DIM);
			put(bora, CROSS_Q + PART + "magnitude_r", DIM);
			put(bora, CROSS_Q + PART + "magnitude_c", DIM);
			assertAdaptedLengths(dit, bora, "bora", CROSS_Q, "magnitude_c", false);
		} finally {
			dit.destroy();
		}
	}

	/**
	 * A LoRA-XS checkpoint stores only the core; with the bases supplied, the leading {@code rank}
	 * columns of each are used, and the adapted weight matches the factorized reference
	 * {@code W x + s U (M (V^T x))}. Without the bases it is refused, naming the missing basis.
	 */
	@Test(timeout = 240000)
	public void loraXsUsesTheSuppliedBases() {
		StateDictionary dit = new StateDictionary(new DiffusionTransformerWeightFixture().weights(config()));
		Map<String, PackedCollection> factors = new HashMap<>();
		put(factors, FF + PART + "M_xs", RANK, RANK);
		StateDictionary file = new StateDictionary(factors);
		Map<String, PackedCollection> basisWeights = new HashMap<>();
		put(basisWeights, FF + ".weight.U", DIM, RANK + 1);
		put(basisWeights, FF + ".weight.V", 4 * DIM, RANK + 1);
		StateDictionary bases = new StateDictionary(basisWeights);

		assertRefused(() -> new AdapterCheckpoint(file, "lora-xs", ALPHA, null), FF + ".weight.U");

		AdapterCheckpoint adapters = new AdapterCheckpoint(file, "lora-xs", ALPHA, bases);
		try {
			assertEquals(LowRankAdapter.Type.LORA_XS, adapters.getAdapters().get(FF).getType());
			String key = StableAudio3.TRANSFORMER_ADAPTER_PREFIX + FF + ".weight";
			StateDictionary overlay = overlay(adapters, dit, StableAudio3.TRANSFORMER_ADAPTER_PREFIX);
			PackedCollection u = cp(basisWeights.get(FF + ".weight.U")).subset(shape(DIM, RANK), 0, 0).evaluate();
			PackedCollection vt = cp(basisWeights.get(FF + ".weight.V")).subset(shape(4 * DIM, RANK), 0, 0)
					.transpose().reshape(shape(RANK, 4 * DIM)).evaluate();
			assertFactorizedForward(dit.get(key), overlay.get(key), vt, factors.get(FF + PART + "M_xs"), u, ALPHA / RANK);
		} finally {
			adapters.destroy();
			bases.destroy();
			file.destroy();
			dit.destroy();
		}
	}

	/**
	 * A checkpoint written as a safetensors file, with its configuration in the file's metadata,
	 * loads with that type and scaling numerator.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 240000)
	public void loadsASafetensorsCheckpointWithItsConfiguration() throws IOException {
		Path directory = Files.createTempDirectory("sa3-adapter");
		writeCheckpoint(directory.resolve("adapter.safetensors").toFile(),
				"{\"rank\": 2, \"alpha\": 4.0, \"adapter_type\": \"dora-rows\"}");

		AdapterCheckpoint adapters = AdapterCheckpoint.load(directory.toFile(), null);
		try {
			LowRankAdapter adapter = adapters.getAdapters().get(OUT);
			assertEquals(LowRankAdapter.Type.DORA_ROWS, adapter.getType());
			assertEquals(4.0, adapter.getAlpha(), 0.0);
			assertEquals(RANK, adapter.getRank());
		} finally {
			adapters.destroy();
		}
	}

	/**
	 * A transformer built from adapted weights whose up projections are zero gives the base
	 * transformer's output exactly, and one whose up projections are not zero gives another output.
	 */
	@Test(timeout = 300000)
	public void zeroDeltaKeepsTheTransformerOutput() {
		double[] expected = output(new StateDictionary(new DiffusionTransformerWeightFixture().weights(config())));
		Assert.assertArrayEquals(expected, adaptedOutput(0.0), 0.0);

		double[] changed = adaptedOutput(1.0);
		double difference = 0.0;
		for (int i = 0; i < expected.length; i++) {
			difference += Math.abs(changed[i] - expected[i]);
		}

		assertTrue("non-zero adapters must change the transformer output", difference > 1e-6);
	}

	/**
	 * An unknown adapter type, a tensor of an unrecognized part, a module missing a part its type
	 * needs, and a checkpoint none of whose modules the base holds are refused with messages naming
	 * them, so a checkpoint in another layout never loads partly.
	 */
	@Test(timeout = 120000)
	public void malformedCheckpointsAreRefused() {
		try (StateDictionary file = new StateDictionary(lowRankFactors(QKV, DIM, 3 * DIM))) {
			assertRefused(() -> new AdapterCheckpoint(file, "lokr", ALPHA, null), "lokr");
			assertRefused(() -> new AdapterCheckpoint(file, "dora-rows", ALPHA, null), "magnitude");
		}

		Map<String, PackedCollection> unknown = lowRankFactors(QKV, DIM, 3 * DIM);
		put(unknown, QKV + PART + "lora_C", RANK, DIM);
		try (StateDictionary file = new StateDictionary(unknown)) {
			assertRefused(() -> new AdapterCheckpoint(file, "lora", ALPHA, null), "lora_C");
		}

		StateDictionary base = new StateDictionary(new DiffusionTransformerWeightFixture().weights(config()));
		StateDictionary file = new StateDictionary(lowRankFactors("transformer.layers.7.self_attn.to_qkv", DIM, 3 * DIM));
		AdapterCheckpoint adapters = new AdapterCheckpoint(file, "lora", ALPHA, null);
		try {
			assertRefused(() -> adapters.applyTo(base, StableAudio3.TRANSFORMER_ADAPTER_PREFIX), "No adapter module");
		} finally {
			adapters.destroy();
			file.destroy();
			base.destroy();
		}
	}

	/**
	 * Applies a real adapter checkpoint to the released transformer and conditioner weights: every
	 * module of the checkpoint must adapt a weight of one of the two to finite values, every other
	 * weight must be the base's own, and the adapted transformer weights must build the released
	 * transformer.
	 *
	 * <p>Skipped with a message unless the weights and the checkpoint are present. The adapter
	 * directory holds the one {@code .safetensors} file the reference training script writes; for
	 * a {@code -xs} type, {@code AR_SA3_ADAPTER_BASES} names a directory of the
	 * {@code <module>.weight.U} and {@code <module>.weight.V} bases, which the checkpoint does not
	 * hold. To run it:</p>
	 * <pre>
	 * AR_SA3_DIT_WEIGHTS=/path/to/sa3-dit-weights AR_SA3_CONDITIONER_WEIGHTS=/path/to/sa3-conditioner-weights \
	 * AR_SA3_ADAPTER_WEIGHTS=/path/to/adapter-dir AR_HARDWARE_MEMORY_SCALE=7 \
	 * mvn test -pl engine/ml -Dtest=StableAudio3AdapterTest#releasedAdapterLoads
	 * </pre>
	 * <p>Run it once for an adapter of each type.</p>
	 *
	 * @throws IOException if a weight directory cannot be read
	 */
	@Test(timeout = 2400000)
	public void releasedAdapterLoads() throws IOException {
		String adapterDir = System.getProperty("AR_SA3_ADAPTER_WEIGHTS", System.getenv("AR_SA3_ADAPTER_WEIGHTS"));
		String basesDir = System.getProperty("AR_SA3_ADAPTER_BASES", System.getenv("AR_SA3_ADAPTER_BASES"));
		File dit = ReferenceActivations.firstExisting(DIT_DIRS, "model.model.preprocess_conv.weight");
		File conditionerDir = ReferenceActivations.firstExisting(CONDITIONER_DIRS,
				"conditioner.conditioners.prompt.padding_embedding");
		requireLocalResource("SA3 DiT weights (tried " + Arrays.toString(DIT_DIRS) + ")",
				"AR_SA3_DIT_WEIGHTS", dit != null);
		requireLocalResource("SA3 conditioner weights (tried " + Arrays.toString(CONDITIONER_DIRS) + ")",
				"AR_SA3_CONDITIONER_WEIGHTS", conditionerDir != null);
		requireLocalResource("SA3 adapter checkpoint directory (" + adapterDir + ")",
				"AR_SA3_ADAPTER_WEIGHTS", adapterDir != null && new File(adapterDir).isDirectory());

		StateDictionary base = new StateDictionary(dit.getPath());
		StateDictionary conditioner = new StateDictionary(conditionerDir.getPath());
		StateDictionary bases = basesDir == null ? null : new StateDictionary(basesDir);
		AdapterCheckpoint adapters = null;
		DiffusionTransformer transformer = null;
		try {
			adapters = AdapterCheckpoint.load(new File(adapterDir), bases);
			adapters.getAdapters().forEach((module, adapter) ->
					log(module + " " + adapter.getType() + " rank " + adapter.getRank() + " alpha " + adapter.getAlpha()));
			assertTrue("the checkpoint holds no adapters", !adapters.getAdapters().isEmpty());

			StateDictionary overlay = overlay(adapters, base, StableAudio3.TRANSFORMER_ADAPTER_PREFIX);
			int adapted = countAdapted(base, overlay);
			boolean conditionerAdapted = adapters.getAdapters().keySet().stream()
					.anyMatch(module -> conditioner.containsKey(StableAudio3.CONDITIONER_ADAPTER_PREFIX + module + ".weight"));
			if (conditionerAdapted) {
				adapted += countAdapted(conditioner,
						overlay(adapters, conditioner, StableAudio3.CONDITIONER_ADAPTER_PREFIX));
			}

			assertEquals("every module must adapt a transformer or conditioner weight",
					adapters.getAdapters().size(), adapted);

			T5GemmaConfig prompts = T5GemmaConfig.baseUl2();
			DiffusionTransformerConfig released = StableAudio3.smallTransformer(prompts.getHiddenSize(),
					prompts.getMaxLength() + 1);
			transformer = new DiffusionTransformer(released.withSequenceLengths(FRAMES, released.getCondSeqLen()), overlay);
		} finally {
			if (transformer != null) transformer.destroy();
			if (adapters != null) adapters.destroy();
			if (bases != null) bases.destroy();
			conditioner.destroy();
			base.destroy();
		}
	}

	/**
	 * Counts the weights an overlay replaces, requiring each to be finite.
	 *
	 * @param base    the base weights
	 * @param overlay the overlaid weights
	 * @return the number of replaced weights
	 */
	protected int countAdapted(StateDictionary base, StateDictionary overlay) {
		int adapted = 0;
		for (String key : base.keySet()) {
			if (overlay.get(key) != base.get(key)) {
				adapted++;
				assertEquals(key + " holds non-finite values", 0L, overlay.get(key).count(v -> !Double.isFinite(v)));
			}
		}

		return adapted;
	}

	/**
	 * Asserts that an adapted weight's layer output equals a reference computed from the factors
	 * without forming the delta: {@code W x + s B (M (A x))}, or {@code W x + s B (A x)} without
	 * {@code M}, and that it differs from the base weight's output.
	 *
	 * @param weight  the base weight
	 * @param adapted the adapted weight
	 * @param down    the down projection {@code A}, or {@code V^T}
	 * @param core    the LoRA-XS core {@code M}, or {@code null}
	 * @param up      the up projection {@code B}, or {@code U}
	 * @param scale   the delta's scale
	 */
	protected void assertFactorizedForward(PackedCollection weight, PackedCollection adapted, PackedCollection down,
										   PackedCollection core, PackedCollection up, double scale) {
		int in = weight.getShape().length(1);
		PackedCollection x = new PackedCollection(shape(in, 1)).randnFill(random);
		CollectionProducer reduced = matmul(cp(down), cp(x));
		if (core != null) reduced = matmul(cp(core), reduced);
		double[] expected = matmul(cp(weight), cp(x)).add(matmul(cp(up), reduced).multiply(scale)).evaluate().toArray();
		double[] actual = matmul(cp(adapted), cp(x)).evaluate().toArray();
		double[] base = matmul(cp(weight), cp(x)).evaluate().toArray();
		assertClose("output", expected, actual);

		double difference = 0.0;
		for (int i = 0; i < base.length; i++) difference += Math.abs(actual[i] - base[i]);
		assertTrue("the adapter changed nothing", difference > 1e-6);
	}

	/**
	 * Applies a single-module checkpoint of the given type and asserts that the lengths of the
	 * adapted weight's rows, or columns, are the magnitudes of the given part.
	 *
	 * @param dit       the transformer weights
	 * @param factors   the checkpoint's tensors
	 * @param type      the adapter type
	 * @param module    the module
	 * @param magnitude the part whose values must be the lengths
	 * @param rows      whether the lengths are those of the rows rather than the columns
	 */
	protected void assertAdaptedLengths(StateDictionary dit, Map<String, PackedCollection> factors, String type,
										String module, String magnitude, boolean rows) {
		StateDictionary file = new StateDictionary(factors);
		AdapterCheckpoint adapters = new AdapterCheckpoint(file, type, ALPHA, null);
		try {
			String key = StableAudio3.TRANSFORMER_ADAPTER_PREFIX + module + ".weight";
			PackedCollection adapted = overlay(adapters, dit, StableAudio3.TRANSFORMER_ADAPTER_PREFIX).get(key);
			int out = adapted.getShape().length(0);
			int in = adapted.getShape().length(1);
			CollectionProducer matrix = rows ? cp(adapted.reshape(shape(out, in)))
					: cp(adapted.reshape(shape(out, in))).transpose().reshape(shape(in, out));
			double[] lengths = length(matrix).evaluate().toArray();
			double[] expected = cp(factors.get(module + PART + magnitude)).abs().evaluate().toArray();
			assertClose(type + " length", expected, lengths);
		} finally {
			adapters.destroy();
			file.destroy();
		}
	}

	/**
	 * Asserts that two arrays agree within {@link #TOLERANCE} relative to the expected values.
	 *
	 * @param label    the label of the values
	 * @param expected the expected values
	 * @param actual   the actual values
	 */
	protected void assertClose(String label, double[] expected, double[] actual) {
		assertEquals(label + " count", expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			assertEquals(label + " " + i, expected[i], actual[i], TOLERANCE * (1.0 + Math.abs(expected[i])));
		}
	}

	/**
	 * Asserts that an action is refused with a message containing the given text.
	 *
	 * @param action the action
	 * @param reason text the message must contain
	 */
	protected void assertRefused(Runnable action, String reason) {
		try {
			action.run();
			Assert.fail("expected a refusal mentioning " + reason);
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains(reason));
		}
	}

	/**
	 * The output of a transformer built from adapted weights: LoRA adapters on three projections
	 * of the block, whose up projections are random scaled by {@code upScale}, over base weights
	 * drawn as {@link DiffusionTransformerWeightFixture} draws them, the same on every call.
	 *
	 * @param upScale the scale of the up projections; zero for a zero delta
	 * @return the transformer output
	 */
	protected double[] adaptedOutput(double upScale) {
		StateDictionary base = new StateDictionary(new DiffusionTransformerWeightFixture().weights(config()));
		Map<String, PackedCollection> factors = new HashMap<>();
		for (String module : new String[] {QKV, OUT, CROSS_Q}) {
			int out = base.get(StableAudio3.TRANSFORMER_ADAPTER_PREFIX + module + ".weight").getShape().length(0);
			put(factors, module + PART + "lora_A", RANK, DIM);
			factors.put(module + PART + "lora_B",
					cp(new PackedCollection(shape(out, RANK)).randnFill(random)).multiply(upScale).evaluate());
		}

		StateDictionary file = new StateDictionary(factors);
		AdapterCheckpoint adapters = new AdapterCheckpoint(file, "lora", ALPHA, null);
		try {
			return output(overlay(adapters, base, StableAudio3.TRANSFORMER_ADAPTER_PREFIX));
		} finally {
			adapters.destroy();
			file.destroy();
			base.destroy();
		}
	}

	/**
	 * The output of the small transformer built from the given weights, for fixed inputs. The
	 * transformer releases the weights it is built from when it is destroyed, so they cannot be
	 * used again.
	 *
	 * @param weights the transformer weights, released here
	 * @return the output
	 */
	protected double[] output(StateDictionary weights) {
		Random inputs = new Random(3);
		DiffusionTransformer transformer = new DiffusionTransformer(config(), weights);
		try {
			PackedCollection x = new PackedCollection(shape(1, LATENT, FRAMES)).randnFill(inputs);
			PackedCollection t = new PackedCollection(shape(1, 1)).fill(0.5);
			PackedCollection cross = new PackedCollection(shape(1, COND_TOKENS, DIM)).randnFill(inputs);
			PackedCollection global = new PackedCollection(shape(1, DIM)).randnFill(inputs);
			return transformer.forward(x, t, cross, global).toArray();
		} finally {
			transformer.destroy();
		}
	}

	/**
	 * The small transformer of the released layout: adaptive layer-norm conditioning, memory
	 * tokens, a local additive input and a padding mask, with one block.
	 *
	 * @return the configuration
	 */
	protected DiffusionTransformerConfig config() {
		return new DiffusionTransformerConfig(LATENT, DIM, 1, 2, 1, DIM, DIM, "rf_denoiser", FRAMES, COND_TOKENS)
				.withConditioningMode(ConditioningMode.ADALN)
				.withMemoryTokens(2)
				.withLocalAddCondDim(LATENT + 1)
				.withTimestepEncoding(TimestepEncoding.EXPO)
				.withNormalization(NormalizationType.RMS)
				.withPaddingMask(true);
	}

	/**
	 * Random LoRA factors of a module.
	 *
	 * @param module the module
	 * @param in     the input width of the module's weight
	 * @param out    the output width of the module's weight
	 * @return the factors, by checkpoint name
	 */
	protected Map<String, PackedCollection> lowRankFactors(String module, int in, int out) {
		Map<String, PackedCollection> factors = new HashMap<>();
		put(factors, module + PART + "lora_A", RANK, in);
		put(factors, module + PART + "lora_B", out, RANK);
		return factors;
	}

	/**
	 * Writes a safetensors adapter checkpoint of one DoRA module, {@link #OUT}, with the given
	 * configuration as its metadata; every value is one.
	 *
	 * @param file          the file to write
	 * @param configuration the JSON configuration
	 * @throws IOException if the file cannot be written
	 */
	protected void writeCheckpoint(File file, String configuration) throws IOException {
		int a = RANK * DIM;
		int b = DIM * RANK;
		String header = "{\"__metadata__\":{\"lora_config\":" + quoted(configuration) + "},"
				+ "\"" + OUT + PART + "lora_A\":{\"dtype\":\"F32\",\"shape\":[" + RANK + "," + DIM
				+ "],\"data_offsets\":[0," + 4 * a + "]},"
				+ "\"" + OUT + PART + "lora_B\":{\"dtype\":\"F32\",\"shape\":[" + DIM + "," + RANK
				+ "],\"data_offsets\":[" + 4 * a + "," + 4 * (a + b) + "]},"
				+ "\"" + OUT + PART + "magnitude\":{\"dtype\":\"F32\",\"shape\":[" + DIM
				+ "],\"data_offsets\":[" + 4 * (a + b) + "," + 4 * (a + b + DIM) + "]}}";
		byte[] headerBytes = header.getBytes(StandardCharsets.UTF_8);
		ByteBuffer bytes = ByteBuffer.allocate(Long.BYTES + headerBytes.length + 4 * (a + b + DIM))
				.order(ByteOrder.LITTLE_ENDIAN);
		bytes.putLong(headerBytes.length);
		bytes.put(headerBytes);
		while (bytes.hasRemaining()) bytes.putFloat(1.0f);
		Files.write(file.toPath(), bytes.array());
	}

	/**
	 * Quotes text as a JSON string.
	 *
	 * @param text the text, without backslashes
	 * @return the JSON string
	 */
	protected String quoted(String text) {
		return "\"" + text.replace("\"", "\\\"") + "\"";
	}

	/**
	 * Adds a standard normal tensor of the given shape.
	 *
	 * @param tensors the tensors
	 * @param key     the name
	 * @param dims    the shape
	 */
	protected void put(Map<String, PackedCollection> tensors, String key, int... dims) {
		tensors.put(key, new PackedCollection(shape(dims)).randnFill(random));
	}
}
