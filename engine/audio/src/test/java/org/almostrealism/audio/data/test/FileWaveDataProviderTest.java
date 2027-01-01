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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.WavFile;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import org.apache.commons.codec.digest.DigestUtils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.Map;

/**
 * Behavioral tests for {@link FileWaveDataProvider}'s lazily loaded header
 * metadata accessors and its corrupt-file tracking.
 *
 * <p>These pin the behavior the four accessors — {@link FileWaveDataProvider#getSampleRate()},
 * {@link FileWaveDataProvider#getCountLong()}, {@link FileWaveDataProvider#getChannelCount()}
 * and {@link FileWaveDataProvider#getDuration()} — share through the common
 * corrupt-tracking read path: each returns the header value for a readable file,
 * and each short-circuits to its documented default once the file has been
 * recorded as corrupt after an initial failure.</p>
 */
public class FileWaveDataProviderTest extends TestSuiteBase {

	/** Sample rate written into the fixtures. */
	private static final long SAMPLE_RATE = 44100L;

	/**
	 * Writes a silent signed-16-bit WAV fixture to a temporary file.
	 *
	 * @param channels number of channels to write
	 * @param frames   number of frames to write
	 * @return the temporary file, scheduled for deletion on JVM exit
	 * @throws IOException if the file cannot be written
	 */
	private File writeWav(int channels, int frames) throws IOException {
		return writeWav(channels, frames, SAMPLE_RATE);
	}

	/**
	 * Writes a silent signed-16-bit WAV fixture at the given sample rate to a
	 * temporary file.
	 *
	 * @param channels   number of channels to write
	 * @param frames     number of frames to write
	 * @param sampleRate sample rate to declare in the header
	 * @return the temporary file, scheduled for deletion on JVM exit
	 * @throws IOException if the file cannot be written
	 */
	private File writeWav(int channels, int frames, long sampleRate) throws IOException {
		File file = File.createTempFile("ar-filewaveprovider-test", ".wav");
		file.deleteOnExit();

		try (WavFile wav = WavFile.newWavFile(file, channels, frames, 16, sampleRate)) {
			wav.writeFrames(new double[channels][frames]);
		}

		return file;
	}

	/**
	 * Each accessor reads the corresponding field from the WAV header of a
	 * readable file.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void metadataAccessorsReadHeader() throws IOException {
		File file = writeWav(2, 100);
		FileWaveDataProvider provider = new FileWaveDataProvider(file);

		Assert.assertEquals(44100, provider.getSampleRate());
		Assert.assertEquals(2, provider.getChannelCount());
		Assert.assertEquals(100L, provider.getCountLong());
		Assert.assertEquals(100.0 / 44100.0, provider.getDuration(), 1e-9);
	}

	/**
	 * A mono fixture reports a single channel, and once read every accessor is
	 * served from its cached field: the values survive deletion of the file,
	 * which would otherwise fail the read and mark the file corrupt.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void metadataAccessorsCacheAndAgree() throws IOException {
		File file = writeWav(1, 50);
		FileWaveDataProvider provider = new FileWaveDataProvider(file);

		Assert.assertEquals(SAMPLE_RATE, provider.getSampleRate());
		Assert.assertEquals(1, provider.getChannelCount());
		Assert.assertEquals(50L, provider.getCountLong());
		Assert.assertEquals(50.0 / 44100.0, provider.getDuration(), 1e-9);

		Assert.assertTrue(file.delete());

		Assert.assertEquals(SAMPLE_RATE, provider.getSampleRate());
		Assert.assertEquals(1, provider.getChannelCount());
		Assert.assertEquals(50L, provider.getCountLong());
		Assert.assertEquals(50.0 / 44100.0, provider.getDuration(), 1e-9);
	}

	/**
	 * {@link FileWaveDataProvider#isReadable()} honors the
	 * {@link org.almostrealism.audio.data.WaveDataProvider#isReadable() contract}
	 * that a readable provider has a positive sample rate: a well-formed fixture is
	 * readable, a header reporting a zero sample rate is not (even though the file
	 * opens cleanly), and a file already marked corrupt is not — answered from the
	 * corrupt record without reopening the file.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void isReadableRequiresAPositiveSampleRate() throws IOException {
		File file = writeWav(1, 50);
		Assert.assertTrue("a well-formed fixture is readable",
				new FileWaveDataProvider(file).isReadable());

		Assert.assertFalse("a zero-sample-rate header is not readable",
				new ZeroRateProvider(file).isReadable());

		File missing = new File(System.getProperty("java.io.tmpdir"),
				"ar-filewaveprovider-isreadable-missing-" + System.nanoTime() + ".wav");
		FileWaveDataProvider corrupt = new FileWaveDataProvider(missing);
		try {
			corrupt.getSampleRate();
			Assert.fail("Expected a RuntimeException for an unreadable file");
		} catch (RuntimeException expected) {
			Assert.assertTrue("cause should be the underlying IOException",
					expected.getCause() instanceof IOException);
		}

		Assert.assertFalse("a file marked corrupt is unreadable, answered from the record",
				corrupt.isReadable());
		Assert.assertFalse("a file marked corrupt stays unreadable", corrupt.isReadable());
	}

	/**
	 * An unreadable file throws a {@link RuntimeException} wrapping an
	 * {@link IOException} on first access, and every accessor then short-circuits
	 * to its documented default because the file has been recorded as corrupt.
	 */
	@Test(timeout = 60000)
	public void unreadableFileThrowsThenReturnsDefaults() {
		File missing = new File(System.getProperty("java.io.tmpdir"),
				"ar-filewaveprovider-missing-" + System.nanoTime() + ".wav");
		FileWaveDataProvider provider = new FileWaveDataProvider(missing);

		try {
			provider.getSampleRate();
			Assert.fail("Expected a RuntimeException for an unreadable file");
		} catch (RuntimeException expected) {
			Assert.assertTrue("cause should be the underlying IOException",
					expected.getCause() instanceof IOException);
		}

		Assert.assertEquals(0, provider.getSampleRate());
		Assert.assertEquals(0L, provider.getCountLong());
		Assert.assertEquals(0, provider.getChannelCount());
		Assert.assertEquals(0.0, provider.getDuration(), 0.0);
	}

	/**
	 * The shared load path records an unreadable file as corrupt: the first
	 * {@link FileWaveDataProvider#load()} throws a {@link RuntimeException}
	 * wrapping the underlying {@link IOException}, and a subsequent load
	 * short-circuits to {@code null} because the file is now tracked as corrupt
	 * rather than retried. This pins the fifth corrupt-tracking call site, which
	 * the metadata-accessor tests do not reach.
	 */
	@Test(timeout = 60000)
	public void loadTracksCorruptFileThenReturnsNull() {
		File missing = new File(System.getProperty("java.io.tmpdir"),
				"ar-filewaveprovider-load-missing-" + System.nanoTime() + ".wav");
		ExposedProvider provider = new ExposedProvider(missing);

		try {
			provider.callLoad();
			Assert.fail("Expected a RuntimeException for an unreadable file");
		} catch (RuntimeException expected) {
			Assert.assertTrue("cause should be the underlying IOException",
					expected.getCause() instanceof IOException);
		}

		Assert.assertNull("a corrupt file should load as null on subsequent access",
				provider.callLoad());
	}

	/**
	 * A file that was absent when it was read (its volume was not mounted) is read once it
	 * is there, by the provider that failed and by a new one, without being forgotten: only
	 * its absence was recorded, not that its content is unreadable.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void anAbsentFileIsReadOnceItIsThere() throws IOException {
		File file = new File(System.getProperty("java.io.tmpdir"),
				"ar-filewaveprovider-absent-" + System.nanoTime() + ".wav");
		file.deleteOnExit();
		ExposedProvider provider = new ExposedProvider(file);

		try {
			provider.callLoad();
			Assert.fail("Expected a RuntimeException for an absent file");
		} catch (RuntimeException expected) {
			Assert.assertTrue(expected.getCause() instanceof IOException);
		}
		Assert.assertFalse("it is unreadable while it is absent", provider.isReadable());

		Files.copy(writeWav(1, 50).toPath(), file.toPath());

		Assert.assertTrue(provider.isReadable());
		Assert.assertNotNull(provider.callLoad());
		Assert.assertEquals(44100, new FileWaveDataProvider(file).getSampleRate());
	}

	/**
	 * {@link FileWaveDataProvider#getChannelData(int, double)} reports the provider key through
	 * an {@link IllegalStateException} when the source cannot be loaded, rather than leaking the
	 * low-level load failure or dereferencing absent audio. The first access propagates the load
	 * failure out of {@code get()} (its validity predicate dereferences the loaded data, so the
	 * corrupt source never surfaces as a {@code null} return), which the guard wraps so the key is
	 * reported.
	 */
	@Test(timeout = 60000)
	public void getChannelDataReportsKeyForUnreadableSource() {
		File missing = new File(System.getProperty("java.io.tmpdir"),
				"ar-filewaveprovider-channel-missing-" + System.nanoTime() + ".wav");
		FileWaveDataProvider provider = new FileWaveDataProvider(missing);

		try {
			provider.getChannelData(0, 1.0);
			Assert.fail("getChannelData on an unreadable source must throw");
		} catch (IllegalStateException e) {
			Assert.assertTrue("the exception message must name the provider key",
					e.getMessage().contains(missing.getPath()));
		}
	}

	/**
	 * {@link FileWaveDataProvider#getIdentifier()} reports an absent identifier
	 * (rather than throwing) for a file that cannot be read yet, caches nothing for
	 * it, and reports the file's MD5 hash once it can be read: the identifier
	 * cache must tolerate a mapping function that yields no value, and a later
	 * call must recompute it instead of remembering the earlier absence.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void identifierIsAbsentUntilTheFileCanBeRead() throws IOException {
		File pending = new File(System.getProperty("java.io.tmpdir"),
				"ar-filewaveprovider-identifier-" + System.nanoTime() + ".wav");
		pending.deleteOnExit();
		FileWaveDataProvider provider = new FileWaveDataProvider(pending);

		Assert.assertNull("an unreadable file has no identifier", provider.getIdentifier());
		Assert.assertNull("an absent identifier is not cached as a value", provider.getIdentifier());

		File source = writeWav(1, 50);
		Files.copy(source.toPath(), pending.toPath());

		String expected;
		try (InputStream in = Files.newInputStream(pending.toPath())) {
			expected = DigestUtils.md5Hex(in);
		}

		Assert.assertEquals("the identifier is the MD5 hash once the file is readable",
				expected, provider.getIdentifier());
		Assert.assertEquals("a second provider for the same path shares the identifier",
				expected, new FileWaveDataProvider(pending).getIdentifier());
	}

	/**
	 * {@link FileWaveDataProvider#computeIdentifier(File)} hashes the file's current
	 * bytes with the same algorithm as {@link FileWaveDataProvider#getIdentifier()},
	 * but never reads or fills the per-path cache: after the path is rewritten, the
	 * cached identifier is unchanged while the computed one follows the new bytes.
	 * A null or unreadable file has no identifier.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void computeIdentifierBypassesTheCache() throws IOException {
		File file = File.createTempFile("ar-filewaveprovider-compute", ".wav");
		file.deleteOnExit();
		Files.write(file.toPath(), "first content".getBytes(StandardCharsets.UTF_8));

		String cached = new FileWaveDataProvider(file).getIdentifier();
		Assert.assertEquals("the computed identifier matches the cached one for unchanged bytes",
				cached, FileWaveDataProvider.computeIdentifier(file));

		Files.write(file.toPath(), "second content".getBytes(StandardCharsets.UTF_8));
		String expected;
		try (InputStream in = Files.newInputStream(file.toPath())) {
			expected = DigestUtils.md5Hex(in);
		}

		Assert.assertEquals("the computed identifier reflects the current bytes",
				expected, FileWaveDataProvider.computeIdentifier(file));
		Assert.assertEquals("computing does not refresh the cached identifier",
				cached, new FileWaveDataProvider(file).getIdentifier());

		Assert.assertNull("a null file has no identifier", FileWaveDataProvider.computeIdentifier(null));
		Assert.assertNull("a missing file has no identifier",
				FileWaveDataProvider.computeIdentifier(new File(file.getPath() + ".missing")));
		FileWaveDataProvider.forget(file.getPath());
	}

	/**
	 * {@link FileWaveDataProvider#forget(String)} clears both path-keyed caches. A
	 * path that failed to read stays unreadable after a valid WAV is written there,
	 * and its old identifier persists, until the path is forgotten; after that a new
	 * provider reads the new file and hashes its current bytes. Forgetting a null
	 * path, or a path with nothing cached, is a no-op.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void forgetClearsCorruptRecordAndIdentifier() throws IOException {
		File file = File.createTempFile("ar-filewaveprovider-forget", ".wav");
		file.deleteOnExit();
		Files.write(file.toPath(), "this is not a wav".getBytes(StandardCharsets.UTF_8));
		String path = file.getPath();

		String malformedId = new FileWaveDataProvider(file).getIdentifier();
		try {
			new FileWaveDataProvider(file).getSampleRate();
			Assert.fail("Expected a RuntimeException for a malformed WAV");
		} catch (RuntimeException expected) {
			Assert.assertTrue(expected.getCause() instanceof IOException);
		}

		Files.copy(writeWav(1, 50).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
		Assert.assertFalse("the corrupt record outlives the rewrite until forgotten",
				new FileWaveDataProvider(file).isReadable());
		Assert.assertEquals("the old identifier outlives the rewrite until forgotten",
				malformedId, new FileWaveDataProvider(file).getIdentifier());

		FileWaveDataProvider.forget(null);
		FileWaveDataProvider.forget(path + ".never-read");
		FileWaveDataProvider.forget(path);

		String expected;
		try (InputStream in = Files.newInputStream(file.toPath())) {
			expected = DigestUtils.md5Hex(in);
		}

		FileWaveDataProvider fresh = new FileWaveDataProvider(file);
		Assert.assertTrue("a forgotten path is read again", fresh.isReadable());
		Assert.assertEquals(44100, fresh.getSampleRate());
		Assert.assertNotEquals(malformedId, expected);
		Assert.assertEquals("a forgotten path is hashed again", expected, fresh.getIdentifier());
	}

	/**
	 * {@link FileWaveDataProvider#forget(String)} evicts the decoded samples cached
	 * for a path, so a provider that already decoded the file before it was
	 * rewritten in place decodes the new bytes rather than reusing the old samples.
	 * The provider is created before the rewrite on purpose: a provider created
	 * afterwards evicts the cache in its constructor and would not show the defect.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void forgetEvictsDecodedSamples() throws IOException {
		File file = File.createTempFile("ar-filewaveprovider-forgetdecoded", ".wav");
		file.deleteOnExit();
		Files.copy(writeWav(1, 50).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);

		FileWaveDataProvider provider = new FileWaveDataProvider(file);
		WaveData before = provider.get();
		Assert.assertEquals(1, before.getChannelCount());
		Assert.assertEquals(50, before.getFrameCount());

		Files.copy(writeWav(2, 80).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
		Assert.assertSame("the decoded samples outlive the rewrite until forgotten",
				before, provider.get());

		FileWaveDataProvider.forget(file.getPath());

		WaveData after = provider.get();
		Assert.assertNotSame("a forgotten path is decoded again", before, after);
		Assert.assertEquals(2, after.getChannelCount());
		Assert.assertEquals(80, after.getFrameCount());
	}

	/**
	 * {@link FileWaveDataProvider#forget(String)} invalidates a provider's header
	 * together with its decoded samples. A provider that read both before its file
	 * was rewritten with a different channel count, sample rate and length reports
	 * the new metadata after the path is forgotten, consistent with what
	 * {@link FileWaveDataProvider#get()} then decodes, rather than pairing the old
	 * header with the new samples.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void forgetInvalidatesHeaderWithDecodedSamples() throws IOException {
		File file = File.createTempFile("ar-filewaveprovider-forgetheader", ".wav");
		file.deleteOnExit();
		Files.copy(writeWav(1, 50, 44100).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);

		FileWaveDataProvider provider = new FileWaveDataProvider(file);
		Assert.assertEquals(1, provider.getChannelCount());
		Assert.assertEquals(44100, provider.getSampleRate());
		Assert.assertEquals(50L, provider.getCountLong());
		Assert.assertEquals(1, provider.get().getChannelCount());

		Files.copy(writeWav(2, 96, 48000).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
		FileWaveDataProvider.forgetFile(file);

		WaveData after = provider.get();
		Assert.assertEquals(2, after.getChannelCount());
		Assert.assertEquals(96, after.getFrameCount());
		Assert.assertEquals(48000, after.getSampleRate());

		Assert.assertEquals("channel count agrees with the decoded samples",
				after.getChannelCount(), provider.getChannelCount());
		Assert.assertEquals("sample rate agrees with the decoded samples",
				after.getSampleRate(), provider.getSampleRate());
		Assert.assertEquals("frame count agrees with the decoded samples",
				(long) after.getFrameCount(), provider.getCountLong());
		Assert.assertEquals("duration reflects the rewritten file",
				96.0 / 48000.0, provider.getDuration(), 1e-9);
	}

	/**
	 * {@link FileWaveDataProvider#forgetFile(File)} forgets a file under both the
	 * path it was given as and its absolute path, so a file rewritten in place is
	 * hashed again whichever form a later provider is created with. The file is
	 * reached through a relative path so the two forms differ. A null file is
	 * ignored.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void forgetFileClearsBothPathForms() throws IOException {
		File file = File.createTempFile("ar-filewaveprovider-forgetfile", ".wav",
				new File(System.getProperty("user.dir")));
		file.deleteOnExit();
		File relative = new File(file.getName());
		Assert.assertNotEquals("the fixture must have two path forms",
				relative.getPath(), relative.getAbsolutePath());

		Files.copy(writeWav(1, 50).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
		String oldId = new FileWaveDataProvider(relative).getIdentifier();
		Assert.assertEquals(oldId, new FileWaveDataProvider(relative.getAbsolutePath()).getIdentifier());

		Files.copy(writeWav(2, 80).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
		String newId;
		try (InputStream in = Files.newInputStream(file.toPath())) {
			newId = DigestUtils.md5Hex(in);
		}
		Assert.assertNotEquals(oldId, newId);

		FileWaveDataProvider.forgetFile(null);
		FileWaveDataProvider.forgetFile(relative);

		Assert.assertEquals("the given path form is hashed again",
				newId, new FileWaveDataProvider(relative).getIdentifier());
		Assert.assertEquals("the absolute path form is hashed again",
				newId, new FileWaveDataProvider(relative.getAbsolutePath()).getIdentifier());
	}

	/**
	 * {@link FileWaveDataProvider#forgetFile(File)} forgets a file whichever spelling
	 * of its path it is given: a provider created with the canonical path, the form a
	 * library walk uses, hashes the rewritten bytes after the file is forgotten through
	 * a spelling that passes through a symbolic link to its directory.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void forgetFileClearsTheCanonicalForm() throws IOException {
		File dir = Files.createTempDirectory("ar-filewaveprovider-spelling").toFile().getCanonicalFile();
		File file = new File(dir, "take.wav");
		Files.copy(writeWav(1, 50).toPath(), file.toPath());
		File link = new File(dir, "linked");
		Files.createSymbolicLink(link.toPath(), dir.toPath());

		String canonical = file.getCanonicalPath();
		String oldId = new FileWaveDataProvider(canonical).getIdentifier();

		Files.copy(writeWav(2, 80).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
		String newId;
		try (InputStream in = Files.newInputStream(file.toPath())) {
			newId = DigestUtils.md5Hex(in);
		}
		Assert.assertNotEquals(oldId, newId);

		FileWaveDataProvider.forgetFile(new File(link, "take.wav"));
		Assert.assertEquals("the canonical spelling is hashed again",
				newId, new FileWaveDataProvider(canonical).getIdentifier());
	}

	/**
	 * {@link FileWaveDataProvider#forget(String)} retains nothing per forgotten
	 * path: forgetting 10,000 distinct paths leaves every static map and
	 * collection {@link FileWaveDataProvider} declares no larger than before, and
	 * none of them holds any of the forgotten paths. A per-path record of forgets
	 * would grow by one entry per path for the life of the JVM.
	 *
	 * @throws IllegalAccessException if a static field cannot be read
	 */
	@Test(timeout = 60000)
	public void forgetRetainsNothingPerPath() throws IllegalAccessException {
		String prefix = "ar-filewaveprovider-forget-bounded-" + System.nanoTime() + "-";
		int before = retainedStaticEntries();

		for (int i = 0; i < 10_000; i++) {
			FileWaveDataProvider.forget(prefix + i);
		}

		Assert.assertTrue("forgetting distinct paths must not grow retained state",
				retainedStaticEntries() <= before);

		for (Field field : FileWaveDataProvider.class.getDeclaredFields()) {
			if (!Modifier.isStatic(field.getModifiers())) continue;
			field.setAccessible(true);
			Object value = field.get(null);
			Collection<?> entries = value instanceof Map ? ((Map<?, ?>) value).keySet()
					: value instanceof Collection ? (Collection<?>) value : null;
			if (entries == null) continue;
			synchronized (entries) {
				for (Object entry : entries) {
					Assert.assertFalse(field.getName() + " retains a forgotten path",
							String.valueOf(entry).startsWith(prefix));
				}
			}
		}
	}

	/**
	 * Counts the entries held by every static map and collection
	 * {@link FileWaveDataProvider} declares.
	 *
	 * @return the total number of entries
	 * @throws IllegalAccessException if a static field cannot be read
	 */
	private static int retainedStaticEntries() throws IllegalAccessException {
		int total = 0;
		for (Field field : FileWaveDataProvider.class.getDeclaredFields()) {
			if (!Modifier.isStatic(field.getModifiers())) continue;
			field.setAccessible(true);
			Object value = field.get(null);
			if (value instanceof Map) total += ((Map<?, ?>) value).size();
			else if (value instanceof Collection) total += ((Collection<?>) value).size();
		}
		return total;
	}

	/**
	 * A {@link FileWaveDataProvider#forget(String)} that lands after a provider
	 * has probed its header but before it publishes it leaves the published header
	 * stale: the next metadata call probes the file again and reports the rewritten
	 * file's metadata. The race is reproduced deterministically by rewriting and
	 * forgetting the file from {@link FileWaveDataProvider#headerProbed()} on the
	 * first probe only.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 60000)
	public void forgetBetweenProbeAndPublishForcesReread() throws IOException {
		File file = File.createTempFile("ar-filewaveprovider-forgetrace", ".wav");
		file.deleteOnExit();
		Files.copy(writeWav(1, 50, 44100).toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
		File rewrite = writeWav(2, 96, 48000);

		ProbeHookProvider provider = new ProbeHookProvider(file, () -> {
			try {
				Files.copy(rewrite.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			FileWaveDataProvider.forgetFile(file);
		});

		Assert.assertEquals("the racing call returns what it probed", 1, provider.getChannelCount());
		Assert.assertEquals(1, provider.probes);

		Assert.assertEquals("the next call reads the header again", 2, provider.getChannelCount());
		Assert.assertEquals(2, provider.probes);
		Assert.assertEquals(48000, provider.getSampleRate());
		Assert.assertEquals(96L, provider.getCountLong());
		Assert.assertEquals("no further forget, so the header stays cached", 2, provider.probes);
	}

	/**
	 * Forgetting one path invalidates the header cached for that path only: a
	 * provider for another path keeps its header without probing it again, while
	 * a provider for the forgotten path probes again whichever spelling of the
	 * path was forgotten. {@link FileWaveDataProvider#forgetFile(File)} forgets
	 * one file once, however many forms of its path it clears.
	 *
	 * @throws IOException if the fixtures cannot be written
	 */
	@Test(timeout = 60000)
	public void forgetInvalidatesOnlyTheForgottenPath() throws IOException {
		File a = writeWav(1, 50);
		File b = writeWav(2, 60);
		ProbeHookProvider providerA = new ProbeHookProvider(a, () -> { });
		ProbeHookProvider providerB = new ProbeHookProvider(b, () -> { });

		Assert.assertEquals(1, providerA.getChannelCount());
		Assert.assertEquals(2, providerB.getChannelCount());
		Assert.assertEquals(1, providerA.probes);
		Assert.assertEquals(1, providerB.probes);

		FileWaveDataProvider.forgetFile(a);

		Assert.assertEquals(2, providerB.getChannelCount());
		Assert.assertEquals("forgetting another path left this header stale", 1, providerB.probes);
		Assert.assertEquals(1, providerA.getChannelCount());
		Assert.assertEquals("the forgotten path is probed again", 2, providerA.probes);
		Assert.assertEquals(44100, providerA.getSampleRate());
		Assert.assertEquals("one forget costs one probe", 2, providerA.probes);

		File parent = a.getAbsoluteFile().getParentFile();
		File respelled = new File(new File(parent, "."), a.getName());
		Assert.assertNotEquals(a.getAbsolutePath(), respelled.getPath());
		FileWaveDataProvider.forget(respelled.getPath());

		Assert.assertEquals(1, providerA.getChannelCount());
		Assert.assertEquals("another spelling of the path is the same path", 3, providerA.probes);
		Assert.assertEquals(2, providerB.getChannelCount());
		Assert.assertEquals(1, providerB.probes);
	}

	/**
	 * Counts header probes and runs an action from the first one, between the
	 * probe and the publish of its result.
	 */
	private static class ProbeHookProvider extends FileWaveDataProvider {
		/** The action to run from the first probe only. */
		private final Runnable onFirstProbe;

		/** How many times the header has been probed. */
		int probes;

		/**
		 * Creates a provider for the given file.
		 *
		 * @param file         the file to wrap
		 * @param onFirstProbe the action to run between the first probe and its publish
		 */
		ProbeHookProvider(File file, Runnable onFirstProbe) {
			super(file);
			this.onFirstProbe = onFirstProbe;
		}

		/** Counts the probe and, on the first one, runs the action. */
		@Override
		protected void headerProbed() {
			if (++probes == 1) onFirstProbe.run();
		}
	}

	/**
	 * Reports a zero sample rate for an otherwise readable file, standing in for a
	 * WAV whose header declares a non-positive rate. The reader does not reject
	 * such a header, so this pins that {@link FileWaveDataProvider#isReadable()}
	 * treats it as unreadable without relying on a corrupt-file record.
	 */
	private static class ZeroRateProvider extends FileWaveDataProvider {
		/**
		 * Creates a provider for the given file.
		 *
		 * @param file the file to wrap
		 */
		ZeroRateProvider(File file) {
			super(file);
		}

		/**
		 * @return zero, standing in for a header that declares no usable rate
		 */
		@Override
		public int getSampleRate() {
			return 0;
		}
	}

	/**
	 * Exposes the protected {@link FileWaveDataProvider#load()} so the shared
	 * corrupt-tracking load path can be exercised directly from this test
	 * package, where {@link FileWaveDataProvider#get()} cannot reach the
	 * corrupt-null branch (its validity predicate dereferences the loaded data).
	 */
	private static class ExposedProvider extends FileWaveDataProvider {
		/**
		 * Creates a provider for the given file.
		 *
		 * @param file the file to load
		 */
		ExposedProvider(File file) {
			super(file);
		}

		/**
		 * Invokes the inherited protected {@link FileWaveDataProvider#load()}.
		 *
		 * @return the loaded data, or {@code null} if the file is tracked as corrupt
		 */
		WaveData callLoad() {
			return load();
		}
	}
}
