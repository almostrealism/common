/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio.data;

import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.WaveOutput;
import org.almostrealism.audio.format.AudioFileHeader;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.io.Console;
import org.apache.commons.codec.digest.DigestUtils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Paths;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A wave data provider that loads audio from files on the filesystem, in any
 * format {@link AudioFileType} supports (WAV, AIFF, FLAC, MP3).
 *
 * <p>FileWaveDataProvider is the primary implementation for file-based audio loading.
 * It lazily loads file metadata (sample rate, frame count, channels) on first access
 * and caches the loaded {@link WaveData} for subsequent requests. File identity is
 * determined by MD5 hash of the file contents.</p>
 *
 * <h2>Features</h2>
 * <ul>
 *   <li>Lazy loading of file metadata and audio data</li>
 *   <li>Automatic caching of loaded data per hardware context</li>
 *   <li>MD5-based content identification for deduplication</li>
 *   <li>Corrupt file tracking to avoid repeated load failures</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * FileWaveDataProvider provider = new FileWaveDataProvider("/path/to/audio.wav");
 * WaveData data = provider.get();
 * double duration = provider.getDuration();
 * int sampleRate = provider.getSampleRate();
 * }</pre>
 *
 * @see WaveDataProvider
 * @see WaveData
 */
public class FileWaveDataProvider extends WaveDataProviderAdapter implements PathResource {
	/**
	 * Paths of files that failed to load; these are skipped on subsequent access
	 * attempts. The value is whether the file was absent when it failed: that says
	 * nothing about its content, so such an entry holds only while the file is still
	 * absent (see {@link #isCorrupt()}). A concurrent map because analysis threads
	 * record failures while {@link #forget(String)} removes entries.
	 */
	private static final Map<String, Boolean> corruptFiles = new ConcurrentHashMap<>();

	/**
	 * Cache mapping file paths to their MD5-based identifier strings. A
	 * concurrent map because it is read and written from several threads at
	 * once — background library analysis and interactive clients — and a file
	 * whose identifier cannot be computed yet (it is still being written)
	 * caches nothing, so a later call recomputes it.
	 */
	private static final Map<String, String> identifiers = new ConcurrentHashMap<>();

	/** The most paths {@link #headerVersions} holds a version for. */
	private static final int HEADER_VERSIONS = 1 << 16;

	/**
	 * The current version of the header of each recently probed path, keyed by
	 * {@link #headerKey(String) the path in normalized absolute form} so every
	 * spelling of a path shares one version. A provider's cached header is per
	 * instance, so it cannot be evicted the way the shared caches are; instead each
	 * provider remembers the version its header was read under and reads the
	 * header again once that is no longer the path's version.
	 *
	 * <p>{@link #forget(String)} removes the forgotten path's version, so only
	 * providers for that path probe again, and forgetting adds nothing. Probing
	 * adds a version for a path that has none; once {@link #HEADER_VERSIONS}
	 * paths have one, an arbitrary other path's version is dropped, which costs
	 * that path's providers one extra probe and keeps this state bounded however
	 * many paths are probed or forgotten.</p>
	 */
	private static final Map<String, Object> headerVersions = new ConcurrentHashMap<>();

	/**
	 * Cached stream properties (sample rate, frame count, channel count) paired
	 * with the {@link #headerVersions version} they were read under; lazily probed
	 * from the file header without decoding samples. The pair is one immutable
	 * object held in one volatile field, so a reader always sees a header together
	 * with the version it was actually read under.
	 */
	private volatile CachedHeader header;

	/** Filesystem path to the audio file. */
	private String resourcePath;

	/** Creates an uninitialized FileWaveDataProvider; resourcePath must be set before use. */
	public FileWaveDataProvider() { }

	/**
	 * Creates a FileWaveDataProvider for the given file.
	 *
	 * @param file the audio file to load
	 */
	public FileWaveDataProvider(File file) {
		this(file.getPath());
	}

	/**
	 * Creates a FileWaveDataProvider for the given file path.
	 *
	 * @param resourcePath filesystem path to the audio file; must not be null
	 */
	public FileWaveDataProvider(String resourcePath) {
		if (resourcePath == null) {
			throw new IllegalArgumentException();
		} else if (resourcePath.contains(":")) {
			warn("Potentially invalid resource path (" + resourcePath + ")",
					new RuntimeException());
		}

		setResourcePath(resourcePath);
	}

	@Override
	public String getKey() { return getResourcePath(); }

	/**
	 * Returns the path of the audio file: this provider supplies the whole of it.
	 *
	 * @return the path of the audio file
	 */
	@Override
	public String getResourcePath() {
		return resourcePath;
	}

	/**
	 * Sets the filesystem path to the audio file, clearing the cached key.
	 *
	 * @param resourcePath the new file path
	 */
	public void setResourcePath(String resourcePath) {
		clearKey(resourcePath);
		this.resourcePath = resourcePath;
		this.header = null;
	}

	@Override
	public String getIdentifier() {
		return identifiers.computeIfAbsent(getKey(), k -> computeIdentifier(new File(k)));
	}

	/**
	 * Computes the content identifier of a file from its current bytes: the
	 * lowercase hexadecimal MD5 of the whole file, the same value
	 * {@link #getIdentifier()} reports. This is the one definition of that
	 * identity.
	 *
	 * <p>Unlike {@link #getIdentifier()}, this never consults or fills the
	 * per-path identifier cache, so it reflects the file as it is now even if
	 * the path was rewritten after it was first identified. Callers that must
	 * check whether a file still holds the content it was identified by use
	 * this rather than the cached value.</p>
	 *
	 * @param file the file to identify
	 * @return the identifier, or {@code null} if the file is {@code null} or
	 *         cannot be read
	 */
	public static String computeIdentifier(File file) {
		if (file == null) return null;

		try (InputStream is = Files.newInputStream(file.toPath())) {
			return DigestUtils.md5Hex(is);
		} catch (IOException e) {
			return null;
		}
	}

	/**
	 * Forgets everything cached about the given path: its content identifier, any
	 * record that a read of it failed, its decoded samples, and the header every
	 * provider for that path has cached. Any provider at that path, including one
	 * created before this call, recomputes the MD5 from the file's current bytes,
	 * reads its header again and decodes the file again rather than reporting it
	 * corrupt or reusing old metadata or samples, so its metadata and samples
	 * always describe the same bytes.
	 *
	 * <p>These path-keyed caches are otherwise never invalidated, so a path
	 * rewritten with different content in the same JVM would report its old
	 * identity and samples, and a valid file written where a malformed one once
	 * failed to read would be reported unreadable. Code that writes new content to a path a
	 * provider may already have read (sample-pack import placing a file), that
	 * probes a temporary file it is about to delete, or that reads a file another
	 * program may have saved again since, calls this. It is on this type because
	 * this type owns the caches. Forgetting an unchanged file only costs reading it
	 * again: samples already handed out stay valid.</p>
	 *
	 * @param path the file path to forget; a null path is ignored
	 */
	public static void forget(String path) {
		if (path == null) return;
		identifiers.remove(path);
		corruptFiles.remove(path);
		headerVersions.remove(headerKey(path));
		clearKey(path);
	}

	/**
	 * Returns the key under which the header version of a path is kept: the path in
	 * absolute, normalized form, so that {@code dir/./x.wav}, {@code dir/../dir/x.wav}
	 * and the absolute path name one file. A path that cannot be parsed is its own key.
	 *
	 * @param path the file path
	 * @return the key
	 */
	private static String headerKey(String path) {
		try {
			return Paths.get(path).toAbsolutePath().normalize().toString();
		} catch (InvalidPathException e) {
			return path;
		}
	}

	/**
	 * Returns the current header version of the path with the given key, adding one
	 * when the path has none and dropping another path's version when that leaves
	 * more than {@link #HEADER_VERSIONS} held.
	 *
	 * @param key the {@link #headerKey header key} of the path
	 * @return the version
	 */
	private static Object headerVersion(String key) {
		// Past HEADER_VERSIONS paths, eviction makes repeated sweeps re-probe unforgotten headers;
		// tracked by the tracker task to replace the static path caches with a library-owned cache
		Object version = headerVersions.get(key);
		if (version != null) return version;

		version = headerVersions.computeIfAbsent(key, k -> new Object());

		Iterator<String> held = headerVersions.keySet().iterator();
		while (headerVersions.size() > HEADER_VERSIONS && held.hasNext()) {
			String other = held.next();
			if (!other.equals(key)) headerVersions.remove(other);
		}

		return version;
	}

	/**
	 * Forgets everything this type has cached about a file, under the path it was
	 * given as, its absolute path and its canonical path. The caches are keyed by
	 * the path string a provider was created with, and callers reach the same file
	 * through any of these forms ({@code new FileWaveDataProvider(file)} uses
	 * {@link File#getPath()}, analysis by path usually the absolute one, and a
	 * library walk the canonical one), so forgetting only some forms can leave
	 * another reporting the old content.
	 *
	 * @param file the file to forget; a null file is ignored
	 * @see #forget(String)
	 */
	public static void forgetFile(File file) {
		if (file == null) return;

		Set<String> spellings = new LinkedHashSet<>();
		spellings.add(file.getPath());
		spellings.add(file.getAbsolutePath());

		try {
			spellings.add(file.getCanonicalPath());
		} catch (IOException e) {
			// A path that cannot be resolved has no canonical form to have been cached under
		}

		spellings.forEach(FileWaveDataProvider::forget);
	}

	/**
	 * Returns whether this file is recorded as unreadable after a failed read. The
	 * record of a file that was absent when it was read (it was moved, or its volume
	 * was not mounted) is dropped once the file is there, so it is read again. A file
	 * that was there and could not be read stays recorded until it is
	 * {@link #forget(String) forgotten}.
	 *
	 * @return whether reads of this file are to be skipped
	 */
	private boolean isCorrupt() {
		Boolean absent = corruptFiles.get(getResourcePath());
		if (absent == null) return false;
		if (!absent || !new File(getResourcePath()).exists()) return true;

		corruptFiles.remove(getResourcePath(), absent);
		return false;
	}

	/**
	 * Returns whether this file can be read, honoring the
	 * {@link WaveDataProvider#isReadable()} contract that a readable provider
	 * reports a positive sample rate. A file already recorded as corrupt after a
	 * prior failed read is answered from the corrupt-file record alone, so a file
	 * that has failed once in this JVM is reported unreadable without being
	 * reopened, unless it was absent then and is there now. For a file not yet marked corrupt the sample rate is read from the
	 * header (lazily, and cached), so a header reporting a non-positive rate is
	 * reported unreadable rather than entering analysis with a zero rate. A header
	 * that cannot be read makes the file unreadable too: that is the answer, not a
	 * failure of the question, so the cause is logged and nothing is thrown for it.
	 *
	 * @return true if the file is not marked corrupt and its header can be read and
	 *         reports a positive sample rate
	 */
	@Override
	public boolean isReadable() {
		try {
			return !isCorrupt() && getSampleRate() > 0;
		} catch (UncheckedIOException e) {
			warn(getResourcePath() + " cannot be read", e);
			return false;
		}
	}

	@Override
	public int getSampleRate() {
		if (isCorrupt()) return 0;
		if (header().getFrameCount() > Integer.MAX_VALUE) throw new UnsupportedOperationException();
		return header().getSampleRate();
	}

	@Override
	public long getCountLong() {
		if (isCorrupt()) return 0;
		if (header().getFrameCount() > Integer.MAX_VALUE) throw new UnsupportedOperationException();
		return header().getFrameCount();
	}

	@Override
	public double getDuration() {
		if (isCorrupt()) return 0.0;
		return header().getDuration();
	}

	@Override
	public int getChannelCount() {
		if (isCorrupt()) return 0;
		return header().getChannelCount();
	}

	/**
	 * Returns the file's stream properties, probing the header (without decoding
	 * samples) on first use with the decoder the file's extension selects, and
	 * caching the result. The cached header is read again once this provider's
	 * path has been {@link #forget(String) forgotten} since it was read, under any
	 * spelling; forgetting another path leaves it cached. The version is taken
	 * before the probe and published with the header in one write, so a forget
	 * racing the probe leaves the published pair stale and the next call reads it
	 * again. A file that cannot be probed is recorded as corrupt.
	 *
	 * @return the header
	 * @throws UncheckedIOException if the header cannot be read, after marking
	 *                              the file corrupt
	 */
	private AudioFileHeader header() {
		CachedHeader current = header;
		String key = current == null ? headerKey(resourcePath) : current.key();

		if (current == null || headerVersions.get(key) != current.version()) {
			Object version = headerVersion(key);
			AudioFileHeader probed = readTracking(() -> AudioFileType.readHeader(new File(resourcePath)));
			headerProbed();
			current = new CachedHeader(probed, key, version);
			header = current;
		}

		return current.header();
	}

	/**
	 * Called after this provider has probed its file's header and before it
	 * publishes the result. Does nothing; it exists so a test can run a
	 * {@link #forget(String)} at exactly this point and check that the header
	 * published afterwards is treated as stale.
	 */
	protected void headerProbed() { }

	/**
	 * A probed header and the {@link #headerVersions version} it was read under,
	 * published together so neither can be observed without the other.
	 *
	 * @param header  the probed stream properties
	 * @param key     the {@link #headerKey header key} of the probed path
	 * @param version the path's header version taken before the probe
	 */
	private record CachedHeader(AudioFileHeader header, String key, Object version) { }

	/**
	 * Loads the audio file and returns its audio data.
	 *
	 * @return the loaded WaveData, or null if the file is marked corrupt
	 * @throws UncheckedIOException if the file cannot be read
	 */
	@Override
	protected WaveData load() {
		if (isCorrupt()) return null;

		return readTracking(() -> {
			if (WaveOutput.enableVerbose)
				log("Loading " + resourcePath);

			return WaveData.load(new File(resourcePath));
		});
	}

	/**
	 * Executes a read against this provider's file, recording the file as
	 * corrupt so that later accesses are skipped rather than retried, and
	 * rethrowing as an unchecked exception when it cannot be read. Centralizes
	 * the corrupt-file bookkeeping shared by the
	 * header probe behind {@link #getSampleRate()}, {@link #getCountLong()},
	 * {@link #getDuration()} and {@link #getChannelCount()}, and {@link #load()}.
	 *
	 * @param operation the read to perform
	 * @param <T>       the type of value produced by the read
	 * @return the value produced by {@code operation}
	 * @throws UncheckedIOException wrapping any {@link IOException} encountered,
	 *                              after marking the file corrupt
	 */
	private <T> T readTracking(FileOperation<T> operation) {
		try {
			return operation.read();
		} catch (IOException e) {
			corruptFiles.put(getResourcePath(), !new File(getResourcePath()).exists());
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * A read against the backing audio file whose checked failures are funneled
	 * through {@link #readTracking(FileOperation)} so corrupt-file tracking
	 * lives in exactly one place.
	 *
	 * @param <T> the type of value produced by the read
	 */
	@FunctionalInterface
	private interface FileOperation<T> {
		/**
		 * Reads a value from the backing audio file.
		 *
		 * @return the value read
		 * @throws IOException if the file cannot be opened or read
		 */
		T read() throws IOException;
	}

	@Override
	public Console console() {
		return CellFeatures.console;
	}
}
