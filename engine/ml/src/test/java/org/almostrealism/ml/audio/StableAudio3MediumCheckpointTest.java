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
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.ml.AttentionVariant;
import org.almostrealism.ml.ResamplingConfig;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;

/**
 * The checkpoint key mapping of Stable Audio 3 Medium: the transformer and SAME-L read exactly the
 * tensors the published checkpoint holds, under their published names and at their published shapes,
 * and a transformer of the medium structure consumes every key of a state dictionary laid out that
 * way and rejects one that is missing a key or carries an extra one.
 *
 * <p>The expected manifests are written out here from the published reference ports, independently
 * of {@link DiffusionTransformerConfig#weightShapes()} and {@link SAMEAutoEncoder#weightShapes()}:
 * the medium transformer port ({@code dit_mlx_medium.py}: width 1536, 24 blocks of 24 heads of 64,
 * 256 latent channels, 768-wide context and global conditioning, 257 local conditioning channels, 64
 * memory tokens, a 6144-wide feed-forward, 256 timestep features, 32 rotary dimensions, a 5x
 * self-attention projection and 2x / 3x cross-attention projections) and the SAME-L ports
 * ({@code same_l_encoder.py}, {@code same_l_decoder.py}: width 1536, 12 blocks of 24 heads of 64, a
 * 4608-wide feed-forward, 512 patch channels, 256 latent channels). The extraction rules pass these
 * names through, folding the weight-normalized mappings ({@code extract_sa3_weights.py}), so the
 * names below are also the names the extracted state dictionaries hold.</p>
 */
public class StableAudio3MediumCheckpointTest extends TestSuiteBase {

	/** Width of the conditioner's context tokens and global conditioning. */
	private static final int COND_DIM = 768;

	/** Context tokens: the padded prompt plus the duration token. */
	private static final int COND_SEQ_LEN = 257;

	/**
	 * The published medium transformer exposes every tensor the native transformer reads, at the
	 * same shape, and nothing else; its parameter count agrees with the published model table.
	 */
	@Test(timeout = 60000)
	public void transformerReadsThePublishedTensors() {
		Map<String, TraversalPolicy> expected = publishedTransformer();
		Map<String, TraversalPolicy> actual = StableAudio3.mediumTransformer(COND_DIM, COND_SEQ_LEN).weightShapes();
		assertSameManifest(expected, actual);

		long parameters = parameterCount(actual, "inv_freq");
		log("mediumTransformerParameters=" + parameters);
		assertTrue("the published model table gives 1.4B parameters, not " + parameters,
				parameters >= 1_350_000_000L && parameters < 1_500_000_000L);
	}

	/**
	 * SAME-L's resampling blocks and latent projections read the tensors the published checkpoint
	 * holds, and the decoder's parameter count is the 426M its published port states.
	 */
	@Test(timeout = 60000)
	public void autoencoderReadsThePublishedTensors() {
		Map<String, TraversalPolicy> actual = largeAutoencoder().weightShapes();
		assertSameManifest(publishedAutoencoder(), actual);

		Map<String, TraversalPolicy> decoder = new LinkedHashMap<>();
		actual.forEach((key, shape) -> {
			if (key.startsWith("decoder.")) decoder.put(key, shape);
		});
		long parameters = parameterCount(decoder, "inv_freq");
		log("sameLargeDecoderParameters=" + parameters);
		assertEquals(426_062_384L, parameters);
	}

	/**
	 * The attention variant fixes the projection widths: standard attention reads a {@code 3x}
	 * self-attention projection and {@code 1x} / {@code 2x} cross-attention projections, the paired
	 * differential variant {@code 5x}, {@code 2x} and {@code 3x}; the variant survives every other
	 * {@code with...} copy, and an unset variant is standard.
	 */
	@Test(timeout = 60000)
	public void attentionVariantFixesProjectionSections() {
		DiffusionTransformerConfig standard = StableAudio3.smallTransformer(COND_DIM, COND_SEQ_LEN);
		assertEquals(AttentionVariant.STANDARD, standard.getAttentionVariant());
		assertEquals(3, standard.getAttentionVariant().getSelfAttentionSections());
		assertEquals(1, standard.getAttentionVariant().getCrossQuerySections());
		assertEquals(2, standard.getAttentionVariant().getCrossContextSections());
		assertEquals(AttentionVariant.STANDARD, standard.withAttentionVariant(null).getAttentionVariant());

		DiffusionTransformerConfig paired = standard.withAttentionVariant(AttentionVariant.PAIRED_DIFFERENTIAL)
				.withSequenceLengths(16, 9).withMemoryTokens(4).withPaddingMask(false);
		assertEquals(AttentionVariant.PAIRED_DIFFERENTIAL, paired.getAttentionVariant());
		assertEquals(5, paired.getAttentionVariant().getSelfAttentionSections());
		assertEquals(2, paired.getAttentionVariant().getCrossQuerySections());
		assertEquals(3, paired.getAttentionVariant().getCrossContextSections());
		Assert.assertEquals(new TraversalPolicy(5 * 1024, 1024),
				paired.weightShapes().get("model.model.transformer.layers.0.self_attn.to_qkv.weight"));
	}

	/**
	 * A block's cross-attention keys are exactly the {@code cross_} entries the manifest holds for that
	 * block when cross-attention is enabled, under both normalization families, and stay the same when a
	 * conditioning sequence of length zero removes them from the manifest. The manifest is unmodifiable.
	 */
	@Test(timeout = 60000)
	public void crossAttentionKeysMatchTheManifest() {
		for (NormalizationType type : new NormalizationType[] {NormalizationType.LAYER, NormalizationType.RMS}) {
			DiffusionTransformerConfig config = StableAudio3.mediumTransformer(COND_DIM, COND_SEQ_LEN)
					.withNormalization(type);
			DiffusionTransformerConfig disabled = config.withSequenceLengths(config.getAudioSeqLen(), 0);
			int expectedCount = type == NormalizationType.RMS ? 6 : 9;

			for (int layer : new int[] {0, config.getDepth() - 1}) {
				String prefix = "model.model.transformer.layers." + layer + ".cross_";
				TreeSet<String> manifest = new TreeSet<>();
				config.weightShapes().keySet().stream().filter(key -> key.startsWith(prefix)).forEach(manifest::add);

				Assert.assertEquals(type + " layer " + layer, expectedCount, manifest.size());
				Assert.assertEquals(manifest, new TreeSet<>(config.crossAttentionKeys(layer)));
				Assert.assertEquals(manifest, new TreeSet<>(disabled.crossAttentionKeys(layer)));
				Assert.assertTrue(disabled.weightShapes().keySet().stream().noneMatch(key -> key.startsWith(prefix)));
			}
		}

		Map<String, TraversalPolicy> manifest = StableAudio3.mediumTransformer(COND_DIM, COND_SEQ_LEN).weightShapes();
		Assert.assertThrows(UnsupportedOperationException.class, () -> manifest.put("extra", new TraversalPolicy(1)));
	}

	/**
	 * The transformer reads no learned differential lambda, so a configuration asking for
	 * {@link AttentionVariant#DIFFERENTIAL} is rejected rather than failing later at build time.
	 */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void transformerRejectsLearnedLambdaVariant() {
		StableAudio3.smallTransformer(COND_DIM, COND_SEQ_LEN).withAttentionVariant(AttentionVariant.DIFFERENTIAL);
	}

	/** A sliding-window configuration needs a window of at least one segment. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void slidingConfigurationRequiresAWindow() {
		ResamplingConfig.sliding(512, 1536, 24, 64, 16, 12, true, true, 3.0, 1, 0, 0);
	}

	/** Sinusoidal blocks beyond the depth are rejected. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void slidingConfigurationRejectsSinusoidalBlocksBeyondDepth() {
		ResamplingConfig.sliding(1536, 512, 24, 64, 16, 12, false, true, 3.0, 1, 1, 13);
	}

	/** The sliding window cannot be selected through the chunked constructor, which has no window. */
	@Test(timeout = 60000, expected = IllegalArgumentException.class)
	public void chunkedConstructorRejectsSlidingWindow() {
		new ResamplingConfig(512, 768, 12, 64, 16, 32, 6, true, true, false, 3.0, 1,
				ResamplingConfig.AttentionWindow.SLIDING);
	}

	/**
	 * The released SAME-L sides: neither has a chunk midpoint shift, the window is one segment, and
	 * only the decoder gates any layers sinusoidally, the last seven of its twelve.
	 */
	@Test(timeout = 60000)
	public void largeAutoencoderConfigurations() {
		ResamplingConfig encoder = SAMEAutoEncoder.largeEncoderConfig();
		ResamplingConfig decoder = SAMEAutoEncoder.largeDecoderConfig();
		assertEquals(ResamplingConfig.AttentionWindow.SLIDING, encoder.getWindow());
		assertFalse(encoder.isChunkMidpointShift());
		assertEquals(encoder.getSubChunkSize(), encoder.getAttentionWindow(340));
		assertEquals(12, encoder.getDepth());
		assertEquals(12, decoder.getDepth());
		for (int i = 0; i < 12; i++) {
			assertFalse("encoder layer " + i, encoder.isSinusoidal(i));
			assertEquals("decoder layer " + i, i >= 5, decoder.isSinusoidal(i));
		}
		assertEquals(33, SAMEAutoEncoder.smallEncoderConfig().getAttentionWindow(34));
		assertEquals(33, SAMEAutoEncoder.smallDecoderConfig().getAttentionWindow(34));
	}

	/**
	 * Chunked attention covers one effective chunk whatever the segmented length, with a window that
	 * spans the chunk and so masks nothing; sliding-window attention covers the whole segmented
	 * sequence, with the configuration's window in positions whatever the attention length.
	 */
	@Test(timeout = 60000)
	public void attentionLengthAndWindowFollowTheWindowMode() {
		ResamplingConfig chunked = SAMEAutoEncoder.smallEncoderConfig();
		assertEquals(34, chunked.getEffectiveChunkSize());
		assertEquals(34, chunked.getAttentionLength(34));
		assertEquals(34, chunked.getAttentionLength(340));
		assertEquals(33, chunked.getAttentionWindow(34));
		assertEquals(0, chunked.getAttentionWindow(1));

		ResamplingConfig sliding = SAMEAutoEncoder.largeEncoderConfig();
		assertEquals(17, sliding.getAttentionWindow(17));
		assertEquals(340, sliding.getAttentionLength(340));
		assertEquals(1, sliding.getAttentionLength(1));
		assertEquals(17, sliding.getAttentionWindow(340));
		assertEquals(17, sliding.getAttentionWindow(1));
	}

	/**
	 * Each differential variant carries the indices of {@code Q1, K1, V, Q2, K2} in its fused
	 * projection, {@code [Q1, K1, K2, V, Q2]} for the learned-lambda variant and
	 * {@code [Q1, K1, V, Q2, K2]} for the paired one, as a copy a caller cannot use to alter the variant.
	 */
	@Test(timeout = 60000)
	public void differentialVariantsCarryTheirSectionLayout() {
		assertFalse(AttentionVariant.STANDARD.isDifferential());
		assertTrue(AttentionVariant.DIFFERENTIAL.isDifferential());
		assertTrue(AttentionVariant.PAIRED_DIFFERENTIAL.isDifferential());

		Assert.assertArrayEquals(new int[] {0, 1, 3, 4, 2}, AttentionVariant.DIFFERENTIAL.getDifferentialSections());
		Assert.assertArrayEquals(new int[] {0, 1, 2, 3, 4},
				AttentionVariant.PAIRED_DIFFERENTIAL.getDifferentialSections());

		int[] sections = AttentionVariant.PAIRED_DIFFERENTIAL.getDifferentialSections();
		sections[0] = 4;
		Assert.assertArrayEquals(new int[] {0, 1, 2, 3, 4},
				AttentionVariant.PAIRED_DIFFERENTIAL.getDifferentialSections());
	}

	/** Standard attention has a single attention map, so it has no differential section layout. */
	@Test(timeout = 60000, expected = UnsupportedOperationException.class)
	public void standardVariantHasNoDifferentialSections() {
		AttentionVariant.STANDARD.getDifferentialSections();
	}

	/**
	 * Layer normalization names its block scale and shift {@code gamma} and {@code beta} and its
	 * query/key scale and shift {@code weight} and {@code bias}; RMS normalization names both scales
	 * {@code gamma} and carries no shift, which the configuration reports as a {@code null} key.
	 */
	@Test(timeout = 60000)
	public void normalizationKeysFollowTheFamily() {
		DiffusionTransformerConfig base = StableAudio3.smallTransformer(COND_DIM, COND_SEQ_LEN);
		String norm = DiffusionTransformerConfig.layerKey(3, DiffusionTransformerConfig.PRE_NORM);
		assertEquals("model.model.transformer.layers.3.pre_norm", norm);
		String qNorm = DiffusionTransformerConfig.layerKey(3,
				DiffusionTransformerConfig.SELF_ATTN + DiffusionTransformerConfig.Q_NORM);
		assertEquals("model.model.transformer.layers.3.self_attn.q_norm", qNorm);

		DiffusionTransformerConfig layer = base.withNormalization(NormalizationType.LAYER);
		assertEquals(norm + ".gamma", layer.normScaleKey(norm));
		assertEquals(norm + ".beta", layer.normShiftKey(norm));
		assertEquals(qNorm + ".weight", layer.queryKeyNormScaleKey(qNorm));
		assertEquals(qNorm + ".bias", layer.queryKeyNormShiftKey(qNorm));

		DiffusionTransformerConfig rms = base.withNormalization(NormalizationType.RMS);
		assertEquals(norm + ".gamma", rms.normScaleKey(norm));
		Assert.assertNull(rms.normShiftKey(norm));
		assertEquals(qNorm + ".gamma", rms.queryKeyNormScaleKey(qNorm));
		Assert.assertNull(rms.queryKeyNormShiftKey(qNorm));

		Assert.assertEquals(Arrays.asList("model.model.transformer.layers.2.to_local_embed.0.weight",
						"model.model.transformer.layers.2.to_local_embed.0.bias",
						"model.model.transformer.layers.2.to_local_embed.2.weight",
						"model.model.transformer.layers.2.to_local_embed.2.bias"),
				DiffusionTransformerConfig.layerKeys(2, DiffusionTransformerConfig.LOCAL_EMBED_KEYS));
	}

	/**
	 * {@link StableAudio3#MEDIUM_MAX_SAMPLES} is the length SAME-L aligns the 380 seconds of the
	 * published model table to, so it is reproducible from the autoencoder rather than a free constant.
	 */
	@Test(timeout = 60000)
	public void mediumMaximumIsTheAlignedPublishedDuration() {
		SAMEAutoEncoder autoencoder = largeAutoencoder();
		assertEquals(StableAudio3.MEDIUM_MAX_SAMPLES,
				autoencoder.alignedAudioLength(StableAudio3.SAMPLE_RATE, 380.0));
		assertEquals(StableAudio3.MEDIUM_MAX_SAMPLES, autoencoder.alignedAudioLength(StableAudio3.MEDIUM_MAX_SAMPLES));
	}

	/**
	 * A SAME-L autoencoder over an empty state dictionary, for reading its manifest and alignment.
	 *
	 * @return the autoencoder
	 */
	private SAMEAutoEncoder largeAutoencoder() {
		int latent = SAMEAutoEncoder.LATENT_DIM;
		return new SAMEAutoEncoder(new StateDictionary(new HashMap<>()),
				new PatchedPretransform(2, 256), SAMEAutoEncoder.largeEncoderConfig(),
				SAMEAutoEncoder.largeDecoderConfig(), latent,
				new SoftNormBottleneck(latent, new PackedCollection(shape(1, latent, 1)),
						new PackedCollection(shape(1, latent, 1))));
	}

	/**
	 * A transformer of the medium structure at small dimensions consumes every tensor of a state
	 * dictionary laid out as its manifest says, runs a forward pass to a finite output of the input's
	 * shape, and rejects a state dictionary missing a tensor or carrying one it does not read.
	 */
	@Test(timeout = 240000)
	public void transformerConsumesEveryManifestKey() {
		DiffusionTransformerConfig config = smallMediumStructure();
		Map<String, TraversalPolicy> manifest = config.weightShapes();

		DiffusionTransformer transformer = new DiffusionTransformer(config, new StateDictionary(weights(manifest)));
		try {
			int batch = DiffusionTransformer.batchSize;
			Random random = new Random(3);
			PackedCollection x = new PackedCollection(shape(batch, config.getIoChannels(), 8)).randnFill(random);
			PackedCollection t = new PackedCollection(shape(batch, 1)).fill(0.5);
			PackedCollection context = new PackedCollection(shape(batch, 5, config.getCondTokenDim())).randnFill(random);
			PackedCollection global = new PackedCollection(shape(batch, config.getGlobalCondDim())).randnFill(random);

			PackedCollection out = transformer.forward(x, t, context, global);
			assertEquals(x.getShape().getTotalSize(), out.getShape().getTotalSize());
			for (double v : out.toArray()) {
				assertTrue("output must be finite", Double.isFinite(v));
			}
		} finally {
			transformer.destroy();
		}

		Map<String, PackedCollection> extra = weights(manifest);
		extra.put("model.model.transformer.layers.0.cross_attn.to_kv_diff.weight", new PackedCollection(shape(4)));
		assertRejected(config, extra, "not used");

		Map<String, PackedCollection> missing = weights(manifest);
		missing.remove("model.model.transformer.layers.1.cross_attn.to_kv.weight");
		assertRejected(config, missing, "not found");
	}

	/**
	 * The medium transformer's structure at small dimensions: every structural choice of
	 * {@link StableAudio3#mediumTransformer}, with two blocks of width 32.
	 *
	 * @return the configuration
	 */
	private DiffusionTransformerConfig smallMediumStructure() {
		return new DiffusionTransformerConfig(4, 32, 2, 2, 1, 12, 12, "rf_denoiser", 8, 5)
				.withConditioningMode(ConditioningMode.ADALN)
				.withMemoryTokens(2)
				.withLocalAddCondDim(5)
				.withTimestepEncoding(TimestepEncoding.EXPO)
				.withNormalization(NormalizationType.RMS)
				.withPaddingMask(true)
				.withAttentionVariant(AttentionVariant.PAIRED_DIFFERENTIAL);
	}

	/**
	 * Asserts that building and running a transformer over the given weights fails with a message
	 * containing {@code reason}.
	 *
	 * @param config  the transformer configuration
	 * @param weights the weights, which do not match the configuration's manifest
	 * @param reason  text the failure must contain
	 */
	private void assertRejected(DiffusionTransformerConfig config, Map<String, PackedCollection> weights,
								String reason) {
		DiffusionTransformer transformer = null;
		try {
			transformer = new DiffusionTransformer(config, new StateDictionary(weights));
			transformer.forward(new PackedCollection(shape(1, config.getIoChannels(), 8)),
					new PackedCollection(shape(1, 1)), new PackedCollection(shape(1, 5, config.getCondTokenDim())),
					new PackedCollection(shape(1, config.getGlobalCondDim())));
			Assert.fail("weights that do not match the manifest must be rejected (" + reason + ")");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage(), e.getMessage().contains(reason));
		} finally {
			if (transformer != null) transformer.destroy();
		}
	}

	/**
	 * Small, seeded weights for every entry of a manifest.
	 *
	 * @param manifest weight key to shape
	 * @return weight key to a collection of that shape
	 */
	private Map<String, PackedCollection> weights(Map<String, TraversalPolicy> manifest) {
		Random random = new Random(17);
		Map<String, PackedCollection> weights = new HashMap<>();
		manifest.forEach((key, dims) -> {
			PackedCollection w = new PackedCollection(dims).randnFill(random);
			weights.put(key, cp(w).multiply(0.1).into(w.traverseEach()).evaluate());
		});
		return weights;
	}

	/**
	 * Asserts that two manifests hold the same keys at the same shapes, reporting every difference.
	 *
	 * @param expected the published manifest
	 * @param actual   the manifest the model reads
	 */
	private void assertSameManifest(Map<String, TraversalPolicy> expected, Map<String, TraversalPolicy> actual) {
		TreeSet<String> missing = new TreeSet<>(expected.keySet());
		missing.removeAll(actual.keySet());
		TreeSet<String> unexpected = new TreeSet<>(actual.keySet());
		unexpected.removeAll(expected.keySet());
		assertTrue("published tensors the model does not read: " + missing, missing.isEmpty());
		assertTrue("tensors the model reads that are not published: " + unexpected, unexpected.isEmpty());

		expected.forEach((key, shape) -> assertTrue(key + ": published " + shape +
				", read " + actual.get(key), shape.equals(actual.get(key))));
	}

	/**
	 * The number of parameters in a manifest, leaving out the keys containing {@code excluded}.
	 *
	 * @param manifest weight key to shape
	 * @param excluded text of keys not to count
	 * @return the parameter count
	 */
	private static long parameterCount(Map<String, TraversalPolicy> manifest, String excluded) {
		return manifest.entrySet().stream()
				.filter(e -> !e.getKey().contains(excluded))
				.mapToLong(e -> e.getValue().getTotalSizeLong())
				.sum();
	}

	/**
	 * The published medium transformer tensors, written out from the medium transformer port.
	 *
	 * @return published key to shape
	 */
	private static Map<String, TraversalPolicy> publishedTransformer() {
		String root = "model.model.";
		String t = root + "transformer.";
		Map<String, TraversalPolicy> m = new LinkedHashMap<>();
		m.put(root + "to_timestep_embed.0.weight", new TraversalPolicy(1536, 256));
		m.put(root + "to_timestep_embed.0.bias", new TraversalPolicy(1536));
		m.put(root + "to_timestep_embed.2.weight", new TraversalPolicy(1536, 1536));
		m.put(root + "to_timestep_embed.2.bias", new TraversalPolicy(1536));
		m.put(root + "to_cond_embed.0.weight", new TraversalPolicy(1536, 768));
		m.put(root + "to_cond_embed.2.weight", new TraversalPolicy(1536, 1536));
		m.put(root + "to_global_embed.0.weight", new TraversalPolicy(1536, 768));
		m.put(root + "to_global_embed.2.weight", new TraversalPolicy(1536, 1536));
		m.put(root + "preprocess_conv.weight", new TraversalPolicy(256, 256, 1));
		m.put(root + "postprocess_conv.weight", new TraversalPolicy(256, 256, 1));
		m.put(t + "project_in.weight", new TraversalPolicy(1536, 256));
		m.put(t + "project_out.weight", new TraversalPolicy(256, 1536));
		m.put(t + "memory_tokens", new TraversalPolicy(64, 1536));
		m.put(t + "rotary_pos_emb.inv_freq", new TraversalPolicy(16));
		m.put(t + "global_cond_embedder.0.weight", new TraversalPolicy(1536, 1536));
		m.put(t + "global_cond_embedder.0.bias", new TraversalPolicy(1536));
		m.put(t + "global_cond_embedder.2.weight", new TraversalPolicy(9216, 1536));
		m.put(t + "global_cond_embedder.2.bias", new TraversalPolicy(9216));

		for (int i = 0; i < 24; i++) {
			String l = t + "layers." + i + ".";
			m.put(l + "pre_norm.gamma", new TraversalPolicy(1536));
			m.put(l + "self_attn.to_qkv.weight", new TraversalPolicy(7680, 1536));
			m.put(l + "self_attn.to_out.weight", new TraversalPolicy(1536, 1536));
			m.put(l + "self_attn.q_norm.gamma", new TraversalPolicy(64));
			m.put(l + "self_attn.k_norm.gamma", new TraversalPolicy(64));
			m.put(l + "cross_attend_norm.gamma", new TraversalPolicy(1536));
			m.put(l + "cross_attn.to_q.weight", new TraversalPolicy(3072, 1536));
			m.put(l + "cross_attn.to_kv.weight", new TraversalPolicy(4608, 1536));
			m.put(l + "cross_attn.to_out.weight", new TraversalPolicy(1536, 1536));
			m.put(l + "cross_attn.q_norm.gamma", new TraversalPolicy(64));
			m.put(l + "cross_attn.k_norm.gamma", new TraversalPolicy(64));
			m.put(l + "ff_norm.gamma", new TraversalPolicy(1536));
			m.put(l + "ff.ff.0.proj.weight", new TraversalPolicy(12288, 1536));
			m.put(l + "ff.ff.0.proj.bias", new TraversalPolicy(12288));
			m.put(l + "ff.ff.2.weight", new TraversalPolicy(1536, 6144));
			m.put(l + "ff.ff.2.bias", new TraversalPolicy(1536));
			m.put(l + "to_scale_shift_gate", new TraversalPolicy(9216));
			m.put(l + "to_local_embed.0.weight", new TraversalPolicy(1536, 257));
			m.put(l + "to_local_embed.0.bias", new TraversalPolicy(1536));
			m.put(l + "to_local_embed.2.weight", new TraversalPolicy(1536, 1536));
			m.put(l + "to_local_embed.2.bias", new TraversalPolicy(1536));
		}

		return m;
	}

	/**
	 * The published SAME-L tensors of the resampling blocks and latent projections (the bottleneck's
	 * are read by {@link SoftNormBottleneck}), after the weight-normalized mappings are folded.
	 *
	 * @return published key to shape
	 */
	private static Map<String, TraversalPolicy> publishedAutoencoder() {
		Map<String, TraversalPolicy> m = new LinkedHashMap<>();
		m.put("encoder.layers.2.weight", new TraversalPolicy(256, 1536));
		m.put("encoder.layers.2.bias", new TraversalPolicy(256));
		m.put("decoder.layers.1.weight", new TraversalPolicy(1536, 256));
		m.put("decoder.layers.1.bias", new TraversalPolicy(1536));
		m.put("encoder.layers.0.mapping.weight", new TraversalPolicy(1536, 512, 1));
		m.put("encoder.layers.0.mapping.bias", new TraversalPolicy(1536));
		m.put("decoder.layers.3.mapping.weight", new TraversalPolicy(512, 1536, 1));
		m.put("decoder.layers.3.mapping.bias", new TraversalPolicy(512));

		for (String block : new String[] {"encoder.layers.0", "decoder.layers.3"}) {
			m.put(block + ".new_tokens", new TraversalPolicy(1, 1, 1536));
			for (int i = 0; i < 12; i++) {
				String l = block + ".transformers." + i + ".";
				for (String norm : new String[] {"pre_norm", "ff_norm"}) {
					m.put(l + norm + ".alpha", new TraversalPolicy(1));
					m.put(l + norm + ".gamma", new TraversalPolicy(1536));
					m.put(l + norm + ".beta", new TraversalPolicy(1536));
				}
				for (String norm : new String[] {"self_attn.q_norm", "self_attn.k_norm"}) {
					m.put(l + norm + ".alpha", new TraversalPolicy(1));
					m.put(l + norm + ".gamma", new TraversalPolicy(64));
					m.put(l + norm + ".beta", new TraversalPolicy(64));
				}
				m.put(l + "self_attn.to_qkv.weight", new TraversalPolicy(7680, 1536));
				m.put(l + "self_attn.to_out.weight", new TraversalPolicy(1536, 1536));
				m.put(l + "rope.inv_freq", new TraversalPolicy(16));
				m.put(l + "ff.ff.0.proj.weight", new TraversalPolicy(9216, 1536));
				m.put(l + "ff.ff.0.proj.bias", new TraversalPolicy(9216));
				m.put(l + "ff.ff.2.weight", new TraversalPolicy(1536, 4608));
				m.put(l + "ff.ff.2.bias", new TraversalPolicy(1536));
			}
		}

		return m;
	}
}
