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

package io.flowtree.channel;

import com.sun.net.httpserver.HttpServer;
import io.flowtree.workstream.WorkspaceEntry;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests how {@link MemoryService} proves its workspace claim to ar-memory with
 * a signed {@link MemoryService#DELEGATION_HEADER}.
 */
public class MemoryServiceTest extends TestSuiteBase {

    /** The delegation header the stub last received, or {@code null}. */
    private final AtomicReference<String> delegation = new AtomicReference<>();

    /** The ar-memory stub. */
    private HttpServer stub;

    /** The stub's base URL. */
    private String url;

    /** Starts a stub that records the delegation header and answers 200. */
    @Before
    public void setUp() throws IOException {
        stub = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        stub.createContext("/", exchange -> {
            try (InputStream in = exchange.getRequestBody()) {
                in.readAllBytes();
            }
            delegation.set(exchange.getRequestHeaders().getFirst(MemoryService.DELEGATION_HEADER));
            byte[] reply = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        stub.start();
        url = "http://localhost:" + stub.getAddress().getPort();
    }

    /** Stops the stub. */
    @After
    public void tearDown() {
        if (stub != null) stub.stop(0);
    }

    /**
     * The signature matches the one ar-memory computes for the same inputs
     * ({@code test_delegation_vector_matches_the_controller} in
     * {@code tools/mcp/memory/test_channel_scope_http.py}).
     */
    @Test(timeout = 10000)
    public void delegationMatchesTheServerVector() {
        String[] parts = new MemoryService(url, "token", "test-secret").delegation(1700000000L).split("\\.");
        assertEquals(3, parts.length);
        assertEquals("v1", parts[0]);
        assertEquals("1700000000", parts[1]);
        assertEquals("b47b6d2283ad5fc4a40bc21ffb059b740f9b1eaafe3d500520eaca118111c63d", parts[2]);
        assertNull(new MemoryService(url, "token", null).delegation(1700000000L));
    }

    /**
     * With a secret every token request carries a delegation for the
     * unrestricted scope that expires within {@link MemoryService#DELEGATION_TTL}.
     */
    @Test(timeout = 20000)
    public void requestsCarryAShortLivedSignedDelegation() {
        MemoryService service = new MemoryService(url, "token", "secret");
        long before = System.currentTimeMillis() / 1000;
        assertNull(service.putWorkspaces(List.of(new WorkspaceEntry())));
        String sent = delegation.get();
        long expires = Long.parseLong(sent.split("\\.")[1]);
        assertTrue(expires >= before && expires <= before + MemoryService.DELEGATION_TTL.toSeconds() + 1);
        assertEquals(service.delegation(expires), sent);
    }

    /** Without a secret, or without a token, no delegation is sent. */
    @Test(timeout = 20000)
    public void noSecretOrNoTokenSendsNoDelegation() {
        assertNull(new MemoryService(url, "token").putWorkspaces(List.of(new WorkspaceEntry())));
        assertNull(delegation.get());
        assertNull(new MemoryService(url, null, "secret").putWorkspaces(List.of(new WorkspaceEntry())));
        assertNull(delegation.get());
    }

    /** {@link MemoryService#fromEnvironment} reads the secret from AR_MEMORY_DELEGATION_SECRET. */
    @Test(timeout = 20000)
    public void secretIsReadFromTheEnvironment() {
        try {
            System.setProperty("AR_MEMORY_TOKEN", "token");
            System.setProperty("AR_MEMORY_DELEGATION_SECRET", "test-secret");
            assertNull(MemoryService.fromEnvironment(url).putWorkspaces(List.of(new WorkspaceEntry())));
            String sent = delegation.get();
            long expires = Long.parseLong(sent.split("\\.")[1]);
            assertEquals(new MemoryService(url, "x", "test-secret").delegation(expires), sent);
        } finally {
            System.clearProperty("AR_MEMORY_TOKEN");
            System.clearProperty("AR_MEMORY_DELEGATION_SECRET");
        }
    }
}
