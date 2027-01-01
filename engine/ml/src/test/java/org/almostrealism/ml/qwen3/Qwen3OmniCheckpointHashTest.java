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

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
				Qwen3OmniCaptioner.contentHash(directory,
						Qwen3OmniCaptioner.checkpointFingerprint(directory), () -> false));
	}

	/** A cancellation asked for while a shard is being read stops the hashing there. */
	@Test(timeout = 60000)
	public void hashingStopsWhenCancelled() throws IOException {
		Path directory = checkpoint();
		String fingerprint = Qwen3OmniCaptioner.checkpointFingerprint(directory);
		AtomicInteger asked = new AtomicInteger();
		Assert.assertThrows(CancellationException.class,
				() -> Qwen3OmniCaptioner.contentHash(directory, fingerprint, () -> asked.incrementAndGet() == 4));
		Assert.assertEquals("nothing more is read once it asks to stop", 4, asked.get());
	}

	/**
	 * The cancellation is asked before every read, the one that finds the end among them, so a
	 * cancellation that asks to stop is never followed by another read, and one that never asks
	 * leaves the digest of everything in the stream.
	 */
	@Test(timeout = 60000)
	public void noBlockIsReadAfterCancellation() throws IOException, NoSuchAlgorithmException {
		byte[] content = new byte[10];
		Arrays.fill(content, (byte) 3);
		byte[] block = new byte[4];

		for (int stopAt = 1; stopAt <= 4; stopAt++) {
			AtomicInteger reads = new AtomicInteger();
			AtomicInteger asked = new AtomicInteger();
			int stop = stopAt;
			InputStream in = counting(content, reads);
			Assert.assertThrows(CancellationException.class, () -> Qwen3OmniCaptioner.digest(in,
					MessageDigest.getInstance("SHA-256"), block, () -> asked.incrementAndGet() == stop));
			Assert.assertEquals("asked " + stop + " times", stop, asked.get());
			Assert.assertEquals("no read after the cancellation asked to stop", stop - 1, reads.get());
		}

		AtomicInteger reads = new AtomicInteger();
		AtomicInteger asked = new AtomicInteger();
		MessageDigest digest = MessageDigest.getInstance("SHA-256");
		Qwen3OmniCaptioner.digest(counting(content, reads), digest, block, () -> asked.incrementAndGet() < 0);
		Assert.assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(content), digest.digest());
		Assert.assertEquals("three blocks and the end", 4, reads.get());
		Assert.assertEquals("asked once before each read", 4, asked.get());

		MessageDigest empty = MessageDigest.getInstance("SHA-256");
		Qwen3OmniCaptioner.digest(new ByteArrayInputStream(new byte[0]), empty, block, () -> false);
		Assert.assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(), empty.digest());
	}

	/**
	 * Returns a stream of some bytes that counts the calls made to read a block of them.
	 *
	 * @param content the bytes
	 * @param reads   incremented on every block read, the one that finds the end among them
	 * @return the stream
	 */
	private static InputStream counting(byte[] content, AtomicInteger reads) {
		return new ByteArrayInputStream(content) {
			@Override
			public synchronized int read(byte[] b, int off, int len) {
				reads.incrementAndGet();
				return super.read(b, off, len);
			}
		};
	}

	/**
	 * Files that are not the ones the fingerprint was taken of, whether replaced before the hashing
	 * or during it, are never given an identity; a file that is not part of the identity may change.
	 */
	@Test(timeout = 60000)
	public void replacedFilesAreNotHashed() throws IOException {
		Path directory = checkpoint();
		Path shard = directory.resolve("model-00002-of-00002.safetensors");
		String fingerprint = Qwen3OmniCaptioner.checkpointFingerprint(directory);
		Files.writeString(directory.resolve("README.md"), "still not part of the identity");
		Assert.assertEquals(fingerprint, Qwen3OmniCaptioner.checkpointFingerprint(directory));

		AtomicInteger asked = new AtomicInteger();
		Assert.assertThrows(IllegalStateException.class,
				() -> Qwen3OmniCaptioner.contentHash(directory, fingerprint, () -> {
					if (asked.getAndIncrement() == 0) replace(shard, new byte[] { 4, 5, 6, 7 });
					return false;
				}));
		Assert.assertTrue("the files were read before they were found replaced", asked.get() > 1);

		asked.set(0);
		Assert.assertThrows(IllegalStateException.class,
				() -> Qwen3OmniCaptioner.contentHash(directory, fingerprint, () -> asked.incrementAndGet() < 0));
		Assert.assertEquals("files already replaced are not read at all", 0, asked.get());
	}

	/**
	 * Replaces a file's contents.
	 *
	 * @param file    the file
	 * @param content the new contents
	 */
	private static void replace(Path file, byte[] content) {
		try {
			Files.write(file, content);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
