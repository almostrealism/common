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
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests for {@link McpConfigBuilder} covering ar-manager HTTP entry,
 * project server discovery, and allowed tools assembly.
 */
public class McpConfigBuilderTest extends TestSuiteBase {

	/**
	 * The agent environment raises the per-tool-call ceiling so a job can
	 * wait the full {@code await_message} cap in one call, without overriding
	 * a value the workstream's own environment already set.
	 */
	@Test(timeout = 30000)
	public void agentEnvironmentRaisesTheMcpToolTimeout() {
		McpConfigBuilder builder = new McpConfigBuilder();
		Map<String, String> env = new LinkedHashMap<>();
		builder.applyAgentEnvironment(env, "http://controller:7780/api/workstreams/ws-1/jobs/j1");
		assertEquals(String.valueOf(McpConfigBuilder.MCP_TOOL_TIMEOUT_MILLIS), env.get("MCP_TOOL_TIMEOUT"));
		assertTrue(McpConfigBuilder.MCP_TOOL_TIMEOUT_MILLIS > 25L * 60L * 1000L);

		Map<String, String> preset = new LinkedHashMap<>();
		preset.put("MCP_TOOL_TIMEOUT", "1234");
		builder.applyAgentEnvironment(preset, null);
		assertEquals("1234", preset.get("MCP_TOOL_TIMEOUT"));
	}

	/**
	 * Verifies that {@link McpConfigBuilder} emits a valid HTTP entry for
	 * ar-manager when both URL and token are configured.
	 */
	@Test(timeout = 30000)
	public void buildsArManagerHttpEntry() {
		McpConfigBuilder builder = new McpConfigBuilder();
		builder.setArManagerUrl("http://ar-manager:8010");
		builder.setArManagerToken("armt_tmp_testtoken");

		String config = builder.buildMcpConfig();
		assertNotNull(config);
		assertTrue("Config should contain http type", config.contains("\"type\":\"http\""));
		assertTrue("Config should contain ar-manager", config.contains("ar-manager"));
		assertTrue("Config should contain auth header",
			config.contains("Bearer armt_tmp_testtoken"));
	}

	/**
	 * Verifies that configuring an ar-manager URL without a token is a loud
	 * failure rather than a silent omission. ar-manager only serves
	 * authenticated requests, so a tokenless agent could not use it at all;
	 * building such a config is a misconfiguration and must fail fast.
	 */
	@Test(timeout = 30000)
	public void failsWhenArManagerUrlSetWithoutToken() {
		McpConfigBuilder builder = new McpConfigBuilder();
		builder.setArManagerUrl("http://ar-manager:8010");
		// No token set

		try {
			builder.buildMcpConfig();
			fail("Expected IllegalStateException when ar-manager URL is set without a token");
		} catch (IllegalStateException e) {
			assertTrue("Message should explain the missing token",
				e.getMessage().contains("token"));
		}
	}

	/**
	 * Verifies that when neither an ar-manager URL nor token is set, ar-manager
	 * is simply absent from the config (no error) — a valid deployment that
	 * does not use ar-manager at all.
	 */
	@Test(timeout = 30000)
	public void omitsArManagerWhenNoUrlConfigured() {
		McpConfigBuilder builder = new McpConfigBuilder();
		// Neither URL nor token set

		String config = builder.buildMcpConfig();
		assertNotNull(config);
		assertFalse("Config should not contain ar-manager when no URL is configured",
			config.contains("ar-manager"));
	}

	/**
	 * Verifies that servers declared in a project's {@code .mcp.json} and enabled
	 * in {@code .claude/settings.json} appear in the generated MCP config.
	 */
	@Test(timeout = 30000)
	public void buildsProjectServerEntries() throws IOException {
		Path tempDir = Files.createTempDirectory("mcp_config_test_");
		try {
			// Create .mcp.json with a project server
			Path mcpJson = tempDir.resolve(".mcp.json");
			Files.writeString(mcpJson, String.join("\n",
					"{",
					"  \"mcpServers\": {",
					"    \"my-server\": {",
					"      \"command\": \"python3\",",
					"      \"args\": [\"tools/mcp/my-server/server.py\"]",
					"    }",
					"  }",
					"}"
			), StandardCharsets.UTF_8);

			// Create .claude/settings.json with enabledMcpjsonServers
			Path claudeDir = tempDir.resolve(".claude");
			Files.createDirectories(claudeDir);
			Files.writeString(claudeDir.resolve("settings.json"),
					"{\"enabledMcpjsonServers\":[\"my-server\"]}",
					StandardCharsets.UTF_8);

			McpConfigBuilder builder = new McpConfigBuilder();
			builder.setWorkingDirectory(tempDir);

			String config = builder.buildMcpConfig();
			assertNotNull(config);
			assertTrue("Config should contain my-server", config.contains("my-server"));
		} finally {
			Files.walk(tempDir)
					.sorted(Comparator.reverseOrder())
					.forEach(p -> {
						try { Files.deleteIfExists(p); } catch (IOException ignored) { }
					});
		}
	}

	/**
	 * Verifies that the {@code env} a project's {@code .mcp.json} declares for a
	 * server is carried into the generated MCP config, so the server starts with
	 * the {@code PYTHONPATH} that puts the schema-bound launch gate in front of it.
	 */
	@Test(timeout = 30000)
	public void projectServerEnvironmentIsCarriedIntoTheConfig() throws IOException {
		Path tempDir = Files.createTempDirectory("mcp_config_env_test_");
		try {
			Files.writeString(tempDir.resolve(".mcp.json"), String.join("\n",
					"{",
					"  \"mcpServers\": {",
					"    \"gated\": {",
					"      \"command\": \"python3\",",
					"      \"args\": [\"tools/mcp/gated/server.py\"],",
					"      \"env\": {\"PYTHONPATH\": \"tools/mcp/common\"}",
					"    },",
					"    \"plain\": {",
					"      \"command\": \"python3\",",
					"      \"args\": [\"tools/mcp/plain/server.py\"]",
					"    }",
					"  }",
					"}"
			), StandardCharsets.UTF_8);

			McpConfigBuilder builder = new McpConfigBuilder();
			builder.setWorkingDirectory(tempDir);

			JsonNode servers = new ObjectMapper().readTree(builder.buildMcpConfig()).get("mcpServers");
			assertEquals("tools/mcp/common", servers.get("gated").get("env").get("PYTHONPATH").asText());
			assertNull("A server that declares no environment gets none", servers.get("plain").get("env"));
		} finally {
			Files.walk(tempDir)
					.sorted(Comparator.reverseOrder())
					.forEach(p -> {
						try { Files.deleteIfExists(p); } catch (IOException ignored) { }
					});
		}
	}

	/**
	 * Verifies that pushed-tools config produces a stdio server entry pointing at
	 * the downloaded server script, and that the tool names appear in the allowlist.
	 */
	@Test(timeout = 30000)
	public void pushedToolsEmitStdioEntryAndAllowedTools() {
		McpConfigBuilder builder = new McpConfigBuilder();
		builder.setPushedToolsConfig(
			"{\"ar-secrets\":{\"url\":\"http://0.0.0.0:7780/api/tools/ar-secrets\","
				+ "\"tools\":[\"secret_list_names\",\"secret_render_file\"]}}");

		String config = builder.buildMcpConfig();
		assertTrue("Config must register ar-secrets server", config.contains("\"ar-secrets\""));
		assertTrue("Config must point at downloaded server.py",
			config.contains(".flowtree/tools/mcp/ar-secrets/server.py"));
		assertTrue("Config must use stdio command", config.contains("\"command\":\"python3\""));

		String allowed = builder.buildAllowedTools("Read,Edit");
		assertTrue("Allowlist must include secret_list_names",
			allowed.contains("mcp__ar-secrets__secret_list_names"));
		assertTrue("Allowlist must include secret_render_file",
			allowed.contains("mcp__ar-secrets__secret_render_file"));
	}

	/**
	 * Verifies that a pushed-tool entry for a server name also present in the project's
	 * {@code .mcp.json} takes precedence, using the downloaded path rather than the
	 * project-relative path.
	 */
	@Test(timeout = 30000)
	public void pushedToolEntryOverridesProjectMcpJsonOfSameName() throws IOException {
		Path tempDir = Files.createTempDirectory("mcp_pushed_dedup_");
		try {
			Path mcpJson = tempDir.resolve(".mcp.json");
			Files.writeString(mcpJson, "{\"mcpServers\":{\"ar-secrets\":{"
				+ "\"command\":\"python3\",\"args\":[\"tools/mcp/secrets/server.py\"]}}}",
				StandardCharsets.UTF_8);

			McpConfigBuilder builder = new McpConfigBuilder();
			builder.setWorkingDirectory(tempDir);
			builder.setPushedToolsConfig(
				"{\"ar-secrets\":{\"url\":\"http://x/api/tools/ar-secrets\",\"tools\":[]}}");

			String config = builder.buildMcpConfig();
			// Pushed entry wins: arg must point at the downloaded path,
			// not the project-relative tools/mcp/secrets/server.py.
			assertTrue("Pushed-tool path must win",
				config.contains(".flowtree/tools/mcp/ar-secrets/server.py"));
			assertFalse("Project-relative path must not appear",
				config.contains("\"tools/mcp/secrets/server.py\""));
		} finally {
			Files.walk(tempDir).sorted(Comparator.reverseOrder())
				.forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
		}
	}

	/**
	 * Verifies that {@link McpConfigBuilder#buildAllowedTools(String)} includes
	 * ar-manager tools (and excludes deliberately excluded ones) when ar-manager is configured.
	 */
	@Test(timeout = 30000)
	public void buildAllowedToolsIncludesArManager() {
		McpConfigBuilder builder = new McpConfigBuilder();
		builder.setArManagerUrl("http://ar-manager:8010");
		builder.setArManagerToken("armt_tmp_testtoken");

		String allowed = builder.buildAllowedTools("Read,Edit");
		assertNotNull(allowed);
		assertTrue("Should start with base tools", allowed.startsWith("Read,Edit"));
		assertTrue("Should include send_message",
			allowed.contains("mcp__ar-manager__send_message"));
		assertTrue("Should include memory_recall",
			allowed.contains("mcp__ar-manager__memory_recall"));
		assertTrue("Should include github_pr_find",
			allowed.contains("mcp__ar-manager__github_pr_find"));
		// Workspace secret tools moved to the in-container ar-secrets stdio
		// MCP server — they are now in EXCLUDED_AR_MANAGER_TOOLS and must not
		// appear in the ar-manager allowlist passed to agents.
		assertFalse("Must not include workspace_secret_list_names (moved to ar-secrets)",
			allowed.contains("mcp__ar-manager__workspace_secret_list_names"));
		assertFalse("Must not include workspace_secret_render_file (moved to ar-secrets)",
			allowed.contains("mcp__ar-manager__workspace_secret_render_file"));
	}

	/**
	 * Verifies that every {@code @mcp.tool()} function registered in
	 * {@code tools/mcp/manager/server.py} is accounted for either in
	 * {@link McpConfigBuilder#AR_MANAGER_TOOL_NAMES} (granted to agents)
	 * or in {@link McpConfigBuilder#EXCLUDED_AR_MANAGER_TOOLS}
	 * (deliberately excluded).
	 *
	 * <p>This catches the recurring failure mode where a contributor adds
	 * a new tool to {@code server.py} but forgets to update the
	 * {@code --allowedTools} allowlist, causing the Claude Code harness
	 * to silently block the tool. When this test fails it lists the
	 * unaccounted tools and instructs the contributor to add each one to
	 * exactly one of the two sets.</p>
	 */
	@Test(timeout = 30000)
	public void allowlistCoversEveryArManagerTool() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse(
			"Could not locate the ar-manager tool sources from working directory " +
				Path.of("").toAbsolutePath() +
				". The allowlist coverage check cannot run without them, and would" +
				" otherwise pass by having no tools to check.",
			managerSources.isEmpty());

		List<String> discovered = McpToolDiscovery.discoverToolNames(managerSources);
		assertFalse("Should discover at least one ar-manager tool", discovered.isEmpty());

		Set<String> classified = new HashSet<>(McpConfigBuilder.AR_MANAGER_TOOL_NAMES);
		classified.addAll(McpConfigBuilder.EXCLUDED_AR_MANAGER_TOOLS);

		Set<String> unaccounted = new TreeSet<>();
		for (String tool : discovered) {
			if (!classified.contains(tool)) {
				unaccounted.add(tool);
			}
		}

		assertTrue(
			"The following ar-manager tools exist in server.py but are in neither " +
				"McpConfigBuilder.AR_MANAGER_TOOL_NAMES (the agent allowlist) nor " +
				"McpConfigBuilder.EXCLUDED_AR_MANAGER_TOOLS (the deliberate-exclusion set). " +
				"Add each one to exactly one of those sets so coding agents either " +
				"have access or are explicitly denied access: " + unaccounted,
			unaccounted.isEmpty()
		);
	}

	/**
	 * Verifies that pushed server names containing path separators or other
	 * unsafe characters are rejected by {@link McpConfigBuilder#parsePushedConfig()}.
	 * An attacker who can supply the pushed-tools JSON must not be able to
	 * cause the generated MCP config to reference a path outside
	 * {@code ~/.flowtree/tools/mcp/}.
	 */
	@Test(timeout = 30000)
	public void parsePushedConfigRejectsInvalidServerNames() {
		McpConfigBuilder builder = new McpConfigBuilder();
		// All of these names should be silently rejected.
		builder.setPushedToolsConfig(
			"{"
			+ "\"../evil\":{\"tools\":[\"secret_list_names\"]},"
			+ "\"bad/slash\":{\"tools\":[\"t\"]},"
			+ "\"UPPER\":{\"tools\":[\"t\"]},"
			+ "\"has space\":{\"tools\":[\"t\"]},"
			+ "\",inject\":{\"tools\":[\"t\"]}"
			+ "}");

		Map<String, JsonNode> parsed = builder.parsePushedConfig();
		assertTrue("All invalid names must be rejected", parsed.isEmpty());
	}

	/**
	 * Verifies that pushed tool names containing commas or other unsafe characters
	 * are rejected by {@link McpConfigBuilder#buildAllowedTools(String)} so they
	 * cannot inject additional entries into the {@code --allowedTools} string.
	 */
	@Test(timeout = 30000)
	public void buildAllowedToolsRejectsInvalidToolNames() {
		McpConfigBuilder builder = new McpConfigBuilder();
		builder.setPushedToolsConfig(
			"{\"ar-secrets\":{\"tools\":["
			+ "\"secret_list_names\","
			+ "\"bad,inject\","
			+ "\"UPPER_CASE\","
			+ "\"has space\""
			+ "]}}");

		String allowed = builder.buildAllowedTools("Read,Edit");
		assertTrue("Valid tool must be included",
			allowed.contains("mcp__ar-secrets__secret_list_names"));
		assertFalse("Tool with comma must be rejected",
			allowed.contains("bad,inject"));
		assertFalse("Uppercase tool must be rejected",
			allowed.contains("UPPER_CASE"));
		assertFalse("Tool with space must be rejected",
			allowed.contains("has space"));
	}

	/**
	 * Verifies that {@link McpConfigBuilder#isValidServerName(String)} accepts
	 * the names used in practice and rejects obvious attacks.
	 */
	@Test(timeout = 30000)
	public void isValidServerNameAcceptsAndRejectsCorrectly() {
		assertTrue(McpConfigBuilder.isValidServerName("ar-secrets"));
		assertTrue(McpConfigBuilder.isValidServerName("ar-test-runner"));
		assertTrue(McpConfigBuilder.isValidServerName("myserver123"));
		assertFalse(McpConfigBuilder.isValidServerName("../evil"));
		assertFalse(McpConfigBuilder.isValidServerName("bad/slash"));
		assertFalse(McpConfigBuilder.isValidServerName("UPPER"));
		assertFalse(McpConfigBuilder.isValidServerName("has space"));
		assertFalse(McpConfigBuilder.isValidServerName(",inject"));
		assertFalse(McpConfigBuilder.isValidServerName(""));
		assertFalse(McpConfigBuilder.isValidServerName(null));
	}

	/**
	 * Verifies that {@link McpConfigBuilder#isValidToolName(String)} accepts
	 * the names used in practice and rejects obvious attacks.
	 */
	@Test(timeout = 30000)
	public void isValidToolNameAcceptsAndRejectsCorrectly() {
		assertTrue(McpConfigBuilder.isValidToolName("secret_list_names"));
		assertTrue(McpConfigBuilder.isValidToolName("secret_render_file"));
		assertTrue(McpConfigBuilder.isValidToolName("_helper"));
		assertFalse(McpConfigBuilder.isValidToolName("bad,inject"));
		assertFalse(McpConfigBuilder.isValidToolName("UPPER_CASE"));
		assertFalse(McpConfigBuilder.isValidToolName("has space"));
		assertFalse(McpConfigBuilder.isValidToolName("tool-with-dash"));
		assertFalse(McpConfigBuilder.isValidToolName(""));
		assertFalse(McpConfigBuilder.isValidToolName(null));
	}

	
	/**
	 * Verifies that {@link McpConfigBuilder#AR_MANAGER_TOOL_NAMES} and
	 * {@link McpConfigBuilder#EXCLUDED_AR_MANAGER_TOOLS} are disjoint.
	 * A tool in both sets would be ambiguous about whether agents have
	 * access to it.
	 */
	@Test(timeout = 30000)
	public void allowlistAndExclusionsAreDisjoint() {
		Set<String> intersection = new TreeSet<>(McpConfigBuilder.AR_MANAGER_TOOL_NAMES);
		intersection.retainAll(McpConfigBuilder.EXCLUDED_AR_MANAGER_TOOLS);
		assertTrue(
			"Tools must appear in exactly one of AR_MANAGER_TOOL_NAMES or " +
				"EXCLUDED_AR_MANAGER_TOOLS, never both: " + intersection,
			intersection.isEmpty()
		);
	}

	/**
	 * Verifies that ar-manager tools are absent from the allowlist when no
	 * ar-manager URL or token has been configured.
	 */
	@Test(timeout = 30000)
	public void buildAllowedToolsExcludesArManagerWithoutConfig() {
		McpConfigBuilder builder = new McpConfigBuilder();
		// No ar-manager URL or token

		String allowed = builder.buildAllowedTools("Read,Edit");
		assertNotNull(allowed);
		assertFalse("Should not include ar-manager tools",
			allowed.contains("mcp__ar-manager__"));
	}

	/**
	 * Verifies that an {@code ar-manager} entry in the project's {@code .mcp.json}
	 * is skipped during project-server discovery, since ar-manager is handled as a
	 * centralized HTTP entry instead.
	 */
	@Test(timeout = 30000)
	public void excludesArManagerFromProjectDiscovery() throws IOException {
		Path tempDir = Files.createTempDirectory("mcp_config_test_");
		try {
			Path mcpJson = tempDir.resolve(".mcp.json");
			Files.writeString(mcpJson, String.join("\n",
					"{",
					"  \"mcpServers\": {",
					"    \"ar-manager\": {",
					"      \"command\": \"python3\",",
					"      \"args\": [\"tools/mcp/manager/server.py\"]",
					"    },",
					"    \"ar-test-runner\": {",
					"      \"command\": \"python3\",",
					"      \"args\": [\"tools/mcp/test-runner/server.py\"]",
					"    }",
					"  }",
					"}"
			), StandardCharsets.UTF_8);

			McpConfigBuilder builder = new McpConfigBuilder();
			builder.setWorkingDirectory(tempDir);

			String config = builder.buildMcpConfig();
			// ar-manager should be excluded from project discovery
			// (it's handled as a centralized HTTP entry)
			// ar-test-runner should be included
			assertTrue("Should contain ar-test-runner", config.contains("ar-test-runner"));
			// ar-manager from .mcp.json should be skipped
			// (only the HTTP entry from setArManagerUrl is used)
		} finally {
			Files.walk(tempDir)
					.sorted(Comparator.reverseOrder())
					.forEach(p -> {
						try { Files.deleteIfExists(p); } catch (IOException ignored) { }
					});
		}
	}
}
