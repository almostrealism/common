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

package org.almostrealism.io;

import io.almostrealism.uml.Signature;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;

/**
 * Utility class for system-level operations and environment configuration.
 *
 * <p>SystemUtils provides methods for:</p>
 * <ul>
 *   <li>Platform detection (macOS, ARM64, etc.)</li>
 *   <li>Property and environment variable access with fallback</li>
 *   <li>macOS-specific paths (Application Support, Caches, Shared Containers)</li>
 *   <li>File downloading with optional digest verification that rejects a mismatch</li>
 *   <li>Directory creation utilities</li>
 *   <li>Finding a program in the directories of a {@code PATH}</li>
 * </ul>
 *
 * <h2>Property Access</h2>
 * <p>The {@link #getProperty(String)} method checks both system properties and
 * environment variables, preferring system properties. This allows configuration
 * via either JVM arguments or environment:</p>
 * <pre>{@code
 * // Set via -DAR_HARDWARE_LIBS=/tmp or AR_HARDWARE_LIBS=/tmp (env)
 * String libs = SystemUtils.getProperty("AR_HARDWARE_LIBS");
 *
 * // Check if a feature is enabled/disabled
 * Optional<Boolean> enabled = SystemUtils.isEnabled("AR_FEATURE");
 * }</pre>
 *
 * <h2>macOS Support</h2>
 * <p>Special support for macOS app sandboxing and shared containers:</p>
 * <pre>{@code
 * // Get app-specific paths
 * Path appSupport = SystemUtils.getAppSupportPath("MyApp");
 * Path caches = SystemUtils.getCachesPath();
 * Path shared = SystemUtils.getSharedContainer("TEAM.MyApp");
 * }</pre>
 *
 * @see Console
 */
public class SystemUtils {
	/** {@link MessageDigest} algorithm name for MD5, kept for legacy checksums. */
	public static final String MD5 = "MD5";

	/** {@link MessageDigest} algorithm name for SHA-256, the preferred integrity digest. */
	public static final String SHA_256 = "SHA-256";

	/** Utility class — not instantiable. */
	private SystemUtils() { }

	/**
	 * Returns true if running on ARM64 (aarch64) architecture.
	 *
	 * @return true for ARM64 processors (e.g., Apple Silicon)
	 */
	public static boolean isAarch64() {
		return "aarch64".equals(System.getProperty("os.arch"));
	}

	/**
	 * Returns true if running on macOS.
	 *
	 * @return true for macOS systems
	 */
	public static boolean isMacOS() {
		return System.getProperty("os.name", "").contains("Mac OS X");
	}

	/** Milliseconds the sustained probe write may block before the audio output device is treated as unusable. */
	private static final long AUDIO_PROBE_TIMEOUT_MS = 2000;

	/** Small line buffer (frames) so the probe write cannot be fully buffered without real draining. */
	private static final int PROBE_LINE_BUFFER_FRAMES = 2048;

	/** Frames of silence the probe writes (0.5s at 44.1kHz) — far more than the line buffer holds. */
	private static final int PROBE_WRITE_FRAMES = 22050;

	/** Cached result of {@link #isAudioOutputAvailable()}; {@code null} until first probed. */
	private static Boolean audioOutputAvailable;

	/**
	 * Returns whether this host has an audio output device that actually drains samples, probed once
	 * and cached for the life of the JVM.
	 *
	 * <p>A headless or virtualized host — a CI runner, for example — can hand out a
	 * {@link SourceDataLine} that opens, accepts an initial burst, and even reports it drained, yet
	 * never advances its hardware read position: nothing is really played, so sustained real-time
	 * playback stalls (this is what leaves {@code renderedFrames} pinned and blocks
	 * {@link SourceDataLine#write} in the real-time playback tests). A short burst therefore cannot tell
	 * a real device from that one. This opens a line with a deliberately small buffer and, on a worker
	 * thread bounded by {@value #AUDIO_PROBE_TIMEOUT_MS} ms, writes {@value #PROBE_WRITE_FRAMES} frames of
	 * silence — far more than the buffer holds — then drains. That write can only complete if the device
	 * actually drains (advances its read position) to make room; on a non-draining device it blocks once
	 * the buffer fills and the bounded wait elapses to a negative result. Silence is written, so a working
	 * device makes no audible sound. The result is cached so the probe runs at most once.</p>
	 *
	 * @return whether a usable, draining audio output device is present
	 */
	public static synchronized boolean isAudioOutputAvailable() {
		if (audioOutputAvailable == null) {
			audioOutputAvailable = probeAudioOutput();
		}

		return audioOutputAvailable;
	}

	/**
	 * Probes whether an audio output line actually drains a sustained silent write (one exceeding the
	 * line buffer) within {@value #AUDIO_PROBE_TIMEOUT_MS} ms. See {@link #isAudioOutputAvailable()}.
	 *
	 * @return whether the sustained probe write drained within the bound
	 */
	private static boolean probeAudioOutput() {
		AudioFormat format = new AudioFormat(44100f, 16, 2, true, false);
		int frameSize = format.getFrameSize();

		SourceDataLine line;
		try {
			line = AudioSystem.getSourceDataLine(format);
			line.open(format, frameSize * PROBE_LINE_BUFFER_FRAMES);
			line.start();
		} catch (Exception e) {
			return false;
		}

		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			byte[] silence = new byte[frameSize * PROBE_WRITE_FRAMES];
			Future<?> write = executor.submit(() -> {
				line.write(silence, 0, silence.length);
				line.drain();
			});
			write.get(AUDIO_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
			return true;
		} catch (Exception e) {
			return false;
		} finally {
			line.stop();
			line.close();
			executor.shutdownNow();
		}
	}

	/**
	 * Gets a property value, checking system properties first, then environment variables.
	 *
	 * @param key the property key
	 * @return the property value, or null if not found
	 */
	public static String getProperty(String key) {
		String value = System.getProperty(key);
		if (value == null) {
			value = System.getenv(key);
		}

		return value;
	}

	/**
	 * Gets a property value with a default fallback.
	 *
	 * @param key the property key
	 * @param defaultValue the default value if property is not found
	 * @return the property value, or defaultValue if not found
	 */
	public static String getProperty(String key, String defaultValue) {
		String value = getProperty(key);
		if (value == null) {
			value = defaultValue;
		}

		return value;
	}

	/**
	 * Gets a property value, treating an empty value the same as a missing one.
	 *
	 * <p>Unlike {@link #getProperty(String, String)}, which returns an empty
	 * string when the property is set to one, this returns the default. Use it
	 * for settings where an empty value is never meaningful, such as a service
	 * URL a deployment may declare as {@code KEY=} to mean "use the default".</p>
	 *
	 * @param key the property key
	 * @param defaultValue the value to use when the property is missing or empty
	 * @return the property value, or defaultValue if it is missing or empty
	 */
	public static String getNonEmptyProperty(String key, String defaultValue) {
		String value = getProperty(key);
		return value == null || value.isEmpty() ? defaultValue : value;
	}

	/**
	 * Gets a property value as an integer.
	 *
	 * <p>Surrounding whitespace is ignored, and a blank value is treated as a missing
	 * one, as a deployment that declares {@code KEY=} means "use the default". A value
	 * that is not an integer is reported with a warning naming the key and the value.</p>
	 *
	 * @param key the property key
	 * @return an OptionalInt containing the parsed value, or empty if not found, blank or invalid
	 */
	public static OptionalInt getInt(String key) {
		String value = getProperty(key);
		if (value == null || value.isBlank()) {
			return OptionalInt.empty();
		}

		try {
			return OptionalInt.of(Integer.parseInt(value.trim()));
		} catch (NumberFormatException e) {
			Console.root().warn("Invalid value for " + key + ": " + value);
			return OptionalInt.empty();
		}
	}

	/**
	 * Checks if a feature is enabled or disabled via property.
	 *
	 * <p>The property value must be exactly "enabled" or "disabled" (case-insensitive).
	 * Values like "true" or "false" are intentionally rejected because some properties
	 * support a wider range of options than just on/off, and permitting boolean synonyms
	 * could mask misconfiguration.</p>
	 *
	 * @param key the property key
	 * @return Optional.of(true) if "enabled", Optional.of(false) if "disabled", empty if unset
	 * @throws IllegalArgumentException if the value is set but is not "enabled" or "disabled"
	 */
	public static Optional<Boolean> isEnabled(String key) {
		String value = getProperty(key);

		if (value == null) {
			return Optional.empty();
		} else if ("enabled".equalsIgnoreCase(value)) {
			return Optional.of(true);
		} else if ("disabled".equalsIgnoreCase(value)) {
			return Optional.of(false);
		} else {
			throw new IllegalArgumentException(
					"Invalid value for " + key + ": \"" + value + "\". " +
					"Use \"enabled\" or \"disabled\" (not \"true\"/\"false\")");
		}
	}

	/**
	 * Returns the user's home directory.
	 *
	 * @return the user.home system property value
	 */
	public static String getHome() {
		return System.getProperty("user.home");
	}

	/**
	 * Returns the macOS app identifier from the AR_MAC_APP property.
	 *
	 * @return the app identifier, or empty if not on macOS or property not set
	 */
	public static Optional<String> getMacApp() {
		if (!isMacOS()) return Optional.empty();
		return Optional.ofNullable(getProperty("AR_MAC_APP"));
	}

	/**
	 * Returns the Apple Team ID from the AR_APPLE_TEAM property.
	 *
	 * @return the team ID, or empty if not on macOS or property not set
	 */
	public static Optional<String> getAppleTeam() {
		if (!isMacOS()) return Optional.empty();
		return Optional.ofNullable(getProperty("AR_APPLE_TEAM"));
	}

	/**
	 * Constructs a local destination path from path elements.
	 *
	 * @param pathElements the path elements to append
	 * @return the full path as a string
	 */
	public static String getLocalDestination(String... pathElements) {
		Path path = getLocalDestination();

		for (String element : pathElements) {
			path = path.resolve(element);
		}

		return path.toString();
	}

	/**
	 * Returns the local storage destination for the application.
	 * On macOS with AR_MAC_APP set, returns Application Support; otherwise returns current directory.
	 *
	 * @return the local destination path
	 */
	public static Path getLocalDestination() {
		return getMacApp().map(SystemUtils::getAppSupportPath)
				.orElse(Path.of("."));
	}

	/**
	 * Constructs a shared destination path for the specified file.
	 *
	 * @param file the filename to append
	 * @return the full path as a string
	 */
	public static String getSharedDestination(String file) {
		return getSharedDestination().resolve(file).toString();
	}

	/**
	 * Returns the shared storage destination for the application.
	 * On macOS, returns the shared container path; otherwise returns current directory.
	 *
	 * @return the shared destination path
	 * @throws RuntimeException if AR_MAC_APP is set but AR_APPLE_TEAM is not
	 */
	public static Path getSharedDestination() {
		return getMacApp().map(s -> SystemUtils.getSharedContainer(getAppleTeam()
						.orElseThrow(() -> new RuntimeException("AR_APPLE_TEAM not set")) + "." + s))
				.orElseGet(() -> Path.of("."));
	}

	/**
	 * Returns the path for Java extensions.
	 */
	public static Path getExtensionsPath() {
		return getCachesPath().resolve("Extensions");
	}

	/**
	 * Returns the Application Support path for the specified app on macOS.
	 * Creates the directory if it does not exist.
	 *
	 * @param appName the application name
	 * @return the Application Support path
	 */
	public static Path getAppSupportPath(String appName) {
		Path path = Paths.get(getHome(), "Library", "Application Support", appName);
		ensureDirectoryExists(path);
		return path;
	}

	/**
	 * Returns the shared container path for the specified container on macOS.
	 * Creates the directory if it does not exist.
	 *
	 * @param containerName the container identifier (typically TeamID.AppID)
	 * @return the shared container path
	 */
	public static Path getSharedContainer(String containerName) {
		Path path = Paths.get(getHome(), "Library", "Group Containers", containerName);
		ensureDirectoryExists(path);
		return path;
	}

	/**
	 * Returns the Caches path for the specified app.
	 * On macOS, returns Library/Caches directory.
	 * On other platforms, returns system temporary directory.
	 * Creates the directory if it does not exist.
	 *
	 * @return the Caches path
	 */
	public static Path getCachesPath() {
		Path path = getMacApp().map(s -> Paths.get(getHome(), "Library", "Caches", s))
				.orElseGet(() -> Paths.get(System.getProperty("java.io.tmpdir"), "ar-cache"));

		ensureDirectoryExists(path);
		return path;
	}

	/**
	 * Downloads a file from a URL to the specified destination.
	 *
	 * @param url the URL to download from
	 * @param dest the destination file path
	 * @return the downloaded File, or null if download failed
	 */
	public static File download(String url, String dest) {
		return download(url, dest, null);
	}

	/**
	 * Downloads a file from a URL with optional MD5 verification. Equivalent to
	 * {@link #download(String, String, String, String)} with {@link #MD5}, and
	 * fails closed in the same way.
	 *
	 * @param url the URL to download from
	 * @param dest the destination file path
	 * @param expectedMd5 the expected MD5 hash (hex string), or null to skip verification
	 * @return the downloaded File, or null if the download failed or the digest did not match
	 */
	public static File download(String url, String dest, String expectedMd5) {
		return download(url, dest, MD5, expectedMd5);
	}

	/**
	 * Downloads a file from a URL, verifying its content against an expected digest.
	 *
	 * <p>The content is streamed to a temporary file beside {@code dest} and moved onto
	 * {@code dest} only once the whole stream has been read and verified. Verification
	 * fails closed: when the digest of the downloaded bytes does not equal
	 * {@code expectedDigest} (compared case-insensitively), or the stream fails part way
	 * through or ends before the content length the source declared (which
	 * {@link java.net.HttpURLConnection} reports as an ordinary end of stream rather than
	 * an error), the temporary file is deleted, {@code dest} is left as it was, and
	 * {@code null} is returned. A truncated, corrupted or substituted download is
	 * therefore never handed to the caller or left at {@code dest} to be picked up
	 * later, even by a caller that does no verification of its own.</p>
	 *
	 * <p>The temporary file is named after {@code dest} with a random suffix and is
	 * created as an ordinary new file, so it (and therefore {@code dest}) receives the
	 * process's default permissions, as a file written directly to {@code dest} would,
	 * rather than the owner-only permissions {@link Files#createTempFile} applies. This
	 * keeps a shared asset cache readable by the other accounts the umask allows.</p>
	 *
	 * @param url the URL to download from
	 * @param dest the destination file path
	 * @param algorithm the {@link MessageDigest} algorithm, such as {@link #SHA_256}
	 * @param expectedDigest the expected digest as a hex string, or null to skip verification
	 * @return the downloaded File, or null if the download failed or the digest did not match
	 */
	public static File download(String url, String dest, String algorithm, String expectedDigest) {
		File destFile = new File(dest).getAbsoluteFile();
		Path partial = null;

		try {
			URL fileUrl = new URL(url);
			URLConnection conn = fileUrl.openConnection();

			MessageDigest md = expectedDigest == null ? null : MessageDigest.getInstance(algorithm);
			partial = destFile.getParentFile().toPath()
					.resolve(destFile.getName() + "." + UUID.randomUUID() + ".part");

			long received = 0;

			try (OutputStream os = Files.newOutputStream(partial,
						StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
					InputStream is = conn.getInputStream()) {
				byte[] buffer = new byte[8192]; int length;

				while ((length = is.read(buffer)) != -1) {
					os.write(buffer, 0, length);
					received += length;

					if (md != null) {
						md.update(buffer, 0, length);
					}
				}
			}

			long declared = conn.getContentLengthLong();
			if (declared >= 0 && received != declared) {
				Console.root().features(SystemUtils.class)
						.warn("Truncated download from " + url + " (" + received + " of "
								+ declared + " bytes), rejecting the download");
				return null;
			}

			if (md != null) {
				String actual = Signature.hex(md.digest());

				if (!actual.equalsIgnoreCase(expectedDigest)) {
					Console.root().features(SystemUtils.class)
							.warn(algorithm + " mismatch for " + url + " (" + actual + " != "
									+ expectedDigest + "), rejecting the download");
					return null;
				}
			}

			Files.move(partial, destFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
			return destFile;
		} catch (Exception e) {
			Console.root().warn(e.getMessage(), e);
			return null;
		} finally {
			try {
				if (partial != null) Files.deleteIfExists(partial);
			} catch (IOException e) {
				Console.root().warn("Unable to remove partial download " + partial, e);
			}
		}
	}

	/**
	 * Computes the MD5 hash of a file.
	 *
	 * @param location the file to hash
	 * @return the MD5 hash as a hex string, or null if an error occurs
	 */
	public static String md5(File location) {
		return digest(MD5, location);
	}

	/**
	 * Computes the digest of a file's content with the given algorithm.
	 *
	 * @param algorithm the {@link MessageDigest} algorithm, such as {@link #SHA_256}
	 * @param location the file to hash
	 * @return the digest as a lowercase hex string, or null if an error occurs
	 */
	public static String digest(String algorithm, File location) {
		try (FileInputStream fis = new FileInputStream(location)) {
			MessageDigest md = MessageDigest.getInstance(algorithm);
			byte[] buffer = new byte[8192];
			int length;
			while ((length = fis.read(buffer)) != -1) {
				md.update(buffer, 0, length);
			}

			return Signature.hex(md.digest());
		} catch (Exception e) {
			Console.root().warn(e.getMessage(), e);
			return null;
		}
	}

	/**
	 * Ensures that a directory exists, creating it and parent directories if needed.
	 *
	 * @param path the directory path to ensure exists
	 * @return the same path
	 * @throws RuntimeException if directory creation fails
	 */
	public static Path ensureDirectoryExists(Path path) {
		try {
			if (!Files.exists(path)) {
				Files.createDirectories(path);
			}
		} catch (Exception e) {
			throw new RuntimeException("Failed to create " + path, e);
		}

		return path;
	}

	/**
	 * Returns whether {@code path} is a regular file this process may execute.
	 *
	 * @param path the path to check
	 * @return {@code true} when it can be run as a program
	 */
	public static boolean isExecutableFile(Path path) {
		return Files.isRegularFile(path) && Files.isExecutable(path);
	}

	/**
	 * Searches the directories of a {@code PATH} value, in order, for the program
	 * {@code name}. As for any {@code PATH}, an empty entry is the working directory,
	 * and a relative entry is relative to it.
	 *
	 * @param name       the file name of the program
	 * @param path       the {@code PATH} value to search
	 * @param directory  the working directory
	 * @param executable whether a candidate can be run, usually {@link #isExecutableFile(Path)}
	 * @return the first candidate that can be run, or empty when there is none
	 */
	public static Optional<Path> findOnPath(String name, String path, Path directory,
											Predicate<Path> executable) {
		return Stream.of(path.split(Pattern.quote(File.pathSeparator), -1))
				.map(entry -> directory.resolve(entry).resolve(name))
				.filter(executable).findFirst();
	}
}
