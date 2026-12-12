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

import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Locks the fail-closed contract of
 * {@link SystemUtils#download(String, String, String, String)}: only a complete,
 * verified download ever appears at the destination. A stream that fails part way
 * through, or content whose digest does not match, leaves no file behind (not even
 * a temporary one) and does not disturb a file already at the destination. This
 * matters most for callers that pass no digest, which would otherwise accept a
 * truncated file left at the destination by an earlier failure.
 */
public class SystemUtilsDownloadTest {
	/** Content of the file standing in for the remote resource. */
	private static final String CONTENT = "system utils download test content";

	/** Working directory holding the source and destination files. */
	private Path dir;

	/** The file standing in for the remote resource. */
	private Path source;

	/** Where each test downloads to. */
	private File dest;

	/** Local HTTP server used to simulate a stream that fails mid-transfer, or null. */
	private HttpServer server;

	/**
	 * Creates the source file and a fresh destination path.
	 *
	 * @throws IOException if the temporary files cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		dir = Files.createTempDirectory("system-utils-download");
		source = dir.resolve("source.bin");
		Files.write(source, CONTENT.getBytes(StandardCharsets.UTF_8));
		dest = dir.resolve("dest.bin").toFile();
	}

	/**
	 * Stops the HTTP server, if one was started, and removes the working directory.
	 *
	 * @throws IOException if a file cannot be deleted
	 */
	@After
	public void tearDown() throws IOException {
		if (server != null) server.stop(0);

		try (Stream<Path> paths = Files.walk(dir)) {
			for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
				Files.deleteIfExists(p);
			}
		}
	}

	/** Content whose digest matches is written to the destination; case is ignored. */
	@Test(timeout = 30000)
	public void matchingDigestIsWritten() throws IOException {
		String expected = SystemUtils.digest(SystemUtils.SHA_256, source.toFile()).toUpperCase();
		File file = SystemUtils.download(sourceUrl(), dest.getPath(), SystemUtils.SHA_256, expected);

		Assert.assertNotNull(file);
		Assert.assertEquals(dest.getAbsoluteFile(), file);
		Assert.assertEquals(CONTENT, Files.readString(dest.toPath()));
		Assert.assertEquals(List.of("dest.bin", "source.bin"), listDir());
	}

	/** Without a digest the content is written unverified. */
	@Test(timeout = 30000)
	public void noDigestIsWritten() throws IOException {
		File file = SystemUtils.download(sourceUrl(), dest.getPath(), SystemUtils.SHA_256, null);

		Assert.assertNotNull(file);
		Assert.assertEquals(CONTENT, Files.readString(dest.toPath()));
		Assert.assertEquals(List.of("dest.bin", "source.bin"), listDir());
	}

	/** A digest mismatch leaves neither the destination nor a temporary file. */
	@Test(timeout = 30000)
	public void mismatchedDigestLeavesNoFile() throws IOException {
		Assert.assertNull(SystemUtils.download(sourceUrl(), dest.getPath(),
				SystemUtils.SHA_256, "00".repeat(32)));
		Assert.assertFalse(dest.exists());
		Assert.assertEquals(List.of("source.bin"), listDir());
	}

	/**
	 * A stream that ends before its declared length leaves no truncated file at the
	 * destination, even though no digest was supplied to catch the truncation.
	 */
	@Test(timeout = 30000)
	public void truncatedStreamLeavesNoFile() throws IOException {
		String url = startTruncatingServer();

		Assert.assertNull(SystemUtils.download(url, dest.getPath(), SystemUtils.SHA_256, null));
		Assert.assertFalse(dest.exists());
		Assert.assertEquals(List.of("source.bin"), listDir());
	}

	/** A failed download does not overwrite or remove a file already at the destination. */
	@Test(timeout = 30000)
	public void failedDownloadPreservesExistingDestination() throws IOException {
		Files.write(dest.toPath(), "previous".getBytes(StandardCharsets.UTF_8));
		String url = startTruncatingServer();

		Assert.assertNull(SystemUtils.download(url, dest.getPath(), SystemUtils.SHA_256, null));
		Assert.assertEquals("previous", Files.readString(dest.toPath()));
		Assert.assertEquals(List.of("dest.bin", "source.bin"), listDir());
	}

	/**
	 * A destination with a one-character name is downloaded, and its temporary file
	 * (named after the destination) is removed once it has been moved into place.
	 */
	@Test(timeout = 30000)
	public void shortDestinationNameIsWritten() throws IOException {
		File shortDest = dir.resolve("a").toFile();
		File file = SystemUtils.download(sourceUrl(), shortDest.getPath(), SystemUtils.SHA_256,
				SystemUtils.digest(SystemUtils.SHA_256, source.toFile()));

		Assert.assertEquals(shortDest.getAbsoluteFile(), file);
		Assert.assertEquals(CONTENT, Files.readString(shortDest.toPath()));
		Assert.assertEquals(List.of("a", "source.bin"), listDir());
	}

	/**
	 * The destination receives the same permissions as any new file created in its
	 * directory, not the owner-only permissions of a {@link Files#createTempFile} file,
	 * so a shared cache stays readable by the accounts the process's umask allows.
	 */
	@Test(timeout = 30000)
	public void destinationHasDefaultPermissions() throws IOException {
		File file = SystemUtils.download(sourceUrl(), dest.getPath(), SystemUtils.SHA_256, null);
		Assert.assertEquals(dest.getAbsoluteFile(), file);
		Assert.assertEquals(CONTENT, Files.readString(dest.toPath()));

		if (Files.getFileStore(dir).supportsFileAttributeView(PosixFileAttributeView.class)) {
			Path reference = Files.createFile(dir.resolve("reference.bin"));
			Set<PosixFilePermission> expected = Files.getPosixFilePermissions(reference);
			Assert.assertEquals(expected, Files.getPosixFilePermissions(dest.toPath()));
		}
	}

	/**
	 * A source that throws once the temporary file exists (it cannot be opened)
	 * leaves no file behind.
	 */
	@Test(timeout = 30000)
	public void missingSourceLeavesNoFile() throws IOException {
		String url = dir.resolve("missing.bin").toUri().toString();

		Assert.assertNull(SystemUtils.download(url, dest.getPath(), SystemUtils.SHA_256, null));
		Assert.assertFalse(dest.exists());
		Assert.assertEquals(List.of("source.bin"), listDir());
	}

	/**
	 * Returns the {@code file:} URL of {@link #source}.
	 *
	 * @return the source URL
	 */
	private String sourceUrl() {
		return source.toUri().toString();
	}

	/**
	 * Lists the names of the files in {@link #dir}, sorted.
	 *
	 * @return the sorted file names
	 * @throws IOException if the directory cannot be read
	 */
	private List<String> listDir() throws IOException {
		try (Stream<Path> paths = Files.list(dir)) {
			return paths.map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
		}
	}

	/**
	 * Starts a loopback HTTP server that declares a body far longer than it sends,
	 * then drops the connection. {@link java.net.HttpURLConnection} reports this as an
	 * ordinary end of stream, so only the declared length reveals the truncation.
	 *
	 * @return the URL to download from
	 * @throws IOException if the server cannot be started
	 */
	private String startTruncatingServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/truncated", exchange -> {
			byte[] part = CONTENT.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, part.length * 100L);

			try {
				OutputStream os = exchange.getResponseBody();
				os.write(part);
				os.flush();
			} finally {
				exchange.close();
			}
		});
		server.start();
		return "http://" + server.getAddress().getHostString() + ":"
				+ server.getAddress().getPort() + "/truncated";
	}
}
