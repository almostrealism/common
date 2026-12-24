"""Which ar-manager tools an agent session can actually invoke.

Enabling an orchestrator workstream takes two independent grants, and setting
only one of them leaves an operator stuck with a denial that names neither:

* **Controller-side.** ``dispatchCapable`` on the workstream, checked by
  ``workspace_map._require_dispatch_capable``. This is the real gate, and it
  holds whatever harness the session runs under.
* **Harness-side.** The ``--allowedTools`` CSV built by
  ``McpConfigBuilder.buildAllowedTools``. Claude Code is launched with it, and
  opencode receives the same list as per-tool permissions
  (``OpencodeConfigBuilder.translateAllowlist``), so under either harness a
  tool missing here is denied even when the controller would allow it.

The classification below mirrors the sets in that Java class. Two languages
cannot share the definition, so the risk is drift, and the answer to drift is
not care — it is a test. ``McpToolClassificationParityTest`` reads both this
file and the Java one and fails when they disagree, which is why the sets here
are written as plain literals a parser can find rather than assembled at
runtime.
"""

# Granted to coding agents by default. Mirrors
# McpConfigBuilder.AR_MANAGER_TOOL_NAMES.
#
# The tracker tools are the same for every session; what a call may do is
# decided in ar-manager (tracker_tools.py) from the caller's workspace and its
# workstream's trackerCapabilities: anyone may read the workspace's tasks and
# file new ones into the backlog, a "planner" may edit any task and create
# releases, and any other agent may edit only the tasks linked to its own
# workstream. That is the same controller-side model the opencode harness
# relies on for dispatch. Comments stay out of the tuple itself, which
# McpToolClassificationParityTest parses as a plain literal.
GRANTED_TOOLS = (
    "controller_health",
    "agent_options",
    "send_message",
    "await_message",
    "mailbox_peek",
    "job_report_blocked",
    "send_alert",
    "memory_recall",
    "memory_namespaces",
    "channel_list",
    "consult",
    "inference_health",
    "memory_store",
    "workstream_context",
    "throughput_window",
    "workstream_list",
    "workstream_get_status",
    "workstream_get_job",
    "phase_config_explain",
    "workstream_submit_task",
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
    "github_job_logs",
    "github_run_artifacts",
    "github_list_runners",
    "project_read_plan",
    "tracker_get_task",
    "tracker_list_tasks",
    "tracker_search_tasks",
    "tracker_project_summary",
    "tracker_list_projects",
    "tracker_list_releases",
    "tracker_create_release",
    "tracker_create_task",
    "tracker_update_task",
    "tracker_add_artifact",
    "tracker_list_artifacts",
)

# Withheld from coding agents. Mirrors
# McpConfigBuilder.EXCLUDED_AR_MANAGER_TOOLS.
EXCLUDED_TOOLS = (
    "controller_update_config",
    "workstream_register",
    "workstream_update_config",
    "workspace_update_config",
    "workspace_get_config",
    "workstream_archive",
    "workstream_unarchive",
    "workstream_archive_many",
    "workstream_unarchive_many",
    "workstream_delete",
    "project_create_branch",
    "project_verify_branch",
    "project_commit_plan",
    "tracker_create_project",
    "tracker_update_project",
    "tracker_delete_project",
    "tracker_update_release",
    "tracker_delete_release",
    "tracker_delete_task",
    "tracker_delete_artifact",
    "workspace_secret_list_names",
    "workspace_secret_render_file",
    "workstream_introspect",
    "action_log_query",
    "channel_update",
    "job_syndicate",
    "workstream_withdraw_queued_job",
    "workstream_release_held_job",
)

# Restored to a dispatch-capable workstream's allowlist. Mirrors
# McpConfigBuilder.DISPATCH_AR_MANAGER_TOOLS. Appearing here and in
# EXCLUDED_TOOLS is not a contradiction: the exclusion is the default and this
# is the per-workstream override.
DISPATCH_TOOLS = (
    "workstream_register",
    "workstream_update_config",
)

TOOL_PREFIX = "mcp__ar-manager__"


def allowed_tools(dispatch_capable: bool) -> list:
    """Return the ar-manager tools a Claude Code session may invoke.

    Args:
        dispatch_capable: Whether the workstream carries the controller-side
            dispatch grant.

    Returns:
        Tool names, without the MCP prefix, in classification order.
    """
    tools = list(GRANTED_TOOLS)
    if dispatch_capable:
        for name in DISPATCH_TOOLS:
            if name not in tools:
                tools.append(name)
    return tools


def unregistered(registered) -> list:
    """Return the classified tool names missing from ``registered``.

    Between them ``GRANTED_TOOLS`` and ``EXCLUDED_TOOLS`` name every tool the
    server is supposed to expose — the parity test above keeps that true — so
    anything here that a running server has not registered is a tool clients
    cannot see. A server can check itself against this before it serves.

    Args:
        registered: Names of the tools an MCP server actually registered.

    Returns:
        The missing names, sorted. Empty when the surface is complete.
    """
    return sorted((set(GRANTED_TOOLS) | set(EXCLUDED_TOOLS)) - set(registered))


def unclassified(registered) -> list:
    """Return the registered tool names that are neither granted nor excluded.

    A tool in neither set is one the harness allowlist has not decided about,
    so the server refuses to start with one rather than let it drift.

    Args:
        registered: Names of the tools an MCP server actually registered.

    Returns:
        The unclassified names, sorted. Empty when every tool is classified.
    """
    return sorted(set(registered) - set(GRANTED_TOOLS) - set(EXCLUDED_TOOLS))


def allowlist_csv(dispatch_capable: bool) -> str:
    """Return the ``--allowedTools`` fragment for the ar-manager server.

    The same string ``McpConfigBuilder.buildAllowedTools`` contributes, so an
    operator can compare it against what a launched agent actually received.

    Args:
        dispatch_capable: Whether the workstream carries the dispatch grant.

    Returns:
        A comma-separated list of prefixed tool names.
    """
    return ",".join(TOOL_PREFIX + name for name in allowed_tools(dispatch_capable))
