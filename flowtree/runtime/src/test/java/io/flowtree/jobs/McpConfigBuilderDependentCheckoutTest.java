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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.flowtree.jobs.agent.AgentRunRequest;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests that a repository can declare, in its own {@code .mcp.json}, MCP
 * servers that ship in a repository it depends on, through the environment
 * variable that carries the job's checkout of that repository
 * ({@link McpConfigBuilder#setDependentCheckouts(List)}).
 *
 * <p>The fixture is laid out the way a job lays out its checkouts: the
 * consumer's working directory and, beside it, the dependent repository's
 * checkout under the directory name
 * {@link WorkspaceResolver#extractRepoName(String)} gives it
 * ({@code example-framework}). The consumer's {@code .mcp.json} names the
 * server source as
 * {@code ${AR_DEPENDENT_REPO_EXAMPLE_FRAMEWORK:-../framework}/...}, whose
 * default is the sibling directory a developer's own clone would have.</p>
 */
public class McpConfigBuilderDependentCheckoutTest extends TestSuiteBase {

    /** Clone URL of the dependent repository the consumer declares servers from. */
    private static final String FRAMEWORK_URL = "git@github.com:example/framework.git";

    /** The directory a job checks {@link #FRAMEWORK_URL} out in, beside the consumer. */
    private static final String FRAMEWORK_CHECKOUT = WorkspaceResolver.extractRepoName(FRAMEWORK_URL);

    /** The variable that carries the checkout in {@link #FRAMEWORK_CHECKOUT}. */
    private static final String FRAMEWORK_VARIABLE = "AR_DEPENDENT_REPO_EXAMPLE_FRAMEWORK";

    /** The server source path inside the dependent repository. */
    private static final String RUNNER_SOURCE = "tools/mcp/test-runner/server.py";

    /** The consumer's {@code .mcp.json}, declaring the dependent repository's test runner. */
    private static final String CONSUMER_MCP_JSON = "{\"mcpServers\":{\"ar-test-runner\":{"
            + "\"command\":\"python3\",\"args\":[\"${" + FRAMEWORK_VARIABLE + ":-../framework}/"
            + RUNNER_SOURCE + "\"]}}}";

    /** A server source declaring one tool, in the form tool discovery reads. */
    private static final String RUNNER_SERVER = "@mcp.tool()\n"
            + "def start_test_run(module: str = \"\") -> dict:\n"
            + "    \"\"\"Start a run.\"\"\"\n"
            + "    return {}\n";

    /** Reads the generated MCP configuration. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Parent directory of every checkout in the fixture. */
    private Path workspace;

    /** The consumer repository's working directory. */
    private Path consumer;

    /** Creates the workspace and the consumer's working directory. */
    @Before
    public void createWorkspace() throws IOException {
        workspace = Files.createTempDirectory("mcp_dependent_checkout_");
        consumer = Files.createDirectories(workspace.resolve("example-consumer"));
    }

    /** Deletes the workspace. */
    @After
    public void deleteWorkspace() throws IOException {
        try (Stream<Path> paths = Files.walk(workspace)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) {
                Files.deleteIfExists(path);
            }
        }
    }

    /**
     * In a job, the consumer's declaration resolves to the job's checkout of
     * the dependent repository: the generated configuration launches the
     * source in that checkout, its tools are allowed, and the agent session
     * receives the variable with the same path, so the agent CLI expanding
     * {@code .mcp.json} itself reaches the same server.
     */
    @Test(timeout = 30000)
    public void consumerServerResolvesToTheDependentCheckout() throws IOException {
        writeConsumerMcpJson();
        Path checkout = writeRunnerServer(FRAMEWORK_CHECKOUT);

        McpConfigBuilder builder = builder();
        builder.setDependentCheckouts(List.of(checkout.toString()));

        assertEquals(checkout.resolve(RUNNER_SOURCE).toString(), launchedSource(builder, "ar-test-runner"));
        assertTrue(builder.buildAllowedTools("Read").contains("mcp__ar-test-runner__start_test_run"));

        Map<String, String> env = new LinkedHashMap<>();
        builder.applyAgentEnvironment(env, null);
        assertEquals(checkout.toString(), env.get(FRAMEWORK_VARIABLE));
    }

    /**
     * Outside a job (no dependent checkouts, so the variable is unset) the
     * declaration falls back to its default: the sibling directory of a
     * developer's own clone, resolved against the working directory as
     * before.
     */
    @Test(timeout = 30000)
    public void consumerServerFallsBackToItsDefault() throws IOException {
        writeConsumerMcpJson();
        writeRunnerServer("framework");

        McpConfigBuilder builder = builder();

        assertEquals("../framework/" + RUNNER_SOURCE, launchedSource(builder, "ar-test-runner"));
        assertTrue(builder.buildAllowedTools("Read").contains("mcp__ar-test-runner__start_test_run"));
    }

    /**
     * A source written without a variable, which is how this repository
     * declares its own servers, is launched exactly as written whether or not
     * the job has dependent checkouts, and a job without dependent checkouts
     * exports no checkout variable.
     */
    @Test(timeout = 30000)
    public void writtenSourceIsUnchanged() throws IOException {
        Files.writeString(consumer.resolve(".mcp.json"), "{\"mcpServers\":{\"ar-test-runner\":{"
                + "\"command\":\"python3\",\"args\":[\"" + RUNNER_SOURCE + "\"]}}}", StandardCharsets.UTF_8);
        Files.createDirectories(consumer.resolve(RUNNER_SOURCE).getParent());
        Files.writeString(consumer.resolve(RUNNER_SOURCE), RUNNER_SERVER, StandardCharsets.UTF_8);
        Path checkout = writeRunnerServer(FRAMEWORK_CHECKOUT);

        McpConfigBuilder withoutCheckouts = builder();
        assertEquals(RUNNER_SOURCE, launchedSource(withoutCheckouts, "ar-test-runner"));
        assertTrue(withoutCheckouts.buildAllowedTools("Read").contains("mcp__ar-test-runner__start_test_run"));
        Map<String, String> env = new LinkedHashMap<>();
        withoutCheckouts.applyAgentEnvironment(env, null);
        assertFalse(env.keySet().stream()
                .anyMatch(name -> name.startsWith(McpConfigBuilder.DEPENDENT_REPO_VARIABLE_PREFIX)));

        McpConfigBuilder withCheckout = builder();
        withCheckout.setDependentCheckouts(List.of(checkout.toString()));
        assertEquals(RUNNER_SOURCE, launchedSource(withCheckout, "ar-test-runner"));
    }

    /**
     * A source that refers to an unset variable with no default cannot be
     * located, so its server is left out of both the configuration and the
     * allowlist, while the other servers are unaffected.
     */
    @Test(timeout = 30000)
    public void unresolvableSourceLeavesItsServerOut() throws IOException {
        Files.writeString(consumer.resolve(".mcp.json"), "{\"mcpServers\":{"
                + "\"ar-unlocated\":{\"command\":\"python3\",\"args\":["
                + "\"${AR_DEPENDENT_REPO_EXAMPLE_ABSENT}/" + RUNNER_SOURCE + "\"]},"
                + "\"ar-test-runner\":{\"command\":\"python3\",\"args\":[\"${" + FRAMEWORK_VARIABLE
                + "}/" + RUNNER_SOURCE + "\"]}}}", StandardCharsets.UTF_8);
        Path checkout = writeRunnerServer(FRAMEWORK_CHECKOUT);

        McpConfigBuilder builder = builder();
        builder.setDependentCheckouts(List.of(checkout.toString()));

        JsonNode servers = MAPPER.readTree(builder.buildMcpConfig()).get("mcpServers");
        assertFalse(servers.has("ar-unlocated"));
        assertEquals(checkout.resolve(RUNNER_SOURCE).toString(), launchedSource(builder, "ar-test-runner"));
        assertFalse(builder.buildAllowedTools("Read").contains("mcp__ar-unlocated__"));
    }

    /**
     * Expansion follows the two {@code .mcp.json} forms: {@code ${NAME}} and
     * {@code ${NAME:-default}}. Text outside a reference, including a bare
     * {@code $NAME}, is kept as written, and a replacement value is inserted
     * literally even when it contains {@code $}.
     */
    @Test(timeout = 30000)
    public void expansionFollowsMcpJsonSyntax() {
        McpConfigBuilder builder = new McpConfigBuilder();
        String checkout = "/checkouts/a$1/" + FRAMEWORK_CHECKOUT;
        builder.setDependentCheckouts(List.of(checkout));
        String unset = "AR_DEPENDENT_REPO_EXAMPLE_UNSET";

        assertEquals(checkout + "/x.py", builder.expandVariables("${" + FRAMEWORK_VARIABLE + "}/x.py"));
        assertEquals(checkout + "/x.py", builder.expandVariables("${" + FRAMEWORK_VARIABLE + ":-../d}/x.py"));
        assertEquals("../d/x.py", builder.expandVariables("${" + unset + ":-../d}/x.py"));
        assertEquals(checkout + ":../d", builder.expandVariables(
                "${" + FRAMEWORK_VARIABLE + "}:${" + unset + ":-../d}"));
        assertNull(builder.expandVariables("${" + unset + "}/x.py"));
        assertEquals("tools/mcp/x/server.py", builder.expandVariables("tools/mcp/x/server.py"));
        assertEquals("$" + FRAMEWORK_VARIABLE + "/x.py", builder.expandVariables("$" + FRAMEWORK_VARIABLE + "/x.py"));
    }

    /**
     * A job hands its dependent checkouts to its builder: the configuration
     * it launches resolves the consumer's declaration to the checkout the
     * job prepared, and the run request's environment carries the variable.
     */
    @Test(timeout = 30000)
    public void jobResolvesDeclarationToItsPreparedCheckout() throws IOException {
        writeConsumerMcpJson();
        Path checkout = writeRunnerServer(FRAMEWORK_CHECKOUT);
        CodingAgentJob job = new CodingAgentJob("dependent-checkout-test", "p") {
            @Override
            public List<String> getDependentRepoPaths() {
                return List.of(checkout.toString());
            }
        };
        job.setWorkingDirectory(consumer.toString());
        McpConfigBuilder builder = new McpConfigBuilder();
        job.setMcpConfigBuilder(builder);

        job.configureMcpBuilder();
        String config = builder.buildMcpConfig();
        assertEquals(checkout.resolve(RUNNER_SOURCE).toString(),
                MAPPER.readTree(config).get("mcpServers").get("ar-test-runner").get("args").get(0).asText());
        assertTrue(job.buildComposedAllowedTools().contains("mcp__ar-test-runner__start_test_run"));

        AgentRunRequest request = job.buildRunRequest("Read", config, Path.of("out.json"), 0);
        assertEquals(checkout.toString(), request.getEnvironment().get(FRAMEWORK_VARIABLE));
    }

    /**
     * A dependent checkout is carried by a variable named after the directory
     * a job checks the repository out in ({@link WorkspaceResolver#extractRepoName(String)}
     * of its clone URL), whatever form the clone URL takes, with every
     * character a variable name cannot hold replaced by an underscore.
     */
    @Test(timeout = 30000)
    public void checkoutVariableIsNamedAfterItsDirectory() {
        Map<String, String> variableByUrl = new LinkedHashMap<>();
        variableByUrl.put("git@github.com:almostrealism/common.git", "AR_DEPENDENT_REPO_ALMOSTREALISM_COMMON");
        variableByUrl.put("https://github.com/almostrealism/common", "AR_DEPENDENT_REPO_ALMOSTREALISM_COMMON");
        variableByUrl.put("https://github.com/owner/repo-name.git", "AR_DEPENDENT_REPO_OWNER_REPO_NAME");
        variableByUrl.put("git@github.com:Owner/repo.name.git", "AR_DEPENDENT_REPO_OWNER_REPO_NAME");

        for (Map.Entry<String, String> repository : variableByUrl.entrySet()) {
            String checkout = "/workspace/project/" + WorkspaceResolver.extractRepoName(repository.getKey());
            McpConfigBuilder builder = new McpConfigBuilder();
            builder.setDependentCheckouts(List.of(checkout));
            assertEquals(Map.of(repository.getValue(), checkout), builder.dependentCheckoutVariables());
        }
    }

    /**
     * Two different checkouts whose directory names normalize to the same
     * variable leave that variable unexported, so a declaration referring to
     * it falls back to its default rather than reaching whichever checkout
     * was listed last; a distinct checkout keeps its variable, and the same
     * checkout listed twice is not a collision.
     */
    @Test(timeout = 30000)
    public void ambiguousCheckoutVariableIsNotExported() throws IOException {
        writeConsumerMcpJson();
        writeRunnerServer("framework");
        Path dashed = writeRunnerServer("example-framework");
        Path dotted = writeRunnerServer("example.framework");
        Path other = writeRunnerServer("example-other");

        McpConfigBuilder builder = builder();
        builder.setDependentCheckouts(List.of(dashed.toString(), other.toString(),
                dotted.toString(), other.toString()));

        assertEquals(Map.of("AR_DEPENDENT_REPO_EXAMPLE_OTHER", other.toString()),
                builder.dependentCheckoutVariables());
        assertEquals("../framework/" + RUNNER_SOURCE, launchedSource(builder, "ar-test-runner"));
        assertNull(builder.expandVariables("${" + FRAMEWORK_VARIABLE + "}/x.py"));

        Map<String, String> env = new LinkedHashMap<>();
        builder.applyAgentEnvironment(env, null);
        assertFalse(env.containsKey(FRAMEWORK_VARIABLE));
        assertEquals(other.toString(), env.get("AR_DEPENDENT_REPO_EXAMPLE_OTHER"));
    }

    /**
     * A source is expanded against the job's session variables as well as
     * the inherited environment, with a dependent checkout variable taking
     * precedence over a session variable of the same name, the same order in
     * which the run request's environment is assembled. Clearing the session
     * variables makes a reference to one of them unresolvable again.
     */
    @Test(timeout = 30000)
    public void expansionSeesSessionVariables() {
        McpConfigBuilder builder = new McpConfigBuilder();
        String checkout = "/checkouts/" + FRAMEWORK_CHECKOUT;
        builder.setDependentCheckouts(List.of(checkout));
        Map<String, String> session = new LinkedHashMap<>();
        session.put("AR_EXAMPLE_SERVER_ROOT", "/opt/servers");
        session.put(FRAMEWORK_VARIABLE, "/elsewhere");
        builder.setSessionEnvironment(session);
        session.put("AR_EXAMPLE_SERVER_ROOT", "/mutated");

        assertEquals("/opt/servers/x.py", builder.expandVariables("${AR_EXAMPLE_SERVER_ROOT}/x.py"));
        assertEquals(checkout + "/x.py", builder.expandVariables("${" + FRAMEWORK_VARIABLE + "}/x.py"));

        builder.setSessionEnvironment(null);
        assertNull(builder.expandVariables("${AR_EXAMPLE_SERVER_ROOT}/x.py"));
    }

    /**
     * A server whose source names a variable the workstream sets through the
     * job's agent environment is launched and its tools are allowed: the job
     * expands the declaration against the same variables the launched session
     * receives, rather than leaving the server out as unresolvable.
     */
    @Test(timeout = 30000)
    public void jobResolvesDeclarationThroughItsAgentEnvironment() throws IOException {
        Files.writeString(consumer.resolve(".mcp.json"), "{\"mcpServers\":{\"ar-test-runner\":{"
                + "\"command\":\"python3\",\"args\":[\"${AR_EXAMPLE_SERVER_ROOT}/" + RUNNER_SOURCE
                + "\"]}}}", StandardCharsets.UTF_8);
        Path root = writeRunnerServer("server-root");
        CodingAgentJob job = new CodingAgentJob("agent-env-source-test", "p");
        job.setWorkingDirectory(consumer.toString());
        job.setAgentEnv(Map.of("AR_EXAMPLE_SERVER_ROOT", root.toString()));
        McpConfigBuilder builder = new McpConfigBuilder();
        job.setMcpConfigBuilder(builder);

        job.configureMcpBuilder();
        String config = builder.buildMcpConfig();
        assertEquals(root.resolve(RUNNER_SOURCE).toString(),
                MAPPER.readTree(config).get("mcpServers").get("ar-test-runner").get("args").get(0).asText());
        assertTrue(job.buildComposedAllowedTools().contains("mcp__ar-test-runner__start_test_run"));

        AgentRunRequest request = job.buildRunRequest("Read", config, Path.of("out.json"), 0);
        assertEquals(root.toString(), request.getEnvironment().get("AR_EXAMPLE_SERVER_ROOT"));
    }

    /**
     * Returns a builder for the consumer's working directory.
     *
     * @return the builder
     */
    private McpConfigBuilder builder() {
        McpConfigBuilder builder = new McpConfigBuilder();
        builder.setWorkingDirectory(consumer);
        return builder;
    }

    /**
     * Writes the consumer's {@code .mcp.json}.
     *
     * @throws IOException if the file cannot be written
     */
    private void writeConsumerMcpJson() throws IOException {
        Files.writeString(consumer.resolve(".mcp.json"), CONSUMER_MCP_JSON, StandardCharsets.UTF_8);
    }

    /**
     * Writes the test runner's server source into a checkout beside the
     * consumer.
     *
     * @param directory the checkout's directory name
     * @return the checkout
     * @throws IOException if the source cannot be written
     */
    private Path writeRunnerServer(String directory) throws IOException {
        Path checkout = workspace.resolve(directory);
        Path source = checkout.resolve(RUNNER_SOURCE);
        Files.createDirectories(source.getParent());
        Files.writeString(source, RUNNER_SERVER, StandardCharsets.UTF_8);
        return checkout;
    }

    /**
     * Returns the source path the generated configuration launches a server
     * with.
     *
     * @param builder the builder
     * @param server  the server name
     * @return the first argument of the server's entry
     * @throws IOException if the configuration cannot be parsed
     */
    private static String launchedSource(McpConfigBuilder builder, String server) throws IOException {
        return MAPPER.readTree(builder.buildMcpConfig()).get("mcpServers").get(server).get("args").get(0).asText();
    }
}
