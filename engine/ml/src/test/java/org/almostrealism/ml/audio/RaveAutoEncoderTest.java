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
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.time.CosineModulatedFilterBank;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests {@link RaveAutoEncoder} and {@link RaveConfig} on synthetic weights: the names and shapes
 * read from a published checkpoint, the shape after every stage, reconstruction by the filter bank
 * stages alone, and determinism. Whether the values are those of the published model is the subject
 * of {@link RaveAutoEncoderParityTest}.
 */
public class RaveAutoEncoderTest extends RaveTestBase {

	/** Permitted difference between two computations of the same values. */
	private static final double TOLERANCE = 1e-5;

	/** Every checkpoint key of the published configuration has the expected name and shape. */
	@Test(timeout = 60000)
	public void publishedCheckpointLayout() {
		Map<String, TraversalPolicy> shapes = RaveConfig.published().weightShapes();
		Assert.assertEquals(2048, RaveConfig.published().getDownsamplingRatio());
		Assert.assertEquals(128, shapes.size());

		assertShape(shapes, "pqmf.hk", 16, 512);
		assertShape(shapes, "encoder.net.0.weight", 64, 16, 7);
		assertShape(shapes, "encoder.net.1.running_var", 64);
		assertShape(shapes, "encoder.net.3.weight", 128, 64, 9);
		assertShape(shapes, "encoder.net.10.running_mean", 512);
		assertShape(shapes, "encoder.net.12.weight", 1024, 512, 5);
		assertShape(shapes, "encoder.net.14.weight", 256, 512, 5);
		assertShape(shapes, "encoder.net.14.bias", 256);
		assertShape(shapes, "decoder.net.0.weight_g", 1024, 1, 1);
		assertShape(shapes, "decoder.net.0.weight_v", 1024, 128, 7);
		assertShape(shapes, "decoder.net.1.net.1.weight_v", 1024, 512, 4);
		assertShape(shapes, "decoder.net.1.net.1.weight_g", 1024, 1, 1);
		assertShape(shapes, "decoder.net.1.net.1.bias", 512);
		assertShape(shapes, "decoder.net.2.net.0.aligned.branches.0.1.weight_v", 512, 512, 3);
		assertShape(shapes, "decoder.net.7.net.1.weight_v", 128, 64, 8);
		assertShape(shapes, "decoder.net.8.net.2.aligned.branches.0.3.weight_v", 64, 64, 3);
		assertShape(shapes, "decoder.synth.branches.0.weight_v", 16, 64, 7);
		assertShape(shapes, "decoder.synth.branches.1.weight_v", 1, 64, 3);
		assertShape(shapes, "decoder.synth.branches.2.net.0.weight", 64, 64, 3);
		assertShape(shapes, "decoder.synth.branches.2.net.4.weight", 80, 64, 3);
	}

	/** Layers of equal shape, which a wrong pairing would exchange unnoticed, have the right names. */
	@Test(timeout = 60000)
	public void layersOfEqualShapeAreNotExchanged() {
		Map<String, RaveConfig.Layer> layers = RaveConfig.published().getLayers();
		for (int unit = 0; unit < 3; unit++) {
			String key = "decoder.net.4.net." + unit + ".aligned.branches.0.";
			Assert.assertEquals(key + "1", layers.get("decoder.stage1.unit" + unit + ".dilated").getKey());
			Assert.assertEquals(key + "3", layers.get("decoder.stage1.unit" + unit + ".plain").getKey());
		}
		Assert.assertEquals("decoder.synth.branches.2.net.0", layers.get("synthesis.noise.conv0").getKey());
		Assert.assertEquals("decoder.synth.branches.2.net.2", layers.get("synthesis.noise.conv1").getKey());
	}

	/** Each stored weight is required: without it the model is not built, and the error names it. */
	@Test(timeout = 240000)
	public void everyWeightIsRequired() {
		RaveConfig config = smallConfig();
		StateDictionary folded = foldedCheckpoint(config, syntheticCheckpoint(config, 1));
		for (String key : folded.keySet()) {
			Map<String, PackedCollection> incomplete = new HashMap<>(folded.getAllWeights());
			incomplete.remove(key);
			IllegalArgumentException missing = Assert.assertThrows(IllegalArgumentException.class,
					() -> new RaveAutoEncoder(config, new StateDictionary(incomplete)));
			Assert.assertTrue(missing.getMessage(), missing.getMessage().contains(
					key.endsWith(".weight") ? key.substring(0, key.length() - ".weight".length()) : key));
		}
	}

	/** A weight of another shape is rejected by name. */
	@Test(timeout = 60000)
	public void otherShapesAreRejected() {
		RaveConfig config = smallConfig();
		Map<String, PackedCollection> weights =
				new HashMap<>(syntheticCheckpoint(config, 1).getAllWeights());
		weights.put("encoder.net.0.weight", new PackedCollection(shape(4, 4, 5)));
		IllegalArgumentException rejected = Assert.assertThrows(IllegalArgumentException.class,
				() -> new RaveAutoEncoder(config, new StateDictionary(weights)));
		Assert.assertTrue(rejected.getMessage(), rejected.getMessage().contains("encoder.net.0.weight"));
	}

	/** The shape after every stage of the published configuration. */
	@Test(timeout = 240000)
	public void publishedStageShapes() {
		RaveConfig config = RaveConfig.published();
		RaveAutoEncoder autoencoder = autoencoder(config, syntheticCheckpoint(config, 1));
		int samples = config.alignedAudioLength(48000);
		Assert.assertEquals(49152, samples);

		assertStages(autoencoder.encoder(1, samples), new int[][] {
				{1, 64, 3072}, {1, 128, 768}, {1, 256, 192}, {1, 512, 48}, {1, 1024, 24},
				{1, 256, 24}, {1, 128, 24}});

		TraversalPolicy excitation = config.excitationShape(1, 24);
		Assert.assertEquals(shape(1, 16, 3072), excitation);
		assertStages(autoencoder.decoder(1, 24, cp(new PackedCollection(excitation))), new int[][] {
				{1, 1024, 24}, {1, 512, 48}, {1, 256, 192}, {1, 128, 768}, {1, 64, 3072},
				{1, 16, 3072}, {1, 1, 49152}});
	}

	/** Lengths that are not whole latent frames, and other excitations, are rejected. */
	@Test(timeout = 60000)
	public void misalignedInputsAreRejected() {
		RaveConfig config = smallConfig();
		RaveAutoEncoder autoencoder = autoencoder(config, syntheticCheckpoint(config, 1));
		Assert.assertEquals(32, config.alignedAudioLength(1));
		Assert.assertEquals(32, config.alignedAudioLength(32));
		Assert.assertThrows(IllegalArgumentException.class, () -> autoencoder.encoder(1, 33));
		Assert.assertThrows(IllegalArgumentException.class, () -> autoencoder.encoder(1, 0));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> autoencoder.decoder(1, 2, cp(new PackedCollection(config.excitationShape(1, 3)))));
	}

	/** The analysis and synthesis stages alone return the audio, 65 dB above their error. */
	@Test(timeout = 120000)
	public void filterBankStagesReconstruct() {
		CosineModulatedFilterBank bank = new CosineModulatedFilterBank(16, 32);
		int frames = 128;
		int edge = 512;
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource("/pdsl/audio/filter_bank.pdsl");

		SequentialBlock roundTrip = new SequentialBlock(shape(1, 1, 16 * frames));
		roundTrip.add(loader.buildLayer(program, "filter_bank_analysis", roundTrip.getOutputShape(),
				Map.of("batch", 1, "frames", frames, "bands", 16, "weights", bank.analysis().evaluate(),
						"reach_before", bank.getAnalysisPadding(), "reach_after", bank.getSynthesisPadding())));
		assertStages(roundTrip, new int[][] {{1, 16, frames}});
		roundTrip.add(subbandInversion(shape(1, 16, frames)));
		roundTrip.add(subbandInversion(shape(1, 16, frames)));
		roundTrip.add(loader.buildLayer(program, "filter_bank_synthesis", roundTrip.getOutputShape(),
				Map.of("batch", 1, "frames", frames, "bands", 16, "weights", bank.synthesis().evaluate(),
						"reach_before", bank.getSynthesisPadding(), "reach_after", bank.getAnalysisPadding())));

		PackedCollection audio = noise(shape(1, 1, 16 * frames), 3);
		PackedCollection output = evalBlock(roundTrip, audio);
		TraversalPolicy interior = shape(16 * frames - 2 * edge);
		double error = sq(subset(interior, cp(output).subtract(cp(audio)).reshape(shape(16 * frames)), edge))
				.sum().evaluate().toDouble(0);
		double power = sq(subset(interior, cp(audio).reshape(shape(16 * frames)), edge))
				.sum().evaluate().toDouble(0);
		double decibels = 10 * Math.log10(power / error);
		log("filterBankReconstructionDecibels=" + decibels);
		Assert.assertTrue("reconstruction " + decibels + " dB", decibels > 65);
	}

	/** Two evaluations give the same latent and, for the same excitation, the same audio. */
	@Test(timeout = 240000)
	public void encodingAndDecodingAreDeterministic() {
		RaveConfig config = smallConfig();
		RaveAutoEncoder autoencoder = autoencoder(config, syntheticCheckpoint(config, 1));
		PackedCollection audio = noise(shape(1, 1, 256), 2);
		PackedCollection excitation = noise(config.excitationShape(1, 8), 4);

		PackedCollection latent = evalBlock(autoencoder.encoder(1, 256), audio);
		assertSame("latent", latent, evalBlock(autoencoder.encoder(1, 256), audio));

		PackedCollection decoded = evalBlock(autoencoder.decoder(1, 8, cp(excitation)), latent);
		assertSame("audio", decoded, evalBlock(autoencoder.decoder(1, 8, cp(excitation)), latent));

		PackedCollection other = evalBlock(
				autoencoder.decoder(1, 8, cp(noise(config.excitationShape(1, 8), 5))), latent);
		Assert.assertTrue("the noise branch must follow its excitation",
				maxAbsDiff(other, decoded.toFloatArray()) > 1e-4);
	}

	/** Each entry of a batch is encoded and decoded as it would be alone. */
	@Test(timeout = 240000)
	public void batchEntriesAreIndependent() {
		RaveConfig config = smallConfig();
		RaveAutoEncoder autoencoder = autoencoder(config, syntheticCheckpoint(config, 1));
		PackedCollection audio = noise(shape(2, 1, 128), 2);
		PackedCollection excitation = noise(config.excitationShape(2, 4), 4);
		int excitationSize = config.excitationShape(1, 4).getTotalSize();

		PackedCollection latent = evalBlock(autoencoder.encoder(2, 128), audio);
		PackedCollection decoded = evalBlock(autoencoder.decoder(2, 4, cp(excitation)), latent);

		for (int i = 0; i < 2; i++) {
			PackedCollection single = evalBlock(autoencoder.encoder(1, 128),
					audio.range(shape(1, 1, 128), i * 128));
			assertSame("latent " + i, single, latent.range(shape(1, 3, 4), i * 12));
			PackedCollection noise = excitation.range(config.excitationShape(1, 4), i * excitationSize);
			assertSame("audio " + i, evalBlock(autoencoder.decoder(1, 4, cp(noise)), single),
					decoded.range(shape(1, 1, 128), i * 128));
		}
	}

	/** A checkpoint that stores each weight-normalized weight already combined gives the same model. */
	@Test(timeout = 240000)
	public void combinedWeightsAreEquivalent() {
		RaveConfig config = smallConfig();
		StateDictionary checkpoint = syntheticCheckpoint(config, 1);
		RaveAutoEncoder normalized = autoencoder(config, checkpoint);
		RaveAutoEncoder combined = autoencoder(config, foldedCheckpoint(config, checkpoint));
		PackedCollection latent = noise(shape(1, 3, 4), 2);
		PackedCollection excitation = noise(config.excitationShape(1, 4), 4);

		assertSame("audio", evalBlock(normalized.decoder(1, 4, cp(excitation)), latent),
				evalBlock(combined.decoder(1, 4, cp(excitation)), latent));
	}

	/**
	 * Returns a checkpoint whose weight-normalized layers have one combined weight.
	 *
	 * @param config     the configuration
	 * @param checkpoint the checkpoint with separate magnitudes and directions
	 * @return the combined checkpoint
	 */
	private StateDictionary foldedCheckpoint(RaveConfig config, StateDictionary checkpoint) {
		Map<String, PackedCollection> weights = new HashMap<>(checkpoint.getAllWeights());
		config.getLayers().values().stream().filter(RaveConfig.Layer::isWeightNormalized).forEach(layer -> {
			PackedCollection magnitude = weights.remove(layer.getKey() + ".weight_g");
			PackedCollection direction = weights.remove(layer.getKey() + ".weight_v");
			weights.put(layer.getKey() + ".weight",
					weightNormWeights(magnitude, direction, direction.getShape()));
		});
		return new StateDictionary(weights);
	}

	/**
	 * Asserts the shape after every block of a chain.
	 *
	 * @param chain    the chain
	 * @param expected the shapes
	 */
	private void assertStages(SequentialBlock chain, int[][] expected) {
		List<Block> stages = chain.getBlocks();
		Assert.assertEquals(expected.length, stages.size());
		for (int i = 0; i < expected.length; i++) {
			TraversalPolicy actual = stages.get(i).getOutputShape();
			Assert.assertTrue("stage " + i + " has shape " + actual, actual.equalsIgnoreAxis(shape(expected[i])));
		}
	}

	/**
	 * Asserts that a checkpoint layout has a weight of the given shape.
	 *
	 * @param shapes the layout
	 * @param key    the weight's key
	 * @param dims   the weight's shape
	 */
	private void assertShape(Map<String, TraversalPolicy> shapes, String key, int... dims) {
		Assert.assertEquals(key, shape(dims), shapes.get(key));
	}

	/**
	 * Asserts that two results agree, and are not silent.
	 *
	 * @param name     what the results are, for the message
	 * @param expected one result
	 * @param actual   the other
	 */
	private void assertSame(String name, PackedCollection expected, PackedCollection actual) {
		float[] reference = expected.toFloatArray(0, expected.getShape().getTotalSize());
		Assert.assertTrue(name + " is silent", diffStats(actual, reference)[3] > 1e-3);
		assertWithin(name, actual, reference, TOLERANCE);
	}
}
