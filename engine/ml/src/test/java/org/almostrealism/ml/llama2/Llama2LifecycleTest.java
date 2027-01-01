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
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.ml.AutoregressiveModel;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Tests the lifecycle of {@link Llama2} against a small synthetic checkpoint and tokenizer, so
 * that no downloaded model is needed.
 *
 * @author Michael Murray
 */
public class Llama2LifecycleTest extends TestSuiteBase implements AllocationTestFeatures {
	/** Model dimension of the synthetic checkpoint. */
	private static final int DIM = 8;

	/** Feed-forward hidden dimension of the synthetic checkpoint. */
	private static final int HIDDEN_DIM = 16;

	/** Attention heads of the synthetic checkpoint. */
	private static final int HEADS = 2;

	/** Vocabulary size of the synthetic checkpoint and tokenizer. */
	private static final int VOCAB = 8;

	/** Sequence length of the synthetic checkpoint. */
	private static final int SEQ_LEN = 8;

	/** Number of generation steps run by each instance. */
	private static final int STEPS = 6;

	/** Message of the failure raised by a build that is made to fail. */
	private static final String INCOMPLETE = "incomplete";

	/**
	 * Destroying a {@link Llama2} releases the position its generator was built with; a second
	 * destroy is harmless, and a new instance over the same checkpoint generates the same text
	 * greedily, so nothing that instance relies on was shared and released.
	 */
	@Test(timeout = 600000)
	public void destroyReleasesGenerator() throws IOException {
		Path dir = Files.createTempDirectory("llama2-lifecycle");
		Path checkpointFile = dir.resolve("model.bin");
		Path tokenizerFile = dir.resolve("tokenizer.bin");
		try {
			String checkpoint = writeCheckpoint(checkpointFile).toString();
			String tokenizer = writeTokenizer(tokenizerFile).toString();

			Llama2 first = new Llama2(checkpoint, tokenizer);
			PackedCollection position = first.getAutoregressiveModel().getPosition();
			List<String> before;
			try {
				before = generate(first);
			} finally {
				first.destroy();
			}

			Assert.assertEquals(STEPS, before.size());
			Assert.assertTrue("generator position was not released", position.isDestroyed());
			first.destroy();

			try (Llama2 second = new Llama2(checkpoint, tokenizer)) {
				Assert.assertFalse("a new instance shares the released position",
						second.getAutoregressiveModel().getPosition().isDestroyed());
				Assert.assertEquals(before, generate(second));
			}
		} finally {
			Files.deleteIfExists(checkpointFile);
			Files.deleteIfExists(tokenizerFile);
			Files.deleteIfExists(dir);
		}
	}

	/**
	 * Destroying a {@link Llama2} releases everything allocated since its checkpoint was loaded:
	 * the generator, the compiled transformer, the buffers of the layers it was compiled from, the
	 * caches and the position. A first instance is built, run and destroyed before the baseline is
	 * taken, so that what the compiler keeps for every later build is part of it.
	 */
	@Test(timeout = 600000)
	public void destroyReleasesTransformerLayers() throws IOException {
		assertBuildReleased(false);
	}

	/**
	 * A {@link Llama2} whose generator cannot be completed, here because an extension of it fails
	 * after the transformer was compiled, releases everything the build allocated before the
	 * failure propagates: the caller never receives an instance it could destroy. The extension
	 * releases the generator itself, which it was handed and does not pass on.
	 */
	@Test(timeout = 600000)
	public void failedBuildReleasesTransformer() throws IOException {
		assertBuildReleased(true);
	}

	/**
	 * Builds a {@link Llama2} that either generates and is destroyed or fails to build, and asserts
	 * that no block allocated since its weights were loaded remains. The instance is kept reachable
	 * during the reading, so garbage collection cannot release what the instance itself did not.
	 *
	 * @param fail whether the build fails once the transformer has been compiled
	 */
	private void assertBuildReleased(boolean fail) throws IOException {
		Path dir = Files.createTempDirectory("llama2-lifecycle");
		Path checkpointFile = dir.resolve("model.bin");
		Path tokenizerFile = dir.resolve("tokenizer.bin");
		try {
			String checkpoint = writeCheckpoint(checkpointFile).toString();
			String tokenizer = writeTokenizer(tokenizerFile).toString();

			try (Llama2 first = new Llama2(checkpoint, tokenizer)) {
				generate(first);
			}

			List<Llama2> built = new ArrayList<>();
			List<Set<NativeRef<?>>> baseline = new ArrayList<>();

			if (fail) {
				IllegalStateException failure = Assert.assertThrows("the build did not fail",
						IllegalStateException.class,
						() -> buildObserved(checkpoint, tokenizer, true, built, baseline));
				Assert.assertEquals(INCOMPLETE, failure.getMessage());
			} else {
				try (Llama2 llama = buildObserved(checkpoint, tokenizer, false, built, baseline)) {
					generate(llama);
				}
			}

			long left = settledAllocatedSince(baseline.get(0), 0, 5000);
			log("fail=" + fail + " left=" + left);
			Assert.assertEquals("the instance left memory allocated: " + describeAllocatedMemory(5), 0, left);
			Reference.reachabilityFence(built);
		} finally {
			Files.deleteIfExists(checkpointFile);
			Files.deleteIfExists(tokenizerFile);
			Files.deleteIfExists(dir);
		}
	}

	/**
	 * Builds a {@link Llama2} that records itself and the blocks allocated once its weights are
	 * loaded, before anything else is built, and that optionally fails after its transformer has
	 * been compiled.
	 *
	 * @param checkpoint the checkpoint file
	 * @param tokenizer  the tokenizer file
	 * @param fail       whether to fail with {@link #INCOMPLETE} once the transformer is compiled
	 * @param built      receives the instance, even when its build fails
	 * @param baseline   receives the blocks allocated before the transformer is built
	 * @return the instance, owned by the caller
	 */
	private Llama2 buildObserved(String checkpoint, String tokenizer, boolean fail,
								 List<Llama2> built, List<Set<NativeRef<?>>> baseline) throws IOException {
		return new Llama2(checkpoint, tokenizer) {
			@Override
			protected AutoregressiveModel<Integer> model(OperationProfile profile,
														 ComputeRequirement... requirements) {
				built.add(this);
				baseline.add(allocatedBlocks());
				AutoregressiveModel<Integer> model = super.model(profile, requirements);
				Assert.assertTrue("the build allocated nothing", allocatedSince(baseline.get(0)) > 0);
				if (fail) {
					model.destroy();
					throw new IllegalStateException(INCOMPLETE);
				}
				return model;
			}
		};
	}

	/**
	 * Runs unconditional greedy generation.
	 *
	 * @param llama the model
	 * @return every emitted string, including the leading start marker
	 */
	private static List<String> generate(Llama2 llama) {
		List<String> out = new ArrayList<>();
		llama.setTemperature(0.0);
		llama.run(STEPS, null, out::add);
		return out;
	}

	/**
	 * Writes a checkpoint in the Llama2 binary format: the configuration header followed by
	 * every weight tensor in the order {@link Llama2Weights} reads them, with shared embedding
	 * and classifier weights. Values are small and deterministic.
	 *
	 * @param path the file to write
	 * @return the path
	 */
	private static Path writeCheckpoint(Path path) throws IOException {
		int layerWeights = DIM + 4 * DIM * DIM + DIM + 3 * HIDDEN_DIM * DIM;
		int freqs = 2 * SEQ_LEN * (DIM / HEADS / 2);
		int floats = VOCAB * DIM + layerWeights + DIM + freqs;

		ByteBuffer buffer = ByteBuffer.allocate(7 * 4 + floats * 4).order(ByteOrder.LITTLE_ENDIAN);
		buffer.putInt(DIM).putInt(HIDDEN_DIM).putInt(1).putInt(HEADS).putInt(HEADS)
				.putInt(VOCAB).putInt(SEQ_LEN);
		for (int i = 0; i < floats; i++) {
			buffer.putFloat((float) (0.1 * Math.sin(0.7 * i + 0.3)));
		}

		return Files.write(path, buffer.array());
	}

	/**
	 * Writes a tokenizer in the Llama2 binary format, with a distinct one-character string for
	 * each token.
	 *
	 * @param path the file to write
	 * @return the path
	 */
	private static Path writeTokenizer(Path path) throws IOException {
		ByteBuffer buffer = ByteBuffer.allocate(4 + VOCAB * 9).order(ByteOrder.LITTLE_ENDIAN);
		buffer.putInt(1);
		for (int i = 0; i < VOCAB; i++) {
			buffer.putFloat(i).putInt(1).put(String.valueOf((char) ('a' + i)).getBytes(StandardCharsets.US_ASCII));
		}

		return Files.write(path, buffer.array());
	}
}
