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

package org.almostrealism.ml.qwen3;

import org.almostrealism.io.SystemUtils;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests of how {@link Qwen3OmniCaptioner} hashes the files of a checkpoint directory, which gives
 * the checkpoint its identity, over small files that stand in for the shards.
 */
public class Qwen3OmniCheckpointHashTest extends TestSuiteBase {
	/** Holds the checkpoint directory. */
	@Rule
	public final TemporaryFolder folder = new TemporaryFolder();

	/**
	 * Writes a checkpoint directory of a configuration and two shards, the first longer than one
	 * block of the hashing, with a file beside them that is not part of the identity.
	 *
	 * @return the directory
	 * @throws IOException if it cannot be written
	 */
	private Path checkpoint() throws IOException {
		Path directory = folder.newFolder("checkpoint").toPath();
		byte[] shard = new byte[(5 << 20) / 2];
		Arrays.fill(shard, (byte) 7);
		Files.write(directory.resolve("model-00001-of-00002.safetensors"), shard);
		Files.write(directory.resolve("model-00002-of-00002.safetensors"), new byte[] { 1, 2, 3 });
		Files.writeString(directory.resolve(Qwen3OmniCaptioner.CHECKPOINT_CONFIG), "{}");
		Files.writeString(directory.resolve("README.md"), "not hashed");
		return directory;
	}

	/** The hash is the SHA-256 of the configuration followed by the shards in name order. */
	@Test(timeout = 60000)
	public void hashCoversTheFilesInOrder() throws IOException {
		Path directory = checkpoint();
		File joined = folder.newFile("joined");
		try (OutputStream out = Files.newOutputStream(joined.toPath())) {
			for (Path file : Qwen3OmniCaptioner.checkpointFiles(directory)) Files.copy(file, out);
		}

		Assert.assertEquals(SystemUtils.digest(SystemUtils.SHA_256, joined),
				Qwen3OmniCaptioner.contentHash(directory, () -> false));
	}

	/** A cancellation asked for while a shard is being read stops the hashing there. */
	@Test(timeout = 60000)
	public void hashingStopsWhenCancelled() throws IOException {
		Path directory = checkpoint();
		AtomicInteger asked = new AtomicInteger();
		Assert.assertThrows(CancellationException.class,
				() -> Qwen3OmniCaptioner.contentHash(directory, () -> asked.incrementAndGet() == 4));
		Assert.assertEquals("nothing more is read once it asks to stop", 4, asked.get());
	}
}
