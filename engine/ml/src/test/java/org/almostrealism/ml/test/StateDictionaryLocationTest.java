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

package org.almostrealism.ml.test;

import io.almostrealism.code.Precision;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.persist.assets.Asset;
import org.almostrealism.persist.assets.CollectionEncoder;
import org.almostrealism.protobuf.Collections;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Pins that a weight library is read from where it was written.
 *
 * <p>Weights used to be parsed in full at load: every tensor became protobuf
 * objects on the Java heap, whether or not anything went on to use it, and
 * stayed there for the life of the model. Now the file is walked for structure
 * and the values are left in it. What must not change is what a weight
 * contains — the file is the same file, and reading it a cheaper way has to
 * produce the same numbers.</p>
 */
public class StateDictionaryLocationTest extends TestSuiteBase {
	/** The first tensor written by these tests. */
	private PackedCollection first() {
		return PackedCollection.of(1.5, -2.25, 0.0, 1024.75);
	}

	/** The second tensor written by these tests. */
	private PackedCollection second() {
		return PackedCollection.of(0.125, 8.5, -16.0);
	}

	/**
	 * Writes a weight library holding both tensors.
	 *
	 * @param precision precision to encode the values at
	 * @return the directory holding the library
	 * @throws IOException if the library cannot be written
	 */
	private File library(Precision precision) throws IOException {
		File dir = Files.createTempDirectory("weights").toFile();
		dir.deleteOnExit();

		Collections.CollectionLibraryData library = Collections.CollectionLibraryData
				.newBuilder()
				.addCollections(entry("first", first(), precision))
				.addCollections(entry("second", second(), precision))
				.build();

		File file = new File(dir, "weights.pb");
		file.deleteOnExit();

		try (FileOutputStream out = new FileOutputStream(file)) {
			library.writeTo(out);
		}

		return dir;
	}

	/**
	 * Builds a library entry holding the given values.
	 *
	 * @param key       name of the tensor
	 * @param values    its values
	 * @param precision precision to encode them at
	 * @return the entry
	 */
	private Collections.CollectionLibraryEntry entry(String key, PackedCollection values,
													 Precision precision) {
		return Collections.CollectionLibraryEntry.newBuilder()
				.setKey(key)
				.setCollection(CollectionEncoder.encode(values, precision))
				.build();
	}

	/**
	 * Reads a collection's values onto the host.
	 *
	 * @param c the collection
	 * @return its values
	 */
	private double[] valuesOf(PackedCollection c) {
		double[] out = new double[c.getMemLength()];

		for (int i = 0; i < out.length; i++) {
			out[i] = c.toDouble(i);
		}

		return out;
	}

	/**
	 * Reads a weight's values onto the host.
	 *
	 * @param weights the loaded weights
	 * @param key     name of the tensor
	 * @return its values
	 */
	private double[] valuesOf(StateDictionary weights, String key) {
		return valuesOf(weights.get(key));
	}

	/** Every tensor in the library is found, by name and by shape. */
	@Test(timeout = 60000)
	public void everyTensorIsFound() throws IOException {
		StateDictionary weights =
				new StateDictionary(library(Precision.FP64).getAbsolutePath());

		Assert.assertNotNull(weights.get("first"));
		Assert.assertNotNull(weights.get("second"));
		Assert.assertEquals(first().getMemLength(), weights.get("first").getMemLength());
		Assert.assertEquals(second().getMemLength(), weights.get("second").getMemLength());
	}

	/** The values read from the file are the values written to it. */
	@Test(timeout = 60000)
	public void theValuesAreTheOnesWritten() throws IOException {
		StateDictionary weights =
				new StateDictionary(library(Precision.FP64).getAbsolutePath());

		Assert.assertArrayEquals(valuesOf(first()), valuesOf(weights, "first"), 0.0);
		Assert.assertArrayEquals(valuesOf(second()), valuesOf(weights, "second"), 0.0);
	}

	/** Half-precision libraries read back the same way. */
	@Test(timeout = 60000)
	public void halfPrecisionValuesAreRead() throws IOException {
		StateDictionary weights =
				new StateDictionary(library(Precision.FP32).getAbsolutePath());

		Assert.assertArrayEquals(valuesOf(first()), valuesOf(weights, "first"), 1e-6);
		Assert.assertArrayEquals(valuesOf(second()), valuesOf(weights, "second"), 1e-6);
	}

	/**
	 * Locating and parsing produce the same weights.
	 *
	 * <p>The eager path is still there, and is what a caller asks for when it
	 * wants ordinary writable storage. Both read one file, so they must agree
	 * about what is in it; if they ever stop agreeing, one of them is reading
	 * the format wrongly.</p>
	 */
	@Test(timeout = 60000)
	public void locatingAgreesWithParsing() throws IOException {
		File dir = library(Precision.FP64);

		StateDictionary located = new StateDictionary(dir.getAbsolutePath());

		StateDictionary parsed;
		StateDictionary.enableMaterializeWeights = true;

		try {
			parsed = new StateDictionary(dir.getAbsolutePath());
		} finally {
			StateDictionary.enableMaterializeWeights = false;
		}

		Assert.assertArrayEquals(valuesOf(parsed, "first"),
				valuesOf(located, "first"), 0.0);
		Assert.assertArrayEquals(valuesOf(parsed, "second"),
				valuesOf(located, "second"), 0.0);
	}

	/**
	 * A dictionary loaded from one library knows that file and its SHA-256 digest, which is the
	 * digest of the file's bytes as {@code sha256sum} prints it; a dictionary built from a map of
	 * weights was loaded from no file and has no checksum.
	 */
	@Test(timeout = 60000)
	public void checksumIsTheDigestOfTheSourceFile() throws IOException, NoSuchAlgorithmException {
		File dir = library(Precision.FP64);
		File file = new File(dir, "weights.pb");
		StateDictionary weights = new StateDictionary(dir.getAbsolutePath());
		Assert.assertEquals(List.of(file.getAbsoluteFile()),
				weights.getSourceFiles().stream().map(File::getAbsoluteFile).toList());

		String expected = HexFormat.of().formatHex(
				MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath())));
		Assert.assertEquals(expected, weights.getChecksum());

		StateDictionary inMemory = new StateDictionary(new HashMap<>(Map.of("first", first())));
		Assert.assertTrue(inMemory.getSourceFiles().isEmpty());
		try {
			inMemory.getChecksum();
			Assert.fail("A dictionary loaded from no file gave a checksum");
		} catch (IllegalStateException expectedFailure) {
			log("rejected=" + expectedFailure.getMessage());
		}
	}

	/**
	 * A dictionary loaded from several libraries lists each library it read, but not a file it
	 * could not read, and has no single file to give a checksum of.
	 */
	@Test(timeout = 60000)
	public void checksumRequiresExactlyOneSourceFile() throws IOException {
		File dir = library(Precision.FP64);
		File extra = new File(dir, "extra.pb");
		extra.deleteOnExit();
		try (FileOutputStream out = new FileOutputStream(extra)) {
			Collections.CollectionLibraryData.newBuilder()
					.addCollections(entry("third", first(), Precision.FP64))
					.build().writeTo(out);
		}

		File broken = new File(dir, "broken.pb");
		broken.deleteOnExit();
		Files.write(broken.toPath(), new byte[] { (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF });

		StateDictionary weights = new StateDictionary(dir.getAbsolutePath());
		Assert.assertEquals(List.of("extra.pb", "weights.pb"),
				weights.getSourceFiles().stream().map(File::getName).sorted().toList());
		Assert.assertArrayEquals(valuesOf(first()), valuesOf(weights, "third"), 0.0);
		try {
			weights.getChecksum();
			Assert.fail("A dictionary loaded from two files gave a checksum");
		} catch (IllegalStateException expectedFailure) {
			Assert.assertTrue(expectedFailure.getMessage(), expectedFailure.getMessage().endsWith(" 2"));
		}
	}

	/**
	 * The digest is kept once computed, so a dictionary still gives the identity of the file it
	 * loaded after that file is gone; asked for the first time when the file is gone, it fails
	 * rather than giving no identity. A {@link StateDictionary#group} view was loaded from no file.
	 */
	@Test(timeout = 60000)
	public void checksumIsKeptAndRequiresAReadableFile() throws IOException {
		File dir = library(Precision.FP64);
		StateDictionary asked = new StateDictionary(dir.getAbsolutePath());
		StateDictionary unasked = new StateDictionary(dir.getAbsolutePath());
		String checksum = asked.getChecksum();
		Assert.assertEquals(64, checksum.length());
		Assert.assertTrue(asked.group("first").getSourceFiles().isEmpty());

		Files.delete(new File(dir, "weights.pb").toPath());
		Assert.assertEquals(checksum, asked.getChecksum());
		Assert.assertThrows(UncheckedIOException.class, unasked::getChecksum);
	}

	/**
	 * Creates a dictionary whose loading fails with the given {@link Error}, and whose
	 * {@link StateDictionary#destroy()} counts its calls, releases the dictionary and then runs
	 * {@code cleanup}, which may itself throw.
	 *
	 * @param failure   what locating the weights throws
	 * @param cleanup   what releasing them does after the release, possibly throwing
	 * @param destroyed counts the releases
	 * @return never; the constructor always fails
	 * @throws IOException never; declared by the constructor
	 */
	private StateDictionary failingLoad(Error failure, Runnable cleanup,
										AtomicInteger destroyed) throws IOException {
		return new StateDictionary(new ArrayList<Asset>()) {
			@Override
			public Stream<File> files() {
				throw failure;
			}

			@Override
			public void destroy() {
				destroyed.incrementAndGet();
				super.destroy();
				cleanup.run();
			}
		};
	}

	/**
	 * An {@link Error} while loading, such as running out of memory part way through a large
	 * checkpoint, still releases what was located: the dictionary is never returned, so nothing
	 * else could. The error itself reaches the caller unchanged.
	 */
	@Test(timeout = 60000)
	public void anErrorWhileLoadingReleasesTheDictionary() throws IOException {
		OutOfMemoryError failure = new OutOfMemoryError("simulated");
		AtomicInteger destroyed = new AtomicInteger();

		try {
			failingLoad(failure, () -> { }, destroyed);
			Assert.fail("Loading should have failed");
		} catch (OutOfMemoryError e) {
			Assert.assertSame(failure, e);
			Assert.assertEquals(0, e.getSuppressed().length);
		}

		Assert.assertEquals(1, destroyed.get());
	}

	/**
	 * When releasing a dictionary whose loading failed fails too, the loading failure is still
	 * what reaches the caller, carrying the release's failure as a suppressed exception.
	 */
	@Test(timeout = 60000)
	public void aFailedReleaseIsSuppressedByTheLoadingError() throws IOException {
		StackOverflowError failure = new StackOverflowError("simulated");
		IllegalStateException cleanup = new IllegalStateException("release failed");
		AtomicInteger destroyed = new AtomicInteger();

		try {
			failingLoad(failure, () -> { throw cleanup; }, destroyed);
			Assert.fail("Loading should have failed");
		} catch (StackOverflowError e) {
			Assert.assertSame(failure, e);
			Assert.assertArrayEquals(new Throwable[] { cleanup }, e.getSuppressed());
		}

		Assert.assertEquals(1, destroyed.get());
	}

	/**
	 * When releasing a dictionary whose loading failed throws that very same error again, as
	 * the JVM does when it reuses a preallocated {@link OutOfMemoryError}, the error reaches the
	 * caller unchanged rather than being replaced by a self-suppression failure.
	 */
	@Test(timeout = 60000)
	public void aReleaseFailingWithTheSameErrorRethrowsIt() throws IOException {
		OutOfMemoryError failure = new OutOfMemoryError("simulated");
		AtomicInteger destroyed = new AtomicInteger();

		try {
			failingLoad(failure, () -> { throw failure; }, destroyed);
			Assert.fail("Loading should have failed");
		} catch (OutOfMemoryError e) {
			Assert.assertSame(failure, e);
			Assert.assertEquals(0, e.getSuppressed().length);
		}

		Assert.assertEquals(1, destroyed.get());
	}
}
