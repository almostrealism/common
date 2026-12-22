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

package io.flowtree.api;

import fi.iki.elonen.NanoHTTPD;
import io.flowtree.slack.SlackNotifier;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assume;
import org.junit.Test;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests that {@link RequestSpool} keeps NanoHTTPD's spooled request bodies
 * private to the server's user (the CVE-2022-21230 mitigation), and that the
 * controller API endpoint installs it.
 */
public class RequestSpoolTest extends TestSuiteBase {

	/** A body larger than NanoHTTPD's 1 KB in-memory buffer, so it is spooled to a file. */
	private static final String LARGE_BODY = "x".repeat(8 * 1024);

	/** A spooled file is mode 0600 in a mode 0700 directory, and clear() removes both. */
	@Test(timeout = 30000)
	public void spooledFileIsOwnerOnlyAndClearedAfterTheRequest() throws Exception {
		Path parent = Files.createTempDirectory("request-spool");
		RequestSpool spool = new RequestSpool(parent);
		Assume.assumeTrue("POSIX permissions are not available on this file system", spool.isPosix());

		NanoHTTPD.TempFile file = spool.createTempFile("../../etc/passwd");
		try (OutputStream out = file.open()) {
			out.write(LARGE_BODY.getBytes(StandardCharsets.UTF_8));
		}

		Path path = Path.of(file.getName());
		Path directory = spool.getDirectory();
		assertEquals(directory, path.getParent());
		assertTrue(path.startsWith(parent));
		assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)));
		assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)));
		assertEquals(LARGE_BODY, Files.readString(path, StandardCharsets.UTF_8));

		spool.clear();
		assertFalse(Files.exists(path));
		assertFalse(Files.exists(directory));
		assertNull(spool.getDirectory());
		Files.delete(parent);
	}

	/**
	 * Files of one request share a directory, and after {@link RequestSpool#clear()}
	 * the next request on the same connection gets a fresh directory, as NanoHTTPD
	 * reuses one spool for every keep-alive request of a connection.
	 */
	@Test(timeout = 30000)
	public void filesShareDirectoryUntilClearedThenNextRequestGetsFreshOne() throws Exception {
		Path parent = Files.createTempDirectory("request-spool");
		RequestSpool spool = new RequestSpool(parent);

		Path first = Path.of(spool.createTempFile(null).getName());
		Path second = Path.of(spool.createTempFile("upload.bin").getName());
		Path firstDirectory = spool.getDirectory();
		assertNotNull(firstDirectory);
		assertEquals(firstDirectory, first.getParent());
		assertEquals(firstDirectory, second.getParent());
		assertFalse(first.equals(second));
		assertTrue(firstDirectory.getFileName().toString().startsWith(RequestSpool.PREFIX));

		spool.clear();
		assertFalse(Files.exists(first));
		assertFalse(Files.exists(second));
		assertFalse(Files.exists(firstDirectory));

		Path third = Path.of(spool.createTempFile(null).getName());
		Path secondDirectory = spool.getDirectory();
		assertNotNull(secondDirectory);
		assertFalse(firstDirectory.equals(secondDirectory));
		assertEquals(secondDirectory, third.getParent());
		assertTrue(Files.exists(third));

		spool.clear();
		assertFalse(Files.exists(secondDirectory));
		Files.delete(parent);
	}

	/** Clearing a spool that never spooled a file creates and deletes nothing. */
	@Test(timeout = 30000)
	public void clearWithoutSpooledFilesLeavesParentUntouched() throws Exception {
		Path parent = Files.createTempDirectory("request-spool");
		RequestSpool spool = new RequestSpool(parent);

		spool.clear();
		spool.clear();
		assertNull(spool.getDirectory());
		assertTrue(Files.exists(parent));
		try (Stream<Path> entries = Files.list(parent)) {
			assertEquals(0, entries.count());
		}
		Files.delete(parent);
	}

	/** Deleting a file whose stream is still open closes the stream and removes the file. */
	@Test(timeout = 30000)
	public void clearClosesOpenStreamAndDeletesFile() throws Exception {
		Path parent = Files.createTempDirectory("request-spool");
		RequestSpool spool = new RequestSpool(parent);

		NanoHTTPD.TempFile file = spool.createTempFile(null);
		OutputStream out = file.open();
		out.write(1);
		Path path = Path.of(file.getName());
		Path directory = spool.getDirectory();

		spool.clear();
		assertFalse(Files.exists(path));
		assertFalse(Files.exists(directory));
		Files.delete(parent);
	}

	/** The controller API endpoint spools request bodies through a {@link RequestSpool}. */
	@Test(timeout = 30000)
	public void apiEndpointInstallsRequestSpool() {
		FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, new SlackNotifier(null));
		assertTrue(endpoint.getTempFileManagerFactory().create() instanceof RequestSpool);
	}

	/**
	 * A PUT body over 1 KB, sent to a live NanoHTTPD server using the spool, is
	 * written to a file only the owner can read, and is gone after the request.
	 */
	@Test(timeout = 60000)
	public void largeRequestBodyIsSpooledOwnerOnly() throws Exception {
		Assume.assumeTrue("POSIX permissions are not available on this file system",
				new RequestSpool().isPosix());

		AtomicReference<String> permissions = new AtomicReference<>();
		AtomicReference<String> directoryPermissions = new AtomicReference<>();
		AtomicReference<Path> spooled = new AtomicReference<>();
		AtomicReference<String> body = new AtomicReference<>();

		NanoHTTPD server = new NanoHTTPD(0) {
			@Override
			public Response serve(IHTTPSession session) {
				try {
					Map<String, String> files = new HashMap<>();
					session.parseBody(files);
					Path path = Path.of(files.get("content"));
					spooled.set(path);
					permissions.set(PosixFilePermissions.toString(Files.getPosixFilePermissions(path)));
					directoryPermissions.set(PosixFilePermissions.toString(
							Files.getPosixFilePermissions(path.getParent())));
					body.set(Files.readString(path, StandardCharsets.UTF_8));
					return newFixedLengthResponse("ok");
				} catch (Exception e) {
					return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.toString());
				}
			}
		};
		server.setTempFileManagerFactory(RequestSpool::new);
		server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

		try {
			URL url = new URL("http://127.0.0.1:" + server.getListeningPort() + "/upload");
			HttpURLConnection connection = (HttpURLConnection) url.openConnection();
			connection.setRequestMethod("PUT");
			connection.setDoOutput(true);
			connection.setRequestProperty("Content-Type", "text/plain; charset=UTF-8");
			try (OutputStream out = connection.getOutputStream()) {
				out.write(LARGE_BODY.getBytes(StandardCharsets.UTF_8));
			}
			assertEquals(200, connection.getResponseCode());
			connection.disconnect();
		} finally {
			server.stop();
		}

		assertNotNull(spooled.get());
		assertEquals("rw-------", permissions.get());
		assertEquals("rwx------", directoryPermissions.get());
		assertEquals(LARGE_BODY, body.get());

		// NanoHTTPD clears the spool after the response is written, so the client can see 200 first.
		long deadline = System.currentTimeMillis() + 10000;
		while (Files.exists(spooled.get().getParent()) && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}

		assertFalse(Files.exists(spooled.get()));
		assertFalse(Files.exists(spooled.get().getParent()));
	}
}
