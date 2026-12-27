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

package org.almostrealism.ml.sovits;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Tests of the so-vits-svc inference path on synthetic weights and synthetic signals: the shape
 * at every stage, that each conditioning input reaches the waveform, determinism given a seed,
 * the coarse pitch bins, the published weight layout, and (as a long test) the cost of one second
 * of output at the published configuration.
 */
public class SoVitsModelTest extends TestSuiteBase implements AllocationTestFeatures {

	/** Content frames of the small cases. */
	private static final int FRAMES = 6;

	/** Seed of the synthetic weights. */
	private static final long WEIGHT_SEED = 1234;

	/** Seed of the random inputs. */
	private static final long NOISE_SEED = 52468;

	/**
	 * Returns a small configuration with every structural feature of the published one: two
	 * encoder layers, two couplings with two-layer networks, two upsampling stages with two
	 * residual blocks each, and two overtones.
	 *
	 * @return the configuration
	 */
	private SoVitsConfig smallConfig() {
		int[] dilations = {1, 3};
		return new SoVitsConfig(8000, 8, 8, 4, 16, 2, 2, 3, 2, 2, 3, 6,
				16, new int[] {2, 2}, new int[] {4, 4}, new int[] {3, 5},
				new int[][] {dilations, dilations}, 2, 0.35);
	}

	/**
	 * Returns seeded normal weights for every published name and shape of a configuration, scaled
	 * so every stage contributes to the output. All weights are drawn by one evaluation into one
	 * collection, and each name is a view of its own range of it.
	 *
	 * @param config the configuration
	 * @param seed   the seed
	 * @return the weights by name
	 */
	private Map<String, PackedCollection> syntheticWeights(SoVitsConfig config, long seed) {
		Map<String, TraversalPolicy> shapes = config.weightShapes();
		int total = shapes.values().stream().mapToInt(TraversalPolicy::getTotalSize).sum();
		PackedCollection all = randn(shape(total), new Random(seed)).multiply(0.3).evaluate();

		Map<String, PackedCollection> weights = new HashMap<>();
		int offset = 0;
		for (Map.Entry<String, TraversalPolicy> entry : shapes.entrySet()) {
			weights.put(entry.getKey(), all.range(entry.getValue(), offset));
			offset += entry.getValue().getTotalSize();
		}

		return weights;
	}

	/**
	 * The inputs of one small case: content, pitch, voicing and speaker, then the prior noise, the
	 * initial phases (zero for the fundamental) and the excitation noise drawn from {@code noiseSeed}.
	 *
	 * @param config    the configuration
	 * @param seed      the seed of the content features
	 * @param speaker   the speaker row
	 * @param noiseSeed the seed of the random inputs
	 * @return the model's auxiliary-input-ordered inputs, content first
	 */
	private PackedCollection[] inputs(SoVitsConfig config, long seed, int speaker, long noiseSeed) {
		PackedCollection content = new PackedCollection(shape(1, config.getContentChannels(), FRAMES))
				.randnFill(new Random(seed));
		PackedCollection f0 = pack(0.0, 220.0, 233.1, 246.9, 0.0, 261.6).reshape(1, FRAMES);
		PackedCollection uv = pack(0.0, 1.0, 1.0, 1.0, 0.0, 1.0).reshape(1, FRAMES);
		PackedCollection speakers = oneHot(config.getSpeakers(), speaker).reshape(1, config.getSpeakers()).evaluate();
		PackedCollection[] noise = randomInputs(config, FRAMES, noiseSeed);
		return new PackedCollection[] {content, f0, uv, speakers, noise[0], noise[1], noise[2]};
	}

	/**
	 * Returns the three random inputs drawn from one seed: the prior noise, the initial phases
	 * (zero for the fundamental, uniform for the overtones) and the excitation noise.
	 *
	 * @param config the configuration
	 * @param frames the number of content frames
	 * @param seed   the seed
	 * @return the prior noise, the initial phases and the excitation noise
	 */
	private PackedCollection[] randomInputs(SoVitsConfig config, int frames, long seed) {
		Random random = new Random(seed);
		int harmonics = config.getHarmonics();
		PackedCollection priorNoise = new PackedCollection(shape(1, config.getLatentChannels(), frames))
				.randnFill(random);
		PackedCollection overtones = new PackedCollection(shape(1, harmonics)).randFill(random);
		PackedCollection phases = integers(0, harmonics).greaterThan(c(0.0), cp(overtones.reshape(harmonics)), c(0.0))
				.reshape(1, harmonics).evaluate();
		PackedCollection excitationNoise = new PackedCollection(shape(1, harmonics, frames * config.getHopLength()))
				.randnFill(random);
		return new PackedCollection[] {priorNoise, phases, excitationNoise};
	}

	/**
	 * The waveform of a small case.
	 *
	 * @param model the compiled model
	 * @param in    the inputs, content first
	 * @return the waveform samples
	 */
	private double[] waveform(CompiledModel model, PackedCollection[] in) {
		return model.forward(in[0], in[6], in[1], in[2], in[3], in[4], in[5]).doubleStream().toArray();
	}

	/**
	 * Every stage of the small configuration, evaluated on its own, has the expected shape, and
	 * the compiled model's waveform is finite, inside {@code (-1, 1)} and not silent.
	 */
	@Test(timeout = 20 * 60000)
	public void stageShapes() {
		SoVitsConfig config = smallConfig();
		StateDictionary weights = new StateDictionary(syntheticWeights(config, WEIGHT_SEED));
		SoVitsModel model = new SoVitsModel(config, weights, 1, FRAMES);
		Process.optimized(model.setup()).get().run();
		PackedCollection[] in = inputs(config, 7, 1, NOISE_SEED);
		int hidden = config.getHiddenChannels();
		int latent = config.getLatentChannels();
		int samples = FRAMES * config.getHopLength();

		CollectionProducer g = model.speakerEmbedding(cp(in[3]));
		PackedCollection x = evaluateShaped(shape(1, hidden, FRAMES), model.priorInput(cp(in[0]), cp(in[1]), cp(in[2])));
		assertShape(shape(1, config.getSpeakerChannels(), 1), g);
		assertShape(shape(1, FRAMES), model.coarsePitch(cp(in[1])));
		x = evaluateShaped(shape(1, hidden, FRAMES), model.encoderLayer(0, cp(x)));
		PackedCollection stats = evaluateShaped(shape(1, 2 * latent, FRAMES), model.priorStatistics(cp(x)));
		PackedCollection z = evaluateShaped(shape(1, latent, FRAMES), model.priorSample(cp(stats), cp(in[4])));
		z = evaluateShaped(shape(1, latent, FRAMES), model.couplingInverse(1, cp(z), g));
		PackedCollection source = evaluateShaped(shape(1, 1, samples), model.harmonicSource(cp(in[1]), cp(in[5]), cp(in[6])));
		PackedCollection y = evaluateShaped(shape(1, config.getUpsampleInitialChannels(), FRAMES), model.decoderInput(cp(z), g));
		y = evaluateShaped(shape(1, config.getStageChannels(0), FRAMES * config.getUpsampleRate(0)),
				model.decoderStage(0, cp(y), cp(source)));
		y = evaluateShaped(shape(1, config.getStageChannels(1), samples), model.decoderStage(1, cp(y), cp(source)));
		evaluateShaped(shape(1, 1, samples), model.decoderOutput(cp(y)));

		CompiledModel compiled = model.compile(false);
		double[] values = waveform(compiled, in);
		Assert.assertEquals(samples, values.length);
		double energy = 0;
		for (double v : values) {
			Assert.assertTrue("sample " + v + " is not in (-1, 1)", Double.isFinite(v) && Math.abs(v) < 1.0);
			energy += v * v;
		}

		Assert.assertTrue("the waveform is silent", energy > 0);
		compiled.destroy();
		model.destroy();
		weights.destroy();
	}

	/**
	 * The first forward pass of the compiled model equals the stage methods evaluated one after
	 * another, so every auxiliary input has been captured before any layer reads it.
	 */
	@Test(timeout = 20 * 60000)
	public void compiledMatchesStages() {
		SoVitsConfig config = smallConfig();
		StateDictionary weights = new StateDictionary(syntheticWeights(config, WEIGHT_SEED));
		SoVitsModel model = new SoVitsModel(config, weights, 1, FRAMES);
		Process.optimized(model.setup()).get().run();
		PackedCollection[] in = inputs(config, 7, 1, NOISE_SEED);

		CollectionProducer g = model.speakerEmbedding(cp(in[3]));
		PackedCollection x = model.priorInput(cp(in[0]), cp(in[1]), cp(in[2])).evaluate();
		for (int i = 0; i < config.getEncoderLayers(); i++) {
			x = model.encoderLayer(i, cp(x)).evaluate();
		}

		PackedCollection z = model.priorSample(model.priorStatistics(cp(x)), cp(in[4])).evaluate();
		for (int c = config.getFlowCouplings() - 1; c >= 0; c--) {
			z = model.couplingInverse(c, cp(z), g).evaluate();
		}

		PackedCollection source = model.harmonicSource(cp(in[1]), cp(in[5]), cp(in[6])).evaluate();
		PackedCollection y = model.decoderInput(cp(z), g).evaluate();
		for (int i = 0; i < config.getUpsampleStages(); i++) {
			y = model.decoderStage(i, cp(y), cp(source)).evaluate();
		}

		double[] expected = model.decoderOutput(cp(y)).evaluate().doubleStream().toArray();
		CompiledModel compiled = model.compile(false);
		Assert.assertArrayEquals(expected, waveform(compiled, in), 1e-6);
		compiled.destroy();
		model.destroy();
		weights.destroy();
	}

	/**
	 * Changing any one conditioning input (the content of one frame, the pitch of one frame, the
	 * voicing of one frame, the speaker), or the seed of the random inputs, changes the waveform;
	 * repeating the same inputs and seed reproduces it exactly.
	 */
	@Test(timeout = 30 * 60000)
	public void conditioningReachesOutputAndSeedDetermines() {
		SoVitsConfig config = smallConfig();
		StateDictionary weights = new StateDictionary(syntheticWeights(config, WEIGHT_SEED));
		CompiledModel model = new SoVitsModel(config, weights, 1, FRAMES).compile(false);
		double[] baseline = waveform(model, inputs(config, 7, 1, NOISE_SEED));

		Assert.assertArrayEquals("same inputs and seed", baseline,
				waveform(model, inputs(config, 7, 1, NOISE_SEED)), 0.0);

		PackedCollection[] content = inputs(config, 7, 1, NOISE_SEED);
		TraversalPolicy contentShape = content[0].getShape();
		content[0] = cp(content[0]).add(oneHot(contentShape.getTotalSize(), 2 * FRAMES + 3).reshape(contentShape))
				.evaluate();
		assertChanged("content", baseline, waveform(model, content));

		PackedCollection[] pitch = inputs(config, 7, 1, NOISE_SEED);
		pitch[1].setMem(2, 330.0);
		assertChanged("pitch", baseline, waveform(model, pitch));

		PackedCollection[] voicing = inputs(config, 7, 1, NOISE_SEED);
		voicing[2].setMem(3, 0.0);
		assertChanged("voicing", baseline, waveform(model, voicing));

		assertChanged("speaker", baseline, waveform(model, inputs(config, 7, 2, NOISE_SEED)));
		assertChanged("seed", baseline, waveform(model, inputs(config, 7, 1, NOISE_SEED + 1)));
		model.destroy();
		weights.destroy();
	}

	/**
	 * The coarse pitch bins: unvoiced and the lowest pitch fall in bin 1, the highest pitch and
	 * above in bin 255, and 440 Hz in {@code round(1 + 254 (mel(440) - mel(50)) / (mel(1100) - mel(50)))}
	 * with {@code mel(f) = 1127 ln(1 + f / 700)}, which is 122.
	 */
	@Test(timeout = 5 * 60000)
	public void coarsePitchHandChecked() {
		SoVitsConfig config = smallConfig();
		StateDictionary weights = new StateDictionary(syntheticWeights(config, WEIGHT_SEED));
		SoVitsModel model = new SoVitsModel(config, weights, 1, FRAMES);
		double mel440 = 1127 * Math.log(1 + 440 / 700.0);
		double mel50 = 1127 * Math.log(1 + 50 / 700.0);
		double mel1100 = 1127 * Math.log(1 + 1100 / 700.0);
		double expected440 = Math.floor(1 + 254 * (mel440 - mel50) / (mel1100 - mel50) + 0.5);
		Assert.assertEquals(122.0, expected440, 0.0);

		double[] bins = model.coarsePitch(cp(pack(0.0, 50.0, 440.0, 1100.0, 2000.0).reshape(1, 5)))
				.evaluate().doubleStream().toArray();
		Assert.assertArrayEquals(new double[] {1, 1, expected440, 255, 255}, bins, 0.0);
		model.destroy();
		weights.destroy();
	}

	/**
	 * A model whose last residual convolution has no weight fails to assemble, after the filters of
	 * every earlier weight-normalised convolution were allocated, and leaves none of its state
	 * allocated and every weight of the caller usable.
	 */
	@Test(timeout = 5 * 60000)
	public void missingWeightReleasesState() {
		SoVitsConfig config = smallConfig();
		Map<String, PackedCollection> incomplete = syntheticWeights(config, WEIGHT_SEED);
		int lastBlock = config.getUpsampleStages() * config.getResidualBlocks() - 1;
		String missing = "dec.resblocks." + lastBlock + ".convs2.1.weight_v";
		Assert.assertNotNull(missing + " is not a published weight", incomplete.remove(missing));

		StateDictionary weights = new StateDictionary(incomplete);
		Set<NativeRef<?>> baseline = allocatedBlocks();
		IllegalArgumentException failure = Assert.assertThrows(IllegalArgumentException.class,
				() -> new SoVitsModel(config, weights, 1, FRAMES));
		log("failure=" + failure.getMessage());
		Assert.assertEquals("the failed model left memory allocated: " +
				describeAllocatedMemory(5), 0, allocatedSince(baseline));

		incomplete.forEach((name, weight) ->
				Assert.assertFalse(name + " was released", weight.isDestroyed()));
		weights.destroy();
	}

	/**
	 * Assembling the model reads exactly the parameters {@link SoVitsConfig#weightShapes()} names,
	 * and none of the training-only posterior encoder's, from a dictionary that also holds those.
	 */
	@Test(timeout = 10 * 60000)
	public void inferenceReadsExactlyThePublishedNames() {
		SoVitsConfig config = smallConfig();
		Set<String> read = new HashSet<>();
		Map<String, PackedCollection> map = new HashMap<>(syntheticWeights(config, WEIGHT_SEED)) {
			@Override
			public PackedCollection get(Object key) {
				read.add(String.valueOf(key));
				return super.get(key);
			}
		};
		map.put("enc_q.pre.weight", new PackedCollection(shape(config.getHiddenChannels(), 1025, 1)));
		map.put("enc_q.proj.bias", new PackedCollection(shape(2 * config.getLatentChannels())));

		StateDictionary weights = new StateDictionary(map);
		new SoVitsModel(config, weights, 1, FRAMES);

		Set<String> expected = config.weightShapes().keySet();
		Set<String> missing = new HashSet<>(expected);
		missing.removeAll(read);
		Assert.assertTrue("parameters never read: " + missing, missing.isEmpty());
		for (String key : read) {
			Assert.assertTrue("read a parameter outside the published layout: " + key, expected.contains(key));
		}

		config.inferenceUnusedPrefixes().forEach(prefix ->
				read.forEach(key -> Assert.assertFalse(key + " is training-only", key.startsWith(prefix))));
		weights.destroy();
	}

	/**
	 * Spot checks of the published configuration's layout against the published architecture:
	 * the speaker table, the content projection, the relative embeddings, the flow conditioning,
	 * the first and last upsampling and excitation convolutions, the last residual block, the
	 * excitation merge and the decoder ends.
	 */
	@Test(timeout = 60000)
	public void publishedLayout() {
		Map<String, TraversalPolicy> shapes = SoVitsConfig.published().weightShapes();
		assertLayout(shapes, "emb_g.weight", 200, 768);
		assertLayout(shapes, "pre.weight", 192, 768, 5);
		assertLayout(shapes, "emb_uv.weight", 2, 192);
		assertLayout(shapes, "enc_p.f0_emb.weight", 256, 192);
		assertLayout(shapes, "enc_p.enc_.attn_layers.5.emb_rel_k", 1, 9, 96);
		assertLayout(shapes, "enc_p.enc_.ffn_layers.5.conv_1.weight", 768, 192, 3);
		assertLayout(shapes, "enc_p.proj.weight", 384, 192, 1);
		assertLayout(shapes, "flow.flows.6.pre.weight", 192, 96, 1);
		assertLayout(shapes, "flow.flows.6.enc.cond_layer.weight_v", 1536, 768, 1);
		assertLayout(shapes, "flow.flows.6.enc.res_skip_layers.3.weight_v", 192, 192, 1);
		assertLayout(shapes, "flow.flows.6.post.weight", 96, 192, 1);
		assertLayout(shapes, "dec.m_source.l_linear.weight", 1, 9);
		assertLayout(shapes, "dec.noise_convs.0.weight", 256, 1, 128);
		assertLayout(shapes, "dec.noise_convs.4.weight", 16, 1, 1);
		assertLayout(shapes, "dec.conv_pre.weight_v", 512, 192, 7);
		assertLayout(shapes, "dec.ups.0.weight_g", 512, 1, 1);
		assertLayout(shapes, "dec.ups.0.weight_v", 512, 256, 16);
		assertLayout(shapes, "dec.ups.4.weight_v", 32, 16, 4);
		assertLayout(shapes, "dec.resblocks.14.convs1.2.weight_v", 16, 16, 11);
		assertLayout(shapes, "dec.conv_post.weight_v", 1, 16, 7);
		assertLayout(shapes, "dec.cond.weight", 512, 768, 1);
		Assert.assertFalse(shapes.containsKey("flow.flows.1.pre.weight"));
		Assert.assertFalse(shapes.containsKey("flow.flows.6.enc.in_layers.4.weight_v"));
		Assert.assertFalse(shapes.containsKey("dec.resblocks.15.convs1.0.weight_v"));
		Assert.assertEquals(44100, SoVitsConfig.published().getSampleRate());
		Assert.assertEquals(512, SoVitsConfig.published().getHopLength());
	}

	/**
	 * Records the compile time, the number of compiled kernels, the time of the first forward pass
	 * and the peak growth of tracked device memory for one second of output at the published
	 * configuration on synthetic weights, and requires a finite waveform of the right length. The
	 * forward pass needs more than the default gigabyte of JVM direct memory (it ran with
	 * {@code -XX:MaxDirectMemorySize=7g}), hence {@code highMemory}.
	 */
	@Test(timeout = 40 * 60000)
	@TestProperties(highMemory = true)
	public void oneSecondAtPublishedConfiguration() {
		if (skipLongTests) return;

		SoVitsConfig config = SoVitsConfig.published();
		int frames = (config.getSampleRate() + config.getHopLength() - 1) / config.getHopLength();
		int samples = frames * config.getHopLength();
		StateDictionary weights = new StateDictionary(syntheticWeights(config, WEIGHT_SEED));

		PackedCollection content = new PackedCollection(shape(1, config.getContentChannels(), frames))
				.randnFill(new Random(NOISE_SEED));
		PackedCollection f0 = new PackedCollection(shape(1, frames)).fill(220.0);
		PackedCollection uv = new PackedCollection(shape(1, frames)).fill(1.0);
		PackedCollection speaker = oneHot(config.getSpeakers(), 0).reshape(1, config.getSpeakers()).evaluate();
		PackedCollection[] noise = randomInputs(config, frames, NOISE_SEED + 1);
		PackedCollection priorNoise = noise[0];
		PackedCollection phases = noise[1];
		PackedCollection excitationNoise = noise[2];

		OperationProfileNode profile = initKernelMetrics(new OperationProfileNode("sovits_one_second"));
		double[] output;
		long compileMillis;
		long runMillis;
		long peakGrowth;
		CompiledModel compiled;
		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			long before = sampler.trackedBytes();
			long start = System.nanoTime();
			compiled = new SoVitsModel(config, weights, 1, frames).compile(false, profile);
			compileMillis = (System.nanoTime() - start) / 1000000;

			start = System.nanoTime();
			output = compiled.forward(content, excitationNoise, f0, uv, speaker, priorNoise, phases)
					.doubleStream().toArray();
			runMillis = (System.nanoTime() - start) / 1000000;
			sampler.sampleTracked();
			peakGrowth = sampler.getPeakTracked() - before;
		} finally {
			Hardware.getLocalHardware().clearProfile();
		}

		int kernels = profile.getOperationSources().values().stream().mapToInt(List::size).sum();
		log("frames=" + frames + " samples=" + samples + " compileMillis=" + compileMillis
				+ " firstForwardMillis=" + runMillis + " compiledKernels=" + kernels
				+ " distinctOperations=" + profile.getOperationSources().size()
				+ " peakTrackedGrowthMB=" + (peakGrowth / MemoryPeakSampler.MB));

		Assert.assertEquals(samples, output.length);
		for (double v : output) Assert.assertTrue("non-finite sample", Double.isFinite(v));
		compiled.destroy();
		weights.destroy();
	}

	/**
	 * Evaluates a stage after checking its shape.
	 *
	 * @param expected the expected shape
	 * @param producer the stage
	 * @return its value
	 */
	private PackedCollection evaluateShaped(TraversalPolicy expected, CollectionProducer producer) {
		assertShape(expected, producer);
		return producer.evaluate();
	}

	/**
	 * Asserts the shape of a producer.
	 *
	 * @param expected the expected shape
	 * @param producer the producer
	 */
	private void assertShape(TraversalPolicy expected, CollectionProducer producer) {
		Assert.assertArrayEquals(expected.extent(), shape(producer).extent());
	}

	/**
	 * Asserts a published name has a shape.
	 *
	 * @param shapes the layout
	 * @param key    the name
	 * @param dims   the expected dimensions
	 */
	private void assertLayout(Map<String, TraversalPolicy> shapes, String key, int... dims) {
		Assert.assertTrue("missing " + key, shapes.containsKey(key));
		Assert.assertArrayEquals(key, dims, shapes.get(key).extent());
	}

	/**
	 * Asserts two waveforms differ by more than numerical noise: by more than {@code 1e-5} of the
	 * baseline's peak, about a hundred times the rounding of single precision. A fixed threshold
	 * does not suit the synthetic weights, whose decoder attenuates a change in its input by
	 * several orders of magnitude (a one-element content change that moves the decoder input by
	 * about 0.02 can move the waveform by 1e-5 or less), while repeating identical inputs differs
	 * by exactly zero.
	 *
	 * @param input    the input that was changed
	 * @param baseline the unchanged waveform
	 * @param changed  the waveform with the change
	 */
	private void assertChanged(String input, double[] baseline, double[] changed) {
		double difference = 0;
		double peak = 0;
		for (int i = 0; i < baseline.length; i++) {
			difference = Math.max(difference, Math.abs(baseline[i] - changed[i]));
			peak = Math.max(peak, Math.abs(baseline[i]));
		}

		log(input + "MaxDifference=" + difference + " peak=" + peak);
		Assert.assertTrue("the baseline waveform is silent", peak > 0);
		Assert.assertTrue("changing the " + input + " did not reach the waveform", difference > 1e-5 * peak);
	}
}
