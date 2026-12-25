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
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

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
	 * attempts. Synchronized because analysis threads record failures while
	 * {@link #forget(String)} removes entries.
	 */
	private static final List<String> corruptFiles = Collections.synchronizedList(new ArrayList<>());

	/**
	 * Cache mapping file paths to their MD5-based identifier strings. A
	 * concurrent map because it is read and written from several threads at
	 * once — background library analysis and interactive clients — and a file
	 * whose identifier cannot be computed yet (it is still being written)
	 * caches nothing, so a later call recomputes it.
	 */
	private static final Map<String, String> identifiers = new ConcurrentHashMap<>();

	/**
	 * Advanced by every {@link #forget(String)}, whatever the path. A provider's
	 * cached header is per instance, so it cannot be evicted the way the shared
	 * caches are; instead each provider records the epoch its header was read
	 * under and reads the header again once the epoch has moved. A forget of any
	 * path therefore costs every provider one extra header probe, but nothing is
	 * retained per forgotten path, so this state stays one counter however many
	 * paths are forgotten over the life of the JVM.
	 */
	private static final AtomicLong forgetEpoch = new AtomicLong();

	/**
	 * Cached stream properties (sample rate, frame count, channel count) paired
	 * with the {@link #forgetEpoch} they were read under; lazily probed from the
	 * file header without decoding samples. The pair is one immutable object held
	 * in one volatile field, so a reader always sees a header together with the
	 * epoch it was actually read under.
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
	 * provider may already have read (sample-pack import placing a file), or that
	 * probes a temporary file it is about to delete, calls this. It is on this
	 * type because this type owns the caches.</p>
	 *
	 * @param path the file path to forget; a null path is ignored
	 */
	public static void forget(String path) {
		if (path == null) return;
		identifiers.remove(path);
		corruptFiles.removeIf(path::equals);
		forgetEpoch.incrementAndGet();
		clearKey(path);
	}

	/**
	 * Forgets everything this type has cached about a file, under both the path
	 * it was given as and its absolute path. The caches are keyed by the path
	 * string a provider was created with, and callers reach the same file through
	 * either form ({@code new FileWaveDataProvider(file)} uses
	 * {@link File#getPath()}, analysis by path usually the absolute one), so
	 * forgetting only one form can leave the other reporting the old content.
	 *
	 * @param file the file to forget; a null file is ignored
	 * @see #forget(String)
	 */
	public static void forgetFile(File file) {
		if (file == null) return;
		forget(file.getPath());
		forget(file.getAbsolutePath());
	}

	/**
	 * Returns whether this file can be read, honoring the
	 * {@link WaveDataProvider#isReadable()} contract that a readable provider
	 * reports a positive sample rate. A file already recorded as corrupt after a
	 * prior failed read is answered from the corrupt-file record alone, so a file
	 * that has failed once in this JVM is reported unreadable without being
	 * reopened. For a file not yet marked corrupt the sample rate is read from the
	 * header (lazily, and cached), so a header reporting a non-positive rate is
	 * reported unreadable rather than entering analysis with a zero rate.
	 *
	 * @return true if the file is not marked corrupt and its header reports a
	 *         positive sample rate
	 */
	@Override
	public boolean isReadable() {
		return !corruptFiles.contains(getResourcePath()) && getSampleRate() > 0;
	}

	@Override
	public int getSampleRate() {
		if (corruptFiles.contains(getResourcePath())) return 0;
		if (header().getFrameCount() > Integer.MAX_VALUE) throw new UnsupportedOperationException();
		return header().getSampleRate();
	}

	@Override
	public long getCountLong() {
		if (corruptFiles.contains(getResourcePath())) return 0;
		if (header().getFrameCount() > Integer.MAX_VALUE) throw new UnsupportedOperationException();
		return header().getFrameCount();
	}

	@Override
	public double getDuration() {
		if (corruptFiles.contains(getResourcePath())) return 0.0;
		return header().getDuration();
	}

	@Override
	public int getChannelCount() {
		if (corruptFiles.contains(getResourcePath())) return 0;
		return header().getChannelCount();
	}

	/**
	 * Returns the file's stream properties, probing the header (without decoding
	 * samples) on first use with the decoder the file's extension selects, and
	 * caching the result. The cached header is read again once any path has been
	 * {@link #forget(String) forgotten} since it was read. The epoch is taken
	 * before the probe and published with the header in one write, so a forget
	 * racing the probe leaves the published pair stale and the next call reads it
	 * again. A file that cannot be probed is recorded as corrupt.
	 *
	 * @return the header
	 * @throws RuntimeException wrapping the {@link IOException} if the header
	 *                          cannot be read, after marking the file corrupt
	 */
	private AudioFileHeader header() {
		long epoch = forgetEpoch.get();
		CachedHeader current = header;

		if (current == null || current.epoch() != epoch) {
			AudioFileHeader probed = readTracking(() -> AudioFileType.readHeader(new File(resourcePath)));
			headerProbed();
			current = new CachedHeader(probed, epoch);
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
	 * A probed header and the {@link #forgetEpoch} it was read under, published
	 * together so neither can be observed without the other.
	 *
	 * @param header the probed stream properties
	 * @param epoch  the forget epoch read before the probe
	 */
	private record CachedHeader(AudioFileHeader header, long epoch) { }

	/**
	 * Loads the audio file and returns its audio data.
	 *
	 * @return the loaded WaveData, or null if the file is marked corrupt
	 * @throws RuntimeException wrapping any IOException encountered during loading
	 */
	@Override
	protected WaveData load() {
		if (corruptFiles.contains(getResourcePath())) return null;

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
	 * @throws RuntimeException wrapping any {@link IOException} encountered,
	 *                          after marking the file corrupt
	 */
	private <T> T readTracking(FileOperation<T> operation) {
		try {
			return operation.read();
		} catch (IOException e) {
			corruptFiles.add(getResourcePath());
			throw new RuntimeException(e);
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
