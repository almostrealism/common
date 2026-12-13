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

package io.flowtree.jobs;

import com.sun.net.httpserver.HttpServer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Drives {@link ManagedToolsDownloader} against a loopback HTTP server on an
 * ephemeral port, with {@code user.home} pointed at a temporary directory, and
 * reads the downloaded tool files back from disk.
 */
public class ManagedToolsDownloaderTest extends TestSuiteBase {

    /** Body served for {@code /tools/alpha}. */
    private static final String ALPHA_SOURCE = "print('alpha')\nprint('second line')";

    /** Loopback server standing in for the controller. */
    private HttpServer server;

    /** Paths requested from {@link #server}, in order. */
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());

    /** Temporary directory used as {@code user.home}. */
    private Path home;

    /** The {@code user.home} value to restore after each test. */
    private String originalHome;

    /** Starts the loopback server and redirects {@code user.home}. */
    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/tools/alpha", exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            byte[] body = ALPHA_SOURCE.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/tools/missing", exchange -> {
            requests.add(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();

        home = Files.createTempDirectory("managed-tools-home");
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
    }

    /** Stops the server, restores {@code user.home} and deletes the temporary home. */
    @After
    public void tearDown() throws IOException {
        System.setProperty("user.home", originalHome);
        server.stop(0);
        try (Stream<Path> walk = Files.walk(home)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    /** A configured tool is fetched and saved as {@code server.py}, one line per line. */
    @Test(timeout = 30000)
    public void downloadsAMissingTool() throws IOException {
        downloader().ensurePushedTools(config("alpha", url("/tools/alpha")));

        assertEquals(ALPHA_SOURCE + "\n", Files.readString(toolFile("alpha")));
        assertEquals(List.of("/tools/alpha"), requests);
    }

    /** A tool already on disk is not downloaded again. */
    @Test(timeout = 30000)
    public void keepsAToolAlreadyPresent() throws IOException {
        Files.createDirectories(toolFile("alpha").getParent());
        Files.writeString(toolFile("alpha"), "local copy");

        downloader().ensurePushedTools(config("alpha", url("/tools/alpha")));

        assertEquals("local copy", Files.readString(toolFile("alpha")));
        assertTrue(requests.isEmpty());
    }

    /**
     * A failed download for one tool does not stop the others, and leaves no
     * file behind for the failed one.
     */
    @Test(timeout = 30000)
    public void failedDownloadDoesNotStopOtherTools() throws IOException {
        String configJson = "{\"missing\":{\"url\":\"" + url("/tools/missing") + "\",\"tools\":[]},"
                + "\"alpha\":{\"url\":\"" + url("/tools/alpha") + "\",\"tools\":[\"run\"]}}";

        downloader().ensurePushedTools(configJson);

        assertFalse(Files.exists(toolFile("missing")));
        assertEquals(ALPHA_SOURCE + "\n", Files.readString(toolFile("alpha")));
        assertEquals(List.of("/tools/missing", "/tools/alpha"), requests);
    }

    /** A server entry without a textual URL is skipped without a request. */
    @Test(timeout = 30000)
    public void entryWithoutUrlIsSkipped() {
        downloader().ensurePushedTools("{\"nourl\":{\"tools\":[\"x\"]},\"badurl\":{\"url\":5}}");

        assertFalse(Files.exists(toolFile("nourl")));
        assertFalse(Files.exists(toolFile("badurl")));
        assertTrue(requests.isEmpty());
    }

    /** Absent, empty and malformed configurations download nothing. */
    @Test(timeout = 30000)
    public void emptyOrInvalidConfigurationDownloadsNothing() throws IOException {
        ManagedToolsDownloader downloader = downloader();
        downloader.ensurePushedTools(null);
        downloader.ensurePushedTools("");
        downloader.ensurePushedTools("{not json");
        downloader.ensurePushedTools("{}");

        assertTrue(requests.isEmpty());
        assertFalse(Files.exists(home.resolve(".flowtree")));
    }

    /** {@code httpGet} reports a non-2xx response as an {@link IOException} naming the status. */
    @Test(timeout = 30000)
    public void httpGetRejectsNonSuccessStatus() {
        try {
            downloader().httpGet(url("/tools/missing"));
            fail("a 404 must be reported");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().startsWith("HTTP 404 from "));
        }
    }

    /**
     * Creates the downloader under test.
     *
     * @return a new downloader
     */
    private ManagedToolsDownloader downloader() {
        return new ManagedToolsDownloader(new McpConfigBuilder());
    }

    /**
     * Returns the absolute loopback URL of {@code path} on {@link #server}.
     *
     * @param path the request path
     * @return the URL
     */
    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    /**
     * Returns where the downloader saves the tool named {@code name}.
     *
     * @param name the server name
     * @return the tool's {@code server.py}
     */
    private Path toolFile(String name) {
        return home.resolve(".flowtree").resolve("tools").resolve("mcp").resolve(name).resolve("server.py");
    }

    /**
     * Builds a pushed-tools configuration with one server.
     *
     * @param name the server name
     * @param url  the server's download URL
     * @return the configuration JSON
     */
    private static String config(String name, String url) {
        return "{\"" + name + "\":{\"url\":\"" + url + "\",\"tools\":[\"run\"]}}";
    }
}
