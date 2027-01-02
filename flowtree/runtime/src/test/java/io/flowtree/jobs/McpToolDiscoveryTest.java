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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link McpToolDiscovery} covering the {@code @mcp.tool()}
 * decorator pattern, the {@code @server.list_tools()} handler pattern,
 * and the dynamic {@code .tool()(fn)} registration pattern.
 */
public class McpToolDiscoveryTest extends TestSuiteBase {

	/**
	 * Verifies that tool names are correctly discovered from the {@code @mcp.tool()} decorator pattern.
	 */
	@Test(timeout = 30000)
	public void discoverDecoratorPattern() throws IOException {
		Path tempFile = Files.createTempFile("mcp_decorator_", ".py");
		try {
			Files.writeString(tempFile, String.join("\n",
				"from mcp.server.fastmcp import FastMCP",
				"mcp = FastMCP('test-server')",
				"",
				"@mcp.tool()",
				"async def search_docs(query: str):",
				"    pass",
				"",
				"@mcp.tool()",
				"async def read_module(module: str):",
				"    pass"
			), StandardCharsets.UTF_8);

			List<String> tools = McpToolDiscovery.discoverToolNames(tempFile);
			assertEquals(2, tools.size());
			assertEquals("search_docs", tools.get(0));
			assertEquals("read_module", tools.get(1));
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	/**
	 * Verifies that tool names are correctly discovered from the {@code @server.list_tools()} handler pattern.
	 */
	@Test(timeout = 30000)
	public void discoverListToolsPattern() throws IOException {
		Path tempFile = Files.createTempFile("mcp_list_tools_", ".py");
		try {
			Files.writeString(tempFile, String.join("\n",
				"from mcp.server import Server",
				"from mcp.types import Tool",
				"server = Server('test-runner')",
				"",
				"@server.list_tools()",
				"async def list_tools():",
				"    return [",
				"        Tool(",
				"            name=\"start_test_run\",",
				"            description=\"Start a test\",",
				"            inputSchema={}",
				"        ),",
				"        Tool(",
				"            name=\"get_run_status\",",
				"            description=\"Get status\",",
				"            inputSchema={}",
				"        ),",
				"        Tool(",
				"            name=\"cancel_run\",",
				"            description=\"Cancel\",",
				"            inputSchema={}",
				"        )",
				"    ]",
				"",
				"@server.call_tool()",
				"async def call_tool(name: str, arguments: dict):",
				"    pass"
			), StandardCharsets.UTF_8);

			List<String> tools = McpToolDiscovery.discoverToolNames(tempFile);
			assertEquals(3, tools.size());
			assertEquals("start_test_run", tools.get(0));
			assertEquals("get_run_status", tools.get(1));
			assertEquals("cancel_run", tools.get(2));
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	/**
	 * Verifies that at least the expected minimum number of tools are discovered from the actual ar-test-runner server.
	 */
	@Test(timeout = 30000)
	public void discoverFromActualTestRunner() {
		Path otherServerFile = Path.of("tools/mcp/test-runner/server.py");
		if (!Files.exists(otherServerFile)) return;

		List<String> tools = McpToolDiscovery.discoverToolNames(otherServerFile);
		assertTrue("Expected at least 5 tools from test-runner, got " + tools.size(),
			tools.size() >= 5);
		assertTrue("Expected start_test_run", tools.contains("start_test_run"));
		assertTrue("Expected get_run_status", tools.contains("get_run_status"));
		assertTrue("Expected get_run_output", tools.contains("get_run_output"));
		assertTrue("Expected get_run_failures", tools.contains("get_run_failures"));
		assertTrue("Expected list_runs", tools.contains("list_runs"));
		assertTrue("Expected cancel_run", tools.contains("cancel_run"));
	}

	/**
	 * Verifies that at least the expected minimum number of tools are discovered from the actual ar-docs server.
	 */
	@Test(timeout = 30000)
	public void discoverFromActualDocs() {
		Path otherServerFile = Path.of("docs/mcp/server.py");
		if (!Files.exists(otherServerFile)) return;

		List<String> tools = McpToolDiscovery.discoverToolNames(otherServerFile);
		assertTrue("Expected at least 5 tools from ar-docs, got " + tools.size(),
			tools.size() >= 5);
		assertTrue("Expected search_ar_docs", tools.contains("search_ar_docs"));
	}

	/**
	 * Verifies that at least the expected minimum number of tools are discovered from the actual ar-jmx server.
	 */
	@Test(timeout = 30000)
	public void discoverFromActualJmx() {
		Path otherServerFile = Path.of("tools/mcp/jmx/server.py");
		if (!Files.exists(otherServerFile)) return;

		List<String> tools = McpToolDiscovery.discoverToolNames(otherServerFile);
		assertTrue("Expected at least 5 tools from ar-jmx, got " + tools.size(),
			tools.size() >= 5);
		assertTrue("Expected attach_to_run", tools.contains("attach_to_run"));
		assertTrue("Expected get_heap_summary", tools.contains("get_heap_summary"));
	}

	/**
	 * Verifies that tool names are correctly discovered from the dynamic {@code .tool()(fn)} registration pattern.
	 */
	@Test(timeout = 30000)
	public void discoverDynamicRegistrationPattern() throws IOException {
		Path tempFile = Files.createTempFile("mcp_dynamic_", ".py");
		try {
			Files.writeString(tempFile, String.join("\n",
				"from mcp.server.fastmcp import FastMCP",
				"",
				"def _get_mcp():",
				"    return FastMCP('test-server')",
				"",
				"def tool_alpha(query: str):",
				"    pass",
				"",
				"def tool_beta(item: str):",
				"    pass",
				"",
				"def tool_gamma():",
				"    pass",
				"",
				"def _register_mcp_tools():",
				"    server = _get_mcp()",
				"    for fn in [",
				"        tool_alpha,",
				"        tool_beta,",
				"        tool_gamma,",
				"    ]:",
				"        server.tool()(fn)",
				"",
				"if __name__ == '__main__':",
				"    _register_mcp_tools()",
				"    mcp = _get_mcp()",
				"    mcp.run()"
			), StandardCharsets.UTF_8);

			List<String> tools = McpToolDiscovery.discoverToolNames(tempFile);
			assertEquals(3, tools.size());
			assertEquals("tool_alpha", tools.get(0));
			assertEquals("tool_beta", tools.get(1));
			assertEquals("tool_gamma", tools.get(2));
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	/**
	 * Verifies that an empty list is returned when the specified server file does not exist.
	 */
	@Test(timeout = 30000)
	public void missingFileReturnsEmpty() {
		List<String> tools = McpToolDiscovery.discoverToolNames(Path.of("/nonexistent/server.py"));
		assertTrue(tools.isEmpty());
	}

	/**
	 * Verifies that an empty list is returned when a null path is provided.
	 */
	@Test(timeout = 30000)
	public void nullFileReturnsEmpty() {
		List<String> tools = McpToolDiscovery.discoverToolNames((Path) null);
		assertTrue(tools.isEmpty());
	}

	/**
	 * Verifies that parameter names are correctly extracted from a multi-line tool function signature.
	 */
	@Test(timeout = 30000)
	public void discoverToolParametersFromSignature() throws IOException {
		Path tempFile = Files.createTempFile("mcp_params_", ".py");
		try {
			Files.writeString(tempFile, String.join("\n",
				"from mcp.server.fastmcp import FastMCP",
				"mcp = FastMCP('test-server')",
				"",
				"@mcp.tool()",
				"def register_item(",
				"    name: str,",
				"    label: str = \"\",",
				"    tags: str = \"\",",
				") -> dict:",
				"    pass"
			), StandardCharsets.UTF_8);

			List<String> params = McpToolDiscovery.discoverToolParameters(tempFile, "register_item");
			assertEquals(3, params.size());
			assertEquals("name", params.get(0));
			assertEquals("label", params.get(1));
			assertEquals("tags", params.get(2));
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	/**
	 * Verifies that an empty list is returned when parameters are requested for a tool name that does not exist.
	 */
	@Test(timeout = 30000)
	public void discoverToolParametersMissingToolReturnsEmpty() throws IOException {
		Path tempFile = Files.createTempFile("mcp_params_missing_", ".py");
		try {
			Files.writeString(tempFile, String.join("\n",
				"from mcp.server.fastmcp import FastMCP",
				"mcp = FastMCP('test-server')",
				"",
				"@mcp.tool()",
				"def other_tool(x: str) -> dict:",
				"    pass"
			), StandardCharsets.UTF_8);

			List<String> params = McpToolDiscovery.discoverToolParameters(tempFile, "nonexistent_tool");
			assertTrue(params.isEmpty());
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	/**
	 * Verifies that the FlowTree memory channel parameters are declared in the
	 * signatures of the ar-manager tools that take them, so each one is part of
	 * the tool's MCP schema rather than read from the body.
	 */
	@Test(timeout = 30000)
	public void managerChannelParametersAreDeclaredInSignatures() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable", managerSources.isEmpty());

		Map<String, List<String>> required = new LinkedHashMap<>();
		required.put("memory_store", Arrays.asList("channel"));
		required.put("memory_recall", Arrays.asList("channel", "include_subscriptions"));
		required.put("memory_namespaces", Arrays.asList("channel"));
		required.put("consult", Arrays.asList("include_subscriptions"));
		required.put("workstream_context", Arrays.asList("include_subscriptions"));
		required.put("send_message", Arrays.asList("channel"));
		required.put("await_message", Arrays.asList("channel"));
		required.put("mailbox_peek", Arrays.asList("channel"));
		required.put("channel_list", Arrays.asList("workspace_id"));
		required.put("channel_update", Arrays.asList("name", "description", "archived", "workspace_id"));
		required.put("job_syndicate", Arrays.asList("workstream_id", "job_id"));
		required.put("workstream_register", Arrays.asList("subscribed_channels", "syndication_channels"));
		required.put("workstream_update_config", Arrays.asList("subscribed_channels", "syndication_channels"));
		required.put("workspace_update_config", Arrays.asList("syndication_daily_limit", "syndication_enabled"));

		for (Map.Entry<String, List<String>> tool : required.entrySet()) {
			List<String> params = McpToolDiscovery.discoverToolParameters(managerSources, tool.getKey());
			for (String param : tool.getValue()) {
				assertTrue(tool.getKey() + " must declare " + param + " in its signature so the"
						+ " FlowTree memory channel parameter is part of the MCP schema",
					params.contains(param));
			}
		}
	}

	/**
	 * Verifies that every tool expected in the ar-manager MCP server is actually
	 * registered with the {@code @mcp.tool()} decorator in {@code server.py}.
	 *
	 * <p>If a new tool is added to the expected set but its function is missing
	 * the decorator, this test fails with a clear list of which tools are missing
	 * from the registry.</p>
	 *
	 * <p>History: new tools were repeatedly added as plain functions without the
	 * {@code @mcp.tool()} decorator, making them invisible to MCP clients.
	 * This test catches that mistake before code is merged.</p>
	 */
	@Test(timeout = 30000)
	public void managerAllExpectedToolsAreRegisteredInServerPy() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		Set<String> expected = new HashSet<>(Arrays.asList(
			"controller_health",
			"controller_update_config",
			"agent_options",
			"workstream_list",
			"workstream_get_status",
			"workstream_get_job",
			"workstream_submit_task",
			"workstream_register",
			"workstream_update_config",
			"phase_config_explain",
			"workspace_update_config",
			"workspace_get_config",
			"workstream_archive",
			"workstream_archive_many",
			"workstream_introspect",
			"action_log_query",
			"workstream_unarchive_many",
			"workstream_unarchive",
			"workstream_delete",
			"project_create_branch",
			"project_verify_branch",
			"project_commit_plan",
			"project_read_plan",
			"memory_recall",
			"memory_namespaces",
			"channel_list",
			"channel_update",
			"job_syndicate",
			"workstream_withdraw_queued_job",
			"workstream_release_held_job",
			"consult",
			"inference_health",
			"workstream_context",
			"throughput_window",
			"memory_store",
			"send_message",
			"mailbox_peek",
			"job_report_blocked",
			"github_pr_find",
			"github_pr_review_comments",
			"github_pr_reviews",
			"github_pr_conversation",
			"github_pr_reply",
			"github_pr_comment",
			"github_list_open_prs",
			"github_create_pr",
			"github_update_pr",
			"github_set_pr_state",
			"github_start_test_run",
			"github_rerun_failed_jobs",
			"github_request_copilot_review",
			"github_read_file",
			"github_pr_check_status",
			"github_pr_labels",
			"github_list_workflow_runs",
			"github_workflow_run_status",
			"github_run_artifacts",
			"github_list_runners",
			"tracker_list_projects",
			"tracker_create_project",
			"tracker_update_project",
			"tracker_delete_project",
			"tracker_list_releases",
			"tracker_create_release",
			"tracker_update_release",
			"tracker_delete_release",
			"tracker_create_task",
			"tracker_get_task",
			"tracker_list_tasks",
			"tracker_update_task",
			"tracker_delete_task",
			"tracker_search_tasks",
			"tracker_project_summary",
			"tracker_add_artifact",
			"tracker_list_artifacts",
			"tracker_delete_artifact",
			"incident_report",
			"incident_list",
			"incident_summary",
			"workspace_secret_list_names",
			"workspace_secret_render_file"
		));

		List<String> discovered = McpToolDiscovery.discoverToolNames(managerSources);
		Set<String> discoveredSet = new HashSet<>(discovered);

		Set<String> missing = new HashSet<>(expected);
		missing.removeAll(discoveredSet);

		assertTrue(
			"The following tools are expected in ar-manager but are NOT decorated with " +
				"@mcp.tool() in server.py (they will be invisible to MCP clients): " + missing,
			missing.isEmpty()
		);
	}

	/**
	 * Verifies that key parameters are properly declared in the function signatures
	 * of ar-manager MCP tools.
	 *
	 * <p>FastMCP generates the MCP tool schema from the Python function signature,
	 * including type hints and defaults. If a parameter is handled inside the function
	 * body (e.g. extracted from {@code **kwargs}) rather than declared in the
	 * signature, it will be absent from the schema and invisible to MCP clients.</p>
	 *
	 * <p>This test catches that pattern by asserting that important parameters appear
	 * in the function signature as discovered by {@link McpToolDiscovery}.</p>
	 */
	@Test(timeout = 30000)
	public void managerToolParametersAreProperlyDeclaredInSignatures() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		List<String> queueParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_submit_task");
		for (String param : List.of("queue_on_branch", "run_if_ahead_fails", "concurrent_on_branch")) {
			assertTrue("workstream_submit_task must declare " + param + " in signature",
				queueParams.contains(param));
		}
		for (String tool : List.of("workstream_withdraw_queued_job", "workstream_release_held_job")) {
			List<String> params = McpToolDiscovery.discoverToolParameters(managerSources, tool);
			assertTrue(tool + " must declare queue_id and reason in signature",
				params.contains("queue_id") && params.contains("reason"));
		}

		List<String> copilotParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_request_copilot_review");
		assertTrue("github_request_copilot_review must declare pr_number in signature",
			copilotParams.contains("pr_number"));
		assertTrue("github_request_copilot_review must declare workstream_id in signature",
			copilotParams.contains("workstream_id"));
		assertTrue("github_request_copilot_review must declare branch in signature",
			copilotParams.contains("branch"));

		List<String> createPrParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_create_pr");
		assertTrue("github_create_pr must declare title in signature",
			createPrParams.contains("title"));
		assertTrue("github_create_pr must declare body in signature",
			createPrParams.contains("body"));
		assertTrue("github_create_pr must declare request_copilot_review in signature",
			createPrParams.contains("request_copilot_review"));

		List<String> updatePrParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_update_pr");
		assertTrue("github_update_pr must declare pr_number in signature",
			updatePrParams.contains("pr_number"));
		assertTrue("github_update_pr must declare title in signature",
			updatePrParams.contains("title"));
		assertTrue("github_update_pr must declare body in signature",
			updatePrParams.contains("body"));
		assertTrue("github_update_pr must declare workstream_id in signature",
			updatePrParams.contains("workstream_id"));
		assertTrue("github_update_pr must declare branch in signature",
			updatePrParams.contains("branch"));

		List<String> commentParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_pr_comment");
		for (String param : List.of("pr_number", "body", "workstream_id", "branch", "org", "repo")) {
			assertTrue("github_pr_comment must declare " + param + " in signature",
				commentParams.contains(param));
		}

		List<String> setStateParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_set_pr_state");
		assertTrue("github_set_pr_state must declare state in signature",
			setStateParams.contains("state"));
		assertTrue("github_set_pr_state must declare pr_number in signature",
			setStateParams.contains("pr_number"));
		assertTrue("github_set_pr_state must declare branch in signature",
			setStateParams.contains("branch"));

		List<String> startTestRunParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_start_test_run");
		assertTrue("github_start_test_run must declare branch in signature",
			startTestRunParams.contains("branch"));
		assertTrue("github_start_test_run must declare workstream_id in signature",
			startTestRunParams.contains("workstream_id"));

		List<String> incidentReportParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "incident_report");
		for (String param : Arrays.asList("category", "source_kind", "excerpt", "action",
				"source_location", "beneficiary", "notes", "repo_url")) {
			assertTrue("incident_report must declare " + param + " in signature",
				incidentReportParams.contains(param));
		}

		List<String> incidentSummaryParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "incident_summary");
		for (String param : Arrays.asList("days", "category", "source_kind", "repo_url", "since", "until")) {
			assertTrue("incident_summary must declare " + param + " in signature",
				incidentSummaryParams.contains(param));
		}

		List<String> rerunFailedJobsParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_rerun_failed_jobs");
		assertTrue("github_rerun_failed_jobs must declare run_id in signature",
			rerunFailedJobsParams.contains("run_id"));
		assertTrue("github_rerun_failed_jobs must declare workstream_id in signature",
			rerunFailedJobsParams.contains("workstream_id"));

		List<String> submitParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_submit_task");
		assertTrue("workstream_submit_task must declare prompt in signature",
			submitParams.contains("prompt"));
		assertTrue("workstream_submit_task must declare workstream_id in signature",
			submitParams.contains("workstream_id"));
		assertFalse("workstream_submit_task must NOT declare the dropped legacy model"
			+ " param in its schema; callers use default_phase_config / phase_configs",
			submitParams.contains("model"));
		assertFalse("workstream_submit_task must NOT declare the dropped legacy effort"
			+ " param in its schema; callers use default_phase_config / phase_configs",
			submitParams.contains("effort"));
		assertTrue("workstream_submit_task must declare post_completion_command in signature",
			submitParams.contains("post_completion_command"));
		assertTrue("workstream_submit_task must declare max_deduplication_passes in signature",
			submitParams.contains("max_deduplication_passes"));
		assertTrue("workstream_submit_task must declare max_review_passes in signature"
			+ " so callers can override the default per-job review pass cap",
			submitParams.contains("max_review_passes"));
		assertTrue("workstream_submit_task must declare review_enabled in signature"
			+ " so callers can opt out of the review phase",
			submitParams.contains("review_enabled"));
		assertTrue("workstream_submit_task must declare repo_url in signature so callers can"
			+ " disambiguate target_branch when multiple workstreams share the same branch",
			submitParams.contains("repo_url"));
		assertTrue("workstream_submit_task must declare max_post_completion_passes in signature",
			submitParams.contains("max_post_completion_passes"));
		assertTrue("workstream_submit_task must declare delay_seconds in signature",
			submitParams.contains("delay_seconds"));
		assertFalse("workstream_submit_task must NOT declare the dropped legacy runners"
			+ " param in its schema; callers use phase_configs",
			submitParams.contains("runners"));
		assertFalse("workstream_submit_task must NOT declare the dropped legacy"
			+ " default_runner param in its schema; callers use default_phase_config",
			submitParams.contains("default_runner"));
		assertTrue("workstream_submit_task must declare default_phase_config in"
			+ " signature so per-phase (runner, model, effort) defaults can be set"
			+ " per the UNIFIED_PHASE_CONFIG plan",
			submitParams.contains("default_phase_config"));
		assertTrue("workstream_submit_task must declare phase_configs in signature"
			+ " so per-phase (runner, model, effort) overrides can be passed in",
			submitParams.contains("phase_configs"));
		assertTrue("workstream_submit_task must declare fallback_default_phase_config in"
			+ " signature so a submission can carry a fallback applied only to phases"
			+ " the workstream leaves unset",
			submitParams.contains("fallback_default_phase_config"));
		assertTrue("workstream_submit_task must declare fallback_phase_configs in signature"
			+ " so per-phase fallback overrides can be passed in",
			submitParams.contains("fallback_phase_configs"));
		assertTrue("workstream_submit_task must declare allow_commit_language in signature"
			+ " so callers can opt out of the commit-language linter when needed",
			submitParams.contains("allow_commit_language"));
		assertTrue("workstream_submit_task must declare allow_pr_instruction in signature"
			+ " so callers can opt out of the pull-request-instruction linter when needed",
			submitParams.contains("allow_pr_instruction"));
		assertTrue("workstream_submit_task must declare organizational_placement_enabled in"
			+ " signature so callers can opt in to placement review for pre-merge jobs",
			submitParams.contains("organizational_placement_enabled"));
		assertTrue("workstream_submit_task must declare object_oriented_review_enabled in"
			+ " signature so callers can opt in to the per-class design review",
			submitParams.contains("object_oriented_review_enabled"));
		assertTrue("workstream_submit_task must declare retrospective_enabled in signature"
			+ " so callers can opt in to the retrospective phase",
			submitParams.contains("retrospective_enabled"));
		assertTrue("workstream_submit_task must declare sensitive_file_protection_enabled"
			+ " in signature so callers can opt out of the per-job sensitive-file"
			+ " protections (test/CI write lock, harness-side staging block, etc.)",
			submitParams.contains("sensitive_file_protection_enabled"));
		assertTrue("workstream_submit_task must declare use_tmux in signature so callers"
			+ " can opt in to launching the agent subprocess inside a tmux session",
			submitParams.contains("use_tmux"));
		assertTrue("workstream_submit_task must declare job_type in signature so callers"
			+ " can select a shell-command job instead of a coding-agent job",
			submitParams.contains("job_type"));
		assertTrue("workstream_submit_task must declare command in signature so callers"
			+ " can supply the shell command for a shell-command job",
			submitParams.contains("command"));

		List<String> registerParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_register");
		assertFalse("workstream_register must NOT declare the dropped legacy model param",
			registerParams.contains("model"));
		assertFalse("workstream_register must NOT declare the dropped legacy effort param",
			registerParams.contains("effort"));
		assertFalse("workstream_register must NOT declare the dropped legacy runners param;"
			+ " callers use phase_configs",
			registerParams.contains("runners"));
		assertFalse("workstream_register must NOT declare the dropped legacy default_runner"
			+ " param; callers use default_phase_config",
			registerParams.contains("default_runner"));
		assertTrue("workstream_register must declare default_phase_config in signature"
			+ " so per-phase (runner, model, effort) defaults can be set at"
			+ " workstream level",
			registerParams.contains("default_phase_config"));
		assertTrue("workstream_register must declare phase_configs in signature"
			+ " so per-phase (runner, model, effort) overrides can be set at"
			+ " workstream level",
			registerParams.contains("phase_configs"));
		assertTrue("workstream_register must declare justification in signature"
			+ " so the required rationale for a new long-lived workstream is"
			+ " visible to MCP clients and can be enforced",
			registerParams.contains("justification"));

		List<String> updateConfigParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_update_config");
		assertFalse("workstream_update_config must NOT declare the dropped legacy model param",
			updateConfigParams.contains("model"));
		assertFalse("workstream_update_config must NOT declare the dropped legacy effort param",
			updateConfigParams.contains("effort"));
		assertFalse("workstream_update_config must NOT declare the dropped legacy runners"
			+ " param; callers use phase_configs",
			updateConfigParams.contains("runners"));
		assertFalse("workstream_update_config must NOT declare the dropped legacy"
			+ " default_runner param; callers use default_phase_config",
			updateConfigParams.contains("default_runner"));
		assertTrue("workstream_update_config must declare default_phase_config in"
			+ " signature so the workstream-level (runner, model, effort)"
			+ " default can be updated",
			updateConfigParams.contains("default_phase_config"));
		assertTrue("workstream_update_config must declare phase_configs in signature"
			+ " so the workstream-level per-phase overrides can be updated",
			updateConfigParams.contains("phase_configs"));

		List<String> workspaceUpdateParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workspace_update_config");
		assertTrue("workspace_update_config must declare workspace_id in signature",
			workspaceUpdateParams.contains("workspace_id"));
		assertTrue("workspace_update_config must declare slack_workspace_id in signature"
			+ " so a caller reaching for it is answered with a pointer to workspace_id."
			+ " An undeclared name is dropped silently by the MCP schema layer, which"
			+ " would look like a workspace_id that took effect. It is declared to be"
			+ " refused, never forwarded",
			workspaceUpdateParams.contains("slack_workspace_id"));
		assertTrue("workspace_update_config must declare new_id in signature so"
			+ " operators can rename a workspace to a friendlier ID",
			workspaceUpdateParams.contains("new_id"));
		assertTrue("workspace_update_config must declare slack_team_id in signature so"
			+ " operators can set or clear the Slack team binding",
			workspaceUpdateParams.contains("slack_team_id"));
		assertFalse("workspace_update_config must NOT declare the dropped legacy default_runner"
			+ " param; callers use default_phase_config",
			workspaceUpdateParams.contains("default_runner"));
		assertFalse("workspace_update_config must NOT declare the dropped legacy runners"
			+ " param; callers use phase_configs",
			workspaceUpdateParams.contains("runners"));
		assertTrue("workspace_update_config must declare default_phase_config in"
			+ " signature so the workspace-level (runner, model, effort)"
			+ " default can be set",
			workspaceUpdateParams.contains("default_phase_config"));
		assertTrue("workspace_update_config must declare phase_configs in signature"
			+ " so workspace-level per-phase overrides can be set",
			workspaceUpdateParams.contains("phase_configs"));
		assertTrue("workspace_update_config must declare name in signature",
			workspaceUpdateParams.contains("name"));
		assertTrue("workspace_update_config must declare default_channel in signature",
			workspaceUpdateParams.contains("default_channel"));

		assertTrue("workstream_register must declare workspace_id in signature so"
			+ " operators can route a new workstream to a specific workspace",
			registerParams.contains("workspace_id"));
		assertTrue("workstream_register must declare slack_workspace_id in signature"
			+ " so a caller reaching for it is answered with a pointer to workspace_id."
			+ " An undeclared name is dropped silently by the MCP schema layer, which"
			+ " would look like a workspace_id that took effect. It is declared to be"
			+ " refused, never forwarded",
			registerParams.contains("slack_workspace_id"));

		List<String> memoryRecallParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "memory_recall");
		assertTrue("memory_recall must declare query in signature",
			memoryRecallParams.contains("query"));
		assertTrue("memory_recall must declare reformulated in signature; without it"
				+ " the beta reformulated-text opt-in is absent from the MCP schema"
				+ " and callers can only ever see the original memory text",
			memoryRecallParams.contains("reformulated"));

		List<String> consultParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "consult");
		assertTrue("consult must declare keywords in signature; without it the"
				+ " caller cannot steer documentation search, and keyword"
				+ " quality is the main determinant of whether the answer is"
				+ " grounded in the right documents",
			consultParams.contains("keywords"));
		assertTrue("consult must declare conversation_id in signature; without it"
				+ " a follow-up question cannot continue an earlier consult, and"
				+ " the evidence IDs the caller saw on the previous turn are lost",
			consultParams.contains("conversation_id"));

		List<String> memoryNamespacesParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "memory_namespaces");
		assertTrue("memory_namespaces must declare scope in signature; without it"
				+ " callers cannot widen past the current repository and the tool"
				+ " cannot answer \"which namespace did that note land in\" across"
				+ " repositories",
			memoryNamespacesParams.contains("scope"));

		List<String> memoryStoreParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "memory_store");
		assertTrue("memory_store must declare content in signature",
			memoryStoreParams.contains("content"));
		assertTrue("memory_store must declare reformulate in signature; without it"
				+ " the per-call reformulation opt-in is absent from the MCP schema"
				+ " and callers can only take the repository default",
			memoryStoreParams.contains("reformulate"));

		List<String> sendMessageParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "send_message");
		assertTrue("send_message must declare text in signature",
			sendMessageParams.contains("text"));
		assertTrue("send_message must declare activity in signature",
			sendMessageParams.contains("activity"));
		assertTrue("send_message must declare workstream_id in signature so the"
				+ " parameter is part of the MCP schema and operator-side callers"
				+ " can still override the token-derived value",
			sendMessageParams.contains("workstream_id"));
		assertTrue("send_message must declare job_id in signature for the same"
				+ " operator-override reason",
			sendMessageParams.contains("job_id"));
		// workstream_id and job_id must be OPTIONAL on send_message so a
		// job-scoped agent call with only {text, activity} succeeds — the
		// in-flight request's HMAC temp token then supplies the workstream
		// and job automatically. The retrospective opencode/MiniMax failure
		// (silent agent after a first send_message returning
		// "workstream_id is required ...") is prevented from regressing by
		// keeping these parameters defaulted in the function signature.
		assertTrue("send_message workstream_id must be optional (default value"
				+ " present) so job-scoped agents can call with only {text, activity}",
			McpToolDiscovery.isOptionalToolParameter(
				managerSources, "send_message", "workstream_id"));
		assertTrue("send_message job_id must be optional (default value"
				+ " present) so job-scoped agents do not have to supply it",
			McpToolDiscovery.isOptionalToolParameter(
				managerSources, "send_message", "job_id"));
		assertTrue("send_message activity must be optional (default value"
				+ " present) — primary-phase calls omit it",
			McpToolDiscovery.isOptionalToolParameter(
				managerSources, "send_message", "activity"));

		List<String> workstreamContextParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_context");
		assertTrue("workstream_context must declare include_activities in signature",
			workstreamContextParams.contains("include_activities"));
		assertTrue("workstream_context must declare reformulated in signature; without"
				+ " it the beta reformulated-text opt-in is absent from the MCP schema",
			workstreamContextParams.contains("reformulated"));

		List<String> readFileParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_read_file");
		assertTrue("github_read_file must declare path in signature",
			readFileParams.contains("path"));
		assertTrue("github_read_file must declare workstream_id in signature",
			readFileParams.contains("workstream_id"));
		assertTrue("github_read_file must declare repo_url in signature",
			readFileParams.contains("repo_url"));
		assertTrue("github_read_file must declare branch in signature",
			readFileParams.contains("branch"));
		assertTrue("github_read_file must declare ref in signature",
			readFileParams.contains("ref"));

		List<String> prCheckParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_pr_check_status");
		assertTrue("github_pr_check_status must declare pr_number in signature",
			prCheckParams.contains("pr_number"));
		assertTrue("github_pr_check_status must declare workstream_id in signature",
			prCheckParams.contains("workstream_id"));
		assertTrue("github_pr_check_status must declare branch in signature",
			prCheckParams.contains("branch"));

		List<String> prReviewsParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_pr_reviews");
		assertTrue("github_pr_reviews must declare pr_number in signature",
			prReviewsParams.contains("pr_number"));
		assertTrue("github_pr_reviews must declare head_only in signature; without"
				+ " it, filtering review bodies to the PR's current head commit is"
				+ " absent from the MCP schema",
			prReviewsParams.contains("head_only"));
		assertTrue("github_pr_reviews head_only must be optional (default value"
				+ " present) so callers can omit it and get every review",
			McpToolDiscovery.isOptionalToolParameter(
				managerSources, "github_pr_reviews", "head_only"));

		List<String> prReviewCommentsParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_pr_review_comments");
		assertTrue("github_pr_review_comments must declare include_resolved in"
				+ " signature; without it, resolved threads stay permanently"
				+ " invisible to a re-checking agent",
			prReviewCommentsParams.contains("include_resolved"));
		assertTrue("github_pr_review_comments include_resolved must be optional"
				+ " (default value present) so default behaviour is unchanged",
			McpToolDiscovery.isOptionalToolParameter(
				managerSources, "github_pr_review_comments", "include_resolved"));
		for (String param : List.of("full_history", "offset", "limit")) {
			assertTrue("github_pr_review_comments must declare " + param + " in its"
					+ " signature; without it, paging through the full review history"
					+ " is absent from the MCP schema",
				prReviewCommentsParams.contains(param));
			assertTrue("github_pr_review_comments " + param + " must be optional so"
					+ " default behaviour is unchanged",
				McpToolDiscovery.isOptionalToolParameter(
					managerSources, "github_pr_review_comments", param));
		}
		for (String param : List.of("offset", "limit", "author")) {
			assertTrue("github_pr_reviews must declare " + param + " in its signature;"
					+ " without it, paging review bodies is absent from the MCP schema",
				prReviewsParams.contains(param));
			assertTrue("github_pr_reviews " + param + " must be optional so default"
					+ " behaviour is unchanged",
				McpToolDiscovery.isOptionalToolParameter(
					managerSources, "github_pr_reviews", param));
		}

		List<String> listRunsParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_list_workflow_runs");
		assertTrue("github_list_workflow_runs must declare workflow in signature",
			listRunsParams.contains("workflow"));
		assertTrue("github_list_workflow_runs must declare status in signature",
			listRunsParams.contains("status"));
		assertTrue("github_list_workflow_runs must declare limit in signature",
			listRunsParams.contains("limit"));

		List<String> runStatusParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_workflow_run_status");
		assertTrue("github_workflow_run_status must declare run_id in signature",
			runStatusParams.contains("run_id"));

		List<String> artifactParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "github_run_artifacts");
		assertTrue("github_run_artifacts must declare run_id in signature",
			artifactParams.contains("run_id"));
		assertTrue("github_run_artifacts must declare artifact in signature",
			artifactParams.contains("artifact"));
		assertTrue("github_run_artifacts must declare file in signature",
			artifactParams.contains("file"));
		assertTrue("github_run_artifacts must declare max_bytes in signature",
			artifactParams.contains("max_bytes"));

		List<String> trackerCreateParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "tracker_create_task");
		assertTrue("tracker_create_task must declare priority in signature",
			trackerCreateParams.contains("priority"));
		assertTrue("tracker_create_task must declare stage in signature",
			trackerCreateParams.contains("stage"));

		List<String> trackerUpdateParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "tracker_update_task");
		assertTrue("tracker_update_task must declare priority in signature",
			trackerUpdateParams.contains("priority"));
		assertTrue("tracker_update_task must declare stage in signature",
			trackerUpdateParams.contains("stage"));

		List<String> trackerListParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "tracker_list_tasks");
		assertTrue("tracker_list_tasks must declare sort in signature",
			trackerListParams.contains("sort"));
		assertTrue("tracker_list_tasks must declare order in signature",
			trackerListParams.contains("order"));
		assertTrue("tracker_list_tasks must declare fields in signature",
			trackerListParams.contains("fields"));

		List<String> trackerSearchParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "tracker_search_tasks");
		assertTrue("tracker_search_tasks must declare fields in signature",
			trackerSearchParams.contains("fields"));

		List<String> trackerSummaryParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "tracker_project_summary");
		assertTrue("tracker_project_summary must declare project_id in signature",
			trackerSummaryParams.contains("project_id"));

		List<String> secretListParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workspace_secret_list_names");
		assertTrue("workspace_secret_list_names must declare workstream_id in signature",
			secretListParams.contains("workstream_id"));

		List<String> secretRenderParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workspace_secret_render_file");
		assertTrue("workspace_secret_render_file must declare workstream_id in signature",
			secretRenderParams.contains("workstream_id"));
		assertTrue("workspace_secret_render_file must declare secret_name in signature",
			secretRenderParams.contains("secret_name"));
		assertTrue("workspace_secret_render_file must declare template in signature",
			secretRenderParams.contains("template"));
		assertTrue("workspace_secret_render_file must declare output_path in signature",
			secretRenderParams.contains("output_path"));
		assertTrue("workspace_secret_render_file must declare mode in signature",
			secretRenderParams.contains("mode"));
	}

	/**
	 * Cross-process parity guard: every JSON key the {@code workstream_submit_task}
	 * MCP tool emits in its submit payload MUST be consumed by the controller's
	 * {@code /api/submit} path. A key the tool sends but the controller never
	 * reads is silently ignored — exactly the divergence that lets a new
	 * capability look wired end-to-end while doing nothing.
	 *
	 * <p>The tool side is the source of truth (what the client can send). The
	 * controller side is scanned for genuine consumption: {@code (body, "key")}
	 * extraction calls in {@code FlowTreeApiEndpoint} and {@code .get("key")} /
	 * {@code .has("key")} reads in {@code PhaseConfigResolver}, plus the body
	 * reads of the collaborators {@code handleSubmit} delegates to
	 * ({@code WorkstreamRegistrationHandler}, {@code ResourceLimitOverrides}
	 * and {@code JobOptionOverrides}, which reads the per-job behaviour
	 * switches such as {@code protectTestFiles} and {@code useTmux}). The check is
	 * one-directional on purpose — the controller may read keys no MCP tool
	 * sends (Slack, CI, and other clients post the same endpoint), but a tool
	 * key the controller drops is always a bug. {@code BranchQueue} is scanned
	 * too: it reads the queue and concurrency keys off the body.</p>
	 */
	@Test(timeout = 30000)
	public void submitTaskPayloadKeysAreAllConsumedByController() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("the ar-manager tool sources must be locatable for the submit parity"
			+ " guard to run", managerSources.isEmpty());

		List<String> toolKeys =
			McpToolDiscovery.discoverToolPayloadKeys(managerSources, "workstream_submit_task");
		assertTrue("workstream_submit_task must emit payload keys; none were discovered, which"
			+ " means the payload parser is broken (it should find at least useTmux)",
			toolKeys.contains("useTmux"));

		Path endpoint = locateModuleSource("src/main/java/io/flowtree/api/FlowTreeApiEndpoint.java");
		assertNotNull("FlowTreeApiEndpoint.java must be locatable for the submit parity guard",
			endpoint);
		Path resolver = locateModuleSource("src/main/java/io/flowtree/submission/PhaseConfigResolver.java");
		assertNotNull("PhaseConfigResolver.java must be locatable for the submit parity guard",
			resolver);
		// handleSubmit delegates workstream resolution to this handler, which
		// reads its own keys off the body (workstreamId among them). Scanning
		// only the two files above reported those keys as unconsumed — a false
		// positive, since the submit path plainly does consume them.
		Path registration = locateModuleSource(
			"src/main/java/io/flowtree/api/WorkstreamRegistrationHandler.java");
		assertNotNull("WorkstreamRegistrationHandler.java must be locatable for the"
			+ " submit parity guard", registration);
		// The resource limits (maxTurns, maxBudgetUsd, inactivityTimeoutSeconds)
		// are read off the body here, which clamps them to the workstream's.
		Path limits = locateModuleSource(
			"src/main/java/io/flowtree/submission/ResourceLimitOverrides.java");
		assertNotNull("ResourceLimitOverrides.java must be locatable for the"
			+ " submit parity guard", limits);
		Path queue = locateModuleSource("src/main/java/io/flowtree/api/BranchQueue.java");
		assertNotNull("BranchQueue.java must be locatable for the submit parity guard", queue);
		Path options = locateModuleSource(
			"src/main/java/io/flowtree/submission/JobOptionOverrides.java");
		assertNotNull("JobOptionOverrides.java must be locatable for the"
			+ " submit parity guard", options);

		Set<String> consumed = new HashSet<>();
		consumed.addAll(controllerConsumedKeys(endpoint));
		consumed.addAll(controllerConsumedKeys(resolver));
		consumed.addAll(controllerConsumedKeys(registration));
		consumed.addAll(controllerConsumedKeys(limits));
		consumed.addAll(controllerConsumedKeys(queue));
		consumed.addAll(controllerConsumedKeys(options));

		List<String> missing = new ArrayList<>();
		for (String key : toolKeys) {
			if (!consumed.contains(key)) missing.add(key);
		}
		assertTrue("workstream_submit_task emits payload key(s) the controller /api/submit path"
			+ " never consumes: " + missing + ". Wire each one in"
			+ " FlowTreeApiEndpoint.handleSubmit (extractJson*(body, \"key\") -> factory setter),"
			+ " in WorkstreamRegistrationHandler for workstream-resolution keys,"
			+ " or in PhaseConfigResolver for phase-config keys. A tool key the controller"
			+ " ignores is a silent no-op.",
			missing.isEmpty());
	}

	/**
	 * Reads the JSON request-body keys a controller source file consumes:
	 * {@code (body, "key")} extraction-helper arguments and {@code .get("key")} /
	 * {@code .has("key")} {@code JsonNode} reads. A {@code (body, NAME)} argument
	 * naming a {@code static final String NAME = "key"} constant of the same file
	 * counts as the key. A class the file hands the whole body to
	 * ({@code new Collaborator(body)}) reads its keys on the file's behalf, so
	 * that class's source is scanned the same way. Returns an empty set when the
	 * file is {@code null} or cannot be read.
	 *
	 * @param source the controller source file to scan; may be {@code null}
	 * @return the set of request-body keys the file consumes
	 */
	private static Set<String> controllerConsumedKeys(Path source) {
		Set<String> keys = new HashSet<>();
		appendConsumedKeys(source, new HashSet<>(), keys);
		return keys;
	}

	/**
	 * Adds the request-body keys {@code source} consumes to {@code keys},
	 * following each {@code new Collaborator(body)} delegation to the
	 * collaborator's source. A file already in {@code visited} is skipped.
	 *
	 * @param source  the source file to scan; may be {@code null}
	 * @param visited the files already scanned
	 * @param keys    the consumed keys found so far
	 */
	private static void appendConsumedKeys(Path source, Set<Path> visited, Set<String> keys) {
		if (source == null || !visited.add(source.toAbsolutePath().normalize())) return;
		String text;
		try {
			text = Files.readString(source, StandardCharsets.UTF_8);
		} catch (IOException e) {
			return;
		}
		Matcher body = Pattern.compile("body\\s*,\\s*\"([A-Za-z0-9_]+)\"").matcher(text);
		while (body.find()) keys.add(body.group(1));
		Matcher node = Pattern.compile("\\.(?:get|has)\\(\\s*\"([A-Za-z0-9_]+)\"").matcher(text);
		while (node.find()) keys.add(node.group(1));
		Map<String, String> constants = new HashMap<>();
		Matcher constant = Pattern.compile("static final String ([A-Z0-9_]+) = \"([A-Za-z0-9_]+)\";").matcher(text);
		while (constant.find()) constants.put(constant.group(1), constant.group(2));
		Matcher named = Pattern.compile("body\\s*,\\s*([A-Z0-9_]+)\\s*\\)").matcher(text);
		while (named.find()) {
			if (constants.containsKey(named.group(1))) keys.add(constants.get(named.group(1)));
		}
		Matcher delegate = Pattern.compile("new\\s+([A-Z][A-Za-z0-9_]*)\\(\\s*body\\s*\\)").matcher(text);
		while (delegate.find()) {
			appendConsumedKeys(delegateSource(source, text, delegate.group(1)), visited, keys);
		}
	}

	/**
	 * Resolves the source file of a class named in {@code text}, either through
	 * its {@code import} or, without one, in the same package as {@code source}.
	 *
	 * @param source    the file that names the class
	 * @param text      the contents of {@code source}
	 * @param className the simple name of the class
	 * @return the class's source file, or {@code null} when it is not found
	 */
	private static Path delegateSource(Path source, String text, String className) {
		Matcher imported = Pattern.compile("import\\s+([a-z][A-Za-z0-9_.]*)\\." + className + "\\s*;")
				.matcher(text);
		Matcher pkg = Pattern.compile("package\\s+([a-z][A-Za-z0-9_.]*)\\s*;").matcher(text);
		if (!pkg.find()) return null;
		Path root = source.toAbsolutePath().getParent();
		for (int i = 0; i < pkg.group(1).split("\\.").length && root != null; i++) root = root.getParent();
		if (root == null) return null;
		String packageName = imported.find() ? imported.group(1) : pkg.group(1);
		Path candidate = root.resolve(packageName.replace('.', '/')).resolve(className + ".java");
		return Files.isRegularFile(candidate) ? candidate : null;
	}

	/**
	 * Locates a source file under the {@code flowtree/runtime} module, tolerating
	 * either the module basedir or the repository root as the working directory
	 * (Surefire forks default to the module basedir). Returns {@code null} when
	 * the file is not found within five ancestor levels.
	 *
	 * @param moduleRelativePath path relative to the {@code flowtree/runtime} module root
	 * @return the resolved regular file, or {@code null} if not found
	 */
	private static Path locateModuleSource(String moduleRelativePath) {
		Path cwd = Path.of("").toAbsolutePath();
		for (int i = 0; i < 5 && cwd != null; i++) {
			Path direct = cwd.resolve(moduleRelativePath);
			if (Files.isRegularFile(direct)) return direct;
			Path viaModule = cwd.resolve("flowtree/runtime").resolve(moduleRelativePath);
			if (Files.isRegularFile(viaModule)) return viaModule;
			cwd = cwd.getParent();
		}
		return null;
	}

	/**
	 * Verifies that the {@code workstream_register} and {@code workstream_update_config} tools
	 * declare the {@code required_labels} and {@code dependent_repos} parameters in their signatures.
	 */
	@Test(timeout = 30000)
	public void managerRegisterAndUpdateConfigHaveRequiredLabelsAndDependentRepos() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		List<String> registerParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_register");
		assertTrue("workstream_register must declare required_labels parameter",
			registerParams.contains("required_labels"));
		assertTrue("workstream_register must declare dependent_repos parameter",
			registerParams.contains("dependent_repos"));

		List<String> updateParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_update_config");
		assertTrue("workstream_update_config must declare required_labels parameter",
			updateParams.contains("required_labels"));
		assertTrue("workstream_update_config must declare dependent_repos parameter",
			updateParams.contains("dependent_repos"));
	}

	/**
	 * Verifies that the {@code workstream_register} and {@code workstream_update_config} tools
	 * declare the {@code completion_listeners} parameter in their signatures. The completion-listener
	 * feature requires this parameter to be visible to MCP clients; without it, the field is
	 * silently dropped (caught here) and operators cannot configure a listener list.
	 */
	@Test(timeout = 30000)
	public void managerRegisterAndUpdateConfigHaveCompletionListeners() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		List<String> registerParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_register");
		assertTrue("workstream_register must declare completion_listeners parameter",
			registerParams.contains("completion_listeners"));

		List<String> updateParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_update_config");
		assertTrue("workstream_update_config must declare completion_listeners parameter",
			updateParams.contains("completion_listeners"));
	}

	/**
	 * Unit test for {@link McpToolDiscovery#isOptionalToolParameter}: a
	 * multi-line signature must report {@code true} for parameters declared
	 * with a default value and {@code false} for parameters without one.
	 * This is the helper that the {@code send_message} optionality assertion
	 * above relies on, so a regression in the regex would otherwise silently
	 * weaken that test.
	 */
	@Test(timeout = 30000)
	public void isOptionalToolParameterIdentifiesDefaultsInMultiLineSignature() throws IOException {
		Path tempFile = Files.createTempFile("mcp_optional_", ".py");
		try {
			Files.writeString(tempFile, String.join("\n",
				"from mcp.server.fastmcp import FastMCP",
				"mcp = FastMCP(\"test\")",
				"",
				"@mcp.tool()",
				"def example_tool(",
				"    required_text: str,",
				"    workstream_id: str = \"\",",
				"    activity: str = \"\",",
				"    limit: int = 10,",
				") -> dict:",
				"    return {}",
				""), StandardCharsets.UTF_8);

			assertFalse("required_text has no default — must be required",
				McpToolDiscovery.isOptionalToolParameter(
					tempFile, "example_tool", "required_text"));
			assertTrue("workstream_id defaults to empty string — must be optional",
				McpToolDiscovery.isOptionalToolParameter(
					tempFile, "example_tool", "workstream_id"));
			assertTrue("activity defaults to empty string — must be optional",
				McpToolDiscovery.isOptionalToolParameter(
					tempFile, "example_tool", "activity"));
			assertTrue("limit defaults to 10 — must be optional",
				McpToolDiscovery.isOptionalToolParameter(
					tempFile, "example_tool", "limit"));
			assertFalse("missing parameter must return false",
				McpToolDiscovery.isOptionalToolParameter(
					tempFile, "example_tool", "does_not_exist"));
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	/**
	 * Single-line signatures are equally supported by
	 * {@link McpToolDiscovery#isOptionalToolParameter} — some MCP servers
	 * use a compact one-line form for tools with few parameters and the
	 * discovery helper must not silently treat them as required.
	 */
	@Test(timeout = 30000)
	public void isOptionalToolParameterIdentifiesDefaultsInSingleLineSignature() throws IOException {
		Path tempFile = Files.createTempFile("mcp_optional_inline_", ".py");
		try {
			Files.writeString(tempFile, String.join("\n",
				"from mcp.server.fastmcp import FastMCP",
				"mcp = FastMCP(\"test\")",
				"",
				"@mcp.tool()",
				"def inline_tool(name: str, namespace: str = \"default\") -> dict:",
				"    return {}",
				""), StandardCharsets.UTF_8);

			assertFalse("name has no default — must be required",
				McpToolDiscovery.isOptionalToolParameter(
					tempFile, "inline_tool", "name"));
			assertTrue("namespace defaults to \"default\" — must be optional",
				McpToolDiscovery.isOptionalToolParameter(
					tempFile, "inline_tool", "namespace"));
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	/**
	 * Verifies that the {@code workstream_register} and {@code workstream_update_config} tools
	 * declare the {@code dispatch_capable} parameter in their signatures. The dispatch-capable
	 * feature requires this parameter to be visible to MCP clients; without it, orchestrator
	 * workstreams cannot opt in to the dispatch tools via the MCP interface.
	 */
	@Test(timeout = 30000)
	public void managerRegisterAndUpdateConfigHaveDispatchCapable() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		List<String> registerParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_register");
		assertTrue("workstream_register must declare dispatch_capable parameter",
			registerParams.contains("dispatch_capable"));

		List<String> updateParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "workstream_update_config");
		assertTrue("workstream_update_config must declare dispatch_capable parameter",
			updateParams.contains("dispatch_capable"));
	}

	/**
	 * Verifies that {@code workstream_register} and {@code workstream_update_config}
	 * declare {@code tracker_capabilities}, the parameter operators use to grant a
	 * workstream the {@code planner} tracker role. Without it in the signature the role
	 * cannot be granted through MCP at all, and ar-manager would treat every workstream
	 * as a non-planner when deciding what its tracker writes may touch.
	 */
	@Test(timeout = 30000)
	public void managerRegisterAndUpdateConfigHaveTrackerCapabilities() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable", managerSources.isEmpty());

		for (String tool : Arrays.asList("workstream_register", "workstream_update_config")) {
			assertTrue(tool + " must declare tracker_capabilities",
				McpToolDiscovery.discoverToolParameters(managerSources, tool)
					.contains("tracker_capabilities"));
		}
	}

	/**
	 * Verifies that the tracker write tools every agent is given declare the
	 * parameters planning and goal-decomposition agents rely on, now that those
	 * agents use the general tools rather than narrow role-specific ones:
	 * {@code tracker_create_task} must accept the provenance {@code source}, the
	 * {@code stage}, the {@code blocked_by} dependencies and the
	 * {@code project_id}/{@code release_id} placement, and
	 * {@code tracker_update_task} must accept {@code source}, {@code stage} and
	 * {@code blocked_by}. It also checks that the narrow tools those general tools
	 * replaced are no longer registered, so the agent allowlist and the server
	 * cannot drift back apart.
	 */
	@Test(timeout = 30000)
	public void managerGoalAutomationTrackerToolsDeclareTheirParameters() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable", managerSources.isEmpty());

		List<String> create =
			McpToolDiscovery.discoverToolParameters(managerSources, "tracker_create_task");
		for (String param : Arrays.asList("source", "stage", "blocked_by",
				"project_id", "release_id")) {
			assertTrue("tracker_create_task must declare " + param, create.contains(param));
		}
		List<String> update =
			McpToolDiscovery.discoverToolParameters(managerSources, "tracker_update_task");
		for (String param : Arrays.asList("source", "stage", "blocked_by")) {
			assertTrue("tracker_update_task must declare " + param, update.contains(param));
		}
		List<String> registered = McpToolDiscovery.discoverToolNames(managerSources);
		for (String removed : Arrays.asList("tracker_claim_next_task",
				"tracker_list_release_tasks", "tracker_upsert_goal_task",
				"tracker_file_follow_up_task")) {
			assertFalse(removed + " was replaced by the general tracker tools and must"
				+ " not be registered", registered.contains(removed));
		}
	}

	/**
	 * Verifies that {@code await_message} is registered with the {@code @mcp.tool()}
	 * decorator and declares the parameters an agent-to-agent conversation depends on:
	 * {@code since} to advance its read cursor and {@code timeout_seconds} to bound the
	 * long poll. {@code workstream_id} must be optional so a job-scoped agent can wait
	 * with no arguments, resolving the workstream from its bearer.
	 */
	@Test(timeout = 30000)
	public void managerAwaitMessageToolIsRegisteredWithExpectedParameters() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		assertTrue("await_message must be registered with @mcp.tool() in server.py"
				+ " or it is invisible to MCP clients",
			McpToolDiscovery.discoverToolNames(managerSources).contains("await_message"));

		List<String> awaitMessageParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "await_message");
		assertTrue("await_message must declare since in signature; without it an"
				+ " agent cannot advance its cursor and would be redelivered"
				+ " messages it has already acted on",
			awaitMessageParams.contains("since"));
		assertTrue("await_message must declare timeout_seconds in signature",
			awaitMessageParams.contains("timeout_seconds"));
		assertTrue("await_message workstream_id must be optional (default value"
				+ " present) so a job-scoped agent can wait with no arguments,"
				+ " resolving the workstream from its bearer",
			McpToolDiscovery.isOptionalToolParameter(
				managerSources, "await_message", "workstream_id"));
	}

	/**
	 * Verifies that {@code mailbox_peek} is registered with the {@code @mcp.tool()}
	 * decorator and declares the parameters a read-only view of a conversation needs:
	 * {@code since} to choose where the view starts and {@code limit} to bound it.
	 * {@code workstream_id} must be optional so a job-scoped agent can look at its own
	 * workstream's conversation with no arguments.
	 */
	@Test(timeout = 30000)
	public void managerMailboxPeekToolIsRegisteredWithExpectedParameters() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		assertTrue("mailbox_peek must be registered with @mcp.tool() or it is"
				+ " invisible to MCP clients",
			McpToolDiscovery.discoverToolNames(managerSources).contains("mailbox_peek"));

		List<String> peekParams =
			McpToolDiscovery.discoverToolParameters(managerSources, "mailbox_peek");
		assertTrue("mailbox_peek must declare since in signature",
			peekParams.contains("since"));
		assertTrue("mailbox_peek must declare limit in signature",
			peekParams.contains("limit"));
		assertTrue("mailbox_peek workstream_id must be optional (default value present)",
			McpToolDiscovery.isOptionalToolParameter(
				managerSources, "mailbox_peek", "workstream_id"));
	}

	/**
	 * Verifies that {@code workstream_submit_task} declares the {@code collaborative}
	 * parameter in its signature. Without it, a submitted agent is never told to
	 * announce readiness and wait, and an agent-to-agent conversation cannot start.
	 */
	@Test(timeout = 30000)
	public void managerSubmitTaskHasCollaborativeParameter() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		assertTrue("workstream_submit_task must declare collaborative in signature;"
				+ " without it the submitted agent is never told to announce"
				+ " readiness and wait, and the conversation cannot start",
			McpToolDiscovery.discoverToolParameters(
				managerSources, "workstream_submit_task").contains("collaborative"));
	}

	/**
	 * Verifies that {@code workstream_submit_task} declares the {@code self_notify}
	 * parameter in its signature. Without it, a shell-command job has no way to
	 * ask its own workstream to be woken with a follow-up job when the command
	 * completes.
	 */
	@Test(timeout = 30000)
	public void managerSubmitTaskHasSelfNotifyParameter() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		assertTrue("workstream_submit_task must declare self_notify in signature;"
				+ " without it a shell-command job cannot ask its own workstream"
				+ " to be woken on completion",
			McpToolDiscovery.discoverToolParameters(
				managerSources, "workstream_submit_task").contains("self_notify"));
	}

	/**
	 * Verifies that {@code send_message} declares the {@code message_id}
	 * parameter in its signature. Without it a caller cannot name a retry of a
	 * timed-out send, and the controller cannot recognise one.
	 */
	@Test(timeout = 30000)
	public void managerSendMessageHasMessageIdParameter() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		assertTrue("send_message must declare message_id in signature;"
				+ " without it a timed-out send cannot be retried without duplicating",
			McpToolDiscovery.discoverToolParameters(
				managerSources, "send_message").contains("message_id"));
	}

	/**
	 * Verifies that {@code job_report_blocked} declares the
	 * {@code rerun_required_labels} parameter in its signature. Without it an
	 * agent whose Node lacks a resource cannot name the Node labels its work
	 * should continue on, and a person has to re-submit the job by hand.
	 */
	@Test(timeout = 30000)
	public void managerReportBlockedHasRerunRequiredLabelsParameter() {
		List<Path> managerSources = McpToolDiscovery.locateManagerSources();
		assertFalse("manager tool sources must be locatable from the test working"
			+ " directory; a silent skip here would let MCP tool/schema drift go"
			+ " undetected", managerSources.isEmpty());

		assertTrue("job_report_blocked must declare rerun_required_labels in signature;"
				+ " without it a blocked job cannot ask to continue on other Node labels",
			McpToolDiscovery.discoverToolParameters(
				managerSources, "job_report_blocked").contains("rerun_required_labels"));
	}
}
